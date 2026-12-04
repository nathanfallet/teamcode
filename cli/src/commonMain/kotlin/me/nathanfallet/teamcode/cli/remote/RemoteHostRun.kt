package me.nathanfallet.teamcode.cli.remote

import com.github.ajalt.clikt.core.CliktError
import kotlinx.coroutines.*
import me.nathanfallet.teamcode.api.BuildInfo
import me.nathanfallet.teamcode.api.models.*
import me.nathanfallet.teamcode.cli.cloud.RunnerCalls
import me.nathanfallet.teamcode.cli.cloud.RunnerLoop
import me.nathanfallet.teamcode.cli.cloud.agent.*
import me.nathanfallet.teamcode.cli.config.configPath
import me.nathanfallet.teamcode.cli.hooks.HookEvents
import me.nathanfallet.teamcode.cli.hooks.teamHookSync
import me.nathanfallet.teamcode.cli.hooks.teamHooksSupported
import me.nathanfallet.teamcode.cli.launch.AgentEnvironment
import me.nathanfallet.teamcode.cli.launch.ArtifactsMcp
import me.nathanfallet.teamcode.cli.launch.WaitsMcp
import me.nathanfallet.teamcode.cli.launch.WorkflowMcp
import me.nathanfallet.teamcode.cli.launch.TodoMcp
import me.nathanfallet.teamcode.cli.launch.MemoryMcp
import me.nathanfallet.teamcode.api.models.Todos
import me.nathanfallet.teamcode.cli.launch.ENVIRONMENT_CAPABILITY
import me.nathanfallet.teamcode.cli.launch.GuidancePlugin
import me.nathanfallet.teamcode.cli.launch.trackedRun
import me.nathanfallet.teamcode.cli.platform.installServiceSignalHandlers
import me.nathanfallet.teamcode.cli.platform.environment
import me.nathanfallet.teamcode.cli.platform.listenUnix
import me.nathanfallet.teamcode.cli.platform.secureRandomBytes
import me.nathanfallet.teamcode.cli.platform.serviceStopRequested
import me.nathanfallet.teamcode.cli.platform.servicePlatform
import me.nathanfallet.teamcode.cli.platform.REMOTE_AGENT_SCRUBBED_PREFIXES
import me.nathanfallet.teamcode.cli.platform.startAgentProcess
import me.nathanfallet.teamcode.cli.platform.writePrivateFile
import me.nathanfallet.teamcode.cli.cloud.RunnerInference
import me.nathanfallet.teamcode.cli.proxy.proxyServer
import me.nathanfallet.teamcode.cli.service.loadService
import me.nathanfallet.teamcode.client.TeamCodeClient
import me.nathanfallet.teamcode.client.TeamCodeException
import me.nathanfallet.teamcode.config.configSibling
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.time.Clock
import me.nathanfallet.teamcode.cli.update.BackgroundInstallationLease
import me.nathanfallet.teamcode.cli.update.applyPendingServiceRestart
import me.nathanfallet.teamcode.cli.update.managedInstallation

/** Advertised by a server that gives a remote host a credential confined to its session for the agent's relays. */
internal const val SESSION_CREDENTIAL_CAPABILITY = "cloud.remote.session-credential.v1"

/** The run label that ties the host's registered run to its session, for quotas, budgets and the runs page. */
internal const val SESSION_RUN_LABEL = "teamcode.session"

/**
 * Hosts a remote session on this device until it pauses, is deleted or is taken over by another host: the cloud
 * runner's lifecycle ([RunnerLoop]: register, heartbeats every 15 s, drain and checkpoint on a pause) and agent host
 * ([AgentHost]: the agent in stream-json or app-server mode, transcript upload, input long-poll), called with the member's
 * own login instead of a pod's token. The agent's inference goes through a loopback proxy in this process, exactly as
 * under `teamcode run`, for a registered run labelled with the session; it gets the team's MCP servers, the member's
 * approved team hooks (Claude Code), the artifact tools, the wait tools and the member's environment variables. Nothing is written in
 * the session's directory by TeamCode itself; the conversation id stays beside `config.json`, and the files members
 * attach to messages go to `<user temp>/teamcode-<uid>/<sessionId>/` ([SessionUploads]), kept across pauses and
 * removed when the session ends (a week at most).
 *
 * SIGINT or SIGTERM asks the server for a pause: the agent finishes its turn (up to the drain deadline), the host
 * checkpoints and exits. Returns the process exit code.
 */
