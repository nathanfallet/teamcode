package me.nathanfallet.teamcode.domain.cloud

import me.nathanfallet.teamcode.domain.team.Principal

/** Closed, stable lifecycle state. The informational `phase` string is open and may gain values. */
enum class CloudSessionState(val wire: String) {
    CREATING("creating"), PREPARING("preparing"), READY("ready"), ACTIVE("active"), PAUSING("pausing"), PAUSED("paused"),
    RESUMING("resuming"), TRANSFERRING("transferring"), TERMINATED("terminated"), FAILED("failed");

    val terminal get() = this == TERMINATED || this == FAILED
    companion object { fun parse(value: String) = entries.single { it.wire == value } }
}
/**
 * Where a session's agent runs: `cloud` in a pod the server starts, `remote` on a member's own device (started by the
 * desktop app or the CLI), `local` in the terminal of a member's `teamcode run`: attached to that launch, it lives as long as
 * the launch does and takes no message (docs/cloud-sessions.md, "Local sessions"). Fixed at creation.
 */
enum class CloudSessionKind(val wire: String) {
    CLOUD("cloud"), REMOTE("remote"), LOCAL("local");
    companion object { fun parse(value: String) = entries.single { it.wire == value } }
}
/**
 * Who may instruct an agent that holds the owner's GitHub token (audit M2). The runner serves the token of the member
 * the execution runs for, so anyone who can send that agent a message can make it use, or print, the token.
 */
enum class CloudGitHubAccess(val wire: String) {
    /** The owner's token; only the owner sends messages and answers permission requests while the owner has a GitHub link. */
    OWNER("owner"),
    /** The owner's token; everyone the access policy lets message the session may instruct the agent. Chosen by the owner. */
    SHARED("shared"),
    /** No GitHub token. A session created on someone's behalf starts here until its owner turns access on. */
    NONE("none");
    companion object { fun parse(value: String) = entries.singleOrNull { it.wire == value } }
}
/**
 * The device a remote session runs on; [device] is null once the device was removed or when it was not read with the
 * session. [online]: the current execution is registered and not ended (the reconciler ends it 90 s after the host's
 * last heartbeat), with [lastHeartbeatAt] from that execution; both are only read with the session.
 */
data class CloudSessionHost(
    val deviceId: String?,
    val directoryName: String?,
    val device: HostDevice? = null,
    val permissionMode: RemotePermissionMode = RemotePermissionMode.ASK,
    val online: Boolean = false,
    val lastHeartbeatAt: Long? = null,
    /**
     * The folder the device's daemon published and the session was started in (`cloud.sessions.remote.daemon.v1`): the
     * daemon's own key, never a path. Null for a session started on the device itself (`teamcode remote start`).
     */
    val folderId: String? = null,
    /**
     * The conversation of the folder that the session continues (`cloud.sessions.remote.resume.v1`): a Claude Code
     * session id the device's daemon listed, which it checks again and forks at the first start. Null otherwise.
     */
    val resumeSessionId: String? = null,
)
/**
 * How a remote session's agent asks for permission on the member's own files, fixed at creation: [ASK] relays Claude
 * Code's permission requests to the team's clients and keeps Codex in its `workspace-write` sandbox limited to the
 * directory; [BYPASS] skips both, as in a cloud pod.
 */
enum class RemotePermissionMode(val wire: String) {
    ASK("ask"), BYPASS("bypass");
    companion object { fun parse(value: String?) = entries.singleOrNull { it.wire == value } }
}
/** What a client shows about a host device: its name and, once reported, its operating system. */
data class HostDevice(val name: String, val platform: String?, val osVersion: String?)
enum class DesiredState(val wire: String) {
    RUNNING("running"), PAUSED("paused"), TERMINATED("terminated");
    companion object { fun parse(value: String) = entries.single { it.wire == value } }
}
enum class WorkspaceResume(val wire: String) {
    CONSISTENT("consistent"), CRASH_CONSISTENT("crash_consistent"), LOST("lost");
    companion object { fun parse(value: String) = entries.single { it.wire == value } }
}
enum class ConversationResume(val wire: String) {
    RESUMABLE("resumable"), TRANSCRIPT_ONLY("transcript_only"), NONE("none");
    companion object { fun parse(value: String) = entries.single { it.wire == value } }
}
enum class ExecutionState(val wire: String) {
    /** Row committed and epoch advanced; the pod may not exist yet. */
    PENDING("pending"),
    /** The runner registered for this epoch. */
    RUNNING("running"),
    ENDED("ended");
    companion object { fun parse(value: String) = entries.single { it.wire == value } }
}
/** Proof that the workspace claim and the provider volume behind it no longer exist. */
enum class DeletionState(val wire: String) {
    NONE("none"), PENDING("pending"), PROVEN("proven"),
    /** The volume cannot be proven deleted (for example a `Retain` reclaim policy); an administrator must act. */
    BLOCKED("blocked");
    companion object { fun parse(value: String) = entries.single { it.wire == value } }
}

