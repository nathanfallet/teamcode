package me.nathanfallet.teamcode.domain.team

/** Narrow permissions for unattended agents; null scopes on a principal mean an interactive login. */
enum class ServiceScope(val wire: String) {
    INFERENCE("inference"), USAGE_READ("usage:read"), GUIDANCE("guidance"),
    /** Use the MCP gateway with the owner's MCP assignments. */
    MCP("mcp"),
    /** Download the owner's effective skills. */
    SKILLS_READ("skills:read"),
    /** Publish skill versions to the catalog; only valid for a key owned by an administrator. */
    SKILLS_PUBLISH("skills:publish"),
    /**
     * With `skills:publish`, also deliver a published skill to all members (`allMembers` at publication). Only valid for
     * a key owned by an administrator. Separate so that a leaked publishing key cannot widen who receives a skill.
     */
    SKILLS_ASSIGN("skills:assign"),
    /**
     * With `skills:publish`, also pin a version (`pin` at publication, or `PUT /skills/{name}/pin`), which chooses the
     * version delivered to members. Only valid for a key owned by an administrator. Separate so that a leaked publishing
     * key cannot change what members' agents receive unless the administrator who created it chose that (audit L3).
     */
    SKILLS_PIN("skills:pin"),
    /** Download the owner's effective team hooks. */
    HOOKS_READ("hooks:read"),
    /**
     * Publish hook versions to the catalog; only valid for a key owned by an administrator. Unlike `skills:publish`,
     * it never pins: a hook runs code on members' computers, so an interactive administrator approves each version.
     */
    HOOKS_PUBLISH("hooks:publish"),
    /** Read the owner's cloud sessions, transcripts, inputs and transfers, and the profiles the owner can use. */
    CLOUD_READ("cloud:read"),
    /** Everything in `cloud:read`, plus creating and managing the owner's cloud sessions, messages, attachments and transfers. */
    CLOUD_WRITE("cloud:write"),
    /**
     * Everything in `cloud:write` with the cloud rights of an administrator over the team's sessions and transfers,
     * including `TeamCode-On-Behalf-Of`. Only valid for a key owned by an administrator; clusters, profiles, settings
     * and the access policy stay interactive.
     */
    ADMIN_CLOUD("admin:cloud"),
    /**
     * Read-only operational view of the whole team, as an interactive administrator sees it: every member's agent
     * launches, capacity and usage, pool accounts and quota windows, MCP usage, and every member's cloud sessions,
     * transcripts and transfers. Includes `usage:read` and `cloud:read` but no write of any kind and no
     * `TeamCode-On-Behalf-Of`. Only valid for a key owned by an administrator.
     */
    TEAM_READ("team:read"),
    /** List and read the artifacts the owner can see. */
    ARTIFACTS_READ("artifacts:read"),
    /** Everything in `artifacts:read`, plus publishing versions and inviting members; never making public or deleting. */
    ARTIFACTS_WRITE("artifacts:write"),
    /**
     * Ask, read and withdraw the waits of the one cloud session an execution credential was issued for (never answer
     * them). Held by `tcex_` credentials only: the scope means nothing without the session the credential is bound to,
     * so a service key that carries it is refused wherever it is used (docs/waits.md). Not offered when creating a key.
     */
    WAITS_SESSION("waits:session"),
    /**
     * Deliver the output of the workflow step running in the one cloud session an execution credential was issued for, and
     * nothing else. Held by `tcex_` credentials only, exactly like [WAITS_SESSION]: a service key that carries it is refused
     * wherever it is used (docs/workflows.md). Not offered when creating a key.
     */
    WORKFLOW_SESSION("workflow:session"),
    /**
     * Read and keep the todo of the one cloud session an execution credential was issued for (create it, add, start and note
     * items, record the outcome of a check, ask to drop an item), and nothing else. Held by `tcex_` credentials only, exactly
     * like [WAITS_SESSION]: a service key that carries it is refused wherever it is used (docs/todos.md). Not offered when
     * creating a key.
     */
    TODO_SESSION("todo:session"),
    /**
     * Read the team's session directory and write to another session of the team as the one cloud session an execution
     * credential was issued for (docs/cloud-sessions.md, "Messages between sessions"), and nothing else. Held by `tcex_`
     * credentials only, exactly like [WAITS_SESSION]: a service key that carries it is refused wherever it is used. Not offered
     * when creating a key.
     */
    SESSIONS_SESSION("sessions:session"),
    /**
     * Read and write the owner's memory: the team's entries and the owner's own personal entries (docs/memory.md). Held by
     * execution credentials of the owner's sessions, and offered on a member's own key. An agent writes personal entries only.
     */
    MEMORY("memory"),
}
enum class CredentialAction { DISCOVERY, IDENTITY, LOGOUT, INFERENCE, USAGE_READ, GUIDANCE, SKILLS_READ, SKILLS_PUBLISH, HOOKS_READ, HOOKS_PUBLISH, MCP, CLOUD_READ, CLOUD_WRITE, WAITS_READ, WAITS_WRITE, WORKFLOW_DELIVER, TODO_READ, TODO_WRITE, SESSIONS_READ, SESSIONS_WRITE, TEAM_READ, TEAM_DIRECTORY, ARTIFACTS_READ, ARTIFACTS_WRITE, MEMORY, INTERACTIVE }

