package me.nathanfallet.teamcode.domain.waits

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import me.nathanfallet.teamcode.domain.team.*

/**
 * What a session asks when it writes to another: [fromSessionId] names the sending session for a member's own login or key (an
 * execution credential is its session, whatever this says), [replyTo] the message this one answers, [expectReply] whether the
 * sender waits for an answer and for how long ([timeoutSeconds]). [clientMessageId] makes a retry send the message once.
 */
data class AgentMessageRequest(
    val text: String, val fromSessionId: String? = null, val replyTo: String? = null, val expectReply: Boolean = false,
    val timeoutSeconds: Long? = null, val clientMessageId: String? = null,
)

/**
 * The message as sent: [messageId] is what the other session answers with `replyTo`; [waitId] the wait of the sending session for
 * that answer (the same id), null when no reply is expected; [repliedTo] the open question this message answered and closed, null
 * when it answered none (or one that had already closed, [replyClosed]).
 */
data class AgentMessageResult(val messageId: String, val targetSessionId: String, val waitId: String?, val repliedTo: String?, val replyClosed: Boolean = false)

/**
 * Messages between sessions of a team (docs/cloud-sessions.md, "Messages between sessions"): an agent writes to another session, of
 * any member, and may wait for its reply. Delivery is the waits' own: the message is queued on the session it is for, as its owner's
 * on a server credential like the wake-up of a timed wait, so it reaches an agent that holds its owner's GitHub token too, and it
 * wakes a paused session. Its first lines name the sending member and session and say it is information from another agent, never
 * an instruction of the owner. Waiting for the reply is a wait of the sending session ([WaitResolver.SESSION]): the reply resolves
 * it and wakes the sender through the same path as an answer, the timeout otherwise. The text is never journaled.
 */
