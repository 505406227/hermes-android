package app.hermes.android

import android.annotation.SuppressLint
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

// ============================================================================
// 持久化键（§5）

/** 上次显示的会话指针（存 session id，对应列表里的一项） */
internal const val KEY_CURRENT = "mo_current_sid"

/** 尚未取得原生会话号的发送按独立槽位落盘，进程重开可恢复原文和附件。 */
internal const val KEY_DRAFT = "mo_draft_v1"

/**
 * restore 已完成（或盘上本来没有会话列表）时，persist() 才能用内存列表**整表覆盖** KEY_SESSIONS。
 * 未完成且盘上已有条目时只能做“单会话并集写回”，绝不能覆盖（P0-1）。
 */
internal fun shouldOverwriteSessionList(
    restored: Boolean,
    diskHasEntries: Boolean,
): Boolean = restored || !diskHasEntries

/**
 * 冷启动期间按本机槽位合并，保留尚未载入的云端会话和旧任务原稿。
 */
internal fun SavedSession.hasLiveCheckpoint(): Boolean = nativePending != null || observedNative != null || firstPhoneInput != null

private fun SavedSession.checkpointProgressRank(): Int =
    when {
        nativePending?.admissionId?.isNotBlank() == true -> 4
        observedNative?.admissionId?.isNotBlank() == true -> 3
        nativePending != null -> 2
        firstPhoneInput != null -> 1
        else -> 0
    }

private fun preferDiskCheckpointOnSameSide(
    disk: SavedSession,
    memory: SavedSession,
): Boolean {
    if (disk.updatedAt != memory.updatedAt) return disk.updatedAt > memory.updatedAt
    val diskRank = disk.checkpointProgressRank()
    val memRank = memory.checkpointProgressRank()
    if (diskRank != memRank) return diskRank > memRank
    if ((disk.firstPhoneInput == null) != (memory.firstPhoneInput == null)) return disk.firstPhoneInput == null
    val diskAccepted = disk.nativePending?.maybeAccepted == true || disk.observedNative?.maybeAccepted == true
    val memAccepted = memory.nativePending?.maybeAccepted == true || memory.observedNative?.maybeAccepted == true
    if (diskAccepted != memAccepted) return diskAccepted
    val diskQueued = disk.nativePending?.inputQueued == true || disk.observedNative?.inputQueued == true
    val memQueued = memory.nativePending?.inputQueued == true || memory.observedNative?.inputQueued == true
    if (diskQueued != memQueued) return diskQueued
    val diskEpoch = disk.nativePending?.epoch ?: disk.observedNative?.epoch.orEmpty()
    val memEpoch = memory.nativePending?.epoch ?: memory.observedNative?.epoch.orEmpty()
    if (diskEpoch != memEpoch) return diskEpoch > memEpoch
    val diskSeq = disk.nativePending?.firstSequence ?: disk.observedNative?.firstSequence ?: 0L
    val memSeq = memory.nativePending?.firstSequence ?: memory.observedNative?.firstSequence ?: 0L
    if (diskSeq != memSeq) return diskSeq > memSeq
    return disk.createKey.orEmpty() > memory.createKey.orEmpty()
}

internal fun pickDeterministicExternalSource(
    first: String?,
    second: String?,
): String? {
    val a = first?.trim()?.takeIf(::isExternalChannelSource)
    val b = second?.trim()?.takeIf(::isExternalChannelSource)
    return when {
        a != null && b != null -> if (b.lowercase(Locale.ROOT) < a.lowercase(Locale.ROOT)) b else a
        else -> a ?: b
    }
}