fun Principal.requireInteractive() {
    if (serviceScopes != null) throw TeamFailure("credential_scope", 403, "Sign in with an interactive account for this operation.")
}
fun Principal.requireScope(scope: ServiceScope) {
    requireReady()
    if (serviceScopes != null && scope !in serviceScopes) throw TeamFailure("credential_scope", 403, "This service key does not grant ${scope.wire} access.")
}
/** Usage reads: an interactive login, or a key with `usage:read` or `team:read` (which reads the owner's own figures too). */
fun Principal.requireUsageRead() {
    requireReady()
    if (serviceScopes != null && serviceScopes.none { it == ServiceScope.USAGE_READ || it == ServiceScope.TEAM_READ })
        throw TeamFailure("credential_scope", 403, "This service key does not grant usage:read access.")
}
/**
 * Read access to the whole team's operational data: an interactive administrator, or an administrator's key with
 * `team:read`. A `usage:read` key acts as its owner alone, even when the owner is an administrator. This never grants a
 * write: administration (`requireAdmin`) stays interactive.
 */
val Principal.canReadTeam: Boolean
    get() = member.role.isAdministrator && (serviceScopes == null || ServiceScope.TEAM_READ in serviceScopes)
fun Principal.requireTeamRead() {
    requireReady()
    // A key without the scope is a scope problem whoever owns it, as it was under requireAdmin.
    if (serviceScopes != null && ServiceScope.TEAM_READ !in serviceScopes) throw TeamFailure("credential_scope", 403, "This service key does not grant team:read access.")
    if (!canReadTeam) throw TeamFailure("forbidden", 403, "Administrator access is required.")
}
/**
 * The team's member directory (`GET /cloud/transfer-recipients`) for an unattended client: a key with `team:read` or
 * `admin:cloud`, both of which only an administrator's key can hold. Read-only; the service rechecks the owner's role.
 */
