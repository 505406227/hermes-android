package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.utf8Size
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import kotlin.coroutines.CoroutineContext

internal data class GroupChangeHint(
    val profile: String,
    val connectionGeneration: Long,
    val broadcastId: String?,
    val roomIds: Set<String>,
)

internal data class BtwCompleteSignal(
    val profile: String,
    val connectionGeneration: Long,
    val sessionId: String,
    val payload: JSONObject,
    val epoch: String? = null,
    val sequence: Long? = null,
)

internal data class BackgroundCompleteSignal(
    val profile: String,
    val connectionGeneration: Long,
    val sessionId: String,
    val payload: JSONObject,
    val epoch: String? = null,
    val sequence: Long? = null,
)

internal data class MoaEventSignal(
    val profile: String,
    val connectionGeneration: Long,
    val sessionId: String,
    val type: String,
    val payload: JSONObject,
)

internal data class MessageReactionSignal(
    val profile: String,
    val connectionGeneration: Long,
    val sessionId: String,
    val rowId: Long,
    val reactions: List<MessageReactionItem>,
    val role: String? = null,
)

internal class NativeGatewaySocket(
    private val rpcTimeoutMillis: Long,
    private val reverseRequests: NativeGatewayReverseRequests = NativeGatewayReverseRequests(),
    private val replayEpochs: NativeGatewayReplayEpochs = NativeGatewayReplayEpochs(),
    private val onDirectoryChanged: (NativeGatewaySocket, DirectoryHint) -> Unit = { _, _ -> },
    private val onUnused: (NativeGatewaySocket) -> Unit = {},
    internal val profile: String,
    internal val accountIdentity: String? = null,
    private val onGroupsChanged: (NativeGatewaySocket, GroupChangeHint) -> Unit = { _, _ -> },
    private val onBtwEvent: (NativeGatewaySocket, BtwCompleteSignal) -> Unit = { _, _ -> },
    internal val connectionGeneration: Long = 0L,
    private val onBackgroundEvent: (NativeGatewaySocket, BackgroundCompleteSignal) -> Unit = { _, _ -> },
    private val onMoaEvent: (NativeGatewaySocket, MoaEventSignal) -> Unit = { _, _ -> },
    private val onReactionEvent: (NativeGatewaySocket, MessageReactionSignal) -> Unit = { _, _ -> },
    private val onModelCatalogChanged: (NativeGatewaySocket) -> Unit = {},
    internal val onDevice: Boolean = false,
    private val deviceEndpoint: PhoneEndpoint? = null,
    private val stoppedPhoneWork: StoppedPhoneWork = StoppedPhoneWork(),
    private val serverRequestRouter: ServerRequestRouter? = null,
    private val services: ServiceAvailability? = null,
    private val isProbe: Boolean = false,
) : WebSocketListener() {
    private val lock = Any()
    private var connectionCheck: ServiceObservation? = null
    internal val hello = NativeHello(accountIdentity, profile)
    private var supportsActivity = false
    private var currentReader: MobileReader? = null

    @Volatile private var supportsSessionIdentity = false
    private val ready = CompletableDeferred<Unit>()
    private val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val subscriptionRpc = Mutex()

    // Several sessions share OkHttp's bounded outgoing queue. Submit one large attachment at a time.
    private val uploadRpc = Mutex()
    private val handles = LinkedHashSet<NativeGatewayConnection>()
    private val workspaceHandles = mutableMapOf<NativeGatewayConnection, NativeWorkspaceAccess>()
    private val sessions = mutableMapOf<String, SessionRoute>()
    private val pending = mutableMapOf<Long, PendingRpc>()
    private val reverseOwners = mutableMapOf<String, NativeGatewayConnection>()
    private val deliveredReverse = mutableMapOf<String, NativeGatewayConnection>()
    private val seenGroupBroadcasts = LinkedHashSet<String>()
    private val seenPhonePluginRequests = LinkedHashSet<String>()
    private val pendingPhonePluginRequests = mutableMapOf<String, PhoneBridge>()
    private var watchingReminders = false
    private var attaching: Binding? = null
    private val interactive = mutableMapOf<String, InteractiveOwner>()
    private var desktopKey: String? = null
    private var install: DesktopInstall? = null
    private var socket: WebSocket? = null
    private var readyEvent: JSONObject? = null
    private var nextId = 0L

    @Volatile private var failure: ApiException? = null

    @Volatile private var consumers = 0

    val isClosed: Boolean get() = failure != null
    val capabilities: NativeGatewayCapabilities
        get() =
            synchronized(lock) {
                val payload = readyEvent?.optJSONObject("payload")
                NativeGatewayCapabilities(payload?.opt("change_events") == true, payload?.opt("heartbeat") == true)
            }

    private data class SessionRoute(
        val epoch: String,
        val subscriptionId: String,
        var execution: NativeAdmission?,
        var sequence: Long,
        val retiredEpochs: List<String> = emptyList(),
        var replayGap: Boolean = false,
        val suggestions: SuggestionTrack = SuggestionTrack(),
        var inputSeen: Boolean = false,
        var executionInput: String? = null,
    )

    private class InteractiveOwner(
        val router: ServerRequestRouter,
        val id: Any,
        val method: String,
        val session: String?,
        val handle: NativeGatewayConnection?,
        val valid: () -> Boolean,
    )

    // An app-level install prompt belongs to the physical caller, not a foreground chat.
    private class DesktopInstall(
        val rpcId: Long,
        var target: String?,
        val retained: () -> Boolean,
    ) {
        var accepted = false
        var waiting: ScopedFrame? = null
        var prompt: InteractiveOwner? = null
    }

    private class Binding(
        val handle: NativeGatewayConnection,
        val requested: String?,
    ) {
        val frames = ArrayDeque<ScopedFrame>()
        val overflowed = HashSet<String>()
        var overflowedAll = false

        fun record(frame: ScopedFrame): ScopedFrame? {
            var evicted: ScopedFrame? = null
            if (frames.size == 512) {
                val removed = frames.removeFirst()
                if (removed.reverse && !removed.reverseSettled) evicted = removed
                if (overflowed.size < 64) overflowed.add(removed.sessionId) else overflowedAll = true
            }
            frames.addLast(frame)
            return evicted
        }
    }

    private data class ScopedFrame(
        val sessionId: String,
        val frame: JSONObject,
        val reverse: Boolean = false,
        val execution: NativeAdmission? = null,
        val pendingSidebandSignal: Boolean = false,
        var reverseSettled: Boolean = false,
        val interactiveReceivedAt: Long? = null,
        val retainedGrant: (() -> Boolean)? = null,
    )

    private data class PendingRpc(
        val handle: NativeGatewayConnection?,
        val method: String,
        val sessionId: String?,
        val response: CompletableDeferred<JSONObject>,
        val binding: Binding?,
        @Volatile var retryAfterMs: Long? = null,
        val onStepUpVerification: ((JSONObject) -> Unit)? = null,
        val receiptBoundary: NativeReceiptBoundary? = null,
    )

    private val deviceMutex = Mutex()

    @Volatile private var deviceRequests = false

    @Volatile private var bridge: PhoneBridge? = null

    @Volatile private var activePhoneAccess: PhoneBridgeAccess? = null

    @Volatile private var lastDeclaration: String? = null

    @Volatile private var lastDeclarationConnections: Boolean = false

    @Volatile private var protocol: PhoneProtocol? = null

    internal fun executionScope(sid: String): PhoneCallScope? =
        synchronized(lock) {
            val route = sessions[sid] ?: return null
            if (failure != null || route.replayGap || controller(sid, route.epoch) == null) return null
            val execution = route.execution ?: return null
            if (stoppedPhoneWork.blocks(accountIdentity, RunningTarget(profile, sid, route.epoch, execution))) return null
            PhoneCallScope(sid, route.epoch, execution)
        }

    // All calls hold lock. An older bridge may still own a weekly request for this turn.
    private fun detachPhone(
        sid: String,
        completedScope: PhoneCallScope?,
        notifyComputerTurnEnded: Boolean = true,
    ) {
        bridge?.detach(sid, completedScope, notifyComputerTurnEnded)
        pendingPhonePluginRequests.values.toSet().forEach { owner ->
            if (owner !== bridge) owner.detach(sid, completedScope, notifyComputerTurnEnded = false)
        }
    }

    internal fun stopPhoneWork(
        handle: NativeGatewayConnection,
        target: RunningTarget,
    ) {
        synchronized(lock) {
            if (!ownsExecution(handle, target)) return
            stoppedPhoneWork.block(accountIdentity, target)
            detachPhone(target.sessionId, PhoneCallScope(target.sessionId, target.epoch, target.admission))
        }
    }

    internal fun cancelStoppedPhoneWork(target: RunningTarget) {
        synchronized(lock) {
            val route = sessions[target.sessionId] ?: return
            if (target.profile == profile &&
                target.epoch == route.epoch &&
                target.admission == route.execution &&
                stoppedPhoneWork.blocks(accountIdentity, target)
            ) {
                detachPhone(target.sessionId, PhoneCallScope(target.sessionId, target.epoch, target.admission))
            }
        }
    }

    internal fun cancelStoppedPhoneWork(record: StopRecord) {
        record.phoneTarget()?.let { return cancelStoppedPhoneWork(it) }
        synchronized(lock) {
            val route = sessions[record.sid] ?: return
            val target = RunningTarget(profile, record.sid, route.epoch, route.execution ?: return)
            if (profile == record.profile &&
                route.epoch == record.epoch &&
                record.submission == route.executionInput &&
                stoppedPhoneWork.bind(accountIdentity, target, route.executionInput)
            ) {
                detachPhone(target.sessionId, PhoneCallScope(target.sessionId, target.epoch, target.admission))
            }
        }
    }

    private fun SessionRoute.bindPhoneSubmission(
        sid: String,
        snapshot: JSONObject,
    ) {
        val active = execution ?: return
        val target = RunningTarget(profile, sid, epoch, active)
        val input = snapshot.activePhoneSubmission(target) ?: return
        executionInput = input
        if (stoppedPhoneWork.bind(accountIdentity, target, input)) {
            detachPhone(target.sessionId, PhoneCallScope(target.sessionId, target.epoch, target.admission))
        }
    }

    /** Consult the physical socket as well as the screen. A completion may already be waiting in the UI inbox. */
    internal fun ownsExecution(
        handle: NativeGatewayConnection,
        target: RunningTarget,
    ): Boolean =
        synchronized(lock) {
            val route = sessions[target.sessionId] ?: return false
            failure == null &&
                handle in handles &&
                handle.receivePrompts &&
                !route.replayGap &&
                profile == target.profile &&
                route.epoch == target.epoch &&
                route.execution == target.admission &&
                handle.subscription == NativeGatewaySubscription(target.sessionId, target.epoch)
        }

    // Invoked under the final socket write lock as well as before any slow upload.
    internal fun allowsFirstInput(
        handle: NativeGatewayConnection,
        sessionId: String,
        epoch: String,
    ): Boolean =
        synchronized(lock) {
            val route = sessions[sessionId] ?: return false
            failure == null &&
                handle in handles &&
                handle.receivePrompts &&
                !route.replayGap &&
                route.epoch == epoch &&
                route.execution == null &&
                !route.inputSeen &&
                handle.subscription == NativeGatewaySubscription(sessionId, epoch)
        }

    internal fun suggestionLease(
        handle: NativeGatewayConnection,
        target: RunningTarget,
    ): SuggestionLease? =
        synchronized(lock) {
            val binding = NativeGatewaySubscription(target.sessionId, target.epoch)
            val route = sessions[target.sessionId] ?: return null
            val anchor = route.suggestions.current ?: return null
            if (failure != null ||
                handle !in handles ||
                !handle.receivePrompts ||
                profile != target.profile ||
                handle.contract != NativeChatContract.SessionAuthority ||
                handle.subscription != binding ||
                route.epoch != target.epoch ||
                route.replayGap ||
                route.execution != null ||
                !anchor.completed ||
                anchor.admission != target.admission
            ) {
                return null
            }
            val viewer = acquire(receivePrompts = false).also { it.subscription = binding }
            SuggestionLease(viewer) {
                synchronized(lock) {
                    val live = sessions[target.sessionId]
                    if (viewer !in handles ||
                        failure != null ||
                        live == null ||
                        live.suggestions !== route.suggestions ||
                        live.replayGap ||
                        live.epoch != target.epoch ||
                        live.execution != null
                    ) {
                        null
                    } else {
                        live.suggestions.current?.takeIf {
                            it.completed && it.id == anchor.id && it.admission == target.admission
                        }
                    }
                }
            }
        }

    /** Only this internal channel may advertise device support. Regular RPC callers cannot change it. */
    suspend fun syncPhoneAccess(probe: Boolean = false): GuideRouteStatus = syncPhoneAccess(probe, remindersOnly = false)

    private suspend fun syncPhoneAccess(
        probe: Boolean,
        remindersOnly: Boolean,
    ): GuideRouteStatus {
        val endpoint = deviceEndpoint ?: return GuideRouteStatus.Reselect
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            deviceMutex.withLock {
                val authority = synchronized(lock) { readyEvent?.authorityReady() }
                if (isClosed || authority == null) return@withLock GuideRouteStatus.Offline
                if (!authority) return@withLock GuideRouteStatus.Unsupported
                try {
                    if (onDevice && endpoint.weeklyReminder != null && !watchingReminders) {
                        watchingReminders = true
                        lifetime.launch(Dispatchers.IO) {
                            endpoint.reminderChanges().collect { syncPhoneAccess(probe = false, remindersOnly = true) }
                        }
                    }
                    if (remindersOnly) {
                        val current = endpoint.weeklyAccess()
                        synchronized(lock) {
                            if (current == bridge?.weeklyAccess) {
                                if (current == null) return@withLock GuideRouteStatus.Checking
                                if (activePhoneAccess?.profileAccess?.current != true || !endpoint.selectedFast()) {
                                    return@withLock GuideRouteStatus.Reselect
                                }
                                return@withLock GuideRouteStatus.Ready
                            }
                        }
                    }
                    val access = endpoint.access()
                    // A plugin needs no device declaration. Rotate only the grant snapshot for the
                    // next request, without cancelling a just-committed ONCE result.
                    synchronized(lock) {
                        val installed = activePhoneAccess
                        val link = bridge
                        if (installed != null &&
                            link != null &&
                            (access != null || !probe) &&
                            installed.sameTransport(access) &&
                            installed.profileAccess.current &&
                            endpoint.selectedFast() &&
                            (!installed.hasDeviceBridge || protocol?.route() == GuideRouteStatus.Ready)
                        ) {
                            link.weeklyAccess = access?.weeklyAccess
                            return@withLock if (access == null) GuideRouteStatus.Checking else GuideRouteStatus.Ready
                        }
                    }
                    if (access == null && activePhoneAccess == null && lastDeclaration == null && !probe) {
                        return@withLock GuideRouteStatus.Checking
                    }
                    val keepComputerTurns =
                        access?.computer != null &&
                            synchronized(lock) { activePhoneAccess?.computer === access.computer }
                    var pendingReplaced =
                        revokePhoneAccess(notifyComputerTurnEnded = !keepComputerTurns)
                            ?.takeIf { keepComputerTurns }

                    try {
                        suspend fun clearDeclaration(
                            connectionsOverride: Boolean? = null,
                            throwOnError: Boolean = false,
                        ): Boolean {
                            val id = lastDeclaration ?: return true
                            val useConn = connectionsOverride ?: lastDeclarationConnections
                            val off =
                                JSONObject()
                                    .put("device_id", id)
                                    .put("mode", "off")
                                    .apply { if (useConn) put("connection_id", id) }
                            var succeeded = false
                            try {
                                val sent =
                                    withTimeoutOrNull(2000L) {
                                        request(null, "client.capabilities", JSONObject().put("server_requests", true).put("device", off))
                                        true
                                    }
                                succeeded = sent == true || isClosed
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                succeeded = isClosed
                                if (throwOnError) throw error
                            } finally {
                                if (succeeded) {
                                    lastDeclaration = null
                                    lastDeclarationConnections = false
                                }
                            }
                            return succeeded
                        }
                        if (lastDeclaration != null && access != null && (!access.hasDeviceBridge || lastDeclaration != access.deviceId)) {
                            if (!clearDeclaration(null)) return@withLock GuideRouteStatus.Offline
                        }
                        var declaredInFlight = false
                        var pendingClear = false
                        var pendingClearConnections: Boolean? = null
                        var pendingClearFailToOffline = false
                        var pendingClearThrowOnError = false
                        var clearAttempted = false
                        try {
                            val outcome =
                                withTimeoutOrNull(4500L) {
                                    val contract =
                                        protocol ?: PhoneProtocol
                                            .read(
                                                request(null, "client.capabilities", JSONObject().put("server_requests", true)),
                                            ).also {
                                                protocol = it
                                                deviceRequests = true
                                            }
                                    val status =
                                        if (access?.hasDeviceBridge == false && access.hasPlugins) {
                                            GuideRouteStatus.Ready
                                        } else {
                                            contract.route()
                                        }
                                    if (status == GuideRouteStatus.Unsupported || status == GuideRouteStatus.UpgradeRequired) {
                                        pendingClear = true
                                        return@withTimeoutOrNull status
                                    }
                                    if (access == null || status != GuideRouteStatus.Ready) {
                                        pendingClear = true
                                        pendingClearFailToOffline = true
                                        pendingClearThrowOnError = true
                                        return@withTimeoutOrNull if (endpoint.selected() && endpoint.profileAccess().current) {
                                            status
                                        } else {
                                            GuideRouteStatus.Reselect
                                        }
                                    }
                                    if (!access.profileAccess.current || endpoint.access() != access) {
                                        pendingClear = true
                                        return@withTimeoutOrNull GuideRouteStatus.Reselect
                                    }
                                    if (access.hasDeviceBridge) {
                                        val descriptor = contract.describe(access, endpoint.profile)
                                        val result =
                                            request(
                                                null,
                                                "client.capabilities",
                                                JSONObject().put("server_requests", true).put("device", descriptor),
                                                beforeSend = {
                                                    if (!access.profileAccess.current || !endpoint.selectedFast()) {
                                                        pendingClear = true
                                                        throw permissionDenied()
                                                    }
                                                    lastDeclaration = access.deviceId
                                                    lastDeclarationConnections = contract.connections
                                                    declaredInFlight = true
                                                },
                                            )
                                        if (isClosed) return@withTimeoutOrNull GuideRouteStatus.Offline
                                        val actual = PhoneProtocol.read(result)
                                        if (actual != contract) {
                                            protocol = actual
                                            lastDeclarationConnections = actual.connections
                                            pendingClear = true
                                            pendingClearConnections = actual.connections
                                            return@withTimeoutOrNull actual.route().takeIf { it != GuideRouteStatus.Ready }
                                                ?: GuideRouteStatus.Offline
                                        }
                                    } else if (lastDeclaration != null) {
                                        pendingClear = true
                                    }
                                    if (endpoint.access() != access) {
                                        pendingClear = true
                                        return@withTimeoutOrNull GuideRouteStatus.Reselect
                                    }
                                    val instance =
                                        endpoint.connect(
                                            access,
                                            contract,
                                            lifetime,
                                            ::executionScope,
                                            send = { response ->
                                                synchronized(lock) {
                                                    if (!isClosed &&
                                                        access.profileAccess.current &&
                                                        activePhoneAccess == access
                                                    ) {
                                                        socket?.send(response.toString())
                                                    }
                                                }
                                            },
                                            replyLock = lock,
                                            sendCommittedCalendar = { response ->
                                                synchronized(lock) {
                                                    if (!isClosed && endpoint.selectedFast()) {
                                                        socket?.send(response.toString())
                                                    }
                                                }
                                            },
                                        )
                                    val stillValidBeforeLock = access.profileAccess.current && endpoint.access() == access
                                    val installed =
                                        synchronized(lock) {
                                            if (isClosed ||
                                                !stillValidBeforeLock ||
                                                !access.profileAccess.current ||
                                                !endpoint.selectedFast()
                                            ) {
                                                false
                                            } else {
                                                activePhoneAccess = access
                                                bridge = instance
                                                true
                                            }
                                        }
                                    if (!installed) {
                                        instance.close(notifyTurnEnded = false)
                                    }
                                    val stillValidAfterLock =
                                        installed && !isClosed && access.profileAccess.current && endpoint.access() == access
                                    if (installed && !stillValidAfterLock) {
                                        revokePhoneAccess()
                                    }
                                    if (stillValidAfterLock) {
                                        pendingReplaced?.let { (computer, oldId) ->
                                            pendingReplaced = null
                                            if (computer === access.computer) {
                                                computer.notifyBridgeReplaced(oldId, instance.bridgeId)
                                            } else {
                                                computer.notifyTurnEnded(null, null, oldId)
                                            }
                                        }
                                    }
                                    when {
                                        isClosed -> GuideRouteStatus.Offline
                                        !stillValidAfterLock -> {
                                            pendingClear = true
                                            GuideRouteStatus.Reselect
                                        }
                                        else -> GuideRouteStatus.Ready
                                    }
                                } ?: GuideRouteStatus.Offline
                            if (outcome == GuideRouteStatus.Offline && declaredInFlight && !isClosed) {
                                pendingClear = true
                            }
                            if (pendingClear) {
                                clearAttempted = true
                                var clearError: Exception? = null
                                val cleared =
                                    if (lastDeclaration != null && !isClosed) {
                                        withContext(NonCancellable) {
                                            try {
                                                clearDeclaration(pendingClearConnections, throwOnError = pendingClearThrowOnError)
                                            } catch (error: Exception) {
                                                if (pendingClearThrowOnError) clearError = error
                                                false
                                            }
                                        }
                                    } else {
                                        clearDeclaration(pendingClearConnections, throwOnError = pendingClearThrowOnError)
                                    }
                                currentCoroutineContext().ensureActive()
                                clearError?.let { throw it }
                                if (!cleared && (pendingClearFailToOffline || declaredInFlight)) {
                                    return@withLock GuideRouteStatus.Offline
                                }
                            }
                            outcome
                        } catch (cancelled: CancellationException) {
                            if (!clearAttempted && (declaredInFlight || pendingClear) && !isClosed && lastDeclaration != null) {
                                clearAttempted = true
                                withContext(NonCancellable) {
                                    runCatching { clearDeclaration(pendingClearConnections) }
                                }
                            }
                            throw cancelled
                        } catch (error: Exception) {
                            if (!clearAttempted && (declaredInFlight || pendingClear) && !isClosed) {
                                clearAttempted = true
                                if (lastDeclaration != null) {
                                    withContext(NonCancellable) {
                                        runCatching { clearDeclaration(pendingClearConnections) }
                                    }
                                    currentCoroutineContext().ensureActive()
                                }
                            }
                            throw error
                        }
                    } finally {
                        pendingReplaced?.let { (computer, oldId) ->
                            computer.notifyTurnEnded(null, null, oldId)
                        }
                    }
                } catch (error: Exception) {
                    // A missing/older device bridge is independent of the chat connection.
                    phoneRouteFailure(error)
                }
            }
        }
    }

    internal fun revokePhoneAccess(notifyComputerTurnEnded: Boolean = true): Pair<PhoneComputerAccess, Long>? {
        val (oldAccess, old) =
            synchronized(lock) {
                activePhoneAccess.also { activePhoneAccess = null } to bridge.also { bridge = null }
            }
        old?.close(
            notifyTurnEnded = notifyComputerTurnEnded,
            keepWeeklyRequests = !isClosed && deviceEndpoint?.selectedFast() == true && oldAccess?.profileAccess?.current == true,
        )
        val computer = oldAccess?.computer
        return if (old != null && computer != null) computer to old.bridgeId else null
    }

    internal fun revokeAndWithdrawPhoneAccess() {
        revokePhoneAccess()
        if (!isClosed && (lastDeclaration != null || deviceEndpoint?.access()?.hasPlugins == true)) {
            lifetime.launch {
                val first = syncPhoneAccess()
                if (first != GuideRouteStatus.Ready && !isClosed && lastDeclaration != null && deviceEndpoint?.access() == null) {
                    delay(350L)
                    if (!isClosed && lastDeclaration != null && deviceEndpoint?.access() == null) {
                        syncPhoneAccess()
                    }
                }
            }
        }
    }

    fun connecting() {
        synchronized(lock) {
            if (!isClosed) connectionCheck = services?.begin(services.socket(profile, probe = isProbe))
        }
    }

    fun openTimedOut() {
        synchronized(lock) {
            if (!isClosed && readyEvent == null) connectionCheck?.failure(ServiceIssue.TIMEOUT)
        }
    }

    suspend fun awaitReady() = ready.await()

    /** The pooled dial owns the first frame. An optional negotiation failure must not
     * prevent ordinary session.resume and per-session replay on older servers. */
    internal suspend fun sendHello() {
        val payload =
            synchronized(lock) {
                if (failure != null || nextId != 0L) JSONObject() else readyEvent?.optJSONObject("payload") ?: JSONObject()
            }
        val params = hello.begin(payload) ?: return
        try {
            val answer = withTimeoutOrNull(4_500L) { request(null, "client.hello", params) } ?: return
            val capabilities = answer.optJSONObject("capabilities_result") ?: return
            if (capabilities.optJSONArray("server_requests") == null) return
            synchronized(lock) { supportsActivity = capabilities.opt("client_activity") == true }
            deviceRequests = true
            if (deviceEndpoint != null) protocol = PhoneProtocol.read(capabilities)
            hello.accept(answer)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: NativeGatewayRpcException) {
            // A server may advertise the optional handshake but refuse its method or shape.
            // No data was accepted. Each session must still resume with its own permission check.
        } catch (_: ApiException) {
            // An advertised but unavailable hello is safe to skip. It never submits a prompt.
        }
    }

    internal fun showReading(
        reader: MobileReader,
        now: Long,
        inputAt: Long,
        alerts: Boolean,
    ): Boolean =
        synchronized(lock) {
            if (!reader.matches(accountIdentity, profile) || !supportsActivity || failure != null) return false
            if (!sendActivity(reader.report(now, inputAt, alerts))) return false
            currentReader = reader
            true
        }

    internal fun withdrawReading(reader: MobileReader? = null) {
        synchronized(lock) {
            if (currentReader == null || reader != null && currentReader !== reader) return
            currentReader = null
            sendActivity(MobileReader.away())
        }
    }

    /** No retry or response consumer for advisory presence. Serialize sends on the socket lock
     * so that a slow RPC cannot resurrect a report after the window was closed or locked. */
    private fun sendActivity(params: JSONObject): Boolean {
        if (failure != null || !supportsActivity) return false
        val wire = socket ?: return false
        if (wire.queueSize() >= 15L * 1024 * 1024) return false
        return wire.send(
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", ++nextId)
                .put("method", "client.activity")
                .put("params", params)
                .toString(),
        )
    }

    fun hasConsumers(): Boolean = consumers != 0

    fun acquire(
        receivePrompts: Boolean,
        allowBranch: Boolean = false,
        workspace: NativeWorkspaceAccess? = null,
        allowSessionControl: Boolean = false,
    ): NativeGatewayConnection =
        synchronized(lock) {
            val event = readyEvent ?: throw (failure ?: disconnected())
            failure?.let { throw it }
            val contract = if (event.authorityReady()) NativeChatContract.SessionAuthority else NativeChatContract.PlainDesktop
            NativeGatewayConnection(this, contract, receivePrompts, allowBranch, allowSessionControl).also { handle ->
                handles.add(handle)
                if (workspace != null) workspaceHandles[handle] = workspace
                consumers++
                handle.inbox.trySend(event.copyJson())
            }
        }

    suspend fun call(
        handle: NativeGatewayConnection,
        method: String,
        input: JSONObject,
        beforeSend: () -> Unit = {},
    ): JSONObject = call(handle, method, input, RpcGateOptions(), beforeSend)

    suspend fun call(
        handle: NativeGatewayConnection,
        method: String,
        input: JSONObject,
        gate: RpcGateOptions,
        beforeSend: () -> Unit = {},
    ): JSONObject {
        val params = boundRpcInput(method, input, profile)
        if (method.isAttachmentUpload()) {
            return uploadRpc.withLock {
                services?.requireRpc(
                    method = method,
                    profile = profile,
                    params = params,
                    manual = gate.manual,
                    expectedEpoch = gate.expectedEpoch,
                    includeSocket = gate.includeSocket,
                    enforceRevocationOnExempt = true,
                )
                beforeSend()
                request(handle, method, params, beforeSend = beforeSend, gate = gate)
            }
        }
        if (method != "session.create" && method != "session.resume") {
            return request(handle, method, params, beforeSend = beforeSend, gate = gate)
        }
        val caller = currentCoroutineContext()
        // The physical socket owns cleanup of an issued attach even if its caller leaves before the ACK.
        val operation =
            lifetime.async {
                subscriptionRpc.withLock {
                    caller.ensureActive()
                    request(
                        handle,
                        method,
                        params,
                        Binding(handle, params.string("session_id")),
                        beforeSend = beforeSend,
                        gate = gate,
                        caller = caller,
                    )
                }
            }
        return try {
            select {
                handle.ended.onAwait { throw it.unknownAcceptance() }
                operation.onAwait { it }
            }
        } catch (cancelled: CancellationException) {
            if (!caller.isActive) {
                release(handle)
                throw cancelled
            }
            throw (failure ?: cancelled)
        }
    }

    /** A room creation or media upload can share this connection without sending a message. */
    suspend fun sendGroupMessage(
        handle: NativeGatewayConnection,
        params: JSONObject,
        beforeSend: () -> Unit,
        onWritten: () -> Unit,
    ): JSONObject =
        request(
            handle,
            "groups.send",
            boundRpcInput("groups.send", params, profile),
            onWritten = onWritten,
            beforeSend = beforeSend,
        )

    suspend fun promptReceipt(
        handle: NativeGatewayConnection,
        input: JSONObject,
        boundary: NativeReceiptBoundary?,
    ): JSONObject =
        request(
            handle,
            "prompt.receipt",
            boundRpcInput("prompt.receipt", input, profile),
            receiptBoundary = boundary,
        )

    suspend fun callBillingStepUp(
        handle: NativeGatewayConnection,
        input: JSONObject,
        timeoutMillis: Long = rpcTimeoutMillis,
        onVerification: (JSONObject) -> Unit,
        beforeSend: () -> Unit = {},
    ): JSONObject {
        val params = boundRpcInput("billing.step_up", input, profile)
        return request(
            handle = handle,
            method = "billing.step_up",
            params = params,
            beforeSend = beforeSend,
            timeoutMillis = timeoutMillis,
            onStepUpVerification = onVerification,
        )
    }

    private suspend fun request(
        handle: NativeGatewayConnection?,
        method: String,
        params: JSONObject,
        binding: Binding? = null,
        onWritten: (() -> Unit)? = null,
        beforeSend: () -> Unit = {},
        gate: RpcGateOptions = RpcGateOptions(),
        caller: CoroutineContext? = null,
        timeoutMillis: Long = rpcTimeoutMillis,
        onStepUpVerification: ((JSONObject) -> Unit)? = null,
        receiptBoundary: NativeReceiptBoundary? = null,
    ): JSONObject {
        val callerContext = caller ?: currentCoroutineContext()
        val reply = CompletableDeferred<JSONObject>()
        val id = synchronized(lock) { ++nextId }
        val workspace =
            synchronized(lock) {
                activeSocket(handle)
                workspaceHandles[handle]
            }
        if (handle != null) {
            val allowed =
                when (workspace) {
                    null -> chatCallAllowed(handle.contract, method, params)
                    NativeWorkspaceAccess.PhoneTools ->
                        profile == "default" && handle.contract == NativeChatContract.SessionAuthority && workspace.allows(method, params)
                    NativeWorkspaceAccess.Groups ->
                        handle.contract == NativeChatContract.SessionAuthority && workspace.allows(method, params)
                    is NativeWorkspaceAccess.StoredReceipt ->
                        workspace.profile == profile &&
                            handle.contract == NativeChatContract.SessionAuthority &&
                            workspace.allows(method, params)
                    is NativeWorkspaceAccess.InboxRead ->
                        handle.contract == NativeChatContract.SessionAuthority && workspace.allows(method, params)
                    is NativeWorkspaceAccess.ApprovalLookup ->
                        workspace.profile == profile &&
                            handle.contract == NativeChatContract.SessionAuthority &&
                            workspace.allows(method, params)
                    is NativeWorkspaceAccess.RequestLookup ->
                        workspace.profile == profile &&
                            handle.contract == NativeChatContract.SessionAuthority &&
                            workspace.allows(method, params)
                    is NativeWorkspaceAccess.GroupLookup ->
                        workspace.profile == profile &&
                            handle.contract == NativeChatContract.SessionAuthority &&
                            workspace.allows(method, params)
                    is NativeWorkspaceAccess.PausedCron ->
                        workspace.profile == profile &&
                            handle.contract == NativeChatContract.SessionAuthority &&
                            workspace.allows(method, params)
                    is NativeWorkspaceAccess.ProjectWrite ->
                        workspace.change.profile == profile &&
                            (workspace.change.sharing == null || handle.contract == NativeChatContract.SessionAuthority) &&
                            workspace.allows(method, params)
                    is NativeWorkspaceAccess.Profile ->
                        (method !in authorityOnlyProfileWorkspaceMethods || handle.contract == NativeChatContract.SessionAuthority) &&
                            workspace.allows(method, params)
                    is NativeWorkspaceAccess.ParityTools ->
                        workspace.profile == profile &&
                            workspace.allows(method, params)
                }
            if (!allowed) throw permissionDenied()
        }
        if (onStepUpVerification != null && (method != "billing.step_up" || workspace !is NativeWorkspaceAccess.ParityTools)) {
            throw permissionDenied()
        }
        if (handle != null && workspace == null && method == "session.events.since") {
            synchronized(lock) {
                callerContext.ensureActive()
                activeSocket(handle)
                authorizeCall(handle, method, params, false)
                services?.requireRpc(
                    method = method,
                    profile = profile,
                    params = params,
                    manual = gate.manual,
                    expectedEpoch = gate.expectedEpoch,
                    includeSocket = gate.includeSocket,
                    enforceRevocationOnExempt = true,
                )
                val sid = handle.subscription?.sessionId
                val route = sessions[sid]
                if (route != null && !route.replayGap && handle.receivePrompts) {
                    hello.take(params, route.epoch, route.sequence)?.let { result ->
                        beforeSend()
                        callerContext.ensureActive()
                        restrictReplay(result, sid)
                        return result
                    }
                }
            }
        }
        val wireParams =
            if (handle == null && method in setOf("client.capabilities", "client.hello")) {
                params
            } else {
                nativeRoutedParams(method, params, profile)
            }
        if (method == "session.create" && handle?.contract == NativeChatContract.SessionAuthority && supportsSessionIdentity) {
            wireParams.put("client", mobileIdentity())
        }
        val json =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put("method", method)
                .put("params", wireParams)
                .toString()
        val frame =
            if (method.isAttachmentUpload()) {
                compactUploadFrame(json)
            } else {
                json
            }
        val operation: ServiceObservation?
        val pendingRpc: PendingRpc
        val sent =
            synchronized(lock) {
                callerContext.ensureActive()
                // Reject an already stale handle before its caller persists an attempted write.
                // Keep the second check too, as a callback can release the handle synchronously.
                val preActive = activeSocket(handle)
                if (handle != null) authorizeCall(handle, method, params, binding != null)
                val initialTarget =
                    services?.requireRpc(
                        method = method,
                        profile = profile,
                        params = params,
                        manual = gate.manual,
                        expectedEpoch = gate.expectedEpoch,
                        includeSocket = gate.includeSocket,
                        enforceRevocationOnExempt = handle != null,
                    )
                val maxQueueBytes = 15L * 1024L * 1024L
                val frameBytes = frame.utf8Size()
                if (preActive.queueSize() + frameBytes > maxQueueBytes) {
                    throw ApiException("发送队列已满，请稍后重试", retryable = true, maybeAccepted = false)
                }
                beforeSend()
                callerContext.ensureActive()
                val active = activeSocket(handle)
                if (handle != null) authorizeCall(handle, method, params, binding != null)
                val verifiedTarget =
                    services?.requireRpc(
                        method = method,
                        profile = profile,
                        params = params,
                        manual = gate.manual,
                        expectedEpoch = gate.expectedEpoch,
                        includeSocket = gate.includeSocket,
                        enforceRevocationOnExempt = handle != null,
                    ) ?: initialTarget
                if (active.queueSize() + frameBytes > maxQueueBytes) {
                    throw ApiException("发送队列已满，请稍后重试", retryable = true, maybeAccepted = false)
                }
                val session = params.string("session_id")
                if (method == "billing.step_up" && pending.values.any { it.method == "billing.step_up" }) {
                    throw NativeGatewayRpcException(4009, "session_busy")
                }
                operation = if (services != null && verifiedTarget != null) services.begin(verifiedTarget) else null
                if (method == "display.install") {
                    endInstall()
                    install =
                        currentRouter()?.retainGrant(accountIdentity, profile)?.let {
                            DesktopInstall(id, desktopKey, it)
                        }
                }
                pendingRpc =
                    PendingRpc(
                        handle,
                        method,
                        session,
                        reply,
                        binding,
                        onStepUpVerification = onStepUpVerification,
                        receiptBoundary = receiptBoundary,
                    )
                pending[id] = pendingRpc
                if (binding != null) attaching = binding
                active.send(frame)
            }
        if (!sent) {
            operation?.failure(ServiceIssue.INTERRUPTED)
            val error = ApiException("连接已中断", retryable = true)
            finish(error)?.cancel()
            throw error
        }
        return try {
            onWritten?.invoke()
            val result = withTimeoutOrNull(timeoutMillis) { reply.await() }
            if (result == null) {
                operation?.failure(ServiceIssue.TIMEOUT)
                throw ApiException("连接已中断", retryable = true, maybeAccepted = true)
            }
            operation?.success()
            result
        } catch (cancelled: CancellationException) {
            operation?.abandon()
            throw cancelled
        } catch (rejected: NativeGatewayRpcException) {
            val issue = transportIssue(rejected)
            if (issue != null) {
                operation?.failure(issue, pendingRpc.retryAfterMs)
            } else {
                operation?.settledWithoutFault()
            }
            throw rejected
        } catch (error: Exception) {
            operation?.abandon()
            throw error
        } finally {
            synchronized(lock) {
                pending.remove(id)
                if (install?.rpcId == id && install?.accepted != true) endInstall()
                if (attaching === binding && binding != null) {
                    declineUndeliveredReverse(binding)
                    attaching = null
                }
            }
        }
    }

    private fun activeSocket(handle: NativeGatewayConnection?): WebSocket {
        failure?.let { throw it }
        if (handle != null && handle !in handles) throw disconnected()
        return socket?.takeIf { readyEvent != null } ?: throw disconnected()
    }

    private fun authorizeCall(
        handle: NativeGatewayConnection,
        method: String,
        params: JSONObject,
        binding: Boolean,
    ) {
        if (handle in workspaceHandles) return
        val scope = handle.subscription?.sessionId
        val sessionId = params.string("session_id")
        if (!handle.receivePrompts &&
            method == "prompt.receipt" &&
            (scope == null || sessionId != scope || params.string("admission_id").isNullOrBlank())
        ) {
            throw permissionDenied()
        }
        val branch =
            handle.allowBranch &&
                scope != null &&
                scope == sessionId &&
                method == "session.mutate" &&
                params.string("operation") == "branch"
        val sessionControl =
            handle.allowSessionControl &&
                handle.contract == NativeChatContract.SessionAuthority &&
                scope != null &&
                scope == sessionId &&
                isAllowedSessionControlCall(method, params)
        if (!handle.receivePrompts && method !in readOnlyCalls && !branch && !sessionControl) throw permissionDenied()
        if (scope != null && (sessionId != null && sessionId != scope || binding && sessionId != scope)) throw permissionDenied()
        if (scope == null && method !in unboundCalls) throw permissionDenied()
        if (method == "clarify.lock") {
            val requestId = params.string("request_id") ?: throw permissionDenied()
            val session = scope ?: throw permissionDenied()
            val execution = sessions[session]?.execution ?: throw permissionDenied()
            if (!ownsClarification(handle, requestId, session, execution.generation)) throw permissionDenied()
        }
    }

    fun release(handle: NativeGatewayConnection) = release(handle, ApiException("连接已中断", retryable = true), discardBuffered = true)

    private fun release(
        handle: NativeGatewayConnection,
        error: ApiException,
        discardBuffered: Boolean,
    ) {
        val (sessionId, inFlight) =
            synchronized(lock) {
                if (!handles.remove(handle)) return
                workspaceHandles.remove(handle)
                withdrawInteractive { it.handle === handle }
                consumers--
                reverseOwners.entries.removeAll { (_, owner) -> owner === handle }
                deliveredReverse.entries.removeAll { (_, owner) -> owner === handle }
                val calls = pending.filterValues { it.handle === handle && it.binding == null }
                calls.keys.forEach(pending::remove)
                handle.subscription?.sessionId to calls.values.toList()
            }
        handle.terminate(error, discardBuffered)
        inFlight.forEach { it.response.completeExceptionally(error.unknownAcceptance()) }
        if (sessionId != null) detachWhenUnused(sessionId)
        onUnused(this)
    }

    private fun detachWhenUnused(sessionId: String) {
        lifetime.launch {
            subscriptionRpc.withLock { detachUnused(sessionId) }
        }
    }

    /** Keep the last connection alive through the end acknowledgement, even on cancellation. */
    private suspend fun detachUnused(sessionId: String) {
        val subscription =
            synchronized(lock) {
                if (handles.any { it.subscription?.sessionId == sessionId }) return
                val endedScope =
                    sessions[sessionId]?.let { route ->
                        route.execution?.let { PhoneCallScope(sessionId, route.epoch, it) }
                    }
                detachPhone(
                    sessionId,
                    completedScope = endedScope,
                    notifyComputerTurnEnded = endedScope != null,
                )
                sessions.remove(sessionId)?.subscriptionId
            }.orEmpty()
        if (subscription.isEmpty()) return
        try {
            val params = JSONObject().put("session_id", sessionId).put("subscription_id", subscription)
            request(null, "session.detach", params)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A fresh resume reestablishes a subscription. Never retry an uncertain detach.
        }
    }

    private fun controller(
        sessionId: String,
        epoch: String,
    ): NativeGatewayConnection? =
        handles.firstOrNull { it.receivePrompts && it.subscription == NativeGatewaySubscription(sessionId, epoch) }

    private fun clarificationIdentity(
        handle: NativeGatewayConnection,
        sessionId: String,
        generation: Long,
    ): NativeGatewayReverseIdentity? {
        val route = sessions[sessionId] ?: return null
        val claim = route.execution?.takeIf { it.generation == generation } ?: return null
        if (route.replayGap || controller(sessionId, route.epoch) !== handle) return null
        return NativeGatewayReverseIdentity(sessionId, claim)
    }

    /** A snapshot can recover a batch even if this socket never saw the original reverse request. */
    fun recoverClarifications(
        handle: NativeGatewayConnection,
        sessionId: String,
        execution: NativeAdmission,
        reply: JSONObject,
    ): List<Part.Clarify>? =
        synchronized(lock) {
            val identity = clarificationIdentity(handle, sessionId, execution.generation) ?: return null
            if (identity.execution != execution ||
                handle.subscription?.replayEpoch != reply.string("replay_epoch") ||
                reply.has("session_id") &&
                reply.string("session_id") != sessionId ||
                reply.optBoolean("truncated") ||
                reply.optBoolean("snapshot_required") ||
                !matchesProfile(reply)
            ) {
                return null
            }
            val entries = reply.optJSONArray("open_requests") ?: return null
            val prompts = mutableListOf<Part.Clarify>()
            for (i in 0 until entries.length()) {
                val record = entries.optJSONObject(i) ?: return null
                if (record.string("method") != "clarify") continue
                val params = record.optJSONObject("params") ?: return null
                if (!record.matchesRequestScope(profile, sessionId) || !params.matchesRequestScope(profile, sessionId)) return null
                // OpenRequestEntry omits the live frame's JSON-RPC envelope.
                val frame = record.copyJson().apply { if (!has("jsonrpc")) put("jsonrpc", "2.0") }
                val request = frame.nativeReverseClarification() ?: return null
                if (request.sessionId != sessionId || prompts.any { it.requestId == request.prompt.requestId }) return null
                prompts.add(request.prompt)
            }
            if (!reverseRequests.rememberAll(prompts.map { it.requestId }, identity)) return null
            prompts
        }

    fun bindClarification(
        handle: NativeGatewayConnection,
        requestId: String,
        sessionId: String,
        generation: Long,
    ) {
        synchronized(lock) {
            val identity = clarificationIdentity(handle, sessionId, generation) ?: return
            if (reverseRequests.matches(requestId, identity)) reverseOwners.putIfAbsent(requestId, handle)
        }
    }

    fun forgetClarification(
        handle: NativeGatewayConnection,
        requestId: String,
    ) {
        synchronized(lock) {
            if (reverseOwners[requestId] === handle) reverseOwners.remove(requestId)
        }
    }

    fun ownsClarification(
        handle: NativeGatewayConnection,
        requestId: String,
        sessionId: String,
        generation: Long,
    ): Boolean =
        synchronized(lock) {
            val identity = clarificationIdentity(handle, sessionId, generation)
            identity != null && reverseOwners[requestId] === handle && reverseRequests.matches(requestId, identity)
        }

    suspend fun skipClarification(
        handle: NativeGatewayConnection,
        requestId: String,
        sessionId: String,
        generation: Long,
        beforeSend: () -> Unit,
    ) {
        val context = currentCoroutineContext()
        val sent =
            synchronized(lock) {
                context.ensureActive()
                beforeSend()
                if (!ownsClarification(handle, requestId, sessionId, generation)) throw permissionDenied()
                val response = JSONObject().put("jsonrpc", "2.0").put("id", requestId).put("result", JSONObject())
                activeSocket(handle).send(response.toString())
            }
        if (!sent) {
            val error = ApiException("无法发送澄清答复", retryable = true)
            finish(error)?.cancel()
            throw error
        }
    }

    override fun onOpen(
        webSocket: WebSocket,
        response: Response,
    ) {
        if (response.code != 101 || response.headers(WS_PROTOCOL_HEADER) != listOf(GATEWAY_PROTOCOL)) {
            synchronized(lock) {
                if (!isClosed) connectionCheck?.httpFailure(response)
            }
            finish(gatewayHttpError(response.code, upgrading = true, retryAfterHeader = response.header("Retry-After")))
            webSocket.cancel()
            return
        }
        synchronized(lock) {
            if (!isClosed) {
                socket = webSocket
                return
            }
        }
        webSocket.cancel()
    }

    override fun onMessage(
        webSocket: WebSocket,
        text: String,
    ) {
        val frame =
            try {
                JSONObject(text)
            } catch (_: JSONException) {
                return
            }
        if (frame.opt("jsonrpc") != "2.0") return
        var outcome = EventOutcome()
        var flushedOutcomes: List<EventOutcome> = emptyList()
        var replyCompletion: (() -> Unit)? = null
        synchronized(lock) {
            if (socket !== webSocket || isClosed) return
            if (frame.has("method")) {
                val address = extractJsonRpcRequestId(frame)
                val prior = address?.let { interactive[jsonRpcRequestIdKey(it)] }
                if (prior != null) {
                    // Not even a malformed second frame may leave an answerable first recipient.
                    withdrawInteractive { it === prior }
                    return
                }
                when (val method = frame.opt("method") as? String) {
                    "event" ->
                        if (!frame.has("id")) {
                            frame.optJSONObject("params")?.let { eventParams ->
                                if (eventParams.string("type") != "request.cancel" ||
                                    frame.matchesRequestScope(profile, eventParams.opt("session_id") as? String)
                                ) {
                                    outcome = acceptEvent(eventParams)
                                }
                            }
                        }
                    "clarify" -> {
                        if (!frame.has("result") && !frame.has("error")) {
                            val handled = readyEvent != null && acceptReverse(frame)
                            if (!handled) {
                                extractJsonRpcRequestId(frame)?.let { id ->
                                    webSocket.send(buildJsonRpcNotShownErrorFrame(id, method = method).toString())
                                }
                            }
                        }
                    }
                    "approval" -> {
                        if (!frame.has("result") && !frame.has("error")) {
                            val handled = readyEvent?.authorityReady() == false && acceptDesktopApproval(frame)
                            if (!handled) {
                                extractJsonRpcRequestId(frame)?.let { id ->
                                    webSocket.send(buildJsonRpcNotShownErrorFrame(id, method = method).toString())
                                }
                            }
                        }
                    }
                    "device.authorize", "device.exec", "device.release", "device.cancel" -> {
                        val id = deviceRequestId(frame)
                        if (id == null) {
                            extractJsonRpcRequestId(frame)?.let { rawId ->
                                webSocket.send(buildJsonRpcNotShownErrorFrame(rawId, method = method).toString())
                            }
                            return
                        }
                        val link = bridge
                        if (link != null && readyEvent != null) {
                            link.receive(frame)
                        } else {
                            webSocket.send(
                                JSONObject()
                                    .put("jsonrpc", "2.0")
                                    .put("id", id)
                                    .put("error", JSONObject().put("code", 4403).put("message", "Phone access disabled"))
                                    .toString(),
                            )
                        }
                    }
                    "plugin.request" -> {
                        val requestId = extractJsonRpcRequestId(frame) ?: return
                        // An in-flight request already owns the reply, even if the bridge is being replaced.
                        if (requestId is String && requestId in pendingPhonePluginRequests) return
                        val params = frame.optJSONObject("params")
                        val plugin = params.phonePlugin()
                        if (plugin == null || plugin == PhonePlugin.WEEKLY_REMINDER && !onDevice) {
                            if (!routeInteractive(frame)) {
                                webSocket.send(buildJsonRpcNotShownErrorFrame(requestId, method = method).toString())
                            }
                            return
                        }
                        if (deviceEndpoint?.supports(plugin) != true || readyEvent == null) {
                            webSocket.send(buildJsonRpcErrorFrame(requestId, -32601, "Method not found").toString())
                            return
                        }
                        val reqId = deviceRequestId(frame)
                        val sid = (params?.opt("session_id") as? String)?.takeIf { it.isNotBlank() }
                        if (reqId == null ||
                            frame.has("result") ||
                            frame.has("error") ||
                            sid == null ||
                            !frame.matchesPhonePluginScope(profile, sid) ||
                            executionScope(sid) == null ||
                            seenPhonePluginRequests.size >= 32768 ||
                            !seenPhonePluginRequests.add(reqId)
                        ) {
                            webSocket.send(buildJsonRpcErrorFrame(requestId, 4403, "Forbidden").toString())
                            return
                        }
                        val link = bridge
                        if (link != null) {
                            link.receivePluginRequest(frame)
                            link.pendingPlugin(reqId)?.let { task ->
                                pendingPhonePluginRequests[reqId] = link
                                task.invokeOnCompletion { synchronized(lock) { pendingPhonePluginRequests.remove(reqId) } }
                            }
                        } else {
                            val authError = JSONObject().put("error", plugin.revokedMessage).put("code", "authorization_revoked")
                            val reply = JSONObject().put("ok", true).put("value", authError)
                            webSocket.send(buildJsonRpcResultFrame(reqId, reply).toString())
                        }
                    }
                    else -> {
                        // NEVER silently drop any server-initiated JSON-RPC request carrying an `id`!
                        if (!frame.has("result") && !frame.has("error")) {
                            val requestId = extractJsonRpcRequestId(frame)
                            if (requestId != null) {
                                if (method == null || !routeInteractive(frame)) {
                                    webSocket.send(buildJsonRpcNotShownErrorFrame(requestId, method = method).toString())
                                }
                            }
                        }
                    }
                }
            } else {
                val accepted = acceptReply(frame, text)
                flushedOutcomes = accepted.first
                replyCompletion = accepted.second
            }
        }
        outcome.directoryHint?.let { onDirectoryChanged(this, it) }
        outcome.groupHint?.let { onGroupsChanged(this, it) }
        if (outcome.catalogChanged) onModelCatalogChanged(this)
        outcome.btwSignal?.let { onBtwEvent(this, it) }
        outcome.backgroundSignal?.let { onBackgroundEvent(this, it) }
        outcome.moaSignal?.let { onMoaEvent(this, it) }
        outcome.reactionSignal?.let { onReactionEvent(this, it) }
        outcome.stepUpDelivery?.let { (cb, payload) -> cb(payload) }
        for (flushed in flushedOutcomes) {
            flushed.backgroundSignal?.let { onBackgroundEvent(this, it) }
            flushed.moaSignal?.let { onMoaEvent(this, it) }
            flushed.reactionSignal?.let { onReactionEvent(this, it) }
        }
        // Resume RPC waiters outside `lock` so unconfined continuations cannot invert lock order with auth teardown.
        replyCompletion?.invoke()
    }

    private fun acceptReply(
        envelope: JSONObject,
        wire: String,
    ): Pair<List<EventOutcome>, (() -> Unit)?> {
        val id = envelope.nativeInteger("id") ?: return emptyList<EventOutcome>() to null
        val rpc = pending.remove(id) ?: return emptyList<EventOutcome>() to null
        // The socket lock orders this reply against events even when the UI dispatcher is busy.
        // Keep JSON parsing, RPC validation and completion on their usual path.
        rpc.receiptBoundary?.let { boundary ->
            boundary.arrived = true
            offer(checkNotNull(rpc.handle), boundary.marker)
        }
        val frame =
            if (rpc.method in strictReplyMethods) {
                try {
                    readCapabilityRpcFrame(wire)
                } catch (error: ApiException) {
                    return emptyList<EventOutcome>() to { rpc.response.completeExceptionally(error) }
                }
            } else {
                envelope
            }
        val result = frame.optJSONObject("result")
        val error = frame.optJSONObject("error")
        val code = error?.opt("code") as? Int
        val flushedSignals = mutableListOf<EventOutcome>()
        val completion: () -> Unit =
            when {
                result != null && !frame.has("error") -> {
                    val binding = rpc.binding
                    if (rpc.method != "runtime.describe" && !matchesReplyProfile(rpc.method, result)) {
                        val failure =
                            if (rpc.method in nonMutatingCalls) {
                                NativeGatewayRpcException(4003, "profile_mismatch")
                            } else {
                                NativeReceiptScopeMismatch()
                            }
                        ({ rpc.response.completeExceptionally(failure) })
                    } else if (rpc.method == "approval.pending" && !matchesPendingApprovals(result, rpc.sessionId)) {
                        ({ rpc.response.completeExceptionally(invalidReply()) })
                    } else if (binding != null && !acceptBinding(binding, result, flushedSignals)) {
                        return emptyList<EventOutcome>() to { rpc.response.completeExceptionally(invalidReply()) }
                    } else {
                        if (rpc.method == "session.events.since") restrictReplay(result, rpc.sessionId)
                        if (rpc.method == "client.capabilities" && result.optJSONArray("server_requests") != null) {
                            supportsActivity = result.opt("client_activity") == true
                        }
                        if (rpc.method == "runtime.describe" && matchesProfile(result)) {
                            val flags = result.optJSONArray("capabilities")
                            supportsSessionIdentity =
                                flags != null &&
                                (0 until flags.length()).any { flags.opt(it) == "session-client-v1" }
                        }
                        if (rpc.method == "display.status") desktopKey = result.string("profile_key")
                        if (rpc.method == "display.install" && install?.rpcId == id) confirmInstall(result)
                        ({ rpc.response.complete(result) })
                    }
                }
                code != null && !frame.has("result") -> {
                    val data = error.optJSONObject("data")
                    val rawReason = data?.optString("reason").orEmpty()
                    val detailText = data?.optString("detail").orEmpty()
                    val messageText = error.optString("message").orEmpty()
                    val compacted =
                        rawReason == "compacted" ||
                            detailText.trimStart().startsWith("compacted:", ignoreCase = true) ||
                            messageText.trimStart().startsWith("compacted:", ignoreCase = true)
                    val reason =
                        when {
                            compacted -> "compacted"
                            rawReason in knownRpcReasons -> rawReason
                            code == -32601 -> "method_not_found"
                            else -> ""
                        }
                    // These two rejections close the card. Check optional identity echoes
                    // before discarding the envelope, without demanding positive success flags.
                    if ((rpc.method == "approval.respond" || rpc.method == "clarify.respond") &&
                        (reason == "not_found" || reason == "stale_generation")
                    ) {
                        val layers = listOfNotNull(frame, error, data)
                        val owners = layers.flatMap { listOfNotNull(it, it.optJSONObject("ref"), it.optJSONObject("payload")) }
                        if (layers.any { !it.matchesRequestScope(profile, rpc.sessionId) } ||
                            !owners.matchesReceiptProfileAliases(profile)
                        ) {
                            return emptyList<EventOutcome>() to { rpc.response.completeExceptionally(NativeReceiptScopeMismatch()) }
                        }
                    }
                    val refused =
                        rpc.method == "groups.send" &&
                            data?.opt("admitted") == false &&
                            matchesProfile(data) &&
                            matchesProfile(error) &&
                            matchesProfile(frame)
                    val exception = NativeGatewayRpcException(code, reason, groupNotAdmitted = refused)
                    rpc.retryAfterMs = rpcRetryAfterMillis(data, rpcTransportIssue(exception))
                    ({ rpc.response.completeExceptionally(exception) })
                }
                else -> ({ rpc.response.completeExceptionally(invalidReply()) })
            }
        return flushedSignals to completion
    }

    private fun restrictReplay(
        result: JSONObject,
        sessionId: String?,
    ) {
        val records = result.optJSONArray("events") ?: return
        val epoch = result.string("replay_epoch")
        val safe = JSONArray()
        for (index in 0 until records.length()) {
            val event = records.optJSONObject(index) ?: continue
            if (sessionId != null &&
                event.string("session_id") == sessionId &&
                event.string("replay_epoch") == epoch &&
                matchesProfile(event)
            ) {
                val eventType = event.string("type")
                when {
                    eventType == "btw.complete" || eventType == "background.complete" -> {
                        val payload = event.checkedSidePayload(profile, sessionId, epoch) ?: continue
                        safe.put(
                            JSONObject().apply {
                                put("type", eventType)
                                put("session_id", sessionId)
                                put("profile", profile)
                                put("replay_epoch", epoch)
                                event.nativeInteger("seq")?.let { put("seq", it) }
                                put("payload", payload)
                            },
                        )
                    }
                    eventType in moaEventTypes ->
                        safe.put(
                            JSONObject().apply {
                                put("type", eventType)
                                put("session_id", sessionId)
                                put("profile", profile)
                                put("replay_epoch", epoch)
                                event.nativeInteger("seq")?.let { put("seq", it) }
                                put("payload", sanitizeMoaPayload(eventType.orEmpty(), event.optJSONObject("payload") ?: JSONObject()))
                            },
                        )
                    eventType == "message.reaction" -> {
                        val sanitized = sanitizeMessageReactionPayload(event.optJSONObject("payload") ?: JSONObject())
                        if (sanitized != null) {
                            safe.put(
                                JSONObject().apply {
                                    put("type", "message.reaction")
                                    put("session_id", sessionId)
                                    put("profile", profile)
                                    put("replay_epoch", epoch)
                                    event.nativeInteger("seq")?.let { put("seq", it) }
                                    put("payload", sanitized)
                                },
                            )
                        }
                    }
                    else -> safe.put(event)
                }
            }
        }
        if (records.length() != safe.length()) {
            // A mixed-owner or mixed-epoch replay is a gap, never a partial success.
            result.put("truncated", true).put("snapshot_required", true).put("events", JSONArray())
        } else {
            result.put("events", safe)
        }
    }

    private data class EventOutcome(
        val directoryHint: DirectoryHint? = null,
        val groupHint: GroupChangeHint? = null,
        val btwSignal: BtwCompleteSignal? = null,
        val backgroundSignal: BackgroundCompleteSignal? = null,
        val moaSignal: MoaEventSignal? = null,
        val reactionSignal: MessageReactionSignal? = null,
        val catalogChanged: Boolean = false,
        val stepUpDelivery: Pair<((JSONObject) -> Unit), JSONObject>? = null,
    )

    private fun acceptEvent(params: JSONObject): EventOutcome {
        val type = params.string("type") ?: return EventOutcome()
        if (type == "gateway.ready" && readyEvent == null) {
            if (params.optJSONObject("payload") == null || params.string("session_id") != null) return EventOutcome()
            readyEvent = params
            // A protocol upgrade alone does not establish that the gateway is ready.
            connectionCheck?.success()
            ready.complete(Unit)
            return EventOutcome()
        }
        if (readyEvent == null || !matchesProfile(params)) return EventOutcome()
        if (type == "billing.step_up.verification") {
            val rawSid = params.opt("session_id")
            val validSid = rawSid == null || rawSid == JSONObject.NULL || (rawSid is String && rawSid.isEmpty())
            val callback =
                if (validSid) {
                    pending.values
                        .singleOrNull { it.method == "billing.step_up" && it.onStepUpVerification != null }
                        ?.onStepUpVerification
                } else {
                    null
                }
            val payload = if (callback != null) params.optJSONObject("payload")?.copyJson() else null
            if (payload != null && callback != null) {
                return EventOutcome(stepUpDelivery = callback to payload)
            }
            return EventOutcome()
        }
        if (type == "display.install.done") {
            val key = params.optJSONObject("payload")?.string("profile_key")
            if (key != null && key == install?.target) endInstall()
        }
        if (type == "request.cancel") {
            val request = params.optJSONObject("payload") ?: return EventOutcome()
            val cancelledId = extractJsonRpcRequestId(request)
            val cancelledMethod = request.string("method")
            val rawSession = params.opt("session_id") as? String
            if (params.has("session_id") &&
                rawSession == null ||
                !params.matchesRequestScope(profile, rawSession) ||
                !request.matchesRequestScope(profile, rawSession) ||
                request.has("method") &&
                cancelledMethod == null ||
                rawSession != null &&
                (rawSession != rawSession.trim() || rawSession.any(Char::isISOControl))
            ) {
                return EventOutcome()
            }
            val cancelSessionId = rawSession?.takeIf(String::isNotEmpty)
            if (cancelSessionId != null && cancelledId is String) {
                if (cancelledMethod == null || cancelledMethod == "plugin.request") {
                    pendingPhonePluginRequests[cancelledId]?.withdraw(
                        cancelSessionId,
                        cancelledId,
                        plugin = true,
                        method = cancelledMethod,
                    )
                }
                if (cancelledMethod == null || cancelledMethod.startsWith("device.")) {
                    bridge?.withdraw(
                        cancelSessionId,
                        cancelledId,
                        plugin = false,
                        method = cancelledMethod,
                    )
                }
            }
            if (cancelledId != null) {
                if (rawSession != "") cancelBufferedReverse(cancelledId, cancelledMethod, cancelSessionId)
                val owner = interactive[jsonRpcRequestIdKey(cancelledId)]
                if (owner != null &&
                    (cancelledMethod == null || cancelledMethod == owner.method) &&
                    (!params.has("session_id") || owner.session == cancelSessionId)
                ) {
                    withdrawInteractive(decline = false) { it === owner }
                }
                val waiting = install?.waiting
                if (waiting != null &&
                    rawSession.isNullOrEmpty() &&
                    (cancelledMethod == null || cancelledMethod == "display.install.sudo") &&
                    extractJsonRpcRequestId(waiting.frame) == cancelledId
                ) {
                    install?.waiting = null
                }
            }
        }
        if (type == "model_catalog.changed") {
            return EventOutcome(catalogChanged = params.isGlobalChange() && readyEvent?.authorityReady() == true)
        }
        val sessionId = params.string("session_id")
        if (sessionId != null) {
            return acceptScoped(ScopedFrame(sessionId, params))
        } else if (type == "sessions.changed" && params.isGlobalChange()) {
            val change = params.optJSONObject("payload")?.directoryHint(profile, connectionGeneration) ?: return EventOutcome()
            // Room and profile calls have no chat event consumer, even when a room keeps its lease for polling.
            handles.filterNot(workspaceHandles::containsKey).forEach { offer(it, params.copyJson()) }
            activityChanged()
            return EventOutcome(directoryHint = change)
        } else if (type == "groups.changed" && params.isGlobalChange() && readyEvent?.authorityReady() == true) {
            val payload = params.optJSONObject("payload") ?: return EventOutcome()
            val broadcastId = payload.string("broadcast_id")
            if (broadcastId != null) {
                if (!seenGroupBroadcasts.add(broadcastId)) return EventOutcome()
                if (seenGroupBroadcasts.size > 256) {
                    val oldest = seenGroupBroadcasts.iterator()
                    if (oldest.hasNext()) {
                        oldest.next()
                        oldest.remove()
                    }
                }
            }
            val roomIds =
                buildSet {
                    val array = payload.optJSONArray("room_ids")
                    if (array != null) {
                        for (index in 0 until array.length()) {
                            (array.opt(index) as? String)?.trim()?.takeIf(String::isNotEmpty)?.let(::add)
                        }
                    }
                    payload.string("room_id")?.let(::add)
                }
            return EventOutcome(groupHint = GroupChangeHint(profile, connectionGeneration, broadcastId, roomIds))
        }
        return EventOutcome()
    }

    private fun matchesProfile(frame: JSONObject): Boolean =
        listOfNotNull(frame, frame.optJSONObject("payload"), frame.optJSONObject("ref")).all {
            !it.has("profile") ||
                it.opt("profile") == profile
        }

    private fun matchesReplyProfile(
        method: String,
        result: JSONObject,
    ): Boolean {
        if (!matchesProfile(result)) return false
        if (method in projectWriteMethods ||
            method == "projects.for_cwd" ||
            method == "projects.list" ||
            method == "projects.tree" ||
            method == "projects.project_sessions"
        ) {
            return sameProjectProfile(result, profile)
        }
        if (readyEvent?.authorityReady() == false && (method == "session.create" || method == "session.resume")) {
            val info = result.optJSONObject("info")
            if (info?.has("profile_name") == true && info.opt("profile_name") != profile) return false
        }
        val fields =
            when (method) {
                "session.create", "session.resume", "session.info" -> listOf("pending", "prompts")
                "session.active_list", "session.list" -> listOf("sessions")
                "inbox.list" -> listOf("items")
                "subagent.roster" -> listOf("sessions", "tasks")
                "bot_delivery.list" -> listOf("deliveries", "items")
                "session.foreign.list" -> listOf("sessions", "items")
                else -> return true
            }
        return fields.all { key ->
            val rows = result.optJSONArray(key) ?: return@all true
            (0 until rows.length()).all { index ->
                val row = rows.optJSONObject(index) ?: return@all true
                if (!matchesProfile(row)) return@all false
                if (method == "subagent.roster" && key == "sessions") {
                    val nestedTasks = row.optJSONArray("tasks") ?: return@all true
                    (0 until nestedTasks.length()).all { taskIndex ->
                        nestedTasks.optJSONObject(taskIndex)?.let(::matchesProfile) != false
                    }
                } else {
                    true
                }
            }
        }
    }

    private fun matchesPendingApprovals(
        result: JSONObject,
        sessionId: String?,
    ): Boolean {
        val rows = result.optJSONArray("approvals") ?: return false
        return (0 until rows.length()).all { index ->
            rows.optJSONObject(index)?.let { matchesProfile(it) && (!it.has("session_id") || it.opt("session_id") == sessionId) } == true
        }
    }

    private fun currentRouter(): ServerRequestRouter? = serverRequestRouter ?: ServerRequestBridge.routerFor(accountIdentity)

    /** Socket lock held. Invalidate queued UI and any click already waiting for the socket lock. */
    private fun withdrawInteractive(
        decline: Boolean = true,
        match: (InteractiveOwner) -> Boolean,
    ) {
        for (owner in interactive.values.filter(match)) {
            interactive.remove(jsonRpcRequestIdKey(owner.id))
            owner.router.cancelRequest(profile, connectionGeneration, owner.id, owner.method, owner.session)
            if (decline && !isClosed) {
                socket?.send(buildJsonRpcNotShownErrorFrame(owner.id, method = owner.method).toString())
            }
        }
    }

    private fun endInstall() {
        val previous = install ?: return
        install = null
        previous.waiting?.let { declineReverseFrame(it.frame) }
        previous.prompt?.let { prompt -> withdrawInteractive { it === prompt } }
    }

    private fun confirmInstall(result: JSONObject) {
        val start = install ?: return
        val target = result.string("profile_key")
        if (result.opt("started") != true || target == null || start.target != null && start.target != target) {
            endInstall()
            return
        }
        start.accepted = true
        start.target = target
        desktopKey = target
        val held = start.waiting ?: return
        start.waiting = null
        if (!routeInteractive(held.frame, held.interactiveReceivedAt, held.retainedGrant)) declineReverseFrame(held.frame)
    }

    /** Normal cards need an actual prompt-bearing session lease, never a read-only or unrelated attach. */
    private fun routeInteractive(
        frame: JSONObject,
        received: Long? = null,
        retained: (() -> Boolean)? = null,
    ): Boolean {
        val method = frame.string("method") ?: return false
        if (method !in INTERACTIVE_SERVER_REQUEST_METHODS || readyEvent == null || isClosed) return false
        val router = currentRouter() ?: return false
        val transport = socket ?: return false
        val id = extractJsonRpcRequestId(frame) ?: return false
        val params = frame.optJSONObject("params") ?: return false
        val session = params.opt("session_id") as? String ?: return false
        if (!frame.matchesRequestScope(profile, session) ||
            !params.matchesRequestScope(profile, session) ||
            session != session.trim() ||
            session.any(Char::isISOControl)
        ) {
            return false
        }
        val grant = retained ?: router.retainGrant(accountIdentity, profile) ?: return false
        if (!grant()) return false
        val at = received ?: router.nowMs()
        val key = jsonRpcRequestIdKey(id)
        val existing = interactive[key]
        if (existing != null) {
            withdrawInteractive(decline = false) { it === existing }
            return false
        }
        val owner: InteractiveOwner
        val safeParams: JSONObject
        if (method == "display.install.sudo") {
            if (session.isNotEmpty()) return false
            val start = install ?: return false
            val target = params.string("profile_key") ?: return false
            if (!start.retained() || start.prompt != null || start.waiting != null) return false
            if (start.target == null) {
                // v1.0.8 starts an independent worker, so the prompt can race the install ACK.
                // The returned registry key is a private path and never reaches Compose.
                if (start.accepted || received != null) return false
                start.waiting = ScopedFrame("", frame, reverse = true, interactiveReceivedAt = at, retainedGrant = grant)
                return true
            }
            if (target != start.target) return false
            owner = InteractiveOwner(router, id, method, null, null) { install === start && start.target == target && start.retained() }
            start.prompt = owner
            safeParams = params.copyJson().put("profile_key", profile)
        } else {
            if (session.isEmpty()) return false
            val route = sessions[session]
            if (route?.replayGap == true) return false
            val handle =
                handles.firstOrNull {
                    it.receivePrompts &&
                        it !in workspaceHandles &&
                        it.subscription?.sessionId == session &&
                        (route == null || it.subscription?.replayEpoch == route.epoch)
                }
            if (handle == null) {
                val binder = attaching ?: return false
                if (received != null ||
                    !binder.handle.receivePrompts ||
                    binder.handle !in handles ||
                    binder.handle in workspaceHandles ||
                    binder.requested != null &&
                    binder.requested != session
                ) {
                    return false
                }
                binder
                    .record(ScopedFrame(session, frame, reverse = true, interactiveReceivedAt = at, retainedGrant = grant))
                    ?.let { declineReverseFrame(it.frame) }
                return true
            }
            val lease = handle.subscription ?: return false
            val claim = route?.execution
            owner =
                InteractiveOwner(router, id, method, session, handle) {
                    val current = sessions[session]
                    handle in handles &&
                        handle.subscription === lease &&
                        current?.replayGap != true &&
                        (current == null || current.epoch == lease.replayEpoch) &&
                        (claim == null || current?.execution == claim)
                }
            safeParams = params
        }
        interactive[key] = owner
        router.dispatch(method, id, safeParams, profile, accountIdentity, connectionGeneration, at) { reply ->
            synchronized(lock) {
                if (interactive[key] !== owner) return@synchronized false
                interactive.remove(key)
                if (socket !== transport || isClosed) return@synchronized false
                if (reply.has("result") && (!grant() || !owner.valid() || currentRouter() !== router)) {
                    transport.send(buildJsonRpcNotShownErrorFrame(id, method = method).toString())
                    return@synchronized false
                }
                transport.send(reply.toString())
            }
        }
        return true
    }

    private fun declineReverseFrame(frame: JSONObject) {
        if (isClosed) return
        val id = extractJsonRpcRequestId(frame) ?: return
        val method = frame.string("method")
        socket?.send(buildJsonRpcNotShownErrorFrame(id, method = method).toString())
    }

    private fun declineUndeliveredReverse(binding: Binding) {
        for (held in binding.frames) {
            if (held.reverse && !held.reverseSettled) {
                held.reverseSettled = true
                declineReverseFrame(held.frame)
            }
        }
    }

    private fun cancelBufferedReverse(
        cancelledId: Any,
        cancelledMethod: String?,
        cancelSessionId: String?,
    ) {
        val binder = attaching ?: return
        val targetKey = jsonRpcRequestIdKey(cancelledId)
        for (held in binder.frames) {
            if (!held.reverse || held.reverseSettled) continue
            val heldId = extractJsonRpcRequestId(held.frame) ?: continue
            if (jsonRpcRequestIdKey(heldId) != targetKey) continue
            if (cancelledMethod != null && held.frame.string("method") != cancelledMethod) continue
            if (cancelSessionId != null && held.sessionId != cancelSessionId) continue
            held.reverseSettled = true
        }
    }

    private fun acceptDesktopApproval(frame: JSONObject): Boolean {
        if (frame.has("result") || frame.has("error")) return false
        if (extractJsonRpcRequestId(frame) == null) return false
        val params = frame.optJSONObject("params") ?: return false
        val sessionId = params.string("session_id") ?: return false
        if (!frame.matchesRequestScope(profile, sessionId) ||
            !params.matchesRequestScope(profile, sessionId) ||
            params.string("request_id") == null
        ) {
            return false
        }
        val sandbox = params.optJSONObject("sandbox")
        val kind = params.string("kind") ?: sandbox?.string("kind")
        val path = params.string("path") ?: sandbox?.string("path")
        val host = params.string("host") ?: sandbox?.string("host")
        if (kind.equals("access", ignoreCase = true) && path == null) return false
        if (kind.equals("network", ignoreCase = true) && host == null) return false
        val recipient = controller(sessionId, "")
        if (recipient == null) {
            val binder = attaching?.takeIf { it.handle.receivePrompts } ?: return false
            binder.record(ScopedFrame(sessionId, frame, reverse = true))?.let { declineReverseFrame(it.frame) }
        } else {
            offer(recipient, frame.copyJson())
        }
        return true
    }

    private fun acceptReverse(frame: JSONObject): Boolean {
        if (readyEvent?.authorityReady() != true || frame.optJSONObject("params")?.let(::matchesProfile) != true) return false
        if (frame.has("result") || frame.has("error")) return false
        val id = frame.string("id")?.takeIf { it.startsWith("srq-") && it.length > 4 } ?: return false
        val sessionId = frame.optJSONObject("params")?.string("session_id") ?: return false
        if (!frame.matchesRequestScope(profile, sessionId) ||
            frame.optJSONObject("params")?.matchesRequestScope(profile, sessionId) != true
        ) {
            return false
        }
        val execution = sessions[sessionId]?.takeUnless { it.replayGap }?.execution
        val scoped = ScopedFrame(sessionId, frame, reverse = true, execution = execution)
        val delivered = if (execution != null) deliverReverse(scoped, id, execution) else false
        val binder = attaching?.takeIf { it.handle.receivePrompts }
        val recorded =
            if (!delivered && binder != null) {
                binder.record(scoped.copy(frame = frame.copyJson()))?.let { declineReverseFrame(it.frame) }
                true
            } else {
                false
            }
        return delivered || recorded
    }

    private fun deliverReverse(
        scoped: ScopedFrame,
        id: String,
        execution: NativeAdmission,
    ): Boolean {
        val route = sessions[scoped.sessionId] ?: return false
        val owner = controller(scoped.sessionId, route.epoch) ?: return false
        if (deliveredReverse[id] === owner) {
            return reverseRequests.matches(id, NativeGatewayReverseIdentity(scoped.sessionId, execution))
        }
        if (route.replayGap ||
            route.execution != execution ||
            !reverseRequests.remember(id, NativeGatewayReverseIdentity(scoped.sessionId, execution))
        ) {
            return false
        }
        deliveredReverse[id] = owner
        offer(owner, scoped.frame.copyJson())
        return true
    }

    private fun acceptBinding(
        binding: Binding,
        snapshot: JSONObject,
        flushedSignals: MutableList<EventOutcome>,
    ): Boolean {
        val sessionId =
            snapshot.string("session_id") ?: run {
                declineUndeliveredReverse(binding)
                return false
            }
        if (binding.handle.contract == NativeChatContract.PlainDesktop) {
            if (binding.handle !in handles) {
                declineUndeliveredReverse(binding)
                return true
            }
            if (binding.overflowedAll || sessionId in binding.overflowed) {
                declineUndeliveredReverse(binding)
                return false
            }
            withdrawInteractive { it.handle === binding.handle }
            binding.handle.subscription = NativeGatewaySubscription(sessionId, "")
            binding.frames
                .filter { it.sessionId == sessionId }
                .forEach { held ->
                    if (held.interactiveReceivedAt != null) {
                        if (!held.reverseSettled) {
                            held.reverseSettled =
                                routeInteractive(held.frame, held.interactiveReceivedAt, held.retainedGrant)
                        }
                    } else if (held.reverse) {
                        if (!held.reverseSettled && controller(sessionId, "") === binding.handle) {
                            held.reverseSettled = true
                            offer(binding.handle, held.frame)
                        }
                    } else {
                        offer(binding.handle, held.frame)
                    }
                }
            declineUndeliveredReverse(binding)
            return true
        }
        val epoch =
            snapshot.string("replay_epoch") ?: run {
                declineUndeliveredReverse(binding)
                return false
            }
        val sequence =
            snapshot.nativeInteger("last_sequence")?.takeIf { it >= 0L } ?: run {
                declineUndeliveredReverse(binding)
                return false
            }
        val previous = sessions[sessionId]
        if (previous != null && previous.epoch != epoch) broadcastGap(sessionId, previous, epoch, sequence)
        val oldEpochs = replayEpochs.adopt(sessionId, epoch)
        val route =
            SessionRoute(
                epoch,
                snapshot.string("subscription_id").orEmpty(),
                snapshot.activeAdmission(sessionId),
                sequence,
                oldEpochs,
                suggestions =
                    previous
                        ?.takeIf { it.epoch == epoch && !it.replayGap && it.sequence >= sequence }
                        ?.suggestions ?: SuggestionTrack(),
                inputSeen = snapshot.hasInputActivity() || previous?.epoch == epoch && previous.inputSeen,
            )
        if (previous?.epoch == epoch && previous.sequence > sequence) {
            route.sequence = previous.sequence
            route.execution = previous.execution
        } else {
            route.suggestions.observeQueue(snapshot)
        }
        if (previous?.epoch == epoch && previous.execution == route.execution) route.executionInput = previous.executionInput
        route.bindPhoneSubmission(sessionId, snapshot)
        sessions[sessionId] = route
        if (binding.handle !in handles) {
            declineUndeliveredReverse(binding)
            detachWhenUnused(sessionId)
            return true
        }
        withdrawInteractive { it.handle === binding.handle || it.session == sessionId && !it.valid() }
        binding.handle.subscription = NativeGatewaySubscription(sessionId, epoch)
        val buffered = binding.frames.filter { it.sessionId == sessionId }
        buffered.filterNot { it.reverse }.forEach { held ->
            if (held.frame.string("replay_epoch") == epoch) reduceLifecycle(sessionId, route, held.frame)
        }
        if (binding.overflowedAll || sessionId in binding.overflowed) {
            declineUndeliveredReverse(binding)
            offer(binding.handle, replayGap(sessionId, epoch, route.sequence))
        } else {
            val earlyGap =
                buffered.firstOrNull {
                    val observed = it.frame.string("replay_epoch")
                    val frameType = it.frame.string("type")
                    !it.reverse &&
                        frameType != "background.complete" &&
                        observed != null &&
                        observed != epoch &&
                        observed !in route.retiredEpochs
                }
            if (earlyGap != null) {
                declineUndeliveredReverse(binding)
                broadcastGap(
                    sessionId,
                    route,
                    checkNotNull(earlyGap.frame.string("replay_epoch")),
                    earlyGap.frame.nativeInteger("seq") ?: route.sequence,
                )
                return true
            }
            val otherExecution =
                buffered.any {
                    !it.reverse &&
                        it.frame.string("replay_epoch") == epoch &&
                        it.frame.string("type") in executionEdges &&
                        it.frame.nativeInteger("execution_generation")?.let { value -> value != route.execution?.generation } == true
                }
            buffered.forEach { held ->
                val frameType = held.frame.string("type")
                val heldEpoch = held.frame.string("replay_epoch")
                val isSideband = frameType == "background.complete" || frameType in moaEventTypes || frameType == "message.reaction"
                if (held.interactiveReceivedAt != null) {
                    if (!held.reverseSettled && !otherExecution) {
                        held.reverseSettled = routeInteractive(held.frame, held.interactiveReceivedAt, held.retainedGrant)
                    }
                } else if (held.reverse) {
                    if (!held.reverseSettled) {
                        val id = held.frame.string("id")
                        val proof = held.execution ?: if (otherExecution) null else route.execution
                        if (id != null && proof != null && deliverReverse(held, id, proof)) {
                            held.reverseSettled = true
                        }
                    }
                } else if (heldEpoch == epoch || frameType == "session.replay_gap" || (isSideband && heldEpoch == null)) {
                    if (held.pendingSidebandSignal) {
                        val payload = held.frame.optJSONObject("payload")?.copyJson() ?: JSONObject()
                        when {
                            frameType == "background.complete" ->
                                flushedSignals.add(
                                    EventOutcome(
                                        backgroundSignal =
                                            BackgroundCompleteSignal(
                                                profile,
                                                connectionGeneration,
                                                sessionId,
                                                payload,
                                                heldEpoch,
                                                held.frame.nativeInteger("seq"),
                                            ),
                                    ),
                                )
                            frameType != null && frameType in moaEventTypes ->
                                flushedSignals.add(
                                    EventOutcome(
                                        moaSignal = MoaEventSignal(profile, connectionGeneration, sessionId, frameType, payload),
                                    ),
                                )
                            frameType == "message.reaction" -> {
                                val rowId = payload.nativeInteger("row_id")
                                if (rowId != null && rowId > 0L) {
                                    val reactions = parseMessageReactions(payload.optJSONArray("reactions"))
                                    val role = (payload.opt("role") as? String)?.takeIf { it.isNotBlank() }
                                    flushedSignals.add(
                                        EventOutcome(
                                            reactionSignal =
                                                MessageReactionSignal(profile, connectionGeneration, sessionId, rowId, reactions, role),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                    offer(binding.handle, held.frame)
                }
            }
            if (buffered.any { !it.reverse && it.frame.string("replay_epoch") == epoch && it.frame.isActivityEdge() }) {
                activityChanged()
            }
        }
        declineUndeliveredReverse(binding)
        return true
    }

    private fun acceptScoped(scoped: ScopedFrame): EventOutcome {
        val frame = scoped.frame
        val sessionId = scoped.sessionId
        val route = sessions[sessionId]
        val type = frame.string("type")
        if (type == "btw.complete") {
            if (readyEvent?.authorityReady() != true || route == null || route.replayGap) return EventOutcome()
            val epoch = frame.string("replay_epoch")
            if (epoch != null && epoch != route.epoch) return EventOutcome()
            val safePayload = frame.checkedSidePayload(profile, sessionId, route.epoch) ?: return EventOutcome()
            val safeFrame =
                JSONObject().apply {
                    put("type", "btw.complete")
                    put("session_id", sessionId)
                    put("profile", profile)
                    if (epoch != null) put("replay_epoch", epoch)
                    frame.nativeInteger("seq")?.let { put("seq", it) }
                    put("payload", safePayload)
                }
            val recipients = subscribers(sessionId, route.epoch)
            recipients.forEach { offer(it, safeFrame.copyJson()) }
            return EventOutcome(
                btwSignal =
                    BtwCompleteSignal(
                        profile,
                        connectionGeneration,
                        sessionId,
                        safePayload.copyJson(),
                        epoch,
                        frame.nativeInteger("seq"),
                    ),
            )
        }
        if (type == "background.complete") {
            if (readyEvent?.authorityReady() != true) return EventOutcome()
            val epoch = frame.string("replay_epoch")
            if (route != null && (route.replayGap || (epoch != null && epoch != route.epoch))) return EventOutcome()
            val safePayload = frame.checkedSidePayload(profile, sessionId, route?.epoch) ?: return EventOutcome()
            val safeFrame =
                JSONObject().apply {
                    put("type", "background.complete")
                    put("session_id", sessionId)
                    put("profile", profile)
                    if (epoch != null) put("replay_epoch", epoch)
                    frame.nativeInteger("seq")?.let { put("seq", it) }
                    put("payload", safePayload)
                }
            if (route == null) {
                attaching?.record(ScopedFrame(sessionId, safeFrame, pendingSidebandSignal = true))
                return EventOutcome()
            }
            attaching?.record(ScopedFrame(sessionId, safeFrame.copyJson()))
            val recipients = subscribers(sessionId, route.epoch)
            recipients.forEach { offer(it, safeFrame.copyJson()) }
            return EventOutcome(
                backgroundSignal =
                    BackgroundCompleteSignal(
                        profile,
                        connectionGeneration,
                        sessionId,
                        safePayload.copyJson(),
                        epoch,
                        frame.nativeInteger("seq"),
                    ),
            )
        }
        if (type in moaEventTypes) {
            if (readyEvent?.authorityReady() != true) return EventOutcome()
            val epoch = frame.string("replay_epoch")
            val seq = frame.nativeInteger("seq")?.takeIf { it >= 0L }
            if (route != null) {
                if (route.replayGap) return EventOutcome()
                if (epoch != null) {
                    if (epoch in route.retiredEpochs) return EventOutcome()
                    if (epoch != route.epoch) {
                        if (seq != null) broadcastGap(sessionId, route, epoch, seq)
                        return EventOutcome()
                    }
                }
            }
            val safeType = checkNotNull(type)
            val safePayload = sanitizeMoaPayload(safeType, frame.optJSONObject("payload") ?: JSONObject())
            val safeFrame =
                JSONObject().apply {
                    put("type", safeType)
                    put("session_id", sessionId)
                    put("profile", profile)
                    if (epoch != null) put("replay_epoch", epoch)
                    if (seq != null) put("seq", seq)
                    put("payload", safePayload)
                }
            if (route == null) {
                attaching?.record(ScopedFrame(sessionId, safeFrame, pendingSidebandSignal = true))
                return EventOutcome()
            }
            attaching?.record(ScopedFrame(sessionId, safeFrame.copyJson()))
            if (seq != null) reduceLifecycle(sessionId, route, safeFrame)
            subscribers(sessionId, route.epoch).forEach { offer(it, safeFrame.copyJson()) }
            return EventOutcome(
                moaSignal = MoaEventSignal(profile, connectionGeneration, sessionId, safeType, safePayload.copyJson()),
            )
        }
        if (type == "message.reaction") {
            if (readyEvent?.authorityReady() != true) return EventOutcome()
            val epoch = frame.string("replay_epoch")
            val seq = frame.nativeInteger("seq")?.takeIf { it >= 0L }
            if (route != null) {
                if (route.replayGap) return EventOutcome()
                if (epoch != null) {
                    if (epoch in route.retiredEpochs) return EventOutcome()
                    if (epoch != route.epoch) {
                        if (seq != null) broadcastGap(sessionId, route, epoch, seq)
                        return EventOutcome()
                    }
                }
            }
            val safePayload = sanitizeMessageReactionPayload(frame.optJSONObject("payload") ?: JSONObject()) ?: return EventOutcome()
            val safeFrame =
                JSONObject().apply {
                    put("type", "message.reaction")
                    put("session_id", sessionId)
                    put("profile", profile)
                    if (epoch != null) put("replay_epoch", epoch)
                    if (seq != null) put("seq", seq)
                    put("payload", safePayload)
                }
            if (route == null) {
                attaching?.record(ScopedFrame(sessionId, safeFrame, pendingSidebandSignal = true))
                return EventOutcome()
            }
            attaching?.record(ScopedFrame(sessionId, safeFrame.copyJson()))
            if (seq != null) reduceLifecycle(sessionId, route, safeFrame)
            subscribers(sessionId, route.epoch).forEach { offer(it, safeFrame.copyJson()) }
            val rowId = safePayload.getLong("row_id")
            val reactions = parseMessageReactions(safePayload.optJSONArray("reactions"))
            val role = (safePayload.opt("role") as? String)?.takeIf { it.isNotBlank() }
            return EventOutcome(
                reactionSignal = MessageReactionSignal(profile, connectionGeneration, sessionId, rowId, reactions, role),
            )
        }
        attaching?.record(if (route == null) scoped else scoped.copy(frame = frame.copyJson()))
        if (readyEvent?.authorityReady() == false) {
            subscribers(sessionId, "").forEach { offer(it, frame.copyJson()) }
            return EventOutcome()
        }
        if (route == null) return EventOutcome()
        val epoch = frame.string("replay_epoch")
        if (type == "session.replay_gap") {
            val reported = frame.optJSONObject("payload")?.string("replay_epoch") ?: return EventOutcome()
            if (reported !in route.retiredEpochs) broadcastGap(sessionId, route, reported, route.sequence)
            return EventOutcome()
        }
        val sequence = frame.nativeInteger("seq")?.takeIf { it >= 0L } ?: return EventOutcome()
        if (epoch == null || epoch in route.retiredEpochs || route.replayGap) return EventOutcome()
        if (epoch != route.epoch) {
            broadcastGap(sessionId, route, epoch, sequence)
            return EventOutcome()
        }
        reduceLifecycle(sessionId, route, frame)
        val recipients = subscribers(sessionId, epoch)
        for (index in 1 until recipients.size) offer(recipients[index], frame.copyJson())
        recipients.firstOrNull()?.let { offer(it, frame) }
        if (frame.isActivityEdge()) activityChanged()
        return EventOutcome()
    }

    private fun subscribers(
        sessionId: String,
        epoch: String,
    ): List<NativeGatewayConnection> = handles.filter { it.subscription == NativeGatewaySubscription(sessionId, epoch) }

    private fun broadcastGap(
        sessionId: String,
        route: SessionRoute,
        epoch: String,
        sequence: Long,
    ) {
        if (route.replayGap) return
        route.replayGap = true
        withdrawInteractive { it.session == sessionId }
        subscribers(sessionId, route.epoch).forEach { offer(it, replayGap(sessionId, epoch, sequence)) }
    }

    private fun offer(
        handle: NativeGatewayConnection,
        frame: JSONObject,
    ) {
        if (!handle.inbox.trySend(frame).isSuccess && handle.inbox.close()) {
            lifetime.launch { release(handle, ApiException("连接已中断", retryable = true), discardBuffered = false) }
        }
    }

    private fun activityChanged() {
        handles.forEach { it.activity.trySend(Unit) }
    }

    private fun reduceLifecycle(
        sessionId: String,
        route: SessionRoute,
        event: JSONObject,
    ) {
        val sequence = event.nativeInteger("seq") ?: return
        if (sequence <= route.sequence) return
        route.sequence = sequence
        val previous = route.execution
        val type = event.string("type")
        val claim = event.nativeAdmission()
        val payload = event.optJSONObject("payload")
        if (type in executionEdges || type == "session.info" && payload?.hasInputActivity() == true) {
            route.inputSeen = true
        }
        if (type == "message.complete" &&
            claim != null &&
            claim == previous &&
            deviceEndpoint != null &&
            payload?.optBoolean("response_reused") == false
        ) {
            val ids = payload.optJSONObject("persisted_turn")?.optJSONArray("row_ids")
            if (ids != null && ids.length() in 1..4096) {
                val scope = PhoneCallScope(sessionId, route.epoch, claim)
                val rows = (0 until ids.length()).mapNotNull { (ids.opt(it) as? Number)?.toLong() }
                // Disk work must not hold the connection lock or block the next event.
                val endpoint = deviceEndpoint
                lifetime.launch(Dispatchers.IO) {
                    runCatching { phoneResultRows(endpoint.context, endpoint.owner, endpoint.profile, scope, rows) }
                }
            }
        }
        val updated =
            when {
                type == "message.start" && claim != null && (previous == null || claim.generation >= previous.generation) -> claim
                type == "message.complete" && claim == previous -> null
                type == "session.info" && payload?.opt("running") == false -> null
                type == "session.info" && payload?.opt("running") == true ->
                    payload.activeAdmission(sessionId)
                        ?: previous?.takeIf { it.generation == payload.nativeInteger("execution_generation") }
                else -> previous
            }
        if (previous != null && updated != previous) {
            detachPhone(sessionId, PhoneCallScope(sessionId, route.epoch, previous))
            withdrawInteractive { it.session == sessionId }
            reverseRequests.completeExecution(sessionId, previous)
            reverseOwners.entries.removeAll { (_, owner) -> owner.subscription?.sessionId == sessionId }
            deliveredReverse.entries.removeAll { (_, owner) -> owner.subscription?.sessionId == sessionId }
        }
        if (updated != previous) route.executionInput = null
        route.execution = updated
        if (type == "session.info" && payload != null) route.bindPhoneSubmission(sessionId, payload)
        route.suggestions.observe(event, updated)
        if (type == "request.cancel" && payload?.opt("method") == "clarify") {
            val id = payload.string("id") ?: return
            reverseRequests.complete(id, sessionId)
            if (reverseOwners[id]?.subscription?.sessionId == sessionId) reverseOwners.remove(id)
            if (deliveredReverse[id]?.subscription?.sessionId == sessionId) deliveredReverse.remove(id)
        }
    }

    override fun onFailure(
        webSocket: WebSocket,
        t: Throwable,
        response: Response?,
    ) {
        synchronized(lock) {
            if (!isClosed) connectionCheck?.socketFailed(t, response, opened = socket === webSocket)
        }
        val error =
            response
                ?.takeIf {
                    it.code != 101
                }?.let { gatewayHttpError(it.code, upgrading = true, retryAfterHeader = it.header("Retry-After")) }
        finish(error ?: ApiException("连接已中断", retryable = true))
    }

    override fun onClosing(
        webSocket: WebSocket,
        code: Int,
        reason: String,
    ) {
        unexpectedDisconnect(webSocket, code)
        val replyCode = if (code in 1000..1003 || code in 1007..1014 || code in 3000..4999) code else 1000
        webSocket.close(replyCode, null)
    }

    override fun onClosed(
        webSocket: WebSocket,
        code: Int,
        reason: String,
    ) {
        unexpectedDisconnect(webSocket, code)
    }

    private fun unexpectedDisconnect(
        webSocket: WebSocket,
        code: Int,
    ) {
        val (issue, error) =
            when (code) {
                1000, 1001, 4409, 4410 -> ServiceIssue.INTERRUPTED to ApiException("连接已中断", retryable = true)
                1003 -> ServiceIssue.INVALID_RESPONSE to ApiException("连接协议异常", httpCode = 502, retryable = false)
                1008, 4403 -> ServiceIssue.PERMISSION to ApiException("无权访问此服务", httpCode = 403, retryable = false)
                1011, 1012 -> ServiceIssue.SERVER to ApiException("服务暂不可用，请稍后重试", httpCode = 503, retryable = true)
                1013 -> ServiceIssue.RATE_LIMITED to ApiException("请求过于频繁，请稍后重试", httpCode = 429, retryable = true)
                4401 -> ServiceIssue.AUTHENTICATION to ApiException("登录已失效，请重新登录", httpCode = 401, retryable = false)
                4000 -> ServiceIssue.PERMISSION to ApiException("无权访问此服务", httpCode = 403, retryable = false)
                else -> ServiceIssue.INTERRUPTED to ApiException("连接已中断", retryable = true)
            }
        synchronized(lock) {
            if (!isClosed && socket === webSocket) {
                when (code) {
                    1000, 1001, 4409, 4410 -> Unit
                    4000 -> connectionCheck?.partial(issue)
                    else -> connectionCheck?.failure(issue)
                }
            }
        }
        finish(error)
    }

    fun close() {
        val active = finish(ApiException("连接已中断", retryable = true)) ?: return
        if (!active.close(1000, null)) active.cancel()
    }

    fun revoke() {
        finish(nativeAuthenticationChanged(), discardBuffered = true)?.cancel()
    }

    private fun finish(
        error: ApiException,
        discardBuffered: Boolean = false,
    ): WebSocket? {
        val (active, listeners, calls) =
            synchronized(lock) {
                if (isClosed) return null
                failure = error
                connectionCheck = null
                readyEvent = null
                currentReader = null
                supportsActivity = false
                supportsSessionIdentity = false
                deviceRequests = false
                lastDeclaration = null
                lastDeclarationConnections = false
                protocol = null
                consumers = 0
                sessions.clear()
                workspaceHandles.clear()
                reverseOwners.clear()
                deliveredReverse.clear()
                interactive.clear()
                install?.let {
                    it.waiting = null
                    it.prompt = null
                }
                install = null
                desktopKey = null
                seenGroupBroadcasts.clear()
                pendingPhonePluginRequests.clear()
                seenPhonePluginRequests.clear()
                attaching?.let {
                    it.frames.clear()
                    it.overflowed.clear()
                }
                attaching = null
                Triple(
                    socket.also { socket = null },
                    handles.toList().also { handles.clear() },
                    pending.values.toList().also { pending.clear() },
                )
            }
        revokePhoneAccess()
        (serverRequestRouter ?: ServerRequestBridge.routerFor(accountIdentity))?.onSocketClosed(profile, connectionGeneration)
        ready.completeExceptionally(error)
        listeners.forEach { it.terminate(error, discardBuffered) }
        calls.forEach { it.response.completeExceptionally(error.unknownAcceptance()) }
        lifetime.cancel()
        onUnused(this)
        return active
    }
}

private val moaEventTypes = setOf("moa.phase", "moa.progress", "moa.reference", "moa.aggregating")

private val sessionControlMutateOperations = setOf("model", "reasoning", "compress", "rewind")

private val authorityOnlyProfileWorkspaceMethods =
    setOf(
        "inbox.list",
        "session.active_list",
        "subagent.roster",
        "bot_delivery.list",
        "session.foreign.list",
        "session.foreign.preview",
        "session.foreign.import",
    )

private fun isAllowedSessionControlCall(
    method: String,
    params: JSONObject,
): Boolean =
    when (method) {
        "session.mutate" -> params.string("operation") in sessionControlMutateOperations
        "session.control" -> params.validGoalChange()
        "prompt.cancel" -> chatCallAllowed(NativeChatContract.SessionAuthority, method, params)
        "prompt.resolve_unknown" -> chatCallAllowed(NativeChatContract.SessionAuthority, method, params)
        "prompt.submit" -> params.validGoalContinuation()
        "config.set" -> params.string("key") == "service_tier"
        "file.attach",
        "media.attach_bytes",
        "image.attach_bytes",
        "pdf.attach",
        "slash.exec",
        "prompt.btw",
        "prompt.background",
        "prompt.resume_queue",
        "prompt.replace_queued",
        "prompt.steer_queued",
        "command.dispatch",
        "handoff.request",
        "handoff.state",
        "handoff.fail",
        "session.redirect",
        "message.react",
        "subagent.tail",
        "subagent.interrupt",
        -> true
        else -> false
    }

private val unboundCalls =
    setOf(
        "ping",
        "session.list",
        "session.info",
        "session.active_list",
        "session.create",
        "session.resume",
        "runtime.describe",
        "model.options",
        "subagent.roster",
        "bot_delivery.list",
        "session.foreign.list",
        "session.foreign.preview",
        "session.foreign.import",
    )
private val readOnlyCalls =
    unboundCalls.minus("session.create").minus("session.foreign.import") +
        setOf(
            "session.events.since",
            "session.control.read",
            "subagent.list",
            "subagent.tail",
            "handoff.state",
            "prompt.receipt",
            "config.get",
            "session.context_breakdown",
            "session.stats",
            "session.worktrees",
        )
private val nonMutatingCalls =
    readOnlyCalls +
        setOf(
            "config.get",
            "profiles.list",
            "profiles.describe",
            "projects.list",
            "projects.for_cwd",
            "projects.tree",
            "projects.project_sessions",
            "profiles.get_asset",
            "inbox.list",
            "approval.pending",
            "groups.capabilities",
            "groups.list",
            "groups.log",
            "groups.state",
            "groups.attachment.download",
        )
private val strictReplyMethods =
    projectWriteMethods +
        setOf(
            "groups.send",
            "profiles.describe",
            "projects.list",
            "projects.for_cwd",
            "projects.tree",
            "projects.project_sessions",
            "runtime.describe",
            "model.options",
            "session.context_breakdown",
            "session.stats",
            "session.worktrees",
            "subagent.roster",
            "subagent.tail",
            "bot_delivery.list",
            "inbox.list",
            "inbox.read",
            "approval.pending",
            "session.foreign.list",
            "session.foreign.preview",
        )
private val executionEdges = setOf("message.start", "message.complete")
private val activityEdges =
    executionEdges + setOf("approval.request", "approval.settled", "clarify.request", "clarify.settled", "request.cancel")

// RPC diagnostics can echo request data. Surface only documented machine reasons.
private val knownRpcReasons =
    setOf(
        "invalid_params",
        "not_found",
        "permission_denied",
        "unauthorized",
        "unauthenticated",
        "auth_required",
        "token_expired",
        "session_expired",
        "rate_limited",
        "rate_limit",
        "too_many_requests",
        "timeout",
        "gateway_timeout",
        "service_unavailable",
        "internal_error",
        "overloaded",
        "runtime_draining",
        "runtime_retired",
        "storage_unavailable",
        "stale_generation",
        "revision_conflict",
        "session_busy",
        "queue_full",
        "profile_mismatch",
        "profile_not_found",
        "profile_unavailable",
        "runtime_coordination_required",
        "unknown_execution",
        "admission_conflict",
        "unknown_method",
        "method_not_found",
        "unsupported_control",
        "command_unavailable",
        "steer_unavailable",
        "execution_not_ready",
        "session_idle",
        "admission_started",
        "compacted",
    ) + HostedConnectorErrorReason.entries.map { it.wireValue }

private fun String.isAttachmentUpload() =
    this == "image.attach_bytes" ||
        this == "media.attach_bytes" ||
        this == "pdf.attach" ||
        this == "file.attach" ||
        this == "groups.attachment.upload"

private fun JSONObject.string(key: String): String? = (opt(key) as? String)?.takeIf(String::isNotBlank)

private fun JSONObject.copyJson(): JSONObject = JSONObject(toString())

private fun JSONObject.authorityReady(): Boolean = optJSONObject("payload")?.opt("session_authority") == true

private fun JSONObject.isActivityEdge(): Boolean {
    val type = string("type")
    return type in activityEdges || (type == "session.info" && optJSONObject("payload")?.opt("running") is Boolean)
}

private fun JSONObject.isGlobalChange(): Boolean =
    (opt("session_id") == null || opt("session_id") == "") &&
        !has("seq") &&
        !has("admission_id") &&
        !has("execution_generation") &&
        optJSONObject("payload") != null

private fun replayGap(
    sessionId: String,
    epoch: String,
    sequence: Long,
): JSONObject =
    JSONObject()
        .put("type", "session.replay_gap")
        .put("session_id", sessionId)
        .put("payload", JSONObject().put("replay_epoch", epoch).put("latest_seq", sequence))

private fun ApiException.unknownAcceptance() = ApiException(message.orEmpty(), httpCode, retryable, maybeAccepted = true)

private fun invalidReply() = ApiException("连接已中断", retryable = true, maybeAccepted = true)

private fun permissionDenied() = NativeGatewayRpcException(4003, "permission_denied")

private fun disconnected() = ApiException("连接已中断", retryable = true)