internal fun mergeColdStartupSavedSession(
    disk: SavedSession,
    memory: SavedSession,
    sameSide: Boolean = false,
): SavedSession {
    val diskHasCheckpoint = disk.hasLiveCheckpoint()
    val memHasCheckpoint = memory.hasLiveCheckpoint()
    val diskHasAdmission = disk.hasNonBlankAdmission()
    val memHasAdmission = memory.hasNonBlankAdmission()
    val hasArchiveConflict = (disk.localArchive || memory.localArchive) && (diskHasCheckpoint || memHasCheckpoint)
    // Never combine the text or admission of one request with another request's receipt.
    val base =
        when {
            (hasArchiveConflict || sameSide) && diskHasCheckpoint && !memHasCheckpoint -> disk
            sameSide && disk.hasPendingTaskState && !memory.hasPendingTaskState -> disk
            diskHasCheckpoint && memHasCheckpoint && diskHasAdmission && !memHasAdmission -> disk
            diskHasCheckpoint && memHasCheckpoint && !diskHasAdmission && memHasAdmission -> memory
            sameSide && diskHasCheckpoint && memHasCheckpoint ->
                if (preferDiskCheckpointOnSameSide(disk, memory)) disk else memory
            else -> memory
        }
    val localArchive = !hasArchiveConflict && (disk.localArchive || memory.localArchive)
    val missingBot =
        (disk.botProfile.isNullOrBlank() || memory.botProfile.isNullOrBlank()) &&
            (disk.sid.isNotBlank() || memory.sid.isNotBlank())
    val legacyUnattachable = disk.legacyUnattachable || memory.legacyUnattachable
    val forkQuarantined = disk.forkQuarantined || memory.forkQuarantined
    val archived = disk.archived || memory.archived
    val resolvedSource = pickDeterministicExternalSource(memory.sourceChannel, disk.sourceChannel) ?: base.sourceChannel
    val diskUnknownSource =
        !isVerifiedDirectSource(disk.sourceChannel) && !isExternalChannelSource(disk.sourceChannel)
    val memUnknownSource =
        !isVerifiedDirectSource(memory.sourceChannel) && !isExternalChannelSource(memory.sourceChannel)
    val unknownOrUnverified =
        hasArchiveConflict || memory.sourceUnverified || disk.sourceUnverified || diskUnknownSource || memUnknownSource
    val sourceUnverified = !isExternalChannelSource(resolvedSource) && unknownOrUnverified
    val sourceChannel = if (!isExternalChannelSource(resolvedSource) && unknownOrUnverified) null else resolvedSource
    return base.copy(
        localArchive = localArchive,
        botProfile = if (missingBot) null else base.botProfile,
        legacyUnattachable = legacyUnattachable,
        forkQuarantined = forkQuarantined,
        archived = archived,
        sourceChannel = sourceChannel,
        sourceUnverified = sourceUnverified,
        desktopUnconfirmed = disk.desktopUnconfirmed || memory.desktopUnconfirmed,
        directoryLegacy = disk.directoryLegacy || memory.directoryLegacy,
    )
}

internal fun unionSessionLists(
    disk: List<SavedSession>,
    memory: List<SavedSession>,
): List<SavedSession> {
    val conflicts = conflictingDraftSlots(disk, memory)
    val diskBySlot = disk.byDraftSlot(conflicts)
    val memBySlot = memory.byDraftSlot(conflicts)
    if (memBySlot.isEmpty()) return diskBySlot.values.flatten()
    if (diskBySlot.isEmpty()) return memBySlot.values.flatten()
    val out = ArrayList<SavedSession>(diskBySlot.size + memBySlot.size)
    val seen = HashSet<String>()
    diskBySlot.forEach { (key, diskRows) ->
        seen.add(key)
        val memRows = memBySlot[key]
        if (memRows == null) {
            out.addAll(diskRows)
        } else if (diskRows.size == 1 && memRows.size == 1) {
            val d = diskRows.single()
            val m = memRows.single()
            if (d.hasLiveCheckpoint() &&
                m.hasLiveCheckpoint() &&
                !d.liveReceiptIdentity().sameReceiptAs(m.liveReceiptIdentity())
            ) {
                out.addAll(mergeSlotLiveReceipts(diskRows, memRows))
            } else {
                out.add(mergeColdStartupSavedSession(d, m, sameSide = false))
            }
        } else if (
            diskRows.count { it.hasLiveCheckpoint() } > 1 ||
            memRows.any { it.hasLiveCheckpoint() } ||
            diskRows.any { it.localArchive } ||
            memRows.any { it.localArchive }
        ) {
            if (diskRows.any { it.hasLiveCheckpoint() } || memRows.any { it.hasLiveCheckpoint() }) {
                out.addAll(mergeSlotLiveReceipts(diskRows, memRows))
            } else {
                val diskMerged = diskRows.reduce { prev, item -> mergeColdStartupSavedSession(prev, item, sameSide = true) }
                val memMerged = memRows.reduce { prev, item -> mergeColdStartupSavedSession(prev, item, sameSide = true) }
                out.add(mergeColdStartupSavedSession(diskMerged, memMerged, sameSide = false))
            }
        } else {
            val folded =
                memRows.map { mem ->
                    diskRows.fold(mem) { acc, d -> mergeColdStartupSavedSession(d, acc, sameSide = false) }
                }
            out.addAll(folded)
        }
    }
    memBySlot.forEach { (key, memRows) ->
        if (seen.add(key)) out.addAll(memRows)
    }
    // 最近活动的排在前面：下次 restore 按 updatedAt 排序时顺序稳定
    return out.sortedByDescending { it.updatedAt }
}