data class CloudProblem(val code: String, val message: String, val retryable: Boolean = false)
data class Attribution(val initiatorId: String, val credentialId: String, val effectiveMemberId: String)

/**
 * The caller of a cloud operation. `effectiveMemberId` differs from the principal only when an
 * interactive administrator acts on behalf of another member (`TeamCode-On-Behalf-Of`).
 */
data class CloudActor(val principal: Principal, val effectiveMemberId: String) {
    val attribution get() = Attribution(principal.member.id, principal.tokenId, effectiveMemberId)
}

data class CloudWorkspace(
    val claimName: String,
    val storageClass: String?,
    val sizeGibibytes: Int,
    /** Bound PersistentVolume name, once observed. */
    val volumeName: String? = null,
    /** Provider volume identifier (for example a CSI volume handle), once observed. Never a credential. */
    val volumeHandle: String? = null,
    val deletion: DeletionState = DeletionState.NONE,
    val claimDeletedAt: Long? = null,
    val volumeDeletedAt: Long? = null,
    val deletionProblem: CloudProblem? = null,
)

/**
 * A session. A remote session has no profile, cluster, namespace, image or workspace claim: those fields are empty
 * strings (`0` for [profileVersion] and the workspace size), stored as NULL, and no code path that reaches a cluster
 * is taken for it ([kind]).
 */
data class CloudSession(
    val id: String,
    val teamId: String,
    val ownerId: String,
    val name: String,
    val createdBy: Attribution,
    val profileId: String,
    val profileVersion: Int,
    val clusterId: String,
    val namespace: String,
    val imageReference: String,
    val imageDigest: String?,
    val agentKind: String,
    val agentVersion: String?,
    val agentModel: String?,
    val agentEffort: String?,
    val labels: Map<String, String>,
    val state: CloudSessionState,
    val phase: String?,
    val desiredState: DesiredState,
    val generation: Long,
    val currentEpoch: Int,
    val idleTimeoutMinutes: Int,
    val lastActivityAt: Long,
    val resumeWorkspace: WorkspaceResume,
    val resumeConversation: ConversationResume,
    val failure: CloudProblem?,
    val resumeBlocked: CloudProblem?,
    val pauseRequestedAt: Long?,
    val pauseForce: Boolean,
    val pausedAt: Long?,
    val expiresAt: Long?,
    val terminatedReason: String?,
    /** Execution start blocked by capacity since this database time; FIFO order within the cluster. */
    val waitingSince: Long?,
    val workspace: CloudWorkspace,
    val createdAt: Long,
    val updatedAt: Long,
    /** The accepted transfer this session is moving toward; set from acceptance until the owner changed or the transfer ended. */
    val transferId: String? = null,
    /** The resolved preparation recipe, fixed at creation (profile version merged with the request). */
    val environment: CloudEnvironmentSpec = CloudEnvironmentSpec(),
    /**
     * The newest open permission request, as the transcript writes left it (see [CloudHumanWait]); read-only here: only
     * the conversation store writes it. [waitingForHuman] tells whether it still holds.
     */
    val humanWait: CloudHumanWait? = null,
    val kind: CloudSessionKind = CloudSessionKind.CLOUD,
    /** Set for remote sessions only. */
    val host: CloudSessionHost? = null,
    /** Whose instructions an agent holding the owner's GitHub token follows ([CloudGitHubAccess]); not used by remote sessions. */
    val githubAccess: CloudGitHubAccess = CloudGitHubAccess.OWNER,
    /**
     * The automation that created the session: it counts toward the owner's automation cap instead of their running and
     * retained session caps (docs/automations.md).
     */
    val automationId: String? = null,
    /** The `teamcode run` launch a local session is attached to ([CloudSessionKind.LOCAL]); null for every other kind. */
    val runId: String? = null,
    /** Set when the owner chose to approve every later tool use of this session without asking; see [PermissionBypass]. */
    val permissionBypass: PermissionBypass? = null,
    /** The owner's username, set when the session is read through the store's joined reads or just created; null otherwise. */
    val ownerUsername: String? = null,
) {
    /** Whether a permission answer can reach the agent now: `ready` or `active`, desired running. */
    val takesAnswers: Boolean get() = desiredState == DesiredState.RUNNING && (state == CloudSessionState.READY || state == CloudSessionState.ACTIVE)
    /**
     * The wait, while its execution still runs and can take an answer ([takesAnswers], same epoch). The store also
     * clears it when the session stops taking answers; this check covers a read between the two.
     */
    val waitingForHuman: CloudHumanWait? get() = humanWait?.takeIf { it.epoch == currentEpoch && takesAnswers }
    /** The runner reported a failed preparation; the reconciler fails the session or blocks the resume. */
    val preparationFailed get() = failure?.code == CloudEnvironmentRules.PREPARATION_FAILED && (state == CloudSessionState.PREPARING || state == CloudSessionState.RESUMING)
}

