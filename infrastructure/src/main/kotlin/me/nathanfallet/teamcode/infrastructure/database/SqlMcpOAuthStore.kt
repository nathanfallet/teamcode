package me.nathanfallet.teamcode.infrastructure.database

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import me.nathanfallet.teamcode.domain.mcp.*
import me.nathanfallet.teamcode.domain.team.*
import me.nathanfallet.teamcode.domain.variants.*
import me.nathanfallet.teamcode.infrastructure.database.tables.*
import me.nathanfallet.teamcode.infrastructure.secrets.CredentialCipher
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*

/** The `variants.oauth` column: an MCP variant's OAuth settings as JSON, never a secret. */
internal object McpOAuthColumn {
    private val json = Json { ignoreUnknownKeys = false }
    fun encode(settings: McpOAuthSettings) = json.encodeToString(StoredOAuthSettings(settings.grant.wire, settings.clientId, settings.scope, settings.tokenEndpoint, settings.clientAuth?.wire))
    /** Null when this version cannot read them (a grant or field added later): the caller withholds the server. */
    fun decode(value: String): McpOAuthSettings? = try {
        val stored = json.decodeFromString<StoredOAuthSettings>(value)
        val grant = McpOAuthGrant.entries.find { it.wire == stored.grant }
        val auth = stored.clientAuth?.let { wire -> McpClientAuth.entries.find { it.wire == wire } ?: return null }
        grant?.let { McpOAuthSettings(it, stored.clientId, stored.scope, stored.tokenEndpoint, auth) }
    } catch (_: SerializationException) { null } catch (_: IllegalArgumentException) { null }
    /** The administrator's client secret envelope, bound to the team and variant. */
    fun secretContext(team: String, variant: String) = "variant-oauth:$team:$variant"
}

/**
 * OAuth clients, pending authorizations and tokens of MCP variants (docs/mcp-oauth.md). Every secret is an AES-GCM
 * envelope bound to its row, so a ciphertext copied to another row does not decrypt. Reads are by primary key, except
 * the dashboard's bounded team reads (`variant_team_owner`, `mcp_oauth_token_team`).
 */
class SqlMcpOAuthStore(private val database: Database, private val cipher: CredentialCipher) : McpOAuthStore {
    override suspend fun now(): Long = database.query { nowMillis() }
    override suspend fun revalidate(actor: Principal) = database.query { requireCurrent(this, actor) }

    override suspend fun sharedVariant(teamId: String, variantId: String): McpOAuthVariant? = database.query {
        Variants.selectAll().where { (Variants.id eq variantId) and (Variants.teamId eq teamId) and (Variants.ownerId eq "") }.singleOrNull()?.let(::readShared)
    }

    override suspend fun sharedVariants(teamId: String): List<McpOAuthVariant> = database.query {
        Variants.selectAll().where { (Variants.teamId eq teamId) and (Variants.ownerId eq "") and Variants.oauth.isNotNull() }
            .orderBy(Variants.target).limit(VariantService.VARIANT_LIMIT.toInt()).mapNotNull(::readShared)
    }

    private fun readShared(row: ResultRow): McpOAuthVariant? {
        val settings = row[Variants.oauth]?.let { McpOAuthColumn.decode(it) } ?: return null
        val endpoint = row[Variants.endpoint] ?: return null
        if (row[Variants.kind] != VariantKind.MCP.name || row[Variants.binding] != VariantBinding.SHARED.name || row[Variants.transport] != McpTransport.HTTP.wire) return null
        return McpOAuthVariant(McpOAuthBinding(row[Variants.teamId], row[Variants.id], row[Variants.target], endpoint, settings, "", 0), row[Variants.name])
    }

    override suspend fun clientSecret(teamId: String, variantId: String): String? = database.query {
        Variants.select(Variants.oauthSecret).where { (Variants.id eq variantId) and (Variants.teamId eq teamId) }.singleOrNull()?.get(Variants.oauthSecret)
            ?.let { cipher.decrypt(it, McpOAuthColumn.secretContext(teamId, variantId)).decodeToString() }
    }