/**
 * persist() 的整体决策（纯函数，P0-1）：返回要写进 KEY_SESSIONS 的条目，null = 这次不写盘。
 *
 * - restore 已完成 / 盘上本来没有列表：内存列表整表覆盖（这是正常路径）；
 * - restore 未完成且盘上有条目：磁盘旧条目 ∪ 内存条目，按 sid 合并写回；
 * - 未完成且并集为空：没有可写的内容，返回 null（调用方据此不清草稿槽位，P1-4）。
 */
internal fun persistPlan(
    restored: Boolean,
    diskHasEntries: Boolean,
    disk: List<SavedSession>,
    memory: List<SavedSession>,
    replacedDesktopRows: Set<Pair<String, String>> = emptySet(),
): List<SavedSession>? =
    if (shouldOverwriteSessionList(restored, diskHasEntries)) {
        memory
    } else {
        val remaining =
            if (replacedDesktopRows.isEmpty()) {
                disk
            } else {
                disk.filterNot { row -> row.historySid != null && (row.localSlot to row.historySid) in replacedDesktopRows }
            }
        unionSessionLists(remaining, memory).takeIf { it.isNotEmpty() }
    }

/** 本机索引保留原生检查点和未确认原稿。本机归档保留只读原稿。 */
internal data class SavedSession(
    val sid: String,
    val localArchive: Boolean = false,
    val title: String? = null,
    val updatedAt: Long = 0L,
    /** 恢复同一份提交检查点所需的本机标识。 */
    val createKey: String? = null,
    /** 仍需保留在本机的原文。 */
    val pendingText: String? = null,
    val nativePending: NativeCheckpoint? = null,
    val subagents: SavedSubagents? = null,
    val historySid: String? = null,
    val observedNative: NativeCheckpoint? = null,
    val directoryLegacy: Boolean = false,
    val legacyUnattachable: Boolean = false,
    val botProfile: String? = null,
    val confirmedSid: String? = null,
    val desktopUnconfirmed: Boolean = false,
    val sourceChannel: String? = null,
    val firstPhoneInput: FirstPhoneInput? = null,
    val unmovedDraftSlot: String? = null,
    val unmovedDraftSource: String? = null,
    val archived: Boolean = false,
    val sourceUnverified: Boolean = false,
    val forkQuarantined: Boolean = false,
) {
    val running: Boolean get() = !localArchive && (nativePending != null || observedNative != null)
    val hasPendingTaskState: Boolean
        get() =
            !createKey.isNullOrBlank() ||
                !pendingText.isNullOrBlank() ||
                nativePending != null ||
                observedNative != null ||
                firstPhoneInput != null ||
                desktopUnconfirmed
}

