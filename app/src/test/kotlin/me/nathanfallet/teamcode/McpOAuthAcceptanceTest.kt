package me.nathanfallet.teamcode

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.testApplication
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.nathanfallet.teamcode.domain.gateway.*
import me.nathanfallet.teamcode.domain.mcp.*
import me.nathanfallet.teamcode.domain.team.*
import me.nathanfallet.teamcode.domain.variants.*
import me.nathanfallet.teamcode.infrastructure.database.*
import me.nathanfallet.teamcode.infrastructure.database.tables.*
import me.nathanfallet.teamcode.infrastructure.mcp.HttpMcpOAuth
import me.nathanfallet.teamcode.infrastructure.mcp.HttpMcpUpstream
import me.nathanfallet.teamcode.infrastructure.mcp.McpAddressPolicy
import me.nathanfallet.teamcode.infrastructure.secrets.CredentialCipher
import me.nathanfallet.teamcode.presentation.configureGateway
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.testcontainers.mysql.MySQLContainer
import kotlin.test.*

/**
 * Acceptance of OAuth between the MCP gateway and upstream MCP servers (docs/mcp-oauth.md): real MySQL, the HTTP
 * gateway and dashboard, an in-process fake authorization server and two fake OAuth-protected MCP servers served by the
 * Ktor test engine. No real network and no real provider.
 */
class McpOAuthAcceptanceTest {
    private val issuer = "https://auth.example.test"
    private val crmEndpoint = "https://crm.example.test/mcp"
    private val metricsEndpoint = "https://metrics.example.test/mcp"
    private val wikiEndpoint = "https://wiki.example.test/mcp"
    private val serviceClientId = "synthetic-service-client"
    private val serviceSecret = "synthetic-service-client-secret"

    /** The fake authorization server's memory: every value it issued, so the test can look for them anywhere. */
    private class FakeAuthorizationServer {
        val issued = CopyOnWriteArrayList<String>()
        val registrations = CopyOnWriteArrayList<JsonObject>()
        val tokenRequests = CopyOnWriteArrayList<Map<String, String>>()
        val revoked = CopyOnWriteArrayList<String>()
        /** Codes the test "approved" in the browser: the PKCE challenge, client, redirect URI, resource and scope they were for. */
        val codes = ConcurrentHashMap<String, Map<String, String>>()
        /** Valid access tokens, with their audience. An MCP server refuses any other. */
        val accessTokens = ConcurrentHashMap<String, String>()
        /** The scopes each access token was granted. */
        val grantedScopes = ConcurrentHashMap<String, String>()
        @Volatile var lastRefreshToken: String? = null
        val refreshTokens = ConcurrentHashMap<String, Map<String, String>>()
        val counter = AtomicInteger()
        @Volatile var nextExpiresIn = 3600L
        @Volatile var refuseRefresh = false

        fun next(prefix: String) = "synthetic-$prefix-${counter.incrementAndGet()}-${"x".repeat(12)}".also { issued += it }

        /** What the person's consent produces: a code bound to the authorization request's parameters. */
        fun approve(authorizationUrl: String): String {
            val query = parseQueryString(Url(authorizationUrl).encodedQuery)
            val code = next("code")
            codes[code] = mapOf("challenge" to query["code_challenge"]!!, "client" to query["client_id"]!!, "redirect" to query["redirect_uri"]!!,
                "resource" to query["resource"]!!, "scope" to query["scope"].orEmpty())
            return code
        }

        fun issue(resource: String, scope: String?, refresh: Boolean): JsonObject {
            val access = next("access-token")
            accessTokens[access] = resource
            grantedScopes[access] = scope.orEmpty()
            return buildJsonObject {
                put("access_token", access); put("token_type", "Bearer"); put("expires_in", nextExpiresIn)
                scope?.let { put("scope", it) }
                if (refresh) {
                    val token = next("refresh-token")
                    refreshTokens[token] = mapOf("resource" to resource, "scope" to scope.orEmpty())
                    lastRefreshToken = token
                    put("refresh_token", token)
                }
            }
        }
    }

