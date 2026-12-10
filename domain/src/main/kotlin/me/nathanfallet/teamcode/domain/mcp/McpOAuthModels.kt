package me.nathanfallet.teamcode.domain.mcp

import me.nathanfallet.teamcode.domain.team.Principal
import me.nathanfallet.teamcode.domain.variants.McpClientAuth
import me.nathanfallet.teamcode.domain.variants.McpOAuthBinding
import me.nathanfallet.teamcode.domain.variants.McpOAuthGrant

/** The connection states shown for an OAuth MCP server (docs/mcp-oauth.md). An open list: clients show unknown values as is. */
object McpConnectionStates {
    const val CONNECTED = "connected"
    /** Never connected, disconnected, or connected for an assignment that has since changed. */
    const val NEEDS_AUTHORIZATION = "needs_authorization"
    /** The tokens are spent: the refresh token was refused or missing. Someone connects again. */
    const val EXPIRED = "expired"
    /** Client credentials the authorization server refused. An administrator fixes the variant. */
    const val FAILED = "failed"
}

/** Tokens from a token endpoint. [expiresAt] is absolute (epoch milliseconds), null when the server did not say. */
class McpOAuthTokens(val accessToken: String, val refreshToken: String?, val expiresAt: Long?, val scope: String?) {
    override fun toString() = "McpOAuthTokens([REDACTED], expiresAt=$expiresAt, scope=$scope)"
}

/** What an authorization server's metadata says (RFC 8414 / OpenID Connect discovery), validated by the adapter. */
data class McpAuthorizationServer(
    val issuer: String, val authorizationEndpoint: String?, val tokenEndpoint: String, val registrationEndpoint: String?,
    val revocationEndpoint: String?, val scopesSupported: List<String>, val codeChallengeMethods: List<String>,
    val tokenAuthMethods: List<String>, val clientIdMetadataDocumentSupported: Boolean, val issParameterSupported: Boolean,
)

/**
 * The result of discovery for one MCP endpoint (RFC 9728 then RFC 8414): the [resource] to name in every request,
 * the scopes the server's challenge asked for, those its metadata lists, and its authorization server.
 */
data class McpResourceDiscovery(val resource: String, val challengeScope: String?, val scopesSupported: List<String>, val server: McpAuthorizationServer)

/** How a client identity was obtained, stored with the tokens it obtained. */
enum class McpClientRegistration(val wire: String) {
    /** The administrator's client ID (and secret) on the variant. */
    PRESET("preset"),
    /** TeamCode's client ID metadata document: the client ID is its URL. */
    METADATA("metadata"),
    /** Dynamic client registration (RFC 7591), kept per variant and issuer. */
    DYNAMIC("dynamic");
    companion object { fun of(wire: String) = entries.find { it.wire == wire } }
}

/** A client identity with an authorization server. [secret] is null for a public client. */
class McpOAuthClient(val clientId: String, val secret: String?, val auth: McpClientAuth, val registration: McpClientRegistration) {
    override fun toString() = "McpOAuthClient($clientId, ${registration.wire}, ${auth.wire}, secret=${if (secret == null) "none" else "[REDACTED]"})"
}

/** A client registered dynamically, bound to the issuer that registered it. */
class McpRegisteredClient(val issuer: String, val client: McpOAuthClient)

/** A token endpoint's answer: tokens, or a definitive refusal with its OAuth `error` code (never its description). */
sealed interface McpTokenResult {
    class Issued(val tokens: McpOAuthTokens) : McpTokenResult
    class Rejected(val error: String) : McpTokenResult
}

/** The Bearer challenge of an upstream refusal: its status (401 or 403), `error` and `scope` parameters. */
data class McpBearerChallenge(val status: Int, val error: String?, val scope: String?, val resourceMetadata: String?)

/**
 * The OAuth side of the network: discovery, registration, token, revocation. Every URL goes through the gateway's
 * HTTPS and public-address checks, answers are bounded, and no response body ever reaches an error message.
 */
interface McpOAuthPort {
    /** @throws me.nathanfallet.teamcode.domain.team.TeamFailure `mcp_oauth_discovery` (502) when the server cannot be discovered. */
    suspend fun discover(endpoint: String): McpResourceDiscovery
    /** Dynamic client registration (RFC 7591) with [redirectUri] as the only redirect URI. */
    suspend fun register(server: McpAuthorizationServer, redirectUri: String, clientName: String): McpOAuthClient
    /** Throws when the token endpoint could not answer; [McpTokenResult.Rejected] only for an OAuth error answer. */
    suspend fun token(tokenEndpoint: String, client: McpOAuthClient, parameters: Map<String, String>): McpTokenResult
    /** RFC 7009, best effort: never throws for the server's answer. */
    suspend fun revoke(revocationEndpoint: String, client: McpOAuthClient, token: String, hint: String)
}

