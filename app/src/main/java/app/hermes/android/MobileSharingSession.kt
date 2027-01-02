package app.hermes.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** A task owns registration, polling and reporting as one unit, including during cancellation. */
internal class MobileSharingReceiver {
    private val active = Mutex()

    suspend fun <T> use(block: suspend () -> T): T {
        check(active.tryLock()) { "已有共享任务正在处理" }
        try {
            currentCoroutineContext().ensureActive()
            return block()
        } finally {
            active.unlock()
        }
    }
}

private val receiver = MobileSharingReceiver()

/** Null means unreadable, never permission to receive, reset or clear a previous result. */
internal fun MobileRegistration.readablePendingReceiptIds(): List<String>? =
    try {
        pendingReceiptIds()
    } catch (_: ClassCastException) {
        null
    }

private fun formatOversizeResultMessage(): String = "结果超出 $MOBILE_CONNECTOR_MAX_RESULT_BYTES 字节传输上限"

/** Persist proof before delivery. Failure leaves the existing user-directed receipt check available. */
private suspend fun MobileReceiptLog.deliver(
    client: MobileConnectorClient,
    binding: MobileBinding,
    request: MobileClaimedRequest,
    payload: MobileDeviceResultPayload,
    recovery: ForegroundResultDelivery? = null,
    beforeDeliver: (() -> Unit)? = null,
    checkAccess: suspend () -> Unit,
) {
    beforeDeliver?.invoke()
    checkAccess()
    payload.validateSizeLimit()
    val receipt = withContext(Dispatchers.IO) { prepare(binding, request.toMobileTask(), payload.toJson(), parallel = true) }
    checkAccess()
    client.completeV2(binding, request, payload, recovery, beforeDeliver)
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

internal fun readAndroidWritableCalendarIds(context: Context): Set<String> =
    if (context.canWriteMobileCalendar()) {
        runCatching { context.writableMobileCalendars().mapTo(mutableSetOf()) { it.id.toString() } }
            .getOrDefault(emptySet())
    } else {
        emptySet()
    }

internal enum class BackgroundSlotOutcome {
    NOT_APPLICABLE,
    ACQUIRED,
    HELD_BY_OTHER_BOT,
    START_REFUSED,
}

internal data class BackgroundSwitchResult(
    val outcome: BackgroundSlotOutcome,
    val previousHolderProfile: String? = null,
    val attached: Boolean = false,
    val startRequested: Boolean = false,
    val stoppedPrevious: Boolean = false,
    val saveFailed: Boolean = false,
    val failureReason: String? = null,
)

/**
 * Explicitly switches the single background receiver slot from [expectedPreviousHolder] to
 * [targetBinding] without merging permissions or dropping the previous Bot's saved grants or
 * registration state.
 */
internal fun switchBackgroundReceiverSlot(
    targetBinding: ConnectorBackgroundBinding,
    expectedPreviousHolder: MobileGrantSubject?,
    screenUnlocked: Boolean,
    metadataStore: ConnectorBindingMetadataStore? = null,
    context: Context? = null,
    onStopService: () -> Unit = {},
    onPreviousStopped: () -> Unit = {},
    startTarget: () -> Boolean,
    nowWallMs: Long = System.currentTimeMillis(),
): BackgroundSwitchResult {
    if (!targetBinding.current) {
        return BackgroundSwitchResult(
            outcome = BackgroundSlotOutcome.START_REFUSED,
            previousHolderProfile = expectedPreviousHolder?.botProfile,
            failureReason = "目标 Bot 当前不可用",
        )
    }
    val eligibility =
        evaluateConnectorBackgroundEligibility(
            store = targetBinding.store,
            subject = targetBinding.subject,
            screenUnlocked = screenUnlocked,
            nowWallMs = nowWallMs,
            availableCalendarIds = targetBinding.availableCalendarIds(),
            writableCalendarIds = targetBinding.writableCalendarIds(),
            calendarAliasResolver = targetBinding.calendarAliasResolver,
        )
    if (!eligibility.canRunNow) {
        return BackgroundSwitchResult(
            outcome = BackgroundSlotOutcome.START_REFUSED,
            previousHolderProfile = expectedPreviousHolder?.botProfile,
            failureReason = "当前不满足后台接收条件",
        )
    }
    var stoppedPrevious = false
    var previousProfile: String? = expectedPreviousHolder?.botProfile
    val attached =
        synchronized(MobileConnectorBackgroundRegistry) {
            if (!targetBinding.current) {
                return BackgroundSwitchResult(
                    outcome = BackgroundSlotOutcome.START_REFUSED,
                    previousHolderProfile = expectedPreviousHolder?.botProfile,
                    failureReason = "目标 Bot 当前不可用",
                )
            }
            val liveHolder =
                MobileConnectorBackgroundRegistry.currentBinding()?.subject
                    ?: MobileConnectorBackgroundRegistry.activeRuntimeSubject.value
            val holderToClear =
                when {
                    liveHolder == null || liveHolder.matches(targetBinding.subject) -> null
                    expectedPreviousHolder != null && liveHolder.matches(expectedPreviousHolder) -> liveHolder
                    else -> {
                        return BackgroundSwitchResult(
                            outcome = BackgroundSlotOutcome.HELD_BY_OTHER_BOT,
                            previousHolderProfile = liveHolder.botProfile,
                        )
                    }
                }
            previousProfile = holderToClear?.botProfile
            if (holderToClear != null) {
                try {
                    MobileConnectorBackgroundRegistry.clearBinding(
                        subject = holderToClear,
                        context = context,
                        metadataStore = metadataStore,
                        clearPersisted = false,
                        nowWallMs = nowWallMs,
                        onBindingCleared = {
                            stoppedPrevious = true
                            onPreviousStopped()
                        },
                    )
                    if (!stoppedPrevious) {
                        stoppedPrevious = true
                        onPreviousStopped()
                    }
                } catch (error: Exception) {
                    return BackgroundSwitchResult(
                        outcome = BackgroundSlotOutcome.START_REFUSED,
                        previousHolderProfile = previousProfile,
                        attached = false,
                        startRequested = false,
                        stoppedPrevious = stoppedPrevious,
                        failureReason = error.message?.takeIf(String::isNotBlank) ?: "停止原 Bot 后台绑定时出错",
                    )
                }
                try {
                    onStopService()
                } catch (error: Exception) {
                    return BackgroundSwitchResult(
                        outcome = BackgroundSlotOutcome.START_REFUSED,
                        previousHolderProfile = previousProfile,
                        attached = false,
                        startRequested = false,
                        stoppedPrevious = true,
                        failureReason = error.message?.takeIf(String::isNotBlank) ?: "停止原 Bot 后台服务时出错",
                    )
                }
            }
            try {
                MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(
                    binding = targetBinding,
                    context = context,
                    metadataStore = metadataStore,
                )
            } catch (error: Exception) {
                val holderNow =
                    MobileConnectorBackgroundRegistry.currentBinding()?.subject?.botProfile
                        ?: MobileConnectorBackgroundRegistry.activeRuntimeSubject.value?.botProfile
                return BackgroundSwitchResult(
                    outcome = BackgroundSlotOutcome.START_REFUSED,
                    previousHolderProfile = if (stoppedPrevious) previousProfile else (holderNow ?: previousProfile),
                    attached = false,
                    startRequested = false,
                    stoppedPrevious = stoppedPrevious,
                    saveFailed = error is ConnectorBindingMetadataSaveException,
                    failureReason = error.message?.takeIf(String::isNotBlank) ?: "接入本 Bot 后台绑定失败",
                )
            }
        }
    if (!attached) {
        val holderNow =
            MobileConnectorBackgroundRegistry.currentBinding()?.subject?.botProfile
                ?: MobileConnectorBackgroundRegistry.activeRuntimeSubject.value?.botProfile
        return BackgroundSwitchResult(
            outcome = BackgroundSlotOutcome.HELD_BY_OTHER_BOT,
            previousHolderProfile = holderNow ?: previousProfile,
            attached = false,
            startRequested = false,
            stoppedPrevious = stoppedPrevious,
        )
    }
    var startFailureReason: String? = null
    val startRequested =
        try {
            startTarget()
        } catch (error: Exception) {
            startFailureReason = error.message?.takeIf(String::isNotBlank) ?: "发起后台启动请求时出错"
            false
        }
    return BackgroundSwitchResult(
        outcome = if (startRequested) BackgroundSlotOutcome.ACQUIRED else BackgroundSlotOutcome.START_REFUSED,
        previousHolderProfile = previousProfile,
        attached = true,
        startRequested = startRequested,
        stoppedPrevious = stoppedPrevious,
        failureReason = startFailureReason,
    )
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
    private val onReceiverReady: () -> Unit = {},
    private val actionWindow: MobileActionWindow? = null,
    private val phone: PhoneLock = AndroidPhoneLock(context),
    private val grantStore: MobileGrantStore? = null,
    private val grantCoordinator: MobileExecutionCoordinator? = null,
    private val writableCalendarIdsProvider: () -> Set<String> = { readAndroidWritableCalendarIds(context) },
    private val allowBackground: Boolean = false,
    private val allowScreenLocked: Boolean = false,
    private val confirmForegroundAction: (suspend (MobileClaimedRequest, MobileGrantDecision.RequireConfirmation) -> Boolean)? = null,
    private val confirmForegroundActionChoice: (
        suspend (MobileClaimedRequest, MobileGrantDecision.RequireConfirmation) -> MobileForegroundActionDecision
    )? = null,
    private val grantDrivenListening: Boolean = false,
    private val deliveryInForeground: () -> Boolean = { false },
    private val inForegroundActive: () -> Boolean = deliveryInForeground,
    private val reviewDelivery: (suspend (MobileCapability) -> ResultDeliveryChoice)? = null,
    private val wasExplicitlyStopped: () -> Boolean = { false },
    private val clockWallMs: () -> Long = System::currentTimeMillis,
    private val onOwnedRequestChanged: ((requestId: String, active: Boolean) -> Unit)? = null,
    private val temporaryHolderToken: String? = null,
    private val retryHandoff: ForegroundHandoffAttempt? = null,
    private val onHandoffDraining: (Boolean) -> Unit = {},
    private val allowForegroundClaim: () -> Boolean = { true },
) {
    @Volatile private var deadline = Long.MAX_VALUE

    @Volatile private var activeSubject: MobileGrantSubject? = null

    @Volatile private var activeTemporaryHolderToken: String? = null
    private val originalProfile = MobileProfileSessions.capture(account.api.origin.toString(), account.storage.identity, profile)
    private val listening = calendar != null || location != null || actionScope != null || grantDrivenListening
    var verifiedProfile: PhoneProfileAccess? = null
        private set
    var lastBackgroundSlotOutcome: BackgroundSlotOutcome = BackgroundSlotOutcome.NOT_APPLICABLE
        private set
    var lastBackgroundSlotHolderProfile: String? = null
        private set
    var lastBackgroundSwitchResult: BackgroundSwitchResult? = null
        private set
    var lastBackgroundSwitchStoppedPrevious: Boolean = false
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
    suspend fun verifyPending(focus: MobileReceiptFocus? = null): MobileReceiptVerificationReport =
        receiver.use {
            require(!listening)
            val caller = currentCoroutineContext()
            val gateway = account.api.nativeGateway
            val authentication = gateway.authenticationGeneration
            val enrollment = MobileRegistration(context, account.storage, profile, false, originalProfile)
            val registrationEpoch = enrollment.sessionEpoch
            val deviceId = enrollment.deviceId ?: throw MissingMobileBinding()
            val subject = MobileGrantSubject(account.api.origin.toString(), account.storage.identity, deviceId, profile)
            val sessionEpoch = grantStore?.sessionEpochFor(subject)

            fun checkOwner() {
                caller.ensureActive()
                checkAccess()
                check(gateway.authenticationGeneration == authentication && grantStore?.sessionEpochFor(subject) == sessionEpoch)
                check(enrollment.sessionEpoch == registrationEpoch && !enrollment.retired && !enrollment.withdrawalPending)
                if (focus != null) check(focus.current(subject, authentication, sessionEpoch))
            }

            checkOwner()
            val (binding, pending) =
                withContext(Dispatchers.IO) {
                    val existing = existingMobileBinding(account.storage, profile, previous = false)
                    check(existing.id == deviceId && enrollment.deviceId == deviceId)
                    existing to receipts.forVerification(existing, focus?.row).also { check(it.isNotEmpty()) }
                }
            // GET requests/{id} needs the current Bot and original device, not the instance-wide setup probe.
            focus?.checkVisible()
            checkOwner()
            checkProfile()
            val access = gateway.phoneProfileAccess(profile)

            fun checkBinding() {
                checkOwner()
                check(access.current && enrollment.deviceId == binding.id)
                if (focus != null) check(focus.row in receipts.reviewable())
            }

            val client = account.api.mobileConnector(profile, ::checkBinding)
            val reportItems = mutableListOf<MobileReceiptVerificationItem>()
            // An unresolved claim must not mask another independently verifiable result.
            for (receipt in pending) {
                focus?.checkVisible()
                checkBinding()
                val outcome = client.inspectReceipt(binding, receipt)
                focus?.checkVisible()
                // A late 404 could otherwise enable dismissal under a different session.
                checkBinding()
                if (outcome == MobileReceiptVerificationStatus.VERIFIED_SETTLED) {
                    withContext(Dispatchers.IO) {
                        focus?.checkVisible()
                        checkBinding()
                        receipts.settle(binding, receipt, focus?.row)
                        val effects = MobileEffectLedger(context, account.storage, profile)
                        if (effects.settle(binding.effectKeyForRequestId(profile, receipt.id))) MobileRegistration.notifyChanged()
                    }
                }
                val detail =
                    when (outcome) {
                        MobileReceiptVerificationStatus.VERIFIED_SETTLED -> "已确认"
                        MobileReceiptVerificationStatus.CONFIRMED_UNVERIFIABLE -> "暂时查不到结果"
                        MobileReceiptVerificationStatus.TRANSIENT_OR_BLOCKED -> "暂时无法核对"
                    }
                reportItems += MobileReceiptVerificationItem(receipt.id, binding.id, outcome, detail)
            }
            // Settling the last receipt of a cleaned-up temporary registration clears its device ID.
            checkOwner()
            check(access.current)
            MobileReceiptVerificationReport(binding.id, reportItems)
        }

    /** Retries clearing a pending temporary registration without touching folders, grants, receipts, or effects. */
    suspend fun cleanupTemporaryRegistration() =
        receiver.use {
            require(!listening)
            val enrollment = MobileRegistration(context, account.storage, profile, false, originalProfile)
            check(enrollment.temporaryCleanupPending)
            val storedDeviceId = enrollment.deviceId ?: throw MissingMobileBinding()
            checkAccess()
            if (originalProfile.current) context.stopMobileProfile(account, profile)
            val binding =
                withContext(Dispatchers.IO) {
                    val existing = existingMobileBinding(account.storage, profile, previous = false)
                    currentCoroutineContext().ensureActive()
                    checkAccess()
                    if (existing.id != storedDeviceId) throw MissingMobileBinding()
                    existing
                }
            val client = account.api.mobileConnector(profile, ::checkAccess)
            client.unpairV2(binding)
            withContext(Dispatchers.IO) { enrollment.clearTemporary(binding.id) }
            checkAccess()
        }

    /** Retries confirming a permanent withdrawal with the server without wiping pre-existing folders on retry. */
    suspend fun retryServerWithdrawalConfirmation() =
        receiver.use {
            require(!listening)
            val enrollment = MobileRegistration(context, account.storage, profile, false, originalProfile)
            check(enrollment.permanentWithdrawalPending)
            val storedDeviceId = enrollment.deviceId ?: throw MissingMobileBinding()
            checkAccess()
            if (originalProfile.current) context.stopMobileProfile(account, profile)
            val binding =
                withContext(Dispatchers.IO) {
                    val existing = existingMobileBinding(account.storage, profile, previous = false)
                    currentCoroutineContext().ensureActive()
                    checkAccess()
                    if (existing.id != storedDeviceId) throw MissingMobileBinding()
                    existing
                }
            val client = account.api.mobileConnector(profile, ::checkAccess)
            client.unpairV2(binding)
            withContext(Dispatchers.IO) { enrollment.acknowledge(binding.id, withdrawn = true) }
            checkAccess()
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
                    val writableCalendarIds = writableCalendarIdsProvider()
                    ConnectorWireRegistration.fromActiveGrants(
                        grants = liveStore.activeGrantsFor(subject),
                        availableCalendarIds = availableCalendars.keys,
                        writableCalendarIds = writableCalendarIds,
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
     * Explicit, user-confirmed recovery strictly for a Bot whose mobile grant record is corrupted.
     * Resets only this subject to an empty retired record (bumping generation and tombstoning old
     * receipts/active handles), then verifies an empty registration with the server. Remains
     * retryable if empty pairing fails.
     */
    suspend fun resetCorruptedSubjectForEmptyPairing(): MobileGrantSubject {
        var paired: MobileGrantSubject? = null
        receiver.use {
            require(!listening)
            val enrollment = MobileRegistration(context, account.storage, profile, false, originalProfile)
            check(!enrollment.withdrawalPending) { "上次撤销尚未确认完成，请先处理撤销状态。" }
            val regPrefs = context.applicationContext.accountPreferences("calendar_registration", account.storage.identity)
            val storedDeviceId =
                enrollment.activeDeviceId
                    ?: enrollment.deviceId
                    ?: regPrefs.getString("current:$profile", null)?.takeIf(String::isNotBlank)
                    ?: throw MissingMobileBinding()
            val serverOrigin =
                account.api.origin
                    .toString()
                    .removeSuffix("/")
            val subject =
                MobileGrantSubject(
                    serverOrigin = serverOrigin,
                    accountIdentity = account.storage.identity,
                    deviceId = storedDeviceId,
                    botProfile = profile,
                )
            val liveStore = grantStore ?: MobileGrantStore.forContext(context)
            val liveCoordinator = grantCoordinator ?: MobileExecutionCoordinator(liveStore)
            val pendingIds = withContext(Dispatchers.IO) { enrollment.pendingReceiptIds() }
            val resetGeneration =
                withContext(Dispatchers.IO) {
                    checkAccess()
                    liveCoordinator.resetCorruptedSubjectForEmptyPairing(
                        subject = subject,
                        revokedRequestIds = pendingIds,
                        nowWallMs = clockWallMs(),
                    )
                }
            if (originalProfile.current) context.stopMobileProfile(account, profile)
            val client = account.api.mobileConnector(profile, ::checkAccess)
            checkAccess()
            val setupInfo = client.setupV2()
            if (!supportsMobileActions(setupInfo)) {
                throw MobileSetupProblem("当前连接器版本不支持自主授权配对", SharingAvailability.ReadOnly)
            }
            checkProfile()
            checkAccess()
            val binding =
                withContext(Dispatchers.IO) {
                    val existing = existingMobileBinding(account.storage, profile, previous = false)
                    currentCoroutineContext().ensureActive()
                    checkAccess()
                    if (existing.id != storedDeviceId) throw MissingMobileBinding()
                    existing
                }
            activeSubject = subject
            withContext(Dispatchers.IO) {
                checkAccess()
                enrollment.prepare(binding.id, withdrawing = false, resetting = true)
            }
            val emptyWire = ConnectorWireRegistration.empty()
            checkAccess()
            client.clearSyncedFingerprint(binding.id)
            client.register(binding, emptyWire)
            checkAccess()
            withContext(Dispatchers.IO) {
                checkAccess()
                enrollment.acknowledge(binding.id, withdrawn = false) {
                    liveStore.pairedEmpty(subject, resetGeneration)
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
        val writableCalendarIds = withContext(Dispatchers.IO) { writableCalendarIdsProvider() }
        val eligibility =
            evaluateConnectorBackgroundEligibility(
                store = liveStore,
                subject = expectedSubject,
                screenUnlocked = true,
                availableCalendarIds = availableCalendars.keys,
                writableCalendarIds = writableCalendarIds,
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
            MobileConnectorBackgroundRegistry.nudgeRunningRuntimeFor(expectedSubject)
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
        val latestWritableIds = withContext(Dispatchers.IO) { writableCalendarIdsProvider() }
        val latestWire =
            ConnectorWireRegistration.fromActiveGrants(
                grants = liveStore.activeGrantsFor(expectedSubject),
                availableCalendarIds = latestCalendars.keys,
                writableCalendarIds = latestWritableIds,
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
            val slotAcquired =
                attachBackgroundConnectorBinding(
                    subject = expectedSubject,
                    binding = binding,
                    client = client,
                    store = liveStore,
                    coordinator = liveCoordinator,
                    enrollment = enrollment,
                )
            if (slotAcquired) {
                val started =
                    runCatching {
                        MobileConnectorBackgroundService.startIfEligible(context, expectedSubject)
                    }.getOrDefault(false)
                if (!started) {
                    lastBackgroundSlotOutcome = BackgroundSlotOutcome.START_REFUSED
                    lastBackgroundSlotHolderProfile = null
                }
            }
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
            val grantCleanupError =
                if (subject != null) {
                    activeSubject = subject
                    val pendingIds = withContext(Dispatchers.IO) { enrollment.readablePendingReceiptIds() }
                    if (pendingIds == null) {
                        // The damaged record remains a block on intake. Revoke this device even without the individual IDs.
                        liveCoordinator?.fenceAndRevokeSubjectForWithdrawal(subject, nowWallMs = clockWallMs())
                    } else {
                        liveCoordinator?.fenceAndRevokeSubjectForWithdrawal(subject, pendingIds, clockWallMs())
                    }
                } else {
                    null
                }
            if (originalProfile.current) context.stopMobileProfile(account, profile)
            val folderCleanupError =
                withContext(Dispatchers.IO) {
                    runCatching { PhoneFolders(context).revokeProfile(account.storage.identity, profile) }.exceptionOrNull()
                }
            if (storedDeviceId == null || enrollment.withdrawn) {
                if (folderCleanupError != null) throw folderCleanupError
                if (grantCleanupError != null) throw grantCleanupError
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
            if (grantCleanupError != null) throw grantCleanupError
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
        val writableCalendarIds = writableCalendarIdsProvider()
        val activeWire =
            liveStore?.let { store ->
                ConnectorWireRegistration.fromActiveGrants(
                    grants = store.activeGrantsFor(subject),
                    availableCalendarIds = availableCalendars.keys,
                    writableCalendarIds = writableCalendarIds,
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
        val sessionCapSpec: MobileSessionScopeCap? =
            when {
                actionScope != null -> {
                    val targetCal = actionScope.calendar
                    if (targetCal != null) {
                        MobileSessionScopeCap(
                            allowedOperations = setOf("calendar.create"),
                            allowedCapabilities = setOf(MobileCapability.CALENDAR),
                            allowedCalendarIds = setOf(targetCal.id.toString()),
                            calendarFingerprint = targetCal.fingerprint,
                            calendarAlias = alias,
                            calendarLabel = targetCal.upstreamTitle,
                            requirePerActionConfirmation = true,
                            allowBackground = false,
                        )
                    } else {
                        MobileSessionScopeCap(
                            allowedOperations = setOf("alarms.list", "alarms.create", "alarms.cancel", "timers.start"),
                            allowedCapabilities = setOf(MobileCapability.REMINDERS),
                            requirePerActionConfirmation = true,
                            allowBackground = false,
                        )
                    }
                }
                !grantDrivenListening && (calendar != null || location != null) ->
                    MobileSessionScopeCap(
                        allowedOperations =
                            buildSet {
                                if (calendar != null) add("calendar.events")
                                if (location != null) add("location.current")
                            },
                        allowedCapabilities =
                            buildSet {
                                if (calendar != null) add(MobileCapability.CALENDAR)
                                if (location != null) add(MobileCapability.LOCATION)
                            },
                        allowedCalendarIds = calendar?.let { setOf(it.id.toString()) }.orEmpty(),
                        calendarAlias = calendar?.let { alias },
                        calendarLabel = calendar?.name,
                        maxCalendarDetailLevel = if (calendar != null) CalendarDetailLevel.BUSY_ONLY else null,
                        requirePerActionConfirmation = true,
                        allowBackground = false,
                    )
                else -> null
            }
        if (listening && wasRegistered && enrollment.paused) {
            throw MobileSetupProblem("已暂停此 Bot 的接收，请先手动恢复接收后再试。", SharingAvailability.Denied)
        }
        if (sessionCapSpec != null && liveStore != null) {
            val deniedCap =
                sessionCapSpec.allowedCapabilities.firstOrNull {
                    isCapabilityExplicitlyDenied(liveStore, subject, it, clockWallMs())
                }
            if (deniedCap != null) {
                throw MobileSetupProblem(
                    "已明确拒绝该 Bot 的「${deniedCap.label}」权限，无法临时开启；请先在手机授权页主动修改。",
                    SharingAvailability.Denied,
                )
            }
        }
        val activeSessionCap =
            if (sessionCapSpec != null) {
                if (MobileConnectorBackgroundRegistry.currentBinding()?.subject?.matches(subject) == true) {
                    MobileConnectorBackgroundRegistry.stopActiveRuntime()
                }
                liveCoordinator?.activateSessionScopeCap(subject, sessionCapSpec)
                    ?: liveStore?.activateSessionScopeCap(subject, sessionCapSpec)
            } else {
                null
            }
        var lastConfirmedSyncWallMs: Long? = null
        try {
            if (actionScope != null) {
                val device = LocalMobileActionDevice(context, account, profile, binding, actionScope)
                check(device.permitted())
                val window = requireNotNull(actionWindow)
                val persistentActive = window.isIndefinite || allowBackground
                val keepRegistration = wasRegistered || persistentActive
                val sessionWire = activeSessionCap?.toWireRegistration()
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
                val holderToken = if (!keepRegistration) temporaryHolderToken ?: UUID.randomUUID().toString() else null
                try {
                    if (!keepRegistration) {
                        activeTemporaryHolderToken = holderToken
                        withContext(Dispatchers.IO) { enrollment.temporary(binding.id, holderToken) }
                    }
                    checkAccess()
                    val registerStartedAt = clockWallMs()
                    val registeredNonEmpty =
                        if (sessionWire != null && sessionWire.grants.isNotEmpty()) {
                            client.register(binding, sessionWire)
                            lastConfirmedSyncWallMs = registerStartedAt
                            true
                        } else {
                            client.register(binding, alias, write = actionScope.grant)
                            lastConfirmedSyncWallMs = registerStartedAt
                            true
                        }
                    if (keepRegistration && !wasRegistered) {
                        withContext(Dispatchers.IO) { enrollment.acknowledge(binding.id, withdrawn = false) }
                    }
                    if (activeSessionCap == null && liveStore != null && liveCoordinator != null) {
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
                            activeSessionCap = activeSessionCap,
                            onSyncConfirmed = { lastConfirmedSyncWallMs = it },
                            onReceiverReady = { if (registeredNonEmpty) onReceiverReady() },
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
                                activeSessionCap = activeSessionCap,
                                onSyncConfirmed = { lastConfirmedSyncWallMs = it },
                                onReceiverReady = { if (registeredNonEmpty) onReceiverReady() },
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
                                            val writableIds = writableCalendarIdsProvider()
                                            ConnectorWireRegistration.fromActiveGrants(
                                                grants = store.activeGrantsFor(subject),
                                                availableCalendarIds = cals.keys,
                                                writableCalendarIds = writableIds,
                                                calendarAliasResolver = { id, writable ->
                                                    ConnectorCalendarAlias(
                                                        id = id,
                                                        title = cals[id]?.name ?: if (writable) "已授权日历" else "手机日历",
                                                        writable = writable,
                                                    )
                                                },
                                            )
                                        } ?: ConnectorWireRegistration.empty()
                                    val onlyNaturalDepletion =
                                        restoredWire.grants.isEmpty() &&
                                            !wasExplicitlyStopped() &&
                                            !enrollment.paused &&
                                            !enrollment.retired &&
                                            !enrollment.withdrawn &&
                                            !enrollment.withdrawalPending &&
                                            liveStore != null &&
                                            isNaturalOnceDepletionWithoutRevocation(
                                                store = liveStore,
                                                subject = subject,
                                                nowWallMs = clockWallMs(),
                                                lastConfirmedSyncWallMs = lastConfirmedSyncWallMs,
                                            )
                                    if (!onlyNaturalDepletion &&
                                        (sessionWire == null || restoredWire.canonicalKey() != sessionWire.canonicalKey())
                                    ) {
                                        revoker.register(binding, restoredWire)
                                    }
                                }
                            }
                        }
                        val restoreBackgroundAfterScopedSession =
                            originalProfile.current &&
                                wasRegistered &&
                                !persistentActive &&
                                activeSessionCap != null &&
                                !enrollment.paused &&
                                !enrollment.withdrawn &&
                                !enrollment.withdrawalPending &&
                                !enrollment.retired &&
                                !shouldTeardownConnectorOnPause(
                                    windowAllowBackground = false,
                                    store = liveStore,
                                    subject = subject,
                                )
                        val shouldKeepBg =
                            restoreBackgroundAfterScopedSession ||
                                (
                                    originalProfile.current &&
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
                                )
                        if (shouldKeepBg) {
                            if (!persistentActive) window.close()
                            activeSessionCap?.let { cap ->
                                liveCoordinator?.clearSessionScopeCap(subject, cap.generation)
                                    ?: liveStore?.clearSessionScopeCap(subject, cap.generation)
                            }
                            val started =
                                runCatching {
                                    MobileConnectorBackgroundService.startIfEligible(context, subject)
                                }.getOrDefault(false)
                            if (!started) {
                                val holder =
                                    MobileConnectorBackgroundRegistry.currentBinding()?.subject
                                        ?: MobileConnectorBackgroundRegistry.activeRuntimeSubject.value
                                if (holder != null && !holder.matches(subject)) {
                                    lastBackgroundSlotOutcome = BackgroundSlotOutcome.HELD_BY_OTHER_BOT
                                    lastBackgroundSlotHolderProfile = holder.botProfile
                                } else {
                                    lastBackgroundSlotOutcome = BackgroundSlotOutcome.START_REFUSED
                                    lastBackgroundSlotHolderProfile = null
                                }
                            }
                        } else if (wasRegistered &&
                            !persistentActive &&
                            activeSessionCap != null &&
                            !enrollment.paused &&
                            !enrollment.withdrawn &&
                            !enrollment.withdrawalPending &&
                            !enrollment.retired &&
                            originalProfile.current &&
                            hasAnyPermittingGrant(liveStore, subject)
                        ) {
                            // Foreground-only persistent grants on other capabilities remain active once outer finally clears cap.
                            window.close()
                        } else {
                            window.close()
                            val clearMeta =
                                enrollment.withdrawn || enrollment.withdrawalPending || enrollment.retired || !originalProfile.current
                            if (originalProfile.current) context.stopMobileProfile(account, profile, clearPersisted = clearMeta)
                        }
                    } else {
                        activeTemporaryHolderToken = null
                        enrollment.releaseTemporaryOwner(holderToken)
                        window.close()
                        if (originalProfile.current) context.stopMobileProfile(account, profile)
                        withContext(NonCancellable + Dispatchers.IO) {
                            runCatching {
                                check(originalProfile.current)
                                revoker.unpairV2(binding)
                                enrollment.clearTemporary(binding.id)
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
            check(retryHandoff?.stillCurrent?.invoke() != false)
            val cappedWire = activeSessionCap?.toWireRegistration()
            val registerStartedAt = clockWallMs()
            if (cappedWire != null && cappedWire.grants.isNotEmpty()) {
                client.register(binding, cappedWire)
                lastConfirmedSyncWallMs = registerStartedAt
            } else if (activeWire != null && activeWire.grants.isNotEmpty()) {
                client.register(binding, activeWire)
                lastConfirmedSyncWallMs = registerStartedAt
            } else {
                client.register(binding, alias, location != null)
                lastConfirmedSyncWallMs = registerStartedAt
            }
            if (!wasRegistered) {
                withContext(Dispatchers.IO) { enrollment.acknowledge(binding.id, withdrawn = false) }
            }
            if (activeSessionCap == null && liveStore != null && liveCoordinator != null) {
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
                initialWire = cappedWire ?: activeWire?.takeIf { it.grants.isNotEmpty() },
                activeSessionCap = activeSessionCap,
                onSyncConfirmed = { lastConfirmedSyncWallMs = it },
            )
        } finally {
            activeSessionCap?.let { cap ->
                liveCoordinator?.clearSessionScopeCap(subject, cap.generation)
                    ?: liveStore?.clearSessionScopeCap(subject, cap.generation)
            }
        }
    }

    private fun readAvailableCalendars(): Map<String, DeviceCalendar> =
        if (source.permitted()) {
            runCatching { source.calendars().associateBy { it.id.toString() } }.getOrDefault(emptyMap())
        } else {
            emptyMap()
        }

    private fun buildBackgroundConnectorBinding(
        subject: MobileGrantSubject,
        binding: MobileBinding,
        store: MobileGrantStore,
        coordinator: MobileExecutionCoordinator,
        enrollment: MobileRegistration,
        onAuthExpired: () -> Unit = {},
    ): ConnectorBackgroundBinding {
        val dispatcher =
            MobileBackgroundRequestDispatcher.forContext(
                context = context,
                subject = subject,
                store = store,
                coordinator = coordinator,
                availableCalendarIds = { readAvailableCalendars().keys },
            )
        val bgIsBindingActive = {
            originalProfile.current &&
                account.api.reminderOwner(account.storage.key) == account.reminderOwner &&
                !store.isRetired(subject) &&
                enrollment.registered &&
                !enrollment.paused &&
                !enrollment.retired &&
                !enrollment.withdrawn &&
                !enrollment.withdrawalPending &&
                enrollment.deviceId == binding.id
        }
        val bgClient =
            account.api.mobileConnector(profile) {
                check(bgIsBindingActive()) { "后台连接绑定已失效" }
            }
        val bgSessionEpoch = { store.sessionEpochFor(subject) + enrollment.sessionEpoch }
        val transport =
            dispatcher.asBackgroundTransport(
                client = bgClient,
                binding = binding,
                receipts = receipts,
                effectLedger = MobileEffectLedger(context, account.storage, profile),
                phoneLock = phone,
                isBindingActive = bgIsBindingActive,
                context = context,
                sessionEpochProvider = bgSessionEpoch,
            )
        return ConnectorBackgroundBinding(
            subject = subject,
            deviceId = binding.id,
            store = store,
            coordinator = coordinator,
            transport = transport,
            phoneLock = phone,
            availableCalendarIds = { readAvailableCalendars().keys },
            writableCalendarIds = writableCalendarIdsProvider,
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
            sessionEpochProvider = bgSessionEpoch,
        )
    }

    /**
     * Explicitly switches the single background receiver slot to this Bot after validating local
     * eligibility and syncing this Bot's own wire registration. Never touches another Bot's saved
     * grants or merges permissions across Bots.
     */
    suspend fun switchBackgroundToCurrentBot(expectedPreviousHolder: MobileGrantSubject?): BackgroundSwitchResult {
        var switchResult = BackgroundSwitchResult(BackgroundSlotOutcome.START_REFUSED)
        lastBackgroundSwitchResult = null
        lastBackgroundSwitchStoppedPrevious = false
        receiver.use {
            require(!listening)
            val enrollment = MobileRegistration(context, account.storage, profile, false, originalProfile)
            if (!enrollment.registered ||
                enrollment.paused ||
                enrollment.retired ||
                enrollment.withdrawn ||
                enrollment.withdrawalPending
            ) {
                throw MobileSetupProblem("当前 Bot 未配对或已暂停接收，无法切换后台接收。", SharingAvailability.Denied)
            }
            val storedDeviceId = enrollment.activeDeviceId ?: throw MissingMobileBinding()
            val subject =
                MobileGrantSubject(
                    serverOrigin =
                        account.api.origin
                            .toString()
                            .removeSuffix("/"),
                    accountIdentity = account.storage.identity,
                    deviceId = storedDeviceId,
                    botProfile = profile,
                )
            activeSubject = subject
            val liveStore = grantStore ?: MobileGrantStore.forContext(context)
            val liveCoordinator = grantCoordinator ?: MobileExecutionCoordinator(liveStore)
            if (liveStore.isRetired(subject)) {
                throw MobileSetupProblem("原 Bot 的本机授权已停用，请先重新配对。", SharingAvailability.Denied)
            }
            checkAccess()
            val availableCalendars = withContext(Dispatchers.IO) { readAvailableCalendars() }
            val writableCalendarIds = withContext(Dispatchers.IO) { writableCalendarIdsProvider() }
            val eligibility =
                evaluateConnectorBackgroundEligibility(
                    store = liveStore,
                    subject = subject,
                    screenUnlocked = phone.unlocked(),
                    nowWallMs = clockWallMs(),
                    availableCalendarIds = availableCalendars.keys,
                    writableCalendarIds = writableCalendarIds,
                    calendarAliasResolver = { id, writable ->
                        ConnectorCalendarAlias(
                            id = id,
                            title = availableCalendars[id]?.name ?: if (writable) "已授权日历" else "手机日历",
                            writable = writable,
                        )
                    },
                )
            if (!eligibility.canRunNow) {
                val holder =
                    MobileConnectorBackgroundRegistry.currentBinding()?.subject?.botProfile
                        ?: expectedPreviousHolder?.botProfile
                lastBackgroundSlotOutcome = BackgroundSlotOutcome.START_REFUSED
                lastBackgroundSlotHolderProfile = holder
                switchResult =
                    BackgroundSwitchResult(
                        outcome = BackgroundSlotOutcome.START_REFUSED,
                        previousHolderProfile = holder,
                    )
                return@use
            }
            val binding =
                withContext(Dispatchers.IO) {
                    val existing = existingMobileBinding(account.storage, profile, previous = false)
                    currentCoroutineContext().ensureActive()
                    checkAccess()
                    if (existing.id != storedDeviceId) throw MissingMobileBinding()
                    existing
                }
            val client = account.api.mobileConnector(profile, ::checkAccess)
            checkAccess()
            client.register(binding, eligibility.wireRegistration)
            checkAccess()
            val targetBinding =
                buildBackgroundConnectorBinding(
                    subject = subject,
                    binding = binding,
                    store = liveStore,
                    coordinator = liveCoordinator,
                    enrollment = enrollment,
                )
            switchResult =
                switchBackgroundReceiverSlot(
                    targetBinding = targetBinding,
                    expectedPreviousHolder = expectedPreviousHolder,
                    screenUnlocked = phone.unlocked(),
                    context = context,
                    onStopService = { MobileConnectorBackgroundService.stop(context) },
                    onPreviousStopped = { lastBackgroundSwitchStoppedPrevious = true },
                    startTarget = { MobileConnectorBackgroundService.startIfEligible(context, subject) },
                    nowWallMs = clockWallMs(),
                )
            lastBackgroundSwitchResult = switchResult
            lastBackgroundSwitchStoppedPrevious = switchResult.stoppedPrevious
            lastBackgroundSlotOutcome = switchResult.outcome
            lastBackgroundSlotHolderProfile =
                when (switchResult.outcome) {
                    BackgroundSlotOutcome.ACQUIRED -> subject.botProfile
                    BackgroundSlotOutcome.HELD_BY_OTHER_BOT -> switchResult.previousHolderProfile
                    else -> null
                }
        }
        return switchResult
    }

    private fun attachBackgroundConnectorBinding(
        subject: MobileGrantSubject,
        binding: MobileBinding,
        client: MobileConnectorClient,
        store: MobileGrantStore,
        coordinator: MobileExecutionCoordinator,
        enrollment: MobileRegistration,
        onAuthExpired: () -> Unit = {},
    ): Boolean {
        val eligibility =
            evaluateConnectorBackgroundEligibility(
                store = store,
                subject = subject,
                screenUnlocked = true,
                availableCalendarIds = readAvailableCalendars().keys,
                writableCalendarIds = writableCalendarIdsProvider(),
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
            lastBackgroundSlotOutcome = BackgroundSlotOutcome.NOT_APPLICABLE
            lastBackgroundSlotHolderProfile = null
            return false
        }
        if (MobileConnectorBackgroundRegistry.refreshMetadataIfSameBinding(
                subject = subject,
                deviceId = binding.id,
                store = store,
                context = context,
            )
        ) {
            lastBackgroundSlotOutcome = BackgroundSlotOutcome.ACQUIRED
            lastBackgroundSlotHolderProfile = subject.botProfile
            return true
        }
        if (MobileConnectorBackgroundRegistry.isSlotHeldByAnother(subject)) {
            val holder =
                MobileConnectorBackgroundRegistry.currentBinding()?.subject
                    ?: MobileConnectorBackgroundRegistry.activeRuntimeSubject.value
            lastBackgroundSlotOutcome = BackgroundSlotOutcome.HELD_BY_OTHER_BOT
            lastBackgroundSlotHolderProfile = holder?.botProfile
            return false
        }
        checkAccess()
        val acquired =
            MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(
                binding =
                    buildBackgroundConnectorBinding(
                        subject = subject,
                        binding = binding,
                        store = store,
                        coordinator = coordinator,
                        enrollment = enrollment,
                        onAuthExpired = onAuthExpired,
                    ),
                context = context,
            )
        if (acquired) {
            lastBackgroundSlotOutcome = BackgroundSlotOutcome.ACQUIRED
            lastBackgroundSlotHolderProfile = subject.botProfile
        } else {
            val holder =
                MobileConnectorBackgroundRegistry.currentBinding()?.subject
                    ?: MobileConnectorBackgroundRegistry.activeRuntimeSubject.value
            lastBackgroundSlotOutcome = BackgroundSlotOutcome.HELD_BY_OTHER_BOT
            lastBackgroundSlotHolderProfile = holder?.botProfile
        }
        return acquired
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
                minOf(expires - clock(), request.effectiveDeadlineWallMs() - clockWallMs())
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
                    check(
                        !registration.withdrawn &&
                            !registration.isWithdrawalPendingForHolder(activeTemporaryHolderToken) &&
                            registration.deviceId == binding.id,
                    )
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
        activeSessionCap: MobileSessionScopeCap? = null,
        onSyncConfirmed: (Long?) -> Unit = {},
        onReceiverReady: () -> Unit = {},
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
        var lastConfirmedSyncWallMs: Long? = if (initialWire != null) clockWallMs() else null

        fun buildCurrentWire(): ConnectorWireRegistration {
            if (activeSessionCap != null) {
                return activeSessionCap.toWireRegistration()
            }
            val store = liveStore
            return if (store != null) {
                val availableCalendars = readAvailableCalendars()
                val writableCalendarIds = writableCalendarIdsProvider()
                ConnectorWireRegistration.fromActiveGrants(
                    grants = store.activeGrantsFor(subject),
                    availableCalendarIds = availableCalendars.keys,
                    writableCalendarIds = writableCalendarIds,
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
        var pendingRetry = retryHandoff
        var tokenRetried = false
        var transientFailures = 0
        val fgWakeChannel = Channel<Unit>(Channel.CONFLATED)
        val fgToken = UUID.randomUUID().toString()
        MobileConnectorBackgroundRegistry.registerForegroundReceiver(subject, fgToken) {
            fgWakeChannel.trySend(Unit)
        }
        try {
            checkAccess()
            if (syncedWire == null || syncedWire.grants.isNotEmpty()) {
                onReceiverReady()
            }
            while (true) {
                currentCoroutineContext().ensureActive()
                val holderForCheck = if (temporaryWindow) activeTemporaryHolderToken else null
                val stoppedByState =
                    if (temporaryWindow) {
                        enrollment.deviceId != binding.id ||
                            enrollment.retired ||
                            enrollment.withdrawn ||
                            enrollment.isWithdrawalPendingForHolder(holderForCheck)
                    } else {
                        !enrollment.registered ||
                            enrollment.paused ||
                            enrollment.retired ||
                            enrollment.withdrawn ||
                            enrollment.withdrawalPending
                    }
                if (stoppedByState) return
                if (policyDirty.getAndSet(false) && liveStore != null) {
                    val syncStartedAt = clockWallMs()
                    val nextWire = buildCurrentWire()
                    if (grantDrivenListening && nextWire.grants.isEmpty()) {
                        val onlyNaturalDepletion =
                            isNaturalOnceDepletionWithoutRevocation(
                                store = liveStore,
                                subject = subject,
                                nowWallMs = clockWallMs(),
                                lastConfirmedSyncWallMs = lastConfirmedSyncWallMs,
                            )
                        if (!onlyNaturalDepletion && syncedWire?.grants?.isNotEmpty() == true) {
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
                            lastConfirmedSyncWallMs = syncStartedAt
                            onSyncConfirmed(syncStartedAt)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            lastConfirmedSyncWallMs = null
                            onSyncConfirmed(null)
                            policyDirty.set(true)
                        }
                    }
                }
                val currentSessionEpoch = { (liveStore?.sessionEpochFor(subject) ?: 0L) + enrollment.sessionEpoch }
                val batchSessionEpoch = currentSessionEpoch()
                // Keep later requests observable and revocable while a user reviews the first.
                var acceptedHandoff: HandoffClaimEntry? = null
                check(pendingRetry?.stillCurrent?.invoke() != false)
                val handedOff =
                    if (liveCoordinator == null) {
                        emptyList()
                    } else {
                        MobileConnectorBackgroundRegistry.drainForegroundHandoff(
                            subject = subject,
                            nowWallMs = clockWallMs(),
                            expectedSessionEpoch = batchSessionEpoch,
                            isLeaseCurrent = { req -> liveCoordinator.holdsClaimedLease(subject, req.id, req.lease) },
                            onStaleSessionEpoch = { stale ->
                                liveCoordinator.recordRevokedFence(subject, listOf(stale.id), clockWallMs())
                            },
                            limit = 1,
                            onTaken = { onHandoffDraining(true) },
                            retryTicket = pendingRetry?.ticket,
                            onAccepted = { acceptedHandoff = it },
                        )
                    }
                // A stale retry must never fall through to a fresh POST /pending.
                check(pendingRetry == null || handedOff.isNotEmpty())
                pendingRetry = null
                val started: Long
                val claimedRequests =
                    if (handedOff.isNotEmpty()) {
                        started = clock()
                        handedOff
                    } else {
                        onHandoffDraining(false)
                        if (!allowForegroundClaim()) return
                        // Single-flight claim fencing per subject (#1034); never yield indefinitely to background.
                        if (!MobileConnectorBackgroundRegistry.tryBeginPendingClaim(subject)) {
                            withTimeoutOrNull(150L) { fgWakeChannel.receiveCatching() }
                            continue
                        }
                        try {
                            started = clock()
                            deadline = started + MOBILE_REPLY_MILLIS
                            val claimObservedSec = clockWallMs() / 1_000.0
                            val grantsAtClaim = liveStore?.claimGrants(subject, clockWallMs())
                            client.claimV2(binding).map { it.withClaimedAtIfMissing(claimObservedSec) }.also { batch ->
                                liveCoordinator?.let { coord ->
                                    batch.forEach { request ->
                                        coord.registerClaimedLease(
                                            subject,
                                            request.id,
                                            request.lease,
                                            clockWallMs(),
                                            connectorOperationCapability(request.operation)?.let { grantsAtClaim?.forCapability(it) },
                                        )
                                    }
                                }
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
                    }
                val remainingBatchIds = claimedRequests.mapTo(linkedSetOf()) { it.id }
                try {
                    for (claimed in claimedRequests) {
                        currentCoroutineContext().ensureActive()
                        if (enrollment.paused ||
                            enrollment.retired ||
                            enrollment.withdrawn ||
                            enrollment.isWithdrawalPendingForHolder(holderForCheck)
                        ) {
                            liveCoordinator?.recordRevokedFence(subject, remainingBatchIds, clockWallMs())
                            return
                        }
                        if (shouldSkipForegroundClaimedRequest(liveCoordinator, subject, claimed, clockWallMs())) {
                            remainingBatchIds.remove(claimed.id)
                            continue
                        }
                        val leaseRemaining = (claimed.effectiveDeadlineWallMs() - clockWallMs()).coerceAtLeast(0L)
                        deadline = maxOf(started + MOBILE_REPLY_MILLIS, clock() + leaseRemaining)
                        checkAccess()
                        val task = claimed.toMobileTask()
                        val seen = withContext(Dispatchers.IO) { receipts.previous(binding, task) }
                        if (acceptedHandoff?.readyForReservation(clockWallMs()) == false ||
                            liveCoordinator?.acceptClaim(subject, claimed.id, claimed.lease, clockWallMs()) == false
                        ) {
                            remainingBatchIds.remove(claimed.id)
                            continue
                        }
                        if (seen != null) {
                            client.verifyReceipt(binding, seen)
                            remainingBatchIds.remove(claimed.id)
                            continue
                        }
                        val reservation =
                            receipts.reserve(binding, task) ?: run {
                                remainingBatchIds.remove(claimed.id)
                                continue
                            }
                        var authority: MobileExecutionHandle? = null
                        onOwnedRequestChanged?.invoke(claimed.id, true)
                        try {
                            val useUnifiedV2 =
                                dispatcher != null &&
                                    liveStore != null &&
                                    (liveStore.activeGrantsFor(subject).isNotEmpty() || activeSessionCap != null)
                            if (useUnifiedV2) {
                                val access = account.api.nativeGateway.phoneProfileAccess(profile)
                                check(access.current)

                                fun handleBeforeDeliver(payload: MobileDeviceResultPayload): () -> Unit =
                                    {
                                        checkAccess()
                                        check(!claimed.isExpiredAt(clockWallMs())) { "请求已过期" }
                                        check(liveCoordinator?.isCurrentLease(subject, claimed.id, claimed.lease) != false) {
                                            "请求租约已被更新，旧租约不得回传"
                                        }
                                        val captured = authority
                                        if (payload.status == "succeeded") {
                                            check(
                                                captured != null &&
                                                    dispatcher!!.canDeliverResult(
                                                        context = context,
                                                        handle = captured,
                                                        payload = payload,
                                                        inForeground = inForegroundActive(),
                                                        screenUnlocked = phone.unlocked(),
                                                    ),
                                            ) {
                                                "授权已撤销或权限不足，拒绝回报结果"
                                            }
                                        } else {
                                            check(
                                                !liveCoordinator!!.isRequestRevoked(subject, claimed.id, clockWallMs()) &&
                                                    (captured == null || liveCoordinator.isHandleValid(captured, clockWallMs())),
                                            ) {
                                                "授权已撤销，拒绝回报结果"
                                            }
                                        }
                                    }
                                val liveBindingActive = {
                                    originalProfile.current &&
                                        account.api.reminderOwner(account.storage.key) == account.reminderOwner &&
                                        !enrollment.paused &&
                                        !enrollment.retired &&
                                        !enrollment.withdrawn &&
                                        !enrollment.isWithdrawalPendingForHolder(holderForCheck) &&
                                        currentSessionEpoch() == batchSessionEpoch
                                }
                                val step =
                                    executeUnifiedForegroundV2Request(
                                        context = context,
                                        claimed = claimed,
                                        task = task,
                                        client = client,
                                        binding = binding,
                                        receipts = receipts,
                                        effects = effects,
                                        dispatcher = dispatcher!!,
                                        profile = profile,
                                        access = access,
                                        hasActions = actions != null,
                                        hasCalendar = calendar != null,
                                        hasLocation = location != null,
                                        hasActiveSessionCap = activeSessionCap != null,
                                        explicitForegroundCalendarId = actionScope?.calendar?.id?.toString(),
                                        screenUnlocked = phone.unlocked(),
                                        screenUnlockedProvider = { phone.unlocked() },
                                        inForegroundProvider = inForegroundActive,
                                        liveBindingActive = liveBindingActive,
                                        retainAuthority = { authority = it },
                                        readAuthority = { authority },
                                        checkAccess = ::checkAccess,
                                        checkProfile = { checkProfile() },
                                        verifyRemote = {
                                            checkProfile()
                                            client.verifyActive(binding, task)
                                        },
                                        deliveryForPayload = { payload ->
                                            deliveryFor(binding, claimed, dispatcher, authority, access, payload)
                                        },
                                        beforeDeliverFor = ::handleBeforeDeliver,
                                        confirmForegroundAction = confirmForegroundAction,
                                        confirmForegroundActionChoice = confirmForegroundActionChoice,
                                        actionStatus = { msg -> if (actions != null) actionStatus(msg) else status(null) },
                                        rawStatus = status,
                                        remainingBatchIds = remainingBatchIds,
                                        clockWallMs = clockWallMs,
                                    )
                                when (step) {
                                    ForegroundV2DispatchStep.CONTINUE -> continue
                                    ForegroundV2DispatchStep.RETURN -> return
                                    ForegroundV2DispatchStep.FALLBACK_LEGACY -> Unit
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
                                            "alarms.cancel" ->
                                                if (result.optJSONObject("data")?.optBoolean("cancelled", true) == false) {
                                                    "未找到对应提醒，未取消"
                                                } else {
                                                    "已取消所选应用提醒"
                                                }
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
                                remainingBatchIds.remove(claimed.id)
                            } finally {
                                location?.finish()
                            }
                        } finally {
                            authority?.let { liveCoordinator?.endResultDelivery(it) }
                            onOwnedRequestChanged?.invoke(claimed.id, false)
                            receipts.release(reservation)
                        }
                    }
                } finally {
                    if (handedOff.isNotEmpty()) onHandoffDraining(false)
                    if (remainingBatchIds.isNotEmpty() &&
                        (
                            enrollment.paused ||
                                enrollment.retired ||
                                enrollment.withdrawn ||
                                enrollment.isWithdrawalPendingForHolder(holderForCheck) ||
                                !currentCoroutineContext().isActive
                        )
                    ) {
                        liveCoordinator?.recordRevokedFence(subject, remainingBatchIds, clockWallMs())
                    }
                }
                deadline = Long.MAX_VALUE
                if (handedOff.isEmpty()) withTimeoutOrNull(3000L) { fgWakeChannel.receiveCatching() }
            }
        } finally {
            MobileConnectorBackgroundRegistry.unregisterForegroundReceiver(subject, fgToken)
            fgWakeChannel.close()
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
        "phone_calendar.list_calendars" -> "查看日历列表"
        "phone_calendar.list" -> "查看日历"
        "phone_calendar.find" -> "查找日程"
        "phone_calendar.create" -> "新增日程"
        "phone_calendar.reschedule" -> "修改日程时间"
        "phone_calendar.update" -> "修改日程"
        "phone_calendar.delete" -> "删除日程"
        "reminders.list" -> "查看提醒事项"
        "reminders.create" -> "新增提醒事项"
        "reminders.complete" -> "完成提醒事项"
        "reminders.update" -> "修改提醒事项"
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

internal enum class ForegroundV2DispatchStep {
    CONTINUE,
    RETURN,
    FALLBACK_LEGACY,
}

internal fun shouldSkipForegroundClaimedRequest(
    coordinator: MobileExecutionCoordinator?,
    subject: MobileGrantSubject,
    claimed: MobileClaimedRequest,
    nowWallMs: Long,
): Boolean =
    claimed.isExpiredAt(nowWallMs) ||
        coordinator?.isRequestRevoked(subject, claimed.id, nowWallMs) == true ||
        coordinator?.isCurrentLease(subject, claimed.id, claimed.lease) == false

internal suspend fun executeUnifiedForegroundV2Request(
    context: Context,
    claimed: MobileClaimedRequest,
    task: MobileTask,
    client: MobileConnectorClient,
    binding: MobileBinding,
    receipts: MobileReceiptLog,
    effects: MobileEffectLedger,
    dispatcher: MobileBackgroundRequestDispatcher,
    profile: String,
    access: PhoneProfileAccess,
    hasActions: Boolean,
    hasCalendar: Boolean,
    hasLocation: Boolean,
    hasActiveSessionCap: Boolean,
    explicitForegroundCalendarId: String?,
    screenUnlocked: Boolean,
    liveBindingActive: () -> Boolean,
    retainAuthority: (MobileExecutionHandle) -> Unit,
    readAuthority: () -> MobileExecutionHandle?,
    checkAccess: () -> Unit,
    checkProfile: suspend () -> Unit,
    verifyRemote: suspend () -> Unit,
    deliveryForPayload: (MobileDeviceResultPayload) -> ForegroundResultDelivery?,
    beforeDeliverFor: (MobileDeviceResultPayload) -> () -> Unit,
    confirmForegroundAction: (suspend (MobileClaimedRequest, MobileGrantDecision.RequireConfirmation) -> Boolean)?,
    actionStatus: (String) -> Unit,
    rawStatus: (String?) -> Unit,
    remainingBatchIds: MutableSet<String>,
    clockWallMs: () -> Long,
    screenUnlockedProvider: () -> Boolean = { screenUnlocked },
    inForegroundProvider: () -> Boolean = { true },
    confirmForegroundActionChoice: (
        suspend (MobileClaimedRequest, MobileGrantDecision.RequireConfirmation) -> MobileForegroundActionDecision
    )? = null,
): ForegroundV2DispatchStep {
    check(access.current)
    val outcome =
        dispatcher.executeWithDecision(
            request = claimed,
            screenUnlocked = screenUnlocked,
            inForeground = true,
            retainAuthority = retainAuthority,
            binding = binding,
            effectLedger = effects,
            screenUnlockedProvider = screenUnlockedProvider,
            inForegroundProvider = inForegroundProvider,
            isBindingActive = liveBindingActive,
            explicitForegroundCalendarId = explicitForegroundCalendarId,
            trackPendingDelivery = true,
        )
    when (outcome) {
        is MobileDispatchOutcome.Executed -> {
            checkAccess()
            val recovery = deliveryForPayload(outcome.payload)
            val beforeDeliver = beforeDeliverFor(outcome.payload)
            receipts.deliver(client, binding, claimed, outcome.payload, recovery, beforeDeliver) {
                if (outcome.payload.status == "succeeded") checkProfile()
                checkAccess()
            }
            val shouldSettleEffect =
                dispatcher.isMutatingOperation(claimed.operation) &&
                    (
                        outcome.payload.status == "succeeded" ||
                            (outcome.payload.status == "failed" && outcome.resultOversized)
                    )
            if (shouldSettleEffect) {
                withContext(Dispatchers.IO) { effects.settle(binding.effectKey(profile, task)) }
            }
            val notice = describeV2Notice(claimed.operation, outcome.payload)
            if (hasActions) actionStatus(notice) else rawStatus(null)
            if (effects.unconfirmed != null) return ForegroundV2DispatchStep.RETURN
            remainingBatchIds.remove(claimed.id)
            return ForegroundV2DispatchStep.CONTINUE
        }
        is MobileDispatchOutcome.CommittedButRevoked -> {
            if (hasActions) actionStatus("本机操作已完成，但随后因停止或撤权未向服务器回报")
            if (effects.unconfirmed != null) return ForegroundV2DispatchStep.RETURN
            remainingBatchIds.remove(claimed.id)
            return ForegroundV2DispatchStep.CONTINUE
        }
        MobileDispatchOutcome.Revoked -> {
            if (hasActions) actionStatus("授权已撤销，已停止执行且未回报结果")
            remainingBatchIds.remove(claimed.id)
            return ForegroundV2DispatchStep.CONTINUE
        }
        MobileDispatchOutcome.Expired -> {
            if (hasActions) actionStatus("申请已超过有效时间，未执行")
            remainingBatchIds.remove(claimed.id)
            return ForegroundV2DispatchStep.CONTINUE
        }
        is MobileDispatchOutcome.Denied -> {
            checkAccess()
            receipts.deliver(
                client,
                binding,
                claimed,
                outcome.payload,
                beforeDeliver = beforeDeliverFor(outcome.payload),
            ) { checkAccess() }
            if (hasActions) actionStatus(outcome.payload.error ?: "已拒绝")
            remainingBatchIds.remove(claimed.id)
            return ForegroundV2DispatchStep.CONTINUE
        }
        is MobileDispatchOutcome.NeedsConfirmation -> {
            val legacyHandlesOp =
                legacyForegroundHandlesOperation(
                    hasActions = hasActions,
                    hasCalendar = hasCalendar,
                    hasLocation = hasLocation,
                    operation = claimed.operation,
                    hasConfirmForegroundAction = confirmForegroundActionChoice != null || confirmForegroundAction != null,
                    hasActiveSessionCap = hasActiveSessionCap || outcome.confirmedPlan?.expectedSessionCapGeneration != null,
                )
            if (legacyHandlesOp) return ForegroundV2DispatchStep.FALLBACK_LEGACY
            val activeLocale = AppLocaleManager(context.applicationContext).effectiveLocale.value
            val localizedRes = context.forHermesLocale(activeLocale).resources
            val enriched =
                dispatcher.enrichConfirmationReview(
                    request = claimed,
                    decision = outcome.decision,
                    confirmedPlan = outcome.confirmedPlan,
                    locale = activeLocale,
                    resources = localizedRes,
                )
            val missingPreview =
                when (claimed.operation.trim().lowercase()) {
                    "calendar.create" -> "无法生成日程确认预览，未执行"
                    "alarms.list", "alarms.cancel" -> REMINDER_CHECK_UNAVAILABLE
                    else -> null
                }
            if (enriched.review == null && missingPreview != null) {
                val refusedPayload = MobileDeviceResultPayload(status = "unavailable", error = missingPreview)
                checkAccess()
                receipts.deliver(
                    client,
                    binding,
                    claimed,
                    refusedPayload,
                    beforeDeliver = beforeDeliverFor(refusedPayload),
                ) { checkAccess() }
                if (hasActions) actionStatus(missingPreview)
                remainingBatchIds.remove(claimed.id)
                return ForegroundV2DispatchStep.CONTINUE
            }
            val remainingMs = claimed.effectiveDeadlineWallMs() - clockWallMs()
            if (remainingMs <= 0L) {
                if (hasActions) actionStatus("申请已超过有效时间，未执行")
                remainingBatchIds.remove(claimed.id)
                return ForegroundV2DispatchStep.CONTINUE
            }
            val choice =
                when {
                    confirmForegroundActionChoice != null ->
                        withTimeoutOrNull(remainingMs) {
                            confirmForegroundActionChoice.invoke(claimed, enriched)
                        }
                    confirmForegroundAction != null ->
                        withTimeoutOrNull(remainingMs) {
                            MobileForegroundActionDecision(
                                approved = confirmForegroundAction.invoke(claimed, enriched) == true,
                                selectedCalendarId = enriched.review?.preselectedCalendarId,
                            )
                        }
                    else -> MobileForegroundActionDecision(approved = false)
                }
            if (choice == null || claimed.isExpiredAt(clockWallMs())) {
                if (hasActions) actionStatus("申请已超过有效时间，未执行")
                remainingBatchIds.remove(claimed.id)
                return ForegroundV2DispatchStep.CONTINUE
            }
            val approved = choice.approved
            var finalPlan = outcome.confirmedPlan
            if (approved &&
                claimed.operation.trim().lowercase() == "calendar.create" &&
                finalPlan != null &&
                finalPlan.candidateCalendarTargets.isNotEmpty()
            ) {
                val chosenId = choice.selectedCalendarId ?: finalPlan.confirmedCalendarId
                val chosenTarget = finalPlan.candidateCalendarTargets.firstOrNull { it.id == chosenId }
                if (chosenTarget == null) {
                    val refusedPayload = MobileDeviceResultPayload(status = "unavailable", error = "未选择目标日历，未执行")
                    checkAccess()
                    receipts.deliver(
                        client,
                        binding,
                        claimed,
                        refusedPayload,
                        beforeDeliver = beforeDeliverFor(refusedPayload),
                    ) { checkAccess() }
                    if (hasActions) actionStatus("未选择目标日历，未执行")
                    remainingBatchIds.remove(claimed.id)
                    return ForegroundV2DispatchStep.CONTINUE
                }
                finalPlan =
                    finalPlan.copy(
                        confirmedCalendarId = chosenTarget.id,
                        confirmedCalendarFingerprint = chosenTarget.fingerprint,
                        confirmedCalendarTarget = chosenTarget,
                    )
            }
            if (approved) {
                try {
                    verifyRemote()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (remoteFailure: Exception) {
                    val cancelledRemotely =
                        remoteFailure is IllegalArgumentException ||
                            remoteFailure is IllegalStateException ||
                            (remoteFailure is ApiException && remoteFailure.httpCode in setOf(404, 409)) ||
                            (remoteFailure is MobileConnectorProtocolException && remoteFailure.httpCode in setOf(404, 409))
                    if (!cancelledRemotely) throw remoteFailure
                    if (hasActions) actionStatus("申请已在服务端取消或过期，未执行")
                    remainingBatchIds.remove(claimed.id)
                    return ForegroundV2DispatchStep.CONTINUE
                }
            }
            val confirmedOutcome =
                if (approved) {
                    dispatcher.executeConfirmedForegroundOutcome(
                        request = claimed,
                        accessRequest = outcome.accessRequest,
                        grant = outcome.decision.grant,
                        retainAuthority = retainAuthority,
                        binding = binding,
                        effectLedger = effects,
                        screenUnlockedProvider = screenUnlockedProvider,
                        inForegroundProvider = inForegroundProvider,
                        confirmedPlan = finalPlan,
                        isBindingActive = liveBindingActive,
                        expectedSubjectGeneration = outcome.expectedSubjectGeneration,
                        expectedCapabilityGeneration = outcome.expectedCapabilityGeneration,
                        trackPendingDelivery = true,
                    )
                } else {
                    MobileDispatchOutcome.Executed(
                        MobileDeviceResultPayload(
                            status = "unavailable",
                            error = "用户未允许本次操作",
                        ),
                    )
                }
            val (payload, resultOversized) =
                when (confirmedOutcome) {
                    is MobileDispatchOutcome.Executed -> confirmedOutcome.payload to confirmedOutcome.resultOversized
                    is MobileDispatchOutcome.Denied -> confirmedOutcome.payload to false
                    is MobileDispatchOutcome.CommittedButRevoked -> {
                        if (hasActions) actionStatus("本机操作已完成，但随后因停止或撤权未向服务器回报")
                        if (effects.unconfirmed != null) return ForegroundV2DispatchStep.RETURN
                        remainingBatchIds.remove(claimed.id)
                        return ForegroundV2DispatchStep.CONTINUE
                    }
                    MobileDispatchOutcome.Revoked -> {
                        if (hasActions) actionStatus("授权已撤销，已停止执行且未回报结果")
                        remainingBatchIds.remove(claimed.id)
                        return ForegroundV2DispatchStep.CONTINUE
                    }
                    MobileDispatchOutcome.Expired -> {
                        if (hasActions) actionStatus("申请已超过有效时间，未执行")
                        remainingBatchIds.remove(claimed.id)
                        return ForegroundV2DispatchStep.CONTINUE
                    }
                    is MobileDispatchOutcome.NeedsConfirmation -> {
                        remainingBatchIds.remove(claimed.id)
                        return ForegroundV2DispatchStep.CONTINUE
                    }
                }
            checkAccess()
            val recovery = deliveryForPayload(payload)
            val beforeDeliver = beforeDeliverFor(payload)
            receipts.deliver(client, binding, claimed, payload, recovery, beforeDeliver) {
                if (payload.status == "succeeded") checkProfile()
                checkAccess()
            }
            val shouldSettleEffect =
                dispatcher.isMutatingOperation(claimed.operation) &&
                    (payload.status == "succeeded" || (payload.status == "failed" && resultOversized))
            if (shouldSettleEffect) {
                withContext(Dispatchers.IO) { effects.settle(binding.effectKey(profile, task)) }
            }
            if (hasActions) {
                actionStatus(
                    if (payload.status == "succeeded") {
                        if (claimed.operation.trim().lowercase() == "alarms.cancel" &&
                            (payload.data as? JSONObject)?.optBoolean("cancelled", true) == false
                        ) {
                            "未找到对应提醒，未取消"
                        } else {
                            "已确认并执行：${describeMobileOperation(claimed.operation)}"
                        }
                    } else {
                        payload.error ?: "本次未执行"
                    },
                )
            }
            if (effects.unconfirmed != null) return ForegroundV2DispatchStep.RETURN
            remainingBatchIds.remove(claimed.id)
            return ForegroundV2DispatchStep.CONTINUE
        }
    }
}

internal fun legacyForegroundHandlesOperation(
    hasActions: Boolean,
    hasCalendar: Boolean,
    hasLocation: Boolean,
    operation: String,
    hasConfirmForegroundAction: Boolean = false,
    hasActiveSessionCap: Boolean = false,
): Boolean =
    if (hasConfirmForegroundAction || hasActiveSessionCap) {
        false
    } else if (hasActions) {
        operation in setOf("calendar.create", "alarms.list", "alarms.create", "alarms.cancel", "timers.start")
    } else {
        (operation == "calendar.events" && hasCalendar) ||
            (operation == "location.current" && hasLocation)
    }

internal fun describeV2Notice(
    operation: String,
    payload: MobileDeviceResultPayload,
): String {
    if (payload.status != "succeeded") return payload.error ?: "本次未执行"
    if (operation.trim().lowercase() == "alarms.cancel" &&
        (payload.data as? JSONObject)?.optBoolean("cancelled", true) == false
    ) {
        return "未找到对应提醒，未取消"
    }
    return "已按授权自动执行：${describeMobileOperation(operation)}"
}

internal interface MobileAlarmRequestHandler {
    fun permitted(): Boolean

    fun scheduleRefusal(): ReminderRefusal? = if (permitted()) null else ReminderRefusal.PERMISSION

    fun listAlarms(): JSONObject

    fun listAlarms(verify: () -> Unit): JSONObject {
        verify()
        return listAlarms()
    }

    fun createAlarm(action: MobileAction.Alarm): JSONObject

    fun createAlarm(
        action: MobileAction.Alarm,
        verify: () -> Unit,
    ): JSONObject {
        verify()
        return createAlarm(action)
    }

    fun startTimer(action: MobileAction.Timer): JSONObject

    fun startTimer(
        action: MobileAction.Timer,
        verify: () -> Unit,
    ): JSONObject {
        verify()
        return startTimer(action)
    }

    fun cancelAlarm(id: String): JSONObject

    fun cancelAlarm(
        id: String,
        verify: () -> Unit,
    ): JSONObject {
        verify()
        return cancelAlarm(id)
    }
}

internal class AndroidMobileAlarmRequestHandler(
    context: Context,
    private val subject: MobileGrantSubject,
) : MobileAlarmRequestHandler {
    private val reminders = MobileReminders(context.applicationContext)
    private val owner = mobileReminderOwner(subject.accountIdentity, subject.botProfile)

    override fun permitted(): Boolean = reminders.permitted()

    override fun scheduleRefusal(): ReminderRefusal? = reminders.scheduleRefusal()

    override fun listAlarms(): JSONObject = listAlarms {}

    override fun listAlarms(verify: () -> Unit): JSONObject {
        verify()
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val rows = reminders.current(owner)
        verify()
        return JSONObject().put("alarms", JSONArray(rows.map { it.result(now, elapsed) }))
    }

    override fun createAlarm(action: MobileAction.Alarm): JSONObject = createAlarm(action) {}

    override fun createAlarm(
        action: MobileAction.Alarm,
        verify: () -> Unit,
    ): JSONObject = reminders.schedule(owner, subject.botProfile, action, verify)

    override fun startTimer(action: MobileAction.Timer): JSONObject = startTimer(action) {}

    override fun startTimer(
        action: MobileAction.Timer,
        verify: () -> Unit,
    ): JSONObject = reminders.schedule(owner, subject.botProfile, action, verify)

    override fun cancelAlarm(id: String): JSONObject = cancelAlarm(id) {}

    override fun cancelAlarm(
        id: String,
        verify: () -> Unit,
    ): JSONObject {
        val cancelled = reminders.cancel(owner, id, verify)
        return JSONObject().put("id", id).put("cancelled", cancelled)
    }
}

internal open class PreWriteRefusalException(
    message: String,
) : RuntimeException(message)

internal data class MobileForegroundActionDecision(
    val approved: Boolean,
    val selectedCalendarId: String? = null,
)

internal data class MobileConfirmedExecutionPlan(
    val confirmedNowMs: Long,
    val parsedAlarm: MobileAction.Alarm? = null,
    val parsedTimer: MobileAction.Timer? = null,
    val confirmedCalendarId: String? = null,
    val confirmedCalendarFingerprint: String? = null,
    val expectedSessionCapGeneration: Long? = null,
    val confirmedHealthMetrics: Set<String>? = null,
    val confirmedCalendarTarget: MobileCalendarTargetOption? = null,
    val candidateCalendarTargets: List<MobileCalendarTargetOption> = emptyList(),
    val parsedCalendarCreate: ParsedCalendarCreateFields? = null,
)

internal sealed interface MobileDispatchOutcome {
    data class Executed(
        val payload: MobileDeviceResultPayload,
        val resultOversized: Boolean = false,
    ) : MobileDispatchOutcome

    data class CommittedButRevoked(
        val payload: MobileDeviceResultPayload,
    ) : MobileDispatchOutcome

    data object Revoked : MobileDispatchOutcome

    data object Expired : MobileDispatchOutcome

    data class NeedsConfirmation(
        val decision: MobileGrantDecision.RequireConfirmation,
        val accessRequest: MobileActionAccessRequest,
        val confirmedPlan: MobileConfirmedExecutionPlan? = null,
        val expectedSubjectGeneration: Long? = null,
        val expectedCapabilityGeneration: Long? = null,
    ) : MobileDispatchOutcome

    data class Denied(
        val payload: MobileDeviceResultPayload,
    ) : MobileDispatchOutcome
}

internal fun parseWireLocationPrecision(arguments: JSONObject): LocationScopePrecision? {
    if (!arguments.has("precision") || arguments.isNull("precision")) return null
    val raw =
        (arguments.opt("precision") as? String)?.trim()?.lowercase()
            ?: throw IllegalArgumentException("precision must be a string")
    return when (raw) {
        "" -> null
        "precise", "fine", "exact" -> LocationScopePrecision.PRECISE
        "city", "approximate", "coarse" -> LocationScopePrecision.APPROXIMATE
        else -> throw IllegalArgumentException("Unsupported location precision: $raw")
    }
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
    private val clockElapsedMs: (() -> Long)? = null,
    private val zoneProvider: () -> ZoneId = ZoneId::systemDefault,
    private val calendarFingerprintProvider: (String) -> String? = { null },
) {
    private fun resolveCalendarFingerprint(info: MobileCalendarInfo): String = mobileCalendarIdentityFingerprint(info)

    private fun effectiveAllowedCalendarIds(dataScope: MobileDataScope): Set<String> {
        val registered = availableCalendarIds()
        return when {
            dataScope.allCalendars -> dataScope.calendarIds + registered
            registered.isNotEmpty() -> dataScope.calendarIds.intersect(registered)
            else -> dataScope.calendarIds
        }
    }

    private fun MobileGrantDecision.RequireConfirmation.withAlarmAmbiguity(
        parsed: ParsedScopedAction?,
    ): MobileGrantDecision.RequireConfirmation {
        val ambiguity = parsed?.substantiveAmbiguity
        if (parsed?.action !is MobileScopedAction.AlarmCreate || ambiguity.isNullOrBlank() || ambiguity in detail) return this
        return copy(detail = "$detail\n$ambiguity")
    }

    fun enrichConfirmationReview(
        request: MobileClaimedRequest,
        decision: MobileGrantDecision.RequireConfirmation,
        zone: ZoneId = zoneProvider(),
        confirmedPlan: MobileConfirmedExecutionPlan? = null,
        locale: HermesLocale = HermesLocale.ZH_CN,
        resources: Resources,
    ): MobileGrantDecision.RequireConfirmation {
        if (decision.review != null) return decision
        val opName = request.operation.trim().lowercase()
        val scopedAction: MobileScopedAction =
            when {
                opName == "calendar.create" -> {
                    val fields =
                        confirmedPlan?.parsedCalendarCreate
                            ?: runCatching { parseCalendarCreateArguments(request.arguments) }.getOrNull()
                            ?: return decision
                    MobileScopedAction.CalendarCreate(
                        event =
                            MobileAction.Event(
                                title = fields.title,
                                start = fields.start,
                                end = fields.end,
                                notes = fields.notes,
                                calendarId = fields.requestedCalendarId,
                            ),
                        requestedFields =
                            request.arguments
                                .keys()
                                .asSequence()
                                .toSet(),
                    )
                }
                opName == "alarms.create" && confirmedPlan?.parsedAlarm != null ->
                    MobileScopedAction.AlarmCreate(confirmedPlan.parsedAlarm)
                opName == "timers.start" && confirmedPlan?.parsedTimer != null ->
                    MobileScopedAction.TimerStart(confirmedPlan.parsedTimer)
                else ->
                    request
                        .toMobileTask()
                        .parseScopedAction(Instant.ofEpochMilli(confirmedPlan?.confirmedNowMs ?: clockWallMs()), zone)
                        ?.action ?: return decision
            }
        var existingWeekdays: List<String> = emptyList()
        val existingSummary =
            when (scopedAction) {
                is MobileScopedAction.CalendarCreate -> {
                    val chosen = confirmedPlan?.confirmedCalendarTarget
                    val candidates = confirmedPlan?.candidateCalendarTargets.orEmpty()
                    when {
                        chosen != null ->
                            "目标日历 · ${chosen.displayLabel}\n同步说明 · ${chosen.syncConsequence}" +
                                if (candidates.size > 1) "\n（可在下方切换到其他已授权可写日历）" else ""
                        candidates.size > 1 ->
                            "目标日历 · 请在下方选择要写入的日历（共 ${candidates.size} 个可写日历）"
                        else -> null
                    }
                }
                is MobileScopedAction.ReminderUpdate -> remindersExecutor.findItemSummary(scopedAction.id)
                is MobileScopedAction.ReminderComplete -> remindersExecutor.findItemSummary(scopedAction.id)
                is MobileScopedAction.ContactsSearch ->
                    formatContactSearchSummary(
                        limit = scopedAction.limit,
                        requestedFields = scopedAction.fields,
                        locale = locale,
                        resources = resources,
                        grantFields = decision.grant?.dataScope?.contactFields,
                    )
                is MobileScopedAction.HealthSummary -> {
                    val pinned = confirmedPlan?.confirmedHealthMetrics
                    if (pinned != null) {
                        formatHealthMetricsSummary(pinned, locale, resources)
                    } else {
                        val allowedMetrics =
                            decision.grant
                                ?.dataScope
                                ?.healthReadMetrics
                                .orEmpty()
                        formatHealthMetricsSummary(
                            metrics =
                                resolveEffectiveHealthSummaryMetrics(
                                    requestedMetrics = scopedAction.metrics,
                                    allowedReadMetrics = allowedMetrics,
                                ),
                            locale = locale,
                            resources = resources,
                        )
                    }
                }
                MobileScopedAction.AlarmsList, is MobileScopedAction.AlarmCancel -> {
                    val rows =
                        try {
                            alarmHandler?.listAlarms()?.optJSONArray("alarms") ?: return decision
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            // An unreadable list is neither empty nor safe to confirm by id alone.
                            return decision
                        }
                    if (scopedAction is MobileScopedAction.AlarmCancel) {
                        val matched =
                            (0 until rows.length())
                                .mapNotNull { rows.optJSONObject(it) }
                                .firstOrNull { it.optString("id") == scopedAction.id }
                                ?: return decision
                        existingWeekdays =
                            matched
                                .optJSONArray("weekdays")
                                ?.let { arr -> List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() } }
                                .orEmpty()
                        formatAlarmReviewSummaryZh(matched, zone)
                    } else if (rows.length() == 0) {
                        "暂无活动提醒"
                    } else {
                        (0 until rows.length())
                            .mapNotNull { rows.optJSONObject(it) }
                            .joinToString("\n") { formatAlarmReviewSummaryZh(it, zone) }
                    }
                }
                else -> null
            }
        // A local alarm's explanation and displayed offset must use the same zone as the pinned instant.
        val baseReview =
            scopedAction.review(
                zone = confirmedPlan?.parsedAlarm?.zoneId?.let(ZoneId::of) ?: zone,
                deadline = request.effectiveDeadlineWallMs(),
                reason = decision.reason,
                reasonDetail = decision.detail,
                existing = existingSummary,
                existingWeekdays = existingWeekdays,
                locale = locale,
                resources = resources,
            )
        val review =
            if (scopedAction is MobileScopedAction.CalendarCreate && confirmedPlan != null) {
                val withoutTarget =
                    scopedAction.review(
                        zone = zone,
                        deadline = request.effectiveDeadlineWallMs(),
                        reason = decision.reason,
                        reasonDetail = decision.detail,
                        existing = null,
                        locale = locale,
                        resources = resources,
                    )
                MobileActionReview(
                    title = baseReview.title,
                    details = baseReview.details,
                    deadline = baseReview.deadline,
                    reason = baseReview.reason,
                    calendarTargets = confirmedPlan.candidateCalendarTargets,
                    preselectedCalendarId = confirmedPlan.confirmedCalendarId,
                    baseDetailsWithoutTarget = withoutTarget.details,
                )
            } else {
                baseReview
            }
        return decision.copy(review = review)
    }

    fun asBackgroundTransport(
        client: MobileConnectorClient,
        binding: MobileBinding,
        deviceName: String = "Hermes Android",
        receipts: MobileReceiptLog? = null,
        effectLedger: MobileEffectLedger? = null,
        phoneLock: PhoneLock? = null,
        isBindingActive: () -> Boolean = { true },
        context: Context? = null,
        sessionEpochProvider: () -> Long = { store.sessionEpochFor(subject) },
    ): ConnectorBackgroundTransport =
        client.asBackgroundTransportWithEpoch(binding, deviceName) submit@{ request, screenUnlocked, expectedSessionEpoch ->
            val startSessionEpoch = expectedSessionEpoch ?: sessionEpochProvider()
            val epochAwareActive = { isBindingActive() && sessionEpochProvider() == startSessionEpoch }
            val task = request.toMobileTask()
            val reservation = receipts?.reserve(binding, task)
            if (receipts != null && reservation == null) return@submit ConnectorBackgroundExecResult.SkippedIneligible
            var authority: MobileExecutionHandle? = null
            try {
                val outcome =
                    executeWithDecision(
                        request = request,
                        screenUnlocked = screenUnlocked,
                        inForeground = false,
                        retainAuthority = { authority = it },
                        binding = binding,
                        effectLedger = effectLedger,
                        screenUnlockedProvider = { phoneLock?.unlocked() ?: screenUnlocked },
                        isBindingActive = epochAwareActive,
                        trackPendingDelivery = true,
                    )
                val (payload, resultOversized) =
                    when (outcome) {
                        is MobileDispatchOutcome.Executed -> outcome.payload to outcome.resultOversized
                        is MobileDispatchOutcome.Denied -> outcome.payload to false
                        is MobileDispatchOutcome.CommittedButRevoked -> return@submit ConnectorBackgroundExecResult.SkippedRevoked
                        MobileDispatchOutcome.Revoked -> return@submit ConnectorBackgroundExecResult.SkippedRevoked
                        MobileDispatchOutcome.Expired -> return@submit ConnectorBackgroundExecResult.SkippedIneligible
                        is MobileDispatchOutcome.NeedsConfirmation -> {
                            coordinator.recordStandalone(
                                request = outcome.accessRequest,
                                grantId = outcome.decision.grant?.grantId,
                                autonomous = true,
                                scopeSummary = request.operation.trim().lowercase(),
                                status = MobileExecutionStatus.DENIED,
                                error = outcome.decision.detail,
                            )
                            MobileDeviceResultPayload(status = "unavailable", error = outcome.decision.detail) to false
                        }
                    }
                val beforeDeliver: () -> Unit = {
                    check(epochAwareActive()) { "后台连接绑定已失效" }
                    check(!store.isRetired(subject)) { "原 Bot 的授权已停用" }
                    check(!request.isExpiredAt(clockWallMs())) { "请求已过期" }
                    check(coordinator.isCurrentLease(subject, request.id, request.lease)) { "请求租约已被更新，旧租约不得回传" }
                    val captured = authority
                    if (captured != null) {
                        val liveGrant = captured.grantId?.let { store.grantById(subject, it) }
                        val liveUnlocked = phoneLock?.unlocked() ?: screenUnlocked
                        check(liveGrant == null || (liveGrant.allowBackground && (liveUnlocked || liveGrant.allowScreenLocked))) {
                            "当前授权不允许在后台或锁屏状态下回报"
                        }
                        check(coordinator.isHandleValid(captured, clockWallMs())) { "授权已撤销" }
                        if (payload.status == "succeeded" && context != null) {
                            check(canDeliverResult(context, captured, payload)) { "授权已撤销或权限不足" }
                        }
                    } else {
                        check(!coordinator.isRequestRevoked(subject, request.id, clockWallMs())) { "请求已撤销" }
                    }
                }
                try {
                    if (receipts != null) {
                        receipts.deliver(client, binding, request, payload, beforeDeliver = beforeDeliver) {
                            beforeDeliver()
                        }
                    } else {
                        beforeDeliver()
                        payload.validateSizeLimit()
                        client.completeV2(binding, request, payload, beforeDeliver = beforeDeliver)
                    }
                } catch (aborted: NativeWriteGuardAbortedException) {
                    return@submit if (request.isExpiredAt(clockWallMs())) {
                        ConnectorBackgroundExecResult.SkippedIneligible
                    } else {
                        ConnectorBackgroundExecResult.SkippedRevoked
                    }
                } catch (state: IllegalStateException) {
                    val revokedOrExpired =
                        !epochAwareActive() ||
                            store.isRetired(subject) ||
                            request.isExpiredAt(clockWallMs()) ||
                            (authority != null && !coordinator.isHandleValid(authority!!, clockWallMs())) ||
                            coordinator.isRequestRevoked(subject, request.id, clockWallMs())
                    if (!revokedOrExpired) throw state
                    return@submit if (request.isExpiredAt(clockWallMs())) {
                        ConnectorBackgroundExecResult.SkippedIneligible
                    } else {
                        ConnectorBackgroundExecResult.SkippedRevoked
                    }
                }
                val shouldSettleEffect =
                    effectLedger != null &&
                        isMutatingOperation(request.operation) &&
                        (payload.status == "succeeded" || (payload.status == "failed" && resultOversized))
                if (shouldSettleEffect) {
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
                authority?.let(coordinator::endResultDelivery)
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
            is MobileDispatchOutcome.CommittedButRevoked -> outcome.payload
            MobileDispatchOutcome.Revoked ->
                MobileDeviceResultPayload(status = "unavailable", error = "授权已撤销，结果已丢弃")
            MobileDispatchOutcome.Expired ->
                MobileDeviceResultPayload(status = "unavailable", error = "申请已超过有效时间，未执行")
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
        inForeground: Boolean = true,
        screenUnlocked: Boolean = true,
    ): Boolean {
        if (subject != handle.subject || !coordinator.isHandleValid(handle, clockWallMs())) return false
        val access = handle.originalRequest
        val handleGrant = handle.grantId?.let { store.grantById(subject, it) }
        val liveCap = store.activeSessionScopeCap(subject)
        val capAllowsBg = liveCap == null || liveCap.allowBackground
        if (access.inForeground) {
            if (!inForeground && !(capAllowsBg && handleGrant?.allowBackground == true)) return false
            if (!screenUnlocked && !(capAllowsBg && handleGrant?.allowScreenLocked == true)) return false
        } else if (handleGrant != null && (!handleGrant.allowBackground || (!screenUnlocked && !handleGrant.allowScreenLocked))) {
            return false
        }
        return when {
            access.actionName.startsWith("alarms.") && access.actionName != "alarms.create" -> alarmHandler != null
            access.actionName == "alarms.create" || access.actionName == "timers.start" -> alarmHandler?.permitted() == true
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
            handle.capability == MobileCapability.HEALTH -> {
                val metrics = handle.resolvedHealthMetrics ?: access.requestedHealthMetrics
                if (metrics.isEmpty()) return false
                val liveGrant = handle.grantId?.let { store.grantById(subject, it) }
                if (liveGrant != null) {
                    val allowedMetrics =
                        if (handle.operation == MobileOperationType.READ) {
                            liveGrant.dataScope.healthReadMetrics
                        } else {
                            liveGrant.dataScope.healthWriteMetrics
                        }
                    if (!metrics.all { it in allowedMetrics }) return false
                }
                val candidates =
                    if (handle.operation == MobileOperationType.READ) {
                        buildSet {
                            addAll(HealthConnectPermissionCatalog.requiredReadPermissions(metrics))
                            if (!access.inForeground) add(HealthConnectPermissionCatalog.backgroundReadPermission)
                            if (handle.usedHealthHistory) add(HealthConnectPermissionCatalog.historyReadPermission)
                        }
                    } else {
                        HealthConnectPermissionCatalog.requiredWritePermissions(metrics)
                    }
                val grantedSet =
                    candidates.filterTo(hashSetOf()) { permission ->
                        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
                    }
                if (handle.operation == MobileOperationType.READ) {
                    HealthConnectPermissionCatalog
                        .missingReadPermissions(
                            metrics = metrics,
                            grantedPermissions = grantedSet,
                            inBackground = !access.inForeground,
                            requireHistory = handle.usedHealthHistory,
                        ).isEmpty()
                } else {
                    HealthConnectPermissionCatalog.missingWritePermissions(metrics, grantedSet).isEmpty()
                }
            }
            else -> false
        }
    }

    private fun isOsPermittedFor(
        opName: String,
        capability: MobileCapability,
        opType: MobileOperationType,
    ): Boolean =
        when {
            opName in setOf("alarms.create", "timers.start") -> alarmHandler?.permitted() == true
            opName in setOf("alarms.list", "alarms.cancel") -> alarmHandler != null
            capability == MobileCapability.CALENDAR ->
                if (opType == MobileOperationType.READ) calendarReadPermitted() else calendarWritePermitted()
            capability == MobileCapability.REMINDERS -> true
            capability == MobileCapability.CONTACTS -> contactsReadPermitted()
            capability == MobileCapability.HEALTH ->
                healthExecutor.availability() == HealthConnectAvailability.Available
            capability == MobileCapability.LOCATION -> locationSource.permission() != null
            else -> false
        }

    suspend fun executeWithDecision(
        request: MobileClaimedRequest,
        screenUnlocked: Boolean,
        inForeground: Boolean = false,
        retainAuthority: (MobileExecutionHandle) -> Unit = {},
        binding: MobileBinding? = null,
        effectLedger: MobileEffectLedger? = null,
        screenUnlockedProvider: () -> Boolean = { screenUnlocked },
        inForegroundProvider: () -> Boolean = { inForeground },
        isBindingActive: () -> Boolean = { true },
        explicitForegroundCalendarId: String? = null,
        trackPendingDelivery: Boolean = false,
    ): MobileDispatchOutcome {
        val opName = request.operation.trim().lowercase()
        val mapping =
            operationMapping(opName)
                ?: return MobileDispatchOutcome.Denied(
                    MobileDeviceResultPayload(status = "unavailable", error = "不支持的操作：$opName"),
                )
        val (capability, opType) = mapping
        val nowMs = clockWallMs()
        val osPermitted = isOsPermittedFor(opName, capability, opType)
        val built =
            try {
                buildAccessRequest(
                    request = request,
                    capability = capability,
                    opType = opType,
                    inForeground = inForeground,
                    screenUnlocked = screenUnlocked,
                    osPermitted = osPermitted,
                    nowWallMs = nowMs,
                )
            } catch (badArg: IllegalArgumentException) {
                return MobileDispatchOutcome.Denied(
                    MobileDeviceResultPayload(status = "unavailable", error = badArg.message ?: "无效参数"),
                )
            }
        val accessRequest = built.accessRequest
        val parsedScoped = built.parsedScoped
        coordinator.registerLeaseIfAbsent(subject, request.id, request.lease)
        if (!coordinator.acceptClaim(subject, request.id, request.lease, nowMs)) {
            return MobileDispatchOutcome.Revoked
        }
        if (request.isExpiredAt(nowMs)) {
            coordinator.recordStandalone(
                request = accessRequest,
                grantId = null,
                autonomous = !inForeground,
                scopeSummary = opName,
                status = MobileExecutionStatus.TIMED_OUT,
                error = "申请已超过有效时间，未执行",
            )
            return MobileDispatchOutcome.Expired
        }
        val parsedCalendarCreate =
            if (opName == "calendar.create") {
                try {
                    parseCalendarCreateArguments(request.arguments)
                } catch (bad: IllegalArgumentException) {
                    val msg = bad.message ?: "无效的日程参数"
                    coordinator.recordStandalone(
                        request = accessRequest,
                        grantId = null,
                        autonomous = !inForeground,
                        scopeSummary = opName,
                        status = MobileExecutionStatus.FAILED,
                        error = msg,
                    )
                    return MobileDispatchOutcome.Executed(MobileDeviceResultPayload(status = "failed", error = msg))
                }
            } else {
                null
            }
        val activeCap = store.activeSessionScopeCap(subject)
        if (activeCap != null) {
            fun denyCap(reason: String): MobileDispatchOutcome.Denied {
                coordinator.recordStandalone(
                    request = accessRequest,
                    grantId = null,
                    autonomous = !inForeground,
                    scopeSummary = opName,
                    status = MobileExecutionStatus.DENIED,
                    error = reason,
                )
                return MobileDispatchOutcome.Denied(MobileDeviceResultPayload(status = "unavailable", error = reason))
            }
            if (isCapabilityExplicitlyDenied(store, subject, capability, nowMs)) {
                return denyCap("已明确拒绝此 Bot 的「${capability.label}」权限，未执行")
            }
            if (opName !in activeCap.allowedOperations) {
                return denyCap("当前会话仅限已选范围，未执行此操作")
            }
            if (!inForeground && !activeCap.allowBackground) {
                return denyCap("当前会话仅限前台逐次确认")
            }
            val singleCapCalId = activeCap.allowedCalendarIds.singleOrNull()
            if (opName.startsWith("calendar.")) {
                val rawCalId =
                    request.arguments
                        .optString("calendar_id")
                        .trim()
                        .takeIf { request.arguments.has("calendar_id") && !request.arguments.isNull("calendar_id") && it.isNotEmpty() }
                val resolvedCalId =
                    if (rawCalId != null && rawCalId == activeCap.calendarAlias && singleCapCalId != null) {
                        singleCapCalId
                    } else {
                        rawCalId
                    }
                if (resolvedCalId != null && resolvedCalId !in activeCap.allowedCalendarIds) {
                    return denyCap("请求的目标日历不在本次选定范围内，未执行")
                }
                request.arguments.optJSONArray("calendar_ids")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val rawEntry = (arr.opt(i) as? String)?.trim().orEmpty()
                        if (rawEntry.isEmpty()) continue
                        val resolvedEntry =
                            if (rawEntry == activeCap.calendarAlias && singleCapCalId != null) singleCapCalId else rawEntry
                        if (resolvedEntry !in activeCap.allowedCalendarIds) {
                            return denyCap("请求的目标日历不在本次选定范围内，未执行")
                        }
                    }
                }
                if (singleCapCalId != null) {
                    if (availableCalendarIds().isNotEmpty() && singleCapCalId !in availableCalendarIds()) {
                        return denyCap("所选日历已不可用，请重新选择")
                    }
                    if (activeCap.calendarFingerprint != null &&
                        calendarFingerprintProvider(singleCapCalId) != activeCap.calendarFingerprint
                    ) {
                        return denyCap("所选日历状态已变化，请重新选择")
                    }
                }
            }
            if (activeCap.requirePerActionConfirmation) {
                if (!inForeground) return denyCap("当前会话仅限前台逐次确认")
                val parsed = parsedScoped
                val calPreflight =
                    if (opName == "calendar.create") {
                        val preflightArgs =
                            if (singleCapCalId != null &&
                                !activeCap.calendarAlias.isNullOrBlank() &&
                                request.arguments.optString("calendar_id") == activeCap.calendarAlias
                            ) {
                                JSONObject(request.arguments.toString()).put("calendar_id", singleCapCalId)
                            } else {
                                request.arguments
                            }
                        calendarExecutor.preflightCreateTarget(
                            arguments = preflightArgs,
                            writableCalendarIds = activeCap.allowedCalendarIds,
                            defaultCalendarId = singleCapCalId,
                            fingerprintFor = ::resolveCalendarFingerprint,
                        )
                    } else {
                        null
                    }
                if (calPreflight is MobileCalendarTargetPreflight.Unavailable) {
                    return denyCap(calPreflight.reason)
                }
                val targetOpt =
                    (calPreflight as? MobileCalendarTargetPreflight.Resolved)?.target
                        ?: (calPreflight as? MobileCalendarTargetPreflight.Ambiguous)?.defaultTarget
                val candidates =
                    when (calPreflight) {
                        is MobileCalendarTargetPreflight.Resolved -> calPreflight.candidates
                        is MobileCalendarTargetPreflight.Ambiguous -> calPreflight.candidates
                        else -> emptyList()
                    }
                val detail =
                    when (opName) {
                        "calendar.create" -> "当前会话要求逐次确认本次新增日程。"
                        "calendar.events" -> "当前会话要求逐次确认本次读取日程。"
                        else -> "当前会话要求逐次确认本次操作。"
                    }
                return MobileDispatchOutcome.NeedsConfirmation(
                    decision =
                        MobileGrantDecision
                            .RequireConfirmation(
                                reason = ConfirmationReason.USER_ALWAYS_ASK,
                                grant = null,
                                detail = detail,
                            ).withAlarmAmbiguity(parsed),
                    accessRequest = accessRequest,
                    confirmedPlan =
                        MobileConfirmedExecutionPlan(
                            confirmedNowMs = nowMs,
                            parsedAlarm = (parsed?.action as? MobileScopedAction.AlarmCreate)?.alarm,
                            parsedTimer = (parsed?.action as? MobileScopedAction.TimerStart)?.timer,
                            confirmedCalendarId = targetOpt?.id ?: singleCapCalId,
                            confirmedCalendarFingerprint = activeCap.calendarFingerprint ?: targetOpt?.fingerprint,
                            expectedSessionCapGeneration = activeCap.generation,
                            confirmedCalendarTarget = targetOpt,
                            candidateCalendarTargets = candidates,
                            parsedCalendarCreate = parsedCalendarCreate,
                        ),
                    expectedSubjectGeneration = store.subjectGenerationFor(subject),
                    expectedCapabilityGeneration = store.capabilityGenerationFor(subject, capability),
                )
            }
        }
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
                        val parsed = parsedScoped
                        val pinnedHealthMetrics =
                            if (opName == "health.summary") {
                                val allowedMetrics =
                                    decision.grant
                                        ?.dataScope
                                        ?.healthReadMetrics
                                        .orEmpty()
                                resolveEffectiveHealthSummaryMetrics(
                                    requestedMetrics = accessRequest.requestedHealthMetrics,
                                    allowedReadMetrics = allowedMetrics,
                                ).toSet().takeIf { it.isNotEmpty() }
                            } else {
                                null
                            }
                        val calPreflight =
                            if (opName == "calendar.create") {
                                val grantScope = decision.grant?.dataScope
                                val allowedWritable =
                                    if (grantScope == null) {
                                        availableCalendarIds()
                                    } else {
                                        effectiveAllowedCalendarIds(grantScope)
                                    }
                                calendarExecutor.preflightCreateTarget(
                                    arguments = request.arguments,
                                    writableCalendarIds = allowedWritable,
                                    defaultCalendarId = explicitForegroundCalendarId,
                                    fingerprintFor = ::resolveCalendarFingerprint,
                                )
                            } else {
                                null
                            }
                        if (calPreflight is MobileCalendarTargetPreflight.Unavailable) {
                            coordinator.recordStandalone(
                                request = accessRequest,
                                grantId = decision.grant?.grantId,
                                autonomous = false,
                                scopeSummary = opName,
                                status = MobileExecutionStatus.DENIED,
                                error = calPreflight.reason,
                            )
                            return MobileDispatchOutcome.Denied(
                                MobileDeviceResultPayload(status = "unavailable", error = calPreflight.reason),
                            )
                        }
                        val targetOpt =
                            (calPreflight as? MobileCalendarTargetPreflight.Resolved)?.target
                                ?: (calPreflight as? MobileCalendarTargetPreflight.Ambiguous)?.defaultTarget
                        val candidates =
                            when (calPreflight) {
                                is MobileCalendarTargetPreflight.Resolved -> calPreflight.candidates
                                is MobileCalendarTargetPreflight.Ambiguous -> calPreflight.candidates
                                else -> emptyList()
                            }
                        val adjustedDecision =
                            if (calPreflight is MobileCalendarTargetPreflight.Ambiguous && targetOpt == null) {
                                decision.copy(detail = "${decision.detail}；请在下方选择要写入的可写日历。")
                            } else {
                                decision
                            }
                        val plan =
                            MobileConfirmedExecutionPlan(
                                confirmedNowMs = nowMs,
                                parsedAlarm = (parsed?.action as? MobileScopedAction.AlarmCreate)?.alarm,
                                parsedTimer = (parsed?.action as? MobileScopedAction.TimerStart)?.timer,
                                confirmedCalendarId = targetOpt?.id,
                                confirmedCalendarFingerprint = targetOpt?.fingerprint,
                                confirmedHealthMetrics = pinnedHealthMetrics,
                                confirmedCalendarTarget = targetOpt,
                                candidateCalendarTargets = candidates,
                                parsedCalendarCreate = parsedCalendarCreate,
                            )
                        return MobileDispatchOutcome.NeedsConfirmation(
                            decision = adjustedDecision.withAlarmAmbiguity(parsed),
                            accessRequest = accessRequest,
                            confirmedPlan = plan,
                            expectedSubjectGeneration = store.subjectGenerationFor(subject),
                            expectedCapabilityGeneration = store.capabilityGenerationFor(subject, capability),
                        )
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

        // #995 / #1008: When an explicit foreground target calendar is set and differs from (or
        // overlaps an allCalendars) auto-grant, never silently write to a different calendar.
        if (inForeground &&
            opName == "calendar.create" &&
            accessRequest.requestedCalendarIds.isEmpty() &&
            explicitForegroundCalendarId != null &&
            (
                allowed.grant.dataScope.allCalendars ||
                    explicitForegroundCalendarId !in allowed.grant.dataScope.calendarIds
            )
        ) {
            val autoScopeLabel =
                if (allowed.grant.dataScope.allCalendars) {
                    "全部可见日历"
                } else {
                    allowed.grant.dataScope.calendarIds
                        .sorted()
                        .joinToString("、")
                }
            val conflictDetail =
                if (allowed.grant.dataScope.allCalendars ||
                    explicitForegroundCalendarId in allowed.grant.dataScope.calendarIds
                ) {
                    "当前对话选定的目标日历与自动授权范围存在冲突，请确认本次写入目标。"
                } else {
                    "当前对话选定的目标日历不在自动授权范围内；如需写入该日历，请先在手机授权页调整范围。"
                }
            val conflictWritable = effectiveAllowedCalendarIds(allowed.grant.dataScope)
            val conflictPreflight =
                calendarExecutor.preflightCreateTarget(
                    arguments = request.arguments,
                    writableCalendarIds = conflictWritable,
                    defaultCalendarId = explicitForegroundCalendarId,
                    fingerprintFor = ::resolveCalendarFingerprint,
                )
            if (conflictPreflight is MobileCalendarTargetPreflight.Unavailable) {
                val denyReason =
                    if (!allowed.grant.dataScope.allCalendars &&
                        explicitForegroundCalendarId !in allowed.grant.dataScope.calendarIds
                    ) {
                        conflictDetail
                    } else {
                        conflictPreflight.reason
                    }
                coordinator.recordStandalone(
                    request = accessRequest,
                    grantId = allowed.grant.grantId,
                    autonomous = false,
                    scopeSummary = opName,
                    status = MobileExecutionStatus.DENIED,
                    error = denyReason,
                )
                return MobileDispatchOutcome.Denied(
                    MobileDeviceResultPayload(status = "unavailable", error = denyReason),
                )
            }
            val conflictTarget =
                (conflictPreflight as? MobileCalendarTargetPreflight.Resolved)?.target
                    ?: (conflictPreflight as? MobileCalendarTargetPreflight.Ambiguous)?.defaultTarget
            val conflictCandidates =
                when (conflictPreflight) {
                    is MobileCalendarTargetPreflight.Resolved -> conflictPreflight.candidates
                    is MobileCalendarTargetPreflight.Ambiguous -> conflictPreflight.candidates
                    is MobileCalendarTargetPreflight.Unavailable -> emptyList()
                }
            return MobileDispatchOutcome.NeedsConfirmation(
                decision =
                    MobileGrantDecision.RequireConfirmation(
                        reason = ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
                        grant = allowed.grant,
                        detail = conflictDetail,
                    ),
                accessRequest = accessRequest,
                confirmedPlan =
                    MobileConfirmedExecutionPlan(
                        confirmedNowMs = nowMs,
                        confirmedCalendarId = conflictTarget?.id,
                        confirmedCalendarFingerprint = conflictTarget?.fingerprint,
                        confirmedCalendarTarget = conflictTarget,
                        candidateCalendarTargets = conflictCandidates,
                        parsedCalendarCreate = parsedCalendarCreate,
                    ),
                expectedSubjectGeneration = allowed.subjectGeneration,
                expectedCapabilityGeneration = allowed.generation,
            )
        }

        val autoPlan =
            when (opName) {
                "calendar.create" -> {
                    val policyEffectiveWritable =
                        effectiveAllowedCalendarIds(allowed.grant.dataScope).let { scoped ->
                            accessRequest.writableCalendarIds?.let { scoped.intersect(it) } ?: scoped
                        }
                    val autoPreflight =
                        calendarExecutor.preflightCreateTarget(
                            arguments = request.arguments,
                            writableCalendarIds = policyEffectiveWritable,
                            defaultCalendarId = null,
                            fingerprintFor = ::resolveCalendarFingerprint,
                        )
                    when (autoPreflight) {
                        is MobileCalendarTargetPreflight.Unavailable -> {
                            coordinator.recordStandalone(
                                request = accessRequest,
                                grantId = allowed.grant.grantId,
                                autonomous = !inForeground,
                                scopeSummary = opName,
                                status = MobileExecutionStatus.DENIED,
                                error = autoPreflight.reason,
                            )
                            return MobileDispatchOutcome.Denied(
                                MobileDeviceResultPayload(status = "unavailable", error = autoPreflight.reason),
                            )
                        }
                        is MobileCalendarTargetPreflight.Resolved ->
                            MobileConfirmedExecutionPlan(
                                confirmedNowMs = nowMs,
                                confirmedCalendarId = autoPreflight.target.id,
                                confirmedCalendarFingerprint = autoPreflight.target.fingerprint,
                                confirmedCalendarTarget = autoPreflight.target,
                                candidateCalendarTargets = autoPreflight.candidates,
                                parsedCalendarCreate = parsedCalendarCreate,
                            )
                        is MobileCalendarTargetPreflight.Ambiguous -> {
                            val defaultTarget = autoPreflight.defaultTarget
                            if (defaultTarget != null) {
                                MobileConfirmedExecutionPlan(
                                    confirmedNowMs = nowMs,
                                    confirmedCalendarId = defaultTarget.id,
                                    confirmedCalendarFingerprint = defaultTarget.fingerprint,
                                    confirmedCalendarTarget = defaultTarget,
                                    candidateCalendarTargets = autoPreflight.candidates,
                                    parsedCalendarCreate = parsedCalendarCreate,
                                )
                            } else if (inForeground) {
                                return MobileDispatchOutcome.NeedsConfirmation(
                                    decision =
                                        MobileGrantDecision.RequireConfirmation(
                                            reason = ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
                                            grant = allowed.grant,
                                            detail = "存在多个可写日历且未指定目标，请确认本次写入目标。",
                                        ),
                                    accessRequest = accessRequest,
                                    confirmedPlan =
                                        MobileConfirmedExecutionPlan(
                                            confirmedNowMs = nowMs,
                                            confirmedCalendarId = null,
                                            confirmedCalendarFingerprint = null,
                                            confirmedCalendarTarget = null,
                                            candidateCalendarTargets = autoPreflight.candidates,
                                            parsedCalendarCreate = parsedCalendarCreate,
                                        ),
                                    expectedSubjectGeneration = allowed.subjectGeneration,
                                    expectedCapabilityGeneration = allowed.generation,
                                )
                            } else {
                                val msg = "存在多个可写日历且未指定目标日历，未执行"
                                coordinator.recordStandalone(
                                    request = accessRequest,
                                    grantId = allowed.grant.grantId,
                                    autonomous = true,
                                    scopeSummary = opName,
                                    status = MobileExecutionStatus.DENIED,
                                    error = msg,
                                )
                                return MobileDispatchOutcome.Denied(
                                    MobileDeviceResultPayload(status = "unavailable", error = msg),
                                )
                            }
                        }
                    }
                }
                "alarms.create" ->
                    MobileConfirmedExecutionPlan(
                        confirmedNowMs = nowMs,
                        parsedAlarm = (parsedScoped?.action as? MobileScopedAction.AlarmCreate)?.alarm,
                    )
                "timers.start" ->
                    MobileConfirmedExecutionPlan(
                        confirmedNowMs = nowMs,
                        parsedTimer = (parsedScoped?.action as? MobileScopedAction.TimerStart)?.timer,
                    )
                else -> null
            }

        return runAuthorizedExecution(
            request = request,
            opName = opName,
            accessRequest = accessRequest,
            grant = allowed.grant,
            autonomous = true,
            nowMs = nowMs,
            retainAuthority = retainAuthority,
            binding = binding,
            effectLedger = effectLedger,
            screenUnlockedProvider = screenUnlockedProvider,
            inForegroundProvider = inForegroundProvider,
            isBindingActive = isBindingActive,
            expectedSubjectGeneration = allowed.subjectGeneration,
            expectedCapabilityGeneration = allowed.generation,
            expectedGrant = allowed.grant,
            confirmedPlan = autoPlan,
            trackPendingDelivery = trackPendingDelivery,
        )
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
        when (
            val outcome =
                executeConfirmedForegroundOutcome(
                    request = request,
                    accessRequest = accessRequest,
                    grant = grant,
                    retainAuthority = retainAuthority,
                    binding = binding,
                    effectLedger = effectLedger,
                )
        ) {
            is MobileDispatchOutcome.Executed -> outcome.payload
            is MobileDispatchOutcome.Denied -> outcome.payload
            is MobileDispatchOutcome.CommittedButRevoked -> outcome.payload
            MobileDispatchOutcome.Revoked ->
                MobileDeviceResultPayload(status = "unavailable", error = "授权已撤销，结果已丢弃")
            MobileDispatchOutcome.Expired ->
                MobileDeviceResultPayload(status = "unavailable", error = "申请已超过有效时间，未执行")
            is MobileDispatchOutcome.NeedsConfirmation ->
                MobileDeviceResultPayload(status = "unavailable", error = outcome.decision.detail)
        }

    suspend fun executeConfirmedForegroundOutcome(
        request: MobileClaimedRequest,
        accessRequest: MobileActionAccessRequest,
        grant: MobileCapabilityGrant?,
        retainAuthority: (MobileExecutionHandle) -> Unit = {},
        binding: MobileBinding? = null,
        effectLedger: MobileEffectLedger? = null,
        screenUnlockedProvider: () -> Boolean = { accessRequest.screenUnlocked },
        inForegroundProvider: () -> Boolean = { accessRequest.inForeground },
        confirmedPlan: MobileConfirmedExecutionPlan? = null,
        isBindingActive: () -> Boolean = { true },
        expectedSubjectGeneration: Long? = null,
        expectedCapabilityGeneration: Long? = null,
        trackPendingDelivery: Boolean = false,
    ): MobileDispatchOutcome {
        val nowMs = clockWallMs()
        if (request.isExpiredAt(nowMs)) {
            coordinator.recordStandalone(
                request = accessRequest,
                grantId = grant?.grantId,
                autonomous = false,
                scopeSummary = request.operation.trim().lowercase(),
                status = MobileExecutionStatus.TIMED_OUT,
                error = "申请已超过有效时间，未执行",
            )
            return MobileDispatchOutcome.Expired
        }
        if (isCapabilityExplicitlyDenied(store, subject, accessRequest.capability, nowMs)) {
            val denyMsg = "已明确拒绝此 Bot 的「${accessRequest.capability.label}」权限，未执行"
            coordinator.recordStandalone(
                request = accessRequest,
                grantId = grant?.grantId,
                autonomous = false,
                scopeSummary = request.operation.trim().lowercase(),
                status = MobileExecutionStatus.DENIED,
                error = denyMsg,
            )
            return MobileDispatchOutcome.Denied(MobileDeviceResultPayload(status = "unavailable", error = denyMsg))
        }
        return runAuthorizedExecution(
            request = request,
            opName = request.operation.trim().lowercase(),
            accessRequest = accessRequest,
            grant = grant,
            autonomous = false,
            nowMs = nowMs,
            retainAuthority = retainAuthority,
            binding = binding,
            effectLedger = effectLedger,
            screenUnlockedProvider = screenUnlockedProvider,
            inForegroundProvider = inForegroundProvider,
            isBindingActive = isBindingActive,
            expectedSubjectGeneration = expectedSubjectGeneration,
            expectedCapabilityGeneration = expectedCapabilityGeneration,
            expectedGrant = grant,
            confirmedPlan = confirmedPlan,
            trackPendingDelivery = trackPendingDelivery,
        )
    }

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
        screenUnlockedProvider: () -> Boolean = { accessRequest.screenUnlocked },
        inForegroundProvider: () -> Boolean = { accessRequest.inForeground },
        isBindingActive: () -> Boolean = { true },
        expectedSubjectGeneration: Long? = null,
        expectedCapabilityGeneration: Long? = null,
        expectedGrant: MobileCapabilityGrant? = null,
        confirmedPlan: MobileConfirmedExecutionPlan? = null,
        trackPendingDelivery: Boolean = false,
    ): MobileDispatchOutcome {
        if (request.isExpiredAt(nowMs)) {
            coordinator.recordStandalone(
                request = accessRequest,
                grantId = grant?.grantId,
                autonomous = autonomous,
                scopeSummary = opName,
                status = MobileExecutionStatus.TIMED_OUT,
                error = "申请已超过有效时间，未执行",
            )
            return MobileDispatchOutcome.Expired
        }
        val liveCapAtStart = store.activeSessionScopeCap(subject)
        if (confirmedPlan?.expectedSessionCapGeneration != null &&
            (liveCapAtStart?.generation ?: 0L) != confirmedPlan.expectedSessionCapGeneration
        ) {
            coordinator.recordStandalone(
                request = accessRequest,
                grantId = grant?.grantId,
                autonomous = autonomous,
                scopeSummary = opName,
                status = MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                error = "会话范围已变化，旧确认已失效",
            )
            return MobileDispatchOutcome.Revoked
        }
        val parentContext = currentCoroutineContext()
        val execJob = Job(parentContext[Job])
        val sideEffectAttempted = AtomicBoolean(false)
        val sideEffectCommitted = AtomicBoolean(false)
        val readOnceConsumed = AtomicBoolean(false)
        val reservedEffectKey = AtomicReference<String?>(null)
        val handle =
            coordinator.begin(
                request = accessRequest,
                grant = grant,
                autonomous = autonomous,
                scopeSummary = opName,
                initialStatus = MobileExecutionStatus.RUNNING,
                onCancel = {
                    if (!sideEffectAttempted.get()) {
                        execJob.cancel(CancellationException("revoked"))
                    }
                },
                expectedSubjectGeneration = expectedSubjectGeneration,
                expectedCapabilityGeneration = expectedCapabilityGeneration,
                expectedGrant = expectedGrant,
                requestExpiresAtWallMs = request.effectiveDeadlineWallMs(),
                requestLease = request.lease,
            ) ?: run {
                execJob.cancel()
                return MobileDispatchOutcome.Revoked
            }

        fun failDeliverable(
            msg: String,
            status: MobileExecutionStatus,
            payload: MobileDeviceResultPayload,
            resultOversized: Boolean = false,
        ): MobileDispatchOutcome {
            val nowFail = clockWallMs()
            if (request.isExpiredAt(nowFail)) {
                coordinator.completeFailed(
                    handle,
                    "申请已超过有效时间，未执行",
                    MobileExecutionStatus.TIMED_OUT,
                    nowFail,
                )
                return MobileDispatchOutcome.Expired
            }
            if (!coordinator.isHandleValid(handle, nowFail)) {
                coordinator.completeFailed(
                    handle,
                    "授权在执行期间已撤销",
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    nowFail,
                )
                return MobileDispatchOutcome.Revoked
            }
            if (trackPendingDelivery) retainAuthority(handle)
            coordinator.completeFailed(handle, msg, status, nowFail, awaitingDelivery = trackPendingDelivery)
            return MobileDispatchOutcome.Executed(payload, resultOversized = resultOversized)
        }

        fun verifyStillAllowed() {
            execJob.ensureActive()
            check(isBindingActive()) { "原账号或后台绑定已失效" }
            check(coordinator.isHandleValid(handle, clockWallMs())) { "授权在执行期间已撤销" }
            check(coordinator.isCurrentLease(subject, request.id, request.lease)) { "请求租约已被更新，旧租约不得执行" }
            check(!isCapabilityExplicitlyDenied(store, subject, accessRequest.capability, clockWallMs())) {
                "已明确拒绝此 Bot 的「${accessRequest.capability.label}」权限，未执行"
            }
            check(!request.isExpiredAt(clockWallMs())) { "申请已超过有效时间，未执行" }
            check(isOsPermittedFor(opName, accessRequest.capability, accessRequest.operation)) { "缺少系统权限" }
            val liveGrant = handle.grantId?.let { store.grantById(subject, it) }
            val capAllowsBg = liveCapAtStart == null || liveCapAtStart.allowBackground
            if (accessRequest.inForeground) {
                if (!inForegroundProvider()) {
                    check(capAllowsBg && liveGrant?.allowBackground == true) {
                        "已离开当前前台界面，且该能力未授权后台执行"
                    }
                }
                if (!screenUnlockedProvider()) {
                    check(capAllowsBg && liveGrant?.allowScreenLocked == true) {
                        "屏幕已锁定，且该能力未授权锁屏执行"
                    }
                }
            } else {
                check(
                    liveGrant == null ||
                        (liveGrant.allowBackground && (screenUnlockedProvider() || liveGrant.allowScreenLocked)),
                ) {
                    "当前授权不允许在后台或锁屏状态下执行"
                }
            }
        }

        fun releaseUnwrittenEffectSlotSync() {
            val key = reservedEffectKey.getAndSet(null)
            if (key != null && !sideEffectCommitted.get() && effectLedger != null) {
                effectLedger.releaseDefinitelyNotWritten(key)
            }
        }

        fun verifyTargetCalendarState() {
            val expectedFp = confirmedPlan?.confirmedCalendarFingerprint ?: liveCapAtStart?.calendarFingerprint
            val targetId = confirmedPlan?.confirmedCalendarId ?: liveCapAtStart?.allowedCalendarIds?.singleOrNull()
            if (targetId != null && opName == "calendar.create") {
                val liveCal =
                    calendarExecutor.findWritableCalendar(targetId)
                        ?: throw PreWriteRefusalException("已确认的目标日历已不可用，未写入其他日历")
                if (availableCalendarIds().isNotEmpty() && targetId !in availableCalendarIds()) {
                    throw PreWriteRefusalException("所选日历已不可用，未执行操作")
                }
                val liveFp =
                    if (liveCapAtStart?.calendarFingerprint != null && expectedFp == liveCapAtStart.calendarFingerprint) {
                        calendarFingerprintProvider(targetId) ?: mobileCalendarIdentityFingerprint(liveCal)
                    } else {
                        mobileCalendarIdentityFingerprint(liveCal)
                    }
                if (expectedFp != null && liveFp != expectedFp) {
                    throw PreWriteRefusalException("已确认的目标日历身份或同步状态已变化，未写入")
                }
            } else if (targetId != null && opName.startsWith("calendar.")) {
                if (availableCalendarIds().isNotEmpty() && targetId !in availableCalendarIds()) {
                    throw PreWriteRefusalException("所选日历已不可用，未执行操作")
                }
                if (expectedFp != null && calendarFingerprintProvider(targetId) != expectedFp) {
                    throw PreWriteRefusalException("所选日历状态已变化，未执行操作")
                }
            }
        }

        val beforeCommit: () -> Unit = {
            verifyStillAllowed()
            verifyTargetCalendarState()
            if (reservedEffectKey.get() == null && binding != null && effectLedger != null) {
                val task = request.toMobileTask()
                if (!effectLedger.reserve(binding, task)) {
                    throw PreWriteRefusalException("上次操作或回执尚未确认，未重复执行")
                }
                reservedEffectKey.set(binding.effectKey(subject.botProfile, task))
            }
            if (!sideEffectAttempted.get()) {
                try {
                    verifyStillAllowed()
                } catch (failure: Throwable) {
                    releaseUnwrittenEffectSlotSync()
                    throw failure
                }
                if (!coordinator.consumeOnceGrantIfNeeded(handle, clockWallMs())) {
                    releaseUnwrittenEffectSlotSync()
                    throw PreWriteRefusalException("单次授权已被使用或失效")
                }
                try {
                    verifyStillAllowed()
                } catch (failure: Throwable) {
                    releaseUnwrittenEffectSlotSync()
                    throw failure
                }
                sideEffectAttempted.set(true)
            }
        }

        val beforeRead: () -> Unit = {
            verifyStillAllowed()
            verifyTargetCalendarState()
            val pinnedHealth = confirmedPlan?.confirmedHealthMetrics
            if (pinnedHealth != null && opName == "health.summary") {
                val liveAllowed =
                    handle.grantId
                        ?.let { store.grantById(subject, it)?.dataScope?.healthReadMetrics }
                        ?: grant?.dataScope?.healthReadMetrics.orEmpty()
                if (!pinnedHealth.all { it in liveAllowed }) {
                    throw PreWriteRefusalException("健康指标授权已变更，未执行读取")
                }
            }
            if (readOnceConsumed.compareAndSet(false, true)) {
                if (!coordinator.consumeOnceGrantIfNeeded(handle, clockWallMs())) {
                    throw PreWriteRefusalException("单次授权已被使用或失效")
                }
                verifyStillAllowed()
            }
        }

        suspend fun releaseUnwrittenEffectSlot() {
            val key = reservedEffectKey.getAndSet(null)
            if (key != null && !sideEffectCommitted.get() && effectLedger != null) {
                withContext(NonCancellable + Dispatchers.IO) {
                    effectLedger.releaseDefinitelyNotWritten(key)
                }
            }
        }

        fun committedInterruptedOutcome(data: JSONObject? = null): MobileDispatchOutcome.CommittedButRevoked {
            if (!coordinator.isHandleValid(handle, clockWallMs())) {
                coordinator.recordLocalOutcomeAfterRevocation(handle, opName, clockWallMs())
            } else {
                coordinator.completeFailed(
                    handle,
                    "本机主写入已完成，但后续步骤中断未向服务器回报",
                    MobileExecutionStatus.FAILED,
                    clockWallMs(),
                )
            }
            return MobileDispatchOutcome.CommittedButRevoked(
                MobileDeviceResultPayload(status = "succeeded", data = data),
            )
        }

        return try {
            val baseScope = grant?.dataScope ?: MobileDataScope(allCalendars = true, allReminders = true)
            val capScoped =
                if (liveCapAtStart != null) {
                    baseScope.copy(
                        allCalendars = false,
                        calendarIds = liveCapAtStart.allowedCalendarIds,
                        calendarDetailLevel = liveCapAtStart.maxCalendarDetailLevel ?: baseScope.calendarDetailLevel,
                    )
                } else {
                    baseScope
                }
            val effectiveScope =
                if (confirmedPlan?.confirmedHealthMetrics != null && opName == "health.summary") {
                    capScoped.copy(
                        healthReadMetrics = capScoped.healthReadMetrics.intersect(confirmedPlan.confirmedHealthMetrics),
                    )
                } else {
                    capScoped
                }
            val effectiveOps = grant?.allowedOperations ?: MobileOperationType.entries.toSet()
            val normalizedRequest =
                if (liveCapAtStart != null &&
                    opName.startsWith("calendar.") &&
                    liveCapAtStart.allowedCalendarIds.size == 1 &&
                    !liveCapAtStart.calendarAlias.isNullOrBlank()
                ) {
                    val targetId = liveCapAtStart.allowedCalendarIds.single()
                    val cloned = JSONObject(request.arguments.toString())
                    var changed = false
                    if (cloned.optString("calendar_id") == liveCapAtStart.calendarAlias) {
                        cloned.put("calendar_id", targetId)
                        changed = true
                    }
                    cloned.optJSONArray("calendar_ids")?.let { arr ->
                        val nextArr = JSONArray()
                        var arrChanged = false
                        for (i in 0 until arr.length()) {
                            val item = arr.opt(i)
                            if (item is String && item == liveCapAtStart.calendarAlias) {
                                nextArr.put(targetId)
                                arrChanged = true
                            } else {
                                nextArr.put(item)
                            }
                        }
                        if (arrChanged) {
                            cloned.put("calendar_ids", nextArr)
                            changed = true
                        }
                    }
                    if (changed) request.copy(arguments = cloned) else request
                } else {
                    request
                }
            val data =
                withContext(Dispatchers.IO + execJob) {
                    dispatchToExecutor(
                        opName = opName,
                        request = normalizedRequest,
                        dataScope = effectiveScope,
                        allowedOperations = effectiveOps,
                        inBackground = !accessRequest.inForeground,
                        beforeRead = beforeRead,
                        beforeCommit = beforeCommit,
                        verifyStillAllowed = ::verifyStillAllowed,
                        onCommitted = { sideEffectCommitted.set(true) },
                        onHealthValidated = { metrics, usedHistory ->
                            handle.resolvedHealthMetrics = metrics
                            handle.usedHealthHistory = usedHistory
                        },
                        confirmedPlan = confirmedPlan,
                    )
                }
            if (!coordinator.isHandleValid(handle, clockWallMs())) {
                return if (sideEffectCommitted.get()) {
                    committedInterruptedOutcome(data)
                } else {
                    releaseUnwrittenEffectSlot()
                    coordinator.completeFailed(
                        handle,
                        "授权在执行期间已撤销",
                        MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                        clockWallMs(),
                    )
                    MobileDispatchOutcome.Revoked
                }
            }
            if (accessRequest.operation.isMutating && !sideEffectCommitted.get()) {
                releaseUnwrittenEffectSlot()
            }
            val payload = MobileDeviceResultPayload(status = "succeeded", data = data)
            val resultOversized = payload.encodedByteSize() > MOBILE_CONNECTOR_MAX_RESULT_BYTES
            val boundedPayload =
                if (resultOversized) {
                    MobileDeviceResultPayload(status = "failed", error = formatOversizeResultMessage())
                } else {
                    payload
                }
            if (boundedPayload.status == "succeeded") {
                retainAuthority(handle)
                coordinator.completeSucceeded(handle, opName, clockWallMs(), awaitingDelivery = trackPendingDelivery)
            } else {
                val awaitOversizeDelivery = trackPendingDelivery && resultOversized
                if (awaitOversizeDelivery) retainAuthority(handle)
                coordinator.completeFailed(
                    handle,
                    boundedPayload.error ?: formatOversizeResultMessage(),
                    MobileExecutionStatus.FAILED,
                    clockWallMs(),
                    awaitingDelivery = awaitOversizeDelivery,
                )
            }
            MobileDispatchOutcome.Executed(boundedPayload, resultOversized = resultOversized)
        } catch (cancelled: CancellationException) {
            if (!parentContext.isActive) {
                if (sideEffectCommitted.get()) {
                    coordinator.recordLocalOutcomeAfterRevocation(handle, opName, clockWallMs())
                } else {
                    if (!sideEffectAttempted.get()) releaseUnwrittenEffectSlot()
                    coordinator.completeFailed(
                        handle,
                        "任务已取消",
                        MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                        clockWallMs(),
                    )
                }
                throw cancelled
            }
            if (sideEffectCommitted.get()) {
                committedInterruptedOutcome()
            } else {
                if (!sideEffectAttempted.get()) releaseUnwrittenEffectSlot()
                coordinator.completeFailed(
                    handle,
                    "授权在执行期间已撤销",
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    clockWallMs(),
                )
                MobileDispatchOutcome.Revoked
            }
        } catch (oversize: MobileResultOversizeException) {
            if (sideEffectCommitted.get() && !coordinator.isHandleValid(handle, clockWallMs())) {
                return committedInterruptedOutcome()
            }
            val displayMsg = formatOversizeResultMessage()
            val msg = oversize.message ?: displayMsg
            failDeliverable(
                msg,
                MobileExecutionStatus.FAILED,
                MobileDeviceResultPayload(status = "failed", error = displayMsg),
                resultOversized = true,
            )
        } catch (refusal: PreWriteRefusalException) {
            if (sideEffectCommitted.get()) return committedInterruptedOutcome()
            releaseUnwrittenEffectSlot()
            val msg = refusal.message ?: "前置校验未通过"
            failDeliverable(
                msg,
                MobileExecutionStatus.DENIED,
                MobileDeviceResultPayload(status = "unavailable", error = msg),
            )
        } catch (perm: MobileHealthPermissionException) {
            if (sideEffectCommitted.get()) return committedInterruptedOutcome()
            releaseUnwrittenEffectSlot()
            val msg = perm.message ?: "缺少 Health Connect 权限"
            failDeliverable(
                msg,
                MobileExecutionStatus.DENIED,
                MobileDeviceResultPayload(status = "unavailable", error = msg),
            )
        } catch (unavail: MobileHealthUnavailableException) {
            if (sideEffectCommitted.get()) return committedInterruptedOutcome()
            releaseUnwrittenEffectSlot()
            val msg = unavail.message ?: "Health Connect 不可用"
            failDeliverable(
                msg,
                MobileExecutionStatus.FAILED,
                MobileDeviceResultPayload(status = "unavailable", error = msg),
            )
        } catch (badArg: IllegalArgumentException) {
            if (sideEffectCommitted.get()) return committedInterruptedOutcome()
            releaseUnwrittenEffectSlot()
            val msg = badArg.message ?: "无效参数"
            failDeliverable(
                msg,
                MobileExecutionStatus.FAILED,
                MobileDeviceResultPayload(status = "failed", error = msg),
            )
        } catch (state: IllegalStateException) {
            if (sideEffectCommitted.get()) {
                return committedInterruptedOutcome()
            }
            if (!sideEffectAttempted.get()) releaseUnwrittenEffectSlot()
            if (!coordinator.isHandleValid(handle, clockWallMs())) {
                coordinator.completeFailed(
                    handle,
                    "授权在执行期间已撤销",
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    clockWallMs(),
                )
                return MobileDispatchOutcome.Revoked
            }
            if (request.isExpiredAt(clockWallMs())) {
                coordinator.completeFailed(
                    handle,
                    "申请已超过有效时间，未执行",
                    MobileExecutionStatus.TIMED_OUT,
                    clockWallMs(),
                )
                return MobileDispatchOutcome.Expired
            }
            val msg = state.message ?: "缺少系统权限或前置条件"
            failDeliverable(
                msg,
                MobileExecutionStatus.DENIED,
                MobileDeviceResultPayload(status = "unavailable", error = msg),
            )
        } catch (error: Exception) {
            if (sideEffectCommitted.get()) {
                return committedInterruptedOutcome()
            }
            val msg = error.message ?: "执行失败"
            failDeliverable(
                msg,
                MobileExecutionStatus.FAILED,
                MobileDeviceResultPayload(status = "failed", error = msg),
            )
        } finally {
            execJob.cancel()
        }
    }

    private suspend fun dispatchToExecutor(
        opName: String,
        request: MobileClaimedRequest,
        dataScope: MobileDataScope,
        allowedOperations: Set<MobileOperationType>,
        inBackground: Boolean,
        beforeRead: () -> Unit,
        beforeCommit: () -> Unit,
        verifyStillAllowed: () -> Unit,
        onCommitted: () -> Unit,
        onHealthValidated: (metrics: Set<String>, usedHistory: Boolean) -> Unit,
        confirmedPlan: MobileConfirmedExecutionPlan? = null,
    ): JSONObject {
        val arguments = request.arguments
        val allowedCalendars = effectiveAllowedCalendarIds(dataScope)
        val allowedReminderListIds = if (dataScope.allReminders) null else dataScope.reminderListIds
        return when (opName) {
            "calendar.events" -> {
                if (dataScope.calendarDetailLevel == CalendarDetailLevel.BUSY_ONLY) {
                    calendarExecutor.executeWireBusy(arguments, allowedCalendars, checkActive = beforeRead)
                } else {
                    calendarExecutor.executeWireEvents(arguments, allowedCalendars, checkActive = beforeRead)
                }
            }
            "calendar.create" -> {
                if (allowedCalendars.isEmpty()) {
                    throw PreWriteRefusalException("没有可写日历已授权给此 Bot")
                }
                calendarExecutor.executeWireCreate(
                    arguments = arguments,
                    writableCalendarIds = allowedCalendars,
                    defaultCalendarId = confirmedPlan?.confirmedCalendarId,
                    pinnedCalendarId = confirmedPlan?.confirmedCalendarId,
                    beforeCommit = beforeCommit,
                    onCommitted = onCommitted,
                )
            }
            "reminders.list" ->
                remindersExecutor.executeWireList(
                    arguments = arguments,
                    allowedListIds = allowedReminderListIds,
                    checkActive = beforeRead,
                )
            "reminders.create" ->
                remindersExecutor.executeWireCreate(
                    arguments = arguments,
                    allowedListIds = allowedReminderListIds,
                    allowRecurring = dataScope.allowRecurringReminders,
                    beforeCommit = beforeCommit,
                    onCommitted = onCommitted,
                )
            "reminders.complete" ->
                remindersExecutor.executeWireComplete(
                    arguments = arguments,
                    allowedListIds = allowedReminderListIds,
                    allowRecurring =
                        dataScope.allowRecurringReminders &&
                            MobileOperationType.CREATE in allowedOperations,
                    beforeCommit = beforeCommit,
                    onCommitted = onCommitted,
                    beforeNextOccurrence = verifyStillAllowed,
                )
            "reminders.update" ->
                remindersExecutor.executeWireUpdate(
                    arguments = arguments,
                    allowedListIds = allowedReminderListIds,
                    allowRecurring = dataScope.allowRecurringReminders,
                    beforeCommit = beforeCommit,
                    onCommitted = onCommitted,
                )
            "alarms.list" -> checkNotNull(alarmHandler) { "定时提醒执行器未就绪" }.listAlarms(beforeRead)
            "alarms.create" -> {
                val handler = checkNotNull(alarmHandler) { "定时提醒执行器未就绪" }
                val alarm =
                    confirmedPlan?.parsedAlarm
                        ?: run {
                            val parsed =
                                request.toMobileTask().parseScopedAction(Instant.ofEpochMilli(clockWallMs()), zoneProvider())
                            (parsed?.action as? MobileScopedAction.AlarmCreate)?.alarm
                                ?: throw IllegalArgumentException("Invalid alarms.create arguments")
                        }
                if (alarm.whenDue.toEpochMilli() <= clockWallMs()) {
                    throw PreWriteRefusalException("原定提醒时间已过，未创建提醒（不会自动顺延到明天）")
                }
                val res = handler.createAlarm(alarm, beforeCommit)
                onCommitted()
                res
            }
            "timers.start" -> {
                val handler = checkNotNull(alarmHandler) { "定时提醒执行器未就绪" }
                val timer =
                    confirmedPlan?.parsedTimer
                        ?: run {
                            val parsed =
                                request.toMobileTask().parseScopedAction(Instant.ofEpochMilli(clockWallMs()), zoneProvider())
                            (parsed?.action as? MobileScopedAction.TimerStart)?.timer
                                ?: throw IllegalArgumentException("Invalid timers.start arguments")
                        }
                val res = handler.startTimer(timer, beforeCommit)
                onCommitted()
                res
            }
            "alarms.cancel" -> {
                val handler = checkNotNull(alarmHandler) { "定时提醒执行器未就绪" }
                val id = arguments.optString("id").trim()
                require(id.isNotEmpty()) { "Alarm id is required" }
                val res = handler.cancelAlarm(id, beforeCommit)
                if (res.optBoolean("cancelled", false)) onCommitted()
                res
            }
            "contacts.search" ->
                contactsExecutor.executeWireSearch(
                    arguments = arguments,
                    allowedFields = dataScope.contactFields,
                    checkActive = beforeRead,
                )
            "health.summary" ->
                healthExecutor.executeWireSummary(
                    arguments = arguments,
                    allowedReadMetrics = dataScope.healthReadMetrics,
                    inBackground = inBackground,
                    checkActive = beforeRead,
                    onValidated = onHealthValidated,
                )
            "health.log" ->
                healthExecutor.executeWireLog(
                    arguments = arguments,
                    allowedWriteMetrics = dataScope.healthWriteMetrics,
                    beforeCommit = beforeCommit,
                    onCommitted = onCommitted,
                    onValidated = { metrics -> onHealthValidated(metrics, false) },
                )
            "location.current" -> {
                val requestedPrec = parseWireLocationPrecision(arguments)?.toPhonePrecision()
                val osPrec = checkNotNull(locationSource.permission()) { "定位权限未授予" }
                val grantPrec = checkNotNull(dataScope.locationPrecision.toPhonePrecision()) { "位置共享未授权" }
                val effective =
                    if (osPrec == PhoneLocationPrecision.PRECISE &&
                        grantPrec == PhoneLocationPrecision.PRECISE &&
                        requestedPrec != PhoneLocationPrecision.APPROXIMATE
                    ) {
                        PhoneLocationPrecision.PRECISE
                    } else {
                        PhoneLocationPrecision.APPROXIMATE
                    }
                beforeRead()
                val place = checkNotNull(locationSource.sample(effective)) { "当前无法获取位置采样" }
                verifyStillAllowed()
                check(place.precision == effective) { "位置精度与授权范围不一致" }
                val fresh = clockElapsedMs?.let { place.current(it(), clockWallMs()) } ?: place.isWallFresh(clockWallMs())
                check(fresh) { "位置采样已过期" }
                place.answer().getJSONObject("data")
            }
            else -> throw IllegalArgumentException("Unsupported operation: $opName")
        }
    }

    private data class BuiltAccessRequest(
        val accessRequest: MobileActionAccessRequest,
        val parsedScoped: ParsedScopedAction?,
    )

    private fun buildAccessRequest(
        request: MobileClaimedRequest,
        capability: MobileCapability,
        opType: MobileOperationType,
        inForeground: Boolean,
        screenUnlocked: Boolean,
        osPermitted: Boolean,
        nowWallMs: Long,
    ): BuiltAccessRequest {
        val args = request.arguments
        val normalizedOp = request.operation.trim().lowercase()
        val parsedScoped =
            if (normalizedOp in
                setOf(
                    "alarms.create",
                    "timers.start",
                    "alarms.cancel",
                    "alarms.list",
                    "reminders.list",
                    "reminders.create",
                    "reminders.update",
                    "reminders.complete",
                )
            ) {
                request.toMobileTask().parseScopedAction(Instant.ofEpochMilli(nowWallMs), zoneProvider())
            } else {
                null
            }
        val calendarIds =
            when (capability) {
                MobileCapability.CALENDAR -> extractWireCalendarIds(args)
                else -> emptySet()
            }
        val writableCalendarIds =
            if (capability == MobileCapability.CALENDAR && opType == MobileOperationType.CREATE) {
                if (calendarWritePermitted()) calendarExecutor.writableCalendarIds() else emptySet()
            } else {
                null
            }
        val reminderListIds =
            if (capability == MobileCapability.REMINDERS && normalizedOp.startsWith("reminders.")) {
                remindersExecutor.resolveRequestedListIds(normalizedOp, args)
            } else {
                emptySet()
            }
        val contactFields =
            if (capability == MobileCapability.CONTACTS) {
                extractWireContactFields(args)
            } else {
                emptySet()
            }
        val healthMetrics =
            if (capability == MobileCapability.HEALTH) {
                extractWireHealthMetrics(args)
            } else {
                emptySet()
            }
        val requestedPrecision =
            if (capability == MobileCapability.LOCATION) {
                parseWireLocationPrecision(args)
            } else {
                null
            }
        val requestedRecurring =
            parsedScoped?.requestedRecurringReminder == true ||
                (
                    normalizedOp in setOf("reminders.create", "reminders.update") &&
                        args.has("recurrence") &&
                        !args.isNull("recurrence")
                )
        return BuiltAccessRequest(
            accessRequest =
                MobileActionAccessRequest(
                    subject = subject,
                    capability = capability,
                    operation = opType,
                    actionName = request.operation,
                    requestId = request.id,
                    nowWallMs = nowWallMs,
                    requestedCalendarIds = calendarIds,
                    writableCalendarIds = writableCalendarIds,
                    requestedCalendarDetails =
                        if (capability == MobileCapability.CALENDAR && opType == MobileOperationType.READ) {
                            CalendarDetailLevel.BUSY_ONLY
                        } else {
                            null
                        },
                    requestedRecurringReminder = requestedRecurring,
                    requestedSystemReminder = parsedScoped?.requestedSystemReminder == true,
                    requestedReminderListIds = reminderListIds,
                    requestedContactFields = contactFields,
                    requestedHealthMetrics = healthMetrics,
                    requestedLocationPrecision = requestedPrecision,
                    inForeground = inForeground,
                    screenUnlocked = screenUnlocked,
                    osPermissionGranted = osPermitted,
                    substantiveAmbiguity = parsedScoped?.substantiveAmbiguity,
                ),
            parsedScoped = parsedScoped,
        )
    }

    private fun operationMapping(opName: String): Pair<MobileCapability, MobileOperationType>? =
        when (opName) {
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
                clockElapsedMs = SystemClock::elapsedRealtime,
                calendarFingerprintProvider = { calId ->
                    runCatching {
                        app.writableMobileCalendars().firstOrNull { it.id.toString() == calId }?.fingerprint
                    }.getOrNull()
                },
            )
        }
    }
}

internal fun extractWireCalendarIds(args: JSONObject): Set<String> =
    buildSet {
        args.optJSONArray("calendar_ids")?.let { arr ->
            for (i in 0 until arr.length()) {
                if (!arr.isNull(i)) {
                    val id = (arr.opt(i) as? String)?.trim().orEmpty()
                    if (id.isNotEmpty()) add(id)
                }
            }
        }
        if (!args.isNull("calendar_id")) {
            (args.opt("calendar_id") as? String)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { add(it) }
        }
    }

internal fun extractWireContactFields(args: JSONObject): Set<String> =
    buildSet {
        args.optJSONArray("fields")?.let { arr ->
            for (i in 0 until arr.length()) {
                if (!arr.isNull(i)) {
                    val field =
                        (arr.opt(i) as? String)
                            ?.trim()
                            ?.lowercase()
                            .orEmpty()
                    if (field.isNotEmpty()) add(field)
                }
            }
        }
    }

internal fun extractWireHealthMetrics(args: JSONObject): Set<String> =
    buildSet {
        args.optJSONArray("metrics")?.let { arr ->
            for (i in 0 until arr.length()) {
                if (!arr.isNull(i)) {
                    val m =
                        (arr.opt(i) as? String)
                            ?.trim()
                            ?.lowercase()
                            .orEmpty()
                    if (m.isNotEmpty()) add(m)
                }
            }
        }
        args.optJSONArray("entries")?.let { arr ->
            for (i in 0 until arr.length()) {
                val entry = arr.optJSONObject(i) ?: continue
                if (!entry.isNull("metric")) {
                    val m =
                        (entry.opt("metric") as? String)
                            ?.trim()
                            ?.lowercase()
                            .orEmpty()
                    if (m.isNotEmpty()) add(m)
                }
            }
        }
    }
