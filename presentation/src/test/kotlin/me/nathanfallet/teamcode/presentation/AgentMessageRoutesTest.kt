package me.nathanfallet.teamcode.presentation

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import me.nathanfallet.teamcode.api.Serialization
import me.nathanfallet.teamcode.api.models.*
import me.nathanfallet.teamcode.domain.cloud.CloudRuntime
import me.nathanfallet.teamcode.domain.cloud.CloudRuntimeService
import me.nathanfallet.teamcode.domain.gateway.*
import me.nathanfallet.teamcode.domain.team.*
import me.nathanfallet.teamcode.domain.waits.*
import kotlin.test.*

/** The agent message route decodes, authorizes by credential and encodes; the rules are the domain's (AgentMessageService). */
class AgentMessageRoutesTest {
    private class Store : WaitStore {
        val waits = linkedMapOf<String, Wait>()
        val recorded = mutableListOf<AgentMessageRecord>()
        override suspend fun now() = 1_800_000_000_000L
        /** `exec-token` runs s1, admin's session; bob's session is s2. */
        override suspend fun executionSession(tokenId: String) = "s1".takeIf { tokenId == "exec-token" }
        override suspend fun revalidate(actor: Principal) = Unit
        override suspend fun member(teamId: String, memberId: String) = Member(memberId, memberId.removeSuffix("-id"), Role.MEMBER, false, false)
        override suspend fun session(teamId: String, sessionId: String) = when (sessionId) {
            "s1" -> WaitSession("s1", teamId, "admin-id", "Fix the login", "claude", state = "running")
            "s2" -> WaitSession("s2", teamId, "bob-id", "Ship the API", "codex", state = "paused")
            else -> null
        }
        override suspend fun create(actor: Principal, wait: Wait, idempotencyKey: String?, limit: Int): WaitChange { waits[wait.id] = wait; return WaitChange(wait, true) }
        override suspend fun find(teamId: String, id: String) = waits[id]
        override suspend fun list(teamId: String, query: WaitQuery) = WaitPage(waits.values.toList(), null)
        override suspend fun eventTarget(id: String): EventTarget? = null
        override suspend fun dueWaits(limit: Int) = emptyList<DueWait>()
        override suspend fun resolve(id: String, cause: ResolveCause, resolution: WaitResolution, openTurnFailed: Boolean, wake: Boolean): WaitChange? = null
        override suspend fun pendingWakes(limit: Int) = emptyList<Wait>()
        override suspend fun wakeDelivered(id: String) = Unit
        override suspend fun serveSecrets(teamId: String, sessionId: String, ownerId: String) = ServedSecrets()
        override suspend fun purgeSecrets(limit: Int) = 0
        override suspend fun answer(actor: Principal, id: String, answer: WaitAnswer, secrets: List<WaitSecret>) = WaitChange(waits.getValue(id), false)
        override suspend fun cancel(actor: Principal, id: String, at: Long) = WaitChange(waits.getValue(id), false)
        override suspend fun recordAgentMessage(record: AgentMessageRecord) { recorded += record }
    }
    private class Sessions : WaitSessions {
        val delivered = mutableListOf<Triple<String, String, String>>()
        override suspend fun authorize(actor: Principal, sessionId: String) = Unit
        override suspend fun deliver(actor: Principal, sessionId: String, text: String, clientKey: String) { delivered += Triple(sessionId, actor.member.id, text) }
    }
    private val gateway = object : GatewayService {
        override suspend fun status() = GatewaySnapshot("test", 0, 0)
        override suspend fun forward(request: GenerationRequest, receive: suspend (GenerationHead, kotlinx.coroutines.flow.Flow<ByteArray>) -> Unit) = Unit
    }
    private fun team(): TeamService {
        val interactive = FakeTeam()
        val admin = Member("admin-id", "admin", Role.MEMBER, false, false)
        return object : TeamService by interactive {
            override suspend fun authenticate(token: String): Principal? = when (token) {
                "reader" -> interactive.authenticate("admin")!!.copy(member = admin, tokenId = "reader", serviceScopes = setOf(ServiceScope.CLOUD_READ))
                "writer" -> interactive.authenticate("admin")!!.copy(member = admin, tokenId = "writer", serviceScopes = setOf(ServiceScope.CLOUD_WRITE))
                // A session credential (`tcex_`) as the launchers hold one: bound to s1 by the store.
                "exec-token" -> interactive.authenticate("admin")!!.copy(member = admin, tokenId = "exec-token", serviceScopes = setOf(ServiceScope.INFERENCE, ServiceScope.WAITS_SESSION, ServiceScope.SESSIONS_SESSION))
                // One issued before this feature: no `sessions:session`.
                "exec-old" -> interactive.authenticate("admin")!!.copy(member = admin, tokenId = "exec-old", serviceScopes = setOf(ServiceScope.INFERENCE, ServiceScope.WAITS_SESSION))
                else -> interactive.authenticate(token)
            }
        }
    }

