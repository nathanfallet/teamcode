package me.nathanfallet.teamcode.infrastructure.cloud

import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive
import me.nathanfallet.teamcode.domain.cloud.CloudCreateOutcome
import me.nathanfallet.teamcode.domain.cloud.CloudInputKind
import me.nathanfallet.teamcode.domain.cloud.CloudSessionDraft
import me.nathanfallet.teamcode.domain.team.Principal
import me.nathanfallet.teamcode.domain.team.ServiceScope
import me.nathanfallet.teamcode.domain.waits.*
import me.nathanfallet.teamcode.infrastructure.database.SqlWaitStore
import me.nathanfallet.teamcode.infrastructure.database.tables.*
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.junit.jupiter.api.Timeout
import kotlin.test.*

/** Messages between sessions on real MySQL: delivery and wake as the recipient's owner, the audit row, and the reply racing the timeout on two replicas. */
class AgentMessagePersistenceTest {
    private class Replica(val store: SqlWaitStore, val waits: WaitService, val messages: AgentMessageService)

    private fun replica(r: AutomationReplica): Replica {
        val sessions = object : WaitSessions {
            override suspend fun authorize(actor: Principal, sessionId: String) = Unit
            override suspend fun deliver(actor: Principal, sessionId: String, text: String, clientKey: String) = r.conversation.queueWaitAnswer(actor, sessionId, text, clientKey)
        }
        val store = SqlWaitStore(r.database)
        val waits = WaitService(store, sessions)
        return Replica(store, waits, AgentMessageService(store, sessions, waits))
    }

