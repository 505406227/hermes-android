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
import java.time.Instant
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
) {
    @Volatile private var deadline = Long.MAX_VALUE
    private val listening = calendar != null || location != null || actionScope != null
    private val phone = AndroidPhoneLock(context)
    var verifiedProfile: PhoneProfileAccess? = null
        private set

    init {
        require(actionScope == null || calendar == null && location == null && confirmAction != null)
        require((actionScope == null) == (actionWindow == null))
    }

    private fun checkAccess() {
        check(account.api.reminderOwner(account.storage.key) == account.reminderOwner)
        check(phone.unlocked())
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
    suspend fun checkAvailability(): String {
        require(!listening)
        checkAccess()
        val version = account.api.mobileConnector(profile, ::checkAccess).setup()
        checkProfile()
        checkAccess()
        verifiedProfile =
            account.api.nativeGateway
                .phoneProfileAccess(profile)
                .also { check(it.current) }
        return version
    }

    suspend fun checkServerPush(): ServerPushConfiguration {
        val version = checkAvailability()
        if (!supportsMobileActions(version)) throw MobileSetupProblem("连接器版本不支持检查推送", SharingAvailability.ReadOnly)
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
            client.setup()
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
        val version = client.setup()
        if (actionScope != null && !supportsMobileActions(version)) {
            throw MobileSetupProblem("当前版本不支持逐次确认的写入请求", SharingAvailability.ReadOnly)
        }
        checkProfile()
        checkAccess()
        val binding = withdrawing ?: prepareBinding()
        if (actionScope != null) {
            val device = LocalMobileActionDevice(context, account, profile, binding, actionScope)
            check(device.permitted())
            val window = requireNotNull(actionWindow)
            val flow = MobileActionFlow(actionScope, device, requireNotNull(confirmAction), clock, expires = window.expires)
            // Allow only revocation in cleanup, even if the screen is already locked.
            val revoker =
                account.api.mobileConnector(profile) {
                    check(account.api.reminderOwner(account.storage.key) == account.reminderOwner)
                }
            try {
                withContext(Dispatchers.IO) { enrollment.temporary(binding.id) }
                checkAccess()
                client.register(binding, alias, write = actionScope.grant)
                checkAccess()
                onRegistered(clock())
                withTimeoutOrNull(window.remaining(clock())) {
                    listen(client, binding, alias, status, confirm, flow)
                }
            } finally {
                window.close()
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching {
                        enrollment.prepare(binding.id, withdrawing = true)
                        revoker.register(binding, null)
                        enrollment.acknowledge(binding.id, withdrawn = true)
                    }
                }
            }
            return@use
        }
        client.register(binding, alias, location != null)
        withContext(Dispatchers.IO) { enrollment.acknowledge(binding.id, withdrawn = !listening) }
        checkAccess()
        if (!listening) return@use
        listen(client, binding, alias, status, confirm, null)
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
