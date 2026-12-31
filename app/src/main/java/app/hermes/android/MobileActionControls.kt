package app.hermes.android

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId

internal class MobileActionConsent {
    private class Request(
        val review: MobileActionReview,
        val decision: CompletableDeferred<Boolean> = CompletableDeferred(),
    )

    private var pending by mutableStateOf<Request?>(null)

    fun stop() {
        pending?.decision?.complete(false)
        pending = null
    }

    suspend fun confirm(review: MobileActionReview): Boolean {
        check(pending == null)
        val request = Request(review)
        pending = request
        return try {
            request.decision.await()
        } finally {
            if (pending === request) pending = null
        }
    }

    @Composable
    fun Dialog(
        host: String,
        profile: String,
    ) {
        val request = pending ?: return
        SelfAppControlGuard.ProtectScreen()
        val seconds = secondsRemaining(request.review.deadline)
        SettingsConfirmDialog(
            title = request.review.title,
            confirmLabel = "仅允许这次 · $seconds 秒",
            cancelLabel = "拒绝",
            confirmEnabled = seconds > 0L,
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            body = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("$host · $profile\n此 Bot 的其他会话也可能申请。\n${request.review.details}")
                }
            },
            onConfirm = { request.decision.complete(true) },
            onDismiss = { request.decision.complete(false) },
        )
    }
}

@Composable
internal fun MobileActionControls(
    enabled: Boolean,
    checking: Boolean = false,
    select: (MobileActionScope) -> Unit,
) {
    val context = LocalContext.current
    val resume = rememberProfileResumeRevision()
    val scope = rememberCoroutineScope()
    val reminders = remember(context) { MobileReminders(context) }
    var message by remember { mutableStateOf<String?>(null) }
    var calendars by remember(resume, enabled) {
        mutableStateOf<List<WritableCalendar>>(emptyList())
    }
    var reading by remember(resume, enabled) { mutableStateOf(false) }
    var readAfterGrant by remember { mutableStateOf(false) }
    var permissionsChanged by remember { mutableIntStateOf(0) }
    val notifications =
        remember(resume, permissionsChanged) {
            notificationAvailable(context, MOBILE_REMINDER_CHANNEL)
        }
    val precise = remember(resume, permissionsChanged) { reminders.exactAllowed() }

    fun load() {
        if (reading || !enabled) return
        reading = true
        scope.launch {
            try {
                calendars = withContext(Dispatchers.IO) { context.writableMobileCalendars() }
                message = if (calendars.isEmpty()) "没有可写入的日历。也可以从聊天日程卡打开系统编辑器。" else null
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                message = "无法核实可写日历。也可以从聊天日程卡打开系统编辑器。"
            } finally {
                reading = false
            }
        }
    }
    val calendarRequest =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (context.canWriteMobileCalendar()) {
                readAfterGrant = true
            } else {
                message =
                    "未允许日历读写。聊天日程卡仍可打开系统编辑器。"
            }
        }
    LaunchedEffect(readAfterGrant, enabled, checking) {
        if (readAfterGrant && !checking) {
            readAfterGrant = false
            if (enabled && context.canWriteMobileCalendar()) load()
        }
    }
    val notificationRequest =
        rememberNotificationRequest(MOBILE_REMINDER_CHANNEL) {
            permissionsChanged++
            message = if (it) "已允许通知，请再核对定时权限。" else "没有通知权限，不能接收应用计时请求。"
        }
    SettingsSectionHeader("逐次确认的手机操作")
    if (enabled) {
        Text("选择范围后前往此 Bot 的私聊接收请求，每次操作单独确认。", style = MaterialTheme.typography.bodySmall)
    }
    OutlinedButton(enabled = enabled && !reading, onClick = {
        if (context.canWriteMobileCalendar()) {
            load()
        } else {
            calendarRequest.launch(
                arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR),
            )
        }
    }) { Text("选择可写日历 · 仅新增日程") }
    for (calendar in calendars) {
        OutlinedButton(enabled = enabled, onClick = {
            select(MobileActionScope(calendar))
        }) { Text(calendar.label) }
    }
    Text(
        "应用提醒（单次或按星期重复）与倒计时使用本应用的通知，不更改系统闹钟。静音、关机、重启或撤销权限可能影响提醒。",
        style = MaterialTheme.typography.bodySmall,
    )
    Text(
        "切换或退出账号会收起已显示的提醒。到期时若原账号未在使用，手机不发通知。返回原账号核对 Bot 后可查看最近 24 小时的记录。",
        style = MaterialTheme.typography.bodySmall,
    )
    if (enabled && !notifications) {
        TextButton(onClick = {
            reminders.prepareChannel()
            notificationRequest()
        }) { Text("允许本应用发送提醒通知") }
    } else if (enabled && !precise) {
        TextButton(onClick = {
            try {
                context.startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        Uri.parse("package:${context.packageName}"),
                    ),
                )
            } catch (_: Exception) {
                message = "无法打开系统定时授权页，请在系统设置中检查闹钟和提醒。"
            }
        }) { Text("检查系统的闹钟和提醒权限") }
    }
    OutlinedButton(enabled = enabled && notifications && precise, onClick = {
        reminders.prepareChannel()
        if (reminders.permitted()) select(MobileActionScope()) else message = "当前手机无法设置提醒"
    }) { Text("接收应用提醒与倒计时请求") }
    if (enabled && (!notifications || !precise)) {
        TextButton(onClick = {
            try {
                context.startActivity(Intent(AlarmClock.ACTION_SHOW_TIMERS))
            } catch (_: Exception) {
                message = "没有可用的系统计时器，可直接打开手机时钟。"
            }
        }) { Text("自己在系统时钟里设置") }
    }
    message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