    override suspend fun registeredClient(teamId: String, variantId: String): McpRegisteredClient? = database.query {
        McpOAuthClients.selectAll().where { (McpOAuthClients.variantId eq variantId) and (McpOAuthClients.teamId eq teamId) }.singleOrNull()?.let { row ->
            val registration = McpClientRegistration.of(row[McpOAuthClients.registration]) ?: return@let null
            val auth = McpClientAuth.entries.find { it.wire == row[McpOAuthClients.clientAuth] } ?: return@let null
            val secret = row[McpOAuthClients.secret]?.let { cipher.decrypt(it, clientContext(teamId, variantId)).decodeToString() }
            McpRegisteredClient(row[McpOAuthClients.issuer], McpOAuthClient(row[McpOAuthClients.clientId], secret, auth, registration))
        }
    }

    override suspend fun saveRegisteredClient(teamId: String, variantId: String, issuer: String, client: McpOAuthClient) = database.query {
        val now = nowMillis()
        // A preset client keeps no secret here: the variant holds it, so a rotation applies at once.
        val sealed = client.secret?.takeIf { client.registration == McpClientRegistration.DYNAMIC }?.let { cipher.encrypt(it.encodeToByteArray(), clientContext(teamId, variantId)) }
        McpOAuthClients.upsert {
            it[McpOAuthClients.variantId] = variantId; it[McpOAuthClients.teamId] = teamId; it[McpOAuthClients.issuer] = issuer
            it[registration] = client.registration.wire; it[clientId] = client.clientId; it[secret] = sealed; it[clientAuth] = client.auth.wire; it[createdAt] = now
        }
        Unit
    }

    override suspend fun forgetRegisteredClient(teamId: String, variantId: String) = database.query {
        McpOAuthClients.deleteWhere { (McpOAuthClients.variantId eq variantId) and (McpOAuthClients.teamId eq teamId) }
        Unit
    }

    override suspend fun startFlow(actor: Principal, flow: McpOAuthFlow) = database.query {
        requireCurrent(this, actor)
        // Serialized on the member row, so two concurrent starts for one server leave exactly one flow.
        check(Members.select(Members.id).where { Members.id eq flow.memberId }.forUpdate().singleOrNull() != null)
        val now = nowMillis()
        McpOAuthFlows.deleteWhere {
            ((McpOAuthFlows.memberId eq flow.memberId) and (McpOAuthFlows.variantId eq flow.key.variantId)) or
                ((McpOAuthFlows.memberId eq flow.memberId) and (McpOAuthFlows.expiresAt lessEq now))
        }
        McpOAuthFlows.insert {
            it[id] = flow.id; it[teamId] = flow.key.teamId; it[memberId] = flow.memberId; it[variantId] = flow.key.variantId
            it[subjectId] = flow.key.subjectId; it[assignedAt] = flow.key.assignedAt
            it[secret] = cipher.encrypt(flow.verifier.encodeToByteArray(), flowContext(flow.id, flow.memberId))
            it[origin] = encodeOrigin(flow.origin); it[issRequired] = flow.issRequired; it[redirectUri] = flow.redirectUri; it[scope] = flow.scope
            it[browserHash] = flow.browserHash; it[expiresAt] = flow.expiresAt; it[createdAt] = now
        }
        Unit
    }

    override suspend fun flow(id: String): McpOAuthFlow? = database.query {
        McpOAuthFlows.selectAll().where { McpOAuthFlows.id eq id }.singleOrNull()?.let { row ->
            val member = row[McpOAuthFlows.memberId]
            McpOAuthFlow(id, member, McpOAuthKey(row[McpOAuthFlows.teamId], row[McpOAuthFlows.variantId], row[McpOAuthFlows.subjectId], row[McpOAuthFlows.assignedAt]),
                decodeOrigin(row[McpOAuthFlows.origin]) ?: return@let null, row[McpOAuthFlows.issRequired], row[McpOAuthFlows.redirectUri], row[McpOAuthFlows.scope],
                cipher.decrypt(row[McpOAuthFlows.secret], flowContext(id, member)).decodeToString(), row[McpOAuthFlows.browserHash], row[McpOAuthFlows.expiresAt])
        }
    }

    override suspend fun consumeFlow(id: String): Boolean = database.query { McpOAuthFlows.deleteWhere { McpOAuthFlows.id eq id } == 1 }