/**
 * Whose tokens: a variant and a subject (the member for PER_MEMBER, empty for SHARED). [assignedAt] is the PER_MEMBER
 * assignment the tokens belong to (0 for SHARED): tokens of an earlier assignment are never used.
 */
data class McpOAuthKey(val teamId: String, val variantId: String, val subjectId: String, val assignedAt: Long)

val McpOAuthBinding.key get() = McpOAuthKey(teamId, variantId, subjectId, assignedAt)

/** Where tokens came from, stored with them so a refresh goes to the same issuer, endpoint and client. */
data class McpTokenOrigin(
    val issuer: String?, val clientId: String, val registration: McpClientRegistration, val clientAuth: McpClientAuth,
    val tokenEndpoint: String, val revocationEndpoint: String?, val resource: String,
)

/** A pending authorization: what the callback needs to finish it. Only the SHA-256 of `state` is its [id]. */
class McpOAuthFlow(
    val id: String, val memberId: String, val key: McpOAuthKey, val origin: McpTokenOrigin, val issRequired: Boolean,
    val redirectUri: String, val scope: String?, val verifier: String, val browserHash: String, val expiresAt: Long,
) {
    override fun toString() = "McpOAuthFlow(${key.variantId}, subject=${key.subjectId}, [REDACTED])"
}

/** The connection metadata of one variant and subject: never a token. */
data class McpConnection(
    val variantId: String, val subjectId: String, val state: String, val failure: String?, val scope: String?,
    val requiredScope: String?, val expiresAt: Long?, val refreshable: Boolean, val connectedAt: Long, val assignedAt: Long,
)

/** The current token of a connection, or the right to refresh it (see [McpOAuthStore.claim]). */
sealed interface McpTokenClaim {
    data object NotConnected : McpTokenClaim
    /** Stored, but no longer usable: [state] is expired or failed. */
    class Unusable(val state: String) : McpTokenClaim
    /** Another replica is refreshing; ask again shortly. */
    data object Wait : McpTokenClaim
    class Ready(val accessToken: String, val origin: McpTokenOrigin) : McpTokenClaim {
        override fun toString() = "Ready([REDACTED])"
    }
    /** This caller owns the refresh; [startedAt] and [tokenVersion] fence its write. */
    class Refresh(val accessToken: String, val refreshToken: String?, val origin: McpTokenOrigin, val scope: String?, val tokenVersion: Int, val startedAt: Long) : McpTokenClaim {
        override fun toString() = "Refresh([REDACTED])"
    }
}

/** The OAuth setup of a variant, for connecting it outside a member's resolution (an administrator's SHARED variant). */
data class McpOAuthVariant(val binding: McpOAuthBinding, val variantName: String)

/** Tokens to revoke at the authorization server after a disconnection. */
class McpRevocable(val origin: McpTokenOrigin, val accessToken: String, val refreshToken: String?) {
    override fun toString() = "McpRevocable([REDACTED])"
}

/**
 * Persistence of OAuth clients, pending flows and tokens. Tokens, secrets and verifiers are encrypted at rest and bound
 * to their row; reads are by primary key, except the dashboard's bounded team read.
 */
interface McpOAuthStore {
    suspend fun now(): Long
    /** Checks the caller's credential, role and member state against the shared database. */
    suspend fun revalidate(actor: Principal)
    /** A SHARED team variant with OAuth, for an administrator; null when there is none. */
    suspend fun sharedVariant(teamId: String, variantId: String): McpOAuthVariant?
    /** Every SHARED team variant with OAuth, for the dashboard (bounded). */
    suspend fun sharedVariants(teamId: String): List<McpOAuthVariant>
    /** The administrator's client secret of an OAuth variant, decrypted; null without one. */
    suspend fun clientSecret(teamId: String, variantId: String): String?
    suspend fun registeredClient(teamId: String, variantId: String): McpRegisteredClient?
    /** Replaces the variant's client: one per variant, bound to [issuer]. */
    suspend fun saveRegisteredClient(teamId: String, variantId: String, issuer: String, client: McpOAuthClient)
    /** Drops a registered client the authorization server no longer accepts, so the next connection registers again. */
    suspend fun forgetRegisteredClient(teamId: String, variantId: String)

    /** Replaces the member's pending flow for this variant and purges the team's expired ones; revalidates the actor. */
    suspend fun startFlow(actor: Principal, flow: McpOAuthFlow)
    suspend fun flow(id: String): McpOAuthFlow?
    /** Deletes the flow; false when another request already consumed it. */
    suspend fun consumeFlow(id: String): Boolean