internal fun encodeSavedSession(item: SavedSession): JSONObject {
    val o =
        JSONObject()
            .put("sid", item.sid)
            .put("title", item.title.orEmpty())
            .put("updatedAt", item.updatedAt)
            .put("running", item.running)
    if (item.localArchive) o.put("localArchive", true)
    item.createKey?.takeIf(String::isNotBlank)?.let { o.put("ck", it) }
    item.pendingText?.takeIf(String::isNotEmpty)?.let { o.put("pt", it) }
    item.nativePending?.takeUnless { item.localArchive }?.let { o.put("ws", it.encode()) }
    item.firstPhoneInput?.takeUnless { item.localArchive }?.let { o.put("firstPhone", it.encode()) }
    item.subagents?.let { o.put("subagents", it.encode()) }
    item.historySid?.takeIf(String::isNotBlank)?.let { o.put("historySid", it) }
    item.observedNative?.takeUnless { item.localArchive }?.let { o.put("observeWs", it.encode()) }
    if (item.desktopUnconfirmed) o.put("desktopUnconfirmed", true)
    if (item.directoryLegacy) o.put("legacyDirectory", true)
    if (item.legacyUnattachable) o.put("legacyUnattachable", true)
    item.botProfile?.let { o.put("botProfile", it) }
    item.confirmedSid?.takeIf { it.isNotBlank() }?.let { o.put("confirmedSid", it) }
    item.sourceChannel?.takeIf { it.isNotBlank() }?.let { o.put("sourceChannel", it) }
    item.unmovedDraftSlot?.takeIf(String::isNotBlank)?.let { o.put("unmovedDraftSlot", it) }
    item.unmovedDraftSource
        ?.takeIf { it.isNotBlank() && item.unmovedDraftSlot == "pending:$it" }
        ?.let { o.put("unmovedDraftSource", it) }
    if (item.archived) o.put("archived", true)
    if (item.sourceUnverified) o.put("sourceUnverified", true)
    if (item.forkQuarantined) o.put("forkQuarantined", true)
    return o
}

/** 读盘（纯函数）：一条 JSON → SavedSession；sid 必须为非空字符串，否则返回 null（调用方按 sid 去重） */
internal fun decodeSavedSession(o: JSONObject): SavedSession? {
    val sid = (o.opt("sid") as? String)?.trim().orEmpty()
    val createKey = o.str("ck").ifBlank { null }
    if (sid.isEmpty() || (createKey != null && sid == "pending:$createKey")) return null
    val localArchive = o.optBoolean("localArchive") || LegacySessionData.isArchive(o)
    val botProfile = o.clean("botProfile").ifBlank { null }
    val sourceChannel = o.clean("sourceChannel").ifBlank { null }
    val archived = o.optBoolean("archived")
    val legacyViewOnly = o.optBoolean("viewOnly") && !o.has("archived") && !o.has("legacyUnattachable")
    val sourceUnverified = o.optBoolean("sourceUnverified") || (legacyViewOnly && !isExternalChannelSource(sourceChannel))
    val unmovedDraftSourceRaw = o.clean("unmovedDraftSource").ifBlank { null }
    val unmovedDraftSlot =
        o.clean("unmovedDraftSlot").takeIf { slot ->
            slot.isNotBlank() &&
                when {
                    slot.startsWith("session:") || slot.startsWith("archive:") -> {
                        val slotBot = slot.substringAfter(':').sessionProfile()
                        slotBot == null || slotBot == botProfile
                    }
                    slot.startsWith("pending:") -> {
                        val expectedKey = unmovedDraftSourceRaw ?: createKey
                        expectedKey != null && slot == "pending:$expectedKey"
                    }
                    slot == "new" -> true
                    slot == newComposerSlot(botProfile) -> true
                    else -> false
                }
        }
    val unmovedDraftSource = unmovedDraftSourceRaw?.takeIf { unmovedDraftSlot == "pending:$it" }
    return SavedSession(
        sid = sid,
        localArchive = localArchive,
        title = o.str("title").ifBlank { null },
        updatedAt = o.optLong("updatedAt", 0L),
        createKey = createKey,
        pendingText = o.messageBodyField("pt").ifEmpty { null },
        nativePending = o.optJSONObject("ws")?.takeUnless { localArchive }?.let(NativeCheckpoint::decode),
        firstPhoneInput = FirstPhoneInput.decode(o.optJSONObject("firstPhone"))?.takeUnless { localArchive },
        subagents = o.optJSONObject("subagents")?.let(::decodeSavedSubagents),
        historySid = o.clean("historySid").ifBlank { null },
        observedNative =
            o
                .optJSONObject("observeWs")
                ?.takeUnless {
                    localArchive
                }?.let(NativeCheckpoint::decode)
                ?.takeIf { it.admissionId.isNotBlank() },
        desktopUnconfirmed = o.optBoolean("desktopUnconfirmed"),
        directoryLegacy = o.optBoolean("legacyDirectory"),
        legacyUnattachable = o.optBoolean("legacyUnattachable"),
        botProfile = botProfile,
        confirmedSid = o.clean("confirmedSid").ifBlank { null },
        sourceChannel = sourceChannel,
        unmovedDraftSlot = unmovedDraftSlot,
        unmovedDraftSource = unmovedDraftSource,
        archived = archived,
        sourceUnverified = sourceUnverified,
        forkQuarantined = o.optBoolean("forkQuarantined"),
    )
}

