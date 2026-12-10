package me.nathanfallet.teamcode.infrastructure.mcp

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import me.nathanfallet.teamcode.domain.mcp.*
import me.nathanfallet.teamcode.domain.team.TeamFailure
import me.nathanfallet.teamcode.domain.variants.McpClientAuth

/**
 * Parses the Bearer challenges of `WWW-Authenticate` headers (RFC 6750 3, RFC 9728 5.1): `error`, `scope` and
 * `resource_metadata` of the first Bearer challenge. Values longer than 2048 characters are dropped.
 */
object BearerChallenges {
    fun parse(status: Int, headers: List<String>): McpBearerChallenge {
        for (header in headers) {
            val params = bearerParams(header) ?: continue
            return McpBearerChallenge(status, params["error"], params["scope"], params["resource_metadata"])
        }
        return McpBearerChallenge(status, null, null, null)
    }

    /** The parameters of the Bearer challenge in one header value, or null without one. */
    private fun bearerParams(header: String): Map<String, String>? {
        var index = 0
        var inBearer = false
        val params = mutableMapOf<String, String>()
        fun skipSpaces() { while (index < header.length && (header[index] == ' ' || header[index] == '\t' || header[index] == ',')) index++ }
        while (index < header.length) {
            skipSpaces()
            val start = index
            while (index < header.length && header[index] != ' ' && header[index] != '=' && header[index] != ',') index++
            val token = header.substring(start, index)
            if (token.isEmpty()) { index++; continue }
            val afterToken = index
            while (index < header.length && header[index] == ' ') index++
            if (index < header.length && header[index] == '=' && !(index + 1 < header.length && header[index + 1] == '=') ) {
                // An auth-param of the current challenge.
                index++
                while (index < header.length && header[index] == ' ') index++
                val value = StringBuilder()
                if (index < header.length && header[index] == '"') {
                    index++
                    while (index < header.length && header[index] != '"') {
                        if (header[index] == '\\' && index + 1 < header.length) index++
                        value.append(header[index]); index++
                    }
                    index++
                } else while (index < header.length && header[index] != ',' && header[index] != ' ') { value.append(header[index]); index++ }
                if (inBearer && value.length <= 2048) params.putIfAbsent(token.lowercase(), value.toString())
            } else {
                // A new challenge: its scheme.
                index = afterToken
                if (inBearer) return params
                inBearer = token.equals("Bearer", ignoreCase = true)
            }
        }
        return if (inBearer) params else null
    }
}

/**
 * The OAuth network side of the MCP gateway (docs/mcp-oauth.md): discovery (RFC 9728, RFC 8414, OpenID Connect),
 * dynamic registration (RFC 7591), token requests (RFC 6749, with `resource` from RFC 8707) and revocation (RFC 7009).
 * Every URL must be HTTPS and pass [addresses] (the HTTP client pins the checked address too), redirects are refused,
 * answers are bounded, and no response body ever reaches an error message or a log.
 */
