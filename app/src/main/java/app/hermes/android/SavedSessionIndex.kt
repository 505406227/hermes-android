package app.hermes.android

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** 账号内按 Bot 和会话标识保存的本机索引。 */
internal const val KEY_SESSIONS = "mo_sessions_v2"

internal fun localSessionSlot(
    profile: String?,
    id: String,
    localArchive: Boolean,
): String = (if (localArchive) "archive:" else "session:") + profileSessionKey(profile, id)

internal val SavedSession.localSlot: String
    get() = unmovedDraftSlot?.takeIf(String::isNotBlank) ?: localSessionSlot(botProfile, sid, localArchive)

internal enum class SavedSessionSource {
    NONE,
    V2,
    LEGACY,
}

internal data class SavedSessionIndexSnapshot(
    val entries: List<SavedSession>,
    val source: SavedSessionSource,
    val hasRawV2Key: Boolean,
    val hasLegacyKeys: Boolean,
    val legacyArchiveDraftSlots: Map<String, String> = emptyMap(),
) {
    val diskHasEntries: Boolean
        get() = hasRawV2Key || source == SavedSessionSource.LEGACY
}

/**
 * 只读会话索引：优先解析 v2 JSON 数组；没有有效 v2 时回退到旧单槽键。
 * 读取本身绝不写盘或删除旧键，保留恢复中断时的旧会话记录。
 */
internal fun readSavedSessionIndex(
    prefs: SharedPreferences,
    now: Long = System.currentTimeMillis(),
): SavedSessionIndexSnapshot {
    val raw = prefs.getString(KEY_SESSIONS, null)
    val hasRawV2Key = raw != null
    val hasLegacyKeys = LegacySessionData.hasSingleSlot(prefs)
    if (!raw.isNullOrBlank()) {
        val arr = runCatching { JSONArray(raw) }.getOrNull()
        if (arr != null) {
            val out = ArrayList<SavedSession>(arr.length())
            val seen = mutableSetOf<String>()
            val archiveDrafts = mutableMapOf<String, String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val item = decodeSavedSession(obj) ?: continue
                if (LegacySessionData.usesUnsplitDraftSlot(obj)) {
                    archiveDrafts[localSessionSlot(item.botProfile, item.sid, false)] = item.localSlot
                }
                if (seen.add(item.localSlot)) out.add(item)
            }
            if (arr.length() == 0 || out.isNotEmpty()) {
                return SavedSessionIndexSnapshot(
                    entries = out,
                    source = SavedSessionSource.V2,
                    hasRawV2Key = true,
                    hasLegacyKeys = hasLegacyKeys,
                    legacyArchiveDraftSlots = archiveDrafts,
                )
            }
        }
    }
    val item = LegacySessionData.readSingleSlot(prefs, now)
    if (item != null) {
        return SavedSessionIndexSnapshot(
            entries = listOf(item),
            source = SavedSessionSource.LEGACY,
            hasRawV2Key = hasRawV2Key,
            hasLegacyKeys = true,
            legacyArchiveDraftSlots =
                if (item.localArchive) mapOf(localSessionSlot(item.botProfile, item.sid, false) to item.localSlot) else emptyMap(),
        )
    }
    return SavedSessionIndexSnapshot(
        entries = emptyList(),
        source = SavedSessionSource.NONE,
        hasRawV2Key = hasRawV2Key,
        hasLegacyKeys = hasLegacyKeys,
    )
}

/**
 * 把会话索引变更写入调用方提供的 Editor；若磁盘仍留有旧单槽键，
 * 在同一个 Editor、同一次提交中清理，保证迁移原子生效且不复活旧键。
 */
internal fun writeSavedSessionIndex(
    editor: SharedPreferences.Editor,
    sessions: List<SavedSession>,
    snapshot: SavedSessionIndexSnapshot,
) {
    val arr = JSONArray()
    sessions.forEach { arr.put(encodeSavedSession(it)) }
    if (arr.length() == 0) {
        editor.remove(KEY_SESSIONS)
    } else {
        editor.putString(KEY_SESSIONS, arr.toString())
    }
    if (snapshot.hasLegacyKeys) LegacySessionData.clearSingleSlot(editor)
}

/**
 * 已有会话发送前的同步落盘失败时，回滚本次写入的待发标记，
 * 并把原本输入框草稿与队列状态写回 SharedPreferences 内存（避免下一次成功刷盘把空草稿落到磁盘）。
 */