/**
 * The owner's standing approval of every tool use of one session (`cloud.permissions.bypass.v1`): [memberId] (the owner
 * who chose it, with [credentialId] of the request) at [at]. The server answers each later `permission.request` of the
 * session with an allow written by that member, without it reaching any client. Questions to the user are never answered.
 * It ends when the owner revokes it or when the session changes owner.
 */
data class PermissionBypass(val memberId: String, val credentialId: String, val at: Long)

data class CloudExecution(
    val sessionId: String,
    val epoch: Int,
    val podName: String,
    val state: ExecutionState,
    val createdAt: Long,
    val registeredAt: Long? = null,
    val lastHeartbeatAt: Long? = null,
    val runnerReady: Boolean = false,
    val nodeName: String? = null,
    val imageDigest: String? = null,
    val endedAt: Long? = null,
    val exitReason: String? = null,
    /** `completed` or `failed`, reported by the runner's checkpoint call. */
    val checkpoint: String? = null,
    /**
     * The session owner this execution ran for, fixed when it started. Work of the execution (inference, pod time)
     * is attributed to this member, so history stays with the former owner after a transfer. Null for executions
     * recorded before transfers existed: they predate any change of owner.
     */
    val ownerId: String? = null,
    /**
     * Background work of the agent reported by the runner's heartbeats (subagents, background commands, monitors and
     * scheduled wake-ups): when the current, or last, unbroken stretch of heartbeats reporting it began, and the last
     * heartbeat that reported it. Null until a heartbeat reports background work. See [CloudIdleRules.backgroundActivity].
     */
    val backgroundSince: Long? = null,
    val backgroundSeenAt: Long? = null,
)

data class CloudResources(val cpuMillis: Int, val memoryMebibytes: Int)

/** An immutable published profile version. Only fields used by the lifecycle are modeled in this release. */
data class CloudProfileSpec(
    val clusterId: String,
    val namespace: String,
    val image: String,
    val allowedImageOverrides: List<String> = emptyList(),
    val imagePullSecrets: List<String> = emptyList(),
    val resources: CloudResources = CloudResources(1000, 2048),
    val workspaceSizeGibibytes: Int = 10,
    val storageClass: String? = null,
    val agentKind: String = "claude",
    val agentVersion: String? = null,
    val idleTimeoutMinutes: Int = 30,
    val minIdleTimeoutMinutes: Int = 5,
    val maxIdleTimeoutMinutes: Int = 1440,
    val environment: CloudEnvironmentSpec = CloudEnvironmentSpec(),
)
data class CloudProfile(
    val id: String,
    val teamId: String,
    val name: String,
    val version: Int,
    val spec: CloudProfileSpec,
    /** Members allowed to use this profile. Administrators may always use any profile. */
    val assignedMemberIds: Set<String>,
    val createdAt: Long,
    val updatedAt: Long,
)

