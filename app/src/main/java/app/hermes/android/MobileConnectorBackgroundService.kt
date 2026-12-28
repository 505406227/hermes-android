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
import android.os.IBinder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal const val CONNECTOR_BG_CHANNEL_ID = "hermes_mobile_connector_bg"
internal const val CONNECTOR_BG_NOTIFICATION_ID = 710_391
internal const val ACTION_CONNECTOR_BG_START = "app.hermes.android.ACTION_CONNECTOR_BG_START"
internal const val ACTION_CONNECTOR_BG_STOP = "app.hermes.android.ACTION_CONNECTOR_BG_STOP"
internal const val ACTION_CONNECTOR_BG_WAKE_POLL = "app.hermes.android.ACTION_CONNECTOR_BG_WAKE_POLL"
internal const val EXTRA_STARTED_AS_FOREGROUND = "started_as_foreground"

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
): ConnectorBackgroundEligibility {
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

internal interface ConnectorBackgroundTransport {
    fun resetRegistrationCache() {}

    suspend fun syncRegistration(registration: ConnectorWireRegistration)

    suspend fun claimPending(): List<MobileClaimedRequest>

    suspend fun executeAndSubmit(
        request: MobileClaimedRequest,
        screenUnlocked: Boolean,
    ): ConnectorBackgroundExecResult
}

internal fun connectorOperationCapability(operation: String): MobileCapability? =
    when (operation.trim().lowercase()) {
        "calendar.events",
        "calendar.create",
        "calendar.update",
        "calendar.delete",
        -> MobileCapability.CALENDAR

        "reminders.list",
        "reminders.create",
        "reminders.complete",
        "reminders.update",
        "reminders.delete",
        "alarms.list",
        "alarms.create",
        "alarms.cancel",
        "timers.start",
        -> MobileCapability.REMINDERS

        "location.current" -> MobileCapability.LOCATION
        "contacts.search" -> MobileCapability.CONTACTS
        "health.summary",
        "health.log",
        -> MobileCapability.HEALTH

        else -> null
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
    val onAuthExpired: () -> Unit = {},
    val isRegistrationActive: () -> Boolean = { true },
    val isPaused: () -> Boolean = { false },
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
    private val onStatusChanged: (ConnectorBackgroundEligibility) -> Unit = {},
    private val onShouldStopSelf: () -> Unit = {},
) : Closeable {
    private val stateLock = Any()
    private val syncMutex = Mutex()
    private val started = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val wakeChannel = Channel<Unit>(Channel.CONFLATED)
    private val inFlightJobs = ConcurrentHashMap<String, Job>()

    private var lastSyncedWire: ConnectorWireRegistration? = null
    private var everAttemptedSync: Boolean = false
    private var deferredWireSync: Boolean = false
    private var tokenRejectedOnce: Boolean = false
    private var retryNotBeforeMs: Long = 0L
    private var pollLoopJob: Job? = null
    private var storeSubscription: AutoCloseable? = null
    private var lockSubscription: AutoCloseable? = null

    val isRunning: Boolean
        get() = started.get() && !stopped.get()

    val inFlightCount: Int
        get() = inFlightJobs.size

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

    /** Executes one bounded sync + claim + execute pass (also directly callable from unit tests). */
    suspend fun pollOnce(): Int {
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
        if (!MobileConnectorBackgroundRegistry.tryBeginPendingClaim(binding.subject)) return 0
        val claimed =
            try {
                binding.transport.claimPending()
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
        tokenRejectedOnce = false
        synchronized(stateLock) { retryNotBeforeMs = 0L }

        var processed = 0
        for (request in claimed) {
            if (stopped.get() || !binding.current) break
            val nowUnlocked = binding.phoneLock.unlocked()
            val liveEligibility = currentEligibility(nowUnlocked)
            if (!liveEligibility.canRunNow) {
                stopAndSyncIfNarrowed(liveEligibility)
                break
            }
            if (request.profile != binding.subject.botProfile || request.deviceId != binding.deviceId) {
                continue
            }
            val requiredCapability = connectorOperationCapability(request.operation)
            if (requiredCapability == null || requiredCapability !in liveEligibility.eligibleCapabilities) {
                continue
            }
            if (binding.coordinator.isRequestRevoked(binding.subject, request.id)) {
                continue
            }
            val job =
                scope.launch {
                    try {
                        if (!stopped.get() && binding.current) binding.transport.executeAndSubmit(request, nowUnlocked)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: MobileDeviceTokenRequiredException) {
                        binding.onAuthExpired()
                        stopInternal()
                    } catch (_: Exception) {
                        // Execution errors are surfaced by transport/coordinator; never crash the loop.
                    } finally {
                        inFlightJobs.remove(request.id)
                    }
                }
            inFlightJobs[request.id] = job
            try {
                job.join()
                if (!job.isCancelled) processed++
            } finally {
                inFlightJobs.remove(request.id)
            }
        }

        flushDeferredWireSyncIfIdle()
        return processed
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
                    withTimeoutOrNull(waitForServer) { wakeChannel.receive() }
                    continue
                }
                val handled = pollOnce()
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
                    wakeChannel.receive()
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
            cancelAllInFlight()
            scope.launch {
                stopAndSyncIfNarrowed(eligibility)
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
                            recordRetryAfter(busy.retryAfterMs)
                            return@withLock false
                        } catch (protocol: MobileConnectorProtocolException) {
                            val code = protocol.httpCode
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
                            return@withLock false
                        }
                    }
                }
            }
            false
        }

    private suspend fun flushDeferredWireSyncIfIdle() {
        val shouldFlush =
            synchronized(stateLock) {
                deferredWireSync && inFlightJobs.isEmpty() && !stopped.get()
            }
        if (!shouldFlush) return
        val eligibility = currentEligibility(binding.phoneLock.unlocked())
        if (eligibility.canRunNow) {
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
        syncMutex.withLock {
            val liveEligibility = currentEligibility(binding.phoneLock.unlocked())
            val needsNarrowSync =
                synchronized(stateLock) {
                    val prev = lastSyncedWire
                    (prev != null && liveEligibility.wireRegistration.isNarrowerThan(prev)) ||
                        (prev == null && everAttemptedSync)
                }
            if (needsNarrowSync && !stopped.get() && binding.current) {
                val targetWire = if (!liveEligibility.canRunNow) eligibility.wireRegistration else liveEligibility.wireRegistration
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
        stopInternal()
    }

    private fun cancelAllInFlight() {
        val jobs = inFlightJobs.values.toList()
        inFlightJobs.clear()
        jobs.forEach { it.cancel() }
    }

    private fun stopInternal() {
        if (!stopped.compareAndSet(false, true)) return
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
 * Process-local + cold-start resilient registry decoupling [MobileConnectorBackgroundService]
 * and [MobileConnectorWakeHandler] from `MainActivity.kt`.
 */
internal object MobileConnectorBackgroundRegistry {
    private val bindingRef = AtomicReference<ConnectorBackgroundBinding?>(null)
    private val runtimeRef = AtomicReference<ConnectorBackgroundRuntime?>(null)
    private val persistedStoreRef = AtomicReference<ConnectorBindingMetadataStore?>(null)
    private val activeRuntimeSubjectFlow = MutableStateFlow<MobileGrantSubject?>(null)
    val activeRuntimeSubject: StateFlow<MobileGrantSubject?> = activeRuntimeSubjectFlow.asStateFlow()

    private fun publishRuntimeSubject() {
        val active = runtimeRef.get()
        val current = bindingRef.get()
        activeRuntimeSubjectFlow.value =
            if (active != null && active.isRunning && current != null && active.isBoundTo(current)) {
                current.subject
            } else {
                null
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
            check(persistedStore.save(ConnectorPersistedBindingMeta.fromSubject(binding.subject, binding.deviceId))) {
                "未能保存后台连接，请检查本机存储"
            }
            persistedStoreRef.set(persistedStore)
        }
        val previous = bindingRef.getAndSet(binding)
        if (previous != null && !isSameConnectorBinding(previous, binding)) {
            runtimeRef.getAndSet(null)?.close()
        }
        publishRuntimeSubject()
    }

    @Synchronized
    fun clearBinding(
        subject: MobileGrantSubject? = null,
        context: Context? = null,
        metadataStore: ConnectorBindingMetadataStore? = null,
        clearPersisted: Boolean = true,
    ) {
        val current = bindingRef.get()
        if (subject == null || current?.subject?.matches(subject) == true) {
            bindingRef.set(null)
            runtimeRef.getAndSet(null)?.close()
        }
        if (clearPersisted) {
            val persistedStore =
                metadataStore ?: context?.let(ConnectorBindingMetadataStore::forContext) ?: persistedStoreRef.get()
            persistedStore?.clear(subject)
            if (subject == null && persistedStore === persistedStoreRef.get()) {
                persistedStoreRef.set(null)
            }
        }
        publishRuntimeSubject()
    }

    @Synchronized
    fun stopActiveRuntime() {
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
                calendarAliasResolver = { id, writable ->
                    val name = availableCalendars()[id]?.name
                    ConnectorCalendarAlias(
                        id = id,
                        title = name ?: if (writable) "已授权日历" else "手机日历",
                        writable = writable,
                    )
                },
                onAuthExpired = {
                    clearBinding(subject = subject, metadataStore = metadataStore, clearPersisted = false)
                },
                isRegistrationActive = isRegistrationActive,
                isPaused = isPaused,
            )
        if (grantStore.isRetired(subject)) return null
        return try {
            attachBinding(restored, metadataStore = metadataStore)
            restored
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
            dispatcher.asBackgroundTransport(
                client = account.api.mobileConnector(subject.botProfile),
                binding = deviceBinding,
                receipts = MobileReceiptLog(app, account.storage, subject.botProfile),
                effectLedger = MobileEffectLedger(app, account.storage, subject.botProfile),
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
        )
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

    private fun pendingClaimKey(subject: MobileGrantSubject): String =
        "${subject.normalizedOrigin}\u0000${subject.accountIdentity}\u0000${subject.deviceId}\u0000${subject.botProfile}"

    fun tryBeginPendingClaim(subject: MobileGrantSubject): Boolean = pendingClaims.add(pendingClaimKey(subject))

    fun endPendingClaim(subject: MobileGrantSubject) {
        pendingClaims.remove(pendingClaimKey(subject))
    }

    fun isServiceRuntimeActive(): Boolean = runtimeRef.get()?.isRunning == true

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
    private var runtime: ConnectorBackgroundRuntime? = null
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
            val target =
                MobileConnectorBackgroundRegistry.currentBinding()?.subject
                    ?: ConnectorBindingMetadataStore.forContext(applicationContext).load()?.toSubject()
            if (target != null) {
                runCatching {
                    MobileRegistration.markPaused(
                        context = applicationContext,
                        accountIdentity = target.accountIdentity,
                        profile = target.botProfile,
                        paused = true,
                    )
                }
            }
            shutdownSelf(startedAsForeground)
            return START_NOT_STICKY
        }

        val binding = MobileConnectorBackgroundRegistry.restoreOrCurrentBinding(applicationContext)
        if (binding == null) {
            shutdownSelf(startedAsForeground)
            return START_NOT_STICKY
        }

        val eligibility =
            evaluateConnectorBackgroundEligibility(
                store = binding.store,
                subject = binding.subject,
                screenUnlocked = binding.phoneLock.unlocked(),
                availableCalendarIds = binding.availableCalendarIds(),
                calendarAliasResolver = binding.calendarAliasResolver,
            )
        if (!eligibility.canRunNow) {
            shutdownSelf(startedAsForeground)
            return START_NOT_STICKY
        }

        promoteForeground(eligibility)
        if (routeObserver?.isActive != true) {
            // Passive route observation. Only the existing grant-aware poll loop may claim work.
            routeObserver = serviceScope.launch { DeviceNetwork.watch(applicationContext).collect {} }
        }
        val existing = runtime
        if (existing != null && existing.isRunning && existing.isBoundTo(binding)) {
            existing.nudgePoll()
            return START_NOT_STICKY
        }
        if (existing != null) {
            existing.close()
            runtime = null
            MobileConnectorBackgroundRegistry.attachRuntime(null)
        }

        val created =
            ConnectorBackgroundRuntime(
                binding = binding,
                scope = serviceScope,
                onStatusChanged = { updated ->
                    if (updated.canRunNow) {
                        updateNotification(updated)
                    }
                },
                onShouldStopSelf = {
                    shutdownSelf(startedAsForeground = false)
                },
            )
        runtime = created
        if (created.start()) {
            MobileConnectorBackgroundRegistry.attachRuntime(created)
        } else {
            shutdownSelf(startedAsForeground = false)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runtime?.close()
        runtime = null
        MobileConnectorBackgroundRegistry.attachRuntime(null)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        // Android 15+ (targetSdk 35/36) enforces a 6-hour dataSync FGS timeout; stop immediately to avoid RemoteServiceException.
        shutdownSelf(startedAsForeground = false)
    }

    private fun shutdownSelf(startedAsForeground: Boolean) {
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
                )
            } catch (_: Exception) {
                // Best-effort cleanup.
            }
        }
        runtime?.close()
        runtime = null
        MobileConnectorBackgroundRegistry.attachRuntime(null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun promoteForeground(eligibility: ConnectorBackgroundEligibility) {
        ensureNotificationChannel()
        startForeground(
            CONNECTOR_BG_NOTIFICATION_ID,
            buildNotification(eligibility),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private fun updateNotification(eligibility: ConnectorBackgroundEligibility) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(CONNECTOR_BG_NOTIFICATION_ID, buildNotification(eligibility))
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

    private fun buildNotification(eligibility: ConnectorBackgroundEligibility): Notification {
        val stopIntent =
            Intent(ACTION_CONNECTOR_BG_STOP).setComponent(
                ComponentName(this, MobileConnectorBackgroundService::class.java),
            )
        val stopPending =
            PendingIntent.getService(
                this,
                CONNECTOR_BG_NOTIFICATION_ID,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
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
        fun startIfEligible(context: Context): Boolean {
            val binding = MobileConnectorBackgroundRegistry.restoreOrCurrentBinding(context.applicationContext) ?: return false
            val eligibility =
                evaluateConnectorBackgroundEligibility(
                    store = binding.store,
                    subject = binding.subject,
                    screenUnlocked = binding.phoneLock.unlocked(),
                    availableCalendarIds = binding.availableCalendarIds(),
                    calendarAliasResolver = binding.calendarAliasResolver,
                )
            if (!eligibility.canRunNow) return false
            val intent =
                Intent(ACTION_CONNECTOR_BG_START)
                    .setComponent(ComponentName(context, MobileConnectorBackgroundService::class.java))
                    .putExtra(EXTRA_STARTED_AS_FOREGROUND, true)
            return try {
                context.applicationContext.startForegroundService(intent)
                true
            } catch (_: ForegroundServiceStartNotAllowedException) {
                false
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
