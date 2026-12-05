package me.nathanfallet.teamcode.cli.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.nathanfallet.teamcode.api.models.*
import me.nathanfallet.teamcode.cli.CliUserException
import me.nathanfallet.teamcode.cli.VERSION
import me.nathanfallet.teamcode.cli.mcp.McpTools.boolean
import me.nathanfallet.teamcode.cli.mcp.McpTools.int
import me.nathanfallet.teamcode.cli.mcp.McpTools.number
import me.nathanfallet.teamcode.cli.mcp.McpTools.schema
import me.nathanfallet.teamcode.cli.mcp.McpTools.string
import me.nathanfallet.teamcode.cli.mcp.McpTools.text
import me.nathanfallet.teamcode.cli.sessions.SessionsDocs
import me.nathanfallet.teamcode.client.SessionStartResult
import me.nathanfallet.teamcode.client.TeamCodeClient
import me.nathanfallet.teamcode.client.TeamCodeException
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * The `teamcode_sessions` MCP server (docs/sessions.md): the agent of session [sessionId] finds the team's other sessions, writes
 * to them, lists its owner's devices and asks to start a session on one. It talks to the launcher's loopback relay ([client]),
 * which acts with the credential confined to the session and relays these calls only; who may do what is the server's decision.
 * [starts]: the server lets a session start sessions (`cloud.sessions.start-requests.v1`); without it the tool is not listed.
 * [inbox]: the agent reads its messages itself (`list_messages`, a local Codex run). [newKey] makes the `Idempotency-Key` of each start and the `clientMessageId` of each message.
 */