fun Principal.requireTeamDirectory() {
    requireReady()
    if (serviceScopes != null && serviceScopes.none { it == ServiceScope.TEAM_READ || it == ServiceScope.ADMIN_CLOUD })
        throw TeamFailure("credential_scope", 403, "This service key does not grant team:read or admin:cloud access.")
}
/** Cloud reads: an interactive login, or a key with `cloud:read`, `cloud:write`, `admin:cloud` or `team:read`. */
fun Principal.requireCloudRead() {
    requireReady()
    if (serviceScopes != null && serviceScopes.none { it == ServiceScope.CLOUD_READ || it == ServiceScope.CLOUD_WRITE || it == ServiceScope.ADMIN_CLOUD || it == ServiceScope.TEAM_READ })
        throw TeamFailure("credential_scope", 403, "This service key does not grant cloud:read access.")
}
/** Wait reads: what reads the cloud ([requireCloudRead]), or an execution credential's `waits:session`, which the wait service binds to its session. */
fun Principal.requireWaitRead() {
    requireReady()
    if (serviceScopes != null && ServiceScope.WAITS_SESSION !in serviceScopes) requireCloudRead()
}
/** Wait creation and cancellation: what writes the cloud ([requireCloudWrite]), or `waits:session`. Answering is never open to `waits:session`. */
fun Principal.requireWaitWrite() {
    requireReady()
    if (serviceScopes != null && ServiceScope.WAITS_SESSION !in serviceScopes) requireCloudWrite()
}
/** An execution credential acting only on its own session's waits: it holds `waits:session` and no cloud scope of its own. */
val Principal.waitsSessionOnly: Boolean
    get() = serviceScopes != null && ServiceScope.WAITS_SESSION in serviceScopes &&
        serviceScopes.none { it == ServiceScope.CLOUD_READ || it == ServiceScope.CLOUD_WRITE || it == ServiceScope.ADMIN_CLOUD || it == ServiceScope.TEAM_READ }
/** Delivering into a workflow run by session: what writes the cloud ([requireCloudWrite]), or an execution credential's `workflow:session`, which the run service binds to its session. */
fun Principal.requireWorkflowDeliver() {
    requireReady()
    if (serviceScopes != null && ServiceScope.WORKFLOW_SESSION !in serviceScopes) requireCloudWrite()
}
/** An execution credential acting only on its own session's workflow step: it holds `workflow:session` and no cloud scope of its own. */
val Principal.workflowSessionOnly: Boolean
    get() = serviceScopes != null && ServiceScope.WORKFLOW_SESSION in serviceScopes &&
        serviceScopes.none { it == ServiceScope.CLOUD_READ || it == ServiceScope.CLOUD_WRITE || it == ServiceScope.ADMIN_CLOUD || it == ServiceScope.TEAM_READ }
/** Todo reads: what reads the cloud ([requireCloudRead]), or an execution credential's `todo:session`, which the todo service binds to its session. */
fun Principal.requireTodoRead() {
    requireReady()
    if (serviceScopes != null && ServiceScope.TODO_SESSION !in serviceScopes) requireCloudRead()
}
/** Todo writes: what writes the cloud ([requireCloudWrite]), or `todo:session`. */
fun Principal.requireTodoWrite() {
    requireReady()
    if (serviceScopes != null && ServiceScope.TODO_SESSION !in serviceScopes) requireCloudWrite()
}
/** An execution credential acting only on its own session's todo: it holds `todo:session` and no cloud scope of its own. */
val Principal.todoSessionOnly: Boolean
    get() = serviceScopes != null && ServiceScope.TODO_SESSION in serviceScopes &&
        serviceScopes.none { it == ServiceScope.CLOUD_READ || it == ServiceScope.CLOUD_WRITE || it == ServiceScope.ADMIN_CLOUD || it == ServiceScope.TEAM_READ }
/** The session list route and the team directory: what reads the cloud ([requireCloudRead]), or an execution credential's `sessions:session`. */
fun Principal.requireSessionsRead() {
    requireReady()
    if (serviceScopes != null && ServiceScope.SESSIONS_SESSION !in serviceScopes) requireCloudRead()
}
/** A message to another session: what writes the cloud ([requireCloudWrite]), or `sessions:session`, which the message service binds to its session. */
fun Principal.requireSessionsWrite() {
    requireReady()
    if (serviceScopes != null && ServiceScope.SESSIONS_SESSION !in serviceScopes) requireCloudWrite()
}
/** An execution credential writing only as its own session: it holds `sessions:session` and no cloud scope of its own. */
val Principal.sessionsSessionOnly: Boolean
    get() = serviceScopes != null && ServiceScope.SESSIONS_SESSION in serviceScopes &&
        serviceScopes.none { it == ServiceScope.CLOUD_READ || it == ServiceScope.CLOUD_WRITE || it == ServiceScope.ADMIN_CLOUD || it == ServiceScope.TEAM_READ }
