package me.nathanfallet.teamcode.api.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Variant metadata. Secret values are write-only: responses only say whether a shared secret is stored. For an MCP
 * variant, `transport` is `http` (reached at `endpoint`) or `stdio` (a hosted command: `launcher`, `package` and `args`,
 * with its visible environment variables in `config`). Environment variants have no transport.
 */
@Serializable
data class VariantView(
    val id: String, val kind: String, val target: String, val name: String, val binding: String, val version: Int,
    val endpoint: String? = null, val config: Map<String, String> = emptyMap(), val hasSharedSecret: Boolean,
    val createdAt: Long, val updatedAt: Long,
    val transport: String? = null, val launcher: String? = null, @SerialName("package") val pkg: String? = null, val args: List<String> = emptyList(),
    /** The member who owns a personal variant, which is assigned to them alone; null for a team variant. */
    val ownerId: String? = null,
    /** An HTTPS MCP server reached with OAuth (`mcp.oauth.v1`); its client secret is write-only, like any secret. */
    val oauth: McpOAuthView? = null,
    val hasClientSecret: Boolean = false,
    /**
     * For a SHARED OAuth variant, its connection state: `connected`, `needs_authorization`, `expired` or `failed` (an
     * open list). PER_MEMBER connections are on each assignment.
     */
    val connection: String? = null,
)

/**
 * How an HTTPS MCP variant obtains OAuth tokens (docs/mcp-oauth.md). `grant` is `authorization_code` (people sign in
 * from the dashboard) or `client_credentials` (a service account, SHARED only, with `clientId` and the variant's
 * `secret` as client secret). `clientId` is optional for `authorization_code`; `scope` overrides the scopes the server
 * advertises; `tokenEndpoint` (client credentials only) skips discovery; `clientAuth` is `client_secret_basic`,
 * `client_secret_post` or `none`. Fixed at creation.
 */
@Serializable
data class McpOAuthView(
    val grant: String, val clientId: String? = null, val scope: String? = null, val tokenEndpoint: String? = null, val clientAuth: String? = null,
)

/**
 * `kind` is ENV or MCP; `binding` is SHARED or PER_MEMBER. `secret` is the shared value or MCP credential.
 * A hosted MCP command (`transport` `stdio`) names its `launcher` (`npm` or `pypi`), its `package` at one exact version
 * and its `args`; `config` then holds visible environment variables and `secretVariables` the encrypted ones, which an
 * argument can use as `${NAME}`. Transport, command and visible variables cannot change later.
 */
@Serializable
class CreateVariantRequest(
    val kind: String, val target: String, val name: String, val binding: String = "SHARED",
    val endpoint: String? = null, val config: Map<String, String> = emptyMap(), val secret: String? = null,
    val transport: String = "http", val launcher: String? = null, @SerialName("package") val pkg: String? = null,
    val args: List<String> = emptyList(), val secretVariables: Map<String, String>? = null,
    /** OAuth for an HTTPS MCP server; `secret` is then the client secret, never sent to the MCP server. */
    val oauth: McpOAuthView? = null,
) {
    override fun toString() = "CreateVariantRequest(kind=$kind, target=$target, name=$name, binding=$binding, transport=$transport, secret=[REDACTED])"
}

/**
 * Replaces name and configuration. A null `secret` keeps the stored one unless `clearSecret`. The endpoint is immutable,
 * and so are a hosted command and its visible variables (send `config` unchanged). `secretVariables` replaces all of a
 * hosted command's secret variables at once.
 */
@Serializable
class UpdateVariantRequest(
    val expectedVersion: Int, val name: String, val config: Map<String, String> = emptyMap(),
    val secret: String? = null, val clearSecret: Boolean = false, val secretVariables: Map<String, String>? = null,
) {
    override fun toString() = "UpdateVariantRequest(expectedVersion=$expectedVersion, name=$name, secret=[REDACTED])"
}

/**
 * `memberSecret` is required for a PER_MEMBER variant and refused for a SHARED one. For a hosted command, send the
 * member's secret variables in `memberSecretVariables` instead.
 */
@Serializable
class AssignVariantRequest(val variantId: String, val memberSecret: String? = null, val memberSecretVariables: Map<String, String>? = null) {
    override fun toString() = "AssignVariantRequest(variantId=$variantId, memberSecret=[REDACTED])"
}

@Serializable
data class VariantTargetView(val kind: String, val target: String)

@Serializable
data class VariantAssignmentView(
    val kind: String, val target: String, val variantId: String, val variantName: String,
    val version: Int, val source: String, val hasMemberSecret: Boolean, val assignedAt: Long,
    /** For a PER_MEMBER OAuth variant, the member's connection state (see [VariantView.connection]). */
    val connection: String? = null,
)

@Serializable
data class MemberVariantAssignmentsView(
    val memberId: String, val username: String, val disabled: Boolean,
    val assignments: List<VariantAssignmentView>, val exclusions: List<VariantTargetView>,
)

@Serializable
data class BulkAssignmentResponse(val assigned: Int, val keptDirect: Int, val excluded: Int)

/**
 * The environment variables a member is assigned through `ENV` variants, with their values: the caller's own
 * (`GET /api/v1/environment`) or a cloud session owner's for its runner. [unavailable] names assigned variables whose
 * value cannot be read right now. Holds secrets: never log, persist or echo it.
 */
@Serializable
class EnvironmentVariablesView(
    val variables: Map<String, String> = emptyMap(), val unavailable: List<String> = emptyList(),
    /** A cloud session's wait secrets (docs/waits.md) by variable name (`TEAMCODE_WAIT_…`); only the runner's route fills it. */
    val secrets: Map<String, String> = emptyMap(),
    /** The names in [secrets] the server deleted when it served them: the runner keeps those for the rest of the turn. */
    val oneTime: List<String> = emptyList(),
) {
    override fun toString() = "EnvironmentVariablesView(names=${variables.keys.sorted()}, unavailable=$unavailable, secrets=${secrets.keys.sorted()}, oneTime=$oneTime, values=[REDACTED])"
}