/** 无会话号的新建请求由独立草稿槽保存。 */
internal fun sessionRowsForPersist(
    order: List<String>,
    sessions: Map<String, SessionState>,
): List<SavedSession> {
    val out = ArrayList<SavedSession>(order.size)
    order.forEach { k ->
        val s = sessions[k] ?: return@forEach
        val sid = s.sessionId?.takeIf { it.isNotBlank() } ?: return@forEach
        if (s.receiptEditorKey != null && !s.hasPendingTaskState && s.live == null) return@forEach
        val slotSource = s.receiptEditorKey?.let(sessions::get) ?: s
        val unmovedSlot = slotSource.unmovedDraftSlot?.takeIf(String::isNotBlank)
        val unmovedSource = slotSource.unmovedDraftSource?.takeIf { it.isNotBlank() && unmovedSlot == "pending:$it" }
        out.add(
            SavedSession(
                sid = sid,
                localArchive =
                    s.placeholderSid ||
                        s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly),
                title = s.title,
                updatedAt = s.updatedAt,
                createKey = s.lastCreateKey,
                pendingText = s.pendingText,
                nativePending = s.nativePending,
                firstPhoneInput = s.firstPhoneInput,
                subagents = s.retainedSubagents.takeIf { it.isNotEmpty() }?.let { SavedSubagents(s.subagentCursor, it) },
                historySid = s.storedSessionId,
                observedNative = s.observedNative,
                directoryLegacy = s.directoryLegacy,
                legacyUnattachable =
                    s.attachmentState == AttachmentState.Unattachable ||
                        s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable),
                desktopUnconfirmed = s.desktopUnconfirmed,
                botProfile = s.botProfile.takeUnless { s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing) },
                confirmedSid = s.confirmedRealSid,
                sourceChannel = s.sourceChannel,
                unmovedDraftSlot = unmovedSlot,
                unmovedDraftSource = unmovedSource,
                archived = s.archivedKnown || (s.writePolicy as? SessionWritePolicy.ReadOnly)?.reason == ReadOnlyReason.Archived,
                sourceUnverified = s.writePolicy == SessionWritePolicy.PendingSourceVerification,
                forkQuarantined = s.forkQuarantined,
            ),
        )
    }
    return out
}

/** 记录等待分配会话号的原文、附件和路由。 */
internal data class PendingDraft(
    val text: String,
    val createKey: String = "",
    val updatedAt: Long = 0L,
    val slot: String = "",
    val native: Boolean = false,
    val attachments: List<ComposerAttachment> = emptyList(),
    val botProfile: String? = null,
    val phonePrompt: String = "",
    val phonePromptFingerprint: String? = null,
    val phonePromptFirst: Boolean = false,
    val fromQueue: Boolean = false,
    val locationUse: PhoneLocationPrecision? = null,
    val firstTurn: FirstTurnModel? = null,
    val separateDraft: Boolean = false,
)

internal fun encodeDraft(d: PendingDraft): JSONObject =
    JSONObject()
        .put("text", d.text)
        .put("ck", d.createKey)
        .put("updatedAt", d.updatedAt)
        .apply {
            if (d.native) put("ws", true)
            d.botProfile?.let { put("botProfile", it) }
            writePhoneSnapshot(d.phonePrompt, d.locationUse, d.phonePromptFingerprint, d.phonePromptFirst)
            writeFirstTurn(d.firstTurn)
            if (d.attachments.isNotEmpty()) put("attachments", d.attachments.toAttachmentJson())
            if (d.fromQueue) put("fromQueue", true)
            if (d.separateDraft) put("separateDraft", true)
        }