    override suspend fun saveTokens(key: McpOAuthKey, connectedBy: String?, origin: McpTokenOrigin, tokens: McpOAuthTokens) = database.query {
        lockTeam(key.teamId)
        if (!stands(key, connectedBy)) throw TeamFailure("mcp_oauth_assignment_changed", 409,
            "This MCP server's assignment or your access changed while you were connecting it. Start again from the dashboard.")
        val now = nowMillis()
        val previous = McpOAuthTokenTable.select(McpOAuthTokenTable.tokenVersion).where { tokenRow(key) }.forUpdate().singleOrNull()?.get(McpOAuthTokenTable.tokenVersion) ?: 0
        McpOAuthTokenTable.deleteWhere { tokenRow(key) }
        McpOAuthTokenTable.insert {
            it[variantId] = key.variantId; it[subjectId] = key.subjectId; it[teamId] = key.teamId; it[assignedAt] = key.assignedAt
            it[credential] = encryptTokens(key, tokens.accessToken, tokens.refreshToken); it[McpOAuthTokenTable.origin] = encodeOrigin(origin)
            it[state] = McpConnectionStates.CONNECTED; it[failure] = null; it[scope] = tokens.scope?.takeIf { s -> VariantService.isScope(s) }; it[requiredScope] = null
            it[expiresAt] = tokens.expiresAt; it[refreshable] = tokens.refreshToken != null; it[tokenVersion] = previous + 1
            it[refreshPending] = false; it[refreshStartedAt] = 0; it[McpOAuthTokenTable.connectedBy] = connectedBy; it[connectedAt] = now; it[refreshedAt] = now
        }
        // A service account's automatic fetch is not a person's act: only connections someone made are journaled.
        if (connectedBy != null) audit(key.teamId, connectedBy, "mcp.oauth.connected", key.variantId, key.subjectId.ifEmpty { null })
        Unit
    }

    /**
     * Whether tokens for [key] may be stored now: a PER_MEMBER assignment still made at [McpOAuthKey.assignedAt] for an
     * eligible member who is connecting it themselves; a personal server's owner; a SHARED team variant's administrator.
     */
    private fun JdbcTransaction.stands(key: McpOAuthKey, connectedBy: String?): Boolean {
        val variant = Variants.select(Variants.binding, Variants.ownerId, Variants.oauth).where { (Variants.id eq key.variantId) and (Variants.teamId eq key.teamId) }
            .singleOrNull() ?: return false
        if (variant[Variants.oauth] == null) return false
        fun eligible(member: String, admin: Boolean) = Members.selectAll().where { (Members.id eq member) and (Members.teamId eq key.teamId) }.singleOrNull()
            ?.let { !it[Members.disabled] && !it[Members.mustChangePassword] && (!admin || readMemberRole(it).isAdministrator) } == true
        if (key.subjectId.isNotEmpty()) {
            if (variant[Variants.binding] != VariantBinding.PER_MEMBER.name || (connectedBy != null && connectedBy != key.subjectId)) return false
            return !VariantAssignments.select(VariantAssignments.memberId).where {
                (VariantAssignments.memberId eq key.subjectId) and (VariantAssignments.variantId eq key.variantId) and (VariantAssignments.assignedAt eq key.assignedAt)
            }.empty() && eligible(key.subjectId, admin = false)
        }
        if (variant[Variants.binding] != VariantBinding.SHARED.name) return false
        val owner = variant[Variants.ownerId].ifEmpty { null }
        return when {
            connectedBy == null -> true // The gateway's client credentials fetch: the variant itself is the authority.
            owner != null -> connectedBy == owner && eligible(owner, admin = false)
            else -> eligible(connectedBy, admin = true)
        }
    }

