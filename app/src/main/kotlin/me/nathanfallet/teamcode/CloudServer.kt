package me.nathanfallet.teamcode

import java.util.UUID
import kotlinx.coroutines.*
import me.nathanfallet.teamcode.domain.artifacts.ArtifactObjectStore
import me.nathanfallet.teamcode.domain.automations.AutomationDirectory
import me.nathanfallet.teamcode.domain.automations.AutomationService
import me.nathanfallet.teamcode.domain.automations.CloudAutomationSessions
import me.nathanfallet.teamcode.domain.automations.DispatchAutomationRunsUseCase
import me.nathanfallet.teamcode.domain.automations.ScheduleAutomationsUseCase
import me.nathanfallet.teamcode.domain.automations.WorkflowRunAutomations
import me.nathanfallet.teamcode.domain.cloud.*
import me.nathanfallet.teamcode.domain.github.GitHubLinkService
import me.nathanfallet.teamcode.domain.github.ResolveGitHubAccessUseCase
import me.nathanfallet.teamcode.domain.variants.ResolveEffectiveVariantsUseCase
import me.nathanfallet.teamcode.infrastructure.cloud.ClusterApiException
import me.nathanfallet.teamcode.infrastructure.cloud.KubernetesClusterPort
import me.nathanfallet.teamcode.infrastructure.cloud.KubernetesPodOptions
import me.nathanfallet.teamcode.infrastructure.cloud.SessionNetworkPolicy
import me.nathanfallet.teamcode.infrastructure.database.Database
import me.nathanfallet.teamcode.infrastructure.database.SqlArtifactAdminStore
import me.nathanfallet.teamcode.infrastructure.database.SqlAutomationStore
import me.nathanfallet.teamcode.infrastructure.database.SqlWaitStore
import me.nathanfallet.teamcode.infrastructure.database.SqlWorkflowStore
import me.nathanfallet.teamcode.infrastructure.database.SqlWorkflowRunStore
import me.nathanfallet.teamcode.infrastructure.database.SqlWorkflowProgress
import me.nathanfallet.teamcode.domain.workflows.*
import me.nathanfallet.teamcode.domain.waits.WaitMessages
import me.nathanfallet.teamcode.domain.waits.WaitDefinition
import me.nathanfallet.teamcode.domain.waits.WaitKind
import me.nathanfallet.teamcode.domain.waits.WaitField
import me.nathanfallet.teamcode.domain.waits.WaitAction
import me.nathanfallet.teamcode.domain.workflows.WorkflowService
import me.nathanfallet.teamcode.domain.waits.WaitSecretSource
import me.nathanfallet.teamcode.domain.waits.WaitService
import me.nathanfallet.teamcode.domain.team.Principal
import me.nathanfallet.teamcode.domain.waits.WaitSessions
import me.nathanfallet.teamcode.infrastructure.database.SqlCloudFileStore
import me.nathanfallet.teamcode.infrastructure.database.SqlCloudAdminStore
import me.nathanfallet.teamcode.infrastructure.database.SqlCloudConversationStore
import me.nathanfallet.teamcode.infrastructure.database.SqlCloudInferenceCredentialStore
import me.nathanfallet.teamcode.infrastructure.database.SqlCloudSessionStore
import me.nathanfallet.teamcode.infrastructure.database.SqlCloudRuntimeStore
import me.nathanfallet.teamcode.infrastructure.database.SqlCloudTransferStore
import me.nathanfallet.teamcode.infrastructure.database.SqlDeviceDaemonStore
import me.nathanfallet.teamcode.infrastructure.database.SqlGitHubStore
import me.nathanfallet.teamcode.infrastructure.database.SqlMemberAllowance
import me.nathanfallet.teamcode.infrastructure.database.SqlVariantService
import me.nathanfallet.teamcode.infrastructure.database.SqlModelPolicyStore
import me.nathanfallet.teamcode.infrastructure.github.GitHubAppClient
import me.nathanfallet.teamcode.infrastructure.database.SqlScheduledWork
import me.nathanfallet.teamcode.infrastructure.secrets.CipherSecretSealer
import me.nathanfallet.teamcode.infrastructure.secrets.CredentialCipher
import me.nathanfallet.teamcode.presentation.CloudConversation
import me.nathanfallet.teamcode.presentation.CloudRunnerChannel
import me.nathanfallet.teamcode.presentation.DeviceDaemonChannel

