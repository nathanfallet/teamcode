package me.nathanfallet.teamcode.client

import kotlinx.coroutines.*
import kotlin.coroutines.ContinuationInterceptor
import kotlin.uuid.Uuid
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.resources.Resources
import io.ktor.client.plugins.resources.get
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import me.nathanfallet.teamcode.api.Serialization
import me.nathanfallet.teamcode.api.models.*
import me.nathanfallet.teamcode.api.resources.*

/** The factory must create independently owned HTTP clients; this SDK owns their lifetime. */
class TeamCodeClient(
    serverUrl: String,
    private val token: suspend () -> String?,
    private val createHttpClient: (io.ktor.client.HttpClientConfig<*>.() -> Unit) -> HttpClient,
) : AutoCloseable, RunLifecycleClient {
    /** A client for the same server and HTTP configuration that authenticates with [credential] instead: a confined session credential, say. */
    fun withCredential(credential: suspend () -> String?): TeamCodeClient = TeamCodeClient(origin, credential, createHttpClient)

    private val origin = Url(serverUrl.also { require(it.isNotBlank()) { "A TeamCode server URL is required." } }).also {
        require(it.protocol == URLProtocol.HTTPS ||
            (it.protocol == URLProtocol.HTTP && it.host in setOf("localhost", "127.0.0.1", "::1"))) {
            "TeamCode requires HTTPS except on loopback."
        }
        require(it.user.isNullOrEmpty() && it.password.isNullOrEmpty() && it.encodedPath in setOf("", "/") &&
            it.parameters.isEmpty() && it.fragment.isEmpty()) { "Use a server origin without credentials, path, query or fragment." }
    }.toString().trimEnd('/')
    private val configureHttpClient: io.ktor.client.HttpClientConfig<*>.() -> Unit = {
        expectSuccess = false
        followRedirects = false // A redirect must not carry a team credential to another origin.
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 300_000
            requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        }
        install(Resources)
        install(ContentNegotiation) { json(Serialization.json) }
    }

    private val http = createHttpClient(configureHttpClient)

    private val inferenceClosed = CompletableDeferred<Unit>()

    suspend fun capabilities(): Capabilities {
        val response = http.get(CapabilitiesResource()) { url.takeFrom("$origin/api/v1/capabilities"); authenticate(); timeout { requestTimeoutMillis = 10_000 } }
        checkResponse(response)
        return response.body()
    }

    suspend fun status(): GatewayStatus {
        val response = http.get(StatusResource()) { url.takeFrom("$origin/api/v1/status"); authenticate(); timeout { requestTimeoutMillis = 10_000 } }
        checkResponse(response)
        return response.body()
    }

    /** [platform] and [osVersion] describe the installation's system on its device; an older server ignores them. */
    suspend fun login(username: String, password: String, device: String = "TeamCode CLI", installationId: String? = null,
        platform: String? = null, osVersion: String? = null): LoginResponse =
        request("/api/v1/auth/login", HttpMethod.Post, LoginRequest(username, password, device, installationId, platform, osVersion))
    suspend fun me(): MemberView = request("/api/v1/auth/me", HttpMethod.Get)
    suspend fun changePassword(current: String, replacement: String): SuccessResponse =
        request("/api/v1/auth/password", HttpMethod.Post, PasswordRequest(current, replacement))
    suspend fun logout(): SuccessResponse = request("/api/v1/auth/logout", HttpMethod.Post)
    suspend fun directive(sessionId: String? = null): DirectiveResponse = if (sessionId == null)
        request("/api/v1/directives/current", HttpMethod.Get) else request("/api/v1/directives/current", HttpMethod.Post, DirectiveScope(sessionId))
    suspend fun claimDirective(sessionId: String, stage: String): DirectiveClaimResponse = request("/api/v1/directives/claim", HttpMethod.Post, DirectiveClaimRequest(sessionId, stage))
    suspend fun acknowledgeDirective(id: String, stage: String, sessionId: String? = null, claimId: String? = null): SuccessResponse = request("/api/v1/directives/receipt", HttpMethod.Post, DirectiveReceipt(id, stage, sessionId, claimId))
    /** Request-specific evidence and reconciliation are restricted to interactive administrators. */
    suspend fun pendingUsage(memberId: String? = null, beforeId: String? = null): PendingUsagePageView =
        request(usagePage("pending", memberId, beforeId), HttpMethod.Get)
    suspend fun reconciledUsage(memberId: String? = null, beforeId: String? = null): ReconciledUsagePageView =
        request(usagePage("reconciliations", memberId, beforeId), HttpMethod.Get)
    suspend fun usageReview(id: String): UsageReviewView { identifier(id); return request("/api/v1/usage/reservations/$id", HttpMethod.Get) }
    suspend fun reconcileUsage(id: String, input: UsageReconciliationRequest): ReconciledUsageView {
        identifier(id); return request("/api/v1/usage/reservations/$id/reconcile", HttpMethod.Post, input)
    }
    private fun usagePage(resource: String, memberId: String?, beforeId: String?): String {
        memberId?.let(::identifier); beforeId?.let(::identifier)
        val parameters = listOfNotNull(memberId?.let { "member=$it" }, beforeId?.let { "before=$it" }).joinToString("&")
        return "/api/v1/usage/$resource" + if (parameters.isEmpty()) "" else "?$parameters"
    }
    /** Temporary daily allocations require an interactive administrator and never reset usage. */
    suspend fun budgetOverrides(memberId: String, beforeId: String? = null): BudgetOverridePageView {
        identifier(memberId); beforeId?.let(::identifier)
        return request("/api/v1/members/$memberId/budget-overrides" + (beforeId?.let { "?before=$it" } ?: ""), HttpMethod.Get)
    }
    suspend fun grantBudgetOverride(memberId: String, input: BudgetOverrideRequest): BudgetOverrideView {
        identifier(memberId); input.replacesId?.let(::identifier)
        return request("/api/v1/members/$memberId/budget-overrides", HttpMethod.Post, input)
    }
    suspend fun revokeBudgetOverride(memberId: String, id: String, reason: String): BudgetOverrideView {
        identifier(memberId); identifier(id)
        return request("/api/v1/members/$memberId/budget-overrides/$id/revoke", HttpMethod.Post, RevokeBudgetOverrideRequest(reason))
    }
    suspend fun capacity(): CapacityView = request("/api/v1/capacity", HttpMethod.Get)
    /** Accounts the caller may be routed to; members get neutral labels and never another member's usage. */
    suspend fun poolAccounts(): List<PoolAccountStatusView> = request("/api/v1/pools/accounts", HttpMethod.Get)
    /** Allocation and shared physical reserves require an interactive administrator. */
    suspend fun saveMemberPolicy(memberId: String, input: PolicyRequest): CapacityView {
        identifier(memberId); return request("/api/v1/members/$memberId/policy", HttpMethod.Patch, input)
    }
    suspend fun poolBudgets(): List<PoolBudgetView> = request("/api/v1/pools/budgets", HttpMethod.Get)
    suspend fun savePoolBudget(input: PoolBudgetView): PoolBudgetView = request("/api/v1/pools/budgets", HttpMethod.Put, input)
    /** The automatic home pool size and the estimate behind it (`team:read`); turn it on with [savePacingSettings]. */
    suspend fun poolSize(): PoolSizeView = request("/api/v1/pools/size", HttpMethod.Get)
    /** The team's dated API price table (`usage:read`); saving replaces the whole table and needs an interactive administrator. */
    suspend fun apiPrices(): ApiPriceTableView = request("/api/v1/policy/api-prices", HttpMethod.Get)
    suspend fun saveApiPrices(table: ApiPriceTableView): ApiPriceTableView = request("/api/v1/policy/api-prices", HttpMethod.Put, table)
    /** Adds Anthropic's current list prices, dated the day they were read, keeping rows already present (administrators). */
    suspend fun loadDefaultApiPrices(): ApiPriceTableView = request("/api/v1/policy/api-prices/load-defaults", HttpMethod.Post)
    /** Controller configuration is managed with an interactive administrator login. */
    suspend fun pacingSettings(): PacingSettingsView = request("/api/v1/policy/pacing", HttpMethod.Get)
    suspend fun savePacingSettings(settings: PacingSettingsView): PacingSettingsView = request("/api/v1/policy/pacing", HttpMethod.Put, settings)
    /** Read proposed advice for the current member, even when automatic delivery is disabled. */
    suspend fun pacingPreview(): PacingPreviewResponse = request("/api/v1/directives/preview", HttpMethod.Get)
    /** Administrative per-account quota history and conditional forecasts, without provider credentials. */
    suspend fun forecasts(accountId: String? = null): ForecastSnapshotView {
        accountId?.let(::identifier)
        return request("/api/v1/forecasts" + (accountId?.let { "?account=$it" } ?: ""), HttpMethod.Get)
    }
    suspend fun accounts(): List<AccountView> = request("/api/v1/accounts", HttpMethod.Get)
    /** Failures carry the server's code, such as `account_enrollment_forbidden` or `account_in_use`. */
    suspend fun enrollAccount(input: EnrollAccountRequest): EnrollAccountResponse = coded(HttpMethod.Post, "/api/v1/accounts", input)
    /** Who can add accounts, and whether the signed-in member may; any member can ask (feature `accounts.enrollment-policy.v1`). */
    suspend fun accountEnrollmentPolicy(): AccountEnrollmentPolicyView = request("/api/v1/policy/account-enrollment", HttpMethod.Get)
    /** Administrator-only: [policy] is `administrators` or `members`. */
    suspend fun saveAccountEnrollmentPolicy(policy: String): AccountEnrollmentPolicyView =
        coded(HttpMethod.Put, "/api/v1/policy/account-enrollment", AccountEnrollmentPolicyView(policy))
    suspend fun handoverAccount(id: String, accessOnly: Boolean = false): AccountView {
        require(Regex("[a-zA-Z0-9-]{1,36}").matches(id))
        return request("/api/v1/accounts/$id/${if (accessOnly) "access-only" else "handover"}", HttpMethod.Post)
    }
    suspend fun routes(): List<RouteRuleView> = request("/api/v1/routes", HttpMethod.Get)
    suspend fun saveRoute(rule: RouteRuleView): RouteRuleView {
        require(Regex("[a-zA-Z0-9_-]{1,36}").matches(rule.id))
        return request("/api/v1/routes/${rule.id}", HttpMethod.Put, rule)
    }
    suspend fun deleteRoute(id: String, version: Long): SuccessResponse {
        require(Regex("[a-zA-Z0-9_-]{1,36}").matches(id) && version > 0)
        return request("/api/v1/routes/$id", HttpMethod.Delete, RouteDeleteRequest(version))
    }
    suspend fun audit(beforeId: Long? = null): AuditPageView {
        require(beforeId == null || beforeId > 0) { "Use a positive audit event identifier." }
        return request("/api/v1/audit" + (beforeId?.let { "?before=$it" } ?: ""), HttpMethod.Get)
    }
    suspend fun members(): List<MemberView> = request("/api/v1/members", HttpMethod.Get)
    /** Register one local wrapper launch. The UUID makes a repeated start idempotent. */
    override suspend fun startRun(input: StartRunRequest): RunLeaseView { identifier(input.id); return request("/api/v1/runs", HttpMethod.Post, input) }
    override suspend fun heartbeatRun(id: String): RunLeaseView { identifier(id); return request("/api/v1/runs/$id/heartbeat", HttpMethod.Post) }
    /**
     * What the agent's hooks report, never content: [state] is `working` or `waiting_for_human`, [observedAtMillis] when the
     * hook fired by this computer's clock, so the server can ignore a slow report that lands after a newer one.
     */
    suspend fun reportRunActivity(id: String, state: String, observedAtMillis: Long? = null): RunActivityView {
        identifier(id)
        return request("/api/v1/runs/$id/activity", HttpMethod.Post, RunActivityRequest(state, observedAtMillis))
    }
    override suspend fun endRun(id: String, exitCode: Int?): RunLeaseView { identifier(id); return request("/api/v1/runs/$id/end", HttpMethod.Post, EndRunRequest(exitCode)) }
    suspend fun runs(memberId: String? = null, all: Boolean = false, beforeId: String? = null, labels: Map<String, String> = emptyMap()): RunPageView {
        require(!all || memberId == null) { "Choose one member or all members." }
        memberId?.let(::identifier); beforeId?.let(::identifier)
        val query = buildList {
            memberId?.let { add("member=$it") }; if (all) add("all=true"); beforeId?.let { add("before=$it") }
            labels.forEach { (key, value) -> add("label=" + "$key=$value".encodeURLParameter()) }
        }.joinToString("&")
        return request("/api/v1/runs" + if (query.isEmpty()) "" else "?$query", HttpMethod.Get)
    }
    /** Raw provider tokens by UTC day (`YYYY-MM-DD`, inclusive), member, launch, provider and model; page with `nextAfter`. */
    suspend fun tokenUsage(from: String? = null, to: String? = null, memberId: String? = null, all: Boolean = false, after: String? = null): TokenUsagePageView {
        require(!all || memberId == null) { "Choose one member or all members." }
        val day = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
        require(from?.let(day::matches) ?: true && to?.let(day::matches) ?: true) { "Use dates written YYYY-MM-DD." }
        require(after?.let { Regex("[a-zA-Z0-9_.:-]{1,400}").matches(it) } ?: true) { "Use the nextAfter value of the previous page." }
        memberId?.let(::identifier)
        val query = buildList {
            from?.let { add("from=$it") }; to?.let { add("to=$it") }; memberId?.let { add("member=$it") }; if (all) add("all=true"); after?.let { add("after=$it") }
        }.joinToString("&")
        return request("/api/v1/usage/tokens" + if (query.isEmpty()) "" else "?$query", HttpMethod.Get)
    }
    suspend fun run(id: String): RunDetailView { identifier(id); return request("/api/v1/runs/$id", HttpMethod.Get) }
    suspend fun saveRunPolicy(id: String, policy: RunPolicyView): AgentRunView {
        identifier(id); return request("/api/v1/runs/$id/policy", HttpMethod.Put, policy)
    }
    /** Group manager authority is scoped; budget and membership writes require a team administrator. */
    suspend fun groups(): List<GroupView> = request("/api/v1/groups", HttpMethod.Get)
    suspend fun group(id: String): GroupDetailView { identifier(id); return request("/api/v1/groups/$id", HttpMethod.Get) }
    suspend fun createGroup(policy: GroupPolicyRequest): GroupDetailView = request("/api/v1/groups", HttpMethod.Post, policy)
    suspend fun saveGroup(id: String, policy: GroupPolicyRequest): GroupDetailView {
        identifier(id); return request("/api/v1/groups/$id", HttpMethod.Put, policy)
    }
    suspend fun assignGroupMember(id: String, memberId: String, assignment: GroupAssignmentRequest): GroupDetailView {
        identifier(id); identifier(memberId); return request("/api/v1/groups/$id/members/$memberId", HttpMethod.Put, assignment)
    }
    suspend fun removeGroupMember(id: String, memberId: String): SuccessResponse {
        identifier(id); identifier(memberId); return request("/api/v1/groups/$id/members/$memberId", HttpMethod.Delete)
    }
    suspend fun pauseGroupMember(id: String, memberId: String, paused: Boolean): GroupDetailView {
        identifier(id); identifier(memberId); return request("/api/v1/groups/$id/members/$memberId/pause", HttpMethod.Patch, GroupPauseRequest(paused))
    }
    suspend fun serviceKeys(memberId: String? = null): List<ServiceKeyView> = request(memberPath(memberId) + "/service-keys", HttpMethod.Get)
    suspend fun createServiceKey(input: CreateServiceKeyRequest, memberId: String? = null): CreatedServiceKeyResponse =
        request(memberPath(memberId) + "/service-keys", HttpMethod.Post, input)
    suspend fun revokeServiceKey(id: String) = revoke("service-keys", id)
    /** [include]: `folders` and `sessions` add each device's published folders and hosted session counts (`devices.details.v1`). */
    suspend fun devices(memberId: String? = null, include: Set<String> = emptySet()): List<DeviceView> {
        require(include.all { it in DeviceDetails.includes }) { "Unknown device detail." }
        return request(memberPath(memberId) + "/devices" + (if (include.isEmpty()) "" else "?include=" + include.sorted().joinToString(",")), HttpMethod.Get)
    }
    suspend fun authSessions(memberId: String? = null): List<AuthSessionView> = request(memberPath(memberId) + "/auth/sessions", HttpMethod.Get)
    suspend fun renameDevice(id: String, name: String): DeviceView {
        identifier(id)
        return request("/api/v1/devices/$id", HttpMethod.Patch, RenameDeviceRequest(name))
    }
    suspend fun revokeDevice(id: String) = revoke("devices", id)
    /** Registers this installation's FCM token and public key for push (`notifications.push.v1`); an app login only. */
    suspend fun registerPush(token: String, publicKey: String, platform: String? = null) {
        checkResponse(http.request("$origin/api/v1/devices/current/push") {
            method = HttpMethod.Put; authenticate(); timeout { requestTimeoutMillis = 10_000 }
            contentType(ContentType.Application.Json); setBody(DevicePushRequest(token, publicKey, platform))
        })
    }
    /** Stops push to this installation, before a sign-out or when notifications are turned off. */
    suspend fun clearPush() {
        checkResponse(http.delete("$origin/api/v1/devices/current/push") { authenticate(); timeout { requestTimeoutMillis = 10_000 } })
    }
    /** The caller's notification switches, for every channel the server offers (`notifications.v1`); a missing switch is on. */
    suspend fun notificationSettings(): NotificationSettingsView = request("/api/v1/notifications/settings", HttpMethod.Get)
    /** Turns one kind on or off on one channel, for the caller only and on all their devices. */
    suspend fun setNotificationSetting(channel: String, kind: String, enabled: Boolean): NotificationSettingsView =
        request("/api/v1/notifications/settings", HttpMethod.Put, NotificationSettingRequest(channel, kind, enabled))
    /** A test notification to the caller's own phones, sent at once (`notifications.push.test.v1` for a member who is not an administrator). */
    suspend fun testPush(): PushTestView = request("/api/v1/notifications/push/test", HttpMethod.Post)
    suspend fun revokeAuthSession(id: String) = revoke("auth/sessions", id)
    /** The folders one of the caller's own devices offers, and whether its daemon is online (`cloud.sessions.remote.daemon.v1`). */
    suspend fun deviceFolders(id: String): DeviceFoldersView { identifier(id); return request("/api/v1/devices/$id/folders", HttpMethod.Get) }
    /**
     * The daemon's channel, with this device's own login: marks the daemon online and waits up to [waitMillis] (at most
     * 20 s on the server) for sessions to host. Call it again at once after each answer.
     */
    suspend fun pollDeviceDaemon(waitMillis: Long = 20_000, version: String? = null, features: List<String> = emptyList()): DaemonPollView {
        require(waitMillis >= 0) { "Invalid wait." }
        return request("/api/v1/devices/current/daemon/poll", HttpMethod.Post, DaemonPollRequest(waitMillis, version, features))
    }
    /**
     * The agent conversations one of the caller's own devices could continue in [folderId], the most recent first
     * (`cloud.sessions.remote.resume.v1`): the server asks the device's daemon and waits for its answer (a few seconds).
     * [before] is the previous page's `nextBefore`.
     */
    suspend fun resumableSessions(deviceId: String, folderId: String, limit: Int = ResumableSessions.DEFAULT_LIMIT, before: Long? = null): ResumableSessionsView {
        identifier(deviceId)
        require(Regex("[A-Za-z0-9_-]{1,64}").matches(folderId)) { "Invalid folder." }
        require(limit in 1..ResumableSessions.MAX_LIMIT)
        val response = http.request("$origin/api/v1/devices/$deviceId/folders/$folderId/resumable") {
            method = HttpMethod.Get; authenticate(); timeout { requestTimeoutMillis = 30_000 }
            parameter("limit", limit); before?.let { parameter("before", it) }
        }
        checkResponse(response)
        return response.body()
    }
    /** The daemon's answer to a member waiting for a folder's conversations ([DaemonPollView.listings]). */
    suspend fun answerDeviceDaemonListing(requestId: String, answer: DaemonListingAnswerRequest) {
        identifier(requestId)
        checkResponse(http.request("$origin/api/v1/devices/current/daemon/listings/$requestId") {
            method = HttpMethod.Post; authenticate(); timeout { requestTimeoutMillis = 10_000 }
            contentType(ContentType.Application.Json); setBody(answer)
        })
    }
    /** Marks this device's daemon offline at once, when it stops. */
    suspend fun stopDeviceDaemon() {
        checkResponse(http.delete("$origin/api/v1/devices/current/daemon") { authenticate(); timeout { requestTimeoutMillis = 10_000 } })
    }
    /** Replaces the folders this device's daemon offers: its own keys and the folders' names, never paths the server relies on. */
    suspend fun publishDeviceFolders(folders: List<DeviceFolderView>): List<DeviceFolderView> =
        request("/api/v1/devices/current/folders", HttpMethod.Put, PublishDeviceFoldersRequest(folders))
    /** Refuses a session of this device's queue that the daemon's own check rejected, with a stable [reason] code. */
    suspend fun refuseDeviceDaemonSession(id: String, reason: String): CloudSessionView {
        identifier(id)
        return request("/api/v1/devices/current/daemon/sessions/$id/refuse", HttpMethod.Post, RefuseDaemonOrderRequest(reason))
    }
    private suspend fun revoke(resource: String, id: String) {
        identifier(id)
        checkResponse(http.delete("$origin/api/v1/$resource/$id") { authenticate(); timeout { requestTimeoutMillis = 10_000 } })
    }
    private fun memberPath(id: String?): String {
        if (id == null) return "/api/v1"
        identifier(id)
        return "/api/v1/members/$id"
    }
    private fun identifier(id: String) { require(Regex("[a-zA-Z0-9-]{1,36}").matches(id)) { "Invalid identifier." } }

    suspend fun cloudSettings(): CloudSettingsView = request("/api/v1/cloud/settings", HttpMethod.Get)
    suspend fun saveCloudSettings(settings: CloudSettingsView): CloudSettingsView = request("/api/v1/cloud/settings", HttpMethod.Put, settings)
    suspend fun cloudClusters(): List<CloudClusterView> = request("/api/v1/cloud/clusters", HttpMethod.Get)
    suspend fun saveCloudCluster(input: SaveCloudClusterRequest, id: String? = null): CloudClusterView {
        id?.let(::identifier)
        return request("/api/v1/cloud/clusters" + (id?.let { "/$it" } ?: ""), if (id == null) HttpMethod.Post else HttpMethod.Put, input)
    }
    /** The profiles the caller can use, or those [member] can use (cloud administrators, `cloud.profiles.member.v1`). */
    suspend fun cloudProfiles(member: String? = null): List<CloudProfileView> {
        member?.let(::identifier)
        return request("/api/v1/cloud/profiles" + (member?.let { "?member=$it" } ?: ""), HttpMethod.Get)
    }
    suspend fun saveCloudProfile(input: SaveCloudProfileRequest, id: String? = null): CloudProfileView {
        id?.let(::identifier)
        return request("/api/v1/cloud/profiles" + (id?.let { "/$it" } ?: ""), if (id == null) HttpMethod.Post else HttpMethod.Put, input)
    }
    /** Retrying with the same [idempotencyKey] and body returns the session created by the first attempt. */
    suspend fun createCloudSession(input: CreateCloudSessionRequest, idempotencyKey: String = Uuid.random().toString(), onBehalfOf: String? = null): CloudSessionView {
        require(CloudHeaders.idempotencyKey.matches(idempotencyKey)) { "Invalid idempotency key." }
        onBehalfOf?.let(::identifier)
        val response = http.request("$origin/api/v1/cloud/sessions") {
            method = HttpMethod.Post; contentType(ContentType.Application.Json); setBody(input); authenticate()
            header(CloudHeaders.IDEMPOTENCY_KEY, idempotencyKey)
            onBehalfOf?.let { header(CloudHeaders.ON_BEHALF_OF, it) }
            timeout { requestTimeoutMillis = 30_000 }
        }
        checkResponse(response)
        return response.body()
    }
    /**
     * A session's own credential asks to start a remote session for its owner (`cloud.sessions.start-requests.v1`): either the
     * session was created at once ([SessionStartResult.Started], the owner approves the session's tool uses in advance), or the
     * owner is asked first ([SessionStartResult.AwaitingApproval], the wait they answer). The same [idempotencyKey] asks once.
     */
    suspend fun requestSessionStart(input: CreateCloudSessionRequest, idempotencyKey: String = Uuid.random().toString()): SessionStartResult {
        require(CloudHeaders.idempotencyKey.matches(idempotencyKey)) { "Invalid idempotency key." }
        val response = http.request("$origin/api/v1/cloud/sessions") {
            method = HttpMethod.Post; contentType(ContentType.Application.Json); setBody(input); authenticate()
            header(CloudHeaders.IDEMPOTENCY_KEY, idempotencyKey)
            timeout { requestTimeoutMillis = 30_000 }
        }
        checkResponse(response)
        val body = response.body<JsonObject>()
        return if (body["status"] != null && body["waitId"] != null) SessionStartResult.AwaitingApproval(Serialization.json.decodeFromJsonElement(CloudSessionApprovalView.serializer(), body))
        else SessionStartResult.Started(Serialization.json.decodeFromJsonElement(CloudSessionView.serializer(), body))
    }
    /**
     * Writes to session [sessionId] of the team (`cloud.sessions.agent-messages.v1`): the message reaches its agent as one from another
     * agent, and wakes it when it is paused. [request] names the sending session for a member's own login; a session's credential is it.
     */
    suspend fun sendAgentMessage(sessionId: String, request: SendAgentMessageRequest): AgentMessageView {
        identifier(sessionId)
        val response = http.request("$origin/api/v1/cloud/sessions/$sessionId/agent-messages") {
            method = HttpMethod.Post; contentType(ContentType.Application.Json); setBody(request); authenticate(); timeout { requestTimeoutMillis = 30_000 }
        }
        checkResponse(response)
        return response.body()
    }

    /**
     * The team directory (`cloud.sessions.directory.v1`): every member's sessions that run or are paused, newest first, with their
     * id, name, owner and creation date only. [owner] names one member by id or username.
     */
    suspend fun teamSessions(owner: String? = null, before: String? = null, limit: Int = 50): CloudSessionDirectoryPageView {
        owner?.let { require(it.isNotBlank() && it.length <= 64) { "Invalid owner." } }
        before?.let(::identifier)
        require(limit in 1..50)
        val response = http.request("$origin/api/v1/cloud/sessions") {
            method = HttpMethod.Get; authenticate(); timeout { requestTimeoutMillis = 10_000 }
            url {
                parameters.append("scope", CloudSessionDirectory.TEAM_SCOPE)
                owner?.let { parameters.append("owner", it) }
                before?.let { parameters.append("before", it) }
                parameters.append("limit", limit.toString())
            }
        }
        checkResponse(response)
        return response.body()
    }
    /**
     * [owner] is a member id or `all` (administrators); null lists the caller's own sessions. [kinds]: `cloud` and or
     * `remote`; empty lists cloud sessions only, as a server without remote sessions does.
     */
    suspend fun cloudSessions(owner: String? = null, states: List<String> = emptyList(), labels: Map<String, String> = emptyMap(), before: String? = null, limit: Int = 50,
        kinds: List<String> = emptyList()): CloudSessionPageView {
        owner?.takeIf { it != "all" }?.let(::identifier)
        before?.let(::identifier)
        require(limit in 1..50)
        val response = http.request("$origin/api/v1/cloud/sessions") {
            method = HttpMethod.Get; authenticate(); timeout { requestTimeoutMillis = 10_000 }
            url {
                owner?.let { parameters.append("owner", it) }
                states.forEach { parameters.append("state", it) }
                labels.forEach { (key, value) -> parameters.append("label", "$key=$value") }
                before?.let { parameters.append("before", it) }
                parameters.append("limit", limit.toString())
                kinds.forEach { parameters.append("kind", it) }
            }
        }
        checkResponse(response)
        return response.body()
    }
    suspend fun cloudSession(id: String): CloudSessionView { identifier(id); return request("/api/v1/cloud/sessions/$id", HttpMethod.Get) }
    suspend fun cloudExecutions(id: String): List<CloudExecutionView> { identifier(id); return request("/api/v1/cloud/sessions/$id/executions", HttpMethod.Get) }
    suspend fun pauseCloudSession(id: String, force: Boolean = false, onBehalfOf: String? = null): CloudSessionView =
        cloudAction("/api/v1/cloud/sessions/$id/pause", id, onBehalfOf, PauseCloudSessionRequest(force)).body()
    suspend fun resumeCloudSession(id: String, onBehalfOf: String? = null): CloudSessionView = cloudAction("/api/v1/cloud/sessions/$id/resume", id, onBehalfOf, null).body()
    /** Renames a session (`cloud.sessions.rename.v1`): its owner, or a cloud administrator. */
    suspend fun renameCloudSession(id: String, name: String, onBehalfOf: String? = null): CloudSessionView {
        identifier(id); onBehalfOf?.let(::identifier)
        val response = http.request("$origin/api/v1/cloud/sessions/$id") {
            method = HttpMethod.Patch; authenticate(); timeout { requestTimeoutMillis = 10_000 }
            onBehalfOf?.let { header(CloudHeaders.ON_BEHALF_OF, it) }
            contentType(ContentType.Application.Json); setBody(RenameCloudSessionRequest(name))
        }
        checkResponse(response)
        return response.body()
    }
    /** Changes the model of a session's agent (`cloud.sessions.model.v1`): its owner, or a cloud administrator, to a model the team's policy allows. */
    suspend fun setCloudSessionModel(id: String, model: String, onBehalfOf: String? = null): CloudSessionView {
        identifier(id); onBehalfOf?.let(::identifier)
        val response = http.request("$origin/api/v1/cloud/sessions/$id/model") {
            method = HttpMethod.Put; authenticate(); timeout { requestTimeoutMillis = 10_000 }
            onBehalfOf?.let { header(CloudHeaders.ON_BEHALF_OF, it) }
            contentType(ContentType.Application.Json); setBody(SetCloudSessionModelRequest(model))
        }
        checkResponse(response)
        return response.body()
    }
    /** Changes the effort of a session's agent (`cloud.sessions.effort.v1`): its owner, or a cloud administrator, to any valid effort value (a team has no effort policy). */
    suspend fun setCloudSessionEffort(id: String, effort: String, onBehalfOf: String? = null): CloudSessionView {
        identifier(id); onBehalfOf?.let(::identifier)
        val response = http.request("$origin/api/v1/cloud/sessions/$id/effort") {
            method = HttpMethod.Put; authenticate(); timeout { requestTimeoutMillis = 10_000 }
            onBehalfOf?.let { header(CloudHeaders.ON_BEHALF_OF, it) }
            contentType(ContentType.Application.Json); setBody(SetCloudSessionEffortRequest(effort))
        }
        checkResponse(response)
        return response.body()
    }
    /** The models of [agent] (`claude` or `codex`) the team's policy lets the caller pick for a session (`cloud.sessions.model.v1`). */
    suspend fun cloudModels(agent: String): CloudModelsView {
        require(agent == "claude" || agent == "codex") { "Use the agent claude or codex." }
        return request("/api/v1/cloud/models?agent=$agent", HttpMethod.Get)
    }
    /** Chooses whose instructions the agent follows with the owner's GitHub token (`cloud.sessions.github-access.v1`); owner only. */
    suspend fun setCloudGitHubAccess(id: String, access: String): CloudSessionView =
        identifier(id).let { request("/api/v1/cloud/sessions/$id/github", HttpMethod.Put, CloudGitHubAccessRequest(access)) }
    /** Approves every later tool use of the session in advance, or takes that back (`cloud.permissions.bypass.v1`); owner only. */
    suspend fun setCloudPermissionBypass(id: String, enabled: Boolean): CloudSessionView =
        identifier(id).let { request("/api/v1/cloud/sessions/$id/permission-bypass", HttpMethod.Put, CloudPermissionBypassRequest(enabled)) }
    /** Starts a remote session's next execution on this device (`cloud.sessions.remote.v1`); the host then uses the runner channel. */
    suspend fun hostCloudSession(id: String): CloudHostView = cloudAction("/api/v1/cloud/sessions/$id/host", id, null, null).body()
    suspend fun deleteCloudSession(id: String, onBehalfOf: String? = null) { cloudAction("/api/v1/cloud/sessions/$id", id, onBehalfOf, null, HttpMethod.Delete) }
    suspend fun githubApp(): GitHubAppView = request("/api/v1/github/app", HttpMethod.Get)
    suspend fun saveGitHubApp(input: SaveGitHubAppRequest): GitHubAppView = request("/api/v1/github/app", HttpMethod.Put, input)
    /** The caller's link, or another member's for an administrator. Never contains a token. */
    suspend fun githubLink(memberId: String? = null): GitHubLinkView {
        memberId?.let(::identifier)
        return request(if (memberId == null) "/api/v1/github/link" else "/api/v1/github/links/$memberId", HttpMethod.Get)
    }
    suspend fun githubLinks(): List<GitHubLinkView> = request("/api/v1/github/links", HttpMethod.Get)
    /** Starts GitHub's device flow; show the user code, then call [pollGitHubDeviceLink] every `interval` seconds. */
    suspend fun startGitHubDeviceLink(): GitHubDeviceLinkView = request("/api/v1/github/link/device", HttpMethod.Post, 30_000)
    suspend fun pollGitHubDeviceLink(id: String): GitHubDeviceLinkPollView { identifier(id); return request("/api/v1/github/link/device/$id", HttpMethod.Post, 60_000) }
    suspend fun unlinkGitHub(memberId: String? = null) {
        memberId?.let(::identifier)
        checkResponse(http.delete("$origin/api/v1/github/" + (memberId?.let { "links/$it" } ?: "link")) { authenticate(); timeout { requestTimeoutMillis = 30_000 } })
    }

    /** The team's artifact bucket (administrators); never contains the secret access key. */
    suspend fun artifactStorage(): ArtifactStorageView = request("/api/v1/artifacts/storage", HttpMethod.Get)
    suspend fun saveArtifactStorage(input: SaveArtifactStorageRequest): ArtifactStorageView = request("/api/v1/artifacts/storage", HttpMethod.Put, input)
    /** Removes the bucket configuration while no artifact exists; artifacts are then off. */
    suspend fun deleteArtifactStorage() {
        checkResponse(http.delete("$origin/api/v1/artifacts/storage") { authenticate(); timeout { requestTimeoutMillis = 30_000 } })
    }
    /** Writes, reads, lists and deletes a probe object; the server bounds the whole test to 80 seconds. */
    suspend fun testArtifactStorage(): ArtifactStorageTestView = request("/api/v1/artifacts/storage/test", HttpMethod.Post, 120_000)
    suspend fun artifactSettings(): ArtifactSettingsView = request("/api/v1/artifacts/settings", HttpMethod.Get)
    suspend fun saveArtifactSettings(input: SaveArtifactSettingsRequest): ArtifactSettingsView = request("/api/v1/artifacts/settings", HttpMethod.Put, input)

    /** Artifacts the caller can read; `scope` is `mine`, `shared`, `team` (default) or `all` (administrators). */
    suspend fun artifacts(scope: String? = null, memberId: String? = null, sessionId: String? = null, runId: String? = null, limit: Int? = null, before: String? = null,
        originKind: String? = null, access: String? = null): ArtifactListView {
        listOfNotNull(memberId, sessionId, runId).forEach(::identifier)
        // request, not get: the explicitly imported resources `get` would take the URL string for a resource to encode.
        val response = http.request("$origin/api/v1/artifacts") {
            method = HttpMethod.Get
            authenticate(); timeout { requestTimeoutMillis = 30_000 }
            scope?.let { parameter("scope", it) }; memberId?.let { parameter("member", it) }; sessionId?.let { parameter("session", it) }
            runId?.let { parameter("run", it) }; limit?.let { parameter("limit", it) }; before?.let { parameter("before", it) }
            originKind?.let { parameter("origin", it) }; access?.let { parameter("access", it) }
        }
        checkResponse(response)
        return response.body()
    }
    suspend fun artifact(id: String): ArtifactView { identifier(id); return request("/api/v1/artifacts/$id", HttpMethod.Get) }
    suspend fun artifactVersions(id: String): List<ArtifactVersionView> { identifier(id); return request("/api/v1/artifacts/$id/versions", HttpMethod.Get) }
    suspend fun artifactVersion(id: String, number: Int): ArtifactVersionView { identifier(id); return request("/api/v1/artifacts/$id/versions/$number", HttpMethod.Get) }
    /** A view ticket for [version] (the current one when null), to show the content in an app (`artifacts.tickets.v1`, interactive logins). */
    suspend fun issueArtifactTicket(id: String, version: Int? = null): ArtifactTicketView {
        identifier(id); return request("/api/v1/artifacts/$id/tickets", HttpMethod.Post, IssueArtifactTicketRequest(version))
    }
    /** The bytes of one file of a version, at most [maxBytes]. */
    suspend fun artifactFile(id: String, number: Int, path: String, maxBytes: Long = 16L * 1024 * 1024): ByteArray {
        identifier(id)
        val response = http.request("$origin/api/v1/artifacts/$id/versions/$number/file") { method = HttpMethod.Get; authenticate(); parameter("path", path); timeout { requestTimeoutMillis = 120_000 } }
        checkResponse(response)
        val bytes = response.bodyAsChannel().readRemaining(maxBytes + 1).readByteArray()
        if (bytes.size > maxBytes) throw TeamCodeException(413, "The artifact file is larger than expected.", "artifact_file_too_large")
        return bytes
    }
    /** Whether the signed-in member may publish now; `teamcode run` reads it before offering the artifact tools to an agent. */
    suspend fun artifactPolicy(): ArtifactPolicyView = request("/api/v1/artifacts/policy", HttpMethod.Get)

    /**
     * Relays one artifact API call received by the local proxy, with this client's credential: only `/api/v1/artifacts`
     * paths, the run the caller named, and a bounded answer whose status, body and few headers are returned unchanged.
     */
    suspend fun forwardArtifact(method: HttpMethod, path: String, query: String, body: ByteArray, contentType: ContentType?, runId: String?): ArtifactRelayResponse {
        require(path == "/api/v1/artifacts" || path.startsWith("/api/v1/artifacts/")) { "Only artifact routes are relayed." }
        return forwardApi(method, path, query, body, contentType, runId, emptyMap(), ARTIFACT_RELAY_LIMIT, ARTIFACT_RELAYED_HEADERS)
    }

    /**
     * Relays one wait API call received by the local proxy (`teamcode mcp waits`), with this client's credential: only
     * `/api/v1/waits` paths (the proxy narrows them further), the caller's [idempotencyKey], and a bounded answer.
     */
    suspend fun forwardWait(method: HttpMethod, path: String, query: String, body: ByteArray, contentType: ContentType?, runId: String?, idempotencyKey: String?): ArtifactRelayResponse {
        require(path == "/api/v1/waits" || path.startsWith("/api/v1/waits/")) { "Only wait routes are relayed." }
        require(idempotencyKey == null || IDEMPOTENCY_KEY_PATTERN.matches(idempotencyKey)) { "Invalid idempotency key." }
        return forwardApi(method, path, query, body, contentType, runId, listOfNotNull(idempotencyKey?.let { CloudHeaders.IDEMPOTENCY_KEY to it }).toMap(),
            WAIT_RELAY_LIMIT, WAIT_RELAYED_HEADERS)
    }

    /**
     * Relays one delivery received by the local proxy (`teamcode mcp workflow`), with this client's credential: only
     * `/api/v1/workflows/session/deliver` (the proxy narrows each to its method: the delivery, and the Stop hook's question), and a small bounded answer.
     */
    suspend fun forwardWorkflow(method: HttpMethod, path: String, query: String, body: ByteArray, contentType: ContentType?, runId: String?): ArtifactRelayResponse {
        require(path == "/api/v1/workflows/session/deliver" || path == "/api/v1/workflows/session/pending") { "Only the workflow delivery is relayed." }
        return forwardApi(method, path, query, body, contentType, runId, emptyMap(), WORKFLOW_RELAY_LIMIT, WAIT_RELAYED_HEADERS)
    }

    private suspend fun forwardApi(method: HttpMethod, path: String, query: String, body: ByteArray, contentType: ContentType?, runId: String?,
        headers: Map<String, String>, limit: Int, relayed: List<String>): ArtifactRelayResponse {
        require(runId == null || RunIdentifiers.isValid(runId)) { "Invalid run." }
        return http.prepareRequest("$origin$path" + if (query.isEmpty()) "" else "?$query") {
            this.method = method; authenticate()
            runId?.let { header("x-teamcode-run-id", it) }
            headers.forEach { (name, value) -> header(name, value) }
            if (method != HttpMethod.Get && method != HttpMethod.Delete) setBody(io.ktor.http.content.ByteArrayContent(body, contentType ?: ContentType.Application.OctetStream))
            timeout { requestTimeoutMillis = 120_000 }
        }.execute { response ->
            // Streamed and bounded: an artifact file answer is at most 16 MiB, the largest the API sends.
            val bytes = response.bodyAsChannel().readRemaining(limit + 1L).readByteArray()
            if (bytes.size > limit) throw TeamCodeException(502, "The answer exceeds the relay limit.")
            ArtifactRelayResponse(response.status.value, response.contentType(),
                relayed.mapNotNull { name -> response.headers[name]?.let { name to it } }.toMap(), bytes)
        }
    }

    /** Announces a version's distinct files; the answer lists the ones to send. */
    suspend fun startArtifactUpload(input: CreateArtifactUploadRequest): ArtifactUploadView = coded(HttpMethod.Post, "/api/v1/artifacts/uploads", input)
    /** One chunk of at most `chunkBytes`; a file holding a credential is refused with [ArtifactSecretException]. */
    suspend fun putArtifactChunk(uploadId: String, sha256: String, number: Int, bytes: ByteArray): ArtifactChunkView {
        identifier(uploadId); require(Regex("[0-9a-f]{64}").matches(sha256) && number >= 0) { "Invalid chunk." }
        val response = http.request("$origin/api/v1/artifacts/uploads/$uploadId/blobs/$sha256/$number") {
            method = HttpMethod.Put; authenticate(); contentType(ContentType.Application.OctetStream); setBody(bytes); timeout { requestTimeoutMillis = 120_000 }
        }
        if (!response.status.isSuccess()) {
            val body = artifactErrorBody(response)
            val code = body?.let { decodeOrNull(ApiError.serializer(), it) }?.error?.type?.takeIf { ERROR_CODE.matches(it) }
            if (code == "artifact_secret_detected") body?.let { decodeOrNull(ArtifactSecretView.serializer(), it) }?.let {
                if (Regex("[0-9a-f]{64}").matches(it.sha256) && ERROR_CODE.matches(it.kind)) throw ArtifactSecretException(it.sha256, it.kind)
            }
            throw failure(response, code)
        }
        return response.body()
    }
    /** Publishes a version; a stale base version fails with [ArtifactConflictException] carrying the live version. */
    suspend fun commitArtifactVersion(id: String, input: CommitArtifactVersionRequest): ArtifactPublishedView {
        identifier(id)
        val response = http.request("$origin/api/v1/artifacts/$id/versions") {
            method = HttpMethod.Post; authenticate(); contentType(ContentType.Application.Json); setBody(input); timeout { requestTimeoutMillis = 60_000 }
        }
        if (!response.status.isSuccess()) {
            // Read once: a conflict carries the live version, every other error keeps its code, Retry-After and request id.
            val body = artifactErrorBody(response)
            val code = body?.let { decodeOrNull(ApiError.serializer(), it) }?.error?.type?.takeIf { ERROR_CODE.matches(it) }
            if (code == "artifact_conflict") throw ArtifactConflictException(body?.let { decodeOrNull(ArtifactConflictView.serializer(), it) }?.current)
            throw failure(response, code)
        }
        return response.body()
    }
    /** Interactive only: personal, team or public (as the team's public sharing allows). */
    suspend fun setArtifactAccess(id: String, input: SetArtifactAccessRequest): ArtifactView { identifier(id); return request("/api/v1/artifacts/$id/access", HttpMethod.Put, input) }
    suspend fun artifactMembers(id: String): ArtifactMembersView { identifier(id); return request("/api/v1/artifacts/$id/members", HttpMethod.Get) }
    suspend fun shareArtifact(id: String, input: ShareArtifactRequest): ArtifactMembersView { identifier(id); return request("/api/v1/artifacts/$id/members", HttpMethod.Post, input) }
    suspend fun unshareArtifact(id: String, member: String): ArtifactMembersView {
        identifier(id); require(Regex("(?!\\.{1,2}$)[A-Za-z0-9._@-]{1,64}").matches(member)) { "Invalid member." }
        return request("/api/v1/artifacts/$id/members/$member", HttpMethod.Delete)
    }
    /** Irreversible; interactive only. */
    suspend fun deleteArtifact(id: String) {
        identifier(id)
        checkResponse(http.delete("$origin/api/v1/artifacts/$id") { authenticate(); timeout { requestTimeoutMillis = 30_000 } })
    }
    /** The body of an artifact error answer, bounded (a conflict carries a manifest); null when larger or unreadable. */
    private suspend fun artifactErrorBody(response: HttpResponse): String? = try {
        val bytes = response.bodyAsChannel().readRemaining(MAX_ARTIFACT_DETAIL + 1L).readByteArray()
        if (bytes.size > MAX_ARTIFACT_DETAIL) null else bytes.decodeToString()
    } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
    private fun <T> decodeOrNull(serializer: kotlinx.serialization.KSerializer<T>, body: String): T? =
        try { Serialization.json.decodeFromString(serializer, body) } catch (_: Exception) { null }

    /** Runner channel; construct the client with the pod's projected token as its credential. */
    suspend fun runnerRegister(input: RunnerRegisterRequest): RunnerInstructionView = runnerRequest("register", input)
    suspend fun runnerHeartbeat(input: RunnerHeartbeatRequest): RunnerInstructionView = runnerRequest("heartbeat", input)
    suspend fun runnerCheckpoint(input: RunnerCheckpointRequest): RunnerInstructionView = runnerRequest("checkpoint", input)
    /** The preparation recipe with the owner's variable values and GitHub token; never log the result. */
    suspend fun runnerEnvironment(input: RunnerEnvironmentRequest): RunnerEnvironmentView = runnerRequest("environment", input)
    suspend fun runnerPreparation(input: RunnerPreparationRequest): RunnerInstructionView = runnerRequest("preparation", input)
    /** Failures carry the server's error code (for example `execution_fenced`), never its message. */
    private suspend inline fun <reified R, reified B> runnerRequest(path: String, body: B): R {
        val response = http.request("$origin/api/v1/cloud/runner/$path") {
            method = HttpMethod.Post; contentType(ContentType.Application.Json); setBody(body); authenticate(); timeout { requestTimeoutMillis = 30_000 }
        }
        if (!response.status.isSuccess()) {
            throw failure(response)
        }
        return response.body()
    }
    private suspend fun cloudAction(path: String, id: String, onBehalfOf: String?, body: PauseCloudSessionRequest?, method: HttpMethod = HttpMethod.Post): HttpResponse {
        identifier(id); onBehalfOf?.let(::identifier)
        val response = http.request("$origin$path") {
            this.method = method; authenticate(); timeout { requestTimeoutMillis = 10_000 }
            onBehalfOf?.let { header(CloudHeaders.ON_BEHALF_OF, it) }
            if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
        }
        checkResponse(response)
        return response
    }

    // Transcript, messages and attachments (`cloud.transcript.v1`, `cloud.messages.v1`, `cloud.attach.v1`).
    suspend fun cloudEvents(id: String, after: Long? = null, before: Long? = null, limit: Int = 100, feed: String? = null): CloudEventPageView {
        identifier(id)
        require(limit in 1..200 && (after == null || before == null))
        require(feed == null || feed == CloudFeeds.MAIN || CloudFeeds.FEED.matches(feed)) { "Invalid feed." }
        return coded(HttpMethod.Get, "/api/v1/cloud/sessions/$id/events", null as Unit?) {
            url {
                after?.let { parameters.append("after", it.toString()) }; before?.let { parameters.append("before", it.toString()) }
                feed?.let { parameters.append("feed", it) }; parameters.append("limit", limit.toString())
            }
        }
    }
    /** The session's subagents with their real state, whatever part of the transcript was read (`cloud.transcript.feeds.v1`). */
    suspend fun cloudSubagents(id: String): CloudSubagentListView {
        identifier(id)
        return coded(HttpMethod.Get, "/api/v1/cloud/sessions/$id/agents", null as Unit?)
    }
    /**
     * Follows the session's event stream after [after], calling [onEvent] for each event in order. Returns
     * [CloudStreamEnd.ENDED] when the session ended and every event was sent, [CloudStreamEnd.DENIED] when the server
     * revoked access mid-stream. Throws when the stream closes ([TeamCodeException] with status `0`) or on a network
     * failure (the engine's exception), so the caller reconnects from its last sequence; and on an unreadable event
     * ([TeamCodeException] with status `0` and code [MALFORMED_EVENT]), which a reconnection would replay, so the caller
     * stops instead. [onOpen] is called once the server accepted the stream, before any event.
     */
    suspend fun followCloudEvents(id: String, after: Long, onOpen: suspend () -> Unit = {}, onEvent: suspend (CloudEventView) -> Unit): CloudStreamEnd {
        identifier(id)
        require(after >= 0)
        return followStream("/api/v1/cloud/sessions/$id/events/stream", after, endEvent = "end", onOpen) { frame ->
            if (frame.data.isNotEmpty()) onEvent(decodeFrame<CloudEventView>(frame))
        }
    }

    /**
     * Follows the caller-wide feed (`GET /api/v1/cloud/events/stream`, `cloud.events.v1`): the caller's cloud sessions
     * and local runs, or the whole team's for an administrator. [after] resumes after a team sequence: `0` replays every
     * retained event, `null` starts with what happens from now on, so events published between two connections opened
     * with `null` are never delivered; a caller that must not miss one reconnects with the last [TeamEventView.seq] it
     * handled. [types] keeps only those event types (at most 64). [onGap] is called with the oldest retained sequence when events after
     * [after] were purged, before the stream continues from there, so the caller reloads what it shows. The feed never
     * ends on its own: returns [CloudStreamEnd.DENIED] when the server stopped accepting the credential and throws
     * when the stream closes ([TeamCodeException] with status `0`), on a network failure (the engine's exception) or
     * on an unreadable event ([TeamCodeException] with code [MALFORMED_EVENT]). Event types are an open list; unknown ones reach
     * [onEvent] like the others. `gap` and `denied` are the feed's control frames, never event types. [onOpen] is called
     * once the server accepted the stream, before any frame: from then on the cursor is fixed, so a caller that opened
     * with `null` can load what it shows without missing a change made in between.
     */
    suspend fun followTeamEvents(
        after: Long?,
        types: Set<String> = emptySet(),
        /** Session kinds whose events to carry (`cloud`, `remote`); empty for the server's default, cloud sessions only. */
        kinds: Set<String> = emptySet(),
        onGap: suspend (oldestSeq: Long) -> Unit = {},
        onOpen: suspend () -> Unit = {},
        onEvent: suspend (TeamEventView) -> Unit,
    ): CloudStreamEnd {
        require(after == null || after >= 0)
        require(types.size <= MAX_TEAM_EVENT_TYPES && types.all { TEAM_EVENT_TYPE.matches(it) && it != "gap" && it != "denied" }) { "Invalid event type." }
        require(kinds.all { it == "cloud" || it == "remote" || it == "local" }) { "Invalid session kind." }
        val parameters = (if (types.isEmpty()) emptyList() else listOf("types=" + types.sorted().joinToString(",").encodeURLQueryComponent())) +
            kinds.sorted().map { "kind=$it" }
        val query = if (parameters.isEmpty()) "" else "?" + parameters.joinToString("&")
        return followStream("/api/v1/cloud/events/stream$query", after, endEvent = null, onOpen) { frame ->
            when (frame.event) {
                "gap" -> onGap(decodeFrame<TeamEventGapView>(frame).oldestSeq)
                else -> if (frame.data.isNotEmpty()) onEvent(decodeFrame<TeamEventView>(frame))
            }
        }
    }

    /**
     * One SSE request: [after] as `Last-Event-ID`, a 60 s silence limit (keep-alives come every 15 s), `denied` (and
     * [endEvent] when the stream has one) ending it, unnamed frames skipped and every other frame handed to [onFrame].
     * A stream that closes, breaks a bound or carries an undecodable event throws [TeamCodeException] with status `0`.
     */
    private suspend fun followStream(path: String, after: Long?, endEvent: String?, onOpen: suspend () -> Unit = {}, onFrame: suspend (ServerSentEvent) -> Unit): CloudStreamEnd =
        http.prepareGet("$origin$path") {
            authenticate()
            after?.let { header("Last-Event-ID", it.toString()) }
            header(HttpHeaders.Accept, "text/event-stream")
            timeout { requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS; socketTimeoutMillis = 60_000 }
        }.execute { response ->
            if (!response.status.isSuccess()) throw failure(response)
            onOpen()
            var end: CloudStreamEnd? = null
            readServerSentEvents(response.bodyAsChannel()) { frame ->
                val name = frame.event
                when {
                    name == null -> Unit
                    name == "denied" -> end = CloudStreamEnd.DENIED
                    name == endEvent -> end = CloudStreamEnd.ENDED
                    else -> onFrame(frame)
                }
                end == null
            }
            end ?: throw TeamCodeException(0, "The event stream closed.")
        }

    private inline fun <reified T> decodeFrame(frame: ServerSentEvent): T = try {
        Serialization.json.decodeFromString<T>(frame.data)
    } catch (_: IllegalArgumentException) {
        // SerializationException is an IllegalArgumentException. Its message quotes the payload, so it is not kept as a
        // cause: the exception stays safe to print.
        throw TeamCodeException(0, "The event stream sent a malformed event.", MALFORMED_EVENT)
    }

    /** [idempotencyKey] makes a retry return the first acknowledgement instead of sending the message twice. */
    suspend fun sendCloudMessage(id: String, input: SendCloudMessageRequest, idempotencyKey: String? = null): CloudInputView {
        identifier(id)
        idempotencyKey?.let { require(CloudHeaders.idempotencyKey.matches(it)) { "Invalid idempotency key." } }
        return coded(HttpMethod.Post, "/api/v1/cloud/sessions/$id/messages", input) { idempotencyKey?.let { header(CloudHeaders.IDEMPOTENCY_KEY, it) } }
    }

    // Files sent with messages (`cloud.files.v1`).
    /** Whether the caller's team can send files now and its limits; [CloudFilePolicyView.reason] says why it cannot. */
    suspend fun cloudFilePolicy(): CloudFilePolicyView = coded(HttpMethod.Get, "/api/v1/cloud/files/policy", null as Unit?)

    /** [uploadCloudFile] for bytes already in memory. */
    suspend fun uploadCloudFile(sessionId: String, name: String, bytes: ByteArray, contentType: String? = null, idempotencyKey: String = Uuid.random().toString(),
        attempts: Int = UPLOAD_ATTEMPTS, onRetry: (Throwable) -> Unit = {}, onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> }): CloudFileView =
        uploadCloudFile(sessionId, name, CloudFileSource.of(bytes), contentType, idempotencyKey, attempts, onRetry, onProgress)

    /**
     * Uploads one file to [sessionId] (`POST /cloud/sessions/{id}/files`), streamed from [source] in 64 KiB chunks;
     * send the returned id in a message's [SendCloudMessageRequest.fileIds]. [name] is the file's name, which the server
     * cleans; [contentType] a guess ([CloudFileTypes.forName]), since the server recognizes the type from the bytes.
     *
     * Every attempt sends the same [idempotencyKey], so a retry never stores the file twice. A network failure, `408`,
     * `429` other than [CloudFiles.UPLOAD_QUOTA] and `5xx` are retried up to [attempts] times in all, with backoff (or
     * the server's `Retry-After` up to 30 s); [onRetry] is told before each wait. Other refusals throw
     * [TeamCodeException] with the server's code at once, a source that cannot be read [CloudFileReadException].
     * The SHA-256 of the bytes sent is compared to the one the server stored: a difference throws [TeamCodeException]
     * with code [FILE_INTEGRITY_FAILED]. [onProgress] runs on the caller's dispatcher with the bytes sent so far, from 0
     * at the start of each attempt.
     */
    suspend fun uploadCloudFile(sessionId: String, name: String, source: CloudFileSource, contentType: String? = null, idempotencyKey: String = Uuid.random().toString(),
        attempts: Int = UPLOAD_ATTEMPTS, onRetry: (Throwable) -> Unit = {}, onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> }): CloudFileView {
        identifier(sessionId)
        require(name.isNotBlank() && name.length <= 1024 && name.none { it.isISOControl() }) { "Invalid file name." }
        require(CloudHeaders.idempotencyKey.matches(idempotencyKey)) { "Invalid idempotency key." }
        require(attempts in 1..10) { "Use 1 to 10 attempts." }
        val type = contentType?.let { ContentType.parse(it) } ?: ContentType.Application.OctetStream
        // Progress is reported where the caller runs (a UI thread, the CLI's input loop), not on the engine's writer.
        val caller = currentCoroutineContext()[ContinuationInterceptor] ?: Dispatchers.Unconfined
        val report: suspend (Long) -> Unit = { sent -> withContext(caller) { onProgress(sent, source.size) } }
        var wait = 1_000L
        var attempt = 1
        while (true) {
            try {
                return sendCloudFile(sessionId, name, source, type, idempotencyKey, report)
            } catch (error: CancellationException) { throw error }
            catch (error: CloudFileReadException) { throw error }
            catch (error: TeamCodeException) {
                val transient = error.statusCode == 408 || error.statusCode in 500..599 || (error.statusCode == 429 && error.code != CloudFiles.UPLOAD_QUOTA)
                if (!transient || attempt >= attempts) throw error
                onRetry(error)
                delay(error.retryAfterSeconds?.takeIf { it in 1..30 }?.times(1_000) ?: wait)
            } catch (error: Exception) {
                if (attempt >= attempts) throw error
                onRetry(error)
                delay(wait)
            }
            wait = (wait * 2).coerceAtMost(15_000)
            attempt++
        }
    }

    private suspend fun sendCloudFile(sessionId: String, name: String, source: CloudFileSource, type: ContentType, idempotencyKey: String, report: suspend (Long) -> Unit): CloudFileView {
        val digest = okio.HashingSink.sha256(okio.blackholeSink())
        // Set when the source failed: the engine may surface it wrapped, or as the cancellation of the request.
        var unreadable: CloudFileReadException? = null
        fun unreadable(message: String, cause: Throwable? = null): Nothing = throw CloudFileReadException(message, cause).also { unreadable = it }
        val body = object : io.ktor.http.content.OutgoingContent.WriteChannelContent() {
            override val contentLength = source.size
            override val contentType = type
            override suspend fun writeTo(channel: io.ktor.utils.io.ByteWriteChannel) {
                try { write(channel) } catch (error: CloudFileReadException) {
                    // The body ends in error, never as a shorter or longer file, whatever the engine does with the throw.
                    channel.cancel(error); throw error
                }
            }
            private suspend fun write(channel: io.ktor.utils.io.ByteWriteChannel) {
                report(0)
                val raw = try { source.open() } catch (error: CancellationException) { throw error } catch (error: Exception) { unreadable("The file cannot be read.", error) }
                raw.use { input ->
                    val buffer = kotlinx.io.Buffer()
                    var sent = 0L
                    while (true) {
                        val count = try { input.readAtMostTo(buffer, UPLOAD_CHUNK_BYTES) } catch (error: CancellationException) { throw error } catch (error: Exception) { unreadable("The file cannot be read.", error) }
                        if (count < 0) break
                        sent += count
                        if (sent > source.size) unreadable("The file grew while it was sent.")
                        val bytes = buffer.readByteArray()
                        digest.write(okio.Buffer().write(bytes), bytes.size.toLong())
                        channel.writeFully(bytes)
                        report(sent)
                    }
                    if (sent != source.size) unreadable("The file changed while it was sent.")
                }
                channel.flush()
            }
        }
        val response = try {
            http.request("$origin/api/v1/cloud/sessions/$sessionId/files") {
                method = HttpMethod.Post; authenticate(); parameter("name", name)
                header(CloudHeaders.IDEMPOTENCY_KEY, idempotencyKey); setBody(body)
                timeout { requestTimeoutMillis = UPLOAD_TIMEOUT_MILLIS }
            }
        } catch (error: CancellationException) {
            currentCoroutineContext().ensureActive(); throw unreadable ?: error
        } catch (error: Exception) { throw unreadable ?: error }
        unreadable?.let { throw it }
        if (!response.status.isSuccess()) throw failure(response)
        val file: CloudFileView = response.body()
        if (file.size != source.size || !file.sha256.equals(digest.hash.hex(), ignoreCase = true))
            throw TeamCodeException(0, "The server stored other bytes than the ones sent.", FILE_INTEGRITY_FAILED)
        return file
    }

    suspend fun interruptCloudSession(id: String, idempotencyKey: String? = null): CloudInputView {
        identifier(id)
        idempotencyKey?.let { require(CloudHeaders.idempotencyKey.matches(it)) { "Invalid idempotency key." } }
        return coded(HttpMethod.Post, "/api/v1/cloud/sessions/$id/interrupt", null as Unit?) { idempotencyKey?.let { header(CloudHeaders.IDEMPOTENCY_KEY, it) } }
    }
    /** Stops the background task [taskId] of the session's running agent (`cloud.sessions.background-tasks.v1`). */
    suspend fun stopCloudTask(id: String, taskId: String, idempotencyKey: String? = null): CloudInputView {
        identifier(id)
        require(CloudTasks.TASK_ID.matches(taskId)) { "Invalid task id." }
        idempotencyKey?.let { require(CloudHeaders.idempotencyKey.matches(it)) { "Invalid idempotency key." } }
        return coded(HttpMethod.Post, "/api/v1/cloud/sessions/$id/tasks/stop", StopCloudTaskRequest(taskId)) { idempotencyKey?.let { header(CloudHeaders.IDEMPOTENCY_KEY, it) } }
    }
    /**
     * Answers a `permission.request` event (`cloud.permissions.v1`): allow or deny it, or answer its questions by
     * question and option index ([CloudQuestionAnswer]). [idempotencyKey] makes a retry answer once.
     */
    suspend fun answerCloudPermission(id: String, answer: AnswerCloudPermissionRequest, idempotencyKey: String? = null): CloudInputView {
        identifier(id)
        idempotencyKey?.let { require(CloudHeaders.idempotencyKey.matches(it)) { "Invalid idempotency key." } }
        return coded(HttpMethod.Post, "/api/v1/cloud/sessions/$id/permissions", answer) { idempotencyKey?.let { header(CloudHeaders.IDEMPOTENCY_KEY, it) } }
    }
    suspend fun cloudInputs(id: String, before: String? = null, limit: Int = 50): CloudInputPageView {
        identifier(id); before?.let(::identifier); require(limit in 1..200)
        return coded(HttpMethod.Get, "/api/v1/cloud/sessions/$id/messages", null as Unit?) { url { before?.let { parameters.append("before", it) }; parameters.append("limit", limit.toString()) } }
    }
    suspend fun cloudInput(id: String, inputId: String): CloudInputView { identifier(id); identifier(inputId); return coded(HttpMethod.Get, "/api/v1/cloud/sessions/$id/messages/$inputId", null as Unit?) }
    suspend fun attachCloudSession(id: String): CloudAttachmentView { identifier(id); return coded(HttpMethod.Post, "/api/v1/cloud/sessions/$id/attachments", null as Unit?) }
    suspend fun renewCloudAttachment(id: String, attachmentId: String): CloudAttachmentView {
        identifier(id); identifier(attachmentId)
        return coded(HttpMethod.Post, "/api/v1/cloud/sessions/$id/attachments/$attachmentId/renew", null as Unit?)
    }
    suspend fun detachCloudSession(id: String, attachmentId: String) {
        identifier(id); identifier(attachmentId)
        val response = http.delete("$origin/api/v1/cloud/sessions/$id/attachments/$attachmentId") { authenticate(); timeout { requestTimeoutMillis = 10_000 } }
        if (!response.status.isSuccess()) throw failure(response)
    }
    suspend fun cloudAccessPolicy(): CloudAccessPolicyView = coded(HttpMethod.Get, "/api/v1/cloud/access", null as Unit?)
    suspend fun saveCloudAccessPolicy(policy: CloudAccessPolicyView): CloudAccessPolicyView = coded(HttpMethod.Put, "/api/v1/cloud/access", policy)

    // Waits (`waits.v1`, docs/waits.md).
    /**
     * What waits for the caller (or for [assignee], a member id: administrators), open ones by default. Newest first, [before] is the page cursor.
     * [resolver] `human` (the server's default), `time`, `event` or `all`: the waits the server resolves by itself are listed only when asked for.
     */
    suspend fun waits(assignee: String? = null, status: String = "open", before: String? = null, limit: Int = 50, session: String? = null, resolver: String? = null): WaitPageView {
        assignee?.let(::identifier); before?.let(::identifier); session?.let(::identifier)
        require(resolver == null || resolver in Waits.resolverFilters) { "Use human, time, event or all." }
        require(status in Waits.statuses || status == "all") { "Use open, resolved, cancelled or all." }
        require(limit in 1..100) { "Use a page size between 1 and 100." }
        return coded(HttpMethod.Get, "/api/v1/waits", null as Unit?) {
            url { assignee?.let { parameters.append("assignee", it) }; parameters.append("status", status); session?.let { parameters.append("session", it) }; resolver?.let { parameters.append("resolver", it) }; before?.let { parameters.append("before", it) }; parameters.append("limit", limit.toString()) }
        }
    }
    suspend fun wait(id: String): WaitView { identifier(id); return coded(HttpMethod.Get, "/api/v1/waits/$id", null as Unit?) }
    /** Asks a person for something; the same [idempotencyKey] returns the wait it created. */
    suspend fun createWait(input: WaitInput, idempotencyKey: String = Uuid.random().toString()): WaitView =
        coded(HttpMethod.Post, "/api/v1/waits", CreateWaitRequest(input)) { header(CloudHeaders.IDEMPOTENCY_KEY, idempotencyKey) }
    /** Answers a stored wait; `409 wait_closed` when someone answered or cancelled it first. */
    suspend fun answerWait(id: String, action: String, values: Map<String, JsonElement> = emptyMap()): WaitView {
        identifier(id); return coded(HttpMethod.Post, "/api/v1/waits/$id/answer", AnswerWaitRequest(action, values))
    }
    suspend fun cancelWait(id: String): WaitView { identifier(id); return coded(HttpMethod.Post, "/api/v1/waits/$id/cancel", null as Unit?) }

    // Session todo (`todos.v1`, docs/todos.md). [sessionId] is named by the session's owner; an execution credential names none.
    suspend fun sessionTodo(sessionId: String? = null): TodoSessionView {
        sessionId?.let(::identifier)
        return coded(HttpMethod.Get, "/api/v1/todos/session", null as Unit?) { url { sessionId?.let { parameters.append("sessionId", it) } } }
    }
    suspend fun createSessionTodo(request: CreateTodoRequest): TodoSessionView = coded(HttpMethod.Post, "/api/v1/todos/session", request)
    suspend fun addTodoItem(request: AddTodoItemRequest): TodoSessionView = coded(HttpMethod.Post, "/api/v1/todos/session/items", request)
    /** Puts an item in progress; the result carries the marker to put in the body of its pull request. */
    suspend fun startTodoItem(itemId: String, request: StartTodoItemRequest = StartTodoItemRequest()): StartTodoItemView {
        identifier(itemId); return coded(HttpMethod.Post, "/api/v1/todos/session/items/$itemId/start", request)
    }
    suspend fun noteTodoItem(itemId: String, request: NoteTodoItemRequest): TodoSessionView {
        identifier(itemId); return coded(HttpMethod.Post, "/api/v1/todos/session/items/$itemId/notes", request)
    }
    /** Reports what the checks of an item observed; `409 not_done` while any check has not passed. */
    suspend fun completeTodoItem(itemId: String, request: CompleteTodoItemRequest): TodoSessionView {
        identifier(itemId); return coded(HttpMethod.Post, "/api/v1/todos/session/items/$itemId/proof", request)
    }
    /** Binds a PR, a release, an artifact or a wait to an item; a link does not change once made (`409 already_linked`). */
    suspend fun linkTodoItem(itemId: String, request: LinkTodoItemRequest): TodoSessionView {
        identifier(itemId); return coded(HttpMethod.Post, "/api/v1/todos/session/items/$itemId/link", request)
    }
    /**
     * Relays one todo call received by the local proxy (`teamcode mcp todo`), with this client's credential: only
     * `/api/v1/todos/session` and the routes below it (items, stop, wake, context, hook-error; the proxy narrows each to its method), and a bounded answer.
     */
    suspend fun forwardTodo(method: HttpMethod, path: String, query: String, body: ByteArray, contentType: ContentType?, runId: String?): ArtifactRelayResponse {
        require(path == "/api/v1/todos/session" || path.startsWith("/api/v1/todos/session/")) { "Only the session todo is relayed." }
        return forwardApi(method, path, query, body, contentType, runId, emptyMap(), TODO_RELAY_LIMIT, WAIT_RELAYED_HEADERS)
    }
    /**
     * Relays one memory call received by the local proxy (`teamcode mcp memory`), with this client's credential: only `/api/v1/memory`
     * and the routes below it (index, search, entries; the proxy narrows each to its method), and a bounded answer.
     */
    suspend fun forwardMemory(method: HttpMethod, path: String, query: String, body: ByteArray, contentType: ContentType?, runId: String?): ArtifactRelayResponse {
        require(path == "/api/v1/memory" || path.startsWith("/api/v1/memory/")) { "Only the memory is relayed." }
        // Every call through this relay is an agent's, whoever's login it carries: the server proposes, never writes, the team's entries from it.
        return forwardApi(method, path, query, body, contentType, runId, mapOf(MemoryApi.ORIGIN_HEADER to MemoryApi.AGENT_ORIGIN), TODO_RELAY_LIMIT, WAIT_RELAYED_HEADERS)
    }
    /**
     * Relays one call of `teamcode mcp sessions` received by the local proxy, with this client's credential (one confined to the
     * session): only `/api/v1/cloud/sessions` and the routes below it, and `/api/v1/devices` (the proxy narrows each to its method
     * and query), the caller's [idempotencyKey], and a bounded answer.
     */
    suspend fun forwardSessions(method: HttpMethod, path: String, query: String, body: ByteArray, contentType: ContentType?, runId: String?, idempotencyKey: String?): ArtifactRelayResponse {
        require(path == "/api/v1/cloud/sessions" || path.startsWith("/api/v1/cloud/sessions/") || path == "/api/v1/devices") { "Only the session tools' routes are relayed." }
        require(idempotencyKey == null || IDEMPOTENCY_KEY_PATTERN.matches(idempotencyKey)) { "Invalid idempotency key." }
        return forwardApi(method, path, query, body, contentType, runId, listOfNotNull(idempotencyKey?.let { CloudHeaders.IDEMPOTENCY_KEY to it }).toMap(),
            TODO_RELAY_LIMIT, WAIT_RELAYED_HEADERS)
    }
    /** The reminder block of the session's todo (after a compaction, on resume); its text is null without an active list. */
    suspend fun todoContext(sessionId: String? = null): TodoContextView {
        sessionId?.let(::identifier)
        return coded(HttpMethod.Get, "/api/v1/todos/session/context", null as Unit?) { url { sessionId?.let { parameters.append("sessionId", it) } } }
    }
    /** One stop of the agent for the Stop hook (`teamcode cloud todo-stop`): what to run next, whether the stop passes, or the message to block with. */
    suspend fun todoStop(request: TodoStopRequest): TodoStopView = coded(HttpMethod.Post, "/api/v1/todos/session/stop", request)
    /** The Stop hook of a local run, holding the agent for a wait: the answers that arrived, and whether a wait is still open. */
    suspend fun todoWake(request: TodoWakeRequest): TodoWakeView = coded(HttpMethod.Post, "/api/v1/todos/session/wake", request)
    /** Records a failure of the Stop hook on the session's list. */
    suspend fun todoHookError(request: TodoHookErrorRequest): TodoSessionView = coded(HttpMethod.Post, "/api/v1/todos/session/hook-error", request)
    /** Clears the session's closed todo, as if it never had one; `409 todo_active` while it is not closed. */
    suspend fun resetTodo(request: ResetTodoRequest): TodoSessionView = coded(HttpMethod.Post, "/api/v1/todos/session/reset", request)
    /** Asks the session's owner to drop an item; nothing is deleted until they say yes. */
    suspend fun requestTodoDrop(itemId: String, request: DropTodoItemRequest): TodoSessionView {
        identifier(itemId); return coded(HttpMethod.Post, "/api/v1/todos/session/items/$itemId/drop", request)
    }

    // Workflows (`workflows.v1`, docs/workflows.md).
    suspend fun workflows(after: String? = null, limit: Int = 50): WorkflowPageView {
        after?.let(::identifier)
        require(limit in 1..100) { "Use a limit of 1 to 100." }
        return coded(HttpMethod.Get, "/api/v1/workflows", null as Unit?) {
            url { after?.let { parameters.append("after", it) }; parameters.append("limit", limit.toString()) }
        }
    }
    suspend fun workflow(id: String): WorkflowView { identifier(id); return coded(HttpMethod.Get, "/api/v1/workflows/$id", null as Unit?) }
    suspend fun createWorkflow(draft: WorkflowDraft): WorkflowView = coded(HttpMethod.Post, "/api/v1/workflows", SaveWorkflowRequest(draft))
    /** Saves a new version; `409 workflow_conflict` when [expectedVersion] is no longer the current one. */
    suspend fun updateWorkflow(id: String, draft: WorkflowDraft, expectedVersion: Int? = null): WorkflowView {
        identifier(id); return coded(HttpMethod.Put, "/api/v1/workflows/$id", SaveWorkflowRequest(draft, expectedVersion))
    }
    /** Deletes a definition and returns it; runs already started keep the version they run. */
    suspend fun deleteWorkflow(id: String): WorkflowView { identifier(id); return coded(HttpMethod.Delete, "/api/v1/workflows/$id", null as Unit?) }
    /** Starts a run; the same [idempotencyKey] returns the run it created. */
    suspend fun startWorkflowRun(id: String, request: StartWorkflowRunRequest = StartWorkflowRunRequest(), idempotencyKey: String = Uuid.random().toString()): WorkflowRunView {
        identifier(id); return coded(HttpMethod.Post, "/api/v1/workflows/$id/runs", request) { header(CloudHeaders.IDEMPOTENCY_KEY, idempotencyKey) }
    }
    /** Runs, newest first; [workflow] and [status] (one of [Workflows.runStatuses]) filter, [before] is the page cursor, [all] asks for the whole team's (administrators). */
    suspend fun workflowRuns(workflow: String? = null, status: String? = null, before: String? = null, limit: Int = 50, all: Boolean = false): WorkflowRunPageView {
        workflow?.let(::identifier); before?.let(::identifier)
        require(status == null || status in Workflows.runStatuses) { "Use ${Workflows.runStatuses.joinToString(", ")}." }
        require(limit in 1..100) { "Use a limit of 1 to 100." }
        return coded(HttpMethod.Get, "/api/v1/workflows/runs", null as Unit?) {
            url { workflow?.let { parameters.append("workflow", it) }; status?.let { parameters.append("status", it) }; before?.let { parameters.append("before", it) }; parameters.append("limit", limit.toString()); if (all) parameters.append("all", "true") }
        }
    }
    suspend fun workflowRun(id: String): WorkflowRunView { identifier(id); return coded(HttpMethod.Get, "/api/v1/workflows/runs/$id", null as Unit?) }
    suspend fun cancelWorkflowRun(id: String): WorkflowRunView { identifier(id); return coded(HttpMethod.Post, "/api/v1/workflows/runs/$id/cancel", null as Unit?) }
    /** Hands in what the run's current agent node was asked for; refused (`400 invalid_deliverable`) when it does not match the node's deliverable. */
    suspend fun deliverWorkflowRun(id: String, output: JsonElement): WorkflowRunView {
        identifier(id); return coded(HttpMethod.Post, "/api/v1/workflows/runs/$id/deliver", DeliverRequest(output))
    }
    /**
     * Hands in what the agent step running in [sessionId] was asked for (the `deliver` tool of `teamcode mcp workflow`). The
     * run's starter names the session; an execution credential is confined to its own, whatever it names.
     */
    suspend fun deliverWorkflowSession(sessionId: String?, output: JsonElement): WorkflowRunView {
        sessionId?.let(::identifier); return coded(HttpMethod.Post, "/api/v1/workflows/session/deliver", DeliverSessionRequest(sessionId, output))
    }
    /**
     * Whether the agent of the step running in [sessionId] still has to deliver or ask a person (the Stop hook of a workflow
     * step). The run's starter names the session; an execution credential is confined to its own.
     */
    suspend fun pendingWorkflowSession(sessionId: String?): WorkflowSessionPendingView {
        sessionId?.let(::identifier)
        return coded(HttpMethod.Get, "/api/v1/workflows/session/pending", null as Unit?) { url { sessionId?.let { parameters.append("sessionId", it) } } }
    }
    /**
     * Whether this credential may deliver by session, asked without delivering: an empty body is refused as `400 invalid_body`
     * only after the credential is checked, so that answer means yes and `403 credential_scope` means no. Any other answer
     * (an older server without the route, an unreachable one) is no.
     */
    suspend fun mayDeliverWorkflowSession(): Boolean = try {
        coded<Unit, JsonObject>(HttpMethod.Post, "/api/v1/workflows/session/deliver", JsonObject(emptyMap())); false
    } catch (error: TeamCodeException) { error.statusCode == 400 && error.code == "invalid_body" }

    suspend fun workflowSettings(): WorkflowSettingsView = coded(HttpMethod.Get, "/api/v1/workflows/settings", null as Unit?)
    suspend fun updateWorkflowEditors(editors: WorkflowEditorsView): WorkflowSettingsView = coded(HttpMethod.Put, "/api/v1/workflows/settings", editors)

    // Automations (`automations.v1`, docs/automations.md).
    /** The caller's automations, or [owner]'s (a member id, or `all`: administrators). Newest first, [before] is the page cursor. */
    suspend fun automations(owner: String? = null, before: String? = null, limit: Int = 50): AutomationPageView {
        owner?.let { if (it != "all") identifier(it) }; before?.let(::identifier)
        require(limit in 1..100) { "Use a page size between 1 and 100." }
        return coded(HttpMethod.Get, "/api/v1/automations", null as Unit?) {
            url { owner?.let { parameters.append("owner", it) }; before?.let { parameters.append("before", it) }; parameters.append("limit", limit.toString()) }
        }
    }
    suspend fun automation(id: String): AutomationView { identifier(id); return coded(HttpMethod.Get, "/api/v1/automations/$id", null as Unit?) }
    /** Created disabled. A webhook automation's signing secret is in the result, once. */
    suspend fun createAutomation(input: AutomationInput): CreatedAutomationView = coded(HttpMethod.Post, "/api/v1/automations", CreateAutomationRequest(input))
    /** [version] is the one being replaced (`409 stale_version` otherwise). */
    suspend fun updateAutomation(id: String, version: Int, input: AutomationInput): AutomationView {
        identifier(id); return coded(HttpMethod.Put, "/api/v1/automations/$id", UpdateAutomationRequest(version, input))
    }
    /** Deletes the automation with its run history; the sessions it created stay the owner's. */
    suspend fun deleteAutomation(id: String) { identifier(id); coded<Unit, Unit>(HttpMethod.Delete, "/api/v1/automations/$id", null) }
    /** Arms it (owner only); a cron automation's next slot is computed from now. */
    suspend fun enableAutomation(id: String): AutomationView { identifier(id); return coded(HttpMethod.Post, "/api/v1/automations/$id/enable", null as Unit?) }
    /** Pauses it (the owner, or an administrator for any automation of the team). */
    suspend fun disableAutomation(id: String): AutomationView { identifier(id); return coded(HttpMethod.Post, "/api/v1/automations/$id/disable", null as Unit?) }
    /** A new webhook secret, shown once; the former one is still accepted for ten minutes. */
    suspend fun rotateAutomationSecret(id: String): CreatedAutomationView { identifier(id); return coded(HttpMethod.Post, "/api/v1/automations/$id/webhook/rotate-secret", null as Unit?) }
    /**
     * A real test run of the saved definition, with the owner's quota, tools and account like a real run (`202`).
     * [payload] is required for a webhook automation and refused for a cron one. The same [idempotencyKey] replays the run.
     */
    suspend fun runAutomation(id: String, payload: JsonObject? = null, idempotencyKey: String = Uuid.random().toString()): AutomationRunView {
        identifier(id); require(CloudHeaders.idempotencyKey.matches(idempotencyKey)) { "Invalid idempotency key." }
        return coded(HttpMethod.Post, "/api/v1/automations/$id/run", RunAutomationRequest(payload, dryRun = false)) { header(CloudHeaders.IDEMPOTENCY_KEY, idempotencyKey) }
    }
    /** The prompt a test with [payload] would send, its variables and problems, without a run or a session. */
    suspend fun previewAutomationRun(id: String, payload: JsonObject? = null): AutomationPreviewView {
        identifier(id); return coded(HttpMethod.Post, "/api/v1/automations/$id/run", RunAutomationRequest(payload, dryRun = true))
    }
    /** Checks and renders an unsaved definition (the editor's preview), with the next cron slots. */
    suspend fun previewAutomation(input: AutomationInput, payload: JsonObject? = null): AutomationPreviewView =
        coded(HttpMethod.Post, "/api/v1/automations/preview", PreviewAutomationRequest(input, payload))
    /** The run history, newest first; [sources] and [statuses] filter it (empty: all). */
    suspend fun automationRuns(id: String, before: String? = null, limit: Int = 50, sources: List<String> = emptyList(), statuses: List<String> = emptyList()): AutomationRunPageView {
        identifier(id); before?.let(::identifier)
        require(limit in 1..100) { "Use a page size between 1 and 100." }
        return coded(HttpMethod.Get, "/api/v1/automations/$id/runs", null as Unit?) {
            url {
                before?.let { parameters.append("before", it) }; parameters.append("limit", limit.toString())
                sources.forEach { parameters.append("source", it) }; statuses.forEach { parameters.append("status", it) }
            }
        }
    }
    suspend fun automationRun(id: String, runId: String): AutomationRunView {
        identifier(id); identifier(runId); return coded(HttpMethod.Get, "/api/v1/automations/$id/runs/$runId", null as Unit?)
    }
    /** Withdraws a waiting run, or pauses the session of a working one. */
    suspend fun cancelAutomationRun(id: String, runId: String): AutomationRunView {
        identifier(id); identifier(runId); return coded(HttpMethod.Post, "/api/v1/automations/$id/runs/$runId/cancel", null as Unit?)
    }

    // Ownership transfers (`cloud.transfer.v1`).
    /** Retrying with the same [idempotencyKey] replays the first transfer instead of creating another. */
    suspend fun transferCloudSession(id: String, input: CreateCloudTransferRequest, idempotencyKey: String = Uuid.random().toString(), onBehalfOf: String? = null): CloudTransferView {
        identifier(id); identifier(input.toMemberId); onBehalfOf?.let(::identifier)
        require(CloudHeaders.idempotencyKey.matches(idempotencyKey)) { "Invalid idempotency key." }
        return coded(HttpMethod.Post, "/api/v1/cloud/sessions/$id/transfer", input) {
            header(CloudHeaders.IDEMPOTENCY_KEY, idempotencyKey)
            onBehalfOf?.let { header(CloudHeaders.ON_BEHALF_OF, it) }
        }
    }
    /** The members a session can be given to, for a picker (`cloud.transfer.recipients.v1`). */
    suspend fun cloudTransferRecipients(): List<CloudTransferRecipientView> =
        coded<CloudTransferRecipientsView, Unit>(HttpMethod.Get, "/api/v1/cloud/transfer-recipients", null).recipients
    /** [direction] is `incoming`, `outgoing` or null for both; [team] lists every team transfer (administrators). */
    suspend fun cloudTransfers(direction: String? = null, team: Boolean = false, states: List<String> = emptyList(), session: String? = null, before: String? = null, limit: Int = 50): CloudTransferPageView {
        session?.let(::identifier); before?.let(::identifier)
        return coded(HttpMethod.Get, "/api/v1/cloud/transfers", null as Unit?) {
            url {
                direction?.let { parameters.append("direction", it) }
                if (team) parameters.append("scope", "team")
                states.forEach { parameters.append("state", it) }
                session?.let { parameters.append("session", it) }
                before?.let { parameters.append("before", it) }
                parameters.append("limit", limit.toString())
            }
        }
    }
    suspend fun cloudTransfer(id: String): CloudTransferView { identifier(id); return coded(HttpMethod.Get, "/api/v1/cloud/transfers/$id", null as Unit?) }
    suspend fun acceptCloudTransfer(id: String, resume: Boolean? = null, onBehalfOf: String? = null): CloudTransferView =
        transferDecision(id, "accept", AcceptCloudTransferRequest(resume), onBehalfOf)
    suspend fun declineCloudTransfer(id: String, onBehalfOf: String? = null): CloudTransferView = transferDecision<Unit>(id, "decline", null, onBehalfOf)
    suspend fun cancelCloudTransfer(id: String, onBehalfOf: String? = null): CloudTransferView = transferDecision<Unit>(id, "cancel", null, onBehalfOf)
    private suspend inline fun <reified B> transferDecision(id: String, action: String, body: B?, onBehalfOf: String?): CloudTransferView {
        identifier(id); onBehalfOf?.let(::identifier)
        return coded(HttpMethod.Post, "/api/v1/cloud/transfers/$id/$action", body) { onBehalfOf?.let { header(CloudHeaders.ON_BEHALF_OF, it) } }
    }
    /** Agent side of the runner channel; construct the client with the pod's projected token. */
    suspend fun runnerAgent(input: RunnerAgentRequest): RunnerAgentView = coded(HttpMethod.Post, "/api/v1/cloud/runner/agent", input)
    suspend fun runnerEvents(input: RunnerEventsRequest): RunnerEventsAckView = coded(HttpMethod.Post, "/api/v1/cloud/runner/events", input)
    suspend fun runnerInputs(input: RunnerInputsRequest): RunnerInputsView =
        coded(HttpMethod.Post, "/api/v1/cloud/runner/inputs", input) { timeout { requestTimeoutMillis = input.waitMillis + 30_000 } }
    suspend fun runnerAcknowledge(input: RunnerInputAckRequest) { coded<Unit, RunnerInputAckRequest>(HttpMethod.Post, "/api/v1/cloud/runner/inputs/ack", input) }
    /**
     * Streams the bytes of a message file delivered to this execution (`cloud.files.v1`) to [receive], chunk by chunk,
     * never more than [maxBytes]; the caller checks the size and SHA-256 the input announced. Nothing is buffered whole.
     */
    suspend fun runnerFile(teamId: String, sessionId: String, epoch: Int, fileId: String, maxBytes: Long, receive: (ByteArray, Int) -> Unit) {
        identifier(fileId)
        http.prepareGet("$origin/api/v1/cloud/runner/files/$fileId") {
            authenticate()
            parameter("teamId", teamId); parameter("sessionId", sessionId); parameter("epoch", epoch)
            timeout { requestTimeoutMillis = RUNNER_FILE_TIMEOUT_MILLIS }
        }.execute { response ->
            if (!response.status.isSuccess()) throw failure(response)
            val body = response.bodyAsChannel()
            val chunk = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val count = body.readAvailable(chunk, 0, chunk.size)
                if (count < 0) break
                total += count
                if (total > maxBytes) throw TeamCodeException(502, "The file is larger than announced.", "file_too_large")
                if (count > 0) receive(chunk, count)
            }
        }
    }
    /** A `tcex_` inference credential for this execution; keep it in memory only. */
    suspend fun runnerInference(input: RunnerInferenceRequest): RunnerInferenceCredentialView = coded(HttpMethod.Post, "/api/v1/cloud/runner/inference", input)
    /**
     * The confined credential of a remote session's host for its loopback relays (`cloud.remote.session-credential.v1`): the
     * session's own waits (never answering), workflow step and artifacts. Keep it in memory only.
     */
    suspend fun runnerSessionCredential(input: RunnerInferenceRequest): RunnerInferenceCredentialView = coded(HttpMethod.Post, "/api/v1/cloud/runner/session-credential", input)
    /** The execution owner's current GitHub token (`status` `linked`), or why there is none; keep it in memory only. */
    suspend fun runnerGitHub(input: RunnerGitHubRequest): RunnerGitHubView = coded(HttpMethod.Post, "/api/v1/cloud/runner/github", input)
    /** The execution owner's current environment variables (`cloud.variables.v1`); keep them in memory only. */
    suspend fun runnerVariables(input: RunnerVariablesRequest): EnvironmentVariablesView = coded(HttpMethod.Post, "/api/v1/cloud/runner/variables", input)

    /** Failures carry the server's error code (for example `cloud_permission_denied`), never its message. */
    private suspend inline fun <reified R, reified B> coded(method: HttpMethod, path: String, body: B?, crossinline configure: HttpRequestBuilder.() -> Unit = {}): R {
        val response = http.request("$origin$path") {
            this.method = method; authenticate(); timeout { requestTimeoutMillis = 30_000 }
            if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
            configure()
        }
        if (!response.status.isSuccess()) throw failure(response)
        return if (R::class == Unit::class) Unit as R else response.body()
    }
    /**
     * The failure of a non-success response, with only safe, validated fields: the API error `type` (never its
     * message or the raw body, which a proxy or provider may fill with secrets), `Retry-After` in seconds and a
     * proxy-assigned request id. For `422 recipient_ineligible`, the problem codes the message names, each checked
     * against the same alphabet as the code (the rest of the message is dropped).
     */
    private suspend fun failure(response: HttpResponse): TeamCodeException {
        val error = try {
            // Bounded: an error envelope is small, and a proxy's large or slow body must not be buffered whole.
            val bytes = response.bodyAsChannel().readRemaining(MAX_ERROR_BODY + 1L).readByteArray()
            if (bytes.size > MAX_ERROR_BODY) null
            else Serialization.json.decodeFromString(ApiError.serializer(), bytes.decodeToString()).error.takeIf { ERROR_CODE.matches(it.type) }
        } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
        val problems = if (error?.type == RECIPIENT_INELIGIBLE) problemCodes(error.message) else emptyList()
        return failure(response, error?.type, problems)
    }

    /** The failure of [response] whose body was already read for its [code]. */
    private fun failure(response: HttpResponse, code: String?, problems: List<String> = emptyList()): TeamCodeException {
        return TeamCodeException(response.status.value, "TeamCode returned HTTP ${response.status.value}.", code,
            retryAfterSeconds(response.headers[HttpHeaders.RetryAfter]),
            REQUEST_ID_HEADERS.flatMap { response.headers.getAll(it).orEmpty() }.firstOrNull { REQUEST_ID.matches(it) }, problems)
    }

    /** `The recipient cannot own this session: profile_unassigned, recipient_no_quota.`: the codes after the colon, nothing else. */
    private fun problemCodes(message: String): List<String> {
        val list = message.substringAfterLast(": ", "").removeSuffix(".")
        return list.split(", ").filter { ERROR_CODE.matches(it) }.distinct().take(MAX_PROBLEMS)
    }

    private suspend inline fun <reified R> request(path: String, method: HttpMethod, timeoutMillis: Long = 10_000): R {
        val response = http.request("$origin$path") { this.method = method; authenticate(); timeout { requestTimeoutMillis = timeoutMillis } }
        checkResponse(response)
        return response.body()
    }
    private suspend inline fun <reified R, reified B> request(path: String, method: HttpMethod, body: B): R {
        val response = http.request("$origin$path") { this.method = method; contentType(ContentType.Application.Json); setBody(body); authenticate(); timeout { requestTimeoutMillis = 30_000 } }
        checkResponse(response)
        return response.body()
    }

    /** The skills the signed-in member is currently allowed to install: name, approved version and digest. */
    suspend fun skillManifest(): SkillManifestView = request("/api/v1/skill-delivery", HttpMethod.Get)

    /** The files of one effective skill version; fails with `404` once it is no longer the approved version. */
    suspend fun skillArtifact(name: String, version: String): SkillArtifactView {
        require(SKILL_NAME.matches(name) && SKILL_VERSION.matches(version)) { "Invalid skill name or version." }
        return request("/api/v1/skill-delivery/$name/$version", HttpMethod.Get)
    }

    /** The signed-in member's own skills. Only the owner sees or receives them; interactive login only. */
    suspend fun personalSkills(): List<SkillView> = request("/api/v1/me/skills", HttpMethod.Get)

    /** Publishes a version of one of the member's own skills (created by its first publication); `pin` approves it for the member. */
    suspend fun publishPersonalSkill(name: String, version: String, files: List<SkillFileUpload>, pin: Boolean = false): PublishSkillVersionResponse {
        require(SKILL_NAME.matches(name) && name.length <= 64 && SKILL_VERSION.matches(version)) { "Invalid skill name or version." }
        return request("/api/v1/me/skills/$name/versions", HttpMethod.Post, PublishSkillVersionRequest(version, files, pin))
    }

    suspend fun pinPersonalSkill(name: String, version: String): SkillView {
        require(SKILL_NAME.matches(name) && name.length <= 64 && SKILL_VERSION.matches(version)) { "Invalid skill name or version." }
        return request("/api/v1/me/skills/$name/pin", HttpMethod.Put, PinSkillRequest(version))
    }

    suspend fun unpinPersonalSkill(name: String): SkillView {
        require(SKILL_NAME.matches(name) && name.length <= 64) { "Invalid skill name." }
        return request("/api/v1/me/skills/$name/pin", HttpMethod.Delete)
    }

    /** Stops delivering a personal skill; its versions are kept and [restorePersonalSkill] brings it back unpinned. */
    suspend fun retirePersonalSkill(name: String): SkillView {
        require(SKILL_NAME.matches(name) && name.length <= 64) { "Invalid skill name." }
        return request("/api/v1/me/skills/$name", HttpMethod.Delete)
    }

    suspend fun restorePersonalSkill(name: String): SkillView {
        require(SKILL_NAME.matches(name) && name.length <= 64) { "Invalid skill name." }
        return request("/api/v1/me/skills/$name/restore", HttpMethod.Post)
    }

    /** Administrator: makes a reviewed personal skill a team skill; nothing is pinned or delivered until the administrator pins it. */
    suspend fun promoteSkill(name: String): SkillView {
        require(SKILL_NAME.matches(name) && name.length <= 64) { "Invalid skill name." }
        return request("/api/v1/skills/$name/promote", HttpMethod.Post)
    }

    /** The team hooks the signed-in member is currently allowed to install: name, approved version, digest and definition. */
    suspend fun hookManifest(): HookManifestView = request("/api/v1/hook-delivery", HttpMethod.Get)

    /** The files of one effective hook version; fails with `404` once it is no longer the approved version. */
    suspend fun hookArtifact(name: String, version: String): HookArtifactView {
        require(SKILL_NAME.matches(name) && name.length <= 64 && SKILL_VERSION.matches(version)) { "Invalid hook name or version." }
        return request("/api/v1/hook-delivery/$name/$version", HttpMethod.Get)
    }

    /** The memory index: the team's entries and the caller's own personal ones, newest first, never the content. `after` is the previous page's `next`. */
    suspend fun memoryIndex(scope: String? = null, tags: List<String> = emptyList(), after: String? = null, limit: Int? = null): MemoryIndexView {
        val query = listOfNotNull(scope?.let { "scope=${it.encodeURLParameter()}" }, tags.takeIf { it.isNotEmpty() }?.let { "tags=${it.joinToString(",").encodeURLParameter()}" },
            after?.let { "after=${it.encodeURLParameter()}" }, limit?.let { "limit=$it" })
        return request("/api/v1/memory/index" + if (query.isEmpty()) "" else "?" + query.joinToString("&"), HttpMethod.Get)
    }

    /** Entries whose title, summary or tags contain every word of [query]. */
    suspend fun searchMemory(query: String, tags: List<String> = emptyList(), limit: Int? = null): MemorySearchView {
        val parts = listOfNotNull("q=${query.encodeURLParameter()}", tags.takeIf { it.isNotEmpty() }?.let { "tags=${it.joinToString(",").encodeURLParameter()}" }, limit?.let { "limit=$it" })
        return request("/api/v1/memory/search?" + parts.joinToString("&"), HttpMethod.Get)
    }

    suspend fun readMemory(id: String): MemoryEntryView { identifier(id); return request("/api/v1/memory/$id", HttpMethod.Get) }
    suspend fun createMemory(request: CreateMemoryRequest): MemoryEntryView = request("/api/v1/memory", HttpMethod.Post, request)
    suspend fun updateMemory(id: String, request: UpdateMemoryRequest): MemoryEntryView { identifier(id); return request("/api/v1/memory/$id", HttpMethod.Patch, request) }
    /** Administrator: the curation setting and what the last run did. */
    suspend fun memoryCuration(): MemoryCurationView = request("/api/v1/memory/curation", HttpMethod.Get)
    suspend fun setMemoryCuration(enabled: Boolean): MemoryCurationView = request("/api/v1/memory/curation", HttpMethod.Put, SetMemoryCurationRequest(enabled))
    /** Pairs curation left to the caller: their own personal ones, and the team's for an administrator. */
    suspend fun memoryReviews(): MemoryReviewsView = request("/api/v1/memory/reviews", HttpMethod.Get)
    suspend fun resolveMemoryReview(id: String, apply: Boolean): MemoryReviewView { identifier(id); return request("/api/v1/memory/reviews/$id/" + if (apply) "apply" else "dismiss", HttpMethod.Post) }
    suspend fun supersededMemory(): SupersededMemoriesView = request("/api/v1/memory/superseded", HttpMethod.Get)
    suspend fun restoreMemory(id: String): MemoryEntryView { identifier(id); return request("/api/v1/memory/$id/restore", HttpMethod.Post) }
    suspend fun forgetMemory(id: String) { identifier(id); request<Unit>("/api/v1/memory/$id", HttpMethod.Delete) }

    /** The signed-in member's own environment values and remote MCP servers, assigned to them alone. Interactive login only. */
    suspend fun personalVariants(): List<VariantView> = request("/api/v1/me/variants", HttpMethod.Get)

    /** Creates a personal variant (an `ENV` value or an HTTPS `MCP` server, `SHARED` binding) and assigns it to the caller. */
    suspend fun createPersonalVariant(request: CreateVariantRequest): VariantView = request("/api/v1/me/variants", HttpMethod.Post, request)

    suspend fun updatePersonalVariant(id: String, request: UpdateVariantRequest): VariantView {
        identifier(id); return request("/api/v1/me/variants/$id", HttpMethod.Patch, request)
    }

    suspend fun deletePersonalVariant(id: String) { identifier(id); request<Unit>("/api/v1/me/variants/$id", HttpMethod.Delete) }

    /** Administrator: members' personal variants, for review before a promotion. */
    suspend fun memberPersonalVariants(): List<VariantView> = request("/api/v1/variants/personal", HttpMethod.Get)

    /** Administrator: makes a reviewed personal variant a team variant. */
    suspend fun promoteVariant(id: String): VariantView { identifier(id); return request("/api/v1/variants/$id/promote", HttpMethod.Post) }

    /** MCP servers currently assigned to the signed-in member; each has its own gateway endpoint. */
    suspend fun mcpServers(): List<McpServerView> = request("/api/v1/mcp/servers", HttpMethod.Get)

    /** The signed-in member's environment variables, with values (`team.environment.v1`); never log or persist them. */
    suspend fun environmentVariables(): EnvironmentVariablesView = request("/api/v1/environment", HttpMethod.Get)

    /**
     * Relays one MCP JSON-RPC message to the gateway endpoint of an assigned [server] and returns the gateway's status
     * and bounded JSON body unchanged, including JSON-RPC errors, so the agent sees what the gateway decided.
     */
    suspend fun forwardMcp(server: String, body: ByteArray, protocolVersion: String? = null): McpRelayResponse {
        require(MCP_SERVER_NAME.matches(server)) { "Invalid MCP server name." }
        return http.preparePost("$origin/mcp/$server") {
            contentType(ContentType.Application.Json)
            accept(ContentType.Application.Json)
            protocolVersion?.let { header("MCP-Protocol-Version", it) }
            authenticate()
            // The gateway bounds every upstream call; this only stops a stalled connection.
            timeout { requestTimeoutMillis = 15 * 60_000 }
            setBody(body)
        }.execute { response ->
            // Streamed and bounded: the response is never buffered whole before the size check.
            val bytes = response.bodyAsChannel().readRemaining(MCP_RESPONSE_LIMIT + 1L).readByteArray()
            if (bytes.size > MCP_RESPONSE_LIMIT) throw TeamCodeException(502, "The MCP gateway response exceeds the limit.")
            McpRelayResponse(response.status.value, bytes)
        }
    }

    /** The body must be consumed inside [receive]; no full response is buffered by this SDK. */
    suspend fun forwardMessages(
        body: ByteArray,
        headers: Map<String, String> = emptyMap(),
        receive: suspend (HttpResponse) -> Unit,
    ) = forwardInference("/v1/messages", body, headers, receive)

    suspend fun forwardInference(path: String, body: ByteArray, headers: Map<String, String> = emptyMap(), receive: suspend (HttpResponse) -> Unit) {
        require(path in setOf("/v1/messages", "/v1/responses")) { "Unsupported inference path." }
        check(!inferenceClosed.isCompleted) { "The TeamCode client is closed." }
        val requestId = Uuid.random().toString()
        // Capture once: a config change must not send cancellation with another identity.
        val credential = token()?.takeIf { it.isNotBlank() }
        var consumed = false
        // Curl/WinHTTP can retain a pre-header request after coroutine cancellation. An
        // independently owned engine lets us close that transport without cancelling peers.
        // Management keeps its shared connection pool; inference engines live for one call.
        try {
            createHttpClient(configureHttpClient).use { inference ->
                lateinit var requestJob: Job
                val statement = inference.preparePost("$origin$path") {
                    requestJob = executionContext
                    contentType(ContentType.Application.Json)
                    for ((name, value) in headers) {
                        require(name.lowercase() in FORWARDED_HEADERS) { "Unsupported inference header." }
                        header(name, value)
                    }
                    header("x-teamcode-client-request-id", requestId)
                    credential?.let { bearerAuth(it) }
                    setBody(body)
                }
                coroutineScope {
                    val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            inferenceClosed.await()
                            this@coroutineScope.cancel(CancellationException("The TeamCode client is closed."))
                        }
                        finally { requestJob.cancel(); inference.close() }
                    }
                    try { statement.execute { response -> receive(response); consumed = true } }
                    finally { cancellation.cancel() }
                }
            }
        } catch (error: CancellationException) {
            // Native engines may finish execute() before cancellation is rethrown by
            // coroutineScope itself. Catch outside the entire owned transport lifetime.
            if (!consumed) cancelInference(requestId, credential)
            throw error
        } catch (error: Exception) {
            // Some engines report an I/O failure while their caller is already cancelled.
            if (!consumed && !currentCoroutineContext().isActive) cancelInference(requestId, credential)
            throw error
        }
    }

    /** Best effort, independently owned control transport survives SDK/inference shutdown. */
    private suspend fun cancelInference(requestId: String, credential: String?) = withContext(NonCancellable) {
        withTimeoutOrNull(2_500) {
            createHttpClient(configureHttpClient).use { control ->
                repeat(2) { attempt ->
                    try {
                        val response = control.post("$origin/api/v1/requests/$requestId/cancel") {
                            credential?.let { bearerAuth(it) }
                            timeout { connectTimeoutMillis = 750; socketTimeoutMillis = 750; requestTimeoutMillis = 1_000 }
                        }
                        if (response.status.value < 500) return@withTimeoutOrNull
                    } catch (error: TimeoutCancellationException) {
                        currentCoroutineContext().ensureActive()
                    } catch (error: CancellationException) { throw error }
                    catch (_: Exception) { /* Retry only the idempotent cancellation control call. */ }
                    if (attempt == 0) delay(100)
                }
            }
        }
        Unit
    }

    private suspend fun HttpRequestBuilder.authenticate() {
        token()?.takeIf { it.isNotBlank() }?.let { bearerAuth(it) }
    }

    private suspend fun checkResponse(response: HttpResponse) {
        if (!response.status.isSuccess()) {
            throw failure(response)
        }
    }

    override fun close() { inferenceClosed.complete(Unit); http.close() }

    companion object {
        val FORWARDED_HEADERS: Set<String> = me.nathanfallet.teamcode.api.InferenceHeaders.names
        /**
         * The [TeamCodeException.code] of a stream event this client cannot read (undecodable or over the size bound).
         * Reconnecting replays the same event, so a caller stops (or updates) instead of retrying forever.
         */
        const val MALFORMED_EVENT = "malformed_event"
        /** The [TeamCodeException.code] of an upload whose stored SHA-256 or size differs from the bytes sent (status `0`). */
        const val FILE_INTEGRITY_FAILED = "file_integrity_failed"
        /** Attempts of [uploadCloudFile] by default, the first included. */
        const val UPLOAD_ATTEMPTS = 5
        private const val UPLOAD_CHUNK_BYTES = 64L * 1024
        /** 100 MiB, the largest file a team may allow, over a slow link. */
        private const val UPLOAD_TIMEOUT_MILLIS = 15 * 60_000L
        // The server validates the names; this only keeps what would break the comma-separated query out.
        private val TEAM_EVENT_TYPE = Regex("[A-Za-z0-9_.:-]{1,128}")
        private const val MAX_TEAM_EVENT_TYPES = 64
        private val ERROR_CODE = Regex("[a-z_]{1,64}")
        /** `422`: the recipient of a transfer fails checks; the problem codes are kept ([TeamCodeException.problems]). */
        const val RECIPIENT_INELIGIBLE = "recipient_ineligible"
        private const val MAX_PROBLEMS = 16
        private const val MAX_ERROR_BODY = 16 * 1024
        /** A 100 MiB file over a slow link; the server streams it as it reads it. */
        private const val RUNNER_FILE_TIMEOUT_MILLIS = 10 * 60_000L
        /** A conflict carries the live manifest: up to 511 files. */
        private const val MAX_ARTIFACT_DETAIL = 1024 * 1024
        private const val ARTIFACT_RELAY_LIMIT = 16 * 1024 * 1024 + 64 * 1024
        private val ARTIFACT_RELAYED_HEADERS = listOf(HttpHeaders.RetryAfter, HttpHeaders.ContentDisposition, "X-TeamCode-Sha256", "x-teamcode-error", "x-teamcode-request-id")
        /** A page of waits: up to 100 stored waits of at most 256 KiB each, plus the sessions' permission requests. */
        private const val WAIT_RELAY_LIMIT = 32 * 1024 * 1024
        private const val WORKFLOW_RELAY_LIMIT = 1024 * 1024
        /** A todo with 50 items of 4 000 characters and their notes. */
        private const val TODO_RELAY_LIMIT = 1024 * 1024
        private val WAIT_RELAYED_HEADERS = listOf(HttpHeaders.RetryAfter, CloudHeaders.IDEMPOTENCY_REPLAYED, "x-teamcode-error", "x-teamcode-request-id")
        /** As the server accepts it (`WaitService`): 1 to 128 letters, digits or `. _ : -`. */
        private val IDEMPOTENCY_KEY_PATTERN = Regex("[A-Za-z0-9._:-]{1,128}")
        private val REQUEST_ID = Regex("[A-Za-z0-9._:-]{1,128}")
        private val REQUEST_ID_HEADERS = listOf("X-Request-Id", "X-Correlation-Id", "CF-Ray")
        /** MCP variant target names, which are also the last segment of the gateway's `/mcp/<server>` endpoints. */
        val MCP_SERVER_NAME = Regex("[a-z0-9][a-z0-9._-]{0,63}")
        val SKILL_NAME = Regex("[a-z0-9]+(-[a-z0-9]+)*")
        val SKILL_VERSION = Regex("[0-9A-Za-z][0-9A-Za-z.+_-]{0,63}")
        private const val MCP_RESPONSE_LIMIT = 65 * 1024 * 1024 // The largest gateway response limit plus its JSON-RPC envelope.
    }
}

