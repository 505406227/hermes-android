package app.hermes.android

import android.Manifest
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.format.DateTimeFormatter

@Composable
internal fun MobileSharingPanel(profile: String?) {
    val account = DashboardSessions.get(LocalContext.current).account
    if (account == null || profile == null) {
        Text("请先登录并选择 Bot")
        return
    }
    val context = LocalContext.current
    val source = remember(context) { LocalCalendarSource(context) }
    key(account, profile) { MobileSharingControls(account, profile, source) }
}

private enum class SharingOperation(
    val stopLabel: String,
) {
    ListCalendars("取消读取"),
    Verify("取消核对"),
    Listen("停止接收"),
    Withdraw("停止等待"),
    WithdrawLegacy("停止等待"),
}

internal enum class SharingAvailability(val problem: String? = null) {
    Ready,
    NotSupported("此 Bot 暂不支持共享"),
    Denied("这个账号没有共享权限"),
    Offline("暂时无法连接"),
}

internal fun sharingAvailabilityFailure(error: Exception): SharingAvailability =
    when {
        error is MobileSetupProblem -> SharingAvailability.NotSupported
        error is ApiException && error.httpCode in listOf(401, 403) -> SharingAvailability.Denied
        error is ApiException && error.httpCode in listOf(404, 405, 501) -> SharingAvailability.NotSupported
        else -> SharingAvailability.Offline
    }

private class MobileConsent(
    val review: MobileCalendarReview,
    val calendar: String,
    val decision: CompletableDeferred<Boolean> = CompletableDeferred(),
)

private class SharingScope(
    val calendar: DeviceCalendar?,
    val location: Boolean,
    val write: MobileActionScope? = null,
) {
    init {
        require(if (write != null) calendar == null && !location else calendar != null || location)
    }

    val description =
        listOfNotNull(
            calendar?.let { "${it.name} · 仅忙闲" },
            "位置".takeIf { location },
            write?.label,
        ).joinToString("、")
}

