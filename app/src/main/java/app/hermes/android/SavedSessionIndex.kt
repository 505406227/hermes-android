package app.hermes.android

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** 账号内按 Bot 和会话标识保存的本机索引。 */
internal const val KEY_SESSIONS = "mo_sessions_v2"

internal fun localSessionSlot(
    profile: String?,
    id: String,
    localArchive: Boolean,
): String = (if (localArchive) "archive:" else "session:") + profileSessionKey(profile, id)

internal val SavedSession.localSlot: String
    get() = unmovedDraftSlot?.takeIf(String::isNotBlank) ?: localSessionSlot(botProfile, sid, localArchive)

/** A source slot is not proof of identity. Reserve physical slots as well, to catch chains of stale moves. */
internal fun conflictingDraftSlots(
    disk: List<SavedSession>,
    memory: List<SavedSession> = emptyList(),
): Set<String> {
    val rows = disk.asSequence() + memory.asSequence()
    val aliases = rows.mapNotNull { it.unmovedDraftSlot?.takeIf(String::isNotBlank) }.toSet()
    if (aliases.isEmpty()) return emptySet()
    val conflicts = mutableSetOf<String>()
    val ids = mutableMapOf<String, String>()
    val bots = mutableMapOf<String, String>()

    fun claim(
        slot: String,
        item: SavedSession,
    ) {
        if (slot !in aliases) return
        if (ids.getOrPut(slot) { item.sid } != item.sid) conflicts.add(slot)
        val bot = item.botProfile?.takeIf(String::isNotBlank) ?: return
        if (bots.getOrPut(slot) { bot } != bot) conflicts.add(slot)
    }
    for (item in rows) {
        claim(item.localSlot, item)
        if (!item.unmovedDraftSlot.isNullOrBlank()) claim(localSessionSlot(item.botProfile, item.sid, item.localArchive), item)
    }
    return conflicts
}

private fun SavedSession.separateDraft(conflicts: Set<String>): SavedSession =
    if (unmovedDraftSlot != null && unmovedDraftSlot in conflicts) {
        // Leave the ambiguous draft itself untouched. Each receipt can still reopen on its own physical slot.
        copy(unmovedDraftSlot = null, unmovedDraftSource = null)
    } else {
        this
    }

private fun applyRestrictiveMetadata(
    target: SavedSession,
    rows: List<SavedSession>,
): SavedSession {
    val missingBot =
        rows.any { it.botProfile.isNullOrBlank() } && rows.any { it.sid.isNotBlank() }
    val legacyUnattachable = rows.any { it.legacyUnattachable }
    val forkQuarantined = rows.any { it.forkQuarantined }
    val archived = rows.any { it.archived }
    val desktopUnconfirmed = rows.any { it.desktopUnconfirmed }
    val directoryLegacy = rows.any { it.directoryLegacy }
    val external =
        rows.fold<SavedSession, String?>(null) { acc, row ->
            pickDeterministicExternalSource(acc, row.sourceChannel)
        }
    val unknownOrUnverified =
        rows.any { row ->
            row.localArchive ||
                row.sourceUnverified ||
                (!isVerifiedDirectSource(row.sourceChannel) && !isExternalChannelSource(row.sourceChannel))
        }
    val sourceUnverified = !isExternalChannelSource(external) && unknownOrUnverified
    val sourceChannel = external ?: if (unknownOrUnverified) null else target.sourceChannel
    return target.copy(
        localArchive = false,
        botProfile = if (missingBot) null else target.botProfile,
        legacyUnattachable = legacyUnattachable,
        forkQuarantined = forkQuarantined,
        archived = archived,
        desktopUnconfirmed = desktopUnconfirmed,
        directoryLegacy = directoryLegacy,
        sourceChannel = sourceChannel,
        sourceUnverified = sourceUnverified,
    )
}