internal suspend fun hostRemoteSession(client: TeamCodeClient, record: RemoteSessionRecord, report: (String) -> Unit,
    stopRequested: () -> Boolean = ::serviceStopRequested, accepted: AcceptedHost? = null): Int = coroutineScope {
    val features = client.capabilities().features
    val session = record.sessionId
    val (team, epoch) = if (accepted != null) accepted.teamId to accepted.epoch else takeSession(client, session, report).let { hosted ->
        report("Hosting ${hosted.session.name} (epoch ${hosted.epoch}) in ${record.directory}.")
        hosted.teamId to hosted.epoch
    }
    if (accepted != null) report("Hosting session $session (epoch $epoch) for this device's daemon, in ${record.directory}.")
    // Started by `remote start` or `resume`, the host holds the installation lease: an update defers the local service's
    // restart until it ends, as for `teamcode run`. Started by the daemon, it holds none (decision 12): it does not use the
    // service's proxy, and that restart is what pauses it, before the new daemon resumes it on the new version. It holds
    // one only while its agent has background work in flight ([BackgroundInstallationLease]), so an update does not kill it.
    val lease = if (accepted != null) null else me.nathanfallet.teamcode.cli.update.agentInstallationLease(loadService(configPath())?.executable, report)
    try {
        trackedRun(client, record.agent, "interactive", "team.runs.v1" in features, report = report, labels = mapOf(SESSION_RUN_LABEL to session)) { runId ->
            hostExecution(client, record, team, epoch, runId, features, report, stopRequested, daemonHosted = accepted != null)
        }
    } finally {
        try { lease?.close() } finally {
            lease?.let { withContext(NonCancellable) { me.nathanfallet.teamcode.cli.update.applyPendingServiceRestart(it.store, report = report) } }
        }
    }
}

/**
 * The held session credential of this host's epoch, asked of the server with the member's login (the runner channel) and
 * renewed like a pod's; null on a server that does not advertise [SESSION_CREDENTIAL_CAPABILITY], where the relays keep the
 * member's login and the agent can reach the answer route through it (docs/cloud-sessions.md).
 */
internal fun remoteSessionCredential(client: TeamCodeClient, features: List<String>, team: String, session: String, epoch: Int, report: (String) -> Unit,
    now: () -> Long = { Clock.System.now().toEpochMilliseconds() }): RunnerInference? = remoteSessionCredential(client, features, team, session, { epoch }, report, now)

/** Same, for a host whose epoch changes while it runs (a local session resumed after its computer was offline): the epoch is read at each renewal. */
internal fun remoteSessionCredential(client: TeamCodeClient, features: List<String>, team: String, session: String, epoch: () -> Int, report: (String) -> Unit,
    now: () -> Long = { Clock.System.now().toEpochMilliseconds() }): RunnerInference? =
    if (SESSION_CREDENTIAL_CAPABILITY !in features) null
    else RunnerInference({ client.runnerSessionCredential(RunnerInferenceRequest(team, session, epoch())) }, log = report, what = "session credential", now = now)

/** An epoch the device's daemon already opened (`POST /cloud/sessions/{id}/host`) for this host to run. */
internal data class AcceptedHost(val teamId: String, val epoch: Int)