class HttpMcpOAuth(
    private val http: HttpClient,
    private val addresses: McpAddressPolicy = McpAddressPolicy.PUBLIC_ONLY,
    /** Only for in-process test servers. */
    private val allowHttp: Boolean = false,
    private val timeoutMillis: Long = 10_000,
    private val clock: () -> Long = System::currentTimeMillis,
) : McpOAuthPort {
    override suspend fun discover(endpoint: String): McpResourceDiscovery {
        val endpointUri = checked(endpoint, "MCP endpoint")
        val challenge = probe(endpoint)
        val metadata = challenge.resourceMetadata?.let { url -> fetchJson(checked(url, "resource metadata URL").toString()) }
            ?: wellKnown(endpointUri, "oauth-protected-resource").firstNotNullOfOrNull { fetchJson(it, optional = true) }
            ?: throw discovery("The MCP server publishes no OAuth protected resource metadata, so TeamCode cannot find its authorization server.")
        val resource = metadata.string("resource") ?: throw discovery("The MCP server's resource metadata names no resource.")
        if (!covers(checked(resource, "resource"), endpointUri)) throw discovery("The MCP server's resource metadata is for another resource than its endpoint.")
        val issuer = (metadata["authorization_servers"] as? JsonArray)?.firstNotNullOfOrNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            ?: throw discovery("The MCP server's resource metadata names no authorization server.")
        val server = authorizationServer(issuer)
        val scopes = metadata.strings("scopes_supported")
        return McpResourceDiscovery(resource, challenge.scope?.takeIf { it.isNotBlank() }, scopes, server)
    }

    override suspend fun register(server: McpAuthorizationServer, redirectUri: String, clientName: String): McpOAuthClient {
        val endpoint = server.registrationEndpoint ?: throw TeamFailure("mcp_oauth_client_required", 409, "This authorization server does not offer dynamic registration.")
        checked(endpoint, "registration endpoint")
        val method = if (server.tokenAuthMethods.isEmpty() || "none" in server.tokenAuthMethods) "none" else McpOAuthService.authFor(true, server.tokenAuthMethods).wire
        val body = buildJsonObject {
            put("client_name", clientName)
            putJsonArray("redirect_uris") { add(redirectUri) }
            putJsonArray("grant_types") { add("authorization_code"); add("refresh_token") }
            putJsonArray("response_types") { add("code") }
            put("token_endpoint_auth_method", method)
            // MCP client registration: a remote, browser-redirected client declares itself a web application.
            put("application_type", "web")
        }
        val answer = exchange("registration endpoint") {
            http.preparePost(endpoint) { accept(ContentType.Application.Json); contentType(ContentType.Application.Json); setBody(body.toString()) }
                .execute { response ->
                    if (response.status != HttpStatusCode.Created && response.status != HttpStatusCode.OK)
                        throw TeamFailure("mcp_oauth_registration", 502, "The authorization server refused TeamCode's registration (HTTP ${response.status.value}).")
                    parseObject(readBounded(response))
                }
        }
        val clientId = answer.string("client_id")?.takeIf { it.length in 1..2048 } ?: throw TeamFailure("mcp_oauth_registration", 502, "The authorization server's registration answer has no client ID.")
        val secret = answer.string("client_secret")?.takeIf { it.isNotEmpty() }
        val auth = when {
            secret == null -> McpClientAuth.NONE
            else -> McpClientAuth.entries.find { it.wire == answer.string("token_endpoint_auth_method") && it != McpClientAuth.NONE } ?: McpOAuthService.authFor(true, server.tokenAuthMethods)
        }
        return McpOAuthClient(clientId, secret, auth, McpClientRegistration.DYNAMIC)
    }

    override suspend fun token(tokenEndpoint: String, client: McpOAuthClient, parameters: Map<String, String>): McpTokenResult {
        checked(tokenEndpoint, "token endpoint")
        return exchange("token endpoint") {
            http.preparePost(tokenEndpoint) { authenticated(client, parameters) }.execute { response ->
                val status = response.status
                when {
                    status == HttpStatusCode.OK -> McpTokenResult.Issued(tokens(parseObject(readBounded(response))))
                    // An OAuth error answer (RFC 6749 5.2): only its code is kept, never its description.
                    status == HttpStatusCode.BadRequest || status == HttpStatusCode.Unauthorized -> {
                        val error = try { parseObject(readBounded(response)).string("error") } catch (_: TeamFailure) { null }
                        McpTokenResult.Rejected(error?.let { McpOAuthService.errorCode(it) } ?: "invalid_request")
                    }
                    else -> throw TeamFailure("mcp_oauth_unreachable", 502, "The authorization server's token endpoint answered HTTP ${status.value}.")
                }
            }
        }
    }

    override suspend fun revoke(revocationEndpoint: String, client: McpOAuthClient, token: String, hint: String) {
        try {
            checked(revocationEndpoint, "revocation endpoint")
            withTimeoutOrNull(timeoutMillis) {
                http.preparePost(revocationEndpoint) { authenticated(client, mapOf("token" to token, "token_type_hint" to hint)) }.execute { it.discard() }
            }
        } catch (error: CancellationException) { throw error } catch (_: Exception) {}
    }

    /** An unauthenticated `initialize`: an OAuth-protected server answers 401 with its Bearer challenge. */
    private suspend fun probe(endpoint: String): McpBearerChallenge = exchange("MCP endpoint") {
        val body = buildJsonObject {
            put("jsonrpc", "2.0"); put("id", 1); put("method", "initialize")
            putJsonObject("params") {
                put("protocolVersion", HttpMcpUpstream.PROTOCOL_VERSIONS.first())
                putJsonObject("capabilities") {}
                putJsonObject("clientInfo") { put("name", "teamcode-mcp-gateway"); put("version", "oauth-discovery") }
            }
        }
        http.preparePost(endpoint) {
            accept(ContentType.Application.Json); accept(ContentType.Text.EventStream); contentType(ContentType.Application.Json); setBody(body.toString())
        }.execute { response ->
            val challenge = BearerChallenges.parse(response.status.value, response.headers.getAll(HttpHeaders.WWWAuthenticate).orEmpty())
            response.discard()
            challenge
        }
    }

    /** RFC 8414 3.1 then OpenID Connect discovery, in the MCP specification's order; the issuer must match exactly. */
    private suspend fun authorizationServer(issuer: String): McpAuthorizationServer {
        val uri = checked(issuer, "authorization server")
        if (uri.rawQuery != null || uri.rawFragment != null) throw discovery("The authorization server's issuer is not a valid issuer URL.")
        val base = "${uri.scheme}://${uri.rawAuthority}"
        val path = uri.rawPath.orEmpty().trimEnd('/')
        val candidates = if (path.isEmpty()) listOf("$base/.well-known/oauth-authorization-server", "$base/.well-known/openid-configuration")
            else listOf("$base/.well-known/oauth-authorization-server$path", "$base/.well-known/openid-configuration$path", "$base$path/.well-known/openid-configuration")
        val metadata = candidates.firstNotNullOfOrNull { fetchJson(it, optional = true) }
            ?: throw discovery("The authorization server publishes no metadata TeamCode can read.")
        if (metadata.string("issuer") != issuer) throw discovery("The authorization server's metadata names another issuer.")
        suspend fun endpoint(name: String) = metadata.string(name)?.also { checked(it, name.replace('_', ' ')) }
        val tokenEndpoint = endpoint("token_endpoint") ?: throw discovery("The authorization server publishes no token endpoint.")
        return McpAuthorizationServer(
            issuer, endpoint("authorization_endpoint"), tokenEndpoint, endpoint("registration_endpoint"), endpoint("revocation_endpoint"),
            metadata.strings("scopes_supported"), metadata.strings("code_challenge_methods_supported"), metadata.strings("token_endpoint_auth_methods_supported"),
            (metadata["client_id_metadata_document_supported"] as? JsonPrimitive)?.booleanOrNull == true,
            (metadata["authorization_response_iss_parameter_supported"] as? JsonPrimitive)?.booleanOrNull == true,
        )
    }

    private fun tokens(answer: JsonObject): McpOAuthTokens {
        val access = answer.string("access_token")?.takeIf { it.isNotEmpty() && it.length <= 16_384 }
            ?: throw TeamFailure("mcp_oauth_token", 502, "The authorization server's token answer has no access token.")
        val type = answer.string("token_type")
        if (type != null && !type.equals("Bearer", ignoreCase = true)) throw TeamFailure("mcp_oauth_token", 502, "The authorization server issued a token type TeamCode cannot send ($type).".take(200))
        val expiresIn = (answer["expires_in"] as? JsonPrimitive)?.let { it.longOrNull ?: it.content.toLongOrNull() }?.takeIf { it > 0 }
        return McpOAuthTokens(access, answer.string("refresh_token")?.takeIf { it.isNotEmpty() && it.length <= 16_384 },
            expiresIn?.let { clock() + minOf(it, MAX_EXPIRES_IN_SECONDS) * 1000 }, answer.string("scope"))
    }

    /** RFC 6749 2.3.1: Basic with form-encoded credentials, or the client's ID and secret in the body; a public client sends its ID. */
    private fun HttpRequestBuilder.authenticated(client: McpOAuthClient, parameters: Map<String, String>) {
        accept(ContentType.Application.Json)
        val secret = client.secret
        val form = Parameters.build {
            parameters.forEach { (name, value) -> append(name, value) }
            when {
                secret == null || client.auth == McpClientAuth.NONE -> append("client_id", client.clientId)
                client.auth == McpClientAuth.CLIENT_SECRET_POST -> { append("client_id", client.clientId); append("client_secret", secret) }
                else -> {}
            }
        }
        if (secret != null && client.auth == McpClientAuth.CLIENT_SECRET_BASIC) {
            val pair = "${URLEncoder.encode(client.clientId, Charsets.UTF_8)}:${URLEncoder.encode(secret, Charsets.UTF_8)}"
            header(HttpHeaders.Authorization, "Basic " + Base64.getEncoder().encodeToString(pair.encodeToByteArray()))
        }
        setBody(FormDataContent(form))
    }

    /** A metadata document, or null for an absent one when [optional] (a 404 or another non-success answer). */
    private suspend fun fetchJson(url: String, optional: Boolean = false): JsonObject? {
        checked(url, "metadata URL")
        return exchange("metadata") {
            http.prepareGet(url) { accept(ContentType.Application.Json) }.execute { response ->
                if (!response.status.isSuccess()) {
                    response.discard()
                    if (optional) return@execute null
                    throw discovery("The MCP server's resource metadata could not be read (HTTP ${response.status.value}).")
                }
                try { parseObject(readBounded(response)) } catch (failure: TeamFailure) { if (optional) null else throw failure }
            }
        }
    }

    /** RFC 9728 3.1: the well-known URI inserted before the path, then at the root. */
    private fun wellKnown(endpoint: URI, suffix: String): List<String> {
        val base = "${endpoint.scheme}://${endpoint.rawAuthority}"
        val path = endpoint.rawPath.orEmpty().trimEnd('/')
        return listOfNotNull("$base/.well-known/$suffix$path".takeIf { path.isNotEmpty() }, "$base/.well-known/$suffix")
    }

    /** The resource's origin and a path prefix of the endpoint (on a segment boundary), so its tokens are meant for this server. */
    private fun covers(resource: URI, endpoint: URI): Boolean {
        if (!resource.scheme.equals(endpoint.scheme, true) || !resource.host.equals(endpoint.host, true) || port(resource) != port(endpoint)) return false
        if (resource.rawQuery != null || resource.rawFragment != null) return false
        val prefix = resource.rawPath.orEmpty().trimEnd('/')
        val path = endpoint.rawPath.orEmpty().trimEnd('/')
        return prefix.isEmpty() || path == prefix || path.startsWith("$prefix/")
    }
    private fun port(uri: URI) = if (uri.port != -1) uri.port else if (uri.scheme.equals("https", true)) 443 else 80

    private suspend fun checked(url: String, what: String): URI {
        val uri = try { URI(url) } catch (_: Exception) { throw discovery("The $what is not a valid URL.") }
        if (url.length > 2048 || uri.host.isNullOrBlank() || uri.rawUserInfo != null || !(uri.scheme == "https" || (allowHttp && uri.scheme == "http")))
            throw discovery("The $what must be an HTTPS URL.")
        try { addresses.check(uri.host) } catch (failure: McpUpstreamFailure) {
            throw discovery("The $what resolves to a private or reserved address, or could not be resolved.")
        }
        return uri
    }

    /** Bounds one exchange in time and turns network failures into a 502 that names only [what]. */
    private suspend fun <T> exchange(what: String, block: suspend () -> T): T = try {
        (withTimeoutOrNull(timeoutMillis) { Holder(block()) } ?: throw TeamFailure("mcp_oauth_unreachable", 502, "The $what did not answer in time.")).value
    } catch (failure: TeamFailure) { throw failure }
    catch (error: CancellationException) { throw error }
    catch (error: Exception) { throw TeamFailure("mcp_oauth_unreachable", 502, "The $what could not be reached.").also { it.addSuppressed(error) } }
    private class Holder<T>(val value: T)

    private suspend fun readBounded(response: HttpResponse): String {
        val channel = response.bodyAsChannel()
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = channel.readAvailable(buffer, 0, buffer.size)
            if (count < 0) break
            if (count == 0) continue
            if (output.size() + count > MAX_BYTES) throw TeamFailure("mcp_oauth_discovery", 502, "An authorization answer exceeds TeamCode's limit.")
            output.write(buffer, 0, count)
        }
        return output.toString(Charsets.UTF_8)
    }
    private suspend fun HttpResponse.discard() { bodyAsChannel().discard(MAX_BYTES.toLong()) }
    private fun parseObject(text: String): JsonObject = try { Json.parseToJsonElement(text) as? JsonObject } catch (_: SerializationException) { null } catch (_: IllegalArgumentException) { null }
        ?: throw TeamFailure("mcp_oauth_discovery", 502, "An authorization answer is not a JSON object.")
    private fun JsonObject.string(name: String) = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.strings(name: String) = (this[name] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.orEmpty()
    private fun discovery(message: String) = TeamFailure("mcp_oauth_discovery", 502, message)

    private companion object {
        const val MAX_BYTES = 64 * 1024
        /** A year: longer lifetimes are read as this, so arithmetic never overflows. */
        const val MAX_EXPIRES_IN_SECONDS = 365L * 24 * 3600
    }
}
