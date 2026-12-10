package me.nathanfallet.teamcode.presentation

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.time.Instant
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.nathanfallet.teamcode.domain.mcp.McpConnectResult
import me.nathanfallet.teamcode.domain.mcp.McpConnectionStates
import me.nathanfallet.teamcode.domain.mcp.McpConnectionStatus
import me.nathanfallet.teamcode.domain.mcp.McpOAuthService
import me.nathanfallet.teamcode.domain.team.Principal
import me.nathanfallet.teamcode.domain.team.TeamFailure
import me.nathanfallet.teamcode.domain.variants.McpOAuthGrant

/** Bound to the browser that started a connection; `Lax`, unlike the session cookie, so it comes back on the redirect. */
private const val BROWSER_COOKIE = "teamcode_mcp_oauth"
internal const val MCP_OAUTH_CALLBACK_PATH = McpOAuthService.CALLBACK_PATH
internal const val MCP_OAUTH_CLIENT_METADATA_PATH = McpOAuthService.CLIENT_METADATA_PATH
private val identifierPattern = Regex("[A-Za-z0-9_-]{1,64}")

internal fun stateChip(state: String) = when (state) {
    McpConnectionStates.CONNECTED -> "<span class='chip ok'>connected</span>"
    McpConnectionStates.NEEDS_AUTHORIZATION -> "<span class='chip warn'>needs authorization</span>"
    else -> "<span class='chip danger'>${escape(state)}</span>"
}

/**
 * Connections of upstream MCP servers that use OAuth (docs/mcp-oauth.md): the member's page, connect and disconnect
 * forms, the authorization server's redirect back, and TeamCode's client ID metadata document.
 */
internal fun Route.mcpOAuthRoutes(oauth: McpOAuthService, publicOrigin: String) {
    val origin = publicOrigin.trimEnd('/')
    val secure = origin.startsWith("https://")
    fun ApplicationCall.target(input: Parameters): Pair<String?, String?> {
        val server = input["server"]?.takeIf { it.isNotEmpty() }
        val variantId = input["variantId"]?.takeIf { it.isNotEmpty() }
        if ((server == null) == (variantId == null)) throw TeamFailure("invalid_request", 400, "Name one server or one variant.")
        if (variantId != null && !identifierPattern.matches(variantId)) throw TeamFailure("not_found", 404, "This MCP server is not assigned to you or does not use OAuth.")
        return server to variantId
    }

    get(McpOAuthService.CONNECTIONS_PATH) {
        val actor = call.principal
        val statuses = oauth.statuses(actor)
        val rows = statuses.joinToString("") { row(actor, it) }
        val empty = if (statuses.isEmpty()) "<div class='empty'><strong>No MCP server that uses OAuth is assigned to you.</strong></div>" else ""
        call.respondText(call.page("MCP connections", """<details class='help'><summary>How this works</summary><p>Some MCP servers ask each person to sign in to their own account. Connect them here: you sign in on the server's own site, and TeamCode keeps the resulting tokens encrypted. Agents never see them; they reach the server through <code>$MCP_PATH/&lt;server&gt;</code> as usual. A shared server is connected once by an administrator for everyone it is assigned to.</p></details>
<table><thead><tr><th>Server</th><th>Account</th><th>State</th><th></th></tr></thead><tbody>$rows</tbody></table>$empty"""), ContentType.Text.Html)
    }
    post("${McpOAuthService.CONNECTIONS_PATH}/connect") {
        val input = call.form(origin)
        val (server, variantId) = call.target(input)
        val result = if (server != null) oauth.connect(call.principal, server) else oauth.connectShared(call.principal, variantId!!)
        when (result) {
            McpConnectResult.Connected -> call.respondRedirect(McpOAuthService.CONNECTIONS_PATH)
            is McpConnectResult.Redirect -> {
                val start = result.start
                call.response.cookies.append(Cookie(BROWSER_COOKIE, start.browserNonce, path = MCP_OAUTH_CALLBACK_PATH, httpOnly = true, secure = secure,
                    maxAge = (McpOAuthService.FLOW_MILLIS / 1000).toInt(), extensions = mapOf("SameSite" to "Lax")))
                // The dashboard's form-action 'self' forbids following a redirect to another site after a form.
                call.respondText(call.page("Connect an MCP server", """<p>Continue on <strong>${escape(start.host)}</strong> to sign in and grant access. You will come back here afterwards.</p><p><a href="${escape(start.authorizationUrl)}">Continue to ${escape(start.host)}</a></p>"""), ContentType.Text.Html)
            }
        }
    }
    post("${McpOAuthService.CONNECTIONS_PATH}/disconnect") {
        val input = call.form(origin)
        val (server, variantId) = call.target(input)
        if (server != null) oauth.disconnect(call.principal, server) else oauth.disconnectShared(call.principal, variantId!!)
        call.respondRedirect(McpOAuthService.CONNECTIONS_PATH)
    }
    // Reached by the authorization server's redirect, without the strict session cookie: the single-use state and the
    // browser cookie identify the flow, its member and the browser that started it.
    get(MCP_OAUTH_CALLBACK_PATH) {
        val q = call.request.queryParameters
        oauth.complete(q["state"], q["code"], q["iss"], q["error"], call.request.cookies[BROWSER_COOKIE])
        // Cleared only once the flow matched: an unrelated request to this public route must not break a pending one.
        call.response.cookies.append(Cookie(BROWSER_COOKIE, "", path = MCP_OAUTH_CALLBACK_PATH, httpOnly = true, secure = secure, maxAge = 0, extensions = mapOf("SameSite" to "Lax")))
        call.respondText(call.page("MCP server connected", """<p>Connected. Agents can use this MCP server now.</p><p><a href="${McpOAuthService.CONNECTIONS_PATH}">Back to MCP connections</a></p>"""), ContentType.Text.Html)
    }
    // Public: authorization servers fetch it to learn TeamCode's redirect URI (client ID metadata documents).
    get(MCP_OAUTH_CLIENT_METADATA_PATH) {
        val clientId = oauth.clientMetadataUrl ?: throw TeamFailure("not_found", 404, "Client ID metadata documents need an HTTPS public URL.")
        call.response.header(HttpHeaders.CacheControl, "public, max-age=3600")
        call.respondText(buildJsonObject {
            put("client_id", clientId)
            put("client_name", McpOAuthService.CLIENT_NAME)
            put("client_uri", origin)
            putJsonArray("redirect_uris") { add(oauth.callbackUrl) }
            putJsonArray("grant_types") { add("authorization_code"); add("refresh_token") }
            putJsonArray("response_types") { add("code") }
            put("token_endpoint_auth_method", "none")
        }.toString(), ContentType.Application.Json)
    }
}