/**
 * Cloud sessions. Built whenever the server has a database, so administrators can configure them from the dashboard;
 * [runtime] (stored in the database) says whether members can use them: while it is off the member-facing routes answer
 * `404` and `cloud.*` capabilities are not advertised. The runner channel and the workers keep serving the sessions that
 * already exist, so turning cloud sessions off never kills a running agent; they stay idle until a runtime is stored.
 */
class CloudServer(
    database: Database, cipher: CredentialCipher, publicOrigin: String, objects: ArtifactObjectStore? = null,
    /** The operator's session network policy, from the deployment variables; never stored or set from the dashboard. */
    sessionNetwork: SessionNetworkPolicy = SessionNetworkPolicy(),
) : AutoCloseable {
    val runtime = CloudRuntimeService(SqlCloudRuntimeStore(database), publicOrigin)
    private val store = SqlCloudSessionStore(database)
    private val adminStore = SqlCloudAdminStore(database, cipher)
    private val cluster = KubernetesClusterPort({ adminStore.connection(it) }, {
        val current = runtime.current
        // Off: no new pod starts. A session already queued waits (and can be deleted) until cloud sessions are on.
        if (!current.enabled) throw CloudConfigurationException("cloud sessions are turned off; queued sessions start once they are on again")
        val image = current.runnerImage ?: throw CloudConfigurationException("no runner image is set; set it on Dashboard → Cloud sessions")
        if (!CloudRuntimeService.usableOrigin(runtime.serverUrl(current))) throw CloudConfigurationException("the callback origin for pods is not HTTPS or is loopback; set the server URL for pods on Dashboard → Cloud sessions")
        KubernetesPodOptions(serverUrl = runtime.serverUrl(current), runnerImage = image, runnerBinary = current.runnerBinary, workspaceAccessMode = current.workspaceAccessMode,
            network = sessionNetwork)
    }, workspaceAccessMode = { runtime.current.workspaceAccessMode })
    private val work = SqlScheduledWork(database)
    private val replica = UUID.randomUUID().toString()

    private val githubStore = SqlGitHubStore(database, cipher)
    private val githubClient = GitHubAppClient()
    private val githubLinked: suspend (String, String) -> Boolean = { teamId, memberId -> githubStore.link(teamId, memberId) != null }

    private val conversationStore = SqlCloudConversationStore(database)
    // Groups do not exist in TeamCode yet; a group directory plugs in here when they land.
    private val access = CloudAccessService(conversationStore, store, CloudGroupDirectory.NONE)
    // A linked owner's agent holds their GitHub token: only the owner instructs it unless they share the session (audit M2).
    private val conversationService = CloudConversationService(conversationStore, store, access,
        githubLinked = githubLinked)
    private val daemonStore = SqlDeviceDaemonStore(database, cipher)
    val sessions = CloudSessionService(store, access = access, initialMessages = conversationService, daemons = daemonStore,
        modelPolicies = SqlModelPolicyStore(database), modelChanges = conversationService, effortChanges = conversationService)
    /** Members' device daemons: presence, published folders and the queue of sessions to host. */
    val daemons = DeviceDaemonChannel(DeviceDaemonUseCase(daemonStore), sessions)

    // Transfers recheck the recipient with the same rules as creation, plus model policy and quota. Environment
    // variables, MCP servers and skills reach cloud sessions in other branches; their assignment checks join this list.
    private val transferStore = SqlCloudTransferStore(database)
    private val recipients = CloudRecipientPolicy(store, access, listOf(ModelPolicyRecipientCheck(SqlModelPolicyStore(database)), QuotaRecipientCheck(SqlMemberAllowance(database))))
    val transfers = CloudTransferService(store, transferStore, sessions, recipients)

    // Automations start sessions as their owner through the same service, so every creation rule applies to them.
    private val automationStore = SqlAutomationStore(database)
    private val workflowStore = SqlWorkflowStore(database)
    private val workflowRunStore = SqlWorkflowRunStore(database)
    private val automationDirectory = AutomationDirectory.Cloud(store, workflowStore)
    val automations = AutomationService(automationStore, automationDirectory, CipherSecretSealer(cipher))
    /** An answer to a wait is queued on its session as a message, which wakes it (docs/waits.md). */
    private val waitStore = SqlWaitStore(database, cipher)
    /** A session's todo; dropping an item asks its owner through an ordinary wait (docs/todos.md). */
    private val todoStore = me.nathanfallet.teamcode.infrastructure.database.SqlTodoStore(database)
    /** The answers of a wait reach the Stop hook of a local `teamcode run` through its session's queue (docs/waits.md, "A local run"). */
    val todos = me.nathanfallet.teamcode.domain.todos.TodoService(todoStore, me.nathanfallet.teamcode.domain.todos.WaitBackedDropWaits(waitStore),
        wake = me.nathanfallet.teamcode.domain.cloud.LocalWakeService(store, conversationStore, hasOpenWait = { teamId, sessionId -> todoStore.hasOpenWait(teamId, sessionId) }))
    /** The memory with its proposal waits: an agent's team entry asks the session's owner (docs/memory.md). */
    val memory = me.nathanfallet.teamcode.domain.memory.MemoryService(me.nathanfallet.teamcode.infrastructure.database.SqlMemoryStore(database), me.nathanfallet.teamcode.domain.memory.WaitBackedMemoryProposals(waitStore))
    /** The memory's curation (docs/memory.md): off per team until an administrator turns it on, never calls a model. */
    val memoryCuration = me.nathanfallet.teamcode.domain.memory.MemoryCurationService(me.nathanfallet.teamcode.infrastructure.database.SqlMemoryCurationStore(database))
    /** A session starting another for its owner: asked through a wait, created by the sessions' own path (docs/cloud-sessions.md, "Sessions started by a session"). */
    val sessionStarts = me.nathanfallet.teamcode.domain.cloud.SessionStarts(store, sessions, waitStore)
    val waits = WaitService(waitStore, object : WaitSessions {
        override suspend fun authorize(actor: Principal, sessionId: String) = conversationService.authorizeWaitAnswer(actor, sessionId)
        override suspend fun deliver(actor: Principal, sessionId: String, text: String, clientKey: String) = conversationService.queueWaitAnswer(actor, sessionId, text, clientKey)
    }, context = me.nathanfallet.teamcode.domain.waits.WaitWakeContext { teamId, sessionId -> todos.wakeBlock(teamId, sessionId) }, reaction = sessionStarts)
    /** Messages between sessions of the team, delivered like the answer to a wait (docs/cloud-sessions.md, "Messages between sessions"). */
    val agentMessages = me.nathanfallet.teamcode.domain.waits.AgentMessageService(waitStore, object : WaitSessions {
        override suspend fun authorize(actor: Principal, sessionId: String) = Unit
        override suspend fun deliver(actor: Principal, sessionId: String, text: String, clientKey: String) = conversationService.queueWaitAnswer(actor, sessionId, text, clientKey)
    }, waits)
    /** Saved workflow definitions; runs are a later piece of work (docs/workflows.md). */
    val workflows = WorkflowService(workflowStore)
    /** Starting, reading, cancelling and delivering into workflow runs; the engine below moves them on (docs/workflows.md). */
    val workflowRuns = WorkflowRunService(workflowRunStore, me.nathanfallet.teamcode.domain.workflows.WorkflowTodoGate { teamId, sessionId ->
        todos.openItems(teamId, sessionId)?.takeIf { it.isNotEmpty() }?.let { open ->
            "This step's todo still has ${open.size} open item${if (open.size == 1) "" else "s"} (${open.take(5).joinToString { it.id }}${if (open.size > 5) ", …" else ""}). Finish them, or drop what no longer makes sense with todo_drop, then deliver."
        }
    })
    private val workflowProgress = SqlWorkflowProgress(database)
    private val waitReads = waitStore
    private val workflowEngine = WorkflowEngine(workflowRunStore, object : WorkflowSessions {
        override suspend fun create(starter: Principal, name: String, profileId: String, model: String?, prompt: String, key: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray()).joinToString("") { "%02x".format(it) }
            val draft = CloudSessionDraft(name, profileId, null, model, null, emptyMap(), null, null, prompt)
            return when (val outcome = sessions.create(starter, null, draft, IdempotencyRequest("workflow-run", key, digest))) {
                is CloudCreateOutcome.Created -> outcome.session.id
                is CloudCreateOutcome.Replayed -> outcome.session.id
            }
        }
        override suspend fun message(starter: Principal, sessionId: String, text: String, key: String) = conversationService.queueWaitAnswer(starter, sessionId, text, key)
        override suspend fun progress(sessionIds: Set<String>) = workflowProgress.progress(sessionIds)
    }, object : WorkflowWaits {
        override suspend fun ask(starter: Principal, sessionId: String, assigneeId: String?, title: String, body: String?, fields: List<WaitField>, actions: List<WaitAction>, key: String): String =
            waits.create(starter, WaitDefinition(sessionId, title, body, assigneeId, emptyList(), fields, actions, kind = WaitKind.WORKFLOW), key).wait.id
        override suspend fun states(ids: Set<String>) = waitReads.findMany(ids).associate { it.id to WaitState(it.status, it.answer?.action, WaitMessages.answerLines(it)) }
        override suspend fun cancel(starter: Principal, id: String) { waits.cancel(starter, id) }
    })
    /**
     * The server-side reminder of a session's todo (docs/todos.md): always on, like the Stop hook.
     */
    private val todoReminder = me.nathanfallet.teamcode.domain.todos.TodoReminderEngine(todoStore, todos, object : WaitSessions {
        override suspend fun authorize(actor: Principal, sessionId: String) = conversationService.authorizeWaitAnswer(actor, sessionId)
        override suspend fun deliver(actor: Principal, sessionId: String, text: String, clientKey: String) = conversationService.queueWaitAnswer(actor, sessionId, text, clientKey)
    })
    private val scheduleAutomations = ScheduleAutomationsUseCase(automationStore)
    private val dispatchAutomations = DispatchAutomationRunsUseCase(automationStore, CloudAutomationSessions(sessions), automationDirectory, WorkflowRunAutomations(workflowRuns, workflowRunStore))

    private val reconciler = ReconcileCloudSessionsUseCase(store, cluster, startAllowed = { runtime.enabled }, onError = { session, error ->
        // Class and HTTP status only: messages from the cluster or the driver may echo request content.
        System.err.println("TeamCode cloud reconciliation failed for session $session (${describe(error)}); retrying.")
    }, transfers = CompleteCloudTransferUseCase(store, transferStore, cluster, recipients), activity = conversationStore)
    private val garbage = CollectCloudGarbageUseCase(store, cluster)
    val admin = CloudAdministrationService(adminStore, cluster, KubeconfigImportService(CipherSecretSealer(cipher)))
    private val inferenceCredentials = SqlCloudInferenceCredentialStore(database)
    /** Members' GitHub App links; their tokens are used only by the members' own cloud sessions. */
    val github = GitHubLinkService(githubStore, githubStore, githubClient)
    /** The owner's environment variables come from the variants, resolved at every preparation. */
    private val variables = ResolveCloudVariablesUseCase(ResolveEffectiveVariantsUseCase(SqlVariantService(database, cipher)))
    private val githubAccess = ResolveGitHubAccessUseCase(githubStore, githubStore, githubClient, log = { System.out.println(it) })
    /** A remote session's host presents its owner's login; it is resolved like any API call's. */
    private val logins = me.nathanfallet.teamcode.infrastructure.database.SqlTeamService(database)
    val runner = CloudRunnerChannel(RunnerChannelUseCase(store, variables = variables, github = githubAccess),
        AuthenticateRunnerUseCase(store, cluster, logins = { token -> logins.authenticate(token) }), RunnerInferenceUseCase(store, inferenceCredentials), RunnerGitHubUseCase(store, githubAccess),
        RunnerVariablesUseCase(store, variables, WaitSecretSource { team, session, owner -> waitStore.serveSecrets(team, session, owner) }), remoteHosts = true)

    /**
     * Files sent to sessions (`cloud.files.v1`), kept in the team's artifact bucket: without an object store the server
     * serves no file route. A team without a tested bucket is refused `file_storage_not_configured`.
     */
    private val files = objects?.let { bucket ->
        val artifactAdmin = SqlArtifactAdminStore(database, cipher)
        CloudFileService(SqlCloudFileStore(database), store, conversationService, object : CloudFileStorage {
            override suspend fun active(teamId: String) = artifactAdmin.testedConnection(teamId)
            override suspend fun any(teamId: String) = artifactAdmin.connection(teamId)
        }, bucket)
    }

    val conversation = CloudConversation(conversationService, access, RunnerConversationUseCase(store, conversationStore, githubLinked,
        githubLogin = { teamId, memberId -> githubStore.link(teamId, memberId)?.identity?.login }),
        me.nathanfallet.teamcode.domain.team.TeamEventService(me.nathanfallet.teamcode.infrastructure.database.SqlTeamEventStore(database)), files = files)

    /**
     * Seeds the runtime from the former deployment variables, only if nothing is stored yet; the database stays the
     * source of truth afterwards.
     */
    /** The former variables, kept until a runtime is stored so a seed that failed at startup is retried. */
    @Volatile private var seedCandidate: CloudRuntime? = null

    suspend fun start(initial: CloudRuntime?): CloudRuntime { seedCandidate = initial; return seed() }

    private suspend fun seed() = runtime.seed(seedCandidate) { reason -> System.err.println("TeamCode cloud runtime from the environment was stored disabled: $reason") }

    /** Workers run once a runtime is stored, on or off: sessions created while it was on keep being reconciled. */
    private fun managing() = runtime.current.updatedAt != null

    fun launch(scope: CoroutineScope) {
        scope.launch {
            // Another replica's dashboard save reaches this one within one interval.
            while (isActive) {
                delay(RUNTIME_REFRESH_MILLIS)
                try { if (runtime.current.updatedAt == null && seedCandidate != null) seed() else runtime.refresh() }
                catch (error: CancellationException) { throw error }
                catch (error: Exception) { System.err.println("TeamCode cloud runtime could not be reread (${describe(error)}); keeping the last one.") }
            }
        }
        scope.launch {
            // Messages sent while a session was pausing wake it once paused; inputs of ended sessions are cancelled.
            while (isActive) {
                if (!managing()) { delay(RUNTIME_REFRESH_MILLIS); continue }
                // Waking a paused session for a queued message is a resume: not while cloud sessions are off.
                try { if (runtime.enabled) conversationService.wakePending(); conversationStore.cancelEnded(50) }
                catch (error: CancellationException) { throw error }
                catch (error: Exception) { System.err.println("TeamCode cloud message delivery is temporarily unavailable (${describe(error)}).") }
                delay(5_000)
            }
        }
        scope.launch {
            while (isActive) {
                if (!managing()) { delay(RUNTIME_REFRESH_MILLIS); continue }
                try { work.runDue("cloud-transcript-retention", intervalMillis = 10 * 60_000, timeoutMillis = 120_000) { conversationStore.purgeTranscripts(1_000) } }
                catch (_: TimeoutCancellationException) { System.err.println("TeamCode cloud transcript retention deadline exceeded.") }
                catch (error: CancellationException) { throw error }
                catch (error: Exception) { System.err.println("TeamCode cloud transcript retention is temporarily unavailable (${describe(error)}).") }
                delay(60_000)
            }
        }
        scope.launch {
            while (isActive) {
                if (!managing()) { delay(RUNTIME_REFRESH_MILLIS); continue }
                val claimed = try { reconciler(replica) }
                    catch (error: TimeoutCancellationException) { System.err.println("TeamCode cloud reconciler pass timed out."); 0 }
                    catch (error: CancellationException) { throw error }
                    catch (error: Exception) { System.err.println("TeamCode cloud reconciler is temporarily unavailable (${describe(error)})."); 0 }
                if (claimed == 0) delay(1_000)
            }
        }
        scope.launch {
            // One replica at a time per step (runDue, which also leases each step past its deadline), and each step in its
            // own try: a step that keeps failing never starves the others.
            suspend fun step(name: String, block: suspend () -> Unit) {
                try { block() }
                catch (_: TimeoutCancellationException) { System.err.println("TeamCode automation step $name exceeded its deadline.") }
                catch (error: CancellationException) { throw error }
                catch (error: Exception) { System.err.println("TeamCode automation step $name is temporarily unavailable (${describe(error)}).") }
            }
            while (isActive) {
                if (!managing()) { delay(RUNTIME_REFRESH_MILLIS); continue }
                step("schedule") { work.runDue("automations/schedule", intervalMillis = 15_000) { scheduleAutomations.run() } }
                // While cloud sessions are off, runs wait (and expire after 30 minutes) instead of creating sessions that cannot start.
                if (runtime.enabled) step("dispatch") { work.runDue("automations/dispatch", intervalMillis = 2_000, timeoutMillis = 60_000) { dispatchAutomations.run() } }
                // Like automations: while cloud sessions are off, a run waits instead of creating sessions that cannot start.
                if (runtime.enabled) step("workflows") { work.runDue("workflows/run", intervalMillis = 2_000, timeoutMillis = 60_000) { workflowEngine.run() } }
                // A turn that ended with open todo items, no wait and no Stop hook having judged it: the same message and counter as the hook.
                if (runtime.enabled) step("todo-reminder") { work.runDue("todos/remind", intervalMillis = 5_000, timeoutMillis = 60_000) { todoReminder.run() } }
                step("maintain") { work.runDue("automations/maintain", intervalMillis = 60_000) { automationStore.purge(1_000) } }
                // Waits that resolve by themselves (a time, an event that timed out) wake their sessions; a message to a paused session resumes it.
                // Teams that turned the curation on: changed scopes are tidied, doubtful pairs queued; retention applies to all.
                step("memory-curation") { work.runDue("memory/curate", intervalMillis = 60 * 60_000, timeoutMillis = 240_000) { memoryCuration.run(java.util.UUID.randomUUID().toString()) } }
                // An answered or expired proposal of an agent's team entry is accepted or rejected; one replica at a time.
                step("memory") { work.runDue("memory/settle", intervalMillis = 10_000, timeoutMillis = 60_000) { memory.settle() } }
                if (runtime.enabled) step("waits") { work.runDue("waits/due", intervalMillis = 5_000, timeoutMillis = 60_000) { waits.resolveDue() } }
                delay(2_000)
            }
        }
        scope.launch {
            while (isActive) {
                if (!managing()) { delay(RUNTIME_REFRESH_MILLIS); continue }
                try {
                    work.runDue("cloud-maintenance", intervalMillis = 60_000) { store.maintain(); transferStore.maintain(); transfers.expireOffers(); inferenceCredentials.purge(500) }
                    work.runDue("cloud-gc", intervalMillis = 10 * 60_000, timeoutMillis = 240_000) { collectGarbage() }
                    // Bytes of files their host received, that expired or whose upload failed, then their rows.
                    files?.let { work.runDue("cloud-files-sweep", intervalMillis = 60_000, timeoutMillis = 120_000) { it.sweep() } }
                }
                // runDue's deadline is a cancellation of the block only; the loop must survive it.
                catch (_: TimeoutCancellationException) { System.err.println("TeamCode cloud maintenance deadline exceeded.") }
                catch (error: CancellationException) { throw error }
                catch (error: Exception) { System.err.println("TeamCode cloud maintenance is temporarily unavailable (${describe(error)}).") }
                delay(15_000)
            }
        }
    }

    private suspend fun collectGarbage() {
        var after: String? = null
        while (true) {
            val page = store.clusters(after)
            for (target in page) {
                try { garbage(target) }
                catch (error: CancellationException) { throw error }
                catch (error: Exception) { System.err.println("TeamCode cloud garbage collection failed for cluster ${target.id} (${describe(error)}).") }
            }
            after = page.lastOrNull()?.id ?: return
        }
    }

    override fun close() { cluster.close(); githubClient.close() }

    private companion object {
        const val RUNTIME_REFRESH_MILLIS = 5_000L
        /** Our own configuration refusals (missing runner image, unusable origin) carry their fix; other messages are never logged. */
        fun describe(error: Exception) = when (error) {
            is ClusterApiException -> "Kubernetes HTTP ${error.status}"
            is CloudConfigurationException -> error.message ?: "cloud runtime incomplete"
            else -> error::class.simpleName ?: "error"
        }
    }
}

/** The stored runtime cannot build a pod yet; the message says what an administrator must set. */
private class CloudConfigurationException(message: String) : Exception(message)
