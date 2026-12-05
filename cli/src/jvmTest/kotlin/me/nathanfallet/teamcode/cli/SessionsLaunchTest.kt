package me.nathanfallet.teamcode.cli

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.nathanfallet.teamcode.api.models.CloudSessionStarts
import me.nathanfallet.teamcode.api.models.SessionsMcpApi
import me.nathanfallet.teamcode.cli.cloud.agent.RunnerAgentTools
import me.nathanfallet.teamcode.cli.launch.*
import me.nathanfallet.teamcode.cli.remote.HostAgentTools
import me.nathanfallet.teamcode.cli.sessions.SessionsDocs
import me.nathanfallet.teamcode.client.TeamCodeClient
import kotlin.test.*

/** How the session tools reach an agent: the launch arguments, and which sessions get them. */
class SessionsLaunchTest {
    private val token = "synthetic-local-token-long-enough-for-tests"
    private val run = "11111111-2222-4333-8444-555555555555"
    private val session = "00000000-0000-4000-8000-0000000000cc"

    @Test fun claudeStartsTheSessionsServerAsStdioWithTheTokenOnlyInItsEnvironment() {
        val launch = agentLaunch("claude", listOf("--", "prompt"), 4242, token, runId = run, sessions = SessionsMcp("/opt/teamcode/teamcode", session, starts = true))
        val servers = Json.parseToJsonElement(launch.arguments[launch.arguments.indexOf("--mcp-config") + 1]).jsonObject["mcpServers"]!!.jsonObject
        assertEquals(setOf("teamcode_sessions"), servers.keys)
        val server = servers["teamcode_sessions"]!!.jsonObject
        assertEquals("stdio", server["type"]!!.jsonPrimitive.content)
        assertEquals(listOf("mcp", "sessions", "--session", session, "--starts", "--run", run), server["args"]!!.jsonArray.map { it.jsonPrimitive.content })
        val env = server["env"]!!.jsonObject
        assertEquals("http://127.0.0.1:4242", env["TEAMCODE_SESSIONS_URL"]!!.jsonPrimitive.content)
        assertEquals("\${TEAMCODE_MCP_TOKEN}", env["TEAMCODE_SESSIONS_TOKEN"]!!.jsonPrimitive.content)
        assertFalse(launch.arguments.any { it.contains(token) })
        assertEquals(token, launch.environment["TEAMCODE_MCP_TOKEN"])
        assertEquals(SessionsDocs.PROMPT, launch.arguments[launch.arguments.indexOf("--append-system-prompt") + 1])
    }

    @Test fun codexStartsTheSessionsServerWithTheTokenVariableNamedNotGiven() {
        val launch = agentLaunch("codex", listOf("exec", "--", "prompt"), 4242, token, sessions = SessionsMcp("/opt/teamcode/teamcode", session, starts = false))
        val overrides = launch.arguments.zipWithNext().filter { it.first == "-c" }.map { it.second }
        assertEquals("mcp_servers.teamcode_sessions={command=\"/opt/teamcode/teamcode\",args=[\"mcp\",\"sessions\",\"--session\",\"$session\"]," +
            "env={TEAMCODE_SESSIONS_URL=\"http://127.0.0.1:4242\",TEAMCODE_SESSIONS_TOKEN_VAR=\"TEAMCODE_LOCAL_TOKEN\"},env_vars=[\"TEAMCODE_LOCAL_TOKEN\"]}",
            overrides.single { it.startsWith("mcp_servers.teamcode_sessions=") })
        assertTrue(overrides.single { it.startsWith("developer_instructions=") }.contains("Starting a session is exceptional"))
        assertFalse(launch.arguments.any { it.contains(token) })
    }

    @Test fun aLocalCodexRunIsToldToReadItsMessages() {
        val launch = agentLaunch("codex", listOf("exec"), 4242, token, sessions = SessionsMcp("/opt/teamcode/teamcode", session, starts = false, inbox = true))
        val overrides = launch.arguments.zipWithNext().filter { it.first == "-c" }.map { it.second }
        assertTrue("\"--inbox\"" in overrides.single { it.startsWith("mcp_servers.teamcode_sessions=") })
        assertTrue("`list_messages`" in overrides.single { it.startsWith("developer_instructions=") })
        val claude = agentLaunch("claude", listOf("-p", "hi"), 4242, token, sessions = SessionsMcp("/opt/teamcode/teamcode", session, starts = false))
        assertFalse(claude.arguments.any { "--inbox" in it || "list_messages" in it }, "Claude Code's Stop hook hands the messages over")
    }

