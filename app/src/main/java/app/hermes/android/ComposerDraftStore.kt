package app.hermes.android

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

internal val damagedComposerAttachment = ComposerAttachment("damaged-selection", "附件记录已损坏，请移除后重选", "application/octet-stream", 0)

/** Keep damaged selections visible and removable. Sending a surviving text alone would change the user's message. */
internal fun recoverEditableAttachments(read: () -> JSONArray?): List<ComposerAttachment> =
    try {
        decodeComposerAttachments(read())
    } catch (_: Exception) {
        listOf(damagedComposerAttachment)
    }

internal fun JSONObject.editableAttachments(): List<ComposerAttachment> =
    recoverEditableAttachments { if (has("attachments")) getJSONArray("attachments") else null }

/** Unsent composer text belongs to a view slot independently of any submitted message. */
internal class ComposerDraftStore(
    private val prefs: SharedPreferences,
) {
    val initialProfile: String? get() = prefs.getString("mo_composer_initial_bot", null)

    fun assignInitialProfile(profile: String): Boolean = prefs.edit().putString("mo_composer_initial_bot", profile).commit()

    fun newSlot(profile: String?): String = if (profile == initialProfile) "new" else newComposerSlot(profile)

    init {
        synchronized(prefs) {
            if (initialProfile != null && !listOf(
                    key("new"), queueKey("new"), attachmentKey("new"), rewriteKey("new"), rewriteReplyKey("new"), issuesKey("new"),
                ).any(prefs::contains)
            ) {
                prefs.edit().remove("mo_composer_initial_bot").apply()
            }
            val moves = readSavedSessionIndex(prefs).legacyArchiveDraftSlots.filterValues { !prefs.contains("mo_archive_split:$it") }
            if (moves.isNotEmpty()) {
                val editor = prefs.edit()
                for ((from, to) in moves) {
                    for ((source, target) in archivePreferenceMoves(from, to)) {
                        prefs.getString(source, null)?.let { editor.putString(target, it).remove(source) }
                    }
                    // An app restart can precede the index rewrite. Never claim the new native draft on a retry.
                    editor.putBoolean("mo_archive_split:$to", true)
                }
                editor.apply()
            }
        }
    }

    fun read(slot: String): String = prefs.getString(key(slot), null).orEmpty()

    fun readIssues(slot: String) = decodeSessionNotices(prefs.getString(issuesKey(slot), null))

    fun writeIssues(slot: String, notices: List<SessionNotice>) {
        val editor = prefs.edit()
        if (notices.isEmpty()) editor.remove(issuesKey(slot)) else editor.putString(issuesKey(slot), notices.encodeNotices())
        editor.apply()
    }

    fun recordRecovery(slot: String, key: String, text: String) {
        val recovery = SessionNotice(text, SessionIssue.Sending, key)
        writeIssues(slot, listOf(recovery) + readIssues(slot).filterNot { it.key == recovery.key })
    }

    fun bubble(profile: String, id: String?): BubbleDraftStore =
        BubbleDraftStore(prefs, "mo_bubble:${profile.length}:$profile:" + (id?.let { "session:$it" } ?: "new"))

    fun readRewrite(slot: String): String? = prefs.getString(rewriteKey(slot), null)

    fun readRewriteReply(slot: String): DraftReply? {
        val stored = prefs.getString(rewriteReplyKey(slot), null) ?: return null
        return runCatching { JSONObject(stored).readReply() }.getOrNull() ?: invalidDraftReply
    }

    fun writeRewrite(slot: String, text: String?, sync: Boolean, reply: DraftReply? = null): Boolean {
        val editor = prefs.edit()
        if (text.isNullOrEmpty()) editor.remove(rewriteKey(slot)) else editor.putString(rewriteKey(slot), text)
        if (text.isNullOrEmpty() || reply == null) {
            editor.remove(rewriteReplyKey(slot))
        } else {
            editor.putString(rewriteReplyKey(slot), JSONObject().apply { writeReply(reply) }.toString())
        }
        if (sync) return editor.commit()
        editor.apply()
        return true
    }

    fun readQueue(slot: String): ComposerQueue = ComposerQueue.decode(prefs.getString(queueKey(slot), null))

    /** Cover evicted sessions, Bot-specific new-chat slots and submissions waiting for their SID. */
    fun pauseUnauthorizedQueues(allowed: Set<String>) {
        val prefix = queueKey("")
        val pending = readDraftTableWithout(prefs, "").associate { it.createKey to it.botProfile }
        var editor: SharedPreferences.Editor? = null
        for ((key, raw) in prefs.all) {
            if (!key.startsWith(prefix) || raw !is String) continue
            val slot = key.removePrefix(prefix)
            val owner = when {
                slot == "new" -> initialProfile
                slot.startsWith("pending:") -> pending[slot.removePrefix("pending:")]
                else -> slot.removePrefix("session:").removePrefix("archive:").sessionProfile()
            }
            if (allowed.isNotEmpty() && (owner == null || owner in allowed)) continue
            val stored = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            if ((stored.optJSONArray("entries")?.length() ?: 0) == 0 || stored.optBoolean("paused")) continue
            stored.put("paused", true).remove("resumedTurn")
            if (editor == null) editor = prefs.edit()
            editor.putString(key, stored.toString())
        }
        editor?.commit()
    }

    fun readAttachments(slot: String): List<ComposerAttachment> =
        recoverEditableAttachments { prefs.getString(attachmentKey(slot), null)?.let(::JSONArray) }

    /** Draft and queue are one editor transaction, including drag-to-edit and the durable steer handoff. */
    fun save(
        slot: String,
        queue: ComposerQueue,
        draft: String,
        attachments: List<ComposerAttachment> = emptyList(),
    ): Boolean {
        val editor = prefs.edit()
        writeTo(editor, slot, queue, draft, attachments)
        return editor.commit()
    }

    fun writeTo(
        editor: SharedPreferences.Editor,
        slot: String,
        queue: ComposerQueue,
        draft: String,
        attachments: List<ComposerAttachment> = emptyList(),
    ) {
        if (draft.isEmpty()) editor.remove(key(slot)) else editor.putString(key(slot), draft)
        if (queue == ComposerQueue()) editor.remove(queueKey(slot)) else editor.putString(queueKey(slot), queue.encode())
        if (attachments.isEmpty()) {
            editor.remove(attachmentKey(slot))
        } else {
            editor.putString(attachmentKey(slot), attachments.toAttachmentJson().toString())
        }
    }

    fun write(
        slot: String,
        text: String,
    ) {
        synchronized(prefs) {
            val editor = prefs.edit()
            if (text.isEmpty()) {
                editor.remove(key(slot))
            } else {
                editor.putString(key(slot), text)
            }
            editor.apply()
        }
    }

    /** Promotes a draft to its confirmed slot, preserving both edits when they differ. */
    fun move(
        from: String,
        to: String,
    ): Boolean =
        synchronized(prefs) {
            val text = read(from)
            val queue = readQueue(from)
            val files = readAttachments(from)
            if (from == to) return@synchronized false
            val editor = prefs.edit()
            val releasesInitial = from == "new" && initialProfile != null
            if (releasesInitial) editor.remove("mo_composer_initial_bot")
            val issues = readIssues(from)
            if (issues.isNotEmpty()) {
                val moved = (issues + readIssues(to)).distinctBy { it.key }
                editor.remove(issuesKey(from)).putString(issuesKey(to), moved.encodeNotices())
            }
            val rewrite = readRewrite(from)
            val rewriteReply = readRewriteReply(from)
            if (rewrite != null && readRewrite(to).let { it == null || it == rewrite && readRewriteReply(to) == rewriteReply }) {
                editor.remove(rewriteKey(from)).putString(rewriteKey(to), rewrite)
                editor.remove(rewriteReplyKey(from))
                editor.putString(rewriteReplyKey(to), prefs.getString(rewriteReplyKey(from), null))
            }
            if (text.isEmpty() && files.isEmpty() && queue == ComposerQueue()) {
                return@synchronized (releasesInitial || issues.isNotEmpty() || rewrite != null) && editor.commit()
            }

            val target = read(to)
            val destination = readQueue(to)
            val targetFiles = readAttachments(to)
            val mergedFiles = (targetFiles + files).distinctBy { it.id }
            val hasIncomingDraft = text.isNotEmpty() || files.isNotEmpty() || queue.hasSources
            val identical = text == target && files == targetFiles && queue.draftReferences == destination.draftReferences &&
                queue.draftReply == destination.draftReply
            val separate =
                hasIncomingDraft &&
                    !identical &&
                    (
                        destination.separateSources(queue.draftReferences, target, targetFiles, queue.draftReply) ||
                            mergedFiles.count { it.isImage } > MAX_COMPOSER_IMAGES
                    )
            if (separate) {
                val held = QueuedPrompt(Api.newIdempotencyKey(), text, files, queue.draftReferences, reply = queue.draftReply)
                val original = destination.merge(queue.clearSources())
                writeTo(editor, to, original.holdForReview(held), target, targetFiles)
            } else {
                val merged = if (text.isEmpty() || target == text) target else appendQueuedText(target, text)
                writeTo(editor, to, destination.merge(queue), merged, mergedFiles)
            }
            editor
                .remove(key(from))
                .remove(queueKey(from))
                .remove(attachmentKey(from))
                .commit()
        }

    companion object {
        internal fun archivePreferenceMoves(
            from: String,
            to: String,
        ): List<Pair<String, String>> =
            listOf(
                key(from) to key(to),
                issuesKey(from) to issuesKey(to),
                rewriteKey(from) to rewriteKey(to),
                rewriteReplyKey(from) to rewriteReplyKey(to),
                queueKey(from) to queueKey(to),
                attachmentKey(from) to attachmentKey(to),
            )

        private fun key(slot: String): String = "mo_composer_draft:$slot"

        private fun rewriteKey(slot: String): String = "mo_rewrite_draft:$slot"

        private fun rewriteReplyKey(slot: String): String = "mo_rewrite_reply:$slot"

        private fun issuesKey(slot: String): String = "mo_session_issues:$slot"

        private fun queueKey(slot: String): String = "mo_composer_queue:$slot"

        private fun attachmentKey(slot: String): String = "mo_composer_attachments:$slot"
    }
}
