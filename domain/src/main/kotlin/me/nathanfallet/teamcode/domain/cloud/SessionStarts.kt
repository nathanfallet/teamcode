package me.nathanfallet.teamcode.domain.cloud

import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.nathanfallet.teamcode.domain.team.*
import me.nathanfallet.teamcode.domain.waits.*

/**
 * What a session asks when it starts another one (`POST /cloud/sessions`, `kind: remote`, with its own `sessions:session`
 * credential): every field may be left out, and then comes from the asking session.
 */
data class SessionStartRequest(
    val name: String, val agentKind: String?, val agentModel: String?, val agentEffort: String?, val labels: Map<String, String>,
    val permissionMode: RemotePermissionMode?, val initialMessage: String?, val deviceId: String?, val folderId: String?,
)

sealed interface SessionStartOutcome {
    /** The asking session's owner approves its tool uses in advance ([PermissionBypass]): the session was created at once. */
    data class Started(val outcome: CloudCreateOutcome) : SessionStartOutcome
    /** The owner is asked first: [waitId] is the wait they answer; the asking session is woken with the outcome. */
    data class AwaitingApproval(val waitId: String, val replayed: Boolean) : SessionStartOutcome
}

/**
 * A session starting another session of its owner (docs/cloud-sessions.md, "Sessions started by a session"). Nothing here
 * creates a session itself: [CloudSessionService.createRemote], the path of `POST /cloud/sessions`, does, with its own checks
 * (an own device, its daemon online, a published folder, the access policy) and its idempotency, as the owner on the server
 * credential [CREDENTIAL]. Before that, the owner approves through an ordinary wait of the asking session, whose fields hold
 * what will be started (they may edit the name, message, agent, model and permission mode; device and folder are fixed), with
 * three actions: refuse, approve, or approve and turn on the asking session's [PermissionBypass], the standing approval of its
 * tool uses, after which its requests are created at once. A started session never inherits it.
 *
 * The child's permission mode never exceeds the asking session's: a remote session's own mode, `bypass` for a cloud session
 * (its pod runs without prompts), `ask` for a local one (the server does not know how `teamcode run` was launched). It is
 * checked again when the answer arrives, from the wait's session, so a wait shaped like this one by other means gains nothing.
 */