/** Manual cancellation remains local and available even without a working connector. */
@Composable
internal fun MobileReminderList(
    account: DashboardAccount,
    profile: String,
    verified: PhoneProfileAccess?,
) {
    val context = LocalContext.current
    val owner = remember(account, profile) { mobileReminderOwner(account, profile) }
    val reminders = remember(context) { MobileReminders(context) }
    val scope = rememberCoroutineScope()
    val resume = rememberProfileResumeRevision()
    val dashboard = remember(context) { DashboardSessions.get(context) }
    val phone = remember(context) { AndroidPhoneLock(context) }
    var snapshot by remember(owner, resume) { mutableStateOf(MobileReminderSnapshot()) }
    var access by remember(owner, resume, verified) { mutableStateOf(verified) }
    var checking by remember(owner, resume, verified) { mutableStateOf(false) }
    var selected by remember(owner, resume) { mutableStateOf<String?>(null) }
    var revision by remember(owner) { mutableIntStateOf(0) }
    var problem by remember(owner) { mutableStateOf<String?>(null) }

    fun current() = dashboard.account === account && account.signedInForReminders()
    DisposableEffect(reminders) {
        val observer = reminders.observe { revision++ }
        val lock =
            phone.observe {
                access = null
                selected = null
            }
        onDispose {
            observer.close()
            lock.close()
        }
    }
    LaunchedEffect(access) {
        val grant = access ?: return@LaunchedEffect
        grant.awaitRevocation()
        if (access === grant) {
            access = null
            selected = null
        }
    }
    LaunchedEffect(owner, resume, revision) {
        while (current()) {
            try {
                snapshot = withContext(Dispatchers.IO) { reminders.snapshot(owner) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                snapshot = MobileReminderSnapshot()
                problem = "无法核对本应用的提醒，请稍后重试。"
                break
            }
            val now = System.currentTimeMillis()
            val elapsed = SystemClock.elapsedRealtime()
            val next =
                listOfNotNull(
                    snapshot.active.minOfOrNull { it.atMillis(now, elapsed) },
                    snapshot.awaitingDelivery.minOfOrNull { it.atMillis(now, elapsed) + MOBILE_REMINDER_RETENTION },
                    snapshot.recent.minOfOrNull { it.closedAt + MOBILE_REMINDER_RETENTION },
                ).minOrNull() ?: break
            delay((next - now).coerceIn(1_000L, 60_000L))
        }
    }
    if (!current()) return
    problem?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (snapshot.cancellable.isEmpty() && snapshot.recent.isEmpty()) return
    SettingsSectionHeader("本机提醒 · $profile")
    Text(account.api.origin.toString(), style = MaterialTheme.typography.bodySmall)
    val reveal = access?.current == true && phone.unlocked()
    if (!reveal) {
        Text("请核对原账号和 Bot 后查看事项。仍待处理的提醒可按编号取消。")
        TextButton(enabled = !checking, onClick = {
            checking = true
            scope.launch {
                try {
                    check(current() && phone.unlocked())
                    val grant = account.verifyReminderBot(profile)
                    check(current() && phone.unlocked() && grant.current)
                    access = grant
                    problem = null
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    problem = "无法核对原 Bot，请检查权限与网络。"
                } finally {
                    checking = false
                }
            }
        }) { Text(if (checking) "正在核对…" else "核对原账号和 Bot") }
    }
    for (item in snapshot.cancellable) {
        val presentation =
            item.cancelPresentation(
                revealed = reveal,
                zone = ZoneId.systemDefault(),
                now = System.currentTimeMillis(),
                elapsed = SystemClock.elapsedRealtime(),
            )
        Text(presentation.rowText)
        TextButton(onClick = { selected = item.id }) { Text(presentation.buttonLabel) }
        if (selected == item.id) {
            SettingsConfirmDialog(
                title = presentation.dialogTitle,
                impact = presentation.dialogImpact,
                confirmLabel = "确认取消",
                cancelLabel = "保留",
                destructive = true,
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                onConfirm = {
                    selected = null
                    scope.launch {
                        val cancelled =
                            try {
                                withContext(Dispatchers.IO) {
                                    reminders.cancel(owner, item.id) {
                                        check(
                                            current() && phone.unlocked(),
                                        )
                                    }
                                }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                false
                            }
                        problem = if (cancelled) null else "未能确认取消，提醒可能已经处理。"
                        revision++
                    }
                },
                onDismiss = { selected = null },
            )
        }
    }
    if (reveal && snapshot.recent.isNotEmpty()) {
        SettingsSectionHeader("最近 24 小时 · 最多 32 条")
        for (row in snapshot.recent) {
            if (row.recent(System.currentTimeMillis())) Text(row.summary(ZoneId.systemDefault()))
        }
    }
}