/** A connected cluster. Its service-account credential stays encrypted in persistence and never reaches the domain. */
data class CloudCluster(
    val id: String,
    val teamId: String,
    val name: String,
    val apiUrl: String,
    val allowedNamespaces: List<String>,
    val maxRunningPods: Int,
    val defaultStorageClass: String?,
    val version: Int,
    val orphanedVolumes: Int,
    val lastGarbageCollectionAt: Long?,
    val createdAt: Long,
    val updatedAt: Long,
)
data class CloudClusterInput(
    val name: String,
    val apiUrl: String,
    /** PEM bundle; null keeps the stored CA on update. */
    val caCertificate: String?,
    /** Service-account bearer token; null keeps the stored credential on update. */
    val serviceAccountToken: String?,
    val allowedNamespaces: List<String>,
    val maxRunningPods: Int,
    val defaultStorageClass: String?,
) {
    override fun toString() = "CloudClusterInput(name=$name, apiUrl=$apiUrl, serviceAccountToken=[REDACTED])"
}

/** Persistent administrator settings for cloud sessions, edited like the model-policy experiment flag. */
data class CloudSettings(
    /** Days a paused session keeps its workspace before deletion; null keeps it indefinitely. */
    val pausedRetentionDays: Int? = 30,
    /** Days a failed session keeps its workspace before deletion. */
    val failedWorkspaceRetentionDays: Int = 7,
    /** Sessions of one member running at once; 0 means no limit (the cluster's `maxRunningPods` still applies). */
    val maxRunningSessionsPerMember: Int = 2,
    /** Sessions of one member that are neither terminated nor failed, paused ones included; 0 means no limit. */
    val maxRetainedSessionsPerMember: Int = 20,
    /** Days transcript events and finished messages are kept, counted from each event; null keeps them indefinitely. Independent of pods and workspaces. */
    val transcriptRetentionDays: Int? = 30,
    /** Whether an owner who is not an administrator may offer a session to another member. Administrators always transfer directly. */
    val memberTransfers: MemberTransfers = MemberTransfers.OFFER,
    /** Days a recipient has to accept an offer. */
    val transferOfferDays: Int = 7,
    /** What happens to messages still queued or delivered but unconsumed when the owner changes. */
    val transferPendingInputs: TransferPendingInputs = TransferPendingInputs.CANCEL,
    /**
     * Minutes a cloud agent's permission request waits for an answer before the runner denies it; 0 (the default)
     * waits without a deadline. Read by the runner once per execution.
     */
    val permissionDeadlineMinutes: Int = 0,
    /** Minutes without activity before a remote session pauses (its host drains, checkpoints and exits); 0 never pauses. */
    val remoteIdleTimeoutMinutes: Int = 60,
    /** Largest file a member may send to a session, in MiB (1 to [CloudFileRules.MAX_MEBIBYTES]). */
    val fileMaxMebibytes: Int = CloudFileRules.DEFAULT_FILE_MEBIBYTES,
    /** Largest total of the files of one message, in MiB (1 to [CloudFileRules.MAX_MEBIBYTES]). */
    val messageFileMebibytes: Int = CloudFileRules.DEFAULT_MESSAGE_MEBIBYTES,
    /**
     * Minutes an unbroken stretch of background work (subagents, background commands, monitors, scheduled wake-ups) keeps
     * an otherwise idle session from pausing, counted from its start; the idle timeout then runs as usual. 0: background
     * work never keeps a session running. See [CloudIdleRules.backgroundActivity].
     */
    val backgroundWorkMaxMinutes: Int = CloudIdleRules.DEFAULT_BACKGROUND_WORK_MINUTES,
    /** Automations a member may own (0 to 200); 0 turns automations off for the team's members. */
    val maxAutomationsPerMember: Int = 20,
    /** One member's automation runs that may be starting or working at once (1 to 100), apart from [maxRunningSessionsPerMember]. */
    val maxRunningAutomationsPerMember: Int = 2,
) {
    /** The running cap as a number to compare with: [Int.MAX_VALUE] when it is 0 (no limit). */
    val runningLimit: Int get() = if (maxRunningSessionsPerMember == 0) Int.MAX_VALUE else maxRunningSessionsPerMember
    /** The retained cap as a number to compare with: [Int.MAX_VALUE] when it is 0 (no limit). */
    val retainedLimit: Int get() = if (maxRetainedSessionsPerMember == 0) Int.MAX_VALUE else maxRetainedSessionsPerMember
}
enum class MemberTransfers(val wire: String) {
    DISABLED("disabled"), OFFER("offer");
    companion object { fun parse(value: String) = entries.singleOrNull { it.wire == value } }
}
enum class TransferPendingInputs(val wire: String) {
    /** Cancelled with reason `transferred`: the former owner's instructions never run under the new owner. */
    CANCEL("cancel"),
    /** Kept queued and delivered to the next execution, under the new owner. */
    KEEP("keep");
    companion object { fun parse(value: String) = entries.singleOrNull { it.wire == value } }
}

