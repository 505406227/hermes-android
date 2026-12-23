package app.hermes.android

import android.content.SharedPreferences

/**
 * A refusal is not a send. Hand the original to its editor before retiring the optimistic
 * bubble. Until a single disk commit covers the editor, queue, files and outgoing index, keep
 * that same editor alive. A later attempt always stages its latest edits, never an old snapshot.
 */
internal class ReturnedDrafts {
    private class Transfer(
        val slot: String,
        val profile: String?,
        val firstMessage: Boolean,
    ) {
        val notices = linkedMapOf<String, String>()
        var warned = false
    }

    private val pending = linkedMapOf<SessionState, Transfer>()
    val waiting get() = pending.isNotEmpty()

    fun retainedEditor(
        profile: String?,
        slot: String,
    ): SessionState? =
        pending.entries
            .firstOrNull { (_, transfer) ->
                transfer.firstMessage && transfer.profile == profile && transfer.slot == slot
            }?.key

    fun stage(
        editor: SessionState,
        submission: String,
        draft: NewChatDraft,
        notice: String,
        firstMessage: Boolean = false,
    ) {
        val transfer = pending.getOrPut(editor) { Transfer(editor.composerSlot, editor.botProfile, firstMessage) }
        transfer.notices[submission] = notice
        editor.showReturnedDraft(draft)
    }

    fun warn() {
        for ((editor, transfer) in pending) {
            if (transfer.warned && editor.queueFeedback?.operation == "returned") continue
            transfer.warned = true
            editor.feedback.report(
                SessionIssue.DraftStore,
                "原稿暂留在内存中，尚未保存。请先保留内容，检查手机存储后再试。",
                "returned",
            )
        }
    }

    fun commit(
        prefs: SharedPreferences,
        store: ComposerDraftStore?,
        writeIndex: (SharedPreferences.Editor) -> Unit,
    ): Boolean {
        if (pending.isEmpty()) return true
        val saved =
            store != null &&
                prefs.commitRevocation {
                    // An earlier failed commit can already have published identical values in RAM.
                    // Make even a later first attempt a real disk write, without touching unrelated keys.
                    putString(
                        "delivery-revision",
                        java.util.UUID
                            .randomUUID()
                            .toString(),
                    )
                    val originals = mutableSetOf<String>()
                    for ((editor, transfer) in pending) {
                        check(editor.botProfile == transfer.profile && editor.composerSlot == transfer.slot)
                        check(editor.writeComposerCheckpoint(this, editor.queue))
                        for (id in transfer.notices.keys) {
                            if (id.isBlank()) continue
                            originals.add(id)
                            if (transfer.firstMessage) store.writeTo(this, "pending:" + id, ComposerQueue(), "", emptyList())
                        }
                    }
                    val previous = readDraftTableWithout(prefs, "")
                    val retained = previous.filterNot { it.slot == it.createKey && it.slot in originals }
                    if (retained.size != previous.size) {
                        if (retained.isEmpty()) remove(KEY_DRAFT) else putString(KEY_DRAFT, encodeDraftTable(retained).toString())
                    }
                    writeIndex(this)
                }
        if (!saved) {
            warn()
            return false
        }
        for ((editor, transfer) in pending) {
            editor.finishDraftReturn()
            if (!transfer.warned) {
                for ((id, message) in transfer.notices) editor.feedback.report(SessionIssue.Sending, message, id)
            }
        }
        pending.clear()
        return true
    }

    fun detach() = pending.clear()
}