private fun row(actor: Principal, status: McpConnectionStatus): String {
    val who = when {
        status.grant == McpOAuthGrant.CLIENT_CREDENTIALS -> "service account"
        status.shared -> "shared by the team"
        else -> "your account"
    }
    val details = status.connection?.let { connection ->
        buildString {
            if (connection.state == McpConnectionStates.CONNECTED) append("<br><small>since ${Instant.ofEpochMilli(connection.connectedAt)}</small>")
            connection.failure?.let { append("<br><small>${escape(it)}</small>") }
            connection.requiredScope?.let { append("<br><small>more permissions needed: ${escape(it)}</small>") }
        }
    }.orEmpty()
    val field = if (!status.assigned)
        """<input type="hidden" name="variantId" value="${escape(status.variantId)}">""" else """<input type="hidden" name="server" value="${escape(status.server)}">"""
    val actions = if (!status.manageable) "<small>An administrator connects it.</small>" else buildString {
        val label = when {
            status.grant == McpOAuthGrant.CLIENT_CREDENTIALS -> if (status.connection == null) "Fetch a token" else "Fetch a new token"
            status.connection == null -> "Connect"
            else -> "Reconnect"
        }
        append("""<form method="post" action="${McpOAuthService.CONNECTIONS_PATH}/connect">${csrf(actor)}$field<button>$label</button></form>""")
        if (status.connection != null) append("""<form method="post" action="${McpOAuthService.CONNECTIONS_PATH}/disconnect">${csrf(actor)}$field<button>Disconnect</button></form>""")
    }
    return """<tr><td><code>${escape(status.server)}</code> · ${escape(status.variantName)}</td><td>$who</td><td>${stateChip(status.state)}$details</td><td>$actions</td></tr>"""
}
