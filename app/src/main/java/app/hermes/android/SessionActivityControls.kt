package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue

/** Bind decisions to the account, permission epochs and exact canonical session displayed when opened. */
internal class SessionActionOwner(
    private val controller: SprintWorkspaceController,
    val session: SessionState,
    val profile: String,
    private val auth: Int,
    val prefs: SharedPreferences,
    private val onUnauthorized: (Int) -> Unit,
    private val current: () -> Boolean,
) {
    val id = requireNotNull(session.sessionId)
    private val accessRevision = session.accessRevision
    private val profileEpoch = controller.captureProfileEpoch(profile)
    private val sessionEpoch = controller.captureSessionEpoch(session.key)

    fun key(feature: String) = "chat_action:$feature:${profileSessionKey(profile, id)}"

    fun allowed(): Boolean = current() && retainsAccess()

    fun retainsAccess(): Boolean =
        session.sessionId == id &&
            session.accessRevision == accessRevision &&
            session.botProfile == profile &&
            session.hostedRoomKey == null &&
            !session.directoryViewOnly &&
            !session.previewUnavailable &&
            !session.placeholderSid &&
            controller.isSessionAllowed(auth, profile, profileEpoch, session.key, sessionEpoch) &&
            !controller.isPhysicalSessionDenied(profile, id) &&
            !controller.isPhysicalSessionDenied(profile, session.storedSessionId)

    fun verify() {
        if (!allowed()) throw ApiException("当前会话已不可操作", 403)
    }

    val controlRoute get() = controller.controlRoute

    suspend fun readGoal(manual: Boolean): SessionGoalSnapshot? {
        val route = controlRoute
        val epoch =
            session.live
                ?.native
                ?.takeIf { it.connection?.subscription?.sessionId == id }
                ?.epoch
        return controller.readStoredGoal(profile, id, epoch, manual) { allowed() && controlRoute == route }
    }

    suspend fun readContinuation(
        trace: PromptActionReceipt,
        manual: Boolean,
    ): PromptActionReceipt {
        val route = controlRoute

        fun current() = allowed() && trace.session == id && route == controlRoute
        if (!current()) throw NativeTurnUnconfirmed()
        return trace
            .readDetached(
                profile,
                readEvents = { params -> controller.readStoredEvents(profile, id, params, manual, ::current) },
                readReceipt = { admission -> controller.readStoredReceipt(profile, id, admission, ::current, manual) },
            ).also { if (!current()) throw NativeTurnUnconfirmed() }
    }

    suspend fun <T> attached(
        write: Boolean = false,
        beforeOpen: () -> Boolean = { true },
        block: suspend (NativeGatewayConnection, NativeAttachment) -> T,
    ): T? {
        val route = controlRoute

        fun authorize() {
            verify()
            if (route != controlRoute || !beforeOpen()) throw NativeTurnUnconfirmed()
            controller.checkUserOpening(profile, id)
        }
        authorize()
        return controller.withAttachedAuthoritySession(
            session = session,
            profile = profile,
            allowSessionControl = write,
            authGen = auth,
            epoch = profileEpoch,
            sessionEpoch = sessionEpoch,
            beforeAttach = ::authorize,
        ) { handle ->
            verify()
            if (handle.attached.sessionId != id ||
                handle.connection.profile != profile ||
                handle.connection.subscription?.sessionId != id
            ) {
                throw ApiException("会话已变化，请重新打开", 403)
            }
            block(handle.connection, handle.attached)
        }
    }

    fun errorMessage(
        error: Exception,
        submitted: Boolean,
    ): String {
        if (error is ApiException && error.httpCode == 401) {
            onUnauthorized(auth)
            return "请重新登录"
        }
        if (error is NativeGatewayRpcException) {
            return when {
                error.code == 4003 || error.reason == "permission_denied" -> "当前无权执行这项操作"
                error.code == -32601 ||
                    error.reason in
                    setOf("unknown_method", "method_not_found", "command_unavailable") ->
                    "当前服务不支持这项操作"
                error.reason in
                    setOf(
                        "steer_unavailable",
                        "execution_not_ready",
                    )
                -> "当前任务不能接收插话，请刷新队列"
                error.reason == "unsupported_control" -> "当前任务不允许这项操作，原稿已保留"
                error.reason in setOf("session_idle", "admission_started") -> "任务状态已变化，请刷新队列"
                error.code == -32602 || error.reason == "invalid_params" -> "服务未接受输入内容，请核对原稿"
                else -> "服务未确认操作，请刷新核对"
            }
        }
        if (error is ApiException && error.httpCode == 403) return "会话或权限已变，请重新打开"
        return if (submitted) "提交结果未知，请先刷新核对，不会自动重试" else "暂时无法读取，请检查连接后刷新"
    }
}

@Composable
internal fun SessionActivityControls(
    controller: SprintWorkspaceController,
    session: SessionState,
    profile: String,
    auth: Int,
    prefs: SharedPreferences,
    onUnauthorized: (Int) -> Unit,
    features: HermesFeatures,
    onOpenQueue: () -> Unit,
    onGoalStarted: () -> Unit,
    current: () -> Boolean,
) {
    val isCurrent by rememberUpdatedState(current)
    val owner =
        remember(
            controller,
            session,
            profile,
            auth,
            session.sessionId,
            session.accessRevision,
            controller.captureSessionEpoch(session.key),
            controller.captureProfileEpoch(profile),
        ) {
            SessionActionOwner(controller, session, profile, auth, prefs, onUnauthorized) {
                isCurrent()
            }
        }
    if (!owner.allowed()) return
    key(owner) {
        var goalOpen by remember { mutableStateOf(false) }
        FlowRow {
            TextButton(onClick = { if (owner.allowed()) onOpenQueue() }) { Text("发送队列") }
            TextButton(onClick = { goalOpen = true }) { Text("当前目标") }
        }
        if (goalOpen) GoalControlDialog(owner, features, onGoalStarted) { goalOpen = false }
    }
}
