package app.hermes.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** A task owns registration, polling and reporting as one unit, including during cancellation. */
internal class MobileSharingReceiver {
    private val active = Mutex()

    suspend fun use(block: suspend () -> Unit) {
        check(active.tryLock()) { "已有共享任务正在处理" }
        try {
            currentCoroutineContext().ensureActive()
            block()
        } finally {
            active.unlock()
        }
    }
}

private val receiver = MobileSharingReceiver()

/** Persist proof before delivery. Failure leaves the existing user-directed receipt check available. */
private suspend fun MobileReceiptLog.deliver(
    client: MobileConnectorClient,
    binding: MobileBinding,
    request: MobileClaimedRequest,
    payload: MobileDeviceResultPayload,
    recovery: ForegroundResultDelivery? = null,
    checkAccess: suspend () -> Unit,
) {
    val receipt = withContext(Dispatchers.IO) { prepare(binding, request.toMobileTask(), payload.toJson(), parallel = true) }
    checkAccess()
    client.completeV2(binding, request, payload, recovery)
    withContext(Dispatchers.IO) { settle(binding, receipt) }
}

internal fun Context.canReadMobileCalendar() = checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

internal interface MobileCalendarSource {
    fun permitted(): Boolean

    fun calendars(): List<DeviceCalendar>

    suspend fun intervals(
        selected: DeviceCalendar,
        range: MobileRange,
        checkAccess: () -> Unit,
    ): List<CalendarInterval>
}

internal class LocalCalendarSource(
    private val context: Context,
) : MobileCalendarSource {
    override fun permitted() = context.canReadMobileCalendar()

    override fun calendars() = context.contentResolver.availableCalendars()

    override suspend fun intervals(
        selected: DeviceCalendar,
        range: MobileRange,
        checkAccess: () -> Unit,
    ): List<CalendarInterval> {
        val resolver = context.contentResolver
        check(selected in calendars())
        currentCoroutineContext().ensureActive()
        checkAccess()
        val first = Instant.ofEpochMilli(range.start).atZone(range.zone).toLocalDate()
        val last = Instant.ofEpochMilli(range.end - 1).atZone(range.zone).toLocalDate()
        return resolver.calendarBusyIntervals(setOf(selected.id), first, range.zone, last)
    }
}