class SessionStarts(
    private val store: CloudSessionStore,
    private val sessions: CloudSessionService,
    private val waits: WaitStore,
) : WaitAnswerReaction {
    suspend fun request(principal: Principal, request: SessionStartRequest, idempotencyKey: String): SessionStartOutcome {
        if (!principal.sessionsSessionOnly) throw TeamFailure("credential_scope", 403, "Only a session's own credential asks to start a session.")
        val parentId = store.executionSession(principal.tokenId) ?: throw TeamFailure("credential_scope", 403, "This credential is not bound to a session.")
        val parent = store.find(principal.teamId, parentId)?.takeIf { it.ownerId == principal.member.id } ?: throw TeamFailure("not_found", 404, "Session not found.")
        if (parent.state.terminal || parent.desiredState == DesiredState.TERMINATED) throw TeamFailure("session_not_running", 409, "This session has ended.")
        val owner = owner(principal.teamId, parent)

        val sameDevice = request.deviceId == null || request.deviceId == parent.host?.deviceId
        val deviceId = request.deviceId ?: parent.host?.deviceId
            ?: throw TeamFailure("invalid_device", 400, "This session runs on no device of yours: name the deviceId to start the session on.")
        val folderId = request.folderId ?: parent.host?.folderId?.takeIf { sameDevice }
            ?: throw TeamFailure("invalid_folder", 400, "Name the folderId, one of the folders the device published.")
        val agent = request.agentKind ?: parent.agentKind
        val model = request.agentModel ?: parent.agentModel?.takeIf { agent == parent.agentKind }
        val ceiling = ceiling(parent)
        val mode = request.permissionMode ?: ceiling
        if (mode.ordinal > ceiling.ordinal) throw aboveParent()
        val message = request.initialMessage?.takeIf { it.isNotBlank() }
            ?: throw TeamFailure("invalid_message", 400, "Send the initialMessage: what the new session is for.")
        if (message.length > MAX_MESSAGE) throw TeamFailure("invalid_message", 400, "The initialMessage is at most $MAX_MESSAGE characters.")
        val draft = draft(parent, owner, request.name, agent, model, request.agentEffort, request.labels, mode, message, deviceId, folderId)
        CloudSessionService.validateRemote(draft)
        // The same checks creation makes, before the owner is asked about a device or folder that would be refused anyway.
        val (device, folder) = sessions.remoteTarget(principal, deviceId, folderId)

        if (parent.permissionBypass != null)
            return SessionStartOutcome.Started(sessions.createRemote(ownerPrincipal(owner, principal.teamId), null, draft, idempotency("request:${principal.member.id}:$idempotencyKey", draft)))

        val fields = listOf(
            WaitField(NAME, FieldType.TEXT, "Name", default = JsonPrimitive(request.name), maxLength = 200),
            WaitField(MESSAGE, FieldType.TEXT, "First message", help = "What the new session is asked to do.", default = JsonPrimitive(message), maxLength = MAX_MESSAGE),
            WaitField(DEVICE, FieldType.CHOICE, "Device", default = JsonPrimitive(device.id), options = listOf(WaitOption(device.id, device.name))),
            WaitField(FOLDER, FieldType.CHOICE, "Folder", default = JsonPrimitive(folder.id), options = listOf(WaitOption(folder.id, folder.label ?: folder.name))),
            WaitField(AGENT, FieldType.CHOICE, "Agent", default = JsonPrimitive(agent), options = AGENTS.map { WaitOption(it, if (it == "claude") "Claude Code" else "Codex") }),
            WaitField(MODEL, FieldType.TEXT, "Model", help = "Empty: the agent's default.", default = model?.let(::JsonPrimitive), maxLength = 200),
            WaitField(MODE, FieldType.CHOICE, "Permissions", default = JsonPrimitive(mode.wire),
                options = RemotePermissionMode.entries.filter { it.ordinal <= ceiling.ordinal }.map { WaitOption(it.wire, if (it == RemotePermissionMode.ASK) "Ask before each tool use" else "Bypass: no prompts") }),
        )
        val now = waits.now()
        val wait = Wait(
            id = UUID.randomUUID().toString(), teamId = principal.teamId, source = WaitSource.WAIT, kind = WaitKind.HUMAN_REQUEST, resolver = WaitResolver.HUMAN,
            status = WaitStatus.OPEN, sessionId = parent.id, sessionName = parent.name, requestId = null, assigneeId = owner.id, assigneeName = owner.username,
            createdById = principal.member.id, title = "Start \"${line(request.name)}\" on ${line(device.name)}?".take(WaitRules.MAX_TITLE),
            body = ("Session **${line(parent.name)}** asks to start a new session on **${line(device.name)}**, in **${line(folder.label ?: folder.name)}**. " +
                "Its first message is below; you may edit it before approving. **Approve and don't ask again** also approves every later tool use of " +
                "this session, including the sessions it starts (its permission bypass, which you can turn off in the app).").take(WaitRules.MAX_BODY),
            refs = listOf(WaitRef("session", id = parent.id, title = parent.name)), fields = fields,
            actions = listOf(WaitAction(REFUSE, "Refuse", style = "danger"), WaitAction(APPROVE, "Approve", style = "primary"), WaitAction(APPROVE_ALWAYS, "Approve and don't ask again")),
            answer = null, createdAt = now, resolvedAt = null,
        )
        val change = waits.create(principal, wait, "session-start:$idempotencyKey", WaitRules.MAX_OPEN_PER_SESSION)
        return SessionStartOutcome.AwaitingApproval(change.wait.id, !change.changed)
    }

    /** The owner answered a start request: nothing on refusal; otherwise the session is created (once) and the line says which. */
    override suspend fun answered(wait: Wait): String? {
        if (!isStart(wait)) return null
        val answer = wait.answer ?: return null
        if (answer.action != APPROVE && answer.action != APPROVE_ALWAYS) return null
        return try {
            val parent = store.find(wait.teamId, wait.sessionId!!)?.takeIf { it.ownerId == wait.assigneeId }
                ?: throw TeamFailure("not_found", 404, "The session that asked is gone or changed owner.")
            val owner = owner(wait.teamId, parent)
            fun value(id: String) = (answer.values[id] ?: wait.fields.first { it.id == id }.default)?.text()
            val mode = RemotePermissionMode.parse(value(MODE)) ?: throw TeamFailure("invalid_permission_mode", 400, "Use the permission mode ask or bypass.")
            if (mode.ordinal > ceiling(parent).ordinal) throw aboveParent()
            val message = value(MESSAGE)?.takeIf { it.isNotBlank() } ?: throw TeamFailure("invalid_message", 400, "The first message is empty.")
            val agent = value(AGENT) ?: parent.agentKind
            val draft = draft(parent, owner, value(NAME)?.takeIf { it.isNotBlank() } ?: "Started by ${parent.name}", agent, value(MODEL)?.takeIf { it.isNotBlank() },
                null, emptyMap(), mode, message, value(DEVICE)!!, value(FOLDER))
            val principal = ownerPrincipal(owner, wait.teamId)
            if (answer.action == APPROVE_ALWAYS) sessions.setPermissionBypass(principal, null, parent.id, true)
            val created = when (val outcome = sessions.createRemote(principal, null, draft, idempotency("wait:${wait.id}", draft))) {
                is CloudCreateOutcome.Created -> outcome.session
                is CloudCreateOutcome.Replayed -> outcome.session
            }
            "started session \"${line(created.name)}\" (${created.id}) on ${line(created.host?.device?.name ?: draft.deviceId!!)}" +
                (if (answer.action == APPROVE_ALWAYS) "; your later start requests are approved without asking" else "") +
                ". Write to it with send_message."
        } catch (error: CancellationException) {
            throw error
        } catch (error: TeamFailure) {
            "the session could not be started: ${error.message} (${error.code})"
        }
    }

    private suspend fun owner(teamId: String, parent: CloudSession): Member =
        store.member(teamId, parent.ownerId)?.takeUnless { it.disabled } ?: throw TeamFailure("invalid_effective_member", 422, "The session's owner is no longer an active member.")

    private fun draft(parent: CloudSession, owner: Member, name: String, agent: String, model: String?, effort: String?, labels: Map<String, String>,
                      mode: RemotePermissionMode, message: String, deviceId: String, folderId: String?) = RemoteSessionDraft(
        name = name, agentKind = agent, agentModel = model, agentEffort = effort, labels = labels + (PARENT_LABEL to parent.id),
        directoryName = null, permissionMode = mode, deviceId = deviceId, folderId = folderId,
        initialMessage = message.trimEnd() + "\n\n---\nThis session was started at the request of session \"" + line(parent.name) + "\" (" + parent.id + ") of " +
            owner.username + ". Report to it with send_message when you have something for it.",
    )

    private fun JsonElement.text() = (this as? JsonPrimitive)?.contentOrNull

    companion object {
        /** The credential the sessions started this way are created with: the server, for the owner. */
        const val CREDENTIAL = "session-starts"
        /** The label naming the session that asked for this one. */
        const val PARENT_LABEL = "teamcode.parent"
        const val REFUSE = "refuse"
        const val APPROVE = "approve"
        const val APPROVE_ALWAYS = "approve_always"
        const val NAME = "name"
        const val MESSAGE = "message"
        const val DEVICE = "start_device"
        const val FOLDER = "start_folder"
        const val AGENT = "agent"
        const val MODEL = "model"
        const val MODE = "permission_mode"
        /** Room for the line naming the asking session under the conversation's own limit. */
        const val MAX_MESSAGE = 30_000
        private val AGENTS = listOf("claude", "codex")

        /** A start request's wait: its device and folder fields and its three actions. */
        fun isStart(wait: Wait) = wait.sessionId != null && wait.fields.any { it.id == DEVICE } && wait.fields.any { it.id == FOLDER } &&
            wait.actions.map { it.id }.toSet() == setOf(REFUSE, APPROVE, APPROVE_ALWAYS)

        /** How far the child's permission mode may go: the asking session's own. */
        fun ceiling(parent: CloudSession) = when (parent.kind) {
            CloudSessionKind.CLOUD -> RemotePermissionMode.BYPASS
            CloudSessionKind.REMOTE -> parent.host?.permissionMode ?: RemotePermissionMode.ASK
            CloudSessionKind.LOCAL -> RemotePermissionMode.ASK
        }

        private fun aboveParent() = TeamFailure("permission_mode_above_parent", 403, "A session starts sessions with at most its own permission mode.")
        private fun ownerPrincipal(owner: Member, teamId: String) = Principal(owner, CREDENTIAL, teamId)
        private fun line(text: String) = text.filterNot { it.isISOControl() }.take(200)

        private fun idempotency(key: String, draft: RemoteSessionDraft): IdempotencyRequest {
            val digest = MessageDigest.getInstance("SHA-256").digest(draft.toString().encodeToByteArray()).joinToString("") { "%02x".format(it) }
            // Keys of the idempotency table are at most 128 characters: a request's own key is hashed into it.
            val hashed = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray()).joinToString("") { "%02x".format(it) }
            return IdempotencyRequest("session-start", hashed, digest)
        }
    }
}