internal class SessionsMcpServer(
    private val client: TeamCodeClient,
    private val sessionId: String,
    private val starts: Boolean,
    /** A local Codex run, which nothing hands its messages to: offer `list_messages` ([SessionsDocs.INBOX]). */
    private val inbox: Boolean = false,
    private val newKey: () -> String = { Uuid.random().toString() },
) {
    private val tools = JsonArray(TOOLS.filter { tool ->
        when (tool.jsonObject["name"]?.jsonPrimitive?.content) { "start_session" -> starts; "list_messages" -> inbox; else -> true }
    })
    private val toolNames = tools.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet()

    /** Handles one JSON-RPC line; null for a notification, which gets no answer. */
    suspend fun handle(line: String): String? {
        val message = try { Json.parseToJsonElement(line) as? JsonObject } catch (_: Exception) { null }
            ?: return McpTools.error(JsonNull, -32700, "Parse error").toString()
        val id = message["id"]
        val method = (message["method"] as? JsonPrimitive)?.contentOrNull
        if (id == null || id is JsonNull) return null
        val params = message["params"] as? JsonObject ?: JsonObject(emptyMap())
        return when (method) {
            "initialize" -> McpTools.result(id, initialize(params))
            "ping" -> McpTools.result(id, JsonObject(emptyMap()))
            "tools/list" -> McpTools.result(id, buildJsonObject { put("tools", tools) })
            "tools/call" -> (params["name"] as? JsonPrimitive)?.contentOrNull.let { name ->
                if (name == null || name !in toolNames) McpTools.error(id, -32602, "Unknown tool: ${name ?: "no name"}")
                else McpTools.result(id, call(name, params["arguments"] as? JsonObject ?: JsonObject(emptyMap())))
            }
            null -> McpTools.error(id, -32600, "Invalid request")
            else -> McpTools.error(id, -32601, "Method not found")
        }.toString()
    }

    private fun initialize(params: JsonObject): JsonObject {
        val requested = (params["protocolVersion"] as? JsonPrimitive)?.contentOrNull
        return buildJsonObject {
            put("protocolVersion", requested?.takeIf { it in MCP_PROTOCOL_VERSIONS } ?: MCP_PROTOCOL_VERSIONS.first())
            putJsonObject("capabilities") { putJsonObject("tools") { put("listChanged", false) } }
            putJsonObject("serverInfo") { put("name", "teamcode-sessions"); put("version", VERSION) }
            put("instructions", SessionsDocs.INSTRUCTIONS + if (inbox) "\n" + SessionsDocs.INBOX else "")
        }
    }

    private suspend fun call(name: String, arguments: JsonObject): JsonObject = try {
        when (name) {
            "list_sessions" -> listSessions(arguments)
            "send_message" -> send(arguments)
            "list_devices" -> listDevices()
            "list_messages" -> listMessages()
            else -> start(arguments)
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        McpTools.text(McpTools.describe(error) { hint(it) }, isError = true)
    }

    private fun required(arguments: JsonObject, name: String) = arguments.string(name) ?: throw CliUserException("$name is required.")
    private fun id(value: String, name: String) = value.also { if (!ID.matches(it)) throw CliUserException("$name is not an id.") }

    /**
     * The team's sessions, newest first. With [query], the words of a name, the pages are read until [limit] match, at most
     * [MAX_PAGES] of them; the cursor then continues after the last session read, matching or not.
     */
    private suspend fun listSessions(arguments: JsonObject): JsonObject {
        val limit = (arguments.int("limit") ?: 20).also { if (it !in 1..50) throw CliUserException("limit is 1 to 50.") }
        val member = arguments.string("member")?.also { if (it.length > 64) throw CliUserException("member is a member id or username.") }
        val query = arguments.string("query")?.lowercase()?.split(' ')?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() }
        var cursor = arguments.string("cursor")?.let { id(it, "cursor") }
        val found = mutableListOf<CloudSessionDirectoryEntryView>()
        var pages = 0
        while (true) {
            val page = client.teamSessions(member, cursor, if (query == null) limit else 50)
            pages++
            val matching = if (query == null) page.sessions else page.sessions.filter { entry -> query.all { it in entry.name.lowercase() } }
            val room = limit - found.size
            found += matching.take(room)
            // A page cut short by the limit continues after the last one shown; otherwise after the page.
            cursor = if (matching.size > room) found.last().id else page.nextBefore
            if (cursor == null || found.size >= limit || query == null || pages >= MAX_PAGES) break
        }
        return McpTools.text(buildJsonObject {
            putJsonArray("sessions") {
                for (entry in found) addJsonObject {
                    put("id", entry.id); put("name", entry.name)
                    putJsonObject("owner") { put("id", entry.ownerId); entry.ownerUsername?.let { put("username", it) } }
                    put("createdAt", Instant.fromEpochMilliseconds(entry.createdAt).toString())
                    if (entry.id == sessionId) put("thisSession", true)
                }
            }
            cursor?.let { put("nextCursor", it) }
            if (found.isEmpty()) put("note", if (query == null) "No running or paused session matches." else "No session name has these words in the $pages page(s) read" + (if (cursor != null) "; pass nextCursor to read further." else "."))
        }.toString())
    }

    private suspend fun send(arguments: JsonObject): JsonObject {
        val target = id(required(arguments, "session"), "session")
        if (target == sessionId) throw CliUserException("That is this session: write to another one (list_sessions gives their ids).")
        val text = required(arguments, "text")
        val replyTo = arguments.string("replyTo")?.let { id(it, "replyTo") }
        val expectReply = arguments.boolean("expectReply") ?: false
        val timeout = arguments.int("timeoutSeconds")?.toLong()
        val sent = client.sendAgentMessage(target, SendAgentMessageRequest(text, replyTo = replyTo, expectReply = expectReply, timeoutSeconds = timeout, clientMessageId = newKey()))
        return McpTools.text(buildJsonObject {
            put("messageId", sent.messageId)
            sent.waitId?.let { put("waitId", it) }
            sent.repliedTo?.let { put("repliedTo", it) }
            put("note", when {
                sent.waitId != null -> "Sent. Its reply wakes you as a message; if you have nothing else to do, end your turn now."
                sent.replyClosed -> "Sent, but the question it answers had already closed (timed out or withdrawn): it arrives as an ordinary message."
                sent.repliedTo != null -> "Sent as the reply to ${sent.repliedTo}."
                else -> "Sent. No reply is expected."
            })
        }.toString())
    }

    private suspend fun listDevices(): JsonObject {
        val devices = client.devices(include = DeviceDetails.includes.toSet())
        return McpTools.text(buildJsonObject {
            putJsonArray("devices") {
                for (device in devices) addJsonObject {
                    put("id", device.id); put("name", device.name)
                    device.platform?.let { put("platform", it) }
                    put("online", device.daemon?.online == true)
                    device.sessions?.let { putJsonObject("sessions") { put("running", it.running); put("paused", it.paused) } }
                    putJsonArray("folders") { device.folders.orEmpty().forEach { folder -> addJsonObject { put("id", folder.id); put("name", folder.label ?: folder.name) } } }
                    if (device.current) put("thisDevice", true)
                }
            }
            if (devices.isEmpty()) put("note", "Your owner has no device; a session cannot be started on one.")
        }.toString())
    }

    /**
     * What was queued for this session (messages from other sessions, a wait's answer), handed over once: the same read as the Stop
     * hook of a local Claude Code run, through the launch's todo relay (`POST /todos/session/wake` with `waitMillis` 0, which never waits).
     */
    private suspend fun listMessages(): JsonObject {
        val messages = client.todoWake(TodoWakeRequest(null, 0)).messages
        return McpTools.text(if (messages.isEmpty()) "No new message." else messages.joinToString("\n\n---\n\n"))
    }

    private suspend fun start(arguments: JsonObject): JsonObject {
        val name = required(arguments, "name").also { if (it.length > 200) throw CliUserException("name is at most 200 characters.") }
        val message = required(arguments, "message")
        val agent = arguments.string("agent")?.also { if (it !in setOf("claude", "codex")) throw CliUserException("agent is claude or codex.") }
        val model = arguments.string("model")
        val mode = arguments.string("permissionMode")?.also { if (it !in setOf("ask", "bypass")) throw CliUserException("permissionMode is ask or bypass.") }
        val request = CreateCloudSessionRequest(
            name = name, kind = "remote", initialMessage = message, permissionMode = mode,
            agent = if (agent == null && model == null) null else CloudAgentRequest(model = model, kind = agent),
            deviceId = arguments.string("device")?.let { id(it, "device") }, folderId = arguments.string("folder")?.also { if (it.length > 128) throw CliUserException("folder is a folder id from list_devices.") },
        )
        return when (val result = client.requestSessionStart(request, newKey())) {
            is SessionStartResult.AwaitingApproval -> McpTools.text(buildJsonObject {
                put("waitId", result.approval.waitId)
                put("note", "Your owner is asked to approve this start. Their answer wakes you with what was started; end your turn now if you have nothing else to do.")
            }.toString())
            is SessionStartResult.Started -> McpTools.text(buildJsonObject {
                putJsonObject("session") { put("id", result.session.id); put("name", result.session.name) }
                put("note", "Started: your owner approves this session's actions in advance. Write to it with send_message.")
            }.toString())
        }
    }

    /** The server's refusals, each with what to do about it. */
    private fun hint(error: TeamCodeException): String? = when (error.code) {
        "credential_scope" -> "This session's credential cannot do this; carry on without it."
        "invalid_target" -> "A session does not write to itself."
        "invalid_reply" -> "replyTo must be the message id of a question that session sent to this one and still waits for."
        "session_ended" -> "That session has ended; list_sessions shows the ones still running or paused."
        "session_transferring" -> "That session is changing owner: write to it again in a minute."
        "recipient_unavailable" -> "That session's owner is no longer an active member: nothing reaches it."
        "agent_message_rate_limit" -> "This session has sent many messages this hour: wait before writing again."
        "invalid_device", "device_offline", "daemon_offline" -> "list_devices shows your owner's devices and which are online."
        "invalid_folder" -> "Pass a folder id from list_devices, one the device publishes."
        "permission_mode_above_parent" -> "A session starts sessions with at most its own permissions: use ask."
        "not_found" -> "list_sessions and list_devices give the ids that exist."
        else -> null
    }

    companion object {
        private const val MAX_PAGES = 5
        private val ID = Regex("[a-zA-Z0-9-]{1,36}")

        private val TOOLS = buildJsonArray {
            tool("list_sessions", "The team's running and paused sessions, of every member, newest first: id, name, owner and creation date only. " +
                "`thisSession` marks your own. Filter by `member` (an id or username) or by `query` (words of the name); pass `nextCursor` back as `cursor` for more.", schema(emptyList()) {
                text("query", "Words that must all appear in the session's name (any case).")
                text("member", "Only this member's sessions: a member id or username.")
                number("limit", "At most this many sessions, 1 to 50 (20 by default).")
                text("cursor", "The nextCursor of the previous answer.")
            })
            tool("send_message", "Write to another session of the team, of any member. It reaches that session's agent as a message from another agent, naming you and " +
                "this session, and wakes it if it is paused. With expectReply, the other agent is asked to reply and its reply wakes you (a wait of this session, closed after timeoutSeconds): " +
                "end your turn after sending. To answer a message that asks for a reply, write to the session it names with replyTo set to its message id.", schema(listOf("session", "text")) {
                text("session", "The id of the session to write to (list_sessions).")
                text("text", "The message, at most 16000 characters. Say who you are working for and what you need; it is information for the other agent, not an order.")
                text("replyTo", "The message id this message answers, as written in the message you received.")
                putJsonObject("expectReply") { put("type", "boolean"); put("description", "Wait for a reply: it wakes you when it arrives.") }
                number("timeoutSeconds", "With expectReply: how long to wait for it, 60 to 604800 seconds (one day by default). You are woken either way.")
            })
            tool("list_devices", "Your owner's devices: id, name, platform, whether they are online, the sessions they host (running and paused) and the folders they publish (id, name). " +
                "`thisDevice` marks the one this session runs on. A session can be started only on an online device, in one of its folders.", schema(emptyList()) {})
            tool("list_messages", "The messages that reached this session since you last looked: from other sessions, and the answers to your waits. Each is shown once. " +
                "Nothing brings them to you on its own: call it when you finish a step, before you end your turn, and when you are told a message arrived.", schema(emptyList()) {})
            tool("start_session", "${SessionsDocs.EXCEPTIONAL} Starts a session on one of your owner's devices (default: this session's device and folder), with `message` as its " +
                "first message. Unless your owner approves this session's actions in advance, they are asked first: the answer returns a waitId, and their decision wakes you. " +
                "The new session's permissions are at most this session's.", schema(listOf("name", "message")) {
                text("name", "The new session's name, at most 200 characters.")
                text("message", "Its first message: everything the new session needs to work alone, since it does not see this conversation.")
                text("device", "A device id from list_devices (default: this session's device).")
                text("folder", "A folder id of that device from list_devices (default: this session's folder, on this device).")
                text("agent", "claude or codex (default: this session's agent).")
                text("model", "The agent's model (default: this session's model, for the same agent).")
                text("permissionMode", "ask or bypass, at most this session's own (default: this session's).")
            })
        }

        private fun JsonArrayBuilder.tool(name: String, description: String, inputSchema: JsonObject) = addJsonObject {
            put("name", name); put("description", description); put("inputSchema", inputSchema)
        }
    }
}