internal data class LiveReceiptIdentity(
    val nativeAdmission: String?,
    val observedAdmission: String?,
    val submissionKey: String?,
    val hasLocalSubmission: Boolean,
    val hasObserved: Boolean,
    val fallback: List<Any?>,
) {
    val admissions: Set<String>
        get() =
            buildSet {
                nativeAdmission?.let(::add)
                observedAdmission?.let(::add)
            }

    fun sameReceiptAs(other: LiveReceiptIdentity): Boolean {
        val leftAdms = admissions
        val rightAdms = other.admissions
        return when {
            leftAdms.isNotEmpty() && rightAdms.isNotEmpty() -> leftAdms == rightAdms
            leftAdms.isEmpty() && rightAdms.isEmpty() ->
                hasLocalSubmission == other.hasLocalSubmission &&
                    hasObserved == other.hasObserved &&
                    if (submissionKey != null || other.submissionKey != null) {
                        submissionKey == other.submissionKey
                    } else {
                        fallback == other.fallback
                    }
            else -> {
                val admitted = if (leftAdms.isNotEmpty()) this else other
                val pending = if (leftAdms.isNotEmpty()) other else this
                pending.hasLocalSubmission &&
                    !pending.hasObserved &&
                    admitted.nativeAdmission != null &&
                    pending.submissionKey != null &&
                    pending.submissionKey == admitted.submissionKey
            }
        }
    }
}

internal fun SavedSession.liveReceiptIdentity(): LiveReceiptIdentity =
    LiveReceiptIdentity(
        nativeAdmission = nativePending?.admissionId?.trim()?.takeIf(String::isNotBlank),
        observedAdmission = observedNative?.admissionId?.trim()?.takeIf(String::isNotBlank),
        submissionKey =
            createKey?.trim()?.takeIf(String::isNotBlank)
                ?: firstPhoneInput?.attempt?.trim()?.takeIf(String::isNotBlank),
        hasLocalSubmission = nativePending != null || firstPhoneInput != null,
        hasObserved = observedNative != null,
        fallback = listOf(nativePending, observedNative, firstPhoneInput, pendingText.orEmpty()),
    )

internal fun SavedSession.hasNonBlankAdmission(): Boolean =
    !nativePending?.admissionId.isNullOrBlank() || !observedNative?.admissionId.isNullOrBlank()

private val liveReceiptOrder =
    compareByDescending<SavedSession> { it.updatedAt }
        .thenBy { it.createKey.orEmpty() }
        .thenBy { it.nativePending?.admissionId.orEmpty() }
        .thenBy { it.observedNative?.admissionId.orEmpty() }
        .thenBy { it.firstPhoneInput?.attempt.orEmpty() }