    @Test fun withoutTheSessionsServerNothingIsAdded() {
        assertFalse(agentLaunch("claude", listOf("-p", "hi"), 4242, token).arguments.any { "teamcode_sessions" in it || "send_message" in it })
        assertFalse(agentLaunch("codex", listOf("exec"), 4242, token).arguments.any { "teamcode_sessions" in it })
        assertFailsWith<IllegalArgumentException> { SessionsMcp("/opt/teamcode/teamcode", "../other", true) }
    }

    private fun client(features: List<String>, read: Pair<HttpStatusCode, String> = HttpStatusCode.OK to """{"sessions":[]}""", seen: MutableList<String> = mutableListOf()) =
        TeamCodeClient("https://team.example", { "tcex_x" }) { configure ->
            HttpClient(MockEngine { request ->
                seen += "${request.method.value} ${request.url.encodedPath}"
                val (status, body) = when (request.url.encodedPath) {
                    "/api/v1/capabilities" -> HttpStatusCode.OK to buildJsonObject { put("serverVersion", "test"); put("mode", "team"); putJsonArray("features") { features.forEach { add(it) } } }.toString()
                    "/api/v1/cloud/sessions" -> read
                    else -> HttpStatusCode.NotFound to "{}"
                }
                respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
            }) { configure(this) }
        }

    @Test fun aCloudSessionGetsTheSessionToolsOnlyWhenItsCredentialMayReadTheDirectory() = runBlocking {
        fun tools(client: TeamCodeClient, binary: String? = "/opt/teamcode/teamcode", sessionId: String? = session) =
            RunnerAgentTools(client, { throw IllegalStateException("no container") }, binary = binary, sessionId = sessionId)
        val seen = mutableListOf<String>()
        val started = assertNotNull(tools(client(listOf(SessionsMcpApi.CAPABILITY, CloudSessionStarts.CAPABILITY), seen = seen)).sessions())
        assertEquals(session, started.sessionId); assertTrue(started.starts)
        assertEquals(listOf("GET /api/v1/capabilities", "GET /api/v1/cloud/sessions"), seen, "The capability, then a read that changes nothing")
        assertFalse(assertNotNull(tools(client(listOf(SessionsMcpApi.CAPABILITY))).sessions()).starts, "A server that starts no session from a session")
        assertNull(tools(client(emptyList())).sessions(), "A server without sessions.mcp.v1")
        assertNull(tools(client(listOf(SessionsMcpApi.CAPABILITY), HttpStatusCode.Forbidden to """{"error":{"type":"credential_scope","message":"No."}}""")).sessions(), "A credential from before sessions:session")
        assertNull(tools(client(listOf(SessionsMcpApi.CAPABILITY), HttpStatusCode.ServiceUnavailable to "{}")).sessions())
        assertNull(tools(client(listOf(SessionsMcpApi.CAPABILITY)), binary = null).sessions())
        assertNull(tools(client(listOf(SessionsMcpApi.CAPABILITY)), sessionId = null).sessions())
    }

    @Test fun aRemoteSessionGetsTheSessionToolsOnlyWithItsConfinedCredential() = runBlocking {
        val features = listOf(SessionsMcpApi.CAPABILITY)
        fun tools(relay: TeamCodeClient?, sessionId: String? = session) =
            HostAgentTools(client(features), "/work", features, null, {}, sessionId = sessionId, relayClient = relay, executable = { "/usr/local/bin/teamcode" })
        val seen = mutableListOf<String>()
        assertEquals("/usr/local/bin/teamcode", assertNotNull(tools(client(features, seen = seen)).sessions()).command)
        assertEquals(listOf("GET /api/v1/cloud/sessions"), seen, "The probe goes with the session's credential")
        assertNull(tools(null).sessions(), "Never with the member's login")
        assertNull(tools(client(features, HttpStatusCode.Forbidden to """{"error":{"type":"credential_scope","message":"No."}}""")).sessions())
        assertNull(tools(client(features), sessionId = null).sessions())
    }
}
