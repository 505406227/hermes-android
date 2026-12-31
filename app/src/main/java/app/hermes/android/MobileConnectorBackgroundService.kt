package app.hermes.android

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal const val CONNECTOR_BG_CHANNEL_ID = "hermes_mobile_connector_bg"
internal const val CONNECTOR_BG_NOTIFICATION_ID = 710_391
internal const val DEFAULT_MAX_CONNECTOR_CONCURRENCY = 1
internal const val CONNECTOR_FGS_QUOTA_WINDOW_MS = 24L * 60L * 60L * 1_000L
internal const val CONNECTOR_DATA_SYNC_QUOTA_MIN_SDK = 35
private const val CONNECTOR_BG_LOG_TAG = "HermesConnectorBg"
private const val CONNECTOR_FGS_QUOTA_PREFS = "hermes_mobile_connector_fgs_quota_v1"
private const val CONNECTOR_FGS_QUOTA_KEY = "datasync_exhausted_v1"
private const val MAX_CONNECTOR_FGS_QUOTA_JSON_CHARS = 1_024
private const val MAX_FOREGROUND_HANDOFF_QUEUE = 64
internal const val ACTION_CONNECTOR_BG_START = "app.hermes.android.ACTION_CONNECTOR_BG_START"
internal const val ACTION_CONNECTOR_BG_STOP = "app.hermes.android.ACTION_CONNECTOR_BG_STOP"
internal const val ACTION_CONNECTOR_BG_WAKE_POLL = "app.hermes.android.ACTION_CONNECTOR_BG_WAKE_POLL"
internal const val EXTRA_STARTED_AS_FOREGROUND = "started_as_foreground"
internal const val EXTRA_STOP_ORIGIN = "stop_origin"
internal const val EXTRA_STOP_ACCOUNT_IDENTITY = "stop_account_identity"
internal const val EXTRA_STOP_DEVICE_ID = "stop_device_id"
internal const val EXTRA_STOP_BOT_PROFILE = "stop_bot_profile"
internal const val EXTRA_START_ORIGIN = "start_origin"
internal const val EXTRA_START_ACCOUNT_IDENTITY = "start_account_identity"
internal const val EXTRA_START_DEVICE_ID = "start_device_id"
internal const val EXTRA_START_BOT_PROFILE = "start_bot_profile"
internal const val EXTRA_START_SEQUENCE = "start_sequence"
internal const val EXTRA_START_SESSION_EPOCH = "start_session_epoch"

internal fun resolveConnectorBgStartIntentSubject(
    intentOrigin: String?,
    intentAccountIdentity: String?,
    intentDeviceId: String?,
    intentBotProfile: String?,
): MobileGrantSubject? {
    if (intentOrigin.isNullOrBlank() ||
        intentAccountIdentity.isNullOrBlank() ||
        intentDeviceId.isNullOrBlank() ||
        intentBotProfile.isNullOrBlank()
    ) {
        return null
    }
    return runCatching {
        MobileGrantSubject(
            serverOrigin = intentOrigin.trim().removeSuffix("/"),
            accountIdentity = intentAccountIdentity,
            deviceId = intentDeviceId,
            botProfile = intentBotProfile,
        )
    }.getOrNull()
}

internal fun invalidateConnectorBgStartIfRejected(
    intentOrigin: String?,
    intentAccountIdentity: String?,
    intentDeviceId: String?,
    intentBotProfile: String?,
    intentStartSequence: Long,
    bindingSubject: MobileGrantSubject?,
) {
    if (intentStartSequence <= 0L) return
    val target =
        resolveConnectorBgStartIntentSubject(
            intentOrigin = intentOrigin,
            intentAccountIdentity = intentAccountIdentity,
            intentDeviceId = intentDeviceId,
            intentBotProfile = intentBotProfile,
        )
            ?: bindingSubject
            ?: return
    MobileConnectorBackgroundRegistry.invalidateStartIntentsIfLatest(target, intentStartSequence)
}

internal fun dispatchConnectorBgStartIntent(
    subject: MobileGrantSubject,
    resetEpoch: Long,
    startAction: (seq: Long) -> Unit,
): Boolean {
    val seq = MobileConnectorBackgroundRegistry.beginStartIntent(subject)
    return try {
        startAction(seq)
        true
    } catch (_: ForegroundServiceStartNotAllowedException) {
        MobileConnectorBackgroundRegistry.markFgsUnavailable(
            reason = ConnectorFgsUnavailableReason.SYSTEM_REFUSED,
            expectedResetEpoch = resetEpoch,
        )
        MobileConnectorBackgroundRegistry.invalidateStartIntentsIfLatest(subject, seq)
        false
    } catch (_: SecurityException) {
        MobileConnectorBackgroundRegistry.markFgsUnavailable(
            reason = ConnectorFgsUnavailableReason.SYSTEM_REFUSED,
            expectedResetEpoch = resetEpoch,
        )
        MobileConnectorBackgroundRegistry.invalidateStartIntentsIfLatest(subject, seq)
        false
    } catch (_: IllegalStateException) {
        MobileConnectorBackgroundRegistry.markFgsUnavailable(
            reason = ConnectorFgsUnavailableReason.SYSTEM_REFUSED,
            expectedResetEpoch = resetEpoch,
        )
        MobileConnectorBackgroundRegistry.invalidateStartIntentsIfLatest(subject, seq)
        false
    } catch (error: Exception) {
        MobileConnectorBackgroundRegistry.invalidateStartIntentsIfLatest(subject, seq)
        throw error
    }
}

internal fun shouldApplyConnectorBgStart(
    intentOrigin: String?,
    intentAccountIdentity: String?,
    intentDeviceId: String?,
    intentBotProfile: String?,
    intentStartSequence: Long,
    intentSessionEpoch: Long,
    binding: ConnectorBackgroundBinding?,
    expectedLatestSubject: MobileGrantSubject?,
    latestStartSequence: Long,
): Boolean {
    if (binding == null || !binding.current) return false
    val anyIdentityPresent =
        !intentOrigin.isNullOrBlank() ||
            !intentAccountIdentity.isNullOrBlank() ||
            !intentDeviceId.isNullOrBlank() ||
            !intentBotProfile.isNullOrBlank()
    if (anyIdentityPresent) {
        if (intentOrigin.isNullOrBlank() ||
            intentAccountIdentity.isNullOrBlank() ||
            intentDeviceId.isNullOrBlank() ||
            intentBotProfile.isNullOrBlank()
        ) {
            return false
        }
        val matches =
            intentOrigin.trim().removeSuffix("/") == binding.subject.normalizedOrigin &&
                intentAccountIdentity == binding.subject.accountIdentity &&
                intentDeviceId == binding.subject.deviceId &&
                intentBotProfile == binding.subject.botProfile
        if (!matches) return false
    }
    if (intentStartSequence > 0L) {
        if (intentStartSequence != latestStartSequence) return false
        if (expectedLatestSubject != null && !binding.subject.matches(expectedLatestSubject)) return false
    }
    if (intentSessionEpoch >= 0L && binding.sessionEpochProvider() != intentSessionEpoch) {
        return false
    }
    return true
}

internal const val EXTRA_STOP_GENERATION = "stop_generation"
internal const val EXTRA_STOP_TOKEN = "stop_token"

internal fun buildConnectorBgStopIntent(
    context: Context,
    subject: MobileGrantSubject,
    generation: Long,
    stopToken: String,
): Intent =
    Intent(ACTION_CONNECTOR_BG_STOP)
        .setComponent(ComponentName(context, MobileConnectorBackgroundService::class.java))
        .setData(Uri.fromParts("hermes-bg-stop", stopToken, null))
        .putExtra(EXTRA_STOP_ORIGIN, subject.normalizedOrigin)
        .putExtra(EXTRA_STOP_ACCOUNT_IDENTITY, subject.accountIdentity)
        .putExtra(EXTRA_STOP_DEVICE_ID, subject.deviceId)
        .putExtra(EXTRA_STOP_BOT_PROFILE, subject.botProfile)
        .putExtra(EXTRA_STOP_GENERATION, generation)
        .putExtra(EXTRA_STOP_TOKEN, stopToken)

internal fun shouldApplyConnectorBgStop(
    intentOrigin: String?,
    intentAccountIdentity: String?,
    intentDeviceId: String?,
    intentBotProfile: String?,
    intentGeneration: Long,
    activeSubject: MobileGrantSubject?,
    activeGeneration: Long,
    intentStopToken: String? = null,
    activeStopToken: String? = null,
): Boolean {
    if (activeSubject == null || activeGeneration <= 0L || intentGeneration != activeGeneration) return false
    if (activeStopToken != null && intentStopToken != activeStopToken) return false
    if (intentOrigin.isNullOrBlank() ||
        intentAccountIdentity.isNullOrBlank() ||
        intentDeviceId.isNullOrBlank() ||
        intentBotProfile.isNullOrBlank()
    ) {
        return false
    }
    return intentOrigin.trim().removeSuffix("/") == activeSubject.normalizedOrigin &&
        intentAccountIdentity == activeSubject.accountIdentity &&
        intentDeviceId == activeSubject.deviceId &&
        intentBotProfile == activeSubject.botProfile
}

internal data class ConnectorBackgroundEligibility(
    val canRunInBackground: Boolean,
    val canRunWhileLocked: Boolean,
    val canRunNow: Boolean,
    val eligibleCapabilities: Set<MobileCapability>,
    val wireRegistration: ConnectorWireRegistration,
)

/**
 * Evaluates whether the mobile connector may poll/execute in the background right now.
 * Strictly enforces `MobileCapabilityGrant.allowBackground` and `allowScreenLocked`,
 * and honors explicit `MobileGrantDuration.DENY` overrides.
 */
internal fun evaluateConnectorBackgroundEligibility(
    store: MobileGrantStore,
    subject: MobileGrantSubject,
    screenUnlocked: Boolean,
    nowWallMs: Long = System.currentTimeMillis(),
    availableCalendarIds: Set<String> = emptySet(),
    calendarAliasResolver: (String, Boolean) -> ConnectorCalendarAlias = { id, writable ->
        ConnectorCalendarAlias(id = id, title = id, writable = writable)
    },
    writableCalendarIds: Set<String> = emptySet(),
): ConnectorBackgroundEligibility {
    val activeCap = store.activeSessionScopeCap(subject)
    if (activeCap != null && !activeCap.allowBackground) {
        return ConnectorBackgroundEligibility(
            canRunInBackground = false,
            canRunWhileLocked = false,
            canRunNow = false,
            eligibleCapabilities = emptySet(),
            wireRegistration = ConnectorWireRegistration.empty(),
        )
    }
    val active = store.activeGrantsFor(subject, nowWallMs)
    val deniedCapabilities =
        active
            .filter { it.duration == MobileGrantDuration.DENY }
            .mapTo(mutableSetOf()) { it.capability }
    val permitting =
        active.filter { grant ->
            grant.isPermittingAt(nowWallMs) && grant.capability !in deniedCapabilities
        }
    val backgroundGrants = permitting.filter { it.allowBackground }
    val lockedGrants = backgroundGrants.filter { it.allowScreenLocked }
    val activeNowGrants = if (screenUnlocked) backgroundGrants else lockedGrants
    val wire =
        ConnectorWireRegistration.fromActiveGrants(
            grants = active,
            availableCalendarIds = availableCalendarIds,
            calendarAliasResolver = calendarAliasResolver,
            writableCalendarIds = writableCalendarIds,
        )
    return ConnectorBackgroundEligibility(
        canRunInBackground = backgroundGrants.isNotEmpty(),
        canRunWhileLocked = lockedGrants.isNotEmpty(),
        canRunNow = activeNowGrants.isNotEmpty(),
        eligibleCapabilities = activeNowGrants.mapTo(mutableSetOf()) { it.capability },
        wireRegistration = wire,
    )
}

internal sealed interface ConnectorBackgroundExecResult {
    data object Completed : ConnectorBackgroundExecResult

    data object SkippedRevoked : ConnectorBackgroundExecResult

    data object SkippedIneligible : ConnectorBackgroundExecResult

    data class Failed(
        val reason: String,
    ) : ConnectorBackgroundExecResult
}

internal fun hasForegroundPermittingGrant(
    store: MobileGrantStore,
    subject: MobileGrantSubject,
    capability: MobileCapability,
    nowWallMs: Long,
    operation: String? = null,
): Boolean {
    if (store.isRetired(subject)) return false
    val active = store.activeGrantsFor(subject, nowWallMs)
    val denied = active.filter { it.duration == MobileGrantDuration.DENY }.mapTo(mutableSetOf()) { it.capability }
    if (capability in denied) return false
    val requiredOpType = if (operation != null) connectorOperationMapping(operation)?.second ?: return false else null
    return active.any { grant ->
        grant.capability == capability &&
            grant.isPermittingAt(nowWallMs) &&
            (requiredOpType == null || requiredOpType in grant.effectiveSupportedOperations())
    }
}

internal interface ConnectorBackgroundTransport {
    fun resetRegistrationCache() {}

    suspend fun syncRegistration(registration: ConnectorWireRegistration)

    suspend fun claimPending(): List<MobileClaimedRequest>

    suspend fun executeAndSubmit(
        request: MobileClaimedRequest,
        screenUnlocked: Boolean,
    ): ConnectorBackgroundExecResult

    suspend fun executeAndSubmit(
        request: MobileClaimedRequest,
        screenUnlocked: Boolean,
        expectedSessionEpoch: Long?,
    ): ConnectorBackgroundExecResult = executeAndSubmit(request, screenUnlocked)
}

internal fun connectorOperationMapping(operation: String): Pair<MobileCapability, MobileOperationType>? =
    when (operation.trim().lowercase()) {
        "calendar.events" -> MobileCapability.CALENDAR to MobileOperationType.READ
        "calendar.create" -> MobileCapability.CALENDAR to MobileOperationType.CREATE
        "reminders.list" -> MobileCapability.REMINDERS to MobileOperationType.READ
        "reminders.create" -> MobileCapability.REMINDERS to MobileOperationType.CREATE
        "reminders.complete",
        "reminders.update",
        -> MobileCapability.REMINDERS to MobileOperationType.UPDATE
        "alarms.list" -> MobileCapability.REMINDERS to MobileOperationType.READ
        "alarms.create",
        "timers.start",
        -> MobileCapability.REMINDERS to MobileOperationType.CREATE
        "alarms.cancel" -> MobileCapability.REMINDERS to MobileOperationType.DELETE
        "location.current" -> MobileCapability.LOCATION to MobileOperationType.READ
        "contacts.search" -> MobileCapability.CONTACTS to MobileOperationType.READ
        "health.summary" -> MobileCapability.HEALTH to MobileOperationType.READ
        "health.log" -> MobileCapability.HEALTH to MobileOperationType.CREATE
        else -> null
    }

internal fun connectorOperationCapability(operation: String): MobileCapability? = connectorOperationMapping(operation)?.first

