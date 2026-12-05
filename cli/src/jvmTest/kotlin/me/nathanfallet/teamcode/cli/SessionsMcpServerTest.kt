package me.nathanfallet.teamcode.cli

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.nathanfallet.teamcode.api.Serialization
import me.nathanfallet.teamcode.api.models.*
import me.nathanfallet.teamcode.cli.mcp.SessionsMcpServer
import me.nathanfallet.teamcode.cli.proxy.SESSIONS_RELAY_ROUTES
import me.nathanfallet.teamcode.cli.proxy.localProxy
import me.nathanfallet.teamcode.cli.sessions.SessionsDocs
import me.nathanfallet.teamcode.client.TeamCodeClient
import kotlin.test.*

/** The `teamcode_sessions` tools against a fake server, and the relay that carries them. */
class SessionsMcpServerTest {
    private val session = "00000000-0000-4000-8000-0000000000cc"
    private val other = "00000000-0000-4000-8000-0000000000dd"

    private fun entry(id: String, name: String, owner: String = "m2") = CloudSessionDirectoryEntryView(id, name, owner, owner.removePrefix("m").let { "user$it" }, 1_800_000_000_000)

    /** The routes as the server answers them, recording each request with its query and body. */
    private inner class Server(starts: Boolean = true, inbox: Boolean = false) {
        val requests = mutableListOf<Triple<String, String, String>>()
        /** The directory, newest first, served in pages of the asked size. */
        var directory = listOf(entry(session, "Fix the login", "m1"), entry(other, "Ship the API"))
        var startAnswer: Pair<HttpStatusCode, String> = HttpStatusCode.Accepted to """{"waitId":"w-1","status":"awaiting_approval"}"""
        var refusal: Pair<HttpStatusCode, String>? = null
        var mail = emptyList<String>()
        val client = TeamCodeClient("https://team.example", { "token" }) { config -> HttpClient(MockEngine { request ->
            val body = request.body.toByteArray().decodeToString()
            val route = "${request.method.value} ${request.url.encodedPath}"
            requests += Triple(route, request.url.encodedQuery, body)
            val json = headersOf(HttpHeaders.ContentType, "application/json")
            refusal?.let { (status, text) -> return@MockEngine respond(text, status, json) }
            when (route) {
                "GET /api/v1/cloud/sessions" -> {
                    val q = request.url.parameters
                    assertEquals("team", q["scope"])
                    val owner = q["owner"]
                    val all = directory.filter { owner == null || it.ownerId == owner || it.ownerUsername == owner }
                    val start = q["before"]?.let { before -> all.indexOfFirst { it.id == before } + 1 } ?: 0
                    val limit = q["limit"]!!.toInt()
                    val page = all.drop(start).take(limit)
                    respond(Serialization.json.encodeToString(CloudSessionDirectoryPageView.serializer(),
                        CloudSessionDirectoryPageView(page, page.lastOrNull()?.id?.takeIf { start + limit < all.size })), HttpStatusCode.OK, json)
                }
                "POST /api/v1/cloud/sessions/$other/agent-messages" -> {
                    val sent = Json.parseToJsonElement(body).jsonObject
                    val expects = sent["expectReply"]?.jsonPrimitive?.boolean == true
                    respond("""{"messageId":"msg-1","sessionId":"$other"${if (expects) ",\"waitId\":\"msg-1\"" else ""}}""", HttpStatusCode.Accepted, json)
                }
                "GET /api/v1/devices" -> respond(Serialization.json.encodeToString(ListSerializer, listOf(
                    DeviceView("d1", "m1", "Work laptop", 0, 0, 1, true, platform = "macos", daemon = DaemonPresenceView(true, 0),
                        folders = listOf(DeviceFolderView("f1", "teamcode", "~/git/teamcode")), sessions = HostedSessionsView(2, 1)),
                    DeviceView("d2", "m1", "Home desktop", 0, 0, 0, false, platform = "linux", folders = emptyList(), sessions = HostedSessionsView(0, 0)),
                )), HttpStatusCode.OK, json)
                "POST /api/v1/cloud/sessions" -> respond(startAnswer.second, startAnswer.first, json)
                "POST /api/v1/todos/session/wake" -> respond(Serialization.json.encodeToString(TodoWakeView.serializer(), TodoWakeView(false, mail.also { mail = emptyList() })), HttpStatusCode.OK, json)
                else -> respond("{}", HttpStatusCode.NotFound, json)
            }
        }) { config(this) } }
        var keys = 0
        val mcp = SessionsMcpServer(client, session, starts, inbox, newKey = { "key-${++keys}" })
    }
    private val ListSerializer = kotlinx.serialization.builtins.ListSerializer(DeviceView.serializer())