    override suspend fun connections(teamId: String, keys: Collection<McpOAuthKey>): Map<Pair<String, String>, McpConnection> {
        if (keys.isEmpty()) return emptyMap()
        val wanted = keys.associateBy { it.variantId to it.subjectId }
        return database.query {
            McpOAuthTokenTable.selectAll().where {
                (McpOAuthTokenTable.variantId inList wanted.keys.map { it.first }.distinct()) and (McpOAuthTokenTable.subjectId inList wanted.keys.map { it.second }.distinct()) and
                    (McpOAuthTokenTable.teamId eq teamId)
            }.mapNotNull { row ->
                val key = wanted[row[McpOAuthTokenTable.variantId] to row[McpOAuthTokenTable.subjectId]] ?: return@mapNotNull null
                // Tokens of an earlier assignment are another assignment's: absent for this one.
                if (row[McpOAuthTokenTable.assignedAt] != key.assignedAt) return@mapNotNull null
                connection(row)
            }.associateBy { it.variantId to it.subjectId }
        }
    }

    override suspend fun teamConnections(teamId: String): List<McpConnection> = database.query {
        McpOAuthTokenTable.selectAll().where { McpOAuthTokenTable.teamId eq teamId }.limit(TEAM_LIMIT).map(::connection)
    }

    override suspend fun claim(key: McpOAuthKey, refetchable: Boolean, validUntil: Long, usableUntil: Long, staleAfterMillis: Long, rejected: String?): McpTokenClaim = database.query {
        val row = McpOAuthTokenTable.selectAll().where { tokenRow(key) and (McpOAuthTokenTable.teamId eq key.teamId) }.forUpdate().singleOrNull()
        if (row == null || row[McpOAuthTokenTable.assignedAt] != key.assignedAt) return@query McpTokenClaim.NotConnected
        if (row[McpOAuthTokenTable.state] != McpConnectionStates.CONNECTED) return@query McpTokenClaim.Unusable(row[McpOAuthTokenTable.state])
        val origin = decodeOrigin(row[McpOAuthTokenTable.origin])
        val tokens = try { decryptTokens(key, row[McpOAuthTokenTable.credential]) } catch (_: Exception) { null }
        if (origin == null || tokens == null) {
            endRow(key, row, McpConnectionStates.EXPIRED, "unreadable")
            return@query McpTokenClaim.Unusable(McpConnectionStates.EXPIRED)
        }
        val now = nowMillis()
        val expiresAt = row[McpOAuthTokenTable.expiresAt]
        val pending = row[McpOAuthTokenTable.refreshPending]
        val fresh = tokens.accessToken != rejected
        if (pending && row[McpOAuthTokenTable.refreshStartedAt] + staleAfterMillis > now)
            return@query if (fresh && (expiresAt == null || expiresAt > usableUntil)) McpTokenClaim.Ready(tokens.accessToken, origin) else McpTokenClaim.Wait
        // Another replica replaced the token the upstream refused: use the new one.
        if (rejected != null && fresh) return@query McpTokenClaim.Ready(tokens.accessToken, origin)
        if (rejected == null && (expiresAt == null || expiresAt > validUntil)) {
            if (pending) McpOAuthTokenTable.update({ tokenRow(key) }) { it[refreshPending] = false }
            return@query McpTokenClaim.Ready(tokens.accessToken, origin)
        }
        val refreshToken = tokens.refreshToken
        if (refreshToken == null && !refetchable) {
            // Nothing to refresh with: use the access token while it lasts, then someone connects again.
            if (rejected == null && expiresAt != null && expiresAt > usableUntil) return@query McpTokenClaim.Ready(tokens.accessToken, origin)
            endRow(key, row, McpConnectionStates.EXPIRED, "no_refresh_token")
            return@query McpTokenClaim.Unusable(McpConnectionStates.EXPIRED)
        }
        // Committed before the authorization server is called: a second replica waits instead of spending the same refresh token.
        McpOAuthTokenTable.update({ tokenRow(key) }) { it[refreshPending] = true; it[refreshStartedAt] = now }
        McpTokenClaim.Refresh(tokens.accessToken, refreshToken, origin, row[McpOAuthTokenTable.scope], row[McpOAuthTokenTable.tokenVersion], now)
    }

