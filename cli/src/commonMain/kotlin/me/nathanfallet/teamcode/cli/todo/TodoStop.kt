package me.nathanfallet.teamcode.cli.todo

import com.github.ajalt.clikt.command.SuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import me.nathanfallet.teamcode.api.models.*
import me.nathanfallet.teamcode.cli.cloud.agent.LOCAL_STOP_TIMEOUT_SECONDS
import me.nathanfallet.teamcode.cli.launch.AgentEnvironment
import me.nathanfallet.teamcode.cli.mcp.relayClient
import me.nathanfallet.teamcode.client.TeamCodeClient
import me.nathanfallet.teamcode.client.TeamCodeException
import okio.FileSystem
import okio.Path.Companion.toPath

/**
 * `teamcode cloud todo-stop --relay URL --session ID [--run ID]`: the `Stop` hook of an agent that keeps a todo
 * (docs/todos.md, "The Stop hook"). Reads the hook input on standard input (at most 8 MiB), decides ([TodoStop.decide]) and prints Claude
 * Code's `{"decision":"block","reason":"..."}` when the turn must go on. Anything else prints nothing and exits 0: a failure of TeamCode never
 * keeps the agent from stopping, but it is recorded on the list (`hook_error`). The input's content is not kept or logged; only the last
 * message (at most 600 characters) reaches the owner, in the wait opened when the agent is blocked.
 */
internal class CloudTodoStop : SuspendingCliktCommand(name = "todo-stop") {
    override val hiddenFromHelp = true
    override fun help(context: Context) = "Send the agent back to work while its todo has open items and nothing waits (run by the agent's Stop hook, not by hand)."
    private val relay by option("--relay", help = "The launcher's loopback relay, http://127.0.0.1:<port>.").required()
    private val session by option("--session", help = "The session whose todo this is.").required()
    private val run by option("--run", help = "The agent run this hook belongs to.")
    private val wake by option("--wake", help = "Give the agent what was queued for its session (answers, messages from other sessions) and hold it while a wait is open (a local teamcode run).").flag()
    override suspend fun run() {
        val input = StringBuilder()
        for (line in generateSequence(::readlnOrNull)) {
            if (input.length + line.length > MAX_INPUT_CHARS) break
            input.append(line).append('\n')
        }
        if (!SESSION_ID.matches(session) || (run?.let { RunIdentifiers.isValid(it) } == false)) return
        val answer = try {
            relayClient("TEAMCODE_TODO", run, relay).use { client ->
                TodoStop.decide(input.toString(), ClientTodoStopApi(client, session), TodoChecks(ProcessRunner, session))
            }
        } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
        if (answer != null) {
            // The todo sends the agent back to work: what other sessions wrote meanwhile goes with it, rather than waiting for a stop that passes.
            val pending = if (!wake) emptyList() else try {
                relayClient("TEAMCODE_TODO", run, relay).use { client -> TodoStop.pending(ClientTodoWakeApi(client, session)) }
            } catch (error: CancellationException) { throw error } catch (_: Exception) { emptyList() }
            echo(TodoStop.withMessages(answer, pending)); return
        }
        if (!wake) return
        // The stop passes: a wait that is open keeps the agent here until it is answered (a local run has nothing else to wake it).
        val held = try {
            relayClient("TEAMCODE_TODO", run, relay).use { client -> TodoStop.hold(ClientTodoWakeApi(client, session)) }
        } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
        if (held != null) echo(held)
    }
    private companion object { const val MAX_INPUT_CHARS = 8 * 1_048_576; val SESSION_ID = Regex("[a-zA-Z0-9-]{1,36}") }
}

/**
 * `teamcode cloud todo-context --relay URL --session ID [--run ID]`: the `SessionStart` hook of an agent that keeps a todo. After a
 * compaction (`compact`) and when the session resumes (`resume`) it prints the plan reference, the list and the next item as the
 * context Claude Code injects ([TodoStop.contextOutput]); at any other start, or on any failure, it prints nothing and exits 0.
 */