/**
 * A refused or failed TeamCode call. [code] is the API error `type` when the server sent one, [retryAfterSeconds] the
 * `Retry-After` delay and [requestId] a request id set by the server or a proxy; all are validated and safe to print.
 */
class TeamCodeException(
    val statusCode: Int,
    message: String,
    val code: String? = null,
    val retryAfterSeconds: Long? = null,
    val requestId: String? = null,
    /** For [TeamCodeClient.RECIPIENT_INELIGIBLE]: every check the recipient failed (`profile_unassigned`, ...). */
    val problems: List<String> = emptyList(),
) : Exception(message)

/** `409 artifact_conflict`: the artifact changed; [current] is the live version to merge before publishing again. */
class ArtifactConflictException(val current: ArtifactVersionView?) : Exception("The artifact changed: version ${current?.number ?: 0} is live.")
/** `422 artifact_secret_detected`: the file [sha256] holds a credential of [kind]; the value is never returned. */
class ArtifactSecretException(val sha256: String, val kind: String) : Exception("A file holds a credential ($kind).")

/** `Retry-After` as delta seconds; HTTP dates and malformed values are ignored. */
internal fun retryAfterSeconds(value: String?): Long? = value?.trim()?.takeIf { it.length in 1..7 && it.all { c -> c in '0'..'9' } }?.toLong()

/** How a followed event stream ended without a network failure. */
enum class CloudStreamEnd { ENDED, DENIED }
/** A gateway MCP response relayed as is: HTTP status and JSON body (empty for an accepted notification). */
class McpRelayResponse(val status: Int, val body: ByteArray)
/** An artifact API answer relayed by the local proxy: status, content type, the few headers callers read, and the body. */
class ArtifactRelayResponse(val status: Int, val contentType: ContentType?, val headers: Map<String, String>, val body: ByteArray)

/** The answer to [TeamCodeClient.requestSessionStart]. */
sealed interface SessionStartResult {
    data class Started(val session: CloudSessionView) : SessionStartResult
    data class AwaitingApproval(val approval: CloudSessionApprovalView) : SessionStartResult
}