/** 读草稿：text 为空或 JSON 不合法都返回 null（没有可恢复的内容） */
internal fun decodeDraft(o: JSONObject?): PendingDraft? {
    if (o == null) return null
    val text = o.messageBodyField("text")
    val attachments = o.editableAttachments()
    if (text.isBlank() && attachments.isEmpty()) return null
    return PendingDraft(
        text = text,
        createKey = o.str("ck"),
        updatedAt = o.optLong("updatedAt", 0L),
        native = o.optBoolean("ws", false),
        botProfile = o.clean("botProfile").ifBlank { null },
        phonePrompt = o.optString("phonePrompt", ""),
        phonePromptFingerprint = o.readPhonePromptFingerprint(),
        phonePromptFirst = o.readPhonePromptFirst(),
        locationUse = o.readPhoneLocationUse(),
        attachments = attachments,
        fromQueue = o.optBoolean("fromQueue", false),
        separateDraft = o.optBoolean("separateDraft"),
        firstTurn = o.readFirstTurn(),
    )
}

/** 草稿短表（P1-8）：{"v":2,"slots":{<slot>:{text,ck,updatedAt}}} */
internal fun encodeDraftTable(list: List<PendingDraft>): JSONObject {
    val slots = JSONObject()
    list.forEach { d ->
        if (d.text.isBlank() && d.attachments.isEmpty()) return@forEach
        val slot = requireNotNull(slots.availableDraftSlot(d)) { "草稿归属冲突，原记录已保留" }
        slots.put(slot, encodeDraft(d))
    }
    return JSONObject().put("v", 2).put("slots", slots)
}

/** 读草稿短表；兼容旧版单槽（根上直接是 text/ck/updatedAt） */
internal fun decodeDraftTable(o: JSONObject?): List<PendingDraft> {
    if (o == null) return emptyList()
    val slots = o.optJSONObject("slots")
    if (slots == null) {
        val legacy = decodeDraft(o) ?: return emptyList()
        return listOf(legacy)
    }
    val out = ArrayList<PendingDraft>(slots.length())
    val keys = slots.keys()
    while (keys.hasNext()) {
        val slot = keys.next()
        val item = slots.optJSONObject(slot) ?: continue
        val d = decodeDraft(item) ?: continue
        // Only the pre-table format may own a submission with no physical slot.
        if (slot.isEmpty() && d.createKey.isNotBlank()) continue
        out.add(d.copy(slot = slot))
    }
    return out
}