internal class MobileSharingSession(
    private val context: Context,
    private val account: DashboardAccount,
    private val profile: String,
    private val calendar: DeviceCalendar?,
    private val source: MobileCalendarSource,
    private val location: MobileLocationFlow? = null,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val actionScope: MobileActionScope? = null,
    private val confirmAction: (suspend (MobileActionReview) -> Boolean)? = null,
    private val actionStatus: (String) -> Unit = {},
    private val onRegistered: (Long) -> Unit = {},
    private val actionWindow: MobileActionWindow? = null,
    private val phone: PhoneLock = AndroidPhoneLock(context),
    private val grantStore: MobileGrantStore? = null,
    private val grantCoordinator: MobileExecutionCoordinator? = null,
    private val allowBackground: Boolean = false,
    private val allowScreenLocked: Boolean = false,
    private val confirmForegroundAction: (suspend (MobileClaimedRequest, MobileGrantDecision.RequireConfirmation) -> Boolean)? = null,
    private val grantDrivenListening: Boolean = false,
    private val deliveryInForeground: () -> Boolean = { false },
    private val reviewDelivery: (suspend (MobileCapability) -> ResultDeliveryChoice)? = null,
    private val wasExplicitlyStopped: () -> Boolean = { false },
) {
    @Volatile private var deadline = Long.MAX_VALUE

    @Volatile private var activeSubject: MobileGrantSubject? = null
    private val originalProfile = MobileProfileSessions.capture(account.api.origin.toString(), account.storage.identity, profile)
    private val listening = calendar != null || location != null || actionScope != null || grantDrivenListening
    var verifiedProfile: PhoneProfileAccess? = null
        private set

    init {
        require(actionScope == null || calendar == null && location == null && confirmAction != null)
        require((actionScope == null) == (actionWindow == null))
    }

    private fun checkAccess() {
        check(originalProfile.current) { "原 Bot 的授权已失效" }
        check(account.api.reminderOwner(account.storage.key) == account.reminderOwner)
        val lockedPermitted = allowScreenLocked || actionWindow?.policy?.allowScreenLocked == true
        val liveStore = grantStore
        val liveSubject = activeSubject
        if (liveStore != null && liveSubject != null) {
            check(phone.permitsExecutionFor(liveStore, liveSubject))
        } else {
            check(phone.permitsExecution(allowScreenLocked = lockedPermitted))
        }
        if (actionWindow != null) check(actionWindow.remaining(clock()) > 0L)
        check(calendar == null || source.permitted())
        check(location == null || location.permitted())
        location?.checkTransfer()
        check(clock() < deadline)
    }

    private suspend fun checkProfile() {
        val directory = account.api.nativeGateway.profileDirectory()
        if (profile !in directory.profiles) throw MobileSetupProblem("当前账号无法使用此 Bot", SharingAvailability.Denied)
    }

    private val receipts = MobileReceiptLog(context, account.storage, profile)

    /** Read-only. Never opens the keystore, asks for OS permissions or publishes a device. */
    suspend fun checkAvailability(): String = checkAvailabilityV2().pluginVersion

    /** Protocol v2 capability check powered by [MobileConnectorProtocolV2] (`protocol_version == 2`). */
    suspend fun checkAvailabilityV2(): MobileSetupInfo {
        require(!listening)
        checkAccess()
        val info = account.api.mobileConnector(profile, ::checkAccess).setupV2()
        checkProfile()
        checkAccess()
        verifiedProfile =
            account.api.nativeGateway
                .phoneProfileAccess(profile)
                .also { check(it.current) }
        return info
    }

    suspend fun checkServerPush(): ServerPushConfiguration {
        val info = checkAvailabilityV2()
        if (!supportsMobileActions(info)) throw MobileSetupProblem("连接器版本不支持检查推送", SharingAvailability.ReadOnly)
        val result = account.api.mobileConnector(profile, ::checkAccess).pushConfiguration()
        checkProfile()
        checkAccess()
        return result
    }

    /** No OS permissions, new grants, claim or report are needed to check a prior receipt. */
    suspend fun verifyPending() =
        receiver.use {
            require(!listening)
            val enrollment = MobileRegistration(context, account.storage, profile, false)
            val (binding, pending) =
                withContext(Dispatchers.IO) {
                    val existing = existingMobileBinding(account.storage, profile, previous = false)
                    check(existing.id == enrollment.deviceId && !enrollment.retired)
                    existing to receipts.outstanding(existing).also { check(it.isNotEmpty()) }
                }
            checkAccess()
            val client = account.api.mobileConnector(profile, ::checkAccess)
            client.setupV2()
            checkProfile()
            // An unresolved claim must not mask another independently verifiable result.
            for (receipt in pending) {
                checkAccess()
                try {
                    client.verifyReceipt(binding, receipt)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    continue
                }
                checkAccess()
                withContext(Dispatchers.IO) { receipts.settle(binding, receipt) }
            }
            check(!receipts.hasPending)
        }

    /**
     * Pairs the device with the server connector without requiring legacy single-calendar selection,
     * persisting non-sensitive cold-start metadata so V.2 fine-grained grant policy & background
     * wake recovery work immediately.
     */
    suspend fun pairDeviceForGrants(): MobileGrantSubject {
        var paired: MobileGrantSubject? = null
        receiver.use {
            require(!listening)
            val enrollment = MobileRegistration(context, account.storage, profile, false, originalProfile)
            val client = account.api.mobileConnector(profile, ::checkAccess)
            checkAccess()
            val setupInfo = client.setupV2()
            if (!supportsMobileActions(setupInfo)) {
                throw MobileSetupProblem("当前连接器版本不支持自主授权配对", SharingAvailability.ReadOnly)
            }
            checkProfile()
            checkAccess()
            val previousDeviceId = enrollment.deviceId
            val binding =
                withContext(Dispatchers.IO) {
                    val value =
                        if (previousDeviceId != null && !enrollment.retired && !enrollment.withdrawn) {
                            existingMobileBinding(account.storage, profile, previous = false)
                        } else {
                            mobileBinding(account.storage, profile)
                        }
                    currentCoroutineContext().ensureActive()
                    checkAccess()
                    value
                }
            val subject =
                MobileGrantSubject(
                    serverOrigin =
                        account.api.origin
                            .toString()
                            .removeSuffix("/"),
                    accountIdentity = account.storage.identity,
                    deviceId = binding.id,
                    botProfile = profile,
                )
            val previousSubject =
                previousDeviceId?.takeIf { it != binding.id }?.let { oldId ->
                    MobileGrantSubject(
                        serverOrigin =
                            account.api.origin
                                .toString()
                                .removeSuffix("/"),
                        accountIdentity = account.storage.identity,
                        deviceId = oldId,
                        botProfile = profile,
                    )
                }
            activeSubject = subject
            val liveStore = grantStore ?: MobileGrantStore.forContext(context)
            val liveCoordinator = grantCoordinator ?: MobileExecutionCoordinator(liveStore)
            val resetting = enrollment.retired || enrollment.withdrawn || liveStore.isRetired(subject)
            val originalGeneration =
                withContext(Dispatchers.IO) {
                    checkAccess()
                    if (previousSubject != null) {
                        liveCoordinator.revokeSubject(previousSubject)
                    }
                    if (enrollment.retired || liveStore.isRetired(subject)) {
                        liveStore.resetRetiredPairing(subject, enrollment.retired)
                    } else if (enrollment.withdrawn) {
                        liveCoordinator.revokeSubject(subject)
                    }
                    checkAccess()
                    enrollment.prepare(binding.id, withdrawing = false, resetting = resetting)
                    liveStore.subjectGenerationFor(subject)
                }
            val wire =
                if (resetting) {
                    ConnectorWireRegistration.empty()
                } else {
                    val availableCalendars = readAvailableCalendars()
                    ConnectorWireRegistration.fromActiveGrants(
                        grants = liveStore.activeGrantsFor(subject),
                        availableCalendarIds = availableCalendars.keys,
                        calendarAliasResolver = { id, writable ->
                            ConnectorCalendarAlias(
                                id = id,
                                title = availableCalendars[id]?.name ?: if (writable) "已授权日历" else "手机日历",
                                writable = writable,
                            )
                        },
                    )
                }
            checkAccess()
            client.clearSyncedFingerprint(binding.id)
            client.register(binding, wire)
            checkAccess()
            withContext(Dispatchers.IO) {
                checkAccess()
                enrollment.acknowledge(binding.id, withdrawn = false) {
                    if (wire.grants.isEmpty()) liveStore.pairedEmpty(subject, originalGeneration)
                }
            }
            checkAccess()
            attachBackgroundConnectorBinding(
                subject = subject,
                binding = binding,
                client = client,
                store = liveStore,
                coordinator = liveCoordinator,
                enrollment = enrollment,
            )
            paired = subject
        }
        return checkNotNull(paired)
    }

    /**
     * Synchronizes policy updates edited outside an active foreground poll loop (e.g., Settings)
     * with both the V2 connector (`PUT /devices/{id}`) and `MobileConnectorBackgroundService`.
     * Never unpauses a manually paused registration, never re-registers withdrawn/retired state,
     * and never disturbs another Bot's background slot.
     */
    suspend fun syncPolicyAndBackground(expectedSubject: MobileGrantSubject) {
        require(!listening)
        if (!originalProfile.current || account.api.reminderOwner(account.storage.key) != account.reminderOwner) return
        val enrollment = MobileRegistration(context, account.storage, profile, false, originalProfile)
        val liveStore = grantStore ?: MobileGrantStore.forContext(context)
        val liveCoordinator = grantCoordinator ?: MobileExecutionCoordinator(liveStore)
        if (!enrollment.registered ||
            enrollment.retired ||
            enrollment.withdrawn ||
            enrollment.withdrawalPending ||
            enrollment.activeDeviceId != expectedSubject.deviceId ||
            liveStore.isRetired(expectedSubject)
        ) {
            val clearMeta = enrollment.retired || enrollment.withdrawn || enrollment.withdrawalPending
            context.stopMobileProfile(account, profile, clearPersisted = clearMeta)
            return
        }
        val availableCalendars = withContext(Dispatchers.IO) { readAvailableCalendars() }
        val eligibility =
            evaluateConnectorBackgroundEligibility(
                store = liveStore,
                subject = expectedSubject,
                screenUnlocked = true,
                availableCalendarIds = availableCalendars.keys,
                calendarAliasResolver = { id, writable ->
                    ConnectorCalendarAlias(
                        id = id,
                        title = availableCalendars[id]?.name ?: if (writable) "已授权日历" else "手机日历",
                        writable = writable,
                    )
                },
            )
        if (!eligibility.canRunInBackground || enrollment.paused) {
            context.stopMobileProfile(account, profile, clearPersisted = !enrollment.paused)
        }
        if (MobileConnectorBackgroundRegistry.isServiceRuntimeActiveFor(expectedSubject) &&
            eligibility.canRunInBackground &&
            !enrollment.paused
        ) {
            MobileConnectorBackgroundRegistry.nudgeRunning()
            return
        }
        val binding =
            withContext(Dispatchers.IO) {
                runCatching { existingMobileBinding(account.storage, profile, previous = false) }.getOrNull()
            } ?: return
        if (binding.id != expectedSubject.deviceId) return
        currentCoroutineContext().ensureActive()
        val client =
            account.api.mobileConnector(profile) {
                check(originalProfile.current)
                check(account.api.reminderOwner(account.storage.key) == account.reminderOwner)
            }
        val latestCalendars = withContext(Dispatchers.IO) { readAvailableCalendars() }
        val latestWire =
            ConnectorWireRegistration.fromActiveGrants(
                grants = liveStore.activeGrantsFor(expectedSubject),
                availableCalendarIds = latestCalendars.keys,
                calendarAliasResolver = { id, writable ->
                    ConnectorCalendarAlias(
                        id = id,
                        title = latestCalendars[id]?.name ?: if (writable) "已授权日历" else "手机日历",
                        writable = writable,
                    )
                },
            )
        if (!enrollment.registered || enrollment.activeDeviceId != expectedSubject.deviceId || liveStore.isRetired(expectedSubject)) {
            return
        }
        if (!enrollment.paused || latestWire.grants.isEmpty()) {
            runCatching { client.register(binding, latestWire) }
        }
        currentCoroutineContext().ensureActive()
        if (eligibility.canRunInBackground && !enrollment.paused && enrollment.registered && !liveStore.isRetired(expectedSubject)) {
            activeSubject = expectedSubject
            attachBackgroundConnectorBinding(
                subject = expectedSubject,
                binding = binding,
                client = client,
                store = liveStore,
                coordinator = liveCoordinator,
                enrollment = enrollment,
            )
            runCatching { MobileConnectorBackgroundService.startIfEligible(context) }
        }
    }

    suspend fun run(
        status: (String?) -> Unit,
        withdrawPrevious: Boolean = false,
        confirm: suspend (MobileCalendarReview) -> Boolean,
    ) = receiver.use {
        require(!withdrawPrevious || !listening)
        val enrollment = MobileRegistration(context, account.storage, profile, withdrawPrevious, originalProfile)
        val wasRegistered = !withdrawPrevious && enrollment.registered
        val client = account.api.mobileConnector(profile, ::checkAccess)
        val alias = if (calendar != null || actionScope?.calendar != null) UUID.randomUUID().toString() else null
        // Replacing the registered scopes invalidates old remote results. Never race it with a pending lookup.
        check(!listening || !receipts.hasPending)
        checkAccess()

        if (!listening && !withdrawPrevious) {
            // Permanent local revocation FIRST: works even when offline, server-unreachable, missing key, or pairing incomplete.
            // Preserves MobileEffectLedger & MobileReceiptLog; never auto-replays or silently restores grants.
            val storedDeviceId = enrollment.deviceId
            val liveStore = grantStore ?: runCatching { MobileGrantStore.forContext(context) }.getOrNull()
            val liveCoordinator = grantCoordinator ?: liveStore?.let { MobileExecutionCoordinator(it) }
            val subject =
                storedDeviceId?.let { devId ->
                    MobileGrantSubject(
                        serverOrigin =
                            account.api.origin
                                .toString()
                                .removeSuffix("/"),
                        accountIdentity = account.storage.identity,
                        deviceId = devId,
                        botProfile = profile,
                    )
                }
            if (subject != null) {
                activeSubject = subject
                val pendingIds = withContext(Dispatchers.IO) { enrollment.pendingReceiptIds() }
                if (pendingIds.isNotEmpty()) {
                    liveStore?.recordRevokedRequests(subject, pendingIds)
                }
                liveCoordinator?.revokeSubject(subject)
            }
            if (originalProfile.current) context.stopMobileProfile(account, profile)
            val folderCleanupError =
                withContext(Dispatchers.IO) {
                    runCatching { PhoneFolders(context).revokeProfile(account.storage.identity, profile) }.exceptionOrNull()
                }
            if (storedDeviceId == null || enrollment.withdrawn) {
                if (folderCleanupError != null) throw folderCleanupError
                return@use
            }
            // Mark local withdrawal BEFORE reading Keystore so missing credentials still exit "registered" immediately.
            withContext(Dispatchers.IO) {
                checkAccess()
                enrollment.prepare(storedDeviceId, withdrawing = true)
            }
            val binding =
                withContext(Dispatchers.IO) {
                    val existing = existingMobileBinding(account.storage, profile, previous = false)
                    currentCoroutineContext().ensureActive()
                    checkAccess()
                    if (existing.id != storedDeviceId) throw MissingMobileBinding()
                    existing
                }
            client.unpairV2(binding)
            withContext(Dispatchers.IO) { enrollment.acknowledge(binding.id, withdrawn = true) }
            if (folderCleanupError != null) throw folderCleanupError
            checkAccess()
            return@use
        }

        suspend fun prepareBinding(): MobileBinding =
            withContext(Dispatchers.IO) {
                val scope =
                    if (withdrawPrevious) {
                        checkNotNull(LocalDataMigration(context).previousAccount(account.storage))
                    } else {
                        account.storage
                    }
                val value =
                    if (!listening || enrollment.deviceId != null) {
                        existingMobileBinding(scope, profile, previous = withdrawPrevious)
                    } else {
                        mobileBinding(scope, profile)
                    }
                currentCoroutineContext().ensureActive()
                checkAccess()
                if (listening && wasRegistered) {
                    check(enrollment.registered && value.id == enrollment.deviceId)
                } else {
                    enrollment.prepare(value.id, withdrawing = !listening)
                }
                value
            }

        // A withdrawal is a local decision even when setup cannot reach the server.
        // Conversely a fresh registration must never create its key before profile verification.
        val withdrawing = if (!listening) prepareBinding() else null
        val setupInfo = client.setupV2()
        if (actionScope != null && !supportsMobileActions(setupInfo)) {
            throw MobileSetupProblem("当前版本不支持逐次确认的写入请求", SharingAvailability.ReadOnly)
        }
        checkProfile()
        checkAccess()
        val binding = withdrawing ?: prepareBinding()
        val subject =
            MobileGrantSubject(
                serverOrigin =
                    account.api.origin
                        .toString()
                        .removeSuffix("/"),
                accountIdentity = account.storage.identity,
                deviceId = binding.id,
                botProfile = profile,
            )
        activeSubject = subject
        val liveStore = grantStore ?: runCatching { MobileGrantStore.forContext(context) }.getOrNull()
        val liveCoordinator = grantCoordinator ?: liveStore?.let { MobileExecutionCoordinator(it) }
        if (listening && liveStore?.isRetired(subject) == true) {
            throw MobileSetupProblem("原 Bot 的本机授权已停用，请先重新配对。", SharingAvailability.Denied)
        }
        val policyEngine = liveStore?.let { MobileGrantPolicyEngine(it, liveCoordinator) }
        val availableCalendars = readAvailableCalendars()
        val activeWire =
            liveStore?.let { store ->
                ConnectorWireRegistration.fromActiveGrants(
                    grants = store.activeGrantsFor(subject),
                    availableCalendarIds = availableCalendars.keys,
                    calendarAliasResolver = { id, writable ->
                        ConnectorCalendarAlias(
                            id = id,
                            title = availableCalendars[id]?.name ?: if (writable) "已授权日历" else "手机日历",
                            writable = writable,
                        )
                    },
                )
            }
        val dispatcher =
            if (liveStore != null && liveCoordinator != null) {
                MobileBackgroundRequestDispatcher.forContext(
                    context = context,
                    subject = subject,
                    store = liveStore,
                    coordinator = liveCoordinator,
                    availableCalendarIds = { readAvailableCalendars().keys },
                )
            } else {
                null
            }
        if (actionScope != null) {
            val device = LocalMobileActionDevice(context, account, profile, binding, actionScope)
            check(device.permitted())
            val window = requireNotNull(actionWindow)
            val persistentActive = window.isIndefinite || allowBackground
            val keepRegistration = wasRegistered || persistentActive
            val sessionWire =
                if (keepRegistration) {
                    (activeWire ?: ConnectorWireRegistration.empty()).withActionScope(actionScope, alias)
                } else {
                    null
                }
            val flow =
                MobileActionFlow(
                    scope = actionScope,
                    device = device,
                    confirm = requireNotNull(confirmAction),
                    millis = clock,
                    expires = window.expires,
                    policyEngine = policyEngine,
                    subject = subject,
                    coordinator = liveCoordinator,
                    inForeground = { true },
                    screenUnlocked = phone::unlocked,
                )
            // Allow only revocation or scope restoration in cleanup, even if the screen is already locked.
            val revoker =
                account.api.mobileConnector(profile) {
                    check(originalProfile.current)
                    check(account.api.reminderOwner(account.storage.key) == account.reminderOwner)
                }
            try {
                if (!keepRegistration) {
                    withContext(Dispatchers.IO) { enrollment.temporary(binding.id) }
                }
                checkAccess()
                if (sessionWire != null) {
                    client.register(binding, sessionWire)
                } else {
                    client.register(binding, alias, write = actionScope.grant)
                }
                if (keepRegistration && !wasRegistered) {
                    withContext(Dispatchers.IO) { enrollment.acknowledge(binding.id, withdrawn = false) }
                }
                if (liveStore != null && liveCoordinator != null) {
                    attachBackgroundConnectorBinding(
                        subject = subject,
                        binding = binding,
                        client = client,
                        store = liveStore,
                        coordinator = liveCoordinator,
                        enrollment = enrollment,
                        onAuthExpired = { window.close() },
                    )
                }
                checkAccess()
                onRegistered(clock())
                if (window.isIndefinite) {
                    listen(
                        client = client,
                        binding = binding,
                        alias = alias,
                        status = status,
                        confirm = confirm,
                        actions = flow,
                        subject = subject,
                        liveStore = liveStore,
                        liveCoordinator = liveCoordinator,
                        policyEngine = policyEngine,
                        dispatcher = dispatcher,
                        enrollment = enrollment,
                        initialWire = sessionWire,
                        temporaryWindow = !keepRegistration,
                    )
                } else {
                    withTimeoutOrNull(window.remaining(clock())) {
                        listen(
                            client = client,
                            binding = binding,
                            alias = alias,
                            status = status,
                            confirm = confirm,
                            actions = flow,
                            subject = subject,
                            liveStore = liveStore,
                            liveCoordinator = liveCoordinator,
                            policyEngine = policyEngine,
                            dispatcher = dispatcher,
                            enrollment = enrollment,
                            initialWire = sessionWire,
                            temporaryWindow = !keepRegistration,
                        )
                    }
                }
            } finally {
                if (keepRegistration) {
                    if (wasRegistered &&
                        originalProfile.current &&
                        enrollment.registered &&
                        !enrollment.retired &&
                        !enrollment.withdrawn &&
                        !enrollment.withdrawalPending
                    ) {
                        withContext(NonCancellable + Dispatchers.IO) {
                            runCatching {
                                check(originalProfile.current)
                                val restoredWire =
                                    liveStore?.let { store ->
                                        val cals = readAvailableCalendars()
                                        ConnectorWireRegistration.fromActiveGrants(
                                            grants = store.activeGrantsFor(subject),
                                            availableCalendarIds = cals.keys,
                                            calendarAliasResolver = { id, writable ->
                                                ConnectorCalendarAlias(
                                                    id = id,
                                                    title = cals[id]?.name ?: if (writable) "已授权日历" else "手机日历",
                                                    writable = writable,
                                                )
                                            },
                                        )
                                    } ?: ConnectorWireRegistration.empty()
                                if (sessionWire == null || restoredWire.canonicalKey() != sessionWire.canonicalKey()) {
                                    revoker.register(binding, restoredWire)
                                }
                            }
                        }
                    }
                    val shouldKeepBg =
                        !wasExplicitlyStopped() &&
                            !enrollment.paused &&
                            !enrollment.withdrawn &&
                            !enrollment.withdrawalPending &&
                            !enrollment.retired &&
                            !shouldTeardownConnectorOnPause(
                                windowAllowBackground = allowBackground || window.policy.allowBackground,
                                store = liveStore,
                                subject = subject,
                            )
                    if (shouldKeepBg) {
                        runCatching { MobileConnectorBackgroundService.startIfEligible(context) }
                    } else {
                        window.close()
                        val clearMeta =
                            enrollment.withdrawn || enrollment.withdrawalPending || enrollment.retired || !originalProfile.current
                        if (originalProfile.current) context.stopMobileProfile(account, profile, clearPersisted = clearMeta)
                    }
                } else {
                    window.close()
                    if (originalProfile.current) context.stopMobileProfile(account, profile)
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching {
                            check(originalProfile.current)
                            enrollment.prepare(binding.id, withdrawing = true)
                            revoker.unpairV2(binding)
                            enrollment.acknowledge(binding.id, withdrawn = true)
                        }
                    }
                }
            }
            return@use
        }
        if (!listening) {
            if (originalProfile.current) context.stopMobileProfile(account, profile)
            client.unpairV2(binding)
            withContext(Dispatchers.IO) { enrollment.acknowledge(binding.id, withdrawn = true) }
            checkAccess()
            return@use
        }
        if (activeWire != null && activeWire.grants.isNotEmpty()) {
            client.register(binding, activeWire)
        } else {
            client.register(binding, alias, location != null)
        }
        if (!wasRegistered) {
            withContext(Dispatchers.IO) { enrollment.acknowledge(binding.id, withdrawn = false) }
        }
        if (liveStore != null && liveCoordinator != null) {
            attachBackgroundConnectorBinding(
                subject = subject,
                binding = binding,
                client = client,
                store = liveStore,
                coordinator = liveCoordinator,
                enrollment = enrollment,
            )
        }
        checkAccess()
        listen(
            client = client,
            binding = binding,
            alias = alias,
            status = status,
            confirm = confirm,
            actions = null,
            subject = subject,
            liveStore = liveStore,
            liveCoordinator = liveCoordinator,
            policyEngine = policyEngine,
            dispatcher = dispatcher,
            enrollment = enrollment,
            initialWire = activeWire?.takeIf { it.grants.isNotEmpty() },
        )
    }

    private fun readAvailableCalendars(): Map<String, DeviceCalendar> =
        if (source.permitted()) {
            runCatching { source.calendars().associateBy { it.id.toString() } }.getOrDefault(emptyMap())
        } else {
            emptyMap()
        }

    private fun attachBackgroundConnectorBinding(
        subject: MobileGrantSubject,
        binding: MobileBinding,
        client: MobileConnectorClient,
        store: MobileGrantStore,
        coordinator: MobileExecutionCoordinator,
        enrollment: MobileRegistration,
        onAuthExpired: () -> Unit = {},
    ) {
        val eligibility =
            evaluateConnectorBackgroundEligibility(
                store = store,
                subject = subject,
                screenUnlocked = true,
                availableCalendarIds = readAvailableCalendars().keys,
            )
        if (!eligibility.canRunInBackground || !enrollment.registered || enrollment.paused) {
            // Never overwrite or kill another Bot's single background slot.
            val current = MobileConnectorBackgroundRegistry.currentBinding()
            if (current != null && current.subject.matches(subject)) {
                MobileConnectorBackgroundRegistry.clearBinding(
                    subject = subject,
                    context = context,
                    clearPersisted = !enrollment.paused,
                )
            }
            return
        }
        val dispatcher =
            MobileBackgroundRequestDispatcher.forContext(
                context = context,
                subject = subject,
                store = store,
                coordinator = coordinator,
                availableCalendarIds = { readAvailableCalendars().keys },
            )
        val transport =
            dispatcher.asBackgroundTransport(
                client = client,
                binding = binding,
                receipts = receipts,
                effectLedger = MobileEffectLedger(context, account.storage, profile),
            )
        checkAccess()
        MobileConnectorBackgroundRegistry.attachBinding(
            binding =
                ConnectorBackgroundBinding(
                    subject = subject,
                    deviceId = binding.id,
                    store = store,
                    coordinator = coordinator,
                    transport = transport,
                    phoneLock = phone,
                    availableCalendarIds = { readAvailableCalendars().keys },
                    calendarAliasResolver = { id, writable ->
                        val name = readAvailableCalendars()[id]?.name
                        ConnectorCalendarAlias(
                            id = id,
                            title = name ?: if (writable) "已授权日历" else "手机日历",
                            writable = writable,
                        )
                    },
                    onAuthExpired = onAuthExpired,
                    isRegistrationActive = { enrollment.registered && enrollment.deviceId == binding.id },
                    isPaused = { enrollment.paused },
                ),
            context = context,
        )
    }

    private fun deliveryFor(
        binding: MobileBinding,
        request: MobileClaimedRequest,
        dispatcher: MobileBackgroundRequestDispatcher,
        authority: MobileExecutionHandle?,
        profileAccess: PhoneProfileAccess,
        payload: MobileDeviceResultPayload,
    ): ForegroundResultDelivery? {
        val review = reviewDelivery ?: return null
        val handle = authority ?: return null
        if (payload.status != "succeeded" ||
            handle.requestId != request.id ||
            handle.subject != activeSubject ||
            handle.subject.deviceId != binding.id ||
            request.profile != profile ||
            request.deviceId != binding.id ||
            !handle.originalRequest.inForeground
        ) {
            return null
        }
        val expires = minOf(deadline, clock() + MOBILE_REPLY_MILLIS)
        val services = account.api.services
        val generation = account.api.nativeGateway.authenticationGeneration
        return ForegroundResultDelivery(
            remainingMillis = {
                minOf(expires - clock(), (request.expiresAt * 1_000).toLong() - System.currentTimeMillis())
            },
            current = {
                runCatching {
                    checkAccess()
                    deliveryInForeground() &&
                        phone.unlocked() &&
                        profileAccess.current &&
                        account.api.services === services &&
                        account.api.nativeGateway.authenticationGeneration == generation &&
                        handle.subject == activeSubject &&
                        dispatcher.canDeliverResult(context, handle, payload)
                }.getOrDefault(false)
            },
            verifyAccess = {
                checkProfile()
                withContext(Dispatchers.IO) {
                    val registration = MobileRegistration(context, account.storage, profile, false)
                    check(!registration.withdrawn && !registration.withdrawalPending && registration.deviceId == binding.id)
                    val current = existingMobileBinding(account.storage, profile, previous = false)
                    check(current.id == binding.id && current.token == binding.token)
                }
            },
            choose = { review(handle.capability) },
        )
    }

    private suspend fun listen(
        client: MobileConnectorClient,
        binding: MobileBinding,
        alias: String?,
        status: (String?) -> Unit,
        confirm: suspend (MobileCalendarReview) -> Boolean,
        actions: MobileActionFlow?,
        subject: MobileGrantSubject,
        liveStore: MobileGrantStore?,
        liveCoordinator: MobileExecutionCoordinator?,
        policyEngine: MobileGrantPolicyEngine?,
        dispatcher: MobileBackgroundRequestDispatcher?,
        enrollment: MobileRegistration,
        initialWire: ConnectorWireRegistration?,
        temporaryWindow: Boolean = false,
    ) {
        val effects = MobileEffectLedger(context, account.storage, profile)
        val policyDirty = AtomicBoolean(false)
        val grantListener =
            liveStore?.addListener { changed ->
                if (changed == null || changed.matches(subject)) {
                    policyDirty.set(true)
                }
            }
        var syncedWire = initialWire

        fun buildCurrentWire(): ConnectorWireRegistration {
            val store = liveStore
            val base =
                if (store != null) {
                    val availableCalendars = readAvailableCalendars()
                    ConnectorWireRegistration.fromActiveGrants(
                        grants = store.activeGrantsFor(subject),
                        availableCalendarIds = availableCalendars.keys,
                        calendarAliasResolver = { id, writable ->
                            ConnectorCalendarAlias(
                                id = id,
                                title = availableCalendars[id]?.name ?: if (writable) "已授权日历" else "手机日历",
                                writable = writable,
                            )
                        },
                    )
                } else {
                    ConnectorWireRegistration.empty()
                }
            return if (actionScope != null && !temporaryWindow) {
                base.withActionScope(actionScope, alias)
            } else {
                base
            }
        }
        val readPolicy =
            if (policyEngine != null && liveCoordinator != null) {
                MobileReadPolicyConfig(
                    subject = subject,
                    policyEngine = policyEngine,
                    coordinator = liveCoordinator,
                    allowedCalendarIds = readAvailableCalendars().keys.takeIf { it.isNotEmpty() },
                    inForeground = { true },
                    screenUnlocked = phone::unlocked,
                    osCalendarPermitted = source::permitted,
                    osLocationPermitted = { location?.permitted() == true || LocalMobileLocationSource(context).permission() != null },
                    autonomousLocationRead = { requested ->
                        val locSource = LocalMobileLocationSource(context)
                        val osPrec = locSource.permission()
                        val target =
                            when {
                                osPrec == null -> null
                                requested == LocationScopePrecision.PRECISE && osPrec == PhoneLocationPrecision.PRECISE ->
                                    PhoneLocationPrecision.PRECISE
                                else -> PhoneLocationPrecision.APPROXIMATE
                            }
                        target?.let { locSource.sample(it) }
                    },
                )
            } else {
                null
            }
        val processor =
            MobileRequestProcessor(
                alias = alias,
                clock = clock,
                checkAccess = ::checkAccess,
                confirm = confirm,
                location = location,
                policy = readPolicy,
            ) { range ->
                checkProfile()
                read(requireNotNull(calendar), range)
            }
        var tokenRetried = false
        var transientFailures = 0
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val stoppedByState =
                    if (temporaryWindow) {
                        enrollment.retired || enrollment.withdrawn
                    } else {
                        !enrollment.registered ||
                            enrollment.paused ||
                            enrollment.retired ||
                            enrollment.withdrawn ||
                            enrollment.withdrawalPending
                    }
                if (stoppedByState) return
                if (policyDirty.getAndSet(false) && liveStore != null) {
                    val nextWire = buildCurrentWire()
                    if (grantDrivenListening && nextWire.grants.isEmpty()) {
                        if (syncedWire?.grants?.isNotEmpty() == true) {
                            runCatching { client.register(binding, ConnectorWireRegistration.empty()) }
                        }
                        return
                    }
                    if (syncedWire != null &&
                        nextWire.planRemoteSync(syncedWire, hasInFlightRequests = false) == ConnectorWireSyncAction.SYNC_IMMEDIATELY
                    ) {
                        try {
                            client.register(binding, nextWire)
                            syncedWire = nextWire
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            policyDirty.set(true)
                        }
                    }
                }
                // Avoid concurrent duplicate POST /devices/{id}/pending polling when background service or another caller owns THIS subject.
                if (MobileConnectorBackgroundRegistry.isServiceRuntimeActiveFor(subject) ||
                    !MobileConnectorBackgroundRegistry.tryBeginPendingClaim(subject)
                ) {
                    delay(3000)
                    continue
                }
                val started = clock()
                deadline = started + MOBILE_REPLY_MILLIS
                val claimedRequests =
                    try {
                        client.claimV2(binding).also {
                            tokenRetried = false
                            if (transientFailures > 0) {
                                transientFailures = 0
                                val recovered = "已恢复连接，继续等待新申请。"
                                if (actions != null) actionStatus(recovered) else status(null)
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        deadline = Long.MAX_VALUE
                        when (classifyMobilePollFailure(error)) {
                            MobilePollFailureKind.AuthExpired ->
                                throw MobileSetupProblem("登录已失效，请重新登录。本机授权配置已保留。", SharingAvailability.LoginRequired)
                            MobilePollFailureKind.TokenRejected -> {
                                val stillActive =
                                    !tokenRetried &&
                                        enrollment.registered &&
                                        !enrollment.paused &&
                                        !enrollment.retired &&
                                        !enrollment.withdrawn &&
                                        !enrollment.withdrawalPending &&
                                        liveStore?.isRetired(subject) != true
                                if (stillActive) {
                                    tokenRetried = true
                                    client.clearSyncedFingerprint(binding.id)
                                    val refreshed = buildCurrentWire()
                                    if (refreshed.grants.isNotEmpty()) {
                                        client.register(binding, refreshed)
                                        syncedWire = refreshed
                                        delay(1000)
                                        continue
                                    }
                                }
                                throw MobileSetupProblem("服务器未认可本机配对，请重新配对后再接收。", SharingAvailability.Denied)
                            }
                            MobilePollFailureKind.RetryableBusy -> {
                                transientFailures = (transientFailures + 1).coerceAtMost(5)
                                val msg = "服务器暂时繁忙，本机授权未变，正在自动重试（不会重发旧请求）。"
                                if (actions != null) actionStatus(msg) else status(msg)
                                val retryMs =
                                    (error as? MobileConnectorProtocolException)?.retryAfterMs
                                        ?: (error as? ApiException)?.retryAfterHeader?.let { retryAfterMillis(it, null) }
                                delay(maxOf(3000L * transientFailures.coerceAtMost(4), retryMs ?: 0L))
                                continue
                            }
                            MobilePollFailureKind.RetryableNetwork -> {
                                transientFailures = (transientFailures + 1).coerceAtMost(5)
                                val msg = "网络暂时断开，本机授权已保留；恢复后继续等待新申请（不会重发旧请求）。"
                                if (actions != null) actionStatus(msg) else status(msg)
                                val retryMs =
                                    (error as? MobileConnectorProtocolException)?.retryAfterMs
                                        ?: (error as? ApiException)?.retryAfterHeader?.let { retryAfterMillis(it, null) }
                                delay(maxOf(3000L * transientFailures.coerceAtMost(4), retryMs ?: 0L))
                                continue
                            }
                            MobilePollFailureKind.Terminal -> throw error
                        }
                    } finally {
                        MobileConnectorBackgroundRegistry.endPendingClaim(subject)
                    }
                for (claimed in claimedRequests) {
                    currentCoroutineContext().ensureActive()
                    checkAccess()
                    val task = claimed.toMobileTask()
                    val seen = withContext(Dispatchers.IO) { receipts.previous(binding, task) }
                    if (seen != null) {
                        client.verifyReceipt(binding, seen)
                        continue
                    }
                    val reservation = receipts.reserve(binding, task) ?: continue
                    try {
                        val hasActiveV2Grants =
                            dispatcher != null &&
                                liveStore != null &&
                                liveStore.activeGrantsFor(subject).isNotEmpty()
                        if (hasActiveV2Grants) {
                            val access = account.api.nativeGateway.phoneProfileAccess(profile)
                            check(access.current)
                            var authority: MobileExecutionHandle? = null
                            val outcome =
                                dispatcher!!.executeWithDecision(
                                    request = claimed,
                                    screenUnlocked = phone.unlocked(),
                                    inForeground = true,
                                    retainAuthority = { authority = it },
                                    binding = binding,
                                    effectLedger = effects,
                                )
                            when (outcome) {
                                is MobileDispatchOutcome.Executed -> {
                                    checkAccess()
                                    val recovery = deliveryFor(binding, claimed, dispatcher, authority, access, outcome.payload)
                                    receipts.deliver(client, binding, claimed, outcome.payload, recovery) {
                                        if (outcome.payload.status == "succeeded") checkProfile()
                                        checkAccess()
                                    }
                                    if (outcome.payload.status == "succeeded" && dispatcher.isMutatingOperation(claimed.operation)) {
                                        withContext(Dispatchers.IO) { effects.settle(binding.effectKey(profile, task)) }
                                    }
                                    val opLabel = describeMobileOperation(claimed.operation)
                                    val notice =
                                        if (outcome.payload.status == "succeeded") {
                                            "已按授权自动执行：$opLabel"
                                        } else {
                                            outcome.payload.error ?: "本次未执行"
                                        }
                                    if (actions != null) actionStatus(notice) else status(null)
                                    if (effects.unconfirmed != null) return
                                    continue
                                }
                                is MobileDispatchOutcome.Denied -> {
                                    checkAccess()
                                    receipts.deliver(client, binding, claimed, outcome.payload) { checkAccess() }
                                    if (actions != null) actionStatus(outcome.payload.error ?: "已拒绝")
                                    continue
                                }
                                is MobileDispatchOutcome.NeedsConfirmation -> {
                                    val legacyHandlesOp =
                                        legacyForegroundHandlesOperation(
                                            hasActions = actions != null,
                                            hasCalendar = calendar != null,
                                            hasLocation = location != null,
                                            operation = claimed.operation,
                                        )
                                    if (!legacyHandlesOp) {
                                        val approved =
                                            confirmForegroundAction?.invoke(claimed, outcome.decision) == true
                                        val payload =
                                            if (approved) {
                                                dispatcher.executeConfirmedForeground(
                                                    request = claimed,
                                                    accessRequest = outcome.accessRequest,
                                                    grant = outcome.decision.grant,
                                                    retainAuthority = { authority = it },
                                                    binding = binding,
                                                    effectLedger = effects,
                                                )
                                            } else {
                                                MobileDeviceResultPayload(
                                                    status = "unavailable",
                                                    error = outcome.decision.detail,
                                                )
                                            }
                                        checkAccess()
                                        val recovery = deliveryFor(binding, claimed, dispatcher, authority, access, payload)
                                        receipts.deliver(client, binding, claimed, payload, recovery) {
                                            if (payload.status == "succeeded") checkProfile()
                                            checkAccess()
                                        }
                                        if (payload.status == "succeeded" && dispatcher.isMutatingOperation(claimed.operation)) {
                                            withContext(Dispatchers.IO) { effects.settle(binding.effectKey(profile, task)) }
                                        }
                                        val opLabel = describeMobileOperation(claimed.operation)
                                        if (actions != null) {
                                            actionStatus(
                                                if (payload.status == "succeeded") "已确认并执行：$opLabel" else payload.error ?: "本次未执行",
                                            )
                                        }
                                        if (effects.unconfirmed != null) return
                                        continue
                                    }
                                }
                            }
                        }
                        try {
                            val result =
                                if (actions != null) {
                                    actions.process(task, alias, started, ::checkAccess) {
                                        checkProfile()
                                        client.verifyActive(binding, task)
                                    }
                                } else {
                                    processor.process(task, started, ::checkProfile)
                                }
                            val succeeded = result.get("status") == "succeeded"
                            val writing = actions != null && task.operation != "alarms.list"
                            val outcome =
                                if (!succeeded) {
                                    result.nativeText("error").ifBlank { "本次未执行" }
                                } else {
                                    when (task.operation) {
                                        "calendar.create" -> "已在所选日历核对新增日程"
                                        "alarms.cancel" -> "已取消所选应用提醒"
                                        "alarms.list" -> "已共享本次提醒列表"
                                        else -> "已设置应用提醒，实际通知受系统设置影响"
                                    }
                                }
                            if (writing) actionStatus("$outcome。服务器回执待核对。")
                            checkAccess()
                            if (succeeded) checkProfile()
                            checkAccess()
                            val receipt = withContext(Dispatchers.IO) { receipts.prepare(binding, task, result) }
                            checkAccess()
                            client.complete(binding, task, result)
                            withContext(Dispatchers.IO) {
                                receipts.settle(binding, receipt)
                                if (writing && succeeded) check(effects.settle(binding.effectKey(profile, task)))
                            }
                            if (actions != null) actionStatus(outcome)
                            status(
                                when {
                                    actions != null -> null
                                    result.get("status") == "failed" -> "未能读取所选日历"
                                    else -> null
                                },
                            )
                            if (effects.unconfirmed != null) return
                        } finally {
                            location?.finish()
                        }
                    } finally {
                        receipts.release(reservation)
                    }
                }
                deadline = Long.MAX_VALUE
                delay(3000)
            }
        } finally {
            grantListener?.close()
        }
    }

    private suspend fun read(
        selected: DeviceCalendar,
        range: MobileRange,
    ) = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        checkAccess()
        try {
            range.answer(source.intervals(selected, range, ::checkAccess))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            mobileResult("failed").put("error", "无法读取所选日历")
        }
    }
}