/**
 * The agent waits for a person: the `permission.request` at [eventSeq], stored at [since] by the execution [epoch].
 * Set when such a request is stored; moved to the next request still open when it is answered or expires; cleared when
 * its turn ends. [requestId] is null when the runner sent one a member could not answer with.
 */
data class CloudHumanWait(val reason: Reason, val requestId: String?, val since: Long, val eventSeq: Long, val epoch: Int) {
    enum class Reason(val wire: String) {
        PERMISSION("permission"), QUESTION("question");
        companion object { fun parse(value: String?) = entries.singleOrNull { it.wire == value } }
    }
}

data class CloudSessionQuery(
    /** null: the caller's own sessions; "*": every team session (workers and stores only: the service refuses it, whatever the role); otherwise a member id. */
    val owner: String? = null,
    val states: Set<CloudSessionState> = emptySet(),
    val labels: Map<String, String> = emptyMap(),
    val beforeId: String? = null,
    val limit: Int = 50,
    /** Empty: every kind. */
    val kinds: Set<CloudSessionKind> = emptySet(),
)
data class CloudSessionPage(val sessions: List<CloudSession>, val nextBeforeId: String?)

/**
 * A page of the team directory (docs/cloud-sessions.md, "Team directory"): the sessions of every member that still run or are
 * paused, [owner] naming one member (an id) or null for all, newest first, keyset paged by [beforeId].
 */
data class CloudDirectoryQuery(val owner: String? = null, val beforeId: String? = null, val limit: Int = 50)

/** What the directory shows of a session, and nothing more: no state, device, folder, transcript or todo. */
data class CloudDirectoryEntry(val id: String, val name: String, val ownerId: String, val ownerUsername: String?, val createdAt: Long)
data class CloudDirectoryPage(val sessions: List<CloudDirectoryEntry>, val nextBeforeId: String?)

/** The states the directory lists: a session that runs, will run or is paused. Not ended, failed or changing owner. */
val DIRECTORY_STATES: Set<CloudSessionState> = setOf(CloudSessionState.CREATING, CloudSessionState.PREPARING, CloudSessionState.READY,
    CloudSessionState.ACTIVE, CloudSessionState.PAUSING, CloudSessionState.PAUSED, CloudSessionState.RESUMING)

data class CloudSessionDraft(
    val name: String,
    val profileId: String,
    val image: String?,
    val agentModel: String?,
    val agentEffort: String?,
    val labels: Map<String, String>,
    val idleTimeoutMinutes: Int?,
    val environment: CloudEnvironmentOverride? = null,
    /** The first message for the agent, queued with the session and delivered once it is ready. */
    val initialMessage: String? = null,
    /** The automation that creates the session (docs/automations.md); set by the server only, never from a request. */
    val automationId: String? = null,
)

/** The local session of a `teamcode run` launch ([CloudSessionKind.LOCAL]): the launch it is attached to, its agent and its name. */
data class LocalSessionDraft(val runId: String, val name: String, val agentKind: String, val labels: Map<String, String> = emptyMap())

/** A session on the caller's own device: no profile, the agent and the directory's name come from the request. */
data class RemoteSessionDraft(
    val name: String,
    val agentKind: String,
    val agentModel: String?,
    val agentEffort: String?,
    val labels: Map<String, String>,
    /**
     * The last segment of the directory the agent works in, never its path (which holds the member's user name). With
     * [deviceId], it is the published folder's name: null, or equal to it.
     */
    val directoryName: String?,
    val permissionMode: RemotePermissionMode,
    val initialMessage: String? = null,
    /** Another device of the caller (or this one), whose daemon starts the session; null: the caller's own device hosts it. */
    val deviceId: String? = null,
    /** One of the folders [deviceId]'s daemon published; required with it. */
    val folderId: String? = null,
    /** A conversation of [folderId] the daemon listed, continued by the session (Claude Code only). */
    val resumeSessionId: String? = null,
)

/** Idempotency of a mutating request: scope is team + initiator + route + key, compared on a body digest. */
data class IdempotencyRequest(val route: String, val key: String, val requestDigest: String)
