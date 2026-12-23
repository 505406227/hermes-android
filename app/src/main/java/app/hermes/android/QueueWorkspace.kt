package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/** One queue screen, whether entered from the conversation, the command menu, or a held-queue notice. */
@Composable
internal fun QueueWorkspace(
    api: Api,
    access: TaskAccess,
    session: SessionState,
    sprint: SprintWorkspaceController,
    prefs: SharedPreferences,
    contract: NativeChatContract?,
    onAction: suspend (LocalQueueAction) -> TaskReceipt,
    onUnauthorized: (Int) -> Unit,
    dismiss: () -> Unit,
) {
    val anchor = remember { access.locate(session) }
    val latestSession by rememberUpdatedState(session)
    val latestAccess by rememberUpdatedState(access)

    fun current() =
        latestAccess === access &&
            latestSession === session &&
            access.resolve(anchor) === session &&
            !session.directoryViewOnly &&
            session.hostedRoomKey == null
    if (anchor == null || !current()) {
        WorkspaceDialog(onClose = dismiss) {
            ProfileSettingsLayout("发送队列", dismiss) {
                Text("无法核对原会话。请返回对话，重新打开队列。")
            }
        }
        return
    }
    val profile = anchor.owner.profile
    val scope = rememberCoroutineScope()
    val gate = remember(anchor) { TaskActionGate() }
    var notice by remember(anchor) { mutableStateOf<String?>(null) }
    val hasServerQueue =
        !session.sessionId.isNullOrBlank() &&
            !session.placeholderSid &&
            contract != NativeChatContract.PlainDesktop
    val review =
        remember(anchor, hasServerQueue) {
            if (hasServerQueue) {
                val owner = SessionActionOwner(sprint, session, profile, anchor.owner.login, prefs, onUnauthorized, ::current)
                QueueReview(owner, sprint, access)
            } else {
                null
            }
        }
    val content: @Composable () -> Unit = {
        Text(
            listOf(anchor.owner.server, profile, session.displayTitle).joinToString(" · "),
            style = MaterialTheme.typography.labelLarge,
        )
        val target = access.locate(session)
        if (target != null) {
            val ready = review == null || review.writable && !review.busy
            QueueExecutionPanel(
                session = session,
                target = target,
                route = access.routeEpoch,
                canSubmit = access.canReachTarget(target) && access.maySubmit(target),
                server = review?.snapshot,
                serverReady = ready && sprint.serverQueueHeld[session.key] != true && sprint.serverQueueResuming[session.key] != true,
                busy = gate.busy,
                notice = notice,
                onAction = { request ->
                    if (current() &&
                        !gate.busy &&
                        (
                            !request.sends ||
                                review == null ||
                                review.writable &&
                                !review.busy &&
                                request.server == review.snapshot
                        )
                    ) {
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            notice = null
                            val receipt = gate.run { onAction(request) }
                            if (current()) notice = receipt.message
                        }
                    } else {
                        notice = "队列已变化。请刷新后核对。"
                    }
                },
            )
        }
        if (contract == NativeChatContract.PlainDesktop) Text("当前服务仅支持查看手机队列。")
        QueueServicePreference(api, anchor, access, ::current)
    }
    if (review == null) {
        WorkspaceDialog(onClose = dismiss) { ProfileSettingsLayout("发送队列", dismiss) { content() } }
    } else {
        ServerQueueDialog(review, content, dismiss)
    }
}

@Composable
private fun QueueServicePreference(
    api: Api,
    target: TaskLocation,
    access: TaskAccess,
    current: () -> Boolean,
) {
    var expanded by remember(target) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起服务端输入偏好" else "服务端输入偏好") }
    if (!expanded) return
    val context = LocalContext.current
    val profile = target.owner.profile
    val scope = rememberCoroutineScope()
    val stillHere by rememberUpdatedState(current)
    val controller =
        remember(api, target) {
            val store = BusyInputModeStore(SharedPrefsBusyModeStorage(context.accountPreferences("busy_input_mode", target.owner.account)))
            val gateway =
                GatewayBusyInputModeClient { method, params ->
                    val expected = access.routeEpoch

                    fun verify() {
                        if (!stillHere() || access.routeEpoch != expected || !access.retains(target.owner, target.sessionId)) {
                            throw NativeTurnUnconfirmed()
                        }
                    }
                    verify()
                    api.nativeGateway.callParityTool(profile, method, params, ::verify).also { verify() }
                }
            QueueExecutionController(store, gateway, profile = profile)
        }
    LaunchedEffect(controller) { controller.refreshBusyMode() }
    val ui = controller.state
    SettingsControlSection("适用于使用默认偏好的客户端") {
        Text("手机发送时，仍以输入框所选的排队或插话方式为准。")
        if (!ui.confirmed && ui.busyInputMode != null) Text("正在显示上次保存的设置。")
        BusyInputModePickerRow(
            selected = ui.busyInputMode,
            enabled = ui.confirmed && !ui.busyModeSyncing,
            onSelect = { mode ->
                if (current() && mode != ui.busyInputMode) {
                    scope.launch { controller.updateBusyMode(mode) }
                }
            },
        )
        if (ui.busyModeSyncing) Text("正在核对设置…")
        ui.error?.let { text ->
            Text(text)
            TextButton(enabled = !ui.busyModeSyncing, onClick = { scope.launch { controller.refreshBusyMode() } }) {
                Text("刷新设置")
            }
        }
    }
}