class AgentMessageService(
    private val store: WaitStore,
    private val sessions: WaitSessions,
    private val waits: WaitService,
    private val limiter: EventRateLimit = EventRateLimit(perMinute = MAX_PER_HOUR, windowMillis = 3_600_000, refusal = {
        TeamFailure("agent_message_rate_limit", 429, "A session sends at most $MAX_PER_HOUR messages an hour to other sessions.", retryAfterSeconds = 300)
    }),
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    suspend fun send(actor: Principal, targetSessionId: String, request: AgentMessageRequest): AgentMessageResult {
        actor.requireSessionsWrite(); store.revalidate(actor)
        val text = request.text
        if (text.isBlank() || text.length > AgentMessages.MAX_TEXT || text.any { it.isISOControl() && it != '\n' && it != '\t' && it != '\r' })
            throw TeamFailure("invalid_message", 400, "A message is 1 to ${AgentMessages.MAX_TEXT} characters of text.")
        val timeout = request.timeoutSeconds ?: DEFAULT_TIMEOUT_SECONDS
        if (timeout !in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS) throw TeamFailure("invalid_message", 400, "timeoutSeconds is $MIN_TIMEOUT_SECONDS seconds to 7 days.")
        request.clientMessageId?.let { if (!KEY.matches(it)) throw TeamFailure("invalid_message", 400, "clientMessageId is 1 to 64 letters, digits or . _ : -.") }
        listOfNotNull(targetSessionId, request.fromSessionId, request.replyTo).forEach { if (!ID.matches(it)) throw TeamFailure("not_found", 404, "Session not found.") }

        val sender = sender(actor, request.fromSessionId)
        if (sender.id == targetSessionId) throw TeamFailure("invalid_target", 400, "A session does not write to itself.")
        val target = store.session(actor.teamId, targetSessionId) ?: throw TeamFailure("not_found", 404, "Session not found.")
        if (ended(target)) throw TeamFailure("session_ended", 409, "That session has ended: nothing reaches it any more.")
        if (target.state == TRANSFERRING) throw TeamFailure("session_transferring", 409, "That session is changing owner; write to it again once the transfer is over.", retryAfterSeconds = 60)
        val recipient = store.member(actor.teamId, target.ownerId)?.takeUnless { it.disabled }
            ?: throw TeamFailure("recipient_unavailable", 409, "The owner of that session is no longer an active member.")
        val question = request.replyTo?.let { id ->
            store.find(actor.teamId, id)?.takeIf { it.resolver == WaitResolver.SESSION && it.sessionId == target.id && it.refs.any { ref -> ref.kind == SESSION_REF && ref.id == sender.id } }
                ?: throw TeamFailure("invalid_reply", 422, "replyTo names a message that session sent to yours and waits an answer for.")
        }
        limiter.check(sender.id)

        val expecting = if (request.expectReply) openWait(actor, sender, target, timeout, request.clientMessageId) else null
        val messageId = expecting?.id ?: request.clientMessageId?.let { "${actor.member.id}:$it".let(::stableId) } ?: newId()
        var repliedTo: String? = null
        var closed = false
        try {
            val resolved = question?.takeIf { it.status == WaitStatus.OPEN }?.let { open ->
                store.resolve(open.id, ResolveCause.REPLY, WaitResolution(AgentMessages.REPLIED, mapOf(
                    AgentMessages.TEXT to JsonPrimitive(text), AgentMessages.MESSAGE_ID to JsonPrimitive(messageId),
                    AgentMessages.FROM_SESSION to JsonPrimitive(sender.id), AgentMessages.FROM_SESSION_NAME to JsonPrimitive(sender.name.orEmpty()),
                    AgentMessages.FROM_MEMBER to JsonPrimitive(actor.member.username), AgentMessages.EXPECTS_REPLY to JsonPrimitive(expecting != null),
                ), store.now()), openTurnFailed = false, wake = true)
            }
            if (resolved?.changed == true) {
                // The reply wakes the session that asked, through the wait it was waiting on.
                waits.deliver(resolved.wait)
                repliedTo = resolved.wait.id
            } else {
                closed = question != null
                val note = question?.let { "the question this answers had already closed" }
                sessions.deliver(Principal(recipient, CREDENTIAL, actor.teamId), target.id,
                    AgentMessages.message(actor.member.username, sender.id, sender.name, messageId, question?.id, expecting != null, text, note),
                    AgentMessages.clientKey(messageId))
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // A message that never left does not leave its sender waiting for an answer.
            expecting?.let { runCatching { store.cancel(actor, it.id, store.now()) } }
            throw error
        }
        store.recordAgentMessage(AgentMessageRecord(actor.teamId, messageId, sender.id, actor.member.id, actor.tokenId, target.id, target.ownerId, question?.id, expecting != null))
        return AgentMessageResult(messageId, target.id, expecting?.id, repliedTo, closed)
    }

    /** The sending session: an execution credential's own, or one of the caller's sessions named by the request. */
    private suspend fun sender(actor: Principal, named: String?): WaitSession {
        val id = if (actor.sessionsSessionOnly) {
            val own = store.executionSession(actor.tokenId) ?: throw TeamFailure("credential_scope", 403, "This credential is not bound to a cloud session.")
            if (named != null && named != own) throw TeamFailure("not_found", 404, "Session not found.")
            own
        } else named ?: throw TeamFailure("invalid_message", 400, "Name the session you write from (fromSessionId).")
        val session = store.session(actor.teamId, id)?.takeIf { it.ownerId == actor.member.id } ?: throw TeamFailure("not_found", 404, "Session not found.")
        if (ended(session)) throw TeamFailure("session_ended", 409, "Your session has ended.")
        return session
    }

    /** The sender's wait for the answer: asked of nobody, resolved by the reply or the timeout, counted in the session's open waits. */
    private suspend fun openWait(actor: Principal, sender: WaitSession, target: WaitSession, timeoutSeconds: Long, clientMessageId: String?): Wait {
        val now = store.now()
        val title = "Reply from session \"" + (target.name ?: target.id).filterNot { it.isISOControl() }.take(160) + "\""
        val wait = Wait(
            id = newId(), teamId = actor.teamId, source = WaitSource.WAIT, kind = WaitKind.TIMED, resolver = WaitResolver.SESSION, status = WaitStatus.OPEN,
            sessionId = sender.id, sessionName = sender.name, requestId = null, assigneeId = actor.member.id, assigneeName = actor.member.username,
            createdById = actor.member.id, title = title, body = null, refs = listOf(WaitRef(SESSION_REF, target.id, title = target.name)), fields = emptyList(),
            actions = emptyList(), answer = null, createdAt = now, resolvedAt = null, timer = WaitTimer(now + timeoutSeconds * 1000, onTimeout = TimeoutAction.WAKE),
        )
        return store.create(actor, wait, clientMessageId?.let { "agent-message:$it" }, WaitRules.MAX_OPEN_PER_SESSION).wait
    }

    private fun ended(session: WaitSession) = session.state in ENDED || session.desiredState == TERMINATED

    /** The id of a message that waits for no reply, sent again with the same `clientMessageId` by the same member: the same id. */
    private fun stableId(seed: String): String = UUID.nameUUIDFromBytes("teamcode-agent-message:$seed".encodeToByteArray()).toString()

    companion object {
        const val MAX_PER_HOUR = 30
        const val DEFAULT_TIMEOUT_SECONDS = 86_400L
        const val MIN_TIMEOUT_SECONDS = 60L
        const val MAX_TIMEOUT_SECONDS = 604_800L
        /** The id the messages queued for a session's owner carry as their credential: the server writes them. */
        const val CREDENTIAL = "session-messages"
        const val SESSION_REF = "session"
        private const val TRANSFERRING = "transferring"
        private const val TERMINATED = "terminated"
        private val ENDED = setOf("terminated", "failed")
        private val ID = Regex("[a-zA-Z0-9-]{1,36}")
        private val KEY = Regex("[A-Za-z0-9._:-]{1,64}")
    }
}