/** Artifact reads: an interactive login, or a key with `artifacts:read`, `artifacts:write` or `team:read`. */
fun Principal.requireArtifactRead() {
    requireReady()
    if (serviceScopes != null && serviceScopes.none { it == ServiceScope.ARTIFACTS_READ || it == ServiceScope.ARTIFACTS_WRITE || it == ServiceScope.TEAM_READ })
        throw TeamFailure("credential_scope", 403, "This service key does not grant artifacts:read access.")
}
/** The memory: an interactive login, or a credential or key with `memory`. */
fun Principal.requireMemory() = requireScope(ServiceScope.MEMORY)

/** Artifact publication and invitations: an interactive login, or a key with `artifacts:write`. */
fun Principal.requireArtifactWrite() = requireScope(ServiceScope.ARTIFACTS_WRITE)
/** Cloud writes: an interactive login, or a key with `cloud:write` or `admin:cloud`. */
fun Principal.requireCloudWrite() {
    requireReady()
    if (serviceScopes != null && serviceScopes.none { it == ServiceScope.CLOUD_WRITE || it == ServiceScope.ADMIN_CLOUD })
        throw TeamFailure("credential_scope", 403, "This service key does not grant cloud:write access.")
}
/**
 * Administrator rights over the team's cloud sessions: an interactive administrator, or an administrator's key with
 * `admin:cloud`. Any other key acts as its owner alone, even when the owner is an administrator.
 */
val Principal.isCloudAdministrator: Boolean
    get() = member.role.isAdministrator && (serviceScopes == null || ServiceScope.ADMIN_CLOUD in serviceScopes)