private suspend fun hostExecution(client: TeamCodeClient, record: RemoteSessionRecord, team: String, epoch: Int, runId: String?, features: List<String>,
    report: (String) -> Unit, stopRequested: () -> Boolean, daemonHosted: Boolean = false): Int = coroutineScope {
    val session = record.sessionId
    val calls = object : RunnerCalls {
        override suspend fun register() = client.runnerRegister(RunnerRegisterRequest(team, session, epoch))
        override suspend fun heartbeat(ready: Boolean) = heartbeat(ready, background = false)
        override suspend fun heartbeat(ready: Boolean, background: Boolean) = client.runnerHeartbeat(RunnerHeartbeatRequest(team, session, epoch, ready, background))
        override suspend fun checkpoint(completed: Boolean) = client.runnerCheckpoint(RunnerCheckpointRequest(team, session, epoch, completed))
    }
    val channel = object : AgentChannel {
        override suspend fun agent() = client.runnerAgent(RunnerAgentRequest(team, session, epoch))
        override suspend fun events(events: List<RunnerEventView>) = client.runnerEvents(RunnerEventsRequest(team, session, epoch, events))
        override suspend fun inputs(waitMillis: Long) = client.runnerInputs(RunnerInputsRequest(team, session, epoch, waitMillis)).inputs
        override suspend fun poll(waitMillis: Long, desiredState: String, acceptsFiles: Boolean, acceptsTaskStops: Boolean) =
            client.runnerInputs(RunnerInputsRequest(team, session, epoch, waitMillis, desiredState, acceptsFiles, acceptsTaskStops, acceptsModelChanges = true, acceptsEffortChanges = true))
        override suspend fun acknowledge(acks: List<RunnerInputAckView>) = client.runnerAcknowledge(RunnerInputAckRequest(team, session, epoch, acks))
        override suspend fun file(fileId: String, maxBytes: Long, receive: (ByteArray, Int) -> Unit) = client.runnerFile(team, session, epoch, fileId, maxBytes, receive)
    }
    val hooks = if (record.agent == "claude") approvedHooks(client, features, report) else emptyList()
    val plugin = if (hooks.isEmpty()) null else try { GuidancePlugin.create(configPath(), null, hooks) }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { report("The team hooks could not be prepared; the agent starts without them."); null }
    val localToken = secureRandomBytes(32).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    // The agent's artifact, wait and workflow relays act with a credential confined to this session, never with the member's
    // login, when the server issues one. An older server does not: its relays keep the member's login (docs/waits.md).
    val sessionCredential = remoteSessionCredential(client, features, team, session, epoch, report)
    val sessionClient = sessionCredential?.let { held -> client.withCredential { held.token() } }
    val proxy = proxyServer(client, localToken, 0, upstreamReady = null, sessionClient = sessionClient) { report(it) }
    try {
        proxy.start(wait = false)
        // Again after the proxy, whose engine installs its own handlers.
        installServiceSignalHandlers()
        val port = proxy.engine.resolvedConnectors().single().port
        val tools = HostAgentTools(client, record.directory, features, plugin?.directory?.toString(), report, sessionId = session, relayClient = sessionClient)
        // The wait secrets of the session (docs/waits.md#secrets), read with the runner route as the member's own login: held in
        // this process only and given to the agent's Bash commands, never to its process environment.
        val secrets = if ("cloud.variables.v1" in features && record.agent == "claude")
            RunnerVariables({ client.runnerVariables(RunnerVariablesRequest(team, session, epoch)).let { EnvironmentVariablesView(secrets = it.secrets, oneTime = it.oneTime) } }, log = report)
        else null
        // The agent's `Stop` hook reports its scheduled wake-ups on a private socket of this host, as in a cloud runner.
        var wakeups: (Int) -> Unit = {}
        val wakeupSocket = if (record.agent == "claude") wakeupSocket(session, report, secrets) { wakeups(it) } else null
        val members = ENVIRONMENT_CAPABILITY in features
        val variables = if (members || wakeupSocket?.script != null) AgentVariables { kind ->
            (if (members) memberVariables(client, report) else emptyMap()) +
                (wakeupSocket?.script?.takeIf { kind == "claude" }?.let { mapOf(AgentEnvironment.CLAUDE_ENV_FILE to it) }.orEmpty())
        } else null
        val agent = AgentHost(channel, { command, overrides, directory -> startAgentProcess(command.command, command.arguments, overrides, directory, REMOTE_AGENT_SCRUBBED_PREFIXES) },
            RemoteSessions().conversation(session), record.directory, BuildInfo.VERSION, log = report,
            inference = { AgentInferenceEndpoint(port, localToken, runId) }, tools = tools, variables = variables, uploads = uploads(session, report),
            stateHook = wakeupSocket?.hook)
        wakeups = agent::scheduledWakeups
        val wakeupServer = wakeupSocket?.let { launch { it.broker.serve() } }
        val loop = RunnerLoop(calls, log = report, agent = agent)
        // A daemon's host: while the agent's background work runs, an update waits before restarting the service (which pauses this session).
        val backgroundLease = if (!daemonHosted) null else launch {
            BackgroundInstallationLease({ agent.backgroundTasksInFlight }, BackgroundInstallationLease::acquireNow, {
                managedInstallation()?.let { store -> applyPendingServiceRestart(store, report = report) }
            }, now = { Clock.System.now().toEpochMilliseconds() }).run()
        }
        val work = async {
            try { loop.run() }
            catch (error: RunnerLoop.RunnerRefused) {
                report("The server refused this host (HTTP ${error.status}): sign in again with teamcode login, or check that this device was not removed.")
                RunnerLoop.EXIT_REFUSED
            }
        }
        var aborted = false
        val stop = launch { pauseOnSignal(client, session, stopRequested, report) { aborted = true; work.cancel() } }
        try { work.await() }
        catch (error: CancellationException) {
            // Our own cancellation propagates; only the abort after a failed pause request ends the host normally.
            currentCoroutineContext().ensureActive()
            if (!aborted) throw error
            RunnerLoop.EXIT_FENCED_OR_DONE
        } finally { stop.cancel(); backgroundLease?.cancel(); wakeupServer?.cancel(); wakeupSocket?.remove() }
    } finally {
        withContext(NonCancellable) {
            proxy.stop(500, 5_000)
            sessionCredential?.clear()
            sessionClient?.close()
            try { plugin?.close() } catch (_: Exception) { report("The temporary team hooks plugin could not be removed.") }
        }
    }
}