internal fun connectorWriteTargetKey(request: MobileClaimedRequest): String? {
    val operation = request.operation.trim().lowercase()
    val (capability, opType) = connectorOperationMapping(operation) ?: return null
    if (opType == MobileOperationType.READ) return null
    val args = request.arguments

    fun optText(key: String): String? = (args.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
    return when (operation) {
        "calendar.create" -> {
            val eventId = optText("event_id")
            val calendarId = optText("calendar_id")
            when {
                eventId != null -> "calendar:event:$eventId"
                calendarId != null -> "calendar:id:$calendarId"
                else -> "calendar:op:$operation"
            }
        }
        "reminders.create" -> {
            val listId = optText("list_id")
            val listName = optText("list")
            when {
                listId != null -> "reminders:list:$listId"
                listName != null -> "reminders:list-name:${listName.lowercase()}"
                else -> "reminders:op:$operation"
            }
        }
        "reminders.update",
        "reminders.complete",
        -> {
            val itemId = optText("id")
            val listId = optText("list_id")
            val listName = optText("list")
            when {
                itemId != null -> "reminders:item:$itemId"
                listId != null -> "reminders:list:$listId"
                listName != null -> "reminders:list-name:${listName.lowercase()}"
                else -> "reminders:op:$operation"
            }
        }
        "alarms.cancel" -> {
            val alarmId = optText("id")
            if (alarmId != null) "alarms:item:$alarmId" else "alarms:op:$operation"
        }
        else -> "${capability.name.lowercase()}:op:$operation"
    }
}

internal fun requiresForegroundConfirmation(
    store: MobileGrantStore,
    subject: MobileGrantSubject,
    operation: String,
    nowWallMs: Long,
): Boolean {
    if (store.isRetired(subject)) return false
    val (capability, opType) = connectorOperationMapping(operation) ?: return false
    val active = store.activeGrantsFor(subject, nowWallMs)
    if (active.any { it.duration == MobileGrantDuration.DENY && it.capability == capability }) return false
    val permitting =
        active.filter {
            it.isPermittingAt(nowWallMs) && it.capability == capability && opType in it.allowedOperations
        }
    if (permitting.isEmpty()) return false
    if (permitting.any { it.allowBackground && it.effectiveConfirmationMode(opType) == MobileConfirmationMode.AUTO_IN_SCOPE }) {
        return false
    }
    return permitting.any { it.effectiveConfirmationMode(opType) == MobileConfirmationMode.ALWAYS_ASK || !it.allowBackground }
}

internal fun isSameConnectorBinding(
    a: ConnectorBackgroundBinding,
    b: ConnectorBackgroundBinding,
): Boolean =
    a === b ||
        (
            a.subject.matches(b.subject) &&
                a.deviceId == b.deviceId &&
                a.store === b.store &&
                a.coordinator === b.coordinator &&
                a.transport === b.transport
        )

internal data class ConnectorBackgroundBinding(
    val subject: MobileGrantSubject,
    val deviceId: String,
    val store: MobileGrantStore,
    val coordinator: MobileExecutionCoordinator,
    val transport: ConnectorBackgroundTransport,
    val phoneLock: PhoneLock,
    val availableCalendarIds: () -> Set<String> = { emptySet() },
    val calendarAliasResolver: (String, Boolean) -> ConnectorCalendarAlias = { id, writable ->
        ConnectorCalendarAlias(id = id, title = id, writable = writable)
    },
    val writableCalendarIds: () -> Set<String> = { emptySet() },
    val onAuthExpired: () -> Unit = {},
    val isRegistrationActive: () -> Boolean = { true },
    val isPaused: () -> Boolean = { false },
    val sessionEpochProvider: () -> Long = { store.sessionEpochFor(subject) },
) {
    private val original = MobileProfileSessions.capture(subject.normalizedOrigin, subject.accountIdentity, subject.botProfile)

    val current: Boolean get() = original.current && !store.isRetired(subject) && isRegistrationActive() && !isPaused()
}

/**
 * Pure-Kotlin background connector execution engine driving [MobileConnectorBackgroundService].
 *
 * Guarantees:
 * - Never polls or executes without explicit `allowBackground` (and `allowScreenLocked` when locked).
 * - Immediately stops & cancels in-flight leases when grants are revoked or screen locks without `allowScreenLocked`.
 * - Enforces #41 zero-scope-churn rule via [ConnectorWireRegistration.planRemoteSync] (`SKIP_UNCHANGED` / `DEFER_UNTIL_IDLE` / `SYNC_IMMEDIATELY`).
 * - Honors [MobileExecutionCoordinator.isRequestRevoked] tombstone fence so revoked requests never replay.
 */
internal class ConnectorBackgroundRuntime(
    private val binding: ConnectorBackgroundBinding,
    private val scope: CoroutineScope,
    private val clockWallMs: () -> Long = System::currentTimeMillis,
    private val basePollIntervalMs: Long = 2_000L,
    private val maxPollIntervalMs: Long = 30_000L,
    private val maxConcurrentRequests: Int = DEFAULT_MAX_CONNECTOR_CONCURRENCY,
    private val onStatusChanged: (ConnectorBackgroundEligibility) -> Unit = {},
    private val onShouldStopSelf: () -> Unit = {},
) : Closeable {
    init {
        require(maxConcurrentRequests >= 1) { "maxConcurrentRequests must be >= 1" }
    }

    private class RefCountedMutex {
        val mutex = Mutex()
        var waiters: Int = 0
    }

    private val stateLock = Any()
    private val syncMutex = Mutex()
    private val dispatchSemaphore = Semaphore(maxConcurrentRequests)
    private val writeTargetLocksLock = Any()
    private val writeTargetLocks = HashMap<String, RefCountedMutex>()
    private val started = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val wakeChannel = Channel<Unit>(Channel.CONFLATED)
    private val inFlightJobs = ConcurrentHashMap<String, Job>()
    private val claimedBatchIds = ConcurrentHashMap.newKeySet<String>()
    private val claimedBatchCapabilities = ConcurrentHashMap<String, MobileCapability>()
    private val stopFenceEpoch = AtomicLong(0L)

    private var lastSyncedWire: ConnectorWireRegistration? = null
    private var lastConfirmedSyncWallMs: Long? = null
    private var everAttemptedSync: Boolean = false
    private var deferredWireSync: Boolean = false
    private var deferredStopAfterIdle: Boolean = false
    private var tokenRejectedOnce: Boolean = false
    private var retryNotBeforeMs: Long = 0L
    private var pollLoopJob: Job? = null
    private var storeSubscription: AutoCloseable? = null
    private var lockSubscription: AutoCloseable? = null

    val isRunning: Boolean
        get() = started.get() && !stopped.get()

    val inFlightCount: Int
        get() = inFlightJobs.size

    internal fun snapshotInFlightAndClaimedIds(): Set<String> = (inFlightJobs.keys + claimedBatchIds).toSet()

    fun isBoundTo(candidate: ConnectorBackgroundBinding): Boolean = isSameConnectorBinding(binding, candidate)

    fun start(): Boolean {
        if (stopped.get() || !binding.current) return false
        val eligibility = currentEligibility(binding.phoneLock.unlocked())
        if (!eligibility.canRunNow) {
            onShouldStopSelf()
            return false
        }
        if (!started.compareAndSet(false, true)) {
            nudgePoll()
            return true
        }
        onStatusChanged(eligibility)
        storeSubscription =
            binding.store.addListener { changedSubject ->
                if (changedSubject == null || changedSubject.matches(binding.subject)) {
                    handlePolicyOrLockChange(screenUnlocked = binding.phoneLock.unlocked())
                }
            }
        lockSubscription =
            binding.phoneLock.observe {
                handlePolicyOrLockChange(screenUnlocked = false)
            }
        pollLoopJob =
            scope.launch {
                runPollLoop()
            }
        return true
    }

    fun nudgePoll() {
        if (isRunning) {
            wakeChannel.trySend(Unit)
        }
    }

    private suspend fun <T> withWriteTargetLock(
        key: String?,
        block: suspend () -> T,
    ): T {
        if (key == null) return block()
        val entry =
            synchronized(writeTargetLocksLock) {
                writeTargetLocks.getOrPut(key) { RefCountedMutex() }.also { it.waiters++ }
            }
        return try {
            entry.mutex.withLock { block() }
        } finally {
            synchronized(writeTargetLocksLock) {
                entry.waiters--
                if (entry.waiters == 0 && writeTargetLocks[key] === entry) {
                    writeTargetLocks.remove(key)
                }
            }
        }
    }

    private fun hasDeferredFlush(): Boolean = synchronized(stateLock) { deferredWireSync || deferredStopAfterIdle }

    /**
     * Executes one bounded sync + claim + execute pass (also directly callable from unit tests).
     * Keep [awaitBatch] = true by default to preserve sequential batch ordering and pause-fencing.
     * Opt in to [awaitBatch] = false so a slow request in batch 1 does not block batch 2 from
     * claiming and dispatching independent targets concurrently.
     */
    suspend fun pollOnce(awaitBatch: Boolean = true): Int {
        if (stopped.get() || !binding.current) return 0
        val unlocked = binding.phoneLock.unlocked()
        val eligibility = currentEligibility(unlocked)
        if (!eligibility.canRunNow) {
            stopAndSyncIfNarrowed(eligibility)
            return 0
        }
        onStatusChanged(eligibility)
        if (!syncWireRegistrationIfNeeded()) {
            return 0
        }

        if (stopped.get() || !binding.current) return 0
        if (MobileConnectorBackgroundRegistry.isForegroundReceiverActiveFor(binding.subject)) return 0
        if (!MobileConnectorBackgroundRegistry.tryBeginPendingClaim(binding.subject)) return 0
        val claimEpoch = stopFenceEpoch.get()
        val claimSessionEpoch = binding.sessionEpochProvider()
        val claimObservedSec = clockWallMs() / 1_000.0
        val grantsAtClaim: MobileClaimGrants
        val claimed =
            try {
                grantsAtClaim = binding.store.claimGrants(binding.subject, clockWallMs())
                binding.transport.claimPending().map { it.withClaimedAtIfMissing(claimObservedSec) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: MobileDeviceTokenRequiredException) {
                binding.onAuthExpired()
                stopInternal()
                return 0
            } catch (_: MobileDeviceTokenRejectedException) {
                val shouldRetry = handleDeviceTokenRejected()
                if (!shouldRetry) stopInternal()
                return 0
            } catch (busy: MobileConnectorBusyException) {
                recordRetryAfter(busy.retryAfterMs)
                return 0
            } catch (protocol: MobileConnectorProtocolException) {
                val code = protocol.httpCode
                when {
                    code == 401 -> {
                        binding.onAuthExpired()
                        stopInternal()
                    }
                    code == 403 -> {
                        val shouldRetry = handleDeviceTokenRejected()
                        if (!shouldRetry) stopInternal()
                    }
                    code == 429 || code in 500..599 -> recordRetryAfter(protocol.retryAfterMs)
                    else -> stopInternal()
                }
                return 0
            } catch (api: ApiException) {
                val code = api.httpCode
                when {
                    code == 401 -> {
                        binding.onAuthExpired()
                        stopInternal()
                    }
                    code == 403 -> {
                        val shouldRetry = handleDeviceTokenRejected()
                        if (!shouldRetry) stopInternal()
                    }
                    code == 0 || code == 429 || code in 500..599 ->
                        recordRetryAfter(retryAfterMillis(api.retryAfterHeader, null))
                    else -> stopInternal()
                }
                return 0
            } catch (_: IOException) {
                return 0
            } finally {
                MobileConnectorBackgroundRegistry.endPendingClaim(binding.subject)
            }
        synchronized(stateLock) {
            tokenRejectedOnce = false
            retryNotBeforeMs = 0L
        }
        if (stopped.get() ||
            !binding.current ||
            stopFenceEpoch.get() != claimEpoch ||
            binding.sessionEpochProvider() != claimSessionEpoch
        ) {
            binding.coordinator.recordRevokedFence(binding.subject, claimed.map { it.id }, clockWallMs())
            return 0
        }
        val newlyClaimed = claimed.filterNot { inFlightJobs.containsKey(it.id) }
        newlyClaimed.forEach { request ->
            binding.coordinator.registerClaimedLease(
                binding.subject,
                request.id,
                request.lease,
                clockWallMs(),
                connectorOperationCapability(request.operation)?.let(grantsAtClaim::forCapability),
            )
        }
        claimedBatchIds.addAll(newlyClaimed.map { it.id })
        newlyClaimed.forEach { req ->
            val cap = connectorOperationCapability(req.operation)
            if (cap != null) claimedBatchCapabilities[req.id] = cap else claimedBatchCapabilities.remove(req.id)
        }

        val processed = AtomicInteger(0)
        val batchJobs = mutableListOf<Job>()
        try {
            for (request in newlyClaimed) {
                if (stopped.get() ||
                    !binding.current ||
                    stopFenceEpoch.get() != claimEpoch ||
                    binding.sessionEpochProvider() != claimSessionEpoch
                ) {
                    fenceRemainingBatch()
                    break
                }
                val nowUnlocked = binding.phoneLock.unlocked()
                val liveEligibility = currentEligibility(nowUnlocked)
                if (!liveEligibility.canRunNow) {
                    val validInFlight =
                        inFlightJobs.keys.filterTo(hashSetOf()) {
                            binding.coordinator.hasValidActiveRequest(binding.subject, it, clockWallMs(), screenUnlocked = nowUnlocked)
                        }
                    if (validInFlight.isEmpty()) {
                        fenceRemainingBatch()
                        stopAndSyncIfNarrowed(liveEligibility)
                    } else {
                        synchronized(stateLock) {
                            deferredStopAfterIdle = true
                            deferredWireSync = true
                        }
                        fenceRemainingBatch(excludeIds = validInFlight)
                    }
                    break
                }
                if (request.profile != binding.subject.botProfile || request.deviceId != binding.deviceId) {
                    claimedBatchIds.remove(request.id)
                    claimedBatchCapabilities.remove(request.id)
                    continue
                }
                if (request.isExpiredAt(clockWallMs())) {
                    claimedBatchIds.remove(request.id)
                    claimedBatchCapabilities.remove(request.id)
                    continue
                }
                if (binding.coordinator.isRequestRevoked(binding.subject, request.id) ||
                    !binding.coordinator.acceptClaim(binding.subject, request.id, request.lease, clockWallMs())
                ) {
                    claimedBatchIds.remove(request.id)
                    claimedBatchCapabilities.remove(request.id)
                    continue
                }
                val requiredCapability = connectorOperationCapability(request.operation)
                if (requiredCapability == null || requiredCapability !in liveEligibility.eligibleCapabilities) {
                    claimedBatchIds.remove(request.id)
                    claimedBatchCapabilities.remove(request.id)
                    val now = clockWallMs()
                    if (requiredCapability != null &&
                        hasForegroundPermittingGrant(binding.store, binding.subject, requiredCapability, now, request.operation)
                    ) {
                        val evicted =
                            MobileConnectorBackgroundRegistry.enqueueForegroundHandoff(
                                subject = binding.subject,
                                request = request,
                                claimedSessionEpoch = claimSessionEpoch,
                                currentSessionEpochProvider = binding.sessionEpochProvider,
                                source = binding,
                                clockWallMs = clockWallMs,
                            )
                        if (evicted != null) {
                            binding.coordinator.recordRevokedFence(binding.subject, listOf(evicted.id), now)
                        }
                    } else {
                        binding.coordinator.recordRevokedFence(binding.subject, listOf(request.id), now)
                    }
                    continue
                }
                if (requiresForegroundConfirmation(binding.store, binding.subject, request.operation, clockWallMs())) {
                    claimedBatchIds.remove(request.id)
                    claimedBatchCapabilities.remove(request.id)
                    val now = clockWallMs()
                    val evicted =
                        MobileConnectorBackgroundRegistry.enqueueForegroundHandoff(
                            subject = binding.subject,
                            request = request,
                            claimedSessionEpoch = claimSessionEpoch,
                            currentSessionEpochProvider = binding.sessionEpochProvider,
                            source = binding,
                            clockWallMs = clockWallMs,
                        )
                    if (evicted != null) {
                        binding.coordinator.recordRevokedFence(binding.subject, listOf(evicted.id), now)
                    }
                    continue
                }
                if (inFlightJobs.containsKey(request.id)) continue
                lateinit var job: Job
                val targetKey = connectorWriteTargetKey(request)
                job =
                    scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            withWriteTargetLock(targetKey) {
                                dispatchSemaphore.withPermit {
                                    val execNow = clockWallMs()
                                    val sessionValid =
                                        !stopped.get() && binding.current && binding.sessionEpochProvider() == claimSessionEpoch
                                    if (!sessionValid) {
                                        binding.coordinator.recordRevokedFence(binding.subject, listOf(request.id), execNow)
                                        return@withPermit
                                    }
                                    if (request.isExpiredAt(execNow) ||
                                        binding.coordinator.isRequestRevoked(binding.subject, request.id) ||
                                        !binding.coordinator.acceptClaim(binding.subject, request.id, request.lease, clockWallMs())
                                    ) {
                                        return@withPermit
                                    }
                                    val execUnlocked = binding.phoneLock.unlocked()
                                    val execEligibility = currentEligibility(execUnlocked)
                                    val hasValidOnce =
                                        binding.coordinator.hasValidActiveRequest(binding.subject, request.id, execNow, execUnlocked)
                                    if (requiredCapability !in execEligibility.eligibleCapabilities && !hasValidOnce) {
                                        if (hasForegroundPermittingGrant(
                                                binding.store,
                                                binding.subject,
                                                requiredCapability,
                                                execNow,
                                                request.operation,
                                            )
                                        ) {
                                            val evicted =
                                                MobileConnectorBackgroundRegistry.enqueueForegroundHandoff(
                                                    subject = binding.subject,
                                                    request = request,
                                                    claimedSessionEpoch = claimSessionEpoch,
                                                    currentSessionEpochProvider = binding.sessionEpochProvider,
                                                    source = binding,
                                                    clockWallMs = clockWallMs,
                                                )
                                            if (evicted != null) {
                                                binding.coordinator.recordRevokedFence(binding.subject, listOf(evicted.id), execNow)
                                            }
                                        } else {
                                            binding.coordinator.recordRevokedFence(binding.subject, listOf(request.id), execNow)
                                        }
                                        return@withPermit
                                    }
                                    if (!hasValidOnce &&
                                        requiresForegroundConfirmation(binding.store, binding.subject, request.operation, execNow)
                                    ) {
                                        val evicted =
                                            MobileConnectorBackgroundRegistry.enqueueForegroundHandoff(
                                                subject = binding.subject,
                                                request = request,
                                                claimedSessionEpoch = claimSessionEpoch,
                                                currentSessionEpochProvider = binding.sessionEpochProvider,
                                                source = binding,
                                                clockWallMs = clockWallMs,
                                            )
                                        if (evicted != null) {
                                            binding.coordinator.recordRevokedFence(binding.subject, listOf(evicted.id), execNow)
                                        }
                                        return@withPermit
                                    }
                                    val execResult = binding.transport.executeAndSubmit(request, execUnlocked, claimSessionEpoch)
                                    val invalidated =
                                        stopped.get() || !binding.current || binding.sessionEpochProvider() != claimSessionEpoch
                                    val supersededLease =
                                        !binding.coordinator.isCurrentLease(binding.subject, request.id, request.lease)
                                    if ((execResult is ConnectorBackgroundExecResult.SkippedRevoked && (!supersededLease || invalidated)) ||
                                        (execResult !is ConnectorBackgroundExecResult.Completed && invalidated)
                                    ) {
                                        binding.coordinator.recordRevokedFence(binding.subject, listOf(request.id), clockWallMs())
                                    } else if (execResult is ConnectorBackgroundExecResult.Completed) {
                                        processed.incrementAndGet()
                                    }
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            if (stopped.get() || !binding.current || binding.sessionEpochProvider() != claimSessionEpoch) {
                                binding.coordinator.recordRevokedFence(binding.subject, listOf(request.id), clockWallMs())
                            }
                            throw cancelled
                        } catch (_: MobileDeviceTokenRequiredException) {
                            binding.coordinator.recordRevokedFence(binding.subject, listOf(request.id), clockWallMs())
                            binding.onAuthExpired()
                            stopInternal()
                        } catch (_: Exception) {
                            // Only fence when stopping/epoch-changed; never fence normal retryable errors while active.
                            if (stopped.get() || !binding.current || binding.sessionEpochProvider() != claimSessionEpoch) {
                                binding.coordinator.recordRevokedFence(binding.subject, listOf(request.id), clockWallMs())
                            }
                        } finally {
                            inFlightJobs.remove(request.id, job)
                            claimedBatchIds.remove(request.id)
                            claimedBatchCapabilities.remove(request.id)
                            if (!awaitBatch && inFlightJobs.isEmpty() && hasDeferredFlush()) {
                                scope.launch { flushDeferredWireSyncIfIdle() }
                            }
                        }
                    }
                val existing = inFlightJobs.putIfAbsent(request.id, job)
                if (existing != null) {
                    job.cancel()
                    continue
                }
                if (!stopped.get() &&
                    binding.current &&
                    stopFenceEpoch.get() == claimEpoch &&
                    binding.sessionEpochProvider() == claimSessionEpoch
                ) {
                    batchJobs += job
                    job.start()
                    if (maxConcurrentRequests == 1 && awaitBatch) {
                        job.join()
                    }
                } else {
                    inFlightJobs.remove(request.id, job)
                    job.cancel()
                    fenceRemainingBatch()
                    break
                }
            }
            if (awaitBatch) {
                batchJobs.joinAll()
            }
        } catch (cancelled: CancellationException) {
            batchJobs.forEach { it.cancel() }
            throw cancelled
        }

        if (awaitBatch || inFlightJobs.isEmpty()) {
            flushDeferredWireSyncIfIdle()
        }
        return processed.get()
    }

    private fun recordRetryAfter(waitMs: Long?) {
        if (waitMs == null || waitMs <= 0L) return
        val until = clockWallMs() + waitMs
        synchronized(stateLock) { retryNotBeforeMs = maxOf(retryNotBeforeMs, until) }
    }

    private suspend fun runPollLoop() {
        var backoffMs = basePollIntervalMs.coerceAtLeast(250L)
        try {
            while (scope.isActive && !stopped.get()) {
                val waitForServer =
                    synchronized(stateLock) { (retryNotBeforeMs - clockWallMs()).coerceAtLeast(0L) }
                if (waitForServer > 0L) {
                    withTimeoutOrNull(waitForServer) { wakeChannel.receiveCatching() }
                    continue
                }
                val handled =
                    try {
                        pollOnce()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        break
                    }
                if (stopped.get()) break
                backoffMs =
                    if (handled > 0) {
                        basePollIntervalMs.coerceAtLeast(250L)
                    } else {
                        (backoffMs * 2L).coerceAtMost(maxPollIntervalMs.coerceAtLeast(basePollIntervalMs))
                    }
                val serverWait =
                    synchronized(stateLock) { (retryNotBeforeMs - clockWallMs()).coerceAtLeast(0L) }
                val sleepMs = maxOf(backoffMs, serverWait)
                withTimeoutOrNull(sleepMs) {
                    wakeChannel.receiveCatching()
                }
            }
        } finally {
            stopInternal()
        }
    }

    internal fun handlePolicyOrLockChange(screenUnlocked: Boolean) {
        if (stopped.get()) return
        if (!binding.current) {
            stopInternal()
            return
        }
        val eligibility = currentEligibility(screenUnlocked)
        onStatusChanged(eligibility)
        if (!eligibility.canRunNow) {
            val validInFlight =
                inFlightJobs.keys.filterTo(hashSetOf()) {
                    binding.coordinator.hasValidActiveRequest(binding.subject, it, clockWallMs(), screenUnlocked = screenUnlocked)
                }
            if (validInFlight.isEmpty()) {
                fenceRemainingBatch()
                cancelAllInFlight()
                scope.launch {
                    stopAndSyncIfNarrowed(eligibility)
                }
            } else {
                // Keep valid in-flight ONCE request alive; stop polling once it completes.
                synchronized(stateLock) {
                    deferredStopAfterIdle = true
                    deferredWireSync = true
                }
                fenceRemainingBatch(excludeIds = validInFlight)
                cancelAllInFlight(excludeIds = validInFlight)
            }
            return
        }
        val action =
            synchronized(stateLock) {
                eligibility.wireRegistration.planRemoteSync(
                    previous = lastSyncedWire,
                    hasInFlightRequests = inFlightJobs.isNotEmpty(),
                )
            }
        when (action) {
            ConnectorWireSyncAction.SKIP_UNCHANGED -> Unit
            ConnectorWireSyncAction.DEFER_UNTIL_IDLE -> {
                synchronized(stateLock) { deferredWireSync = true }
            }
            ConnectorWireSyncAction.SYNC_IMMEDIATELY -> {
                val narrowed =
                    synchronized(stateLock) {
                        val prev = lastSyncedWire
                        prev != null && eligibility.wireRegistration.isNarrowerThan(prev)
                    }
                if (narrowed) {
                    val now = clockWallMs()
                    val validInFlight =
                        inFlightJobs.keys.filterTo(hashSetOf()) { id ->
                            if (binding.coordinator.hasTrackedRequest(binding.subject, id)) {
                                binding.coordinator.hasValidActiveRequest(binding.subject, id, now, screenUnlocked)
                            } else {
                                !binding.coordinator.isRequestRevoked(binding.subject, id, now) &&
                                    claimedBatchCapabilities[id]?.let { it in eligibility.eligibleCapabilities } == true
                            }
                        }
                    // Fence only disallowed capabilities without bumping stopFenceEpoch (#1004):
                    // unrelated still-authorized requests in the same batch must keep running.
                    fenceDisallowedCapabilities(eligibility.eligibleCapabilities, excludeIds = validInFlight)
                    if (validInFlight.isNotEmpty()) {
                        synchronized(stateLock) { deferredWireSync = true }
                        cancelAllInFlight(excludeIds = validInFlight)
                        return
                    }
                    cancelAllInFlight()
                }
                scope.launch {
                    syncWireRegistrationIfNeeded()
                }
            }
        }
    }

    private suspend fun syncWireRegistrationIfNeeded(): Boolean =
        syncMutex.withLock {
            while (!stopped.get() && binding.current) {
                val syncStartedAt = clockWallMs()
                val nextWire = currentEligibility(binding.phoneLock.unlocked()).wireRegistration
                val action =
                    synchronized(stateLock) {
                        nextWire.planRemoteSync(
                            previous = lastSyncedWire,
                            hasInFlightRequests = inFlightJobs.isNotEmpty(),
                        )
                    }
                when (action) {
                    ConnectorWireSyncAction.SKIP_UNCHANGED -> return@withLock true
                    ConnectorWireSyncAction.DEFER_UNTIL_IDLE -> {
                        synchronized(stateLock) { deferredWireSync = true }
                        return@withLock true
                    }
                    ConnectorWireSyncAction.SYNC_IMMEDIATELY -> {
                        synchronized(stateLock) { everAttemptedSync = true }
                        try {
                            binding.transport.syncRegistration(nextWire)
                            val liveAfter = currentEligibility(binding.phoneLock.unlocked()).wireRegistration
                            synchronized(stateLock) {
                                lastSyncedWire = nextWire
                                lastConfirmedSyncWallMs = syncStartedAt
                                deferredWireSync = false
                            }
                            if (liveAfter.isNarrowerThan(nextWire)) {
                                continue
                            }
                            return@withLock true
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: MobileDeviceTokenRequiredException) {
                            binding.onAuthExpired()
                            stopInternal()
                            return@withLock false
                        } catch (busy: MobileConnectorBusyException) {
                            invalidateSyncCache()
                            recordRetryAfter(busy.retryAfterMs)
                            return@withLock false
                        } catch (protocol: MobileConnectorProtocolException) {
                            val code = protocol.httpCode
                            invalidateSyncCache()
                            when {
                                code == 401 -> {
                                    binding.onAuthExpired()
                                    stopInternal()
                                }
                                code == 429 || code in 500..599 -> recordRetryAfter(protocol.retryAfterMs)
                                else -> stopInternal()
                            }
                            return@withLock false
                        } catch (api: ApiException) {
                            val code = api.httpCode
                            invalidateSyncCache()
                            when {
                                code == 401 -> {
                                    binding.onAuthExpired()
                                    stopInternal()
                                }
                                code == 0 || code == 429 || code in 500..599 ->
                                    recordRetryAfter(retryAfterMillis(api.retryAfterHeader, null))
                                else -> stopInternal()
                            }
                            return@withLock false
                        } catch (_: Exception) {
                            invalidateSyncCache()
                            return@withLock false
                        }
                    }
                }
            }
            false
        }

    private fun invalidateSyncCache() {
        synchronized(stateLock) {
            lastSyncedWire = null
            lastConfirmedSyncWallMs = null
            everAttemptedSync = true
        }
        binding.transport.resetRegistrationCache()
    }

    private suspend fun flushDeferredWireSyncIfIdle() {
        val (shouldFlush, shouldStop) =
            synchronized(stateLock) {
                if (inFlightJobs.isNotEmpty() || stopped.get()) {
                    false to false
                } else {
                    (deferredWireSync || deferredStopAfterIdle) to deferredStopAfterIdle
                }
            }
        if (!shouldFlush) return
        val eligibility = currentEligibility(binding.phoneLock.unlocked())
        if (shouldStop || !eligibility.canRunNow) {
            stopAndSyncIfNarrowed(eligibility)
        } else {
            syncWireRegistrationIfNeeded()
        }
    }

    private suspend fun handleDeviceTokenRejected(): Boolean {
        val alreadyRetried =
            synchronized(stateLock) {
                val prev = tokenRejectedOnce
                tokenRejectedOnce = true
                lastSyncedWire = null
                prev
            }
        if (alreadyRetried) return false
        val eligibility = currentEligibility(binding.phoneLock.unlocked())
        if (!eligibility.canRunNow) return false
        binding.transport.resetRegistrationCache()
        return syncWireRegistrationIfNeeded()
    }

    private suspend fun stopAndSyncIfNarrowed(eligibility: ConnectorBackgroundEligibility) {
        cancelAllInFlight()
        val onlyNaturalDepletion =
            synchronized(stateLock) { deferredStopAfterIdle } &&
                binding.current &&
                isNaturalOnceDepletionWithoutRevocation(
                    store = binding.store,
                    subject = binding.subject,
                    nowWallMs = clockWallMs(),
                    lastConfirmedSyncWallMs = synchronized(stateLock) { lastConfirmedSyncWallMs },
                )
        if (!onlyNaturalDepletion) {
            syncMutex.withLock {
                val liveEligibility = currentEligibility(binding.phoneLock.unlocked())
                val needsNarrowSync =
                    synchronized(stateLock) {
                        val prev = lastSyncedWire
                        (prev != null && liveEligibility.wireRegistration.isNarrowerThan(prev)) ||
                            (prev == null && everAttemptedSync)
                    }
                if (needsNarrowSync && !stopped.get() && binding.current) {
                    val targetWire =
                        if (!liveEligibility.canRunNow) eligibility.wireRegistration else liveEligibility.wireRegistration
                    try {
                        binding.transport.syncRegistration(targetWire)
                        synchronized(stateLock) { lastSyncedWire = targetWire }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Best-effort narrowing sync during shutdown.
                    }
                }
            }
        }
        stopInternal()
    }

    private fun fenceDisallowedCapabilities(
        allowedCapabilities: Set<MobileCapability>,
        excludeIds: Set<String> = emptySet(),
    ) {
        val now = clockWallMs()
        val toFence =
            claimedBatchIds.filter { id ->
                if (id in excludeIds) return@filter false
                val cap = claimedBatchCapabilities[id]
                if (cap == null) return@filter true
                cap !in allowedCapabilities && !hasForegroundPermittingGrant(binding.store, binding.subject, cap, now)
            }
        if (toFence.isNotEmpty()) {
            val fenceSet = toFence.toSet()
            claimedBatchIds.removeAll(fenceSet)
            toFence.forEach { claimedBatchCapabilities.remove(it) }
            binding.coordinator.recordRevokedFence(binding.subject, toFence, now)
        }
    }

    private fun fenceRemainingBatch(excludeIds: Set<String> = emptySet()) {
        stopFenceEpoch.incrementAndGet()
        val toFence = claimedBatchIds.filter { it !in excludeIds }
        if (toFence.isNotEmpty()) {
            claimedBatchIds.removeAll(toFence.toSet())
            toFence.forEach { claimedBatchCapabilities.remove(it) }
            binding.coordinator.recordRevokedFence(binding.subject, toFence, clockWallMs())
        }
    }

    private fun cancelAllInFlight(excludeIds: Set<String> = emptySet()) {
        val entries = inFlightJobs.entries.filter { it.key !in excludeIds }
        entries.forEach { inFlightJobs.remove(it.key, it.value) }
        entries.forEach { it.value.cancel() }
    }

    private fun stopInternal() {
        if (!stopped.compareAndSet(false, true)) return
        fenceRemainingBatch()
        cancelAllInFlight()
        pollLoopJob?.cancel()
        pollLoopJob = null
        try {
            storeSubscription?.close()
        } catch (_: Exception) {
            // Best-effort cleanup.
        }
        storeSubscription = null
        try {
            lockSubscription?.close()
        } catch (_: Exception) {
            // Best-effort cleanup.
        }
        lockSubscription = null
        wakeChannel.close()
        MobileConnectorBackgroundRegistry.notifyRuntimeStateChanged()
        onShouldStopSelf()
    }

    private fun currentEligibility(screenUnlocked: Boolean): ConnectorBackgroundEligibility =
        evaluateConnectorBackgroundEligibility(
            store = binding.store,
            subject = binding.subject,
            screenUnlocked = screenUnlocked,
            nowWallMs = clockWallMs(),
            availableCalendarIds = binding.availableCalendarIds(),
            calendarAliasResolver = binding.calendarAliasResolver,
            writableCalendarIds = binding.writableCalendarIds(),
        )

    override fun close() {
        stopInternal()
    }
}

private const val CONNECTOR_BINDING_META_PREFS = "hermes_mobile_connector_binding_meta_v1"
private const val CONNECTOR_BINDING_META_KEY = "active_binding_v1"

/**
 * Non-sensitive binding metadata persisted so cold-start FCM wakes and WorkManager jobs after
 * process death or reboot can reconstruct [ConnectorBackgroundBinding] from Keystore +
 * [MobileGrantStore] without ever storing device tokens or auth cookies in SharedPreferences.
 */
internal data class ConnectorPersistedBindingMeta(
    val serverOrigin: String,
    val accountIdentity: String,
    val botProfile: String,
    val deviceId: String,
) {
    val normalizedOrigin: String = serverOrigin.trim().removeSuffix("/")

    init {
        require(normalizedOrigin.isNotBlank()) { "serverOrigin must not be blank" }
        require(accountIdentity.isNotBlank()) { "accountIdentity must not be blank" }
        require(nativeProfileName.matches(botProfile) && botProfile !in setOf("all", "current")) {
            "Invalid botProfile"
        }
        require(deviceId.isNotBlank() && deviceId.length <= 128) { "Invalid deviceId" }
    }

    fun toSubject(): MobileGrantSubject =
        MobileGrantSubject(
            serverOrigin = normalizedOrigin,
            accountIdentity = accountIdentity,
            deviceId = deviceId,
            botProfile = botProfile,
        )

    fun toJson(): JSONObject =
        JSONObject()
            .put("server_origin", normalizedOrigin)
            .put("account_identity", accountIdentity)
            .put("bot_profile", botProfile)
            .put("device_id", deviceId)

    override fun toString(): String = "ConnectorPersistedBindingMeta(origin=$normalizedOrigin, profile=$botProfile, deviceId=$deviceId)"

    companion object {
        fun fromSubject(
            subject: MobileGrantSubject,
            deviceId: String,
        ): ConnectorPersistedBindingMeta =
            ConnectorPersistedBindingMeta(
                serverOrigin = subject.normalizedOrigin,
                accountIdentity = subject.accountIdentity,
                botProfile = subject.botProfile,
                deviceId = deviceId,
            )

        fun fromJson(json: JSONObject): ConnectorPersistedBindingMeta? =
            runCatching {
                ConnectorPersistedBindingMeta(
                    serverOrigin = json.getString("server_origin"),
                    accountIdentity = json.getString("account_identity"),
                    botProfile = json.getString("bot_profile"),
                    deviceId = json.getString("device_id"),
                )
            }.getOrNull()
    }
}

internal interface ConnectorBindingMetadataStorage {
    fun read(): String?

    fun write(serialized: String): Boolean

    fun clear(): Boolean
}

internal class InMemoryConnectorBindingMetadataStorage : ConnectorBindingMetadataStorage {
    private val ref = AtomicReference<String?>(null)

    override fun read(): String? = ref.get()

    override fun write(serialized: String): Boolean {
        ref.set(serialized)
        return true
    }

    override fun clear(): Boolean {
        ref.set(null)
        return true
    }
}

internal class SharedPreferencesConnectorBindingMetadataStorage(
    context: Context,
) : ConnectorBindingMetadataStorage {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(CONNECTOR_BINDING_META_PREFS, Context.MODE_PRIVATE)

    override fun read(): String? = prefs.getString(CONNECTOR_BINDING_META_KEY, null)

    override fun write(serialized: String): Boolean = prefs.edit().putString(CONNECTOR_BINDING_META_KEY, serialized).commit()

    override fun clear(): Boolean = prefs.edit().remove(CONNECTOR_BINDING_META_KEY).commit()
}

internal class ConnectorBindingMetadataStore(
    private val storage: ConnectorBindingMetadataStorage,
) {
    // Different lifecycle callbacks create wrappers for the same app-private metadata.
    private val lock = if (storage is SharedPreferencesConnectorBindingMetadataStorage) Companion else storage

    fun save(meta: ConnectorPersistedBindingMeta): Boolean =
        synchronized(lock) {
            storage.write(meta.toJson().toString())
        }

    fun load(): ConnectorPersistedBindingMeta? =
        synchronized(lock) {
            val raw = storage.read()?.takeIf { it.isNotBlank() } ?: return@synchronized null
            val parsed = runCatching { JSONObject(raw) }.getOrNull() ?: return@synchronized null
            ConnectorPersistedBindingMeta.fromJson(parsed)
        }

    fun clear(subject: MobileGrantSubject? = null): Boolean =
        synchronized(lock) {
            if (subject == null) {
                return@synchronized storage.clear()
            }
            val current = load() ?: return@synchronized true
            if (current.toSubject().matches(subject)) {
                storage.clear()
            } else {
                true
            }
        }

    companion object {
        fun forContext(context: Context): ConnectorBindingMetadataStore =
            ConnectorBindingMetadataStore(SharedPreferencesConnectorBindingMetadataStorage(context))
    }
}

/**
 * Tracks API 35+ `dataSync` foreground service 6h/24h rolling timeout exhaustion across background
 * process restarts until either the user returns the app to the foreground
 * ([MobileConnectorBackgroundRegistry.onUserEnteredForeground]) or the 24-hour window rolls over.
 */
internal data class ConnectorFgsQuotaState(
    val exhaustedAtWallMs: Long,
    val expiresAtWallMs: Long,
    val fgsType: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
) {
    init {
        require(exhaustedAtWallMs > 0L) { "exhaustedAtWallMs must be positive" }
        require(expiresAtWallMs > exhaustedAtWallMs) { "expiresAtWallMs must exceed exhaustedAtWallMs" }
        require(expiresAtWallMs - exhaustedAtWallMs <= CONNECTOR_FGS_QUOTA_WINDOW_MS) {
            "expiresAtWallMs must not exceed the 24h rolling quota window"
        }
    }

    fun isExhaustedAt(nowWallMs: Long): Boolean = nowWallMs in exhaustedAtWallMs until expiresAtWallMs

    fun remainingMs(nowWallMs: Long): Long = if (isExhaustedAt(nowWallMs)) expiresAtWallMs - nowWallMs else 0L

    fun toJson(): JSONObject =
        JSONObject()
            .put("exhausted_at_ms", exhaustedAtWallMs)
            .put("expires_at_ms", expiresAtWallMs)
            .put("fgs_type", fgsType)

    companion object {
        fun fromJson(json: JSONObject): ConnectorFgsQuotaState? =
            runCatching {
                ConnectorFgsQuotaState(
                    exhaustedAtWallMs = json.getLong("exhausted_at_ms"),
                    expiresAtWallMs = json.getLong("expires_at_ms"),
                    fgsType = json.optInt("fgs_type", ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC),
                )
            }.getOrNull()
    }
}

internal interface ConnectorFgsQuotaStorage {
    fun read(): String?

    fun write(serialized: String): Boolean

    fun writeAsync(serialized: String): Boolean = write(serialized)

    fun clear(): Boolean

    fun clearAsync(): Boolean = clear()
}

internal class InMemoryConnectorFgsQuotaStorage : ConnectorFgsQuotaStorage {
    private val ref = AtomicReference<String?>(null)

    override fun read(): String? = ref.get()

    override fun write(serialized: String): Boolean {
        ref.set(serialized)
        return true
    }

    override fun clear(): Boolean {
        ref.set(null)
        return true
    }
}

internal class SharedPreferencesConnectorFgsQuotaStorage(
    context: Context,
) : ConnectorFgsQuotaStorage {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(CONNECTOR_FGS_QUOTA_PREFS, Context.MODE_PRIVATE)

    override fun read(): String? = prefs.getString(CONNECTOR_FGS_QUOTA_KEY, null)

    override fun write(serialized: String): Boolean = prefs.edit().putString(CONNECTOR_FGS_QUOTA_KEY, serialized).commit()

    override fun writeAsync(serialized: String): Boolean {
        prefs.edit().putString(CONNECTOR_FGS_QUOTA_KEY, serialized).apply()
        return true
    }

    override fun clear(): Boolean = prefs.edit().remove(CONNECTOR_FGS_QUOTA_KEY).commit()

    override fun clearAsync(): Boolean {
        prefs.edit().remove(CONNECTOR_FGS_QUOTA_KEY).apply()
        return true
    }
}

internal class ConnectorFgsQuotaStore(
    private val storage: ConnectorFgsQuotaStorage,
) {
    private val lock = if (storage is SharedPreferencesConnectorFgsQuotaStorage) Companion else storage

    fun markExhausted(
        nowWallMs: Long,
        fgsType: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        windowMs: Long = CONNECTOR_FGS_QUOTA_WINDOW_MS,
    ): ConnectorFgsQuotaState? =
        synchronized(lock) {
            val safeStart = nowWallMs.coerceAtLeast(1L)
            val boundedWindow = windowMs.coerceIn(1L, CONNECTOR_FGS_QUOTA_WINDOW_MS)
            val state =
                ConnectorFgsQuotaState(
                    exhaustedAtWallMs = safeStart,
                    expiresAtWallMs = safeStart + boundedWindow,
                    fgsType = fgsType,
                )
            val persisted = runCatching { storage.write(state.toJson().toString()) }.getOrDefault(false)
            if (persisted) state else null
        }

    fun markExhaustedAsync(
        nowWallMs: Long,
        fgsType: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        windowMs: Long = CONNECTOR_FGS_QUOTA_WINDOW_MS,
        shouldCommit: () -> Boolean = { true },
    ): ConnectorFgsQuotaState? =
        synchronized(lock) {
            if (!shouldCommit()) return@synchronized null
            val safeStart = nowWallMs.coerceAtLeast(1L)
            val boundedWindow = windowMs.coerceIn(1L, CONNECTOR_FGS_QUOTA_WINDOW_MS)
            val state =
                ConnectorFgsQuotaState(
                    exhaustedAtWallMs = safeStart,
                    expiresAtWallMs = safeStart + boundedWindow,
                    fgsType = fgsType,
                )
            val persisted = runCatching { storage.writeAsync(state.toJson().toString()) }.getOrDefault(false)
            if (persisted) state else null
        }

    fun activeState(nowWallMs: Long): ConnectorFgsQuotaState? =
        synchronized(lock) {
            val raw = storage.read()?.takeIf { it.isNotBlank() } ?: return@synchronized null
            if (raw.length > MAX_CONNECTOR_FGS_QUOTA_JSON_CHARS) {
                runCatching { storage.clearAsync() }
                return@synchronized null
            }
            val parsed = runCatching { JSONObject(raw) }.getOrNull()?.let(ConnectorFgsQuotaState::fromJson)
            if (parsed == null || !parsed.isExhaustedAt(nowWallMs)) {
                runCatching { storage.clearAsync() }
                return@synchronized null
            }
            parsed
        }

    fun isExhausted(nowWallMs: Long): Boolean = activeState(nowWallMs) != null

    fun clear(): Boolean = synchronized(lock) { storage.clear() }

    fun clearAsync(shouldClear: () -> Boolean = { true }): Boolean =
        synchronized(lock) {
            if (!shouldClear()) return@synchronized true
            storage.clearAsync()
        }

    companion object {
        fun forContext(context: Context): ConnectorFgsQuotaStore =
            ConnectorFgsQuotaStore(SharedPreferencesConnectorFgsQuotaStorage(context))
    }
}

internal enum class ConnectorFgsUnavailableReason {
    DATA_SYNC_TIMEOUT,
    SYSTEM_REFUSED,
}

internal data class ConnectorFgsTimeoutOutcome(
    val quotaState: ConnectorFgsQuotaState?,
    val fencedInFlightIds: Set<String>,
    val fallbackWorkName: String?,
    val relayFallbackRequested: Boolean,
    val ignoredStale: Boolean = false,
)

internal fun enqueueConnectorFgsFallback(
    binding: ConnectorBackgroundBinding?,
    scheduler: RelayWorkScheduler,
    clockWallMs: () -> Long = System::currentTimeMillis,
    relayFallback: () -> Unit = {},
): Pair<String?, Boolean> {
    if (binding == null || !binding.current) return null to false
    val eligibility =
        evaluateConnectorBackgroundEligibility(
            store = binding.store,
            subject = binding.subject,
            screenUnlocked = binding.phoneLock.unlocked(),
            nowWallMs = clockWallMs(),
            availableCalendarIds = binding.availableCalendarIds(),
            calendarAliasResolver = binding.calendarAliasResolver,
            writableCalendarIds = binding.writableCalendarIds(),
        )
    if (!eligibility.canRunNow) return null to false
    val workName = connectorWakeWorkName(binding.deviceId)
    val workEnqueued =
        runCatching {
            scheduler.enqueueConnectorWake(
                uniqueWorkName = workName,
                request = buildConnectorWakeWorkRequest(binding.deviceId, binding.subject.botProfile),
            )
            true
        }.getOrDefault(false)
    val relayRequested =
        runCatching {
            relayFallback()
            true
        }.getOrDefault(false)
    return (if (workEnqueued) workName else null) to relayRequested
}

private fun executeConnectorFgsTimeoutPostStop(
    fgsType: Int,
    runtime: ConnectorBackgroundRuntime?,
    targetSubject: MobileGrantSubject?,
    quotaStoreProvider: () -> ConnectorFgsQuotaStore,
    schedulerProvider: () -> RelayWorkScheduler,
    clockWallMs: () -> Long,
    sdkIntProvider: () -> Int,
    expectedResetEpoch: Long?,
    postStopCheck: () -> Boolean,
    bindingResolver: () -> ConnectorBackgroundBinding?,
    relayFallback: () -> Unit,
    onMarkUnavailable: ((ConnectorFgsUnavailableReason, Long?, Int, Long) -> Boolean)?,
    onDetachAndInvalidate: (ConnectorBackgroundRuntime?, MobileGrantSubject?) -> Unit,
    onQuotaPersistFailed: () -> Unit,
): ConnectorFgsTimeoutOutcome {
    val fencedIds = runtime?.snapshotInFlightAndClaimedIds().orEmpty()
    // Closing the detached old runtime fences its claimed & in-flight request IDs as revoked
    // tombstones so fallback never auto-resends unknown or already-dispatched work.
    runtime?.close()
    if (!postStopCheck()) {
        return ConnectorFgsTimeoutOutcome(
            quotaState = null,
            fencedInFlightIds = fencedIds,
            fallbackWorkName = null,
            relayFallbackRequested = false,
            ignoredStale = true,
        )
    }
    onDetachAndInvalidate(runtime, targetSubject)
    val sdkInt = sdkIntProvider()
    val now = clockWallMs()
    val isDataSyncOnApi35 =
        fgsType == ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC && sdkInt >= CONNECTOR_DATA_SYNC_QUOTA_MIN_SDK
    val quotaState =
        if (isDataSyncOnApi35) {
            val marked =
                onMarkUnavailable?.invoke(
                    ConnectorFgsUnavailableReason.DATA_SYNC_TIMEOUT,
                    expectedResetEpoch,
                    sdkInt,
                    now,
                ) ?: true
            if (marked) {
                val store = runCatching(quotaStoreProvider).getOrNull()
                if (store != null) {
                    MobileConnectorBackgroundRegistry.registerQuotaStoreIfEpochMatches(store, expectedResetEpoch)
                    val persisted =
                        store.markExhaustedAsync(
                            nowWallMs = now,
                            fgsType = fgsType,
                            shouldCommit = {
                                expectedResetEpoch == null ||
                                    MobileConnectorBackgroundRegistry.currentFgsResetEpoch() == expectedResetEpoch
                            },
                        )
                    if (persisted == null &&
                        (
                            expectedResetEpoch == null ||
                                MobileConnectorBackgroundRegistry.currentFgsResetEpoch() == expectedResetEpoch
                        )
                    ) {
                        onQuotaPersistFailed()
                    }
                    persisted
                } else {
                    onQuotaPersistFailed()
                    null
                }
            } else {
                null
            }
        } else {
            null
        }
    if (!postStopCheck()) {
        return ConnectorFgsTimeoutOutcome(
            quotaState = quotaState,
            fencedInFlightIds = fencedIds,
            fallbackWorkName = null,
            relayFallbackRequested = false,
            ignoredStale = true,
        )
    }
    val resolvedBinding = runCatching(bindingResolver).getOrNull()
    val matchingBinding =
        resolvedBinding?.takeIf { targetSubject == null || it.subject.matches(targetSubject) }
    val (workName, relayRequested) =
        if (matchingBinding != null && postStopCheck()) {
            enqueueConnectorFgsFallback(
                binding = matchingBinding,
                scheduler = schedulerProvider(),
                clockWallMs = clockWallMs,
                relayFallback = relayFallback,
            )
        } else {
            null to false
        }
    return ConnectorFgsTimeoutOutcome(
        quotaState = quotaState,
        fencedInFlightIds = fencedIds,
        fallbackWorkName = workName,
        relayFallbackRequested = relayRequested,
    )
}

internal fun handleConnectorFgsTimeout(
    fgsType: Int,
    runtime: ConnectorBackgroundRuntime?,
    targetSubject: MobileGrantSubject?,
    binding: ConnectorBackgroundBinding? = null,
    quotaStore: ConnectorFgsQuotaStore? = null,
    scheduler: RelayWorkScheduler? = null,
    quotaStoreProvider: () -> ConnectorFgsQuotaStore = { requireNotNull(quotaStore) { "quotaStore required" } },
    schedulerProvider: () -> RelayWorkScheduler = { requireNotNull(scheduler) { "scheduler required" } },
    clockWallMs: () -> Long = System::currentTimeMillis,
    sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
    isStale: Boolean = false,
    alreadyStopped: Boolean = false,
    expectedResetEpoch: Long? = null,
    expectedStartSequence: Long? = null,
    postStopCheck: () -> Boolean = { true },
    bindingResolver: () -> ConnectorBackgroundBinding? = { binding },
    relayFallback: () -> Unit = {},
    onMarkUnavailable: ((ConnectorFgsUnavailableReason, Long?, Int, Long) -> Boolean)? = { reason, epoch, sdk, now ->
        MobileConnectorBackgroundRegistry.markFgsUnavailable(
            reason = reason,
            expectedResetEpoch = epoch,
            sdkInt = sdk,
            nowWallMs = now,
            persistAsync = false,
        )
    },
    onDetachAndInvalidate: (ConnectorBackgroundRuntime?, MobileGrantSubject?) -> Unit = { rt, subject ->
        MobileConnectorBackgroundRegistry.detachRuntimeIf(rt)
        if (subject != null) {
            MobileConnectorBackgroundRegistry.invalidateStartIntentsIfLatest(subject, expectedStartSequence)
        }
    },
    onStopForeground: () -> Unit = {},
    onStopSelf: () -> Unit = {},
    postStopExecutor: (() -> Unit) -> Unit = { task -> task() },
    onQuotaPersistFailed: () -> Unit = {},
): ConnectorFgsTimeoutOutcome {
    if (isStale) {
        if (alreadyStopped) {
            runCatching { onStopForeground() }
            runCatching { onStopSelf() }
        }
        return ConnectorFgsTimeoutOutcome(
            quotaState = null,
            fencedInFlightIds = emptySet(),
            fallbackWorkName = null,
            relayFallbackRequested = false,
            ignoredStale = true,
        )
    }
    // Always stop the foreground service FIRST before any fencing, disk persistence, binding
    // restore, calendar lookup, WorkManager enqueue, or relay handoff.
    runCatching { onStopForeground() }
    runCatching { onStopSelf() }
    val outcomeRef =
        AtomicReference(
            ConnectorFgsTimeoutOutcome(
                quotaState = null,
                fencedInFlightIds = emptySet(),
                fallbackWorkName = null,
                relayFallbackRequested = false,
            ),
        )
    postStopExecutor {
        outcomeRef.set(
            executeConnectorFgsTimeoutPostStop(
                fgsType = fgsType,
                runtime = runtime,
                targetSubject = targetSubject,
                quotaStoreProvider = quotaStoreProvider,
                schedulerProvider = schedulerProvider,
                clockWallMs = clockWallMs,
                sdkIntProvider = sdkIntProvider,
                expectedResetEpoch = expectedResetEpoch,
                postStopCheck = postStopCheck,
                bindingResolver = bindingResolver,
                relayFallback = relayFallback,
                onMarkUnavailable = onMarkUnavailable,
                onDetachAndInvalidate = onDetachAndInvalidate,
                onQuotaPersistFailed = onQuotaPersistFailed,
            ),
        )
    }
    return outcomeRef.get()
}

internal fun handleLegacyShortServiceTimeout(
    runtime: ConnectorBackgroundRuntime?,
    targetSubject: MobileGrantSubject?,
    isStale: Boolean = false,
    alreadyStopped: Boolean = false,
    expectedStartSequence: Long? = null,
    postStopCheck: () -> Boolean = { true },
    onDetachAndInvalidate: (ConnectorBackgroundRuntime?, MobileGrantSubject?) -> Unit = { rt, subject ->
        MobileConnectorBackgroundRegistry.detachRuntimeIf(rt)
        if (subject != null) {
            MobileConnectorBackgroundRegistry.invalidateStartIntentsIfLatest(subject, expectedStartSequence)
        }
    },
    onStopForeground: () -> Unit = {},
    onStopSelf: () -> Unit = {},
    postStopExecutor: (() -> Unit) -> Unit = { task -> task() },
) {
    if (isStale) {
        if (alreadyStopped) {
            runCatching { onStopForeground() }
            runCatching { onStopSelf() }
        }
        return
    }
    runCatching { onStopForeground() }
    runCatching { onStopSelf() }
    postStopExecutor {
        runtime?.close()
        if (postStopCheck()) {
            onDetachAndInvalidate(runtime, targetSubject)
        }
    }
}

internal class ConnectorBindingMetadataSaveException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Process-local + cold-start resilient registry decoupling [MobileConnectorBackgroundService]
 * and [MobileConnectorWakeHandler] from `MainActivity.kt`.
 */
internal object MobileConnectorBackgroundRegistry {
    private val bindingRef = AtomicReference<ConnectorBackgroundBinding?>(null)
    private val runtimeRef = AtomicReference<ConnectorBackgroundRuntime?>(null)
    private val persistedStoreRef = AtomicReference<ConnectorBindingMetadataStore?>(null)
    private val activeRuntimeSubjectFlow = MutableStateFlow<MobileGrantSubject?>(null)
    val activeRuntimeSubject: StateFlow<MobileGrantSubject?> = activeRuntimeSubjectFlow.asStateFlow()
    private val pendingStartSubjectFlow = MutableStateFlow<MobileGrantSubject?>(null)
    val pendingStartSubject: StateFlow<MobileGrantSubject?> = pendingStartSubjectFlow.asStateFlow()

    private fun publishRuntimeSubject() {
        val active = runtimeRef.get()
        val current = bindingRef.get()
        val runningSubject =
            if (active != null && active.isRunning && current != null && active.isBoundTo(current)) {
                current.subject
            } else {
                null
            }
        activeRuntimeSubjectFlow.value = runningSubject
        val pending = pendingStartSubjectFlow.value
        if (runningSubject != null && pending != null && pending.matches(runningSubject)) {
            pendingStartSubjectFlow.value = null
        }
    }

    @Synchronized
    internal fun notifyRuntimeStateChanged() {
        publishRuntimeSubject()
    }

    @Synchronized
    fun attachBinding(
        binding: ConnectorBackgroundBinding,
        context: Context? = null,
        metadataStore: ConnectorBindingMetadataStore? = null,
    ) {
        check(binding.current) { "原 Bot 的本机授权已停用" }
        val persistedStore = metadataStore ?: context?.let(ConnectorBindingMetadataStore::forContext)
        if (persistedStore != null) {
            val saved =
                try {
                    persistedStore.save(ConnectorPersistedBindingMeta.fromSubject(binding.subject, binding.deviceId))
                } catch (error: Exception) {
                    throw ConnectorBindingMetadataSaveException("未能保存后台连接，请检查本机存储", error)
                }
            if (!saved) {
                throw ConnectorBindingMetadataSaveException("未能保存后台连接，请检查本机存储")
            }
            persistedStoreRef.set(persistedStore)
        }
        val previous = bindingRef.getAndSet(binding)
        if (previous != null && !isSameConnectorBinding(previous, binding)) {
            if (!previous.subject.matches(binding.subject)) {
                invalidateStartIntents(previous.subject)
            }
            runtimeRef.getAndSet(null)?.close()
        }
        publishRuntimeSubject()
    }

    @Synchronized
    internal fun isSlotHeldByAnother(subject: MobileGrantSubject): Boolean {
        val existing = bindingRef.get()
        val activeRuntime = runtimeRef.get()
        if (existing != null && !existing.subject.matches(subject)) {
            val otherRunning = activeRuntime != null && activeRuntime.isRunning && activeRuntime.isBoundTo(existing)
            return existing.current || otherRunning
        }
        return existing == null && activeRuntime != null && activeRuntime.isRunning
    }

    /**
     * Attaches [binding] only when the single background receiver slot is empty, already owned
     * by the same subject, or no longer active/current. Never overwrites another Bot's active
     * binding, persisted metadata, start intents, or running runtime.
     *
     * Returns `true` if [binding] now owns the slot, or `false` if another Bot kept ownership.
     */
    @Synchronized
    fun attachBindingIfSlotAvailable(
        binding: ConnectorBackgroundBinding,
        context: Context? = null,
        metadataStore: ConnectorBindingMetadataStore? = null,
    ): Boolean {
        check(binding.current) { "原 Bot 的本机授权已停用" }
        if (isSlotHeldByAnother(binding.subject)) {
            return false
        }
        attachBinding(
            binding = binding,
            context = context,
            metadataStore = metadataStore,
        )
        return true
    }

    @Synchronized
    internal fun refreshMetadataIfSameBinding(
        subject: MobileGrantSubject,
        deviceId: String,
        store: MobileGrantStore,
        context: Context? = null,
        metadataStore: ConnectorBindingMetadataStore? = null,
    ): Boolean {
        val existing = bindingRef.get() ?: return false
        if (!existing.subject.matches(subject) ||
            existing.deviceId != deviceId ||
            !existing.store.sharesBackingRuntimeWith(store) ||
            !existing.current
        ) {
            return false
        }
        val persistedStore = metadataStore ?: context?.let(ConnectorBindingMetadataStore::forContext)
        if (persistedStore != null) {
            val saved =
                runCatching {
                    persistedStore.save(ConnectorPersistedBindingMeta.fromSubject(subject, deviceId))
                }.getOrDefault(false)
            if (saved) {
                persistedStoreRef.set(persistedStore)
            }
        }
        return true
    }

    @Synchronized
    fun clearBinding(
        subject: MobileGrantSubject? = null,
        context: Context? = null,
        metadataStore: ConnectorBindingMetadataStore? = null,
        clearPersisted: Boolean = true,
        coordinator: MobileExecutionCoordinator? = null,
        nowWallMs: Long = System.currentTimeMillis(),
        onBindingCleared: () -> Unit = {},
    ) {
        val current = bindingRef.get()
        try {
            if (subject == null || current?.subject?.matches(subject) == true) {
                current?.let { it.store.bumpSessionEpoch(it.subject) }
                bindingRef.set(null)
                val oldRuntime = runtimeRef.getAndSet(null)
                if (current != null) {
                    onBindingCleared()
                }
                oldRuntime?.close()
            }
            invalidateStartIntents(subject)
            val cleared = clearForegroundHandoff(subject)
            if (cleared.isNotEmpty()) {
                cleared.groupBy { it.subject }.forEach { (entrySubject, entries) ->
                    val fenceCoordinator =
                        current?.takeIf { it.subject.matches(entrySubject) }?.coordinator
                            ?: coordinator?.takeIf { subject == null || subject.matches(entrySubject) }
                            ?: context?.let { MobileExecutionCoordinator(MobileGrantStore.forContext(it)) }
                    fenceCoordinator?.recordRevokedFence(entrySubject, entries.map { it.request.id }, nowWallMs)
                }
            }
            if (clearPersisted) {
                val persistedStore =
                    metadataStore ?: context?.let(ConnectorBindingMetadataStore::forContext) ?: persistedStoreRef.get()
                persistedStore?.clear(subject)
                if (subject == null && persistedStore === persistedStoreRef.get()) {
                    persistedStoreRef.set(null)
                }
            }
        } finally {
            publishRuntimeSubject()
        }
    }

    @Synchronized
    fun stopActiveRuntime(nowWallMs: Long = System.currentTimeMillis()) {
        val current = bindingRef.get()
        current?.let { it.store.bumpSessionEpoch(it.subject) }
        if (current != null) {
            invalidateStartIntents(current.subject)
            val cleared = clearForegroundHandoff(current.subject)
            if (cleared.isNotEmpty()) {
                current.coordinator.recordRevokedFence(current.subject, cleared.map { it.request.id }, nowWallMs)
            }
        }
        runtimeRef.getAndSet(null)?.close()
        publishRuntimeSubject()
    }

    fun currentBinding(): ConnectorBackgroundBinding? = bindingRef.get()

    /**
     * Pure-JVM testable cold-start restoration core validating persisted non-sensitive metadata,
     * live `allowBackground` grants in [MobileGrantStore], account/server identity, withdrawal
     * status, and Keystore device binding before reconstructing [ConnectorBackgroundBinding].
     */
    @Synchronized
    internal fun restoreBindingFromPersistedMeta(
        metadataStore: ConnectorBindingMetadataStore,
        grantStore: MobileGrantStore,
        accountOrigin: String?,
        accountIdentity: String?,
        registrationWithdrawnOrPending: Boolean,
        deviceBindingResolver: (String) -> MobileBinding?,
        phoneLock: PhoneLock,
        availableCalendars: () -> Map<String, DeviceCalendar> = { emptyMap() },
        writableCalendarIds: () -> Set<String> = { emptySet() },
        transportBuilder: (
            MobileGrantSubject,
            MobileBinding,
            MobileGrantStore,
            MobileExecutionCoordinator,
            () -> Set<String>,
        ) -> ConnectorBackgroundTransport,
        expectedDeviceId: String? = null,
        expectedProfile: String? = null,
        clockWallMs: () -> Long = System::currentTimeMillis,
        registrationPaused: Boolean = false,
        isRegistrationActive: () -> Boolean = { !registrationWithdrawnOrPending },
        isPaused: () -> Boolean = { registrationPaused },
        sessionEpochProvider: (MobileGrantSubject) -> Long = { subject -> grantStore.sessionEpochFor(subject) },
    ): ConnectorBackgroundBinding? {
        val existing = bindingRef.get()
        if (existing != null) {
            val deviceOk = expectedDeviceId == null || existing.deviceId == expectedDeviceId
            val profileOk = expectedProfile == null || existing.subject.botProfile == expectedProfile
            if (deviceOk &&
                profileOk &&
                !registrationWithdrawnOrPending &&
                !registrationPaused &&
                accountOrigin?.trimEnd('/') == existing.subject.normalizedOrigin &&
                accountIdentity == existing.subject.accountIdentity &&
                existing.current
            ) {
                return existing
            }
        }
        val meta = metadataStore.load() ?: return null
        if (expectedDeviceId != null && meta.deviceId != expectedDeviceId) return null
        if (expectedProfile != null && meta.botProfile != expectedProfile) return null

        val subject = meta.toSubject()
        val normalizedOrigin = accountOrigin?.trim()?.removeSuffix("/").orEmpty()
        if (normalizedOrigin != subject.normalizedOrigin || accountIdentity != subject.accountIdentity) return null
        if (registrationWithdrawnOrPending || grantStore.isRetired(subject)) {
            metadataStore.clear(subject)
            return null
        }
        if (registrationPaused) return null
        val eligibility =
            evaluateConnectorBackgroundEligibility(
                store = grantStore,
                subject = subject,
                screenUnlocked = true,
                nowWallMs = clockWallMs(),
                availableCalendarIds = availableCalendars().keys,
                writableCalendarIds = writableCalendarIds(),
            )
        if (!eligibility.canRunInBackground) {
            metadataStore.clear(subject)
            return null
        }

        val deviceBinding = deviceBindingResolver(subject.botProfile) ?: return null
        if (deviceBinding.id != subject.deviceId) return null

        val coordinator = MobileExecutionCoordinator(grantStore, clockWallMs)
        val calIdsProvider = { availableCalendars().keys }
        val transport = transportBuilder(subject, deviceBinding, grantStore, coordinator, calIdsProvider)
        val restored =
            ConnectorBackgroundBinding(
                subject = subject,
                deviceId = deviceBinding.id,
                store = grantStore,
                coordinator = coordinator,
                transport = transport,
                phoneLock = phoneLock,
                availableCalendarIds = calIdsProvider,
                writableCalendarIds = writableCalendarIds,
                calendarAliasResolver = { id, writable ->
                    val name = availableCalendars()[id]?.name
                    ConnectorCalendarAlias(
                        id = id,
                        title = name ?: if (writable) "已授权日历" else "手机日历",
                        writable = writable,
                    )
                },
                onAuthExpired = {
                    clearBinding(
                        subject = subject,
                        metadataStore = metadataStore,
                        clearPersisted = false,
                        coordinator = coordinator,
                    )
                },
                isRegistrationActive = isRegistrationActive,
                isPaused = isPaused,
                sessionEpochProvider = { sessionEpochProvider(subject) },
            )
        if (grantStore.isRetired(subject)) return null
        return try {
            if (attachBindingIfSlotAvailable(restored, metadataStore = metadataStore)) restored else null
        } catch (_: IllegalStateException) {
            null
        }
    }

    /**
     * Returns the live in-memory [ConnectorBackgroundBinding], or on cold start (after process
     * death / reboot) reconstructs it fail-closed from persisted non-sensitive metadata +
     * [MobileGrantStore] + Keystore [existingMobileBinding] + signed-in [DashboardAccount].
     */
    fun restoreOrCurrentBinding(
        context: Context,
        expectedDeviceId: String? = null,
        expectedProfile: String? = null,
        metadataStore: ConnectorBindingMetadataStore = ConnectorBindingMetadataStore.forContext(context),
        grantStoreFactory: (Context) -> MobileGrantStore = { MobileGrantStore.forContext(it) },
        accountResolver: (Context) -> DashboardAccount? = { app ->
            runCatching { DashboardSessions.get(app).account?.takeIf { it.api.hasSession() } }.getOrNull()
        },
        deviceBindingResolver: (AccountStorageScope, String) -> MobileBinding? = { storage, profile ->
            runCatching { existingMobileBinding(storage, profile, previous = false) }.getOrNull()
        },
        phoneLockFactory: (Context) -> PhoneLock = { AndroidPhoneLock(it) },
        availableCalendarsResolver: (Context) -> Map<String, DeviceCalendar> = { app ->
            val source = LocalCalendarSource(app)
            if (source.permitted()) {
                runCatching { source.calendars().associateBy { it.id.toString() } }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }
        },
        writableCalendarIdsResolver: (Context) -> Set<String> = ::readAndroidWritableCalendarIds,
        transportBuilder: (
            Context,
            DashboardAccount,
            MobileGrantSubject,
            MobileBinding,
            MobileGrantStore,
            MobileExecutionCoordinator,
            () -> Set<String>,
        ) -> ConnectorBackgroundTransport = { app, account, subject, deviceBinding, store, coordinator, calIds ->
            val dispatcher =
                MobileBackgroundRequestDispatcher.forContext(
                    context = app,
                    subject = subject,
                    store = store,
                    coordinator = coordinator,
                    availableCalendarIds = calIds,
                )
            val phoneLock = AndroidPhoneLock(app)
            val isBindingActive = {
                val live = runCatching { MobileRegistration(app, account.storage, subject.botProfile, false) }.getOrNull()
                account.api.reminderOwner(account.storage.key) == account.reminderOwner &&
                    !store.isRetired(subject) &&
                    live != null &&
                    live.registered &&
                    !live.paused &&
                    !live.withdrawn &&
                    !live.withdrawalPending &&
                    live.deviceId == deviceBinding.id
            }
            val sessionEpoch = {
                val regEpoch =
                    runCatching { MobileRegistration(app, account.storage, subject.botProfile, false).sessionEpoch }.getOrDefault(0L)
                store.sessionEpochFor(subject) + regEpoch
            }
            dispatcher.asBackgroundTransport(
                client =
                    account.api.mobileConnector(subject.botProfile) {
                        check(isBindingActive()) { "后台连接绑定已失效" }
                    },
                binding = deviceBinding,
                receipts = MobileReceiptLog(app, account.storage, subject.botProfile),
                effectLedger = MobileEffectLedger(app, account.storage, subject.botProfile),
                phoneLock = phoneLock,
                isBindingActive = isBindingActive,
                context = app,
                sessionEpochProvider = sessionEpoch,
            )
        },
        clockWallMs: () -> Long = System::currentTimeMillis,
    ): ConnectorBackgroundBinding? {
        val app = context.applicationContext
        val meta = metadataStore.load() ?: return null
        if (expectedDeviceId != null && meta.deviceId != expectedDeviceId) return null
        if (expectedProfile != null && meta.botProfile != expectedProfile) return null
        val account = accountResolver(app) ?: return null
        if (meta.accountIdentity != account.storage.identity ||
            meta.normalizedOrigin !=
            account.api.origin
                .toString()
                .trimEnd('/')
        ) {
            return null
        }
        val grantStore = grantStoreFactory(app)
        val calendarsProvider = { availableCalendarsResolver(app) }
        val registration =
            runCatching { MobileRegistration(app, account.storage, meta.botProfile, false) }.getOrNull()
        val withdrawnOrPending = registration == null || !registration.registered || registration.deviceId != meta.deviceId
        val paused = registration?.paused == true
        return restoreBindingFromPersistedMeta(
            metadataStore = metadataStore,
            grantStore = grantStore,
            accountOrigin =
                account.api.origin
                    .toString()
                    .removeSuffix("/"),
            accountIdentity = account.storage.identity,
            registrationWithdrawnOrPending = withdrawnOrPending,
            deviceBindingResolver = { profile -> deviceBindingResolver(account.storage, profile) },
            phoneLock = phoneLockFactory(app),
            availableCalendars = calendarsProvider,
            writableCalendarIds = { writableCalendarIdsResolver(app) },
            transportBuilder = { resolvedSubject, deviceBinding, store, coordinator, calIds ->
                transportBuilder(app, account, resolvedSubject, deviceBinding, store, coordinator, calIds)
            },
            expectedDeviceId = meta.deviceId,
            expectedProfile = meta.botProfile,
            clockWallMs = clockWallMs,
            registrationPaused = paused,
            isRegistrationActive = {
                val live = runCatching { MobileRegistration(app, account.storage, meta.botProfile, false) }.getOrNull()
                live != null && live.registered && live.deviceId == meta.deviceId
            },
            isPaused = {
                runCatching { MobileRegistration(app, account.storage, meta.botProfile, false).paused }.getOrDefault(false)
            },
            sessionEpochProvider = { resolvedSubject ->
                val regEpoch =
                    runCatching { MobileRegistration(app, account.storage, meta.botProfile, false).sessionEpoch }.getOrDefault(0L)
                grantStore.sessionEpochFor(resolvedSubject) + regEpoch
            },
        )
    }

    @Synchronized
    internal fun detachRuntimeIf(expected: ConnectorBackgroundRuntime?) {
        if (expected == null) return
        if (runtimeRef.get() === expected) {
            runtimeRef.set(null)
            publishRuntimeSubject()
        }
    }

    @Synchronized
    internal fun attachRuntime(runtime: ConnectorBackgroundRuntime?) {
        if (runtime != null && bindingRef.get()?.let { runtime.isBoundTo(it) && it.current } != true) {
            runtime.close()
            publishRuntimeSubject()
            return
        }
        val previous = runtimeRef.getAndSet(runtime)
        if (previous != null && previous !== runtime) {
            previous.close()
        }
        publishRuntimeSubject()
    }

    private val pendingClaims = ConcurrentHashMap.newKeySet<String>()
    private val foregroundReceivers = ConcurrentHashMap<String, ConcurrentHashMap<String, () -> Unit>>()
    private val foregroundHandoffs = ForegroundHandoffs(MAX_FOREGROUND_HANDOFF_QUEUE)
    val foregroundHandoffRevision: StateFlow<Long> = foregroundHandoffs.revision
    private val startSequence = AtomicLong(1L)
    private val latestStartTarget = AtomicReference<Pair<Long, MobileGrantSubject>?>(null)
    private val fgsStateLock = Any()
    private val fgsUnavailableReason = AtomicReference<ConnectorFgsUnavailableReason?>(null)
    private val fgsUnavailableAtWallMs = AtomicLong(0L)
    private val fgsUnavailableExpiresAtWallMs = AtomicLong(0L)
    private val fgsResetEpoch = AtomicLong(0L)
    private val quotaWriteEpoch = AtomicLong(0L)
    private val pendingPersistedQuotaClear = AtomicBoolean(false)
    private val activeQuotaStoreRef = AtomicReference<ConnectorFgsQuotaStore?>(null)

    internal fun currentFgsResetEpoch(): Long = fgsResetEpoch.get()

    internal fun registerQuotaStoreIfEpochMatches(
        quotaStore: ConnectorFgsQuotaStore,
        expectedResetEpoch: Long?,
    ) {
        synchronized(fgsStateLock) {
            if (expectedResetEpoch == null || fgsResetEpoch.get() == expectedResetEpoch) {
                activeQuotaStoreRef.set(quotaStore)
            }
        }
    }

    internal fun markFgsUnavailable(
        reason: ConnectorFgsUnavailableReason,
        quotaStore: ConnectorFgsQuotaStore? = null,
        expectedResetEpoch: Long? = null,
        sdkInt: Int = Build.VERSION.SDK_INT,
        nowWallMs: Long = System.currentTimeMillis(),
        windowMs: Long = CONNECTOR_FGS_QUOTA_WINDOW_MS,
        persistAsync: Boolean = false,
    ): Boolean {
        if (reason == ConnectorFgsUnavailableReason.DATA_SYNC_TIMEOUT && sdkInt < CONNECTOR_DATA_SYNC_QUOTA_MIN_SDK) {
            return false
        }
        val epochAtMark: Long
        val writeEpochAtMark: Long
        val storeToPersist: ConnectorFgsQuotaStore?
        synchronized(fgsStateLock) {
            if (expectedResetEpoch != null && fgsResetEpoch.get() != expectedResetEpoch) {
                return false
            }
            if (quotaStore != null) {
                activeQuotaStoreRef.set(quotaStore)
            }
            epochAtMark = fgsResetEpoch.get()
            writeEpochAtMark = quotaWriteEpoch.incrementAndGet()
            fgsUnavailableReason.set(reason)
            if (reason == ConnectorFgsUnavailableReason.DATA_SYNC_TIMEOUT) {
                val safeStart = nowWallMs.coerceAtLeast(1L)
                val boundedWindow = windowMs.coerceIn(1L, CONNECTOR_FGS_QUOTA_WINDOW_MS)
                fgsUnavailableAtWallMs.set(safeStart)
                fgsUnavailableExpiresAtWallMs.set(safeStart + boundedWindow)
            } else {
                fgsUnavailableAtWallMs.set(0L)
                fgsUnavailableExpiresAtWallMs.set(0L)
            }
            pendingPersistedQuotaClear.set(false)
            storeToPersist = if (persistAsync && reason == ConnectorFgsUnavailableReason.DATA_SYNC_TIMEOUT) quotaStore else null
        }
        if (storeToPersist != null) {
            storeToPersist.markExhaustedAsync(
                nowWallMs = nowWallMs,
                fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                windowMs = windowMs,
                shouldCommit = {
                    fgsResetEpoch.get() == epochAtMark && quotaWriteEpoch.get() == writeEpochAtMark
                },
            )
        }
        return true
    }

    /**
     * Clears current-session/background foreground-service unavailability (API 35+ `dataSync`
     * timeout and system start refusal) when the user genuinely brings the app to the foreground
     * (e.g., from `MainActivity.onResume()`). Never auto-resumes, auto-retries, or auto-resends
     * stopped, fenced, or unknown-outcome old requests.
     */
    fun onUserEnteredForeground() {
        val clearEpoch: Long
        val clearQuotaEpoch: Long
        val storeToClear: ConnectorFgsQuotaStore?
        synchronized(fgsStateLock) {
            clearEpoch = fgsResetEpoch.incrementAndGet()
            clearQuotaEpoch = quotaWriteEpoch.incrementAndGet()
            fgsUnavailableReason.set(null)
            fgsUnavailableAtWallMs.set(0L)
            fgsUnavailableExpiresAtWallMs.set(0L)
            storeToClear = activeQuotaStoreRef.get()
            pendingPersistedQuotaClear.set(storeToClear == null)
        }
        if (storeToClear != null) {
            val cleared =
                runCatching {
                    storeToClear.clearAsync(
                        shouldClear = {
                            fgsResetEpoch.get() == clearEpoch &&
                                quotaWriteEpoch.get() == clearQuotaEpoch &&
                                fgsUnavailableReason.get() != ConnectorFgsUnavailableReason.DATA_SYNC_TIMEOUT
                        },
                    )
                }.getOrDefault(false)
            if (!cleared) {
                synchronized(fgsStateLock) {
                    if (fgsResetEpoch.get() == clearEpoch &&
                        quotaWriteEpoch.get() == clearQuotaEpoch &&
                        fgsUnavailableReason.get() == null
                    ) {
                        pendingPersistedQuotaClear.set(true)
                    }
                }
            }
        }
    }

    internal fun isConnectorFgsUnavailable(
        quotaStore: ConnectorFgsQuotaStore? = null,
        nowWallMs: Long = System.currentTimeMillis(),
        sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
    ): Boolean {
        val sdkInt = sdkIntProvider()
        val shouldClearPersisted: Boolean
        val clearEpoch: Long
        val clearQuotaEpoch: Long
        val inMemoryReason: ConnectorFgsUnavailableReason?
        val startedAt: Long
        val expiresAt: Long
        synchronized(fgsStateLock) {
            if (quotaStore != null) {
                activeQuotaStoreRef.set(quotaStore)
            }
            inMemoryReason = fgsUnavailableReason.get()
            startedAt = fgsUnavailableAtWallMs.get()
            expiresAt = fgsUnavailableExpiresAtWallMs.get()
            if (quotaStore != null && pendingPersistedQuotaClear.get()) {
                pendingPersistedQuotaClear.set(false)
                shouldClearPersisted = inMemoryReason != ConnectorFgsUnavailableReason.DATA_SYNC_TIMEOUT
            } else {
                shouldClearPersisted = false
            }
            clearEpoch = fgsResetEpoch.get()
            clearQuotaEpoch = quotaWriteEpoch.get()
        }
        if (shouldClearPersisted && quotaStore != null) {
            val cleared =
                runCatching {
                    quotaStore.clearAsync(
                        shouldClear = {
                            fgsResetEpoch.get() == clearEpoch &&
                                quotaWriteEpoch.get() == clearQuotaEpoch &&
                                fgsUnavailableReason.get() != ConnectorFgsUnavailableReason.DATA_SYNC_TIMEOUT
                        },
                    )
                }.getOrDefault(false)
            if (!cleared) {
                synchronized(fgsStateLock) {
                    if (fgsResetEpoch.get() == clearEpoch &&
                        quotaWriteEpoch.get() == clearQuotaEpoch &&
                        fgsUnavailableReason.get() != ConnectorFgsUnavailableReason.DATA_SYNC_TIMEOUT
                    ) {
                        pendingPersistedQuotaClear.set(true)
                    }
                }
            }
            return inMemoryReason == ConnectorFgsUnavailableReason.SYSTEM_REFUSED
        }
        if (inMemoryReason == ConnectorFgsUnavailableReason.SYSTEM_REFUSED) {
            return true
        }
        if (inMemoryReason == ConnectorFgsUnavailableReason.DATA_SYNC_TIMEOUT) {
            if (sdkInt < CONNECTOR_DATA_SYNC_QUOTA_MIN_SDK) {
                return false
            }
            if (expiresAt > startedAt && nowWallMs in startedAt until expiresAt) {
                return true
            }
            synchronized(fgsStateLock) {
                if (fgsResetEpoch.get() == clearEpoch &&
                    quotaWriteEpoch.get() == clearQuotaEpoch &&
                    fgsUnavailableReason.get() == ConnectorFgsUnavailableReason.DATA_SYNC_TIMEOUT
                ) {
                    fgsUnavailableReason.set(null)
                    fgsUnavailableAtWallMs.set(0L)
                    fgsUnavailableExpiresAtWallMs.set(0L)
                }
            }
            quotaStore?.let { store ->
                runCatching {
                    store.clearAsync(
                        shouldClear = {
                            fgsResetEpoch.get() == clearEpoch &&
                                quotaWriteEpoch.get() == clearQuotaEpoch &&
                                fgsUnavailableReason.get() != ConnectorFgsUnavailableReason.DATA_SYNC_TIMEOUT
                        },
                    )
                }
            }
            return false
        }
        if (quotaStore != null && sdkInt >= CONNECTOR_DATA_SYNC_QUOTA_MIN_SDK) {
            return quotaStore.isExhausted(nowWallMs)
        }
        return false
    }

    internal fun resetFgsAvailabilityForTest() {
        synchronized(fgsStateLock) {
            fgsResetEpoch.incrementAndGet()
            quotaWriteEpoch.incrementAndGet()
            fgsUnavailableReason.set(null)
            fgsUnavailableAtWallMs.set(0L)
            fgsUnavailableExpiresAtWallMs.set(0L)
            pendingPersistedQuotaClear.set(false)
            activeQuotaStoreRef.set(null)
        }
    }

    @Synchronized
    fun beginStartIntent(subject: MobileGrantSubject): Long {
        val seq = startSequence.incrementAndGet()
        latestStartTarget.set(seq to subject)
        pendingStartSubjectFlow.value = subject
        return seq
    }

    @Synchronized
    fun invalidateStartIntents(subject: MobileGrantSubject? = null) {
        val latest = latestStartTarget.get()
        if (subject != null && latest != null && !latest.second.matches(subject)) {
            return
        }
        startSequence.incrementAndGet()
        if (subject == null || latest?.second?.matches(subject) == true) {
            latestStartTarget.set(null)
        }
        val pending = pendingStartSubjectFlow.value
        if (subject == null || pending?.matches(subject) == true) {
            pendingStartSubjectFlow.value = null
        }
    }

    @Synchronized
    fun invalidateStartIntentsIfLatest(
        subject: MobileGrantSubject,
        expectedStartSequence: Long?,
    ) {
        val latest = latestStartTarget.get()
        if (expectedStartSequence != null && startSequence.get() != expectedStartSequence) return
        if (latest != null && !latest.second.matches(subject)) return
        if (latest == null && expectedStartSequence == null) return
        startSequence.incrementAndGet()
        if (latest != null && latest.second.matches(subject)) {
            latestStartTarget.set(null)
        }
        val pending = pendingStartSubjectFlow.value
        if (pending != null && pending.matches(subject)) {
            pendingStartSubjectFlow.value = null
        }
    }

    @Synchronized
    fun latestStartState(): Pair<Long, MobileGrantSubject?> = startSequence.get() to latestStartTarget.get()?.second

    private fun pendingClaimKey(subject: MobileGrantSubject): String =
        "${subject.normalizedOrigin}\u0000${subject.accountIdentity}\u0000${subject.deviceId}\u0000${subject.botProfile}"

    fun registerForegroundReceiver(
        subject: MobileGrantSubject,
        token: String,
        onWake: () -> Unit = {},
    ) {
        val key = pendingClaimKey(subject)
        foregroundReceivers.computeIfAbsent(key) { ConcurrentHashMap() }[token] = onWake
    }

    fun unregisterForegroundReceiver(
        subject: MobileGrantSubject,
        token: String,
    ) {
        val key = pendingClaimKey(subject)
        foregroundReceivers[key]?.let { map ->
            map.remove(token)
            if (map.isEmpty()) foregroundReceivers.remove(key, map)
        }
    }

    fun isForegroundReceiverActiveFor(subject: MobileGrantSubject): Boolean =
        foregroundReceivers[pendingClaimKey(subject)]?.isNotEmpty() == true

    fun nudgeForegroundReceiverFor(subject: MobileGrantSubject): Boolean {
        val callbacks = foregroundReceivers[pendingClaimKey(subject)]?.values?.toList() ?: return false
        if (callbacks.isEmpty()) return false
        callbacks.forEach { callback -> runCatching { callback() } }
        return true
    }

    fun hasForegroundHandoff(subject: MobileGrantSubject): Boolean = foregroundHandoffs.contains(subject)

    fun foregroundHandoffTicket(
        subject: MobileGrantSubject,
        expectedSessionEpoch: Long,
        coordinator: MobileExecutionCoordinator,
        nowWallMs: Long = System.currentTimeMillis(),
    ): ForegroundHandoffTicket? = foregroundHandoffs.ticket(subject, expectedSessionEpoch, coordinator, nowWallMs)

    fun foregroundHandoffSummary(
        subject: MobileGrantSubject,
        expectedSessionEpoch: Long,
        coordinator: MobileExecutionCoordinator,
        nowWallMs: Long = System.currentTimeMillis(),
    ): ForegroundHandoffSummary? = foregroundHandoffs.summary(subject, expectedSessionEpoch, coordinator, nowWallMs)

    fun enqueueForegroundHandoff(
        subject: MobileGrantSubject,
        request: MobileClaimedRequest,
        claimedSessionEpoch: Long = 0L,
        currentSessionEpochProvider: (() -> Long)? = null,
        source: ConnectorBackgroundBinding? = null,
        clockWallMs: () -> Long = System::currentTimeMillis,
    ): MobileClaimedRequest? =
        foregroundHandoffs.add(
            HandoffClaimEntry(subject, request, claimedSessionEpoch, source, clockWallMs),
            currentSessionEpochProvider,
        ) { nudgeForegroundReceiverFor(subject) }

    fun drainForegroundHandoff(
        subject: MobileGrantSubject,
        nowWallMs: Long = System.currentTimeMillis(),
        expectedSessionEpoch: Long? = null,
        isLeaseCurrent: (MobileClaimedRequest) -> Boolean = { true },
        onStaleSessionEpoch: (MobileClaimedRequest) -> Unit = {},
        limit: Int = Int.MAX_VALUE,
        onTaken: () -> Unit = {},
        retryTicket: ForegroundHandoffTicket? = null,
        onAccepted: (HandoffClaimEntry) -> Unit = {},
    ): List<MobileClaimedRequest> {
        val valid = mutableListOf<MobileClaimedRequest>()
        // Do not let an obsolete head block a newer, still valid handoff behind it.
        do {
            val batch = foregroundHandoffs.take(subject, limit, retryTicket, onTaken)
            if (batch.isEmpty()) break
            for (entry in batch) {
                val request = entry.request
                if (expectedSessionEpoch != null && entry.claimedSessionEpoch != expectedSessionEpoch) {
                    onStaleSessionEpoch(request)
                } else if (entry.readyForReservation(nowWallMs) && isLeaseCurrent(request)) {
                    onAccepted(entry)
                    valid.add(request)
                }
            }
        } while (valid.isEmpty() && limit == 1)
        return valid
    }

    fun clearForegroundHandoff(subject: MobileGrantSubject? = null): List<HandoffClaimEntry> = foregroundHandoffs.take(subject)

    fun tryBeginPendingClaim(subject: MobileGrantSubject): Boolean = pendingClaims.add(pendingClaimKey(subject))

    fun endPendingClaim(subject: MobileGrantSubject) {
        pendingClaims.remove(pendingClaimKey(subject))
    }

    fun isServiceRuntimeActive(): Boolean = runtimeRef.get()?.isRunning == true

    fun isServiceRuntimeActiveOtherThan(expectedOldRuntime: ConnectorBackgroundRuntime?): Boolean {
        val active = runtimeRef.get() ?: return false
        return active !== expectedOldRuntime && active.isRunning
    }

    fun isServiceRuntimeActiveFor(subject: MobileGrantSubject): Boolean =
        runtimeRef.get()?.isRunning == true && bindingRef.get()?.subject?.matches(subject) == true

    fun nudgeRunningRuntimeFor(subject: MobileGrantSubject): Boolean {
        val active = runtimeRef.get() ?: return false
        val current = bindingRef.get() ?: return false
        if (!active.isRunning || !active.isBoundTo(current) || !current.subject.matches(subject)) return false
        active.nudgePoll()
        return true
    }

    fun nudgeRunning(): Boolean {
        val active = runtimeRef.get() ?: return false
        val current = bindingRef.get() ?: return false
        if (!active.isRunning || !active.isBoundTo(current)) return false
        active.nudgePoll()
        return true
    }
}

/**
 * Android 14+ (API 34+) Foreground Service (`dataSync`) keeping explicitly authorized
 * `hermes-mobile-app-connector` background polling alive when the user leaves the chat or locks
 * the screen. Refuses to run and calls `stopSelf()` immediately when no grant permits background
 * execution (or when grants are revoked).
 */
class MobileConnectorBackgroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serviceLock = Any()
    private var runtime: ConnectorBackgroundRuntime? = null
    private var activeSubject: MobileGrantSubject? = null
    private var activeGeneration: Long = 0L
    private var activeStopToken: String? = null
    private var activeStartSequence: Long = 0L
    private val activeStartIds = mutableSetOf<Int>()
    private var lastNotificationKey: String? = null
    private var routeObserver: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val action = intent?.action ?: ACTION_CONNECTOR_BG_START
        val startedAsForeground = intent?.getBooleanExtra(EXTRA_STARTED_AS_FOREGROUND, false) == true
        if (action == ACTION_CONNECTOR_BG_STOP) {
            val stopMatch =
                synchronized(serviceLock) {
                    val allowed =
                        shouldApplyConnectorBgStop(
                            intentOrigin = intent?.getStringExtra(EXTRA_STOP_ORIGIN),
                            intentAccountIdentity = intent?.getStringExtra(EXTRA_STOP_ACCOUNT_IDENTITY),
                            intentDeviceId = intent?.getStringExtra(EXTRA_STOP_DEVICE_ID),
                            intentBotProfile = intent?.getStringExtra(EXTRA_STOP_BOT_PROFILE),
                            intentGeneration = intent?.getLongExtra(EXTRA_STOP_GENERATION, 0L) ?: 0L,
                            activeSubject = activeSubject,
                            activeGeneration = activeGeneration,
                            intentStopToken = intent?.getStringExtra(EXTRA_STOP_TOKEN),
                            activeStopToken = activeStopToken,
                        )
                    val subject = activeSubject
                    if (allowed && subject != null) Triple(subject, activeGeneration, activeStopToken) else null
                } ?: return START_NOT_STICKY
            val (targetToPause, targetGeneration, targetToken) = stopMatch
            runCatching {
                MobileRegistration.markPaused(
                    context = applicationContext,
                    accountIdentity = targetToPause.accountIdentity,
                    profile = targetToPause.botProfile,
                    paused = true,
                )
            }
            val matchingBinding = MobileConnectorBackgroundRegistry.currentBinding()?.takeIf { it.subject.matches(targetToPause) }
            matchingBinding?.store?.bumpSessionEpoch(targetToPause)
            val cleared = MobileConnectorBackgroundRegistry.clearForegroundHandoff(targetToPause)
            if (cleared.isNotEmpty()) {
                val fenceCoordinator =
                    matchingBinding?.coordinator
                        ?: MobileExecutionCoordinator(MobileGrantStore.forContext(applicationContext))
                fenceCoordinator.recordRevokedFence(targetToPause, cleared.map { it.request.id }, System.currentTimeMillis())
            }
            MobileConnectorBackgroundRegistry.invalidateStartIntents(targetToPause)
            shutdownSelf(
                startedAsForeground = startedAsForeground,
                expectedSubject = targetToPause,
                expectedGeneration = targetGeneration,
                expectedStopToken = targetToken,
            )
            return START_NOT_STICKY
        }

        val startOrigin = intent?.getStringExtra(EXTRA_START_ORIGIN)
        val startAccount = intent?.getStringExtra(EXTRA_START_ACCOUNT_IDENTITY)
        val startDevice = intent?.getStringExtra(EXTRA_START_DEVICE_ID)
        val startProfile = intent?.getStringExtra(EXTRA_START_BOT_PROFILE)
        val startSeq = intent?.getLongExtra(EXTRA_START_SEQUENCE, 0L) ?: 0L
        val startEpoch = intent?.getLongExtra(EXTRA_START_SESSION_EPOCH, -1L) ?: -1L
        val binding =
            MobileConnectorBackgroundRegistry.restoreOrCurrentBinding(
                context = applicationContext,
                expectedDeviceId = startDevice?.takeIf { it.isNotBlank() },
                expectedProfile = startProfile?.takeIf { it.isNotBlank() },
            )
        val quotaStore = ConnectorFgsQuotaStore.forContext(applicationContext)
        if (MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(quotaStore, System.currentTimeMillis())) {
            // startIfEligible is the primary gate blocking startForegroundService while unavailable.
            // If a late or direct startForegroundService intent still arrives here, do NOT attempt
            // an unavailable dataSync promotion; log safely, hand off to fallback, and stop.
            invalidateConnectorBgStartIfRejected(
                intentOrigin = startOrigin,
                intentAccountIdentity = startAccount,
                intentDeviceId = startDevice,
                intentBotProfile = startProfile,
                intentStartSequence = startSeq,
                bindingSubject = binding?.subject,
            )
            Log.w(
                CONNECTOR_BG_LOG_TAG,
                "dataSync FGS unavailable; skipping foreground promotion " +
                    "(startedAsForeground=$startedAsForeground) and handing off to fallback",
            )
            enqueueConnectorFgsFallback(
                binding = binding,
                scheduler = AndroidWorkManagerScheduler(applicationContext),
                relayFallback = { RelayJobs.request(applicationContext, urgent = false) },
            )
            shutdownSelf(startedAsForeground = false)
            return START_NOT_STICKY
        }
        val (latestSeq, latestTarget) = MobileConnectorBackgroundRegistry.latestStartState()
        val startAllowed =
            shouldApplyConnectorBgStart(
                intentOrigin = startOrigin,
                intentAccountIdentity = startAccount,
                intentDeviceId = startDevice,
                intentBotProfile = startProfile,
                intentStartSequence = startSeq,
                intentSessionEpoch = startEpoch,
                binding = binding,
                expectedLatestSubject = latestTarget,
                latestStartSequence = latestSeq,
            )
        if (!startAllowed || binding == null) {
            invalidateConnectorBgStartIfRejected(
                intentOrigin = startOrigin,
                intentAccountIdentity = startAccount,
                intentDeviceId = startDevice,
                intentBotProfile = startProfile,
                intentStartSequence = startSeq,
                bindingSubject = binding?.subject,
            )
            val hasRunning = synchronized(serviceLock) { runtime != null }
            if (!hasRunning) {
                shutdownSelf(startedAsForeground)
            }
            return START_NOT_STICKY
        }

        val eligibility =
            evaluateConnectorBackgroundEligibility(
                store = binding.store,
                subject = binding.subject,
                screenUnlocked = binding.phoneLock.unlocked(),
                availableCalendarIds = binding.availableCalendarIds(),
                calendarAliasResolver = binding.calendarAliasResolver,
                writableCalendarIds = binding.writableCalendarIds(),
            )
        if (!eligibility.canRunNow) {
            MobileConnectorBackgroundRegistry.invalidateStartIntentsIfLatest(binding.subject, startSeq.takeIf { it > 0L })
            shutdownSelf(startedAsForeground)
            return START_NOT_STICKY
        }

        val existingInfo =
            synchronized(serviceLock) {
                Triple(runtime, activeGeneration, activeStopToken)
            }
        val (existing, existingGen, existingToken) = existingInfo
        if (existing != null && existing.isRunning && existing.isBoundTo(binding)) {
            if (!promoteForeground(eligibility, binding.subject, existingGen, existingToken)) {
                MobileConnectorBackgroundRegistry.invalidateStartIntentsIfLatest(binding.subject, startSeq.takeIf { it > 0L })
                shutdownSelf(
                    startedAsForeground = false,
                    expectedRuntime = existing,
                    expectedGeneration = existingGen,
                    expectedStopToken = existingToken,
                )
                return START_NOT_STICKY
            }
            synchronized(serviceLock) {
                if (activeGeneration == existingGen && activeStopToken == existingToken) {
                    activeStartIds.add(startId)
                    if (startSeq > 0L) activeStartSequence = startSeq
                }
            }
            MobileConnectorBackgroundRegistry.notifyRuntimeStateChanged()
            existing.nudgePoll()
            return START_NOT_STICKY
        }
        val generation = nextGeneration.getAndIncrement()
        val stopToken = UUID.randomUUID().toString()
        val recordedSeq = if (startSeq > 0L) startSeq else latestSeq
        val previous =
            synchronized(serviceLock) {
                val old = runtime
                runtime = null
                activeSubject = binding.subject
                activeGeneration = generation
                activeStopToken = stopToken
                activeStartSequence = recordedSeq
                activeStartIds.clear()
                activeStartIds.add(startId)
                old
            }
        if (!promoteForeground(eligibility, binding.subject, generation, stopToken)) {
            MobileConnectorBackgroundRegistry.invalidateStartIntentsIfLatest(binding.subject, recordedSeq.takeIf { it > 0L })
            if (previous != null) {
                previous.close()
                MobileConnectorBackgroundRegistry.detachRuntimeIf(previous)
            }
            shutdownSelf(
                startedAsForeground = false,
                expectedSubject = binding.subject,
                expectedGeneration = generation,
                expectedStopToken = stopToken,
            )
            return START_NOT_STICKY
        }
        if (routeObserver?.isActive != true) {
            // Passive route observation. Only the existing grant-aware poll loop may claim work.
            routeObserver = serviceScope.launch { DeviceNetwork.watch(applicationContext).collect {} }
        }
        if (previous != null) {
            previous.close()
            MobileConnectorBackgroundRegistry.detachRuntimeIf(previous)
        }

        val createdRef = AtomicReference<ConnectorBackgroundRuntime?>()
        val created =
            ConnectorBackgroundRuntime(
                binding = binding,
                scope = serviceScope,
                onStatusChanged = { updated ->
                    val current = synchronized(serviceLock) { runtime === createdRef.get() }
                    if (current && updated.canRunNow) {
                        updateNotification(updated, binding.subject, generation, stopToken)
                    }
                },
                onShouldStopSelf = {
                    shutdownSelf(
                        startedAsForeground = false,
                        expectedRuntime = createdRef.get(),
                        expectedGeneration = generation,
                        expectedStopToken = stopToken,
                    )
                },
            )
        createdRef.set(created)
        synchronized(serviceLock) {
            if (activeGeneration != generation || activeStopToken != stopToken) {
                created.close()
                return START_NOT_STICKY
            }
            runtime = created
        }
        if (created.start()) {
            MobileConnectorBackgroundRegistry.attachRuntime(created)
        } else {
            MobileConnectorBackgroundRegistry.invalidateStartIntentsIfLatest(binding.subject, recordedSeq.takeIf { it > 0L })
            shutdownSelf(
                startedAsForeground = false,
                expectedRuntime = created,
                expectedGeneration = generation,
                expectedStopToken = stopToken,
            )
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val old =
            synchronized(serviceLock) {
                val existing = runtime
                runtime = null
                activeSubject = null
                activeGeneration = 0L
                activeStopToken = null
                activeStartSequence = 0L
                activeStartIds.clear()
                existing
            }
        old?.close()
        MobileConnectorBackgroundRegistry.detachRuntimeIf(old)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onTimeout(startId: Int) {
        // API 34 single-arg onTimeout is shortService-only, not dataSync. Stop cleanly without
        // marking dataSync quota exhausted.
        val detached = detachRuntimeForTimeout(expectedStartId = startId)
        if (detached.stale && !detached.alreadyStopped) {
            Log.w(
                CONNECTOR_BG_LOG_TAG,
                "Ignoring stale single-arg onTimeout(startId=$startId); newer runtime generation active",
            )
            return
        }
        handleLegacyShortServiceTimeout(
            runtime = detached.runtime,
            targetSubject = detached.subject,
            isStale = detached.stale,
            alreadyStopped = detached.alreadyStopped,
            expectedStartSequence = detached.startSequence,
            postStopCheck = {
                !MobileConnectorBackgroundRegistry.isServiceRuntimeActiveOtherThan(detached.runtime)
            },
            onStopForeground = { stopForeground(STOP_FOREGROUND_REMOVE) },
            onStopSelf = { stopSelf() },
            postStopExecutor = { task ->
                Log.w(
                    CONNECTOR_BG_LOG_TAG,
                    "Single-arg onTimeout(startId=$startId) is shortService-only, not dataSync; " +
                        "stopping cleanly without marking dataSync quota exhausted",
                )
                timeoutCleanupScope.launch { task() }
            },
        )
    }

    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        // Android 15+ (API 35+) enforces a 6-hour dataSync FGS timeout per 24-hour rolling window
        // that resets when the user brings the app to the foreground.
        handleFgsTimeout(startId = startId, fgsType = fgsType)
    }

    private data class DetachedTimeoutState(
        val runtime: ConnectorBackgroundRuntime?,
        val subject: MobileGrantSubject?,
        val resetEpoch: Long,
        val startSequence: Long?,
        val stale: Boolean,
        val alreadyStopped: Boolean,
    )

    private fun detachRuntimeForTimeout(expectedStartId: Int): DetachedTimeoutState {
        val resetEpoch = MobileConnectorBackgroundRegistry.currentFgsResetEpoch()
        return synchronized(serviceLock) {
            if (activeGeneration == 0L) {
                return@synchronized DetachedTimeoutState(
                    runtime = null,
                    subject = null,
                    resetEpoch = resetEpoch,
                    startSequence = null,
                    stale = true,
                    alreadyStopped = true,
                )
            }
            if (expectedStartId > 0 && activeStartIds.isNotEmpty() && expectedStartId !in activeStartIds) {
                return@synchronized DetachedTimeoutState(
                    runtime = null,
                    subject = null,
                    resetEpoch = resetEpoch,
                    startSequence = null,
                    stale = true,
                    alreadyStopped = false,
                )
            }
            val existing = runtime
            val subject = activeSubject
            val startSeq = activeStartSequence.takeIf { it > 0L }
            runtime = null
            activeSubject = null
            activeGeneration = 0L
            activeStopToken = null
            activeStartSequence = 0L
            activeStartIds.clear()
            DetachedTimeoutState(
                runtime = existing,
                subject = subject,
                resetEpoch = resetEpoch,
                startSequence = startSeq,
                stale = false,
                alreadyStopped = false,
            )
        }
    }

    private fun handleFgsTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        val detached = detachRuntimeForTimeout(expectedStartId = startId)
        if (detached.stale) {
            if (detached.alreadyStopped) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            } else {
                Log.w(
                    CONNECTOR_BG_LOG_TAG,
                    "Ignoring stale onTimeout(startId=$startId, fgsType=$fgsType); newer runtime generation active",
                )
            }
            return
        }
        val app = applicationContext
        handleConnectorFgsTimeout(
            fgsType = fgsType,
            runtime = detached.runtime,
            targetSubject = detached.subject,
            quotaStoreProvider = { ConnectorFgsQuotaStore.forContext(app) },
            schedulerProvider = { AndroidWorkManagerScheduler(app) },
            expectedResetEpoch = detached.resetEpoch,
            expectedStartSequence = detached.startSequence,
            postStopCheck = {
                MobileConnectorBackgroundRegistry.currentFgsResetEpoch() == detached.resetEpoch &&
                    !MobileConnectorBackgroundRegistry.isServiceRuntimeActiveOtherThan(detached.runtime)
            },
            bindingResolver = {
                val subject = detached.subject
                MobileConnectorBackgroundRegistry.currentBinding()?.takeIf { subject == null || it.subject.matches(subject) }
                    ?: MobileConnectorBackgroundRegistry.restoreOrCurrentBinding(
                        context = app,
                        expectedDeviceId = subject?.deviceId,
                        expectedProfile = subject?.botProfile,
                    )
            },
            relayFallback = { RelayJobs.request(app, urgent = false) },
            onStopForeground = { stopForeground(STOP_FOREGROUND_REMOVE) },
            onStopSelf = { stopSelf() },
            postStopExecutor = { task -> timeoutCleanupScope.launch { task() } },
            onQuotaPersistFailed = {
                Log.w(CONNECTOR_BG_LOG_TAG, "Failed to persist dataSync FGS quota exhaustion state during onTimeout")
            },
        )
    }

    private fun shutdownSelf(
        startedAsForeground: Boolean,
        expectedRuntime: ConnectorBackgroundRuntime? = null,
        expectedSubject: MobileGrantSubject? = null,
        expectedGeneration: Long? = null,
        expectedStopToken: String? = null,
    ) {
        val toClose =
            synchronized(serviceLock) {
                if (expectedRuntime != null && runtime !== expectedRuntime) return
                if (expectedSubject != null && activeSubject?.matches(expectedSubject) != true) return
                if (expectedGeneration != null && activeGeneration != expectedGeneration) return
                if (expectedStopToken != null && activeStopToken != expectedStopToken) return
                val existing = runtime
                runtime = null
                activeSubject = null
                activeGeneration = 0L
                activeStopToken = null
                activeStartSequence = 0L
                activeStartIds.clear()
                existing
            }
        // Only non-exhausted early exits pass startedAsForeground=true to satisfy Android 14+
        // startForegroundService contracts; exhausted dataSync paths pass false above.
        if (startedAsForeground) {
            try {
                promoteForeground(
                    ConnectorBackgroundEligibility(
                        canRunInBackground = false,
                        canRunWhileLocked = false,
                        canRunNow = false,
                        eligibleCapabilities = emptySet(),
                        wireRegistration = ConnectorWireRegistration.empty(),
                    ),
                    subject = expectedSubject,
                    generation = 0L,
                    stopToken = null,
                    markRefusedOnFailure = false,
                )
            } catch (_: Exception) {
                // Best-effort cleanup.
            }
        }
        toClose?.close()
        MobileConnectorBackgroundRegistry.detachRuntimeIf(toClose ?: expectedRuntime)
        val stillEmpty = synchronized(serviceLock) { runtime == null && activeGeneration == 0L }
        if (stillEmpty) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun notificationDedupKey(
        eligibility: ConnectorBackgroundEligibility,
        subject: MobileGrantSubject?,
        generation: Long,
    ): String =
        "${subject?.storageKey().orEmpty()}:$generation:" +
            "${eligibility.eligibleCapabilities.map { it.name }.sorted().joinToString(",")}:${eligibility.canRunWhileLocked}"

    private fun promoteForeground(
        eligibility: ConnectorBackgroundEligibility,
        subject: MobileGrantSubject?,
        generation: Long,
        stopToken: String?,
        markRefusedOnFailure: Boolean = true,
    ): Boolean {
        ensureNotificationChannel()
        val key = notificationDedupKey(eligibility, subject, generation)
        synchronized(serviceLock) { lastNotificationKey = key }
        val resetEpoch = MobileConnectorBackgroundRegistry.currentFgsResetEpoch()
        return try {
            startForeground(
                CONNECTOR_BG_NOTIFICATION_ID,
                buildNotification(eligibility, subject, generation, stopToken),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
            true
        } catch (_: ForegroundServiceStartNotAllowedException) {
            if (markRefusedOnFailure) {
                MobileConnectorBackgroundRegistry.markFgsUnavailable(
                    reason = ConnectorFgsUnavailableReason.SYSTEM_REFUSED,
                    expectedResetEpoch = resetEpoch,
                )
            }
            false
        } catch (_: SecurityException) {
            if (markRefusedOnFailure) {
                MobileConnectorBackgroundRegistry.markFgsUnavailable(
                    reason = ConnectorFgsUnavailableReason.SYSTEM_REFUSED,
                    expectedResetEpoch = resetEpoch,
                )
            }
            false
        } catch (_: IllegalStateException) {
            if (markRefusedOnFailure) {
                MobileConnectorBackgroundRegistry.markFgsUnavailable(
                    reason = ConnectorFgsUnavailableReason.SYSTEM_REFUSED,
                    expectedResetEpoch = resetEpoch,
                )
            }
            false
        }
    }

    private fun updateNotification(
        eligibility: ConnectorBackgroundEligibility,
        subject: MobileGrantSubject?,
        generation: Long,
        stopToken: String?,
    ) {
        val key = notificationDedupKey(eligibility, subject, generation)
        synchronized(serviceLock) {
            if (lastNotificationKey == key) return
            lastNotificationKey = key
        }
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(CONNECTOR_BG_NOTIFICATION_ID, buildNotification(eligibility, subject, generation, stopToken))
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CONNECTOR_BG_CHANNEL_ID) != null) return
        val channel =
            NotificationChannel(
                CONNECTOR_BG_CHANNEL_ID,
                "后台手机能力连接",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "仅在您明确允许后台执行手机能力时保持连接器就绪"
                setShowBadge(false)
            }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(
        eligibility: ConnectorBackgroundEligibility,
        subject: MobileGrantSubject?,
        generation: Long,
        stopToken: String?,
    ): Notification {
        val stopIntent =
            if (subject != null && generation > 0L && !stopToken.isNullOrBlank()) {
                buildConnectorBgStopIntent(this, subject, generation, stopToken)
            } else {
                Intent(ACTION_CONNECTOR_BG_STOP)
                    .setComponent(ComponentName(this, MobileConnectorBackgroundService::class.java))
            }
        val stopPending =
            PendingIntent.getService(
                this,
                stopToken?.hashCode() ?: CONNECTOR_BG_NOTIFICATION_ID,
                stopIntent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
            )
        val capsSummary =
            if (eligibility.eligibleCapabilities.isEmpty()) {
                "正在停止后台连接"
            } else {
                val names = eligibility.eligibleCapabilities.joinToString("、") { it.label }
                val lockSuffix = if (eligibility.canRunWhileLocked) "（含锁屏授权）" else "（仅解锁可用）"
                "已授权后台能力：$names$lockSuffix"
            }
        return Notification
            .Builder(this, CONNECTOR_BG_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_robot)
            .setContentTitle("Hermes 手机连接器运行中")
            .setContentText(capsSummary)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(
                Notification.Action
                    .Builder(Icon.createWithResource(this, R.drawable.ic_stop), "暂停", stopPending)
                    .build(),
            ).build()
    }

    companion object {
        private val nextGeneration = AtomicLong(1L)
        private val timeoutCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        internal fun startIfEligible(
            context: Context,
            expectedSubject: MobileGrantSubject? = null,
        ): Boolean {
            val app = context.applicationContext
            val binding =
                MobileConnectorBackgroundRegistry.restoreOrCurrentBinding(
                    context = app,
                    expectedDeviceId = expectedSubject?.deviceId,
                    expectedProfile = expectedSubject?.botProfile,
                ) ?: return false
            if (expectedSubject != null && !binding.subject.matches(expectedSubject)) return false
            val quotaStore = ConnectorFgsQuotaStore.forContext(app)
            if (MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(quotaStore, System.currentTimeMillis())) {
                enqueueConnectorFgsFallback(
                    binding = binding,
                    scheduler = AndroidWorkManagerScheduler(app),
                    relayFallback = { RelayJobs.request(app, urgent = false) },
                )
                return false
            }
            val eligibility =
                evaluateConnectorBackgroundEligibility(
                    store = binding.store,
                    subject = binding.subject,
                    screenUnlocked = binding.phoneLock.unlocked(),
                    availableCalendarIds = binding.availableCalendarIds(),
                    calendarAliasResolver = binding.calendarAliasResolver,
                    writableCalendarIds = binding.writableCalendarIds(),
                )
            if (!eligibility.canRunNow) return false
            val epoch = binding.sessionEpochProvider()
            val resetEpoch = MobileConnectorBackgroundRegistry.currentFgsResetEpoch()
            return dispatchConnectorBgStartIntent(
                subject = binding.subject,
                resetEpoch = resetEpoch,
            ) { seq ->
                val intent =
                    Intent(ACTION_CONNECTOR_BG_START)
                        .setComponent(ComponentName(context, MobileConnectorBackgroundService::class.java))
                        .putExtra(EXTRA_STARTED_AS_FOREGROUND, true)
                        .putExtra(EXTRA_START_ORIGIN, binding.subject.normalizedOrigin)
                        .putExtra(EXTRA_START_ACCOUNT_IDENTITY, binding.subject.accountIdentity)
                        .putExtra(EXTRA_START_DEVICE_ID, binding.subject.deviceId)
                        .putExtra(EXTRA_START_BOT_PROFILE, binding.subject.botProfile)
                        .putExtra(EXTRA_START_SEQUENCE, seq)
                        .putExtra(EXTRA_START_SESSION_EPOCH, epoch)
                context.applicationContext.startForegroundService(intent)
            }
        }

        fun stop(context: Context) {
            MobileConnectorBackgroundRegistry.stopActiveRuntime()
            val intent = Intent(context.applicationContext, MobileConnectorBackgroundService::class.java)
            try {
                context.applicationContext.stopService(intent)
            } catch (_: Exception) {
                // Best-effort cleanup.
            }
        }
    }
}