internal fun mergeSlotLiveReceipts(
    diskRows: List<SavedSession>,
    memRows: List<SavedSession>,
): List<SavedSession> {
    val allRows = diskRows + memRows
    val tagged = diskRows.map { it to false } + memRows.map { it to true }
    val withCheckpoint = tagged.filter { it.first.hasLiveCheckpoint() }
    if (withCheckpoint.isEmpty()) return emptyList()
    val admittedBuckets = LinkedHashMap<Set<String>, MutableList<Pair<SavedSession, Boolean>>>()
    val pending = ArrayList<Pair<SavedSession, Boolean>>()
    for (entry in withCheckpoint) {
        val adms = entry.first.liveReceiptIdentity().admissions
        if (adms.isNotEmpty()) {
            admittedBuckets.getOrPut(adms) { mutableListOf() }.add(entry)
        } else {
            pending.add(entry)
        }
    }
    val admittedBySubmissionKey = LinkedHashMap<String, MutableSet<Set<String>>>()
    for ((adms, bucket) in admittedBuckets) {
        for ((row, _) in bucket) {
            val id = row.liveReceiptIdentity()
            if (id.nativeAdmission != null && id.submissionKey != null) {
                admittedBySubmissionKey.getOrPut(id.submissionKey) { linkedSetOf() }.add(adms)
            }
        }
    }
    val pendingBuckets = LinkedHashMap<Any, MutableList<Pair<SavedSession, Boolean>>>()
    for (entry in pending) {
        val id = entry.first.liveReceiptIdentity()
        val matchedAdmitted =
            if (id.hasLocalSubmission && !id.hasObserved && id.submissionKey != null) {
                admittedBySubmissionKey[id.submissionKey]?.singleOrNull()
            } else {
                null
            }
        if (matchedAdmitted != null) {
            admittedBuckets.getValue(matchedAdmitted).add(entry)
        } else {
            val key: Any =
                if (id.submissionKey != null) {
                    Triple(id.hasLocalSubmission, id.hasObserved, id.submissionKey)
                } else {
                    Triple(id.hasLocalSubmission, id.hasObserved, id.fallback)
                }
            pendingBuckets.getOrPut(key) { mutableListOf() }.add(entry)
        }
    }
    val buckets = ArrayList<List<Pair<SavedSession, Boolean>>>(admittedBuckets.size + pendingBuckets.size)
    buckets.addAll(admittedBuckets.values)
    buckets.addAll(pendingBuckets.values)
    val merged = ArrayList<SavedSession>(buckets.size)
    for (bucket in buckets) {
        val diskSide = ArrayList<SavedSession>()
        val memSide = ArrayList<SavedSession>()
        for ((row, fromMem) in bucket) {
            if (fromMem) memSide.add(row) else diskSide.add(row)
        }
        val diskMerged =
            if (diskSide.isEmpty()) {
                null
            } else {
                diskSide.reduce { prev, item -> mergeColdStartupSavedSession(prev, item, sameSide = true) }
            }
        val memMerged =
            if (memSide.isEmpty()) {
                null
            } else {
                memSide.reduce { prev, item -> mergeColdStartupSavedSession(prev, item, sameSide = true) }
            }
        val combined =
            when {
                diskMerged != null && memMerged != null ->
                    mergeColdStartupSavedSession(diskMerged, memMerged, sameSide = false)
                memMerged != null -> memMerged
                else -> requireNotNull(diskMerged)
            }
        merged.add(applyRestrictiveMetadata(combined, allRows))
    }
    return merged.sortedWith(liveReceiptOrder)
}

internal fun List<SavedSession>.byDraftSlot(conflicts: Set<String>): Map<String, List<SavedSession>> {
    val grouped = LinkedHashMap<String, MutableList<SavedSession>>(size)
    for (row in this) {
        val item = row.separateDraft(conflicts)
        grouped.getOrPut(item.localSlot) { mutableListOf() }.add(item)
    }
    val result = LinkedHashMap<String, List<SavedSession>>(grouped.size)
    for ((slot, group) in grouped) {
        if (group.size == 1) {
            result[slot] = listOf(group.single())
            continue
        }
        val (withCheckpoint, _) = group.partition { it.hasLiveCheckpoint() }
        if (withCheckpoint.size <= 1) {
            result[slot] =
                listOf(group.reduce { prev, item -> mergeColdStartupSavedSession(prev, item, sameSide = true) })
            continue
        }
        result[slot] = mergeSlotLiveReceipts(group, emptyList())
    }
    return result
}

// A send persists its original before timestamping the chat. A later value with the same
// key is a different draft, including when only that later draft has a timestamp.
internal fun SavedSession.ownsRetainedDraft(draft: PendingDraft): Boolean = ownsSubmission(draft) && draft.updatedAt <= updatedAt