internal enum class MobilePollFailureKind {
    AuthExpired,
    TokenRejected,
    RetryableBusy,
    RetryableNetwork,
    Terminal,
}

/**
 * Classifies connector poll exceptions with protocol/API errors evaluated strictly BEFORE
 * generic [IOException] (since [MobileConnectorProtocolException] inherits from [IOException]).
 */
internal fun classifyMobilePollFailure(error: Throwable): MobilePollFailureKind =
    when (error) {
        is MobileDeviceTokenRequiredException -> MobilePollFailureKind.AuthExpired
        is MobileDeviceTokenRejectedException -> MobilePollFailureKind.TokenRejected
        is MobileConnectorBusyException -> MobilePollFailureKind.RetryableBusy
        is MobileConnectorProtocolException ->
            when {
                error.httpCode == 401 -> MobilePollFailureKind.AuthExpired
                error.httpCode == 403 -> MobilePollFailureKind.TokenRejected
                error.httpCode == 429 || error.httpCode in 500..599 -> MobilePollFailureKind.RetryableBusy
                else -> MobilePollFailureKind.Terminal
            }
        is ApiException -> {
            val code = error.httpCode
            when {
                code == 401 -> MobilePollFailureKind.AuthExpired
                code == 403 -> MobilePollFailureKind.TokenRejected
                code == 0 || code == 429 || code in 500..599 -> MobilePollFailureKind.RetryableBusy
                else -> MobilePollFailureKind.Terminal
            }
        }
        is IOException -> MobilePollFailureKind.RetryableNetwork
        else -> MobilePollFailureKind.Terminal
    }