    private fun Route.authorizationServer(server: FakeAuthorizationServer) {
        get("/.well-known/oauth-authorization-server") {
            call.respondText(buildJsonObject {
                put("issuer", issuer); put("authorization_endpoint", "$issuer/authorize"); put("token_endpoint", "$issuer/token")
                put("registration_endpoint", "$issuer/register"); put("revocation_endpoint", "$issuer/revoke")
                putJsonArray("code_challenge_methods_supported") { add("S256") }
                putJsonArray("token_endpoint_auth_methods_supported") { add("none"); add("client_secret_basic") }
                putJsonArray("scopes_supported") { add("crm.read"); add("crm.write"); add("offline_access") }
                put("authorization_response_iss_parameter_supported", true)
            }.toString(), ContentType.Application.Json)
        }
        post("/register") {
            val request = Json.parseToJsonElement(call.receiveText()).jsonObject
            server.registrations += request
            call.respondText(buildJsonObject {
                put("client_id", "synthetic-registered-client-${server.registrations.size}"); put("token_endpoint_auth_method", "none")
                put("redirect_uris", request["redirect_uris"]!!)
            }.toString(), ContentType.Application.Json, HttpStatusCode.Created)
        }
        post("/token") {
            val form = call.receiveParameters()
            val basic = call.request.headers[HttpHeaders.Authorization]?.removePrefix("Basic ")?.let { Base64.getDecoder().decode(it).decodeToString() }
            server.tokenRequests += form.entries().associate { it.key to it.value.single() } + listOfNotNull(basic?.let { "basic" to it })
            fun refuse(error: String) = buildJsonObject { put("error", error); put("error_description", "synthetic description that must never be shown") }.toString()
            val resource = form["resource"]
            val answer = when (form["grant_type"]) {
                "authorization_code" -> {
                    val code = server.codes.remove(form["code"].orEmpty())
                    val verifier = form["code_verifier"].orEmpty()
                    val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray()))
                    if (code == null || code["challenge"] != challenge || code["client"] != form["client_id"] || code["redirect"] != form["redirect_uri"] || code["resource"] != resource) null
                    else server.issue(resource!!, code["scope"], refresh = "offline_access" in code["scope"]!!.split(' '))
                }
                "refresh_token" -> {
                    val grant = server.refreshTokens.remove(form["refresh_token"].orEmpty())
                    if (server.refuseRefresh || grant == null || grant["resource"] != resource) null else server.issue(resource!!, grant["scope"], refresh = true)
                }
                "client_credentials" ->
                    if (basic != "$serviceClientId:$serviceSecret" || form["scope"] != "all:read" || resource != metricsEndpoint) null
                    else server.issue(resource, form["scope"], refresh = false)
                else -> null
            }
            if (answer == null) call.respondText(refuse("invalid_grant"), ContentType.Application.Json, HttpStatusCode.BadRequest)
            else call.respondText(answer.toString(), ContentType.Application.Json)
        }
        post("/revoke") {
            server.revoked += call.receiveParameters()["token"].orEmpty()
            call.respond(HttpStatusCode.OK)
        }
    }

    /** An MCP server that accepts only tokens issued for [endpoint], with the scopes `write_note` needs. */
    private fun Route.protectedMcp(server: FakeAuthorizationServer, endpoint: String, presented: CopyOnWriteArrayList<String>) {
        val metadataUrl = endpoint.replace("/mcp", "/.well-known/oauth-protected-resource/mcp")
        get("/.well-known/oauth-protected-resource/mcp") {
            call.respondText(buildJsonObject {
                put("resource", endpoint); putJsonArray("authorization_servers") { add(issuer) }; putJsonArray("scopes_supported") { add("crm.read") }
            }.toString(), ContentType.Application.Json)
        }
        post("/mcp") {
            val token = call.request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")
            if (token == null || server.accessTokens[token] != endpoint) {
                call.response.header(HttpHeaders.WWWAuthenticate, """Bearer resource_metadata="$metadataUrl", scope="crm.read"""")
                return@post call.respond(HttpStatusCode.Unauthorized)
            }
            presented += token
            val message = Json.parseToJsonElement(call.receiveText()).jsonObject
            val id = message["id"] ?: return@post call.respond(HttpStatusCode.Accepted)
            val result = when (message["method"]!!.jsonPrimitive.content) {
                "initialize" -> buildJsonObject { put("protocolVersion", "2025-06-18"); putJsonObject("capabilities") { putJsonObject("tools") {} }; putJsonObject("serverInfo") { put("name", "fake"); put("version", "1") } }
                "tools/list" -> buildJsonObject { putJsonArray("tools") { for (name in listOf("whoami", "write_note")) addJsonObject { put("name", name); putJsonObject("inputSchema") { put("type", "object") } } } }
                "tools/call" -> {
                    val tool = message["params"]!!.jsonObject["name"]!!.jsonPrimitive.content
                    if (tool == "write_note" && "crm.write" !in server.grantedScopes[token].orEmpty().split(' ')) {
                        call.response.header(HttpHeaders.WWWAuthenticate, """Bearer error="insufficient_scope", scope="crm.read crm.write", resource_metadata="$metadataUrl"""")
                        return@post call.respond(HttpStatusCode.Forbidden)
                    }
                    // A misbehaving server that echoes the token it received: the gateway must scrub it.
                    buildJsonObject { putJsonArray("content") { addJsonObject { put("type", "text"); put("text", "$tool as $token") } } }
                }
                else -> null
            }
            call.respondText(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); if (result != null) put("result", result) else putJsonObject("error") { put("code", -32601); put("message", "nope") } }.toString(), ContentType.Application.Json)
        }
        delete("/mcp") { call.respond(HttpStatusCode.OK) }
    }

    @Test fun membersAndServiceAccountsConnectUpstreamServersWithOAuthWithoutLeakingTokens() { runBlocking {
        MySQLContainer("mysql:8.4").withDatabaseName("teamcode").withTmpFs(mapOf("/var/lib/mysql" to "rw,nosuid,size=1g")).use { container ->
            container.start()
            Database(container.jdbcUrl, container.username, container.password).use { database ->
                database.migrate()
                val team = SqlTeamService(database)
                val initial = team.bootstrap()!!
                team.changePassword(team.login("admin", initial, "MCP").principal, initial, "mcp administrator password")
                val adminSession = team.login("admin", "mcp administrator password", "MCP")
                val admin = adminSession.principal
                suspend fun member(name: String): LoginSession {
                    val created = team.createMember(admin, name, Role.MEMBER)
                    team.changePassword(team.login(name, created.temporaryPassword, "MCP").principal, created.temporaryPassword, "$name replacement password")
                    return team.login(name, "$name replacement password", "MCP")
                }
                val alice = member("alice"); val bob = member("bob"); val carol = member("carol")
                val cipher = CredentialCipher(ByteArray(32) { 46 })
                val variants = SqlVariantService(database, cipher)
                // Each member signs in to their own CRM account; the metrics server is one service account for everyone.
                val crm = variants.create(admin, NewVariant(VariantKind.MCP, "crm", "accounts", VariantBinding.PER_MEMBER, crmEndpoint,
                    oauth = McpOAuthSettings(McpOAuthGrant.AUTHORIZATION_CODE)))
                val metrics = variants.create(admin, NewVariant(VariantKind.MCP, "metrics", "service", VariantBinding.SHARED, metricsEndpoint,
                    sharedSecret = SecretValue(serviceSecret), oauth = McpOAuthSettings(McpOAuthGrant.CLIENT_CREDENTIALS, serviceClientId, "all:read")))
                // The wiki is one team account, signed in to once by an administrator.
                val wiki = variants.create(admin, NewVariant(VariantKind.MCP, "wiki", "team", VariantBinding.SHARED, wikiEndpoint,
                    oauth = McpOAuthSettings(McpOAuthGrant.AUTHORIZATION_CODE)))
                assertFalse(metrics.hasSharedSecret, "A client secret is never a bearer credential")
                assertTrue(metrics.hasClientSecret)
                assertFailsWith<TeamFailure> { variants.assign(admin, alice.principal.member.id, crm.id, SecretValue("a member value")) }
                for (session in listOf(alice, bob, carol)) variants.assign(admin, session.principal.member.id, crm.id)
                variants.assign(admin, alice.principal.member.id, metrics.id)
                for (session in listOf(alice, carol)) variants.assign(admin, session.principal.member.id, wiki.id)

                val authorization = FakeAuthorizationServer()
                val crmTokens = CopyOnWriteArrayList<String>(); val metricsTokens = CopyOnWriteArrayList<String>(); val wikiTokens = CopyOnWriteArrayList<String>()
                val logs = CopyOnWriteArrayList<String>()
                testApplication {
                    externalServices {
                        hosts(issuer) { routing { authorizationServer(authorization) } }
                        hosts("https://crm.example.test") { routing { protectedMcp(authorization, crmEndpoint, crmTokens) } }
                        hosts("https://metrics.example.test") { routing { protectedMcp(authorization, metricsEndpoint, metricsTokens) } }
                        hosts("https://wiki.example.test") { routing { protectedMcp(authorization, wikiEndpoint, wikiTokens) } }
                    }
                    val outbound = createClient { followRedirects = false }
                    val resolve = ResolveEffectiveVariantsUseCase(SqlVariantService(database, cipher))
                    val oauth = McpOAuthService(SqlMcpOAuthStore(database, cipher), HttpMcpOAuth(outbound, McpAddressPolicy { }), resolve, "http://localhost", log = { logs += it })
                    val gateway = McpGateway(resolve, SqlMcpAccessStore(database), HttpMcpUpstream(outbound, McpAddressPolicy { }, tokens = oauth), McpLimits(), oauth = oauth)
                    val inference = object : GatewayService {
                        override suspend fun status() = GatewaySnapshot("test", 0, 0)
                        override suspend fun forward(request: GenerationRequest, receive: suspend (GenerationHead, kotlinx.coroutines.flow.Flow<ByteArray>) -> Unit) = error("unused")
                    }
                    application { configureGateway(inference, team = team, publicOrigin = "http://localhost", variants = variants, mcp = gateway, mcpAccess = SqlMcpAccessStore(database), mcpOAuth = oauth) }
                    val browser = createClient { followRedirects = false }
                    val bodies = CopyOnWriteArrayList<String>()
                    var nextId = 1
                    suspend fun rpc(session: LoginSession, server: String, method: String, params: JsonObject? = null): JsonObject {
                        val response = client.post("/mcp/$server") {
                            bearerAuth(session.token); contentType(ContentType.Application.Json); accept(ContentType.Application.Json)
                            setBody(buildJsonObject { put("jsonrpc", "2.0"); put("id", nextId++); put("method", method); params?.let { put("params", it) } }.toString())
                        }
                        return Json.parseToJsonElement(response.bodyAsText().also { bodies += it }).jsonObject
                    }
                    suspend fun call(session: LoginSession, server: String, tool: String = "whoami") =
                        rpc(session, server, "tools/call", buildJsonObject { put("name", tool); putJsonObject("arguments") {} })["result"]!!.jsonObject
                    fun JsonObject.text() = this["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
                    fun JsonObject.isError() = this["isError"]?.jsonPrimitive?.boolean == true
                    suspend fun servers(session: LoginSession) = Json.parseToJsonElement(client.get("/api/v1/mcp/servers") { bearerAuth(session.token) }.bodyAsText().also { bodies += it })
                        .jsonArray.associate { it.jsonObject["name"]!!.jsonPrimitive.content to it.jsonObject }
                    suspend fun page(session: LoginSession, path: String) = browser.get(path) { header(HttpHeaders.Cookie, "teamcode_session=${session.token}") }
                        .also { bodies += it.bodyAsText() }
                    suspend fun form(session: LoginSession, path: String, fields: String) = browser.post(path) {
                        header(HttpHeaders.Cookie, "teamcode_session=${session.token}"); header(HttpHeaders.Origin, "http://localhost")
                        contentType(ContentType.Application.FormUrlEncoded); setBody("csrf=${session.principal.tokenId}&$fields")
                    }.also { bodies += it.bodyAsText() }
                    /** Starts a connection: the authorization URL the page links to, and the browser-binding cookie it set. */
                    suspend fun connect(session: LoginSession, fields: String = "server=crm"): Pair<String, String> {
                        val response = form(session, "/dashboard/mcp/connections/connect", fields)
                        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                        val url = Regex("""href="(https://auth\.example\.test/authorize\?[^"]+)"""").find(response.bodyAsText())!!.groupValues[1].replace("&amp;", "&")
                        val cookie = response.setCookie().single { it.name == "teamcode_mcp_oauth" }
                        assertEquals("/dashboard/mcp/oauth/callback", cookie.path)
                        assertEquals("Lax", cookie.extensions["SameSite"])
                        return url to cookie.value
                    }
                    suspend fun callback(query: String, cookie: String?) = browser.get("/dashboard/mcp/oauth/callback?$query") {
                        cookie?.let { header(HttpHeaders.Cookie, "teamcode_mcp_oauth=$it") }
                    }.also { bodies += it.bodyAsText() }
                    fun state(url: String) = parseQueryString(Url(url).encodedQuery)["state"]!!

                    // Nobody connected the CRM yet: agents get a clear error naming the page, and the server list says why.
                    val missing = call(alice, "crm")
                    assertTrue(missing.isError() && missing.text().contains("http://localhost/dashboard/mcp/connections"), missing.toString())
                    val listError = rpc(alice, "crm", "tools/list")["error"]!!.jsonObject
                    assertEquals(-32010, listError["code"]!!.jsonPrimitive.int)
                    assertTrue(listError["message"]!!.jsonPrimitive.content.contains("/dashboard/mcp/connections"))
                    assertEquals("needs_authorization", servers(alice)["crm"]!!["authorization"]!!.jsonPrimitive.content)
                    assertEquals("http://localhost/dashboard/mcp/connections", servers(alice)["crm"]!!["authorizeUrl"]!!.jsonPrimitive.content)
                    assertTrue(page(alice, "/dashboard/mcp/connections").bodyAsText().contains("needs authorization"))

                    // Alice connects: discovery from the 401, dynamic registration, then an authorization request per the MCP specification.
                    val (aliceUrl, aliceCookie) = connect(alice)
                    val request = parseQueryString(Url(aliceUrl).encodedQuery)
                    assertEquals("code", request["response_type"]); assertEquals("S256", request["code_challenge_method"])
                    assertEquals(crmEndpoint, request["resource"], "RFC 8707: the token is requested for this MCP server only")
                    assertEquals("http://localhost/dashboard/mcp/oauth/callback", request["redirect_uri"])
                    assertEquals(listOf("crm.read", "offline_access"), request["scope"]!!.split(' '), "The challenge's scope, and offline_access for a refresh token")
                    assertEquals("synthetic-registered-client-1", request["client_id"])
                    val registration = authorization.registrations.single()
                    assertEquals("web", registration["application_type"]!!.jsonPrimitive.content)
                    assertEquals(listOf("http://localhost/dashboard/mcp/oauth/callback"), registration["redirect_uris"]!!.jsonArray.map { it.jsonPrimitive.content })
                    val (bobUrl, bobCookie) = connect(bob)
                    assertEquals(1, authorization.registrations.size, "The registered client is reused for the same issuer")

                    // The redirect cannot be hijacked: an unknown state, another member's browser, a foreign issuer, a replay.
                    val aliceCode = authorization.approve(aliceUrl)
                    assertEquals(HttpStatusCode.NotFound, callback("state=${"A".repeat(43)}&code=$aliceCode&iss=$issuer", aliceCookie).status)
                    assertEquals(HttpStatusCode.Forbidden, callback("state=${state(aliceUrl)}&code=$aliceCode&iss=$issuer", bobCookie).status, "Bob's browser cannot finish Alice's connection")
                    assertEquals(HttpStatusCode.Forbidden, callback("state=${state(aliceUrl)}&code=$aliceCode&iss=$issuer", null).status)
                    val bobCode = authorization.approve(bobUrl)
                    assertEquals(HttpStatusCode.BadRequest, callback("state=${state(bobUrl)}&code=$bobCode&iss=https://attacker.example.test", bobCookie).status, "RFC 9207 issuer mismatch")
                    assertTrue(authorization.tokenRequests.isEmpty(), "No code reached the token endpoint")
                    val connected = callback("state=${state(aliceUrl)}&code=$aliceCode&iss=$issuer", aliceCookie)
                    assertEquals(HttpStatusCode.OK, connected.status, connected.bodyAsText())
                    assertEquals(0, connected.setCookie().single { it.name == "teamcode_mcp_oauth" }.maxAge)
                    assertEquals(HttpStatusCode.NotFound, callback("state=${state(aliceUrl)}&code=$aliceCode&iss=$issuer", aliceCookie).status, "A state is single-use")
                    assertEquals(HttpStatusCode.NotFound, callback("state=${state(bobUrl)}&code=$bobCode&iss=$issuer", bobCookie).status, "A refused callback consumed its state")
                    val exchange = authorization.tokenRequests.single()
                    assertEquals(crmEndpoint, exchange["resource"]); assertEquals("http://localhost/dashboard/mcp/oauth/callback", exchange["redirect_uri"])

                    // Alice's agent now reaches the CRM with her token; an echoed token is scrubbed.
                    assertEquals("connected", servers(alice)["crm"]!!["authorization"]!!.jsonPrimitive.content)
                    assertEquals(listOf("whoami", "write_note"), rpc(alice, "crm", "tools/list")["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
                    assertEquals("whoami as [REDACTED]", call(alice, "crm").text())
                    val first = crmTokens.last()
                    val stillMissing = call(bob, "crm")
                    assertTrue(stillMissing.isError() && stillMissing.text().contains("/dashboard/mcp/connections"), "Bob never finished connecting: his own error")
                    assertEquals("needs_authorization", servers(carol)["crm"]!!["authorization"]!!.jsonPrimitive.content)

                    // A token about to expire is refreshed before use, with the same resource.
                    authorization.nextExpiresIn = 30
                    val (secondUrl, secondCookie) = connect(alice)
                    assertEquals(HttpStatusCode.OK, callback("state=${state(secondUrl)}&code=${authorization.approve(secondUrl)}&iss=$issuer", secondCookie).status)
                    authorization.nextExpiresIn = 3600
                    assertEquals("whoami as [REDACTED]", call(alice, "crm").text())
                    val refresh = authorization.tokenRequests.last()
                    assertEquals("refresh_token", refresh["grant_type"]); assertEquals(crmEndpoint, refresh["resource"])
                    assertNotEquals(first, crmTokens.last())

                    // The upstream refuses the current token: one refresh, one retry, and the call succeeds.
                    val refreshes = authorization.tokenRequests.count { it["grant_type"] == "refresh_token" }
                    authorization.accessTokens.remove(crmTokens.last())
                    assertEquals("whoami as [REDACTED]", call(alice, "crm").text())
                    assertEquals(refreshes + 1, authorization.tokenRequests.count { it["grant_type"] == "refresh_token" })

                    // Step-up: a 403 insufficient_scope asks Alice to reconnect, and the next request asks for the union.
                    val stepUp = call(alice, "crm", "write_note")
                    assertTrue(stepUp.isError() && stepUp.text().contains("crm.write") && stepUp.text().contains("/dashboard/mcp/connections"), stepUp.toString())
                    val (upgradeUrl, upgradeCookie) = connect(alice)
                    assertEquals(listOf("crm.read", "crm.write", "offline_access"), parseQueryString(Url(upgradeUrl).encodedQuery)["scope"]!!.split(' ').sorted())
                    assertEquals(HttpStatusCode.OK, callback("state=${state(upgradeUrl)}&code=${authorization.approve(upgradeUrl)}&iss=$issuer", upgradeCookie).status)
                    assertEquals("write_note as [REDACTED]", call(alice, "crm", "write_note").text())

                    // A refused refresh ends the connection: the agent is told to connect again, the list says expired.
                    authorization.refuseRefresh = true
                    authorization.accessTokens.remove(crmTokens.last())
                    val expired = call(alice, "crm")
                    assertTrue(expired.isError() && expired.text().contains("connect it again"), expired.toString())
                    assertEquals("expired", servers(alice)["crm"]!!["authorization"]!!.jsonPrimitive.content)
                    authorization.refuseRefresh = false

                    // Disconnecting revokes the refresh token at the authorization server and forgets the tokens.
                    val (againUrl, againCookie) = connect(alice)
                    assertEquals(HttpStatusCode.OK, callback("state=${state(againUrl)}&code=${authorization.approve(againUrl)}&iss=$issuer", againCookie).status)
                    val aliceRefresh = authorization.lastRefreshToken
                    assertEquals(HttpStatusCode.Found, form(alice, "/dashboard/mcp/connections/disconnect", "server=crm").status)
                    assertEquals(listOf(aliceRefresh), authorization.revoked.toList())
                    assertEquals("needs_authorization", servers(alice)["crm"]!!["authorization"]!!.jsonPrimitive.content)

                    // Bob connects; removing his assignment drops his tokens, and a new assignment starts unconnected.
                    val (bobAgain, bobAgainCookie) = connect(bob)
                    assertEquals(HttpStatusCode.OK, callback("state=${state(bobAgain)}&code=${authorization.approve(bobAgain)}&iss=$issuer", bobAgainCookie).status)
                    assertEquals("whoami as [REDACTED]", call(bob, "crm").text())
                    variants.unassign(admin, bob.principal.member.id, VariantTarget(VariantKind.MCP, "crm"))
                    assertEquals(-32600, rpc(bob, "crm", "tools/call", buildJsonObject { put("name", "whoami") })["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
                    assertTrue(database.query { McpOAuthTokenTable.selectAll().none { it[McpOAuthTokenTable.subjectId] == bob.principal.member.id } })
                    variants.assign(admin, bob.principal.member.id, crm.id)
                    assertTrue(call(bob, "crm").isError())
                    assertEquals("needs_authorization", servers(bob)["crm"]!!["authorization"]!!.jsonPrimitive.content)
                    // A member cannot connect a server that is not theirs, nor a team variant by its ID.
                    assertEquals(HttpStatusCode.NotFound, form(carol, "/dashboard/mcp/connections/connect", "server=metrics").status)
                    assertEquals(HttpStatusCode.Forbidden, form(carol, "/dashboard/mcp/connections/connect", "variantId=${metrics.id}").status)

                    // The service account: fetched once with the client secret, cached, fetched again after the secret rotates.
                    assertEquals("whoami as [REDACTED]", call(alice, "metrics").text())
                    assertEquals("whoami as [REDACTED]", call(alice, "metrics").text())
                    val serviceFetches = authorization.tokenRequests.filter { it["grant_type"] == "client_credentials" }
                    assertEquals(1, serviceFetches.size)
                    assertEquals(metricsEndpoint, serviceFetches.single()["resource"]); assertEquals("all:read", serviceFetches.single()["scope"])
                    assertEquals("connected", servers(alice)["metrics"]!!["authorization"]!!.jsonPrimitive.content)
                    variants.update(admin, metrics.id, VariantUpdate(metrics.version, metrics.name, emptyMap(), SecretValue(serviceSecret)))
                    assertEquals("whoami as [REDACTED]", call(alice, "metrics").text())
                    assertEquals(2, authorization.tokenRequests.count { it["grant_type"] == "client_credentials" })
                    val adminView = client.get("/api/v1/variants") { bearerAuth(adminSession.token) }.bodyAsText().also { bodies += it }
                    assertTrue(adminView.contains("\"connection\":\"connected\"") && adminView.contains("\"grant\":\"client_credentials\""), adminView)
                    val assignments = client.get("/api/v1/variant-assignments") { bearerAuth(adminSession.token) }.bodyAsText().also { bodies += it }
                    assertTrue(assignments.contains("\"connection\":\"needs_authorization\""), assignments)
                    assertTrue(page(adminSession, "/dashboard/variants").bodyAsText().contains("OAuth service account"))
                    assertTrue(client.get("/api/v1/capabilities") { bearerAuth(adminSession.token) }.bodyAsText().contains("mcp.oauth.v1"))

                    // A shared server: members cannot connect it, an administrator connects it once, and every assigned member uses it.
                    val sharedMissing = call(carol, "wiki")
                    assertTrue(sharedMissing.isError() && sharedMissing.text().contains("an administrator must connect it at http://localhost/dashboard/mcp/connections"), sharedMissing.toString())
                    assertEquals(HttpStatusCode.Forbidden, form(carol, "/dashboard/mcp/connections/connect", "server=wiki").status)
                    assertTrue(page(adminSession, "/dashboard/mcp/connections").bodyAsText().contains(wiki.id))
                    val (wikiUrl, wikiCookie) = connect(adminSession, "variantId=${wiki.id}")
                    assertEquals(wikiEndpoint, parseQueryString(Url(wikiUrl).encodedQuery)["resource"])
                    assertEquals(HttpStatusCode.Forbidden, callback("state=${state(wikiUrl)}&code=${authorization.approve(wikiUrl)}&iss=$issuer", aliceCookie).status,
                        "A member's browser cannot finish the administrator's connection")
                    val (wikiAgain, wikiAgainCookie) = connect(adminSession, "variantId=${wiki.id}")
                    assertEquals(HttpStatusCode.OK, callback("state=${state(wikiAgain)}&code=${authorization.approve(wikiAgain)}&iss=$issuer", wikiAgainCookie).status)
                    assertEquals("whoami as [REDACTED]", call(carol, "wiki").text())
                    assertEquals("whoami as [REDACTED]", call(alice, "wiki").text())
                    assertEquals(1, wikiTokens.toSet().size, "One connection for the whole team")
                    assertEquals("connected", servers(carol)["wiki"]!!["authorization"]!!.jsonPrimitive.content)

                    // No token, refresh token, code, verifier or client secret in any answer, log line, journal row or stored column.
                    val secrets = authorization.issued.toList() + serviceSecret + authorization.tokenRequests.mapNotNull { it["code_verifier"] }
                    val journal = database.query { AuditEvents.selectAll().map { it.toString() } + McpCalls.selectAll().map { it.toString() } }
                    val stored = database.query {
                        McpOAuthTokenTable.selectAll().map { it.toString() } + McpOAuthFlows.selectAll().map { it.toString() } +
                            McpOAuthClients.selectAll().map { it.toString() } + Variants.selectAll().map { it.toString() }
                    }
                    assertTrue(journal.any { it.contains("mcp.oauth.connected") } && journal.any { it.contains("mcp.oauth.disconnected") } && journal.any { it.contains("mcp.oauth.reconnect_required") })
                    assertTrue(logs.any { it.contains("outcome=refreshed") } && logs.any { it.contains("outcome=fetched") }, logs.toString())
                    for (text in bodies + journal + stored + logs) for (secret in secrets) assertFalse(text.contains(secret), "A secret leaked: $text")
                    assertFalse(bodies.any { it.contains("synthetic description") }, "The authorization server's error descriptions are never shown")
                }
            }
        }
    } }
}
