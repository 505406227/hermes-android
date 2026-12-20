package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** One ordered, epoch-bound event stream. No history lookup and no request to generate a prediction. */
internal class SuggestionTrack {
    data class Turn(val id: String, val admission: NativeAdmission, val completed: Boolean = false, val text: String? = null)
    var current: Turn? = null
        private set

    fun observe(frame: JSONObject, execution: NativeAdmission?) {
        val type = frame.opt("type")
        val payload = frame.optJSONObject("payload")
        val previous = current
        if (type == "message.start") {
            val turnId = payload?.nativeText("turn_id").orEmpty()
            current = if (execution != null && frame.nativeAdmission() == execution && turnId.isNotBlank() &&
                payload?.opt("display_kind") != "hidden" && payload?.nativeText("notification_category").isNullOrBlank()
            ) Turn(turnId, execution) else null
            return
        }
        if (previous == null) return
        when {
            type == "message.complete" -> {
                val ok = payload != null && (nativeOutcome(payload.nativeText("status"))
                    ?: nativeOutcome(payload.nativeText("outcome"))) == "completed"
                current = if (ok && execution == null && frame.nativeAdmission() == previous.admission) {
                    previous.copy(completed = true)
                } else null
            }
            type == "session.info" && (payload?.opt("queue_held") == true ||
                previous.completed && (payload?.opt("running") == true || (payload?.optJSONArray("pending")?.length() ?: 0) > 0)
            ) -> current = null
            previous.completed && (type == "approval.request" || type == "clarify.request") -> current = null
            execution != null && (previous.completed || execution != previous.admission) -> current = null
            type == "prompt.suggestion" && previous.completed && previous.text == null && execution == null -> {
                if (payload == null || payload.opt("turn_id") != previous.id ||
                    !frame.isNull("admission_id") && frame.opt("admission_id") != previous.admission.id ||
                    !frame.isNull("execution_generation") &&
                    frame.nativeInteger("execution_generation") != previous.admission.generation
                ) return
                val text = payload.nativeText("text").trim()
                if (text.isNotBlank() && text.length <= 4_000 && text.none(Char::isISOControl) &&
                    !text.startsWith('/') && !text.startsWith('!')
                ) current = previous.copy(text = text)
            }
        }
    }
}

/** Retain only the existing subscription. The passive viewer cannot receive approval rights. */
internal class SuggestionLease(
    private val viewer: NativeGatewayConnection,
    private val inspect: () -> SuggestionTrack.Turn?,
) {
    fun current(): String? = inspect()?.text

    suspend fun listen(show: (String) -> Unit) {
        // The gateway.ready frame in every new inbox also drains a suggestion received before the UI caught up.
        for (ignored in viewer.events) {
            val candidate = inspect() ?: return
            candidate.text?.let(show)
        }
    }

    fun close() = viewer.close()
}

internal class PromptSuggestion(
    private val lease: SuggestionLease,
    private val permitted: () -> Boolean,
) {
    var text by mutableStateOf<String?>(null)
        private set

    fun valid(value: String): Boolean = permitted() && value == text && lease.current() == value

    fun close() {
        text = null
        lease.close()
    }

    suspend fun listen() {
        // A prediction is optional. Release the passive viewer even if this provider never emits one.
        withTimeoutOrNull(60_000L) {
            coroutineScope {
                val changed = launch { snapshotFlow(permitted).first { !it }; close() }
                try {
                    lease.listen { if (permitted()) text = it }
                } finally {
                    changed.cancel()
                }
            }
        }
    }
}

internal fun SessionState.acceptsSuggestion(): Boolean =
    input.isEmpty() && draftAttachments.isEmpty() && !queue.hasSources && queue.entries.isEmpty() &&
        !queue.paused && queue.steering == null && !holdingQueue && !desktopUnconfirmed &&
        !preparingPhonePrompt && !directoryViewOnly && !previewUnavailable && !placeholderSid &&
        hostedRoomKey == null && nativePending == null && approvalBusy == null && !replacement.writing &&
        sideImageDispatch == null && (live == null || live?.finished == true) &&
        live?.parts?.none { it.pendingQuestionOrApproval() } != false

internal fun SessionState.fillSuggestion(candidate: PromptSuggestion, value: String): Boolean =
    suggestion === candidate && acceptsSuggestion() && candidate.valid(value) && saveComposer(queue, value, emptyList())

internal fun SessionState.watchSuggestion(
    scope: CoroutineScope,
    turn: LiveTurn,
    current: () -> Boolean,
) {
    val native = turn.native ?: return
    val profile = botProfile ?: return
    val id = sessionId ?: return
    if (!current() || !acceptsSuggestion() || !turn.finished || native.queueHeld || native.replayIncomplete ||
        turn.parts.any { it.pendingQuestionOrApproval() } || native.admissionId.isBlank() || native.epoch.isBlank()
    ) return
    val target = RunningTarget(profile, id, native.epoch, NativeAdmission(native.admissionId, native.generation ?: return))
    val lease = native.connection?.suggestionLease(target) ?: return
    val candidate = PromptSuggestion(lease) {
        current() && botProfile == profile && sessionId == id && (live == null || live === turn) && acceptsSuggestion()
    }
    suggestion?.close()
    suggestion = candidate
    scope.launch {
        try {
            candidate.listen()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A disconnected viewer has no valid suggestion and never reconnects for one.
        } finally {
            candidate.close()
            if (suggestion === candidate) suggestion = null
        }
    }
}