/**
 * Opens the host's epoch. A session still pausing (a message woke it while its previous host drained its turn) is
 * retried every [retryMillis] for up to [PAUSING_RETRIES] attempts; any other refusal is final.
 */
internal suspend fun takeSession(client: TeamCodeClient, session: String, report: (String) -> Unit, retryMillis: Long = 2_000): CloudHostView {
    var attempt = 0
    while (true) {
        try { return client.hostCloudSession(session) }
        catch (error: CancellationException) { throw error }
        catch (error: TeamCodeException) {
            if (error.code != "session_pausing" || ++attempt >= PAUSING_RETRIES) throw CliktError("The session cannot run here (${error.describe()}).")
            if (attempt == 1) report("The session is still pausing; waiting for its previous execution to checkpoint.")
            delay(retryMillis)
        }
    }
}

private const val PAUSING_RETRIES = 45

/**
 * On SIGINT or SIGTERM, asks the server to pause the session: the runner loop sees it, drains the turn, checkpoints and
 * exits. When the pause cannot be requested (the server is unreachable), [abort] stops the host now; the server then
 * pauses the session itself 90 s after the last heartbeat.
 */
private suspend fun pauseOnSignal(client: TeamCodeClient, session: String, stopRequested: () -> Boolean, report: (String) -> Unit, abort: () -> Unit) {
    while (!stopRequested()) delay(SIGNAL_POLL_MILLIS)
    report("Pausing the session: the agent finishes its turn, then the host checkpoints and exits.")
    try { client.pauseCloudSession(session) }
    catch (error: CancellationException) { throw error }
    catch (_: Exception) { report("The pause could not be requested; stopping now."); abort() }
}

/** The session's uploads in this user's temporary directory, never under the session's directory; null turns files off. */
private fun uploads(session: String, report: (String) -> Unit): SessionUploads? = try { SessionUploads.remote(session, servicePlatform().userId) }
    catch (_: Exception) { report("Message files are off for this session: no uploads directory."); null }