@Composable
internal fun MobileSharingControls(
    account: DashboardAccount,
    profile: String,
    source: MobileCalendarSource,
    locationSource: MobileLocationSource? = null,
) {
    val context = LocalContext.current
    val lifecycle = (LocalActivity.current as? LifecycleOwner)?.lifecycle ?: return
    val scope = rememberCoroutineScope()
    val location = locationSource ?: remember(context) { LocalMobileLocationSource(context) }
    val consent = remember(account, profile) { MobileLocationConsent() }
    val actionConsent = remember(account, profile) { MobileActionConsent() }
    val ledger = remember(account, profile) { MobileEffectLedger(context, account.storage, profile) }
    var actionStatus by remember(account, profile) { mutableStateOf<String?>(null) }
    var unconfirmedAction by remember(ledger) { mutableStateOf(ledger.unconfirmed) }
    var writeSupported by remember(account, profile) { mutableStateOf(false) }
    var includeLocation by remember { mutableStateOf(false) }
    var replacing by remember { mutableStateOf<SharingScope?>(null) }
    var activeScope by remember { mutableStateOf<SharingScope?>(null) }
    val registration = remember(account, profile) { MobileRegistration(context, account.storage, profile, false) }
    val receipts = remember(account, profile) { MobileReceiptLog(context, account.storage, profile) }
    val previous = remember(account) { LocalDataMigration(context).previousAccount(account.storage) }
    val legacy = remember(account, profile) { MobileRegistration(context, account.storage, profile, true) }
    var showPrevious by remember { mutableStateOf(false) }
    var calendars by remember { mutableStateOf(emptyList<DeviceCalendar>()) }
    val unconfirmed = "上次共享结果未知，核对时不会重新读取手机数据。"

    fun idleStatus(): String? =
        when {
            registration.withdrawalPending -> checkNotNull(registration.status)
            receipts.hasPending -> unconfirmed
            else -> registration.status ?: legacy.status
        }

    var status by remember { mutableStateOf(idleStatus()) }
    var operation by remember { mutableStateOf(SharingOperation.ListCalendars) }
    var availability by remember { mutableStateOf<SharingAvailability?>(null) }
    var attempt by remember { mutableStateOf(0) }
    var pending by remember { mutableStateOf<MobileConsent?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }

    fun stop() {
        job?.cancel()
        pending = null
        consent.cancel()
        actionConsent.stop()
        replacing = null
        showPrevious = false
        if (activeScope != null) includeLocation = false
        activeScope = null
        calendars = emptyList()
        if (job != null) status = idleStatus()
    }

    DisposableEffect(lifecycle, account) {
        val detach = account.attachView(::stop)
        val lock = AndroidPhoneLock(context).observe(::stop)
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) stop() }
        lifecycle.addObserver(observer)
        onDispose {
            detach()
            lock.close()
            lifecycle.removeObserver(observer)
            stop()
        }
    }

    // This read-only check cannot grant permission, register a device or touch the calendar or location.
    // Never gate withdrawal or verification of earlier requests on the result.
    LaunchedEffect(account, profile, lifecycle, attempt, job) {
        if (job != null || receipts.hasPending || registration.withdrawalPending) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (availability == SharingAvailability.Ready) return@repeatOnLifecycle
            val result = try {
                val version = MobileSharingSession(context, account, profile, null, source).checkAvailability()
                ensureActive()
                writeSupported = supportsMobileActions(version)
                SharingAvailability.Ready
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                sharingAvailabilityFailure(error)
            }
            ensureActive()
            if (job == null) availability = result
        }
    }

    fun load() {
        if (job != null || availability != SharingAvailability.Ready || registration.withdrawalPending || receipts.hasPending) return
        operation = SharingOperation.ListCalendars
        status = null
        job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    calendars = withContext(Dispatchers.IO) { source.calendars() }
                    status = if (calendars.isEmpty()) "没有可读取的日历" else idleStatus()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    status = "日历暂时无法读取"
                } finally {
                    job = null
                }
            }
        job?.start()
    }

    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (it) load() else status = "未允许读取日历"
        }

    fun enableLocation() {
        includeLocation = location.permission() != null
        status = if (includeLocation) idleStatus() else "请开启定位并允许在使用时访问位置"
    }

    val locationPermission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            enableLocation()
        }

    fun start(
        action: SharingOperation,
        selection: SharingScope? = null,
    ) {
        if (job != null || lifecycle.currentState != Lifecycle.State.RESUMED) return
        require((action == SharingOperation.Listen) == (selection != null))
        val selected = selection?.calendar
        val flow =
            if (selection?.location == true) {
                if (location.permission() == null) {
                    includeLocation = false
                    status = "位置权限已变化，请重新选择共享范围"
                    return
                }
                consent.flow(location) { status = it }
            } else {
                null
            }
        activeScope = selection
        operation = action
        val withdrawPrevious = action == SharingOperation.WithdrawLegacy
        calendars = emptyList()
        status = when (action) {
            SharingOperation.Withdraw, SharingOperation.WithdrawLegacy -> "正在撤销共享权限"
            else -> null
        }
        job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val session = MobileSharingSession(
                        context, account, profile, selected, source, flow,
                        actionScope = selection?.write, confirmAction = actionConsent::confirm, actionStatus = { actionStatus = it },
                    )
                    if (action == SharingOperation.Verify) {
                        session.verifyPending()
                        status = idleStatus()
                        return@launch
                    }
                    session.run({ status = it }, withdrawPrevious) { review ->
                        val request = MobileConsent(review, requireNotNull(selected).name)
                        pending = request
                        try {
                            request.decision.await()
                        } finally {
                            pending = null
                        }
                    }
                    status = idleStatus() ?: "已停止接收并撤销临时登记".takeIf { selection?.write != null && registration.withdrawn }
                } catch (cancel: CancellationException) {
                    if (selection?.write != null) {
                        status = idleStatus() ?: if (registration.withdrawn) "已停止接收并撤销临时登记" else "已停止接收"
                    }
                    throw cancel
                } catch (_: MissingMobileBinding) {
                    status = "无法确认是否已撤销共享，请在原服务器检查设备权限。"
                } catch (error: Exception) {
                    status =
                        when {
                            action == SharingOperation.Verify -> "仍无法确认上次共享，请稍后重试。"
                            withdrawPrevious && legacy.withdrawalPending -> checkNotNull(legacy.status)
                            registration.withdrawalPending || receipts.hasPending -> idleStatus()
                            error is MobileSetupProblem -> SharingAvailability.NotSupported.problem
                            else -> "共享已停止，请检查网络和系统权限。"
                        }
                } finally {
                    unconfirmedAction = ledger.unconfirmed
                    activeScope = null
                    job = null
                }
            }
        job?.start()
    }

    fun listen(calendar: DeviceCalendar?) {
        if (availability != SharingAvailability.Ready || registration.withdrawalPending || receipts.hasPending) return
        val next = SharingScope(calendar, includeLocation)
        if (registration.deviceId == null || registration.withdrawn) {
            start(SharingOperation.Listen, next)
        } else {
            replacing = next
        }
    }

    SettingsSectionHeader("${account.api.origin.host} · $profile")
    if (availability == SharingAvailability.Ready && !registration.withdrawalPending && !receipts.hasPending) {
        Text(
            "此 Bot 的各个会话都能申请，每次由你确认。离开本页即停止接收，忙闲与位置登记保留至撤销。",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    status?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    actionStatus?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    unconfirmedAction?.let { expected ->
        Text("上次操作或回执未确认。请核对本机日历或应用提醒，勿重复创建。")
        TextButton(enabled = job == null, onClick = {
            if (ledger.settle(expected)) {
                unconfirmedAction = null
                actionStatus = null
            }
        }) { Text("已自行核对，关闭提示") }
    }
    activeScope?.let { Text(it.description) }
    if (job == null) {
        if (receipts.hasPending && !registration.withdrawalPending) {
            OutlinedButton(onClick = { start(SharingOperation.Verify) }) { Text("核对共享结果") }
        } else if (!registration.withdrawalPending && availability == SharingAvailability.Ready) {
            ProfileSettingSwitch(
                title = "接收位置请求",
                checked = includeLocation,
                onCheckedChange = { enabled ->
                    when {
                        !enabled -> includeLocation = false
                        location.permission() != null -> enableLocation()
                        else ->
                            locationPermission.launch(
                                arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION),
                            )
                    }
                },
            )
            if (includeLocation) {
                OutlinedButton(onClick = { listen(null) }) { Text("仅接收位置请求") }
            }
            OutlinedButton(onClick = {
                if (source.permitted()) load() else permission.launch(Manifest.permission.READ_CALENDAR)
            }) { Text("选择日历 · 仅共享忙闲") }
            for (calendar in calendars) {
                OutlinedButton(onClick = { listen(calendar) }) {
                    Text(if (includeLocation) "开始接收 · ${calendar.name} 和位置" else "开始接收 · ${calendar.name}")
                }
            }
            if (unconfirmedAction == null) MobileActionControls(writeSupported) { replacing = SharingScope(null, false, it) }
        } else if (!registration.withdrawalPending) {
            if (availability == null) SettingsProgress()
            availability?.problem?.let { Text(it) }
            if (availability != null) MobileActionControls(enabled = false) {}
            if (availability == SharingAvailability.Offline) {
                TextButton(onClick = { availability = null; attempt++ }) { Text("重试") }
            }
        }
        if (registration.deviceId != null && !registration.withdrawn) {
            TextButton(onClick = { start(SharingOperation.Withdraw) }) {
                Text(if (registration.withdrawalPending) "重试撤销共享权限" else "撤销此 Bot 的共享权限")
            }
        }
        if (previous != null && !legacy.withdrawn) {
            TextButton(onClick = { showPrevious = true }) { Text("撤销旧版共享权限") }
        }
        MobileReminderList(account, profile)
        MobilePushCheck(account, profile, availability == SharingAvailability.Ready && writeSupported) {
            MobileSharingSession(context, account, profile, null, source).checkServerPush()
        }
    } else {
        OutlinedButton(onClick = ::stop) { Text(operation.stopLabel) }
    }
    consent.Dialogs(account.api.origin.host, profile)
    actionConsent.Dialog(account.api.origin.host, profile)
    replacing?.let { next ->
        AlertDialog(
            onDismissRequest = { replacing = null },
            title = { Text(if (next.write != null) "允许 $profile 临时申请？" else "替换 $profile 的共享范围？") },
            text = {
                Text("${account.api.origin.host}\n\n${next.description}\n\n" +
                    if (next.write != null) {
                        "仅本页前台接收 5 分钟，每次操作单独确认。结果会进入该 Bot 会话，可能发给模型服务。" +
                            "将替换原共享范围，旧请求和结果可能失效。" +
                            "停止、锁屏或到期后尝试撤销临时登记，服务器会清除本次请求结果。已设置的日程与提醒保留。"
                    } else "原有请求和结果可能失效。")
            },
            confirmButton = {
                TextButton(onClick = {
                    replacing = null
                    start(SharingOperation.Listen, next)
                }) { Text(if (next.write != null) "临时接收申请" else "替换并接收") }
            },
            dismissButton = { TextButton(onClick = { replacing = null }) { Text("取消") } },
        )
    }
    if (showPrevious) {
        AlertDialog(
            onDismissRequest = { showPrevious = false },
            title = { Text("撤销旧版共享权限？") },
            text = {
                Text(
                    "${account.api.origin.host} · ${account.api.authProvider.orEmpty()} · $profile\n" +
                        "仅在此前用同一账号向此 Bot 共享过日历时继续。服务器可能保留或新增一条没有权限的设备记录。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showPrevious = false
                    start(SharingOperation.WithdrawLegacy)
                }) { Text("撤销") }
            },
            dismissButton = { TextButton(onClick = { showPrevious = false }) { Text("取消") } },
        )
    }
    pending?.let { request ->
        val range = request.review.range
        val seconds = secondsRemaining(request.review.deadline)
        val format = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss XXX").withZone(range.zone)
        val from = format.format(Instant.ofEpochMilli(range.start))
        val until = format.format(Instant.ofEpochMilli(range.end))
        AlertDialog(
            onDismissRequest = { request.decision.complete(false) },
            title = { Text("向 $profile 共享本次忙闲？") },
            text = {
                Text(
                    "${account.api.origin.host} · ${request.calendar}\n$from\n至 $until\n仅发送忙闲和时区 · $seconds 秒",
                )
            },
            confirmButton = { TextButton(enabled = seconds > 0L, onClick = { request.decision.complete(true) }) { Text("仅允许这次") } },
            dismissButton = { TextButton(onClick = { request.decision.complete(false) }) { Text("拒绝") } },
        )
    }
}