    @Test fun aSessionCredentialWritesToAnotherMembersSession() = testApplication {
        val store = Store(); val sessions = Sessions()
        application { configureGateway(gateway, team = team(), agentMessages = AgentMessageService(store, sessions, WaitService(store, sessions))) }
        suspend fun send(token: String, json: String, session: String = "s2") = client.post("/api/v1/cloud/sessions/$session/agent-messages") {
            bearerAuth(token); contentType(ContentType.Application.Json); setBody(json)
        }
        suspend fun code(response: HttpResponse) = Serialization.json.decodeFromString<ApiError>(response.bodyAsText()).error.type
        val features = Serialization.json.decodeFromString<Capabilities>(client.get("/api/v1/capabilities") { bearerAuth("admin") }.bodyAsText()).features
        assertTrue(AgentMessageApi.CAPABILITY in features)
        assertFalse(SessionsMcpApi.CAPABILITY in features, "the session tools also need the directory and the devices")

        val sent = send("exec-token", """{"text":"Is the API merged?","expectReply":true}""")
        assertEquals(HttpStatusCode.Accepted, sent.status, sent.bodyAsText())
        val view = Serialization.json.decodeFromString<AgentMessageView>(sent.bodyAsText())
        assertEquals("s2", view.sessionId); assertEquals(view.messageId, view.waitId); assertNull(view.repliedTo)
        val (session, author, text) = sessions.delivered.single()
        assertEquals("s2", session); assertEquals("bob-id", author)
        assertContains(text, "session: \"Fix the login\" (s1)")
        assertEquals("s1", store.recorded.single().senderSessionId)

        assertEquals(HttpStatusCode.Forbidden, send("exec-old", """{"text":"x"}""").status, "a credential without sessions:session")
        assertEquals(HttpStatusCode.Forbidden, send("reader", """{"text":"x","fromSessionId":"s1"}""").status, "a cloud:read key")
        assertEquals(HttpStatusCode.Accepted, send("writer", """{"text":"x","fromSessionId":"s1"}""").status, "a cloud:write key names its session")
        assertEquals("invalid_message", code(send("admin", """{"text":"x"}""")), "a login names its session")
        assertEquals("invalid_target", code(send("exec-token", """{"text":"x"}""", session = "s1")))
        assertEquals("not_found", code(send("exec-token", """{"text":"x"}""", session = "s9")))
        assertEquals("invalid_reply", code(send("exec-token", """{"text":"x","replyTo":"nothing"}""")))
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/v1/cloud/sessions/s2/agent-messages").status)
    }

    @Test fun nothingIsSentWhileCloudSessionsAreOff() = testApplication {
        val store = Store(); val sessions = Sessions()
        val runtime = CloudRuntimeService(object : me.nathanfallet.teamcode.domain.cloud.CloudRuntimeStore {
            override suspend fun runtime(actor: Principal) = CloudRuntime(enabled = false)
            override suspend fun saveRuntime(actor: Principal, runtime: CloudRuntime, expectedUpdatedAt: Long?) = runtime
            override suspend fun current() = CloudRuntime(enabled = false)
            override suspend fun seed(initial: CloudRuntime) = CloudRuntime(enabled = false)
        }, "https://teamcode.example.org")
        application { configureGateway(gateway, team = team(), cloudRuntime = runtime, agentMessages = AgentMessageService(store, sessions, WaitService(store, sessions))) }
        val response = client.post("/api/v1/cloud/sessions/s2/agent-messages") { bearerAuth("exec-token"); contentType(ContentType.Application.Json); setBody("""{"text":"x"}""") }
        assertEquals(HttpStatusCode.NotFound, response.status)
        assertTrue(sessions.delivered.isEmpty())
        val features = Serialization.json.decodeFromString<Capabilities>(client.get("/api/v1/capabilities") { bearerAuth("admin") }.bodyAsText()).features
        assertFalse(AgentMessageApi.CAPABILITY in features)
    }
}
