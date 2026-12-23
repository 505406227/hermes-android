package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

/** The displayed speed and model are part of the action the user approves. */
internal class SessionControlReview(
    val id: SlashCommandId,
    val command: ComposerCommand?,
    private val session: SessionState,
    private val params: SessionParameterState,
    private val authorized: () -> Boolean,
) {
    private val profile = session.botProfile
    private val slot = session.composerSlot
    private val epoch = session.accessRevision
    private val sid = session.sessionId
    private val turn = session.live
    private val history = session.appliedHistory
    private val messages = session.messages
    private val compact = id == SlashCommandId.Compact
    private val fast = params.serviceTier.equals("fast", ignoreCase = true)

    fun current(now: SessionParameterState?): Boolean {
        if (now == null ||
            now.applying ||
            !now.visible ||
            params.model != now.model ||
            params.provider != now.provider ||
            session.botProfile != profile ||
            sid == null ||
            session.sessionId != sid ||
            session.composerSlot != slot ||
            session.accessRevision != epoch ||
            session.live !== turn ||
            turn?.finished == false ||
            session.previewUnavailable ||
            session.stale ||
            session.directoryViewOnly ||
            session.hostedRoomKey != null ||
            !authorized()
        ) {
            return false
        }
        if (command != null && (command.id != id || command.draft.session !== session || command.issue() != null)) return false
        return if (compact) {
            session.appliedHistory == history && session.messages === messages
        } else {
            id == SlashCommandId.Fast &&
                now.canToggleFast &&
                params.serviceTier == now.serviceTier &&
                (if (fast) "normal" else "fast") in now.supportedServiceTiers
        }
    }

    val needsConfirmation get() = compact || !fast

    val action get() =
        when {
            compact -> "压缩上下文"
            fast -> "恢复普通速度"
            else -> "开启极速模式"
        }

    val description get() =
        buildString {
            append(session.displayTitle)
            listOfNotNull(profile, params.provider, params.model).filter(String::isNotBlank).forEach {
                append(" · ").append(it)
            }
            append("\n\n")
            when {
                compact -> append("Hermes 会用摘要替代部分上下文。模型可能不再看到早期细节。生成摘要可能产生费用。")
                fast -> append("本会话后续请求将使用普通速度。")
                else -> append("本会话后续请求将使用极速模式。供应商可能收取额外费用。")
            }
        }
}

@Composable
internal fun rememberSessionControlReview(
    session: SessionState,
    auth: Int,
    route: Long,
    parameters: () -> SessionParameterState?,
    authorized: () -> Boolean,
    toggleFast: (() -> Unit)?,
    compact: (() -> Unit)?,
): (SlashCommandId, ComposerCommand?) -> Unit {
    var pending by remember(session, auth, route, session.botProfile, session.sessionId, session.accessRevision) {
        mutableStateOf<SessionControlReview?>(null)
    }

    fun action(id: SlashCommandId) = if (id == SlashCommandId.Fast) toggleFast else compact

    fun changed() {
        session.queueNotice = "会话、模型或连接已变化。请重新核对。"
    }
    pending?.let { review ->
        if (!review.current(parameters()) || !authorized() || action(review.id) == null) {
            LaunchedEffect(review) {
                if (pending === review) {
                    pending = null
                    if (!session.previewUnavailable && !session.directoryViewOnly) changed()
                }
            }
            return@let
        }
        ModelDecision(review.action + "？", review.description, review.action, onDismiss = { pending = null }) {
            if (pending === review) {
                pending = null
                val apply = action(review.id)
                val command = review.command
                when {
                    apply == null || !review.current(parameters()) || !authorized() -> changed()
                    command != null -> command.open(apply)
                    else -> apply()
                }
            }
        }
    }
    return { id, command ->
        val review = parameters()?.let { SessionControlReview(id, command, session, it, authorized) }
        val apply = action(id)
        when {
            pending != null -> Unit
            review == null || apply == null || !review.current(parameters()) -> changed()
            review.needsConfirmation -> pending = review
            command != null -> command.open(apply)
            else -> apply()
        }
    }
}
