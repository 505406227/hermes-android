package app.hermes.android

import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.CancellationException
import java.util.UUID

internal enum class ReturnedDraftCommitOutcome {
    Committed,
    StoreMismatch,
    DiskWriteFailed,
    InvariantViolation,
}

internal data class ReturnedDraftCommitFault(
    val outcome: ReturnedDraftCommitOutcome,
    val detail: String,
)

/**
 * A refusal is not a send. Hand the original to its editor before retiring the optimistic
 * bubble. Until a single disk commit covers the editor, queue, files and outgoing index, keep
 * that same editor alive. A later attempt always stages its latest edits, never an old snapshot.
 */
internal class ReturnedDrafts(
    private val onCommitFault: ((ReturnedDraftCommitFault) -> Unit)? = null,
) {
    private class Transfer(
        val slot: String,
        val profile: String?,
    ) {
        val firstMessages = mutableSetOf<FirstMessageReturn>()
        val firstMessage get() = firstMessages.isNotEmpty()
        val notices = linkedMapOf<String, String>()
        val originals = linkedMapOf<String, PendingDraft>()
        val checkpoints = mutableSetOf<ReturnedCheckpoint>()
        var warned = false
        var warnedOutcome: ReturnedDraftCommitOutcome? = null
    }

    private val pending = linkedMapOf<SessionState, Transfer>()
    val waiting get() = pending.isNotEmpty()
    var lastCommitOutcome: ReturnedDraftCommitOutcome? = null
        private set
    var lastCommitFault: ReturnedDraftCommitFault? = null
        private set

    fun retainedEditor(
        profile: String?,
        slot: String,
    ): SessionState? =
        pending.entries
            .firstOrNull { (_, transfer) ->
                transfer.firstMessage && transfer.profile == profile && transfer.slot == slot
            }?.key

    private fun alreadyReturnedTo(
        editor: SessionState,
        original: PendingDraft?,
    ): Boolean {
        val transfer = pending[editor] ?: return false
        return original != null &&
            transfer.slot == editor.composerSlot &&
            transfer.profile == editor.botProfile &&
            transfer.originals[original.createKey] == original
    }

    fun returningCheckpoints(): Set<ReturnedCheckpoint> = pending.values.flatMapTo(mutableSetOf()) { it.checkpoints }

    private fun firstTransfer(editor: SessionState): Transfer? =
        pending[editor]?.takeIf { it.firstMessage && it.profile == editor.botProfile && it.slot == editor.composerSlot }

    fun stagedFirstRow(
        editor: SessionState,
        submission: String,
    ): PendingDraft? = firstTransfer(editor)?.originals?.get(submission)

    fun retainedFirstMessage(
        editor: SessionState,
        message: FirstMessageReturn,
    ): FirstMessageReturn? =
        firstTransfer(editor)?.firstMessages?.firstOrNull {
            it == message || message.original == null && it.copy(original = null) == message
        }

    fun finishFirstMessage(
        editor: SessionState,
        submission: String,
    ) {
        val transfer = firstTransfer(editor) ?: return
        // The successful write includes the entire edited composer, including a replacement with this same key.
        if (!transfer.firstMessages.removeAll { it.submission == submission }) return
        transfer.originals.remove(submission)
        transfer.notices.remove(submission)
        if (transfer.notices.isEmpty()) {
            pending.remove(editor)
            editor.finishDraftReturn()
        }
    }

    fun stage(
        editor: SessionState,
        submission: String,
        draft: NewChatDraft,
        notice: String,
        firstMessage: FirstMessageReturn? = null,
        expected: PendingDraft? = null,
        checkpoint: ReturnedCheckpoint? = null,
    ) {
        val transfer = pending.getOrPut(editor) { Transfer(editor.composerSlot, editor.botProfile) }
        if (firstMessage != null) transfer.firstMessages.add(firstMessage)
        transfer.notices[submission] = notice
        if (checkpoint != null && checkpoint.profile == editor.botProfile && checkpoint.key == submission) {
            transfer.checkpoints.add(checkpoint)
        }
        if (expected != null && expected.botProfile == editor.botProfile && expected.createKey == submission) {
            // restoreOnce may retry after a disk failure. Keep the user's latest edit.
            if (firstMessage == null && alreadyReturnedTo(editor, expected)) return
            transfer.originals[submission] = expected
        } else {
            transfer.originals.remove(submission)
        }
        editor.showReturnedDraft(draft)
    }

    private fun recordFault(
        outcome: ReturnedDraftCommitOutcome,
        detail: String,
    ) {
        val fault = ReturnedDraftCommitFault(outcome, detail)
        lastCommitOutcome = outcome
        lastCommitFault = fault
        // Never include draft text, profile names, session IDs, or raw exception messages.
        Log.w("ReturnedDrafts", "commit failed: outcome=${fault.outcome} detail=${fault.detail}")
        try {
            onCommitFault?.invoke(fault)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (observerError: Exception) {
            Log.w("ReturnedDrafts", "fault observer failed: type=${observerError.javaClass.simpleName}")
        }
    }

    fun warn(outcome: ReturnedDraftCommitOutcome = ReturnedDraftCommitOutcome.DiskWriteFailed) {
        val message =
            when (outcome) {
                ReturnedDraftCommitOutcome.InvariantViolation,
                ReturnedDraftCommitOutcome.StoreMismatch,
                -> "原稿暂留在内存中，尚未保存（草稿状态异常）。请先保留内容，稍后重试或重新打开会话。"
                ReturnedDraftCommitOutcome.DiskWriteFailed,
                ReturnedDraftCommitOutcome.Committed,
                -> "原稿暂留在内存中，尚未保存。请先保留内容，检查手机存储后再试。"
            }
        for ((editor, transfer) in pending) {
            if (transfer.warned &&
                transfer.warnedOutcome == outcome &&
                editor.queueFeedback?.operation == "returned"
            ) {
                continue
            }
            transfer.warned = true
            transfer.warnedOutcome = outcome
            editor.feedback.report(SessionIssue.DraftStore, message, "returned")
        }
    }

    fun commitWithOutcome(
        prefs: SharedPreferences,
        store: ComposerDraftStore?,
        writeIndex: (SharedPreferences.Editor) -> Unit,
    ): ReturnedDraftCommitOutcome {
        if (pending.isEmpty()) {
            lastCommitFault = null
            lastCommitOutcome = ReturnedDraftCommitOutcome.Committed
            return ReturnedDraftCommitOutcome.Committed
        }
        val storage = ChatPreferences.of(prefs)
        if (store == null || store.preferences !== storage) {
            recordFault(ReturnedDraftCommitOutcome.StoreMismatch, "store_mismatch")
            warn(ReturnedDraftCommitOutcome.StoreMismatch)
            return ReturnedDraftCommitOutcome.StoreMismatch
        }
        var invariantCode: String? = null
        val result =
            storage.writing {
                storage.commitRevocationDetailed {
                    // An earlier failed commit can already have published identical values in RAM.
                    // Make even a later first attempt a real disk write, without touching unrelated keys.
                    putString("delivery-revision", UUID.randomUUID().toString())
                    val previous = readDraftTableWithout(storage, "")
                    for ((editor, transfer) in pending) {
                        if (editor.botProfile != transfer.profile || editor.composerSlot != transfer.slot) {
                            invariantCode = "editor_binding_mismatch"
                            throw IllegalStateException("editor_binding_mismatch")
                        }
                        if (!editor.writeComposerCheckpoint(this, editor.queue)) {
                            invariantCode = "composer_checkpoint_missing"
                            throw IllegalStateException("composer_checkpoint_missing")
                        }
                        if (!transfer.firstMessage) continue
                        for (id in transfer.notices.keys) {
                            if (previous.canMovePendingEditor(id, transfer.originals[id])) {
                                store.writeTo(this, "pending:$id", ComposerQueue(), "", emptyList())
                            }
                        }
                    }
                    removeMatchingDrafts(storage, pending.values.flatMap { it.originals.values })
                    writeIndex(this)
                }
            }
        return when (result) {
            RevocationCommitResult.Committed -> {
                lastCommitFault = null
                lastCommitOutcome = ReturnedDraftCommitOutcome.Committed
                for ((editor, transfer) in pending) {
                    editor.finishDraftReturn()
                    if (!transfer.warned) {
                        for ((id, message) in transfer.notices) {
                            editor.feedback.report(SessionIssue.Sending, message, id)
                        }
                    }
                }
                pending.clear()
                ReturnedDraftCommitOutcome.Committed
            }
            is RevocationCommitResult.Failed -> {
                val isInvariant =
                    invariantCode != null ||
                        (result.reason == RevocationCommitFailure.UpdateFailed && result.cause.isInvariantUpdateCause())
                val outcome =
                    if (isInvariant) {
                        ReturnedDraftCommitOutcome.InvariantViolation
                    } else {
                        ReturnedDraftCommitOutcome.DiskWriteFailed
                    }
                val detail =
                    invariantCode
                        ?: when (result.reason) {
                            RevocationCommitFailure.UpdateFailed ->
                                "update_exception:${result.cause?.javaClass?.simpleName ?: "unknown"}"
                            RevocationCommitFailure.CommitFailed ->
                                "commit_exception:${result.cause?.javaClass?.simpleName ?: "unknown"}"
                            RevocationCommitFailure.WriteRejected -> "disk_write_rejected"
                        }
                recordFault(outcome, detail)
                warn(outcome)
                outcome
            }
        }
    }

    fun commit(
        prefs: SharedPreferences,
        store: ComposerDraftStore?,
        writeIndex: (SharedPreferences.Editor) -> Unit,
    ): Boolean = commitWithOutcome(prefs, store, writeIndex) == ReturnedDraftCommitOutcome.Committed

    fun detach() {
        pending.clear()
        lastCommitFault = null
        lastCommitOutcome = null
    }
}

private fun Exception?.isInvariantUpdateCause(): Boolean =
    when (this) {
        is IllegalStateException,
        is IllegalArgumentException,
        is NullPointerException,
        is IndexOutOfBoundsException,
        is NoSuchElementException,
        -> true
        else -> false
    }

/** Keep the returned input apart from the optional row that proves which pending slot can be removed. */
internal data class FirstMessageReturn(
    val submission: String,
    val turn: QueuedPrompt?,
    val fromQueue: Boolean,
    val draftWithoutTurn: NewChatDraft?,
    val original: PendingDraft?,
) {
    override fun toString() = "FirstMessageReturn"
}

/** A later submission may have reused the same physical editor while the first commit was pending. */
internal fun List<PendingDraft>.canMovePendingEditor(
    id: String,
    expected: PendingDraft?,
): Boolean = id.isNotBlank() && none { (it.slot == id || it.createKey == id) && it != expected }

/** Identity of a pre-submit edit while it moves from the session index to its editor. */
internal data class ReturnedCheckpoint(
    val profile: String?,
    val sid: String,
    val slot: String,
    val key: String,
    private val body: String,
    private val pending: NativeCheckpoint?,
) {
    override fun toString() = "ReturnedCheckpoint"
}

internal fun SessionState.returnedCheckpoint(
    editor: SessionState,
    key: String,
    body: String,
    pending: NativeCheckpoint?,
): ReturnedCheckpoint? {
    val sid = sessionId?.takeIf(String::isNotBlank) ?: return null
    if (key.isBlank() || botProfile != editor.botProfile || placeholderSid || pending?.hasSubmissionRisk == true) return null
    if (observedNative != null || firstPhoneInput != null || hostedRoomKey != null) return null
    val slot = editor.unmovedDraftSlot?.takeIf(String::isNotBlank) ?: localSessionSlot(botProfile, sid, false)
    return ReturnedCheckpoint(botProfile, sid, slot, key, body, pending)
}

internal fun SavedSession.returnedCheckpoint(): ReturnedCheckpoint? {
    val key = createKey?.takeIf(String::isNotBlank) ?: return null
    if (localArchive || observedNative != null || firstPhoneInput != null || nativePending?.hasSubmissionRisk == true) return null
    return ReturnedCheckpoint(botProfile, sid, localSlot, key, pendingText.orEmpty(), nativePending)
}

/** Clear only the exact edit. Preserve other receipts and the slot's restrictive metadata during the startup union. */
internal fun List<SavedSession>.withoutReturnedCheckpoints(returning: Set<ReturnedCheckpoint>): List<SavedSession> {
    if (returning.isEmpty()) return this
    return map { row ->
        if (row.returnedCheckpoint() in returning) row.copy(createKey = null, pendingText = null, nativePending = null) else row
    }
}