private fun JSONObject.hasMalformedHeldEdit(): Boolean {
    val marker = opt("heldEdit") ?: return false
    if (marker !is Boolean) return true
    if (!marker) return false
    if (has("ws") || has("observeWs") || has("firstPhone")) return true
    val flags =
        listOf(
            "running",
            "localArchive",
            "archivedRun",
            "desktopUnconfirmed",
            "legacyDirectory",
            "legacyUnattachable",
            "archived",
            "sourceUnverified",
            "forkQuarantined",
            "viewOnly",
        )
    return (has("updatedAt") && opt("updatedAt") !is Number) ||
        flags.any { has(it) && opt(it) !is Boolean } ||
        listOf("botProfile", "ck", "pt", "unmovedDraftSlot", "unmovedDraftSource", "rid").any { has(it) && opt(it) !is String }
}

/** A legacy edit can have text but no submission ID. Use the body only to retire that exact local row. */
internal fun SavedSession.displacedCheckpoint(): ReturnedCheckpoint? {
    if (botProfile.isNullOrBlank()) return null
    if (!createKey.isNullOrBlank()) return returnedCheckpoint()
    if (localArchive || hasLiveCheckpoint() || pendingText.isNullOrEmpty()) return null
    return ReturnedCheckpoint(botProfile, sid, localSlot, "", pendingText, null)
}

/** Keep one editor per slot, but retain the text of a different request that lost its checkpoint. */
internal fun List<SavedSession>.displacedDrafts(
    merged: Map<String, List<SavedSession>>,
    conflicts: Set<String>,
): List<SavedSession> {
    if (size == merged.size) return emptyList()
    return mapNotNull { raw ->
        if (raw.botProfile.isNullOrBlank() ||
            raw.localArchive ||
            raw.hasLiveCheckpoint() ||
            (raw.createKey.isNullOrBlank() && raw.pendingText.isNullOrEmpty())
        ) {
            return@mapNotNull null
        }
        val row = raw.separateDraft(conflicts)
        val kept = merged[row.localSlot].orEmpty()
        if (kept.none { it.sid == row.sid && it.botProfile == row.botProfile && !it.localArchive } ||
            kept.any {
                (row.createKey.isNullOrBlank() || it.createKey == row.createKey) && it.pendingText.orEmpty() == row.pendingText.orEmpty()
            }
        ) {
            return@mapNotNull null
        }
        row
    }.distinctBy { it.displacedCheckpoint() }
}

