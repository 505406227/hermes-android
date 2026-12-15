package app.hermes.android

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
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
) {
    @Volatile private var deadline = Long.MAX_VALUE
    private val listening = calendar != null || location != null

    private fun checkAccess() {
        check(account.api.reminderOwner(account.storage.key) == account.reminderOwner)
        check(!context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        check(calendar == null || source.permitted())
        check(location == null || location.permitted())
        location?.checkTransfer()
        check(clock() < deadline)
    }

    private suspend fun checkProfile() {
        val directory = account.api.nativeGateway.profileDirectory()
        if (profile !in directory.profiles) throw MobileSetupProblem("当前账号无法使用此 Bot")
    }

    private val receipts = MobileReceiptLog(context, account.storage, profile)

    /** Read-only. Never opens the keystore, asks for OS permissions or publishes a device. */
    suspend fun checkAvailability(): String {
        require(!listening)
        checkAccess()
        val version = account.api.mobileConnector(profile, ::checkAccess).setup()
        checkProfile()
        checkAccess()
        return version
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
        status: (String) -> Unit,
        withdrawPrevious: Boolean = false,
        confirm: suspend (MobileCalendarReview) -> Boolean,
    ) = receiver.use {
        require(!withdrawPrevious || !listening)
        val enrollment = MobileRegistration(context, account.storage, profile, withdrawPrevious)
        val client = account.api.mobileConnector(profile, ::checkAccess)
        val alias = calendar?.let { UUID.randomUUID().toString() }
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
        checkProfile()
        checkAccess()
        val binding = withdrawing ?: prepareBinding()
        client.register(binding, alias, location != null)
        withContext(Dispatchers.IO) { enrollment.acknowledge(binding.id, withdrawn = !listening) }
        checkAccess()
        status(
            when {
                withdrawPrevious -> "旧版登记已应答撤权，设备记录仍保留"
                !listening -> "远端已应答撤权，设备记录仍保留"
                else -> "连接器 $version 已应答登记，等待 $profile 请求"
            },
        )
        if (!listening) return@use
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
                    val result = processor.process(task, started, ::checkProfile)
                    checkAccess()
                    val succeeded = result.get("status") == "succeeded"
                    if (succeeded) checkProfile()
                    checkAccess()
                    val receipt = withContext(Dispatchers.IO) { receipts.prepare(binding, task, result) }
                    checkAccess()
                    client.complete(binding, task, result)
                    withContext(Dispatchers.IO) { receipts.settle(binding, receipt) }
                    status(
                        when {
                            !succeeded -> "本次未共享，继续等待请求"
                            task.operation == "location.current" -> "已返回位置，继续等待请求"
                            else -> "已返回忙闲，继续等待请求"
                        },
                    )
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
