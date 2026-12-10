package me.nathanfallet.teamcode.domain.mcp

import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.nathanfallet.teamcode.domain.team.Principal
import me.nathanfallet.teamcode.domain.team.TeamFailure
import me.nathanfallet.teamcode.domain.team.requireAdmin
import me.nathanfallet.teamcode.domain.team.requireInteractive
import me.nathanfallet.teamcode.domain.team.requireReady
import me.nathanfallet.teamcode.domain.variants.McpClientAuth
import me.nathanfallet.teamcode.domain.variants.McpOAuthBinding
import me.nathanfallet.teamcode.domain.variants.ResolveEffectiveVariantsUseCase
import me.nathanfallet.teamcode.domain.variants.VariantService

/**
 * OAuth between the MCP gateway and upstream MCP servers (docs/mcp-oauth.md): members and administrators connect
 * servers from the dashboard (authorization code with PKCE, `state`, `resource` and `iss`), and the gateway asks it for
 * the current token at each operation ([McpUpstreamTokens]), refreshed once and serialized across replicas. Tokens are
 * never returned by any method of this class except to the gateway's upstream client.
 */
class McpOAuthService(
    private val store: McpOAuthStore,
    private val port: McpOAuthPort,
    private val resolve: ResolveEffectiveVariantsUseCase,
    publicOrigin: String,
    private val random: SecureRandom = SecureRandom(),
    private val refreshTimeoutMillis: Long = 10_000,
    private val staleAfterMillis: Long = 30_000,
    private val maxWaitMillis: Long = 10_000,
    /** One line per refresh or fetch the authorization server was asked for: its outcome, never a token or a body. */
    private val log: (String) -> Unit = {},
) : McpUpstreamTokens {
    private val origin = publicOrigin.trimEnd('/')
    /** The redirect URI: registered with authorization servers and sent in every authorization and token request. */
    val callbackUrl = origin + CALLBACK_PATH
    /** Where a member connects their servers; named in every authorization error. */
    val connectionsUrl = origin + CONNECTIONS_PATH
    /** TeamCode's client ID metadata document, which is also its client ID; offered only from an HTTPS public URL. */
    val clientMetadataUrl: String? = (origin + CLIENT_METADATA_PATH).takeIf { origin.startsWith("https://") }

    /**
     * The caller's OAuth servers (their own assignments) and, for an administrator, every SHARED team variant with OAuth,
     * with their states: one resolution and two reads.
     */
    suspend fun statuses(actor: Principal): List<McpConnectionStatus> {
        member(actor)
        val mine = resolve(actor.teamId, actor.member.id).mcpServers.mapNotNull { server -> server.oauth?.let { server.variantName to it } }
        val shared = if (actor.member.role.isAdministrator) store.sharedVariants(actor.teamId) else emptyList()
        val connections = store.connections(actor.teamId, (mine.map { it.second } + shared.map { it.binding }).map { it.key })
        val now = store.now()
        val seen = mine.map { it.second.variantId }.toSet()
        return mine.map { (name, binding) -> status(binding, name, manageable(actor, binding), connections, now) } +
            shared.filter { it.binding.variantId !in seen }.map { status(it.binding, it.variantName, true, connections, now).copy(assigned = false) }
    }

    /** The state of each OAuth server among [bindings], for the gateway's server list (one read). */
    suspend fun states(teamId: String, bindings: List<McpOAuthBinding>): Map<String, String> {
        if (bindings.isEmpty()) return emptyMap()
        val connections = store.connections(teamId, bindings.map { it.key })
        val now = store.now()
        return bindings.associate { it.server to state(it, connections[it.variantId to it.subjectId], now) }
    }

    /**
     * Every stored connection of the team by variant and subject, its [McpConnection.state] the one to show, for the
     * administrators' variant views. A PER_MEMBER row counts only for the assignment made at its [McpConnection.assignedAt].
     */
    suspend fun teamConnections(actor: Principal): Map<Pair<String, String>, McpConnection> {
        actor.requireAdmin(); store.revalidate(actor)
        val now = store.now()
        return store.teamConnections(actor.teamId).associate { (it.variantId to it.subjectId) to it.copy(state = stateOf(it, now, refetchable = false)) }
    }

    /** Connects one of the caller's servers: their PER_MEMBER assignment, their personal server, or a SHARED one for an administrator. */
    suspend fun connect(actor: Principal, server: String): McpConnectResult {
        member(actor)
        val binding = resolve(actor.teamId, actor.member.id).mcpServers.singleOrNull { it.name == server }?.oauth ?: throw notFound()
        if (!manageable(actor, binding)) throw TeamFailure("forbidden", 403, "An administrator connects this shared MCP server.")
        return begin(actor, binding)
    }

    /** Connects a SHARED team variant, whether or not it is assigned to the administrator. */
    suspend fun connectShared(actor: Principal, variantId: String): McpConnectResult {
        actor.requireAdmin(); store.revalidate(actor)
        return begin(actor, (store.sharedVariant(actor.teamId, variantId) ?: throw notFound()).binding)
    }

    suspend fun disconnect(actor: Principal, server: String) {
        member(actor)
        val binding = resolve(actor.teamId, actor.member.id).mcpServers.singleOrNull { it.name == server }?.oauth ?: throw notFound()
        if (!manageable(actor, binding)) throw TeamFailure("forbidden", 403, "An administrator disconnects this shared MCP server.")
        remove(actor, binding)
    }

    suspend fun disconnectShared(actor: Principal, variantId: String) {
        actor.requireAdmin(); store.revalidate(actor)
        remove(actor, (store.sharedVariant(actor.teamId, variantId) ?: throw notFound()).binding)
    }

    /**
     * The redirect back from the authorization server. The flow is single-use, bound to the browser that started it,
     * and `iss` is checked against the recorded issuer before the code goes anywhere (RFC 9207). Returns the variant ID.
     */
    suspend fun complete(state: String?, code: String?, iss: String?, error: String?, browserNonce: String?): String {
        if (state == null || !tokenPattern.matches(state)) throw flowNotFound()
        val flow = store.flow(sha256(state)) ?: throw flowNotFound()
        if (browserNonce == null || !tokenPattern.matches(browserNonce) || !MessageDigest.isEqual(sha256(browserNonce).toByteArray(), flow.browserHash.toByteArray()))
            throw TeamFailure("mcp_oauth_browser_mismatch", 403, "Finish connecting in the browser that started it.")
        if (!store.consumeFlow(flow.id)) throw flowNotFound()
        if (flow.expiresAt <= store.now()) throw flowNotFound()
        // RFC 9207 2.4, as the MCP specification applies it: a present iss must match, and a server that advertises iss must send it.
        // On a mismatch nothing of the response is acted on or shown, error included.
        if ((iss == null && flow.issRequired) || (iss != null && iss != flow.origin.issuer))
            throw TeamFailure("mcp_oauth_issuer_mismatch", 400, "The authorization response did not come from the expected authorization server. Start again from the dashboard.")
        if (error != null) throw TeamFailure("mcp_oauth_denied", 400, "The authorization server did not grant access (${errorCode(error)}). Start again from the dashboard.")
        if (code == null || code.length !in 1..4096 || code.any { it.isWhitespace() || it.isISOControl() }) throw flowNotFound()
        val client = client(flow.key.teamId, flow.key.variantId, flow.origin)
        val result = remote {
            port.token(flow.origin.tokenEndpoint, client, linkedMapOf("grant_type" to "authorization_code", "code" to code,
                "redirect_uri" to flow.redirectUri, "code_verifier" to flow.verifier, "resource" to flow.origin.resource))
        }
        val tokens = when (result) {
            is McpTokenResult.Rejected -> {
                if (result.error == "invalid_client" && flow.origin.registration == McpClientRegistration.DYNAMIC) store.forgetRegisteredClient(flow.key.teamId, flow.key.variantId)
                throw TeamFailure("mcp_oauth_denied", 400, "The authorization server refused the authorization code (${errorCode(result.error)}). Start again from the dashboard.")
            }
            is McpTokenResult.Issued -> result.tokens
        }
        try { store.saveTokens(flow.key, flow.memberId, flow.origin, tokens) }
        catch (failure: CancellationException) { throw failure }
        catch (failure: Exception) {
            // Never keep a live token nobody stores.
            withContext(NonCancellable) { revoke(flow.key, McpRevocable(flow.origin, tokens.accessToken, tokens.refreshToken)) }
            throw failure
        }
        return flow.key.variantId
    }

    override suspend fun token(binding: McpOAuthBinding): String = acquire(binding, rejected = null)

    override suspend fun rejected(binding: McpOAuthBinding, token: String, challenge: McpBearerChallenge, retried: Boolean): String {
        if (challenge.status == 403) {
            val scope = challenge.scope?.takeIf { VariantService.isScope(it) }
            // Step-up (MCP authorization, "Step-Up Authorization Flow"): a person reconnects with the union of the scopes.
            if (challenge.error == "insufficient_scope" && scope != null && !binding.clientCredentials) {
                store.requireScope(binding.key, scope)
                throw McpAuthorizationRequired("This operation needs more permissions on the MCP server ($scope): " + where(binding, "reconnect it to grant them"))
            }
            throw McpUpstreamFailure(McpOutcome.UPSTREAM_ERROR, "The MCP server refused this operation for the connected account (HTTP 403" +
                (challenge.error?.let { ", ${errorCode(it)}" } ?: "") + ").")
        }
        if (retried) {
            if (binding.clientCredentials) throw McpUpstreamFailure(McpOutcome.UPSTREAM_ERROR, "The MCP server refused the service account's token (HTTP 401).")
            store.end(binding.key, McpConnectionStates.EXPIRED, "unauthorized")
            throw McpAuthorizationRequired("The MCP server no longer accepts this connection: " + where(binding, "connect it again"))
        }
        return acquire(binding, rejected = token)
    }

    /** Removes expired flows; part of the scheduled maintenance. */
    suspend fun maintain() = store.maintain()

    private suspend fun acquire(binding: McpOAuthBinding, rejected: String?): String {
        var waited = 0L
        while (true) {
            val now = store.now()
            when (val claim = store.claim(binding.key, binding.clientCredentials, now + VALID_FOR_MILLIS, now + STILL_USABLE_MILLIS, staleAfterMillis, rejected)) {
                McpTokenClaim.NotConnected ->
                    if (binding.clientCredentials) return fetchClientCredentials(binding, null).accessToken
                    else throw McpAuthorizationRequired("This MCP server needs authorization: " + where(binding, "connect it"))
                is McpTokenClaim.Unusable ->
                    if (binding.clientCredentials) throw McpUpstreamFailure(McpOutcome.UPSTREAM_ERROR,
                        "The authorization server refused this MCP server's client credentials. An administrator must check the variant at $connectionsUrl.")
                    else throw McpAuthorizationRequired("This MCP server's authorization expired: " + where(binding, "connect it again"))
                is McpTokenClaim.Ready -> return claim.accessToken
                McpTokenClaim.Wait -> {
                    if (waited >= maxWaitMillis) throw McpUpstreamFailure(McpOutcome.UPSTREAM_ERROR, "The MCP server's authorization is being renewed. Try again shortly.")
                    delay(WAIT_STEP_MILLIS); waited += WAIT_STEP_MILLIS
                }
                is McpTokenClaim.Refresh -> return refresh(binding, claim)
            }
        }
    }

    private suspend fun refresh(binding: McpOAuthBinding, claim: McpTokenClaim.Refresh): String {
        val refreshToken = claim.refreshToken
        var failure = "timeout"
        val result = try {
            withTimeoutOrNull(refreshTimeoutMillis) {
                val client = client(binding.teamId, binding.variantId, claim.origin)
                val parameters = if (refreshToken == null) clientCredentialsParameters(binding, claim.origin)
                    else linkedMapOf("grant_type" to "refresh_token", "refresh_token" to refreshToken, "resource" to claim.origin.resource)
                port.token(claim.origin.tokenEndpoint, client, parameters)
            }
        } catch (error: CancellationException) {
            withContext(NonCancellable) { store.abandonRefresh(binding.key, claim, null, null) }
            log(line(binding, "cancelled"))
            throw error
        } catch (error: McpUpstreamFailure) {
            store.abandonRefresh(binding.key, claim, null, null)
            throw error
        } catch (error: Exception) { failure = (error as? TeamFailure)?.code ?: error::class.simpleName ?: "error"; null }
        return when (result) {
            is McpTokenResult.Issued -> {
                // A rotated refresh token is spent already: losing the new one would force a new connection.
                val saved = withContext(NonCancellable) { save(binding, claim, result.tokens) }
                log(line(binding, when (saved) { true -> "refreshed"; null -> "refreshed_unsaved"; false -> "refreshed_fenced" }))
                if (saved == false) {
                    // A reconnection or a disconnection won meanwhile: this token belongs to no stored connection.
                    withContext(NonCancellable) { revoke(binding.key, McpRevocable(claim.origin, result.tokens.accessToken, result.tokens.refreshToken)) }
                    throw McpUpstreamFailure(McpOutcome.UPSTREAM_ERROR, "The MCP server's connection changed during this operation. Try again.")
                }
                result.tokens.accessToken
            }
            is McpTokenResult.Rejected -> {
                log(line(binding, "rejected error=${errorCode(result.error)}"))
                if (refreshToken == null) {
                    store.abandonRefresh(binding.key, claim, McpConnectionStates.FAILED, errorCode(result.error))
                    throw McpUpstreamFailure(McpOutcome.UPSTREAM_ERROR, "The authorization server refused this MCP server's client credentials (${errorCode(result.error)}). " +
                        "An administrator must check the variant at $connectionsUrl.")
                }
                store.abandonRefresh(binding.key, claim, McpConnectionStates.EXPIRED, "refresh_rejected")
                throw McpAuthorizationRequired("This MCP server's authorization expired: " + where(binding, "connect it again"))
            }
            null -> {
                log(line(binding, "failed cause=$failure"))
                store.abandonRefresh(binding.key, claim, null, null)
                throw McpUpstreamFailure(McpOutcome.UPSTREAM_ERROR, "The MCP server's authorization server could not be reached. Try again shortly.")
            }
        }
    }

    /** True when saved, false when fenced, null when the database kept failing. */
    private suspend fun save(binding: McpOAuthBinding, claim: McpTokenClaim.Refresh, tokens: McpOAuthTokens): Boolean? {
        repeat(SAVE_ATTEMPTS) { attempt ->
            try { return store.completeRefresh(binding.key, claim, tokens) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { if (attempt < SAVE_ATTEMPTS - 1) delay(200L * (attempt + 1)) }
        }
        return null
    }

    /** A first client credentials token (or one asked for from the dashboard): discovered, fetched and stored for every replica. */
    private suspend fun fetchClientCredentials(binding: McpOAuthBinding, connectedBy: String?): McpOAuthTokens {
        val origin = clientCredentialsOrigin(binding)
        val client = client(binding.teamId, binding.variantId, origin)
        val result = upstream { remote { port.token(origin.tokenEndpoint, client, clientCredentialsParameters(binding, origin)) } }
        log(line(binding, if (result is McpTokenResult.Issued) "fetched" else "rejected"))
        return when (result) {
            is McpTokenResult.Rejected -> {
                store.end(binding.key, McpConnectionStates.FAILED, errorCode(result.error))
                throw McpUpstreamFailure(McpOutcome.UPSTREAM_ERROR, "The authorization server refused this MCP server's client credentials (${errorCode(result.error)}). " +
                    "An administrator must check the variant at $connectionsUrl.")
            }
            is McpTokenResult.Issued -> result.tokens.also { store.saveTokens(binding.key, connectedBy, origin, it) }
        }
    }

    private suspend fun clientCredentialsOrigin(binding: McpOAuthBinding): McpTokenOrigin {
        val clientId = binding.settings.clientId ?: throw McpUpstreamFailure(McpOutcome.UPSTREAM_ERROR, "This MCP variant has no client ID.")
        val override = binding.settings.tokenEndpoint
        if (override != null) return McpTokenOrigin(null, clientId, McpClientRegistration.PRESET,
            binding.settings.clientAuth ?: McpClientAuth.CLIENT_SECRET_BASIC, override, null, binding.endpoint)
        val discovery = upstream { port.discover(binding.endpoint) }
        bindPreset(binding, discovery.server.issuer, clientId)
        return McpTokenOrigin(discovery.server.issuer, clientId, McpClientRegistration.PRESET,
            binding.settings.clientAuth ?: authFor(true, discovery.server.tokenAuthMethods), discovery.server.tokenEndpoint,
            discovery.server.revocationEndpoint, discovery.resource)
    }

    private fun clientCredentialsParameters(binding: McpOAuthBinding, origin: McpTokenOrigin) = linkedMapOf("grant_type" to "client_credentials").apply {
        binding.settings.scope?.let { put("scope", it) }
        put("resource", origin.resource)
    }

    private suspend fun begin(actor: Principal, binding: McpOAuthBinding): McpConnectResult {
        if (binding.clientCredentials) {
            try { fetchClientCredentials(binding, actor.member.id) }
            catch (error: McpUpstreamFailure) { throw TeamFailure("mcp_oauth_failed", 502, error.message ?: "The client credentials could not be used.") }
            return McpConnectResult.Connected
        }
        val discovery = remote { port.discover(binding.endpoint) }
        val server = discovery.server
        // The client MUST verify PKCE support from the metadata and refuse to proceed without it (security considerations).
        if ("S256" !in server.codeChallengeMethods) throw TeamFailure("mcp_oauth_no_pkce", 409, "This MCP server's authorization server does not offer PKCE with S256, which TeamCode requires.")
        val authorizationEndpoint = server.authorizationEndpoint ?: throw TeamFailure("mcp_oauth_discovery", 502, "This MCP server's authorization server publishes no authorization endpoint.")
        val client = client(binding, server)
        val previous = store.connections(binding.teamId, listOf(binding.key))[binding.variantId to binding.subjectId]
        val scope = scope(binding, discovery, previous)
        val state = randomToken(); val verifier = randomToken(); val nonce = randomToken()
        val origin = McpTokenOrigin(server.issuer, client.clientId, client.registration, client.auth, server.tokenEndpoint, server.revocationEndpoint, discovery.resource)
        store.startFlow(actor, McpOAuthFlow(sha256(state), actor.member.id, binding.key, origin, server.issParameterSupported, callbackUrl, scope,
            verifier, sha256(nonce), store.now() + FLOW_MILLIS))
        val parameters = linkedMapOf("response_type" to "code", "client_id" to client.clientId, "redirect_uri" to callbackUrl)
        scope?.let { parameters["scope"] = it }
        parameters += listOf("state" to state, "code_challenge" to challenge(verifier), "code_challenge_method" to "S256", "resource" to discovery.resource)
        val query = parameters.entries.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }
        val url = authorizationEndpoint + (if ('?' in authorizationEndpoint) "&" else "?") + query
        return McpConnectResult.Redirect(McpAuthorizationStart(url, URI(authorizationEndpoint).host, nonce))
    }

    /**
     * The client to sign in with, in the specification's order (client registration, "priority order"): the
     * administrator's client ID, TeamCode's client ID metadata document, then dynamic registration.
     */
    private suspend fun client(binding: McpOAuthBinding, server: McpAuthorizationServer): McpOAuthClient {
        binding.settings.clientId?.let { clientId ->
            bindPreset(binding, server.issuer, clientId)
            val secret = store.clientSecret(binding.teamId, binding.variantId)
            return McpOAuthClient(clientId, secret, binding.settings.clientAuth ?: authFor(secret != null, server.tokenAuthMethods), McpClientRegistration.PRESET)
        }
        val metadata = clientMetadataUrl
        if (server.clientIdMetadataDocumentSupported && metadata != null) return McpOAuthClient(metadata, null, McpClientAuth.NONE, McpClientRegistration.METADATA)
        if (server.registrationEndpoint == null) throw TeamFailure("mcp_oauth_client_required", 409,
            "This MCP server's authorization server offers no way for TeamCode to register. Register a client there with $callbackUrl as redirect URI, then create the variant with its client ID.")
        // A registered client belongs to the issuer that registered it; another issuer means registering again.
        store.registeredClient(binding.teamId, binding.variantId)?.takeIf { it.issuer == server.issuer && it.client.registration == McpClientRegistration.DYNAMIC }?.let { return it.client }
        val registered = remote { port.register(server, callbackUrl, CLIENT_NAME) }
        store.saveRegisteredClient(binding.teamId, binding.variantId, server.issuer, registered)
        return registered
    }

    /** An administrator's client ID is bound to the first issuer it is used with; another one is refused (authorization server binding). */
    private suspend fun bindPreset(binding: McpOAuthBinding, issuer: String, clientId: String) {
        val bound = store.registeredClient(binding.teamId, binding.variantId)
        if (bound != null && bound.client.registration == McpClientRegistration.PRESET) {
            if (bound.issuer != issuer) throw TeamFailure("mcp_oauth_server_changed", 409,
                "This MCP server now names another authorization server than the one its client ID was used with. Create another variant with a client ID for it.")
            return
        }
        store.saveRegisteredClient(binding.teamId, binding.variantId, issuer, McpOAuthClient(clientId, null, McpClientAuth.NONE, McpClientRegistration.PRESET))
    }

    /** The client that obtained tokens, with its current secret: the variant's for a preset client, the registration's for a dynamic one. */
    private suspend fun client(teamId: String, variantId: String, origin: McpTokenOrigin): McpOAuthClient = when (origin.registration) {
        McpClientRegistration.METADATA -> McpOAuthClient(origin.clientId, null, McpClientAuth.NONE, origin.registration)
        McpClientRegistration.PRESET -> McpOAuthClient(origin.clientId, store.clientSecret(teamId, variantId), origin.clientAuth, origin.registration)
        McpClientRegistration.DYNAMIC -> store.registeredClient(teamId, variantId)?.client?.takeIf { it.clientId == origin.clientId }
            ?: throw McpAuthorizationRequired("This MCP server's client registration changed: open $connectionsUrl to connect it again.")
    }

    private fun scope(binding: McpOAuthBinding, discovery: McpResourceDiscovery, previous: McpConnection?): String? {
        // MCP "Scope Selection Strategy": the challenge's scope, else scopes_supported; an administrator's choice first.
        val base = binding.settings.scope ?: discovery.challengeScope ?: discovery.scopesSupported.joinToString(" ").takeIf { it.isNotBlank() }
        // Step-up: the union of what was granted and what a challenge asked for since.
        val stepUp = previous?.let { p -> p.requiredScope?.let { listOfNotNull(p.scope, it) } }.orEmpty()
        val offline = listOf("offline_access").filter { it in discovery.server.scopesSupported }
        val all = (listOfNotNull(base) + stepUp).flatMap { it.split(' ') }.plus(offline).filter { it.isNotEmpty() }.distinct().joinToString(" ")
        return all.takeIf { it.isNotEmpty() && VariantService.isScope(it) } ?: base
    }

    private suspend fun remove(actor: Principal, binding: McpOAuthBinding) {
        val removed = store.remove(binding.key, actor) ?: return
        revoke(binding.key, removed)
    }

    /** RFC 7009, best effort and bounded: the stored tokens are gone already. The refresh token first, which ends the grant. */
    private suspend fun revoke(key: McpOAuthKey, revocable: McpRevocable) {
        val endpoint = revocable.origin.revocationEndpoint ?: return
        try {
            withTimeoutOrNull(REVOKE_TIMEOUT_MILLIS) {
                val client = client(key.teamId, key.variantId, revocable.origin)
                revocable.refreshToken?.let { port.revoke(endpoint, client, it, "refresh_token") } ?: port.revoke(endpoint, client, revocable.accessToken, "access_token")
            }
        } catch (error: CancellationException) { throw error } catch (_: Exception) { }
    }

    private fun status(binding: McpOAuthBinding, variantName: String, manageable: Boolean, connections: Map<Pair<String, String>, McpConnection>, now: Long): McpConnectionStatus {
        val connection = connections[binding.variantId to binding.subjectId]
        return McpConnectionStatus(binding.server, binding.variantId, variantName, binding.settings.grant, binding.shared, manageable, state(binding, connection, now), connection)
    }
    private fun state(binding: McpOAuthBinding, connection: McpConnection?, now: Long) =
        connection?.let { stateOf(it, now, binding.clientCredentials) } ?: McpConnectionStates.NEEDS_AUTHORIZATION

    private fun manageable(actor: Principal, binding: McpOAuthBinding) = when {
        !binding.shared -> binding.subjectId == actor.member.id
        binding.ownerId != null -> binding.ownerId == actor.member.id
        else -> actor.member.role.isAdministrator && actor.serviceScopes == null
    }

    /** Where to connect, for an error message: the member's own page, or the administrator for a shared server. */
    private fun where(binding: McpOAuthBinding, action: String) =
        if (binding.shared && binding.ownerId == null) "an administrator must $action at $connectionsUrl, then try again."
        else "open $connectionsUrl to $action with your account, then try again."

    private suspend fun member(actor: Principal) {
        actor.requireInteractive(); actor.requireReady()
        store.revalidate(actor)
    }
    private fun randomToken() = ByteArray(32).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    private fun line(binding: McpOAuthBinding, outcome: String) = "TeamCode mcp oauth variant=${binding.variantId} subject=${binding.subjectId.ifEmpty { "shared" }} outcome=$outcome"

    /** Turns failures before any token exists into an upstream failure for the gateway. */
    private suspend fun <T> upstream(block: suspend () -> T): T = try { block() }
        catch (error: CancellationException) { throw error }
        catch (error: McpUpstreamFailure) { throw error }
        catch (error: TeamFailure) { throw McpUpstreamFailure(McpOutcome.UPSTREAM_ERROR, error.message ?: "The MCP server's authorization failed.") }

    companion object {
        const val CALLBACK_PATH = "/dashboard/mcp/oauth/callback"
        const val CONNECTIONS_PATH = "/dashboard/mcp/connections"
        const val CLIENT_METADATA_PATH = "/oauth/mcp/client.json"
        const val CLIENT_NAME = "TeamCode"
        /** A pending authorization lives ten minutes, as the best practices suggest for `state`. */
        const val FLOW_MILLIS = 10 * 60_000L
        private const val VALID_FOR_MILLIS = 60_000L
        private const val STILL_USABLE_MILLIS = 10_000L
        private const val WAIT_STEP_MILLIS = 100L
        private const val SAVE_ATTEMPTS = 3
        private const val REVOKE_TIMEOUT_MILLIS = 10_000L
        private val tokenPattern = Regex("[A-Za-z0-9_-]{43}")
        private val errorPattern = Regex("[a-z_]{1,64}")

        /** The state to show: a sign-in whose access token is spent without a refresh token is expired. */
        fun stateOf(connection: McpConnection, now: Long, refetchable: Boolean): String =
            if (connection.state == McpConnectionStates.CONNECTED && !refetchable && !connection.refreshable && (connection.expiresAt ?: Long.MAX_VALUE) <= now)
                McpConnectionStates.EXPIRED else connection.state

        /** An authorization server's `error` code when it is a plain token; never its description, which could echo request content. */
        fun errorCode(value: String) = value.takeIf { errorPattern.matches(it) } ?: "error"

        /** With a secret: basic when the server allows it (OAuth 2.1 requires servers to), else post. */
        fun authFor(hasSecret: Boolean, methods: List<String>): McpClientAuth = when {
            !hasSecret -> McpClientAuth.NONE
            methods.isEmpty() || McpClientAuth.CLIENT_SECRET_BASIC.wire in methods -> McpClientAuth.CLIENT_SECRET_BASIC
            McpClientAuth.CLIENT_SECRET_POST.wire in methods -> McpClientAuth.CLIENT_SECRET_POST
            else -> McpClientAuth.CLIENT_SECRET_BASIC
        }

        fun sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).joinToString("") { "%02x".format(it) }
        fun challenge(verifier: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray()))

        /** Network failures become a retryable 502 without the server's answer. */
        internal suspend fun <T> remote(block: suspend () -> T): T = try { block() }
            catch (error: CancellationException) { throw error }
            catch (error: TeamFailure) { throw error }
            catch (error: McpUpstreamFailure) { throw TeamFailure("mcp_oauth_unreachable", 502, error.message ?: "The authorization server could not be reached. Try again.") }
            catch (_: Exception) { throw TeamFailure("mcp_oauth_unreachable", 502, "The authorization server could not be reached. Try again.") }
        private fun notFound() = TeamFailure("not_found", 404, "This MCP server is not assigned to you or does not use OAuth.")
        private fun flowNotFound() = TeamFailure("mcp_oauth_flow_not_found", 404, "This authorization expired or was already used. Start again from the dashboard.")
    }
}
