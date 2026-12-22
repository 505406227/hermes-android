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
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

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
) {
    @Volatile private var deadline = Long.MAX_VALUE
    @Volatile private var activeSubject: MobileGrantSubject? = null
    private val listening = calendar != null || location != null || actionScope != null
    var verifiedProfile: PhoneProfileAccess? = null
        private set

    init {
        require(actionScope == null || calendar == null && location == null && confirmAction != null)
        require((actionScope == null) == (actionWindow == null))
    }

    private fun checkAccess() {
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
            val (binding, receipt) =
                withContext(Dispatchers.IO) {
                    val existing = existingMobileBinding(account.storage, profile, previous = false)
                    check(existing.id == enrollment.deviceId && !enrollment.withdrawn)
                    existing to checkNotNull(receipts.pending(existing))
                }
            checkAccess()
            val client = account.api.mobileConnector(profile, ::checkAccess)
            client.setupV2()
            checkProfile()
            client.verifyReceipt(binding, receipt)
            checkAccess()
            withContext(Dispatchers.IO) { receipts.settle(binding, receipt) }
        }

    suspend fun run(
        status: (String?) -> Unit,
        withdrawPrevious: Boolean = false,
        confirm: suspend (MobileCalendarReview) -> Boolean,
    ) = receiver.use {
        require(!withdrawPrevious || !listening)
        val enrollment = MobileRegistration(context, account.storage, profile, withdrawPrevious)
        val client = account.api.mobileConnector(profile, ::checkAccess)
        val alias = if (calendar != null || actionScope?.calendar != null) UUID.randomUUID().toString() else null
        // Replacing the registered scopes invalidates old remote results. Never race it with a pending lookup.
        check(!listening || !receipts.hasPending)
        checkAccess()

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
                enrollment.prepare(value.id, withdrawing = !listening)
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
                serverOrigin = account.api.origin.toString().removeSuffix("/"),
                accountIdentity = account.storage.identity,
                deviceId = binding.id,
                botProfile = profile,
            )
        activeSubject = subject
        val liveStore = grantStore
        val liveCoordinator = grantCoordinator ?: liveStore?.let { MobileExecutionCoordinator(it) }
        val availableCalendars = readAvailableCalendars()
        val activeWire =
            liveStore?.let { store ->
                evaluateConnectorBackgroundEligibility(
                    store = store,
                    subject = subject,
                    screenUnlocked = phone.unlocked(),
                    availableCalendarIds = availableCalendars.keys,
                    calendarAliasResolver = { id, writable ->
                        ConnectorCalendarAlias(
                            id = id,
                            title = availableCalendars[id]?.name ?: if (writable) "已授权日历" else "手机日历",
                            writable = writable,
                        )
                    },
                ).wireRegistration
            }
        if (actionScope != null) {
            val device = LocalMobileActionDevice(context, account, profile, binding, actionScope)
            check(device.permitted())
            val window = requireNotNull(actionWindow)
            val persistentActive = window.isIndefinite || allowBackground
            val flow = MobileActionFlow(actionScope, device, requireNotNull(confirmAction), clock, expires = window.expires)
            // Allow only revocation in cleanup, even if the screen is already locked.
            val revoker =
                account.api.mobileConnector(profile) {
                    check(account.api.reminderOwner(account.storage.key) == account.reminderOwner)
                }
            try {
                if (!persistentActive) {
                    withContext(Dispatchers.IO) { enrollment.temporary(binding.id) }
                }
                checkAccess()
                if (activeWire != null && activeWire.grants.isNotEmpty()) {
                    client.register(binding, activeWire)
                } else {
                    client.register(binding, alias, write = actionScope.grant)
                }
                if (persistentActive) {
                    withContext(Dispatchers.IO) { enrollment.acknowledge(binding.id, withdrawn = false) }
                }
                if (liveStore != null && liveCoordinator != null) {
                    attachBackgroundConnectorBinding(
                        subject = subject,
                        binding = binding,
                        client = client,
                        store = liveStore,
                        coordinator = liveCoordinator,
                        onAuthExpired = { window.close() },
                    )
                }
                checkAccess()
                onRegistered(clock())
                if (window.isIndefinite) {
                    listen(client, binding, alias, status, confirm, flow)
                } else {
                    withTimeoutOrNull(window.remaining(clock())) {
                        listen(client, binding, alias, status, confirm, flow)
                    }
                }
            } finally {
                val shouldKeepPersistent =
                    persistentActive &&
                        window.isActive(clock()) &&
                        !shouldTeardownConnectorOnPause(
                            windowAllowBackground = allowBackground || window.policy.allowBackground,
                            store = liveStore,
                            subject = subject,
                        )
                if (shouldKeepPersistent) {
                    runCatching { MobileConnectorBackgroundService.startIfEligible(context) }
                } else {
                    window.close()
                    MobileConnectorBackgroundRegistry.clearBinding(subject)
                    MobileConnectorBackgroundService.stop(context)
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching {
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
            MobileConnectorBackgroundRegistry.clearBinding(subject)
            MobileConnectorBackgroundService.stop(context)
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
        if (liveStore != null && liveCoordinator != null) {
            attachBackgroundConnectorBinding(
                subject = subject,
                binding = binding,
                client = client,
                store = liveStore,
                coordinator = liveCoordinator,
            )
        }
        withContext(Dispatchers.IO) { enrollment.acknowledge(binding.id, withdrawn = false) }
        checkAccess()
        listen(client, binding, alias, status, confirm, null)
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
        onAuthExpired: () -> Unit = {},
    ) {
        val calendarBackend = AndroidCalendarProviderBackend(context)
        val contactsBackend = AndroidContactsProviderBackend(context)
        val remindersFile =
            File(
                context.applicationContext.noBackupFilesDir,
                "mobile-reminders-v2-${subject.storageKey()}.json",
            )
        val dispatcher =
            MobileBackgroundRequestDispatcher(
                subject = subject,
                store = store,
                coordinator = coordinator,
                calendarExecutor = MobileCalendarExecutor(calendarBackend),
                remindersExecutor = MobileRemindersExecutor(FileMobileRemindersStore(remindersFile)),
                contactsExecutor = MobileContactsExecutor(contactsBackend),
                healthExecutor = MobileHealthConnectExecutor(AndroidHealthConnectBackend(context)),
                locationSource = LocalMobileLocationSource(context),
                calendarReadPermitted = calendarBackend::hasReadPermission,
                calendarWritePermitted = calendarBackend::hasWritePermission,
                contactsReadPermitted = contactsBackend::hasReadPermission,
                availableCalendarIds = { readAvailableCalendars().keys },
            )
        val transport =
            dispatcher.asBackgroundTransport(
                client = client,
                binding = binding,
            )
        MobileConnectorBackgroundRegistry.attachBinding(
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
            ),
        )
    }

    private suspend fun listen(
        client: MobileConnectorClient,
        binding: MobileBinding,
        alias: String?,
        status: (String?) -> Unit,
        confirm: suspend (MobileCalendarReview) -> Boolean,
        actions: MobileActionFlow?,
    ) {
        val effects = actions?.let { MobileEffectLedger(context, account.storage, profile) }
        val processor =
            MobileRequestProcessor(alias, clock, ::checkAccess, confirm, location) { range ->
                checkProfile()
                read(requireNotNull(calendar), range)
            }
        while (true) {
            currentCoroutineContext().ensureActive()
            // Avoid concurrent duplicate POST /devices/{id}/pending polling when background service owns the runtime.
            if (MobileConnectorBackgroundRegistry.isServiceRuntimeActive()) {
                delay(3000)
                continue
            }
            val started = clock()
            deadline = started + MOBILE_REPLY_MILLIS
            val tasks = client.claim(binding)
            for (task in tasks) {
                currentCoroutineContext().ensureActive()
                checkAccess()
                val seen = withContext(Dispatchers.IO) { receipts.previous(binding, task) }
                if (seen != null) {
                    client.verifyReceipt(binding, seen)
                    continue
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
                        if (writing && succeeded) check(requireNotNull(effects).settle(binding.effectKey(profile, task)))
                    }
                    if (actions != null) actionStatus(outcome)
                    status(
                        when {
                            actions != null -> null
                            result.get("status") == "failed" -> "未能读取所选日历"
                            else -> null
                        },
                    )
                    if (effects?.unconfirmed != null) return
                } finally {
                    location?.finish()
                }
            }
            deadline = Long.MAX_VALUE
            delay(3000)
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

/**
 * Policy-gated headless background dispatcher wiring real V.1/V.3 Android executors
 * ([MobileCalendarExecutor], [MobileRemindersExecutor], [MobileContactsExecutor],
 * [MobileHealthConnectExecutor], and [MobileLocationSource]) through [MobileGrantPolicyEngine]
 * and [MobileExecutionCoordinator].
 *
 * Only executes autonomously when [MobileGrantPolicyEngine.evaluate] returns
 * [MobileGrantDecision.AllowAutonomous] with `inForeground = false`, live `screenUnlocked`,
 * OS permission check, and valid revocation fencing; otherwise fails closed with `"unavailable"`.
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
) {
    fun asBackgroundTransport(
        client: MobileConnectorClient,
        binding: MobileBinding,
        deviceName: String = "Hermes Android",
    ): ConnectorBackgroundTransport =
        client.asBackgroundTransport(binding, deviceName) { request, screenUnlocked ->
            val payload = execute(request, screenUnlocked)
            client.completeV2(binding, request, payload)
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
        }

    suspend fun execute(
        request: MobileClaimedRequest,
        screenUnlocked: Boolean,
    ): MobileDeviceResultPayload {
        val opName = request.operation.trim().lowercase()
        val mapping =
            operationMapping(opName)
                ?: return MobileDeviceResultPayload(status = "unavailable", error = "不支持的后台操作：$opName")
        val (capability, opType) = mapping
        val nowMs = clockWallMs()
        val osPermitted =
            when (capability) {
                MobileCapability.CALENDAR ->
                    if (opType == MobileOperationType.READ) calendarReadPermitted() else calendarWritePermitted()
                MobileCapability.REMINDERS -> true
                MobileCapability.CONTACTS -> contactsReadPermitted()
                MobileCapability.HEALTH -> healthExecutor.availability() == HealthConnectAvailability.Available
                MobileCapability.LOCATION -> locationSource.permission() != null
                else -> false
            }

        val accessRequest =
            buildAccessRequest(
                request = request,
                capability = capability,
                opType = opType,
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
                        autonomous = true,
                        scopeSummary = opName,
                        status = MobileExecutionStatus.DENIED,
                        error = decision.detail,
                    )
                    return MobileDeviceResultPayload(status = "unavailable", error = decision.detail)
                }
                is MobileGrantDecision.RequireConfirmation -> {
                    coordinator.recordStandalone(
                        request = accessRequest,
                        grantId = decision.grant?.grantId,
                        autonomous = true,
                        scopeSummary = opName,
                        status = MobileExecutionStatus.DENIED,
                        error = decision.detail,
                    )
                    return MobileDeviceResultPayload(status = "unavailable", error = decision.detail)
                }
            }

        val handle =
            coordinator.begin(
                request = accessRequest,
                grant = allowed.grant,
                autonomous = true,
                scopeSummary = opName,
                initialStatus = MobileExecutionStatus.RUNNING,
            ) ?: return MobileDeviceResultPayload(status = "unavailable", error = "请求所属授权已撤销，拒绝执行")

        if (!coordinator.consumeOnceGrantIfNeeded(handle, nowMs)) {
            coordinator.completeFailed(handle, "单次授权已被使用或失效", MobileExecutionStatus.DENIED, clockWallMs())
            return MobileDeviceResultPayload(status = "unavailable", error = "单次授权已被使用或失效")
        }

        return try {
            val data =
                withContext(Dispatchers.IO) {
                    dispatchToExecutor(opName, request.arguments, allowed.grant)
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
            MobileDeviceResultPayload(status = "succeeded", data = data)
        } catch (cancelled: CancellationException) {
            coordinator.completeFailed(
                handle,
                "后台任务已取消",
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
            val msg = error.message ?: "后台执行失败"
            coordinator.completeFailed(handle, msg, MobileExecutionStatus.FAILED, clockWallMs())
            MobileDeviceResultPayload(status = "failed", error = msg)
        }
    }

    private suspend fun dispatchToExecutor(
        opName: String,
        arguments: JSONObject,
        grant: MobileCapabilityGrant,
    ): JSONObject {
        val allowedCalendars =
            if (grant.dataScope.allCalendars) {
                grant.dataScope.calendarIds + availableCalendarIds()
            } else {
                grant.dataScope.calendarIds
            }
        return when (opName) {
            "calendar.events" -> {
                val raw = calendarExecutor.executeWireEvents(arguments, allowedCalendars)
                if (grant.dataScope.calendarDetailLevel == CalendarDetailLevel.BUSY_ONLY) {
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
                                start = arguments.optString("start").takeIf { it.isNotBlank() }?.let { OffsetDateTime.parse(it).toInstant() },
                                end = arguments.optString("end").takeIf { it.isNotBlank() }?.let { OffsetDateTime.parse(it).toInstant() },
                                notes = arguments.optString("notes").takeIf { arguments.has("notes") && !arguments.isNull("notes") },
                                clearNotes = arguments.has("notes") && arguments.isNull("notes"),
                                location = arguments.optString("location").takeIf { arguments.has("location") && !arguments.isNull("location") },
                                clearLocation = arguments.has("location") && arguments.isNull("location"),
                                calendarId = arguments.optString("calendar_id").takeIf { it.isNotBlank() },
                                allDay = if (arguments.has("all_day") && !arguments.isNull("all_day")) arguments.optBoolean("all_day") else null,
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
            "contacts.search" -> contactsExecutor.executeWireSearch(arguments, grant.dataScope.contactFields)
            "health.summary" -> healthExecutor.executeWireSummary(arguments, grant.dataScope.healthReadMetrics)
            "health.log" -> healthExecutor.executeWireLog(arguments, grant.dataScope.healthWriteMetrics)
            "location.current" -> {
                val osPrec = checkNotNull(locationSource.permission()) { "定位权限未授予" }
                val grantPrec = checkNotNull(grant.dataScope.locationPrecision.toPhonePrecision()) { "位置共享未授权" }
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
        screenUnlocked: Boolean,
        osPermitted: Boolean,
        nowWallMs: Long,
    ): MobileActionAccessRequest {
        val args = request.arguments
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
                        args.optString("calendar_id").trim().takeIf { it.isNotEmpty() }?.let { add(it) }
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
                            val m = arr.optJSONObject(i)?.optString("metric")?.trim()?.lowercase().orEmpty()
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
            requestedContactFields = contactFields,
            requestedHealthMetrics = healthMetrics,
            requestedLocationPrecision = requestedPrecision,
            inForeground = false,
            screenUnlocked = screenUnlocked,
            osPermissionGranted = osPermitted,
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
            "contacts.search" -> MobileCapability.CONTACTS to MobileOperationType.READ
            "health.summary" -> MobileCapability.HEALTH to MobileOperationType.READ
            "health.log" -> MobileCapability.HEALTH to MobileOperationType.CREATE
            "location.current" -> MobileCapability.LOCATION to MobileOperationType.READ
            else -> null
        }
}
