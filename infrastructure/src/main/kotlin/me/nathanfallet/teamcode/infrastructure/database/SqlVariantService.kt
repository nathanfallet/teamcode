package me.nathanfallet.teamcode.infrastructure.database

import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.nathanfallet.teamcode.domain.mcp.HostedMcpAssignment
import me.nathanfallet.teamcode.domain.mcp.HostedMcpAssignmentSource
import me.nathanfallet.teamcode.domain.team.*
import me.nathanfallet.teamcode.domain.variants.*
import me.nathanfallet.teamcode.infrastructure.database.tables.*
import me.nathanfallet.teamcode.infrastructure.secrets.CredentialCipher
import me.nathanfallet.teamcode.infrastructure.secrets.CredentialDecryptionException
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*

/**
 * Variants, assignments and exclusions in shared MySQL. Writes take the team lock and revalidate the interactive
 * administrator in the same transaction; audit events carry identifiers only, never values, endpoints or credentials
 * (a hosted command's creation also names its transport, launcher and package). [stdioLaunchers] reads the launchers
 * of the server's MCP host, only when a hosted command is declared (outside any transaction, since it may ask the host);
 * empty, the default, means no host, and declaring a hosted command answers `409 mcp_disabled`.
 */
class SqlVariantService(
    private val database: Database, private val cipher: CredentialCipher, private val stdioLaunchers: suspend () -> Set<StdioLauncher> = { emptySet() },
) : VariantService, EffectiveVariantSource, HostedMcpAssignmentSource {
    override suspend fun list(actor: Principal): List<Variant> = database.query {
        authorize(this, actor)
        Variants.selectAll().where { (Variants.teamId eq actor.teamId) and (Variants.ownerId eq "") }
            .orderBy(Variants.kind to SortOrder.ASC, Variants.target to SortOrder.ASC, Variants.name to SortOrder.ASC)
            .limit(VariantService.VARIANT_LIMIT.toInt()).map(::variant)
    }

    /** Personal variants for review, in owner order (the index order, so the read stops at the limit), bounded: definitions and owners, never a secret. */
    override suspend fun personal(actor: Principal): List<Variant> = database.query {
        authorize(this, actor)
        Variants.selectAll().where { (Variants.teamId eq actor.teamId) and (Variants.ownerId greater "") }
            .orderBy(Variants.ownerId to SortOrder.ASC).limit(VariantService.VARIANT_LIMIT.toInt()).map(::variant)
    }

    override suspend fun mine(actor: Principal): List<Variant> {
        actor.requirePersonalVariantOwner()
        return database.query {
            requireCurrent(this, actor)
            Variants.selectAll().where { (Variants.teamId eq actor.teamId) and (Variants.ownerId eq actor.member.id) }
                .orderBy(Variants.kind to SortOrder.ASC, Variants.target to SortOrder.ASC, Variants.name to SortOrder.ASC)
                .limit(VariantService.PERSONAL_LIMIT.toInt()).map(::variant)
        }
    }

    override suspend fun createPersonal(actor: Principal, variant: NewVariant): Variant {
        actor.requirePersonalVariantOwner()
        if (variant.kind == VariantKind.MCP && (variant.transport == McpTransport.STDIO || variant.command != null))
            throw TeamFailure("hosted_not_allowed", 403, "A hosted command runs package code on the server: only an administrator can declare one.")
        if (variant.binding != VariantBinding.SHARED) throw TeamFailure("invalid_variant", 400, "A personal variant holds its own value; use the shared binding.")
        VariantService.validate(variant)
        return database.query {
            lockTeam(actor.teamId); requireCurrent(this, actor)
            val me = actor.member.id
            if (Variants.select(Variants.id).where { (Variants.teamId eq actor.teamId) and (Variants.ownerId eq me) }.count() >= VariantService.PERSONAL_LIMIT)
                throw TeamFailure("variant_limit", 409, "A member keeps at most ${VariantService.PERSONAL_LIMIT} personal variants.")
            val target = VariantTarget(variant.kind, variant.target)
            if (excluded(me, target)) throw TeamFailure("variant_excluded", 409, "An administrator excluded you from this target.")
            if (!VariantAssignments.select(VariantAssignments.memberId).where { (VariantAssignments.memberId eq me) and assignedTarget(target) }.empty())
                throw TeamFailure("slot_taken", 409, "This target is already provided to you. Remove or replace that selection first, or use another name.")
            if (!Variants.select(Variants.id).where { (Variants.teamId eq actor.teamId) and slot(variant.kind, variant.target) and (Variants.name eq variant.name) and (Variants.ownerId eq me) }.empty())
                throw TeamFailure("variant_exists", 409, "You already have a variant with this name for this target.")
            val id = UUID.randomUUID().toString()
            val now = nowMillis()
            Variants.insert {
                it[Variants.id] = id; it[teamId] = actor.teamId; it[kind] = variant.kind.name; it[Variants.target] = variant.target
                it[name] = variant.name; it[binding] = variant.binding.name; it[version] = 1; it[endpoint] = variant.endpoint
                it[config] = Json.encodeToString(variant.config); secrets(it, variant, actor.teamId, id)
                it[createdAt] = now; it[updatedAt] = now; it[ownerId] = me
            }
            val created = requireVariant(actor.teamId, id)
            VariantAssignments.insert { it.assignment(actor.teamId, me, created, AssignmentSource.DIRECT, null, now) }
            audit(actor.teamId, me, "variant.personal.created", id)
            created
        }
    }

    override suspend fun updatePersonal(actor: Principal, id: String, update: VariantUpdate): Variant {
        actor.requirePersonalVariantOwner()
        return database.query {
            lockTeam(actor.teamId); requireCurrent(this, actor)
            val current = requireOwned(actor, id, lock = true)
            VariantService.validate(current, update)
            if (current.version != update.expectedVersion) throw TeamFailure("variant_conflict", 409, "This variant changed since you loaded it. Reload and try again.")
            if (current.kind == VariantKind.ENV && !current.hasSharedSecret && update.sharedSecret == null)
                throw TeamFailure("invalid_variant", 400, "An environment variant needs a value.")
            if (!Variants.select(Variants.id).where { (Variants.teamId eq actor.teamId) and slot(current.kind, current.target) and (Variants.name eq update.name) and (Variants.ownerId eq actor.member.id) and (Variants.id neq id) }.empty())
                throw TeamFailure("variant_exists", 409, "You already have a variant with this name for this target.")
            Variants.update({ (Variants.id eq id) and (Variants.teamId eq actor.teamId) }) {
                it[name] = update.name; it[config] = Json.encodeToString(update.config)
                secrets(it, current, update, actor.teamId)
                it[version] = current.version + 1; it[updatedAt] = nowMillis()
            }
            rotated(current, update)
            audit(actor.teamId, actor.member.id, "variant.personal.updated", id)
            requireVariant(actor.teamId, id)
        }
    }

    override suspend fun deletePersonal(actor: Principal, id: String) {
        actor.requirePersonalVariantOwner()
        database.query {
            lockTeam(actor.teamId); requireCurrent(this, actor)
            requireOwned(actor, id, lock = true)
            VariantAssignments.deleteWhere { (variantId eq id) and (teamId eq actor.teamId) }
            Variants.deleteWhere { (Variants.id eq id) and (teamId eq actor.teamId) }
            audit(actor.teamId, actor.member.id, "variant.personal.deleted", id)
        }
    }

    override suspend fun promote(actor: Principal, id: String): Variant = database.query {
        write(this, actor)
        val current = requireVariant(actor.teamId, id, lock = true)
        if (current.ownerId == null) throw TeamFailure("variant_not_personal", 409, "This variant already belongs to the team.")
        // The unique name per target is per owner: refuse a collision with a team variant instead of failing on the index.
        if (!Variants.select(Variants.id).where { (Variants.teamId eq actor.teamId) and slot(current.kind, current.target) and (Variants.name eq current.name) and (Variants.ownerId eq "") }.empty())
            throw TeamFailure("variant_exists", 409, "A team variant with this name already exists for this target. Rename the personal one first.")
        Variants.update({ (Variants.id eq id) and (Variants.teamId eq actor.teamId) }) { it[ownerId] = ""; it[version] = current.version + 1; it[updatedAt] = nowMillis() }
        audit(actor.teamId, actor.member.id, "variant.promoted", id)
        requireVariant(actor.teamId, id)
    }

    override suspend fun create(actor: Principal, variant: NewVariant): Variant {
        // Authorization first, so a non-administrator learns nothing, not even whether an MCP host is configured.
        actor.requireAdmin()
        val launchers = if (variant.kind == VariantKind.MCP && variant.transport == McpTransport.STDIO) {
            try { stdioLaunchers() } catch (unreachable: TeamFailure) {
                // A malformed declaration is the administrator's to fix whatever the host's state: say so before the 503.
                VariantService.validate(variant, StdioLauncher.entries.toSet())
                throw unreachable
            }
        } else emptySet()
        VariantService.validate(variant, launchers)
        return database.query {
            write(this, actor)
            if (Variants.select(Variants.id).where { (Variants.teamId eq actor.teamId) and (Variants.ownerId eq "") }.count() >= VariantService.VARIANT_LIMIT)
                throw TeamFailure("variant_limit", 409, "Delete an unused variant before creating another.")
            if (!Variants.select(Variants.id).where { (Variants.teamId eq actor.teamId) and slot(variant.kind, variant.target) and (Variants.name eq variant.name) and (Variants.ownerId eq "") }.empty())
                throw TeamFailure("variant_exists", 409, "A variant with this name already exists for this target.")
            val id = UUID.randomUUID().toString()
            val now = nowMillis()
            Variants.insert {
                it[Variants.id] = id; it[teamId] = actor.teamId; it[kind] = variant.kind.name; it[target] = variant.target
                it[name] = variant.name; it[binding] = variant.binding.name; it[version] = 1; it[endpoint] = variant.endpoint
                it[config] = Json.encodeToString(variant.config); secrets(it, variant, actor.teamId, id)
                it[createdAt] = now; it[updatedAt] = now
                if (variant.kind == VariantKind.MCP && variant.transport == McpTransport.STDIO) variant.command?.let { command ->
                    it[transport] = variant.transport.wire; it[Variants.command] = command.launcher.wire; it[args] = Json.encodeToString(listOf(command.pkg) + command.args)
                }
            }
            audit(actor.teamId, actor.member.id, "variant.created", id, details = variant.command?.takeIf { variant.transport == McpTransport.STDIO }?.let { command ->
                // Which code the server will run, so the journal can answer it; never the arguments, variables or values.
                buildJsonObject { put("transport", variant.transport.wire); put("launcher", command.launcher.wire); put("package", command.pkg) }.toString()
            })
            requireVariant(actor.teamId, id)
        }
    }

    /**
     * Three indexed reads for every team, in one transaction: the hosted variants (`variant_transport`), their
     * assignments (`variant_assignment_variant`), and the disabled members of their teams (`member_recipients`), left
     * out so their processes stop. Not one join: MySQL would drive it from `members` and read every assignment.
     */
    override suspend fun hostedMcpAssignments(limit: Int): List<HostedMcpAssignment>? = database.query { hostedAssignments(null, limit)?.map { it.first } }

    override suspend fun teamHostedMcpAssignments(teamId: String, limit: Int): List<Pair<HostedMcpAssignment, String>> = database.query {
        hostedAssignments(teamId, limit, usernames = true)
            ?: throw TeamFailure("mcp_hosted_too_many", 409, "This team has more than $limit hosted MCP assignments; they cannot be listed at once.")
    }

    /**
     * The hosted assignments resolution would serve, of every team or of [teamId], in three or four bounded, indexed reads;
     * null when there are more than [limit]. With [usernames], each comes with its member's username (one more read).
     */
    private fun JdbcTransaction.hostedAssignments(teamId: String?, limit: Int, usernames: Boolean = false): List<Pair<HostedMcpAssignment, String>>? {
        val variants = Variants.select(Variants.id, Variants.teamId, Variants.version, Variants.binding, Variants.target)
            .where { if (teamId == null) Variants.transport eq McpTransport.STDIO.wire else (Variants.transport eq McpTransport.STDIO.wire) and (Variants.teamId eq teamId) }
            .limit(limit + 1).toList()
        if (variants.size > limit) return null
        if (variants.isEmpty()) return emptyList()
        // The same eligibility as resolution: a PER_MEMBER assignment without the member's value is withheld, and so is
        // everything of a disabled member or one with a temporary password (written as two ranges of member_recipients).
        val shared = variants.filter { it[Variants.binding] == VariantBinding.SHARED.name }.map { it[Variants.id] }
        val rows = VariantAssignments.select(VariantAssignments.variantId, VariantAssignments.memberId, VariantAssignments.assignedAt)
            .where {
                (VariantAssignments.variantId inList variants.map { it[Variants.id] }) and
                    (if (shared.isEmpty()) VariantAssignments.memberSecret.isNotNull() else VariantAssignments.memberSecret.isNotNull() or (VariantAssignments.variantId inList shared))
            }.limit(limit + 1).toList()
        if (rows.size > limit) return null
        val disabled = Members.select(Members.id)
            .where { (Members.teamId inList variants.map { it[Variants.teamId] }.distinct()) and ((Members.disabled eq true) or ((Members.disabled eq false) and (Members.mustChangePassword eq true))) }
            .mapTo(HashSet()) { it[Members.id] }
        val names = if (!usernames || rows.isEmpty()) emptyMap() else Members.select(Members.id, Members.username)
            .where { Members.id inList rows.map { it[VariantAssignments.memberId] }.distinct() }.associate { it[Members.id] to it[Members.username] }
        val byId = variants.associateBy { it[Variants.id] }
        return rows.mapNotNull { row ->
            val variant = byId.getValue(row[VariantAssignments.variantId])
            val binding = VariantBinding.entries.find { it.name == variant[Variants.binding] } ?: return@mapNotNull null
            row[VariantAssignments.memberId].takeIf { it !in disabled }?.let { member ->
                HostedMcpAssignment(variant[Variants.teamId], variant[Variants.id], variant[Variants.version], binding, member, row[VariantAssignments.assignedAt], variant[Variants.target]) to names[member].orEmpty()
            }
        }
    }

    override suspend fun update(actor: Principal, id: String, update: VariantUpdate): Variant = database.query {
        write(this, actor)
        val current = requireVariant(actor.teamId, id, lock = true)
        if (current.ownerId != null) throw personalVariant()
        VariantService.validate(current, update)
        if (current.version != update.expectedVersion) throw TeamFailure("variant_conflict", 409, "This variant changed since you loaded it. Reload and try again.")
        if (current.kind == VariantKind.ENV && current.binding == VariantBinding.SHARED && !current.hasSharedSecret && update.sharedSecret == null)
            throw TeamFailure("invalid_variant", 400, "A shared environment variant needs a value.")
        if (!Variants.select(Variants.id).where { (Variants.teamId eq actor.teamId) and slot(current.kind, current.target) and (Variants.name eq update.name) and (Variants.ownerId eq "") and (Variants.id neq id) }.empty())
            throw TeamFailure("variant_exists", 409, "A variant with this name already exists for this target.")
        Variants.update({ (Variants.id eq id) and (Variants.teamId eq actor.teamId) }) {
            it[name] = update.name; it[config] = Json.encodeToString(update.config)
            secrets(it, current, update, actor.teamId)
            it[version] = current.version + 1; it[updatedAt] = nowMillis()
        }
        rotated(current, update)
        audit(actor.teamId, actor.member.id, "variant.updated", id)
        requireVariant(actor.teamId, id)
    }

    override suspend fun delete(actor: Principal, id: String) = database.query {
        write(this, actor)
        requireVariant(actor.teamId, id, lock = true)
        VariantAssignments.deleteWhere { (variantId eq id) and (teamId eq actor.teamId) }
        Variants.deleteWhere { (Variants.id eq id) and (teamId eq actor.teamId) }
        audit(actor.teamId, actor.member.id, "variant.deleted", id)
    }

    override suspend fun assign(actor: Principal, memberId: String, variantId: String, memberSecret: SecretValue?): VariantAssignment = database.query {
        write(this, actor)
        requireMember(actor.teamId, memberId)
        val variant = requireVariant(actor.teamId, variantId, lock = true)
        if (variant.ownerId != null) throw personalVariant()
        VariantService.validateMemberSecret(variant, memberSecret)
        if (excluded(memberId, variant.slot)) throw TeamFailure("variant_excluded", 409, "This member is excluded from this target. Remove the exclusion first.")
        val now = nowMillis()
        forgetConnections(actor.teamId, listOf(memberId), variant.slot)
        VariantAssignments.deleteWhere { (VariantAssignments.memberId eq memberId) and (kind eq variant.kind.name) and (target eq variant.target) }
        VariantAssignments.insert { it.assignment(actor.teamId, memberId, variant, AssignmentSource.DIRECT, memberSecret?.let { secret -> seal(secret, actor.teamId, variant.id, memberId) }, now) }
        audit(actor.teamId, actor.member.id, "variant.assigned", memberId)
        VariantAssignment(memberId, variant.slot, variant.id, variant.name, variant.version, AssignmentSource.DIRECT, memberSecret != null, now)
    }

    override suspend fun unassign(actor: Principal, memberId: String, target: VariantTarget) = database.query {
        VariantService.validateTarget(target)
        write(this, actor)
        requireMember(actor.teamId, memberId)
        forgetConnections(actor.teamId, listOf(memberId), target)
        val removed = VariantAssignments.deleteWhere { (VariantAssignments.memberId eq memberId) and (teamId eq actor.teamId) and (kind eq target.kind.name) and (VariantAssignments.target eq target.name) }
        if (removed > 0) audit(actor.teamId, actor.member.id, "variant.unassigned", memberId)
    }

    override suspend fun bulkAssign(actor: Principal, variantId: String): BulkAssignment = database.query {
        write(this, actor)
        val variant = requireVariant(actor.teamId, variantId, lock = true)
        if (variant.ownerId != null) throw personalVariant()
        if (variant.binding != VariantBinding.SHARED) throw TeamFailure("invalid_variant", 400, "Only shared variants can be assigned in bulk; assign per-member variants individually.")
        // Member state changes take the same team lock, so this read is stable until commit.
        val members = Members.select(Members.id).where { (Members.teamId eq actor.teamId) and (Members.disabled eq false) }.map { it[Members.id] }
        val excluded = VariantExclusions.select(VariantExclusions.memberId).where { (VariantExclusions.teamId eq actor.teamId) and excludedSlot(variant) }.map { it[VariantExclusions.memberId] }.toSet()
        val direct = VariantAssignments.select(VariantAssignments.memberId).where {
            (VariantAssignments.teamId eq actor.teamId) and assignedSlot(variant) and (VariantAssignments.assignmentSource eq AssignmentSource.DIRECT.name)
        }.map { it[VariantAssignments.memberId] }.toSet()
        val eligible = members.filter { it !in excluded && it !in direct }
        if (eligible.isNotEmpty()) {
            val now = nowMillis()
            forgetConnections(actor.teamId, eligible, variant.slot)
            VariantAssignments.deleteWhere { (teamId eq actor.teamId) and (kind eq variant.kind.name) and (target eq variant.target) and (memberId inList eligible) }
            VariantAssignments.batchInsert(eligible, shouldReturnGeneratedValues = false) { member -> assignment(actor.teamId, member, variant, AssignmentSource.BULK, null, now) }
            // One event per affected member, so the journal can say who received the variant.
            AuditEvents.batchInsert(eligible, shouldReturnGeneratedValues = false) { member ->
                this[AuditEvents.teamId] = actor.teamId; this[AuditEvents.actorId] = actor.member.id; this[AuditEvents.action] = "variant.assigned"
                this[AuditEvents.subjectId] = member; this[AuditEvents.occurredAt] = now
            }
        }
        audit(actor.teamId, actor.member.id, "variant.bulk_assigned", variant.id)
        BulkAssignment(eligible.size, members.count { it in direct && it !in excluded }, members.count { it in excluded })
    }

    override suspend fun exclude(actor: Principal, memberId: String, target: VariantTarget) = database.query {
        VariantService.validateTarget(target)
        write(this, actor)
        requireMember(actor.teamId, memberId)
        forgetConnections(actor.teamId, listOf(memberId), target)
        VariantAssignments.deleteWhere { (VariantAssignments.memberId eq memberId) and (teamId eq actor.teamId) and (kind eq target.kind.name) and (VariantAssignments.target eq target.name) }
        if (!excluded(memberId, target)) VariantExclusions.insert {
            it[VariantExclusions.memberId] = memberId; it[kind] = target.kind.name; it[VariantExclusions.target] = target.name
            it[teamId] = actor.teamId; it[createdAt] = nowMillis()
        }
        audit(actor.teamId, actor.member.id, "variant.excluded", memberId)
    }

    override suspend fun include(actor: Principal, memberId: String, target: VariantTarget) = database.query {
        VariantService.validateTarget(target)
        write(this, actor)
        requireMember(actor.teamId, memberId)
        val removed = VariantExclusions.deleteWhere { (VariantExclusions.memberId eq memberId) and (teamId eq actor.teamId) and (kind eq target.kind.name) and (VariantExclusions.target eq target.name) }
        if (removed > 0) audit(actor.teamId, actor.member.id, "variant.included", memberId)
    }

    override suspend fun assignments(actor: Principal, memberId: String?): List<MemberVariantAssignments> = database.query {
        authorize(this, actor)
        val members = Members.select(Members.id, Members.username, Members.disabled)
            .where { (Members.teamId eq actor.teamId) and (memberId?.let { Members.id eq it } ?: Op.TRUE) }
            .orderBy(Members.username).map { Triple(it[Members.id], it[Members.username], it[Members.disabled]) }
        if (memberId != null && members.isEmpty()) throw TeamFailure("not_found", 404, "Member not found.")
        val ids = members.map { it.first }
        val assignments = if (ids.isEmpty()) emptyMap() else (VariantAssignments innerJoin Variants)
            .select(VariantAssignments.memberId, VariantAssignments.kind, VariantAssignments.target, VariantAssignments.assignmentSource, VariantAssignments.memberSecret, VariantAssignments.assignedAt, Variants.id, Variants.name, Variants.version)
            .where { (VariantAssignments.teamId eq actor.teamId) and (VariantAssignments.memberId inList ids) }
            .map { row ->
                VariantAssignment(row[VariantAssignments.memberId], VariantTarget(VariantKind.valueOf(row[VariantAssignments.kind]), row[VariantAssignments.target]),
                    row[Variants.id], row[Variants.name], row[Variants.version], AssignmentSource.valueOf(row[VariantAssignments.assignmentSource]), row[VariantAssignments.memberSecret] != null, row[VariantAssignments.assignedAt])
            }.groupBy { it.memberId }
        val exclusions = if (ids.isEmpty()) emptyMap() else VariantExclusions.select(VariantExclusions.memberId, VariantExclusions.kind, VariantExclusions.target)
            .where { (VariantExclusions.teamId eq actor.teamId) and (VariantExclusions.memberId inList ids) }
            .map { it[VariantExclusions.memberId] to VariantTarget(VariantKind.valueOf(it[VariantExclusions.kind]), it[VariantExclusions.target]) }
            .groupBy({ it.first }, { it.second })
        val order = compareBy<VariantTarget>({ it.kind }, { it.name })
        members.map { (id, username, disabled) ->
            MemberVariantAssignments(id, username, disabled,
                assignments[id].orEmpty().sortedWith(compareBy(order) { it.target }),
                exclusions[id].orEmpty().sortedWith(order))
        }
    }

    /** Trusted resolution read: decrypts only this member's selected values. Authorization belongs to the caller. */
    override suspend fun state(teamId: String, memberId: String): MemberVariantState = database.query {
        // Same eligibility as authentication: a disabled member or one with a temporary password receives nothing.
        val member = Members.select(Members.disabled, Members.mustChangePassword).where { (Members.id eq memberId) and (Members.teamId eq teamId) }.singleOrNull()
        if (member == null || member[Members.disabled] || member[Members.mustChangePassword]) return@query MemberVariantState(false, emptyList(), emptySet())
        val exclusions = VariantExclusions.select(VariantExclusions.kind, VariantExclusions.target)
            .where { (VariantExclusions.teamId eq teamId) and (VariantExclusions.memberId eq memberId) }
            .map { VariantTarget(VariantKind.valueOf(it[VariantExclusions.kind]), it[VariantExclusions.target]) }.toSet()
        val candidates = (VariantAssignments innerJoin Variants).selectAll()
            .where { (VariantAssignments.teamId eq teamId) and (VariantAssignments.memberId eq memberId) and (Variants.teamId eq teamId) }
            .mapNotNull { row ->
                val target = VariantTarget(VariantKind.valueOf(row[VariantAssignments.kind]), row[VariantAssignments.target])
                if (target in exclusions) return@mapNotNull null // Never decrypt a value the member cannot receive.
                val variant = variant(row)
                val source = AssignmentSource.valueOf(row[VariantAssignments.assignmentSource])
                val assignedAt = row[VariantAssignments.assignedAt]
                try {
                    AssignmentCandidate(target, source, variant,
                        row[Variants.sharedSecret]?.let { open(it, teamId, variant.id) },
                        row[VariantAssignments.memberSecret]?.let { open(it, teamId, variant.id, memberId) }, assignedAt)
                } catch (_: CredentialDecryptionException) {
                    AssignmentCandidate(target, source, variant, null, null, assignedAt, unreadable = true)
                }
            }
        MemberVariantState(true, candidates, exclusions)
    }

    private fun authorize(transaction: JdbcTransaction, actor: Principal) { actor.requireAdmin(); requireCurrent(transaction, actor) }
    private fun write(transaction: JdbcTransaction, actor: Principal) { actor.requireAdmin(); transaction.lockTeam(actor.teamId); requireCurrent(transaction, actor) }

    private fun requireVariant(team: String, id: String, lock: Boolean = false): Variant {
        val query = Variants.selectAll().where { (Variants.id eq id) and (Variants.teamId eq team) }
        if (lock) query.forUpdate()
        return query.singleOrNull()?.let(::variant) ?: throw TeamFailure("not_found", 404, "Variant not found.")
    }
    /** A personal variant of the caller; anyone else's reads as absent. */
    private fun requireOwned(actor: Principal, id: String, lock: Boolean = false): Variant =
        requireVariant(actor.teamId, id, lock).also { if (it.ownerId != actor.member.id) throw TeamFailure("not_found", 404, "Variant not found.") }
    private fun personalVariant() = TeamFailure("variant_personal", 409, "This is a member's personal variant. Promote it to the team first.")
    private fun assignedTarget(target: VariantTarget) = (VariantAssignments.kind eq target.kind.name) and (VariantAssignments.target eq target.name)
    private fun requireMember(team: String, id: String) {
        Members.select(Members.id).where { (Members.id eq id) and (Members.teamId eq team) }.singleOrNull()
            ?: throw TeamFailure("not_found", 404, "Member not found.")
    }
    private fun excluded(member: String, target: VariantTarget) = !VariantExclusions.select(VariantExclusions.memberId).where {
        (VariantExclusions.memberId eq member) and (VariantExclusions.kind eq target.kind.name) and (VariantExclusions.target eq target.name)
    }.empty()
    private fun org.jetbrains.exposed.v1.core.statements.UpdateBuilder<*>.assignment(team: String, member: String, variant: Variant, source: AssignmentSource, sealed: String?, now: Long) {
        this[VariantAssignments.memberId] = member; this[VariantAssignments.kind] = variant.kind.name; this[VariantAssignments.target] = variant.target
        this[VariantAssignments.teamId] = team; this[VariantAssignments.variantId] = variant.id; this[VariantAssignments.assignmentSource] = source.name
        this[VariantAssignments.memberSecret] = sealed; this[VariantAssignments.assignedAt] = now
    }
    private fun slot(kind: VariantKind, target: String) = (Variants.kind eq kind.name) and (Variants.target eq target)
    private fun assignedSlot(variant: Variant) = (VariantAssignments.kind eq variant.kind.name) and (VariantAssignments.target eq variant.target)
    private fun excludedSlot(variant: Variant) = (VariantExclusions.kind eq variant.kind.name) and (VariantExclusions.target eq variant.target)
    private fun seal(secret: SecretValue, team: String, variant: String, member: String? = null) =
        cipher.encrypt(secret.reveal().toByteArray(Charsets.UTF_8), context(team, variant, member))
    private fun open(envelope: String, team: String, variant: String, member: String? = null) =
        SecretValue(cipher.decrypt(envelope, context(team, variant, member)).toString(Charsets.UTF_8))
    private fun context(team: String, variant: String, member: String?) = listOfNotNull("variant", team, variant, member).joinToString(":")

    /** An OAuth variant's secret is its client secret, in its own column: never a bearer token for an older replica. */
    private fun secrets(row: org.jetbrains.exposed.v1.core.statements.UpdateBuilder<*>, variant: NewVariant, team: String, id: String) {
        val sealed = variant.sharedSecret?.let { secret -> seal(secret, team, id) }
        val oauth = variant.oauth
        if (oauth == null) row[Variants.sharedSecret] = sealed
        else {
            row[Variants.oauth] = McpOAuthColumn.encode(oauth)
            row[Variants.oauthSecret] = variant.sharedSecret?.let { secret -> cipher.encrypt(secret.reveal().toByteArray(Charsets.UTF_8), McpOAuthColumn.secretContext(team, id)) }
        }
    }
    private fun secrets(row: org.jetbrains.exposed.v1.core.statements.UpdateBuilder<*>, current: Variant, update: VariantUpdate, team: String) {
        val column = if (current.oauth == null) Variants.sharedSecret else Variants.oauthSecret
        if (update.clearSharedSecret) row[column] = null
        update.sharedSecret?.let { secret ->
            row[column] = if (current.oauth == null) seal(secret, team, current.id)
                else cipher.encrypt(secret.reveal().toByteArray(Charsets.UTF_8), McpOAuthColumn.secretContext(team, current.id))
        }
    }
    /** A new client secret makes the service account's cached token stale: the next operation fetches one with it. */
    private fun rotated(current: Variant, update: VariantUpdate) {
        if (current.oauth?.grant == McpOAuthGrant.CLIENT_CREDENTIALS && (update.sharedSecret != null || update.clearSharedSecret))
            McpOAuthTokenTable.deleteWhere { McpOAuthTokenTable.variantId eq current.id }
    }
    /**
     * Drops the OAuth tokens [members] obtained for the variants of this slot: an assignment that ends or changes never
     * hands its connection to the next one. Locally only: the authorization server is not called inside the team lock.
     */
    private fun forgetConnections(team: String, members: List<String>, target: VariantTarget) {
        if (members.isEmpty() || target.kind != VariantKind.MCP) return
        val variants = Variants.select(Variants.id).where { (Variants.teamId eq team) and slot(target.kind, target.name) }
        McpOAuthTokenTable.deleteWhere { (McpOAuthTokenTable.subjectId inList members) and (McpOAuthTokenTable.variantId inSubQuery variants) }
    }
    private fun variant(row: ResultRow): Variant {
        // A transport or launcher this version does not know (written by a newer replica) is never served: it reads as a
        // hosted command, without a command when the launcher is unknown, which resolution withholds.
        val transport = McpTransport.entries.find { it.wire == row[Variants.transport] } ?: McpTransport.STDIO
        val command = StdioLauncher.entries.find { it.wire == row[Variants.command] }?.let { launcher ->
            // An unreadable list fails only this variant (no command, so unavailable), never the team's whole list or resolution.
            val packageThenArgs = try { Json.decodeFromString<List<String>>(row[Variants.args] ?: "[]") } catch (_: IllegalArgumentException) { emptyList() }
            packageThenArgs.firstOrNull()?.let { StdioCommand(launcher, it, packageThenArgs.drop(1)) }
        }
        // OAuth settings this version cannot read (a newer grant) withhold the server the same way: it is never called without them.
        val stored = row[Variants.oauth]
        val oauth = stored?.let { McpOAuthColumn.decode(it) }
        return Variant(
            row[Variants.id], VariantKind.valueOf(row[Variants.kind]), row[Variants.target], row[Variants.name], VariantBinding.valueOf(row[Variants.binding]),
            row[Variants.version], row[Variants.endpoint], Json.decodeFromString(row[Variants.config]), row[Variants.sharedSecret] != null,
            row[Variants.createdAt], row[Variants.updatedAt], if (stored != null && oauth == null) McpTransport.STDIO else transport,
            command.takeIf { stored == null || oauth != null }, row[Variants.ownerId].ifEmpty { null }, oauth, row[Variants.oauthSecret] != null,
        )
    }
}