internal class CloudTodoContext : SuspendingCliktCommand(name = "todo-context") {
    override val hiddenFromHelp = true
    override fun help(context: Context) = "Remind the agent of its todo after a compaction or on resume (run by the agent's SessionStart hook, not by hand)."
    private val relay by option("--relay", help = "The launcher's loopback relay, http://127.0.0.1:<port>.").required()
    private val session by option("--session", help = "The session whose todo this is.").required()
    private val run by option("--run", help = "The agent run this hook belongs to.")
    override suspend fun run() {
        val input = StringBuilder()
        for (line in generateSequence(::readlnOrNull)) {
            if (input.length + line.length > 1_048_576) break
            input.append(line).append('\n')
        }
        if (!Regex("[a-zA-Z0-9-]{1,36}").matches(session) || (run?.let { RunIdentifiers.isValid(it) } == false)) return
        val output = try {
            relayClient("TEAMCODE_TODO", run, relay).use { client -> TodoStop.contextOutput(input.toString()) { withTimeoutOrNull(TodoStop.CALL_MILLIS) { client.todoContext().text } } }
        } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
        if (output != null) echo(output)
    }
}

/** What the hook asks of the server, so the decision can be tested without one. */
internal interface TodoStopApi {
    suspend fun stop(request: TodoStopRequest): TodoStopView
    suspend fun link(itemId: String, link: LinkTodoItemRequest)
    suspend fun hookError(text: String)
}

internal class ClientTodoStopApi(private val client: TeamCodeClient, private val session: String) : TodoStopApi {
    override suspend fun stop(request: TodoStopRequest) = client.todoStop(request.copy(sessionId = null))
    override suspend fun link(itemId: String, link: LinkTodoItemRequest) {
        try { client.linkTodoItem(itemId, link.copy(sessionId = null)) } catch (error: TeamCodeException) { if (error.code != "already_linked") throw error }
    }
    override suspend fun hookError(text: String) { client.todoHookError(TodoHookErrorRequest(null, text)) }
}

/** What the hold asks of the server, so it can be tested without one. */
internal interface TodoWakeApi {
    suspend fun wake(request: TodoWakeRequest): TodoWakeView
}

internal class ClientTodoWakeApi(private val client: TeamCodeClient, private val session: String) : TodoWakeApi {
    override suspend fun wake(request: TodoWakeRequest) = client.todoWake(request.copy(sessionId = null))
}

internal object TodoStop {
    /** How long the Stop hook of a local run may hold the agent for a wait: its own timeout in the settings, less a minute. */
    const val HOLD_MILLIS = LOCAL_STOP_TIMEOUT_SECONDS * 1_000L - 60_000L
    /** One question of the hold: the server answers as soon as something arrives, or after this long. */
    const val WAKE_MILLIS = 20_000L
    private const val WAKE_CALL_MILLIS = WAKE_MILLIS + 15_000L
    /** Failures in a row (a server that cannot be reached) after which the hold lets the agent stop. */
    private const val WAKE_FAILURES = 6
    private const val WAKE_RETRY_MILLIS = 5_000L