    override suspend fun completeRefresh(key: McpOAuthKey, claim: McpTokenClaim.Refresh, tokens: McpOAuthTokens): Boolean = database.query {
        // A refresh without a new refresh token keeps the current one (RFC 6749 6).
        val refreshToken = tokens.refreshToken ?: claim.refreshToken
        val envelope = encryptTokens(key, tokens.accessToken, refreshToken)
        val now = nowMillis()
        McpOAuthTokenTable.update({ owned(key, claim) }) {
            it[credential] = envelope; it[expiresAt] = tokens.expiresAt; it[scope] = (tokens.scope ?: claim.scope)?.takeIf { s -> VariantService.isScope(s) }
            it[refreshable] = refreshToken != null; it[tokenVersion] = claim.tokenVersion + 1; it[refreshPending] = false; it[refreshedAt] = now
        } == 1
    }

    override suspend fun abandonRefresh(key: McpOAuthKey, claim: McpTokenClaim.Refresh, state: String?, failure: String?) = database.query {
        val ended = McpOAuthTokenTable.update({ owned(key, claim) }) {
            it[refreshPending] = false
            if (state != null) { it[McpOAuthTokenTable.state] = state; it[McpOAuthTokenTable.failure] = failure }
        }
        if (state != null && ended == 1) reconnectRequired(key, null, failure ?: state)
    }

    override suspend fun end(key: McpOAuthKey, state: String, failure: String) = database.query {
        val row = McpOAuthTokenTable.selectAll().where { tokenRow(key) and (McpOAuthTokenTable.teamId eq key.teamId) }.forUpdate().singleOrNull()
        if (row != null && row[McpOAuthTokenTable.assignedAt] == key.assignedAt && row[McpOAuthTokenTable.state] == McpConnectionStates.CONNECTED) endRow(key, row, state, failure)
    }

    override suspend fun requireScope(key: McpOAuthKey, scope: String) = database.query {
        val row = McpOAuthTokenTable.select(McpOAuthTokenTable.requiredScope, McpOAuthTokenTable.assignedAt).where { tokenRow(key) and (McpOAuthTokenTable.teamId eq key.teamId) }.forUpdate().singleOrNull()
        if (row == null || row[McpOAuthTokenTable.assignedAt] != key.assignedAt) return@query
        val union = (listOfNotNull(row[McpOAuthTokenTable.requiredScope]) + scope).flatMap { it.split(' ') }.filter { it.isNotEmpty() }.distinct().joinToString(" ")
        if (VariantService.isScope(union)) McpOAuthTokenTable.update({ tokenRow(key) }) { it[requiredScope] = union }
    }

    override suspend fun remove(key: McpOAuthKey, actor: Principal): McpRevocable? = database.query {
        lockTeam(key.teamId); requireCurrent(this, actor)
        McpOAuthFlows.deleteWhere { (McpOAuthFlows.variantId eq key.variantId) and (McpOAuthFlows.subjectId eq key.subjectId) }
        val row = McpOAuthTokenTable.selectAll().where { tokenRow(key) and (McpOAuthTokenTable.teamId eq key.teamId) }.forUpdate().singleOrNull() ?: return@query null
        McpOAuthTokenTable.deleteWhere { tokenRow(key) }
        audit(key.teamId, actor.member.id, "mcp.oauth.disconnected", key.variantId, key.subjectId.ifEmpty { null }, actor.tokenId)
        val origin = decodeOrigin(row[McpOAuthTokenTable.origin]) ?: return@query null
        val tokens = try { decryptTokens(key, row[McpOAuthTokenTable.credential]) } catch (_: Exception) { null } ?: return@query null
        McpRevocable(origin, tokens.accessToken, tokens.refreshToken)
    }

    override suspend fun maintain() = database.query {
        McpOAuthFlows.deleteWhere { McpOAuthFlows.expiresAt lessEq nowMillis() }
        Unit
    }

    private fun JdbcTransaction.endRow(key: McpOAuthKey, row: ResultRow, state: String, failure: String) {
        McpOAuthTokenTable.update({ tokenRow(key) }) { it[McpOAuthTokenTable.state] = state; it[McpOAuthTokenTable.failure] = failure; it[refreshPending] = false }
        reconnectRequired(key, row[McpOAuthTokenTable.connectedBy], failure)
    }

