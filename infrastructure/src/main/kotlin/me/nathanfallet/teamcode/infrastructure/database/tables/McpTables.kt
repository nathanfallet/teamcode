package me.nathanfallet.teamcode.infrastructure.database.tables

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table

/** Tool restriction of one MCP variant. A variant without a row exposes every upstream tool. */
object McpToolPolicies : Table("mcp_tool_policies") {
    val variantId = reference("variant_id", Variants.id, onDelete = ReferenceOption.CASCADE)
    val teamId = reference("team_id", Teams.id, onDelete = ReferenceOption.CASCADE).index("mcp_tool_policy_team")
    val mode = varchar("mode", 16)
    val tools = text("tools")
    val updatedAt = long("updated_at")
    override val primaryKey = PrimaryKey(variantId)
}

/**
 * Metadata journal of gateway operations, also used as the shared concurrency and rate ledger: an ACTIVE row holds a
 * slot until it finishes or its lease expires. Never arguments, results or credentials.
 */
object McpCalls : Table("mcp_calls") {
    val id = long("id").autoIncrement()
    val teamId = reference("team_id", Teams.id, onDelete = ReferenceOption.CASCADE)
    val memberId = reference("member_id", Members.id, onDelete = ReferenceOption.CASCADE)
    val server = varchar("server", 64)
    /** Kept without a foreign key so history survives a deleted variant. */
    val variantId = varchar("variant_id", 36).nullable()
    val operation = varchar("operation", 8)
    val tool = varchar("tool", 128).nullable()
    val outcome = varchar("outcome", 16)
    val startedAt = long("started_at")
    val leaseExpiresAt = long("lease_expires_at")
    val durationMillis = long("duration_ms").nullable()
    val responseBytes = long("response_bytes").nullable()
    override val primaryKey = PrimaryKey(id)
    init {
        index("mcp_call_member", false, memberId, server, startedAt)
        index("mcp_call_server", false, teamId, server, startedAt)
        index("mcp_call_team", false, teamId, id)
        index("mcp_call_started", false, startedAt)
    }
}

/**
 * The last state the sweep recorded for the process of each hosted MCP assignment (docs/mcp.md): one row per variant
 * and member, with an empty [memberId] for a SHARED variant's team process. Written only when the state changes, by
 * compare-and-set, so each transition publishes its team event once. No secret, no output.
 */
object McpStdioStates : Table("mcp_stdio_states") {
    val variantId = reference("variant_id", Variants.id, onDelete = ReferenceOption.CASCADE)
    val memberId = varchar("member_id", 36).default("")
    val teamId = reference("team_id", Teams.id, onDelete = ReferenceOption.CASCADE).index("mcp_stdio_state_team")
    val processKey = varchar("process_key", 64)
    val state = varchar("state", 16)
    val failureCode = varchar("failure_code", 32).nullable()
    val changedAt = long("changed_at")
    override val primaryKey = PrimaryKey(variantId, memberId, name = "pk_mcp_stdio_states")
}

/**
 * The OAuth client TeamCode uses with an MCP variant's authorization server (docs/mcp-oauth.md): the administrator's
 * client ID bound to the issuer it was first used with, or a dynamic registration. One row per variant.
 */
object McpOAuthClients : Table("mcp_oauth_clients") {
    val variantId = reference("variant_id", Variants.id, onDelete = ReferenceOption.CASCADE)
    val teamId = reference("team_id", Teams.id, onDelete = ReferenceOption.CASCADE).index("mcp_oauth_client_team")
    val issuer = varchar("issuer", 2048)
    /** `preset` or `dynamic`. */
    val registration = varchar("registration", 16)
    val clientId = varchar("client_id", 2048)
    /** AES-GCM envelope of a registered client's secret, bound to the team and variant; null for a public or preset client. */
    val secret = text("secret").nullable()
    val clientAuth = varchar("client_auth", 24)
    val createdAt = long("created_at")
    override val primaryKey = PrimaryKey(variantId)
}

/**
 * The OAuth tokens of one MCP variant and subject: the member for a PER_MEMBER variant, empty for a SHARED one.
 * [assignedAt] is the PER_MEMBER assignment they were obtained for; the claim fence ([tokenVersion], [refreshPending],
 * [refreshStartedAt]) serializes refreshes across replicas like GitHub links.
 */
object McpOAuthTokenTable : Table("mcp_oauth_tokens") {
    val variantId = reference("variant_id", Variants.id, onDelete = ReferenceOption.CASCADE)
    val subjectId = varchar("subject_id", 36).default("")
    val teamId = reference("team_id", Teams.id, onDelete = ReferenceOption.CASCADE)
    val assignedAt = long("assigned_at")
    /** AES-GCM envelope of the access and refresh tokens, bound to the team, variant and subject. */
    val credential = text("credential")
    /** Where the tokens came from (issuer, client, endpoints, resource) as JSON: never a secret. */
    val origin = text("origin")
    val state = varchar("state", 24)
    val failure = varchar("failure", 64).nullable()
    val scope = varchar("scope", 1024).nullable()
    /** Scopes a `403 insufficient_scope` asked for since the connection, requested at the next one. */
    val requiredScope = varchar("required_scope", 1024).nullable()
    val expiresAt = long("expires_at").nullable()
    val refreshable = bool("refreshable")
    val tokenVersion = integer("token_version")
    val refreshPending = bool("refresh_pending").default(false)
    val refreshStartedAt = long("refresh_started_at").default(0)
    val connectedBy = varchar("connected_by", 36).nullable()
    val connectedAt = long("connected_at")
    val refreshedAt = long("refreshed_at")
    override val primaryKey = PrimaryKey(variantId, subjectId, name = "pk_mcp_oauth_tokens")
    init { index("mcp_oauth_token_team", false, teamId, subjectId) }
}

/** Pending authorizations, single-use and short-lived. [id] is the SHA-256 of `state`, never `state` itself. */
object McpOAuthFlows : Table("mcp_oauth_flows") {
    val id = char("id", 64)
    val teamId = reference("team_id", Teams.id, onDelete = ReferenceOption.CASCADE)
    val memberId = reference("member_id", Members.id, onDelete = ReferenceOption.CASCADE).index("mcp_oauth_flow_member")
    val variantId = reference("variant_id", Variants.id, onDelete = ReferenceOption.CASCADE)
    val subjectId = varchar("subject_id", 36)
    val assignedAt = long("assigned_at")
    /** AES-GCM envelope of the PKCE verifier, bound to the flow and member. */
    val secret = text("secret")
    val origin = text("origin")
    val issRequired = bool("iss_required")
    val redirectUri = varchar("redirect_uri", 2048)
    val scope = varchar("scope", 1024).nullable()
    val browserHash = char("browser_hash", 64)
    val expiresAt = long("expires_at").index("mcp_oauth_flow_expiry")
    val createdAt = long("created_at")
    override val primaryKey = PrimaryKey(id)
}