/** The member's environment variables for each agent start; a failed read starts the agent without them. Only names are printed. */
private suspend fun memberVariables(client: TeamCodeClient, report: (String) -> Unit): Map<String, String> = try {
    val view = client.environmentVariables()
    if (view.unavailable.isNotEmpty()) report("Environment variables unavailable right now: ${view.unavailable.sorted().joinToString(", ")}.")
    AgentEnvironment.accepted(view.variables)
} catch (error: CancellationException) { throw error }
catch (_: Exception) { report("Environment variables could not be read; starting the agent without them."); emptyMap() }

/**
 * The socket the agent's `Stop` hook reports its wake-ups on, its broker, the hook command that does and, when the host serves wait
 * secrets, the `CLAUDE_ENV_FILE` [script] that asks this socket for them before each Bash command (it holds no value).
 */
internal class WakeupSocket(val path: String, val broker: WakeupBroker, val hook: String, val script: String? = null) {
    fun remove() {
        try { FileSystem.SYSTEM.delete(path.toPath(), mustExist = false) } catch (_: Exception) { }
        script?.let { try { FileSystem.SYSTEM.delete(it.toPath(), mustExist = false) } catch (_: Exception) { } }
    }
}

/**
 * Opens the host's wake-up socket beside the remote records (a short, private path: socket paths are limited to about 100
 * bytes; on Windows an AF_UNIX socket, which needs Windows 10 1803 and an ASCII-only path or 8.3 short path), or null when the
 * socket cannot be opened: the agent then runs without the hook, and a session whose agent has only scheduled wake-ups can be paused for inactivity, as before.
 */
internal fun wakeupSocket(session: String, report: (String) -> Unit, secrets: RunnerVariables? = null, wakeups: (Int) -> Unit): WakeupSocket? = try {
    val path = configSibling(configPath(), "remote").toPath() / "${session.take(8)}.wake.sock"
    val binary = (try { managedInstallation()?.paths?.launcher?.toString() } catch (_: Exception) { null }) ?: servicePlatform().executable
    val broker = WakeupBroker(listenUnix(path.toString()), wakeups, variables = secrets, log = report)
    // A script the user already had in CLAUDE_ENV_FILE still runs, first. It names the socket and holds no value.
    val script = if (secrets == null) null else try {
        val file = (configSibling(configPath(), "remote").toPath() / "${session.take(8)}.env.sh").toString()
        writePrivateFile(file, AgentEnvironment.cloudScript(binary, path.toString(), environment(AgentEnvironment.CLAUDE_ENV_FILE)?.takeIf { it.isNotBlank() }))
        file
    } catch (error: CancellationException) { throw error } catch (_: Exception) { report("The environment script could not be written; wait secrets will not reach the agent's commands."); null }
    WakeupSocket(path.toString(), broker, "${AgentEnvironment.quote(binary)} cloud agent-state --socket ${AgentEnvironment.quote(path.toString())}", script)
} catch (error: CancellationException) { throw error }
catch (_: Exception) { null }

/** The team hooks this member approved on this device, as under `teamcode run`; never blocks the host. */
private suspend fun approvedHooks(client: TeamCodeClient, features: List<String>, report: (String) -> Unit) =
    if ("team.hooks.v1" !in features || !teamHooksSupported()) emptyList() else try {
        val plan = teamHookSync(client).plan()
        if (plan.awaiting.isNotEmpty()) report("Team hooks awaiting your approval: ${plan.awaiting.joinToString(", ") { it.name }}; review them with teamcode hooks list.")
        plan.installed.filter { HookEvents.forAgent("claude", it.definition).isNotEmpty() }
    } catch (error: CancellationException) { throw error }
    catch (_: Exception) { report("Team hooks could not be read; continuing without them."); emptyList() }

/**
 * The team's tools on the member's own device: MCP servers through the local proxy, the artifact tools rooted at the
 * directory, and the wait tools for [sessionId] when the server serves waits. [executable] is this TeamCode binary.
 */