    /**
     * Stores the tokens of [binding] under the team lock, replacing earlier ones, if it still stands: a PER_MEMBER
     * assignment with the same assignment time, an eligible member, and for a SHARED team variant an administrator
     * [connectedBy] (the owner, for a personal one). Journals `mcp.oauth.connected`.
     * @throws me.nathanfallet.teamcode.domain.team.TeamFailure `mcp_oauth_assignment_changed` (409) otherwise.
     */
    suspend fun saveTokens(key: McpOAuthKey, connectedBy: String?, origin: McpTokenOrigin, tokens: McpOAuthTokens)
    /** Connection metadata of these variants and subjects, in one read; a PER_MEMBER row of another assignment is absent. */
    suspend fun connections(teamId: String, keys: Collection<McpOAuthKey>): Map<Pair<String, String>, McpConnection>
    /** Every stored connection of the team (bounded), for the administrators' views. */
    suspend fun teamConnections(teamId: String): List<McpConnection>

    /**
     * The token when it stays valid past [validUntil]; otherwise the right to refresh it, committed before the
     * authorization server is called so two replicas never spend the same refresh token. An owner silent for
     * [staleAfterMillis] is taken over. While another caller refreshes, a token valid past [usableUntil] is returned.
     * With [rejected], the upstream refused that token: a different stored token is returned, otherwise a refresh.
     * [refetchable] (client credentials) refreshes without a refresh token: the caller fetches a new token.
     */
    suspend fun claim(key: McpOAuthKey, refetchable: Boolean, validUntil: Long, usableUntil: Long, staleAfterMillis: Long, rejected: String? = null): McpTokenClaim
    /** Saves refreshed tokens if [claim] still owns the refresh. A refresh without a new refresh token keeps the old one. */
    suspend fun completeRefresh(key: McpOAuthKey, claim: McpTokenClaim.Refresh, tokens: McpOAuthTokens): Boolean
    /** Ends an owned refresh: with a [state], the connection ends (journaled `mcp.oauth.reconnect_required`); otherwise the tokens stay for a later try. */
    suspend fun abandonRefresh(key: McpOAuthKey, claim: McpTokenClaim.Refresh, state: String?, failure: String?)
    /** Ends a connection without an owned refresh (a second upstream 401 or a refused client credentials fetch). */
    suspend fun end(key: McpOAuthKey, state: String, failure: String)
    /** Records the scopes a `403 insufficient_scope` asked for, requested at the next connection (step-up). */
    suspend fun requireScope(key: McpOAuthKey, scope: String)
    /** Deletes the connection and returns its tokens for a best-effort revocation. Journals `mcp.oauth.disconnected`. */
    suspend fun remove(key: McpOAuthKey, actor: Principal): McpRevocable?
    /** Purges expired flows. */
    suspend fun maintain()
}

/** The browser leg of an authorization: the URL to send the person to, its host, and the value of the browser-binding cookie. */
class McpAuthorizationStart(val authorizationUrl: String, val host: String, val browserNonce: String) {
    override fun toString() = "McpAuthorizationStart($host, [REDACTED])"
}

/** What a connection attempt produced: a browser leg for a sign-in, or nothing more to do for client credentials. */
sealed interface McpConnectResult {
    class Redirect(val start: McpAuthorizationStart) : McpConnectResult
    data object Connected : McpConnectResult
}

/** One OAuth server as shown on the connections page and in the server list. */
data class McpConnectionStatus(
    val server: String, val variantId: String, val variantName: String, val grant: McpOAuthGrant, val shared: Boolean,
    /** Whether the viewer may connect or disconnect it. */
    val manageable: Boolean, val state: String, val connection: McpConnection?,
    /** Assigned to the viewer (named by [server]); otherwise a SHARED team variant an administrator manages by [variantId]. */
    val assigned: Boolean = true,
)

/** Thrown by the gateway's token source: the server needs someone to connect it. The message names where. */
class McpAuthorizationRequired(message: String) : McpUpstreamFailure(McpOutcome.UPSTREAM_ERROR, message)

/** The gateway's source of upstream OAuth tokens. */
interface McpUpstreamTokens {
    /**
     * The access token to send to [binding]'s server, refreshed first when it expires within a minute.
     * @throws McpAuthorizationRequired when nobody connected it or its tokens are spent.
     * @throws McpUpstreamFailure when the authorization server cannot be reached and no token is left.
     */
    suspend fun token(binding: McpOAuthBinding): String
    /**
     * The upstream refused [token] with [challenge]. On a first 401, returns a refreshed token to retry with once; on a
     * second one ([retried]) or a 403, ends or annotates the connection and throws.
     */
    suspend fun rejected(binding: McpOAuthBinding, token: String, challenge: McpBearerChallenge, retried: Boolean): String
}

/** The authorization grant of a binding, for readability. */
internal val McpOAuthBinding.clientCredentials get() = settings.grant == McpOAuthGrant.CLIENT_CREDENTIALS
