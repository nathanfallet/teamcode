package me.nathanfallet.teamcode.infrastructure.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import java.util.Base64
import kotlinx.coroutines.runBlocking
import me.nathanfallet.teamcode.domain.mcp.*
import me.nathanfallet.teamcode.domain.team.TeamFailure
import me.nathanfallet.teamcode.domain.variants.McpClientAuth
import kotlin.test.*

/** Discovery, token requests and challenge parsing against Ktor's mock engine: no network. */
class HttpMcpOAuthTest {
    private val endpoint = "https://mcp.example.test/tenant/mcp"
    private val json = ContentType.Application.Json

    @Test fun bearerChallengesAreParsedAmongOtherSchemes() {
        val parsed = BearerChallenges.parse(401, listOf("""Basic realm="x", Bearer error="invalid_token", scope="a b", resource_metadata="https://mcp.example.test/.well-known/oauth-protected-resource""""))
        assertEquals(McpBearerChallenge(401, "invalid_token", "a b", "https://mcp.example.test/.well-known/oauth-protected-resource"), parsed)
        assertEquals(McpBearerChallenge(403, "insufficient_scope", "files:write", null), BearerChallenges.parse(403, listOf("""Bearer error="insufficient_scope",scope="files:write"""")))
        assertEquals(McpBearerChallenge(401, null, null, null), BearerChallenges.parse(401, listOf("Basic realm=\"scope=x\"")), "Parameters of another scheme are ignored")
        assertEquals(McpBearerChallenge(401, null, null, null), BearerChallenges.parse(401, emptyList()))
    }

    private fun discovery(prm: String, asMetadata: (String) -> String?, requests: MutableList<String> = mutableListOf()) = HttpMcpOAuth(HttpClient(MockEngine { request ->
        val url = request.url.toString()
        requests += url
        when {
            request.method == HttpMethod.Post && url == endpoint -> respond("", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.WWWAuthenticate, """Bearer scope="files:read""""))
            url == "https://mcp.example.test/.well-known/oauth-protected-resource/tenant/mcp" -> respond(prm, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, json.toString()))
            else -> asMetadata(url)?.let { respond(it, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, json.toString())) } ?: respond("", HttpStatusCode.NotFound)
        }
    }), McpAddressPolicy { })

    private fun server(issuer: String, extra: String = "") =
        """{"issuer":"$issuer","authorization_endpoint":"$issuer/authorize","token_endpoint":"$issuer/token","code_challenge_methods_supported":["S256"]$extra}"""

    @Test fun discoveryFollowsTheSpecificationOrderAndRefusesMismatches() = runBlocking {
        val requests = mutableListOf<String>()
        val prm = """{"resource":"$endpoint","authorization_servers":["https://auth.example.test/tenant"],"scopes_supported":["files:read"]}"""
        val found = discovery(prm, { url -> if (url == "https://auth.example.test/tenant/.well-known/openid-configuration") server("https://auth.example.test/tenant") else null }, requests).discover(endpoint)
        assertEquals(endpoint, found.resource)
        assertEquals("files:read", found.challengeScope)
        assertEquals("https://auth.example.test/tenant/token", found.server.tokenEndpoint)
        assertEquals(listOf(
            endpoint, "https://mcp.example.test/.well-known/oauth-protected-resource/tenant/mcp",
            "https://auth.example.test/.well-known/oauth-authorization-server/tenant", "https://auth.example.test/.well-known/openid-configuration/tenant",
            "https://auth.example.test/tenant/.well-known/openid-configuration",
        ), requests, "Path insertion first, then OpenID Connect, then path appending")

        val mismatch = assertFailsWith<TeamFailure> {
            discovery(prm, { server("https://other.example.test/tenant") }).discover(endpoint)
        }
        assertEquals("mcp_oauth_discovery", mismatch.code)
        assertFailsWith<TeamFailure>("A resource for another server is refused") {
            discovery("""{"resource":"https://mcp.example.test/other","authorization_servers":["https://auth.example.test/tenant"]}""", { server("https://auth.example.test/tenant") }).discover(endpoint)
        }
        assertFailsWith<TeamFailure>("Endpoints must be HTTPS") {
            discovery(prm, { server("https://auth.example.test/tenant").replace("\"token_endpoint\":\"https", "\"token_endpoint\":\"http") }).discover(endpoint)
        }
    }

    @Test fun tokenRequestsAuthenticateTheClientAndKeepOnlyTheErrorCode() = runBlocking {
        var form = ""; var authorization: String? = null
        var answer = """{"access_token":"synthetic-access","token_type":"bearer","expires_in":60,"refresh_token":"synthetic-refresh"}"""
        var status = HttpStatusCode.OK
        val oauth = HttpMcpOAuth(HttpClient(MockEngine { request ->
            form = String((request.body as OutgoingContent.ByteArrayContent).bytes())
            authorization = request.headers[HttpHeaders.Authorization]
            respond(answer, status, headersOf(HttpHeaders.ContentType, json.toString()))
        }), McpAddressPolicy { }, clock = { 1_000 })
        val confidential = McpOAuthClient("client id", "secret:value", McpClientAuth.CLIENT_SECRET_BASIC, McpClientRegistration.PRESET)
        val issued = oauth.token("https://auth.example.test/token", confidential, mapOf("grant_type" to "client_credentials", "resource" to endpoint)) as McpTokenResult.Issued
        assertEquals("synthetic-access", issued.tokens.accessToken)
        assertEquals(61_000L, issued.tokens.expiresAt)
        assertEquals("Basic " + Base64.getEncoder().encodeToString("client+id:secret%3Avalue".encodeToByteArray()), authorization, "RFC 6749 2.3.1 form-encodes both parts")
        assertFalse(form.contains("client_secret"))
        assertTrue(form.contains("resource=https%3A%2F%2Fmcp.example.test%2Ftenant%2Fmcp"), form)

        oauth.token("https://auth.example.test/token", McpOAuthClient("public", null, McpClientAuth.NONE, McpClientRegistration.DYNAMIC), mapOf("grant_type" to "refresh_token"))
        assertNull(authorization); assertTrue(form.contains("client_id=public"))

        answer = """{"error":"invalid_grant","error_description":"synthetic description"}"""; status = HttpStatusCode.BadRequest
        val refused = oauth.token("https://auth.example.test/token", confidential, mapOf("grant_type" to "refresh_token")) as McpTokenResult.Rejected
        assertEquals("invalid_grant", refused.error)
        status = HttpStatusCode.InternalServerError
        assertEquals("mcp_oauth_unreachable", assertFailsWith<TeamFailure> { oauth.token("https://auth.example.test/token", confidential, emptyMap()) }.code)
        answer = """{"access_token":"synthetic-access","token_type":"mac"}"""; status = HttpStatusCode.OK
        assertFailsWith<TeamFailure>("Only bearer tokens can be sent") { oauth.token("https://auth.example.test/token", confidential, emptyMap()) }
    }
}
