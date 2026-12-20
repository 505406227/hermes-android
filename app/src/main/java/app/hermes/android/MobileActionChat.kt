package app.hermes.android

import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal val LocalMobileActions = staticCompositionLocalOf<MobileActionChat?> { null }

/** Owned only by the signed-in activity. No saved state, background service or automatic restart. */
internal class MobileActionChat(
    private val account: DashboardAccount,
    private val foreground: () -> Boolean,
    private val destination: (String, Boolean) -> MobileChatPlan?,
) {
    class Request(
        val plan: MobileChatPlan,
        val chat: MobileChatDestination,
        val scope: MobileActionScope,
        val window: MobileActionWindow,
    ) {
        val consent = MobileActionConsent()
        var entered by mutableStateOf(false)
        var status by mutableStateOf<String?>(null)
        var registeredAt by mutableStateOf<Long?>(null)
    }

    var current by mutableStateOf<Request?>(null)
        private set

    fun prepare(
        owner: DashboardAccount,
        profile: String,
        newChat: Boolean = false,
    ): MobileChatPlan? {
        if (owner !== account || current != null || !foreground()) return null
        return destination(profile, newChat)?.takeIf {
            it.owner === owner && it.profile == profile && it.newChat == newChat && it.available()
        }
    }

    fun holdFirstSend(session: SessionState): String? {
        val active = current ?: return null
        if (active.chat.session !== session || session.sessionId != null) return null
        return mobileFirstSendHold(
            active.plan.newChat,
            active.registeredAt,
            SystemClock.elapsedRealtime(),
        )
    }

    fun start(
        plan: MobileChatPlan,
        scope: MobileActionScope,
    ): Boolean {
        val accepted = SystemClock.elapsedRealtime()
        if (current != null || !foreground()) return false
        val chat = plan.open(account) ?: return false
        val window = MobileActionWindow(plan.access, accepted) { foreground() && chat.visible() }
        if (window.remaining(SystemClock.elapsedRealtime()) == 0L) return false
        current = Request(plan, chat, scope, window)
        return true
    }

    fun stop(request: Request) {
        // Close first. A concurrent response or positive button click cannot revive a revoked window.
        request.window.close()
        request.consent.stop()
        if (current === request) current = null
    }

    @Composable
    fun Banner(
        session: SessionState,
        visible: Boolean,
    ) {
        val request = current ?: return
        if (!visible || request.chat.session !== session) return
        DisposableEffect(request) {
            request.entered = true
            onDispose { stop(request) }
        }
        val seconds = secondsRemaining(request.window.expires)
        val host =
            account.api.origin
                .toString()
                .removeSuffix("/")
        var help by remember(request) { mutableStateOf(false) }
        Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
            Row(
                Modifier.fillMaxWidth().padding(
                    start = 12.dp,
                    end = 4.dp,
                    top = 4.dp,
                    bottom = 4.dp,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "${request.plan.profile} · $host",
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(request.scope.label, style = MaterialTheme.typography.bodySmall)
                    Text(
                        mobileDiscoveryNotice(
                            request.plan.newChat,
                            request.registeredAt,
                            SystemClock.elapsedRealtime(),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    request.status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                Column {
                    TextButton(onClick = { stop(request) }) { Text("停止 · $seconds 秒") }
                    TextButton(onClick = { help = true }) { Text("未找到工具？") }
                }
            }
        }
        if (help) {
            AlertDialog(
                title = { Text("为什么没有收到申请？") },
                text = {
                    Text(
                        "登记只允许这个 Bot 向手机申请。原私聊可能沿用旧工具列表，等待也不一定更新。" +
                            "请先确认 Bot 已启用 mobile_device 工具集。如支持工具搜索，可以在此私聊中请它查找手机工具。\n\n" +
                            "仍找不到时，先停止接收，再到设置重新授权并选「新私聊」。等待后请自行发送，不会自动重发或修改工具配置。" +
                            "若之前的操作结果未知，请先核对手机。",
                    )
                },
                onDismissRequest = { help = false },
                confirmButton = { TextButton(onClick = { help = false }) { Text("返回私聊") } },
                dismissButton = { TextButton(onClick = { stop(request) }) { Text("停止接收") } },
            )
        }
        request.consent.Dialog(host, request.plan.profile)
    }
}

@Composable
internal fun rememberMobileActionChat(
    account: DashboardAccount?,
    notice: (String) -> Unit,
    plan: (String, Boolean) -> MobileChatPlan?,
): MobileActionChat? {
    if (account == null) return null
    val context = LocalContext.current
    val lifecycle = (LocalActivity.current as? LifecycleOwner)?.lifecycle ?: return null
    val phone = remember(context) { AndroidPhoneLock(context) }
    val currentPlan by rememberUpdatedState(plan)
    val announce by rememberUpdatedState(notice)
    val dashboard = remember(context) { DashboardSessions.get(context) }
    val controller =
        remember(account, lifecycle, phone) {
            MobileActionChat(
                account,
                foreground = {
                    lifecycle.currentState == Lifecycle.State.RESUMED &&
                        phone.unlocked() &&
                        dashboard.account === account &&
                        account.api.reminderOwner(account.storage.key) == account.reminderOwner
                },
                destination = { profile, newChat -> currentPlan(profile, newChat) },
            )
        }
    val request = controller.current ?: return controller
    val profile = request.plan.profile
    DisposableEffect(request, lifecycle) {
        fun stop() = controller.stop(request)
        val detach = account.attachView(::stop)
        val lock = phone.observe(::stop)
        val observer =
            LifecycleEventObserver { _, event ->
                if (event ==
                    Lifecycle.Event.ON_PAUSE
                ) {
                    stop()
                }
            }
        lifecycle.addObserver(observer)
        onDispose {
            stop()
            lifecycle.removeObserver(observer)
            lock.close()
            detach()
        }
    }
    LaunchedEffect(request) {
        request.plan.access.awaitRevocation()
        controller.stop(request)
    }
    LaunchedEffect(request) {
        delay(request.window.remaining(SystemClock.elapsedRealtime()))
        controller.stop(request)
    }
    LaunchedEffect(request) {
        val registration = MobileRegistration(context, account.storage, profile, false)
        val effects = MobileEffectLedger(context, account.storage, profile)
        var failure: String? = null
        try {
            // Do not publish a device until the exact conversation and stop control are both on screen.
            val visible =
                withTimeoutOrNull(4_000L) { snapshotFlow { request.entered }.first { it } } == true
            check(visible && request.window.remaining(SystemClock.elapsedRealtime()) > 0L)
            check(!registration.withdrawalPending && effects.unconfirmed == null)
            val session =
                MobileSharingSession(
                    context,
                    account,
                    profile,
                    null,
                    LocalCalendarSource(context),
                    actionScope = request.scope,
                    confirmAction = request.consent::confirm,
                    actionStatus = { request.status = it },
                    onRegistered = { request.registeredAt = it },
                    actionWindow = request.window,
                )
            session.run(status = {}) { false }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            failure =
                (error as? MobileSetupProblem)?.availability?.problem ?: "接收已停止，请检查连接、权限和当前私聊。"
        } finally {
            controller.stop(request)
            if (dashboard.account === account && controller.current == null) {
                val message =
                    when {
                        effects.unconfirmed != null -> "操作或回执未确认，请先在手机核对，勿重复创建。"
                        registration.withdrawalPending -> "已停止接收。撤销尚未确认，请回到日历、位置与提醒重试。"
                        failure != null -> failure
                        registration.withdrawn -> "已停止接收并撤销临时登记。"
                        else -> "已停止接收。"
                    }
                announce(message)
            }
        }
    }
    return controller
}