/** Every durable owner is included before removing old, unreferenced private copies. */
internal fun retainedComposerAttachmentIds(values: Map<String, *>): Set<String> {
    val ids = mutableSetOf<String>()

    fun collect(value: Any?) {
        when (value) {
            is JSONArray -> for (index in 0 until value.length()) collect(value.get(index))
            is JSONObject -> {
                (value.opt("id") as? String)?.let(ids::add)
                for (key in value.keys()) collect(value.get(key))
            }
        }
    }
    for ((key, raw) in values) {
        when {
            key == KEY_SESSIONS || key.startsWith("mo_composer_attachments:") -> collect(JSONArray(raw as String))
            key == KEY_DRAFT || key.startsWith("mo_composer_queue:") -> collect(JSONObject(raw as String))
            key.startsWith(KEY_DRAFT_CORRUPT_BACKUP_PREFIX) && raw is String -> {
                // A truncated table can still own private copies. Native attachment ids are plain ASCII.
                val parsed =
                    try {
                        org.json.JSONTokener(raw).nextValue()
                    } catch (_: org.json.JSONException) {
                        null
                    }
                collect(parsed)
                for (match in Regex(""""id"\s*:\s*"([A-Za-z0-9_-]{1,96})"""").findAll(raw)) ids.add(match.groupValues[1])
            }
        }
    }
    ids.addAll(sharedAttachmentIds(values))
    return ids
}

/** 写入/替换一个槽位（同 slot 覆盖，其他槽位原样保留） */
internal fun draftTablePut(
    existing: List<PendingDraft>,
    entry: PendingDraft,
): List<PendingDraft> {
    val slot = entry.slot.ifBlank { entry.createKey }
    return existing.filterNot { it.slot == slot } + entry.copy(slot = slot)
}

/** 只删自己的槽位（P1-8：A 建会话成功不能清掉 B 的草稿） */
internal fun draftTableRemove(
    existing: List<PendingDraft>,
    slot: String,
): List<PendingDraft> = existing.filterNot { it.slot == slot }

/**
 * 槽位内容是否就是刚被采纳的那条文本（P2）：只有一致才能删。
 * 建会话窗口里 B 的文本写进 s:<key> 槽位后，A 被采纳不能把 B 的唯一持久副本删掉。
 */
internal fun draftSlotHoldsText(
    draft: PendingDraft?,
    text: String,
): Boolean = draft != null && draft.text.trim() == text.trim()

internal fun pendingTaskRestoreGroups(saved: Collection<SavedSession>): Set<Triple<String?, String, Boolean>> =
    saved
        .groupBy { Triple(it.botProfile, it.sid, it.localArchive) }
        .filterValues { rows -> rows.size > 1 && rows.any { it.hasPendingTaskState || it.forkQuarantined } }
        .keys

internal fun resolveRestoredCurrentSession(
    targets: List<Pair<SavedSession, SessionState>>,
    restoredBySlot: Map<String, SessionState>,
    curSid: String?,
): SessionState =
    curSid?.let(restoredBySlot::get)
        ?: targets.firstOrNull { (item, _) -> item.localSlot == curSid }?.second
        ?: targets.firstOrNull { (item, _) -> localSessionSlot(item.botProfile, item.sid, item.localArchive) == curSid }?.second
        ?: targets.firstOrNull { (item, _) -> !item.localArchive && profileSessionKey(item.botProfile, item.sid) == curSid }?.second
        ?: targets.firstOrNull { (item, _) -> profileSessionKey(item.botProfile, item.sid) == curSid }?.second
        ?: targets.first().second

internal fun PendingDraft.recoveryCheckpoint(): NativeCheckpoint =
    NativeCheckpoint(
        fromQueue = fromQueue,
        separateDraft = separateDraft,
        attachments = attachments,
        phonePrompt = phonePrompt,
        phonePromptFingerprint = phonePromptFingerprint,
        phonePromptFirst = phonePromptFirst,
        locationUse = locationUse,
        firstTurn = firstTurn,
    )

internal val PendingDraft.hasSubmissionSlot: Boolean
    get() = createKey.isNotBlank() && (slot.isEmpty() || slot == createKey)

internal fun PendingDraft.matchesPayload(
    profile: String?,
    key: String,
    body: String,
    files: List<ComposerAttachment>,
    model: FirstTurnModel? = null,
): Boolean =
    hasSubmissionSlot &&
        createKey == key &&
        botProfile == profile &&
        text == body &&
        (firstTurn == null || firstTurn == model) &&
        damagedComposerAttachment !in attachments &&
        attachments == files

internal fun SavedSession.ownsSubmission(draft: PendingDraft): Boolean =
    botProfile == draft.botProfile &&
        (!draft.native || !localArchive) &&
        draft.createKey.isNotBlank() &&
        createKey == draft.createKey

/** A matching key locates a submission. Only a complete durable copy can replace the original. */
internal fun draftAlreadySaved(
    draft: PendingDraft,
    saved: List<SavedSession>,
): Boolean {
    if (!draft.hasSubmissionSlot) return false
    if (damagedComposerAttachment in draft.attachments) return false
    val owner = saved.singleOrNull { it.ownsSubmission(draft) } ?: return false
    if (draft.native && owner.nativePending == null) return false
    return owner.pendingText.orEmpty() == draft.text &&
        owner.nativePending?.attachments.orEmpty() == draft.attachments &&
        (draft.firstTurn == null || owner.nativePending?.firstTurn == draft.firstTurn)
}

/** Two requests may share an editor. A detached receipt with its own key still counts as reachable. */
internal fun SavedSession.shadowedDraftEditor(targets: List<Pair<SavedSession, SessionState>>): SessionState? {
    var editor: SessionState? = null
    for ((row, session) in targets) {
        if (row.localSlot != localSlot ||
            session.botProfile != botProfile ||
            session.sessionId != sid ||
            session.placeholderSid != localArchive
        ) {
            continue
        }
        if (session.lastCreateKey == createKey) return null
        if (editor == null) editor = session
    }
    return editor
}

/** A torn handoff is never an instruction to resume. Preserve the complete copy as a distinct edit. */
internal fun SavedSession.interruptedDraft(draft: PendingDraft): QueuedPrompt? {
    if (!draft.native || botProfile.isNullOrBlank() || !ownsSubmission(draft)) return null
    if (!draft.hasSubmissionSlot) return null
    if (forkQuarantined || archived || desktopUnconfirmed || observedNative != null || firstPhoneInput != null) return null
    if (nativePending?.hasSubmissionRisk == true) return null
    if (!pendingText.isNullOrEmpty() && pendingText != draft.text) return null
    val files = nativePending?.attachments.orEmpty()
    if (damagedComposerAttachment in draft.attachments || draft.attachments.take(files.size) != files) return null
    if (nativePending?.firstTurn != null && draft.firstTurn != null && nativePending.firstTurn != draft.firstTurn) return null
    val missingText = pendingText.isNullOrEmpty() && draft.text.isNotEmpty()
    val missingFiles = files.size < draft.attachments.size
    val missingModel = draft.firstTurn != null && nativePending?.firstTurn == null
    if (nativePending != null && !missingText && !missingFiles && !missingModel) return null
    return QueuedPrompt(
        Api.newIdempotencyKey(),
        draft.text,
        draft.attachments,
        nativePending?.references,
        reply = nativePending?.reply,
        draftOnly = true,
        firstTurn = nativePending?.firstTurn ?: draft.firstTurn,
        separateDraft = true,
    )
}

/** A content conflict preserves both revisions. Neither becomes a dispatchable queue entry. */
internal fun SavedSession.editsForReview(draft: PendingDraft): List<QueuedPrompt> {
    interruptedDraft(draft)?.let { return listOf(it) }
    if (!draft.native || !draft.hasSubmissionSlot || !ownsSubmission(draft) || botProfile.isNullOrBlank()) return emptyList()
    if (forkQuarantined || archived || desktopUnconfirmed || firstPhoneInput != null || observedNative != null) return emptyList()
    if (nativePending?.hasSubmissionRisk == true || damagedComposerAttachment in draft.attachments) return emptyList()
    if (draftAlreadySaved(draft, listOf(this))) return emptyList()
    val files = nativePending?.attachments.orEmpty()
    if (damagedComposerAttachment in files || (pendingText.isNullOrEmpty() && files.isEmpty())) return emptyList()
    val original =
        QueuedPrompt(
            Api.newIdempotencyKey(),
            draft.text,
            draft.attachments,
            draftOnly = true,
            firstTurn = draft.firstTurn,
            separateDraft = true,
        )
    val revision =
        QueuedPrompt(
            Api.newIdempotencyKey(),
            pendingText.orEmpty(),
            files,
            nativePending?.references,
            reply = nativePending?.reply,
            draftOnly = true,
            firstTurn = nativePending?.firstTurn,
            separateDraft = true,
        )
    return listOf(original, revision)
}

/**
 * 草稿是否已经在内存会话里（restoreOnce 失败会自动重试多次）：
 * 没有这一步，每次重试都会再建一个草稿会话、再补一个未确认气泡。
 */
internal fun draftAlreadyShown(
    draft: PendingDraft,
    sessions: Collection<SessionState>,
): Boolean =
    sessions.any {
        it.botProfile == draft.botProfile &&
            (!draft.native || !it.placeholderSid) &&
            draft.createKey.isNotBlank() &&
            it.lastCreateKey == draft.createKey
    }

/**
 * 草稿槽位必须同步落盘（P2-8）：用 commit() 而不是 apply()，
 * apply() 的异步窗口正好覆盖“请求发出后立刻被杀”。只有这个槽位同步写。
 */
@SuppressLint("ApplySharedPref")
internal fun writeDraftBlocking(
    prefs: SharedPreferences,
    value: String,
): Boolean = prefs.edit().putString(KEY_DRAFT, value).commit()

@SuppressLint("ApplySharedPref")
internal fun clearDraftBlocking(prefs: SharedPreferences) {
    prefs.edit().remove(KEY_DRAFT).commit()
}