internal fun ConnectorWireRegistration.withActionScope(
    actionScope: MobileActionScope,
    alias: String?,
): ConnectorWireRegistration {
    val nextGrants = grants.toMutableSet()
    val nextCalendars = calendarAliases.associateByTo(linkedMapOf()) { it.id }
    when (actionScope.grant) {
        MobileActionGrant.Calendar -> {
            nextGrants.add("calendar.write")
            if (alias != null) {
                nextCalendars[alias] =
                    ConnectorCalendarAlias(
                        id = alias,
                        title = "指定日历",
                        writable = true,
                    )
            }
        }
        MobileActionGrant.Reminders -> {
            nextGrants.add("alarms.manage")
        }
    }
    return copy(
        grants = nextGrants,
        calendarAliases = nextCalendars.values.toList(),
    )
}

internal fun describeMobileOperation(operation: String): String =
    when (operation.trim().lowercase()) {
        "calendar.events" -> "查看日历"
        "calendar.create" -> "新增日程"
        "calendar.update" -> "修改日程"
        "calendar.delete" -> "删除日程"
        "reminders.list" -> "查看提醒事项"
        "reminders.create" -> "新增提醒事项"
        "reminders.complete" -> "完成提醒事项"
        "reminders.update" -> "修改提醒事项"
        "reminders.delete" -> "删除提醒事项"
        "alarms.list" -> "查看应用提醒"
        "alarms.create" -> "设置应用提醒"
        "alarms.cancel" -> "取消应用提醒"
        "timers.start" -> "启动倒计时"
        "location.current" -> "读取位置"
        "contacts.search" -> "查询联系人"
        "health.summary" -> "读取健康汇总"
        "health.log" -> "记录健康数据"
        else -> connectorOperationCapability(operation)?.label ?: "手机操作"
    }

