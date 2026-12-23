package app.hermes.android

import android.content.Context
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
    private val delivery: DeliveryEvidence? = null,
) {
    constructor(context: Context, account: AccountStorageScope) : this(
        account.chatPreferences(context),
        DeliveryEvidence(context, account.key, "waiting"),
    )

    val initialProfile: String? get() = prefs.getString("mo_composer_initial_bot", null)

    fun assignInitialProfile(profile: String): Boolean = prefs.edit().putString("mo_composer_initial_bot", profile).commit()

    fun newSlot(profile: String?): String = if (profile == initialProfile) "new" else newComposerSlot(profile)

    init {
        synchronized(prefs) {
            if (initialProfile != null &&
                !listOf(
                    key("new"),
                    queueKey("new"),
                    attachmentKey("new"),
                    rewriteKey("new"),
                    rewriteReplyKey("new"),
                    issuesKey("new"),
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

    fun writeIssues(
        slot: String,
        notices: List<SessionNotice>,
    ) {
        val editor = prefs.edit()
        if (notices.isEmpty()) editor.remove(issuesKey(slot)) else editor.putString(issuesKey(slot), notices.encodeNotices())
        editor.apply()
    }

    fun recordRecovery(
        slot: String,
        key: String,
        text: String,
    ) {
        val recovery = SessionNotice(text, SessionIssue.Sending, key)
        writeIssues(slot, listOf(recovery) + readIssues(slot).filterNot { it.key == recovery.key })
    }

    fun bubble(
        profile: String,
        id: String?,
    ): BubbleDraftStore = BubbleDraftStore(prefs, bubbleKey(profile, id?.let { localSessionSlot(profile, it, false) } ?: "new"))

    fun bubbleFor(
        session: SessionState,
        profile: String,
    ): BubbleDraftStore =
        BubbleDraftStore(prefs) {
            session.boundDraftSlot(this, profile)?.let { bubbleKey(profile, it) }
        }

    private fun bubbleKey(
        profile: String,
        slot: String,
    ): String {
        val target = if (slot == "new") newComposerSlot(profile) else slot
        return "mo_bubble:${profile.length}:$profile:$target"
    }

    /** Promote an open bubble and its editor in the same preferences transaction.
     * If there is a second bubble edit, keep both without granting background delivery. */
    private fun moveBubble(
        editor: SharedPreferences.Editor,
        profile: String?,
        from: String,
        to: String,
        queue: ComposerQueue,
    ): ComposerQueue {
        if (profile == null) return queue
        val source = bubbleKey(profile, from)
        val target = bubbleKey(profile, to)
        if (source == target) return queue
        val raw = prefs.getString(source, null) ?: return queue
        val existing = prefs.getString(target, null)
        if (existing == null || existing == raw) {
            editor.remove(source).putString(target, raw)
            return queue
        }
        val copy = BubbleDraftStore(prefs, source).read() ?: return queue
        editor.remove(source)
        return queue.holdForReview(
            QueuedPrompt(
                Api.newIdempotencyKey(),
                copy.text,
                uncertain = copy.uncertain,
                draftOnly = true,
                separateDraft = true,
            ),
        )
    }

    fun readRewrite(slot: String): String? = prefs.getString(rewriteKey(slot), null)

    fun readRewriteReply(slot: String): DraftReply? {
        val stored = prefs.getString(rewriteReplyKey(slot), null) ?: return null
        return runCatching { JSONObject(stored).readReply() }.getOrNull() ?: invalidDraftReply
    }

    fun writeRewrite(
        slot: String,
        text: String?,
        sync: Boolean,
        reply: DraftReply? = null,
    ): Boolean {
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

    private fun ComposerQueue.dispatchIdentity(): String = entries.joinToString("") { "${it.id.length}:${it.id}" }

    fun dispatchPermitted(
        slot: String,
        queue: ComposerQueue,
    ): Boolean =
        queue.paused ||
            queue.entries.isEmpty() ||
            queue.awaitingReview ||
            delivery?.matches(slot, queue.dispatchIdentity()) != false

    fun readQueue(
        slot: String,
        onUnverified: () -> Unit = {},
    ): ComposerQueue {
        val queue = ComposerQueue.decode(prefs.getString(queueKey(slot), null))
        if (dispatchPermitted(slot, queue)) return queue
        // The private data survives an interrupted revocation or upgrade. Its old automatic
        // dispatch permission does not survive without the matching evidence.
        onUnverified()
        return queue.pauseWaiting()
    }

    /** Cover evicted sessions, Bot-specific new-chat slots and submissions waiting for their SID. */
    fun pauseUnauthorizedQueues(allowed: Set<String>): Boolean =
        synchronized(prefs) {
            val prefix = queueKey("")
            val pending = readDraftTableWithout(prefs, "").associate { it.createKey to it.botProfile }
            val pauses = linkedMapOf<String, String>()
            for ((key, raw) in prefs.all) {
                if (!key.startsWith(prefix) || raw !is String) continue
                val slot = key.removePrefix(prefix)
                val owner =
                    when {
                        slot == "new" -> initialProfile
                        slot.startsWith("pending:") -> pending[slot.removePrefix("pending:")]
                        else -> slot.removePrefix("session:").removePrefix("archive:").sessionProfile()
                    }
                if (allowed.isNotEmpty() && (owner == null || owner in allowed)) continue
                val stored = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                if ((stored.optJSONArray("entries")?.length() ?: 0) == 0) continue
                delivery?.revoke(slot)
                if (stored.optBoolean("paused")) continue
                stored.put("paused", true).remove("resumedTurn")
                pauses[key] = stored.toString()
            }
            pauses.isEmpty() ||
                prefs.commitRevocation {
                    for ((key, raw) in pauses) putString(key, raw)
                }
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
        if (queue.paused && queue.entries.isNotEmpty()) {
            return prefs.commitRevocation { writeTo(this, slot, queue, draft, attachments) }
        }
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
        if (delivery != null && (queue.entries.isNotEmpty() || prefs.contains(queueKey(slot)))) {
            if (queue.paused || queue.entries.isEmpty() || queue.awaitingReview) {
                delivery.revoke(slot)
            } else {
                delivery.grant(slot, queue.dispatchIdentity())
            }
        }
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

    /** A promotion must not turn a second editor (or an unfinished rewrite) into part of a send. */
    fun move(
        from: String,
        to: String,
        boundProfile: String? = null,
    ): Boolean =
        synchronized(prefs) {
            if (from == to) return@synchronized true
            val sourceProfile = slotProfile(from)
            val targetProfile = slotProfile(to)
            if (sourceProfile != null && targetProfile != null && sourceProfile != targetProfile) return@synchronized false
            val profile = sourceProfile ?: targetProfile ?: boundProfile
            if (boundProfile != null && profile != boundProfile) return@synchronized false
            val hasBubble = profile != null && prefs.contains(bubbleKey(profile, from))
            if (!hasBubble &&
                (from != "new" || initialProfile == null) &&
                archivePreferenceMoves(from, to).none { prefs.contains(it.first) }
            ) {
                return@synchronized true
            }

            val text = read(from)
            val source = readQueue(from)
            // Only genuine follow-ups belong to the conversation being created. A saved
            // first message (including its own model and files) still starts a separate chat.
            val promotingNew = to.startsWith("pending:") && (from == "new" || from == newComposerSlot(profile))
            val retained = if (promotingNew) source.entries.filter { it.draftOnly } else emptyList()
            val queue =
                if (retained.isEmpty()) {
                    source
                } else {
                    val waiting = source.entries.filterNot { it.draftOnly }
                    source.copy(entries = waiting, paused = waiting.isNotEmpty() && source.paused, resumedTurn = null)
                }
            val files = readAttachments(from)
            val editor = prefs.edit()
            if (retained.isEmpty() && from == "new" && initialProfile != null) editor.remove("mo_composer_initial_bot")
            val issues = readIssues(from)
            if (issues.isNotEmpty()) {
                val (kept, forwarded) = issues.partition { issue -> retained.any { it.id == issue.operation } }
                val moved = (forwarded + readIssues(to)).distinctBy { it.key }
                if (kept.isEmpty()) editor.remove(issuesKey(from)) else editor.putString(issuesKey(from), kept.encodeNotices())
                if (moved.isNotEmpty()) editor.putString(issuesKey(to), moved.encodeNotices())
            }

            val target = read(to)
            val destination = readQueue(to)
            val targetFiles = readAttachments(to)
            val incoming = text.isNotEmpty() || files.isNotEmpty() || queue.hasSources || queue.firstTurn != null
            val occupied = target.isNotEmpty() || targetFiles.isNotEmpty() || destination.hasSources || destination.firstTurn != null
            val separate = incoming && occupied
            val transfer = if (separate) queue.clearSources().copy(firstTurn = null) else queue
            var combined = moveBubble(editor, profile, from, to, destination.merge(transfer))
            if (separate) {
                val held =
                    QueuedPrompt(
                        Api.newIdempotencyKey(),
                        text,
                        files,
                        queue.draftReferences,
                        reply = queue.draftReply,
                        draftOnly = true,
                        firstTurn = queue.firstTurn,
                    )
                combined = combined.holdForReview(held)
            }

            val rewrite = readRewrite(from)
            if (rewrite != null) {
                val reply = readRewriteReply(from)
                val existing = readRewrite(to)
                if (existing != null && (existing != rewrite || readRewriteReply(to) != reply)) {
                    combined =
                        combined.holdForReview(
                            QueuedPrompt(Api.newIdempotencyKey(), rewrite, reply = reply, draftOnly = true),
                        )
                } else {
                    editor.putString(rewriteKey(to), rewrite)
                    editor.putString(rewriteReplyKey(to), prefs.getString(rewriteReplyKey(from), null))
                }
                editor.remove(rewriteKey(from)).remove(rewriteReplyKey(from))
            }
            val useSource = incoming && !occupied
            writeTo(editor, to, combined, if (useSource) text else target, if (useSource) files else targetFiles)
            val left = ComposerQueue(entries = retained, paused = retained.isNotEmpty())
            writeTo(editor, from, left, "", emptyList())
            editor.commit()
        }

    /** Return only this not-yet-created conversation. A second edit belongs to its own slot. */
    fun returnToNewChat(
        profile: String?,
        newSlot: String,
        submissionId: String,
        draft: NewChatDraft,
        removeCheckpoint: Boolean,
        now: Long,
    ): Pair<ComposerQueue, Boolean> =
        synchronized(prefs) {
            val editor = prefs.edit()
            val pending = "pending:$submissionId"
            val queue = if (submissionId.isBlank()) draft.queue else moveBubble(editor, profile, pending, newSlot, draft.queue)
            writeTo(editor, newSlot, queue, draft.text, draft.files)
            if (submissionId.isNotBlank()) {
                writeTo(editor, pending, ComposerQueue(), "", emptyList())
                if (removeCheckpoint) {
                    val next = readDraftTableWithout(prefs, submissionId, now)
                    if (next.isEmpty()) {
                        editor.remove(KEY_DRAFT)
                    } else {
                        editor.putString(KEY_DRAFT, encodeDraftTable(next).toString())
                    }
                }
            }
            queue to runCatching { editor.commit() }.getOrDefault(false)
        }

    private fun slotProfile(slot: String): String? =
        when {
            slot == "new" -> initialProfile
            slot.startsWith("pending:") ->
                readDraftTableWithout(prefs, "")
                    .firstOrNull {
                        it.createKey == slot.removePrefix("pending:")
                    }?.botProfile
            else -> slot.removePrefix("session:").removePrefix("archive:").sessionProfile()
        }

    /** Older clients could save a second edit without a conversation or submission identity. */
    fun legacyDraft(profile: String): PendingDraft? =
        readDraftTableWithout(prefs, "").firstOrNull { draft ->
            draft.createKey.isBlank() &&
                (draft.botProfile == null || draft.botProfile == profile) &&
                (draft.firstTurn == null || !draft.firstTurn.valid || draft.firstTurn.profile == profile)
        }

    fun recoverLegacy(
        offer: LegacyDraftOffer,
        current: ComposerQueue,
    ): ComposerQueue? =
        synchronized(prefs) {
            val to = offer.slot
            val profile = offer.profile
            val draft = offer.draft
            if (to != newSlot(profile) || draft != legacyDraft(profile) || current != readQueue(to)) return@synchronized null
            val table = readDraftTableWithout(prefs, "")
            if (table.count { it == draft } != 1 || draft.createKey.isNotBlank()) return@synchronized null
            val held =
                QueuedPrompt(
                    Api.newIdempotencyKey(),
                    draft.text,
                    draft.attachments,
                    draftOnly = true,
                    firstTurn = draft.firstTurn,
                )
            val next = current.holdForReview(held)
            val remaining = table.filterNot { it == draft }
            val oldTable = prefs.getString(KEY_DRAFT, null)
            val oldQueue = prefs.getString(queueKey(to), null)
            val editor = prefs.edit().putString(queueKey(to), next.encode())
            if (remaining.isEmpty()) {
                editor.remove(KEY_DRAFT)
            } else {
                editor.putString(KEY_DRAFT, encodeDraftTable(remaining).toString())
            }
            if (editor.commit()) return@synchronized next
            // A failed SharedPreferences commit may already be visible to in-process readers.
            prefs
                .edit()
                .putString(KEY_DRAFT, oldTable)
                .putString(queueKey(to), oldQueue)
                .apply()
            null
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
