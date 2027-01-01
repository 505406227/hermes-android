package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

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

internal enum class RoutineDraftWrite { Saved, PreviouslySaved, Refused }

internal fun routineTransferKey(slot: String) = "mo_routine_transfer:$slot"

/** Unsent composer text belongs to a view slot independently of any submitted message. */
internal class ComposerDraftStore(
    preferences: SharedPreferences,
    private val delivery: DeliveryEvidence? = null,
    internal val accountKey: String? = null,
) {
    private val prefs = ChatPreferences.of(preferences)
    internal val preferences: ChatPreferences get() = prefs

    constructor(context: Context, account: AccountStorageScope) : this(
        account.chatPreferences(context),
        DeliveryEvidence(context, account.key, "waiting"),
        account.key,
    )

    val initialProfile: String? get() = prefs.getString("mo_composer_initial_bot", null)

    fun assignInitialProfile(profile: String): Boolean =
        prefs.writing {
            val previous = initialProfile
            if (previous != profile) {
                // An earlier checkpoint must not become dispatchable again on a later A -> B -> A switch.
                prefs.cancelGrant(queueKey("new"))
                if (delivery?.revoke("new") == false) return@writing false
                // Initial binding can claim unowned text, never another Bot's saved draft.
                if (previous != null && hasStoredDraft("new", previous)) return@writing false
            }
            prefs.edit().putString("mo_composer_initial_bot", profile).commit()
        }

    fun newSlot(profile: String?): String = if (profile == initialProfile) "new" else newComposerSlot(profile)

    init {
        prefs.writing {
            if (prefs.movingDraft) return@writing
            if (initialProfile != null &&
                !listOf(
                    key("new"),
                    queueKey("new"),
                    attachmentKey("new"),
                    rewriteKey("new"),
                    rewriteReplyKey("new"),
                    issuesKey("new"),
                    quickReplyDraftsKey("new"),
                ).any(prefs::contains)
            ) {
                prefs.edit().remove("mo_composer_initial_bot").apply()
            }
            val rawSessions = prefs.peekRawStringNoQuarantine(KEY_SESSIONS)
            val mayNeedArchiveSplit =
                LegacySessionData.hasSingleSlot(prefs) ||
                    (rawSessions != null && (rawSessions.contains("\"rid\"") || rawSessions.contains("\\u")))
            val moves =
                if (mayNeedArchiveSplit) {
                    readSavedSessionIndex(prefs).legacyArchiveDraftSlots.filterValues { !prefs.contains("mo_archive_split:$it") }
                } else {
                    emptyMap()
                }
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

    fun readMarker(slot: String): String? = prefs.getString(markerKey(slot), null)

    fun ensureMarker(slot: String): String =
        prefs.writing {
            val existing = prefs.getString(markerKey(slot), null)
            if (!existing.isNullOrBlank()) return@writing existing
            val created = UUID.randomUUID().toString()
            prefs.edit().putString(markerKey(slot), created).commit()
            created
        }

    /** Transfer only text. A failed commit must not leave the appended value visible on reopen. */
    internal fun publishRoutineDraft(
        slot: String,
        expected: String,
        draft: String,
        transferId: String,
        onConfirmed: () -> Unit,
    ): RoutineDraftWrite =
        prefs.writing {
            val field = key(slot)
            val receipt = routineTransferKey(slot)
            if (prefs.peekRawStringNoQuarantine(receipt) == transferId) return@writing RoutineDraftWrite.PreviouslySaved
            if (prefs.peekRawStringNoQuarantine(field).orEmpty() != expected) return@writing RoutineDraftWrite.Refused
            // The inbox is a separate preferences file. A crash or failed removal must not duplicate this delivery.
            if (prefs.publish(mapOf(field to draft, receipt to transferId), onConfirmed)) {
                RoutineDraftWrite.Saved
            } else {
                RoutineDraftWrite.Refused
            }
        }

    internal fun forgetRoutineTransfer(
        slot: String,
        transferId: String,
    ) {
        prefs.writing {
            val receipt = routineTransferKey(slot)
            if (prefs.peekRawStringNoQuarantine(receipt) == transferId) prefs.edit().remove(receipt).apply()
        }
    }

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
        prefs.writing {
            writeIssues(slot, listOf(recovery) + readIssues(slot).filterNot { it.key == recovery.key })
        }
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

    fun hasStoredDraft(
        slot: String?,
        profile: String?,
    ): Boolean =
        prefs.writing {
            if (slot == null) return@writing false
            if (profile != null && prefs.contains(bubbleKey(profile, slot))) return@writing true
            archivePreferenceMoves(slot, slot).any { prefs.contains(it.first) }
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
    ): Boolean =
        prefs.writing {
            val editor = prefs.edit()
            if (text.isNullOrEmpty()) editor.remove(rewriteKey(slot)) else editor.putString(rewriteKey(slot), text)
            if (text.isNullOrEmpty() || reply == null) {
                editor.remove(rewriteReplyKey(slot))
            } else {
                editor.putString(rewriteReplyKey(slot), JSONObject().apply { writeReply(reply) }.toString())
            }
            if (sync) return@writing editor.commit()
            editor.apply()
            true
        }

    // A pending submission and the initial "new" slot are not namespaced by Bot.
    // An old grant containing only entry IDs cannot prove which Bot owns these slots.
    private fun ComposerQueue.dispatchIdentity(
        slot: String,
        profile: String?,
    ): String? {
        val ids = entries.joinToString("") { "${it.id.length}:${it.id}" }
        if (slot != "new" && !slot.startsWith("pending:")) return ids
        if (profile.isNullOrBlank()) return null
        return "owner:${profile.length}:$profile:$ids"
    }

    fun dispatchPermitted(
        slot: String,
        queue: ComposerQueue,
    ): Boolean =
        queue.paused ||
            queue.entries.isEmpty() ||
            queue.awaitingReview ||
            delivery == null ||
            queue.dispatchIdentity(slot, slotProfile(slot))?.let { delivery.matches(slot, it) } == true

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
        prefs.writing {
            val prefix = queueKey("")
            val pending = readDraftTableWithout(prefs, "").groupBy { it.createKey }.mapValues { it.value.singleOrNull()?.botProfile }

            fun denied(slot: String): Boolean {
                val owner =
                    when {
                        slot == "new" -> initialProfile
                        slot.startsWith("pending:") -> pending[slot.removePrefix("pending:")]
                        else -> slot.removePrefix("session:").removePrefix("archive:").sessionProfile()
                    }
                return owner == null || owner !in allowed
            }

            prefs.cancelPendingGrants(allowed)
            var revoked = true
            val pauses = linkedMapOf<String, String>()
            for ((key, raw) in prefs.all) {
                if (!key.startsWith(prefix) || raw !is String) continue
                val slot = key.removePrefix(prefix)
                if (!denied(slot)) continue
                val stored = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                if ((stored.optJSONArray("entries")?.length() ?: 0) == 0) continue
                if (delivery?.revoke(slot) == false) revoked = false
                if (stored.optBoolean("paused")) continue
                stored.put("paused", true).remove("resumedTurn")
                pauses[key] = stored.toString()
            }
            // Persist every pause even when revoking a single evidence file failed.
            val saved =
                pauses.isEmpty() ||
                    prefs.commitRevocation {
                        for ((key, raw) in pauses) putString(key, raw)
                    }
            saved && revoked
        }

    fun readAttachments(slot: String): List<ComposerAttachment> =
        recoverEditableAttachments { prefs.getString(attachmentKey(slot), null)?.let(::JSONArray) }

    fun readExternalDrafts(slot: String): List<QueuedPrompt> {
        val raw = prefs.getString(quickReplyDraftsKey(slot), null) ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return runCatching {
            ComposerQueue.decode(JSONObject().put("entries", array).toString()).entries
        }.getOrDefault(emptyList())
    }

    /** Persist an unsent external quick reply under a disjoint key so concurrent foreground composer edits never overwrite it. */
    fun preserveExternalDraft(
        slot: String,
        text: String,
    ): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        return prefs.writing {
            val existing = readExternalDrafts(slot)
            val entry = QueuedPrompt(id = Api.newIdempotencyKey(), text = clean, draftOnly = true, separateDraft = true)
            val encoded = JSONArray().also { arr -> (existing + entry).forEach { arr.put(it.encode()) } }.toString()
            prefs.edit().putString(quickReplyDraftsKey(slot), encoded).commit()
        }
    }

    internal data class AbsorbedExternalDraftResult(
        val queue: ComposerQueue,
        val draft: String,
        val attachments: List<ComposerAttachment>,
        val absorbedCount: Int,
    )

    /** Atomically absorb preserved external quick replies into live in-memory composer state without overwriting edits or auto-sending. */
    fun absorbExternalDraftsIntoLiveState(
        slot: String,
        currentQueue: ComposerQueue,
        currentDraft: String,
        currentAttachments: List<ComposerAttachment>,
        hasRewrite: Boolean = false,
    ): AbsorbedExternalDraftResult? {
        var result: AbsorbedExternalDraftResult? = null
        val ok =
            prefs.writing {
                val external = readExternalDrafts(slot)
                if (external.isEmpty()) {
                    result = AbsorbedExternalDraftResult(currentQueue, currentDraft, currentAttachments, 0)
                    return@writing true
                }
                val cleanEmpty =
                    !hasRewrite &&
                        currentDraft.isEmpty() &&
                        currentAttachments.isEmpty() &&
                        currentQueue == ComposerQueue(firstTurn = currentQueue.firstTurn)
                if (cleanEmpty && external.size == 1) {
                    val nextDraft = external.single().text
                    val editor = prefs.edit()
                    writeTo(editor, slot, currentQueue, nextDraft, currentAttachments)
                    editor.remove(quickReplyDraftsKey(slot))
                    val committed = editor.commit()
                    if (committed) {
                        result = AbsorbedExternalDraftResult(currentQueue, nextDraft, currentAttachments, 1)
                    }
                    committed
                } else {
                    var combined = currentQueue
                    for (entry in external) {
                        combined = combined.holdForReview(entry.copy(draftOnly = true, separateDraft = true))
                    }
                    val committed =
                        prefs.commitRevocation {
                            writeTo(this, slot, combined, currentDraft, currentAttachments)
                            remove(quickReplyDraftsKey(slot))
                        }
                    if (committed) {
                        result = AbsorbedExternalDraftResult(combined, currentDraft, currentAttachments, external.size)
                    }
                    committed
                }
            }
        return if (ok) result else null
    }

    /** Atomically absorb preserved external quick replies into the active slot without overwriting drafts or auto-sending. */
    fun absorbExternalDrafts(slot: String): Boolean =
        prefs.writing {
            val external = readExternalDrafts(slot)
            if (external.isEmpty()) return@writing true
            val draft = read(slot)
            val queue = readQueue(slot)
            val files = readAttachments(slot)
            if (draft.isEmpty() && files.isEmpty() && queue == ComposerQueue() && external.size == 1) {
                val editor = prefs.edit()
                writeTo(editor, slot, ComposerQueue(), external.single().text, emptyList())
                editor.remove(quickReplyDraftsKey(slot))
                editor.commit()
            } else {
                var combined = queue
                for (entry in external) {
                    combined = combined.holdForReview(entry.copy(draftOnly = true, separateDraft = true))
                }
                prefs.commitRevocation {
                    writeTo(this, slot, combined, draft, files)
                    remove(quickReplyDraftsKey(slot))
                }
            }
        }

    /** Draft and queue are one editor transaction, including drag-to-edit and the durable steer handoff. */
    fun save(
        slot: String,
        queue: ComposerQueue,
        draft: String,
        attachments: List<ComposerAttachment> = emptyList(),
        rollbackOnFailure: Boolean = false,
    ): Boolean =
        prefs.writing {
            if (rollbackOnFailure) {
                // commit(false) may change RAM. Restore the slot before another write,
                // including the failure notice, can flush an unconfirmed edit.
                val edit = AliasMoveEditor(prefs)
                writeTo(edit, slot, queue, draft, attachments)
                return@writing edit.publish()
            }
            if (queue.paused && queue.entries.isNotEmpty()) {
                return@writing prefs.commitRevocation { writeTo(this, slot, queue, draft, attachments) }
            }
            val editor = prefs.edit()
            writeTo(editor, slot, queue, draft, attachments)
            editor.commit()
        }

    fun writeTo(
        editor: SharedPreferences.Editor,
        slot: String,
        queue: ComposerQueue,
        draft: String,
        attachments: List<ComposerAttachment> = emptyList(),
        preserveMarker: String? = null,
    ) {
        if (editor is AliasMoveEditor && !editor.accepts(prefs)) return
        val rawQueue = if (queue == ComposerQueue()) null else queue.encode()
        if (draft.isEmpty()) editor.remove(key(slot)) else editor.putString(key(slot), draft)
        if (rawQueue == null) editor.remove(queueKey(slot)) else editor.putString(queueKey(slot), rawQueue)
        // A full slot move transfers delivery evidence itself. Other buffered edits
        // can revoke a queue but must never grant automatic delivery.
        if (delivery != null && (editor !is AliasMoveEditor || !editor.transfersDelivery)) {
            if (rawQueue == null || queue.paused || queue.entries.isEmpty() || queue.awaitingReview) {
                prefs.cancelGrant(queueKey(slot))
                if (queue.entries.isNotEmpty() || prefs.contains(queueKey(slot))) delivery.revoke(slot)
            } else if (editor !is AliasMoveEditor) {
                // KEY_DRAFT and the queue may be staged in the same editor. The previous
                // disk image cannot identify the new pending submission.
                val owner =
                    when {
                        slot == "new" -> prefs.stagedString(editor, "mo_composer_initial_bot")
                        slot.startsWith("pending:") -> {
                            val table = prefs.stagedString(editor, KEY_DRAFT)
                            val entries = decodeDraftTable(table?.let { runCatching { JSONObject(it) }.getOrNull() })
                            entries.singleOrNull { it.createKey == slot.removePrefix("pending:") }?.botProfile
                        }
                        else -> slotProfile(slot)
                    }
                val identity = queue.dispatchIdentity(slot, owner)
                val staged =
                    prefs.grantAfterCommit(editor, queueKey(slot), rawQueue, owner) {
                        if (identity == null || owner != slotProfile(slot) || !delivery.grant(slot, identity)) delivery.revoke(slot)
                    }
                // An editor from outside this account file has no observable durable commit.
                // Saving text is still possible, but readQueue will require a manual resume.
                if (!staged) delivery.revoke(slot)
            }
        }
        if (attachments.isEmpty()) {
            editor.remove(attachmentKey(slot))
        } else {
            editor.putString(attachmentKey(slot), attachments.toAttachmentJson().toString())
        }
        when {
            preserveMarker != null -> editor.putString(markerKey(slot), preserveMarker)
            draft.isEmpty() && attachments.isEmpty() && queue == ComposerQueue() -> {
                editor.remove(markerKey(slot))
            }
            else -> editor.putString(markerKey(slot), UUID.randomUUID().toString())
        }
    }

    fun write(
        slot: String,
        text: String,
    ) {
        prefs.writing {
            val editor = prefs.edit()
            if (text.isEmpty()) {
                editor.remove(key(slot))
            } else {
                editor.putString(key(slot), text)
            }
            if (text.isEmpty() && readAttachments(slot).isEmpty() && readQueue(slot) == ComposerQueue()) {
                editor.remove(markerKey(slot))
            } else {
                editor.putString(markerKey(slot), UUID.randomUUID().toString())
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
        prefs.writing {
            if (prefs.movingDraft) return@writing false
            if (from == to) return@writing true
            val stored = prefs.all
            val guarded = archivePreferenceMoves(from, to).flatMap { listOf(it.first, it.second) }.toMutableList()
            guarded.add(markerKey(from))
            guarded.add(markerKey(to))
            if (from == "new" || to == "new") guarded.add("mo_composer_initial_bot")
            if (guarded.any { it in stored && stored[it] !is String }) return@writing false
            val sourceProfile = slotProfile(from)
            val targetProfile = slotProfile(to)
            if (sourceProfile != null && targetProfile != null && sourceProfile != targetProfile) return@writing false
            val profile = sourceProfile ?: targetProfile ?: boundProfile
            if (boundProfile != null && profile != boundProfile) return@writing false
            if ((from != "new" || initialProfile == null) && !hasStoredDraft(from, profile)) return@writing true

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
            if (profile != null &&
                listOf(from, to).any {
                    val key = bubbleKey(profile, it)
                    key in stored && stored[key] !is String
                }
            ) {
                return@writing false
            }
            val editor = AliasMoveEditor(prefs, transfersDelivery = true)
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
            val externalFrom = readExternalDrafts(from)
            if (externalFrom.isNotEmpty()) {
                for (entry in externalFrom) {
                    combined = combined.holdForReview(entry.copy(draftOnly = true, separateDraft = true))
                }
                editor.remove(quickReplyDraftsKey(from))
            }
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
            val sourceMarker = readMarker(from)
            val targetMarker = readMarker(to)
            val useSource = incoming && !occupied
            writeTo(
                editor,
                to,
                combined,
                if (useSource) text else target,
                if (useSource) files else targetFiles,
                preserveMarker = if (useSource) sourceMarker else targetMarker,
            )
            val left = ComposerQueue(entries = retained, paused = retained.isNotEmpty())
            writeTo(editor, from, left, "", emptyList())

            // Revoke before publishing. A crash, false return or thrown commit can leave the
            // two original queues visible, but neither inherits a tentative dispatch grant.
            if (delivery != null && (source.entries.isNotEmpty() || destination.entries.isNotEmpty() || combined.entries.isNotEmpty())) {
                val sourceSafe = source.entries.isEmpty() || delivery.revoke(from)
                val targetSafe = delivery.revoke(to)
                if (!sourceSafe || !targetSafe) return@writing false
            }
            // A bubble or rewrite created during the commit also belongs to this editor,
            // even if no old value was present when planning the move.
            for (key in guarded) {
                if (key !in editor.changes) editor.changes[key] = stored[key] as String?
            }
            if (profile != null) {
                for (slot in listOf(from, to)) {
                    val bubble = bubbleKey(profile, slot)
                    if (bubble !in editor.changes) editor.changes[bubble] = prefs.getString(bubble, null)
                }
            }
            prefs.publish(editor.changes) {
                if (!combined.paused && !combined.awaitingReview && combined.entries.isNotEmpty()) {
                    val identity = combined.dispatchIdentity(to, slotProfile(to))
                    if (delivery != null && (identity == null || !delivery.grant(to, identity))) delivery.revoke(to)
                }
            }
        }

    /** Return only this not-yet-created conversation. A second edit belongs to its own slot. */
    fun returnToNewChat(
        profile: String?,
        newSlot: String,
        submissionId: String,
        draft: NewChatDraft,
        expected: PendingDraft?,
        now: Long,
    ): Pair<ComposerQueue, Boolean> =
        prefs.writing {
            val editor = AliasMoveEditor(prefs)
            editor.putString("delivery-revision", Api.newIdempotencyKey())
            val pending = "pending:$submissionId"
            val rows = readDraftTableWithout(prefs, "", now)
            val move = rows.canMovePendingEditor(submissionId, expected)
            if (move && expected != null && expected in rows && !editor.removeOriginal(expected)) {
                return@writing draft.queue to false
            }
            val queue = if (move) moveBubble(editor, profile, pending, newSlot, draft.queue) else draft.queue
            writeTo(editor, newSlot, queue, draft.text, draft.files)
            if (move) {
                writeTo(editor, pending, ComposerQueue(), "", emptyList())
            }
            queue to editor.publish()
        }

    internal fun slotOwner(slot: String): String? = slotProfile(slot)

    private fun slotProfile(slot: String): String? =
        when {
            slot == "new" -> initialProfile
            slot.startsWith("pending:") ->
                readDraftTableWithout(prefs, "")
                    .singleOrNull {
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

    /** Two damaged attachment rows can decode to the same placeholder. Bind this review to the raw row. */
    fun legacyOffer(
        owner: SessionState,
        slot: String,
        profile: String,
        access: Long,
    ): LegacyDraftOffer? =
        prefs.writing {
            val draft = legacyDraft(profile) ?: return@writing null
            val damagedSource =
                if (damagedComposerAttachment in draft.attachments) {
                    val table = prefs.peekDraftRaw()?.draftObject() ?: return@writing null
                    val slots = table.optJSONObject("slots")
                    val row = if (slots == null) table else slots.optJSONObject(draft.slot) ?: return@writing null
                    phoneTextDigest(row.toString())
                } else {
                    null
                }
            LegacyDraftOffer(owner, slot, profile, access, draft, damagedSource)
        }

    fun recoverLegacy(
        offer: LegacyDraftOffer,
        current: ComposerQueue,
    ): ComposerQueue? =
        prefs.writing {
            val to = offer.slot
            val profile = offer.profile
            val draft = offer.draft
            if (to != newSlot(profile) ||
                offer != legacyOffer(offer.owner, to, profile, offer.access) ||
                current != readQueue(to)
            ) {
                return@writing null
            }
            val table = readDraftTableWithout(prefs, "")
            if (table.count { it == draft } != 1 || draft.createKey.isNotBlank()) return@writing null
            val held =
                QueuedPrompt(
                    Api.newIdempotencyKey(),
                    draft.text,
                    draft.attachments,
                    draftOnly = true,
                    firstTurn = draft.firstTurn,
                )
            val next = current.holdForReview(held)
            val editor = AliasMoveEditor(prefs)
            if (!editor.removeOriginal(draft, recoverDamagedLegacy = true)) return@writing null
            editor.putString(queueKey(to), next.encode())
            next.takeIf { editor.publish() }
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
                quickReplyDraftsKey(from) to quickReplyDraftsKey(to),
            )

        private fun key(slot: String): String = "mo_composer_draft:$slot"

        private fun quickReplyDraftsKey(slot: String): String = "mo_quick_reply_drafts:$slot"

        private fun rewriteKey(slot: String): String = "mo_rewrite_draft:$slot"

        private fun rewriteReplyKey(slot: String): String = "mo_rewrite_reply:$slot"

        private fun issuesKey(slot: String): String = "mo_session_issues:$slot"

        private fun queueKey(slot: String): String = "mo_composer_queue:$slot"

        private fun attachmentKey(slot: String): String = "mo_composer_attachments:$slot"

        private fun markerKey(slot: String): String = "mo_draft_marker:$slot"
    }
}

/** Collect exactly the String fields produced by the regular move planner, including removals.
 * Only publish() touches preferences. This editor cannot accidentally grant delivery rights. */
internal class AliasMoveEditor(
    private val prefs: ChatPreferences,
    val transfersDelivery: Boolean = false,
) : SharedPreferences.Editor {
    val changes = linkedMapOf<String, String?>()
    private var foreign = false

    fun accepts(store: ChatPreferences): Boolean {
        if (store !== prefs) foreign = true
        return !foreign
    }

    /** Use the account's editor to validate the exact reviewed row. Never submit it
     * separately: its table change and any new recovery copies belong to this move. */
    fun removeOriginal(
        draft: PendingDraft,
        recoverDamagedLegacy: Boolean = false,
    ): Boolean {
        val plan = prefs.edit()
        if (!plan.removeMatchingDrafts(prefs, listOf(draft), recoverDamagedLegacy)) return false
        changes[KEY_DRAFT] = prefs.stagedString(plan, KEY_DRAFT)
        for ((key, value) in prefs.stagedDraftBackups(plan)) {
            if (value is String && !prefs.contains(key)) changes[key] = value
        }
        return true
    }

    fun publish(): Boolean =
        try {
            !foreign && prefs.publish(changes) {}
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }

    override fun putString(
        key: String?,
        value: String?,
    ): SharedPreferences.Editor = apply { changes[requireNotNull(key)] = value }

    override fun remove(key: String?): SharedPreferences.Editor = apply { changes[requireNotNull(key)] = null }

    private fun unsupported(): Nothing = error("Draft moves can only change string fields")

    override fun putStringSet(
        key: String?,
        values: MutableSet<String>?,
    ): SharedPreferences.Editor = unsupported()

    override fun putInt(
        key: String?,
        value: Int,
    ): SharedPreferences.Editor = unsupported()

    override fun putLong(
        key: String?,
        value: Long,
    ): SharedPreferences.Editor = unsupported()

    override fun putFloat(
        key: String?,
        value: Float,
    ): SharedPreferences.Editor = unsupported()

    override fun putBoolean(
        key: String?,
        value: Boolean,
    ): SharedPreferences.Editor = unsupported()

    override fun clear(): SharedPreferences.Editor = unsupported()

    override fun apply(): Unit = error("Use publish")

    override fun commit(): Boolean = error("Use publish")
}