    @Test @Timeout(240)
    fun messagesBetweenSessionsHoldAcrossReplicas() = runBlocking {
        AutomationWorld.run(72) { w ->
            val a = replica(w.a); val b = replica(w.b)
            suspend fun draft(name: String) = (w.a.sessions.create(w.member, null, CloudSessionDraft(name, w.profile.id, null, null, null, emptyMap(), null), null) as CloudCreateOutcome.Created).session
            // The sender is the member's session; the recipient another member's (the administrator's).
            val sender = draft("Fix the login"); val recipient = draft("Ship the API")
            w.a.database.query { CloudSessions.update({ CloudSessions.id eq recipient.id }) { it[ownerId] = w.admin.member.id } }
            val tokenId = java.util.UUID.randomUUID().toString()
            w.a.database.query {
                val now = System.currentTimeMillis()
                Tokens.insert {
                    it[id] = tokenId; it[memberId] = w.member.member.id; it[tokenHash] = "execution-hash-$tokenId"; it[device] = "cloud session"; it[deviceId] = null
                    it[createdAt] = now; it[expiresAt] = now + 3_600_000; it[serviceScopes] = "[\"inference\",\"waits:session\",\"sessions:session\"]"
                }
                CloudInferenceCredentials.insert { it[CloudInferenceCredentials.tokenId] = tokenId; it[sessionId] = sender.id; it[epoch] = 1; it[teamId] = w.teamId; it[createdAt] = now; it[expiresAt] = now + 3_600_000 }
            }
            val agent = w.member.copy(tokenId = tokenId, serviceScopes = setOf(ServiceScope.INFERENCE, ServiceScope.WAITS_SESSION, ServiceScope.SESSIONS_SESSION))
            suspend fun messages(owner: Principal, sessionId: String) = w.a.conversation.inputs(owner, sessionId, null, 50).inputs.filter { it.kind == CloudInputKind.MESSAGE }
            suspend fun makeDue(id: String) { w.a.database.query { Waits.update({ Waits.id eq id }) { it[dueAt] = 1L } } }

            // A message the sender waits an answer for: queued on the recipient as its owner's, waking it; a wait on the sender.
            val asked = a.messages.send(agent, recipient.id, AgentMessageRequest("Which port does the API use?", expectReply = true, timeoutSeconds = 600, clientMessageId = "q1"))
            assertEquals(asked.messageId, b.messages.send(agent, recipient.id, AgentMessageRequest("Which port does the API use?", expectReply = true, timeoutSeconds = 600, clientMessageId = "q1")).messageId, "a retry on the other replica is the same message")
            val delivered = messages(w.admin, recipient.id).single()
            assertEquals(w.admin.member.id, delivered.authorId); assertTrue(delivered.wake)
            assertTrue(delivered.text!!.startsWith("[TeamCode session message]\nfrom: ${w.member.member.username}\nsession: \"Fix the login\" (${sender.id})\nmessage: ${asked.messageId}"), delivered.text)
            val wait = a.waits.get(w.member, asked.messageId)
            assertEquals(WaitResolver.SESSION, wait.resolver); assertEquals(sender.id, wait.sessionId); assertEquals(WaitStatus.OPEN, wait.status)
            assertEquals(listOf(asked.messageId), b.waits.list(w.member, null, "open", null, 50, resolver = "session").waits.map { it.id })
            val audit = w.a.database.query { AuditEvents.selectAll().where { (AuditEvents.teamId eq w.teamId) and (AuditEvents.action eq "cloud.session.agent_message") }.toList() }
            assertEquals(2, audit.size, "each send is audited")
            audit.forEach { row ->
                assertEquals(recipient.id, row[AuditEvents.subjectId]); assertEquals(w.member.member.id, row[AuditEvents.actorId]); assertEquals(tokenId, row[AuditEvents.credentialId])
                assertEquals(w.admin.member.id, row[AuditEvents.relatedMemberId])
                assertTrue("\"fromSessionId\":\"${sender.id}\"" in row[AuditEvents.details]!!); assertFalse("port" in row[AuditEvents.details]!!, "never the text")
            }
            // Nothing but a reply resolves it: no human answer, no event cause.
            assertNull(a.store.resolve(asked.messageId, ResolveCause.EVENT, WaitResolution("event_received", emptyMap(), 1L), openTurnFailed = false, wake = true)?.takeIf { it.changed })

            // The administrator answers from a login, naming its session: the sender is woken with the reply, as its owner's.
            val reply = b.messages.send(w.admin, sender.id, AgentMessageRequest("8080", fromSessionId = recipient.id, replyTo = asked.messageId))
            assertEquals(asked.messageId, reply.repliedTo)
            val back = messages(w.member, sender.id).single()
            assertEquals(w.member.member.id, back.authorId); assertTrue(back.wake)
            assertTrue(back.text!!.startsWith("[TeamCode session message] reply\nfrom: ${w.admin.member.username}\nsession: \"Ship the API\" (${recipient.id})"), back.text)
            assertTrue("in reply to: ${asked.messageId}" in back.text!! && "8080" in back.text!!, back.text)
            assertEquals(WaitStatus.RESOLVED, a.waits.get(w.member, asked.messageId).status)
            assertFalse(w.a.database.query { Waits.select(Waits.wakePending).where { Waits.id eq asked.messageId }.single()[Waits.wakePending] }, "the wake was delivered")

            // A reply and the timeout race on two replicas: exactly one closes the wait, and the sender hears once.
            var replies = 0; var timeouts = 0
            repeat(8) { round ->
                val question = a.messages.send(agent, recipient.id, AgentMessageRequest("Round $round?", expectReply = true))
                makeDue(question.messageId)
                val before = messages(w.member, sender.id).size
                val outcomes = coroutineScope { listOf(
                    async(Dispatchers.IO) { b.messages.send(w.admin, sender.id, AgentMessageRequest("answer $round", fromSessionId = recipient.id, replyTo = question.messageId)).repliedTo != null },
                    async(Dispatchers.IO) { a.waits.resolveDue() > 0 },
                ).awaitAll() }
                assertEquals(1, outcomes.count { it }, "round $round: one of them closed it")
                if (outcomes[0]) replies++ else timeouts++
                val heard = messages(w.member, sender.id).size - before
                // The losing reply still arrives, marked as late: two messages when the timeout won, one when the reply did.
                assertEquals(if (outcomes[0]) 1 else 2, heard, "round $round")
                val closed = a.waits.get(w.member, question.messageId)
                assertEquals(WaitStatus.RESOLVED, closed.status)
                assertEquals(if (outcomes[0]) AgentMessages.REPLIED else WaitService.TIMED_OUT, closed.answer!!.action)
            }
            assertEquals(8, replies + timeouts)

            // A message that waits for no reply opens no wait.
            val note = a.messages.send(agent, recipient.id, AgentMessageRequest("FYI: the API moved to 8081."))
            assertNull(note.waitId)
            refusedWith("not_found") { a.waits.get(w.member, note.messageId) }
        }
    }
}