internal fun legacyForegroundHandlesOperation(
    hasActions: Boolean,
    hasCalendar: Boolean,
    hasLocation: Boolean,
    operation: String,
): Boolean =
    if (hasActions) {
        operation in setOf("calendar.create", "alarms.list", "alarms.create", "alarms.cancel", "timers.start")
    } else {
        (operation == "calendar.events" && hasCalendar) ||
            (operation == "location.current" && hasLocation)
    }

internal interface MobileAlarmRequestHandler {
    fun permitted(): Boolean

    fun listAlarms(): JSONObject

    fun createAlarm(action: MobileAction.Alarm): JSONObject

    fun startTimer(action: MobileAction.Timer): JSONObject

    fun cancelAlarm(id: String): JSONObject
}

internal class AndroidMobileAlarmRequestHandler(
    context: Context,
    private val subject: MobileGrantSubject,
) : MobileAlarmRequestHandler {
    private val reminders = MobileReminders(context.applicationContext)
    private val owner = mobileReminderOwner(subject.accountIdentity, subject.botProfile)

    override fun permitted(): Boolean = reminders.permitted()

    override fun listAlarms(): JSONObject {
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val rows = reminders.current(owner)
        return JSONObject().put("alarms", JSONArray(rows.map { it.result(now, elapsed) }))
    }

    override fun createAlarm(action: MobileAction.Alarm): JSONObject = reminders.schedule(owner, subject.botProfile, action) {}

    override fun startTimer(action: MobileAction.Timer): JSONObject = reminders.schedule(owner, subject.botProfile, action) {}

    override fun cancelAlarm(id: String): JSONObject {
        val cancelled = reminders.cancel(owner, id) {}
        return JSONObject().put("id", id).put("cancelled", cancelled)
    }
}

