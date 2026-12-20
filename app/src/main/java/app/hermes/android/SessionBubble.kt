package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** One attachment to one conversation. Never resolve "the current chat" when the user presses Send. */
internal class BubbleTarget(val session: SessionState) {
    private val profile = session.botProfile
    private var stored = session.historySessionId
    private var liveId = session.sessionId

    fun matches(candidate: SessionState?): Boolean {
        if (candidate !== session || session.botProfile != profile || profile.isNullOrBlank() ||
            session.directoryViewOnly || session.hostedRoomKey != null || session.stale ||
            session.placeholderSid || session.previewUnavailable
        ) return false
        if (stored != null && session.historySessionId != stored && (session.sessionId != liveId || liveId == null)) return false
        if (liveId == null && session.sessionId != null) liveId = session.sessionId
        if (stored == null || stored == liveId && session.sessionId == liveId) stored = session.historySessionId
        return stored == session.historySessionId
    }
}

internal class BubbleDraft {
    var text by mutableStateOf("")
    var sending by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set

    suspend fun send(deliver: suspend (String) -> Boolean): Boolean {
        val raw = text
        if (sending || raw.isBlank()) return false
        sending = true
        failed = false
        try {
            val accepted = deliver(raw.trim())
            if (accepted && text == raw) text = ""
            failed = !accepted
            return accepted
        } finally {
            sending = false
        }
    }
}

/** Only actual answers. Neither the prompt, processing log, private reasoning nor tool outputs belong here. */
internal fun SessionState.bubbleAnswer(): String? {
    live?.let { turn ->
        return (turn.parts.lastOrNull { it is Part.Text && it.text.isNotBlank() } as? Part.Text)?.text
    }
    return displayHistory.lastOrNull { it.role == "assistant" || it.role == "user" }?.replyBodyForActions()
}

/** A bubble owns neither the conversation's editor nor its pending uploads, quote or selection. */
internal suspend fun deliverBubbleText(
    session: SessionState,
    text: String,
    preference: RunningInput,
    steer: (LiveTurn, String) -> Unit,
    start: suspend (String) -> Boolean,
): Boolean {
    if (text.isBlank() || session.directoryViewOnly || session.queue.paused || session.holdingQueue ||
        session.preparingPhonePrompt || session.directoryOpening || session.directoryNeedsAttach ||
        session.projectStart != null || session.pendingInquiry != null
    ) return false
    val turn = session.live
    if (turn == null && session.queue.entries.isEmpty()) {
        if (session.nativePending != null || !session.canSubmitInDirectory()) return false
        return start(text)
    }
    val native = turn?.native
    val canSteer = turn != null && !turn.finished && native?.canControl == true && native.generation != null &&
        !native.steering && !native.stopping && !session.sessionId.isNullOrBlank() &&
        turn.parts.none { it.pendingQuestionOrApproval() }
    val delivery = preference.delivery(canSteer, false, session.queue)
    // Stage the bubble as its own queue card. Steer can then remove only that card.
    if (!session.enqueuePrompt(text, attachments = emptyList(), consumeDraft = false, fromBubble = true)) return false
    if (turn != null && delivery == RunningInput.Interject) steer(turn, session.queue.entries.last().id)
    return true
}