internal const val KEY_SESSIONS_CORRUPT_BACKUP_PREFIX = "mo_sessions_v2_corrupt:"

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
    val migratedLegacySessionId: String? = null,
    val preservedUnparsedV2Rows: List<Any> = emptyList(),
    val hasCorruptRawV2: Boolean = false,
    val corruptRawV2: String? = null,
    val displacedDrafts: List<SavedSession> = emptyList(),
    val unplacedEdits: List<SavedSession> = emptyList(),
) {
    val retainedEdits: List<SavedSession>
        get() = if (unplacedEdits.isEmpty()) displacedDrafts else displacedDrafts + unplacedEdits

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
    var v2TypeMismatch = false
    val raw =
        if (prefs is ChatPreferences) {
            prefs.peekRawStringOrQuarantine(KEY_SESSIONS) { v2TypeMismatch = true }
        } else {
            try {
                prefs.getString(KEY_SESSIONS, null)
            } catch (_: ClassCastException) {
                prefs.edit().remove(KEY_SESSIONS).apply()
                v2TypeMismatch = true
                null
            }
        }
    val hasRawV2Key = raw != null || v2TypeMismatch
    val hasLegacyKeys = LegacySessionData.hasSingleSlot(prefs)
    val unparsedRows = mutableListOf<Any>()
    var hasCorruptRawV2 = v2TypeMismatch
    if (!raw.isNullOrBlank()) {
        val arr =
            try {
                JSONArray(raw)
            } catch (_: org.json.JSONException) {
                null
            }
        if (arr != null) {
            val decoded = ArrayList<SavedSession>(arr.length())
            val heldEdits = mutableListOf<SavedSession>()
            val archiveDrafts = mutableMapOf<String, SavedSession>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i)
                val item = obj?.takeUnless { it.hasMalformedHeldEdit() }?.let(::decodeSavedSession)
                if (obj == null || item == null) {
                    unparsedRows.add(arr.opt(i) ?: JSONObject.NULL)
                    continue
                }
                // A retained edit is never a candidate for the current receipt, even after that receipt finishes.
                if (obj.opt("heldEdit") == true) {
                    when {
                        item.hasLiveCheckpoint() ||
                            (obj.has("unmovedDraftSlot") && obj.opt("unmovedDraftSlot") != item.unmovedDraftSlot) ||
                            (obj.has("unmovedDraftSource") && obj.opt("unmovedDraftSource") != item.unmovedDraftSource) ->
                            unparsedRows.add(obj)
                        item.displacedCheckpoint() != null -> heldEdits.add(item)
                        obj.has("botProfile") -> unparsedRows.add(obj)
                    }
                    continue
                }
                if (LegacySessionData.usesUnsplitDraftSlot(obj)) {
                    archiveDrafts[localSessionSlot(item.botProfile, item.sid, false)] = item
                }
                decoded.add(item)
            }
            val all = if (heldEdits.isEmpty()) decoded else decoded + heldEdits
            val conflicts = conflictingDraftSlots(all)
            val out = decoded.byDraftSlot(conflicts)
            // Known edits are not future-format data. A moved editor may return, a removed chat must not.
            val unplaced =
                if (heldEdits.isEmpty()) {
                    emptyList()
                } else {
                    val owners =
                        out.values
                            .asSequence()
                            .flatten()
                            .filterNot { it.localArchive }
                            .map { it.botProfile to it.sid }
                            .toSet()
                    heldEdits
                        .filter { row ->
                            val slot = row.separateDraft(conflicts).localSlot
                            (row.botProfile to row.sid) in owners &&
                                out[slot].orEmpty().none { it.sid == row.sid && it.botProfile == row.botProfile && !it.localArchive }
                        }.distinctBy { it.displacedCheckpoint() }
                }
            if (arr.length() == 0 || out.isNotEmpty()) {
                return SavedSessionIndexSnapshot(
                    entries = out.values.flatten(),
                    displacedDrafts = all.displacedDrafts(out, conflicts),
                    unplacedEdits = unplaced,
                    source = SavedSessionSource.V2,
                    hasRawV2Key = true,
                    hasLegacyKeys = hasLegacyKeys,
                    legacyArchiveDraftSlots = archiveDrafts.mapValues { it.value.separateDraft(conflicts).localSlot },
                    migratedLegacySessionId = null,
                    preservedUnparsedV2Rows = unparsedRows,
                    hasCorruptRawV2 = false,
                )
            }
        } else {
            hasCorruptRawV2 = true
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
            migratedLegacySessionId = item.sid,
            preservedUnparsedV2Rows = unparsedRows,
            hasCorruptRawV2 = hasCorruptRawV2,
            corruptRawV2 = if (hasCorruptRawV2) raw else null,
        )
    }
    return SavedSessionIndexSnapshot(
        entries = emptyList(),
        source = SavedSessionSource.NONE,
        hasRawV2Key = hasRawV2Key,
        hasLegacyKeys = hasLegacyKeys,
        migratedLegacySessionId = null,
        preservedUnparsedV2Rows = unparsedRows,
        hasCorruptRawV2 = hasCorruptRawV2,
        corruptRawV2 = if (hasCorruptRawV2) raw else null,
    )
}

/**
 * 把会话索引变更写入调用方提供的 Editor；保留无法解析的未来格式行与损坏原文，
 * 仅在本次确从旧单槽迁入且对应会话已写入时清理旧单槽键。
 */