internal sealed interface MobileDispatchOutcome {
    data class Executed(
        val payload: MobileDeviceResultPayload,
    ) : MobileDispatchOutcome

    data class NeedsConfirmation(
        val decision: MobileGrantDecision.RequireConfirmation,
        val accessRequest: MobileActionAccessRequest,
    ) : MobileDispatchOutcome

    data class Denied(
        val payload: MobileDeviceResultPayload,
    ) : MobileDispatchOutcome
}

/**
 * Policy-gated foreground + headless background dispatcher wiring real V.1/V.3 Android executors
 * ([MobileCalendarExecutor], [MobileRemindersExecutor], [MobileAlarmRequestHandler],
 * [MobileContactsExecutor], [MobileHealthConnectExecutor], and [MobileLocationSource]) through
 * [MobileGrantPolicyEngine] and [MobileExecutionCoordinator].
 *
 * - In foreground (`inForeground = true`), executes `AllowAutonomous` ops with zero prompts and
 *   surfaces `RequireConfirmation` via [MobileDispatchOutcome.NeedsConfirmation].
 * - In background (`inForeground = false`), only executes `AllowAutonomous` ops and fails closed
 *   with `"unavailable"` for `RequireConfirmation`/`Deny`/locked/missing-OS-permission/revocation.
 */
