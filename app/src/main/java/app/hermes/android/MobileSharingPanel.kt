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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    Check("取消检查"),
    ListCalendars("取消读取"),
    Verify("取消核对"),
    Listen("停止本机监听"),
    Withdraw("停止等待撤权"),
    WithdrawLegacy("停止等待旧版撤权"),
}

private fun connectorProblem(error: Exception): String =
    when (error) {
        is MobileSetupProblem -> error.explanation
        is ApiException ->
            when (error.httpCode) {
                401, 403 -> "当前账号没有连接器访问权限，请核对登录和授权"
                404 -> "此服务器未提供可用的手机连接器入口"
                else -> "暂时无法核实连接器，请检查服务器和网络"
            }
        else -> "未能核实连接器，请检查网络或稍后重试"
    }

private class MobileConsent(
    val review: MobileCalendarReview,
    val calendar: String,
    val decision: CompletableDeferred<Boolean> = CompletableDeferred(),
)

private class SharingScope(
    val calendar: DeviceCalendar?,
    val location: Boolean,
) {
    init {
        require(calendar != null || location)
    }

    val description =
        listOfNotNull(
            calendar?.let { "${it.name} · 仅忙闲" },
            "位置 · 每次选精度".takeIf { location },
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
    var includeLocation by remember { mutableStateOf(false) }
    var replacing by remember { mutableStateOf<SharingScope?>(null) }
    var activeScope by remember { mutableStateOf<SharingScope?>(null) }
    val registration = remember(account, profile) { MobileRegistration(context, account.storage, profile, false) }
    val receipts = remember(account, profile) { MobileReceiptLog(context, account.storage, profile) }
    val previous = remember(account) { LocalDataMigration(context).previousAccount(account.storage) }
    val legacy = remember(account, profile) { MobileRegistration(context, account.storage, profile, true) }
    var showPrevious by remember { mutableStateOf(false) }
    var calendars by remember { mutableStateOf(emptyList<DeviceCalendar>()) }
    val unconfirmed = "上次回执待核对。只查询原请求，不会再次读取手机数据。"

    fun idleStatus(): String =
        when {
            registration.withdrawalPending -> checkNotNull(registration.status)
            receipts.hasPending -> unconfirmed
            else -> registration.status ?: legacy.status ?: "本机未监听"
        }

    var status by remember { mutableStateOf(idleStatus()) }
    var operation by remember { mutableStateOf(SharingOperation.Check) }
    var connection by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<MobileConsent?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }

    fun stop() {
        job?.cancel()
        pending = null
        consent.cancel()
        replacing = null
        showPrevious = false
        if (activeScope != null) includeLocation = false
        activeScope = null
        calendars = emptyList()
        connection = null
        if (job != null) status = idleStatus()
    }

    DisposableEffect(lifecycle, account) {
        val detach = account.attachView(::stop)
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) stop() }
        lifecycle.addObserver(observer)
        onDispose {
            detach()
            lifecycle.removeObserver(observer)
            stop()
        }
    }

    fun load() {
        if (job != null || registration.withdrawalPending || receipts.hasPending) return
        operation = SharingOperation.ListCalendars
        job =
            scope.launch {
                try {
                    calendars = withContext(Dispatchers.IO) { source.calendars() }
                    status = if (calendars.isEmpty()) "没有可读取的日历" else "选择一个日历并登记到 $profile"
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    status = "日历暂时无法读取"
                } finally {
                    job = null
                }
            }
    }

    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (it) load() else status = "未允许读取日历"
        }

    fun enableLocation() {
        includeLocation = location.permission() != null
        if (!includeLocation) status = "请开启系统定位并允许在使用时访问位置"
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
        if (action != SharingOperation.Check) calendars = emptyList()
        connection = null
        when (action) {
            SharingOperation.Check -> connection = "正在检查连接器"
            SharingOperation.Verify -> status = "正在核对上次回执"
            SharingOperation.Withdraw, SharingOperation.WithdrawLegacy -> status = "正在撤销远端权限"
            SharingOperation.Listen -> status = "正在检查手机连接器"
            SharingOperation.ListCalendars -> error("Use the local calendar picker")
        }
        job =
            scope.launch {
                try {
                    val session = MobileSharingSession(context, account, profile, selected, source, flow)
                    if (action == SharingOperation.Check) {
                        val version = session.checkAvailability()
                        connection = "连接器 $version · 协议 2 · 可用于 $profile"
                        return@launch
                    }
                    if (action == SharingOperation.Verify) {
                        session.verifyPending()
                        status = "上次回执已确认，未重新读取手机数据"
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
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: MissingMobileBinding) {
                    status = "原安装密钥不可用，无法确认旧设备已撤权。请在原服务器核对登记。"
                } catch (error: Exception) {
                    if (action == SharingOperation.Check) {
                        connection = connectorProblem(error)
                    } else {
                        status =
                            when {
                                action == SharingOperation.Verify -> "上次回执仍未确认。可稍后核对，或撤权后重新选择共享范围。"
                                withdrawPrevious && legacy.withdrawalPending -> checkNotNull(legacy.status)
                                registration.withdrawalPending || receipts.hasPending -> idleStatus()
                                error is MobileSetupProblem -> error.explanation
                                else -> "本机已停止，远端权限未确认。请检查登录、连接器及系统权限后重试"
                            }
                    }
                } finally {
                    activeScope = null
                    job = null
                }
            }
    }

    fun listen(calendar: DeviceCalendar?) {
        val next = SharingScope(calendar, includeLocation)
        if (registration.deviceId == null || registration.withdrawn) {
            start(SharingOperation.Listen, next)
        } else {
            replacing = next
        }
    }

    SettingsSectionHeader("${account.api.origin.host} · $profile")
    SettingsNoticeCard("能使用此 Bot 手机工具的会话都可申请。仅在本页前台逐次确认。日历只返回忙闲和时区。离开后停止监听，远端登记保留。")
    ProfileSettingsRow(
        title = "检查连接器",
        value = connection ?: "只检查兼容性和 Bot 范围，不登记设备或读取手机数据",
        enabled = job == null,
        iconRes = R.drawable.ic_settings,
    ) { start(SharingOperation.Check) }
    Text(status, color = MaterialTheme.colorScheme.primary)
    activeScope?.let { Text(it.description) }
    if (job == null) {
        if (receipts.hasPending && !registration.withdrawalPending) {
            OutlinedButton(onClick = { start(SharingOperation.Verify) }) { Text("核对上次回执") }
        } else if (!registration.withdrawalPending) {
            ProfileSettingSwitch(
                title = "本次接收位置请求",
                supporting = "每次先选精度，再核对内容。与聊天自动附加位置无关。",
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
                OutlinedButton(onClick = { listen(null) }) { Text("仅登记位置并监听") }
            }
            OutlinedButton(onClick = {
                if (source.permitted()) load() else permission.launch(Manifest.permission.READ_CALENDAR)
            }) { Text("选择日历") }
        }
        for (calendar in calendars) {
            OutlinedButton(onClick = { listen(calendar) }) {
                Text(if (includeLocation) "登记并监听 · ${calendar.name} 和位置" else "登记并监听 · ${calendar.name}")
            }
        }
        if (registration.deviceId != null && !registration.withdrawn) {
            TextButton(onClick = { start(SharingOperation.Withdraw) }) {
                Text(if (registration.withdrawalPending) "重试撤销远端共享权限" else "撤销此 Bot 的远端共享权限")
            }
        }
        if (previous != null && !legacy.withdrawn) {
            TextButton(onClick = { showPrevious = true }) { Text("撤销旧版登记") }
        }
    } else {
        OutlinedButton(onClick = ::stop) { Text(operation.stopLabel) }
    }
    consent.Dialogs(account.api.origin.host, profile)
    replacing?.let { next ->
        AlertDialog(
            onDismissRequest = { replacing = null },
            title = { Text("替换 $profile 的共享范围？") },
            text = {
                Text("${account.api.origin.host}\n\n${next.description}\n\n新登记会替换本机原有范围，旧请求和结果可能失效。")
            },
            confirmButton = {
                TextButton(onClick = {
                    replacing = null
                    start(SharingOperation.Listen, next)
                }) { Text("替换并监听") }
            },
            dismissButton = { TextButton(onClick = { replacing = null }) { Text("取消") } },
        )
    }
    if (showPrevious) {
        AlertDialog(
            onDismissRequest = { showPrevious = false },
            title = { Text("核对旧版登记") },
            text = {
                Text(
                    "${account.api.origin.host} · ${account.api.authProvider.orEmpty()} · $profile\n" +
                        "只在确认旧版由此账号向这个 Bot 共享过日历时继续。将用原安装密钥提交空权限。服务器可能保留或新建一条空记录。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showPrevious = false
                    start(SharingOperation.WithdrawLegacy)
                }) { Text("确认撤销旧版权限") }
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
                    "${account.api.origin.host} · ${request.calendar}\n$from\n至 $until\n仅发送忙闲区间和时区。剩余 $seconds 秒。",
                )
            },
            confirmButton = { TextButton(enabled = seconds > 0L, onClick = { request.decision.complete(true) }) { Text("仅允许这次") } },
            dismissButton = { TextButton(onClick = { request.decision.complete(false) }) { Text("拒绝") } },
        )
    }
}