    /**
     * Journals the end of a connection nobody asked for: from here the server answers with an authorization error until
     * someone connects it again, so the journal says when and why. Never a token.
     */
    private fun JdbcTransaction.reconnectRequired(key: McpOAuthKey, connectedBy: String?, reason: String) {
        val actor = key.subjectId.ifEmpty { connectedBy ?: McpOAuthTokenTable.select(McpOAuthTokenTable.connectedBy).where { tokenRow(key) }.singleOrNull()?.get(McpOAuthTokenTable.connectedBy) } ?: return
        audit(key.teamId, actor, "mcp.oauth.reconnect_required", key.variantId, key.subjectId.ifEmpty { null },
            details = """{"reason":"${MCP_REASON.find(reason)?.value ?: "error"}"}""")
    }

    private fun tokenRow(key: McpOAuthKey) = (McpOAuthTokenTable.variantId eq key.variantId) and (McpOAuthTokenTable.subjectId eq key.subjectId)
    /** Only the current refresh owner writes: a replica that was taken over (new start time) or a reconnection (new version) is fenced. */
    private fun owned(key: McpOAuthKey, claim: McpTokenClaim.Refresh) = tokenRow(key) and (McpOAuthTokenTable.teamId eq key.teamId) and
        (McpOAuthTokenTable.assignedAt eq key.assignedAt) and (McpOAuthTokenTable.tokenVersion eq claim.tokenVersion) and
        (McpOAuthTokenTable.refreshPending eq true) and (McpOAuthTokenTable.refreshStartedAt eq claim.startedAt)

    private fun connection(row: ResultRow) = McpConnection(
        row[McpOAuthTokenTable.variantId], row[McpOAuthTokenTable.subjectId], row[McpOAuthTokenTable.state], row[McpOAuthTokenTable.failure], row[McpOAuthTokenTable.scope],
        row[McpOAuthTokenTable.requiredScope], row[McpOAuthTokenTable.expiresAt], row[McpOAuthTokenTable.refreshable], row[McpOAuthTokenTable.connectedAt], row[McpOAuthTokenTable.assignedAt],
    )

    private fun encryptTokens(key: McpOAuthKey, access: String, refresh: String?) =
        cipher.encrypt(Json.encodeToString(StoredMcpTokens(access, refresh)).encodeToByteArray(), tokenContext(key))
    private fun decryptTokens(key: McpOAuthKey, envelope: String) =
        Json.decodeFromString<StoredMcpTokens>(cipher.decrypt(envelope, tokenContext(key)).decodeToString())
    private fun encodeOrigin(origin: McpTokenOrigin) = Json.encodeToString(StoredOrigin(origin.issuer, origin.clientId, origin.registration.wire, origin.clientAuth.wire,
        origin.tokenEndpoint, origin.revocationEndpoint, origin.resource))
    private fun decodeOrigin(value: String): McpTokenOrigin? = try {
        val stored = Json.decodeFromString<StoredOrigin>(value)
        val registration = McpClientRegistration.of(stored.registration)
        val auth = McpClientAuth.entries.find { it.wire == stored.clientAuth }
        if (registration == null || auth == null) null
        else McpTokenOrigin(stored.issuer, stored.clientId, registration, auth, stored.tokenEndpoint, stored.revocationEndpoint, stored.resource)
    } catch (_: SerializationException) { null } catch (_: IllegalArgumentException) { null }

    private fun tokenContext(key: McpOAuthKey) = "mcp-oauth-token:${key.teamId}:${key.variantId}:${key.subjectId}"
    private fun clientContext(teamId: String, variantId: String) = "mcp-oauth-client:$teamId:$variantId"
    private fun flowContext(id: String, memberId: String) = "mcp-oauth-flow:$id:$memberId"

    private companion object {
        const val TEAM_LIMIT = 5_000
        val MCP_REASON = Regex("^[a-z_]{1,64}$")
    }
}

@Serializable
private class StoredOAuthSettings(val grant: String, val clientId: String? = null, val scope: String? = null, val tokenEndpoint: String? = null, val clientAuth: String? = null)
@Serializable
private class StoredMcpTokens(val accessToken: String, val refreshToken: String? = null)
@Serializable
private class StoredOrigin(
    val issuer: String? = null, val clientId: String, val registration: String, val clientAuth: String,
    val tokenEndpoint: String, val revocationEndpoint: String? = null, val resource: String,
)
