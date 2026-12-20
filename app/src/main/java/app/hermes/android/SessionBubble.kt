package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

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

internal data class BubbleRecovery(val text: String, val uncertain: Boolean)

internal fun appendBubbleDictation(original: String, phrase: String): String = original + phrase

/** This is a review cue, never a truncation or submission limit. */
internal fun String.isLongBubbleText(): Boolean = length > 4096

/** The preferences are account-local. Compare the exact revision so a closing host cannot erase a newer edit. */
internal class BubbleDraftStore(
    private val prefs: SharedPreferences,
    private val key: String,
) {
    private var expected = prefs.getString(key, null)
    fun read(): BubbleRecovery? = expected?.let { raw ->
        runCatching {
            val json = JSONObject(raw)
            BubbleRecovery(json.getString("text"), json.optBoolean("sending"))
        }.getOrNull()
    }

    fun update(value: String, sending: Boolean = false, sync: Boolean = false): Boolean = synchronized(prefs) {
        if (expected != prefs.getString(key, null)) return@synchronized false
        val editor = prefs.edit()
        expected = if (value.isEmpty()) null else JSONObject()
            .put("id", Api.newIdempotencyKey()).put("text", value).put("sending", sending).toString()
        if (expected == null) editor.remove(key) else editor.putString(key, expected)
        if (sync) return@synchronized editor.commit()
        editor.apply()
        true
    }
}

internal class BubbleDraft {
    private var store: BubbleDraftStore? = null
    var recovery by mutableStateOf<BubbleRecovery?>(null)
        private set
    private var value by mutableStateOf("")
    var text: String
        get() = value
        set(next) {
            if (recovery != null || sending) return
            value = next
            failed = store?.update(next) == false
        }

    fun bind(authorized: BubbleDraftStore) {
        store = authorized
        recovery = authorized.read()
    }

    fun resolveRecovery(restore: Boolean) {
        val saved = recovery ?: return
        val next = if (restore) saved.text else ""
        if (store?.update(next, sync = true) != true) {
            failed = true
            return
        }
        recovery = null
        value = next
        failed = false
    }
    var sending by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set

    suspend fun send(deliver: suspend (String) -> Boolean): Boolean {
        val raw = text
        if (sending || recovery != null || raw.isBlank()) return false
        if (store?.update(raw, sending = true, sync = true) == false) {
            failed = true
            return false
        }
        sending = true
        failed = false
        try {
            val accepted = deliver(raw.trim())
            if (accepted && value == raw) value = ""
            store?.update(value, sync = true)
            failed = !accepted
            return accepted
        } finally {
            sending = false
        }
    }
}

/** Only the text about to be sent from the bubble participates in routing. */
internal fun SessionState.bubbleAction(preference: RunningInput): ComposerAction? {
    if (directoryViewOnly || previewUnavailable || stale || placeholderSid || hostedRoomKey != null ||
        queue.paused || holdingQueue || preparingPhonePrompt || directoryOpening || directoryNeedsAttach ||
        projectStart != null || pendingInquiry != null || desktopUnconfirmed
    ) return null
    val turn = live
    if (turn == null && queue.entries.isEmpty()) {
        return ComposerAction.Send.takeIf { nativePending == null && canSubmitInDirectory() }
    }
    val native = turn?.native
    val canSteer = feedback.pendingStop() == null && turn != null && !turn.finished && native?.canControl == true && native.generation != null &&
        !native.steering && !native.stopping && !sessionId.isNullOrBlank() && queue.steering == null &&
        turn.parts.none { it.pendingQuestionOrApproval() }
    return if (canSteer && preference == RunningInput.Interject) ComposerAction.Interject else ComposerAction.Queue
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
    if (text.isBlank()) return false
    val action = session.bubbleAction(preference) ?: return false
    if (action == ComposerAction.Send) return start(text)
    val turn = session.live
    // Stage the bubble as its own queue card. Steer can then remove only that card.
    if (!session.enqueuePrompt(text, attachments = emptyList(), consumeDraft = false, fromBubble = true)) return false
    if (turn != null && action == ComposerAction.Interject) {
        val id = session.queue.entries.last().id
        steer(turn, id)
        if (session.queue.entries.any { it.id == id }) {
            session.saveComposer(session.queue.pauseWaiting())
            session.queueNotice = "插话未发出，已单独保留在暂停的待发列表"
        }
    }
    return true
}