internal class HostAgentTools(
    private val client: TeamCodeClient,
    private val directory: String,
    private val features: List<String>,
    private val plugin: String?,
    private val report: (String) -> Unit,
    private val sessionId: String? = null,
    /** The credential confined to the session for the artifact policy and the relays, when the server issues one; null: [client]. */
    private val relayClient: TeamCodeClient? = null,
    private val executable: () -> String = { servicePlatform().executable },
) : AgentTools {
    /** The host's relays act with the session credential (or, on a server without it, the member's login): the capability is enough, there is nothing to probe. */
    override suspend fun waits(): WaitsMcp? {
        val session = sessionId ?: return null
        if (Waits.CAPABILITY !in features) return null
        return try { WaitsMcp(executable(), session) } catch (error: CancellationException) { throw error } catch (_: Exception) {
            report("The wait tools could not be prepared; the agent starts without them."); null
        }
    }

    /** Likewise: the member's own login delivers the workflow step of their session when the server serves workflows. */
    override suspend fun workflow(): WorkflowMcp? {
        val session = sessionId ?: return null
        if (Workflows.CAPABILITY !in features) return null
        return try { WorkflowMcp(executable(), session) } catch (error: CancellationException) { throw error } catch (_: Exception) {
            report("The workflow tool could not be prepared; the agent starts without it."); null
        }
    }

    /** Likewise for the todo tools: the capability is enough. */
    override suspend fun todo(): TodoMcp? {
        val session = sessionId ?: return null
        if (Todos.CAPABILITY !in features) return null
        return try { TodoMcp(executable(), session) } catch (error: CancellationException) { throw error } catch (_: Exception) {
            report("The todo tools could not be prepared; the agent starts without them."); null
        }
    }

    /**
     * The session tools act with the credential confined to the session only ([relayClient]): with the member's login, the relay could
     * create any session without the owner's approval, so a server without that credential gets none. The directory read is the probe.
     */
    override suspend fun sessions(): me.nathanfallet.teamcode.cli.launch.SessionsMcp? {
        val session = sessionId ?: return null
        val confined = relayClient ?: return null
        if (!me.nathanfallet.teamcode.cli.launch.sessionsUsable(confined, features, report)) return null
        return try { me.nathanfallet.teamcode.cli.launch.SessionsMcp(executable(), session, me.nathanfallet.teamcode.api.models.CloudSessionStarts.CAPABILITY in features) }
        catch (error: CancellationException) { throw error } catch (_: Exception) {
            report("The session tools could not be prepared; the agent starts without them."); null
        }
    }

    /** Likewise for the memory tools: the capability is enough, and they need no session. */
    override suspend fun memory(): MemoryMcp? {
        if (me.nathanfallet.teamcode.api.models.MemoryApi.CAPABILITY !in features) return null
        return try { MemoryMcp(executable(), sessionId) } catch (error: CancellationException) { throw error } catch (_: Exception) {
            report("The memory tools could not be prepared; the agent starts without them."); null
        }
    }

    override suspend fun prepare(agent: String): List<String> = if ("mcp.gateway.v1" !in features) emptyList() else try {
        withTimeout(20_000) { client.mcpServers() }.map { it.name }.filter { TeamCodeClient.MCP_SERVER_NAME.matches(it) }.distinct()
    } catch (error: TimeoutCancellationException) { report("Team MCP servers could not be listed; the agent starts without them."); emptyList() }
    catch (error: CancellationException) { throw error }
    catch (_: Exception) { report("Team MCP servers could not be listed; the agent starts without them."); emptyList() }

    override suspend fun artifacts(): ArtifactsMcp? {
        if ("artifacts.policy.v1" !in features) return null
        val allowed = try { withTimeout(20_000) { (relayClient ?: client).artifactPolicy() }.canPublish }
            catch (_: TimeoutCancellationException) { false }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { false }
        return if (allowed) ArtifactsMcp(executable(), directory, configDir = configPath().toPath().parent?.toString()) else null
    }

    override suspend fun claudePlugin() = plugin
}

private const val SIGNAL_POLL_MILLIS = 100L