/** Reading every member's cloud sessions: a cloud administrator, or `team:read`. Writes use [isCloudAdministrator] only. */
val Principal.canReadTeamCloud: Boolean get() = isCloudAdministrator || canReadTeam
fun Principal.requireCloudTeamRead() {
    requireReady()
    if (!canReadTeamCloud) throw TeamFailure("forbidden", 403, "Administrator access to cloud sessions is required.")
}
fun Principal.requireCloudAdministrator() {
    requireReady()
    if (!isCloudAdministrator) throw TeamFailure("forbidden", 403, "Administrator access to cloud sessions is required.")
}
class AuthorizeCredentialUseCase {
    fun check(actor: Principal, action: CredentialAction) {
        if (actor.serviceScopes == null) return
        when (action) {
            CredentialAction.DISCOVERY, CredentialAction.IDENTITY, CredentialAction.LOGOUT -> actor.requireReady()
            CredentialAction.INFERENCE -> actor.requireScope(ServiceScope.INFERENCE)
            CredentialAction.USAGE_READ -> actor.requireUsageRead()
            CredentialAction.TEAM_READ -> actor.requireTeamRead()
            CredentialAction.TEAM_DIRECTORY -> actor.requireTeamDirectory()
            CredentialAction.GUIDANCE -> actor.requireScope(ServiceScope.GUIDANCE)
            CredentialAction.SKILLS_READ -> actor.requireScope(ServiceScope.SKILLS_READ)
            CredentialAction.SKILLS_PUBLISH -> actor.requireScope(ServiceScope.SKILLS_PUBLISH)
            CredentialAction.HOOKS_READ -> actor.requireScope(ServiceScope.HOOKS_READ)
            CredentialAction.HOOKS_PUBLISH -> actor.requireScope(ServiceScope.HOOKS_PUBLISH)
            CredentialAction.MCP -> actor.requireScope(ServiceScope.MCP)
            CredentialAction.CLOUD_READ -> actor.requireCloudRead()
            CredentialAction.CLOUD_WRITE -> actor.requireCloudWrite()
            CredentialAction.WAITS_READ -> actor.requireWaitRead()
            CredentialAction.WAITS_WRITE -> actor.requireWaitWrite()
            CredentialAction.WORKFLOW_DELIVER -> actor.requireWorkflowDeliver()
            CredentialAction.TODO_READ -> actor.requireTodoRead()
            CredentialAction.TODO_WRITE -> actor.requireTodoWrite()
            CredentialAction.SESSIONS_READ -> actor.requireSessionsRead()
            CredentialAction.SESSIONS_WRITE -> actor.requireSessionsWrite()
            CredentialAction.ARTIFACTS_READ -> actor.requireArtifactRead()
            CredentialAction.ARTIFACTS_WRITE -> actor.requireArtifactWrite()
            CredentialAction.MEMORY -> actor.requireMemory()
            CredentialAction.INTERACTIVE -> actor.requireInteractive()
        }
    }
}
/** [createdBy] is the member who created the key (the owner themselves, or an administrator acting for them); null for keys that predate the record. */
data class ServiceKey(val id: String, val memberId: String, val name: String, val scopes: Set<ServiceScope>, val createdAt: Long, val expiresAt: Long, val createdBy: String? = null, val createdByName: String? = null) {
    /** Keys without expiry store [ServiceKeyService.NO_EXPIRY], so every existing `expires_at > now` check keeps working unchanged. */
    val neverExpires get() = expiresAt == ServiceKeyService.NO_EXPIRY
}
class CreatedServiceKey(val metadata: ServiceKey, val accessToken: String) {
    override fun toString() = "CreatedServiceKey(metadata=$metadata, accessToken=[REDACTED])"
}
interface ServiceKeyService {
    suspend fun list(actor: Principal, memberId: String = actor.member.id): List<ServiceKey>
    suspend fun create(actor: Principal, memberId: String, name: String, scopes: Set<ServiceScope>, validDays: Int?): CreatedServiceKey
    suspend fun revoke(actor: Principal, id: String): String
    companion object {
        const val LIMIT = 20L
        /**
         * Scopes only an administrator's key can hold, and only that administrator can give it: an administrator creating
         * a key for another member cannot grant them (audit M4).
         */
        val ADMINISTRATOR_SCOPES = setOf(ServiceScope.SKILLS_PUBLISH, ServiceScope.SKILLS_ASSIGN, ServiceScope.SKILLS_PIN, ServiceScope.HOOKS_PUBLISH, ServiceScope.ADMIN_CLOUD, ServiceScope.TEAM_READ)
        /** Stored expiry of a key that never expires. */
        const val NO_EXPIRY = Long.MAX_VALUE
        /** [validDays] null requests a key without expiry, which only an administrator may create, for themselves or for another member (see [requireNoExpiryAllowed]). */
        fun validate(name: String, scopes: Set<ServiceScope>, validDays: Int?) {
            if (name.length !in 1..120 || name.isBlank() || name.any { it.isISOControl() } || scopes.isEmpty() || (validDays != null && validDays !in 1..90))
                throw TeamFailure("invalid_service_key", 400, "Provide a name, at least one supported scope and a lifetime between 1 and 90 days.")
        }
        /** A key without expiry is created by an administrator (for themselves or a member), never by a member for themselves. */
        fun requireNoExpiryAllowed(validDays: Int?, actorIsAdministrator: Boolean) {
            if (validDays == null && !actorIsAdministrator)
                throw TeamFailure("invalid_service_key", 400, "Only an administrator can create a key without an expiry. Choose a lifetime between 1 and 90 days.")
        }
    }
}