internal fun writeSavedSessionIndex(
    editor: SharedPreferences.Editor,
    sessions: List<SavedSession>,
    snapshot: SavedSessionIndexSnapshot,
    now: Long = System.currentTimeMillis(),
    draftStorage: ChatPreferences? = null,
) {
    val arr = JSONArray()
    sessions.forEach { arr.put(encodeSavedSession(it)) }
    if (snapshot.displacedDrafts.isNotEmpty() || snapshot.unplacedEdits.isNotEmpty()) {
        val owners =
            sessions
                .asSequence()
                .filterNot { it.localArchive }
                .map { it.botProfile to it.sid }
                .toSet()
        val active = sessions.mapNotNullTo(mutableSetOf()) { it.displacedCheckpoint() }
        val edits = snapshot.retainedEdits
        for (row in edits) {
            val checkpoint = row.displacedCheckpoint() ?: continue
            if ((row.botProfile to row.sid) in owners && active.add(checkpoint)) {
                arr.put(encodeSavedSession(row).put("heldEdit", true))
            }
        }
        // The session and its pending original must disappear together. A different chat,
        // a reused key or a second copy staged by this same editor still owns its own draft.
        if (draftStorage != null && edits.any { (it.botProfile to it.sid) !in owners }) {
            val previous = snapshot.entries + edits
            val removed =
                readDraftTableWithout(draftStorage, "").filter { draft ->
                    if (!draft.hasSubmissionSlot || sessions.any { it.ownsSubmission(draft) }) return@filter false
                    val matches = previous.filter { it.ownsSubmission(draft) }
                    val chat = matches.map { it.botProfile to it.sid }.distinct().singleOrNull() ?: return@filter false
                    chat !in owners && matches.any { it in edits && it.ownsRetainedDraft(draft) }
                }
            editor.removeMatchingDrafts(draftStorage, removed)
        }
    }
    snapshot.preservedUnparsedV2Rows.forEach { arr.put(it) }
    if (arr.length() == 0) {
        if (!snapshot.hasCorruptRawV2) {
            editor.remove(KEY_SESSIONS)
        }
    } else {
        if (snapshot.hasCorruptRawV2 && snapshot.corruptRawV2 != null) {
            editor.putString("$KEY_SESSIONS_CORRUPT_BACKUP_PREFIX$now", snapshot.corruptRawV2)
        }
        editor.putString(KEY_SESSIONS, arr.toString())
    }
    if (snapshot.source == SavedSessionSource.LEGACY &&
        snapshot.migratedLegacySessionId != null &&
        sessions.any { it.sid == snapshot.migratedLegacySessionId }
    ) {
        LegacySessionData.clearSingleSlot(editor)
    }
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
 * 新建会话的原稿提交失败时恢复输入框和队列。仅在当前草稿表仍是本次写入结果时还原原值。
 */
internal fun rollbackDraftSessionSend(
    prefs: SharedPreferences,
    session: SessionState,
    fromQueue: Boolean,
    previousDraftTableRaw: Any?,
    restoreDraftTable: Boolean = true,
) {
    val restoredQueue = if (fromQueue) session.queue.copy(paused = true) else session.queue
    val rollback = prefs.edit()
    if (restoreDraftTable) {
        // Preserve a wrong-type original too. A failed send cannot authorize its deletion.
        when (previousDraftTableRaw) {
            null -> rollback.remove(KEY_DRAFT)
            is String -> rollback.putString(KEY_DRAFT, previousDraftTableRaw)
            is Int -> rollback.putInt(KEY_DRAFT, previousDraftTableRaw)
            is Long -> rollback.putLong(KEY_DRAFT, previousDraftTableRaw)
            is Float -> rollback.putFloat(KEY_DRAFT, previousDraftTableRaw)
            is Boolean -> rollback.putBoolean(KEY_DRAFT, previousDraftTableRaw)
            is Set<*> -> rollback.putStringSet(KEY_DRAFT, previousDraftTableRaw.map { it as String }.toSet())
        }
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
    val returnedId: String? = null,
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
    val duplicateId = currentQueue.containsReturnId(submissionId)
    val separate =
        submissionId.isBlank() ||
            duplicateId ||
            unsent.separateDraft ||
            (currentQueue.firstTurn != null && currentQueue.firstTurn != unsent.firstTurn) ||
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
                draftOnly = unsent.firstTurn != null,
                firstTurn = unsent.firstTurn,
                separateDraft = unsent.separateDraft,
            )
        val held = currentQueue.returnedPrompt(item)
        UnsubmittedNativeRecovery(
            queue = currentQueue.holdForReview(held),
            returnedId = held.id.takeUnless { it == submissionId },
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
                    firstTurn = unsent.firstTurn,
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
    val raw = prefs.peekDraftRaw()?.draftObject()
    val decoded = decodeDraftTable(raw)
    if (decoded.isEmpty()) return decoded
    val remaining = if (removedSlot.isBlank()) decoded else draftTableRemove(decoded, removedSlot)
    return remaining.sortedByDescending { it.updatedAt.coerceAtMost(now) }
}

/** Inspection must not invoke the normal wrong-type quarantine or start a separate editor. */
internal fun SharedPreferences.peekDraftRaw(): String? =
    if (this is ChatPreferences) {
        peekRawStringNoQuarantine(KEY_DRAFT)
    } else {
        try {
            getString(KEY_DRAFT, null)
        } catch (_: ClassCastException) {
            null
        }
    }

internal const val KEY_DRAFT_CORRUPT_BACKUP_PREFIX = "mo_draft_v1_corrupt:"
internal const val DRAFT_BACKUP_LIMIT = 8
internal const val DRAFT_BACKUP_FULL_HINT = "草稿未保存。请在「数据与存储」中检查旧记录。"

internal fun draftBackupKey(raw: String) = KEY_DRAFT_CORRUPT_BACKUP_PREFIX + phoneTextDigest(raw)

private fun Map<String, *>.draftCopiesFull(): Boolean =
    count { (key, value) ->
        key.startsWith(KEY_DRAFT_CORRUPT_BACKUP_PREFIX) && value is String && key == draftBackupKey(value)
    } >= DRAFT_BACKUP_LIMIT

private fun JSONObject?.needsDraftBackup(): Boolean =
    this == null || optJSONObject("slots") == null && (has("slots") || decodeDraft(this) == null)

internal fun SharedPreferences.draftBackupBlocked(): Boolean {
    val raw = peekDraftRaw() ?: return false
    if (!raw.draftObject().needsDraftBackup()) return false
    val copies = all
    return copies[draftBackupKey(raw)] != raw && copies.draftCopiesFull()
}

/** Never rotate out an unreviewed original. Unrelated edits and retries of the same original need no free slot. */
private fun SharedPreferences.Editor.backupDraft(
    owner: ChatPreferences,
    raw: String,
): Boolean {
    val key = draftBackupKey(raw)
    val backups = owner.stagedDraftBackups(this)
    if (key in backups) return backups[key] == raw
    if (backups.draftCopiesFull()) return false
    putString(key, raw)
    return true
}

internal fun String.draftObject(): JSONObject? =
    try {
        val input = JSONTokener(this)
        (input.nextValue() as? JSONObject)?.takeIf { input.nextClean() == '\u0000' }
    } catch (_: org.json.JSONException) {
        null
    }

/** Only an explicit legacy recovery can move a damaged attachment row, after saving its original. */
internal fun SharedPreferences.Editor.removeMatchingDrafts(
    prefs: SharedPreferences,
    expected: Collection<PendingDraft>,
    recoverDamagedLegacy: Boolean = false,
): Boolean {
    val owner = ChatPreferences.of(prefs)
    if (expected.isEmpty() || !owner.ownsDraftEditor(this)) return false
    val raw = owner.stagedString(this, KEY_DRAFT) ?: return false
    val table = raw.draftObject() ?: return false
    val slots = table.optJSONObject("slots")

    fun canRemove(
        draft: PendingDraft,
        original: String,
    ): Boolean {
        if (damagedComposerAttachment !in draft.attachments) return true
        return recoverDamagedLegacy && draft.createKey.isBlank() && backupDraft(owner, original)
    }

    if (slots == null) {
        val legacy = decodeDraft(table) ?: return false
        if (legacy !in expected || !canRemove(legacy, raw)) return false
        if (table.has("slots") && !backupDraft(owner, raw)) return false
        remove(KEY_DRAFT)
        return true
    }
    var changed = false
    for (draft in expected) {
        // A keyed v1 snapshot has no physical slot. It cannot acknowledge an empty v2 key.
        if (draft.slot.isEmpty() && draft.createKey.isNotBlank()) continue
        val row = slots.optJSONObject(draft.slot) ?: continue
        if (decodeDraft(row)?.copy(slot = draft.slot) != draft || !canRemove(draft, row.toString())) continue
        slots.remove(draft.slot)
        changed = true
    }
    if (!changed) return false
    if (slots.length() == 0 && table.keys().asSequence().all { it == "slots" || (it == "v" && table.opt(it) == 2) }) {
        remove(KEY_DRAFT)
    } else {
        putString(KEY_DRAFT, table.toString())
    }
    return true
}

/** Keep legacy text keys readable. Attachment-only edits must not all share text:0. */
private fun PendingDraft.storageSlot(): String =
    slot.ifBlank {
        createKey.ifBlank {
            if (attachments.isEmpty()) "text:" + text.hashCode() else "files:" + draftIdentity()
        }
    }

private fun PendingDraft.draftIdentity() = phoneTextDigest("pending-draft\u0000" + encodeDraft(copy(updatedAt = 0L)).toString()).take(32)

internal fun JSONObject.availableDraftSlot(draft: PendingDraft): String? {
    val requested = draft.storageSlot()

    fun available(key: String): Boolean {
        if (!has(key)) return true
        val other = decodeDraft(optJSONObject(key)) ?: return false
        if (other.botProfile != draft.botProfile || other.createKey != draft.createKey) return false
        if (damagedComposerAttachment in other.attachments) return false
        return draft.slot.isNotBlank() ||
            draft.createKey.isNotBlank() ||
            (draft.text == other.text && draft.attachments == other.attachments)
    }
    if (available(requested)) return requested
    // A pending submission must remain reachable by its exact id after process death.
    if (draft.createKey.isNotBlank() && requested == draft.createKey) return null
    return ("draft:" + draft.draftIdentity()).takeIf(::available)
}

/** A single writer owns both the read and commit. Never infer an empty table from an unrelated editor. */
internal fun SharedPreferences.Editor.putDraftSlot(
    prefs: SharedPreferences,
    draft: PendingDraft,
): PendingDraft? {
    val owner = ChatPreferences.of(prefs)
    if (!owner.ownsDraftEditor(this)) return null
    val row = encodeDraft(draft)
    val normalized = decodeDraft(row)?.copy(slot = draft.slot) ?: return null
    val raw = owner.stagedString(this, KEY_DRAFT)
    val decoded = raw?.draftObject()
    var table = decoded ?: JSONObject()
    if (table.optJSONObject("slots") == null) {
        val legacy = decodeDraft(table)
        if (raw != null && decoded.needsDraftBackup() && !backupDraft(owner, raw)) return null
        val slots = JSONObject()
        if (legacy != null) {
            slots.put(legacy.storageSlot(), table)
            table = JSONObject()
        }
        if (!table.has("v")) table.put("v", 2)
        table.put("slots", slots)
    }
    val slots = table.getJSONObject("slots")
    val key = slots.availableDraftSlot(normalized) ?: return null
    slots.put(key, row)
    putString(KEY_DRAFT, table.toString())
    return normalized.copy(slot = key)
}