    /**
     * The Stop hook of a local run, after the todo let the stop pass (docs/waits.md, "A local run"): while a wait of the session is open
     * it asks the server for its answer, up to [budgetMillis], and returns the block that gives the agent the message (`reason`), so
     * the agent goes on in the same session. Null when no wait is open (the stop stands), when the budget is spent, or when the server
     * cannot be reached for [WAKE_FAILURES] calls in a row or refuses (the answer then stays on the wait, in the apps).
     */
    suspend fun hold(api: TodoWakeApi, budgetMillis: Long = HOLD_MILLIS, sleep: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
        now: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() }): String? {
        val deadline = now() + budgetMillis
        var failures = 0
        while (now() < deadline) {
            val view = try {
                withTimeoutOrNull(WAKE_CALL_MILLIS) { api.wake(TodoWakeRequest(null, WAKE_MILLIS)) }
            } catch (error: CancellationException) { throw error }
            catch (error: TeamCodeException) { if (error.statusCode in setOf(400, 401, 403, 404, 409)) return null else null }
            catch (_: Exception) { null }
            if (view == null) {
                if (++failures >= WAKE_FAILURES) return null
                sleep(WAKE_RETRY_MILLIS)
                continue
            }
            failures = 0
            if (view.messages.isNotEmpty()) return buildJsonObject { put("decision", "block"); put("reason", view.messages.joinToString("\n\n")) }.toString()
            if (!view.open) return null
        }
        return null
    }

    /**
     * What is queued for the session right now (messages from other sessions, a late answer), handed over once, without waiting: the
     * server answers at once. Empty when there is nothing, or when the server cannot be asked; nothing is lost then, it stays queued.
     */
    suspend fun pending(api: TodoWakeApi): List<String> = try {
        withTimeoutOrNull(CALL_MILLIS) { api.wake(TodoWakeRequest(null, 0)) }?.messages.orEmpty()
    } catch (error: CancellationException) { throw error } catch (_: Exception) { emptyList() }

    /** The todo's block [answer] (`{"decision":"block","reason":...}`) with [messages] after its reason; [answer] itself when there are none. */
    fun withMessages(answer: String, messages: List<String>): String {
        if (messages.isEmpty()) return answer
        val body = try { Json.parseToJsonElement(answer) as? JsonObject } catch (_: Exception) { null } ?: return answer
        val reason = (body["reason"] as? JsonPrimitive)?.contentOrNull ?: return answer
        return JsonObject(body + ("reason" to JsonPrimitive((listOf(reason) + messages).joinToString("\n\n")))).toString()
    }

    /** The whole decision, inside the hook's own timeout of 150 s ([me.nathanfallet.teamcode.cli.cloud.agent.cloudHookSettings]). */
    const val TIMEOUT_MILLIS = 140_000L
    /** One question to the server may take: a slower one is an infrastructure problem, never a reason to hold the agent. */
    const val CALL_MILLIS = 20_000L
    private const val MAX_LAST_MESSAGE = 600
    /** The checks that cost one `gh` call or nothing (the server reads artifacts and waits itself): run for every open item, not `command`. */
    private val CHEAP = setOf("pr_merged", "release_contains", "artifact_published", "wait_answered")

    /**
     * The hook's output for one `Stop` [input], or null for no output. Never holds the agent for the list's sake when the server cannot be
     * reached, answers late, is older than `todos.v1`, or fails: that is recorded (best effort) and the stop passes. It never relaxes on
     * `stop_hook_active`: the bound is the server's counter of stops without progress.
     */
    suspend fun decide(input: String, api: TodoStopApi, checks: TodoChecks, transcripts: (String) -> List<String> = ::pullRequestsOf): String? {
        val body = try { Json.parseToJsonElement(input) as? JsonObject } catch (_: Exception) { null } ?: return null
        val event = (body["hook_event_name"] as? JsonPrimitive)?.contentOrNull
        if (event != null && event != "Stop") return null
        fun listed(key: String) = (body[key] as? JsonArray)?.isNotEmpty() == true
        val background = listed("background_tasks") || listed("session_crons")
        val last = (body["last_assistant_message"] as? JsonPrimitive)?.contentOrNull?.take(MAX_LAST_MESSAGE)
        val transcript = (body["transcript_path"] as? JsonPrimitive)?.contentOrNull
        return try {
            // A null output is "let it stop"; only a missing outcome is a timeout.
            val outcome = withTimeoutOrNull(TIMEOUT_MILLIS) { Output(run(background, last, transcript, api, checks, transcripts)) }
            if (outcome == null) { failed(api, "The stop hook ran out of time (${TIMEOUT_MILLIS / 1000} s)."); null } else outcome.text
        } catch (error: CancellationException) { throw error }
        catch (error: TeamCodeException) { failed(api, "The server answered ${error.code} to the stop hook."); null }
        catch (error: Exception) { failed(api, "The stop hook failed (${error::class.simpleName})."); null }
    }

    private class Output(val text: String?)

    private suspend fun failed(api: TodoStopApi, text: String) {
        try { withTimeoutOrNull(CALL_MILLIS) { api.hookError(text) } } catch (error: CancellationException) { throw error } catch (_: Exception) { }
    }

    private suspend fun run(background: Boolean, last: String?, transcript: String?, api: TodoStopApi, checks: TodoChecks, transcripts: (String) -> List<String>): String? {
        var answer = call(api, TodoStopRequest(phase = "begin", background = background))
        if (answer.action == "verify") {
            val list = answer.todo ?: return null
            val reports = verification(list, api, checks) { item -> item.status == "doing" || (item.status == "todo" && item.doneWhen.checks.all { it.type in CHEAP }) }
            val orphans = transcript?.let { try { transcripts(it) } catch (_: Exception) { emptyList() } }.orEmpty().filter { url -> list.items.none { item -> item.links.any { it.ref == url } } }.take(5)
            answer = call(api, TodoStopRequest(phase = "verify", background = background, items = reports, orphans = orphans, lastMessage = last))
        }
        if (answer.action == "settle") {
            val list = answer.todo ?: return null
            val reports = verification(list, api, checks) { it.status == "done" }
            answer = call(api, TodoStopRequest(phase = "settle", background = background, items = reports, lastMessage = last))
        }
        if (answer.action == "block") answer.reason?.let { return buildJsonObject { put("decision", "block"); put("reason", it) }.toString() }
        return null
    }

    private suspend fun call(api: TodoStopApi, request: TodoStopRequest): TodoStopView =
        withTimeoutOrNull(CALL_MILLIS) { api.stop(request) } ?: throw IllegalStateException("The server did not answer in ${CALL_MILLIS / 1000} s.")

    /** Runs the checks of the selected items in parallel, binds what they found (a PR by its marker), and reports each outcome by position. */
    private suspend fun verification(list: TodoView, api: TodoStopApi, checks: TodoChecks, selected: (TodoItemView) -> Boolean): List<TodoStopItemInput> = coroutineScope {
        list.items.filter(selected).map { item ->
            async {
                val outcomes = checks.run(list, item, null, emptyList())
                for (link in outcomes.flatMap { it.second.links }.distinctBy { it.kind to it.ref }) {
                    try { api.link(item.id, link) } catch (error: CancellationException) { throw error } catch (_: Exception) { }
                }
                TodoStopItemInput(item.id, outcomes.map { (index, outcome) -> TodoCheckReportInput(index, outcome.passed, outcome.observed.take(2_000), outcome.urls.take(10)) })
            }
        }.awaitAll()
    }

    /**
     * The hook as a shell command, for the agent's settings: the binary, the relay of this launch, the session and the run. [wake]:
     * the session is a local run's, so the hook also holds the agent for an open wait ([hold]).
     */
    fun hookCommand(binary: String, port: Int, sessionId: String, runId: String?, wake: Boolean = false): String {
        require(port in 1..65535 && Regex("[a-zA-Z0-9-]{1,36}").matches(sessionId) && (runId == null || RunIdentifiers.isValid(runId)))
        return "${AgentEnvironment.quote(binary)} cloud todo-stop --relay http://127.0.0.1:$port --session $sessionId" + (runId?.let { " --run $it" } ?: "") + (if (wake) " --wake" else "")
    }

    /** The `SessionStart` hook as a shell command, for the agent's settings. */
    fun contextCommand(binary: String, port: Int, sessionId: String, runId: String?): String {
        require(port in 1..65535 && Regex("[a-zA-Z0-9-]{1,36}").matches(sessionId) && (runId == null || RunIdentifiers.isValid(runId)))
        return "${AgentEnvironment.quote(binary)} cloud todo-context --relay http://127.0.0.1:$port --session $sessionId" + (runId?.let { " --run $it" } ?: "")
    }

    /** The `SessionStart` sources that get the reminder: a compaction loses the list from the context, a resume starts without it. */
    val CONTEXT_SOURCES = setOf("compact", "resume")

    /**
     * The hook output for one `SessionStart` [input]: Claude Code's `additionalContext` carrying [text], or null (another source, no
     * active list, an unreadable input or a failing [text]). Reading the list never keeps a session from starting.
     */
    suspend fun contextOutput(input: String, text: suspend () -> String?): String? {
        val body = try { Json.parseToJsonElement(input) as? JsonObject } catch (_: Exception) { null } ?: return null
        if ((body["hook_event_name"] as? JsonPrimitive)?.contentOrNull.let { it != null && it != "SessionStart" }) return null
        if ((body["source"] as? JsonPrimitive)?.contentOrNull !in CONTEXT_SOURCES) return null
        val block = try { text() } catch (error: CancellationException) { throw error } catch (_: Exception) { null }?.takeIf { it.isNotBlank() } ?: return null
        return buildJsonObject { putJsonObject("hookSpecificOutput") { put("hookEventName", "SessionStart"); put("additionalContext", block) } }.toString()
    }

    private val PR_URL = Regex("https://github\\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/pull/\\d+")
    private const val MAX_TRANSCRIPT_BYTES = 64L * 1_048_576
    private const val MAX_LINE = 1_048_576

    /**
     * The pull requests this session opened: the address a successful `gh pr create` printed, found in the Claude Code transcript (a Bash
     * call whose command has `gh pr create`, then the result with the same `tool_use_id`). Only addresses leave this function: nothing else
     * of the transcript is kept. The format is Claude Code's own: a line that does not read as expected is skipped.
     */
    fun pullRequestsOf(path: String, fs: FileSystem = FileSystem.SYSTEM): List<String> {
        val file = path.toPath()
        if (fs.metadataOrNull(file)?.isRegularFile != true) return emptyList()
        val creating = HashSet<String>()
        val found = LinkedHashSet<String>()
        var read = 0L
        fs.read(file) {
            while (true) {
                val line = readUtf8Line() ?: break
                read += line.length + 1
                if (read > MAX_TRANSCRIPT_BYTES) break
                if (line.length > MAX_LINE || ("gh pr create" !in line && creating.isEmpty())) continue
                val message = (try { Json.parseToJsonElement(line) as? JsonObject } catch (_: Exception) { null })?.get("message") as? JsonObject ?: continue
                val content = message["content"] as? JsonArray ?: continue
                for (block in content) {
                    val o = block as? JsonObject ?: continue
                    when ((o["type"] as? JsonPrimitive)?.contentOrNull) {
                        "tool_use" -> {
                            val command = ((o["input"] as? JsonObject)?.get("command") as? JsonPrimitive)?.contentOrNull
                            val id = (o["id"] as? JsonPrimitive)?.contentOrNull
                            if (command != null && id != null && "gh pr create" in command) creating += id
                        }
                        "tool_result" -> {
                            val id = (o["tool_use_id"] as? JsonPrimitive)?.contentOrNull
                            if (id !in creating || (o["is_error"] as? JsonPrimitive)?.booleanOrNull == true) continue
                            val text = when (val c = o["content"]) { is JsonPrimitive -> c.contentOrNull.orEmpty(); is JsonArray -> c.joinToString("\n") { ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty() }; else -> "" }
                            PR_URL.findAll(text).forEach { found += it.value }
                        }
                    }
                }
            }
        }
        return found.toList()
    }
}