internal class MobileBackgroundRequestDispatcher(
    private val subject: MobileGrantSubject,
    private val store: MobileGrantStore,
    private val coordinator: MobileExecutionCoordinator,
    private val calendarExecutor: MobileCalendarExecutor,
    private val remindersExecutor: MobileRemindersExecutor,
    private val contactsExecutor: MobileContactsExecutor,
    private val healthExecutor: MobileHealthConnectExecutor,
    private val locationSource: MobileLocationSource,
    private val calendarReadPermitted: () -> Boolean,
    private val calendarWritePermitted: () -> Boolean,
    private val contactsReadPermitted: () -> Boolean,
    private val availableCalendarIds: () -> Set<String> = { emptySet() },
    private val clockWallMs: () -> Long = System::currentTimeMillis,
    private val alarmHandler: MobileAlarmRequestHandler? = null,
) {
    fun asBackgroundTransport(
        client: MobileConnectorClient,
        binding: MobileBinding,
        deviceName: String = "Hermes Android",
        receipts: MobileReceiptLog? = null,
        effectLedger: MobileEffectLedger? = null,
    ): ConnectorBackgroundTransport =
        client.asBackgroundTransport(binding, deviceName) submit@{ request, screenUnlocked ->
            val task = request.toMobileTask()
            val reservation = receipts?.reserve(binding, task)
            if (receipts != null && reservation == null) return@submit ConnectorBackgroundExecResult.SkippedIneligible
            try {
                val payload = execute(request, screenUnlocked, inForeground = false, binding = binding, effectLedger = effectLedger)
                if (receipts != null) {
                    receipts.deliver(client, binding, request, payload) {
                        if (payload.status == "succeeded") check(!coordinator.isRequestRevoked(subject, request.id, clockWallMs()))
                    }
                } else {
                    client.completeV2(binding, request, payload)
                }
                if (payload.status == "succeeded" && effectLedger != null && isMutatingOperation(request.operation)) {
                    withContext(Dispatchers.IO) { effectLedger.settle(binding.effectKey(subject.botProfile, task)) }
                }
                when (payload.status) {
                    "succeeded" -> ConnectorBackgroundExecResult.Completed
                    "unavailable" ->
                        if (coordinator.isRequestRevoked(subject, request.id, clockWallMs())) {
                            ConnectorBackgroundExecResult.SkippedRevoked
                        } else {
                            ConnectorBackgroundExecResult.SkippedIneligible
                        }
                    else -> ConnectorBackgroundExecResult.Failed(payload.error.orEmpty())
                }
            } finally {
                if (reservation != null) receipts?.release(reservation)
            }
        }

    fun isMutatingOperation(operation: String): Boolean = operationMapping(operation.trim().lowercase())?.second?.isMutating == true

    suspend fun execute(
        request: MobileClaimedRequest,
        screenUnlocked: Boolean,
        inForeground: Boolean = false,
        binding: MobileBinding? = null,
        effectLedger: MobileEffectLedger? = null,
    ): MobileDeviceResultPayload =
        when (val outcome = executeWithDecision(request, screenUnlocked, inForeground, binding = binding, effectLedger = effectLedger)) {
            is MobileDispatchOutcome.Executed -> outcome.payload
            is MobileDispatchOutcome.Denied -> outcome.payload
            is MobileDispatchOutcome.NeedsConfirmation -> {
                coordinator.recordStandalone(
                    request = outcome.accessRequest,
                    grantId = outcome.decision.grant?.grantId,
                    autonomous = !inForeground,
                    scopeSummary = request.operation.trim().lowercase(),
                    status = MobileExecutionStatus.DENIED,
                    error = outcome.decision.detail,
                )
                MobileDeviceResultPayload(status = "unavailable", error = outcome.decision.detail)
            }
        }

    /** Recheck live grant and OS access without running or sampling the device again. */
    fun canDeliverResult(
        context: Context,
        handle: MobileExecutionHandle,
        payload: MobileDeviceResultPayload,
    ): Boolean {
        if (subject != handle.subject || !coordinator.isHandleValid(handle, clockWallMs())) return false
        val access = handle.originalRequest
        return when {
            access.actionName.startsWith("alarms.") || access.actionName == "timers.start" -> alarmHandler?.permitted() == true
            handle.capability == MobileCapability.CALENDAR ->
                if (handle.operation == MobileOperationType.READ) calendarReadPermitted() else calendarWritePermitted()
            handle.capability == MobileCapability.REMINDERS -> true
            handle.capability == MobileCapability.CONTACTS -> contactsReadPermitted()
            handle.capability == MobileCapability.LOCATION ->
                when ((payload.data as? JSONObject)?.optString("precision")) {
                    "precise" -> locationSource.permission() == PhoneLocationPrecision.PRECISE
                    "city" -> locationSource.permission() != null
                    else -> false
                }
            handle.capability == MobileCapability.HEALTH ->
                access.requestedHealthMetrics.isNotEmpty() &&
                    access.requestedHealthMetrics.all { metric ->
                        val permissions =
                            if (handle.operation == MobileOperationType.READ) {
                                HealthConnectPermissionCatalog.requiredReadPermissions(listOf(metric))
                            } else {
                                HealthConnectPermissionCatalog.requiredWritePermissions(listOf(metric))
                            }
                        permissions.isNotEmpty() && permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
                    }
            else -> false
        }
    }

    suspend fun executeWithDecision(
        request: MobileClaimedRequest,
        screenUnlocked: Boolean,
        inForeground: Boolean = false,
        retainAuthority: (MobileExecutionHandle) -> Unit = {},
        binding: MobileBinding? = null,
        effectLedger: MobileEffectLedger? = null,
    ): MobileDispatchOutcome {
        val opName = request.operation.trim().lowercase()
        val mapping =
            operationMapping(opName)
                ?: return MobileDispatchOutcome.Denied(
                    MobileDeviceResultPayload(status = "unavailable", error = "不支持的操作：$opName"),
                )
        val (capability, opType) = mapping
        val nowMs = clockWallMs()
        val isAlarmOp = opName in setOf("alarms.list", "alarms.create", "alarms.cancel", "timers.start")
        val osPermitted =
            when {
                isAlarmOp -> alarmHandler?.permitted() == true
                capability == MobileCapability.CALENDAR ->
                    if (opType == MobileOperationType.READ) calendarReadPermitted() else calendarWritePermitted()
                capability == MobileCapability.REMINDERS -> true
                capability == MobileCapability.CONTACTS -> contactsReadPermitted()
                capability == MobileCapability.HEALTH ->
                    healthExecutor.availability() == HealthConnectAvailability.Available
                capability == MobileCapability.LOCATION -> locationSource.permission() != null
                else -> false
            }

        val accessRequest =
            buildAccessRequest(
                request = request,
                capability = capability,
                opType = opType,
                inForeground = inForeground,
                screenUnlocked = screenUnlocked,
                osPermitted = osPermitted,
                nowWallMs = nowMs,
            )
        val engine = MobileGrantPolicyEngine(store, coordinator)
        val decision = engine.evaluate(accessRequest)
        val allowed =
            when (decision) {
                is MobileGrantDecision.AllowAutonomous -> decision
                is MobileGrantDecision.Deny -> {
                    coordinator.recordStandalone(
                        request = accessRequest,
                        grantId = null,
                        autonomous = !inForeground,
                        scopeSummary = opName,
                        status = MobileExecutionStatus.DENIED,
                        error = decision.detail,
                    )
                    return MobileDispatchOutcome.Denied(
                        MobileDeviceResultPayload(status = "unavailable", error = decision.detail),
                    )
                }
                is MobileGrantDecision.RequireConfirmation -> {
                    if (inForeground) {
                        return MobileDispatchOutcome.NeedsConfirmation(decision, accessRequest)
                    }
                    coordinator.recordStandalone(
                        request = accessRequest,
                        grantId = decision.grant?.grantId,
                        autonomous = true,
                        scopeSummary = opName,
                        status = MobileExecutionStatus.DENIED,
                        error = decision.detail,
                    )
                    return MobileDispatchOutcome.Denied(
                        MobileDeviceResultPayload(status = "unavailable", error = decision.detail),
                    )
                }
            }

        val payload =
            runAuthorizedExecution(
                request = request,
                opName = opName,
                accessRequest = accessRequest,
                grant = allowed.grant,
                autonomous = true,
                nowMs = nowMs,
                retainAuthority = retainAuthority,
                binding = binding,
                effectLedger = effectLedger,
            )
        return MobileDispatchOutcome.Executed(payload)
    }

    /** Executes an action in foreground after explicit user confirmation for `RequireConfirmation`. */
    suspend fun executeConfirmedForeground(
        request: MobileClaimedRequest,
        accessRequest: MobileActionAccessRequest,
        grant: MobileCapabilityGrant?,
        retainAuthority: (MobileExecutionHandle) -> Unit = {},
        binding: MobileBinding? = null,
        effectLedger: MobileEffectLedger? = null,
    ): MobileDeviceResultPayload =
        runAuthorizedExecution(
            request = request,
            opName = request.operation.trim().lowercase(),
            accessRequest = accessRequest,
            grant = grant,
            autonomous = false,
            nowMs = clockWallMs(),
            retainAuthority = retainAuthority,
            binding = binding,
            effectLedger = effectLedger,
        )

    private suspend fun runAuthorizedExecution(
        request: MobileClaimedRequest,
        opName: String,
        accessRequest: MobileActionAccessRequest,
        grant: MobileCapabilityGrant?,
        autonomous: Boolean,
        nowMs: Long,
        retainAuthority: (MobileExecutionHandle) -> Unit,
        binding: MobileBinding? = null,
        effectLedger: MobileEffectLedger? = null,
    ): MobileDeviceResultPayload {
        val handle =
            coordinator.begin(
                request = accessRequest,
                grant = grant,
                autonomous = autonomous,
                scopeSummary = opName,
                initialStatus = MobileExecutionStatus.RUNNING,
            ) ?: return MobileDeviceResultPayload(status = "unavailable", error = "请求所属授权已撤销，拒绝执行")

        if (!coordinator.consumeOnceGrantIfNeeded(handle, nowMs)) {
            coordinator.completeFailed(handle, "单次授权已被使用或失效", MobileExecutionStatus.DENIED, clockWallMs())
            return MobileDeviceResultPayload(status = "unavailable", error = "单次授权已被使用或失效")
        }

        if (accessRequest.operation.isMutating && binding != null && effectLedger != null) {
            val reserved = withContext(Dispatchers.IO) { effectLedger.reserve(binding, request.toMobileTask()) }
            if (!reserved) {
                val msg = "上次操作或回执尚未确认，未重复执行"
                coordinator.completeFailed(handle, msg, MobileExecutionStatus.FAILED, clockWallMs())
                return MobileDeviceResultPayload(status = "unavailable", error = msg)
            }
        }

        return try {
            val effectiveScope = grant?.dataScope ?: MobileDataScope(allCalendars = true, allReminders = true)
            val data =
                withContext(Dispatchers.IO) {
                    dispatchToExecutor(opName, request, effectiveScope)
                }
            if (!coordinator.isHandleValid(handle, clockWallMs())) {
                coordinator.completeFailed(
                    handle,
                    "授权在执行期间已撤销",
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    clockWallMs(),
                )
                return MobileDeviceResultPayload(status = "unavailable", error = "授权已撤销，结果已丢弃")
            }
            coordinator.completeSucceeded(handle, opName, clockWallMs())
            retainAuthority(handle)
            MobileDeviceResultPayload(status = "succeeded", data = data)
        } catch (cancelled: CancellationException) {
            coordinator.completeFailed(
                handle,
                "任务已取消",
                MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                clockWallMs(),
            )
            throw cancelled
        } catch (perm: MobileHealthPermissionException) {
            val msg = perm.message ?: "缺少 Health Connect 权限"
            coordinator.completeFailed(handle, msg, MobileExecutionStatus.DENIED, clockWallMs())
            MobileDeviceResultPayload(status = "unavailable", error = msg)
        } catch (unavail: MobileHealthUnavailableException) {
            val msg = unavail.message ?: "Health Connect 不可用"
            coordinator.completeFailed(handle, msg, MobileExecutionStatus.FAILED, clockWallMs())
            MobileDeviceResultPayload(status = "unavailable", error = msg)
        } catch (state: IllegalStateException) {
            val msg = state.message ?: "缺少系统权限或前置条件"
            coordinator.completeFailed(handle, msg, MobileExecutionStatus.DENIED, clockWallMs())
            MobileDeviceResultPayload(status = "unavailable", error = msg)
        } catch (error: Exception) {
            val msg = error.message ?: "执行失败"
            coordinator.completeFailed(handle, msg, MobileExecutionStatus.FAILED, clockWallMs())
            MobileDeviceResultPayload(status = "failed", error = msg)
        }
    }

    private suspend fun dispatchToExecutor(
        opName: String,
        request: MobileClaimedRequest,
        dataScope: MobileDataScope,
    ): JSONObject {
        val arguments = request.arguments
        val allowedCalendars =
            if (dataScope.allCalendars) {
                dataScope.calendarIds + availableCalendarIds()
            } else {
                dataScope.calendarIds
            }
        return when (opName) {
            "calendar.events" -> {
                val raw = calendarExecutor.executeWireEvents(arguments, allowedCalendars)
                if (dataScope.calendarDetailLevel == CalendarDetailLevel.BUSY_ONLY) {
                    val events = raw.optJSONArray("events") ?: JSONArray()
                    val busy = JSONArray()
                    for (i in 0 until events.length()) {
                        val item = events.optJSONObject(i) ?: continue
                        busy.put(
                            JSONObject()
                                .put("start", item.optString("start"))
                                .put("end", item.optString("end")),
                        )
                    }
                    JSONObject()
                        .put("busy", busy)
                        .put("count", busy.length())
                        .put("start", raw.optString("start"))
                        .put("end", raw.optString("end"))
                        .put("calendar_ids", raw.optJSONArray("calendar_ids") ?: JSONArray())
                } else {
                    raw
                }
            }
            "calendar.create" -> calendarExecutor.executeWireCreate(arguments, allowedCalendars)
            "calendar.update" -> {
                val eventId = arguments.optString("id").ifBlank { arguments.optString("event_id") }.trim()
                val updated =
                    calendarExecutor.updateEvent(
                        input =
                            MobileCalendarUpdateInput(
                                eventId = eventId,
                                title = arguments.optString("title").takeIf { arguments.has("title") && !arguments.isNull("title") },
                                start =
                                    arguments
                                        .optString(
                                            "start",
                                        ).takeIf { it.isNotBlank() }
                                        ?.let { OffsetDateTime.parse(it).toInstant() },
                                end =
                                    arguments
                                        .optString(
                                            "end",
                                        ).takeIf { it.isNotBlank() }
                                        ?.let { OffsetDateTime.parse(it).toInstant() },
                                notes = arguments.optString("notes").takeIf { arguments.has("notes") && !arguments.isNull("notes") },
                                clearNotes = arguments.has("notes") && arguments.isNull("notes"),
                                location =
                                    arguments.optString("location").takeIf {
                                        arguments.has("location") &&
                                            !arguments.isNull("location")
                                    },
                                clearLocation = arguments.has("location") && arguments.isNull("location"),
                                calendarId = arguments.optString("calendar_id").takeIf { it.isNotBlank() },
                                allDay =
                                    if (arguments.has("all_day") &&
                                        !arguments.isNull("all_day")
                                    ) {
                                        arguments.optBoolean("all_day")
                                    } else {
                                        null
                                    },
                            ),
                        writableCalendarIds = allowedCalendars,
                    )
                updated.toWireJson().put("updated", true)
            }
            "calendar.delete" -> {
                val eventId = arguments.optString("id").ifBlank { arguments.optString("event_id") }.trim()
                val deleted = calendarExecutor.deleteEvent(eventId, allowedCalendars)
                JSONObject().put("deleted", deleted).put("id", eventId)
            }
            "reminders.list" -> remindersExecutor.executeWireList(arguments)
            "reminders.create" -> remindersExecutor.executeWireCreate(arguments)
            "reminders.complete" -> remindersExecutor.executeWireComplete(arguments)
            "reminders.update" -> remindersExecutor.executeWireUpdate(arguments)
            "reminders.delete" -> {
                val id = arguments.optString("id").trim()
                val deleted = remindersExecutor.deleteReminder(id)
                JSONObject().put("deleted", deleted).put("id", id)
            }
            "alarms.list" -> checkNotNull(alarmHandler) { "定时提醒执行器未就绪" }.listAlarms()
            "alarms.create" -> {
                val handler = checkNotNull(alarmHandler) { "定时提醒执行器未就绪" }
                val parsed =
                    request.toMobileTask().parseScopedAction(Instant.ofEpochMilli(clockWallMs()), ZoneId.systemDefault())
                val alarm =
                    (parsed?.action as? MobileScopedAction.AlarmCreate)?.alarm
                        ?: throw IllegalArgumentException("Invalid alarms.create arguments")
                handler.createAlarm(alarm)
            }
            "timers.start" -> {
                val handler = checkNotNull(alarmHandler) { "定时提醒执行器未就绪" }
                val parsed =
                    request.toMobileTask().parseScopedAction(Instant.ofEpochMilli(clockWallMs()), ZoneId.systemDefault())
                val timer =
                    (parsed?.action as? MobileScopedAction.TimerStart)?.timer
                        ?: throw IllegalArgumentException("Invalid timers.start arguments")
                handler.startTimer(timer)
            }
            "alarms.cancel" -> {
                val handler = checkNotNull(alarmHandler) { "定时提醒执行器未就绪" }
                val id = arguments.optString("id").trim()
                require(id.isNotEmpty()) { "Alarm id is required" }
                handler.cancelAlarm(id)
            }
            "contacts.search" -> contactsExecutor.executeWireSearch(arguments, dataScope.contactFields)
            "health.summary" -> healthExecutor.executeWireSummary(arguments, dataScope.healthReadMetrics)
            "health.log" -> healthExecutor.executeWireLog(arguments, dataScope.healthWriteMetrics)
            "location.current" -> {
                val osPrec = checkNotNull(locationSource.permission()) { "定位权限未授予" }
                val grantPrec = checkNotNull(dataScope.locationPrecision.toPhonePrecision()) { "位置共享未授权" }
                val effective =
                    if (osPrec == PhoneLocationPrecision.PRECISE && grantPrec == PhoneLocationPrecision.PRECISE) {
                        PhoneLocationPrecision.PRECISE
                    } else {
                        PhoneLocationPrecision.APPROXIMATE
                    }
                val place = checkNotNull(locationSource.sample(effective)) { "当前无法获取位置采样" }
                place.answer().getJSONObject("data")
            }
            else -> throw IllegalArgumentException("Unsupported operation: $opName")
        }
    }

    private fun buildAccessRequest(
        request: MobileClaimedRequest,
        capability: MobileCapability,
        opType: MobileOperationType,
        inForeground: Boolean,
        screenUnlocked: Boolean,
        osPermitted: Boolean,
        nowWallMs: Long,
    ): MobileActionAccessRequest {
        val args = request.arguments
        val parsedScoped =
            if (request.operation.trim().lowercase() in setOf("alarms.create", "timers.start", "alarms.cancel", "alarms.list")) {
                request.toMobileTask().parseScopedAction(Instant.ofEpochMilli(nowWallMs), ZoneId.systemDefault())
            } else {
                null
            }
        val calendarIds =
            when (capability) {
                MobileCapability.CALENDAR ->
                    buildSet {
                        args.optJSONArray("calendar_ids")?.let { arr ->
                            for (i in 0 until arr.length()) {
                                val id = arr.optString(i).trim()
                                if (id.isNotEmpty()) add(id)
                            }
                        }
                        args
                            .optString("calendar_id")
                            .trim()
                            .takeIf { it.isNotEmpty() }
                            ?.let { add(it) }
                    }
                else -> emptySet()
            }
        val contactFields =
            if (capability == MobileCapability.CONTACTS) {
                buildSet {
                    args.optJSONArray("fields")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val field = arr.optString(i).trim().lowercase()
                            if (field.isNotEmpty()) add(field)
                        }
                    }
                }
            } else {
                emptySet()
            }
        val healthMetrics =
            if (capability == MobileCapability.HEALTH) {
                buildSet {
                    args.optJSONArray("metrics")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val m = arr.optString(i).trim().lowercase()
                            if (m.isNotEmpty()) add(m)
                        }
                    }
                    args.optJSONArray("entries")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val m =
                                arr
                                    .optJSONObject(i)
                                    ?.optString("metric")
                                    ?.trim()
                                    ?.lowercase()
                                    .orEmpty()
                            if (m.isNotEmpty()) add(m)
                        }
                    }
                }
            } else {
                emptySet()
            }
        val requestedPrecision =
            if (capability == MobileCapability.LOCATION) {
                when (args.optString("precision").trim().lowercase()) {
                    "precise" -> LocationScopePrecision.PRECISE
                    "city", "approximate" -> LocationScopePrecision.APPROXIMATE
                    else -> LocationScopePrecision.APPROXIMATE
                }
            } else {
                null
            }
        return MobileActionAccessRequest(
            subject = subject,
            capability = capability,
            operation = opType,
            actionName = request.operation,
            requestId = request.id,
            nowWallMs = nowWallMs,
            requestedCalendarIds = calendarIds,
            requestedCalendarDetails =
                if (capability == MobileCapability.CALENDAR && opType == MobileOperationType.READ) {
                    CalendarDetailLevel.BUSY_ONLY
                } else {
                    null
                },
            requestedRecurringReminder = parsedScoped?.requestedRecurringReminder == true,
            requestedSystemReminder = parsedScoped?.requestedSystemReminder == true,
            requestedContactFields = contactFields,
            requestedHealthMetrics = healthMetrics,
            requestedLocationPrecision = requestedPrecision,
            inForeground = inForeground,
            screenUnlocked = screenUnlocked,
            osPermissionGranted = osPermitted,
            substantiveAmbiguity = parsedScoped?.substantiveAmbiguity,
        )
    }

    private fun operationMapping(opName: String): Pair<MobileCapability, MobileOperationType>? =
        when (opName) {
            "calendar.events" -> MobileCapability.CALENDAR to MobileOperationType.READ
            "calendar.create" -> MobileCapability.CALENDAR to MobileOperationType.CREATE
            "calendar.update" -> MobileCapability.CALENDAR to MobileOperationType.UPDATE
            "calendar.delete" -> MobileCapability.CALENDAR to MobileOperationType.DELETE
            "reminders.list" -> MobileCapability.REMINDERS to MobileOperationType.READ
            "reminders.create" -> MobileCapability.REMINDERS to MobileOperationType.CREATE
            "reminders.complete",
            "reminders.update",
            -> MobileCapability.REMINDERS to MobileOperationType.UPDATE
            "reminders.delete" -> MobileCapability.REMINDERS to MobileOperationType.DELETE
            "alarms.list" -> MobileCapability.REMINDERS to MobileOperationType.READ
            "alarms.create",
            "timers.start",
            -> MobileCapability.REMINDERS to MobileOperationType.CREATE
            "alarms.cancel" -> MobileCapability.REMINDERS to MobileOperationType.DELETE
            "contacts.search" -> MobileCapability.CONTACTS to MobileOperationType.READ
            "health.summary" -> MobileCapability.HEALTH to MobileOperationType.READ
            "health.log" -> MobileCapability.HEALTH to MobileOperationType.CREATE
            "location.current" -> MobileCapability.LOCATION to MobileOperationType.READ
            else -> null
        }

    companion object {
        fun forContext(
            context: Context,
            subject: MobileGrantSubject,
            store: MobileGrantStore,
            coordinator: MobileExecutionCoordinator,
            availableCalendarIds: () -> Set<String> = { emptySet() },
            clockWallMs: () -> Long = System::currentTimeMillis,
        ): MobileBackgroundRequestDispatcher {
            val app = context.applicationContext
            val calendarBackend = AndroidCalendarProviderBackend(app)
            val contactsBackend = AndroidContactsProviderBackend(app)
            val remindersFile =
                File(
                    app.noBackupFilesDir,
                    "mobile-reminders-v2-${subject.storageKey()}.json",
                )
            return MobileBackgroundRequestDispatcher(
                subject = subject,
                store = store,
                coordinator = coordinator,
                calendarExecutor = MobileCalendarExecutor(calendarBackend),
                remindersExecutor = MobileRemindersExecutor(FileMobileRemindersStore(remindersFile)),
                contactsExecutor = MobileContactsExecutor(contactsBackend),
                healthExecutor = MobileHealthConnectExecutor(AndroidHealthConnectBackend(app)),
                locationSource = LocalMobileLocationSource(app),
                calendarReadPermitted = calendarBackend::hasReadPermission,
                calendarWritePermitted = calendarBackend::hasWritePermission,
                contactsReadPermitted = contactsBackend::hasReadPermission,
                availableCalendarIds = availableCalendarIds,
                clockWallMs = clockWallMs,
                alarmHandler = AndroidMobileAlarmRequestHandler(app, subject),
            )
        }
    }
}