internal fun rollbackExistingSessionSend(
    prefs: SharedPreferences,
    session: SessionState,
    fromQueue: Boolean,
    persistRolledBack: (((SharedPreferences.Editor) -> Unit) -> Boolean),
) {
    session.nativePending = null
    session.lastCreateKey = ""
    session.pendingText = ""
    val restoredQueue = if (fromQueue) session.queue.copy(paused = true) else session.queue
    if (!persistRolledBack { session.writeComposerCheckpoint(it, restoredQueue) }) {
        val rollback = prefs.edit()
        session.writeComposerCheckpoint(rollback, restoredQueue)
        rollback.apply()
    }
    session.setSavedComposer(restoredQueue)
}

/**
 * 新建会话发送前的草稿槽位同步落盘失败时，按发送前的原始草稿表快照无损恢复内存中的待发槽位，
 * 并同步恢复输入框草稿与队列。
 */
internal fun rollbackDraftSessionSend(
    prefs: SharedPreferences,
    session: SessionState,
    fromQueue: Boolean,
    previousDraftTableRaw: String?,
) {
    val restoredQueue = if (fromQueue) session.queue.copy(paused = true) else session.queue
    val rollback = prefs.edit()
    if (previousDraftTableRaw == null) {
        rollback.remove(KEY_DRAFT)
    } else {
        rollback.putString(KEY_DRAFT, previousDraftTableRaw)
    }
    session.writeComposerCheckpoint(rollback, restoredQueue)
    rollback.apply()
    session.setSavedComposer(restoredQueue)
}

internal data class UnsubmittedNativeRecovery(
    val queue: ComposerQueue,
    val draft: String,
    val files: List<ComposerAttachment>,
    val notice: String,
)

internal val NativeCheckpoint.hasSubmissionRisk: Boolean get() = maybeAccepted || admissionId.isNotBlank()

internal fun NativeCheckpoint.returnedAttachments(): List<ComposerAttachment> =
    if (uploads.damaged && damagedComposerAttachment !in attachments) attachments + damagedComposerAttachment else attachments

/**
 * 提交前被拦截（例如附件损坏或提交前 Bot 被撤权 403）且确认尚未到达服务端时，
 * 无论消息带附件还是纯文字，都把原内容安全退回输入框或暂停的待发队列首位，避免消息凭空丢失。
 */
internal fun recoverUnsubmittedNativeTurn(
    unsent: NativeCheckpoint,
    submissionId: String,
    pendingText: String,
    currentQueue: ComposerQueue,
    currentDraft: String,
    currentFiles: List<ComposerAttachment>,
): UnsubmittedNativeRecovery {
    val returned = unsent.returnedAttachments()
    val merged = (currentFiles + returned).distinctBy { it.id }
    val hadAttachment = returned.isNotEmpty()
    val separate =
        unsent.separateDraft ||
            currentDraft.isNotEmpty() ||
            currentFiles.isNotEmpty() ||
            currentQueue.separateSources(unsent.references, currentDraft, currentFiles, unsent.reply)
    return if (unsent.fromQueue || separate || merged.count { it.isImage } > MAX_COMPOSER_IMAGES) {
        val item =
            QueuedPrompt(
                submissionId,
                pendingText,
                returned,
                unsent.references,
                reply = unsent.reply,
                separateDraft = unsent.separateDraft,
            )
        UnsubmittedNativeRecovery(
            queue = currentQueue.holdForReview(item),
            draft = currentDraft,
            files = currentFiles,
            notice = if (hadAttachment) "这条消息已放回待发队列，可拖回输入框修改附件" else "消息未发出，已放回待发队列",
        )
    } else {
        UnsubmittedNativeRecovery(
            queue =
                currentQueue.copy(
                    draftReferences = unsent.references ?: currentQueue.draftReferences,
                    draftReply = unsent.reply ?: currentQueue.draftReply,
                ),
            draft = appendQueuedText(currentDraft, pendingText),
            files = merged,
            notice = if (hadAttachment) "消息已放回输入框，请检查附件后再发" else "消息未发出，已放回输入框",
        )
    }
}

/** Only the explicitly transferred submission may be removed. Age and list length are not acknowledgements. */
internal fun readDraftTableWithout(
    prefs: SharedPreferences,
    removedSlot: String,
    now: Long = System.currentTimeMillis(),
): List<PendingDraft> {
    val raw = runCatching { JSONObject(prefs.getString(KEY_DRAFT, "") ?: "") }.getOrNull()
    val decoded = decodeDraftTable(raw)
    if (decoded.isEmpty()) return decoded
    val remaining = if (removedSlot.isBlank()) decoded else draftTableRemove(decoded, removedSlot)
    return remaining.sortedByDescending { it.updatedAt.coerceAtMost(now) }
}
