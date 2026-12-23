package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

/** A read has no access to session.resume. Capture the target before showing the separate decision. */
internal data class PromptTakeover(
    val location: TaskLocation,
    private val checkpoint: NativeCheckpoint,
    private val route: Long,
    private val action: NativeRecoveryAction,
) {
    fun matches(
        session: SessionState,
        turn: LiveTurn,
        access: TaskAccess,
    ): Boolean =
        route == access.routeEpoch &&
            access.actionable(location) === session &&
            eligible(session, turn) &&
            session.live === turn &&
            turn.native?.recoveryAction == action &&
            (session.nativePending ?: session.observedPrompt(turn)) === checkpoint &&
            access.maySubmit(location) &&
            access.canReachTarget(location, "session.resume")

    companion object {
        fun eligible(
            session: SessionState,
            turn: LiveTurn,
        ): Boolean {
            val stream = turn.native ?: return false
            if (session.observedNative != null) {
                return session.observedPrompt(turn) != null &&
                    session.runJob?.isActive != true &&
                    !session.sessionId.isNullOrBlank() &&
                    !session.placeholderSid &&
                    stream.recoveryAction == NativeRecoveryAction.Reconnect
            }
            val checkpoint = session.nativePending ?: return false
            return session.live === turn &&
                !turn.finished &&
                session.runJob?.isActive != true &&
                session.observedNative == null &&
                !session.sessionId.isNullOrBlank() &&
                !session.placeholderSid &&
                checkpoint.hasSubmissionRisk &&
                !checkpoint.plainDesktop &&
                stream.connection == null &&
                stream.admissionId == checkpoint.admissionId &&
                turn.createKey.isNotBlank() &&
                session.lastCreateKey == turn.createKey &&
                stream.recoveryAction in setOf(NativeRecoveryAction.Reconnect, NativeRecoveryAction.RetryMessage)
        }
    }
}

@Composable
internal fun reviewedPromptTakeover(
    session: SessionState,
    access: TaskAccess,
    start: (LiveTurn) -> Unit,
): ((LiveTurn) -> Unit)? {
    val turn = session.live ?: return null
    if (!PromptTakeover.eligible(session, turn)) return null
    val stream = turn.native ?: return null
    val held = session.nativePending ?: session.observedPrompt(turn) ?: return null
    val location = access.locate(session) ?: return null
    val action = stream.recoveryAction ?: return null
    val route = access.routeEpoch
    var review by remember(session, turn, action, location, route, held) { mutableStateOf<PromptTakeover?>(null) }
    review?.let { request ->
        if (request.matches(session, turn, access)) {
            ModelDecision(
                title = "接管当前会话？",
                message = "Hermes 可能恢复正在等待的任务，并清除此会话的通知。不会重发原消息。",
                confirm = "接管会话",
                onDismiss = { review = null },
            ) {
                if (review === request && request.matches(session, turn, access)) {
                    review = null
                    start(turn)
                }
            }
        } else {
            androidx.compose.runtime.LaunchedEffect(request) {
                if (review === request) review = null
            }
        }
    }
    return { target ->
        val request = PromptTakeover(location, held, route, action)
        if (target === turn && request.matches(session, turn, access)) {
            review = request
        } else {
            session.queueNotice = "暂时无法接管。请检查连接和会话权限。"
        }
    }
}

/** A restored observation may have no local LiveTurn yet. Refreshing messages must never perform this action. */
@Composable
internal fun reviewedDirectoryTakeover(
    session: SessionState,
    access: TaskAccess,
    start: () -> Unit,
): (() -> Unit)? {
    if (!session.canReviewInterruptedSession()) return null
    val target = access.locate(session) ?: return null
    val route = access.routeEpoch
    val history = session.historyEpoch
    val observed = session.observedNative
    val needsAttach = session.directoryNeedsAttach
    var show by remember(target, route, history, observed, needsAttach) { mutableStateOf(false) }

    fun current() =
        access.routeEpoch == route &&
            history == session.historyEpoch &&
            session.observedNative === observed &&
            session.directoryNeedsAttach == needsAttach &&
            session.canReviewInterruptedSession() &&
            access.actionable(target) === session &&
            access.maySubmit(target) &&
            access.canReachTarget(target, "session.resume")

    fun unavailable() {
        show = false
        session.queueNotice = "暂时无法接管。请检查连接和会话权限。"
    }
    if (show) {
        ModelDecision(
            title = "接管当前会话？",
            message = "Hermes 可能恢复正在等待的任务，并清除此会话的通知。不会重发原消息。",
            confirm = "接管会话",
            onDismiss = { show = false },
        ) {
            if (show && current()) {
                show = false
                start()
            } else {
                unavailable()
            }
        }
    }
    return { if (current()) show = true else unavailable() }
}