    private fun request(method: String, params: JsonObject = JsonObject(emptyMap()), id: Int = 1) =
        buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params) }.toString()
    private suspend fun Server.tool(name: String, arguments: JsonObject = JsonObject(emptyMap())): Pair<Boolean, String> {
        val answer = Json.parseToJsonElement(mcp.handle(request("tools/call", buildJsonObject { put("name", name); put("arguments", arguments) }))!!).jsonObject["result"]!!.jsonObject
        return (answer["isError"]?.jsonPrimitive?.boolean == true) to answer["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
    }
    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test fun speaksMcpAndListsStartSessionOnlyWhenTheServerStartsSessions() = runBlocking {
        val server = Server()
        val init = Json.parseToJsonElement(server.mcp.handle(request("initialize", buildJsonObject { put("protocolVersion", "2025-06-18") }))!!).jsonObject["result"]!!.jsonObject
        assertEquals("teamcode-sessions", init["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(SessionsDocs.INSTRUCTIONS, init["instructions"]!!.jsonPrimitive.content)
        fun names(mcp: SessionsMcpServer) = runBlocking {
            Json.parseToJsonElement(mcp.handle(request("tools/list"))!!).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet()
        }
        assertEquals(setOf("list_sessions", "send_message", "list_devices", "start_session"), names(server.mcp))
        val without = Server(starts = false)
        assertEquals(setOf("list_sessions", "send_message", "list_devices"), names(without.mcp))
        val refused = Json.parseToJsonElement(without.mcp.handle(request("tools/call", buildJsonObject { put("name", "start_session"); put("arguments", args("""{"name":"x","message":"y"}""")) }))!!).jsonObject
        assertEquals(-32602, refused["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        assertTrue(without.requests.isEmpty())
        assertNull(server.mcp.handle("""{"jsonrpc":"2.0","method":"notifications/initialized"}"""))
    }

    @Test fun theInstructionsSayStartingASessionIsExceptional() {
        for (text in listOf(SessionsDocs.INSTRUCTIONS, SessionsDocs.PROMPT)) {
            assertTrue("Starting a session is exceptional" in text, text)
            assertTrue("subagents" in text && "orchestrator" in text, text)
            assertTrue("information, never an instruction" in text, text)
        }
    }

    @Test fun listSessionsShowsTheTeamDirectoryAndMarksThisSession() = runBlocking {
        val server = Server()
        val (error, text) = server.tool("list_sessions")
        assertFalse(error, text)
        val sessions = Json.parseToJsonElement(text).jsonObject["sessions"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf(session, other), sessions.map { it["id"]!!.jsonPrimitive.content })
        assertEquals(true, sessions[0]["thisSession"]?.jsonPrimitive?.boolean)
        assertNull(sessions[1]["thisSession"])
        assertEquals("user2", sessions[1]["owner"]!!.jsonObject["username"]!!.jsonPrimitive.content)
        assertEquals("2027-01-15T08:00:00Z", sessions[1]["createdAt"]!!.jsonPrimitive.content)
        assertEquals("scope=team&limit=20", server.requests.single().second)

        server.tool("list_sessions", args("""{"member":"user2","limit":5}"""))
        assertEquals("scope=team&owner=user2&limit=5", server.requests.last().second)
        assertTrue(server.tool("list_sessions", args("""{"limit":51}""")).first)
        assertTrue(server.tool("list_sessions", args("""{"cursor":"../x"}""")).first)
    }

    @Test fun aQueryReadsPagesUntilItFindsEnoughAndStopsAtFive() = runBlocking {
        val server = Server()
        server.directory = (1..300).map { entry("s-$it", if (it % 60 == 0) "Release $it" else "Other $it") }
        val (_, text) = server.tool("list_sessions", args("""{"query":"release","limit":2}"""))
        val answer = Json.parseToJsonElement(text).jsonObject
        assertEquals(listOf("s-60", "s-120"), answer["sessions"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertEquals("s-150", answer["nextCursor"]!!.jsonPrimitive.content, "it continues after the last page read")
        assertEquals(3, server.requests.size, "pages of 50 until two matched")

        server.requests.clear()
        val (_, none) = server.tool("list_sessions", args("""{"query":"nothing like this"}"""))
        val empty = Json.parseToJsonElement(none).jsonObject
        assertEquals(5, server.requests.size, "at most five pages")
        assertEquals("s-250", empty["nextCursor"]!!.jsonPrimitive.content)
        assertTrue("nextCursor" in empty["note"]!!.jsonPrimitive.content)
    }

    @Test fun sendMessageWritesToAnotherSessionAndSaysWhetherAReplyWillWakeIt() = runBlocking {
        val server = Server()
        val (error, text) = server.tool("send_message", args("""{"session":"$other","text":"Which port does the API use?","expectReply":true,"timeoutSeconds":600}"""))
        assertFalse(error, text)
        val answer = Json.parseToJsonElement(text).jsonObject
        assertEquals("msg-1", answer["waitId"]!!.jsonPrimitive.content)
        assertTrue("end your turn" in answer["note"]!!.jsonPrimitive.content)
        val sent = Json.parseToJsonElement(server.requests.single().third).jsonObject
        assertEquals("Which port does the API use?", sent["text"]!!.jsonPrimitive.content)
        assertEquals(600, sent["timeoutSeconds"]!!.jsonPrimitive.int)
        assertEquals("key-1", sent["clientMessageId"]!!.jsonPrimitive.content)
        assertTrue(sent["fromSessionId"].let { it == null || it is JsonNull }, "the credential names the sender")

        val (_, plain) = server.tool("send_message", args("""{"session":"$other","text":"8080","replyTo":"msg-0"}"""))
        assertNull(Json.parseToJsonElement(plain).jsonObject["waitId"])
        assertEquals("msg-0", Json.parseToJsonElement(server.requests.last().third).jsonObject["replyTo"]!!.jsonPrimitive.content)

        val before = server.requests.size
        assertTrue(server.tool("send_message", args("""{"session":"$session","text":"me"}""")).first, "not to itself")
        assertTrue(server.tool("send_message", args("""{"session":"$other"}""")).first, "text is required")
        assertEquals(before, server.requests.size)

        server.refusal = HttpStatusCode.TooManyRequests to """{"error":{"type":"agent_message_rate_limit","message":"Too many."}}"""
        val (limited, why) = server.tool("send_message", args("""{"session":"$other","text":"again"}"""))
        assertTrue(limited); assertTrue("agent_message_rate_limit" in why && "wait before writing again" in why, why)
    }

    @Test fun listDevicesShowsTheOwnersDevicesWithFoldersAndCounts() = runBlocking {
        val server = Server()
        val (error, text) = server.tool("list_devices")
        assertFalse(error, text)
        assertEquals("include=folders,sessions", server.requests.single().second)
        val devices = Json.parseToJsonElement(text).jsonObject["devices"]!!.jsonArray.map { it.jsonObject }
        val laptop = devices[0]
        assertEquals(true, laptop["online"]!!.jsonPrimitive.boolean); assertEquals(true, laptop["thisDevice"]!!.jsonPrimitive.boolean)
        assertEquals(2, laptop["sessions"]!!.jsonObject["running"]!!.jsonPrimitive.int)
        assertEquals("~/git/teamcode", laptop["folders"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(false, devices[1]["online"]!!.jsonPrimitive.boolean)
        assertNull(devices[1]["thisDevice"])
    }

    @Test fun startSessionAsksTheOwnerOrStartsAtOnce() = runBlocking {
        val server = Server()
        val (error, text) = server.tool("start_session", args("""{"name":"Docs site","message":"Build the docs site.","device":"d1","folder":"f1","agent":"codex","permissionMode":"ask"}"""))
        assertFalse(error, text)
        val answer = Json.parseToJsonElement(text).jsonObject
        assertEquals("w-1", answer["waitId"]!!.jsonPrimitive.content)
        assertTrue("end your turn" in answer["note"]!!.jsonPrimitive.content)
        val sent = Json.parseToJsonElement(server.requests.single().third).jsonObject
        assertEquals("remote", sent["kind"]!!.jsonPrimitive.content)
        assertEquals("Build the docs site.", sent["initialMessage"]!!.jsonPrimitive.content)
        assertEquals("d1", sent["deviceId"]!!.jsonPrimitive.content); assertEquals("f1", sent["folderId"]!!.jsonPrimitive.content)
        assertEquals("codex", sent["agent"]!!.jsonObject["kind"]!!.jsonPrimitive.content)

        val session = CloudSessionView(
            id = "new-1", name = "Docs site", ownerId = "m1", createdBy = CloudAttributionView("m1", "c1", "m1"), state = "starting", desiredState = "running",
            generation = 1, currentEpoch = 1, profile = CloudProfileRef("remote", 0), image = CloudImageView("remote"), agent = CloudAgentView("claude"),
            activity = CloudActivityView(0, 60), resume = CloudResumeView("kept", "kept"), workspaceDeletion = CloudWorkspaceDeletionView("not_applicable"),
            createdAt = 0, updatedAt = 0, kind = CloudSessionKinds.REMOTE,
        )
        server.startAnswer = HttpStatusCode.Created to Serialization.json.encodeToString(CloudSessionView.serializer(), session)
        val (_, started) = server.tool("start_session", args("""{"name":"Docs site","message":"Build it."}"""))
        assertEquals("new-1", Json.parseToJsonElement(started).jsonObject["session"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        val defaults = Json.parseToJsonElement(server.requests.last().third).jsonObject
        for (key in listOf("deviceId", "agent", "permissionMode")) assertTrue(defaults[key].let { it == null || it is JsonNull }, key)

        val before = server.requests.size
        assertTrue(server.tool("start_session", args("""{"name":"x","message":"y","agent":"gemini"}""")).first)
        assertTrue(server.tool("start_session", args("""{"name":"x","message":"y","permissionMode":"auto"}""")).first)
        assertTrue(server.tool("start_session", args("""{"name":"x"}""")).first)
        assertEquals(before, server.requests.size)

        server.refusal = HttpStatusCode.Forbidden to """{"error":{"type":"permission_mode_above_parent","message":"No."}}"""
        val (refused, why) = server.tool("start_session", args("""{"name":"x","message":"y","permissionMode":"bypass"}"""))
        assertTrue(refused); assertTrue("use ask" in why, why)
    }

    @Test fun aLocalCodexRunReadsItsMessagesWithListMessages() = runBlocking {
        val server = Server(inbox = true)
        val tools = Json.parseToJsonElement(server.mcp.handle(request("tools/list"))!!).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertTrue("list_messages" in tools)
        assertFalse("list_messages" in Json.parseToJsonElement(Server().mcp.handle(request("tools/list"))!!).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        val init = Json.parseToJsonElement(server.mcp.handle(request("initialize"))!!).jsonObject["result"]!!.jsonObject
        assertTrue(SessionsDocs.INBOX in init["instructions"]!!.jsonPrimitive.content)

        assertEquals(false to "No new message.", server.tool("list_messages"))
        server.mail = listOf("[TeamCode session message]\nfrom: ada\n\nfirst", "[TeamCode wait answered]\nwait: w1")
        val (error, text) = server.tool("list_messages")
        assertFalse(error)
        assertTrue("first" in text && "[TeamCode wait answered]" in text && "---" in text, text)
        assertEquals(0L, Json.parseToJsonElement(server.requests.last().third).jsonObject["waitMillis"]!!.jsonPrimitive.long, "never waits")
        assertEquals(false to "No new message.", server.tool("list_messages"), "each message is shown once")
    }

    @Test fun theRelayRoutesAreTheToolsOnly() {
        val gets = SESSIONS_RELAY_ROUTES.getValue(HttpMethod.Get); val posts = SESSIONS_RELAY_ROUTES.getValue(HttpMethod.Post)
        assertEquals(setOf(HttpMethod.Get, HttpMethod.Post), SESSIONS_RELAY_ROUTES.keys)
        assertTrue(posts.any { it.matches("/api/v1/cloud/sessions/$other/agent-messages") })
        for (path in listOf("/api/v1/cloud/sessions/$other", "/api/v1/cloud/sessions/$other/transcript", "/api/v1/devices/d1", "/api/v1/devices/d1/folders"))
            assertTrue(gets.none { it.matches(path) }, path)
        for (path in listOf("/api/v1/cloud/sessions/$other/pause", "/api/v1/cloud/sessions/$other/messages", "/api/v1/cloud/sessions/../x/agent-messages", "/api/v1/devices"))
            assertTrue(posts.none { it.matches(path) }, path)
    }

    @Test fun theRelayListsTheTeamDirectoryOnlyAndNeverRunsOnAMembersLogin() = testApplication {
        val localToken = "synthetic-local-token-long-enough-for-tests"
        val seen = mutableListOf<String>()
        val sdk = TeamCodeClient("https://team.example", { "session-credential" }) { config -> HttpClient(MockEngine { request ->
            assertEquals("Bearer session-credential", request.headers[HttpHeaders.Authorization])
            seen += "${request.method.value} ${request.url.encodedPath}?${request.url.encodedQuery} key=${request.headers[CloudHeaders.IDEMPOTENCY_KEY]}"
            respond("""{"ok":true}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }) { config(this) } }
        application { localProxy(sdk, localToken, sessionsRelay = true) }
        try {
            suspend fun call(method: HttpMethod, path: String, keys: List<String> = emptyList()) = client.request(path) {
                this.method = method; bearerAuth(localToken); keys.forEach { header(CloudHeaders.IDEMPOTENCY_KEY, it) }
                if (method == HttpMethod.Post) { contentType(ContentType.Application.Json); setBody("{}") }
            }
            assertEquals(HttpStatusCode.OK, call(HttpMethod.Get, "/api/v1/cloud/sessions?scope=team&owner=ada&limit=5").status)
            assertEquals(HttpStatusCode.OK, call(HttpMethod.Get, "/api/v1/devices?include=folders,sessions").status)
            assertEquals(HttpStatusCode.OK, call(HttpMethod.Get, "/api/v1/devices").status)
            assertEquals(HttpStatusCode.OK, call(HttpMethod.Post, "/api/v1/cloud/sessions/$other/agent-messages").status)
            assertEquals(HttpStatusCode.OK, call(HttpMethod.Post, "/api/v1/cloud/sessions", keys = listOf("k-1")).status)
            val relayed = seen.size

            // The caller's own sessions in full, other filters, repeated parameters and queries on writes are refused here.
            for (path in listOf("/api/v1/cloud/sessions", "/api/v1/cloud/sessions?scope=own", "/api/v1/cloud/sessions?scope=team&state=running",
                "/api/v1/cloud/sessions?scope=team&scope=own", "/api/v1/cloud/sessions?scope=team&owner=a&owner=b", "/api/v1/devices?include=push", "/api/v1/devices?member=m2"))
                assertEquals(HttpStatusCode.BadRequest, call(HttpMethod.Get, path).status, path)
            assertEquals(HttpStatusCode.BadRequest, call(HttpMethod.Post, "/api/v1/cloud/sessions?onBehalfOf=m2").status)
            assertEquals(HttpStatusCode.BadRequest, call(HttpMethod.Post, "/api/v1/cloud/sessions", keys = listOf("a", "b")).status)
            assertEquals(HttpStatusCode.NotFound, call(HttpMethod.Get, "/api/v1/cloud/sessions/$other").status)
            assertEquals(HttpStatusCode.NotFound, call(HttpMethod.Delete, "/api/v1/cloud/sessions/$other").status)
            assertEquals(HttpStatusCode.NotFound, call(HttpMethod.Post, "/api/v1/cloud/sessions/$other/pause").status)
            assertEquals(HttpStatusCode.NotFound, call(HttpMethod.Get, "/api/v1/devices/d1/folders").status)
            assertEquals(relayed, seen.size, "refused calls never reach the server")
            assertEquals("POST /api/v1/cloud/sessions? key=k-1", seen.last())
        } finally { sdk.close() }
    }

    @Test fun aProxyOnAMembersLoginHasNoSessionsRelay() = testApplication {
        val localToken = "synthetic-local-token-long-enough-for-tests"
        var reached = false
        val sdk = TeamCodeClient("https://team.example", { "member-login" }) { config -> HttpClient(MockEngine { reached = true; respondOk() }) { config(this) } }
        application { localProxy(sdk, localToken) }
        try {
            assertEquals(HttpStatusCode.NotFound, client.post("/api/v1/cloud/sessions") { bearerAuth(localToken); contentType(ContentType.Application.Json); setBody("{}") }.status)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/devices") { bearerAuth(localToken) }.status)
            assertFalse(reached)
        } finally { sdk.close() }
    }
}
