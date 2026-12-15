package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

internal fun ChatMsg.speechMessageKey(
    session: String?,
    profile: String?,
    body: String,
): String = "${session ?: profile ?: "local"}:${serverId ?: sentAt}:${body.hashCode()}"

/** Only a locally started private turn can earn one reading during this foreground visit. */
internal class ForegroundVoiceReplies(
    private val account: String,
    private val scope: CoroutineScope,
    private val play: (Long, Any, ListeningItem) -> Unit,
) {
    private class Visit(
        val session: SessionState,
        val profile: String,
        val visible: () -> Boolean,
    )

    private class Pending(
        val turn: LiveTurn,
        val visit: Visit,
        val options: VoiceOptions,
        val source: String?,
        val generation: Long,
        val revision: Long,
    )

    private var visit: Visit? = null
    private var pending: Pending? = null
    private var preparation: Job? = null

    fun enter(
        session: SessionState,
        profile: String,
        visible: () -> Boolean,
    ) {
        leave()
        visit = Visit(session, profile, visible)
    }

    fun leave() {
        preparation?.cancel()
        preparation = null
        pending = null
        val previous = visit ?: return
        visit = null
        ListeningQueue.endBriefPlayback(previous)
    }

    private fun Visit.current(): Boolean =
        visit === this &&
            account == ListeningVoiceSettings.activeAccountKey &&
            visible() &&
            session.hostedRoomKey == null &&
            !session.previewUnavailable &&
            !session.directoryViewOnly &&
            (session.botProfile == null || session.botProfile == profile)

    fun started(
        session: SessionState,
        turn: LiveTurn,
        restoring: Boolean,
    ) {
        val target = visit?.takeIf { it.session === session } ?: return
        preparation?.cancel()
        pending = null
        if (restoring || !target.current() || ListeningQueue.playing) return
        val options = ListeningVoiceSettings.effective(target.profile)
        if (options.autoRead != AutoRead.Off) {
            pending = Pending(turn, target, options, session.historySessionId, ListeningQueue.generation, ListeningQueue.playbackRevision)
        }
    }

    fun committed(
        session: SessionState,
        turn: LiveTurn,
        answer: ChatMsg,
    ): Job? {
        val request = pending?.takeIf { it.turn === turn && it.visit.session === session } ?: return null
        pending = null
        val target = request.visit
        val id = session.historySessionId?.takeIf { it.isNotBlank() } ?: return null
        if (request.source != null && request.source != id || answer.nativeFailure != null) return null
        val key = profileSessionKey(session.botProfile, id)
        val source = ListeningSource(profile = target.profile, session = key)

        fun current() =
            target.current() &&
                session.historySessionId == id &&
                session.live == null &&
                ListeningQueue.acceptsGeneration(request.generation) &&
                request.revision == ListeningQueue.playbackRevision &&
                ListeningQueue.allowed(source) &&
                request.options == ListeningVoiceSettings.effective(target.profile)
        if (!current()) return null
        preparation =
            scope.launch {
                val item =
                    withContext(Dispatchers.Default) {
                        val plain = answer.replyBodyForActions() ?: return@withContext null
                        val text = if ("mo-workroom" in plain) answer.workgroupMessageAction()?.displayed?.plainText ?: plain else plain
                        val spoken = spokenPassages(text, request.options.skipCode)
                        if (spoken.paragraphs.isEmpty()) return@withContext null
                        ListeningItem(
                            UUID.randomUUID().toString(),
                            "新回复",
                            spoken.paragraphs,
                            source,
                            messageKey = answer.speechMessageKey(key, target.profile, text),
                            codeIndices = spoken.codeIndices,
                        )
                    }
                if (item != null && current()) play(request.generation, target, item)
            }
        return preparation
    }
}

@Composable
internal fun BindForegroundVoiceReplies(
    replies: ForegroundVoiceReplies,
    lifecycle: Lifecycle,
    session: SessionState,
    profile: String?,
    grant: Long?,
    visible: () -> Boolean,
) {
    val stillHere by rememberUpdatedState(visible)
    val shown = profile != null && grant != null && visible()
    DisposableEffect(replies, lifecycle, session, profile, grant, shown) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME && shown) {
                    replies.enter(session, profile) { stillHere() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
                } else if (event == Lifecycle.Event.ON_PAUSE) {
                    replies.leave()
                }
            }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            replies.leave()
        }
    }
}
