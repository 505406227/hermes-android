package app.hermes.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.core.util.Consumer
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWindowAppearance
import app.hermes.android.designsystem.resolveHermesWindowAppearance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

// ============================================================================
// 持久化键（§5）

/** 上次显示的会话指针（存 session id，对应列表里的一项） */
internal const val KEY_CURRENT = "mo_current_sid"

/** 尚未取得原生会话号的发送按独立槽位落盘，进程重开可恢复原文和附件。 */
internal const val KEY_DRAFT = "mo_draft_v1"

/** 插话气泡的无障碍与样式标记（Part.Note 只作 UI 标记，不进 plainText） */
internal const val INTERJECT_LABEL = "插话"
private const val STOPPED_LABEL = "已停止"
private const val INTERRUPTED_LABEL = "已中断"

/** restore 收尾能否把 restored 置 true：401/失败会让 allOk=false，未登录也不能置位（P0-1） */
internal fun restoreSucceeded(
    allOk: Boolean,
    logged: Boolean,
): Boolean = allOk && logged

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

/**
 * 401 是否应该处理（P1-6）：只有“请求发起时的登录代际就是当前代际”且仍登录才处理。
 * 旧请求（fetchTitle/adopt/retryHistory/stop/steer/approval…）在重新登录后才返回的 401
 * 必须被丢弃，否则刚恢复的会话又被清空、用户被再踢回登录页。
 */
internal fun nativePreSubmitRefusalMessage(
    error: Exception,
    chatUnavailable: Boolean,
): String =
    when {
        chatUnavailable -> "这个 Bot 暂时无法回复"
        error is NativeAttachmentInvalid -> "请重新选择附件"
        error is FirstPhoneInputChanged -> error.message ?: "会话已变化，请核对原稿"
        error is FirstTurnMismatch -> error.message?.takeIf(String::isNotBlank) ?: "请重新选择模型"
        error is ReferenceUnavailable -> "请重新选择引用的会话"
        error is ProjectOpeningError -> "请重新选择项目"
        else -> "消息未发出，草稿已保留"
    }

internal fun shouldHandle401(
    genAtRequest: Int,
    currentGeneration: Int,
    logged: Boolean,
): Boolean = logged && genAtRequest == currentGeneration

/**
 * 登录后的 restore 尝试循环（P0-1）：每次都要**等这次恢复真正结束**再决定是否重试。
 * 旧实现 restoreOnce() 只 launch 一个协程就返回，4s 后再发下一次；一次恢复超过 4s 时
 * 后续尝试会被 restoring 闸门早退，三次机会实际只剩一次。
 *
 * @param attempt 发起一次恢复；返回 null 表示这次没有真正启动（已恢复/已有一次在跑）
 * @return 实际发起的次数
 */
internal suspend fun runRestoreAttempts(
    maxTries: Int,
    retryDelayMs: Long,
    waitRunningMs: Long = 200L,
    isRestored: () -> Boolean,
    isRestoring: () -> Boolean,
    attempt: () -> Job?,
): Int {
    var started = 0
    while (!isRestored() && started < maxTries) {
        val job = attempt()
        if (job == null) {
            // 已恢复 / 状态异常：不再发起
            if (!isRestoring()) break
            // 另一次恢复在跑（例如 doLogin 直接触发）：等它结束，不要并行再发一次
            delay(waitRunningMs)
            continue
        }
        started++
        job.join()
        if (isRestored()) break
        if (started < maxTries) delay(retryDelayMs)
    }
    return started
}

/** 终态核对拿到的最终正文怎么并进当前回合（P1-5） */
internal sealed interface FinalOutputAction {
    /** [text] 是还没显示的后半段，追加到当前正文 */
    data class Append(
        val text: String,
    ) : FinalOutputAction

    /** 已经完整显示，无需追加 */
    object None : FinalOutputAction

    /** 服务端正文与已显示内容对不上：明确标“不完整”，不静默丢 */
    object Incomplete : FinalOutputAction
}

/**
 * 去掉所有空白并记录“归一化位置 → 原文下标”的映射（P2-7）。
 *
 * 服务端 output 是 delta 原样拼接（没有分隔符），而本地 streamedText 用 "\n\n" 连接多段正文；
 * 只要回合里出现过工具调用/分段，直接 startsWith 必然失败。比较前两侧都去掉空白，
 * 命中前缀后再按映射把偏移还原回原文，追加的仍是服务端原文（保留它自己的空白）。
 */
private fun normalizeForCompare(s: String): Pair<String, IntArray> {
    val sb = StringBuilder(s.length)
    val indexMap = IntArray(s.length + 1)
    s.forEachIndexed { i, c ->
        if (!c.isWhitespace()) {
            indexMap[sb.length] = i
            sb.append(c)
        }
    }
    indexMap[sb.length] = s.length
    return sb.toString() to indexMap
}

/** 服务端 output 与已流式显示正文的合并判据（纯函数，P2-7） */
internal fun finalOutputAction(
    streamed: String,
    output: String,
): FinalOutputAction {
    if (output.isBlank()) return FinalOutputAction.None
    if (streamed.isBlank()) return FinalOutputAction.Append(output)
    if (output == streamed) return FinalOutputAction.None
    if (output.startsWith(streamed)) return FinalOutputAction.Append(output.substring(streamed.length))
    if (streamed.startsWith(output)) return FinalOutputAction.None
    // 空白归一化后再比一次：多段正文（"\n\n" 拼接）与 delta 原样拼接只差空白（P2-7）
    val (normStreamed, _) = normalizeForCompare(streamed)
    val (normOutput, outMap) = normalizeForCompare(output)
    if (normOutput.isEmpty()) return FinalOutputAction.None
    if (normStreamed.isEmpty()) return FinalOutputAction.Append(output)
    if (normOutput == normStreamed) return FinalOutputAction.None
    if (normOutput.startsWith(normStreamed)) {
        // 偏移映射回原文：切在最后一个已匹配字符之后，保留原有的换行/分段（P2-7）
        val lastMatched = outMap[normStreamed.length - 1]
        val cut = (lastMatched + 1).coerceIn(0, output.length)
        val tail = output.substring(cut)
        return if (tail.isBlank()) FinalOutputAction.None else FinalOutputAction.Append(tail)
    }
    if (normStreamed.startsWith(normOutput)) return FinalOutputAction.None
    return FinalOutputAction.Incomplete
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
    item.pendingText?.takeIf(String::isNotBlank)?.let { o.put("pt", it) }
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
        pendingText = o.str("pt").ifBlank { null },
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
    val text = o.str("text")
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
        val slot = d.slot.ifBlank { d.createKey.ifBlank { "text:${d.text.hashCode()}" } }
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

/**
 * 草稿是否已经在恢复出来的会话里（纯函数，防重复气泡）：
 * 只有同一提交编号才算同一条，用户可以主动发送完全相同的内容。
 */
internal fun draftAlreadySaved(
    draft: PendingDraft,
    saved: List<SavedSession>,
): Boolean =
    saved.any {
        it.botProfile == draft.botProfile &&
            (!draft.native || !it.localArchive) &&
            draft.createKey.isNotBlank() &&
            it.createKey == draft.createKey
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
private fun writeDraftBlocking(
    prefs: SharedPreferences,
    value: String,
): Boolean = prefs.edit().putString(KEY_DRAFT, value).commit()

@SuppressLint("ApplySharedPref")
private fun clearDraftBlocking(prefs: SharedPreferences) {
    prefs.edit().remove(KEY_DRAFT).commit()
}

// ============================================================================
// 会话状态：多会话并行，每个会话各自持有消息 / live / run / 订阅 Job
// ============================================================================

class SessionState(
    val key: String,
) : LoadMoreHost {
    private data class ConfirmedComposerSnapshot(
        val store: ComposerDraftStore,
        val slot: String,
        val text: String,
        val attachments: List<ComposerAttachment>,
        val queue: ComposerQueue,
    )

    internal var archivedKnown by mutableStateOf(false)
    internal var botProfile by mutableStateOf<String?>(null)
    internal var hostedRoomKey: String? = null
    internal var groupSending by mutableStateOf(false)
    internal var groupSentRevision by mutableIntStateOf(0)
    internal var preparingPhonePrompt by mutableStateOf(false)
    var sessionId by mutableStateOf<String?>(null)
    internal var confirmedRealSid by mutableStateOf<String?>(null)
    internal var storedSessionId by mutableStateOf<String?>(null)
    internal var replacedDesktopRow: Pair<String, String>? = null
    internal var pendingReplacedDesktopRow: Pair<String, String>? = null
    internal var receiptEditorKey: String? = null
    internal var unmovedDraftSlot: String? = null
    internal var unmovedDraftSource: String? = null
    internal val hasPendingTaskState: Boolean
        get() =
            lastCreateKey.isNotBlank() ||
                pendingText.isNotBlank() ||
                nativePending != null ||
                observedNative != null ||
                firstPhoneInput != null ||
                desktopUnconfirmed
    internal val historySessionId: String? get() = if (placeholderSid) null else storedSessionId ?: sessionId
    internal var observedNative by mutableStateOf<NativeCheckpoint?>(null)

    internal var attachmentState by mutableStateOf(AttachmentState.Detached)
    internal var writePolicy by mutableStateOf<SessionWritePolicy>(SessionWritePolicy.Writable)
    internal var forkQuarantined by mutableStateOf(false)
    internal var directoryOpening: Boolean
        get() = attachmentState == AttachmentState.Attaching
        set(value) {
            attachmentState =
                when {
                    value -> AttachmentState.Attaching
                    attachmentState == AttachmentState.Attaching -> AttachmentState.Detached
                    else -> attachmentState
                }
        }
    internal var directoryLegacy by mutableStateOf(false)
    internal val directoryViewOnly: Boolean
        get() = receiptEditorKey != null || !writePolicy.canWrite
    internal var routineContinuationUnlocked by mutableStateOf(false)
    internal var sourceChannel by mutableStateOf<String?>(null)
    internal var localMessageActivityAt by mutableLongStateOf(0L)

    /** 服务器标题；拿到非空值才替换顶部栏的本地标题 */
    var title by mutableStateOf<String?>(null)
    internal var confirmedTitleRevision = 0L

    override var messages by mutableStateOf<List<ChatMsg>>(emptyList())
    internal var referenceTarget by mutableStateOf<ReferenceTarget?>(null)
    internal var projectStart by mutableStateOf<ProjectOpening?>(null)
    internal var projectIssue by mutableStateOf<String?>(null)
    internal var pendingInquiry by mutableStateOf<ScheduledInquiry?>(null)
    internal val sentReferences = mutableStateMapOf<Long, SentReferences>()
    internal var forkPreview by mutableStateOf<List<SubagentTimelineMessage>>(emptyList())
    internal var cachedPreview by mutableStateOf<List<ChatMsg>>(emptyList())
    internal var previewUnavailable by mutableStateOf(false)
    internal var awaitingEarlierReply by mutableStateOf(false)
    internal val awaitingHistory: Boolean get() = messages.isEmpty() && appliedHistory == null && !previewUnavailable
    internal val showingPreview: Boolean get() = canShowCachedPreview() && cachedPreview.isNotEmpty()
    internal val displayHistory: List<ChatMsg> get() = if (showingPreview) cachedPreview else messages
    internal var pendingForkSnapshot: String? = null
    var live by mutableStateOf<LiveTurn?>(null)
    internal val composerEditor = TextFieldState()
    internal val keyboardEdits = KeyboardEditWitness(composerEditor)
    private var inputText: String
        get() = composerEditor.text.toString()
        set(value) {
            if (composerEditor.text.toString() != value) {
                keyboardEdits.invalidate()
                composerEditor.setTextAndPlaceCursorAtEnd(value)
            }
        }

    internal fun applyStartupSelection(
        expectedText: String,
        targetSelection: TextRange,
    ): Boolean {
        if (composerEditor.composition != null ||
            keyboardEdits.awaitingInput ||
            composerEditor.text.toString() != expectedText
        ) {
            return false
        }
        val length = composerEditor.text.length
        val clamped = TextRange(targetSelection.start.coerceIn(0, length), targetSelection.end.coerceIn(0, length))
        if (composerEditor.selection != clamped) {
            keyboardEdits.invalidate()
            composerEditor.edit { selection = clamped }
        }
        return true
    }

    // Last editor change offered to local storage. A queued apply() is not a disk receipt.
    private var stagedInput = ""
    internal var awaitingDraftCommit = false
        private set
    private var draftCommitPending by mutableStateOf(false)
    private var uncommittedEditorApply by mutableStateOf(false)
    private var uncommittedRewriteApply by mutableStateOf(false)
    private var confirmedComposer by mutableStateOf<ConfirmedComposerSnapshot?>(null)
    private var confirmedRewrite by mutableStateOf<Triple<ComposerDraftStore, String, String>?>(null)
    private var inputDraftStore: ComposerDraftStore? = null
    private var inputSlot: String? = null
    internal var rewrite by mutableStateOf<InlineRewrite?>(null)
    internal var rewriteText by mutableStateOf<String?>(null)
        private set
    internal var rewriteReply by mutableStateOf<DraftReply?>(null)
        private set

    internal fun saveRewrite(
        edit: InlineRewrite,
        sync: Boolean = false,
    ): Boolean {
        if (rewrite !== edit || previewUnavailable || receiptEditorKey != null) return false
        val text = edit.editor.text.toString()
        val reply = edit.originalReply?.takeIf { text.isNotEmpty() }
        if (!sync && text == rewriteText && reply == rewriteReply) return true
        val store = inputDraftStore
        val slot = composerSlot
        if (store?.writeRewrite(slot, text, sync, reply) == false) {
            confirmedRewrite = null
            if (!sync) uncommittedRewriteApply = true
            return false
        }
        rewriteText = text.takeIf { it.isNotEmpty() }
        rewriteReply = reply
        if (sync && store != null) {
            uncommittedRewriteApply = false
            confirmedRewrite = if (text.isNotEmpty()) Triple(store, slot, text) else null
        } else {
            uncommittedRewriteApply = true
            confirmedRewrite = null
        }
        return true
    }

    internal fun finishRewrite(
        edit: InlineRewrite?,
        handedOff: Boolean,
    ) {
        if (rewrite !== edit) return
        if (!handedOff) {
            edit?.submitting = false
            edit?.failed = true
            return
        }
        rewrite = null
        rewriteText = null
        rewriteReply = null
        confirmedRewrite = null
        if (inputDraftStore?.writeRewrite(composerSlot, null, sync = true) == true) {
            uncommittedRewriteApply = false
        }
    }

    internal val composerSlot: String get() = inputSlot ?: newComposerSlot(botProfile)

    internal fun boundDraftSlot(
        store: ComposerDraftStore,
        profile: String,
    ): String? = inputSlot.takeIf { inputDraftStore === store && botProfile == profile }

    internal fun legacyDraftOffer(): LegacyDraftOffer? {
        val store = inputDraftStore ?: return null
        val profile = botProfile?.takeIf(nativeProfileName::matches) ?: return null
        if (sessionId != null ||
            hostedRoomKey != null ||
            lastCreateKey.isNotBlank() ||
            directoryViewOnly ||
            previewUnavailable ||
            inputSlot != store.newSlot(profile)
        ) {
            return null
        }
        val draft = store.legacyDraft(profile) ?: return null
        return LegacyDraftOffer(this, composerSlot, profile, accessRevision, draft)
    }

    internal fun recoverLegacyDraft(offer: LegacyDraftOffer): Boolean {
        if (offer != legacyDraftOffer() || queue.steering != null || holdingQueue || running) return false
        flushEditorDraft()
        val store = inputDraftStore ?: return false
        val next = store.recoverLegacy(offer, queue) ?: return false
        setSavedComposer(next)
        confirmedComposer =
            if (inputText.isEmpty() && draftAttachments.isEmpty() && !uncommittedEditorApply) {
                inputSlot?.let { slot -> ConfirmedComposerSnapshot(store, slot, "", emptyList(), next) }
            } else {
                null
            }
        return true
    }

    internal var draftAttachments by mutableStateOf<List<ComposerAttachment>>(emptyList())
        private set
    internal val subagentEditors = SubagentEditors()
    internal var queue by mutableStateOf(ComposerQueue())
        private set
    internal val hasComposerDraft by derivedStateOf(structuralEqualityPolicy()) {
        composerEditor.text.isNotEmpty() || draftAttachments.isNotEmpty() || queue != ComposerQueue() || rewriteText != null
    }
    internal val hasConfirmedPersistedDraft: Boolean
        get() {
            if (draftCommitPending || awaitingDraftCommit || feedback.hasIssue(SessionIssue.DraftStore)) return false
            val store = inputDraftStore ?: return false
            val slot = inputSlot ?: return false
            val hasComposerContent =
                hasPreservedComposerDraft(
                    text = composerEditor.text,
                    hasAttachments = draftAttachments.isNotEmpty(),
                    hasQueuedPrompts = queue.entries.isNotEmpty() || queue.steering != null,
                    hasRewriteText = false,
                )
            val composerConfirmed =
                hasComposerContent &&
                    !uncommittedEditorApply &&
                    confirmedComposer?.let { saved ->
                        saved.store === store &&
                            saved.slot == slot &&
                            saved.text == inputText &&
                            saved.attachments == draftAttachments &&
                            saved.queue == queue
                    } == true
            val currentRewrite = rewriteText?.takeIf(String::isNotEmpty)
            val hasRewrite = currentRewrite != null
            val rewriteConfirmed =
                hasRewrite &&
                    !uncommittedRewriteApply &&
                    confirmedRewrite?.let { saved ->
                        saved.first === store &&
                            saved.second == slot &&
                            saved.third == currentRewrite
                    } == true
            return isDraftPersistenceConfirmed(
                hasComposerContent = hasComposerContent,
                composerConfirmed = composerConfirmed,
                hasRewrite = hasRewrite,
                rewriteConfirmed = rewriteConfirmed,
            )
        }
    internal var holdingQueue by mutableStateOf(false)
        private set
    private var unsavedQueueOrder = false
    internal var queueIdleConfirmed by mutableStateOf(false)
    internal var desktopUnconfirmed by mutableStateOf(false)
    internal var accessRevision by mutableLongStateOf(0L)
        private set

    internal fun holdForAccessLoss() {
        accessRevision++
        subagentEditors.clear()
        feedback.resolve(SessionIssue.Stop)
        sideImageDispatch = null
        sideImageOutcome = null
        workflow.reset()
        suggestion?.close()
        suggestion = null
        queueIdleConfirmed = false
        val held = queue.settleSteer(SteerDelivery.Unknown, input).queue.pauseWaiting()
        if (held != queue && !saveComposer(held)) queue = held
        rewrite?.let { saveRewrite(it) }
        rewrite = null
        runJob?.cancel()
        runJob = null
        live = null
        approvalBusy = null
        observedNative = null
        // Keep pendingText, lastCreateKey and nativePending together. They are either the only copy
        // of pre-submit content or the identity required for a read-only receipt check on regrant.
    }

    internal fun pauseLocalDispatch() {
        val held = queue.pauseWaiting()
        if (held != queue && !saveComposer(held)) {
            queue = held
            unsavedQueueOrder = true
        }
    }

    internal val feedback =
        SessionFeedback { notices ->
            inputSlot?.let { inputDraftStore?.writeIssues(it, notices) }
        }
    internal val queueFeedback get() = feedback.current
    internal var sideImageDispatch by mutableStateOf<String?>(null)
    internal var sideImageOutcome by mutableStateOf<String?>(null)
    internal val workflow = WorkflowState()
    internal val replacement = ReplacementState()
    internal var suggestion by mutableStateOf<PromptSuggestion?>(null)
    internal var queueNotice: String?
        get() = queueFeedback?.text
        set(value) {
            feedback.transient(value)
        }

    internal fun dismissQueueNotice(shown: SessionNotice) = feedback.acknowledge(shown)

    private var activeSteerId: String? = null
    var input: String
        get() = inputText
        set(value) {
            inputText = value
            flushEditorDraft()
        }

    internal fun flushEditorDraft(): Boolean {
        val value = inputText
        if (value == stagedInput) return false
        // A partial text-only write cannot replace a pending return with attachments or references.
        if (!awaitingDraftCommit) {
            confirmedComposer = null
            if (inputSlot != null && inputDraftStore != null) uncommittedEditorApply = true
            inputSlot?.let { inputDraftStore?.write(it, value) }
        }
        stagedInput = value
        return true
    }

    internal fun fitsComposerAttachments(attachments: List<ComposerAttachment>): Boolean {
        val error =
            when {
                hostedRoomKey != null -> groupAttachmentError(attachments)
                attachments.count { it.isImage } > MAX_COMPOSER_IMAGES -> PHOTO_LIMIT_NOTICE
                else -> null
            }
        if (error == null) return true
        queueNotice = error
        return false
    }

    internal fun addDraftAttachments(attachments: List<ComposerAttachment>): Boolean {
        val merged = draftAttachments.addingImports(attachments)
        if (!fitsComposerAttachments(merged)) return false
        return saveComposer(queue, inputText, merged)
    }

    internal fun appendToDraft(text: String): Boolean =
        text.isNotBlank() && saveComposer(queue, if (input.isEmpty()) text else "$input\n\n$text")

    internal fun removeDraftAttachment(id: String) {
        saveComposer(queue, inputText, draftAttachments.filterNot { it.id == id })
    }

    internal fun bindDraft(
        store: ComposerDraftStore?,
        slot: String,
    ) {
        if (inputSlot == slot && inputDraftStore === store) return
        keyboardEdits.invalidate()
        val previous = inputSlot
        var moved = true
        if (previous != null) {
            flushEditorDraft()
            if (store != null && store === inputDraftStore) moved = store.move(previous, slot, botProfile)
        }
        val activeSlot =
            if (!moved && previous != null && store != null && store === inputDraftStore) {
                unmovedDraftSlot = previous
                unmovedDraftSource =
                    if (previous.startsWith("pending:")) {
                        previous.removePrefix("pending:").takeIf {
                            it.isNotBlank() && (it == lastCreateKey || it == unmovedDraftSource)
                        }
                    } else {
                        null
                    }
                previous
            } else {
                if (moved && previous != null && store != null && pendingReplacedDesktopRow?.first == previous) {
                    if (!store.hasStoredDraft(previous, botProfile)) {
                        replacedDesktopRow = pendingReplacedDesktopRow
                        pendingReplacedDesktopRow = null
                    }
                }
                unmovedDraftSlot = null
                unmovedDraftSource = null
                slot
            }
        inputDraftStore = store
        val activeOwner = store?.slotOwner(activeSlot)
        if (store != null && activeOwner != null && activeOwner != botProfile && (botProfile != null || sessionId != null)) {
            val safeSlot =
                slot.takeIf { it != activeSlot && store.slotOwner(it).let { owner -> owner == null || owner == botProfile } }
                    ?: sessionId?.let { localSessionSlot(botProfile, it, placeholderSid) }
                    ?: store.newSlot(botProfile)
            unmovedDraftSlot = null
            unmovedDraftSource = null
            inputSlot = safeSlot
            inputText = ""
            stagedInput = ""
            draftAttachments = emptyList()
            queue = ComposerQueue()
            rewriteText = null
            rewriteReply = null
            confirmedComposer = null
            confirmedRewrite = null
            feedback.report(SessionIssue.DraftStore, "草稿归属与当前会话不符，已阻止读取", "owner")
            return
        }
        inputSlot = activeSlot
        if (store != null) {
            val absorbed = store.absorbExternalDrafts(activeSlot)
            feedback.bind(store.readIssues(activeSlot))
            rewriteText = store.readRewrite(activeSlot)
            rewriteReply = store.readRewriteReply(activeSlot)
            inputText = store.read(activeSlot)
            stagedInput = inputText
            draftAttachments = store.readAttachments(activeSlot)
            queue = store.readQueue(activeSlot, ::unverifiedQueue)
            confirmedComposer =
                if (absorbed && !uncommittedEditorApply) {
                    ConfirmedComposerSnapshot(store, activeSlot, inputText, draftAttachments, queue)
                } else {
                    null
                }
            confirmedRewrite =
                if (absorbed && !uncommittedRewriteApply) {
                    rewriteText?.takeIf(String::isNotEmpty)?.let { Triple(store, activeSlot, it) }
                } else {
                    null
                }
            if (!absorbed) feedback.report(SessionIssue.DraftStore, "快捷回复草稿未能合并，请检查手机存储", "quick_reply")
            if (!moved) feedback.report(SessionIssue.DraftStore, "草稿转移未确认，请检查本机存储与原会话", "move")
            val transfer = queue.steering
            if (transfer != null && transfer.prompt.id != activeSteerId) {
                val recovered = queue.settleSteer(SteerDelivery.Unknown, inputText)
                if (saveComposer(recovered.queue, recovered.draft)) {
                    if (transfer.keptDraft) {
                        queueNotice = "图片未提交，原稿已保留"
                    } else {
                        feedback.report(SessionIssue.Interjection, "上次插话可能已送达，请核对原会话", transfer.prompt.id)
                    }
                }
            }
        } else {
            confirmedComposer = null
            confirmedRewrite = null
        }
    }

    /** 重新读取该会话的本地输入、附件和队列。 */
    internal fun reloadDraftFromStore(
        store: ComposerDraftStore? = inputDraftStore,
        slot: String? = inputSlot,
    ) {
        if (store == null || slot == null) return
        keyboardEdits.invalidate()
        inputDraftStore = store
        inputSlot = slot
        val absorbed = store.absorbExternalDrafts(slot)
        feedback.bind(store.readIssues(slot))
        rewriteText = store.readRewrite(slot)
        rewriteReply = store.readRewriteReply(slot)
        inputText = store.read(slot)
        stagedInput = inputText
        draftAttachments = store.readAttachments(slot)
        queue = store.readQueue(slot, ::unverifiedQueue)
        confirmedComposer =
            if (absorbed && !uncommittedEditorApply) {
                ConfirmedComposerSnapshot(store, slot, inputText, draftAttachments, queue)
            } else {
                null
            }
        confirmedRewrite =
            if (absorbed && !uncommittedRewriteApply) {
                rewriteText?.takeIf(String::isNotEmpty)?.let { Triple(store, slot, it) }
            } else {
                null
            }
        if (!absorbed) feedback.report(SessionIssue.DraftStore, "快捷回复草稿未能合并，请检查手机存储", "quick_reply")
        unsavedQueueOrder = false
    }

    internal fun absorbPendingExternalDrafts(
        store: ComposerDraftStore? = inputDraftStore,
        expectedSlot: String? = inputSlot,
    ): Boolean {
        if (awaitingDraftCommit || previewUnavailable || placeholderSid || stale || hostedRoomKey != null) return false
        val resolvedStore = store ?: inputDraftStore ?: return false
        val slot = expectedSlot ?: inputSlot ?: return false
        val owner = resolvedStore.slotOwner(slot)
        if (owner != null && owner != botProfile) return false
        if (inputSlot == null && inputDraftStore == null) {
            if (hasComposerDraft) return false
            bindDraft(resolvedStore, slot)
            return inputSlot == slot
        }
        if (inputSlot != slot || inputDraftStore !== resolvedStore) return false
        val absorbed =
            resolvedStore.absorbExternalDraftsIntoLiveState(
                slot = slot,
                currentQueue = queue,
                currentDraft = inputText,
                currentAttachments = draftAttachments,
                hasRewrite = rewriteText != null,
            )
        if (absorbed == null) {
            feedback.report(SessionIssue.DraftStore, "快捷回复草稿未能合并，请检查手机存储", "quick_reply")
            return false
        }
        if (absorbed.absorbedCount > 0) {
            if (absorbed.draft != inputText) inputText = absorbed.draft
            stagedInput = absorbed.draft
            draftAttachments = absorbed.attachments
            queue = absorbed.queue
            uncommittedEditorApply = false
            confirmedComposer = ConfirmedComposerSnapshot(resolvedStore, slot, absorbed.draft, absorbed.attachments, absorbed.queue)
            unsavedQueueOrder = false
            feedback.resolve(SessionIssue.DraftStore, "quick_reply")
            verifyAutomaticQueue()
        }
        return true
    }

    private fun unverifiedQueue() {
        feedback.report(SessionIssue.DraftStore, "未能核实上次待发授权，已暂停。请核对后手动继续。", "queue")
    }

    internal fun pausePendingQueue(reason: String) {
        if (queue.paused || queue.entries.isEmpty()) return
        val waiting = queue.pauseWaiting()
        if (!saveComposer(waiting)) queue = waiting
        queueNotice = reason
    }

    internal fun verifyAutomaticQueue(): Boolean {
        val slot = inputSlot ?: return true
        if (inputDraftStore?.dispatchPermitted(slot, queue) != false) return true
        queue = queue.pauseWaiting()
        unverifiedQueue()
        return false
    }

    /** 解除草稿槽绑定但不删磁盘数据，确保绝不会有两个会话对象同时写入同一槽位。 */
    internal fun detachDraft() {
        keyboardEdits.invalidate()
        rewrite?.let { saveRewrite(it) }
        rewrite = null
        rewriteText = null
        rewriteReply = null
        draftCommitPending = false
        confirmedComposer = null
        confirmedRewrite = null
        inputDraftStore = null
        inputSlot = null
        feedback.bind(emptyList())
        unsavedQueueOrder = false
    }

    internal fun saveComposer(
        next: ComposerQueue,
        draft: String = inputText,
        attachments: List<ComposerAttachment> = draftAttachments,
    ): Boolean {
        val slot = inputSlot
        val store = inputDraftStore
        if (slot != null && store != null && !store.save(slot, next, draft, attachments)) {
            confirmedComposer = null
            feedback.report(SessionIssue.DraftStore, "待发消息未能保存，请检查手机存储", "queue")
            return false
        }
        feedback.resolve(SessionIssue.DraftStore, "queue")
        setSavedComposer(next, draft, attachments)
        if (slot != null && store != null) {
            uncommittedEditorApply = false
            confirmedComposer = ConfirmedComposerSnapshot(store, slot, draft, attachments, next)
        }
        verifyAutomaticQueue()
        return true
    }

    internal fun writeComposerCheckpoint(
        editor: SharedPreferences.Editor,
        next: ComposerQueue,
        draft: String = inputText,
        attachments: List<ComposerAttachment> = draftAttachments,
    ): Boolean {
        val slot = inputSlot ?: return false
        val store = inputDraftStore ?: return false
        store.writeTo(editor, slot, next, draft, attachments)
        return true
    }

    internal fun setSavedComposer(
        next: ComposerQueue,
        draft: String = inputText,
        attachments: List<ComposerAttachment> = draftAttachments,
    ) {
        publishComposer(next, draft, attachments)
    }

    internal fun showReturnedDraft(draft: NewChatDraft) {
        awaitingDraftCommit = true
        draftCommitPending = true
        publishComposer(draft.queue.pauseWaiting(), draft.text, draft.files)
    }

    internal fun finishDraftReturn() {
        awaitingDraftCommit = false
        draftCommitPending = false
        stagedInput = inputText
        feedback.resolve(SessionIssue.DraftStore, "returned")
        val store = inputDraftStore
        val slot = inputSlot
        confirmedComposer =
            if (store != null && slot != null) {
                uncommittedEditorApply = false
                ConfirmedComposerSnapshot(store, slot, inputText, draftAttachments, queue)
            } else {
                null
            }
    }

    private fun publishComposer(
        next: ComposerQueue,
        draft: String,
        attachments: List<ComposerAttachment>,
    ) {
        confirmedComposer = null
        inputText = draft
        stagedInput = draft
        draftAttachments = attachments
        queue = next
        for (id in feedback.pendingReviewIds()) {
            if (next.entries.none { it.uncertain && it.id == id }) feedback.resolve(SessionIssue.Interjection, id)
        }
        activeSteerId = next.steering?.prompt?.id
        unsavedQueueOrder = false
    }

    internal fun holdQueue(hold: Boolean) {
        if (hold == holdingQueue) return
        if (!hold && unsavedQueueOrder && !saveComposer(queue)) queue = queue.copy(paused = true)
        holdingQueue = hold
    }

    internal fun moveQueuedPrompt(
        id: String,
        target: String,
    ) {
        val next = queue.move(id, target)
        if (next == queue) return
        if (holdingQueue) {
            queue = next
            unsavedQueueOrder = true
        } else {
            saveComposer(next)
        }
    }

    /** A deferred resume can resolve an alias onto an already visible session. Its queue follows that owner. */
    internal fun transferQueuedComposerTo(target: SessionState): Boolean {
        if (awaitingDraftCommit || target.awaitingDraftCommit) return false
        if (this === target) return true
        if (!hasComposerDraft && rewriteText == null && inputDraftStore?.hasStoredDraft(inputSlot, botProfile) != true) return true
        if (botProfile != target.botProfile ||
            hostedRoomKey != target.hostedRoomKey ||
            inputDraftStore !== target.inputDraftStore ||
            previewUnavailable ||
            target.previewUnavailable ||
            rewrite != null ||
            target.rewrite != null ||
            queue.steering != null ||
            target.queue.steering != null ||
            holdingQueue ||
            target.holdingQueue
        ) {
            return false
        }
        val sourceSlot = inputSlot ?: return false
        val targetSlot = target.inputSlot ?: return false
        val store = inputDraftStore ?: return false
        flushEditorDraft()
        target.flushEditorDraft()
        val issue = "merge:$sourceSlot"
        if (sourceSlot != targetSlot) {
            val move = runCatching { store.move(sourceSlot, targetSlot, botProfile) }
            if (!move.getOrDefault(false)) {
                // Both editors need an independent refresh. A cleanup failure must never hide
                // the original storage failure or prevent the second recovery attempt.
                var original = move.exceptionOrNull()

                fun recover(action: () -> Unit) {
                    val failure = runCatching(action).exceptionOrNull() ?: return
                    val first = original
                    if (first == null) {
                        original = failure
                    } else if (failure !== first) {
                        first.addSuppressed(failure)
                    }
                }
                recover {
                    if (target.inputDraftStore === store && target.inputSlot == targetSlot) {
                        target.reloadDraftFromStore(store, targetSlot)
                    }
                }
                recover {
                    if (inputDraftStore === store && inputSlot == sourceSlot) {
                        reloadDraftFromStore(store, sourceSlot)
                        feedback.report(SessionIssue.DraftStore, "草稿合并未完成，已重新读取两边的草稿。请核对后重试。", issue)
                    }
                }
                original?.let { throw it }
                return false
            }
        }
        if (target.inputDraftStore === store && target.inputSlot == targetSlot) {
            target.reloadDraftFromStore(store, targetSlot)
            target.feedback.resolve(SessionIssue.DraftStore, issue)
        }
        if (inputDraftStore !== store || inputSlot != sourceSlot) return false
        if (sourceSlot != targetSlot && store.hasStoredDraft(sourceSlot, botProfile)) {
            // A listener may have written a fresh source draft after the committed move.
            // Returning false keeps that editor reachable instead of removing it as an empty shell.
            reloadDraftFromStore(store, sourceSlot)
            feedback.report(SessionIssue.DraftStore, "合并后又有新的草稿，已保留在当前会话。", issue)
            return false
        }
        feedback.bind(if (sourceSlot == targetSlot) emptyList() else store.readIssues(sourceSlot))
        setSavedComposer(ComposerQueue(), "", emptyList())
        rewriteText = null
        rewriteReply = null
        confirmedRewrite = null
        return true
    }

    var runJob by mutableStateOf<Job?>(null)
    internal var retainedSubagents by mutableStateOf<List<RetainedSubagentTurn>>(emptyList())
    internal var subagentCursor: NativeSubagentCursor? = null
    internal var subagentWatchStatus by mutableStateOf<NativeSubagentWatchStatus?>(null)
    internal var confirmedSubagentTargets by mutableStateOf<Set<NativeSubagentTarget>?>(null)
    internal var subagentWatchJob: Job? = null

    /** 当前等待服务端答复的审批请求 id（同一会话同一时刻只会有一个） */
    var approvalBusy by mutableStateOf<String?>(null)

    /** 最后一次活动时间：冷启动按它排序恢复出来的会话列表 */
    var updatedAt: Long = System.currentTimeMillis()

    /** 已验证的会话标识当前不可访问。 */
    var stale by mutableStateOf(false)

    /** 本机归档使用独立标识，服务端操作仅限已核实的原生会话。 */
    var placeholderSid by mutableStateOf(false)

    var lastCreateKey: String = ""

    var pendingText: String = ""
    internal var nativePending: NativeCheckpoint? = null
    internal var firstPhoneInput: FirstPhoneInput? = null

    /**
     * 冷启动/重试拉历史失败的可见错误（null = 没出错）。
     * 消息区为空时也会渲染错误块；下拉刷新或点“重试”会重新拉取，成功后清空。
     */
    var historyError by mutableStateOf<String?>(null)
    internal var readingPositionRevision by mutableIntStateOf(0)
        private set
    internal var readingPosition: ChatReadingPosition? = null
        set(value) {
            if (field == value) return
            field = value
            readingPositionRevision++
        }

    /** 历史重试进行中（下拉指示器 / 重试按钮的忙碌态） */
    var historyRetrying by mutableStateOf(false)
    internal var historyRequest: TranscriptFingerprint? = null
    internal var appliedHistory by mutableStateOf<TranscriptFingerprint?>(null)

    /** 冷启动恢复时已经补过“未确认 + 重发”气泡（restoreOnce 可能重试，防重复补） */
    var pendingShown: Boolean = false

    // ---- 历史分页（滚到顶加载更早的 50 条）----
    override var loadingMore by mutableStateOf(false)
    override var noMore by mutableStateOf(false)

    /** 已从服务器加载的条数，作为下一次 offset（offset 语义：从最新往回数） */
    override var serverLoaded by mutableStateOf(0)
    override var reachedBeginning: Boolean = false
    override var knownRawServerIds: Set<Long> = emptySet()
    override var earlierRawNonIdCount: Int = 0
    internal var loadMoreToken: Long = 0L
    internal var historyEpoch: Long = 0L
    internal val webScopeId by lazy {
        java.util.UUID
            .randomUUID()
            .toString()
    }
    internal var historyRequestToken: Long = 0L
    internal var replaceHistoryOnNextFetch by mutableStateOf(false)

    val localTitle: String
        get() = nativeOpeningTitle(messages.firstOrNull { it.role == "user" }?.plainText.orEmpty())

    val displayTitle: String
        get() = title?.takeIf { it.isNotBlank() } ?: localTitle

    /** 有实时响应时仍允许排队，具体动作由输入栏根据状态选择。 */
    val running: Boolean
        get() = live != null
}

/** 跨配置变更存活的关键状态（§5.5b：提到 Activity 级） */
class ChatState internal constructor(
    internal val drafts: ComposerDraftStore? = null,
) {
    internal val photoPositions = PhotoPositions()
    internal val returnedDrafts = ReturnedDrafts()
    var logged by mutableStateOf(false)
    internal var directory by mutableStateOf(SessionDirectory())

    /** 所有活着的会话：并行 run 各自独立，切走不取消 */
    val sessions = mutableStateMapOf<String, SessionState>()
    val order = mutableStateListOf<String>()
    var currentKey by mutableStateOf("")

    /** 输入区一次性提示（插话 409 等），2.5s 自动消失 */
    var hint by mutableStateOf<String?>(null)

    /** 冷启动恢复只做一次（失败时不置位，下次进页面还能再试） */
    var restored by mutableStateOf(false)
    internal var queueRestoreReady by mutableStateOf(false)

    /** 冷启动恢复进行中：防止并发重复进入 */
    var restoring: Boolean = false

    /**
     * 登录代际（P0-1）：handle401 递增。restoreOnce 在收尾时比对它 ——
     * 401 之后旧 restore 的所有结果（包括 allOk）都已作废，
     * 不能把 handle401 设的 restored=false 再盖回 true。
     */
    var authGeneration: Int = 0

    /**
     * Activity 级作用域：加载更多这类需要善后的动作不能随组合销毁被取消
     * （切会话会把 ChatScreen 整棵子树销毁）。由 MainActivity.onDestroy 统一取消。
     */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun dispose() {
        SessionBubbleHost.detach(this)
        appScope.cancel()
    }

    internal fun lockAccount() {
        if (!logged) return
        holdUnauthorizedQueues(emptySet())
        logged = false
        authGeneration++
        for (session in sessions.values.toList() + composer) {
            session.flushEditorDraft()
            session.detachDraft()
            session.runJob?.cancel()
            session.subagentWatchJob?.cancel()
        }
        dispose()
        sessions.clear()
        order.clear()
        directory = SessionDirectory()
        returnedDrafts.detach()
        composer = SessionState("signed-out")
        currentKey = composer.key
        nextBot = null
        queueRestoreReady = false
        restored = false
        restoring = false
        hint = null
    }

    internal var knownForkLinks by mutableStateOf<List<SessionForkLink>>(emptyList())
    private var seq = 0
    internal var composer by mutableStateOf(SessionState("editor-0"))
        private set
    internal var nextBot: String? = null

    init {
        composer.botProfile = drafts?.initialProfile
        composer.bindDraft(drafts, "new")
        currentKey = composer.key
    }

    internal fun privateDraftSlot(profile: String): String =
        if (composer.botProfile == profile) composer.composerSlot else drafts?.newSlot(profile) ?: newComposerSlot(profile)

    internal fun bubbleDraftFor(session: SessionState): BubbleDraftStore? = session.botProfile?.let { drafts?.bubbleFor(session, it) }

    /** Only called with an authoritative roster or an explicit account logout, never a refresh timeout. */
    internal fun holdUnauthorizedQueues(allowed: Set<String>) {
        for (session in sessions.values.toList() + composer) {
            if (allowed.isEmpty() || session.botProfile?.let { it !in allowed } == true) {
                session.holdForAccessLoss()
                session.historyEpoch++
                session.subagentWatchJob?.cancel()
                session.subagentWatchJob = null
                session.cachedPreview = emptyList()
                session.readingPosition = null
                session.messages = emptyList()
                session.forkPreview = emptyList()
                session.appliedHistory = null
                session.awaitingEarlierReply = false
                session.resetHistoryPaginationState()
            }
        }
        if (drafts?.pauseUnauthorizedQueues(allowed) == false) {
            hint = "待发已在本机暂停，但未能完整保存。请检查手机存储，重开后核对队列。"
        }
    }

    fun openComposer(): SessionState {
        currentKey = composer.key
        return composer
    }

    internal fun newChatFor(
        profile: String?,
        bindInitial: Boolean = true,
    ): SessionState {
        nextBot = profile
        selectNewComposer(profile, bindInitial)
        return openComposer()
    }

    private fun selectNewComposer(
        profile: String?,
        bindInitial: Boolean,
    ) {
        if (bindInitial && profile != null && composer.botProfile == null) {
            if (composer.hasComposerDraft) {
                // Keep the active editor, picker and draft together. A previous draft for this Bot keeps its own slot.
                composer.flushEditorDraft()
                if (drafts?.assignInitialProfile(profile) == false) {
                    hint = "草稿未能绑定到当前 Bot，请重试"
                    return
                }
            } else {
                composer.bindDraft(drafts, newComposerSlot(profile))
            }
            composer.botProfile = profile
        } else {
            composerFor(profile)
        }
    }

    internal fun restoreDefaultComposer(
        profile: String?,
        hasSavedEditor: Boolean,
        groupDraft: Boolean,
    ) {
        nextBot = profile
        if (profile == null || groupDraft || composer.botProfile == profile) return
        val showingComposer = current === composer
        if (composer.botProfile == null || (showingComposer && !hasSavedEditor && !composer.hasComposerDraft)) {
            selectNewComposer(profile, bindInitial = true)
            if (showingComposer) currentKey = composer.key
        }
    }

    internal fun composerFor(profile: String?): SessionState {
        if (composer.botProfile != null && composer.composerSlot == "new" && !composer.hasComposerDraft) {
            composer.bindDraft(drafts, newComposerSlot(composer.botProfile))
        }
        val target = profile ?: drafts?.initialProfile
        if (composer.botProfile != target) {
            composer.flushEditorDraft()
            composer = freshComposer(target)
        }
        return composer
    }

    /** No change of selection, default Bot or draft owner until the target has committed.
     * Only synchronous local writes belong here. Delayed intake must revalidate first. */
    private var savingPrivate: SessionState? = null

    internal fun savingPrivateDraft(target: SessionState): Boolean = logged && savingPrivate === target

    internal fun privateCandidate(
        profile: String,
        slot: String,
    ): SessionState? {
        if (!logged || profile.isBlank() || privateDraftSlot(profile) != slot) return null
        return (if (composer.botProfile == profile) composer else freshComposer(profile)).takeIf {
            it.botProfile == profile &&
                it.composerSlot == slot &&
                it.hostedRoomKey == null &&
                it.sessionId == null &&
                !it.stale &&
                !it.previewUnavailable &&
                !it.directoryViewOnly
        }
    }

    internal fun preparePrivateDraft(
        profile: String,
        slot: String,
        candidate: SessionState? = null,
        save: (SessionState) -> Boolean,
    ): SessionState? {
        if (!logged || profile.isBlank() || privateDraftSlot(profile) != slot) return null
        val previous = composer
        val target = candidate ?: privateCandidate(profile, slot) ?: return null
        if (savingPrivate != null ||
            previous.botProfile == profile &&
            previous !== target ||
            target.key in sessions
        ) {
            return null
        }
        if (target.botProfile != profile ||
            target.composerSlot != slot ||
            target.hostedRoomKey != null ||
            target.sessionId != null ||
            target.stale ||
            target.previewUnavailable ||
            target.directoryViewOnly
        ) {
            return null
        }
        if (previous !== target) previous.flushEditorDraft()
        savingPrivate = target
        try {
            if (!save(target)) return null
        } finally {
            savingPrivate = null
        }
        composer = target
        return target
    }

    private fun freshComposer(profile: String?): SessionState {
        val target = profile ?: drafts?.initialProfile
        val slot = drafts?.newSlot(target) ?: newComposerSlot(target)
        return returnedDrafts.retainedEditor(target, slot) ?: SessionState("editor-${++seq}").also {
            it.botProfile = target
            it.bindDraft(drafts, slot)
        }
    }

    internal fun openProjectDraft(start: ProjectOpening): SessionState {
        current.flushEditorDraft()
        val editor =
            sessions.values.singleOrNull { it.projectStart?.slot == start.slot }
                ?: SessionState("editor-${++seq}").also {
                    it.botProfile = start.project.profile
                    it.bindDraft(drafts, start.slot)
                    sessions[it.key] = it
                }
        editor.projectStart = start
        editor.projectIssue = null
        currentKey = editor.key
        return editor
    }

    internal fun groupSession(
        roomKey: String,
        profile: String?,
        promoted: SessionState? = null,
    ): SessionState {
        sessions.values.firstOrNull { it.hostedRoomKey == roomKey }?.let { return it }
        val target = promoted ?: SessionState("group:$roomKey")
        target.botProfile = profile
        target.hostedRoomKey = roomKey
        target.bindDraft(drafts, "group:$roomKey")
        sessions[target.key] = target
        if (target === composer) composer = freshComposer(nextBot)
        return target
    }

    /** A review starts two empty chat slots. Neither inherits a private draft or takes focus. */
    internal fun reserveReview(lane: ReviewLane): SessionState {
        check(lane.awaitingReceipt && lane.session == null && !lane.unavailable && !lane.submitted)
        check(sessions.values.none { it.lastCreateKey == lane.submission })
        return SessionState("editor-${++seq}").also {
            it.botProfile = lane.profile
            it.bindDraft(drafts, "pending:${lane.submission}")
            check(it.input.isEmpty() && it.draftAttachments.isEmpty() && it.queue == ComposerQueue())
            sessions[it.key] = it
            order.add(it.key)
        }
    }

    internal fun releaseUnusedReview(target: SessionState) {
        if (sessions[target.key] !== target ||
            current === target ||
            target.sessionId != null ||
            target.live != null ||
            target.nativePending != null ||
            target.lastCreateKey.isNotBlank() ||
            target.input.isNotEmpty() ||
            target.draftAttachments.isNotEmpty()
        ) {
            return
        }
        sessions.remove(target.key)
        order.remove(target.key)
    }

    /** 输入框在本地显示，只有实际发送才加入跟踪中的会话。 */
    internal fun followSubmission(session: SessionState) {
        if (sessions.containsKey(session.key)) return
        if (session.lastCreateKey.isNotBlank()) session.bindDraft(drafts, "pending:${session.lastCreateKey}")
        sessions[session.key] = session
        order.add(session.key)
        if (session === composer) {
            composer = freshComposer(nextBot)
        }
    }

    internal fun restoreSubmission(
        requestId: String,
        profile: String? = null,
    ): SessionState {
        val pending = SessionState("editor-${++seq}")
        pending.botProfile = profile
        pending.lastCreateKey = requestId
        followSubmission(pending)
        currentKey = pending.key
        return pending
    }

    internal fun useSessionDraft(session: SessionState) {
        // Attaching a second receipt never grants access to the editor or its dispatch queue.
        if (session.receiptEditorKey != null) return
        if (session.unmovedDraftSlot != null &&
            sessions.values.any { it.receiptEditorKey == session.key && it.hasLiveCheckpoint() }
        ) {
            return
        }
        session.sessionId?.let { session.bindDraft(drafts, localSessionSlot(session.botProfile, it, session.placeholderSid)) }
    }

    internal fun checkedReceiptEditor(
        session: SessionState,
        unavailable: (SessionState) -> Boolean,
    ): SessionState? {
        val ownerKey = session.receiptEditorKey ?: return session
        val sid = session.sessionId ?: return null
        val owner = sessions[ownerKey] ?: return null
        val profile = session.botProfile ?: return null
        val store = drafts ?: return null
        val slot = session.unmovedDraftSlot ?: localSessionSlot(profile, sid, session.placeholderSid)
        if (owner.sessionId != sid ||
            owner.placeholderSid != session.placeholderSid ||
            owner.boundDraftSlot(store, profile) != slot ||
            owner.hostedRoomKey != null ||
            owner.forkQuarantined ||
            session.forkQuarantined ||
            unavailable(owner) ||
            unavailable(session)
        ) {
            return null
        }
        return owner
    }

    internal fun returnUnsubmittedExisting(
        session: SessionState,
        unavailable: (SessionState) -> Boolean,
    ): Boolean {
        val pending = session.nativePending ?: return false
        if (session.sessionId == null || pending.hasSubmissionRisk || session.live != null || sessions[session.key] !== session) {
            return false
        }
        val editor = checkedReceiptEditor(session, unavailable) ?: return false
        val key = session.lastCreateKey
        val original = session.pendingText
        val keep = recoverUnsubmittedNativeTurn(pending, key, original, editor.queue, editor.input, editor.draftAttachments)
        returnedDrafts.stage(editor, key, NewChatDraft(keep.queue, keep.draft, keep.files), keep.notice)
        session.pendingText = ""
        session.lastCreateKey = ""
        session.nativePending = null
        return true
    }

    /**
     * 新会话尚未拿到 sessionId 就在提交前被拦截（如 403/附件损坏）：
     * 把待发正文、附件与队列归并回对应 Bot 的常驻新建输入框槽位 [newComposerSlot]，
     * 再清理空的临时 pending 壳，避免 `clearDraft` 删掉索引后重启找不到草稿。
     */
    internal fun returnUnsubmittedNewSession(
        session: SessionState,
        submissionId: String,
        queue: ComposerQueue,
        draft: String,
        files: List<ComposerAttachment>,
        notice: String,
        prefs: SharedPreferences? = null,
        now: Long = System.currentTimeMillis(),
        unsentTurn: QueuedPrompt? = null,
        unsentFromQueue: Boolean = false,
    ): Boolean {
        val editorSlot = drafts?.newSlot(session.botProfile) ?: newComposerSlot(session.botProfile)
        val store = drafts
        if (store != null) {
            val activeComposer =
                composer.takeIf { it.botProfile == session.botProfile }
                    ?: returnedDrafts.retainedEditor(session.botProfile, editorSlot)
            val existingQueue = activeComposer?.queue ?: store.readQueue(editorSlot)
            val existingDraft = activeComposer?.input ?: store.read(editorSlot)
            val existingFiles = activeComposer?.draftAttachments ?: store.readAttachments(editorSlot)

            val recovered =
                NewChatDraft(existingQueue, existingDraft, existingFiles).recover(
                    NewChatDraft(queue, draft, files),
                    submissionId,
                    unsentTurn,
                    unsentFromQueue,
                )
            val (mergedQueue, committed) =
                store.returnToNewChat(
                    session.botProfile,
                    editorSlot,
                    submissionId,
                    recovered,
                    removeCheckpoint = prefs != null,
                    now = now,
                )
            val effectiveNotice =
                if (mergedQueue.entries.any { it.draftOnly }) {
                    "已分别保留未发送的内容，请查看本机待发列表里的独立草稿"
                } else if (unsentTurn != null && mergedQueue.entries.any { it.id == submissionId }) {
                    "这条消息已放回本机待发列表，请核对后再发"
                } else {
                    notice
                }

            if (!committed && prefs == null) return false
            val editor =
                when {
                    activeComposer != null -> activeComposer.also { if (committed) it.reloadDraftFromStore(store, editorSlot) }
                    currentKey == session.key -> composerFor(session.botProfile)
                    !committed -> freshComposer(session.botProfile)
                    else -> null
                }
            if (!committed) {
                returnedDrafts.stage(
                    checkNotNull(editor),
                    submissionId,
                    recovered.copy(queue = mergedQueue),
                    effectiveNotice,
                    firstMessage = true,
                )
                returnedDrafts.warn()
            } else if (effectiveNotice.isNotBlank()) {
                if (editor != null) {
                    editor.feedback.report(SessionIssue.Sending, effectiveNotice, submissionId)
                } else {
                    store.recordRecovery(editorSlot, submissionId, effectiveNotice)
                }
            }
            session.detachDraft()
            if (currentKey == session.key) {
                currentKey = if (composer.botProfile == session.botProfile) composer.key else composerFor(session.botProfile).key
            }
            sessions.remove(session.key)
            order.remove(session.key)
            return committed
        }
        session.detachDraft()
        if (currentKey == session.key) {
            currentKey = if (composer.botProfile == session.botProfile) composer.key else composerFor(session.botProfile).key
        }
        sessions.remove(session.key)
        order.remove(session.key)
        return true
    }

    /** 后台观察已有云端会话时只取得本地状态，保留用户当前的页面。 */
    internal fun trackSession(
        sessionId: String,
        profile: String? = null,
        localArchive: Boolean = false,
        fromNativeCreate: Boolean = false,
        exactSlotOnly: Boolean = false,
        initialDraftSlot: String? = null,
        initialDraftSource: String? = null,
        archivedEntries: List<DirectorySession> = emptyList(),
    ): SessionState {
        val exact =
            sessions.values.firstOrNull {
                it.placeholderSid == localArchive &&
                    it.hostedRoomKey == null &&
                    it.sessionId == sessionId &&
                    it.botProfile == profile
            }
        if (exact != null) return exact
        if (!exactSlotOnly && !localArchive) {
            SessionIdentityIndex
                .from(directory, archived = archivedEntries, forkLinks = knownForkLinks)
                .findLocalSession(profile, sessionId, localArchive = false, sessions.values)
                ?.let { return it }
        }
        val s = SessionState("s${++seq}")
        s.botProfile = profile
        s.sessionId = sessionId
        s.placeholderSid = localArchive
        // Only a new local slot backed by session.create may acquire the local source here.
        if (fromNativeCreate && !localArchive) s.sourceChannel = "local"
        if (initialDraftSlot != null) {
            s.bindDraft(drafts, initialDraftSlot)
            if (s.composerSlot == initialDraftSlot) {
                s.unmovedDraftSlot = initialDraftSlot
                s.unmovedDraftSource = initialDraftSource?.takeIf { initialDraftSlot == "pending:$it" }
            }
        } else {
            useSessionDraft(s)
        }
        sessions[s.key] = s
        order.add(s.key)
        return s
    }

    internal fun discardUnusedFreshSession(
        session: SessionState,
        originalSessionId: String?,
        originalProfile: String?,
        expectedStoredId: String? = null,
    ): Boolean {
        if (sessions[session.key] !== session || currentKey == session.key) return false
        if (session.botProfile != originalProfile ||
            session.sessionId != originalSessionId ||
            session.storedSessionId != expectedStoredId ||
            session.confirmedRealSid != null ||
            session.placeholderSid ||
            session.hostedRoomKey != null ||
            session.forkQuarantined
        ) {
            return false
        }
        if (session.hasComposerDraft ||
            session.pendingText.isNotEmpty() ||
            session.pendingInquiry != null ||
            session.messages.isNotEmpty() ||
            session.live != null ||
            session.nativePending != null ||
            session.observedNative != null ||
            session.runJob?.isActive == true ||
            session.rewrite != null ||
            session.rewriteText != null ||
            session.lastCreateKey.isNotBlank() ||
            session.firstPhoneInput != null ||
            session.desktopUnconfirmed
        ) {
            return false
        }
        session.detachDraft()
        sessions.remove(session.key)
        order.remove(session.key)
        return true
    }

    private fun isDistinctLiveReceipt(
        owner: SessionState,
        item: SavedSession,
    ): Boolean =
        item.hasLiveCheckpoint() &&
            owner.hasLiveCheckpoint() &&
            !owner.liveReceiptIdentity().sameReceiptAs(item.liveReceiptIdentity())

    private fun detachedReceiptShell(
        owner: SessionState,
        item: SavedSession,
    ): SessionState {
        if (owner.queue.entries.isNotEmpty() && !owner.queue.paused) {
            owner.saveComposer(owner.queue.copy(paused = true))
        }
        return SessionState("s${++seq}").also { s ->
            s.botProfile = item.botProfile
            s.sessionId = item.sid
            s.placeholderSid = item.localArchive
            s.receiptEditorKey = owner.key
            s.bindDraft(null, "receipt:${s.key}")
            s.unmovedDraftSlot = owner.unmovedDraftSlot
            s.unmovedDraftSource = owner.unmovedDraftSource
            if (item.forkQuarantined || owner.forkQuarantined) s.forkQuarantined = true
            sessions[s.key] = s
            order.add(s.key)
        }
    }

    internal fun restoreSavedSession(
        item: SavedSession,
        deferUnmovedMerge: Boolean = false,
    ): SessionState {
        val store = drafts
        val validUnmoved =
            item.unmovedDraftSlot?.takeIf { slot ->
                val owner = store?.slotOwner(slot)
                val matchesOwner = owner == null || owner == item.botProfile
                val matchesNew = slot != "new" || store?.initialProfile == item.botProfile
                matchesOwner && matchesNew
            }
        val validUnmovedSource = item.unmovedDraftSource?.takeIf { validUnmoved == "pending:$it" }
        val matchingLive =
            if (item.hasLiveCheckpoint()) {
                val itemId = item.liveReceiptIdentity()
                sessions.values.firstOrNull {
                    it.hostedRoomKey == null &&
                        it.placeholderSid == item.localArchive &&
                        it.sessionId == item.sid &&
                        it.botProfile == item.botProfile &&
                        it.hasLiveCheckpoint() &&
                        it.liveReceiptIdentity().sameReceiptAs(itemId)
                }
            } else {
                null
            }
        if (matchingLive != null) {
            if (item.forkQuarantined) matchingLive.forkQuarantined = true
            return matchingLive
        }
        val existing =
            sessions.values.firstOrNull {
                it.placeholderSid == item.localArchive &&
                    it.hostedRoomKey == null &&
                    it.sessionId == item.sid &&
                    it.botProfile == item.botProfile
            }
        if (existing != null) {
            val targetSlot = localSessionSlot(item.botProfile, item.sid, item.localArchive)
            val itemSlot = validUnmoved ?: targetSlot
            val slotOwner =
                if (itemSlot == existing.composerSlot) {
                    existing
                } else {
                    sessions.values.firstOrNull { it.composerSlot == itemSlot }
                }
            if (slotOwner != null) {
                if (item.forkQuarantined) slotOwner.forkQuarantined = true
                if (isDistinctLiveReceipt(slotOwner, item)) return detachedReceiptShell(slotOwner, item)
                return slotOwner
            }
            val canMergeDraftOnly =
                !deferUnmovedMerge &&
                    !item.hasPendingTaskState &&
                    !existing.hasPendingTaskState &&
                    item.forkQuarantined == existing.forkQuarantined
            if (canMergeDraftOnly && !validUnmoved.isNullOrBlank() && store != null && existing.composerSlot == targetSlot) {
                existing.flushEditorDraft()
                if (store.move(validUnmoved, targetSlot, item.botProfile)) {
                    existing.reloadDraftFromStore(store, targetSlot)
                    if (item.forkQuarantined) existing.forkQuarantined = true
                    return existing
                }
            }
            return SessionState("s${++seq}").also { s ->
                s.botProfile = item.botProfile
                s.sessionId = item.sid
                s.placeholderSid = item.localArchive
                if (item.forkQuarantined) s.forkQuarantined = true
                s.bindDraft(store, itemSlot)
                if (!canMergeDraftOnly && s.queue.entries.isNotEmpty() && !s.queue.paused) {
                    s.saveComposer(s.queue.copy(paused = true))
                }
                if (!validUnmoved.isNullOrBlank() && s.composerSlot == validUnmoved) {
                    s.unmovedDraftSlot = validUnmoved
                    s.unmovedDraftSource = validUnmovedSource
                }
                sessions[s.key] = s
                order.add(s.key)
            }
        }
        val unmovedOwner = validUnmoved?.let { slot -> sessions.values.firstOrNull { it.composerSlot == slot } }
        if (unmovedOwner != null) {
            if (item.forkQuarantined) unmovedOwner.forkQuarantined = true
            val crossSessionLive =
                item.hasLiveCheckpoint() && (unmovedOwner.sessionId != item.sid || unmovedOwner.botProfile != item.botProfile)
            if (crossSessionLive || isDistinctLiveReceipt(unmovedOwner, item)) {
                return detachedReceiptShell(unmovedOwner, item)
            }
            return unmovedOwner
        }
        val s =
            trackSession(
                item.sid,
                item.botProfile,
                item.localArchive,
                exactSlotOnly = true,
                initialDraftSlot = validUnmoved,
                initialDraftSource = validUnmovedSource,
            )
        if (!validUnmoved.isNullOrBlank() && s.composerSlot == validUnmoved) {
            if (deferUnmovedMerge) {
                if (s.queue.entries.isNotEmpty() && !s.queue.paused) {
                    s.saveComposer(s.queue.copy(paused = true))
                }
            } else {
                useSessionDraft(s)
            }
        }
        if (item.forkQuarantined) s.forkQuarantined = true
        return s
    }

    fun adoptSession(sessionId: String): SessionState = trackSession(sessionId).also { currentKey = it.key }

    val current: SessionState
        get() = sessions[currentKey] ?: composer
}

// ============================================================================
// 当前流式回合
// ============================================================================

/**
 * 一个 run 的本地状态。网络回调只写这里（缓冲），UI 只读这里。
 * 打字机游标按 Part.Text 索引记录；Part.Tool.open / Part.Approval.resolved
 * 都存在数据对象里，搬进历史列表时展开状态不丢。
 */
class LiveTurn(
    var createKey: String = "",
) {
    var parts by mutableStateOf<List<Part>>(emptyList())

    // The inbox, dock and editor track request changes, including resolutions. Keep time-based
    // expiry checks at the point of use, so a cached prompt never grants extra time to respond.
    internal val promptParts by derivedStateOf(structuralEqualityPolicy()) {
        parts.filter { it is Part.Approval || it is Part.Clarify }
    }
    internal val hasOpenApproval get() = promptParts.any { it is Part.Approval && it.resolved == null }
    internal val hasOpenClarification get() = promptParts.any { it is Part.Clarify && it.resolved == null }
    internal val toolParts by derivedStateOf(structuralEqualityPolicy()) { parts.filterIsInstance<Part.Tool>() }
    internal val clarifyDrafts = mutableStateMapOf<String, Map<String, ClarifyDraft>>()
    internal val clarifyPositions = mutableMapOf<String, String>()
    internal val promptFeedback = mutableStateMapOf<String, String>()
    internal val shownDesktopApprovals = mutableSetOf<String>()
    internal var replyToken: Any? = null
    internal var artifactSource: ReplyArtifactSource? = null
    internal val awaitingClarify = mutableStateMapOf<String, NativeGatewayConnection>()
    internal var native by mutableStateOf<NativeTurnStream?>(null)

    var displayedPartIndex by mutableStateOf(-1)
    var displayedChars by mutableStateOf(0)

    var finished by mutableStateOf(false)
    var endedStatus: String? = null

    /** true = 服务端把 run 停在审批这一步（waiting_for_approval），不是终态（P0-4） */
    var waitingApproval by mutableStateOf(false)

    /**
     * 原生回执静默检查使用最近一次事件时间（epoch ms）。
     */
    @Volatile
    var lastEventAt: Long = 0L

    @Volatile
    var searchInvalidationStoredId: String? = null

    @Volatile
    var searchInvalidationEpoch: Long? = null

    @Volatile
    var searchLocalSupersedeEpoch: Long? = null

    /** 回合开始时刻：提交进历史时作为本地消息的 sentAt（P2-10 尾部对齐用） */
    val startedAt: Long = System.currentTimeMillis()

    /** run.failed 的错误文本（onRunEvent 里补的 error_text） */
    var failText: String = ""

    /** 已流式显示的正文（拼所有 Part.Text），用于与终态 output 对账（P1-5） */
    val streamedText: String
        get() = parts.filterIsInstance<Part.Text>().joinToString("\n\n") { it.text }

    private var reasoningSeq = 0
    private var activeReasoningIndex = -1

    val hasError: Boolean
        get() = parts.any { it is Part.Error }

    /** 当前游标 part 的完整字数，打字机目标 */
    val targetChars: Int
        get() = ((parts.getOrNull(displayedPartIndex)) as? Part.Text)?.text?.length ?: 0

    /** Several segments can arrive in the same frame during replay. Keep a single reading cursor. */
    val backlog: Int
        get() {
            if (displayedPartIndex < 0) return 0
            var count = (targetChars - displayedChars).coerceAtLeast(0)
            for (i in displayedPartIndex + 1..parts.lastIndex) count += (parts[i] as? Part.Text)?.text?.length ?: 0
            return count
        }

    internal fun visibleTextLength(
        index: Int,
        part: Part.Text,
    ): Int =
        when {
            displayedPartIndex < 0 || index < displayedPartIndex -> part.text.length
            index > displayedPartIndex -> 0
            else -> displayedChars.coerceIn(0, part.text.length)
        }

    /** 完成段落重分类或使用减少动态效果时同步游标。 */
    fun snapToEnd() {
        displayedPartIndex = parts.indexOfLast { it is Part.Text }
        displayedChars = (parts.getOrNull(displayedPartIndex) as? Part.Text)?.text?.length ?: 0
    }

    fun appendText(
        s: String,
        newSegment: Boolean = false,
    ) {
        if (s.isEmpty()) return
        val list = parts.toMutableList()
        val textIndex = if (native != null) list.indexOfLast { it !is Part.Subagent } else list.lastIndex
        val last = list.getOrNull(textIndex)
        if (last is Part.Text && !newSegment) {
            list[textIndex] = last.copy(text = last.text + s)
        } else {
            list.add(Part.Text(s))
            if (backlog == 0) {
                displayedPartIndex = list.lastIndex
                displayedChars = 0
            }
        }
        parts = list
    }

    private val documents = DocumentReveal()

    fun advance(n: Int) {
        var remaining = n
        while (remaining > 0 && displayedPartIndex >= 0) {
            val text = (parts.getOrNull(displayedPartIndex) as? Part.Text)?.text.orEmpty()
            if (displayedChars < text.length) {
                val end = documents.end(text, displayedChars + remaining.coerceAtMost(text.length - displayedChars))
                remaining -= end - displayedChars
                displayedChars = end
                if (end < text.length) break
            }
            val next = (displayedPartIndex + 1..parts.lastIndex).firstOrNull { parts[it] is Part.Text } ?: break
            displayedPartIndex = next
            displayedChars = 0
        }
    }

    /** 每段思考快照独立显示。 */
    fun appendReasoning(s: String) {
        if (s.isEmpty()) return
        parts = parts +
            Part.Reasoning(
                segmentId = reasoningSeq++,
                text = s,
                startedAtMs = System.currentTimeMillis(),
                done = true,
            )
    }

    fun appendReasoningDelta(
        text: String,
        now: Long,
    ) {
        if (text.isEmpty()) return
        if (activeReasoningIndex >= 0 && (activeReasoningIndex + 1..parts.lastIndex).any { parts[it] !is Part.Subagent }) {
            sealReasoning(now)
        }
        val index = activeReasoningIndex
        val last = parts.getOrNull(index) as? Part.Reasoning
        parts =
            if (last != null) {
                parts.toMutableList().apply { set(index, last.copy(text = last.text + text)) }
            } else {
                activeReasoningIndex = parts.size
                parts + Part.Reasoning(reasoningSeq++, text, now, done = false)
            }
    }

    fun sealReasoning(now: Long) {
        val index = activeReasoningIndex
        val last = parts.getOrNull(index) as? Part.Reasoning ?: return
        activeReasoningIndex = -1
        parts =
            parts.toMutableList().apply {
                set(index, last.copy(done = true, durationMs = (now - last.startedAtMs).coerceAtLeast(0L)))
            }
    }

    internal fun completeMissingReasoning(
        text: String,
        beforeLastBody: Boolean,
    ) {
        if (text.isBlank() || parts.any { it is Part.Reasoning }) return
        if (beforeLastBody && parts.lastOrNull() is Part.Text) {
            val index = parts.lastIndex
            val thought = Part.Reasoning(reasoningSeq++, text, startedAt, done = true)
            parts = parts.toMutableList().apply { add(index, thought) }
            if (displayedPartIndex >= index) displayedPartIndex++
        } else {
            appendReasoning(text)
        }
    }

    internal fun setNativeFinalText(
        text: String,
        newSegment: Boolean,
    ) {
        val index = parts.indexOfLast { it is Part.Text }
        if (index < 0 || newSegment) {
            appendText(text, newSegment = true)
            return
        }
        val list = parts.toMutableList()
        list[index] = Part.Text(text)
        if (displayedPartIndex == index) {
            displayedChars = text.reconciledReplyEnd((parts[index] as Part.Text).text, displayedChars)
        }
        parts = list
    }

    /** Hermes can identify a streamed segment as commentary only after deciding to call a tool. */
    fun addInterim(
        text: String,
        alreadyStreamed: Boolean,
    ) {
        if (text.isBlank()) return
        if (!alreadyStreamed) {
            parts = parts + Part.Interim(text)
            return
        }
        // Replace only the matching segment. Do not hide earlier content with similar wording.
        val index = parts.indexOfLast { it is Part.Text }
        val segment = parts.getOrNull(index) as? Part.Text ?: return
        if (segment.text.trim() != text.trim()) return
        parts = parts.toMutableList().apply { set(index, Part.Interim(segment.text)) }
        if (displayedPartIndex == index) snapToEnd()
    }

    private fun activeDeviceTurn(device: ToolDevice?): String? =
        if (device != ToolDevice.User) null else native?.let { phoneTurn(it.epoch, it.admissionId, it.generation) }

    fun toolStarted(
        callId: String,
        name: String,
        preview: String,
        device: ToolDevice? = null,
    ) {
        parts = parts +
            Part.Tool(
                callId = callId,
                name = name,
                status = "started",
                preview = preview,
                result = "",
                durationMs = 0L,
                failed = false,
                open = false,
                device = device,
                deviceTurn = activeDeviceTurn(device),
            )
    }

    /** 优先按 ID 配对，缺 ID 时匹配仍在运行的同名工具。 */
    fun toolCompleted(
        callId: String,
        name: String,
        durationSec: Double,
        failed: Boolean,
        result: String,
        device: ToolDevice? = null,
    ) {
        val list = parts.toMutableList()
        var idx =
            if (callId.isNotBlank()) {
                list
                    .indexOfLast { it is Part.Tool && it.callId == callId && (name.isBlank() || it.name == name) && it.status == "started" }
                    .takeIf { it >= 0 }
                    ?: list.indexOfLast { it is Part.Tool && it.callId == callId && (name.isBlank() || it.name == name) }
            } else {
                -1
            }
        if (idx < 0 && (native == null || callId.isBlank())) {
            idx = list.indexOfLast { it is Part.Tool && it.name == name && it.status == "started" }
        }
        val durMs = (durationSec * 1000.0).toLong().coerceAtLeast(0L)
        if (idx >= 0) {
            val old = list[idx] as Part.Tool
            list[idx] =
                old.copy(
                    status = if (failed) "failed" else "completed",
                    result = result,
                    durationMs = durMs,
                    failed = failed,
                    device = device ?: old.device,
                    deviceTurn = old.deviceTurn ?: activeDeviceTurn(device ?: old.device),
                )
        } else {
            list.add(
                Part.Tool(
                    callId,
                    name,
                    if (failed) "failed" else "completed",
                    "",
                    result,
                    durMs,
                    failed,
                    false,
                    device = device,
                    deviceTurn = activeDeviceTurn(device),
                ),
            )
        }
        parts = list
    }

    internal fun updateNativeToolProgress(
        callId: String,
        progress: String,
    ) {
        if (callId.isBlank() || progress.isBlank()) return
        val index = parts.indexOfLast { it is Part.Tool && it.callId == callId && it.status == "started" }
        val tool = parts.getOrNull(index) as? Part.Tool ?: return
        if (tool.progress == progress) return
        parts = parts.toMutableList().apply { set(index, tool.copy(progress = progress)) }
    }

    internal fun toggleDetail(
        index: Int,
        display: TranscriptDisplayChoice,
    ) {
        val part = parts.getOrNull(index) ?: return
        parts = parts.toMutableList().apply { set(index, togglePartDetail(part, display)) }
    }

    fun addSubagent(info: SubagentInfo) {
        parts = parts + info.toPart()
    }

    fun completeSubagent(info: SubagentInfo) {
        val list = parts.toMutableList()
        val idx = list.indexOfLast { it is Part.Subagent && it.subagentId == info.subagentId }
        if (idx >= 0) {
            list[idx] = info.toPart()
        } else {
            list.add(info.toPart())
        }
        parts = list
    }

    internal fun updateNativeSubagent(
        type: String,
        payload: JSONObject,
    ) {
        val index = parts.indexOfLast { it is Part.Subagent && it.matchesNativeSubagent(payload) }
        val old = parts.getOrNull(index) as? Part.Subagent
        val part = updateSubagentPart(type, payload, old) ?: return
        if (part == old) return
        val list = parts.toMutableList()
        if (index >= 0) list[index] = part else list.add(part)
        parts = list
    }

    fun addApproval(info: ApprovalInfo) {
        val previous = parts.filterIsInstance<Part.Approval>().firstOrNull { it.requestId == info.requestId }
        if (previous == null) {
            parts = parts + info.toPart()
        } else if (previous.resolved == null) {
            val updated = info.toPart()
            if (previous.copy(expiresAt = updated.expiresAt) != updated) {
                resolveApproval(info.requestId, "invalid")
                return
            }
            val deadline = listOfNotNull(previous.expiresAt, updated.expiresAt).minOrNull()
            if (previous.expiresAt != deadline) {
                parts = parts.map { if (it === previous) previous.copy(expiresAt = deadline) else it }
            }
        }
    }

    fun resolveApproval(
        requestId: String,
        choice: String,
    ) {
        promptFeedback.remove(requestId)
        parts =
            parts.map {
                if (it is Part.Approval && it.requestId == requestId) it.copy(resolved = choice) else it
            }
        // 没有未决审批了：run 已恢复执行，等待审批标记复位（P2-9：waitingApproval 真正接线）
        if (parts.none { it is Part.Approval && it.resolved == null }) waitingApproval = false
    }

    fun addError(
        text: String,
        retryable: Boolean = false,
    ) {
        if (text.isBlank()) return
        val list = parts.toMutableList()
        if (list.lastOrNull() is Part.Error) {
            list[list.lastIndex] = Part.Error(text, retryable)
        } else {
            list.add(Part.Error(text, retryable))
        }
        parts = list
    }

    fun addNote(
        text: String,
        replayGap: Boolean = false,
    ) {
        if (text.isBlank()) return
        parts = parts + Part.Note(text, replayGap)
    }
}

private fun togglePartDetail(
    part: Part,
    display: TranscriptDisplayChoice,
): Part =
    when (part) {
        is Part.Reasoning -> part.copy(userExpanded = !display.expanded(part), displayRevision = display.revision)
        is Part.Tool -> part.copy(open = !display.expanded(part), displayRevision = display.revision)
        else -> part
    }

/** 原生终态回执已核实，可以结束本机回合并移除待发送标记。 */
internal fun applyRunEnded(
    s: SessionState,
    turn: LiveTurn,
    status: String,
    failText: String,
    now: Long,
) {
    turn.endedStatus = status
    when (status) {
        "cancelled" -> turn.addNote(STOPPED_LABEL)
        "failed" ->
            if (failText.isNotBlank() && (turn.native?.admissionId.isNullOrBlank() || !turn.parts.explainsFailure(failText))) {
                turn.addError(failText, retryable = false)
            }
        "interrupted" -> turn.addNote(INTERRUPTED_LABEL)
        else -> Unit
    }
    // 回合已进终态：会话与回合里的旧 key 一起作废，之后的重发属于新任务
    s.lastCreateKey = ""
    turn.createKey = ""
    s.pendingText = ""
    s.updatedAt = now
    turn.finished = true
}

// ============================================================================
// Activity：登录、接收分享与配置变更
// ============================================================================

class MainActivity : ComponentActivity() {
    internal var lastInteractionAt = 0L
        private set

    override fun onUserInteraction() {
        lastInteractionAt = SystemClock.elapsedRealtime()
        super.onUserInteraction()
    }

    internal val dashboard by lazy { DashboardSessions.get(this) }
    internal val loginTabs = LoginTabs(this)
    internal val themePreferences by lazy { HermesThemePreferences.create(this) }
    internal val themeLibrary by lazy { ThemeLibrary(themePreferences) }
    internal val localeManager by lazy { AppLocaleManager(this) }
    internal var pendingParityAction by mutableStateOf<InboundDelivery?>(null)
        private set
    internal var pendingQuickReplyReturn by mutableStateOf<QuickReplyReturnRecord?>(null)
        private set
    internal var pendingAgentProgressJump by mutableStateOf<AgentProgressJumpRoute?>(null)
        private set

    internal fun consumeQuickReplyReturn(record: QuickReplyReturnRecord): Boolean {
        if (pendingQuickReplyReturn !== record) return false
        pendingQuickReplyReturn = null
        return true
    }

    internal fun consumeAgentProgressJump(route: AgentProgressJumpRoute): Boolean {
        if (pendingAgentProgressJump !== route) return false
        pendingAgentProgressJump = null
        return true
    }

    internal fun consumeInbound(receipt: InboundDelivery): Boolean {
        if (pendingParityAction !== receipt) return false
        pendingParityAction = null
        return true
    }

    private val unassigned by lazy {
        SharedContentInbox(this, getSharedPreferences(LocalDataMigration.SHARE_INBOX, MODE_PRIVATE), lifecycleScope)
    }

    private inner class Workspace(
        val account: DashboardAccount,
    ) {
        val prefs = account.storage.chatPreferences(this@MainActivity)
        val preferences = BotProfilePreferences(prefs, account.storage.key)
        val drafts = ComposerDraftStore(this@MainActivity, account.storage)
        val state =
            ChatState(drafts).apply {
                logged = true
                val phone = account.api.phone
                val boundDrafts = this.drafts
                if (phone?.identity != null && phone.binding.alive && boundDrafts != null) {
                    prebindPhoneStartupDestination(
                        context = this@MainActivity.applicationContext,
                        storage = account.storage,
                        prefs = prefs,
                        preferences = preferences,
                        drafts = boundDrafts,
                        state = this,
                        liveDirectory = account.api.nativeGateway.knownDirectory,
                    )
                }
            }
        val inbox = SharedContentInbox(this@MainActivity, prefs, state.appScope)
        val avatars = BotAvatarBook(this@MainActivity, account.storage)
    }

    private var workspace: Workspace? = null
    internal var assistDraft by mutableStateOf<PhoneAssistDraft?>(null)
    private var shareDeliveryId: String? = null
    private var shareRecipient: String? = null

    private fun currentWorkspace(): Workspace? {
        val account = dashboard.account
        if (workspace?.account !== account) {
            workspace?.let {
                it.state.lockAccount()
                assistDraft = null
                pendingParityAction = null
                pendingQuickReplyReturn = null
                pendingAgentProgressJump = null
            }
            workspace = account?.let { Workspace(it) }
        }
        return workspace
    }

    internal fun visibleAppearance(): HermesThemePackSpec =
        themePreferences.config.forMode(currentWorkspace()?.preferences?.activeMode == UsageMode.Minimal)

    private fun systemDark(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PhoneAssistService.initStoppedAutonomousStore(this)
        if (loginTabs.restore(savedInstanceState)) {
            Toast.makeText(this, "上次授权已中断。如未登录，请重新发起授权。", Toast.LENGTH_LONG).show()
        }
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                PendingDownloads(applicationContext).recover()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Best-effort startup download recovery.
            }
            ResultReminders.cancelLegacyJob(applicationContext)
        }
        // 窗口底色与系统栏跟主题偏好一致：键盘弹出 / 冷启动 / 转场都不会闪出错误底色
        applyWindowAppearance(
            resolveWindowAppearance(this, visibleAppearance(), systemDark()),
            force = true,
        )
        receiveSharedContent(
            intent = intent,
            restoredId = savedInstanceState?.getString("mo.shareDelivery"),
            restoredRecipient = savedInstanceState?.getString("mo.shareRecipient"),
            restoring = savedInstanceState != null,
        )
        if (dashboard.account == null) {
            ResultReminders.take(intent, null)
            RelayNotifications.consume(intent)
            if (savedInstanceState == null && intent.action == ACTION_OPEN_QUICK_REPLY_SESSION) {
                receiveQuickReplyReturn(intent)
            }
            if (intent.action == ACTION_OPEN_AGENT_PROGRESS) {
                if (savedInstanceState == null) {
                    receiveAgentProgressJump(intent)
                } else {
                    AgentProgressJumpIntent.consume(intent)
                }
            }
        }
        if (savedInstanceState == null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
            receiveAssistPage(intent)
            receiveParityIntent(intent)
            if (dashboard.account != null) {
                receiveQuickReplyReturn(intent)
                receiveAgentProgressJump(intent)
            }
        } else if (intent.action == ACTION_OPEN_AGENT_PROGRESS) {
            AgentProgressJumpIntent.consume(intent)
        }
        setContent {
            val current = currentWorkspace()
            val effectiveLocale by localeManager.effectiveLocale.collectAsState()
            val layoutDirection by localeManager.layoutDirection.collectAsState()
            ProvideHermesLocaleLayoutDirection(effectiveLocale = effectiveLocale, layoutDirection = layoutDirection) {
                HermesAppTheme(
                    preferences = themePreferences,
                    minimal = current?.preferences?.activeMode == UsageMode.Minimal,
                    themeLibrary = themeLibrary,
                ) {
                    val appearanceConfig = LocalHermesAppearance.current
                    val systemDark = isSystemInDarkTheme()
                    val scheme = MaterialTheme.colorScheme
                    val dark = appearanceConfig.themeMode.resolveDark(systemDark)
                    val windowAppearance = remember(scheme, dark) { resolveHermesWindowAppearance(scheme, dark) }
                    SideEffect { applyWindowAppearance(windowAppearance) }
                    val introduction = rememberProjectIntroduction(dashboard)
                    if (current == null) {
                        LaunchedEffect(Unit) {
                            WorkspaceWidgets.clear(this@MainActivity)
                            SystemIntegrationShortcuts.clearAccountShortcuts(this@MainActivity)
                            HermesQuickTilePrefs.updateRuntimeStatus(this@MainActivity, signedIn = false, activeRunCount = 0)
                        }
                        if (introduction != null) {
                            ProjectWelcome(
                                sharedCount = unassigned.unassignedCount,
                                onContinue = { local ->
                                    introduction.finish()
                                    if (local) dashboard.showPhone() else dashboard.dismissPhone()
                                },
                                introduction = introduction,
                            )
                        } else {
                            val entry = rememberSaveableStateHolder()
                            val draft = rememberSaveable(saver = PhoneEntryDraft.Saver) { PhoneEntryDraft() }
                            entry.SaveableStateProvider(if (dashboard.phoneSheet) "phone" else "remote") {
                                if (dashboard.phoneSheet) {
                                    PhoneGatewaySheet(dashboard, draft, unassigned)
                                } else {
                                    Login()
                                }
                            }
                        }
                    } else {
                        key(current) { AccountContent(current) }
                        PhonePermissions.Present(
                            current.account.storage.identity,
                            if (current.account.api.phone != null) "本机" else current.account.api.origin.host,
                        )
                        if (dashboard.phoneSheet) PhoneGatewaySheet(dashboard)
                    }
                }
            }
        }
    }

    @Composable
    internal fun Login(dashboard: DashboardSessions = this.dashboard) {
        val offer = dashboard.legacyOffer
        if (offer != null) {
            LegacyDataClaimScreen(dashboard, offer)
            return
        }
        NousLoginScreen(
            sharedCount = unassigned.unassignedCount,
            initialError = dashboard.error,
            activeServer = dashboard.selected,
            onDevice = dashboard::showPhone,
            questions = unassigned,
            confirmPrivateServer = dashboard::confirmPrivateServer,
            servers = dashboard.servers,
            onSelectServer = dashboard::select,
            onRemoveServer = dashboard::remove,
            signIn = { server -> dashboard.signIn(server, loginTabs) },
            onCancel = dashboard::cancelLogin,
            onSignedIn = dashboard::completeLogin,
            discoverProviders = dashboard::fetchAuthProviders,
            lastProvider = dashboard::lastProvider,
            signInWithPassword = { server, provider, username, password ->
                dashboard.signInWithPassword(server, provider, username, password)
            },
        )
    }

    @Composable
    private fun AccountContent(current: Workspace) {
        val account = current.account
        val storage = account.storage
        LaunchedEffect(account.storage.key) {
            if (dashboard.account === account) {
                applyPendingFirstLaunchNotificationOptIn(this@MainActivity, account)
            }
        }
        LaunchedEffect(unassigned.batches) {
            if (dashboard.account === account) current.inbox.acceptUnassigned(unassigned, storage.identity)
        }
        CompositionLocalProvider(
            LocalPreviewBook provides remember(storage.key) { PreviewBook(storage.key) },
            LocalPhotoPositions provides current.state.photoPositions,
            LocalAvatarBook provides current.avatars,
            LocalPhoneApi provides account.api.takeIf { it.phone != null },
        ) {
            Root(
                this,
                account.api,
                current.state,
                current.inbox,
                storage.searchDatabaseName,
                current.prefs,
                storage.key,
                onSignOut = {
                    PhoneAssistService.clearStoppedAutonomousGrants(account.storage.identity)
                    dashboard.signOut(account.api, it)
                },
                onSwitchServer = dashboard::chooseAnother,
                dashboardAccount = account,
                accountPreferences = current.preferences,
                onClaimLegacy =
                    if (remember(storage) { dashboard.migration.canClaimLegacy(storage) }) {
                        { dashboard.requestClaim(account) }
                    } else {
                        null
                    },
            )
        }
    }

    @Deprecated("Login tabs require the platform request code to close only the current authorization surface")
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        loginTabs.returned(requestCode)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // A task-only return contains no authorization data. Preserve any pending share and its delivery ID.
        if (intent.action == LOGIN_TAB_RETURN) return
        setIntent(intent)
        receiveSharedContent(intent, null, null, restoring = false)
        if (dashboard.account == null) {
            ResultReminders.take(intent, null)
            RelayNotifications.consume(intent)
        }
        receiveAssistPage(intent)
        receiveParityIntent(intent)
        receiveQuickReplyReturn(intent)
        receiveAgentProgressJump(intent)
    }

    private fun receiveAgentProgressJump(intent: Intent?) {
        val route = AgentProgressJumpIntent.consume(intent) ?: return
        val active = currentWorkspace()
        val matchesActiveAccount =
            active != null &&
                active.state.logged &&
                active.account.storage.key == route.accountId &&
                normalizeProgressOrigin(
                    active.account.api.origin
                        .toString(),
                ) == route.serverOrigin
        if (matchesActiveAccount) {
            pendingAgentProgressJump = route
        } else {
            val message = AgentProgressCopy.staleJumpNoAccount(localeManager.effectiveLocale.value)
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun receiveQuickReplyReturn(intent: Intent?) {
        val record = QuickReplyReturnStore.consume(this, intent) ?: return
        val active = currentWorkspace()
        val hashMatch =
            active != null &&
                active.state.logged &&
                externalHandoffAccountHash(active.account.storage.identity) == record.accountKeyHash &&
                active.account.api.origin
                    .toString()
                    .trimEnd('/') == record.origin.trimEnd('/')
        if (hashMatch) {
            pendingQuickReplyReturn = record
        } else {
            Toast.makeText(this, "请连接原账号后打开原会话核对草稿。", Toast.LENGTH_LONG).show()
        }
    }

    private fun receiveParityIntent(intent: Intent?) {
        pendingParityAction = null
        val active = currentWorkspace()
        val expectedHash =
            active
                ?.account
                ?.storage
                ?.identity
                ?.takeIf(String::isNotBlank)
                ?.let(::externalHandoffAccountHash)
        val action = runCatching { extractParityInboundAction(intent, expectedHash) }.getOrNull()
        if (action != null && active != null && active.state.logged) {
            pendingParityAction = InboundDelivery(action, active.account, active.state)
        } else if (action != null ||
            intent?.action == HERMES_ACTION_EXTERNAL_HANDOFF ||
            intent?.action == ACTION_HERMES_LAUNCHER_SHORTCUT
        ) {
            Toast.makeText(this, "请连接原账号后重新打开。", Toast.LENGTH_LONG).show()
        }
    }

    private fun receiveAssistPage(intent: Intent?) {
        val page = PhoneAssist.takeDraft(intent) ?: return
        if (dashboard.account != null && PhoneAssist.policy(this).canRead) {
            assistDraft = page
        } else {
            android.widget.Toast
                .makeText(
                    this,
                    "登录 ${getString(R.string.app_name)} 后可加入私聊草稿",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
        }
    }

    private fun receiveSharedContent(
        intent: Intent?,
        restoredId: String?,
        restoredRecipient: String?,
        restoring: Boolean = restoredId != null,
    ) {
        val current = currentWorkspace()
        val recipient = current?.account?.storage?.identity ?: LocalDataMigration.SHARE_INBOX
        val decision =
            resolveSharedIntentDelivery(
                isSendAction =
                    intent != null &&
                        (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE),
                launchedFromHistory =
                    intent != null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0,
                restoring = restoring,
                restoredId = restoredId,
                restoredRecipient = restoredRecipient,
                currentRecipient = recipient,
                newDeliveryId = { Api.newIdempotencyKey() },
            )
        shareDeliveryId = decision.nextState.deliveryId
        shareRecipient = decision.nextState.recipient
        val id = decision.ingestDeliveryId ?: return
        if (intent != null) (current?.inbox ?: unassigned).receive(intent, id)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        loginTabs.save(outState)
        shareDeliveryId?.let { outState.putString("mo.shareDelivery", it) }
        outState.putString("mo.shareRecipient", shareRecipient)
    }

    /**
     * configChanges 声明后 Activity 不重建，这里手动重设窗口底色与系统栏样式，
     * 保证切深浅色/旋转时背景与状态栏不残留旧主题色（§5.5）。
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val dark =
            (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        applyWindowAppearance(
            resolveWindowAppearance(this, visibleAppearance(), dark),
            force = true,
        )
    }

    private var lastAppliedWindowAppearance: HermesWindowAppearance? = null

    private fun applyWindowAppearance(
        appearance: HermesWindowAppearance,
        force: Boolean = false,
    ) {
        val previous = lastAppliedWindowAppearance
        if (!force && previous == appearance) return
        lastAppliedWindowAppearance = appearance
        if (previous == null) {
            // Register edge-to-edge once. AndroidX can re-evaluate these on a configuration
            // dispatch, so the detectors must use the live appearance, not the launch theme.
            enableEdgeToEdge(
                statusBarStyle =
                    SystemBarStyle.auto(appearance.statusBarArgb, appearance.statusBarArgb) {
                        lastAppliedWindowAppearance?.lightStatusBars == false
                    },
                navigationBarStyle =
                    SystemBarStyle.auto(appearance.navigationBarArgb, appearance.navigationBarArgb) {
                        lastAppliedWindowAppearance?.lightNavigationBars == false
                    },
            )
        }
        window.setBackgroundDrawable(ColorDrawable(appearance.backgroundArgb))
        syncSystemBarIcons()
        // The decor can apply its theme after Activity.onConfigurationChanged or focus.
        // Read the latest value at the next frame, even if Compose already recomposed.
        if (force) window.decorView.postOnAnimation { syncSystemBarIcons() }
    }

    private fun syncSystemBarIcons() {
        if (isDestroyed || isFinishing) return
        val current = lastAppliedWindowAppearance ?: return
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = current.lightStatusBars
            isAppearanceLightNavigationBars = current.lightNavigationBars
        }
    }

    private val updateChecks by lazy {
        ForegroundUpdateChecks(lifecycleScope) { AndroidUpdates.get(this)?.foreground() }
    }

    override fun onResume() {
        super.onResume()
        MobileConnectorBackgroundRegistry.onUserEnteredForeground()
        localeManager.syncFromSystem()
        if (AndroidUpdates.get(this) != null) updateChecks.resume()
    }

    override fun onPause() {
        updateChecks.pause()
        super.onPause()
    }

    private var networkWake: Job? = null

    override fun onStart() {
        super.onStart()
        NativeReconnectWake.fire()
        networkWake = lifecycleScope.launch { DeviceNetwork.foreground(applicationContext) }
    }

    override fun onStop() {
        networkWake?.cancel()
        networkWake = null
        super.onStop()
    }

    override fun onDestroy() {
        // Activity 级作用域（加载更多等善后动作）随 Activity 一起收尾
        workspace?.state?.dispose()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            // 键盘/对话框/切回前台后系统可能重置状态栏颜色与图标明暗，重新套一次
            applyWindowAppearance(resolveWindowAppearance(this, visibleAppearance(), systemDark()), force = true)
        }
    }
}

// ============================================================================
// 根：登录页 / 聊天页 + 多会话事件流接线
// ============================================================================

@Composable
internal fun Root(
    activity: MainActivity,
    api: Api,
    state: ChatState,
    sharedContent: SharedContentInbox?,
    searchDatabaseName: String,
    prefs: SharedPreferences,
    accountKey: String,
    onSignOut: (String?) -> Unit,
    onSwitchServer: () -> Unit,
    onClaimLegacy: (() -> Unit)? = null,
    dashboardAccount: DashboardAccount? = null,
    initialPage: HomePage? = null,
    accountPreferences: BotProfilePreferences? = null,
    recorder: VoiceAudioRecorderBackend? = null,
) {
    if (!state.logged) {
        activity.Login()
        return
    }
    ObservePromptDeadlines(state)
    val p = LocalPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val displaySettings = rememberTranscriptDisplay(prefs)
    val botPreferences = accountPreferences ?: remember(prefs, api, accountKey) { BotProfilePreferences(prefs, accountKey) }
    val usageMode = botPreferences.activeMode
    val minimal = usageMode == UsageMode.Minimal
    val compactChat = !minimal && compactChatWindow()
    val scheduleNavigation = remember(accountKey, state.authGeneration) { ScheduleNavigation() }
    val scheduledDrafts = remember(accountKey) { ScheduledDraftStore(ctx.accountPreferences("scheduledDrafts", accountKey)) }
    val approvalJobSelections = remember(accountKey, state.authGeneration) { ApprovalJobSelectionStore() }
    val navigation =
        rememberMobileNavigation(
            accountKey,
            initialPage,
            state.authGeneration,
            botPreferences.lastMessageTabIsGroups(),
        )
    val homeState = key(accountKey) { rememberSaveableStateHolder() }
    val markers = remember(prefs, accountKey) { MessageReadState(prefs, accountKey) }
    val groupPresets = remember(prefs, accountKey) { GroupPresets(prefs, accountKey) }
    var pendingManageRoom by remember(accountKey) { mutableStateOf<String?>(null) }
    var nextProfile by remember(botPreferences) { mutableStateOf(botPreferences.selected()) }
    val parity = rememberParityRootState(ctx, api, accountKey, navigation)
    val inputHistories =
        remember(api, accountKey, state.authGeneration) {
            ComposerHistoryBook(ctx.applicationContext, accountKey, api)
        }
    val templates =
        remember(api, accountKey, state.authGeneration, api.nativeGateway.authenticationGeneration) {
            TaskTemplateStore(ctx.applicationContext, accountKey)
        }
    val localSearch = remember(ctx, searchDatabaseName, state.logged, state.authGeneration) { LocalSessionSearch(ctx, searchDatabaseName) }
    val revokedHistoryRef = remember(api, state.logged, state.authGeneration) { arrayOfNulls<SessionHistoryLoader>(1) }
    val profiles =
        remember(
            api,
            state.logged,
            state.authGeneration,
            api.nativeGateway.authenticationGeneration,
            inputHistories,
            templates,
            localSearch,
        ) {
            BotProfileStore(ctx.applicationContext, accountKey, api.nativeGateway, botPreferences) { allowed ->
                state.holdUnauthorizedQueues(allowed)
                localSearch.revokeProfilesSynchronously(state.appScope, allowed)
                revokedHistoryRef[0]?.let { loader ->
                    val revokedKeys =
                        state.sessions.values
                            .filter { it.botProfile?.let { p -> p !in allowed } == true }
                            .flatMap { it.knownSessionKeys() }
                            .toSet()
                    if (revokedKeys.isNotEmpty()) loader.invalidateSessionReads(revokedKeys)
                    loader.transcripts.evictWhere { it.sessionProfile()?.let { p -> p !in allowed } == true }
                }
                inputHistories.retain(allowed)
                groupPresets.retainProfiles(allowed)
                templates.retainProfiles(allowed)
            }.also {
                it.onProfileDenied = templates::retireProfile
                val phone = api.phone
                if (phone?.identity != null && phone.binding.alive) {
                    it.adoptVerifiedDirectory(api.nativeGateway, api.nativeGateway.authenticationGeneration)
                }
            }
        }
    val botCreator = remember(profiles) { DashboardBotCreator(api) }
    val chatContracts = remember(profiles) { mutableStateMapOf<String, NativeChatContract>() }
    val botDirectory = profiles.directory
    val workspaces = remember(profiles) { WorkspaceReadStores(ctx.applicationContext, accountKey) }
    val resultInbox = remember(api) { ResultInboxStore.get(ctx, accountKey) }
    val groups = remember(profiles) { HostedGroups(ctx.applicationContext, accountKey, api.nativeGateway::withProfile) }
    val groupPeers =
        remember(groups, activity.dashboard.credentialRevision) {
            val auth = state.authGeneration
            GroupPeerCoordinator(activity.dashboard, api, groups, profiles) {
                state.logged && state.authGeneration == auth
            }
        }
    val workgroupStore = remember(profiles) { WorkgroupDraftStore(ctx.applicationContext, accountKey) }
    val personalAccess = remember(api) { PersonalSessionAccess(ctx.accountPreferences("personalAccess", accountKey)) }
    val readingPositions = remember(api) { ChatReadingPositionStore(ctx.accountPreferences("readingPositions", accountKey), accountKey) }

    fun canDisplayProfile(name: String?): Boolean =
        canDisplayBotProfile(name, profiles.directory, profiles.directoryVerified, profiles.directoryDenied)

    val archivedEntriesRef = remember(api, state.authGeneration) { arrayOfNulls<() -> Collection<DirectorySession>>(1) }

    fun currentArchivedEntries(): Collection<DirectorySession> = archivedEntriesRef[0]?.invoke().orEmpty()

    fun currentForkChildKeys(links: Collection<SessionForkLink> = state.knownForkLinks): Set<String> =
        sessionForkChildKeys(
            state.directory.sessions().asSequence() + currentArchivedEntries().asSequence(),
            links,
        )

    fun currentForkParentMap(links: Collection<SessionForkLink> = state.knownForkLinks): Map<String, Set<String>> =
        sessionForkParentMap(
            state.directory.sessions().asSequence() + currentArchivedEntries().asSequence(),
            links,
        )

    fun crossesForkBoundary(s: SessionState): Boolean = s.crossesForkBoundary(state, ::currentArchivedEntries)

    fun sessionAliases(
        profile: String,
        id: String?,
    ): Set<String> {
        val index = SessionIdentityIndex.from(state.directory, currentArchivedEntries(), state.knownForkLinks)
        val entry = index.findDirectoryEntry(profile, id) ?: return emptySet()
        if (index.isFork(entry)) {
            return listOf(entry.sessionId, entry.storedSessionId)
                .filter(String::isNotBlank)
                .mapTo(mutableSetOf()) { it.rawSessionId() }
        }
        return (entry.aliases - index.forkChildKeys)
            .filter(String::isNotBlank)
            .mapTo(mutableSetOf()) { it.rawSessionId() }
    }

    val sprint =
        remember(api, accountKey, chatContracts, profiles, state.logged, state.authGeneration) {
            SprintWorkspaceController(
                context = ctx.applicationContext,
                api = api,
                accountKey = accountKey,
                scope = scope,
                currentAuthGeneration = { state.authGeneration },
                isLogged = { state.logged },
                isProfileAllowed = ::canDisplayProfile,
                sessionAliases = ::sessionAliases,
                chatDraftPrefs = prefs,
                modelProfilePreferences = botPreferences,
                modelProfiles = profiles,
                revokeDiscoveries = { profile, sid -> parity.artifactTracker.revoke(api.origin.toString(), profile, sid) },
                onContractObserved = { profile, contract -> chatContracts[profile] = contract },
            )
        }

    archivedEntriesRef[0] = { sprint.archivedEntries.values.flatten() }
    val organization =
        remember(api, accountKey, state, sprint) {
            SessionOrganization(ctx.accountPreferences("shelves", accountKey)) { currentForkChildKeys() }
        }
    val archives = remember(organization, state.authGeneration) { ArchiveChanges() }

    fun canListSessions(name: String?): Boolean = canDisplayProfile(name) && !sprint.isDirectoryDenied(name)

    val wave2 =
        remember(api, sprint, accountKey, state.logged, state.authGeneration, recorder) {
            Wave2WorkspaceController(
                context = ctx.applicationContext,
                api = api,
                sprint = sprint,
                accountKey = accountKey,
                scope = scope,
                currentAuthGeneration = { state.authGeneration },
                isLogged = { state.logged },
                isProfileAllowed = ::canDisplayProfile,
                directoryGrant = profiles::avatarGrant,
                recorder = recorder,
                onToast = { shortMsg ->
                    Toast.makeText(ctx, shortMsg, Toast.LENGTH_SHORT).show()
                },
            )
        }
    val taskAccess =
        remember(api, state, profiles, sprint, state.authGeneration, api.nativeGateway.authenticationGeneration) {
            TaskAccess(api, state, profiles, sprint)
        }
    val agentDistributionClient =
        remember(api, accountKey, state.logged, state.authGeneration, api.nativeGateway.authenticationGeneration) {
            runCatching { api.nativeGateway.agentDistributionClient() }.getOrNull()
        }
    val botProfileClient =
        remember(api, accountKey) {
            BotProfileClient(api.nativeGateway)
        }
    val subagentControlClient =
        remember(api, accountKey, profiles, sprint, taskAccess, state.authGeneration) {
            val auth = state.authGeneration
            val gatewayGeneration = api.nativeGateway.authenticationGeneration
            SubagentControlClient { prof, method, params, verifySelection ->
                val sid = params.getString("session_id")
                val route = taskAccess.routeEpoch
                val grant = profiles.profileGrant(prof)
                val retained = sprint.captureSessionRecheck(prof, setOf(sid))
                val owner =
                    state.sessions.values.singleOrNull {
                        it.botProfile == prof && resolveSubagentControlSessionId(it) == sid
                    } ?: throw NativeTurnUnconfirmed()
                val revision = owner.accessRevision
                val turn = owner.live
                val epoch = sprint.captureSessionEpoch(owner.key)

                fun checkTarget() {
                    verifySelection()
                    if (taskAccess.routeEpoch != route ||
                        !api.services.canAttemptTask(prof, sid, method) ||
                        !state.logged ||
                        state.authGeneration != auth ||
                        state.sessions[owner.key] !== owner ||
                        api.nativeGateway.authenticationGeneration != gatewayGeneration ||
                        owner.accessRevision != revision ||
                        owner.live !== turn ||
                        owner.stale ||
                        owner.directoryViewOnly ||
                        owner.botProfile != prof ||
                        resolveSubagentControlSessionId(owner) != sid ||
                        !retained() ||
                        sprint.isPhysicalSessionDenied(prof, sid) ||
                        !sprint.isSessionEpochCurrent(owner.key, epoch) ||
                        !profiles.canReceiveChat(prof, grant) ||
                        !profiles.canStartChat(prof)
                    ) {
                        throw NativeTurnUnconfirmed()
                    }
                }
                checkTarget()
                api.nativeGateway.callParityTool(prof, method, params, ::checkTarget).also { checkTarget() }
            }
        }
    var paletteCatalog by remember(navigation) { mutableStateOf<InboxProjects?>(null) }
    var requestedProject by remember(navigation) { mutableStateOf<DirectedProject?>(null) }
    var requestedHistorySearch by remember(navigation) { mutableStateOf<HistorySearchRequest?>(null) }
    var historySearchOrigin by remember(navigation) { mutableStateOf<NavigationOrigin?>(null) }
    var paletteConversation by remember(navigation) { mutableStateOf<SessionState?>(null) }
    val accountLibrary =
        remember(wave2, groups) {
            val generation = state.authGeneration
            AccountLibrary(
                wave2,
                groups,
                { state.logged && state.authGeneration == generation },
                ::canDisplayProfile,
                { profile, id -> sprint.isDirectoryDenied(profile) || sprint.isPhysicalSessionDenied(profile, id) },
                ::sessionAliases,
                api.sentPhotos(),
            )
        }
    DisposableEffect(accountLibrary, groups, templates) {
        groups.onForgetRoom = { room ->
            templates.retireRoom(room.profile, room.key)
            accountLibrary.forgetRoom(room)
        }
        onDispose { groups.onForgetRoom = null }
    }
    LaunchedEffect(accountLibrary) { accountLibrary.collectGroupResults() }
    val multiSelectDeleteMode = navigation.settingsOrigin?.selecting == true
    ListeningSession(accountKey, state.logged, profiles, groups, workspaces)
    var meetingOrigin by remember(profiles) { mutableStateOf<WorkgroupOrigin?>(null) }
    var meetingPlan by remember(profiles) { mutableStateOf<WorkgroupProposal?>(null) }
    var independentReview by remember(taskAccess) { mutableStateOf<TaskLocation?>(null) }
    var delegateDraft by remember(taskAccess) { mutableStateOf<TaskLocation?>(null) }
    var inviteGroup by remember(state.authGeneration) { mutableStateOf(false) }
    var showMembers by remember(state.authGeneration) { mutableStateOf(false) }
    var showGroupManage by remember(state.authGeneration) { mutableStateOf(false) }
    var showGroupMembersSheet by remember(state.authGeneration) { mutableStateOf(false) }
    var showGroupContextSheet by remember(state.authGeneration) { mutableStateOf(false) }
    var selectedBotFilter by remember(state.authGeneration) { mutableStateOf<String?>(null) }
    var includeExternalChannels by remember(state.authGeneration) { mutableStateOf(false) }
    var accountInfo by remember(api, state.logged, state.authGeneration) { mutableStateOf<AuthAccountInfo?>(null) }
    var connectionStatus by remember(api) { mutableStateOf(ServerHealthState.CHECKING) }
    val capabilityReads = remember(api, state.logged, state.authGeneration) { CapabilityReads(scope) }
    val capabilitySnapshots = capabilityReads.values
    var scheduleCacheRevision by remember(workspaces) { mutableIntStateOf(0) }
    var branchCount by remember(state, state.authGeneration) { mutableIntStateOf(0) }
    val primaryBot = botDirectory?.defaultProfile

    fun stableReadingSessionId(s: SessionState): String? {
        if (s.hostedRoomKey != null || s.stale || s.placeholderSid || crossesForkBoundary(s)) return null
        return (s.storedSessionId ?: s.sessionId)?.takeIf { it.isNotBlank() }
    }

    fun nextRoute(): String? = nextProfile ?: profiles.directory?.defaultProfile

    fun canChat(profile: String?): Boolean = profiles.canStartChat(profile)

    fun roomSlot(s: SessionState): String? = s.hostedRoomKey ?: if (s === state.composer) s.composerSlot else null

    fun isSessionDenied(s: SessionState): Boolean =
        s.previewUnavailable ||
            sprint.isPhysicalSessionDenied(s.botProfile, s.sessionId) ||
            sprint.isPhysicalSessionDenied(s.botProfile, s.storedSessionId) ||
            sprint.isPhysicalSessionDenied(s.botProfile, s.confirmedRealSid)

    fun canEditTarget(s: SessionState): Boolean {
        if (s.directoryViewOnly ||
            s.forkQuarantined ||
            isSessionDenied(s) ||
            !canDisplayProfile(s.botProfile) ||
            crossesForkBoundary(s)
        ) {
            return false
        }
        val room = roomSlot(s)?.let(groups::roomForDraft) ?: return s.hostedRoomKey == null
        return room.members.isNotEmpty() && canDisplayProfile(room.profile) && groups.canReadRoom(room)
    }

    fun inputHistoryGrant(target: SessionState): Long? {
        val profile = target.botProfile ?: return null
        if (minimal ||
            state.current !== target ||
            !canEditTarget(target) ||
            target.stale ||
            target.hostedRoomKey != null ||
            roomSlot(target)?.let(groups::roomForDraft) != null
        ) {
            return null
        }
        val grant = profiles.avatarGrant(profile) ?: return null
        return grant.takeIf { profiles.canReceiveChat(profile, it) }
    }

    fun inputHistoryFor(target: SessionState): ComposerHistory? {
        val profile = target.botProfile ?: return null
        val grant = inputHistoryGrant(target) ?: return null
        val auth = state.authGeneration
        return inputHistories.forProfile(
            profile,
            grant,
            allowed = {
                state.logged &&
                    state.authGeneration == auth &&
                    profiles.canReceiveChat(profile, grant) &&
                    botPreferences.activeMode != UsageMode.Minimal
            },
            online = { profiles.canStartChat(profile) },
        )
    }

    fun hydrateReadingPosition(
        s: SessionState,
        touch: Boolean = true,
    ) {
        if (!state.logged || s.readingPosition != null || s.hostedRoomKey != null || s.stale || s.placeholderSid) return
        if (!canDisplayProfile(s.botProfile) || crossesForkBoundary(s)) return
        val restored =
            if (touch) {
                readingPositions.readAny(s.botProfile, s.storedSessionId, s.sessionId)
            } else {
                readingPositions.peekAny(s.botProfile, s.storedSessionId, s.sessionId)
            }
        if (restored != null) s.readingPosition = restored
    }

    fun touchReadingPosition(s: SessionState) {
        if (!state.logged || s.readingPosition == null || s.hostedRoomKey != null || s.stale || s.placeholderSid) return
        if (!canDisplayProfile(s.botProfile) || crossesForkBoundary(s)) return
        readingPositions.readAny(s.botProfile, s.storedSessionId, s.sessionId)
    }

    fun saveReadingPositionNow(s: SessionState) {
        if (!state.logged || !canDisplayProfile(s.botProfile)) return
        val sid = stableReadingSessionId(s) ?: return
        if (s.readingPosition == null && s.readingPositionRevision == 0) return
        readingPositions.save(s.botProfile, sid, s.readingPosition)
    }
    val network = rememberDeviceNetwork(ctx, activity.lifecycle)
    val instanceUsesRoute = api.services.instancePath != ServicePath.LOOPBACK
    val networkOnline = !instanceUsesRoute || !network.disconnected
    val networkRestricted = instanceUsesRoute && network.accessIssue == ServiceIssue.APP_RESTRICTED
    val networkRevision = if (state.logged) network.revision else 0
    val chatConnections by api.nativeGateway.activeChatConnections.collectAsState()

    fun branchPrefs(profile: String?) =
        if (profile ==
            null
        ) {
            prefs
        } else {
            ctx.getSharedPreferences("mo.branches.$accountKey.$profile".replace('/', '_'), Context.MODE_PRIVATE)
        }
    val routes = botDirectory?.profiles.orEmpty()
    val verifiedRoutes = if (profiles.directoryVerified) routes else emptyList()
    val forkLinks =
        buildList {
            if (state.logged) {
                for (profile in routes) {
                    key(profile) {
                        val current = state.current.sessionId.takeIf { state.current.botProfile == profile }
                        addAll(rememberSessionForkLinks(branchPrefs(profile), current).map { it.forProfile(profile) })
                    }
                }
            }
        }
    SideEffect { state.knownForkLinks = forkLinks }
    var cachedLocation by remember(localSearch) { mutableStateOf<CachedSearchLocation?>(null) }
    var detachedSearchMatch by remember(localSearch) { mutableStateOf<DetachedSearchMatch?>(null) }
    val sessionSearchInvalidationEpochs = remember(localSearch, state.authGeneration) { mutableStateMapOf<String, Long>() }
    val searchRevision by localSearch.revision.collectAsState()

    fun currentSearchInvalidationEpoch(qualifiedKey: String): Long {
        if (searchRevision < 0L) return 0L
        return (sessionSearchInvalidationEpochs[qualifiedKey] ?: 0L) + localSearch.sessionInvalidationEpoch(qualifiedKey)
    }

    LaunchedEffect(localSearch, searchRevision) {
        cachedLocation?.let { loc ->
            if (loc.qualifiedSessionKey.isNotBlank() &&
                loc.invalidationEpoch != currentSearchInvalidationEpoch(loc.qualifiedSessionKey)
            ) {
                cachedLocation = null
            }
        }
        detachedSearchMatch?.let { detached ->
            if (detached.qualifiedSessionKey.isNotBlank() &&
                detached.invalidationEpoch != currentSearchInvalidationEpoch(detached.qualifiedSessionKey)
            ) {
                detachedSearchMatch = null
            }
        }
    }

    fun bumpSearchInvalidationEpochs(keys: Collection<String>) {
        for (k in keys) {
            if (k.isBlank()) continue
            sessionSearchInvalidationEpochs[k] = (sessionSearchInvalidationEpochs[k] ?: 0L) + 1L
        }
    }

    fun clearSearchMatchesForKeys(
        qualifiedKeys: Set<String>,
        localSessionKeys: Set<String> = emptySet(),
    ) {
        if (qualifiedKeys.isNotEmpty()) bumpSearchInvalidationEpochs(qualifiedKeys)
        cachedLocation?.let { loc ->
            val locQualified =
                loc.qualifiedSessionKey.ifBlank {
                    state.sessions[loc.sessionKey]?.let { profileSessionKey(it.botProfile, loc.storedId) }.orEmpty()
                }
            if ((locQualified.isNotEmpty() && locQualified in qualifiedKeys) || loc.sessionKey in localSessionKeys) {
                cachedLocation = null
            }
        }
        detachedSearchMatch?.let { detached ->
            if (detached.qualifiedSessionKey.isNotEmpty() && detached.qualifiedSessionKey in qualifiedKeys) {
                detachedSearchMatch = null
            }
        }
    }
    var workspace by navigation::workspace
    val settingsHomeScroll = key(accountKey, state.authGeneration) { rememberScrollState() }
    val drawer = key(state, state.logged, state.authGeneration) { rememberDrawerState(DrawerValue.Closed) }

    fun leaveSelection() {
        if (navigation.settingsOrigin?.selecting != true) return
        val returnTo = navigation.returnToSettings()
        if (workspace == null) workspace = returnTo
        scope.launch { drawer.snapTo(DrawerValue.Closed) }
    }

    LaunchedEffect(multiSelectDeleteMode, drawer) {
        if (multiSelectDeleteMode && !drawer.isOpen) drawer.open()
    }

    fun revealDestinationChat() {
        paletteConversation = null
        if (workspace is HermesWorkspace.SidebarPage) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { drawer.snapTo(DrawerValue.Closed) }
        }
        navigation.showLinkedConversation()
    }

    var requestedLocation by remember(state, state.authGeneration) { mutableStateOf<TimelineLocation?>(null) }
    var requestedRooms by remember(state, state.authGeneration, minimal) { mutableStateOf<Set<String>?>(null) }
    var showResults by remember(state, state.authGeneration) { mutableStateOf(false) }
    var openResult by remember(state, state.authGeneration, resultInbox) { mutableStateOf<ResultReadingTarget?>(null) }
    var cachedNotice by remember(state, state.authGeneration) { mutableStateOf<String?>(null) }
    var requestedResult by remember(state, state.authGeneration) { mutableStateOf<ResultNoticeTap?>(null) }
    var requestedPrompt by remember(state, state.authGeneration) { mutableStateOf<InboxTarget.Prompt?>(null) }
    val noticeOpenings =
        remember(state, state.authGeneration, groups) {
            NoticeOpenings {
                requestedResult?.revoke()
                requestedResult = null
                requestedPrompt = null
                cachedNotice = null
                openResult = null
                showResults = false
            }
        }
    DisposableEffect(activity, accountKey, resultInbox, state.authGeneration, noticeOpenings) {
        val open =
            Consumer<Intent> { intent ->
                if (!state.logged) return@Consumer
                val tap = resultInbox.takeNotification(intent) ?: return@Consumer
                val inbox = resultInbox.state.value
                val source = inbox.entries.singleOrNull { it.key == tap.key }?.source ?: return@Consumer
                if (source.kind == ResultKind.Group) {
                    noticeOpenings.begin(groups.captureNoticeRoom(source))
                } else {
                    noticeOpenings.begin()
                }
                requestedResult = tap
            }
        activity.intent?.let(open::accept)
        activity.addOnNewIntentListener(open)
        onDispose { activity.removeOnNewIntentListener(open) }
    }
    var requestedGroupAction by remember(state, state.authGeneration) { mutableStateOf<InboxTarget.Group?>(null) }
    var requestedGroupEvent by remember(state, state.authGeneration) { mutableStateOf<GroupEventLocation?>(null) }
    LaunchedEffect(state.currentKey) {
        if (cachedLocation?.sessionKey != state.currentKey) cachedLocation = null
    }
    val attachmentStore = remember(ctx.applicationContext) { ComposerAttachmentStore(ctx.applicationContext) }
    val attachmentIntake =
        rememberComposerAttachmentIntake(
            state,
            attachmentStore,
            ::canEditTarget,
            roomScope = { target -> roomSlot(target)?.let(groups::attachmentScope) },
            profileAccess = { it.botProfile?.let(api.nativeGateway::phoneProfileAccess) },
        ) { owner, files ->
            canEditTarget(owner) && owner.addDraftAttachments(files)
        }
    LaunchedEffect(attachmentStore, api, accountKey) {
        withContext(Dispatchers.IO) {
            try {
                api.sentPhotos()?.prune()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Best-effort startup download recovery.
            }
            synchronized(SharedContentInbox.transferLock) {
                val retained =
                    try {
                        LocalDataMigration(ctx).retainedAttachmentIds() +
                            retainedComposerAttachmentIds(prefs.all) +
                            retainedPendingCameraCaptureAttachmentIds(prefs.all) +
                            groups.attachmentIds() +
                            workgroupStore.attachmentIds()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                if (retained != null) attachmentStore.prune(retained)
            }
        }
    }

    // ------------------------------------------------------------ 持久化

    /** 内存里所有“有 sid”的会话 → 落盘条目（没有 sid 的草稿会话写不进去，由草稿槽位兜底） */
    fun memorySavedSessions(): List<SavedSession> = sessionRowsForPersist(state.order, state.sessions)

    /**
     * 落盘（v2），返回 **这次是否真的写了盘**（P1-4：调用方据此决定能不能删草稿槽位）。
     *
     * 两种语义（P0-1）：
     * - restore 已完成（或盘上本来没有列表）→ 用内存列表整表覆盖；
     * - restore 未完成且盘上已有条目（含旧单槽迁移条目）→ 读盘做并集：保留旧条目，把内存里带 sid 的条目
     *   按 Bot+sid 合并写回，并在同一次 Editor 提交里清理旧单槽键。
     */
    @SuppressLint("ApplySharedPref")
    fun persist(
        sync: Boolean = false,
        editComposer: ((SharedPreferences.Editor) -> Unit)? = null,
    ): Boolean {
        // 未登录（401 之后到重新验证之间）不落盘：内存里只剩空白会话，
        // 写回去会把待恢复的会话列表冲掉
        if (!state.logged) return false
        saveReadingPositionNow(state.current)
        val memory = memorySavedSessions()
        return prefs.withPreferenceWriter {
            val snapshot = readSavedSessionIndex(prefs)
            val merged =
                persistPlan(
                    restored = state.restored,
                    diskHasEntries = snapshot.diskHasEntries,
                    disk = snapshot.entries,
                    memory = memory,
                    replacedDesktopRows = state.sessions.values.mapNotNullTo(mutableSetOf()) { it.replacedDesktopRow },
                ) ?: return@withPreferenceWriter false
            val curSid =
                state.current.unmovedDraftSlot?.takeIf(String::isNotBlank)
                    ?: state.current.sessionId
                        ?.takeIf { it.isNotBlank() }
                        ?.let { localSessionSlot(state.current.botProfile, it, state.current.placeholderSid) }

            fun writeIndex(e: SharedPreferences.Editor) {
                e.putString("mo_current_room:" + accountKey, state.current.hostedRoomKey)
                e.putString(
                    "mo_current_editor:" + accountKey,
                    newComposerSlot(state.current.botProfile).takeIf { state.current === state.composer },
                )
                writeSavedSessionIndex(e, merged, snapshot)
                // 并集写回时不拿“还没有 sid 的当前会话”去清掉磁盘上的当前指针
                if (curSid == null) {
                    if (shouldOverwriteSessionList(state.restored, snapshot.diskHasEntries)) e.remove(KEY_CURRENT)
                } else {
                    e.putString(KEY_CURRENT, curSid)
                }
                editComposer?.invoke(e)
            }
            if (state.returnedDrafts.waiting) return@withPreferenceWriter state.returnedDrafts.commit(prefs, state.drafts, ::writeIndex)
            val e = prefs.edit()
            writeIndex(e)
            if (sync) {
                return@withPreferenceWriter e.commit()
            }
            e.apply()
            return@withPreferenceWriter true
        }
    }

    fun quarantineForkSession(s: SessionState) {
        val wasQuarantined = s.forkQuarantined
        s.applyQuarantinedWritePolicy()
        if (!wasQuarantined) persist(sync = true)
    }

    // Before a SID is assigned this table may contain the only copy of each original message.
    fun loadDrafts(): List<PendingDraft> = readDraftTableWithout(prefs, "")

    /**
     * 草稿落盘（P2-8/P1-8）：createSession 还没有 sid 时 persist() 写不进任何会话条目，
     * 所以这条窗口单独用一个槽位，且用 commit() 同步落盘 —— 紧接着就是网络请求，
     * apply() 的异步窗口正好覆盖“请求发出后立刻被杀”的情形。
     * [slot] 唯一定位本次发送（用幂等键）或本会话的第二次输入（"s:<key>"），
     * clear 只清自己的槽位。
     */
    fun persistDraft(
        slot: String,
        text: String,
        key: String,
        native: Boolean = false,
        attachments: List<ComposerAttachment> = emptyList(),
        profile: String? = null,
        phonePrompt: String = "",
        phonePromptFingerprint: String? = null,
        phonePromptFirst: Boolean = false,
        fromQueue: Boolean = false,
        locationUse: PhoneLocationPrecision? = null,
        firstTurn: FirstTurnModel? = null,
        separateDraft: Boolean = false,
        editComposer: ((SharedPreferences.Editor) -> Unit)? = null,
    ): Boolean {
        return prefs.withPreferenceWriter {
            val table =
                draftTablePut(
                    loadDrafts(),
                    PendingDraft(
                        text,
                        key,
                        System.currentTimeMillis(),
                        slot,
                        native,
                        attachments,
                        profile,
                        phonePrompt,
                        phonePromptFingerprint,
                        phonePromptFirst,
                        fromQueue,
                        locationUse,
                        firstTurn,
                        separateDraft,
                    ),
                )
            val editor = prefs.edit().putString(KEY_DRAFT, encodeDraftTable(table).toString())
            editComposer?.invoke(editor)
            return@withPreferenceWriter editor.commit()
        }
    }

    fun clearDraft(slot: String) =
        prefs.withPreferenceWriter {
            val next = draftTableRemove(loadDrafts(), slot)
            if (next.isEmpty()) {
                clearDraftBlocking(prefs)
            } else {
                writeDraftBlocking(prefs, encodeDraftTable(next).toString())
            }
        }

    /**
     * 只清“该槽位存的确实是这条文本”的槽位（P2）：建会话窗口里 B 的文本写进 s:<key> 后，
     * A 被采纳/发送成功不能把 B 的唯一持久副本删掉。
     */
    fun clearDraftIfText(
        slot: String,
        text: String,
    ) = prefs.withPreferenceWriter {
        val draft = loadDrafts().firstOrNull { it.slot == slot }
        if (draftSlotHoldsText(draft, text)) clearDraft(slot)
    }

    // ------------------------------------------------------------ 基础动作

    fun lockWorkspace() {
        if (!state.logged) return
        saveReadingPositionNow(state.current)
        state.lockAccount()
        wave2.clearForAccountBoundary(ctx.cacheDir)
        sprint.clearAll()
        profiles.close()
        groups.close()
        requestedResult = null
        activity.assistDraft = null
    }

    val lockCurrentWorkspace by rememberUpdatedState(::lockWorkspace)
    DisposableEffect(dashboardAccount) {
        val detach = dashboardAccount?.attachView { lockCurrentWorkspace() }
        onDispose { detach?.invoke() }
    }
    DisposableEffect(wave2, activity) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP ||
                    event == Lifecycle.Event.ON_PAUSE &&
                    (wave2.voiceState is VoiceDictationState.Recording || wave2.voiceState is VoiceDictationState.Transcribing)
                ) {
                    wave2.resetVoiceForSessionSwitch()
                }
            }
        activity.lifecycle.addObserver(observer)
        onDispose {
            activity.lifecycle.removeObserver(observer)
            wave2.clearForAccountBoundary(ctx.cacheDir)
        }
    }

    fun leaveWorkspace(then: () -> Unit) {
        if (!state.logged) return
        lockWorkspace()
        then()
    }

    var serverNotice by remember(api) { mutableStateOf<String?>(null) }
    val savedLogins =
        rememberServerLogins(
            activity.dashboard,
            api.origin.toString(),
            state.authGeneration,
            visible = workspace is HermesWorkspace.Settings || showGroupManage,
        )
    var pendingSwitch by remember(api) { mutableStateOf<SavedServerSwitch?>(null) }

    fun switchDashboard(target: DashboardServer) {
        val dashboard = activity.dashboard
        if (!state.logged || dashboard.switching != null || dashboard.selected == target) return
        val generation = state.authGeneration
        val revision = dashboard.credentialRevision
        val request = SavedServerSwitch(target, dashboard::savedServerCredentialUserId)
        pendingSwitch = request
        scope.launch {
            val signedIn =
                request.signedInIfCurrent {
                    pendingSwitch === request &&
                        state.logged &&
                        generation == state.authGeneration &&
                        revision == dashboard.credentialRevision &&
                        dashboard.account?.api === api &&
                        target in dashboard.servers &&
                        dashboard.switching == null
                } ?: return@launch
            pendingSwitch = null
            serverNotice = null
            if (!signedIn) {
                workspace =
                    HermesWorkspace.Settings(
                        nextProfile ?: primaryBot,
                        initialSection = ConsolidatedSettingsSection.SERVER_ACCOUNT,
                        serverToLogin = target.originKey,
                    )
                return@launch
            }
            val failure = dashboard.switchTo(target)
            if (state.logged && generation == state.authGeneration && failure != null) {
                serverNotice = failure
                state.hint = failure
            }
        }
    }

    fun selectSavedServer(key: String) {
        pendingSwitch = null
        if (key == phoneOrigin.toString()) {
            activity.dashboard.showPhone()
            return
        }
        val target = activity.dashboard.servers.firstOrNull { it.originKey == key }
        if (target != null && target.origin != api.origin) switchDashboard(target)
    }

    fun endSession(
        genAtRequest: Int,
        message: String?,
    ) {
        if (shouldHandle401(genAtRequest, state.authGeneration, state.logged)) leaveWorkspace { onSignOut(message) }
    }

    fun handle401(genAtRequest: Int = state.authGeneration) {
        endSession(genAtRequest, LOGIN_EXPIRED_MESSAGE)
    }

    fun creationModels(owner: String): BotCreationCatalog {
        val auth = state.authGeneration
        return BotCreationCatalog(
            snapshot = sprint.modelCatalogFor(owner),
            loading = sprint.modelCatalogLoading[owner] == true,
            failed = sprint.modelCatalogErrors[owner] != null,
            watch = sprint.modelCatalogWatch(owner, auth, wave2.hermesFeatures(api), ::handle401),
        ) {
            if (state.logged && state.authGeneration == auth && profiles.directoryVerified && profiles.directory?.defaultProfile == owner) {
                sprint.loadModelCatalog(owner, auth, force = true, onUnauthorized = ::handle401)
            }
        }
    }

    LaunchedEffect(wave2, state.logged, state.authGeneration) {
        if (!state.logged) return@LaunchedEffect
        val gen = state.authGeneration
        ListeningVoiceSettings.switchAccount(ctx, accountKey)
        wave2.configureListeningServerTts(gen, ::handle401)
    }

    fun refreshCapabilities(
        targetProfile: String?,
        includeDetails: Boolean,
        manual: Boolean = false,
        skillsChanged: Boolean = false,
        includeMemory: Boolean = true,
    ) {
        val profile = targetProfile ?: primaryBot ?: return
        val auth = state.authGeneration
        val gatewayAuth = api.nativeGateway.authenticationGeneration
        val grant = profiles.avatarGrant(profile) ?: return

        fun allowed() =
            state.logged &&
                state.authGeneration == auth &&
                !profiles.loginExpired &&
                api.nativeGateway.authenticationGeneration == gatewayAuth &&
                profiles.directoryVerified &&
                canDisplayProfile(profile) &&
                profiles.avatarGrant(profile) == grant
        if (!allowed()) return

        val connection = api.nativeGateway.activeChatConnections.value[profile]
        val changed =
            !skillsChanged &&
                capabilityReads.changedRoute(
                    profile,
                    RuntimeRoute(grant, networkRevision, connection ?: 0L),
                )
        if (changed) sprint.invalidateModelSource(profile)
        if (changed || manual) archives.reconnected(profile)
        if (changed && api.phone == null) {
            activity.dashboard.servers
                .firstOrNull { it.origin == api.origin }
                ?.let { wave2.reconnectServer(it, auth) }
        }

        fun failure(
            part: CapabilityPart,
            previous: ProfileCapabilitySnapshot,
            error: Exception,
        ): ProfileCapabilitySnapshot {
            if ((error as? ApiException)?.httpCode == 401 || profiles.loginExpired) handle401(auth)
            val transient =
                retryableNativeFailure(error) ||
                    error is java.io.IOException ||
                    error is ApiException &&
                    (error.httpCode in 500..599 || error.httpCode in setOf(408, 429))
            val keep = transient && !error.isBotPermissionDenied()
            val message =
                when {
                    error.isBotPermissionDenied() -> "没有查看权限"
                    error is ApiException && error.httpCode in setOf(404, 405) -> "此服务器暂不支持"
                    error is NativeGatewayRpcException && error.code == -32601 -> "此服务器暂不支持"
                    else -> "暂时无法查看"
                }
            return when (part) {
                CapabilityPart.Runtime ->
                    previous.copy(
                        runtimeSummary = previous.runtimeSummary.takeIf { keep },
                        runtimeLoading = false,
                        runtimeError = message,
                        runtimeIssue = error.controlIssue(),
                    )
                CapabilityPart.Skills ->
                    previous.copy(
                        skills = previous.skills.takeIf { keep },
                        skillsLoading = false,
                        skillsError = message.takeUnless { keep && previous.skills != null },
                    )
                CapabilityPart.Mcp ->
                    previous.copy(
                        mcpServers = previous.mcpServers.takeIf { keep },
                        mcpLoading = false,
                        mcpError = message.takeUnless { keep && previous.mcpServers != null },
                    )
                CapabilityPart.Memory ->
                    previous.copy(
                        memorySummary = previous.memorySummary.takeIf { keep },
                        memoryLoading = false,
                        memoryError = message.takeUnless { keep && previous.memorySummary != null },
                    )
            }
        }

        if (!skillsChanged) {
            capabilityReads.read(
                profile,
                CapabilityPart.Runtime,
                manual || changed,
                replaced = changed,
                allowed = { allowed() && api.nativeGateway.activeChatConnections.value[profile] == connection },
                start = { it.copy(runtimeLoading = true, runtimeError = null, runtimeIssue = ControlIssue.Checking) },
                request = { current ->
                    api.nativeGateway.forSession(profile).describeRuntime(gatewayAuth) { contract ->
                        if (current()) {
                            chatContracts[profile] = contract
                            if (contract != NativeChatContract.SessionAuthority) {
                                sprint.clearPrivateAuthorityCachesForProfile(profile)
                            }
                        }
                    }
                },
                accept = { prev, summary ->
                    prev.copy(
                        runtimeSummary = summary.takeIf { it.hasContent },
                        runtimeLoading = false,
                        runtimeError = null,
                        runtimeIssue = null,
                    )
                },
                fail = { prev, error -> failure(CapabilityPart.Runtime, prev, error) },
            )
        }
        if (!includeDetails) return
        capabilityReads.read(
            profile,
            CapabilityPart.Skills,
            manual,
            replaced = skillsChanged,
            allowed = ::allowed,
            start = { it.copy(skillsLoading = true, skillsError = null) },
            request = { api.capabilities.skills(profile) },
            accept = { prev, items -> prev.copy(skills = items, skillsLoading = false, skillsError = null) },
            fail = { prev, error -> failure(CapabilityPart.Skills, prev, error) },
        )
        if (skillsChanged) return
        if (api.phone == null || profile != "default") {
            capabilityReads.read(
                profile,
                CapabilityPart.Mcp,
                manual,
                allowed = ::allowed,
                start = { it.copy(mcpLoading = true, mcpError = null) },
                request = {
                    val existing = if (manual || profiles.errors[profile] != null) null else profiles.details[profile]?.readMcpServers()
                    existing ?: profiles.reload(profile).readMcpServers()
                },
                accept = { prev, items ->
                    prev.copy(
                        mcpServers = items,
                        mcpLoading = false,
                        mcpError = if (items == null) "此服务器暂不支持" else null,
                    )
                },
                fail = { prev, error -> failure(CapabilityPart.Mcp, prev, error) },
            )
        }
        if (!includeMemory) return
        capabilityReads.read(
            profile,
            CapabilityPart.Memory,
            manual,
            allowed = ::allowed,
            start = { it.copy(memoryLoading = true, memoryError = null) },
            request = { api.capabilities.memorySummary(profile) },
            accept = { prev, summary -> prev.copy(memorySummary = summary, memoryLoading = false, memoryError = null) },
            fail = { prev, error -> failure(CapabilityPart.Memory, prev, error) },
        )
    }

    fun evictUnavailableSessionArtifacts(sid: String) {
        val archived = currentArchivedEntries()
        val combinedEntries = state.directory.sessions() + archived
        val forkChildKeys = currentForkChildKeys()
        val forkParents = currentForkParentMap()
        sid.sessionProfile()?.let { archives.forget(it, sid.rawSessionId()) }
        personalAccess.resolved(sid)
        organization.forget(sid, forkChildKeys)
        templates.forget(sid)
        ListeningQueue.forgetSession(accountKey, sid)
        workgroupStore.forgetReviewSession(sid, workspaces)
        resultInbox.forget { it.belongsToSession(sid) }
        purgeUnavailableReadingPositions(readingPositions, state.sessions.values, sid, state.directory, forkChildKeys, archived)
        val matchedSessions = state.sessions.values.filter { it.matchesSessionKey(sid) }
        val owners = listOfNotNull(sid.sessionProfile()) + matchedSessions.mapNotNull { it.botProfile }
        owners.distinct().forEach { owner ->
            val ids =
                buildSet {
                    add(sid.rawSessionId())
                    addAll(sessionAliases(owner, sid.rawSessionId()))
                    matchedSessions.filter { it.botProfile == owner }.forEach { row ->
                        if (!row.crossesForkBoundary(forkChildKeys, combinedEntries, forkParents)) {
                            row.sessionId?.let { add(it.rawSessionId()) }
                            row.storedSessionId?.let { add(it.rawSessionId()) }
                            row.confirmedRealSid?.let { add(it.rawSessionId()) }
                        }
                    }
                }
            wave2.libraryIndex.removeSessions(owner, ids)
            parity.artifactTracker.removeSessions(api.origin.toString(), owner, ids)
        }
        wave2.refreshLibraryArtifacts()
        matchedSessions.forEach { matched ->
            if (matched.crossesForkBoundary(forkChildKeys, combinedEntries, forkParents)) {
                matched.applyQuarantinedWritePolicy()
            }
            matched.clearUnavailableHistory()
        }
        val matchedLocalKeys = matchedSessions.map { it.key }
        sprint.markPhysicalSessionDenied(sid)
        sprint.evictParentSession(sid, matchedLocalKeys)
        clearSearchMatchesForKeys(setOf(sid), matchedLocalKeys.toSet())
        if (matchedSessions.isNotEmpty()) {
            persist(sync = true)
        }
    }

    val latestOnSessionUnavailable by rememberUpdatedState<(String) -> Unit>(::evictUnavailableSessionArtifacts)
    val latestOnSessionAvailable by rememberUpdatedState<(String) -> Unit> { sid ->
        personalAccess.resolved(sid)
        ListeningQueue.confirmSession(accountKey, sid)
        workgroupStore.confirmReviewSession(sid)
        sprint.confirmPhysicalSessionAvailable(sid)
    }
    val activeProfiles = remember(api, profiles, state.authGeneration, wave2.libraryIndex) { mutableStateMapOf<String?, Boolean>() }
    val directoryRouter =
        remember(state, sprint, activeProfiles, state.authGeneration) {
            DirectorySessionRouter(
                state = state,
                archivedEntries = { sprint.archivedEntries.values.flatten() },
                forkLinks = { state.knownForkLinks },
                routinesSnapshots = { sprint.routinesSnapshots },
                isProfileActive = { activeProfiles[it] == true },
                canListSessions = ::canListSessions,
                isSessionDenied = ::isSessionDenied,
                isPhysicalDenied = { profile, id -> sprint.isPhysicalSessionDenied(profile, id) },
                onForkQuarantined = { persist(sync = true) },
            )
        }
    val archivedSnapshot = sprint.archivedEntries.values.toList()
    LaunchedEffect(directoryRouter, state.directory, forkLinks, archivedSnapshot) {
        directoryRouter.syncDirectoryWritePolicies(state.directory.sessions())
    }
    val artifactReconciler =
        remember(wave2.libraryIndex, wave2.confirmedDeliveries) {
            SessionArtifactReconciler(wave2.libraryIndex, wave2.confirmedDeliveries)
        }
    val historyRef =
        remember(api, profiles, state.authGeneration, wave2.libraryIndex) {
            arrayOfNulls<SessionHistoryLoader>(1)
        }
    val observationCoordinator =
        remember(sprint, state.authGeneration) {
            SessionObservationCoordinator(
                readStoredReceipt = { profile, sid, admissionId, current ->
                    sprint.readStoredReceipt(profile, sid, admissionId, current, manual = false)
                },
                onClearedStaleObserved = { target, refresh ->
                    persist()
                    if (refresh) historyRef[0]?.requestSessionHistory(target, force = true)
                },
                onTerminalObserved = { _, _, _ -> },
                onUnauthorized = ::handle401,
            )
        }
    val historySearch = remember(localSearch) { localSearch.asHistorySearch() }
    val historyLoader =
        remember(api, profiles, state.authGeneration, wave2.libraryIndex) {
            SessionHistoryLoader(
                api = api,
                state = state,
                scope = scope,
                authGeneration = state.authGeneration,
                localSearch = historySearch,
                canDisplayProfile = ::canDisplayProfile,
                onUnauthorized = ::handle401,
                onSessionUnavailable = { sid -> latestOnSessionUnavailable(sid) },
                onSessionAvailable = { sid -> latestOnSessionAvailable(sid) },
                onVerifiedRows = resultInbox::reconcileHistory,
                onAfterHistorySync = { synced ->
                    val bot = synced.botProfile
                    val index = directoryRouter.identityIndex()
                    val forkChildKeys = index.forkChildKeys
                    val entry = index.findDirectoryEntry(synced)
                    val activity =
                        entry?.activityIn(state.directory.activities, forkChildKeys)
                            ?: index.sessionActivity(synced, state.directory.activities)
                    val cleared =
                        observationCoordinator.reconcileAfterHistorySync(
                            session = synced,
                            profileActiveKnown = activeProfiles[bot] == true,
                            activity = activity,
                            entry = entry,
                        )
                    if (cleared) {
                        persist()
                    }
                },
                readGrant = profiles::avatarGrant,
                sourceOwner = wave2.libraryIndex::sourceOwner,
                archivedEntries = ::currentArchivedEntries,
                onAuthoritativeEmptyHistory = { emptySession ->
                    val emptyKeys = emptySession.knownSessionKeys()
                    if (emptyKeys.isNotEmpty()) {
                        localSearch.updateIndex(state.appScope) {
                            for (storedId in emptyKeys) {
                                clearConfirmedMessages(storedId)
                            }
                        }
                    }
                    clearSearchMatchesForKeys(emptyKeys, setOf(emptySession.key))
                },
            )
        }
    historyRef[0] = historyLoader
    revokedHistoryRef[0] = historyLoader
    historyLoader.update(historySearch, ::canDisplayProfile, ::handle401)

    fun evictUnavailablePhysicalSession(sid: String) {
        val forkChildKeys = currentForkChildKeys()
        val forkParents = currentForkParentMap()
        val unavailableKeys =
            collectUnavailableSessionKeys(
                state.sessions.values,
                state.directory,
                sid,
                forkChildKeys,
                currentArchivedEntries(),
                forkParents,
            )
        historyLoader.invalidateSessionReads(unavailableKeys)
        if (unavailableKeys.isNotEmpty()) {
            localSearch.updateIndex(state.appScope) {
                for (key in unavailableKeys) {
                    forget(key)
                }
            }
            for (key in unavailableKeys) {
                evictUnavailableSessionArtifacts(key)
            }
        }
    }

    suspend fun refreshSessionDirectory(request: DirectoryRead): Boolean {
        val auth = state.authGeneration
        val archiveSnapshot = archives.notices
        if (!state.logged) return false
        val roster = profiles.directory?.takeIf { profiles.directoryVerified } ?: return false
        val includeExternal = includeExternalChannels
        val forkChildKeys = currentForkChildKeys(forkLinks)
        val requestedAt = System.currentTimeMillis()
        state.directory = state.directory.copy(loading = true)
        try {
            val previous = state.directory.sessions() + sprint.archivedEntries.values.flatten()
            val byProfile = previous.groupBy { it.sessionId.sessionProfile() }
            val pages = mutableMapOf<String, DirectoryResponse>()
            val deleted = mutableMapOf<String, MutableSet<String>>()
            val grants =
                buildMap(roster.profiles.size) {
                    for (profile in roster.profiles) {
                        val grant = profiles.avatarGrant(profile) ?: return false
                        put(profile, grant)
                    }
                }

            fun validRead() =
                auth == state.authGeneration &&
                    state.logged &&
                    profiles.directoryVerified &&
                    !profiles.directoryDenied &&
                    !profiles.loginExpired &&
                    profiles.directory?.profiles == roster.profiles &&
                    includeExternalChannels == includeExternal

            fun preview(
                owner: String,
                window: List<DirectorySession>,
            ) {
                if (window.isEmpty() ||
                    !validRead() ||
                    !request.current(owner) ||
                    !profiles.directoryVerified ||
                    profiles.avatarGrant(owner) != grants[owner] ||
                    sprint.isDirectoryDenied(owner)
                ) {
                    return
                }
                val current = state.directory
                val (same, others) = current.sessions().partition { it.sessionId.sessionProfile() == owner }
                val previewForkKeys =
                    forkChildKeys +
                        sessionForkChildKeys(
                            (same + sprint.archivedEntries[owner].orEmpty() + window).asSequence(),
                            forkLinks,
                        )
                val merged = mergeHistoryPreview(same + sprint.archivedEntries[owner].orEmpty(), window, previewForkKeys)
                val (archived, active) = merged.partition { it.archived }
                sprint.archivedEntries[owner] = archived
                state.directory = current.copy(stored = (others + active).sortedWith(mostRecentDirectorySession), error = null)
                directoryRouter.syncDirectoryWritePolicies(state.directory.sessions())
            }

            val aggregate = if (request.all) api.profileHistory(grants.keys, includeExternal, ::preview, forkChildKeys) else null
            currentCoroutineContext().ensureActive()
            if (!validRead()) return false
            for (profile in roster.profiles) {
                val change = request.forProfile(profile) ?: continue
                val needsHistory = sprint.isDirectoryDenied(profile) || profile in state.directory.failedProfiles
                val read = if (needsHistory) change.copy(full = true) else change
                if (!request.current(profile)) continue
                val prior = byProfile[profile].orEmpty()
                val page =
                    aggregate?.get(profile)
                        ?: api.refreshHistoryDirectory(profile, read, prior, includeExternal, { preview(profile, it) }, forkChildKeys)
                currentCoroutineContext().ensureActive()
                if (!validRead() || !profiles.directoryVerified || profiles.avatarGrant(profile) != grants[profile]) return false
                if (aggregate == null && page.error() == null) preview(profile, page.page.getOrThrow())
                val error = page.error()
                if (error is ApiException && error.httpCode == 401) throw error
                pages[profile] = page
                if (error != null || page.missingStore) continue
                for (id in read.deleted) {
                    val key = profileSessionKey(profile, id)
                    if (prior.none { it.storedSessionId == key } || page.page.getOrThrow().any { key in it.allKnownKeys() }) continue
                    if (!request.current(profile)) break
                    val verification = api.getSession(id, profile)
                    val denied = verification.exceptionOrNull()
                    if (denied is ApiException && denied.httpCode == 401) throw denied
                    if (verification.isSuccess && verification.getOrNull() == null) {
                        deleted.getOrPut(profile) { mutableSetOf() } += key
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (!validRead()) return false
            val directory = state.directory
            val rows = mutableListOf<DirectorySession>()
            val failures = directory.failedProfiles.intersect(roster.profiles.toSet()).toMutableSet()
            var applied = false
            for (profile in roster.profiles) {
                val page =
                    pages[profile]?.takeIf {
                        request.current(profile) && profiles.directoryVerified && profiles.avatarGrant(profile) == grants[profile]
                    }
                val error = page?.error()
                val absent = page?.missingStore == true && (!byProfile[profile].isNullOrEmpty() || sprint.isDirectoryDenied(profile))
                if (page == null || error != null || absent) {
                    if (error != null || absent) failures += profile
                    if (error is ApiException && error.httpCode == 403) {
                        sprint.setDirectoryDenied(profile, true)
                        archives.forget(profile)
                        resultInbox.invalidateDeniedNotifications()
                        sprint.archivedEntries.remove(profile)
                        applied = true
                    } else {
                        rows += directory.sessions().filter { it.sessionId.sessionProfile() == profile }
                    }
                    continue
                }
                applied = true
                failures -= profile
                sprint.setDirectoryDenied(profile, false)
                val (archived, active) = page.page.getOrThrow().partition { it.archived }
                request.forProfile(profile)?.let { read ->
                    archives.reconcile(
                        profile,
                        archiveSnapshot,
                        page.page.getOrThrow().filter {
                            read.full || it.storedSessionId.rawSessionId() in read.changed
                        },
                    )
                }
                sprint.archivedEntries[profile] = archived
                rows += active
                deleted[profile]?.forEach(::evictUnavailablePhysicalSession)
            }
            val complete = failures.isEmpty()
            if (!applied && complete) return true
            val entries = rows.sortedByDescending { it.lastActiveAt }
            val problem = if (!complete && entries.isEmpty()) "暂时无法读取历史会话" else null
            state.directory =
                directory.copy(
                    stored = entries,
                    error = problem,
                    failedProfiles = failures,
                    checkedThrough = if (complete) requestedAt else directory.checkedThrough,
                )
            val snapshot = entries + roster.profiles.flatMap { sprint.archivedEntries[it].orEmpty() }
            directoryRouter.syncDirectoryWritePolicies(snapshot)
            if (applied) {
                localSearch.updateIndex(state.appScope) { recordDirectory(snapshot, snapshot = complete) }
            }
            return complete
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (auth != state.authGeneration) return false
            if (error is ApiException && error.httpCode == 401) {
                handle401(auth)
            } else if (state.directory.manualRefreshing || !state.directory.hasResult) {
                if (state.directory.sessions().isEmpty()) state.directory = state.directory.copy(error = "暂时无法读取历史会话")
            }
            return false
        } finally {
            if (auth == state.authGeneration) state.directory = state.directory.copy(loading = false)
        }
    }

    val latestDirectoryLoad by rememberUpdatedState<suspend (DirectoryRead) -> Boolean>(::refreshSessionDirectory)
    val directoryPolling =
        remember(api, state.authGeneration, verifiedRoutes, includeExternalChannels) {
            val auth = state.authGeneration
            DirectoryPolling(SystemClock::elapsedRealtime, { latestDirectoryLoad(it) }) { manualRefresh ->
                if (auth == state.authGeneration) {
                    state.directory = state.directory.copy(manualRefreshing = manualRefresh)
                }
            }
        }

    val referenceAuth = state.authGeneration
    val referenceAccess =
        remember(api, profiles, state, referenceAuth, sprint, taskAccess) {
            ReferenceAccess(
                api,
                taskAccess,
                directory = { target ->
                    if (!state.logged ||
                        referenceAuth != state.authGeneration ||
                        !canChat(target.profile) ||
                        !canListSessions(target.profile)
                    ) {
                        emptyList()
                    } else {
                        state.directory.sessions().filter { row ->
                            row.storedSessionId.sessionProfile() == target.profile &&
                                row.allKnownKeys().none { sprint.isPhysicalSessionDenied(target.profile, it.rawSessionId()) }
                        }
                    }
                },
            )
        }
    val transcripts = historyLoader.transcripts
    DisposableEffect(transcripts) { onDispose { transcripts.clear() } }
    var visibleSessions by remember(transcripts) { mutableStateOf(emptyList<DirectorySession>()) }

    val foregroundReplies =
        remember(accountKey, state, state.authGeneration, scope, ctx) {
            ForegroundVoiceReplies(accountKey, scope) { generation, owner, item ->
                ListeningQueue.playBriefly(ctx, accountKey, generation, owner, item)
            }
        }

    /** 原生回合完成后保留实际流式思考和子代理；未决审批随回合失效。 */
    fun commitTurn(
        s: SessionState,
        turn: LiveTurn,
    ) {
        if (s.live !== turn) return
        s.live = null
        s.approvalBusy = null
        if (s.previewUnavailable ||
            !canDisplayProfile(s.botProfile) ||
            sprint.isPhysicalSessionDenied(s.botProfile, s.sessionId) ||
            sprint.isPhysicalSessionDenied(s.botProfile, s.storedSessionId)
        ) {
            return
        }
        val recorded = turn.historyParts()
        val native = turn.native
        val verified = turn.artifactSource?.verified(s, taskAccess, wave2.libraryIndex)
        if (verified != null && native?.confirmedInputRow != null) {
            native.userMessage = native.userMessage?.let(verified)
        }
        val notice = native?.delegationNoticeMessage(turn.startedAt)
        s.messages = s.messages.withDelegationNotice(notice)
        val user = native?.userMessage
        val userRow = native?.confirmedInputRow
        val admission = native?.admissionId?.ifBlank { null }
        if (native != null) s.messages = s.messages.commitInput(native)
        val replayed = s.messages.runningTools(native, recorded.filterIsInstance<Part.Tool>())
        s.messages = s.messages.settleRunningTools(replayed)
        val parts = if (replayed.isEmpty()) recorded else recorded.filterNot { it is Part.Tool && it.callId in replayed }
        val searchEntry =
            s.searchEntry(state.directory)?.takeIf { canDisplayProfile(s.botProfile) && !isSessionDenied(s) }
        val expectedSearchEpoch =
            searchEntry?.let { entry ->
                if (turn.searchInvalidationStoredId == entry.storedSessionId) {
                    turn.searchInvalidationEpoch
                } else {
                    localSearch.sessionInvalidationEpoch(entry.storedSessionId)
                }
            }
        val expectedLocalSupersedeEpoch =
            searchEntry?.let { entry ->
                if (turn.searchInvalidationStoredId == entry.storedSessionId) {
                    turn.searchLocalSupersedeEpoch
                } else {
                    localSearch.sessionLocalSupersedeEpoch(entry.storedSessionId)
                }
            }
        val acceptedUser = user?.takeIf { userRow != null || admission != null }?.copy(serverId = userRow, nativeAdmissionId = admission)
        if (parts.isEmpty()) {
            if (searchEntry != null && (acceptedUser != null || notice != null)) {
                localSearch.updateIndex(state.appScope) {
                    recordLocal(
                        searchEntry,
                        listOfNotNull(acceptedUser, notice),
                        expectedInvalidationEpoch = expectedSearchEpoch,
                        expectedLocalSupersedeEpoch = expectedLocalSupersedeEpoch,
                    )
                }
            }
            return
        }
        // sentAt 记回合开始时刻：刷新/冷启动合并时用来判断本地副本是否已被服务端收录（P2-10）
        val row = native?.completion?.assistantRowId
        val message =
            ChatMsg(
                "assistant",
                parts,
                serverId = row,
                sentAt = turn.startedAt,
                nativeAdmissionId = native?.admissionId?.ifBlank { null },
                completedReply = turn.endedStatus == "completed",
                nativeFailure = turn.failureHistory(),
            ).let { verified?.invoke(it) ?: it }
        s.messages = s.messages.commitAssistant(message)
        foregroundReplies.committed(s, turn, message)
        wave2.commitMoaProgressForRow(s.key, row)
        val indexedProfile = s.botProfile
        val indexedSid = s.historySessionId ?: s.sessionId
        if (!indexedProfile.isNullOrBlank() && !indexedSid.isNullOrBlank()) {
            wave2.indexSessionMessages(
                indexedProfile,
                indexedSid,
                s.displayTitle,
                listOf(message),
                parity.receiveVerifiedTools(api, taskAccess, s, wave2.libraryIndex, live = true),
            )
            val target = taskAccess.locate(s)
            scope.launch {
                parity.observeArtifacts(api, taskAccess, target, s, listOf(message), wave2.libraryIndex, live = true)
            }
        }
        if (searchEntry != null) {
            localSearch.updateIndex(state.appScope) {
                recordLocal(
                    searchEntry,
                    listOfNotNull(acceptedUser, notice, message),
                    expectedInvalidationEpoch = expectedSearchEpoch,
                    expectedLocalSupersedeEpoch = expectedLocalSupersedeEpoch,
                )
            }
        }
    }

    /** 服务器标题：拿到非空且不同才替换（§用户需求 2） */
    fun fetchTitle(s: SessionState) {
        val profile = s.botProfile ?: return
        val sid = s.historySessionId ?: return
        val retained = api.captureTitleAccess(profile, profiles)
        val titleRevision = s.confirmedTitleRevision
        val access = s.accessRevision
        val login = state.authGeneration
        scope.launch {
            if (!retained() || !canDisplayProfile(profile)) return@launch
            val t = withContext(Dispatchers.IO) { api.getSessionTitle(sid, profile) }
            if (state.logged &&
                state.authGeneration == login &&
                retained() &&
                canDisplayProfile(profile) &&
                state.sessions[s.key] === s &&
                s.botProfile == profile &&
                s.accessRevision == access &&
                s.confirmedTitleRevision == titleRevision &&
                s.historySessionId == sid &&
                !isSessionDenied(s) &&
                !t.isNullOrBlank() &&
                t != s.title
            ) {
                s.title = t
                s.searchEntry(state.directory)?.copy(title = t)?.let { entry ->
                    localSearch.updateIndex(state.appScope) { recordDirectory(listOf(entry)) }
                }
                persist()
            }
        }
    }

    fun captureSubagents(
        s: SessionState,
        turn: LiveTurn,
        completion: NativeCompletion? = null,
    ): NativeSubagentCursor? {
        val native = turn.native ?: return null
        val admission = native.admissionId.takeIf { it.isNotBlank() } ?: return null
        if (native.epoch.isBlank()) return null
        completion?.let { turn.seedDispatchedSubagents(it.delegated, completedReply = it.status == "completed") }
        val previous = s.retainedSubagents.find { it.admissionId == admission }
        val cursor =
            if (completion == null) {
                NativeSubagentCursor(native.epoch, native.sequence)
            } else {
                // Parent replay may have jumped to the attach watermark. Resume tracking from the last
                // child observation, so a still-replayable child completion can be recovered independently.
                previous?.cursor ?: s.nativePending?.takeIf { it.epoch.isNotBlank() }?.let {
                    NativeSubagentCursor(it.epoch, it.firstSequence)
                } ?: NativeSubagentCursor(native.epoch, native.sequence)
            }
        if (completion == null &&
            previous != null &&
            previous.cursor.epoch == cursor.epoch &&
            previous.cursor.sequence > cursor.sequence
        ) {
            return null
        }
        val cards =
            mergeSubagentCards(
                previous?.cards.orEmpty(),
                turn.parts.filterIsInstance<Part.Subagent>().filter { it.hasTrackingIdentity() },
            )
        if (cards.isEmpty()) return null
        val record =
            RetainedSubagentTurn(
                admission,
                native.generation ?: previous?.executionGeneration,
                previous?.startedAt ?: turn.startedAt,
                cursor,
                cards,
                parentFinished = completion != null,
                assistantRowId = completion?.assistantRowId,
                userRowId = completion?.userRowId,
            )
        s.retainedSubagents =
            if (previous == null) {
                s.retainedSubagents + record
            } else {
                s.retainedSubagents.map { if (it.admissionId == admission) record else it }
            }
        if (completion == null && needsSubagentSave(previous?.cards.orEmpty(), cards)) persist(sync = true)
        if (completion != null) turn.parts = overlaySubagentParts(turn.parts, cards)
        return cursor.takeIf { record.parentFinished && record.hasActiveCards() }
    }

    fun showSubagentUpdates(
        s: SessionState,
        records: List<RetainedSubagentTurn>,
    ) {
        s.retainedSubagents = records
        val live = s.live?.takeIf { it.finished } ?: return
        val record = records.find { it.admissionId == live.native?.admissionId } ?: return
        live.parts = overlaySubagentParts(live.parts, record.cards)
    }

    fun watchSubagents(
        s: SessionState,
        restart: Boolean = false,
    ) {
        if (s.placeholderSid || s.forkQuarantined || crossesForkBoundary(s)) return
        val sessionId = s.sessionId ?: return
        val target = s.botProfile ?: return
        if (!state.logged || !canChat(target) || s.retainedSubagents.watchTargets().isEmpty()) return
        if (!restart && s.subagentWatchJob?.isActive == true) return
        val cursor = s.subagentCursor ?: s.retainedSubagents.first { it.parentFinished && it.hasActiveCards() }.cursor
        val auth = state.authGeneration
        val parent = taskAccess.locate(s) ?: return
        s.subagentWatchJob?.cancel()
        s.subagentWatchStatus = NativeSubagentWatchStatus.Connecting
        s.confirmedSubagentTargets = null
        val watch =
            state.appScope.launch(start = CoroutineStart.LAZY) {
                val job = coroutineContext[Job]

                fun ownsSession() =
                    s.subagentWatchJob === job &&
                        state.sessions[s.key] === s &&
                        s.sessionId == sessionId &&
                        s.botProfile == target &&
                        taskAccess.resolve(parent) === s &&
                        state.authGeneration == auth &&
                        !s.previewUnavailable &&
                        canDisplayProfile(s.botProfile) &&
                        !sprint.isPhysicalSessionDenied(s.botProfile, sessionId)
                try {
                    api.nativeGateway.withProfile(target).followSubagents(
                        sessionId,
                        cursor,
                        tracked = { if (ownsSession()) s.retainedSubagents.watchTargets() else emptySet() },
                        mayRead = { method -> ownsSession() && taskAccess.canReachTarget(parent, method) },
                        onEvent = { event ->
                            if (ownsSession() && event.sessionId == sessionId) {
                                val previous = s.retainedSubagents
                                val updated = previous.updateChildEvent(event)
                                if (updated != previous) {
                                    s.confirmedSubagentTargets = s.confirmedSubagentTargets.orEmpty() + event.payload.nativeSubagentTarget()
                                    showSubagentUpdates(s, updated)
                                    if (needsSubagentSave(previous.flatMap { it.cards }, updated.flatMap { it.cards })) {
                                        s.subagentCursor = NativeSubagentCursor(event.epoch, event.seq)
                                        persist(sync = true)
                                    }
                                }
                            }
                        },
                        onCursor = { if (ownsSession()) s.subagentCursor = it },
                        onStatus = { status ->
                            if (ownsSession()) {
                                s.subagentWatchStatus = status
                                if (status == NativeSubagentWatchStatus.Unauthorized) handle401(auth)
                            }
                        },
                        onSnapshot = { snapshot ->
                            if (ownsSession() && snapshot.sessionId == sessionId) {
                                s.confirmedSubagentTargets = snapshot.subagents.map { it.nativeSubagentTarget() }.toSet()
                                val updated =
                                    s.retainedSubagents.updateChildRoster(
                                        rows = snapshot.subagents,
                                        outcomes = snapshot.outcomes,
                                        delegations = snapshot.delegations,
                                    )
                                if (updated != s.retainedSubagents) {
                                    showSubagentUpdates(s, updated)
                                    persist()
                                }
                            }
                        },
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    if (ownsSession()) s.subagentWatchStatus = NativeSubagentWatchStatus.AwaitingConfirmation
                } finally {
                    if (s.subagentWatchJob === job) s.subagentWatchJob = null
                }
            }
        s.subagentWatchJob = watch
        watch.start()
    }

    fun finishNative(
        s: SessionState,
        turn: LiveTurn,
        result: NativeCompletion,
        refusal: Exception? = null,
        inspectedOnly: Boolean = false,
    ) {
        val native = turn.native ?: return
        if (s.live !== turn || turn.finished) return
        if (s.previewUnavailable ||
            !canDisplayProfile(s.botProfile) ||
            sprint.isPhysicalSessionDenied(s.botProfile, s.sessionId) ||
            sprint.isPhysicalSessionDenied(s.botProfile, s.storedSessionId)
        ) {
            s.live = null
            s.approvalBusy = null
            s.observedNative = null
            return
        }
        s.endStop(turn)
        native.completion = result
        if (native.confirmedInputRow != null) s.reconcileLiveInput()
        val referenceRow = result.userRowId
        val reads = native.referenceReads
        if (referenceRow != null && reads != null && native.admissionId.isNotBlank()) {
            s.sentReferences[referenceRow] = SentReferences(s.pendingText, reads)
        }
        native.notice = null
        native.recoveryAction = null
        val childCursor = captureSubagents(s, turn, result)
        if (childCursor != null) s.subagentCursor = rewindSubagentCursor(s.subagentCursor, childCursor)
        if (native.admissionId.isNotBlank()) {
            s.messages = s.messages.advanceNativeFailures(native.admissionId, native.generation, result.userRowId ?: result.assistantRowId)
        }
        turn.sealReasoning(System.currentTimeMillis())
        val originalFiles = s.nativePending?.attachments.orEmpty()
        val checkpoint = s.nativePending
        val stored = s.historySessionId
        val uploadSession = s.sessionId
        val profile = s.botProfile
        if (checkpoint != null &&
            referenceRow != null &&
            stored != null &&
            uploadSession != null &&
            profile != null &&
            originalFiles.any { it.isImage } &&
            native.admissionId.isNotBlank() &&
            native.admissionId == checkpoint.admissionId
        ) {
            // Losing a display-only receipt must never make a completed prompt eligible for resubmission.
            try {
                api.sentPhotos()?.remember(profile, stored, uploadSession, referenceRow, checkpoint, s.pendingText)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Best-effort startup download recovery.
            }
        }
        if (originalFiles.isNotEmpty() && result.status == "completed" && (s.botProfile == null || s.botProfile == primaryBot)) {
            val reply = ChatMsg("assistant", turn.parts.toList(), result.assistantRowId, turn.startedAt, native.admissionId)
            if (reply.workgroupMessageAction() != null) {
                workgroupStore.rememberOriginals(workgroupStore.sourceFor(s, reply), originalFiles)
            }
        }
        val submissionId = s.lastCreateKey
        s.feedback.resolve(SessionIssue.Receipt, submissionId)
        val tempDraft = s.input
        val tempFiles = s.draftAttachments
        var finishedQueue = s.queue.afterCompletion(result, s.queueTurnId())
        if (inspectedOnly) finishedQueue = finishedQueue.pauseWaiting()
        var draft = tempDraft
        var files = tempFiles
        val unsent = s.nativePending?.takeIf { refusal != null && !it.maybeAccepted && native.admissionId.isBlank() }
        val hasUnsentContent = unsent != null && (unsent.attachments.isNotEmpty() || unsent.uploads.damaged || s.pendingText.isNotBlank())
        val unsentNewSession = hasUnsentContent && s.sessionId.isNullOrBlank()
        var recoveredNotice: String? = null
        var unsentTurnForNewSession: QueuedPrompt? = null
        var unsentFromQueueForNewSession = false
        val retainedPendingText = s.pendingText
        var unreturnedDetachedReceipt = false
        if (unsentNewSession) {
            finishedQueue = finishedQueue.copy(firstTurn = unsent.firstTurn)
            val returnedFiles = unsent.returnedAttachments()
            val hadAttachment = returnedFiles.isNotEmpty()
            recoveredNotice =
                when {
                    refusal is FirstTurnMismatch -> refusal.message ?: "请重新选择模型，原稿已保留"
                    unsent.fromQueue -> if (hadAttachment) "这条消息已放回待发队列，可拖回输入框修改附件" else "消息未发出，已放回待发队列"
                    hadAttachment -> "消息已放回输入框，请检查附件后再发"
                    else -> "消息未发出，已放回输入框"
                }
            unsentTurnForNewSession =
                QueuedPrompt(
                    submissionId,
                    s.pendingText,
                    returnedFiles,
                    unsent.references,
                    reply = unsent.reply,
                    separateDraft = unsent.separateDraft,
                )
            unsentFromQueueForNewSession = unsent.fromQueue
            s.messages = s.messages.filterNot { it.isLocalCopyOf(native.userMessage) }
            native.userMessage = null
        } else if (hasUnsentContent) {
            val editor = state.checkedReceiptEditor(s) { isSessionDenied(it) || crossesForkBoundary(it) }
            if (editor == null) {
                unreturnedDetachedReceipt = true
            } else {
                val editorQueue = if (editor === s) finishedQueue else editor.queue
                val editorDraft = if (editor === s) draft else editor.input
                val editorFiles = if (editor === s) files else editor.draftAttachments
                val recovered = recoverUnsubmittedNativeTurn(unsent, submissionId, s.pendingText, editorQueue, editorDraft, editorFiles)
                if (editor === s) {
                    finishedQueue = recovered.queue
                    draft = recovered.draft
                    files = recovered.files
                }
                val notice = if (refusal is FirstPhoneInputChanged) refusal.message ?: recovered.notice else recovered.notice
                recoveredNotice = notice
                state.returnedDrafts.stage(editor, submissionId, NewChatDraft(recovered.queue, recovered.draft, recovered.files), notice)
                s.messages = s.messages.filterNot { it.isLocalCopyOf(native.userMessage) }
                native.userMessage = null
            }
        }
        if (native.admissionId.isNotBlank()) {
            s.localMessageActivityAt = System.currentTimeMillis()
            directoryPolling.changed(s.botProfile)
            if (submissionId.isNotBlank()) {
                sprint.completeRewindSubmittedRecovery(s, submissionId)
            }
        }
        if (!unreturnedDetachedReceipt) s.nativePending = null
        s.observedNative = null
        applyRunEnded(s, turn, result.status, result.error, System.currentTimeMillis())
        if (unreturnedDetachedReceipt) {
            s.lastCreateKey = submissionId
            s.pendingText = retainedPendingText
        }
        if ((refusal != null && result.status != "cancelled") || result.status in setOf("failed", "error") || result.error.isNotBlank()) {
            parity.errorRecoveryController.recoveries.record(
                taskAccess,
                s,
                ErrorSignal(
                    throwable = refusal,
                    httpStatus = (refusal as? ApiException)?.httpCode,
                    rawMessage = result.providerInterruption ?: result.error.ifBlank { refusal?.message.orEmpty() },
                    requestId = submissionId,
                    partialState = executionState(turn, checkpoint, refusal != null, recoveredNotice != null),
                    isLocalRuntime = api.phone != null,
                    isStreamingPhase = native.admissionId.isNotBlank(),
                    serverOrigin = api.origin.toString().trimEnd('/'),
                    accountId = accountKey,
                    botProfile = s.botProfile,
                    sessionId = s.sessionId ?: s.key,
                ),
                RecoveryKind.Terminal,
            )
        }
        if (canDisplayProfile(s.botProfile)) resultInbox.captureTurn(s, turn, result)
        if (!inspectedOnly &&
            result.status == "completed" &&
            result.storageIssue == null &&
            !minimal &&
            profile != null &&
            wave2.hermesFeatures(api).promptSuggestions
        ) {
            val auth = state.authGeneration
            val epoch = sprint.captureProfileEpoch(profile)
            val sessionEpoch = sprint.captureSessionEpoch(s.key)
            s.watchSuggestion(state.appScope, turn) {
                state.logged &&
                    state.current === s &&
                    navigation.page == HomePage.Chat &&
                    workspace == null &&
                    canChat(profile) &&
                    !isSessionDenied(s) &&
                    sprint.isSessionAllowed(auth, profile, epoch, s.key, sessionEpoch)
            }
        }
        s.queueIdleConfirmed = true
        if (recoveredNotice != null && s.sessionId.isNullOrBlank()) {
            state.returnUnsubmittedNewSession(
                session = s,
                submissionId = submissionId,
                queue = finishedQueue,
                draft = tempDraft,
                files = tempFiles,
                notice = recoveredNotice,
                prefs = prefs,
                unsentTurn = unsentTurnForNewSession,
                unsentFromQueue = unsentFromQueueForNewSession,
            )
            persist(sync = true)
            return
        }
        if (hasUnsentContent && !unreturnedDetachedReceipt) {
            if (!persist(sync = true)) state.returnedDrafts.warn()
        } else if (s.receiptEditorKey != null || (finishedQueue == s.queue && draft == s.input && files == s.draftAttachments)) {
            persist(sync = true)
        } else {
            if (persist(sync = true) { s.writeComposerCheckpoint(it, finishedQueue, draft, files) }) {
                s.setSavedComposer(finishedQueue, draft, files)
            } else {
                s.saveComposer(finishedQueue, draft, files)
            }
        }
        if (!hasUnsentContent &&
            submissionId.isNotBlank() &&
            s.unmovedDraftSlot == null &&
            state.sessions[s.receiptEditorKey]?.unmovedDraftSlot == null
        ) {
            clearDraft(submissionId)
        }
        if (state.currentKey != s.key ||
            (SessionBubbleHost.current?.session === s && !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        ) {
            commitTurn(s, turn)
        }
        if (!inspectedOnly) {
            if (childCursor != null) watchSubagents(s, restart = true)
            fetchTitle(s)
        } else if (state.current === s) {
            historyLoader.requestSessionHistory(s, force = true)
        }
    }

    fun holdDesktopDelivery(
        s: SessionState,
        turn: LiveTurn? = s.live,
    ) {
        val pending = s.nativePending ?: return
        val editor = state.checkedReceiptEditor(s) { isSessionDenied(it) || crossesForkBoundary(it) }
        if (editor == null) {
            s.desktopUnconfirmed = true
            s.feedback.report(SessionIssue.Receipt, DESKTOP_DELIVERY_NOTICE, "desktop")
            turn?.native?.notice = DESKTOP_DELIVERY_NOTICE
            persist(sync = true)
            return
        }
        val keep = recoverDesktopDraft(pending, s.lastCreateKey, s.pendingText, editor.queue, editor.input, editor.draftAttachments)
        val paused = keep.queue
        s.desktopUnconfirmed = true
        s.feedback.pendingStop()?.let { stop ->
            s.feedback.resolve(SessionIssue.Stop, stop.operation)
            s.feedback.report(SessionIssue.StopOutcome, "旧版服务未确认停止，请核对原会话。本机待发已暂停。", stop.operation)
        }
        s.feedback.report(SessionIssue.Receipt, DESKTOP_DELIVERY_NOTICE, "desktop")
        val text = s.pendingText
        val key = s.lastCreateKey
        val prevEditorDesktop = editor.desktopUnconfirmed
        if (editor !== s) editor.desktopUnconfirmed = true
        s.nativePending = null
        s.pendingText = ""
        s.lastCreateKey = ""
        if (persist(sync = true) { editor.writeComposerCheckpoint(it, paused, keep.draft, keep.files) }) {
            if (editor !== s) editor.feedback.report(SessionIssue.Receipt, DESKTOP_DELIVERY_NOTICE, "desktop")
            editor.setSavedComposer(paused, keep.draft, keep.files)
            s.messages = s.messages.filterNot { it.isLocalCopyOf(turn?.native?.userMessage) }
            s.live = null
            if (editor.unmovedDraftSlot == null && s.unmovedDraftSlot == null) clearDraft(key)
            historyLoader.requestSessionHistory(s, force = true)
        } else {
            editor.desktopUnconfirmed = prevEditorDesktop
            if (editor.queue.entries.isNotEmpty() && !editor.queue.paused) {
                editor.saveComposer(editor.queue.copy(paused = true))
            }
            s.nativePending = pending
            s.pendingText = text
            s.lastCreateKey = key
            turn?.native?.notice = DESKTOP_DELIVERY_NOTICE
        }
    }

    fun blockStoppedPhoneTurn(
        s: SessionState,
        stopped: StopRecord,
    ) {
        val owner = dashboardAccount?.storage?.identity ?: accountKey
        if (!api.nativeGateway.stopPhoneWork(owner, stopped)) {
            s.feedback.report(SessionIssue.DraftStore, "本次手机操作已停用，停止记录未能保存，请检查手机存储", "phone-stop")
        }
    }

    fun inspectInterrupted(
        s: SessionState,
        turn: LiveTurn,
        manual: Boolean,
    ) {
        if (s.observedNative != null) {
            if (manual && !isSessionDenied(s) && canDisplayProfile(s.botProfile)) {
                s.reviewObservedPrompt(
                    turn,
                    scope,
                    taskAccess,
                    sprint,
                    finish = { result -> finishNative(s, turn, result, inspectedOnly = true) },
                    unauthorized = ::handle401,
                )
            }
            return
        }
        if (isSessionDenied(s) || !canDisplayProfile(s.botProfile)) return
        s.reviewDetachedPrompt(
            turn = turn,
            scope = scope,
            access = taskAccess,
            controller = sprint,
            manual = manual,
            persist = { persist(sync = true) },
            finish = { result -> finishNative(s, turn, result, inspectedOnly = true) },
            unauthorized = ::handle401,
        )
    }

    fun connectNative(
        s: SessionState,
        turn: LiveTurn,
        retrySubmission: Boolean = false,
        onAdmissionOutcome: ((Result<Unit>) -> Unit)? = null,
        expectedSessionEpoch: Long? = null,
        prepared: PreparedProjectSession? = null,
        reviewDelivery: ReviewDelivery? = null,
        retryTicket: RecoveryTicket? = null,
        singleEntry: LocalQueueAction? = null,
        queueRoute: Long? = null,
        allowTakeover: (() -> Boolean)? = null,
        allowRetry: () -> Boolean = { true },
        mobileSendOwnership: MobileTemporarySendOwnership? = null,
    ) {
        val outcomeReported = AtomicBoolean(false)
        var offered = prepared

        fun reportOutcome(result: Result<Unit>) {
            offered?.connection?.close()
            offered = null
            if (onAdmissionOutcome != null && outcomeReported.compareAndSet(false, true)) {
                onAdmissionOutcome(result)
            }
        }
        val native =
            turn.native ?: run {
                reportOutcome(Result.failure(ApiException("会话连接未就绪")))
                return
            }
        if (s.runJob?.isActive == true) {
            reportOutcome(Result.failure(ApiException("当前会话正在发送其他消息")))
            return
        }
        val text = s.pendingText
        val submissionId = s.lastCreateKey
        val auth = state.authGeneration
        val target =
            s.botProfile ?: run {
                reportOutcome(Result.failure(ApiException("目标 Bot 不可用")))
                return
            }
        if (!canChat(target)) {
            reportOutcome(Result.failure(ApiException("当前不可对话，草稿已保留", maybeAccepted = false)))
            return
        }
        if (directoryRouter.identityIndex().crossesForkBoundary(s)) {
            quarantineForkSession(s)
            reportOutcome(Result.failure(ApiException("当前会话已分叉，请从列表重新选择原会话，草稿已保留", maybeAccepted = false)))
            return
        }
        val grant =
            if (profiles.directoryVerified) {
                profiles.avatarGrant(target)
            } else {
                null
            } ?: run {
                reportOutcome(Result.failure(ApiException("当前不可对话，草稿已保留", maybeAccepted = false)))
                return
            }
        val requiredSessionEpoch = expectedSessionEpoch ?: sprint.captureSessionEpoch(s.key)
        val gateway = api.nativeGateway.withProfile(target)
        val gatewayAuth = gateway.authenticationGeneration

        fun ownsTurn(attached: NativeAttachment? = null): Boolean =
            state.logged &&
                auth == state.authGeneration &&
                gateway.authenticationGeneration == gatewayAuth &&
                state.sessions[s.key] === s &&
                s.live === turn &&
                !turn.finished &&
                s.botProfile == target &&
                profiles.canReceiveChat(target, grant) &&
                !isSessionDenied(s) &&
                !directoryRouter.identityIndex().crossesForkBoundary(s) &&
                sprint.isSessionEpochCurrent(s.key, requiredSessionEpoch) &&
                (attached == null || !sprint.isAttachedSessionDenied(target, attached))

        fun queueStillValid(attached: NativeAttachment? = null): Boolean =
            queueRoute == null ||
                queueRoute == taskAccess.routeEpoch &&
                sprint.serverQueueHeld[s.key] != true &&
                sprint.serverQueueResuming[s.key] != true &&
                attached?.queueHeld != true &&
                singleEntry?.stillSending(s, turn, taskAccess, attached) != false

        fun retryStillValid(attached: NativeAttachment? = null): Boolean =
            native.admissionId.isNotBlank() ||
                (
                    reviewDelivery?.canSend() != false &&
                        (retryTicket == null || allowRetry() && retryTicket.mayDispatch(taskAccess, attached))
                )

        fun readyToConnect(attached: NativeAttachment? = null): Boolean {
            if (!retryStillValid(attached)) {
                if (ownsTurn() && native.admissionId.isBlank()) {
                    native.notice = "原任务已变化。请核对记录。"
                    native.recoveryAction =
                        if (s.nativePending?.hasSubmissionRisk == true) {
                            NativeRecoveryAction.Reconnect
                        } else {
                            NativeRecoveryAction.BeforeAdmission
                        }
                }
                reportOutcome(Result.failure(ApiException("原任务已变化。已停止预约。")))
                return false
            }
            if (!ownsTurn(attached)) {
                reportOutcome(Result.failure(ApiException(REVOKED_BOT_HISTORY_ERROR, httpCode = 403, maybeAccepted = false)))
                return false
            }
            // A stale roster must never authorize a new send. Recheck it in the retry loop.
            return true
        }

        if (!readyToConnect()) return
        s.pendingPhoneStop()?.let { blockStoppedPhoneTurn(s, it) }
        val retry = if (retrySubmission) NativeSubmissionRetry() else null
        native.notice = null
        native.recoveryAction = null
        var lostConnection = false
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val reconnect = NativeReconnectBudget(SystemClock::elapsedRealtime)
                while (true) {
                    reconnect.beginAttempt()
                    if (!readyToConnect()) return@launch
                    val checkpoint = s.nativePending ?: return@launch
                    var relayWindow: RelayWindow? = null
                    var connection: NativeGatewayConnection? = null
                    try {
                        fun checkTakeover() {
                            val allowed = allowTakeover ?: return
                            if (!allowed() || s.nativePending !== checkpoint || !checkpoint.hasSubmissionRisk) {
                                throw NativeTurnUnconfirmed()
                            }
                            sprint.checkUserOpening(target, s.sessionId ?: throw NativeTurnUnconfirmed())
                        }
                        checkTakeover()
                        if (checkpoint.plainDesktop && checkpoint.maybeAccepted) throw DesktopDeliveryUnknown()
                        if (!canChat(target)) {
                            profiles.requireAuthorized(target)
                            if (!readyToConnect() || !canChat(target)) return@launch
                        }
                        val first = offered
                        offered = null
                        connection = first?.connection ?: gateway.open(
                            gatewayAuth,
                            reconnect = s.reconnectCursor(dashboardAccount?.storage?.identity ?: accountKey, checkpoint, native),
                        )
                        if (!readyToConnect()) return@launch
                        if (!canChat(target)) throw NativeReconnectNeeded()
                        chatContracts[target] = connection.contract
                        if (connection.contract != NativeChatContract.SessionAuthority) {
                            sprint.clearPrivateAuthorityCachesForProfile(target)
                        }
                        val connectIndex = directoryRouter.identityIndex()
                        if (connectIndex.crossesForkBoundary(s)) {
                            withContext(Dispatchers.Main.immediate) { quarantineForkSession(s) }
                            throw FirstTurnMismatch("当前会话已分叉，请从列表重新选择原会话，原稿已保留")
                        }
                        if (connectIndex.isArchived(s) || connectIndex.findDirectoryEntry(s)?.archived == true) {
                            withContext(Dispatchers.Main.immediate) { s.applyArchivedWritePolicy(crossesFork = false) }
                            throw FirstTurnMismatch("当前会话已归档，无法继续发送，原稿已保留")
                        }
                        val originalId = s.resumeSessionId(connection.contract)
                        if (originalId.isNullOrBlank() && s.sourceChannel.isNullOrBlank() && !s.directoryViewOnly) {
                            s.sourceChannel = "local"
                        }
                        if ((checkpoint.references != null || checkpoint.reply != null) &&
                            originalId.isNullOrBlank()
                        ) {
                            throw ReferenceUnavailable()
                        }
                        if (checkpoint.placement != null && originalId.isNullOrBlank()) throw ProjectOpeningError("未找到已创建的项目会话")
                        if (checkpoint.maybeAccepted && originalId.isNullOrBlank()) throw NativeTurnUnconfirmed()
                        if (connection.contract == NativeChatContract.PlainDesktop &&
                            !checkpoint.maybeAccepted &&
                            (checkpoint.attachments.isNotEmpty() || checkpoint.uploads != NativeUploadState())
                        ) {
                            throw NativeAttachmentInvalid("此聊天连接不支持附件上传，原稿已保留")
                        }
                        val attached =
                            first?.attached
                                ?: attachNative(
                                    connection,
                                    originalId,
                                    submissionId,
                                    aliases = sessionAliases(target, originalId),
                                    firstTurn = checkpoint.firstTurn,
                                ) {
                                    checkTakeover()
                                    if (!ownsTurn() ||
                                        !canChat(target) ||
                                        !retryStillValid() ||
                                        !checkpoint.hasSubmissionRisk &&
                                        !queueStillValid()
                                    ) {
                                        throw FirstTurnMismatch("会话目标已变化，原稿已保留")
                                    }
                                }
                        if (!readyToConnect(attached)) return@launch
                        if (!canChat(target)) throw NativeReconnectNeeded()
                        if (!checkpoint.maybeAccepted && checkpoint.admissionId.isBlank()) {
                            if (mobileSendOwnership?.verifyForTurn(s, submissionId, dashboardAccount) == false) {
                                throw FirstTurnMismatch("手机接收已停止或状态已变化，原稿已保留")
                            }
                            checkpoint.firstTurn?.let { selected ->
                                if (selected.profile != target) throw FirstTurnMismatch()
                                selected.verify(attached)
                            }
                        }
                        if (checkpoint.placement != null &&
                            (originalId != attached.resumeSessionId || s.storedSessionId != attached.storedSessionId)
                        ) {
                            throw ProjectOpeningError("项目会话已变化，原稿已保留")
                        }
                        if ((checkpoint.maybeAccepted || s.retainedSubagents.isNotEmpty()) && attached.resumeSessionId != originalId) {
                            throw NativeTurnUnconfirmed()
                        }
                        if (reviewDelivery != null && native.admissionId.isBlank()) {
                            reviewDelivery.attach(target, attached.storedSessionId)
                        }
                        s.useNativeAttachmentIdentity(attached)
                        val reanchoredSource =
                            artifactReconciler.reanchorAfterAttachment(
                                existing = turn.artifactSource,
                                session = s,
                                attached = attached,
                                requestedId = originalId,
                                aliases = sessionAliases(target, originalId),
                                access = taskAccess,
                                allowCaptureAfterVerifiedResume = true,
                            )
                        turn.artifactSource = reanchoredSource ?: turn.artifactSource
                        sprint.recordAttachmentSnapshot(s.key, attached, target)
                        s.searchEntry(state.directory)?.storedSessionId?.let { boundStoredId ->
                            if (turn.searchInvalidationStoredId != boundStoredId) {
                                turn.searchInvalidationStoredId = boundStoredId
                                turn.searchInvalidationEpoch = localSearch.sessionInvalidationEpoch(boundStoredId)
                                turn.searchLocalSupersedeEpoch = localSearch.sessionLocalSupersedeEpoch(boundStoredId)
                            }
                        }
                        state.useSessionDraft(s)
                        if (s.permanentReadOnlyPolicy() == null) s.placeholderSid = false
                        s.stale = false
                        val recovery = checkpoint.epoch.isNotBlank()
                        val phone =
                            checkpoint.bindPhoneInput(
                                accountKey,
                                target,
                                attached,
                                submissionId,
                                originalId.isNullOrBlank() || first != null,
                                s.firstPhoneInput,
                                native.ordinaryPhonePreview,
                                ordinaryPromptFingerprint = native.ordinaryPhonePromptFingerprint,
                            )
                        s.firstPhoneInput = phone.pending
                        val anchored = phone.checkpoint.beforeSubmit(attached.snapshot)
                        s.nativePending = anchored
                        if (!recovery && connection.contract == NativeChatContract.SessionAuthority) {
                            val epoch = attached.snapshot.clean("replay_epoch")
                            val seq = attached.snapshot.optLong("last_sequence")
                            native.beginAt(epoch, seq)
                            s.nativePending = anchored.copy(epoch = epoch, firstSequence = seq)
                        }
                        if (!readyToConnect(attached)) return@launch
                        if (!canChat(target)) throw NativeReconnectNeeded()

                        fun canReceive(): Boolean = ownsTurn(attached) && s.sessionId == attached.resumeSessionId

                        fun canSubmit(): Boolean =
                            canReceive() &&
                                canChat(target) &&
                                s.feedback.pendingStop() == null &&
                                retryStillValid(attached) &&
                                queueStillValid(attached) &&
                                (
                                    mobileSendOwnership == null ||
                                        mobileSendOwnership.verifyForTurn(s, submissionId, dashboardAccount)
                                )

                        if (!persist(sync = true)) throw ApiException("发送记录未能保存")
                        if (s.unmovedDraftSlot == null && state.sessions[s.receiptEditorKey]?.unmovedDraftSlot == null) {
                            clearDraft(submissionId)
                        }
                        val saved = checkNotNull(s.nativePending)
                        if (!saved.maybeAccepted && saved.admissionId.isBlank() && api.phone != null) {
                            relayWindow = runCatching { api.observeRelay(state.appScope, attached, target) }.getOrNull()
                        }
                        val completion =
                            native.read(
                                connection,
                                attached,
                                turn,
                                text,
                                submissionId,
                                recovery,
                                saved,
                                retry,
                                firstPhoneInput = phone.pending,
                                onLive = reconnect::connected,
                                onReceipt = { receipt ->
                                    if (canReceive()) s.reviewStop(turn, connection, receipt)
                                },
                                onReplayTruncated = {
                                    val physicalId = s.historySessionId
                                    val matchesPhysical =
                                        !physicalId.isNullOrBlank() &&
                                            (
                                                physicalId == attached.storedSessionId ||
                                                    (
                                                        attached.contract == NativeChatContract.SessionAuthority &&
                                                            attached.storedSessionId == attached.sessionId &&
                                                            physicalId == s.storedSessionId
                                                    )
                                            )
                                    if (canReceive() &&
                                        !isSessionDenied(s) &&
                                        canDisplayProfile(s.botProfile) &&
                                        matchesPhysical &&
                                        !sprint.isPhysicalSessionDenied(s.botProfile, physicalId) &&
                                        !sprint.isPhysicalSessionDenied(s.botProfile, attached.storedSessionId) &&
                                        !sprint.isPhysicalSessionDenied(s.botProfile, attached.sessionId)
                                    ) {
                                        historyLoader.requestSessionHistory(s, force = true)
                                    }
                                },
                                readAttachment = attachmentStore::read,
                                uploadOwner = NativeUploadOwner(dashboardAccount?.storage?.identity ?: accountKey, target),
                                checkPlacement = { placement, afterUpload ->
                                    if (first == null || afterUpload) {
                                        placement.verify(target, attached, sprint.sessionControl) {
                                            if (!canSubmit() ||
                                                sprint.isDirectoryDenied(target)
                                            ) {
                                                throw ProjectOpeningError("项目权限已变化，原稿已保留")
                                            }
                                        }
                                    }
                                },
                                checkReferences = { selection ->
                                    val destination = s.referenceDestination(state.directory) ?: throw ReferenceUnavailable()
                                    if (!canSubmit()) throw ReferenceUnavailable()
                                    referenceAccess.check(selection, destination, connection)
                                },
                                allowSubmit = {
                                    if (saved.reply != null &&
                                        (!saved.reply.matches(target, s.sessionId) || !wave2.hermesFeatures(api).structuredReply)
                                    ) {
                                        throw ReferenceUnavailable()
                                    }
                                    if (saved.references != null &&
                                        (
                                            !referenceAccess.allowed(saved.references) ||
                                                saved.references.target != s.referenceDestination(state.directory)
                                        )
                                    ) {
                                        throw ReferenceUnavailable()
                                    }
                                    if (saved.locationUse != null &&
                                        !activity.allowsPhoneLocation(botPreferences.prompts(target), saved.locationUse)
                                    ) {
                                        throw ApiException("位置授权已改变，请核对草稿后重新发送。", httpCode = 403, maybeAccepted = false)
                                    }
                                    if (saved.phonePrompt.isNotBlank() &&
                                        !botPreferences
                                            .prompts(target)
                                            .matchesPromptSnapshot(
                                                saved.phonePrompt,
                                                saved.phonePromptFingerprint,
                                                saved.phonePromptFirst,
                                            )
                                    ) {
                                        throw ApiException(
                                            "手机附加说明或自定义块设置已变更，原稿、附件与引用已保留，请核对后重新发送。",
                                            httpCode = 403,
                                            maybeAccepted = false,
                                        )
                                    }
                                    canSubmit() &&
                                        s.hasVerifiedWritableSource(
                                            state.directory,
                                            sprint.routinesSnapshots,
                                            sprint.archivedEntries.values.flatten(),
                                            state.knownForkLinks,
                                        )
                                },
                                onSubmitAccepted = {
                                    if (canReceive()) {
                                        relayWindow?.admitted()
                                        s.reconcileLiveInput()
                                        reportOutcome(Result.success(Unit))
                                    } else {
                                        reportOutcome(
                                            Result.failure(
                                                ApiException(REVOKED_BOT_HISTORY_ERROR, httpCode = 403, maybeAccepted = false),
                                            ),
                                        )
                                    }
                                },
                                onSubagentEvent = { event ->
                                    if (canReceive() &&
                                        s.sessionId == event.sessionId &&
                                        canDisplayProfile(s.botProfile) &&
                                        !sprint.isPhysicalSessionDenied(s.botProfile, event.sessionId)
                                    ) {
                                        turn.seedDispatchedSubagents(event.nativeSubagentDispatch())
                                        captureSubagents(s, turn)
                                    }
                                },
                            ) { next ->
                                if (!canReceive()) return@read false
                                if (s.live === turn && next.admissionId.isNotBlank()) {
                                    s.feedback.resolve(SessionIssue.Receipt, submissionId)
                                    s.feedback.resolve(SessionIssue.Sending, submissionId)
                                    s.messages = s.messages.advanceNativeFailures(next.admissionId, native.generation)
                                    if (submissionId.isNotBlank()) {
                                        sprint.markRewindSubmissionAccepted(s, submissionId, next.admissionId)
                                    }
                                }
                                if (next.admissionId.isNotBlank() && s.nativePending?.admissionId.isNullOrBlank()) {
                                    val entry =
                                        s.searchEntry(state.directory)?.takeIf { canDisplayProfile(s.botProfile) && !isSessionDenied(s) }
                                    val accepted = native.userMessage?.copy(nativeAdmissionId = next.admissionId)
                                    if (entry != null && accepted != null) {
                                        val expectedEpoch =
                                            if (turn.searchInvalidationStoredId == entry.storedSessionId) {
                                                turn.searchInvalidationEpoch
                                            } else {
                                                localSearch.sessionInvalidationEpoch(entry.storedSessionId)
                                            }
                                        val expectedSupersede =
                                            if (turn.searchInvalidationStoredId == entry.storedSessionId) {
                                                turn.searchLocalSupersedeEpoch
                                            } else {
                                                localSearch.sessionLocalSupersedeEpoch(entry.storedSessionId)
                                            }
                                        localSearch.updateIndex(state.appScope) {
                                            recordLocal(
                                                entry,
                                                listOf(accepted),
                                                expectedInvalidationEpoch = expectedEpoch,
                                                expectedLocalSupersedeEpoch = expectedSupersede,
                                            )
                                        }
                                    }
                                }
                                s.firstPhoneInput = s.firstPhoneInput?.afterCheckpoint(submissionId, next)
                                s.nativePending = next
                                persist(sync = true)
                            }
                        if (canReceive()) {
                            finishNative(s, turn, completion)
                        }
                        return@launch
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        if (error is DesktopDeliveryUnknown) {
                            reportOutcome(Result.failure(ApiException(DESKTOP_DELIVERY_NOTICE, maybeAccepted = true)))
                            if (state.logged && state.authGeneration == auth && s.live === turn) holdDesktopDelivery(s, turn)
                            return@launch
                        }
                        if (error is ApiException && error.httpCode == 401) {
                            reportOutcome(Result.failure(error))
                            handle401(auth)
                            return@launch
                        }
                        profiles.reportChatRouteFailure(target, error, creating = s.sessionId == null)
                        val refusedBeforeSubmit =
                            error is ReferenceUnavailable ||
                                error is ProjectOpeningError ||
                                error is NativeAttachmentInvalid ||
                                error is FirstPhoneInputChanged ||
                                error is FirstTurnMismatch ||
                                (error is ApiException && error.httpCode == 403 && !error.maybeAccepted) ||
                                (error is NativeGatewayRpcException && !retryableNativeFailure(error))
                        if (refusedBeforeSubmit && s.nativePending?.maybeAccepted == false && native.admissionId.isBlank()) {
                            val refusalMessage = nativePreSubmitRefusalMessage(error, target in profiles.chatUnavailable)
                            reportOutcome(Result.failure(preserveNativePermissionError(error, refusalMessage)))
                            finishNative(s, turn, NativeCompletion("failed", refusalMessage), refusal = error)
                            if (s.queueNotice == null) s.feedback.report(SessionIssue.Sending, refusalMessage, submissionId)
                            return@launch
                        }
                        // Recovery of transport is never permission to issue a new prompt.
                        // Reconnecting a conversation can resume work and dismiss notifications.
                        val pending = s.nativePending
                        if (pending != null && !pending.hasSubmissionRisk && native.admissionId.isBlank() && ownsTurn()) {
                            native.connection = null
                            native.notice = "发送中断。原稿已保留。"
                            native.recoveryAction = NativeRecoveryAction.BeforeAdmission
                            val failure = error as? ApiException
                            val safe = s.noSubmissionEffects(turn, pending) && failure?.maybeAccepted != true
                            parity.errorRecoveryController.recoveries.record(
                                taskAccess,
                                s,
                                ErrorSignal(
                                    throwable = error,
                                    httpStatus = failure?.httpCode?.takeIf { it > 0 },
                                    headers = failure?.retryAfterHeader?.let { mapOf("Retry-After" to it) }.orEmpty(),
                                    serverOrigin = api.origin.toString().trimEnd('/'),
                                    accountId = accountKey,
                                    botProfile = target,
                                    sessionId = s.sessionId ?: s.key,
                                    requestId = submissionId,
                                    isLocalRuntime = api.phone != null,
                                    partialState = executionState(turn, pending, safe, draftRetained = true),
                                ),
                                RecoveryKind.Submission,
                            )
                            reportOutcome(Result.failure(error))
                            return@launch
                        }
                        if (pending?.hasSubmissionRisk == true && retryableNativeFailure(error)) {
                            lostConnection = true
                            reportOutcome(Result.failure(ApiException("连接中断。请核对原消息。", maybeAccepted = true)))
                            return@launch
                        }
                        if (!checkpoint.hasSubmissionRisk && !queueStillValid() || reconnect.failed(retryableNativeFailure(error))) {
                            native.notice =
                                when (error) {
                                    is NativeSubmissionUnconfirmed -> error.message
                                    is NativeAttachmentInvalid -> error.message
                                    is NativeTurnUnconfirmed -> "暂时收不到回复"
                                    is NativeGatewayRpcException ->
                                        if (error.reason == "not_found") "找不到这次对话，请先查看历史" else "还不确定消息是否送达"
                                    else -> "还不确定消息是否送达"
                                }
                            native.recoveryAction =
                                if (error is NativeSubmissionUnconfirmed && s.feedback.pendingStop() == null) {
                                    NativeRecoveryAction.RetryMessage
                                } else {
                                    NativeRecoveryAction.Reconnect
                                }
                            val maybeAccepted =
                                s.nativePending?.maybeAccepted == true ||
                                    error is NativeTurnUnconfirmed ||
                                    error is NativeSubmissionUnconfirmed
                            val preserved =
                                preserveNativePermissionError(
                                    error,
                                    native.notice ?: "发送结果未确认，草稿已保留",
                                )
                            val reported =
                                if (preserved === error) {
                                    preserved
                                } else {
                                    ApiException(
                                        native.notice ?: "发送结果未确认，草稿已保留",
                                        maybeAccepted = maybeAccepted,
                                    )
                                }
                            reportOutcome(Result.failure(reported))
                            return@launch
                        }
                    } finally {
                        relayWindow?.finish()
                        native.connection = null
                        native.stopCheckedOn = null
                        native.stopping = false
                        connection?.close()
                    }
                    NativeReconnectWake.pause(reconnect.nextDelayMs())
                }
            }
        s.runJob = job
        job.invokeOnCompletion { cause ->
            if (s.runJob === job) {
                s.runJob = null
                if (lostConnection && cause == null && ownsTurn()) {
                    inspectInterrupted(s, turn, manual = false)
                }
            }
            reportOutcome(Result.failure(cause as? Exception ?: ApiException("发送未完成，草稿已保留")))
        }
        job.start()
    }

    fun bindPhoneControlAutoApproval(
        stream: NativeTurnStream,
        s: SessionState,
        turn: LiveTurn,
    ) {
        stream.autoApprovePhoneControl = { liveTurn, approval, _ ->
            val service = PhoneAssistService.active
            val account = dashboardAccount
            val profile = s.botProfile
            if (service == null ||
                account == null ||
                profile.isNullOrBlank() ||
                !state.logged ||
                s.live !== turn ||
                liveTurn !== turn ||
                turn.finished ||
                isSessionDenied(s) ||
                !canChat(profile)
            ) {
                false
            } else {
                val subjects = resolveAllScreenControlGrantSubjects(ctx, api, account, profile)
                val mobileGrantAutoInScope =
                    hasActiveAutoInScopePhoneControlGrant(
                        store = parity.mobileGrantStore,
                        subjects = subjects,
                        activeTaskId = liveTurn.startedAt.toString(),
                        activeSessionId = s.sessionId,
                    )
                evaluatePhoneControlAutoApproval(
                    approval = approval,
                    turnParts = liveTurn.parts,
                    activeGuideAccountIdentity = service.activeGuideAccountIdentity,
                    activeGuideProfile = service.activeGuideProfile,
                    turnAccountIdentity = account.storage.identity,
                    turnProfile = profile,
                    guideActiveAndUnpaused = service.guiding && !service.guidePaused,
                    guideGrant = service.activeGuideGrant,
                    mobileGrantAutoInScope = mobileGrantAutoInScope,
                    phoneUnlocked = service.activeGuideUnlocked,
                    selfAppProtectedScreenActive = SelfAppControlGuard.isProtected,
                )
            }
        }
    }

    suspend fun observeDirectoryTurn(
        s: SessionState,
        connection: NativeGatewayConnection,
        attached: NativeAttachment,
        checkpoint: NativeCheckpoint,
        active: NativeAdmission?,
        onLive: () -> Unit,
        observeSessionEpoch: Long? = null,
        artifactSource: ReplyArtifactSource? = null,
    ) {
        val auth = state.authGeneration
        if (isSessionDenied(s) ||
            !canDisplayProfile(s.botProfile) ||
            sprint.isPhysicalSessionDenied(s.botProfile, attached.sessionId) ||
            (observeSessionEpoch != null && !sprint.isSessionEpochCurrent(s.key, observeSessionEpoch))
        ) {
            return
        }
        val turn =
            s.live ?: LiveTurn().also {
                it.artifactSource = artifactSource
                it.native = NativeTurnStream(checkpoint)
                s.live = it
            }
        val native = checkNotNull(turn.native)
        bindPhoneControlAutoApproval(native, s, turn)
        check(native.admissionId == checkpoint.admissionId)
        if (active != null && active.id == checkpoint.admissionId) {
            native.bind(active.id, active.generation)
            s.messages = s.messages.advanceNativeFailures(active.id, active.generation)
        }
        native.recoveryAction = null
        s.observedNative = checkpoint
        s.invalidateStaleStop(turn)
        s.queueIdleConfirmed = false
        persist(sync = true)
        val result =
            native.observeAttached(
                connection,
                attached,
                turn,
                onLive = onLive,
                onReceipt = { receipt ->
                    if (auth == state.authGeneration &&
                        state.sessions[s.key] === s &&
                        !isSessionDenied(s) &&
                        (observeSessionEpoch == null || sprint.isSessionEpochCurrent(s.key, observeSessionEpoch))
                    ) {
                        s.reviewStop(turn, connection, receipt)
                    }
                },
                onReplayTruncated = {
                    val physicalId = s.historySessionId
                    val matchesPhysical =
                        !physicalId.isNullOrBlank() &&
                            (
                                physicalId == attached.storedSessionId ||
                                    (
                                        attached.contract == NativeChatContract.SessionAuthority &&
                                            attached.storedSessionId == attached.sessionId &&
                                            physicalId == s.storedSessionId
                                    )
                            )
                    if (state.logged &&
                        state.authGeneration == auth &&
                        state.sessions[s.key] === s &&
                        s.live === turn &&
                        s.sessionId == attached.resumeSessionId &&
                        matchesPhysical &&
                        !isSessionDenied(s) &&
                        canDisplayProfile(s.botProfile) &&
                        !sprint.isPhysicalSessionDenied(s.botProfile, physicalId) &&
                        !sprint.isPhysicalSessionDenied(s.botProfile, attached.storedSessionId) &&
                        !sprint.isPhysicalSessionDenied(s.botProfile, attached.sessionId) &&
                        (observeSessionEpoch == null || sprint.isSessionEpochCurrent(s.key, observeSessionEpoch))
                    ) {
                        historyLoader.requestSessionHistory(s, force = true)
                    }
                },
                onSubagentEvent = { event ->
                    if (state.sessions[s.key] === s &&
                        s.live === turn &&
                        s.sessionId == event.sessionId &&
                        !isSessionDenied(s) &&
                        canDisplayProfile(s.botProfile) &&
                        !sprint.isPhysicalSessionDenied(s.botProfile, event.sessionId) &&
                        (observeSessionEpoch == null || sprint.isSessionEpochCurrent(s.key, observeSessionEpoch))
                    ) {
                        turn.seedDispatchedSubagents(event.nativeSubagentDispatch())
                        captureSubagents(s, turn)
                    }
                },
            ) {
                if (auth != state.authGeneration ||
                    state.sessions[s.key] !== s ||
                    s.live !== turn ||
                    isSessionDenied(s) ||
                    !canDisplayProfile(s.botProfile) ||
                    sprint.isPhysicalSessionDenied(s.botProfile, attached.sessionId) ||
                    (observeSessionEpoch != null && !sprint.isSessionEpochCurrent(s.key, observeSessionEpoch))
                ) {
                    return@observeAttached false
                }
                // 消息过程保存在内存，冷启动仍需从首次观察的位置重播。
                if (native.admissionId == checkpoint.admissionId &&
                    native.epoch.isNotBlank() &&
                    native.epoch != checkpoint.epoch
                ) {
                    s.observedNative = checkpoint.copy(epoch = native.epoch, firstSequence = 0L)
                }
                persist(sync = true)
            }
        if (auth == state.authGeneration &&
            state.sessions[s.key] === s &&
            !isSessionDenied(s) &&
            !sprint.isPhysicalSessionDenied(s.botProfile, attached.sessionId) &&
            (observeSessionEpoch == null || sprint.isSessionEpochCurrent(s.key, observeSessionEpoch))
        ) {
            finishNative(s, turn, result)
        }
    }

    fun directoryObservationFailed(
        s: SessionState,
        auth: Int,
        reconnect: NativeReconnectBudget,
        error: Exception,
        attemptedResume: Boolean,
    ): Boolean {
        if (auth != state.authGeneration || state.sessions[s.key] !== s) return true
        if (error is ApiException && error.httpCode == 401) {
            handle401(auth)
            return true
        }
        if (s.directoryLegacy &&
            s.observedNative == null &&
            error is NativeGatewayRpcException &&
            error.reason in setOf("not_found", "permission_denied")
        ) {
            s.attachmentState = AttachmentState.Unattachable
            s.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable)
            persist()
            return true
        }
        // A socket may reconnect before the first resume. Never repeat a resume after a lost acknowledgement.
        if (!attemptedResume && !reconnect.failed(retryableNativeFailure(error))) return false
        val native = s.live?.native
        if (native != null) {
            native.notice = "无法取得这次回复"
            native.recoveryAction = NativeRecoveryAction.Reconnect
        } else {
            if (!canDisplayProfile(s.botProfile)) {
                clearRevokedProfileHistory(listOf(s), ::canDisplayProfile)
            } else {
                s.attachmentState = AttachmentState.Detached
                s.queueNotice = "未能接管。可刷新历史后重试。"
            }
        }
        return true
    }

    fun observeDirectorySession(s: SessionState) {
        if (s.placeholderSid || isSessionDenied(s)) return
        if (!canDisplayProfile(s.botProfile)) {
            clearRevokedProfileHistory(listOf(s), ::canDisplayProfile)
            return
        }
        if (s.sessionId.isNullOrBlank() || s.runJob?.isActive == true || s.nativePending != null || !canChat(s.botProfile)) return
        if (s.lastCreateKey.isNotBlank() && s.pendingText.isNotBlank()) return
        if (s.live != null && s.observedNative == null) return
        val auth = state.authGeneration
        val target = s.botProfile ?: return
        val observeSessionEpoch = sprint.captureSessionEpoch(s.key)
        s.pendingPhoneStop()?.let { blockStoppedPhoneTurn(s, it) }
        val gateway = api.nativeGateway.withProfile(target)
        val gatewayAuth = gateway.authenticationGeneration
        val grant = profiles.avatarGrant(target) ?: return
        val access = s.accessRevision
        val endpoint = api.services.socket(target)
        val route = api.services.epochFor(endpoint)

        fun mayOpen() =
            state.logged &&
                state.authGeneration == auth &&
                state.current === s &&
                state.sessions[s.key] === s &&
                gateway.authenticationGeneration == gatewayAuth &&
                profiles.avatarGrant(target) == grant &&
                s.botProfile == target &&
                s.accessRevision == access &&
                !isSessionDenied(s) &&
                !directoryRouter.identityIndex().crossesForkBoundary(s) &&
                canChat(target) &&
                !s.directoryViewOnly &&
                sprint.isSessionEpochCurrent(s.key, observeSessionEpoch) &&
                api.services.epochFor(endpoint) == route &&
                activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (!mayOpen()) return
        val artifactSource = ReplyArtifactSource.capture(s, taskAccess, wave2.libraryIndex)
        s.directoryOpening = true
        val job =
            state.appScope.launch(start = CoroutineStart.LAZY) {
                val reconnect = NativeReconnectBudget(SystemClock::elapsedRealtime)
                var attemptedResume = false
                while (true) {
                    reconnect.beginAttempt()
                    if (!mayOpen()) {
                        if (s.accessRevision == access && s.botProfile == target && s.runJob === coroutineContext[Job]) {
                            s.live?.native?.let { native ->
                                native.recoveryAction = NativeRecoveryAction.Reconnect
                                native.notice = "连接已中断。请在原对话中重新连接。"
                            }
                        }
                        return@launch
                    }
                    if (!historyLoader.isProfileAllowed(s.botProfile)) {
                        withContext(Dispatchers.Main) {
                            if (auth == state.authGeneration && state.sessions[s.key] === s) {
                                clearRevokedProfileHistory(listOf(s), ::canDisplayProfile)
                            }
                        }
                        return@launch
                    }
                    var connection: NativeGatewayConnection? = null
                    try {
                        val observed = s.observedNative
                        connection =
                            gateway.open(
                                gatewayAuth,
                                reconnect = s.reconnectCursor(dashboardAccount?.storage?.identity ?: accountKey, observed, s.live?.native),
                            )
                        if (state.sessions[s.key] !== s ||
                            auth != state.authGeneration ||
                            s.runJob !== coroutineContext[Job] ||
                            isSessionDenied(s) ||
                            !sprint.isSessionEpochCurrent(s.key, observeSessionEpoch)
                        ) {
                            return@launch
                        }
                        chatContracts[target] = connection.contract
                        if (connection.contract != NativeChatContract.SessionAuthority) {
                            sprint.clearPrivateAuthorityCachesForProfile(target)
                        }
                        val observedContract = connection.contract
                        val observeIndex = directoryRouter.identityIndex()
                        if (observeIndex.crossesForkBoundary(s)) {
                            withContext(Dispatchers.Main.immediate) { quarantineForkSession(s) }
                            return@launch
                        }
                        if (observeIndex.isArchived(s) || observeIndex.findDirectoryEntry(s)?.archived == true) {
                            withContext(Dispatchers.Main.immediate) { s.applyArchivedWritePolicy(crossesFork = false) }
                            return@launch
                        }
                        val requested = s.resumeSessionId(observedContract)?.takeIf(String::isNotBlank) ?: return@launch
                        if (sprint.isPhysicalSessionDenied(target, requested)) return@launch
                        val resolveDirectoryId =
                            s.attachmentState == AttachmentState.Detached &&
                                observed == null &&
                                s.retainedSubagents.isEmpty()
                        val attached =
                            attachNative(
                                connection,
                                requested,
                                requestId = "",
                                allowResolvedSession = resolveDirectoryId && s.pendingForkSnapshot != requested,
                                aliases = sessionAliases(target, requested),
                                beforeSend = {
                                    if (!mayOpen() ||
                                        s.resumeSessionId(observedContract) != requested ||
                                        sprint.isPhysicalSessionDenied(target, requested)
                                    ) {
                                        throw CancellationException("会话或授权已变化")
                                    }
                                    attemptedResume = true
                                },
                            )
                        if (!mayOpen() ||
                            s.runJob !== coroutineContext[Job] ||
                            s.resumeSessionId(observedContract) != requested ||
                            s.observedNative !== observed ||
                            sprint.isAttachedSessionDenied(target, attached)
                        ) {
                            return@launch
                        }
                        if ((observed != null || s.retainedSubagents.isNotEmpty() || s.forkPreview.isNotEmpty()) &&
                            attached.resumeSessionId != requested
                        ) {
                            throw NativeTurnUnconfirmed()
                        }
                        val sameCandidates =
                            state.sessions.values.filter {
                                it !== s &&
                                    !it.placeholderSid &&
                                    it.hostedRoomKey == null &&
                                    !it.previewUnavailable &&
                                    !it.stale &&
                                    it.botProfile == s.botProfile &&
                                    it.resumeSessionId(attached.contract) == attached.resumeSessionId
                            }
                        val same = sameCandidates.singleOrNull()
                        if (sameCandidates.size > 1) return@launch
                        if (same != null) {
                            val merged =
                                directoryRouter.mergeResolvedAliasShell(s, same) { duplicate ->
                                    duplicate.subagentWatchJob?.cancel()
                                    duplicate.subagentWatchJob = null
                                }
                            if (merged.removedDuplicateKey == null) return@launch
                            persist()
                            observeDirectorySession(same)
                            return@launch
                        }
                        val previousTranscript = s.historySessionId
                        s.useDirectoryAttachment(attached)
                        val reanchoredSource =
                            artifactReconciler.reanchorAfterAttachment(
                                existing = artifactSource,
                                session = s,
                                attached = attached,
                                requestedId = requested,
                                aliases = sessionAliases(target, requested),
                                access = taskAccess,
                                allowCaptureAfterVerifiedResume = true,
                            )
                        sprint.recordAttachmentSnapshot(s.key, attached, target)
                        if (s.pendingForkSnapshot == attached.sessionId) {
                            state.appScope.launch {
                                val confirmed =
                                    withContext(Dispatchers.IO) {
                                        if (auth != state.authGeneration) return@withContext null
                                        try {
                                            ParallelStore(
                                                branchPrefs(s.botProfile),
                                            ).confirmForkSnapshot(attached.sessionId, attached.snapshot)
                                        } catch (_: ParallelFailure) {
                                            // The next explicit open can confirm the receipt without recreating this fork.
                                            null
                                        }
                                    }
                                if (confirmed != null && s.pendingForkSnapshot == attached.sessionId) s.pendingForkSnapshot = null
                            }
                        }
                        state.useSessionDraft(s)
                        if (previousTranscript != s.historySessionId) historyLoader.requestSessionHistory(s)
                        val active = attached.snapshot.activeAdmission(attached.sessionId)
                        val checkpoint =
                            observed ?: active?.let {
                                NativeCheckpoint(attached.snapshot.clean("replay_epoch"), 0L, it.id, maybeAccepted = true)
                            }
                        if (checkpoint == null) {
                            s.queueIdleConfirmed = !attached.snapshot.optBoolean("running")
                            persist()
                            return@launch
                        }
                        observeDirectoryTurn(
                            s,
                            connection,
                            attached,
                            checkpoint,
                            active,
                            reconnect::connected,
                            observeSessionEpoch,
                            artifactSource = reanchoredSource ?: artifactSource,
                        )
                        return@launch
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (s.runJob !== coroutineContext[Job]) return@launch
                        profiles.reportChatRouteFailure(target, error)
                        if (directoryObservationFailed(s, auth, reconnect, error, attemptedResume)) return@launch
                    } finally {
                        val native = s.live?.native
                        if (connection != null && native != null && native.connection === connection) {
                            native.connection = null
                            native.stopCheckedOn = null
                            native.stopping = false
                        }
                        connection?.close()
                    }
                    NativeReconnectWake.pause(reconnect.nextDelayMs())
                }
            }
        s.runJob = job
        job.invokeOnCompletion {
            if (s.runJob === job) {
                s.directoryOpening = false
                s.runJob = null
            }
        }
        job.start()
    }

    val mobileActions =
        rememberMobileActionChat(dashboardAccount, notice = { if (state.logged) state.hint = it }) { profile, newChat ->
            val owner = dashboardAccount ?: return@rememberMobileActionChat null
            val host = MobileActionHost.capture(navigation, profile) ?: return@rememberMobileActionChat null

            fun noBlockingModal(): Boolean =
                !parity.commandPaletteController.visible &&
                    parity.review == null &&
                    parity.stopRequest == null &&
                    !showResults &&
                    openResult == null
            planMobileChat(
                owner,
                profile,
                newChat,
                state,
                profiles,
                sprint,
                inHost = { host.matches(navigation) && noBlockingModal() },
                inChat = {
                    workspace == null &&
                        navigation.page == HomePage.Chat &&
                        navigation.overlay == null &&
                        noBlockingModal()
                },
                privateSession = { canEditTarget(it) && !isSessionDenied(it) && groups.roomForDraft(it.composerSlot) == null },
                privateDraft = { groups.roomForDraft(state.privateDraftSlot(profile)) == null },
            ) {
                if (!host.matches(navigation)) return@planMobileChat
                if (host is MobileActionHost.GrantsPage) {
                    if (!navigation.closeMatchingOverlay(host.page)) return@planMobileChat
                }
                botPreferences.select(profile)
                nextProfile = profile
                persist()
                wave2.closeSplit()
                if (drawer.currentValue != DrawerValue.Closed || drawer.targetValue != DrawerValue.Closed) {
                    scope.launch(start = CoroutineStart.UNDISPATCHED) { drawer.snapTo(DrawerValue.Closed) }
                }
                revealDestinationChat()
            }
        }

    suspend fun startNative(
        s: SessionState,
        text: String,
        key: String,
        restoring: Boolean = false,
        fromQueue: Boolean = false,
        attachments: List<ComposerAttachment> = if (restoring) s.nativePending?.attachments.orEmpty() else s.draftAttachments,
        consumeDraft: Boolean = true,
        onAdmissionOutcome: ((Result<Unit>) -> Unit)? = null,
        displayText: String? = null,
        rewrittenReply: DraftReply? = null,
        singleEntry: LocalQueueAction? = null,
        reviewDelivery: ReviewDelivery? = null,
    ): Boolean {
        if (reviewDelivery != null &&
            (
                !reviewDelivery.canSend() ||
                    reviewDelivery.lane.profile != s.botProfile ||
                    reviewDelivery.lane.submission != key ||
                    s.sessionId != null ||
                    consumeDraft ||
                    restoring ||
                    fromQueue
            )
        ) {
            return false
        }
        val queueRoute = if (fromQueue && !restoring) taskAccess.routeEpoch else null

        fun selectedEntry(): QueuedPrompt? {
            if (singleEntry == null) return s.reviewedQueueHead()
            if (!fromQueue ||
                restoring ||
                state.current !== s ||
                !singleEntry.active(taskAccess, s, sprint.serverQueueHeld[s.key] == true || sprint.serverQueueResuming[s.key] == true)
            ) {
                return null
            }
            return singleEntry.single(s)?.takeIf { it.text == text && it.attachments == attachments }
        }
        if (singleEntry != null && selectedEntry()?.id != key) return false
        if (restoring && s.nativePending?.hasSubmissionRisk != true) return false
        if (s.awaitingDraftCommit && !persist(sync = true)) {
            state.returnedDrafts.warn()
            return false
        }
        if ((text.isBlank() && attachments.isEmpty() && s.nativePending?.uploads?.damaged != true) ||
            key.isBlank() ||
            s.live != null ||
            s.preparingPhonePrompt
        ) {
            return false
        }
        if (!canChat(s.botProfile) && (!restoring || !canDisplayProfile(s.botProfile))) {
            if (!restoring) s.feedback.report(SessionIssue.Access, "当前不可对话，草稿已保留")
            return false
        }
        if (s.previewUnavailable ||
            sprint.isPhysicalSessionDenied(s.botProfile, s.sessionId) ||
            sprint.isPhysicalSessionDenied(s.botProfile, s.storedSessionId) ||
            s.directoryViewOnly ||
            s.placeholderSid ||
            !restoring &&
            !s.hasVerifiedWritableSource(
                state.directory,
                sprint.routinesSnapshots,
                sprint.archivedEntries.values.flatten(),
                state.knownForkLinks,
            )
        ) {
            s.feedback.report(SessionIssue.Access, "此记录仅支持查看，请在绑定 Bot 的会话中发送")
            return false
        }
        s.feedback.resolve(SessionIssue.Access)
        if (!restoring &&
            fromQueue &&
            (
                !s.verifyAutomaticQueue() ||
                    selectedEntry()?.id != key ||
                    sprint.serverQueueHeld[s.key] == true ||
                    sprint.serverQueueResuming[s.key] == true
            )
        ) {
            return false
        }
        if (!restoring && consumeDraft && s.queue.steering?.keptDraft == true) {
            s.queueNotice = "图片插话还在核对中，请稍候"
            return false
        }
        if (!restoring && !fromQueue && s.desktopUnconfirmed) {
            s.desktopUnconfirmed = false
            s.feedback.resolve(SessionIssue.Receipt, "desktop")
        }
        if (!restoring) {
            if (s.nativePending != null) {
                s.feedback.report(SessionIssue.Receipt, "上一条消息还在等待确认，核对前请勿重发", s.lastCreateKey)
                return false
            }
        }
        val opening = s.projectStart
        val projectText = opening?.let { s.input }
        val projectFiles = opening?.let { s.draftAttachments }
        val projectPrompts = opening?.let { botPreferences.prompts(it.project.profile) }
        val startSessionEpoch = sprint.captureSessionEpoch(s.key)
        val startAccess = s.accessRevision
        val startAuth = state.authGeneration
        val startPhysicalSid = s.sessionId
        val startStoredSid = s.storedSessionId
        val artifactSource = if (restoring) null else ReplyArtifactSource.capture(s, taskAccess, wave2.libraryIndex)
        val newSession = startPhysicalSid.isNullOrBlank()
        if (!restoring && s.firstPhoneInput?.belongsTo(accountKey, s.botProfile, startPhysicalSid) != true) {
            s.firstPhoneInput = null
        }
        val needsFirstPhoneInput = newSession || s.firstPhoneInput != null
        val firstTurn = if (restoring) s.nativePending?.firstTurn else s.queue.firstTurn
        if (!restoring &&
            firstTurn != null &&
            (!newSession || !firstTurn.valid || firstTurn.profile != s.botProfile || s.hostedRoomKey != null)
        ) {
            s.feedback.report(SessionIssue.FirstTurn, "请重新选择新会话模型，原稿已保留")
            return false
        }
        val sources =
            when {
                restoring -> s.nativePending?.references
                fromQueue ->
                    s.queue.entries
                        .firstOrNull { it.id == key }
                        ?.references
                consumeDraft -> s.queue.draftReferences
                else -> null
            }
        val reply =
            when {
                restoring -> s.nativePending?.reply
                fromQueue ->
                    s.queue.entries
                        .firstOrNull { it.id == key }
                        ?.reply
                consumeDraft -> s.queue.draftReply
                else -> rewrittenReply
            }
        if (!restoring &&
            reply != null &&
            (
                !reply.matches(s.botProfile, startPhysicalSid) ||
                    !wave2.hermesFeatures(api).structuredReply ||
                    chatContracts[s.botProfile] != NativeChatContract.SessionAuthority ||
                    displayText != null
            )
        ) {
            if (fromQueue) s.saveComposer(s.queue.copy(paused = true))
            s.feedback.report(SessionIssue.Sources, "未能核实原消息引用，草稿已保留。可改用文字引用")
            return false
        }
        if (!restoring &&
            sources != null &&
            (
                newSession ||
                    sources.target != s.referenceDestination(state.directory) ||
                    !referenceAccess.allowed(sources) ||
                    chatContracts[s.botProfile] == NativeChatContract.PlainDesktop ||
                    displayText != null
            )
        ) {
            if (fromQueue) s.saveComposer(s.queue.copy(paused = true))
            s.feedback.report(SessionIssue.Sources, "无法核实会话引用，请检查来源或移除引用后再发送")
            return false
        }
        val resumingPausedComposer = fromQueue && singleEntry == null && newSession && state.composer === s
        var locationUse = s.nativePending?.locationUse
        var phonePromptFingerprint = s.nativePending?.phonePromptFingerprint
        var phonePromptFirst = s.nativePending?.phonePromptFirst ?: false
        var ordinaryPhonePreview: PhonePromptPreview? = null
        var ordinaryPhonePromptFingerprint: String? = null
        val clearDraft = consumeDraft && !fromQueue && !restoring
        val initialEditorText = s.composerEditor.text
        val boundMobileRequest = if (!restoring) mobileActions?.temporaryNewChatRequest(s) else null
        val initialMobileDraft: ComposerCommandDraft? =
            if (boundMobileRequest != null && clearDraft) {
                ComposerCommandDraft(s) {
                    state.logged &&
                        state.authGeneration == startAuth &&
                        state.current === s &&
                        (state.composer === s || state.sessions[s.key] === s) &&
                        canEditTarget(s) &&
                        !isSessionDenied(s)
                }
            } else {
                null
            }
        val activeMobileActions = mobileActions
        val startBotProfile = s.botProfile
        val mobileSendOwnership: MobileTemporarySendOwnership? =
            if (boundMobileRequest != null && activeMobileActions != null && dashboardAccount != null && startBotProfile != null) {
                MobileTemporarySendOwnership(
                    controller = activeMobileActions,
                    request = boundMobileRequest,
                    session = s,
                    submitKey = key,
                    plan = boundMobileRequest.plan,
                    owner = dashboardAccount,
                    profile = startBotProfile,
                )
            } else {
                null
            }
        if (boundMobileRequest != null && activeMobileActions != null) {
            val waitResult =
                if (boundMobileRequest.isReceiverReady) {
                    TemporaryFirstSendWaitResult.READY
                } else {
                    s.preparingPhonePrompt = true
                    try {
                        activeMobileActions.awaitTemporaryFirstSendReady(boundMobileRequest, s)
                    } finally {
                        s.preparingPhonePrompt = false
                    }
                }
            if (waitResult != TemporaryFirstSendWaitResult.READY) {
                if (state.logged && state.authGeneration == startAuth && state.current === s) {
                    state.hint = "手机接收未就绪或已停止，草稿已保留。"
                }
                return false
            }
            val targetValidAfterWait =
                state.logged &&
                    state.authGeneration == startAuth &&
                    s.accessRevision == startAccess &&
                    s.botProfile == mobileSendOwnership?.profile &&
                    (state.composer === s || state.sessions[s.key] === s) &&
                    s.sessionId == startPhysicalSid &&
                    s.storedSessionId == startStoredSid &&
                    sprint.isSessionEpochCurrent(s.key, startSessionEpoch) &&
                    canChat(s.botProfile) &&
                    !isSessionDenied(s) &&
                    !s.directoryViewOnly &&
                    !s.placeholderSid &&
                    !s.previewUnavailable &&
                    s.live == null &&
                    s.nativePending == null &&
                    roomSlot(s)?.let(groups::roomForDraft) == null &&
                    s.hasVerifiedWritableSource(
                        state.directory,
                        sprint.routinesSnapshots,
                        sprint.archivedEntries.values.flatten(),
                        state.knownForkLinks,
                    ) &&
                    (initialMobileDraft == null || initialMobileDraft.current()) &&
                    mobileSendOwnership?.verifyBeforeSlotMove(dashboardAccount) == true
            if (!targetValidAfterWait) {
                if (state.logged && state.authGeneration == startAuth) {
                    s.feedback.report(SessionIssue.Sending, "草稿或手机接收状态已变化，原稿已保留")
                }
                return false
            }
        }
        val phonePrompt =
            s.nativePending?.phonePrompt ?: run {
                if (s.botProfile?.let(chatContracts::get) == NativeChatContract.PlainDesktop) return@run ""
                val auth = startAuth
                val originalSession = startPhysicalSid
                s.preparingPhonePrompt = true
                try {
                    val profile = s.botProfile ?: return false
                    val settings = botPreferences.prompts(profile)
                    val snapshot =
                        preparePhonePrompt(activity, settings, first = needsFirstPhoneInput) { preview ->
                            ordinaryPhonePreview = preview
                            ordinaryPhonePromptFingerprint = settings.snapshotFingerprint(first = false)
                        }
                    if (s.botProfile != profile || settings != botPreferences.prompts(profile)) {
                        if (!restoring) s.feedback.report(SessionIssue.Sending, "目标或提示词设置已变更，请核对草稿")
                        return false
                    }
                    locationUse = snapshot.locationUse
                    phonePromptFingerprint = settings.snapshotFingerprint(needsFirstPhoneInput)
                    phonePromptFirst = needsFirstPhoneInput
                    if (!canDisplayProfile(s.botProfile) || !canChat(s.botProfile)) {
                        if (!restoring) s.feedback.report(SessionIssue.Access, REVOKED_BOT_HISTORY_ERROR)
                        return false
                    }
                    val currentHead = selectedEntry()
                    val queueHeadValid =
                        currentHead != null &&
                            currentHead.id == key &&
                            currentHead.text == text &&
                            currentHead.attachments == attachments &&
                            currentHead.references == sources &&
                            currentHead.reply == reply
                    val queueInvalid =
                        fromQueue &&
                            (
                                !queueHeadValid ||
                                    (
                                        !resumingPausedComposer &&
                                            singleEntry == null &&
                                            (s.queue.paused || !s.verifyAutomaticQueue())
                                    )
                            )
                    if (!state.logged ||
                        state.authGeneration != auth ||
                        s.accessRevision != startAccess ||
                        (state.composer !== s && state.sessions[s.key] !== s) ||
                        s.sessionId != originalSession ||
                        s.storedSessionId != startStoredSid ||
                        !sprint.isSessionEpochCurrent(s.key, startSessionEpoch) ||
                        isSessionDenied(s) ||
                        s.directoryViewOnly ||
                        s.placeholderSid ||
                        !s.hasVerifiedWritableSource(
                            state.directory,
                            sprint.routinesSnapshots,
                            sprint.archivedEntries.values.flatten(),
                            state.knownForkLinks,
                        ) ||
                        s.live != null ||
                        s.nativePending != null ||
                        roomSlot(s)?.let(groups::roomForDraft) != null ||
                        queueInvalid
                    ) {
                        return false
                    }
                    snapshot.forMessage(attachments.any { it.isImage })
                } finally {
                    s.preparingPhonePrompt = false
                }
            }
        if (!state.logged ||
            reviewDelivery?.canSend() == false ||
            state.authGeneration != startAuth ||
            s.accessRevision != startAccess ||
            (!canChat(s.botProfile) && (!restoring || !canDisplayProfile(s.botProfile))) ||
            !sprint.isSessionEpochCurrent(s.key, startSessionEpoch) ||
            s.sessionId != startPhysicalSid ||
            s.storedSessionId != startStoredSid ||
            isSessionDenied(s) ||
            s.directoryViewOnly ||
            s.placeholderSid ||
            !restoring &&
            !s.hasVerifiedWritableSource(
                state.directory,
                sprint.routinesSnapshots,
                sprint.archivedEntries.values.flatten(),
                state.knownForkLinks,
            )
        ) {
            return false
        }
        if (!restoring && firstTurn != s.queue.firstTurn) {
            s.feedback.report(SessionIssue.FirstTurn, "模型选择已变化，请重新发送")
            return false
        }
        if (!restoring && consumeDraft && !fromQueue && (sources != s.queue.draftReferences || reply != s.queue.draftReply)) return false
        val ready =
            if (opening != null) {
                val owner = opening.project.profile
                if (!newSession ||
                    restoring ||
                    fromQueue ||
                    sources != null ||
                    s.queue != ComposerQueue(firstTurn = firstTurn) ||
                    navigation.page != HomePage.Chat ||
                    state.current !== s
                ) {
                    return false
                }
                s.preparingPhonePrompt = true
                s.projectIssue = null
                try {
                    opening.prepare(
                        api.nativeGateway,
                        sprint.sessionControl,
                        prefs,
                        profiles,
                        attachments.isNotEmpty(),
                        firstTurn = firstTurn,
                        current = {
                            state.logged &&
                                state.authGeneration == startAuth &&
                                state.sessions[s.key] === s &&
                                state.current === s &&
                                navigation.page == HomePage.Chat &&
                                s.projectStart === opening &&
                                s.botProfile == owner &&
                                s.sessionId == null &&
                                s.storedSessionId == null &&
                                s.live == null &&
                                s.nativePending == null &&
                                canChat(owner) &&
                                !isSessionDenied(s) &&
                                !sprint.isDirectoryDenied(owner) &&
                                sprint.isSessionEpochCurrent(s.key, startSessionEpoch) &&
                                s.queue == ComposerQueue(firstTurn = firstTurn) &&
                                s.input == projectText &&
                                s.draftAttachments == projectFiles &&
                                botPreferences.prompts(owner) == projectPrompts
                        },
                        allowed = { attached ->
                            !sprint.isAttachedSessionDenied(owner, attached) &&
                                state.sessions.values.none { other ->
                                    other !== s &&
                                        other.botProfile == owner &&
                                        (other.sessionId == attached.resumeSessionId || other.historySessionId == attached.storedSessionId)
                                }
                        },
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (failure is ApiException && failure.httpCode == 401) {
                        handle401(startAuth)
                    } else if (state.authGeneration == startAuth && s.projectStart === opening) {
                        s.projectIssue =
                            when {
                                failure is ProjectOpeningError -> failure.message
                                failure is FirstTurnMismatch -> failure.message
                                failure is ApiException &&
                                    failure.httpCode == 403 ||
                                    failure is NativeGatewayRpcException &&
                                    failure.code == 4003 -> "已无法访问项目或新会话，原稿已保留"
                                failure is NativeGatewayRpcException -> "服务器未接受项目建聊请求，原稿已保留"
                                else -> "未核实新会话，请重试，原稿已保留"
                            }
                    }
                    return false
                } finally {
                    s.preparingPhonePrompt = false
                }
            } else {
                null
            }
        if (queueRoute != null &&
            (
                taskAccess.routeEpoch != queueRoute ||
                    sprint.serverQueueHeld[s.key] == true ||
                    sprint.serverQueueResuming[s.key] == true ||
                    selectedEntry()?.id != key
            )
        ) {
            return false
        }
        val remainingBase =
            when {
                singleEntry != null -> singleEntry.remainingAfterSingle()
                fromQueue -> s.queue.remove(key).copy(firstTurn = null)
                consumeDraft && !restoring -> s.queue.clearSources().copy(firstTurn = null)
                newSession && !restoring && firstTurn != null -> s.queue.copy(firstTurn = null)
                else -> s.queue
            }
        // 常驻新建槽位在 followSubmission 迁走前仍保持 paused=true（有剩余项时），避免两行间退进程留下未暂停的新建队列
        val remaining =
            if (resumingPausedComposer && remainingBase.entries.isNotEmpty()) {
                remainingBase.copy(paused = true)
            } else if (resumingPausedComposer) {
                remainingBase.copy(paused = false)
            } else {
                remainingBase
            }
        if (clearDraft && initialMobileDraft != null && !initialMobileDraft.current()) {
            s.feedback.report(SessionIssue.Sending, "草稿或会话已变化，原稿已保留")
            return false
        }
        if (mobileSendOwnership != null && !mobileSendOwnership.verifyBeforeSlotMove(dashboardAccount)) {
            if (state.logged && state.authGeneration == startAuth) {
                state.hint = "手机接收已停止或状态已变化，草稿已保留。"
            }
            return false
        }
        val nextText = if (clearDraft && s.composerEditor.text === initialEditorText && s.input.trim() == text.trim()) "" else s.input
        val nextFiles = if (clearDraft) s.draftAttachments - attachments.toSet() else s.draftAttachments
        val writeEditor: (SharedPreferences.Editor) -> Unit = { s.writeComposerCheckpoint(it, remaining, nextText, nextFiles) }
        if (newSession && ready == null && !restoring) {
            val previousDraftTableRaw = prefs.getString(KEY_DRAFT, null)
            if (!persistDraft(
                    key,
                    text,
                    key,
                    native = true,
                    attachments = attachments,
                    profile = s.botProfile,
                    phonePrompt = phonePrompt,
                    phonePromptFingerprint = phonePromptFingerprint,
                    phonePromptFirst = phonePromptFirst,
                    locationUse = locationUse,
                    fromQueue = fromQueue,
                    firstTurn=firstTurn,
                    separateDraft = !consumeDraft,
                    editComposer = writeEditor,
                )
            ) {
                rollbackDraftSessionSend(prefs, s, fromQueue, previousDraftTableRaw)
                s.feedback.report(SessionIssue.DraftStore, "发送记录未能保存，请检查手机存储", "send")
                return false
            }
            s.setSavedComposer(remaining, nextText, nextFiles)
        }
        val now = System.currentTimeMillis()
        val visibleUserText =
            sources?.takeIf { it.valid }?.message(text, s.nativePending?.legacyInputFormat == true)
                ?: displayText?.takeIf(String::isNotBlank) ?: text
        val user =
            ChatMsg(
                "user",
                listOf(Part.Text(visibleUserText)),
                localSubmissionId = key,
                replyTo = reply?.message,
                sentAt =
                    s.nativePending?.inputSentAt?.takeIf { it > 0L }
                        ?: s.updatedAt.takeIf { restoring && it > 0L } ?: now,
                attachmentNames = attachments.map { it.name },
                attachmentIds = attachments.map { it.id },
            )
        s.lastCreateKey = key
        state.followSubmission(s)
        if (resumingPausedComposer && s.queue.entries.isNotEmpty() && s.queue.paused) {
            s.saveComposer(s.queue.copy(paused = false))
        }
        s.pendingText = text
        val checkpoint =
            s.nativePending ?: NativeCheckpoint(
                fromQueue = fromQueue,
                separateDraft = !consumeDraft,
                attachments = attachments,
                phonePrompt = phonePrompt,
                phonePromptFingerprint = phonePromptFingerprint,
                phonePromptFirst = phonePromptFirst,
                locationUse = locationUse,
                references = sources,
                reply = reply,
                placement = ready?.start?.placement,
                firstTurn = firstTurn,
                inputSentAt = now,
                inputAfterRow = if (newSession) 0L else s.messages.maxOfOrNull { it.serverId ?: 0L }?.takeIf { it > 0L },
            )
        s.nativePending = checkpoint
        if (ready != null) {
            if (ready.attached.contract == NativeChatContract.SessionAuthority) {
                s.firstPhoneInput = FirstPhoneInput.created(accountKey, ready.start.project.profile, ready.attached.sessionId, key)
            }
            if (!state.admitProject(prefs, s, ready, remaining, nextText, nextFiles) { persist(sync = true, editComposer = it) }) {
                ready.connection.close()
                s.firstPhoneInput = null
                s.nativePending = null
                s.lastCreateKey = ""
                s.pendingText = ""
                return false
            }
            chatContracts[ready.start.project.profile] = ready.connection.contract
        } else if (!newSession && !restoring) {
            if (!persist(sync = true, editComposer = writeEditor)) {
                rollbackExistingSessionSend(prefs, s, fromQueue) { edit -> persist(sync = false, editComposer = edit) }
                s.feedback.report(SessionIssue.DraftStore, "发送记录未能保存，请检查手机存储", "send")
                return false
            }
            s.setSavedComposer(remaining, nextText, nextFiles)
        }
        s.pendingInquiry = null
        if (!restoring) {
            s.feedback.resolve(SessionIssue.DraftStore, "send")
            s.feedback.resolve(SessionIssue.FirstTurn)
            if (consumeDraft) {
                s.feedback.resolve(SessionIssue.Sources)
                if (!fromQueue) s.feedback.draftSubmitted(s.queue.entries)
                s.feedback.resolve(SessionIssue.Sending, key)
            }
        }
        if (!restoring) s.localMessageActivityAt = now
        if (attachments.isNotEmpty()) sprint.rememberSentAttachments(s.key, attachments, attachmentStore, s.botProfile)
        if (!restoring) s.updatedAt = now
        val turn = LiveTurn(createKey = key)
        turn.artifactSource = artifactSource
        turn.native =
            NativeTurnStream(checkpoint).also { stream ->
                stream.ordinaryPhonePreview = ordinaryPhonePreview
                stream.ordinaryPhonePromptFingerprint = ordinaryPhonePromptFingerprint
                stream.userMessage = user
                stream.onInputEvidence = { if (s.live === turn) s.reconcileLiveInput() }
                bindPhoneControlAutoApproval(stream, s, turn)
            }
        s.live = turn
        s.invalidateStaleStop(turn)
        s.reconcileLiveInput()
        s.queueIdleConfirmed = false
        if (restoring) {
            // No call to session.resume, no new prompt, upload, sensor reading or queue dispatch.
            inspectInterrupted(s, turn, manual = false)
            return true
        }
        foregroundReplies.started(s, turn, restoring)
        connectNative(
            s,
            turn,
            onAdmissionOutcome = onAdmissionOutcome,
            expectedSessionEpoch = startSessionEpoch,
            prepared = ready,
            singleEntry = singleEntry,
            queueRoute = queueRoute,
            reviewDelivery = reviewDelivery,
            mobileSendOwnership = mobileSendOwnership,
        )
        return true
    }

    fun applyLocalRewind(
        target: SessionState,
        targetMessageId: Long,
        newHeadId: Long?,
    ) {
        target.live?.takeIf { it.finished }?.let { commitTurn(target, it) }
        target.applyLocalRewindState(targetMessageId, newHeadId)
        val rewindSessionKeys = target.knownSessionKeys()
        historyLoader.invalidateSessionReads(rewindSessionKeys)
        clearSearchMatchesForKeys(rewindSessionKeys, setOf(target.key))
        if (rewindSessionKeys.isNotEmpty()) {
            localSearch.updateIndex(state.appScope) {
                for (storedId in rewindSessionKeys) {
                    pruneAfterRewind(storedId, targetMessageId, newHeadId)
                }
            }
        }
    }

    suspend fun submitRewoundTurn(
        target: SessionState,
        submissionId: String,
        draft: String,
        attachments: List<ComposerAttachment>,
        reply: DraftReply?,
    ) {
        target.live?.takeIf { it.finished }?.let { commitTurn(target, it) }
        val admission = CompletableDeferred<Result<Unit>>()
        val started =
            startNative(
                target,
                draft,
                submissionId,
                attachments = attachments,
                consumeDraft = false,
                onAdmissionOutcome = admission::complete,
                rewrittenReply = reply,
            )
        ensureRewoundSubmitStarted(started)
        val outcome = admission.await()
        if (outcome.isFailure) {
            throw outcome.exceptionOrNull()
                ?: ApiException("历史已回退，新消息提交结果待核对，原草稿已保留", maybeAccepted = true)
        }
    }

    fun sendGroup(
        s: SessionState,
        text: String,
        files: List<ComposerAttachment>,
        consumeDraft: Boolean,
        finishEdit: (Boolean) -> Unit = {},
    ): Boolean {
        val slot = roomSlot(s) ?: return false
        val sourceRoom = groups.roomForDraft(slot) ?: return false
        val position = groups.reading(sourceRoom)
        val previous = groups.pending(sourceRoom)
        val newSend = previous == null
        val attempt =
            GroupSendAttempt(
                previous?.takeIf {
                    it.consumeDraft == consumeDraft && it.sameDraft(text, files)
                },
            )
        if (s.groupSending || (text.isBlank() && files.isEmpty())) return false
        val auth = state.authGeneration
        s.groupSending = true
        scope.launch {
            var accepted = false
            try {
                val confirmed = groups.send(slot, text, files, attempt, consumeDraft = consumeDraft)
                if (auth != state.authGeneration || !state.logged) return@launch
                accepted = true
                if (consumeDraft) {
                    val remainingText = if (s.input.trim() == text.trim()) "" else s.input
                    check(s.saveComposer(s.queue, remainingText, s.draftAttachments - files.toSet())) { "原草稿未能更新，可重新确认发送" }
                }
                val wasCurrent = state.current === s
                groups.bind(confirmed.key, confirmed)
                val target = state.groupSession(confirmed.key, confirmed.profile, s)
                if (wasCurrent) state.currentKey = target.key
                groups.finishSend(confirmed.key)
                s.feedback.resolve(SessionIssue.Group)
                target.feedback.resolve(SessionIssue.Group)
                if (wasCurrent && newSend && requestedGroupEvent == null && groups.reading(confirmed) == position) {
                    // Recomposition can replace the list when the reply banner and keyboard close.
                    // Clear the previous anchor before that new list takes its initial position.
                    groups.saveReading(confirmed, null, 0)
                    target.groupSentRevision++
                }
                if (slot != confirmed.key) groups.bind(slot, null)
                persist()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (auth == state.authGeneration) {
                    if (error is ApiException && error.httpCode == 401) {
                        handle401(auth)
                    } else {
                        s.feedback.report(SessionIssue.Group, attempt.notice(error, files))
                    }
                }
            } finally {
                s.groupSending = false
                finishEdit(accepted)
            }
        }
        return true
    }

    suspend fun sendDroppedPhoto(
        s: SessionState,
        file: ComposerAttachment,
    ): Boolean {
        if (!state.logged || (state.composer !== s && state.sessions[s.key] !== s)) return false
        if (!canDisplayProfile(s.botProfile)) {
            s.feedback.report(SessionIssue.Access, REVOKED_BOT_HISTORY_ERROR)
            return false
        }
        if (roomSlot(s)?.let(groups::roomForDraft) != null) return sendGroup(s, "", listOf(file), false)
        return when (s.photoDropDelivery()) {
            PhotoDropDelivery.Send -> {
                s.live?.takeIf { it.finished }?.let { commitTurn(s, it) }
                startNative(s, "", Api.newIdempotencyKey(), attachments = listOf(file), consumeDraft = false)
            }
            PhotoDropDelivery.Queue -> s.enqueuePrompt("", attachments = listOf(file), consumeDraft = false)
            PhotoDropDelivery.Unavailable -> {
                s.queueNotice = "当前会话暂时无法发送图片，可先加入输入框"
                false
            }
        }
    }

    fun send(
        s: SessionState,
        text: String,
        fromEditor: Boolean = false,
        rememberInput: Boolean = false,
    ) {
        if (s.queue.hasSources && (!fromEditor || roomSlot(s)?.let(groups::roomForDraft) != null)) {
            s.feedback.report(SessionIssue.Sources, "请先处理输入框中的会话引用")
            return
        }
        if (roomSlot(s)?.let(groups::roomForDraft) != null) {
            sendGroup(s, text.trim(), s.draftAttachments, true)
            return
        }
        if (!canChat(s.botProfile)) {
            s.feedback.report(SessionIssue.Access, "当前不可对话，草稿已保留")
            return
        }
        val onlyDrafts = s.onlySavedFirstDrafts
        if (!s.canSubmitInDirectory() || (s.queue.paused && !onlyDrafts)) return
        if (s.queue.entries.isNotEmpty() && !onlyDrafts) {
            s.enqueuePrompt(text)
            return
        }
        val history =
            if (rememberInput &&
                fromEditor &&
                !s.queue.hasSources &&
                s.draftAttachments.isEmpty() &&
                s.input.trim() == text.trim() &&
                s.projectStart == null &&
                s.pendingInquiry == null
            ) {
                inputHistoryFor(s)
            } else {
                null
            }
        val rememberAccepted = history?.afterAcceptance(text)
        val skipped = history?.omission(text)
        val historyRevision = history?.revision
        val access = s.accessRevision
        val profile = s.botProfile
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            startNative(s, text.trim(), Api.newIdempotencyKey(), onAdmissionOutcome = { result ->
                if (result.isSuccess &&
                    s.accessRevision == access &&
                    s.botProfile == profile &&
                    !isSessionDenied(s)
                ) {
                    if (rememberAccepted != null) scope.launch { rememberAccepted() }
                    if (skipped != null &&
                        history != null &&
                        history.active() &&
                        history.revision == historyRevision &&
                        state.current === s &&
                        s.queueNotice == null
                    ) {
                        s.queueNotice = skipped
                    }
                }
            })
        }
    }

    fun stop(
        s: SessionState,
        turn: LiveTurn,
    ) {
        if (!state.logged ||
            state.sessions[s.key] !== s ||
            isSessionDenied(s) ||
            !canDisplayProfile(s.botProfile) ||
            s.live !== turn ||
            turn.finished ||
            s.directoryViewOnly ||
            s.replacement.writing
        ) {
            return
        }
        val native = turn.native ?: return
        if (native.stopping || native.held != null || !s.holdWaitingForStop(turn)) return
        // Before hand-off the local coroutine is the only possible writer. Once uncertain,
        // keep its receipt reader alive and block any new submission until explicit review.
        if (s.stillBeforeSubmission(turn)) {
            val saved = s.nativePending ?: return
            s.runJob?.cancel()
            if (s.nativePending === saved && s.stillBeforeSubmission(turn)) {
                finishNative(
                    s,
                    turn,
                    NativeCompletion("cancelled"),
                    refusal = ApiException("已停止发送，原稿已保留", maybeAccepted = false),
                )
            }
            return
        }
        val previous = s.feedback.pendingStop()
        val record = if (previous == null) StopRecord.capture(s, turn) else StopRecord.read(previous.operation)
        if (record == null || !record.belongsTo(s, turn)) {
            s.feedback.resolve(SessionIssue.Stop)
            s.feedback.report(SessionIssue.StopOutcome, if (previous == null) STOP_UNKNOWN else STOP_CHANGED)
            return
        }
        val key = previous?.operation ?: record.key()
        val connection = native.connection
        val desktop = connection?.contract == NativeChatContract.PlainDesktop
        val target = connection?.let { record.verifiedExecution(s, turn, it) }
        val confirmed = previous == null || s.stopAction(turn) == "重试停止"
        native.stopCheckedOn = null
        // Revoke before any receipt review, including a stop in the offline
        // gap after the old transport closed. Do not infer a turn from a sid.
        if (target != null) connection?.stopPhoneWork(target)
        if (record.canRevokePhone()) blockStoppedPhoneTurn(s, record)
        s.feedback.report(SessionIssue.Stop, STOP_UNKNOWN, key)
        if (!confirmed ||
            connection == null ||
            !canChat(s.botProfile) ||
            connection.subscription?.sessionId != record.sid ||
            target == null &&
            !desktop
        ) {
            when {
                connection != null && !desktop -> native.checkStopReceipt()
                s.runJob?.isActive == true -> NativeReconnectWake.fire()
                s.observedNative != null -> inspectInterrupted(s, turn, manual = true)
                s.nativePending?.hasSubmissionRisk == true -> inspectInterrupted(s, turn, manual = true)
                else -> s.feedback.report(SessionIssue.Stop, "本机待发已暂停，请查阅原会话确认任务状态", key)
            }
            return
        }
        val auth = state.authGeneration
        val access = s.accessRevision
        val sessionEpoch = sprint.captureSessionEpoch(s.key)
        val grant =
            if (profiles.directoryVerified) {
                profiles.avatarGrant(record.profile)
            } else {
                null
            }
        if (grant == null) {
            when {
                !desktop -> native.checkStopReceipt()
                s.runJob?.isActive == true -> NativeReconnectWake.fire()
                s.observedNative != null -> inspectInterrupted(s, turn, manual = true)
                s.nativePending?.hasSubmissionRisk == true -> inspectInterrupted(s, turn, manual = true)
                else -> s.feedback.report(SessionIssue.Stop, "本机待发已暂停，请查阅原会话确认任务状态", key)
            }
            return
        }
        val stopIssue = s.feedback.pendingStop()
        native.stopping = true
        native.notice = null
        scope.launch {
            fun retained() =
                state.logged &&
                    state.authGeneration == auth &&
                    state.sessions[s.key] === s &&
                    s.accessRevision == access &&
                    sprint.isSessionEpochCurrent(s.key, sessionEpoch) &&
                    profiles.canReceiveChat(record.profile, grant) &&
                    !isSessionDenied(s) &&
                    s.botProfile == record.profile &&
                    s.sessionId == record.sid

            fun current() =
                retained() &&
                    record.belongsTo(s, turn) &&
                    native.connection === connection &&
                    connection.subscription?.sessionId == record.sid &&
                    !s.replacement.writing &&
                    s.feedback.pendingStop() === stopIssue
            try {
                if (!current()) return@launch
                val holdQueue = sprint.serverQueueSupportsHold[s.key] == true
                val temporary =
                    connection.interruptTurn(record.sid, record.generation, holdQueue = holdQueue) {
                        if (!current() ||
                            !canChat(record.profile) ||
                            !desktop &&
                            (target == null || record.verifiedExecution(s, turn, connection) != target)
                        ) {
                            throw NativeTurnUnconfirmed()
                        }
                    }
                if (current()) s.feedback.report(SessionIssue.Stop, STOP_SENT, key)
                if (temporary &&
                    retained() &&
                    (s.live === turn || turn.finished && s.live == null) &&
                    sprint.serverQueueResuming[s.key] != true
                ) {
                    sprint.serverQueueHeld[s.key] = true
                    sprint.serverQueueError[s.key] = TEMPORARY_HOLD_NOTICE
                    s.feedback.report(SessionIssue.StopOutcome, TEMPORARY_HOLD_NOTICE, key)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (current() && !desktop) native.checkStopReceipt()
            } finally {
                if (native.connection === connection) native.stopping = false
            }
        }
    }

    fun retryLast(
        s: SessionState,
        confirmReplay: Boolean = false,
    ) {
        val location = taskAccess.locate(s) ?: return
        val turn = s.live ?: return
        val action = turn.native?.recoveryAction ?: return
        if (taskAccess.actionable(location) !== s || turn.finished || state.current !== s) return
        if (turn.native?.reviewHeldTurn() == true) return
        if (action == NativeRecoveryAction.BeforeAdmission) {
            val ticket = parity.errorRecoveryController.recoveries.ticket(s, taskAccess)
            val savedPrompt = s.nativePending
            val targetProfile = s.botProfile
            if (savedPrompt != null &&
                !savedPrompt.hasSubmissionRisk &&
                savedPrompt.phonePrompt.isNotBlank() &&
                targetProfile != null &&
                !botPreferences
                    .prompts(targetProfile)
                    .matchesPromptSnapshot(
                        savedPrompt.phonePrompt,
                        savedPrompt.phonePromptFingerprint,
                        savedPrompt.phonePromptFirst,
                    )
            ) {
                if (ticket != null) {
                    parity.errorRecoveryController.scheduler.tasks.value
                        .filter { it.isActive && ticket.sameOperation(it) }
                        .forEach { parity.errorRecoveryController.cancelArmedRetry(it.taskId) }
                    parity.errorRecoveryController.recoveries.dismiss(ticket)
                }
                s.queueNotice = "手机附加说明或自定义块设置已变更，原稿、附件与引用已保留，请核对后重新发送。"
                return
            }
            if (!taskAccess.maySubmit(location) ||
                !s.stillBeforeSubmission(turn) ||
                ticket != null &&
                parity.errorRecoveryController.scheduler.tasks.value
                    .any { it.isActive && ticket.sameOperation(it) }
            ) {
                s.queueNotice = "请先核对原任务和预约状态。"
                return
            }
        } else if (s.observedNative == null && s.nativePending?.hasSubmissionRisk != true) {
            s.queueNotice = "发送状态已变化。请检查原稿。"
            return
        }
        if (s.observedNative != null ||
            action == NativeRecoveryAction.Reconnect ||
            action == NativeRecoveryAction.RetryMessage &&
            !confirmReplay
        ) {
            inspectInterrupted(s, turn, manual = true)
        } else {
            connectNative(
                s,
                turn,
                retrySubmission =
                    confirmReplay && action == NativeRecoveryAction.RetryMessage && s.feedback.pendingStop() == null,
            )
        }
    }

    fun toggleHistoryPart(
        s: SessionState,
        msgIndex: Int,
        partIndex: Int,
    ) {
        val list = s.displayHistory.toMutableList()
        val m = list.getOrNull(msgIndex) ?: return
        val parts = m.parts.toMutableList()
        val part = parts.getOrNull(partIndex) ?: return
        parts[partIndex] = togglePartDetail(part, displaySettings.choice)
        list[msgIndex] = m.copy(parts = parts)
        if (s.showingPreview) s.cachedPreview = list else s.messages = list
    }

    fun toggleTimelinePart(
        s: SessionState,
        row: SubagentTimelineMessage,
        partIndex: Int,
    ) {
        row.sourcePart(s.displayHistory, partIndex)?.let { (messageIndex, sourceIndex) -> toggleHistoryPart(s, messageIndex, sourceIndex) }
    }

    // ------------------------------------------------------------ 会话切换

    /**
     * ＋：开一个新会话并切过去（§用户需求 1）。
     * 旧会话的 run / 订阅 / 内容全部保持不动，绝不取消。
     */
    fun newChat() {
        state.newChatFor(nextRoute(), bindInitial = groups.roomForDraft(state.composer.composerSlot) == null)
        persist()
    }

    fun openBotDraft(
        target: String,
        expectedAuth: Int,
        returnTo: HermesWorkspace.Settings? = null,
    ) {
        if (state.authGeneration != expectedAuth || !state.logged) return
        if (!profiles.canStartChat(target)) {
            state.hint = "此 Bot 暂时不可对话，请刷新名单"
            return
        }
        val draft = state.newChatFor(target, bindInitial = groups.roomForDraft(state.composer.composerSlot) == null)
        if (draft.botProfile != target) return
        botPreferences.select(target)
        nextProfile = target
        persist()
        revealDestinationChat()
        navigation.botReturn = returnTo
    }

    fun draftForGroup(room: HostedGroupRoom): SessionState {
        groups.bind(room.key, room)
        val pending = state.composer.takeIf { groups.roomForDraft(it.composerSlot)?.key == room.key }
        return state.groupSession(room.key, room.profile, pending)
    }

    fun selectGroup(target: SessionState) {
        state.currentKey = target.key
        persist()
    }

    fun openGroup(room: HostedGroupRoom) = selectGroup(draftForGroup(room))

    fun showMeeting(
        origin: WorkgroupOrigin,
        suggested: WorkgroupProposal?,
    ) {
        val linked = workgroupStore.destination(origin.key)
        if (linked != null && origin.editing == null) {
            val existing = groups.roomForDraft(linked)
            if (existing != null && existing.members.isNotEmpty() && canDisplayProfile(existing.profile)) {
                openGroup(existing)
            } else {
                state.hint = "这次提议对应的工作群已不可访问"
            }
            return
        }
        meetingOrigin = origin
        meetingPlan = workgroupStore.plan(origin.key) ?: origin.editing?.let { workgroupStore.plan(it.key) } ?: suggested
        meetingPlan?.let { workgroupStore.save(origin.key, it) }
        if (origin.editing != null && !workgroupStore.hasMaterials(origin.key)) {
            workgroupStore.saveMaterials(origin.key, origin.localFiles)
        }
        inviteGroup = true
    }

    fun updateMeeting(plan: WorkgroupProposal?) {
        val origin = meetingOrigin ?: return
        workgroupStore.save(origin.key, plan)
        meetingPlan = plan
    }

    fun prepareMeeting(
        candidate: HostedGroupRoom,
        plan: WorkgroupProposal,
    ) {
        val origin = requireNotNull(meetingOrigin)
        val id = origin.editing?.id ?: workgroupStore.draftId(origin.key, candidate.id)
        val room =
            candidate.copy(
                id = id,
                name = "${plan.project.trim()} · ${plan.stage.label}",
                workroom = true,
                updatedAt = System.currentTimeMillis(),
            )
        val bound = groups.roomForDraft(room.key)
        check(bound?.created != true && groups.pending(room) == null) { "已有建群请求，请先确认上次发送结果" }
        val target = state.groupSession(room.key, room.profile)
        val previous = workgroupStore.plan(room.key)
        val opening = plan.openingForDraft(target.input, previous)
        val files = workgroupStore.materials(origin.key)
        groupAttachmentError(files)?.let { throw IllegalArgumentException(it) }
        check(target.saveComposer(target.queue, opening, files)) { "首条群消息未能保存" }
        groups.bind(room.key, room)
        workgroupStore.link(origin.key, room, plan)
        workgroupStore.releaseMaterials(origin.key)
        state.currentKey = target.key
        if (origin.key.startsWith("inbox:")) revealDestinationChat()
        persist()
    }

    /** 只改“当前显示哪个会话”，不碰任何事件流 */
    fun switchTo(key: String) {
        if (key == state.currentKey) return
        val target = state.sessions[key] ?: state.composer.takeIf { it.key == key } ?: return
        // 离开的会话：建会话窗口留下的 s:<key> 槽位不再对应当前输入语境，清掉（P1-3）。
        val leaving = state.sessions[state.currentKey]
        leaving?.let(::saveReadingPositionNow)
        clearDraft("s:" + state.currentKey)
        // 已入库的历史直接可读，尚在运行的回合从上次阅读的字位继续。
        target.updatedAt = System.currentTimeMillis()
        state.currentKey = key
        touchReadingPosition(target)
        watchSubagents(target)
        persist()
    }

    fun directorySession(entry: DirectorySession): SessionState {
        val index = directoryRouter.identityIndex()
        val s = directoryRouter.resolveOrTrack(entry, index)
        val crossesFork = index.crossesForkBoundary(s)
        if (!crossesFork) {
            if (entry.title.isNotBlank()) s.title = entry.title
            s.applyMergedDirectorySource(index.findDirectoryEntry(s) ?: entry)
            s.writePolicy = directoryRouter.resolveWritePolicy(s, index)
        } else {
            quarantineForkSession(s)
        }
        if (!crossesFork && s.runJob?.isActive != true && s.live?.finished != false && s.nativePending == null) {
            val targetStored = entry.storedSessionId.rawSessionId()
            if (directoryRouter.identityIndex().wouldCrossForkBoundary(s, targetStored)) {
                quarantineForkSession(s)
            } else {
                s.useDirectoryTranscript(targetStored)
                val postIndex = directoryRouter.identityIndex()
                if (postIndex.crossesForkBoundary(s)) {
                    quarantineForkSession(s)
                } else {
                    s.writePolicy = directoryRouter.resolveWritePolicy(s, postIndex)
                }
            }
        }
        if (s.messages.isEmpty()) hydrateReadingPosition(s, touch = false)
        return s
    }

    fun selectDirectorySession(
        entry: DirectorySession,
        skipObserve: Boolean = false,
        passive: Boolean = false,
        archived: Boolean = false,
    ) {
        val plan = directoryRouter.planDirectoryOpen(entry, skipObserve = skipObserve || archived, passive = passive)
        val s = plan.session
        val isArchivedSelection = archived || entry.archived
        val preIndex = directoryRouter.identityIndex()
        val crossesFork = preIndex.crossesForkBoundary(s)
        var effectiveCrossesFork = crossesFork
        if (!crossesFork) {
            if (entry.title.isNotBlank()) s.title = entry.title
            s.applyMergedDirectorySource(preIndex.findDirectoryEntry(s) ?: entry)
            if (isArchivedSelection) {
                s.archivedKnown = true
            } else if (!s.forkQuarantined &&
                !preIndex.crossesForkBoundary(s) &&
                !preIndex.isArchived(s) &&
                preIndex.findDirectoryEntry(s)?.archived == false
            ) {
                s.archivedKnown = false
            }
            s.writePolicy =
                s.permanentReadOnlyPolicy()
                    ?: if (isArchivedSelection) SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived) else plan.policy
        } else {
            quarantineForkSession(s)
        }
        if (!crossesFork && s.runJob?.isActive != true && s.live?.finished != false && s.nativePending == null) {
            val targetStored = entry.storedSessionId.rawSessionId()
            if (directoryRouter.identityIndex().wouldCrossForkBoundary(s, targetStored)) {
                effectiveCrossesFork = true
                quarantineForkSession(s)
            } else {
                s.useDirectoryTranscript(targetStored)
                val postIndex = directoryRouter.identityIndex()
                if (postIndex.crossesForkBoundary(s)) {
                    effectiveCrossesFork = true
                    quarantineForkSession(s)
                } else {
                    if (isArchivedSelection) {
                        s.archivedKnown = true
                    } else if (!s.forkQuarantined &&
                        !postIndex.crossesForkBoundary(s) &&
                        !postIndex.isArchived(s) &&
                        postIndex.findDirectoryEntry(s)?.archived == false
                    ) {
                        s.archivedKnown = false
                    }
                    s.writePolicy =
                        s.permanentReadOnlyPolicy()
                            ?: if (isArchivedSelection) {
                                SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
                            } else {
                                directoryRouter.resolveWritePolicy(s, postIndex)
                            }
                }
            }
        }
        if (s.messages.isEmpty()) hydrateReadingPosition(s, touch = false)
        if (!effectiveCrossesFork && plan.needsForkSnapshot) s.pendingForkSnapshot = s.sessionId
        touchReadingPosition(s)
        switchTo(s.key)
        historyLoader.requestSessionHistory(s)
        val effectiveAction = if (effectiveCrossesFork) SessionOpenAction.ReadOnlyHistoryOnly else plan.action
        when (effectiveAction) {
            SessionOpenAction.ReadOnlyHistoryOnly -> Unit
            SessionOpenAction.ReconcileObservedReceipt -> {
                val bot = s.botProfile ?: return
                val auth = state.authGeneration
                scope.launch {
                    observationCoordinator.reconcileObservedCheckpoint(s, bot, auth) {
                        state.logged &&
                            state.authGeneration == auth &&
                            state.sessions[s.key] === s &&
                            !isSessionDenied(s) &&
                            !s.forkQuarantined &&
                            !crossesForkBoundary(s)
                    }
                }
            }
            SessionOpenAction.AttachLiveStream -> observeDirectorySession(s)
        }
    }

    fun openWorkspaceSession(
        id: String,
        rowId: Long? = null,
        profile: String? = state.current.botProfile,
        draft: String? = null,
        allowRoutineContinuation: Boolean = false,
        sourceHint: String? = null,
        archived: Boolean = false,
        revealChat: Boolean = true,
        beforeOpen: ((SessionState, DirectorySession?) -> Boolean)? = null,
    ): Boolean {
        val plan =
            directoryRouter.planWorkspaceOpen(
                id = id,
                profile = profile,
                allowRoutineContinuation = allowRoutineContinuation,
                sourceHint = sourceHint,
                archived = archived,
                beforeOpen = beforeOpen,
            ) ?: return false
        val target = plan.session
        val entry = plan.entry
        target.writePolicy = plan.policy
        if (draft != null &&
            (!target.writePolicy.canWrite || target.placeholderSid || target.stale || !target.appendToDraft(draft))
        ) {
            return false
        }
        if (entry != null) {
            selectDirectorySession(
                entry,
                skipObserve = allowRoutineContinuation || archived || !target.writePolicy.canWrite,
                archived = archived || entry.archived,
            )
        } else {
            if (rowId == null && target.messages.isEmpty()) hydrateReadingPosition(target)
            switchTo(target.key)
            historyLoader.requestSessionHistory(target)
            when (plan.action) {
                SessionOpenAction.ReadOnlyHistoryOnly -> Unit
                SessionOpenAction.ReconcileObservedReceipt -> {
                    val bot = target.botProfile
                    val auth = state.authGeneration
                    if (bot != null) {
                        scope.launch {
                            observationCoordinator.reconcileObservedCheckpoint(target, bot, auth) {
                                state.logged &&
                                    state.authGeneration == auth &&
                                    state.sessions[target.key] === target &&
                                    !isSessionDenied(target)
                            }
                        }
                    }
                }
                SessionOpenAction.AttachLiveStream -> observeDirectorySession(target)
            }
        }
        requestedLocation = rowId?.let { state.current.locateHistoryRow(it) }
        if (revealChat) revealDestinationChat()
        return true
    }

    var pendingLibraryDraft by remember(accountLibrary) { mutableStateOf<LibraryDraft?>(null) }
    val libraryActions =
        accountLibrary.actions(
            fileLink = { parity.fileLink(it, taskAccess) },
            forward =
                if (minimal) {
                    null
                } else {
                    { request ->
                        if (accountLibrary.canRead(request.source)) pendingLibraryDraft = request
                    }
                },
        ) { item ->
            val source = item.group
            if (source != null) {
                accountLibrary.room(item)?.let { room ->
                    openGroup(room)
                    requestedGroupEvent = GroupEventLocation(room.key, source.eventId)
                    revealDestinationChat()
                }
            } else {
                openWorkspaceSession(item.sessionId, item.messageId, item.profile)
            }
        }

    val searchReaders = routes.mapNotNull { taskAccess.owner(it) }
    val searchTargets = if (!networkOnline || networkRestricted) emptyList() else verifiedRoutes.filter(::canListSessions)
    val searchNetwork = if (instanceUsesRoute) network.epoch else 0L
    val sessionQuery =
        remember(taskAccess, sprint, searchReaders, searchTargets, searchNetwork, directoryRouter) {
            SessionQueryScope(taskAccess, sprint, searchReaders, searchTargets, ::handle401, directoryRouter::identityIndex)
        }
    val earlierSearchController = remember(accountKey, state.authGeneration) { EarlierMessageSearchController() }
    val earlierDirectoryEntries = state.directory.sessions() + sprint.archivedEntries.values.flatten()
    val earlierBotLabels =
        routes.associateWith { profile -> profiles.summaries[profile]?.label?.ifBlank { profile } ?: profile }
    val earlierOwnerSnapshot = routes.associateWith { "${profiles.avatarGrant(it)}:${historyLoader.sourceAt(it)}" }
    val earlierScopeKey =
        remember(
            accountKey,
            state.authGeneration,
            api.nativeGateway.authenticationGeneration,
            searchNetwork,
            profiles.directoryDenied,
            profiles.directoryVerified,
            verifiedRoutes,
            earlierOwnerSnapshot,
        ) {
            listOf(
                accountKey,
                state.authGeneration,
                api.nativeGateway.authenticationGeneration,
                searchNetwork,
                profiles.directoryDenied,
                profiles.directoryVerified,
                verifiedRoutes.sorted(),
                earlierOwnerSnapshot.toSortedMap().entries.joinToString("|") { "${it.key}=${it.value}" },
            )
        }
    val earlierFetcher =
        remember(historyLoader, localSearch, state, profiles, sprint) {
            val uiAuth = state.authGeneration
            object : EarlierHistoryPageFetcher {
                override suspend fun resolveInitialOffset(target: EarlierMessageTarget): Int {
                    val localSession =
                        state.sessions.values.firstOrNull {
                            !it.placeholderSid &&
                                it.botProfile == target.profile &&
                                it.historySessionId == target.storedSessionId.rawSessionId() &&
                                !it.previewUnavailable
                        }
                    if (localSession != null && localSession.serverLoaded > 0 && !localSession.noMore) {
                        return localSession.serverLoaded
                    }
                    val preview = localSearch.historyPreview(target.storedSessionId)
                    if (preview != null && preview.messages.isNotEmpty() && preview.hasMore) {
                        return preview.messages.size
                    }
                    return 0
                }

                override suspend fun loadPage(
                    target: EarlierMessageTarget,
                    offset: Int,
                    stillCurrent: () -> Boolean,
                ): SessionMessagesOutcome {
                    val grant =
                        profiles.avatarGrant(target.profile)
                            ?: return SessionMessagesOutcome.Failure("请先确认此 Bot 的访问权限。", false)
                    val owner = historyLoader.sourceAt(target.profile)
                    return historyLoader.fetchExactHistoryPage(
                        storedId = target.storedSessionId,
                        offset = offset,
                        expectedGrant = grant,
                        expectedOwner = owner,
                        manual = true,
                        stillCurrent = {
                            stillCurrent() &&
                                state.logged &&
                                state.authGeneration == uiAuth &&
                                canListSessions(target.profile) &&
                                !sprint.isPhysicalSessionDenied(target.profile, target.storedSessionId.rawSessionId())
                        },
                    )
                }
            }
        }
    val earlierMessageSearchHost =
        EarlierMessageSearchHost(
            controller = earlierSearchController,
            scopeKey = earlierScopeKey,
            directoryEntries = earlierDirectoryEntries,
            botLabels = earlierBotLabels,
            online = networkOnline,
            restricted = networkRestricted,
            directoryDenied = profiles.directoryDenied,
            directoryVerified = profiles.directoryVerified,
            canListSessions = ::canListSessions,
            isDenied = sprint::isPhysicalSessionDenied,
            fetcher = earlierFetcher,
        )

    fun openRemoteSearchResult(hit: RemoteSessionSearchHit) {
        if (!sessionQuery.canRead(hit) || !canListSessions(hit.profile)) return
        openWorkspaceSession(
            hit.sessionId,
            profile = hit.profile,
            sourceHint = hit.source,
            archived = hit.archived,
            beforeOpen = { target, entry ->
                sessionQuery.canRead(hit) &&
                    target.botProfile == hit.profile &&
                    (entry == null || entry.allKnownKeys().all { !sprint.isPhysicalSessionDenied(hit.profile, it) })
            },
        )
    }

    fun openSearchResult(hit: LocalSessionSearchHit) {
        val hitProfile = hit.entry.sessionId.sessionProfile()
        if (!canListSessions(hitProfile) || !sessionQuery.canRead(hit)) return
        cachedLocation = null
        val destination = directoryRouter.identityIndex().normalizedForRouting(hit.entry)
        selectDirectorySession(destination, skipObserve = destination.archived)
        val target = state.current
        if (target.botProfile != hitProfile || !sessionQuery.canRead(hit)) return
        val request = TimelineLocation(target.key, hit.messageId).boundTo(target)
        revealDestinationChat()
        val generation = state.authGeneration
        val qualifiedStoredKey = hit.entry.storedSessionId
        val startEpoch = currentSearchInvalidationEpoch(qualifiedStoredKey)
        scope.launch {
            val match = localSearch.cachedMessage(hit)
            if (!state.logged ||
                state.authGeneration != generation ||
                state.current !== target ||
                !canListSessions(hitProfile) ||
                !sessionQuery.canRead(hit) ||
                !request.belongsTo(target) ||
                target.previewUnavailable ||
                currentSearchInvalidationEpoch(qualifiedStoredKey) != startEpoch
            ) {
                return@launch
            }
            if (hit.messageId != null && target.historySessionId == hit.entry.storedSessionId.rawSessionId()) {
                cachedLocation =
                    match?.let {
                        CachedSearchLocation(
                            sessionKey = target.key,
                            storedId = hit.entry.storedSessionId.rawSessionId(),
                            message = it,
                            qualifiedSessionKey = qualifiedStoredKey,
                            invalidationEpoch = startEpoch,
                        )
                    }
                requestedLocation = hit.messageId?.let { target.locateHistoryRow(it) }
            } else if (match != null) {
                val resolved =
                    state.sessions.values.firstNotNullOfOrNull { candidate ->
                        if (candidate.botProfile == hitProfile &&
                            candidate.historySessionId == hit.entry.storedSessionId.rawSessionId() &&
                            hit.messageId != null
                        ) {
                            candidate.messages.firstOrNull { it.serverId == hit.messageId && it.role == DELEGATION_NOTICE_ROLE }
                        } else {
                            null
                        }
                    } ?: match
                detachedSearchMatch =
                    DetachedSearchMatch(
                        botProfile = hitProfile,
                        message = resolved,
                        qualifiedSessionKey = qualifiedStoredKey,
                        invalidationEpoch = startEpoch,
                    )
            }
        }
    }

    // ------------------------------------------------------------ 冷启动恢复

    fun restorePending(s: SessionState) {
        if (s.holdPendingIfDenied(isSessionDenied(s))) return
        val pending = s.nativePending
        if (pending != null &&
            !pending.hasSubmissionRisk &&
            s.live == null &&
            (s.pendingText.isNotBlank() || pending.attachments.isNotEmpty() || pending.uploads.damaged)
        ) {
            // The submit checkpoint is committed before the wire call. Anything earlier, including
            // partial uploads, belongs to the editor. Re-opening the app never authorizes a new send.
            val original = s.pendingText
            val key = s.lastCreateKey
            if (s.sessionId == null) {
                state.returnUnsubmittedNewSession(
                    s,
                    key,
                    s.queue.copy(firstTurn = pending.firstTurn),
                    s.input,
                    s.draftAttachments,
                    "上次发送中断，原稿已保留，请核对后再发",
                    prefs,
                    unsentTurn =
                        QueuedPrompt(
                            key,
                            original,
                            pending.returnedAttachments(),
                            pending.references,
                            reply = pending.reply,
                            separateDraft = pending.separateDraft,
                        ),
                    unsentFromQueue = pending.fromQueue,
                )
            } else {
                val returned = state.returnUnsubmittedExisting(s) { isSessionDenied(it) || crossesForkBoundary(it) }
                if (returned && !persist(sync = true)) state.returnedDrafts.warn()
            }
            return
        }
        if (s.forkQuarantined || crossesForkBoundary(s)) return
        if (pending?.plainDesktop == true && pending.maybeAccepted && s.live == null) {
            holdDesktopDelivery(s)
            return
        }
        if (s.observedNative != null && pending == null && s.botProfile != null && !s.placeholderSid) {
            // Read-only receipt check clears stale checkpoints without calling session.resume.
            historyLoader.requestSessionHistory(s)
            val bot = s.botProfile!!
            val auth = state.authGeneration
            scope.launch {
                observationCoordinator.reconcileObservedCheckpoint(s, bot, auth) {
                    state.logged && state.authGeneration == auth && state.sessions[s.key] === s && !isSessionDenied(s)
                }
            }
        } else if (pending == null || s.botProfile == null || s.placeholderSid) {
            if (s.live != null || (s.pendingText.isBlank() && pending?.attachments.isNullOrEmpty())) return
            val original = s.pendingText
            val key = s.lastCreateKey
            val notice = "旧发送结果待核对，原稿已保留"
            if (s.sessionId == null) {
                state.returnUnsubmittedNewSession(
                    s,
                    key,
                    s.queue,
                    s.input,
                    s.draftAttachments,
                    notice,
                    prefs,
                    unsentTurn =
                        QueuedPrompt(
                            key,
                            original,
                            pending?.attachments.orEmpty(),
                            pending?.references,
                            reply = pending?.reply,
                            separateDraft = pending?.separateDraft == true,
                        ),
                    unsentFromQueue = pending?.fromQueue == true,
                )
                return
            }
            val editor = state.checkedReceiptEditor(s) { isSessionDenied(it) || crossesForkBoundary(it) } ?: return
            val keep =
                recoverDesktopDraft(
                    pending ?: NativeCheckpoint(),
                    key,
                    original,
                    editor.queue,
                    editor.input,
                    editor.draftAttachments,
                )
            s.pendingText = ""
            s.lastCreateKey = ""
            s.nativePending = null
            if (persist(sync = true) { editor.writeComposerCheckpoint(it, keep.queue, keep.draft, keep.files) }) {
                editor.setSavedComposer(keep.queue, keep.draft, keep.files)
                editor.feedback.report(SessionIssue.Sending, notice, key)
            } else {
                s.pendingText = original
                s.lastCreateKey = key
                s.nativePending = pending
            }
        } else {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { startNative(s, s.pendingText, s.lastCreateKey, restoring = true) }
        }
    }

    /** 恢复本账号的本地记录。只有绑定了 Bot 的原生提交可以重新查询。 */
    fun restoreOnce(): Job? {
        if (state.restored || state.restoring) return null
        state.restoring = true
        val saved = readSavedSessionIndex(prefs).entries
        val curSid = prefs.getString(KEY_CURRENT, null)?.takeIf { it.isNotBlank() }
        val savedRoom = prefs.getString("mo_current_room:" + accountKey, null)?.let(groups::roomForDraft)
        val savedEditor = prefs.getString("mo_current_editor:" + accountKey, null)

        fun restoreDestination() {
            if (savedRoom != null) {
                groups.bind(savedRoom.key, savedRoom)
                state.currentKey = state.groupSession(savedRoom.key, savedRoom.profile).key
            } else if (savedEditor != null) {
                state.newChatFor(
                    savedEditor.sessionProfile() ?: state.composer.botProfile,
                    bindInitial = groups.roomForDraft(state.composer.composerSlot) == null,
                )
                state.nextBot = nextRoute()
            }
        }
        if (saved.isEmpty()) {
            state.restoring = false
            state.restored = true
            // 建会话期间退出时，分别恢复每条提交的草稿和协议检查点。
            // 没有提交编号的历史编辑由原账号新建页单独取回，不能绑定到当前会话。
            val drafts = loadDrafts()
            val sendDrafts = drafts.filter { it.createKey.isNotBlank() }
            sendDrafts.forEach { draft ->
                val s = state.restoreSubmission(draft.createKey, draft.botProfile)
                s.pendingText = draft.text
                s.lastCreateKey = draft.createKey
                s.updatedAt = draft.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                if (draft.native) {
                    s.nativePending =
                        NativeCheckpoint(
                            fromQueue = draft.fromQueue,
                            separateDraft = draft.separateDraft,
                            attachments = draft.attachments,
                            phonePrompt = draft.phonePrompt,
                            phonePromptFingerprint = draft.phonePromptFingerprint,
                            phonePromptFirst = draft.phonePromptFirst,
                            locationUse = draft.locationUse,
                            firstTurn = draft.firstTurn,
                        )
                }
                restorePending(s)
            }
            restoreDestination()
            state.queueRestoreReady = true
            return null
        }
        // 先按最近活动排序把所有会话建出来（避免拉历史期间列表还缺项），再并行补内容
        val targets = ArrayList<Pair<SavedSession, SessionState>>(saved.size)
        val restoredBySlot = LinkedHashMap<String, SessionState>(saved.size)
        val pendingTaskGroups = pendingTaskRestoreGroups(saved)
        var collisionQuarantined = false
        val quarantinedByKey = HashMap<String, Boolean>(state.sessions.size + saved.size)
        state.sessions.forEach { (k, v) -> quarantinedByKey[k] = v.forkQuarantined }
        saved.sortedByDescending { it.updatedAt }.forEach { item ->
            val s =
                state.restoreSavedSession(
                    item,
                    deferUnmovedMerge = Triple(item.botProfile, item.sid, item.localArchive) in pendingTaskGroups,
                )
            restoredBySlot.putIfAbsent(item.localSlot, s)
            val prevQuarantined = quarantinedByKey[s.key] == true
            if (quarantinedByKey[s.key] == false && s.forkQuarantined) collisionQuarantined = true
            if (targets.any { it.second === s }) {
                val mergedChanged = mergeColdStartCollisionPolicy(s, item, accountKey, prevQuarantined = prevQuarantined)
                val deniedCollision =
                    sprint.isPhysicalSessionDenied(item.botProfile, item.sid) ||
                        sprint.isPhysicalSessionDenied(item.botProfile, item.historySid) ||
                        sprint.isPhysicalSessionDenied(item.botProfile, item.confirmedSid)
                val heldDenied = s.holdPendingIfDenied(deniedCollision)
                quarantinedByKey[s.key] = s.forkQuarantined
                if (mergedChanged || (!prevQuarantined && s.forkQuarantined) || heldDenied) {
                    collisionQuarantined = true
                }
                return@forEach
            }
            if (!item.title.isNullOrBlank()) s.title = item.title
            if (item.updatedAt > 0L) s.updatedAt = item.updatedAt
            if (s.confirmedRealSid == null) s.confirmedRealSid = item.confirmedSid
            if (s.storedSessionId == null) s.storedSessionId = item.historySid
            val promoteLocalArchive =
                item.localArchive &&
                    item.nativePending == null &&
                    item.observedNative == null &&
                    item.firstPhoneInput == null &&
                    s.live == null &&
                    s.nativePending == null &&
                    s.observedNative == null &&
                    s.firstPhoneInput == null
            if (promoteLocalArchive) {
                s.placeholderSid = true
                s.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly)
                s.historyError = "此旧任务已保存在本机，无法核对发送结果"
            } else {
                if (!item.forkQuarantined && !s.forkQuarantined) hydrateReadingPosition(s, touch = false)
            }
            if (item.desktopUnconfirmed) {
                if (s.queue.entries.isNotEmpty() && !s.queue.paused) s.saveComposer(s.queue.copy(paused = true))
                s.desktopUnconfirmed = true
                s.feedback.report(SessionIssue.Receipt, DESKTOP_DELIVERY_NOTICE, "desktop")
            }
            if (item.directoryLegacy) s.directoryLegacy = true
            if (item.forkQuarantined) s.forkQuarantined = true
            if (item.archived) s.archivedKnown = true
            val prevPendingUnverified = s.writePolicy == SessionWritePolicy.PendingSourceVerification
            val itemUnknownSource =
                !isVerifiedDirectSource(item.sourceChannel) && !isExternalChannelSource(item.sourceChannel)
            val deterministicExternal = pickDeterministicExternalSource(s.sourceChannel, item.sourceChannel)
            if (deterministicExternal != null) {
                s.sourceChannel = deterministicExternal
            } else if (item.sourceUnverified || itemUnknownSource) {
                s.sourceChannel = null
            } else if (s.sourceChannel.isNullOrBlank()) {
                s.sourceChannel = item.sourceChannel?.trim()
            }
            if (item.legacyUnattachable) s.attachmentState = AttachmentState.Unattachable
            val localArchiveBlocks =
                s.placeholderSid ||
                    (
                        s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly) &&
                            !(item.localArchive && !promoteLocalArchive)
                    )
            s.writePolicy =
                when {
                    localArchiveBlocks -> SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly)
                    (s.botProfile.isNullOrBlank() && s.sessionId != null) ||
                        s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing) ->
                        SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing)
                    s.attachmentState == AttachmentState.Unattachable ||
                        item.legacyUnattachable ||
                        s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable) ->
                        SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable)
                    s.forkQuarantined -> SessionWritePolicy.PendingSourceVerification
                    s.archivedKnown || s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived) ->
                        SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
                    isExternalChannelSource(s.sourceChannel) ->
                        SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel, externalChannelDisplayLabel(s.sourceChannel))
                    item.localArchive || item.sourceUnverified || prevPendingUnverified ->
                        SessionWritePolicy.PendingSourceVerification
                    isVerifiedDirectSource(s.sourceChannel) -> SessionWritePolicy.Writable
                    else -> SessionWritePolicy.PendingSourceVerification
                }
            val deniedOnColdStart =
                sprint.isPhysicalSessionDenied(item.botProfile, item.sid) ||
                    sprint.isPhysicalSessionDenied(item.botProfile, item.historySid) ||
                    sprint.isPhysicalSessionDenied(item.botProfile, item.confirmedSid)
            if (s.live == null && s.nativePending == null) {
                s.lastCreateKey = item.createKey.orEmpty()
                s.pendingText = item.pendingText.orEmpty()
                s.nativePending = item.nativePending
                s.firstPhoneInput =
                    item.firstPhoneInput?.takeIf {
                        it.belongsTo(accountKey, item.botProfile, item.sid) && item.nativePending?.admissionId.isNullOrBlank()
                    }
            }
            if (!s.holdPendingIfDenied(deniedOnColdStart)) {
                if (s.live == null && s.nativePending == null) s.observedNative = item.observedNative
                if (s.retainedSubagents.isEmpty()) {
                    item.subagents?.let {
                        s.retainedSubagents = it.turns
                        s.subagentCursor = it.cursor
                    }
                }
                if (!item.forkQuarantined && !s.forkQuarantined) watchSubagents(s)
            }
            quarantinedByKey[s.key] = s.forkQuarantined
            targets.add(item to s)
        }
        if (collisionQuarantined) persist(sync = true)
        val restoredSaved = targets.map { it.first }
        // 建会话窗口留下的草稿（还没有 sid，不在会话列表里）：每条在飞的发送单独建一个会话壳，
        val drafts = loadDrafts()
        val sendDrafts = drafts.filter { it.createKey.isNotBlank() }
        val draftSessions = ArrayList<SessionState>()
        sendDrafts.forEach { draft ->
            if (!draftAlreadySaved(draft, restoredSaved) && !draftAlreadyShown(draft, state.sessions.values)) {
                val s = state.restoreSubmission(draft.createKey, draft.botProfile)
                s.pendingText = draft.text
                s.lastCreateKey = draft.createKey
                s.updatedAt = draft.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                if (draft.native) {
                    s.nativePending =
                        NativeCheckpoint(
                            fromQueue = draft.fromQueue,
                            separateDraft = draft.separateDraft,
                            attachments = draft.attachments,
                            phonePrompt = draft.phonePrompt,
                            phonePromptFingerprint = draft.phonePromptFingerprint,
                            phonePromptFirst = draft.phonePromptFirst,
                            locationUse = draft.locationUse,
                            firstTurn = draft.firstTurn,
                        )
                }
                draftSessions.add(s)
            }
        }
        // 已经恢复进某个会话条目（ck/pt 都在盘上）的槽位可以清了；
        // 仅存在于内存草稿会话时不能清 —— 那是它唯一的持久化副本。只清自己的槽位（P1-8）。
        sendDrafts.filter { draftAlreadySaved(it, restoredSaved) }.forEach { clearDraft(it.slot) }
        // 当前会话指针：上次显示的那个，找不到就取最近活动的；草稿更新则显示草稿
        val curSession = resolveRestoredCurrentSession(targets, restoredBySlot, curSid)
        val latestDraft = draftSessions.maxByOrNull { it.updatedAt }
        val activeComposer = state.composer
        val hasComposerDraft = activeComposer.hasComposerDraft
        state.currentKey =
            if (latestDraft != null && latestDraft.updatedAt > curSession.updatedAt) {
                latestDraft.key
            } else if (curSid == null && hasComposerDraft) {
                activeComposer.key
            } else {
                curSession.key
            }
        touchReadingPosition(state.current)

        restoreDestination()
        val gen = state.authGeneration
        // A slow history page must not hold up prompts or replay of an already admitted turn.
        targets.forEach { (_, session) ->
            if (!isSessionDenied(session)) restorePending(session)
        }
        draftSessions.forEach(::restorePending)
        state.queueRestoreReady = true
        return scope.launch {
            var allOk = true
            coroutineScope {
                // 长期未打开的会话只恢复标识和草稿，正文交给前台预取；已拒权的物理会话在入队前过滤。
                targets.forEach { (item, s) ->
                    if (isSessionDenied(s) ||
                        s.forkQuarantined ||
                        s.permanentReadOnlyPolicy() != null ||
                        historyLoader.crossesForkBoundary(s)
                    ) {
                        return@forEach
                    }
                    if (s !== state.current &&
                        !item.running &&
                        item.createKey.isNullOrBlank() &&
                        item.nativePending == null &&
                        item.observedNative == null
                    ) {
                        return@forEach
                    }
                    launch history@{
                        if (s.botProfile == null ||
                            s.placeholderSid ||
                            s.permanentReadOnlyPolicy() != null ||
                            s.forkQuarantined ||
                            historyLoader.crossesForkBoundary(s) ||
                            isSessionDenied(s) ||
                            !historyLoader.isProfileAllowed(s.botProfile)
                        ) {
                            return@history
                        }
                        val historySid = s.historySessionId ?: return@history
                        val epoch = s.historyEpoch
                        val request = s.historyRequestToken
                        val version = historyLoader.fingerprint(profileSessionKey(s.botProfile, historySid))
                        val res = transcripts.load(version)
                        if (gen != state.authGeneration ||
                            state.sessions[s.key] !== s ||
                            s.historyEpoch != epoch ||
                            s.historyRequestToken != request ||
                            isSessionDenied(s) ||
                            s.historySessionId != historySid
                        ) {
                            return@history
                        }
                        if (historyLoader.fingerprint(profileSessionKey(s.botProfile, historySid)) != version) {
                            historyLoader.requestSessionHistory(s)
                            return@history
                        }
                        val page = res as? SessionMessagesOutcome.Success
                        val history = page?.messages
                        if (history == null) {
                            // 401 已经由 fetchHistory 统一送回登录页，不再叠一条历史错误。
                            // 但必须把 allOk 置 false：否则尾部会把 handle401 设的
                            // restored=false 又盖回 true，重登后 restoreOnce 直接早退（P0-1）。
                            if (res is SessionMessagesOutcome.Unauthorized) {
                                allOk = false
                                return@history
                            }
                            val failure = res as? SessionMessagesOutcome.Failure
                            val code = failure?.httpCode ?: 0
                            allOk = false
                            if (state.sessions[s.key] === s && gen == state.authGeneration && s.historySessionId == historySid) {
                                s.historyError = historyErrorMessage(code, failure?.message)
                            }
                            return@history
                        }
                        withContext(Dispatchers.Main) {
                            if (state.sessions[s.key] !== s || isSessionDenied(s)) return@withContext
                            // 不再按“已有内容”整段跳过：恢复期间用户可能已经发了新消息，
                            // 历史要合并进来，否则这条会话本次进程内永远看不到旧消息（P2-4）
                            if (s.historySessionId != historySid ||
                                gen != state.authGeneration ||
                                s.historyEpoch != epoch ||
                                s.historyRequestToken != request
                            ) {
                                return@withContext
                            }
                            val newlyConfirmed = s.confirmedRealSid == null
                            historyLoader.applyHistory(s, version, HistoryPage(history, page.hasMore))
                            if (newlyConfirmed && s.confirmedRealSid != null) persist()
                        }
                    }
                }
            }
            withContext(Dispatchers.Main) {
                // 登录代际变了（期间发生过 401）：这次 restore 的所有结果作废，
                // 绝不能把 handle401 设的 restored=false 再盖回 true（P0-1）。
                if (gen != state.authGeneration) return@withContext
                state.restoring = false
                if (restoreSucceeded(allOk, state.logged)) state.restored = true
                persist()
            }
        }
    }

    /**
     * 重拉历史（下拉刷新 / 错误块的重试入口，P1-2）。
     * 成功后清错误；失败刷新错误文案。没有 sid 的纯草稿不走这里（交给重发入口建会话）。
     */
    fun retryHistory(s: SessionState) {
        if (!canDisplayProfile(s.botProfile)) {
            clearRevokedProfileHistory(listOf(s), ::canDisplayProfile)
            return
        }
        historyLoader.requestSessionHistory(s, force = true, manual = true)
    }

    // ------------------------------------------------------------ 副作用

    fun restoreDefaultBot() {
        if (!profiles.directoryVerified) return
        state.restoreDefaultComposer(
            nextRoute()?.takeIf { it in profiles.directory?.profiles.orEmpty() },
            hasSavedEditor = prefs.getString("mo_current_editor:" + accountKey, null) != null,
            groupDraft = inviteGroup || groups.roomForDraft(state.composer.composerSlot) != null,
        )
    }

    DisposableEffect(groups, profiles) {
        onDispose {
            groups.close()
            profiles.close()
        }
    }
    if (state.logged) {
        LaunchedEffect(activity, api, state.authGeneration) {
            val generation = state.authGeneration
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (!withContext(Dispatchers.IO) { api.hasSession() }) handle401(generation)
            }
        }
        LaunchedEffect(resultInbox) {
            resultInbox.start()
        }
        LaunchedEffect(profiles, inviteGroup) { restoreDefaultBot() }
        LaunchedEffect(profiles, profiles.loginExpired, profiles.directoryDenied) {
            if (profiles.loginExpired) {
                handle401(state.authGeneration)
            } else if (profiles.directoryDenied) {
                organization.retainProfiles(emptySet())
                readingPositions.retainProfiles(emptySet())
                capabilityReads.retain(emptySet())
                resultInbox.retainProfiles(emptySet())
                groups.retainProfiles(emptySet())
                sprint.clearRemoteState()
                workspaces.retain(setOf(null))
                state.directory = state.directory.copy(stored = state.directory.stored?.filter { it.sessionId.sessionProfile() == null })
                localSearch.retainProfiles(emptySet())
            }
        }
        LaunchedEffect(localSearch) {
            val preview = localSearch.directoryPreview()
            val current = state.directory
            val loaded = current.sessions().mapNotNull { it.sessionId.sessionProfile() }.toSet() + sprint.archivedEntries.keys
            val cached =
                preview.filter {
                    val profile = it.sessionId.sessionProfile()
                    canListSessions(profile) &&
                        (
                            !current.hasResult ||
                                profile in current.failedProfiles &&
                                profile !in loaded ||
                                current.loading &&
                                profile !in loaded
                        )
                }
            if (state.logged && cached.isNotEmpty()) {
                val (archived, active) = cached.partition { it.archived }
                for ((owner, rows) in archived.groupBy { it.sessionId.sessionProfile() }) {
                    if (owner != null) sprint.archivedEntries[owner] = rows
                }
                state.directory = current.copy(stored = (current.sessions() + active).sortedByDescending { it.lastActiveAt })
            }
        }
        LaunchedEffect(profiles, wave2, botDirectory, profiles.directoryVerified, profiles.directoryDenied) {
            clearRevokedProfileHistory(state.sessions.values, ::canDisplayProfile)
            historyLoader.evictRevokedProfiles()
            if (detachedSearchMatch?.let { !canDisplayProfile(it.botProfile) } == true) detachedSearchMatch = null
            if (cachedLocation != null && !canDisplayProfile(state.current.botProfile)) cachedLocation = null
            if (state.logged) {
                state.sessions.values.toList().forEach { s ->
                    if (canChat(s.botProfile) &&
                        s.live == null &&
                        s.runJob?.isActive != true &&
                        !s.preparingPhonePrompt &&
                        (s.nativePending != null || s.observedNative != null)
                    ) {
                        restorePending(s)
                    }
                }
                resumeAllowedSubagentWatches(state.sessions.values, ::canDisplayProfile, ::watchSubagents)
            }
            val found = botDirectory ?: return@LaunchedEffect
            if (!profiles.directoryVerified) return@LaunchedEffect
            val allowed = found.profiles.toSet()
            resultInbox.retainProfiles(allowed)
            if (nextProfile != null && nextProfile !in allowed) {
                botPreferences.select(null)
                nextProfile = null
            }
            groups.retainProfiles(allowed)
            sprint.retainProfiles(allowed)
            // An unverified directory has no active routes yet. Only the verified roster can remove bookmarks.
            wave2.retainAuthorizedProfiles(allowed)
            if (selectedBotFilter != null && selectedBotFilter !in allowed) selectedBotFilter = null
            organization.retainProfiles(allowed)
            readingPositions.retainProfiles(allowed, found.defaultProfile)
            capabilityReads.retain(allowed)
            workspaces.retain(verifiedRoutes.toSet() + null)
            localSearch.retainProfiles(allowed)
            if (!state.logged) return@LaunchedEffect
            restoreDefaultBot()
        }
        LaunchedEffect(state.logged, state.directory.checkedThrough, state.directory.stored) {
            if (!state.logged) return@LaunchedEffect
            state.sessions.values.forEach { s ->
                if (!s.directoryViewOnly &&
                    canChat(s.botProfile) &&
                    s.live == null &&
                    s.runJob?.isActive != true &&
                    !s.preparingPhonePrompt &&
                    s.nativePending != null
                ) {
                    restorePending(s)
                }
            }
        }

        val preferredBot by rememberUpdatedState(nextProfile)
        LaunchedEffect(activity, historyLoader, profiles.directoryVerified, networkRevision) {
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                for (sid in personalAccess.pending) {
                    if (canDisplayProfile(sid.sessionProfile())) historyLoader.loadHistoryPage(sid, 0)
                }
            }
        }
        // Only the selected instance needs a version read before the user opens the server list.
        val selectedOrigin = activity.dashboard.servers.firstOrNull { it.origin == api.origin }
        val connected = !instanceUsesRoute || (network.kind != RouteKind.UNKNOWN && !network.disconnected)
        val lastObservedNetwork = remember(wave2, state.authGeneration) { mutableStateOf(networkRevision) }
        LaunchedEffect(activity, wave2, state.authGeneration, networkRevision, selectedOrigin, connected) {
            if (!connected) return@LaunchedEffect
            val selected = selectedOrigin ?: return@LaunchedEffect
            val auth = state.authGeneration
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                val changed = lastObservedNetwork.value != networkRevision
                lastObservedNetwork.value = networkRevision
                wave2.refreshServerHealth(listOf(selected), auth, force = changed)
            }
        }
        val instanceRevision = if (instanceUsesRoute) networkRevision else 0
        val readServices = api.services
        val scheduleProfile =
            (state.current.botProfile ?: profiles.directory?.defaultProfile)
                ?.takeIf { profiles.directoryVerified && it in profiles.directory?.profiles.orEmpty() }
        LaunchedEffect(activity, workspaces, readServices, scheduleProfile, instanceRevision, connected) {
            val profile = scheduleProfile ?: return@LaunchedEffect
            if (!connected) return@LaunchedEffect
            val auth = state.authGeneration
            val jobs = readServices.rest("/api/cron/jobs", profile = profile)
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                pollWorkspaceReads(750, 60_000, { handle401(auth) }, readServices, { listOf(jobs) }) {
                    prewarmScheduledTasks(api.scheduledTasks(profile, automaticReads = true), workspaces.forProfile(profile))
                    scheduleCacheRevision++
                }
            }
        }
        LaunchedEffect(activity, profiles, readServices, instanceRevision, connected) {
            if (!connected) return@LaunchedEffect
            val auth = state.authGeneration
            val directory = listOf(readServices.rest("/api/profiles"), readServices.rest("/api/profiles/active"))
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    pollWorkspaceReads(0, 60_000, { handle401(auth) }, readServices, { directory }) {
                        profiles.refreshInForeground(preferredBot)
                    }
                }
                launch {
                    try {
                        val target = readServices.rest("/api/auth/me")
                        if (!readServices.local) readServices.awaitRead(target)
                        val epoch = readServices.epochFor(target)
                        val info = api.capabilities.accountInfo()
                        if (state.logged &&
                            state.authGeneration == auth &&
                            readServices === api.services &&
                            readServices.epochFor(target) == epoch
                        ) {
                            accountInfo = info
                            if (info != null) connectionStatus = ServerHealthState.HEALTHY
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: ApiException) {
                        if (error.httpCode == 401) {
                            handle401(auth)
                        } else if (state.logged && state.authGeneration == auth) {
                            connectionStatus = ServerHealthState.UNKNOWN
                        }
                    } catch (_: Exception) {
                        if (state.logged && state.authGeneration == auth) {
                            connectionStatus = ServerHealthState.UNREACHABLE
                        }
                    }
                }
            }
        }
        LaunchedEffect(activity, groups, verifiedRoutes, profiles.directoryVerified, readServices, instanceRevision, connected) {
            if (!connected || !profiles.directoryVerified || verifiedRoutes.isEmpty()) return@LaunchedEffect
            val auth = state.authGeneration
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                for (host in verifiedRoutes) {
                    val gateway = readServices.gatewayReads(host)
                    launch {
                        val seats = gateway + readServices.rpc("groups.capabilities", host)
                        pollWorkspaceReads(150, 60_000, { handle401(auth) }, readServices, { seats }) { groups.seats(host) }
                    }
                    launch {
                        val rooms = gateway + readServices.rpc("groups.list", host)
                        pollWorkspaceReads(400, 45_000, { handle401(auth) }, readServices, { rooms }) {
                            groups.refreshRooms(host, manual = false)
                        }
                    }
                }
            }
        }
        LaunchedEffect(activity, workspaces, verifiedRoutes, readServices, instanceRevision, connected) {
            if (!connected) return@LaunchedEffect
            val auth = state.authGeneration
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                for ((index, profile) in verifiedRoutes.withIndex()) {
                    launch {
                        // A comparison uses REST history only. No ticket, socket, attach or session activation.
                        pollWorkspaceReads(1_500 + index * 250L, 90_000, { handle401(auth) }, readServices, { emptyList() }) {
                            prewarmParallelComparisons(
                                ParallelStore(branchPrefs(profile)),
                                api.parallelBackend(api.nativeGateway.forSession(profile)),
                                workspaces.forProfile(profile),
                            )
                        }
                    }
                }
            }
        }
        val queueRoute = remember(state, api, state.authGeneration) { QueueRouteGuard(taskAccess.routeEpoch) }
        DisposableEffect(activity, transcripts, directoryPolling, verifiedRoutes, networkRevision, network.epoch) {
            val auth = state.authGeneration
            val dispatchRoute = taskAccess.routeEpoch
            queueRoute.changed(dispatchRoute, state.sessions.values + state.composer)
            val lifecycle = activity.lifecycle
            var visible by mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            val observer =
                LifecycleEventObserver { owner, _ ->
                    visible = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                }
            lifecycle.addObserver(observer)
            // One dispatcher for the composer and bubble. Directory polling still stops with the activity.
            val worker =
                state.appScope.launch {
                    fun dispatchFor(s: SessionState): QueueDispatch? {
                        if (s.queue.entries.isEmpty() ||
                            !canChat(s.botProfile) ||
                            isSessionDenied(s) ||
                            taskAccess.routeEpoch != dispatchRoute ||
                            sprint.serverQueueHeld[s.key] == true ||
                            sprint.serverQueueResuming[s.key] == true
                        ) {
                            return null
                        }
                        // Keep FIFO through the last explicit bubble reply, even if its window has since closed.
                        if (!visible && s.queue.entries.none { it.fromBubble }) return null
                        val states = state.directory.activities
                        val verified = activeProfiles[s.botProfile]
                        if (verified == null && !s.queueIdleConfirmed && s.attachmentState != AttachmentState.Detached) return null
                        val known = verified == true
                        val index = directoryRouter.identityIndex()
                        if (index.crossesForkBoundary(s)) return null
                        val status = index.sessionActivity(s, states)
                        if (status != null) return s.queueDispatch(known, status)
                        val row = index.findDirectoryEntry(s)
                        return s.queueDispatch(known, row?.activityIn(states, index.forkChildKeys))
                    }
                    snapshotFlow {
                        if (!state.queueRestoreReady) return@snapshotFlow emptyList()
                        state.sessions.values.mapNotNull(::dispatchFor)
                    }.collect { candidates ->
                        for (candidate in candidates) {
                            val (s, head, verifyIdle) = candidate
                            if (!state.logged || state.authGeneration != auth || state.sessions[s.key] !== s) continue
                            if (dispatchFor(s) != candidate) continue
                            s.live?.takeIf { it.finished }?.let { commitTurn(s, it) }
                            if (verifyIdle) {
                                // session.resume opens a conversation and may clear notifications.
                                // Wait for the already running activity stream. If the server
                                // cannot verify the target, leave the original queue for review.
                                if (s.attachmentState == AttachmentState.Detached || activeProfiles[s.botProfile] == false) {
                                    s.pausePendingQueue("请打开原会话，核对队列后继续发送。")
                                }
                            } else {
                                startNative(s, head.text, head.id, fromQueue = true, attachments = head.attachments)
                            }
                        }
                    }
                }
            onDispose {
                worker.cancel()
                lifecycle.removeObserver(observer)
            }
        }
        LaunchedEffect(activity, transcripts, directoryPolling, verifiedRoutes, networkRevision) {
            val auth = state.authGeneration
            val gatewayAuth = api.nativeGateway.authenticationGeneration
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    for (profile in verifiedRoutes) {
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .directoryChanges
                                .collect { change ->
                                    if (change.profile == profile && state.logged && state.authGeneration == auth) {
                                        directoryPolling.hinted(change)
                                    }
                                }
                        }
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .groupChanges
                                .collectRoomRefreshes(profile, notify = { groups.handleGroupChangeHint(it) }) { rooms ->
                                    if (!state.logged ||
                                        state.authGeneration != auth ||
                                        readServices !== api.services ||
                                        gatewayAuth != api.nativeGateway.authenticationGeneration
                                    ) {
                                        return@collectRoomRefreshes
                                    }
                                    try {
                                        groups.refreshRooms(profile, rooms, manual = false)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        // Best-effort room refresh.
                                    }
                                }
                        }
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .btwEvents
                                .collect { signal -> sprint.onBtwNotification(signal) }
                        }
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .backgroundEvents
                                .collect { signal -> wave2.onBackgroundEvent(signal) }
                        }
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .moaEvents
                                .collect { signal -> wave2.onMoaEvent(signal) }
                        }
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .reactionEvents
                                .collect { signal -> wave2.onReactionEvent(signal) }
                        }
                    }
                    for (profile in verifiedRoutes) {
                        launch {
                            try {
                                api.nativeGateway.forSession(profile).watchSessionActivity(
                                    gatewayAuth,
                                    isRelevant = { id ->
                                        val qualified = profileSessionKey(profile, id)
                                        val forkChildKeys = currentForkChildKeys()
                                        val forkParents = currentForkParentMap()
                                        state.directory.sessions().any {
                                            val row = it.normalizedForForks(forkChildKeys, forkParents)
                                            qualified in row.aliases ||
                                                qualified == row.storedSessionId ||
                                                qualified == row.sessionId
                                        } ||
                                            state.sessions.values.any {
                                                it.botProfile == profile &&
                                                    it.sessionId == id &&
                                                    it.live?.native != null
                                            }
                                    },
                                ) { snapshot ->
                                    if (state.authGeneration == auth && state.logged) {
                                        val reconnected = activeProfiles[profile] != true && snapshot != null
                                        if (reconnected && activeProfiles[profile] == false) directoryPolling.changed(profile)
                                        activeProfiles[profile] = snapshot != null
                                        if (profile == primaryBot) directoryPolling.setChangeEventsAvailable(snapshot?.changeEvents == true)
                                        if (snapshot != null) {
                                            val before = state.directory.activities.filterKeys { it.sessionProfile() == profile }
                                            val updated = snapshot.states.mapKeys { profileSessionKey(profile, it.key) }
                                            if (before != updated) directoryPolling.changed(profile)
                                            val otherProfiles = state.directory.activities.filterKeys { it.sessionProfile() != profile }
                                            state.directory =
                                                state.directory.copy(
                                                    activities =
                                                        otherProfiles + updated,
                                                )
                                            val clearedObserved =
                                                observationCoordinator.reconcileActivitySnapshot(
                                                    profile,
                                                    state.sessions.values,
                                                    snapshot.states,
                                                )
                                            for (cleared in clearedObserved) {
                                                persist()
                                                historyLoader.requestSessionHistory(cleared)
                                            }
                                            for (s in state.sessions.values) {
                                                if (s.botProfile != profile) continue
                                                val id = s.sessionId ?: continue
                                                val turn = s.live ?: continue
                                                val status = snapshot.states[id]
                                                if ((reconnected || before[profileSessionKey(profile, id)] != status) &&
                                                    turn.native?.recoveryAction == NativeRecoveryAction.Reconnect &&
                                                    s.runJob?.isActive != true &&
                                                    s.nativePending?.hasSubmissionRisk == true
                                                ) {
                                                    inspectInterrupted(s, turn, manual = false)
                                                }
                                                if (status == null || status == NativeSessionActivity.Idle) {
                                                    turn.native?.checkAfterSilence(turn)
                                                }
                                            }
                                        }
                                    }
                                }
                            } catch (error: ApiException) {
                                if (error.httpCode == 401) handle401(auth)
                            }
                        }
                    }
                    launch {
                        var lastDirectoryCheck = 0L
                        snapshotFlow { Triple(state.directory.checkedThrough, visibleSessions, state.directory.activities) }
                            .collect { (checkedThrough, visible, _) ->
                                val rows = state.directory.sessions()
                                val selected = state.current
                                val previewIndex = directoryRouter.identityIndex()
                                val forkChildKeys = previewIndex.forkChildKeys
                                rows.firstOrNull { previewIndex.findLocalSession(it, listOf(selected)) === selected }?.let { entry ->
                                    if (selected.live?.finished != false || selected.messages.isEmpty()) {
                                        directorySession(entry)
                                        historyLoader.requestSessionHistory(selected)
                                    }
                                }
                                val candidates =
                                    state.directory.previewCandidates(visible, forkChildKeys) { row ->
                                        val owner = row.sessionId.sessionProfile()
                                        owner != null &&
                                            canListSessions(owner) &&
                                            profiles.avatarGrant(owner) != null &&
                                            row.allKnownKeys().all { key ->
                                                key.sessionProfile() == owner && !sprint.isPhysicalSessionDenied(owner, key.rawSessionId())
                                            }
                                    }
                                transcripts.prefetch(
                                    candidates.mapNotNull { entry ->
                                        val s = previewIndex.findLocalSession(entry, state.sessions.values)
                                        val version = entry.transcriptFingerprint()
                                        version.takeUnless {
                                            s?.appliedHistory == it || (s?.live?.finished == false && s.messages.isNotEmpty())
                                        }
                                    },
                                    retryFailed = checkedThrough > lastDirectoryCheck,
                                )
                                lastDirectoryCheck = checkedThrough
                            }
                    }
                    // Waiting for the verified Bot list is not a failed directory request.
                    if (verifiedRoutes.isNotEmpty()) directoryPolling.whileVisible()
                } finally {
                    activeProfiles.clear()
                    state.sessions.values.forEach {
                        it.queueIdleConfirmed = false
                        if (it.live == null && it.runJob?.isActive != true && it.attachmentState == AttachmentState.Attached) {
                            it.attachmentState = AttachmentState.Detached
                        }
                    }
                    directoryPolling.setChangeEventsAvailable(false)
                    transcripts.pausePrefetch()
                }
            }
        }
    }

    LaunchedEffect(state.logged) {
        if (!state.logged) return@LaunchedEffect
        // 冷启动失败（网络/5xx）时 restored 不置位：最多再补两次，成功后立即停。
        // 每次都要等这次 restore 真正结束再重试（P0-1），不能 4s 后盲发下一次。
        runRestoreAttempts(
            maxTries = 3,
            retryDelayMs = 4_000L,
            isRestored = { state.restored },
            isRestoring = { state.restoring },
            attempt = { restoreOnce() },
        )
    }

    // 输入区提示 2.5s 自动消失
    LaunchedEffect(state.hint) {
        if (state.hint != null) {
            delay(2500)
            state.hint = null
        }
    }

    // ------------------------------------------------------------ 布局

    val session = state.current
    val webDraft = rememberWebDraftDelivery(accountKey, state, session, taskAccess, attachmentIntake)
    val showSessionHistory = canDisplayProfile(session.botProfile) && !isSessionDenied(session)
    val mixedForkHistory = showSessionHistory && historyLoader.crossesForkBoundary(session)
    val showVerifiedHistory = showSessionHistory && !mixedForkHistory
    val interjection =
        if (showVerifiedHistory && session.live == null && session.queue.steering == null && !session.previewUnavailable) {
            remember(session.messages) { session.messages.lastOrNull { it.localInterjectionOf != null }?.localInterjectionOf }
        } else {
            null
        }
    LaunchedEffect(session, session.historySessionId, interjection) {
        if (state.logged && interjection != null && !isSessionDenied(session)) {
            historyLoader.requestSessionHistory(session, interjection = interjection)
        }
    }
    LaunchedEffect(localSearch, session, session.historySessionId, showSessionHistory, mixedForkHistory) {
        clearRevokedProfileHistory(listOf(session), ::canDisplayProfile)
        if (!showSessionHistory) {
            historyLoader.evictRevokedProfiles()
            return@LaunchedEffect
        }
        if (mixedForkHistory) return@LaunchedEffect
        if (state.logged &&
            session.live == null &&
            session.runJob?.isActive != true &&
            !session.preparingPhonePrompt &&
            (session.nativePending != null || session.observedNative != null)
        ) {
            restorePending(session)
        }
        val sid = session.historySessionId ?: return@LaunchedEffect
        if (state.logged && session.messages.isEmpty() && session.appliedHistory == null && session.historyError == null) {
            historyLoader.requestSessionHistory(session)
        }
    }
    CachedSessionPreviewEffect(
        session = session,
        profiles = profiles,
        searchKey = localSearch,
        showSessionHistory = showSessionHistory,
        mixedForkHistory = mixedForkHistory,
        isLogged = { state.logged },
        authGeneration = { state.authGeneration },
        isSessionActive = { state.sessions[session.key] === session || state.composer === session },
        canDisplayProfile = ::canDisplayProfile,
        isSessionDenied = ::isSessionDenied,
        crossesForkBoundary = historyLoader::crossesForkBoundary,
        sourceOwner = historyLoader::sourceAt,
        sessionInvalidationEpoch = localSearch::sessionInvalidationEpoch,
        loadPreview = localSearch::historyPreview,
        matchesCurrentOwner = historyLoader::matchesCurrentOwnerForPreview,
    )
    val currentRoomSlot = roomSlot(session)
    val currentRoom = currentRoomSlot?.let(groups::roomForDraft)
    // A setup question has no implicit recipient. Only an empty, authorized private composer
    // in a single-site workspace can offer a direct placement. The user must still tap Add.
    val firstQuestion = sharedContent?.batches?.firstOrNull { it.isFirstQuestion }
    var chooseQuestion by remember(firstQuestion?.id) { mutableStateOf<Boolean?>(null) }
    val questionAuth = state.authGeneration
    val questionServer = if (api.phone == null) api.origin.toString().removeSuffix("/") else "本机"

    fun canPlaceQuestion(target: SessionState): Boolean {
        if (firstQuestion == null ||
            dashboardAccount == null ||
            activity.dashboard.account !== dashboardAccount ||
            questionAuth != state.authGeneration ||
            !state.logged ||
            !state.restored ||
            !state.queueRestoreReady ||
            !profiles.directoryVerified ||
            !canChat(target.botProfile) ||
            !canEditTarget(target) ||
            target !== state.composer ||
            state.current !== target ||
            target.hasComposerDraft ||
            target.live != null ||
            target.nativePending != null ||
            target.stale ||
            target.placeholderSid ||
            target.hostedRoomKey != null ||
            groups.roomForDraft(target.composerSlot) != null ||
            target.sessionId != null ||
            isExternalChannelSource(target.sourceChannel)
        ) {
            return false
        }
        return activity.dashboard.servers.none { it.origin != api.origin }
    }
    val questionVisible =
        firstQuestion != null &&
            state.queueRestoreReady &&
            state.restored &&
            navigation.page == HomePage.Chat &&
            workspace == null &&
            currentRoom == null
    val directQuestion = questionVisible && canPlaceQuestion(session)
    val inlineQuestion = questionVisible && (chooseQuestion == false || (chooseQuestion == null && directQuestion))
    LaunchedEffect(currentRoom?.key, state.authGeneration) {
        showGroupManage = pendingManageRoom != null && pendingManageRoom == currentRoom?.key
        pendingManageRoom = null
        showGroupMembersSheet = false
        showGroupContextSheet = false
    }
    LaunchedEffect(session, session.historySessionId, showVerifiedHistory, state.logged) {
        if (!state.logged || !showVerifiedHistory) return@LaunchedEffect
        snapshotFlow { session.readingPositionRevision }
            .drop(1)
            .collectLatest {
                delay(300L)
                saveReadingPositionNow(session)
            }
    }
    DisposableEffect(session, state.logged) {
        onDispose { saveReadingPositionNow(session) }
    }
    val startupProfiles = remember(api, accountKey) { api.phone?.let { BotProfileCache(ctx.applicationContext, accountKey) } }

    fun savePhoneEditor() {
        if (api.phone == null || !state.logged || !state.queueRestoreReady || state.current !== state.composer) return
        val editor = state.composer
        val bot = editor.botProfile ?: return
        if (!canEditTarget(editor) ||
            groups.roomForDraft(editor.composerSlot) != null ||
            bot !in
            api.nativeGateway.knownDirectory
                ?.profiles
                .orEmpty() ||
            sprint.isDirectoryDenied(bot)
        ) {
            return
        }
        val epoch = startupProfiles?.phonePreviewEpoch(bot) ?: return
        savePhoneStartupEditor(prefs, accountKey, state.drafts ?: return, editor, epoch)
    }
    DisposableEffect(activity, state.logged) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) {
                    val current = state.current
                    if (api.phone != null && state.logged) {
                        current.flushEditorDraft()
                        if (current.hasComposerDraft) savePhoneEditor()
                    }
                    saveReadingPositionNow(current)
                }
            }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }
    val activeChatProfile = session.botProfile ?: primaryBot
    val chatConnection = activeChatProfile?.let(chatConnections::get)
    val foreground by activity.lifecycle.currentStateFlow.collectAsState()
    LaunchedEffect(
        state.logged,
        state.authGeneration,
        activeChatProfile,
        showSessionHistory,
        profiles.directoryVerified,
        networkRevision,
        chatConnection,
        foreground.isAtLeast(Lifecycle.State.STARTED),
    ) {
        if (!state.logged || !showSessionHistory || activeChatProfile == null) return@LaunchedEffect
        if (foreground.isAtLeast(Lifecycle.State.STARTED)) {
            refreshCapabilities(activeChatProfile, includeDetails = false)
        }
    }
    val canReadSessionControls =
        state.logged &&
            showVerifiedHistory &&
            currentRoom == null &&
            !session.directoryViewOnly &&
            !isSessionDenied(session) &&
            canChat(activeChatProfile)
    var choiceRecheck by remember(session, state.authGeneration) { mutableIntStateOf(0) }
    val explicitControlAttach = remember(session, state.authGeneration) { arrayOfNulls<Triple<String, String, Long>>(1) }

    fun requestExplicitControlAttach(profile: String) {
        val currentSid = session.sessionId?.takeIf(String::isNotBlank) ?: return
        if (session.queue.entries.isEmpty()) {
            explicitControlAttach[0] = Triple(profile, currentSid, taskAccess.routeEpoch)
        }
    }

    // Capability reads require a verified directory. A manual retry while the roster
    // is stale must reach that prerequisite first, without resuming a model change.
    fun recheckModelChoices(
        profile: String,
        auth: Int,
    ) {
        val grant = profiles.avatarGrant(profile)

        fun sameSession() =
            state.logged &&
                state.authGeneration == auth &&
                state.current === session &&
                (session.botProfile ?: primaryBot) == profile &&
                !isSessionDenied(session)

        fun refresh() {
            if (!sameSession() || !profiles.canStartChat(profile) || profiles.avatarGrant(profile) != grant) return
            sprint.parameterErrors.remove(session.key)
            refreshCapabilities(profile, includeDetails = false, manual = true)
            requestExplicitControlAttach(profile)
            choiceRecheck++
        }
        if (!sameSession()) return
        if (profiles.directoryVerified) {
            refresh()
            return
        }
        val owner = sprint.modelAccess(profile, auth, profiles, grant, ::handle401)
        scope.launch {
            try {
                owner.recheck()
                if (owner.permission == ModelPermission.Current) refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (sameSession() && owner.permission != ModelPermission.Revoked) {
                    val problem = providerOperationProblem(failure, "暂时无法核对 Bot 权限。请重试。")
                    if (session.sessionId == null) {
                        session.feedback.report(SessionIssue.FirstTurn, problem)
                    } else {
                        sprint.parameterErrors[session.key] = problem
                    }
                }
            } finally {
                owner.retire()
            }
        }
    }

    val pendingChoice = sprint.deferredHints[session.key]
    val applyingChoice = sprint.sessionParameters[session.key]?.applying == true
    LaunchedEffect(session, pendingChoice, session.live?.finished, canReadSessionControls, applyingChoice) {
        if (!canReadSessionControls ||
            applyingChoice ||
            pendingChoice == null ||
            pendingChoice.review == ChoiceReview.Different ||
            session.live?.finished == false
        ) {
            return@LaunchedEffect
        }
        // Completion and the owner's next-turn commit can cross. This is a read only.
        delay(if (pendingChoice.review == ChoiceReview.Waiting) 900 else 250)
        if (sprint.deferredHints[session.key] == pendingChoice) choiceRecheck++
    }
    LaunchedEffect(
        state.authGeneration,
        session.key,
        session.sessionId,
        session.live?.finished,
        activeChatProfile,
        canReadSessionControls,
        networkRevision,
        chatConnection,
        choiceRecheck,
    ) {
        val pendingAttach = explicitControlAttach[0]
        explicitControlAttach[0] = null
        if (!canReadSessionControls) return@LaunchedEffect
        val profile = activeChatProfile ?: return@LaunchedEffect
        val sid = session.sessionId?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        val allowAttachNow =
            pendingAttach != null &&
                pendingAttach.first == profile &&
                pendingAttach.second == sid &&
                pendingAttach.third == taskAccess.routeEpoch &&
                session.queue.entries.isEmpty()
        val details = profiles.details[profile]
        val runtimeSummary = capabilitySnapshots[profile]?.runtimeSummary
        val fallbackProvider = details?.provider.orEmpty()
        val fallbackModel = details?.model?.takeIf { it.isNotBlank() } ?: runtimeSummary?.model.orEmpty()
        val visibleIds =
            (
                state.directory
                    .sessions()
                    .filter { it.sessionId.sessionProfile() == profile }
                    .mapTo(mutableSetOf()) { it.storedSessionId.rawSessionId() } +
                    sid
            ).filterNot { sprint.isPhysicalSessionDenied(profile, it) }.toSet()
        sprint.refreshSessionControls(
            session = session,
            profile = profile,
            fallbackProvider = fallbackProvider,
            fallbackModel = fallbackModel,
            aliases = sessionAliases(profile, sid),
            authorizedProfiles = verifiedRoutes.toSet(),
            visibleSessionIds = visibleIds,
            authGen = state.authGeneration,
            allowAttach = allowAttachNow,
            onUnauthorized = ::handle401,
            stillVisible = { state.current === session && canChat(profile) && !isSessionDenied(session) },
        )
    }
    val libraryRoute = nextRoute().takeIf(::canDisplayProfile)
    LaunchedEffect(state.logged, state.authGeneration, libraryRoute, profiles.directoryVerified, profiles.directoryDenied) {
        if (!state.logged || !canDisplayProfile(libraryRoute)) {
            branchCount = 0
            return@LaunchedEffect
        }
        val store = ParallelStore(branchPrefs(libraryRoute))
        ParallelStore.changes.collect {
            branchCount =
                withContext(Dispatchers.IO) {
                    runCatching { store.list().size }.getOrDefault(0)
                }
        }
    }
    val toolsEditable = canEditTarget(session) && session.allowsTaskTools()
    val transcriptAvailable =
        if (currentRoom == null) {
            showVerifiedHistory
        } else {
            showSessionHistory && currentRoom.created && currentRoom.members.isNotEmpty() && canDisplayProfile(currentRoom.profile)
        }
    val timelineReading =
        remember(
            taskAccess,
            session,
            session.botProfile,
            session.historySessionId,
            session.sessionId,
            session.accessRevision,
            session.historyEpoch,
            showVerifiedHistory,
        ) {
            TimelineReading(
                ctx,
                api,
                state,
                accountKey,
                session,
                sprint,
                taskAccess,
                canRead = {
                    showVerifiedHistory &&
                        canDisplayProfile(session.botProfile) &&
                        !isSessionDenied(session) &&
                        !historyLoader.crossesForkBoundary(session)
                },
                unauthorized = ::handle401,
            )
        }
    val linkTarget = if (showVerifiedHistory) taskAccess.locate(session) else null
    val linkPreviews =
        remember(timelineReading, linkTarget?.owner, linkTarget?.sessionEpoch) {
            linkTarget?.let { SessionLinkPreviews(api, wave2.analytics, scope, it, taskAccess, state, ::handle401) }
        }

    fun revealQuestion(location: TimelineLocation?) {
        if (location != null && timelineReading.current() && location.belongsTo(state.current)) {
            requestedLocation = location
        } else if (state.current === session) {
            session.queueNotice = "消息已变化。请重新选择。"
        }
    }

    val transcriptAuth = state.authGeneration
    val transcriptBinding = currentRoomSlot?.let(groups::attachmentScope)
    var transcriptRequest by remember(
        session,
        session.historySessionId,
        session.historyEpoch,
        session.accessRevision,
        session.previewUnavailable,
        session.botProfile,
        currentRoom?.key,
        transcriptBinding,
        transcriptAuth,
        transcriptAvailable,
    ) {
        mutableStateOf<TranscriptRequest?>(null)
    }
    val transcriptTarget =
        if (transcriptAvailable && !session.previewUnavailable) {
            val roomRead = currentRoom?.let(groups::captureRoomRead)
            ConversationTranscriptTarget(session, currentRoom?.key) {
                state.logged &&
                    state.authGeneration == transcriptAuth &&
                    canDisplayProfile(session.botProfile) &&
                    !isSessionDenied(session) &&
                    roomSlot(session)?.let(groups::attachmentScope) == transcriptBinding &&
                    if (currentRoom == null) {
                        !historyLoader.crossesForkBoundary(session)
                    } else {
                        canDisplayProfile(currentRoom.profile) && roomRead?.invoke() == true
                    }
            }
        } else {
            null
        }

    fun openTranscriptTool(tool: TranscriptTool): Boolean =
        transcriptTarget?.open(state.current, transcriptRequest, tool) { transcriptRequest = it } == true

    val inboxItems = rememberInboxItems(state, groups, ::canDisplayProfile, taskAccess, sprint::isPhysicalSessionDenied)
    val pendingGroups =
        if (minimal) {
            inboxItems.mapNotNull { it.target as? InboxTarget.Group }.distinctBy { it.room.key }
        } else {
            emptyList()
        }
    val pendingGroupBanner: @Composable () -> Unit = {
        PendingGroupBanner(pendingGroups) { requestedRooms = pendingGroups.mapTo(mutableSetOf()) { it.room.key } }
    }
    val scheduleProfile = currentRoom?.profile ?: session.botProfile ?: nextRoute()
    val resultCache = remember(workspaces, scheduleProfile) { scheduleProfile?.let(workspaces::forProfile) }
    LaunchedEffect(resultCache) {
        resultCache?.accessRevision?.collect { scheduleCacheRevision++ }
    }
    LaunchedEffect(workspace) {
        if (workspace == null) scheduleCacheRevision++
    }
    val resultProfiles = if (profiles.directoryDenied) emptyList() else botDirectory?.profiles

    fun canPresentResult(source: ResultSource) = source.canListInInbox(sprint::isDirectoryDenied, sprint::isPhysicalSessionDenied)
    val visibleResults =
        if (state.logged) {
            visibleResultEntries(resultInbox, workspaces, groups, resultProfiles).filter { canPresentResult(it.source) }
        } else {
            emptyList()
        }
    val resultEntries = visibleResults.filterNot { it.source.kind == ResultKind.Schedule }
    val resultEpoch = resultInbox.generation
    val resultAuth = state.authGeneration

    fun privateChatReview(): ChatReview? {
        if (currentRoom != null || session.hostedRoomKey != null) return null
        if (!transcriptAvailable || session.previewUnavailable) return null
        val grant = inputHistoryGrant(session)
        val discoveries = DiscoveryReview(taskAccess, session, wave2.libraryIndex)
        return ChatReview(
            session,
            current = {
                state.logged &&
                    state.authGeneration == resultAuth &&
                    state.current === session &&
                    roomSlot(session)?.let(groups::roomForDraft) == null &&
                    canDisplayProfile(session.botProfile) &&
                    !isSessionDenied(session) &&
                    !historyLoader.crossesForkBoundary(session)
            },
            timeline = timelineReading::current,
            input = { grant != null && inputHistoryGrant(session) == grant },
            results = { discoveries.current(session, taskAccess, wave2.libraryIndex) },
        )
    }

    fun roomResultReview(): RoomResultReview? {
        val room = currentRoom ?: return null
        val slot = currentRoomSlot
        if (!transcriptAvailable || session.previewUnavailable) return null
        val binding = groups.attachmentScope(slot)
        val retained = groups.captureRoomRead(room)
        val revision = session.accessRevision
        return RoomResultReview(room) {
            state.logged &&
                state.authGeneration == resultAuth &&
                resultInbox.generation == resultEpoch &&
                state.current === session &&
                session.accessRevision == revision &&
                !session.previewUnavailable &&
                !isSessionDenied(session) &&
                canDisplayProfile(session.botProfile) &&
                canDisplayProfile(room.profile) &&
                roomSlot(session) == slot &&
                groups.attachmentScope(slot) == binding &&
                groups.roomForDraft(slot)?.let { it.key == room.key && it.created && it.members.isNotEmpty() } == true &&
                retained()
        }
    }

    val taskSnapshot by remember(state, taskAccess, routes, sprint, resultEntries, accountLibrary) {
        derivedStateOf(structuralEqualityPolicy()) {
            buildParityCommandCenterSnapshot(
                serverOrigin = api.origin.toString().trimEnd('/'),
                serverLabel = if (api.phone != null) "本机" else api.origin.host,
                allowedProfiles = routes.toSet(),
                state = state,
                access = taskAccess,
                sprint = sprint,
                results = resultEntries,
                artifacts = accountLibrary.visible,
            )
        }
    }
    val unreadAccess = remember(profiles, groups, sprint, markers) { UnreadAccess(profiles, groups, sprint, markers) }
    val unreadIdentity = api.identity
    val unreadAuthentication = api.nativeGateway.authenticationGeneration
    val reads =
        remember(resultInbox, markers, state.authGeneration, unreadAccess, unreadIdentity, unreadAuthentication, parity, directoryRouter) {
            val generation = state.authGeneration
            ConversationReads(
                resultInbox,
                markers,
                onMarked = { parity.onboardingStore.mastered(GuidanceCue.Unread) },
                authorize = unreadAccess::capture,
                identities = { directoryRouter.identityIndex() },
            ) {
                state.logged &&
                    state.authGeneration == generation &&
                    api.identity == unreadIdentity &&
                    api.nativeGateway.authenticationGeneration == unreadAuthentication
            }
        }

    fun entryMatchesCurrent(entry: DirectorySession): Boolean =
        directoryRouter.identityIndex().findLocalSession(entry, state.sessions.values) === state.current

    fun localSnapshot(target: SessionState): UnreadSnapshot {
        if (!canListSessions(target.botProfile)) return UnreadSnapshot()
        val match =
            directoryRouter.identityIndex().let { idx ->
                state.directory.sessions().singleOrNull { idx.findLocalSession(it, state.sessions.values) === target }
            }
        return reads.snapshot(target, match, ::canPresentResult)
    }

    fun openLocalEntryAt(
        entry: ConversationReads.Entry,
        location: TimelineLocation?,
    ): Boolean {
        val key = entry.target.key
        val target = state.sessions[key] ?: state.composer.takeIf { it.key == key } ?: return false
        if (!entry.matches(target) || isSessionDenied(target) || !canListSessions(target.botProfile)) return false
        if (location != null && !location.belongsTo(target)) return false
        switchTo(key)
        if (state.current !== target) return false
        if (target.hostedRoomKey == null) {
            target.writePolicy = directoryRouter.resolveWritePolicy(target)
        }
        if (location != null) {
            requestedLocation = location
        } else {
            if (target.hostedRoomKey == null) historyLoader.requestSessionHistory(target)
            when (directoryRouter.planLocalOpen(target, hasExplicitLocation = false)) {
                SessionOpenAction.ReadOnlyHistoryOnly -> Unit
                SessionOpenAction.ReconcileObservedReceipt -> {
                    val bot = target.botProfile
                    val auth = state.authGeneration
                    if (bot != null) {
                        scope.launch {
                            observationCoordinator.reconcileObservedCheckpoint(target, bot, auth) {
                                state.logged &&
                                    state.authGeneration == auth &&
                                    state.sessions[target.key] === target &&
                                    !isSessionDenied(target)
                            }
                        }
                    }
                }
                SessionOpenAction.AttachLiveStream -> observeDirectorySession(target)
            }
        }
        revealDestinationChat()
        reads.entering(entry)
        return true
    }

    fun openLocalEntry(entry: ConversationReads.Entry): Boolean = openLocalEntryAt(entry, null)

    @Composable
    fun RecheckConversations(current: SessionState? = null) {
        val generation = state.authGeneration

        fun canReview(bot: String) = profiles.directoryVerified && !profiles.directoryDenied && canListSessions(bot)
        val held =
            if (current == null) {
                heldConversations(state, ::canReview, sprint::isPhysicalSessionDenied)
            } else {
                listOfNotNull(current.botProfile?.takeIf(::canReview)?.let { HeldConversation(current, it) })
            }
        key(accountKey, generation, current) {
            ConversationRecheckAction(
                requests = held,
                check = { requests ->
                    if (!state.logged || generation != state.authGeneration) return@ConversationRecheckAction emptyList()
                    val found =
                        recheckConversations(
                            requests,
                            state,
                            api,
                            profiles,
                            sprint,
                            historyLoader,
                            unavailable = ::evictUnavailablePhysicalSession,
                            deniedDirectory = { bot ->
                                sprint.setDirectoryDenied(bot, true)
                                resultInbox.invalidateDeniedNotifications()
                                sprint.archivedEntries.remove(bot)
                                archives.forget(bot)
                            },
                            unauthorized = ::handle401,
                        )
                    if (found.isNotEmpty() && state.logged && generation == state.authGeneration) {
                        persist(sync = true)
                        directoryPolling.pull()
                    }
                    found
                },
                visible = { item ->
                    state.logged &&
                        generation == state.authGeneration &&
                        item.current(state) &&
                        canReview(item.profile) &&
                        !isSessionDenied(item.target)
                },
                open = { target -> openLocalEntry(ConversationReads.Entry(target, localSnapshot(target))) },
                currentOnly = current != null,
            )
        }
    }
    BindRelayNotifications(
        activity,
        dashboardAccount,
        state,
        noticeOpenings,
        directoryReady = profiles.directoryVerified || profiles.directoryDenied || profiles.directoryError.isNotBlank(),
        mayLeave = scheduleNavigation.canLeaveWorkspace() && scheduleNavigation.canLeavePane(),
        allowed = { bot, id ->
            profiles.directoryVerified &&
                !profiles.directoryDenied &&
                canListSessions(bot) &&
                !sprint.isPhysicalSessionDenied(bot, id)
        },
        capture = { bot, id ->
            val key = profileSessionKey(bot, id)
            val index = directoryRouter.identityIndex()
            val target = index.findLocalSession(bot, id, localArchive = false, state.sessions.values)
            val directory =
                state.directory.sessions().singleOrNull {
                    key in index.normalizedForRouting(it).routingKeys(index.forkChildKeys)
                }
            if (canListSessions(bot)) reads.snapshot(target, directory, ::canPresentResult) else UnreadSnapshot()
        },
    ) { bot, info, snapshot ->
        val opened =
            openWorkspaceSession(info.id, profile = bot, sourceHint = info.source) { target, directory ->
                target.botProfile == bot &&
                    target.hostedRoomKey == null &&
                    !target.previewUnavailable &&
                    !isSessionDenied(target) &&
                    (!isExternalChannelSource(target.sourceChannel) || target.sourceChannel == info.source) &&
                    directory?.archived != true &&
                    directory?.allKnownKeys()?.any { sprint.isPhysicalSessionDenied(bot, it) } != true
            }
        if (opened) reads.entering(state.current, snapshot)
        opened
    }
    LaunchedEffect(activity.pendingQuickReplyReturn, profiles.directoryVerified, state.logged) {
        val record = activity.pendingQuickReplyReturn ?: return@LaunchedEffect
        if (!state.logged || !profiles.directoryVerified) return@LaunchedEffect
        if (!activity.consumeQuickReplyReturn(record)) return@LaunchedEffect
        val activeAccount = dashboardAccount
        val matchesAccount =
            activeAccount != null &&
                externalHandoffAccountHash(activeAccount.storage.identity) == record.accountKeyHash &&
                activeAccount.api.origin
                    .toString()
                    .trimEnd('/') == record.origin.trimEnd('/')
        if (!matchesAccount ||
            !canListSessions(record.profile) ||
            sprint.isPhysicalSessionDenied(record.profile, record.sessionId)
        ) {
            Toast.makeText(ctx, "请连接原账号后打开原会话核对草稿。", Toast.LENGTH_LONG).show()
            return@LaunchedEffect
        }
        val opened =
            openWorkspaceSession(record.sessionId, profile = record.profile) { target, directory ->
                target.botProfile == record.profile &&
                    target.hostedRoomKey == null &&
                    !target.previewUnavailable &&
                    !isSessionDenied(target) &&
                    directory?.archived != true &&
                    directory?.allKnownKeys()?.any { sprint.isPhysicalSessionDenied(record.profile, it) } != true
            }
        if (opened) {
            val current = state.current
            if (current.botProfile == record.profile &&
                current.sessionId == record.sessionId &&
                current.hostedRoomKey == null &&
                !current.placeholderSid &&
                !current.previewUnavailable &&
                !isSessionDenied(current) &&
                !sprint.isPhysicalSessionDenied(record.profile, record.sessionId)
            ) {
                current.absorbPendingExternalDrafts(
                    state.drafts,
                    localSessionSlot(record.profile, record.sessionId, localArchive = false),
                )
            }
        }
    }
    val currentProgressJumpLocale by rememberUpdatedState(LocalHermesLocale.current)
    LaunchedEffect(
        activity.pendingAgentProgressJump,
        profiles.directoryVerified,
        profiles.directoryDenied,
        state.logged,
        state.restored,
        parity.agentProgressPublisher,
    ) {
        val route = activity.pendingAgentProgressJump ?: return@LaunchedEffect
        if (!state.logged) {
            if (activity.consumeAgentProgressJump(route)) {
                Toast.makeText(ctx, AgentProgressCopy.staleJumpNoAccount(currentProgressJumpLocale), Toast.LENGTH_LONG).show()
            }
            return@LaunchedEffect
        }
        if (profiles.directoryDenied) {
            if (activity.consumeAgentProgressJump(route)) {
                Toast.makeText(ctx, AgentProgressCopy.staleJumpDenied(currentProgressJumpLocale), Toast.LENGTH_LONG).show()
            }
            return@LaunchedEffect
        }
        if (!state.restored || !profiles.directoryVerified) return@LaunchedEffect
        if (!activity.consumeAgentProgressJump(route)) return@LaunchedEffect
        val authorizedSet =
            filterAuthorizedProgressProfiles(
                profiles = verifiedRoutes,
                isDirectoryDenied = { prof -> !canListSessions(prof) },
            )
        val localCandidates =
            buildList {
                addAll(state.sessions.values)
                if (state.sessions[state.composer.key] !== state.composer) add(state.composer)
            }
        val localMatches =
            localCandidates.filter { target ->
                target.botProfile == route.profileKey &&
                    target.hostedRoomKey == null &&
                    !target.stale &&
                    !target.archivedKnown &&
                    !isSessionDenied(target) &&
                    (
                        target.sessionId == route.sessionKey ||
                            target.storedSessionId == route.sessionKey ||
                            target.key == route.sessionKey
                    )
            }
        val localTarget = localMatches.singleOrNull()
        val dirKey = profileSessionKey(route.profileKey, route.sessionKey)
        val dirMatches =
            state.directory.sessions().filter { row ->
                row.sessionId == dirKey || row.storedSessionId == dirKey
            }
        val dirTarget = dirMatches.singleOrNull()
        val validation =
            validateAgentProgressJumpRoute(
                route = route,
                activeAccountId = accountKey,
                activeServerOrigin = api.origin.toString(),
                authorizedProfiles = authorizedSet,
                isExpiredOrDismissed = parity.agentProgressPublisher.isRouteDismissedOrSuperseded(route),
                isSessionValid = { profileKey, sessionKey, runKey ->
                    when {
                        localMatches.size > 1 || dirMatches.size > 1 -> false
                        localTarget != null -> {
                            val live = localTarget.live
                            val runValid =
                                isAgentProgressLocalRunValid(
                                    routeRunKey = runKey,
                                    routeSessionKey = sessionKey,
                                    liveRunKey = live?.startedAt?.toString(),
                                    liveFinished = live?.finished == true,
                                )
                            val dirBlocked =
                                dirTarget != null &&
                                    (
                                        dirTarget.archived ||
                                            !dirTarget.allowsWorkspaceTarget(profileKey) {
                                                sprint.isPhysicalSessionDenied(profileKey, it)
                                            }
                                    )
                            runValid && !dirBlocked
                        }
                        dirTarget != null ->
                            !dirTarget.archived &&
                                dirTarget.allowsWorkspaceTarget(profileKey) {
                                    sprint.isPhysicalSessionDenied(profileKey, it)
                                } &&
                                !sprint.isPhysicalSessionDenied(profileKey, sessionKey)
                        else -> false
                    }
                },
            )
        if (validation !is AgentProgressJumpValidation.Valid) {
            Toast.makeText(ctx, AgentProgressCopy.staleJumpDenied(currentProgressJumpLocale), Toast.LENGTH_LONG).show()
            return@LaunchedEffect
        }
        if (!scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) {
            Toast.makeText(ctx, AgentProgressCopy.staleJumpFinishEdit(currentProgressJumpLocale), Toast.LENGTH_LONG).show()
            return@LaunchedEffect
        }
        val opened =
            when {
                localTarget != null ->
                    openLocalEntry(
                        ConversationReads.Entry(localTarget, localSnapshot(localTarget)),
                    )
                dirTarget != null -> {
                    val sid = dirTarget.sessionId.rawSessionId().ifBlank { route.sessionKey }
                    openWorkspaceSession(
                        id = sid,
                        profile = route.profileKey,
                    ) { target, directory ->
                        target.botProfile == route.profileKey &&
                            target.hostedRoomKey == null &&
                            !target.previewUnavailable &&
                            !isSessionDenied(target) &&
                            directory?.archived != true &&
                            directory?.allKnownKeys()?.any {
                                sprint.isPhysicalSessionDenied(route.profileKey, it)
                            } != true
                    }
                }
                else -> false
            }
        if (!opened) {
            Toast.makeText(ctx, AgentProgressCopy.staleJumpOpenFailed(currentProgressJumpLocale), Toast.LENGTH_LONG).show()
        }
    }

    fun reviewTask(
        item: CommandCenterItem,
        showArtifacts: Boolean = false,
    ) {
        val source = item.source
        val owner = source.owner
        if (owner == null ||
            !taskAccess.retains(owner, source.sessionId?.takeIf { it.isNotBlank() }) ||
            owner.profile != source.profile ||
            source.serverId.trimEnd('/') != owner.server.trimEnd('/') ||
            source.location != null &&
            taskAccess.resolve(source.location, true) == null
        ) {
            state.hint = "无法核实原任务。请刷新后查看。"
            return
        }
        parity.review = TemporaryTaskReview(navigation.captureOrigin(state.current), item, showArtifacts)
    }

    fun privateDraftRecipient(profile: String): PrivateDraftRecipient? {
        val owner = taskAccess.owner(profile) ?: return null
        val slot = state.privateDraftSlot(profile)
        val binding = groups.attachmentScope(slot)
        if (binding.roomKey != null || groups.roomForDraft(slot) != null) return null
        val editor = state.composer.takeIf { it.botProfile == profile }
        if (editor != null && (!canEditTarget(editor) || editor.previewUnavailable || editor.stale)) return null
        return PrivateDraftRecipient(owner, binding, editor)
    }

    val agentActions =
        agentPanelActions(
            ownerForBot = { profile -> parity.ownerForBot(profile) },
            modelFor = { actor ->
                agentPanelModel(
                    actor,
                    profiles.summaries[actor.profile],
                    profiles.details[actor.profile],
                    taskSnapshot.items,
                    offline = !networkOnline || networkRestricted,
                    defaultProfile = profiles.directory?.defaultProfile,
                )
            },
            avatarFor = { profiles.avatars[it.profile] },
            openPage = parity::openForBot,
            openProfile = { actor, field ->
                if (!taskAccess.retains(actor)) {
                    CHANGED_ROUTE_OWNER
                } else if (!scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) {
                    "请先完成当前编辑。"
                } else {
                    workspace =
                        HermesWorkspace.Settings(
                            actor.profile,
                            ConsolidatedSettingsSection.MANAGED_PROFILE,
                            openBot = true,
                            requestedOwner = actor,
                            requestedField = field,
                        )
                    null
                }
            },
            openSchedule = { actor ->
                if (!taskAccess.retains(actor)) {
                    CHANGED_ROUTE_OWNER
                } else if (!scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) {
                    "请先完成当前编辑。"
                } else {
                    navigation.showDetail(HermesWorkspace.Schedule(sourceProfile = actor.profile, requestedOwner = actor))
                    null
                }
            },
            openDraft = { actor ->
                when {
                    !taskAccess.retains(actor) -> CHANGED_ROUTE_OWNER
                    !canChat(actor.profile) -> "请先连接实例并刷新 Bot 列表。"
                    !scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane() -> "请先完成当前编辑。"
                    privateDraftRecipient(actor.profile)?.owner != actor -> "请先处理该 Bot 的群聊草稿或检查权限。"
                    else -> {
                        openBotDraft(actor.profile, actor.login)
                        if (state.current === state.composer && state.current.botProfile == actor.profile) null else CHANGED_ROUTE_OWNER
                    }
                }
            },
            review = { actor, task ->
                val original = task.source
                val item =
                    original?.let { selected ->
                        taskSnapshot.items.singleOrNull { it.belongsToAgent(actor) && it.matchesSelection(selected) }
                    }
                if (item == null ||
                    !taskAccess.retains(actor, item.source.sessionId?.takeIf { it.isNotBlank() }) ||
                    item.source.location?.let { taskAccess.resolve(it, true) == null } == true
                ) {
                    "任务已变化。请重新查看。"
                } else {
                    // The review must restore the original conversation, not the dismissed menu.
                    if ((parity.activeChatOverlay as? ParityChatOverlay.AgentQuickPanel)?.owner == actor) {
                        parity.activeChatOverlay = null
                    }
                    reviewTask(item)
                    null
                }
            },
        )

    fun reviewPrompt(
        wanted: InboxTarget.Prompt,
        thread: SessionState,
    ) {
        val item =
            taskSnapshot.items.singleOrNull { item ->
                val source = item.source
                source.location?.sameTurn(thread) == true &&
                    wanted.startedAt == source.location.startedAt &&
                    wanted.sessionKey == thread.key &&
                    source.prompt?.promptSection() == wanted.section &&
                    (wanted.location == null || wanted.location == source.location) &&
                    (wanted.prompt == null || source.prompt === wanted.prompt) &&
                    source.pendingCard(thread) != null
            }
        if (item != null) reviewTask(item) else state.hint = "请求已处理或已变化。请刷新后查看。"
    }
    BindPromptNotifications(
        activity,
        dashboardAccount,
        state,
        markers,
        noticeOpenings,
        allowed = { profiles.directoryVerified && !profiles.directoryDenied && canListSessions(it) },
        denied = sprint::isPhysicalSessionDenied,
        snapshot = ::localSnapshot,
    ) { target, captured ->
        val thread = taskAccess.session(target.sessionKey)
        if (thread != null && captured.matches(thread)) {
            reviewPrompt(target, thread)
        } else {
            state.hint = "无法核实原请求。请打开动态查看。"
        }
    }
    val archivedCount =
        organization.entries.count { row ->
            row.shelf == SessionShelf.Archived &&
                row.entry?.storedSessionId !in personalAccess.pending &&
                canListSessions(row.entry?.sessionId?.sessionProfile())
        }
    val cachedScheduleJobs =
        remember(resultCache, scheduleCacheRevision, state.logged) {
            if (state.logged) resultCache?.cachedJobs() else null
        }
    val schedulesBlocked =
        remember(resultCache, scheduleCacheRevision, state.logged) {
            !state.logged || resultCache?.cannotReadJob(null) != false
        }
    val drawerCounts =
        computeDrawerCounts(
            inboxItems = inboxItems,
            resultEntries = resultEntries,
            cachedJobs = cachedScheduleJobs,
            schedulesBlocked = schedulesBlocked,
            branchCount = branchCount,
            archivedCount = archivedCount,
        )
    val activeResult = requestedResult?.takeIf { it.current && noticeOpenings.permitted() }
    val resultLock = remember(activity) { AndroidPhoneLock(activity) }
    DisposableEffect(activeResult, resultLock) {
        val watch = activeResult?.let { resultLock.observe(it::revoke) }
        onDispose { watch?.close() }
    }
    val requestedItem =
        activeResult?.let { tap ->
            val receipts by resultInbox.state.collectAsState()
            tap.target(visibleResults, receipts.entries)
        }
    val requestedSource = requestedItem?.source
    var retryNotice by remember(activeResult) { mutableStateOf(false) }
    val hiddenResult =
        requestedSource?.takeIf { source ->
            minimal &&
                !profiles.directoryDenied &&
                !profiles.loginExpired &&
                source.confirmStandardMode(
                    verified = profiles.directoryVerified && source.profile in verifiedRoutes,
                    refreshFailed = !profiles.directoryVerified && !profiles.directoryDenied && profiles.directoryError.isNotBlank(),
                    cachedGrant = source.profile?.let(profiles::avatarGrant) != null,
                )
        }
    val canOpenResult = requestedResult == null || scheduleNavigation.canLeaveWorkspace() && scheduleNavigation.canLeavePane()
    ResultNoticeEffect(
        requestedResult,
        { requestedResult },
        activeResult,
        state.logged,
        requestedSource,
        retryNotice,
        profiles.directoryVerified,
        profiles.directoryDenied,
        profiles.directoryError,
        minimal,
        canOpenResult,
    ) { tap ->
        if (activeResult == null || !resultLock.unlocked() || !resultInbox.validNotification(tap)) {
            requestedResult = null
            return@ResultNoticeEffect
        }
        val key = tap.key
        if (!canOpenResult || retryNotice) return@ResultNoticeEffect
        if (!state.logged || hiddenResult != null) return@ResultNoticeEffect
        if (!profiles.directoryVerified && !profiles.directoryDenied && profiles.directoryError.isBlank()) return@ResultNoticeEffect
        val account = dashboardAccount
        if (account == null ||
            requestedItem == null ||
            requestedSource == null ||
            !requestedSource.visibleTo(resultProfiles) ||
            profiles.directoryDenied ||
            minimal &&
            requestedSource.kind != ResultKind.Native
        ) {
            requestedResult = null
            state.hint = "此结果目前无法访问"
            return@ResultNoticeEffect
        }
        val generation = state.authGeneration
        val review =
            reviewResultNotice(account, requestedItem, profiles, sprint, groups, ::evictUnavailablePhysicalSession) {
                requestedResult === tap &&
                    noticeOpenings.permitted() &&
                    state.logged &&
                    state.authGeneration == generation &&
                    activity.dashboard.account === account &&
                    resultInbox.validNotification(tap) &&
                    resultLock.unlocked()
            }
        currentCoroutineContext().ensureActive()
        if (requestedResult !== tap) return@ResultNoticeEffect
        if (!noticeOpenings.permitted()) {
            requestedResult = null
            return@ResultNoticeEffect
        }
        if (review.access == ResultNoticeAccess.Retry && resultInbox.validNotification(tap)) {
            retryNotice = true
            return@ResultNoticeEffect
        }
        requestedResult = null
        if (review.result == null || !resultInbox.validNotification(tap)) {
            resultInbox.invalidateDeniedNotifications()
            state.hint = "无法核实这条通知，请回到消息列表查看"
            return@ResultNoticeEffect
        }
        cachedNotice = key.takeIf { review.access == ResultNoticeAccess.Cached }
        if (resultInbox.currentResult(requestedItem, resultEpoch)) {
            openResult = ResultReadingTarget(requestedItem, resultEpoch, review.result)
        }
    }
    if (activeResult != null && state.logged && canOpenResult && !minimal && requestedSource?.kind == ResultKind.Group) {
        GroupNoticeProgress(
            retryNotice,
            onRetry = { if (requestedResult === activeResult) retryNotice = false },
            onDismiss = { if (requestedResult === activeResult) requestedResult = null },
        )
    }
    val displayed = openResult
    val shownEntry =
        displayed?.let { target ->
            resultEntries.singleOrNull { entry ->
                target.stored.key == entry.key &&
                    target.display(entry) != null &&
                    noticeOpenings.permitted() &&
                    resultInbox.currentResult(entry, target.epoch)
            }
        }
    LaunchedEffect(displayed, shownEntry) {
        if (displayed != null && openResult === displayed && shownEntry == null) openResult = null
    }

    fun openResultDiscussion(
        item: TaskResult,
        generation: Int,
        stored: TaskResult,
        epoch: Long,
        reader: ResultReadingTarget?,
    ): Boolean {
        val source = item.source
        val profile = source.profile ?: return false
        if (!state.logged ||
            generation != state.authGeneration ||
            openResult !== reader ||
            !resultInbox.currentResult(stored, epoch) ||
            (if (reader != null) reader.display(stored) != item else stored != item || item.source.kind != ResultKind.Native) ||
            !noticeOpenings.permitted() ||
            cachedNotice == item.key ||
            !canDisplayProfile(profile) ||
            !canPresentResult(source)
        ) {
            return false
        }
        var captured: ConversationReads.Entry? = null
        when (source.kind) {
            ResultKind.Native -> {
                if (!canListSessions(profile)) return false
                val opened =
                    openWorkspaceSession(source.owner, item.rowId, profile) { target, directory ->
                        if (isSessionDenied(target) ||
                            directory?.allKnownKeys()?.any { sprint.isPhysicalSessionDenied(profile, it) } == true
                        ) {
                            return@openWorkspaceSession false
                        }
                        val snapshot = reads.snapshot(target, directory, ::canPresentResult)
                        captured = source.discussionEntry(target, snapshot)
                        captured != null
                    }
                if (!opened) return false
            }
            ResultKind.Group -> {
                val room = groups.rooms.singleOrNull { it.key == source.owner && it.profile == profile } ?: return false
                if (!groups.canReadRoom(room)) return false
                val snapshot = reads.snapshot(room, groups.history(room))
                val target = draftForGroup(room)
                captured = source.discussionEntry(target, snapshot) ?: return false
                selectGroup(target)
                requestedGroupEvent = GroupEventLocation(room.key, item.eventId)
                revealDestinationChat()
            }
            ResultKind.Schedule, ResultKind.Legacy -> return false
        }
        val entry = captured ?: return false
        if (navigation.page != HomePage.Chat || !entry.matches(state.current)) return false
        reads.entering(entry)
        return true
    }

    if (displayed != null && shownEntry != null) {
        val entry = shownEntry
        val item = requireNotNull(displayed.display(entry))
        val source = item.source
        val storageSession =
            state.sessions.values.singleOrNull {
                item.storageIssue != null &&
                    source.kind == ResultKind.Native &&
                    source.profile == it.botProfile &&
                    source.owner == it.sessionId &&
                    !it.previewUnavailable &&
                    !isSessionDenied(it)
            }
        val checkAuth = state.authGeneration
        ResultDialog(
            item,
            resultProfiles,
            cachedOnly = cachedNotice == item.key,
            onRead = {
                if (entry.unread) {
                    resultInbox.readVisibleBatch(
                        displayed.epoch,
                        listOf(entry),
                        allowed = {
                            state.logged &&
                                state.authGeneration == checkAuth &&
                                openResult === displayed &&
                                noticeOpenings.permitted() &&
                                resultLock.unlocked() &&
                                canPresentResult(entry.source)
                        },
                        markNotes = {},
                    )
                }
            },
            onSource =
                if (cachedNotice != item.key &&
                    (source.kind == ResultKind.Native || source.kind == ResultKind.Group) &&
                    source.profile != null &&
                    canDisplayProfile(source.profile)
                ) {
                    {
                        if (openResultDiscussion(item, checkAuth, entry, displayed.epoch, displayed)) {
                            openResult = null
                        } else {
                            state.hint = "无法核实原讨论，请回到消息列表查看"
                        }
                    }
                } else {
                    null
                },
            onDismiss = { if (openResult === displayed) openResult = null },
            onCheckStorage =
                storageSession?.takeUnless { cachedNotice == item.key }?.let { original ->
                    suspend {
                        resultInbox.checkReplyStorage(item, original, sprint, checkAuth) {
                            state.logged &&
                                state.authGeneration == checkAuth &&
                                openResult === displayed &&
                                resultInbox.currentResult(entry, displayed.epoch) &&
                                state.sessions[original.key] === original &&
                                canDisplayProfile(source.profile)
                        }
                    }
                },
        )
    }
    LaunchedEffect(requestedPrompt, inboxItems) {
        val target = requestedPrompt ?: return@LaunchedEffect
        if (target.section == null &&
            inboxItems.none { item ->
                when (val origin = item.target) {
                    is InboxTarget.Prompt -> origin.sessionKey == target.sessionKey
                    is InboxTarget.Directory ->
                        directoryRouter.identityIndex().findLocalSession(origin.entry, state.sessions.values)?.key == target.sessionKey
                    is InboxTarget.Group -> false
                }
            }
        ) {
            requestedPrompt = null
            if (session.key == target.sessionKey) state.hint = "这项请求已处理或更新"
        }
    }
    LaunchedEffect(session.key, currentRoom?.key) {
        if (requestedPrompt?.sessionKey != session.key) requestedPrompt = null
        if (requestedGroupAction?.room?.key != currentRoom?.key) requestedGroupAction = null
        if (requestedGroupEvent?.roomKey != currentRoom?.key) requestedGroupEvent = null
    }

    fun showResultDetails(result: TaskResult) {
        if (!state.logged || state.authGeneration != navigation.generation) return
        val current = resultEntries.firstOrNull { it == result && canPresentResult(it.source) } ?: return
        if (current.source.kind == ResultKind.Group) {
            val room = groups.noticeRoom(current.source) ?: return
            val granted = noticeOpenings.begin(groups.captureNoticeRoom(current.source))
            val generation = state.authGeneration
            scope.launch {
                if (!granted() || !state.logged || state.authGeneration != generation) return@launch
                try {
                    groups.refreshRooms(room.profile, setOf(room.id))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (failure is ApiException && failure.httpCode == 401) handle401(generation)
                }
            }
        } else {
            noticeOpenings.begin()
        }
        if (resultInbox.currentResult(current, resultEpoch)) openResult = ResultReadingTarget(current, resultEpoch)
    }

    parity.review?.let { selection ->
        val source = selection.item.source
        val owner = source.owner
        val targetProfile = source.profile

        fun currentReview() =
            parity.review === selection &&
                taskAccess.active &&
                navigation.overlay == selection.origin.overlay &&
                navigation.workspace == selection.origin.workspace &&
                state.current.key == selection.origin.sessionKey
        TemporaryTaskSheet(
            selection = selection,
            access = taskAccess,
            scope = scope,
            markers = markers,
            artifacts = accountLibrary.visible,
            onOpenArtifact = { artifact ->
                if (currentReview() && navigation.isCurrentOrigin(selection.origin, state.current) && accountLibrary.canRead(artifact)) {
                    parity.review = null
                    parity.activeRoute = null
                    navigation.showDetail(HermesWorkspace.Library(artifact.profile, artifact.id))
                }
            },
            allowSessionApproval = !minimal && canChat(targetProfile) && isPrivateAuthorityContract(chatContracts[targetProfile]),
            current = ::currentReview,
            onStop = { item ->
                if (currentReview()) {
                    parity.review = null
                    parity.chooseStop(state.current, source.location, item)
                }
            },
            onEnter = enter@{ item ->
                if (!currentReview() ||
                    !navigation.isCurrentOrigin(selection.origin, state.current) ||
                    owner == null ||
                    !taskAccess.retains(owner, source.sessionId?.takeIf(String::isNotBlank)) ||
                    !scheduleNavigation.canLeaveWorkspace() ||
                    !scheduleNavigation.canLeavePane()
                ) {
                    parity.review = null
                    state.hint = "原页面已变化。请重新选择任务。"
                    return@enter
                }
                val exact = taskAccess.resolve(source.location, true)
                val sid = source.sessionId
                val entered =
                    when {
                        exact != null -> openLocalEntry(ConversationReads.Entry(exact, localSnapshot(exact)))
                        source.location != null || sid.isNullOrBlank() -> false
                        else ->
                            openWorkspaceSession(
                                sid,
                                profile = targetProfile,
                                sourceHint = if (source.schedule != null) "cron" else null,
                            ) { target, entry ->
                                taskAccess.retains(owner, sid) &&
                                    target.botProfile == targetProfile &&
                                    !isSessionDenied(target) &&
                                    !target.previewUnavailable &&
                                    entry?.allKnownKeys()?.none { sprint.isPhysicalSessionDenied(targetProfile, it) } != false
                            }
                    }
                parity.review = null
                if (!entered) {
                    state.hint = "无法核实原对话。请刷新后查看。"
                    return@enter
                }
                parity.activeRoute = null
                if (exact != null && item.source.pendingCard(exact) != null) {
                    requestedPrompt = InboxTarget.Prompt(exact.key, exact.live?.startedAt, source.prompt?.promptSection())
                }
            },
            onDismiss = { if (parity.review === selection) parity.review = null },
            approvalJobSelections = approvalJobSelections,
            approvalAccountKey = accountKey,
        )
    }

    if (showResults && state.logged) {
        ResultHistoryDialog(
            onDismiss = { showResults = false },
            results = resultEntries,
            onResult = ::showResultDetails,
        )
    }
    var memberApproval by remember(profiles, currentRoom?.key) { mutableStateOf<GroupSeatApproval?>(null) }
    val approvalMemberId = memberApproval?.member?.id

    fun openMemberApproval(member: HostedGroupMember) {
        val activeRoom = currentRoom ?: return
        val slot = currentRoomSlot ?: return
        val original = taskAccess.owner(member.profile)
        val host = taskAccess.owner(activeRoom.profile)
        if (!member.isLocal ||
            original == null ||
            host == null ||
            activeRoom.members.singleOrNull { it.id == member.id } != member
        ) {
            state.hint = "请先刷新群成员和 Bot 列表"
            return
        }
        val canRead = groups.captureRoomRead(activeRoom)
        memberApproval =
            GroupSeatApproval(member, original) {
                val latest = groups.roomForDraft(slot)
                state.current === session &&
                    taskAccess.retains(original) &&
                    taskAccess.retains(host) &&
                    canRead() &&
                    latest?.key == activeRoom.key &&
                    latest.members.singleOrNull { it.id == member.id } == member
            }
    }
    val approvalActive = memberApproval?.allowed?.invoke() == true
    LaunchedEffect(approvalActive, memberApproval) {
        if (!approvalActive && memberApproval?.allowed?.invoke() == false) {
            memberApproval = null
            state.hint = "成员身份已变化，请重新选择"
        }
    }
    val roomProfile = currentRoom?.profile ?: session.botProfile ?: nextRoute() ?: primaryBot
    val forkClicks = remember(state, state.authGeneration) { ForkClickWindow() }
    val forkAction =
        remember(prefs, session, state.authGeneration) {
            DirectForkAction(
                ParallelStore(branchPrefs(session.botProfile)),
                api.parallelBackend(api.nativeGateway.forSession(session.botProfile)),
                forkClicks,
            )
        }
    DisposableEffect(forkAction) { onDispose { forkAction.leave() } }
    val forkContext =
        listOfNotNull(session.sessionId, session.storedSessionId).firstOrNull { id ->
            val qualified = profileSessionKey(session.botProfile, id)
            forkLinks.any { it.childSessionId == qualified || it.parentSessionId == qualified || it.parentAlias == qualified }
        }

    var reviewFork by remember(forkAction, taskAccess, session.historySessionId) { mutableStateOf<QuestionFork?>(null) }

    fun createFork(
        message: ChatMsg,
        initialDraft: String?,
        permitted: () -> Boolean,
    ) {
        val auth = state.authGeneration
        val edit = session.rewrite?.takeIf { it.message == message && initialDraft != null }
        if (!permitted()) {
            session.queueNotice = "原会话或连接已变化。请重新选择。"
            return
        }
        forkAction.start(
            state.appScope,
            ForkSource(session, message),
            canNavigate = {
                permitted() &&
                    state.logged &&
                    state.authGeneration == auth &&
                    state.current === session &&
                    workspace == null &&
                    navigation.page == HomePage.Chat
            },
            onOpen = openFork@{ destination ->
                val id = destination.child
                val owner = session.botProfile
                if (owner == null || sprint.isPhysicalSessionDenied(owner, id) || !permitted()) {
                    state.hint = "已停止切换。请在原会话中核对分支。"
                    return@openFork false
                }
                val child =
                    state.sessions.values.firstOrNull {
                        it.botProfile == session.botProfile &&
                            (it.sessionId == id || it.storedSessionId == id)
                    }
                        ?: state.trackSession(id, session.botProfile, exactSlotOnly = true).also {
                            // Only a verified branch receipt inherits its direct parent's channel before directory refresh.
                            it.sourceChannel = session.sourceChannel?.takeIf(::isVerifiedDirectSource)
                        }
                if (child.title.isNullOrBlank()) child.title = destination.title
                if (destination.watermark == null) child.pendingForkSnapshot = id
                if (child.messages.isEmpty() && child.appliedHistory == null) {
                    child.forkPreview = forkPreview(session.displayHistory, destination.sourceRowIds)
                }
                val cleanDraft = initialDraft?.takeIf(String::isNotBlank)
                val opened =
                    openWorkspaceSession(id, destination.watermark, owner, draft = cleanDraft) { target, _ ->
                        permitted() &&
                            target === child &&
                            target.botProfile == owner &&
                            !sprint.isPhysicalSessionDenied(owner, id) &&
                            (cleanDraft == null || target.acceptsForkDraft())
                    }
                if (opened && edit != null && session.rewrite === edit && edit.editor.text.toString() == cleanDraft) {
                    session.finishRewrite(edit, handedOff = true)
                } else if (!opened && state.current === session) {
                    state.hint = "分支已创建。草稿保留在原会话，请在对话列表中核对。"
                }
                opened
            },
            onFailure = { error ->
                if (state.logged && state.authGeneration == auth && state.current === session) {
                    if (error is ApiException && error.httpCode == 401) handle401(auth) else state.hint = parallelError(error)
                }
            },
        )
    }

    fun startFork(
        message: ChatMsg,
        initialDraft: String? = null,
    ) {
        val origin = session.locateHistoryMessage(message)
        val edit = session.rewrite?.takeIf { initialDraft != null }
        val profile = session.botProfile
        val owner = profile?.let(taskAccess::owner)
        val grant = taskAccess.routeEpoch
        val permitted = profile?.let { sprint.captureSessionRecheck(it, session.knownSessionKeys()) }
        val observed = session.appliedHistory

        fun current() =
            origin != null &&
                origin.belongsTo(session) &&
                origin.hasCandidate(session) &&
                profile != null &&
                owner != null &&
                state.current === session &&
                taskAccess.routeEpoch == grant &&
                permitted?.invoke() == true &&
                taskAccess.retains(owner, session.sessionId) &&
                taskAccess.retains(owner, session.historySessionId) &&
                canChat(profile) &&
                canEditTarget(session) &&
                isPrivateAuthorityContract(chatContracts[profile]) &&
                session.appliedHistory == observed &&
                !session.stale &&
                !session.running &&
                !session.directoryLegacy &&
                !session.showingPreview &&
                (
                    initialDraft == null ||
                        edit != null &&
                        edit.message == message &&
                        session.rewrite === edit &&
                        edit.editor.text.toString() == initialDraft &&
                        !edit.submitting
                )

        if (!current()) {
            session.queueNotice = "请先同步原会话，核对分支起点。"
            return
        }
        if (message.role == "user") {
            reviewFork = QuestionFork(message, initialDraft, ::current) { createFork(message, initialDraft, ::current) }
        } else {
            createFork(message, initialDraft, ::current)
        }
    }
    reviewFork?.let { review ->
        QuestionForkDialog(review) { reviewFork = null }
    }

    fun showForkComparison() {
        val id = forkContext ?: return
        forkAction.leave()
        workspace = HermesWorkspace.Plans(ParallelRoute.Context(id), session.botProfile)
    }

    fun canPrepareInquiry(
        question: ScheduledInquiry,
        auth: Int,
    ): Boolean =
        state.logged &&
            auth == state.authGeneration &&
            !minimal &&
            canChat(question.profile) &&
            !sprint.isPhysicalSessionDenied(question.profile, question.session) &&
            !workspaces.forProfile(question.profile).cannotReadRun(question.jobId, question.session) &&
            groups.roomForDraft(state.privateDraftSlot(question.profile)) == null

    fun openScheduledInquiry(
        question: ScheduledInquiry,
        auth: Int,
        returnTo: String?,
    ): Boolean {
        if (!canPrepareInquiry(question, auth)) return false
        val target = question.profile
        val editor = state.composerFor(target)
        if (groups.roomForDraft(editor.composerSlot) != null || !canEditTarget(editor)) return false
        val placement = editor.prepareInquiry(question, accountKey, prefs)
        if (placement == InquiryDestination.Unavailable) return false
        botPreferences.select(target)
        nextProfile = target
        state.nextBot = target
        state.openComposer()
        persist()
        wave2.closeSplit()
        revealDestinationChat()
        navigation.scheduleReturn = returnTo
        return true
    }

    val homeMotion = rememberSlidingMotion(navigation.tab.ordinal)
    var pendingStandard by remember(navigation, usageMode) { mutableStateOf<StandardModeDestination?>(null) }

    fun actionLabel(key: AppStringKey): (HermesLocale) -> String = { AppStrings.resolve(it, key) }

    fun inStandardMode(
        label: (HermesLocale) -> String,
        shortcutOrigin: NavigationOrigin? = null,
        ready: () -> Boolean = { true },
        open: () -> Unit,
    ) {
        if (!state.logged || state.authGeneration != navigation.generation) return
        if (minimal) pendingStandard = StandardModeDestination(label, state.current, shortcutOrigin, ready, open) else open()
    }

    fun openSearch() = inStandardMode(actionLabel(AppStringKey.SETUP_SEARCH)) { parity.commandPaletteController.open() }

    fun openDirectory() = inStandardMode(actionLabel(AppStringKey.MENU_DIRECTORY), open = parity::openDirectory)

    fun canChangeTab(): Boolean = scheduleNavigation.canLeaveWorkspace() && scheduleNavigation.canLeavePane()

    fun navigateTab(tab: HomeTab) {
        if (!state.logged || state.authGeneration != navigation.generation || !canChangeTab()) return

        fun select() {
            if (navigation.page == HomePage.Chat) saveReadingPositionNow(state.current)
            forkAction.leave()
            wave2.closeSplit()
            scope.launch(start = CoroutineStart.UNDISPATCHED) { drawer.snapTo(DrawerValue.Closed) }
            navigation.selectTab(tab, nextRoute())
        }
        if (tab == HomeTab.Management) select() else inStandardMode(actionLabel(tab.titleKey), open = ::select)
    }

    fun chooseRecentPrivate() {
        fun allowed(target: SessionState): Boolean =
            target.hostedRoomKey == null &&
                groups.roomForDraft(target.composerSlot) == null &&
                !isExternalChannelSource(target.sourceChannel) &&
                !target.directoryViewOnly &&
                !target.stale &&
                !target.placeholderSid &&
                !isSessionDenied(target) &&
                target.botProfile != null &&
                canListSessions(target.botProfile)

        val latest =
            state.sessions.values
                .filter(::allowed)
                .maxByOrNull { it.updatedAt }
        if (allowed(state.current) && (state.current !== state.composer || state.composer.hasComposerDraft)) return
        val recent =
            state.directory
                .sessions()
                .asSequence()
                .filterNot { it.archived || it.isExternalChannel || it.isUnknownSource }
                .filter { entry ->
                    val owner = entry.sessionId.sessionProfile()
                    canChat(owner) &&
                        canListSessions(owner) &&
                        entry.allKnownKeys().none { sprint.isPhysicalSessionDenied(owner, it) } &&
                        directoryRouter.identityIndex().findLocalSession(entry, state.sessions.values)?.let(::allowed) != false
                }.maxByOrNull { it.lastActiveAt }
        if (recent != null && (latest == null || recent.lastActiveAt > latest.updatedAt)) {
            // Opening the app in minimal mode does not imply consent to resume the most recent server job.
            selectDirectorySession(recent, passive = true)
        } else if (latest != null) {
            switchTo(latest.key)
            historyLoader.requestSessionHistory(latest)
        } else if (!allowed(state.current)) {
            state.newChatFor(
                nextRoute()?.takeIf(::canDisplayProfile),
                bindInitial =
                    groups.roomForDraft(state.composer.composerSlot) == null,
            )
            persist()
        }
    }

    fun changeMode(
        mode: UsageMode,
        keepDestination: Boolean = false,
    ) {
        if (usageMode == mode) return
        navigation.viaHistory = false
        saveReadingPositionNow(state.current)
        if (mode == UsageMode.Minimal) {
            navigation.standardPage = navigation.page
            navigation.standardSession = state.currentKey
            navigation.page = HomePage.Chat
            chooseRecentPrivate()
            wave2.closeSplit()
        } else {
            if (!keepDestination) {
                val previous = navigation.standardSession?.let { state.sessions[it] }
                if (previous != null && canDisplayProfile(previous.botProfile) && !isSessionDenied(previous)) switchTo(previous.key)
                navigation.page = navigation.standardPage ?: HomePage.Messages
            } else {
                navigation.page = HomePage.Chat
                navigation.backTo = HomePage.Messages
            }
            navigation.standardSession = null
            navigation.standardPage = null
        }
        botPreferences.setUsageMode(mode)
        workspace = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) { drawer.snapTo(DrawerValue.Closed) }
    }

    pendingStandard?.let { target ->
        StandardModeRequest(
            target.message(LocalHermesLocale.current),
            onCancel = { if (pendingStandard === target) pendingStandard = null },
            onContinue = {
                if (pendingStandard === target) {
                    pendingStandard = null
                    if (state.logged && state.authGeneration == navigation.generation) {
                        target.continueOnce(navigation, state.current) {
                            changeMode(UsageMode.Standard, keepDestination = true)
                        }
                    }
                }
            },
        )
    }

    if (hiddenResult != null) {
        StandardModeRequest(
            hermesString(if (hiddenResult.kind == ResultKind.Group) AppStringKey.MODE_REVIEW_GROUP else AppStringKey.MODE_REVIEW_TASK),
            onCancel = { if (requestedResult === activeResult) requestedResult = null },
            onContinue = {
                if (requestedResult === activeResult &&
                    activeResult != null &&
                    noticeOpenings.permitted() &&
                    resultInbox.validNotification(activeResult)
                ) {
                    changeMode(UsageMode.Standard)
                }
            },
        )
    } else if (minimal) {
        requestedRooms?.let { keys ->
            val pending = pendingGroups.filter { it.room.key in keys }
            val only = pending.singleOrNull()
            if (pending.isEmpty()) {
                LaunchedEffect(keys) { requestedRooms = null }
            } else {
                StandardModeRequest(
                    only?.let { hermesString(AppStringKey.MODE_REVIEW_ROOM, LocalHermesLocale.current.isolateTitle(it.room.name)) }
                        ?: hermesString(AppStringKey.MODE_REVIEW_ROOMS),
                    onCancel = { requestedRooms = null },
                    onContinue = {
                        requestedRooms = null
                        if (only != null && groups.canReadRoom(only.room) && canDisplayProfile(only.room.profile)) {
                            changeMode(UsageMode.Standard, keepDestination = true)
                            openGroup(only.room)
                            requestedGroupAction = only
                        } else if (pending.size > 1) {
                            changeMode(UsageMode.Standard)
                            navigation.page = HomePage.Messages
                            navigation.groups = true
                        }
                    },
                )
            }
        }
    }

    var startupModeChecked by remember(state, accountKey, state.authGeneration) { mutableStateOf(false) }
    LaunchedEffect(state.restored, profiles.directoryVerified, usageMode, state.directory.hasResult, state.directory.error) {
        if (!startupModeChecked && state.restored && profiles.directoryVerified) {
            val savedNewChat = prefs.getString("mo_current_editor:$accountKey", null) != null && state.current === state.composer
            if (minimal &&
                navigation.page == HomePage.Chat &&
                initialPage == null &&
                !savedNewChat &&
                requestedResult == null &&
                requestedPrompt == null &&
                requestedGroupAction == null &&
                requestedLocation == null &&
                openResult == null
            ) {
                if (!state.directory.hasResult &&
                    state.directory.error == null &&
                    state.current === state.composer &&
                    !state.composer.hasComposerDraft
                ) {
                    return@LaunchedEffect
                }
                chooseRecentPrivate()
            }
            startupModeChecked = true
        }
    }
    LaunchedEffect(
        state.logged,
        state.queueRestoreReady,
        startupModeChecked,
        state.currentKey,
        state.composer.botProfile,
        state.composer.hasComposerDraft,
    ) {
        if (startupModeChecked || state.composer.hasComposerDraft) savePhoneEditor()
    }
    val openedAtInteraction = remember(dashboardAccount) { activity.lastInteractionAt }
    LaunchedEffect(
        dashboardAccount,
        state.logged,
        state.queueRestoreReady,
        state.currentKey,
        state.current.botProfile,
        profiles.directoryVerified,
        profiles.directoryDenied,
        foreground,
    ) {
        val account = dashboardAccount ?: return@LaunchedEffect
        val handoff = account.startupHandoff ?: return@LaunchedEffect
        if (!state.logged ||
            activity.dashboard.account !== account ||
            api.phone?.identity?.userId != handoff.home ||
            activity.lastInteractionAt != openedAtInteraction ||
            startupProfiles?.phonePreviewEpoch(handoff.bot) != handoff.previewEpoch ||
            foreground != Lifecycle.State.RESUMED ||
            !resultLock.unlocked()
        ) {
            account.startupHandoff = null
            return@LaunchedEffect
        }
        if (!state.queueRestoreReady || state.current !== session) return@LaunchedEffect
        if (state.current === state.composer && state.current.botProfile == null && !profiles.directoryDenied) {
            return@LaunchedEffect
        }
        account.startupHandoff = null
        val (_, readingApplied) =
            applyPhoneStartupHandoff(
                handoff = handoff,
                accountKey = accountKey,
                current = state.current,
                isComposer = state.current === state.composer,
                canDisplay = { bot ->
                    bot != null &&
                        canDisplayProfile(bot) &&
                        bot in
                        api.nativeGateway.knownDirectory
                            ?.profiles
                            .orEmpty() &&
                        !sprint.isDirectoryDenied(bot)
                },
                sessionDenied = { target ->
                    isSessionDenied(target) ||
                        target.knownSessionKeys().any { it in personalAccess.pending } ||
                        roomSlot(target)?.let(groups::roomForDraft) != null
                },
            )
        if (readingApplied) saveReadingPositionNow(state.current)
    }
    LaunchedEffect(dashboardAccount, startupModeChecked, profiles.directoryVerified) {
        val account = dashboardAccount ?: return@LaunchedEffect
        val destination = account.taskDestination ?: return@LaunchedEffect
        if (!startupModeChecked || !profiles.directoryVerified || activity.dashboard.account !== account) return@LaunchedEffect
        account.taskDestination = null
        val profile = destination.owner.profile
        val sid = destination.sessionId
        val owner = taskAccess.owner(profile)
        if (owner == null ||
            owner.account != destination.owner.account ||
            !taskAccess.retains(owner, sid) ||
            navigation.workspace != null ||
            navigation.overlay != null ||
            !scheduleNavigation.canLeavePane() ||
            !scheduleNavigation.canLeaveWorkspace() ||
            requestedResult != null ||
            requestedPrompt != null ||
            openResult != null
        ) {
            state.hint = "未打开原任务。请在动态中重新选择。"
            return@LaunchedEffect
        }
        val opened =
            openWorkspaceSession(sid, profile = profile, sourceHint = if (destination.scheduled) "cron" else null) { target, entry ->
                taskAccess.retains(owner, sid) &&
                    target.botProfile == profile &&
                    !isSessionDenied(target) &&
                    !target.previewUnavailable &&
                    entry?.allKnownKeys()?.none { sprint.isPhysicalSessionDenied(profile, it) } != false
            }
        if (!opened) state.hint = "无法核对原任务。请在动态中刷新。"
    }
    LaunchedEffect(navigation.page, workspace) {
        val listVisible = navigation.page == HomePage.Messages || navigation.page == HomePage.History
        val activityVisible = (workspace as? HermesWorkspace.Directory)?.tab == HomeTab.Activity
        directoryPolling.drawer(listVisible && workspace == null || activityVisible || drawer.isOpen)
    }

    fun evictDeletedSessions(
        profile: String,
        deletedIds: Set<String>,
    ) {
        if (deletedIds.isEmpty()) return
        val qualifiedIds = deletedIds.mapTo(mutableSetOf()) { profileSessionKey(profile, it) }
        val deleteForkChildKeys = currentForkChildKeys()
        val deleteForkParents = currentForkParentMap()
        val combinedEntries = state.directory.sessions() + currentArchivedEntries()
        val (mixedMatches, matches) =
            state.sessions.values
                .filter {
                    !it.placeholderSid &&
                        it.botProfile == profile &&
                        (
                            it.sessionId in deletedIds ||
                                it.storedSessionId in deletedIds ||
                                it.confirmedRealSid in deletedIds ||
                                it.historySessionId in deletedIds
                        )
                }.partition {
                    it.crossesForkBoundary(deleteForkChildKeys, combinedEntries, deleteForkParents) ||
                        (
                            it.writePolicy == SessionWritePolicy.PendingSourceVerification &&
                                listOfNotNull(
                                    it.sessionId?.takeIf(String::isNotBlank),
                                    it.storedSessionId?.takeIf(String::isNotBlank),
                                    it.confirmedRealSid?.takeIf(String::isNotBlank),
                                ).distinct().size > 1
                        )
                }
        if (matches.any { it.key == state.currentKey }) newChat()
        matches.forEach { doomed ->
            doomed.runJob?.cancel()
            doomed.subagentWatchJob?.cancel()
            doomed.saveComposer(ComposerQueue(), "", emptyList())
            state.sessions.remove(doomed.key)
            state.order.remove(doomed.key)
        }
        mixedMatches.forEach { mixed ->
            mixed.runJob?.cancel()
            mixed.applyQuarantinedWritePolicy()
            mixed.clearUnavailableHistory()
        }
        state.appScope.launch {
            qualifiedIds.forEach { localSearch.forget(it) }
        }
        historyLoader.evictSessions(qualifiedIds)
        clearSearchMatchesForKeys(qualifiedIds, (matches + mixedMatches).map { it.key }.toSet())
        qualifiedIds.forEach { qualified ->
            sprint.evictParentSession(qualified)
            organization.forget(qualified, deleteForkChildKeys)
            ListeningQueue.forgetSession(accountKey, qualified)
            resultInbox.forget { it.belongsToSession(qualified) }
        }
        deletedIds.forEach { deletedId ->
            archives.forget(profile, deletedId)
            readingPositions.save(profile, deletedId, null)
        }
        wave2.removeDeletedSessionArtifacts(profile, deletedIds)
        parity.artifactTracker.removeSessions(api.origin.toString(), profile, deletedIds)
        directoryPolling.changed(profile)
        persist(sync = mixedMatches.isNotEmpty())
    }

    val batchLogin = state.authGeneration
    val batchAccess =
        conversationBatchAccess(
            api,
            state,
            profiles,
            sprint,
            taskAccess,
            organization,
            changed = { profile -> directoryPolling.changed(profile) },
            deleted = { profile, removed ->
                if (taskAccess.active && state.authGeneration == batchLogin) {
                    sprint.forgetDeletedSessions(profile, removed, batchLogin, ::handle401)
                    evictDeletedSessions(profile, removed)
                }
            },
            unauthorized = ::handle401,
        )

    fun backToMessages() {
        if (paletteConversation === state.current && !minimal && taskAccess.active) {
            paletteConversation = null
            parity.commandPaletteController.resumeResults()
            return
        }
        saveReadingPositionNow(state.current)
        forkAction.leave()
        val schedule = navigation.scheduleReturn
        val library = navigation.libraryReturn
        val bot = navigation.botReturn
        navigation.backFromChat()
        if (schedule != null && schedule in verifiedRoutes) {
            navigation.resumeDetail(HermesWorkspace.Schedule(sourceProfile = schedule))
        } else if (library != null && canDisplayProfile(library.profile)) {
            navigation.resumeDetail(library)
        } else if (bot != null && canDisplayProfile(bot.profile)) {
            workspace = bot
        }
    }
    BackHandler(
        navigation.page == HomePage.Chat &&
            (navigation.canReturnFromChat(minimal) || !minimal && paletteConversation === state.current) &&
            !multiSelectDeleteMode &&
            workspace == null &&
            !drawer.isOpen &&
            !showMembers &&
            !showGroupManage &&
            !inviteGroup,
    ) { backToMessages() }

    val guideRequests by parity.serverRequestRouter.pendingRequests.collectAsState()
    var updatePanelOpen by rememberSaveable(api.origin.toString(), state.authGeneration) {
        mutableStateOf(AndroidUpdates.hasPendingInstallAfterPermission(ctx))
    }
    LaunchedEffect(ctx, state.authGeneration) {
        if (AndroidUpdates.hasPendingInstallAfterPermission(ctx)) {
            updatePanelOpen = true
        }
    }

    fun showQuestionPicker(): Boolean =
        !inlineQuestion &&
            chooseQuestion != false &&
            state.restored &&
            navigation.page == HomePage.Chat &&
            workspace == null &&
            (profiles.directoryVerified || chooseQuestion == true)

    var activityPreview by remember(navigation, workspace, taskAccess) { mutableStateOf<WorkspaceTaskPreview?>(null) }
    activityPreview?.let { preview ->
        WorkspaceTaskPreviewSheet(preview) { if (activityPreview === preview) activityPreview = null }
    }

    fun hasPendingReview(): Boolean =
        activityPreview != null ||
            independentReview != null ||
            delegateDraft != null ||
            activity.pendingParityAction != null ||
            activity.assistDraft != null ||
            pendingLibraryDraft != null ||
            sharedContent.receiverVisible(showQuestionPicker()) ||
            showMembers ||
            showGroupManage ||
            inviteGroup ||
            showGroupMembersSheet ||
            showGroupContextSheet ||
            approvalMemberId != null ||
            sprint.pendingModelConfirmFor(session) != null ||
            pendingStandard != null ||
            pendingSwitch != null ||
            updatePanelOpen ||
            showResults ||
            openResult != null ||
            requestedResult != null ||
            transcriptRequest != null

    val guideEligible by rememberUpdatedState<() -> Boolean> {
        state.logged &&
            state.current === session &&
            profiles.directoryVerified &&
            showSessionHistory &&
            (workspace == null || navigation.atRoot) &&
            !multiSelectDeleteMode &&
            !hasPendingReview() &&
            requestedPrompt == null &&
            state.hint == null &&
            guideRequests.isEmpty() &&
            !wave2.splitState.composerFocused &&
            parity.allowsGuidance() &&
            session.allowsGuidance()
    }
    val guidance =
        remember(parity, state.authGeneration, session, session.accessRevision, currentRoom?.key, navigation.page, navigation.tab) {
            val generation = state.authGeneration
            val access = session.accessRevision
            GuidanceHost(
                store = parity.onboardingStore,
                eligible = { generation == state.authGeneration && access == session.accessRevision && guideEligible() },
            )
        }
    WorkspaceShell(
        profiles = profiles,
        library = accountLibrary,
        mobileActions = mobileActions,
        guidance = guidance,
        navigation = navigation,
        reads = reads,
        motion = homeMotion,
        covered =
            multiSelectDeleteMode ||
                activityPreview != null ||
                parity.review != null ||
                openResult != null ||
                transcriptRequest != null ||
                wave2.splitState.activePane != null ||
                minimal &&
                workspace == null,
        onSelect = ::navigateTab,
        onSearch = ::openSearch,
        onDirectory = { inStandardMode(actionLabel(AppStringKey.SETUP_SHORTCUTS), open = parity::openKeyboardHelp) },
        allowShortcuts = {
            !hasPendingReview() &&
                !parity.commandPaletteController.visible &&
                parity.review == null &&
                parity.stopRequest == null &&
                parity.errorRecoveryController.activeReport == null &&
                (navigation.page != HomePage.Chat || session.composerEditor.composition == null)
        },
    ) {
        val directoryContent: @Composable (HomeTab) -> Unit
        if (state.logged) {
            val uiAuth = state.authGeneration
            val botFilterOptions =
                verifiedRoutes.map { profile ->
                    SidebarBotFilterOption(
                        profile = profile,
                        label = profiles.summaries[profile]?.label?.takeIf { it.isNotBlank() } ?: profile,
                        avatar = profiles.avatars[profile],
                    )
                }
            val allCloudArchived =
                sprint.archivedEntries.values
                    .flatten()
                    .filter { canListSessions(it.sessionId.sessionProfile()) }
            val archivedIndex = SessionIdentityIndex.from(state.directory, allCloudArchived, forkLinks)
            val archivedForkChildKeys = archivedIndex.forkChildKeys
            val archiveReview = archivedIndex.archiveReviewKeys(state.directory, allCloudArchived)
            val cloudArchivedItems =
                archivedIndex
                    .mergedArchivedEntries(allCloudArchived)
                    .map { entry ->
                        val routed = archivedIndex.normalizedForRouting(entry)
                        val local = archivedIndex.findLocalSession(routed, state.sessions.values)
                        val routingIds = routed.routingKeys(archivedForkChildKeys, archivedIndex.forkParentsByChild)
                        val review = archiveReview[archivedIndex.canonicalKey(entry)]
                        val accessIds =
                            entry.branchAccessKeys(routed, archivedForkChildKeys, archivedIndex.forkParentsByChild) +
                                review?.access.orEmpty()
                        val deletionIds = entry.allKnownKeys() + review?.deletion.orEmpty()
                        val typedStatus = local?.displayStatus() ?: SessionDisplayStatus.ReadOnly
                        SessionSidebarItem(
                            key = sidebarSessionKey(archivedIndex.stableSidebarId(routed), local),
                            title = routed.title,
                            status = typedStatus.label,
                            selected = currentRoom?.created != true && local?.key == state.currentKey,
                            lastActiveAt = routed.lastActiveAt,
                            onSelect = {
                                val bot = routed.sessionId.sessionProfile()
                                if (state.authGeneration == uiAuth &&
                                    canListSessions(bot) &&
                                    accessIds.none { it.sessionProfile() != bot || sprint.isPhysicalSessionDenied(bot, it) }
                                ) {
                                    val snapshot = reads.snapshot(local, routed, ::canPresentResult)
                                    selectDirectorySession(routed, skipObserve = true, archived = true)
                                    revealDestinationChat()
                                    if (entryMatchesCurrent(routed)) {
                                        reads.entering(state.current, snapshot)
                                    }
                                }
                            },
                            directoryEntry = routed,
                            sessionIds = routingIds,
                            reviewAliases = accessIds - routingIds,
                            deletionAliases = deletionIds - accessIds,
                            localHistoryKey = local?.sidebarHistoryKey(),
                            profileName = routed.sessionId.sessionProfile(),
                            sourceChannel = routed.source,
                            cloudPinned = routed.pinned,
                            cloudArchived = true,
                            hasLocalDraft = local?.hasComposerDraft == true,
                            displayStatus = typedStatus,
                            isFork = archivedIndex.isFork(routed),
                        )
                    }

            val shelves =
                ShelfActions(
                    archives,
                    organization,
                    sprint,
                    uiAuth,
                    profiles::avatarGrant,
                    directoryIssue = {
                        when {
                            profiles.directoryDenied || profiles.loginExpired -> ControlIssue.Denied
                            networkRestricted -> ControlIssue.Restricted
                            !networkOnline -> ControlIssue.Offline
                            profiles.directoryVerified -> null
                            else -> ControlIssue.Unknown
                        }
                    },
                    allowed = { target ->
                        state.logged &&
                            state.authGeneration == uiAuth &&
                            canDisplayProfile(target.profile) &&
                            (
                                !target.group ||
                                    groups.rooms.any {
                                        it.key == target.id && it.profile == target.profile && groups.canReadRoom(it)
                                    }
                            )
                    },
                    changed = { profile -> directoryPolling.changed(profile) },
                    onUnauthorized = ::handle401,
                )
            val titleServices = api.services
            val renameRoute = titleServices.captureTitleRoute()
            val editRows =
                SessionEditRows(state, sprint.archivedEntries, cloudArchivedItems) { profile ->
                    state.logged &&
                        state.authGeneration == uiAuth &&
                        !profiles.loginExpired &&
                        !profiles.directoryDenied &&
                        canListSessions(profile) &&
                        profiles.avatarGrant(profile) != null
                }
            val sidebarMutations =
                SidebarMutationCallbacks(
                    currentRow = editRows::current,
                    onRename = { item, newTitle ->
                        sprint.renameRemoteSession(
                            item = item,
                            newTitle = newTitle,
                            authGen = uiAuth,
                            retained = api.captureTitleAccess(item.resolvedProfileName(), profiles),
                            writable = {
                                profiles.directoryVerified &&
                                    !profiles.directoryDenied &&
                                    !profiles.loginExpired &&
                                    api.services === titleServices &&
                                    renameRoute()
                            },
                            onUpdated = { profile, physicalId, updatedTitle ->
                                state.confirmChatTitle(profile, physicalId, updatedTitle, sprint.archivedEntries)
                                sessionQuery.titleUpdates.confirmed(profile, physicalId, updatedTitle)
                                directoryPolling.changed(profile)
                            },
                            onUnauthorized = ::handle401,
                        )
                    },
                    onDelete = { item ->
                        sprint.deleteRemoteSession(
                            item = item,
                            authGen = uiAuth,
                            access = batchAccess,
                            onHint = { state.hint = it },
                        )
                    },
                    onCloudPin = shelves::pin,
                    onCloudArchive = shelves::archive,
                    onGroupArchive = shelves::archive,
                    retainEdit = { profile, keys ->
                        val grant = profiles.avatarGrant(profile)
                        val retained = sprint.captureSessionRecheck(profile, keys)
                        val current: () -> Boolean = {
                            taskAccess.active &&
                                grant != null &&
                                profiles.avatarGrant(profile) == grant &&
                                !sprint.isDirectoryDenied(profile) &&
                                retained()
                        }
                        current
                    },
                    shelfIssue = shelves::issue,
                )
            val currentServerOriginKey = api.origin.toString()
            val localPhoneName = hermesString(AppStringKey.TOP_THIS_PHONE)
            val savedSidebarServers =
                activity.dashboard.phoneQuickEntry(localPhoneName) +
                    activity.dashboard.servers.map { srv ->
                        SidebarServerQuickOption(
                            originKey = srv.originKey,
                            name = activity.dashboard.label(srv) ?: srv.display.removePrefix("https://"),
                            address = srv.display,
                            health = wave2.serverHealthByOrigin[srv.originKey],
                            isCurrent = srv.originKey == currentServerOriginKey,
                            healthCheck = wave2.serverChecksByOrigin[srv.originKey] ?: ServerCheck(),
                        )
                    }
            val currentInstanceName =
                savedSidebarServers.firstOrNull { it.isCurrent }?.name?.takeIf(String::isNotBlank)
                    ?: if (api.phone != null) localPhoneName else api.origin.host
            val switcher =
                ServerSwitcher(
                    savedSidebarServers,
                    refresh = { wave2.refreshStaleHealth(activity.dashboard.servers, uiAuth) },
                    select = ::selectSavedServer,
                    manage = {
                        workspace =
                            HermesWorkspace.Settings(
                                profile = nextProfile ?: primaryBot,
                                initialSection = ConsolidatedSettingsSection.SERVER_ACCOUNT,
                            )
                    },
                )
            val pendingIndex = directoryRouter.identityIndex()
            val pendingApprovalSessionKeys =
                buildSet {
                    for (s in state.sessions.values) {
                        if (s.live?.hasOpenApproval == true) {
                            addAll(s.pendingApprovalKeys(pendingIndex))
                        }
                    }
                    for (room in groups.rooms) {
                        if (room.needsAction) add(room.key)
                    }
                }
            val runningQualifiedIds =
                state.sessions.values
                    .filter { it.live?.finished == false || it.runJob?.isActive == true }
                    .mapNotNull { s ->
                        if (pendingIndex.crossesForkBoundary(s)) return@mapNotNull null
                        val sid = s.sessionId ?: s.storedSessionId ?: return@mapNotNull null
                        profileSessionKey(s.botProfile, sid)
                    }.toSet()
            val openLocal: (String) -> Unit = { key ->
                val target = state.sessions[key] ?: state.composer.takeIf { it.key == key }
                if (target != null) openLocalEntry(ConversationReads.Entry(target, localSnapshot(target)))
            }
            val openDirect: (DirectorySession) -> Unit = { entry ->
                val directIndex = directoryRouter.identityIndex()
                val routed = directIndex.normalizedForRouting(entry)
                val owner = routed.sessionId.sessionProfile()
                if (state.logged &&
                    state.authGeneration == uiAuth &&
                    canListSessions(owner) &&
                    entry.branchAccessKeys(routed, directIndex.forkChildKeys, directIndex.forkParentsByChild).none {
                        it.sessionProfile() != owner || sprint.isPhysicalSessionDenied(owner, it)
                    }
                ) {
                    val snapshot = reads.snapshot(directIndex.findLocalSession(routed, state.sessions.values), routed, ::canPresentResult)
                    selectDirectorySession(routed, archived = routed.archived)
                    revealDestinationChat()
                    if (entryMatchesCurrent(routed)) {
                        reads.entering(state.current, snapshot)
                    }
                }
            }
            val openRoom: (HostedGroupRoom) -> Unit = { room ->
                if (canDisplayProfile(room.profile) && groups.canReadRoom(room)) {
                    val snapshot = reads.snapshot(room, groups.history(room))
                    openGroup(room)
                    revealDestinationChat()
                    if (state.current.hostedRoomKey == room.key) reads.entering(state.current, snapshot)
                }
            }

            fun openMessage(row: MessageFeedRow) {
                val target = row.item
                if (!state.logged ||
                    state.authGeneration != uiAuth ||
                    !canDisplayProfile(row.profile) ||
                    (row.room == null && !canListSessions(row.profile)) ||
                    !row.canOpenConversation(sprint::isPhysicalSessionDenied)
                ) {
                    return
                }
                val snapshot = reads.snapshot(row)
                target.onSelect()
                if (navigation.page != HomePage.Chat || !row.namesDestination(state.current)) return
                reads.entering(state.current, snapshot)
                if (row.archived && row.room == null) {
                    state.current.applyArchivedWritePolicy(directoryRouter.identityIndex().crossesForkBoundary(state.current))
                }
                if (row.summary.status == MessageStatus.Waiting) {
                    val pending =
                        inboxItems.map { it.target }.firstOrNull {
                            when (it) {
                                is InboxTarget.Prompt -> it.sessionKey == state.currentKey
                                is InboxTarget.Group -> it.room.key == row.room?.key
                                is InboxTarget.Directory -> it.entry.sessionId in target.sessionIds
                            }
                        }
                    when (pending) {
                        is InboxTarget.Prompt -> requestedPrompt = pending
                        is InboxTarget.Group -> requestedGroupAction = pending
                        is InboxTarget.Directory -> requestedPrompt = InboxTarget.Prompt(state.currentKey)
                        null -> Unit
                    }
                }
            }
            val minimalBlocked =
                minimal && (currentRoom != null || session.hostedRoomKey != null || isExternalChannelSource(session.sourceChannel))
            val projectAccess =
                ProjectSessionAccess(
                    api.nativeGateway,
                    profiles,
                    sprint,
                    current = { profile ->
                        state.logged &&
                            state.authGeneration == uiAuth &&
                            profiles.directoryVerified &&
                            canListSessions(profile)
                    },
                    sharingUnavailable = { wave2.hermesFeatures(api).sharingIssue(api.identity != null) },
                    changed = { profile -> directoryPolling.changed(profile) },
                )
            val catalog =
                rememberInboxProjects(
                    api.nativeGateway,
                    profiles,
                    verifiedRoutes,
                    projectAccess,
                    required = navigation.page == HomePage.Projects || navigation.projectFilter != null || drawer.isOpen,
                    onUnauthorized = { handle401(uiAuth) },
                )
            SideEffect { paletteCatalog = catalog }
            val widget = rememberWorkspaceWidgetEnabled(activity, dashboardAccount)
            val showFeed = navigation.page != HomePage.Chat
            val wideRecents =
                supportsPersistentRecents(
                    HermesDesign.windowProfile.metrics.viewportWidthDp,
                    minimal,
                    workspace != null || multiSelectDeleteMode || transcriptRequest != null || wave2.splitState.activePane != null,
                )
            var adjacentRequest by remember(navigation, session) { mutableStateOf<Pair<NavigationOrigin, Int>?>(null) }
            val needsDrawerCounts =
                !minimal &&
                    (
                        !compactChat ||
                            workspace != null ||
                            drawer.isOpen ||
                            drawer.targetValue == DrawerValue.Open ||
                            adjacentRequest != null
                    )
            val feed =
                if (widget || showFeed || needsDrawerCounts) {
                    rememberMessageFeed(
                        state,
                        groups,
                        transcripts,
                        organization,
                        markers,
                        resultEntries,
                        cloudArchivedItems,
                        ::canDisplayProfile,
                        ::canListSessions,
                        sprint::isPhysicalSessionDenied,
                        openLocal,
                        openDirect,
                        openRoom,
                        pendingApprovalSessionKeys,
                        runningQualifiedIds,
                        forkLinks = forkLinks,
                        identityIndex = archivedIndex,
                    )
                } else {
                    emptyList()
                }
            val totals = if (widget || showFeed || needsDrawerCounts) inboxUnread(feed, markers, resultEntries) else UnreadSnapshot()
            SideEffect {
                unreadAccess.update(feed, totals)
                reads.total = totals
            }
            val currentInbox by rememberUpdatedState(inboxItems)
            val currentFeed by rememberUpdatedState(feed)

            fun chatOwnsKeyboard(): Boolean =
                state.logged &&
                    state.authGeneration == uiAuth &&
                    state.current === session &&
                    navigation.page == HomePage.Chat &&
                    workspace == null &&
                    navigation.overlay == null &&
                    !parity.commandPaletteController.visible &&
                    parity.review == null &&
                    parity.stopRequest == null &&
                    !hasPendingReview() &&
                    parity.errorRecoveryController.activeReport == null &&
                    !drawer.isOpen &&
                    drawer.targetValue == DrawerValue.Closed &&
                    !multiSelectDeleteMode &&
                    !scheduleNavigation.sidePanelOpen &&
                    requestedPrompt == null

            LaunchedEffect(adjacentRequest) {
                val (origin, direction) = adjacentRequest ?: return@LaunchedEffect
                adjacentRequest = null
                if (minimal || !chatOwnsKeyboard() || !navigation.isCurrentOrigin(origin, state.current)) return@LaunchedEffect
                val target = currentFeed.adjacentConversation(session, direction)
                if (target == null) {
                    state.hint = "没有相邻的对话，可在最近对话中选择"
                } else {
                    saveReadingPositionNow(session)
                    openMessage(target)
                }
            }

            fun activityAvailable() =
                taskAccess.active &&
                    state.authGeneration == uiAuth &&
                    profiles.directoryVerified &&
                    !profiles.directoryDenied &&
                    (navigation.workspace as? HermesWorkspace.Directory)?.tab == HomeTab.Activity &&
                    navigation.overlay == null &&
                    parity.review == null &&
                    parity.stopRequest == null &&
                    openResult == null &&
                    !parity.commandPaletteController.visible

            fun previewTask(
                target: InboxTarget,
                run: MessageFeedRow? = null,
            ) {
                fun current() =
                    activityAvailable() &&
                        if (run == null) {
                            currentInbox.findExactTarget(target)?.target?.matches(target) == true
                        } else {
                            currentFeed.currentActivityRun(run) != null
                        }
                if (hasPendingReview() || !current()) return
                if (target is InboxTarget.Prompt) {
                    val thread = taskAccess.resolve(target.location, sameTurn = true) ?: return
                    val live = thread.pendingInboxTurn(sprint::isPhysicalSessionDenied, ::canListSessions) ?: return
                    if (live.startedAt == target.startedAt &&
                        live.promptParts.any { it === target.prompt && it.pendingQuestionOrApproval() }
                    ) {
                        reviewPrompt(target, thread)
                    }
                    return
                }
                activityPreview =
                    workspaceTaskPreview(
                        target,
                        run != null,
                        navigation,
                        state,
                        taskAccess,
                        groups,
                        transcripts,
                        ::current,
                    ) enter@{ source ->
                        if (!current() || !scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) return@enter
                        when (source) {
                            is InboxTarget.Directory -> {
                                openDirect(source.entry)
                                if (run == null && entryMatchesCurrent(source.entry)) {
                                    requestedPrompt = InboxTarget.Prompt(state.currentKey)
                                }
                            }
                            is InboxTarget.Group -> {
                                openRoom(source.room)
                                if (run == null && state.current.hostedRoomKey == source.room.key) requestedGroupAction = source
                            }
                            is InboxTarget.Prompt -> Unit
                        }
                    }
            }

            fun previewRun(row: MessageFeedRow) {
                if (hasPendingReview() || !activityAvailable()) return
                val selected = currentFeed.currentActivityRun(row) ?: return
                val item = taskSnapshot.items.singleOrNull { it.source.matchesRow(selected) }
                if (item != null && (item.source.location != null || item.canStop)) {
                    reviewTask(item)
                } else {
                    val target = selected.activityTarget(taskAccess)
                    if (target != null) previewTask(target, selected) else state.hint = "任务状态已变化。请刷新动态。"
                }
            }

            var refreshingDirectory by remember(uiAuth, profiles) { mutableStateOf(false) }
            directoryContent = { tab ->
                WorkspaceDirectory(
                    tab = tab,
                    instance = currentInstanceName,
                    services = api.services,
                    profiles = profiles,
                    directory = state.directory,
                    inbox = inboxItems,
                    running = feed.filter { it.activeTurn && it.summary.status != MessageStatus.Waiting },
                    results = resultEntries,
                    deliveries = countRoutinesInboxUnread(sprint.routinesSnapshots, verifiedRoutes.toSet()),
                    artifacts = accountLibrary.visible,
                    bots = botFilterOptions,
                    onSearch = { parity.commandPaletteController.open() },
                    onOpenModule = parity::openRoute,
                    onOpenResult = ::showResultDetails,
                    onOpenPrompt = { previewTask(it) },
                    onOpenRun = ::previewRun,
                    onPreviewPrompt = { previewTask(it.target) },
                    onPreviewRun = ::previewRun,
                    onOpenSchedule = { owner ->
                        if (state.logged && state.authGeneration == uiAuth && owner in verifiedRoutes && canDisplayProfile(owner)) {
                            navigation.showDetail(HermesWorkspace.Schedule(sourceProfile = owner))
                        }
                    },
                    onOpenLibrary = { artifact ->
                        if (state.logged && state.authGeneration == uiAuth && (artifact == null || accountLibrary.canRead(artifact))) {
                            navigation.showDetail(HermesWorkspace.Library(artifact?.profile, artifact?.id))
                        }
                    },
                    onOpenProjects = navigation::openProjects,
                    checkingProfiles = refreshingDirectory,
                    onRetryDirectory = {
                        if (state.logged &&
                            state.authGeneration == uiAuth &&
                            !refreshingDirectory &&
                            !profiles.directoryDenied &&
                            api.services.shouldCheck(api.services.rest("/api/profiles"), manual = true) &&
                            api.services.shouldCheck(api.services.rest("/api/profiles/active"), manual = true)
                        ) {
                            if (profiles.directoryVerified && profiles.directoryError.isBlank()) {
                                directoryPolling.pull()
                            } else {
                                refreshingDirectory = true
                                scope.launch {
                                    try {
                                        profiles.refreshDirectory()
                                        if (state.logged && state.authGeneration == uiAuth && profiles.directoryVerified) {
                                            directoryPolling.pull()
                                        }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        if (failure is ApiException && failure.httpCode == 401) handle401(uiAuth)
                                    } finally {
                                        refreshingDirectory = false
                                    }
                                }
                            }
                        }
                    },
                    onBack = navigation::closeWorkspace,
                )
            }
            if (widget) {
                WorkspaceWidgetBridge(
                    activity = activity,
                    account = dashboardAccount,
                    ready = profiles.directoryVerified,
                    denied = profiles.directoryDenied || profiles.loginExpired,
                    preferred = nextRoute(),
                    bots = botFilterOptions.filter { canChat(it.profile) },
                    rows = feed,
                    inbox = inboxItems,
                    minimal = minimal,
                    unread = if (minimal) null else totals.count,
                    canOpen = { scheduleNavigation.canLeaveWorkspace() && scheduleNavigation.canLeavePane() },
                    onMessages = {
                        backToMessages()
                        navigateTab(HomeTab.Conversations)
                    },
                    onNewChat = { openBotDraft(it, uiAuth) },
                    onOpen = ::openMessage,
                )
            }
            val conversations =
                HomeConversationActions(
                    reads = reads,
                    open = ::openMessage,
                    stop = { target, turn ->
                        if (target.canRequestStop(turn) &&
                            !isSessionDenied(target) &&
                            canDisplayProfile(target.botProfile)
                        ) {
                            stop(target, turn)
                        }
                    },
                    settings = { room ->
                        if (room.created && groups.canReadRoom(room) && canDisplayProfile(room.profile)) {
                            pendingManageRoom = room.key
                            openRoom(room)
                        }
                    },
                    chooseBranch = { row ->
                        openMessage(row)
                        if (navigation.page == HomePage.Chat) state.hint = "选择一条回复，再点「创建分支」"
                    },
                    onVisible = { visibleSessions = it },
                )
            if (showFeed) {
                var fetchingRooms by remember(groups, uiAuth) { mutableStateOf(false) }
                val home =
                    MessageHomeActions(
                        fetchingRooms = fetchingRooms,
                        newPrivate = { openBotDraft(it, uiAuth) },
                        newGroup = { room ->
                            if (profiles.directoryVerified &&
                                room.profile in profiles.directory?.profiles.orEmpty() &&
                                (room.created && groups.canReadRoom(room) || !room.created && groups.canCreateAsHost(room.profile))
                            ) {
                                groups.bind(room.key, room)
                                openGroup(room)
                                revealDestinationChat()
                            }
                        },
                        newStage = { host, proposal ->
                            showMeeting(WorkgroupOrigin("inbox:" + java.util.UUID.randomUUID(), host), proposal)
                        },
                        refresh = {
                            wave2.refreshServerHealth(activity.dashboard.servers, uiAuth, force = true)
                            directoryPolling.pull()
                            if (!fetchingRooms && verifiedRoutes.isNotEmpty()) {
                                fetchingRooms = true
                                scope.launch {
                                    try {
                                        for (host in verifiedRoutes) {
                                            if (!state.logged || state.authGeneration != uiAuth) break
                                            if (!canDisplayProfile(host)) continue
                                            try {
                                                groups.refreshRooms(host)
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (failure: Exception) {
                                                // Other profiles can still refresh. The room store handles revoked access.
                                                if (failure is ApiException && failure.httpCode == 401) {
                                                    handle401(uiAuth)
                                                    break
                                                }
                                            }
                                        }
                                    } finally {
                                        fetchingRooms = false
                                    }
                                }
                            }
                            if (!profiles.directoryVerified || profiles.directoryError.isNotBlank()) {
                                scope.launch {
                                    try {
                                        profiles.refresh(nextRoute())
                                        if (state.authGeneration == uiAuth) directoryPolling.pull()
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        if (failure is ApiException && failure.httpCode == 401) handle401(uiAuth)
                                    }
                                }
                            }
                        },
                        loadArchived = {
                            if (state.directory.error != null || !state.directory.hasResult) directoryPolling.pull()
                        },
                        settings = { workspace = HermesWorkspace.Settings(nextRoute()) },
                        partners = {
                            navigateTab(HomeTab.Management)
                            if (workspace is HermesWorkspace.Settings) navigation.managementPage.value = "bots"
                        },
                        directory = parity::openDirectory,
                        sites = switcher,
                        pending = pendingGroupBanner,
                        recheck = { RecheckConversations() },
                    )
                val route = navigation.page
                val pageKey = "home:$accountKey:${route.name}"
                if (route == HomePage.CreateBot || route == HomePage.CreateGroup || route == HomePage.Templates) {
                    DisposableEffect(pageKey) { onDispose { homeState.removeState(pageKey) } }
                }
                homeState.SaveableStateProvider(pageKey) {
                    MobileHome(
                        navigation,
                        usageMode,
                        state,
                        groups,
                        profiles,
                        botPreferences,
                        botCreator,
                        groupPresets,
                        organization,
                        markers,
                        feed,
                        sidebarMutations,
                        conversations,
                        home,
                        covered = workspace != null,
                        peerCoordinator = groupPeers,
                        onBackFromArchive = {
                            val destination = navigation.returnToSettings()
                            if (destination == null) navigation.page = HomePage.Messages else workspace = destination
                        },
                        catalog = catalog,
                        gateway = api.nativeGateway,
                        onUnauthorized = { handle401(uiAuth) },
                        creationModels = ::creationModels,
                        search = {
                            MessageSearchScreen(
                                profiles,
                                feed,
                                localSearch,
                                accountLibrary.visible,
                                workspaces,
                                MessageSearchActions(
                                    conversation = ::openMessage,
                                    bot = { profile ->
                                        if (canDisplayProfile(profile)) workspace = HermesWorkspace.Settings(profile, openBot = true)
                                    },
                                    attachment = { item ->
                                        val detail = accountLibrary.detailFor(item, taskAccess)
                                        if (detail != null) {
                                            workspace = detail
                                        } else {
                                            Toast.makeText(ctx, "成果或访问权限已变化。请重新选择。", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    scheduled = { owner, id ->
                                        if (canDisplayProfile(owner) && !workspaces.forProfile(owner).cannotReadJob(id)) {
                                            workspace = HermesWorkspace.Schedule(sourceProfile = owner, taskId = id)
                                        }
                                    },
                                    local = ::openSearchResult,
                                    remote = ::openRemoteSearchResult,
                                    search = sessionQuery,
                                    canListSessions = ::canListSessions,
                                    denied = sprint::isPhysicalSessionDenied,
                                ),
                                initialSearch = requestedHistorySearch,
                                onInitialSearch = { if (requestedHistorySearch === it) requestedHistorySearch = null },
                                onBack = {
                                    val prior = historySearchOrigin
                                    historySearchOrigin = null
                                    if (prior != null && taskAccess.active && prior.host === navigation) {
                                        navigation.page = prior.page
                                        workspace = prior.workspace
                                        navigation.managementPage.value = prior.managementPage
                                        parity.commandPaletteController.resumeResults()
                                    } else {
                                        navigation.page = HomePage.Messages
                                    }
                                },
                                earlierMessageSearch = earlierMessageSearchHost,
                            )
                        },
                        projects = {
                            MobileProjectsScreen(
                                api.nativeGateway,
                                profiles,
                                catalog,
                                feed,
                                access = projectAccess,
                                onStart = { opening ->
                                    val owner = opening.project.profile
                                    if (state.logged &&
                                        state.authGeneration == uiAuth &&
                                        canChat(owner) &&
                                        canListSessions(owner) &&
                                        !sprint.isDirectoryDenied(owner) &&
                                        opening.authentication == api.nativeGateway.authenticationGeneration &&
                                        opening.grant == runCatching { profiles.profileGrant(owner) }.getOrNull()
                                    ) {
                                        state.openProjectDraft(opening)
                                        revealDestinationChat()
                                    } else {
                                        state.hint = "此 Bot 暂时不可对话，请刷新名单"
                                    }
                                },
                                onOpen = { row, project ->
                                    openMessage(row)
                                    val opened = state.current
                                    val id = opened.historySessionId
                                    if (navigation.page == HomePage.Chat &&
                                        opened.botProfile == project.profile &&
                                        id != null &&
                                        profileSessionKey(project.profile, id) in row.item.sessionIds
                                    ) {
                                        opened.referenceTarget =
                                            if (project.kind == ProjectKind.Saved && !project.archived) {
                                                ReferenceTarget(project.profile, project.id, id)
                                            } else {
                                                null
                                            }
                                    }
                                },
                                onUnauthorized = { handle401(uiAuth) },
                                directed = requestedProject,
                                onDirected = { request, accepted ->
                                    if (requestedProject === request) {
                                        requestedProject = null
                                        if (!accepted) state.hint = "项目已变化。请重新搜索。"
                                    }
                                },
                                onBack = navigation::closeProjects,
                            )
                        },
                    )
                }
            } else if (minimalBlocked) {
                HiddenDestination(
                    back = { navigation.page = HomePage.History },
                    standard = { changeMode(UsageMode.Standard, keepDestination = true) },
                )
            } else {
                val sidebarProjectItems =
                    remember(catalog.entries, profiles.summaries) {
                        catalog.entries.map { listing ->
                            val proj = listing.project
                            val botLabel = profiles.summaries[proj.profile]?.label?.takeIf(String::isNotBlank) ?: proj.profile
                            val qualifiedIds =
                                listing.previewIds.mapTo(mutableSetOf()) { raw ->
                                    if (':' in raw) raw else profileSessionKey(proj.profile, raw)
                                }
                            SidebarProjectItem(
                                key = "${proj.profile}:${proj.id}",
                                id = proj.id,
                                name = proj.name,
                                profile = proj.profile,
                                botLabel = botLabel,
                                subtitle = proj.directories.firstOrNull() ?: proj.description.takeIf(String::isNotBlank),
                                kind = proj.kind,
                                sessionCount = listing.count,
                                sessionIds = qualifiedIds,
                                onOpenProject = {
                                    val owner = taskAccess.owner(proj.profile)
                                    if (owner != null) {
                                        requestedProject = DirectedProject(owner, listing)
                                    }
                                    navigation.openProjects()
                                },
                            )
                        }
                    }
                SessionDrawer(
                    scheduleNavigation = scheduleNavigation,
                    projectItems = sidebarProjectItems,
                    projectsLoading = catalog.loading,
                    projectsError = catalog.failures.takeIf { it > 0 }?.let { "部分项目暂时无法加载" },
                    onRefreshProjects = catalog::refresh,
                    onManageProjects = navigation::openProjects,
                    recentList =
                        if (wideRecents) {
                            {
                                homeState.SaveableStateProvider("recents:$accountKey") {
                                    ConversationPane(
                                        profiles = profiles,
                                        organization = organization,
                                        markers = markers,
                                        mutations = sidebarMutations,
                                        actions = conversations,
                                        rows = feed,
                                        active = drawer.isClosed && navigation.overlay == null,
                                        onNew = ::newChat,
                                        showAll = { navigateTab(HomeTab.Conversations) },
                                    )
                                }
                            }
                        } else {
                            null
                        },
                    destinations =
                        DrawerDestinations(
                            total = totals,
                            rows = feed.associate { row -> row.key to row.unreadSnapshot(markers.marked(row.key)) },
                            prepareMark = reads::prepareMark,
                            select = ::navigateTab,
                            minimal = minimal,
                            onOpenProjects = navigation::openProjects,
                            onOpenSchedule = {
                                val scheduleOwner = primaryBot ?: verifiedRoutes.firstOrNull()
                                if (scheduleOwner != null) {
                                    navigation.showDetail(HermesWorkspace.Schedule(sourceProfile = scheduleOwner))
                                } else {
                                    navigateTab(HomeTab.Activity)
                                }
                            },
                            onOpenKanban = {
                                val kanbanOwner = primaryBot?.let(taskAccess::owner)
                                if (kanbanOwner != null) {
                                    parity.openForBot(ParityRoute.Kanban, kanbanOwner)
                                } else {
                                    navigateTab(HomeTab.Activity)
                                }
                            },
                            pendingActivityCount = inboxItems.size + drawerCounts.unreadResultCount,
                        ),
                    minimalHistory =
                        if (minimal) {
                            { navigation.page = HomePage.History }
                        } else {
                            null
                        },
                    palette = p,
                    state = state,
                    onLocal = openLocal,
                    onRemote = openDirect,
                    onNewChat = ::newChat,
                    onRefresh = {
                        directoryPolling.pull()
                        wave2.refreshServerHealth(activity.dashboard.servers, uiAuth, force = true)
                    },
                    onOpenChanged = { open ->
                        if (open) {
                            forkAction.leave()
                            wave2.refreshServerHealth(activity.dashboard.servers, uiAuth)
                        } else {
                            leaveSelection()
                        }
                        directoryPolling.drawer(open)
                    },
                    onVisibleSessionsChanged = { visibleSessions = it },
                    coveredByWorkspace = workspace is HermesWorkspace.SidebarPage,
                    drawer = drawer,
                    localSearch = localSearch,
                    onSearchHit = ::openSearchResult,
                    organization = organization,
                    pendingShelfAccess = personalAccess.pending,
                    canDisplayProfile = ::canListSessions,
                    drawerCounts = drawerCounts,
                    onOpenResults = { showResults = true },
                    onOpenBranchesLibrary =
                        if (canDisplayProfile(libraryRoute)) {
                            { workspace = HermesWorkspace.Plans(ParallelRoute.Library, libraryRoute) }
                        } else {
                            null
                        },
                    serverName = currentInstanceName,
                    serverHealth = wave2.serverHealthByOrigin[currentServerOriginKey],
                    currentServerOriginKey = currentServerOriginKey,
                    serverHealthCheck = wave2.serverChecksByOrigin[currentServerOriginKey] ?: ServerCheck(),
                    savedServers = savedSidebarServers,
                    onQuickSwitchServer = switcher.select,
                    onOpenServerSettings = switcher.manage,
                    multiSelectDeleteMode = multiSelectDeleteMode,
                    onExitMultiSelectDelete = ::leaveSelection,
                    onBulkDeleteSessions = { selectedItems, closed ->
                        SessionBatchScreen(batchAccess, fromDrawer = selectedItems, onClose = closed)
                    },
                    pendingApprovalSessionKeys = pendingApprovalSessionKeys,
                    botFilterOptions = botFilterOptions,
                    selectedBotFilter = selectedBotFilter,
                    onSelectBotFilter = { selectedBotFilter = it },
                    supportsExternalChannelsToggle = verifiedRoutes.isNotEmpty(),
                    includeExternalChannels = includeExternalChannels,
                    onToggleExternalChannels = { enabled ->
                        includeExternalChannels = enabled
                    },
                    remoteSearch = sessionQuery,
                    earlierMessageSearch = earlierMessageSearchHost,
                    isOffline = !networkOnline || networkRestricted,
                    onRemoteSearchHit = ::openRemoteSearchResult,
                    supportsCloudArchive = verifiedRoutes.isNotEmpty(),
                    cloudArchivedItems = cloudArchivedItems,
                    identityIndex = archivedIndex,
                    denied = sprint::isPhysicalSessionDenied,
                    cloudArchivedLoading = state.directory.loading,
                    onLoadArchivedSessions = {
                        if (state.directory.error != null || !state.directory.hasResult) directoryPolling.pull()
                    },
                    mutations = sidebarMutations,
                    forkLinks = forkLinks,
                    extraItems =
                        groups.rooms.filter { canDisplayProfile(it.profile) && groups.canReadRoom(it) }.map { room ->
                            val groupStatus =
                                if (room.needsAction) SessionDisplayStatus.NeedsConfirmation else SessionDisplayStatus.Idle
                            SessionSidebarItem(
                                key = room.key,
                                title = room.name,
                                status = if (room.needsAction) SessionDisplayStatus.NeedsConfirmation.label else "群聊",
                                selected = currentRoom?.key == room.key,
                                lastActiveAt = room.updatedAt,
                                onSelect = { openRoom(room) },
                                nonHistoryTarget =
                                    groups.captureRoomRead(room).let { read ->
                                        SidebarNonHistoryTarget.group(room) { read() && canDisplayProfile(room.profile) }
                                    },
                                profileName = room.profile,
                                displayStatus = groupStatus,
                            )
                        },
                    externalSelection = currentRoom?.created == true,
                    footer = { open, close ->
                        BotProfileFooter(profiles, nextProfile, open, onSelect = {
                            botPreferences.select(it)
                            nextProfile = it
                            state.nextBot = nextRoute()
                            if (state.current === state.composer) {
                                state.newChatFor(nextRoute(), bindInitial = groups.roomForDraft(state.composer.composerSlot) == null)
                            }
                            close()
                        }, onOpenSettings = {
                            close()
                            workspace = HermesWorkspace.Settings(nextProfile ?: primaryBot)
                        })
                    },
                ) { openSidebar ->
                    val keyboardOwner = taskAccess.locate(session)
                    val shortcutLocale by rememberUpdatedState(LocalHermesLocale.current)
                    val parityShortcutAuthBots =
                        verifiedRoutes.map { prof ->
                            val label = profiles.summaries[prof]?.label?.takeIf(String::isNotBlank) ?: prof
                            prof to label
                        }
                    BoxWithConstraints(
                        Modifier
                            .fillMaxSize()
                            .systemBarsPadding()
                            .imePadding()
                            .hermesExternalKeyboardShortcuts(
                                onAction = { action ->
                                    if (action == ExternalShortcutAction.SendMessage) return@hermesExternalKeyboardShortcuts false
                                    if (hasPendingReview() || session.composerEditor.composition != null) {
                                        return@hermesExternalKeyboardShortcuts false
                                    }
                                    if (action == ExternalShortcutAction.DismissOrStop && drawer.isOpen) {
                                        scope.launch { drawer.close() }
                                        return@hermesExternalKeyboardShortcuts true
                                    }
                                    if (!chatOwnsKeyboard() &&
                                        action != ExternalShortcutAction.DismissOrStop &&
                                        !(action == ExternalShortcutAction.ToggleSidebar && drawer.isOpen)
                                    ) {
                                        return@hermesExternalKeyboardShortcuts false
                                    }
                                    val source = navigation.captureOrigin(session)
                                    val selectedBot =
                                        (action as? ExternalShortcutAction.SwitchBotIndex)?.let {
                                            parityShortcutAuthBots.getOrNull(it.index)?.first?.let(taskAccess::owner)
                                        }

                                    fun ready(): Boolean {
                                        val issue =
                                            action.shortcutIssue(
                                                selectedBot,
                                                profiles.directory?.profiles.orEmpty(),
                                                { profile -> if (profiles.canStartChat(profile)) taskAccess.owner(profile) else null },
                                            ) {
                                                transcriptTarget?.canOpen(state.current, transcriptRequest) == true
                                            }
                                        if (issue == null) return true
                                        state.hint = AppStrings.resolve(shortcutLocale, issue)
                                        return false
                                    }
                                    if (!ready()) return@hermesExternalKeyboardShortcuts true

                                    fun performAction(): Boolean =
                                        handleParityExternalShortcut(
                                            action = action,
                                            parity = parity,
                                            authorizedBots = parityShortcutAuthBots,
                                            onRequestStop = {
                                                if (chatOwnsKeyboard() && session.live?.finished == false) {
                                                    parity.chooseStop(session, taskAccess.locate(session))
                                                }
                                            },
                                            onNewChat = ::newChat,
                                            onOpenSettings = { navigateTab(HomeTab.Management) },
                                            onToggleSidebar = {
                                                if (drawer.isOpen) scope.launch { drawer.close() } else openSidebar()
                                            },
                                            onSelectBot = { target ->
                                                if (selectedBot != null &&
                                                    selectedBot.profile == target &&
                                                    taskAccess.retains(selectedBot)
                                                ) {
                                                    openBotDraft(target, uiAuth)
                                                } else {
                                                    state.hint = AppStrings.resolve(shortcutLocale, AppStringKey.START_UNAVAILABLE)
                                                }
                                            },
                                            onTranscriptTool = ::openTranscriptTool,
                                            onAdjacent = { adjacentRequest = navigation.captureOrigin(session) to it },
                                        )
                                    if (minimal && action.requiresStandardMode) {
                                        inStandardMode(action::shortcutTitle, source, ::ready) { performAction() }
                                        true
                                    } else {
                                        performAction()
                                    }
                                },
                            ),
                    ) {
                        val chatHeight = maxHeight
                        val splitCompactHeight = isShortLandscapeWindow(chatHeight.value)
                        val splitWindowAllowed = !minimal && canShowSplitMode(maxWidth.value)
                        val isSessionAuthorityActive =
                            activeChatProfile != null &&
                                canChat(activeChatProfile) &&
                                isPrivateAuthorityContract(chatContracts[activeChatProfile])
                        LaunchedEffect(uiAuth, activeChatProfile, isSessionAuthorityActive) {
                            wave2.probeWorkspaceCapabilities(
                                profile = activeChatProfile,
                                authGen = uiAuth,
                                isSessionAuthority = isSessionAuthorityActive,
                                onUnauthorized = ::handle401,
                            )
                        }
                        val availableSplitPanes =
                            wave2.availableSplitPanes(
                                subagentAvailable =
                                    currentRoom == null &&
                                        showVerifiedHistory &&
                                        !session.previewUnavailable &&
                                        (
                                            isSessionAuthorityActive ||
                                                session.retainedSubagents.isNotEmpty() ||
                                                session.displayHistory.any { msg ->
                                                    msg.parts.any { it is Part.Subagent || it is Part.DelegationNotice } ||
                                                        msg.role == "user" &&
                                                        msg.plainText.hasDelegationBatchHeader()
                                                }
                                        ),
                                profile = activeChatProfile,
                                authGen = uiAuth,
                                isSessionAuthority = isSessionAuthorityActive,
                            )
                        LaunchedEffect(availableSplitPanes) {
                            val currentPane = wave2.splitState.activePane
                            if (currentPane != null && currentPane !in availableSplitPanes) {
                                val fallback = orderedAvailableSplitPanes(availableSplitPanes).firstOrNull()
                                if (fallback != null) {
                                    wave2.selectSplitPane(fallback, availableSplitPanes)
                                } else {
                                    wave2.closeSplit()
                                }
                            }
                        }
                        val authorizedBotPairs =
                            verifiedRoutes.map { prof ->
                                val label = profiles.summaries[prof]?.label?.takeIf(String::isNotBlank) ?: prof
                                prof to label
                            }
                        val hostedGroupCronTargets =
                            groups.rooms
                                .filter { it.created && canDisplayProfile(it.profile) && groups.canReadRoom(it) }
                                .map { room ->
                                    CronRoomDeliveryOption(
                                        roomId = room.id,
                                        hostProfile = room.profile,
                                        roomName = room.name,
                                    )
                                }
                        val authorizedCronRoomWires = hostedGroupCronTargets.mapTo(mutableSetOf()) { it.wireTarget }
                        val splitSubagentRoster =
                            activeChatProfile
                                ?.let(sprint.subagentRosters::get)
                                .orEmpty()
                                .filter {
                                    it.sessionId in
                                        setOfNotNull(
                                            session.sessionId,
                                            session.historySessionId,
                                            session.storedSessionId,
                                        )
                                }.filterNot { item ->
                                    sprint.isPhysicalSessionDenied(activeChatProfile, item.sessionId) ||
                                        sprint.isPhysicalSessionDenied(activeChatProfile, item.subagentId)
                                }
                        val splitWorktrees = sprint.worktrees[session.key].orEmpty()
                        val canInviteGroup = session === state.composer && currentRoom?.created != true && !session.groupSending
                        val canViewGroup = currentRoom?.created == true
                        val openInviteGroup: () -> Unit = {
                            showMeeting(
                                WorkgroupOrigin(
                                    "manual:$currentRoomSlot",
                                    roomProfile,
                                    excerpt = session.input,
                                    localFiles = session.draftAttachments,
                                ),
                                null,
                            )
                        }
                        val currentGroupManage =
                            currentRoom
                                ?.takeIf {
                                    it.created &&
                                        it.members.isNotEmpty() &&
                                        canDisplayProfile(it.profile) &&
                                        groups.canReadRoom(it)
                                }?.let { groups.manageCapabilities(it) }
                                ?: HostedGroupManageCapabilities()
                        val currentGroupWorking = currentRoom?.let { groups.history(it).working } == true
                        val destination =
                            if (currentRoom == null &&
                                toolsEditable &&
                                session.botProfile in verifiedRoutes &&
                                chatContracts[session.botProfile] != NativeChatContract.PlainDesktop
                            ) {
                                session.referenceDestination(state.directory)
                            } else {
                                null
                            }
                        val referenceControls =
                            remember(
                                referenceAccess,
                                session,
                                destination,
                                uiAuth,
                                minimal,
                                session.historyEpoch,
                                session.accessRevision,
                                session.botProfile?.let(taskAccess::owner),
                            ) {
                                val binding = TimelineLocation(session.key, null).boundTo(session)
                                val authority = taskAccess.locate(session)
                                ConversationReferences(
                                    session,
                                    destination,
                                    referenceAccess,
                                    current = {
                                        state.logged &&
                                            state.authGeneration == uiAuth &&
                                            navigation.page == HomePage.Chat &&
                                            workspace == null &&
                                            state.current === session &&
                                            binding.belongsTo(session) &&
                                            taskAccess.resolve(authority) === session &&
                                            canEditTarget(session) &&
                                            (destination == null || session.referenceDestination(state.directory) == destination)
                                    },
                                    unauthorized = { handle401(uiAuth) },
                                    openSource = { owner, id ->
                                        if (canDisplayProfile(owner) && !sprint.isPhysicalSessionDenied(owner, id)) {
                                            openWorkspaceSession(id, profile = owner)
                                        }
                                    },
                                )
                            }
                        if (!minimal) ReferenceDialogs(referenceControls, referenceAccess)
                        val collaboration = if (!minimal && currentRoom == null && toolsEditable) taskAccess.locate(session) else null
                        val structuredActions =
                            buildConversationActions(
                                transcriptAvailable = transcriptTarget != null,
                                editable = toolsEditable,
                                hasBranches = forkContext != null,
                                canInviteGroup = canInviteGroup,
                                canViewGroup = canViewGroup,
                                groupManage = currentGroupManage,
                                onTranscriptTool = { tool -> openTranscriptTool(tool) },
                                onOpenBranches = ::showForkComparison,
                                onInviteGroup = openInviteGroup,
                                onViewGroup = { showMembers = true },
                                onOpenGroupManage = { showGroupManage = true },
                                onReview =
                                    collaboration?.let { target ->
                                        {
                                            if (state.current !== session || taskAccess.resolve(target) !== session) {
                                                state.hint = CHANGED_ROUTE_OWNER
                                            } else if (reviewSourceKey(target) == null) {
                                                state.hint = "请先开始一段对话。评审记录会保存在这里。"
                                            } else {
                                                independentReview = target
                                            }
                                        }
                                    },
                                onDelegate =
                                    collaboration?.let { target ->
                                        {
                                            if (state.current === session && taskAccess.resolve(target) === session) {
                                                delegateDraft = target
                                            } else {
                                                state.hint = CHANGED_ROUTE_OWNER
                                            }
                                        }
                                    },
                                onReference =
                                    if (destination != null && !minimal && session.queue.draftReferences?.valid != false) {
                                        { referenceControls.show() }
                                    } else {
                                        null
                                    },
                            )
                        val activeChatRuntimeSummary =
                            activeChatProfile
                                ?.takeIf { showSessionHistory }
                                ?.let { capabilitySnapshots[it] }
                                ?.takeIf { !it.runtimeLoading && it.runtimeError == null }
                                ?.runtimeSummary
                                ?.takeIf { it.hasContent }
                        val isPrivateAuthority =
                            currentRoom == null &&
                                showVerifiedHistory &&
                                !session.previewUnavailable &&
                                !session.directoryViewOnly &&
                                activeChatProfile != null &&
                                !sprint.isPhysicalSessionDenied(activeChatProfile, session.sessionId) &&
                                !sprint.isPhysicalSessionDenied(activeChatProfile, session.storedSessionId) &&
                                canChat(activeChatProfile) &&
                                isPrivateAuthorityContract(chatContracts[activeChatProfile])
                        val currentHistoryFingerprint =
                            if (activeChatProfile != null) {
                                session.historySessionId
                                    ?.takeIf(String::isNotBlank)
                                    ?.let { sid -> historyLoader.fingerprint(profileSessionKey(activeChatProfile, sid)) }
                            } else {
                                null
                            }
                        val authoritativeHistoryCurrent =
                            isPrivateAuthority &&
                                session.sessionId != null &&
                                !session.showingPreview &&
                                session.forkPreview.isEmpty() &&
                                session.historyRequest == null &&
                                !session.replaceHistoryOnNextFetch &&
                                currentHistoryFingerprint != null &&
                                session.appliedHistory == currentHistoryFingerprint
                        val privateIssue =
                            activeChatProfile?.let { profile ->
                                privateControlIssue(
                                    profiles.directoryVerified,
                                    profiles.directoryDenied,
                                    canChat(profile),
                                    chatContracts[profile],
                                    capabilitySnapshots[profile],
                                    networkOnline,
                                    restricted = networkRestricted,
                                )
                            }
                        val modelRouteIssue = privateIssue ?: if (!networkOnline) ControlIssue.Offline else null
                        val modelGrant =
                            activeChatProfile?.let { profile ->
                                profiles.avatarGrant(profile)?.takeIf { grant ->
                                    currentRoom == null &&
                                        showVerifiedHistory &&
                                        !session.previewUnavailable &&
                                        !session.directoryViewOnly &&
                                        !isSessionDenied(session) &&
                                        isPrivateAuthorityContract(chatContracts[profile]) &&
                                        profiles.canReceiveChat(profile, grant)
                                }
                            }
                        val readableCatalog =
                            sprint.modelCatalogFor(activeChatProfile, uiAuth)?.takeIf {
                                modelGrant != null &&
                                    modelRouteIssue != ControlIssue.Denied &&
                                    sprint.sessionParameters[session.key]?.modelIssue != ControlIssue.Denied
                            }
                        val lastKnownModel = activeChatProfile?.let(sprint::lastKnownModel)
                        val activeParamState =
                            if (currentRoom == null &&
                                showVerifiedHistory &&
                                activeChatProfile != null &&
                                session.sessionId != null &&
                                !session.placeholderSid &&
                                !session.previewUnavailable &&
                                !session.directoryViewOnly &&
                                !isSessionDenied(session)
                            ) {
                                val known = sprint.sessionParameters[session.key]?.takeIf { isPrivateAuthority || readableCatalog != null }
                                val catalog = readableCatalog
                                val rawCatalogIssue = sprint.modelCatalogIssues[activeChatProfile]
                                val realCatalogIssue =
                                    rawCatalogIssue?.takeUnless {
                                        it == ControlIssue.Checking ||
                                            it == ControlIssue.Unknown
                                    }
                                val realRouteIssue =
                                    modelRouteIssue?.takeUnless {
                                        it == ControlIssue.Checking || it == ControlIssue.Unknown
                                    }
                                val base =
                                    known?.forCatalog(catalog)
                                        ?: lastKnownModel?.toOptimisticParameters(
                                            canSwitchModel = false,
                                            canSwitchReasoning = false,
                                        )
                                        ?: SessionParameterState()
                                if (known == null && lastKnownModel == null && realRouteIssue == null && realCatalogIssue == null) {
                                    base
                                } else {
                                    base.withRestrictions(realRouteIssue, realCatalogIssue)
                                }
                            } else {
                                null
                            }
                        val activeContextSummary =
                            if (isPrivateAuthority) {
                                sprint.contextSummaries[session.key]
                            } else {
                                null
                            }
                        var parameterMenu by remember(session.key, activeChatProfile, modelGrant, uiAuth, minimal) {
                            mutableStateOf<SessionMenu?>(null)
                        }
                        DisposableEffect(session.key, activeChatProfile, uiAuth, isPrivateAuthority, minimal) {
                            onDispose {
                                if (sprint.contextSessionKey == session.key) sprint.contextSessionKey = null
                                if (sprint.pendingModelConfirmFor(session) != null) sprint.clearPendingModelConfirm()
                            }
                        }
                        val openModelParameters: (() -> Unit)? =
                            if (!minimal &&
                                activeParamState?.canSwitchModel == true &&
                                activeChatProfile != null &&
                                session.sessionId != null
                            ) {
                                {
                                    sprint.parameterErrors.remove(session.key)
                                    parameterMenu = SessionMenu.Models
                                }
                            } else {
                                null
                            }
                        val openContextUsage: (() -> Unit)? =
                            if (!minimal && activeContextSummary != null && activeChatProfile != null && session.sessionId != null) {
                                {
                                    sprint.contextSessionKey = session.key
                                    sprint.refreshContextSummary(session, activeChatProfile, uiAuth, ::handle401)
                                }
                            } else {
                                null
                            }
                        val toggleFastMode: (() -> Unit)? =
                            if (!minimal &&
                                isPrivateAuthority &&
                                activeParamState?.canToggleFast == true
                            ) {
                                {
                                    val currentlyFast = activeParamState.serviceTier.equals("fast", ignoreCase = true)
                                    sprint.toggleFastMode(
                                        session = session,
                                        profile = activeChatProfile,
                                        enable = !currentlyFast,
                                        authGen = uiAuth,
                                        onHint = { session.queueNotice = it },
                                        onUnauthorized = ::handle401,
                                    )
                                }
                            } else {
                                null
                            }
                        val compactActiveSession: (() -> Unit)? =
                            if (!minimal &&
                                isPrivateAuthority &&
                                session.sessionId != null &&
                                activeParamState?.visible == true &&
                                activeContextSummary != null
                            ) {
                                {
                                    sprint.compactSession(
                                        session = session,
                                        profile = activeChatProfile,
                                        authGen = uiAuth,
                                        onSuccess = {
                                            historyLoader.requestSessionHistory(session, force = true)
                                            directoryPolling.changed(activeChatProfile)
                                            sprint.refreshContextSummary(session, activeChatProfile, uiAuth, ::handle401)
                                        },
                                        onHint = { session.queueNotice = it },
                                        onUnauthorized = ::handle401,
                                    )
                                }
                            } else {
                                null
                            }
                        val controlRoute = taskAccess.routeEpoch
                        val controlTarget = taskAccess.locate(session)
                        val reviewSessionControl =
                            rememberSessionControlReview(
                                session = session,
                                auth = uiAuth,
                                route = controlRoute,
                                parameters = { sprint.sessionParameters[session.key] },
                                authorized = {
                                    activeChatProfile != null &&
                                        state.current === session &&
                                        state.logged &&
                                        state.authGeneration == uiAuth &&
                                        taskAccess.routeEpoch == controlRoute &&
                                        taskAccess.actionable(controlTarget) === session &&
                                        botPreferences.activeMode != UsageMode.Minimal &&
                                        navigation.page == HomePage.Chat &&
                                        canChat(activeChatProfile) &&
                                        session.controlsAvailable(activeChatProfile) &&
                                        sprint.compactingSessionKey == null &&
                                        !isSessionDenied(session)
                                },
                                toggleFast = toggleFastMode,
                                compact = compactActiveSession,
                            )
                        val sessionChoices =
                            if (!minimal &&
                                activeChatProfile != null &&
                                session.sessionId == null &&
                                currentRoom == null &&
                                showVerifiedHistory
                            ) {
                                rememberFirstTurnChoices(
                                    state,
                                    session,
                                    activeChatProfile,
                                    isPrivateAuthority || readableCatalog != null,
                                    activeChatRuntimeSummary,
                                    sprint,
                                    wave2.hermesFeatures(api),
                                    profiles,
                                    uiAuth,
                                    networkRevision,
                                    ::handle401,
                                    issue = modelRouteIssue ?: capabilitySnapshots[activeChatProfile]?.runtimeIssue,
                                    recheck = { recheckModelChoices(activeChatProfile, uiAuth) },
                                    optimisticSnapshot = lastKnownModel,
                                )
                            } else if (!minimal &&
                                activeChatProfile != null &&
                                activeParamState?.visible == true
                            ) {
                                val knownParams =
                                    sprint.sessionParameters[session.key]?.takeIf {
                                        isPrivateAuthority ||
                                            readableCatalog != null
                                    }
                                val hydratingSessionChoices =
                                    knownParams == null &&
                                        readableCatalog == null &&
                                        modelRouteIssue in setOf(null, ControlIssue.Checking, ControlIssue.Unknown)
                                SessionChoiceControls(
                                    state = activeParamState,
                                    preferences = sprint.modelSettings(session, activeChatProfile),
                                    menu = parameterMenu,
                                    catalog = readableCatalog,
                                    localLibrary =
                                        if (parameterMenu == SessionMenu.Models && readableCatalog != null) {
                                            sprint.modelLibrary(activeChatProfile, uiAuth)
                                        } else {
                                            null
                                        },
                                    catalogWatch =
                                        if (parameterMenu == SessionMenu.Models && activeParamState.canSwitchModel) {
                                            sprint.modelCatalogWatch(activeChatProfile, uiAuth, wave2.hermesFeatures(api), ::handle401)
                                        } else {
                                            null
                                        },
                                    summary = activeContextSummary,
                                    busy = !session.choiceAvailable(activeChatProfile),
                                    compacting = sprint.compactingSessionKey == session.key,
                                    loading = sprint.modelCatalogLoading[activeChatProfile] == true,
                                    hydrating = hydratingSessionChoices,
                                    error = sprint.parameterErrors[session.key] ?: sprint.modelCatalogErrors[activeChatProfile],
                                    pending = pendingChoice?.takeIf { isPrivateAuthority },
                                    recheck = { recheckModelChoices(activeChatProfile, uiAuth) },
                                    notice = sprint.parameterErrors[session.key],
                                    checkChoice = {
                                        requestExplicitControlAttach(activeChatProfile)
                                        choiceRecheck++
                                    },
                                    confirmation = sprint.pendingModelConfirmFor(session),
                                    open = { target ->
                                        sprint.parameterErrors.remove(session.key)
                                        when (target) {
                                            SessionMenu.Models -> {
                                                if (openModelParameters != null) {
                                                    openModelParameters()
                                                } else if (readableCatalog != null) {
                                                    parameterMenu = SessionMenu.Models
                                                }
                                            }
                                            SessionMenu.Reasoning -> {
                                                parameterMenu = target
                                                if (activeParamState.reasoningEffort == null) {
                                                    requestExplicitControlAttach(activeChatProfile)
                                                    choiceRecheck++
                                                }
                                            }
                                            SessionMenu.Usage -> {
                                                parameterMenu = target
                                                sprint.refreshContextSummary(session, activeChatProfile, uiAuth, ::handle401)
                                            }
                                        }
                                    },
                                    retry = {
                                        sprint.loadModelCatalog(
                                            activeChatProfile,
                                            uiAuth,
                                            force = true,
                                            onUnauthorized = ::handle401,
                                        )
                                    },
                                    dismiss = { parameterMenu = null },
                                    selectModel = { provider, model ->
                                        sprint.selectSessionModel(session, activeChatProfile, provider, model, uiAuth, ::handle401)
                                    },
                                    selectEffort = { level ->
                                        sprint.selectSessionReasoning(session, activeChatProfile, level, uiAuth, ::handle401)
                                    },
                                    toggleFast =
                                        if (toggleFastMode != null && session.controlsAvailable(activeChatProfile)) {
                                            {
                                                parameterMenu = null
                                                reviewSessionControl(SlashCommandId.Fast, null)
                                            }
                                        } else {
                                            null
                                        },
                                )
                            } else {
                                null
                            }
                        BindSessionModelCommands(parity, state, session, activeChatProfile, profiles, sessionChoices, uiAuth)
                        val activeSidForWave2 = session.historySessionId ?: session.sessionId ?: session.storedSessionId
                        val artifactOwner = activeChatProfile?.let(wave2.libraryIndex::observedOwner)
                        LaunchedEffect(
                            session,
                            activeChatProfile,
                            activeSidForWave2,
                            session.historyEpoch,
                            session.accessRevision,
                            session.messages,
                            artifactOwner,
                            showVerifiedHistory,
                            session.directoryViewOnly,
                        ) {
                            if (!showVerifiedHistory ||
                                isSessionDenied(session) ||
                                session.directoryViewOnly ||
                                historyLoader.crossesForkBoundary(session)
                            ) {
                                return@LaunchedEffect
                            }
                            wave2.trackSessionIdentity(session.key, activeChatProfile, activeSidForWave2)
                            wave2.seedReactionsFromHistory(session)
                            if (currentRoom == null &&
                                artifactOwner != null &&
                                !session.showingPreview &&
                                !session.directoryLegacy &&
                                !session.placeholderSid &&
                                !session.previewUnavailable &&
                                !activeChatProfile.isNullOrBlank() &&
                                session.botProfile == activeChatProfile &&
                                !activeSidForWave2.isNullOrBlank() &&
                                session.messages.isNotEmpty()
                            ) {
                                val expectedHistory = session.historySessionId
                                val expectedEpoch = session.historyEpoch
                                val expectedOwner = artifactOwner
                                val ambiguousRefreshed =
                                    java.util.concurrent.atomic
                                        .AtomicBoolean(false)
                                wave2.indexSessionMessages(
                                    activeChatProfile,
                                    activeSidForWave2,
                                    session.displayTitle,
                                    session.messages,
                                    parity.receiveVerifiedTools(api, taskAccess, session, wave2.libraryIndex, live = false),
                                    onAmbiguousCallId = {
                                        if (ambiguousRefreshed.compareAndSet(false, true) &&
                                            state.current === session &&
                                            !isSessionDenied(session) &&
                                            !historyLoader.crossesForkBoundary(session) &&
                                            session.historySessionId == expectedHistory &&
                                            session.historyEpoch == expectedEpoch &&
                                            wave2.libraryIndex.sourceOwner(activeChatProfile) == expectedOwner
                                        ) {
                                            historyLoader.requestSessionHistory(session, force = true)
                                        }
                                    },
                                )
                                parity.observeArtifacts(
                                    api,
                                    taskAccess,
                                    taskAccess.locate(session),
                                    session,
                                    session.messages,
                                    wave2.libraryIndex,
                                )
                            }
                        }
                        val mentionCandidates =
                            remember(verifiedRoutes, profiles.summaries, currentRoom?.members) {
                                val seated = currentRoom?.members?.mapTo(mutableSetOf()) { it.profile }.orEmpty()
                                verifiedRoutes.map { prof ->
                                    BotMentionCandidate(
                                        profile = prof,
                                        displayName = profiles.summaries[prof]?.label?.takeIf(String::isNotBlank) ?: prof,
                                        isSeatedInGroup = prof in seated,
                                    )
                                }
                            }
                        val handoffProfile =
                            activeChatProfile?.takeIf {
                                !minimal && isPrivateAuthority && session.botProfile == it && !session.sessionId.isNullOrBlank()
                            }
                        val sendFromComposer: (String) -> Unit = { text ->
                            send(session, text, fromEditor = true, rememberInput = true)
                        }

                        fun currentVoiceGrant() = activeChatProfile?.takeIf(::canChat)?.let(profiles::avatarGrant)
                        val voiceGrant = currentVoiceGrant()
                        BindForegroundVoiceReplies(foregroundReplies, activity.lifecycle, session, activeChatProfile, voiceGrant) {
                            state.logged &&
                                state.authGeneration == uiAuth &&
                                state.current === session &&
                                voiceGrant != null &&
                                voiceGrant == currentVoiceGrant() &&
                                canDisplayProfile(session.botProfile) &&
                                currentRoom == null &&
                                !isSessionDenied(session) &&
                                navigation.page == HomePage.Chat &&
                                workspace == null &&
                                !drawer.isOpen
                        }
                        val startVoiceForCurrentSession =
                            rememberVoiceInput(
                                state = state,
                                session = session,
                                profile = activeChatProfile,
                                controller = wave2,
                                grant = ::currentVoiceGrant,
                                canRecord = {
                                    val actual = session.botProfile ?: profiles.directory?.defaultProfile
                                    actual == activeChatProfile &&
                                        canChat(actual) &&
                                        canEditTarget(session) &&
                                        !isSessionDenied(session) &&
                                        currentRoom == null &&
                                        navigation.page == HomePage.Chat &&
                                        workspace == null &&
                                        !drawer.isOpen
                                },
                                onSend = { text ->
                                    if (session.input == text &&
                                        !attachmentIntake.isImporting(session) &&
                                        blockedCommandNotice(text) == null
                                    ) {
                                        send(session, text, fromEditor = true)
                                    }
                                },
                                onUnauthorized = ::handle401,
                            )
                        var subagentRequest by remember(session, uiAuth, session.accessRevision) {
                            mutableStateOf<SubagentReadingRequest?>(null)
                        }
                        val panelContent: @Composable (SplitSecondaryPane, () -> Unit) -> Unit = { pane, closePane ->
                            when (pane) {
                                SplitSecondaryPane.KANBAN ->
                                    ParityKanbanSplitPane(
                                        wave2 = wave2,
                                        uiAuth = uiAuth,
                                        authorizedBots = authorizedBotPairs,
                                        isSplitSecondary = true,
                                        onBack = closePane,
                                        onQuoteToChat = { quote ->
                                            if (canEditTarget(session)) session.appendToDraft(quote)
                                        },
                                        onUnauthorized = ::handle401,
                                    )
                                SplitSecondaryPane.ANALYTICS -> {
                                    val splitMetrics =
                                        SessionLiveMetrics(
                                            model =
                                                activeParamState?.model?.ifBlank { null }
                                                    ?: activeContextSummary?.model?.ifBlank { null },
                                            activeProfile = activeChatProfile ?: primaryBot,
                                            reasoningEffort = activeParamState?.reasoningEffort,
                                            cacheReadTokens = activeContextSummary?.cacheReadTokens,
                                            cacheHitRate = activeParamState?.promptCacheHitPercent?.let { it / 100.0 },
                                            contextUsedTokens = activeContextSummary?.usedTokens,
                                            contextWindowTokens = activeContextSummary?.maxTokens,
                                            tokensPerSecond = activeContextSummary?.tokensPerSecond,
                                        )
                                    ParityAnalyticsSplitPane(
                                        wave2 = wave2,
                                        profile = activeChatProfile ?: primaryBot,
                                        uiAuth = uiAuth,
                                        online = profiles.directoryVerified,
                                        isSplitPane = true,
                                        onBack = closePane,
                                        onUnauthorized = ::handle401,
                                        accountKey = accountKey,
                                        authorizedBots = authorizedBotPairs,
                                        liveMetrics = splitMetrics,
                                    )
                                }
                                SplitSecondaryPane.ROUTINES_INBOX ->
                                    ParityRoutinesInboxSplitPane(
                                        sprint = sprint,
                                        authorizedBots = authorizedBotPairs,
                                        avatars = profiles.avatars,
                                        uiAuth = uiAuth,
                                        online = profiles.directoryVerified,
                                        isSplitSecondary = true,
                                        onBack = closePane,
                                        onContinueInChat = { prof, sid, reply ->
                                            openWorkspaceSession(
                                                id = sid,
                                                profile = prof,
                                                draft = reply,
                                                allowRoutineContinuation = true,
                                            )
                                        },
                                        onUnauthorized = ::handle401,
                                    )
                                SplitSecondaryPane.SUBAGENT -> {
                                    if (currentRoom == null &&
                                        showVerifiedHistory &&
                                        !session.previewUnavailable &&
                                        activeChatProfile != null &&
                                        !isSessionDenied(session)
                                    ) {
                                        val profile = activeChatProfile
                                        val parent = session.sessionId ?: session.key

                                        fun stillCurrent() =
                                            state.authGeneration == uiAuth &&
                                                state.logged &&
                                                state.current === session &&
                                                canDisplayProfile(profile) &&
                                                !isSessionDenied(session) &&
                                                !historyLoader.crossesForkBoundary(session) &&
                                                parent == (session.sessionId ?: session.key) &&
                                                !session.previewUnavailable
                                        CompositionLocalProvider(
                                            LocalSubagentControlClient provides subagentControlClient,
                                            LocalTeammateTargetOpener provides { wait ->
                                                if (wait.canNavigateToTarget && canDisplayProfile(wait.targetProfile)) {
                                                    botPreferences.select(wait.targetProfile)
                                                    nextProfile = wait.targetProfile
                                                    state.nextBot = nextRoute()
                                                    newChat()
                                                }
                                            },
                                        ) {
                                            SubagentHistoryPane(
                                                request = subagentRequest,
                                                consumeRequest = { subagentRequest = null },
                                                session = session,
                                                access = taskAccess,
                                                profile = profile,
                                                roster = splitSubagentRoster,
                                                worktrees = splitWorktrees,
                                                controller = sprint,
                                                sessionActions = null,
                                                btwExchanges =
                                                    if (isPrivateAuthority) sprint.btwExchanges[session.key].orEmpty() else emptyList(),
                                                onDismissBtw = { taskId -> sprint.dismissBtw(session.key, taskId) },
                                                backgroundTasks =
                                                    if (isPrivateAuthority) {
                                                        wave2.backgroundTasksBySession[session.key].orEmpty()
                                                    } else {
                                                        emptyList()
                                                    },
                                                onDismissBackgroundTask = { taskId -> wave2.dismissBackgroundTask(session.key, taskId) },
                                                load = { part ->
                                                    if (stillCurrent() &&
                                                        part.childSessionId?.let { !sprint.isPhysicalSessionDenied(profile, it) } == true
                                                    ) {
                                                        sprint.loadSubagentThread(profile, parent, part, uiAuth, ::handle401)
                                                    }
                                                },
                                                page = { sid, offset ->
                                                    if (stillCurrent()) {
                                                        historyLoader
                                                            .loadHistoryPage(
                                                                profileSessionKey(profile, sid),
                                                                offset,
                                                                pagination = session,
                                                                stillCurrent = ::stillCurrent,
                                                            ).takeIf { stillCurrent() }
                                                    } else {
                                                        null
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                                SplitSecondaryPane.CRON -> {
                                    val splitCronProfile = scheduleProfile ?: primaryBot
                                    if (splitCronProfile != null) {
                                        val splitCronClient =
                                            remember(api, verifiedRoutes, splitCronProfile, authorizedCronRoomWires) {
                                                api.scheduledTasks(
                                                    profile = splitCronProfile,
                                                    grant = { profiles.profileGrant(splitCronProfile) },
                                                    authorizedRoomDeliveries = { authorizedCronRoomWires },
                                                )
                                            }
                                        ScheduledTasksScreen(
                                            scheduleNavigation = scheduleNavigation,
                                            client = splitCronClient,
                                            onBack = closePane,
                                            onUnauthorized = { handle401(uiAuth) },
                                            cache = workspaces.forProfile(splitCronProfile),
                                            drafts = scheduledDrafts,
                                            executionBot = splitCronProfile,
                                            onInquiry = { openScheduledInquiry(it, uiAuth, null) },
                                            cacheForProfile = workspaces::forProfile,
                                            avatars = profiles.avatars,
                                            authorizedBots = authorizedBotPairs,
                                            onLoadMultiBotJobs =
                                                if (authorizedBotPairs.size >= 2) {
                                                    { force, publish ->
                                                        try {
                                                            val res =
                                                                loadMultiBotCronOverview(
                                                                    origin = api.origin,
                                                                    client = api.authenticatedHttpClient,
                                                                    authorizedBots =
                                                                        authorizedBotPairs.filterNot {
                                                                            it.first ==
                                                                                splitCronProfile
                                                                        },
                                                                    cacheForProfile = workspaces::forProfile,
                                                                    force = force,
                                                                    onAvailable = publish,
                                                                )
                                                            Result.success(res)
                                                        } catch (cancelled: CancellationException) {
                                                            throw cancelled
                                                        } catch (error: ApiException) {
                                                            Result.failure(error)
                                                        } catch (error: Exception) {
                                                            Result.failure(error)
                                                        }
                                                    }
                                                } else {
                                                    null
                                                },
                                            clientForProfile = { owner ->
                                                api.scheduledTasks(
                                                    profile = owner,
                                                    grant = { profiles.profileGrant(owner) },
                                                    authorizedRoomDeliveries = { authorizedCronRoomWires },
                                                )
                                            },
                                            hostedGroupTargets = hostedGroupCronTargets,
                                            onLoadCatalog = { owner ->
                                                sprint.loadModelCatalog(owner, uiAuth, force = true, onUnauthorized = ::handle401)
                                            },
                                            catalogForProfile = { owner -> sprint.modelCatalogFor(owner) },
                                            isSplitSecondary = true,
                                        )
                                    }
                                }
                                SplitSecondaryPane.LIBRARY -> {
                                    LaunchedEffect(Unit) { wave2.refreshLibraryArtifacts() }
                                    LibraryArtifactsScreen(
                                        artifacts = accountLibrary.visible,
                                        actions = libraryActions,
                                        isSplitPane = true,
                                        refreshing = state.directory.manualRefreshing,
                                        onRefresh = {
                                            wave2.refreshLibraryArtifacts()
                                            directoryPolling.pull()
                                        },
                                        onBack = closePane,
                                    )
                                }
                            }
                        }
                        val canRefreshPanelContext =
                            isPrivateAuthority && activeChatProfile != null && session.sessionId != null && !session.placeholderSid
                        val panelContextLoading = canRefreshPanelContext && activeContextSummary == null
                        ChatSidePanel(
                            scheduleNavigation = scheduleNavigation,
                            owner = "$uiAuth:${session.key}:${currentRoom?.key.orEmpty()}",
                            enabled =
                                !minimal &&
                                    (if (currentRoom == null) showVerifiedHistory else showSessionHistory) &&
                                    wave2.splitState.activePane == null &&
                                    transcriptRequest == null &&
                                    drawer.currentValue == DrawerValue.Closed &&
                                    drawer.targetValue == DrawerValue.Closed &&
                                    workspace == null,
                            panes = availableSplitPanes,
                            secondary = panelContent,
                            contextSummary = activeContextSummary,
                            contextLoading = panelContextLoading,
                            onOpenPanel =
                                if (canRefreshPanelContext && activeChatProfile != null) {
                                    {
                                        sprint.refreshContextSummary(session, activeChatProfile, uiAuth, ::handle401)
                                    }
                                } else {
                                    null
                                },
                            onCompactContextAccepted =
                                compactActiveSession?.let { compact ->
                                    {
                                        val accepted =
                                            activeChatProfile != null &&
                                                state.current === session &&
                                                state.logged &&
                                                state.authGeneration == uiAuth &&
                                                taskAccess.routeEpoch == controlRoute &&
                                                taskAccess.actionable(controlTarget) === session &&
                                                botPreferences.activeMode != UsageMode.Minimal &&
                                                navigation.page == HomePage.Chat &&
                                                canChat(activeChatProfile) &&
                                                session.controlsAvailable(activeChatProfile) &&
                                                sprint.compactingSessionKey == null &&
                                                !isSessionDenied(session)
                                        if (accepted) compact()
                                        accepted
                                    }
                                },
                            compactingContext = sprint.compactingSessionKey == session.key,
                            onOpenUsageAnalytics = { parity.openRoute(ParityRoute.Analytics) },
                            btwExchanges =
                                if (isPrivateAuthority) sprint.btwExchanges[session.key].orEmpty() else emptyList(),
                            onDismissBtw = { taskId -> sprint.dismissBtw(session.key, taskId) },
                            backgroundTasks =
                                if (isPrivateAuthority) wave2.backgroundTasksBySession[session.key].orEmpty() else emptyList(),
                            onDismissBackgroundTask = { taskId -> wave2.dismissBackgroundTask(session.key, taskId) },
                        ) { sidePanel, panelVisible ->
                            SplitWorkspaceLayout(
                                scheduleNavigation = scheduleNavigation,
                                backEnabled = workspace == null && !drawer.isOpen && !panelVisible && transcriptRequest == null,
                                activePane = wave2.splitState.activePane,
                                availablePanes = availableSplitPanes,
                                secondaryRatio = wave2.splitState.secondaryRatio,
                                composerFocused = wave2.splitState.composerFocused,
                                onSelectPane = { pane -> wave2.selectSplitPane(pane, availableSplitPanes) },
                                onRatioChange = wave2::updateSplitRatio,
                                onResetRatio = wave2::resetSplitRatio,
                                onCloseSplit = wave2::closeSplit,
                                secondarySummaryText = { pane ->
                                    formatSplitPaneCollapsedSummary(
                                        pane = pane,
                                        kanbanSnapshot = wave2.kanbanSnapshot,
                                        subagentRoster = splitSubagentRoster,
                                        routinesUnreadCount = countRoutinesInboxUnread(sprint.routinesSnapshots, verifiedRoutes.toSet()),
                                        libraryCount = accountLibrary.visible.size,
                                        analyticsPeriodDays = wave2.usage.selectedDays(wave2.analyticsOwner(activeChatProfile, uiAuth)),
                                    )
                                },
                                secondaryContent = { pane -> panelContent(pane, wave2::closeSplit) },
                                accountKey = accountKey,
                                manualExpandedOverride = wave2.splitState.manualExpandedOverride,
                                onManualExpandedOverrideChange = wave2::updateSplitManualExpandedOverride,
                            ) {
                                Column(Modifier.fillMaxSize()) {
                                    if (inlineQuestion && firstQuestion != null && sharedContent != null) {
                                        ReadyQuestion(
                                            question = firstQuestion,
                                            destination = if (directQuestion) "$questionServer · ${session.botProfile}" else "问题已保存在本机",
                                            add =
                                                if (!directQuestion) {
                                                    null
                                                } else {
                                                    {
                                                        if (canPlaceQuestion(session)) {
                                                            sharedContent.place(firstQuestion, state, session, canEdit = ::canPlaceQuestion)
                                                        }
                                                    }
                                                },
                                            choose = { chooseQuestion = true },
                                            remove = { sharedContent.removeFirstQuestion(firstQuestion) },
                                        )
                                    }
                                    val privateStatus =
                                        if (currentRoom == null && showVerifiedHistory && !session.previewUnavailable) {
                                            val activity =
                                                activeChatProfile?.takeIf(::canDisplayProfile)?.let {
                                                    directoryRouter.identityIndex().sessionActivity(session, state.directory.activities)
                                                }
                                            observationCoordinator.displayStatus(session, activity)
                                        } else {
                                            SessionDisplayStatus.Idle
                                        }
                                    val otherSessionsAttention =
                                        !minimal &&
                                            taskSnapshot.items.any { item ->
                                                item.needsAttention &&
                                                    taskAccess.resolve(item.source.location, sameTurn = true) !== session
                                            }

                                    val menuRevision = session.accessRevision

                                    fun currentChatItem(): SessionSidebarItem? =
                                        if (!state.logged ||
                                            state.authGeneration != uiAuth ||
                                            profiles.loginExpired ||
                                            profiles.directoryDenied ||
                                            !session.matchesChatMenu(state.current, menuRevision) ||
                                            session.botProfile?.let(profiles::avatarGrant) == null ||
                                            isSessionDenied(session) ||
                                            !canListSessions(session.botProfile) ||
                                            currentRoom != null ||
                                            !showVerifiedHistory ||
                                            session.botProfile !in routes
                                        ) {
                                            null
                                        } else {
                                            sessionSidebarItems(
                                                state,
                                                onLocal = {},
                                                onRemote = {},
                                                forkLinks = state.knownForkLinks,
                                                canDisplayProfile = ::canListSessions,
                                                index = directoryRouter.identityIndex(),
                                            ).singleOrNull { it.selected }
                                                ?.takeIf {
                                                    it.targetsHistory(session) &&
                                                        it.allowsSessionAccess(session.botProfile, sprint::isPhysicalSessionDenied)
                                                }?.withCurrentChatStatus(editRows)
                                        }
                                    var renaming by remember(
                                        session,
                                        uiAuth,
                                        session.accessRevision,
                                    ) { mutableStateOf<ChatTitleRequest?>(null) }
                                    renaming?.let { request ->
                                        val item = request.current(currentChatItem())
                                        SessionEditDialog(
                                            ChatEdit.Rename,
                                            item,
                                            request.target.physical,
                                            sidebarMutations,
                                            resolveSidebarRowActionPolicy(item, false, sidebarMutations, null),
                                            initialTitle = request.argument,
                                            onSaved = request::clearCommand,
                                            recheck = { review ->
                                                if (renaming !== request || !canChat(session.botProfile)) {
                                                    null
                                                } else {
                                                    request.current(currentChatItem())?.takeIf { current ->
                                                        review.allows(
                                                            current,
                                                            resolveSidebarRowActionPolicy(current, false, sidebarMutations, null),
                                                        )
                                                    }
                                                }
                                            },
                                        ) { renaming = null }
                                    }
                                    if (transcriptRequest?.tool != TranscriptTool.Share) {
                                        val renameItem = currentChatItem()
                                        val renamePolicy = resolveSidebarRowActionPolicy(renameItem, false, sidebarMutations, null)
                                        val renameKey = renameItem?.let(::resolveSidebarPhysicalSessionId)
                                        val renameTitleAction: (suspend (String) -> Result<Unit>)? =
                                            if (currentRoom == null &&
                                                showVerifiedHistory &&
                                                renameItem != null &&
                                                renameKey != null &&
                                                renamePolicy.canRename &&
                                                sidebarMutations.onRename != null
                                            ) {
                                                { newTitle ->
                                                    saveChatTitle(renameItem, currentChatItem(), sidebarMutations, newTitle)
                                                }
                                            } else {
                                                null
                                            }
                                        val visibleChatTitle =
                                            currentRoom?.name
                                                ?: session.visiblePrivateTitle(showVerifiedHistory, LocalHermesLocale.current)
                                        TopBar(
                                            title = visibleChatTitle,
                                            instance = currentInstanceName,
                                            minimal = minimal,
                                            onSearch = ::openSearch,
                                            searchController = parity.commandPaletteController,
                                            renameSessionKey =
                                                listOf(
                                                    session,
                                                    uiAuth,
                                                    menuRevision,
                                                    renameKey,
                                                    renameKey?.first?.let(profiles::avatarGrant),
                                                ),
                                            renamePause = renamePolicy.shelfIssue.renamePause(),
                                            renameTitle = renameItem?.title,
                                            retainRename = {
                                                val owner = ChatMenuTarget(renameItem, sidebarMutations.retainEdit)
                                                val retained = { owner.accepts(currentChatItem()) }
                                                retained
                                            },
                                            onRenameTitle = renameTitleAction,
                                            botIdentity = {
                                                if (!minimal && currentRoom == null && showVerifiedHistory && !session.previewUnavailable) {
                                                    activeChatProfile?.takeIf(::canDisplayProfile)?.let { bot ->
                                                        AgentAvatarLongPressTarget(
                                                            profileId = bot,
                                                            size = 34.dp,
                                                            onClick = { parity.openChatOverlay(ParityChatOverlay.AgentQuickPanel(bot)) },
                                                            onLongPress = {
                                                                parity.openChatOverlay(
                                                                    ParityChatOverlay.AgentQuickPanel(bot),
                                                                )
                                                            },
                                                            modifier = Modifier.size(48.dp).testTag("chat-bot-avatar"),
                                                            contentDescription = "打开伙伴快捷操作",
                                                            bitmap = profiles.avatars[bot],
                                                            working = privateStatus == SessionDisplayStatus.Thinking,
                                                        )
                                                    }
                                                }
                                            },
                                            botLabel =
                                                if (showSessionHistory && (currentRoom == null || groups.canReadRoom(currentRoom))) {
                                                    (currentRoom?.profile ?: activeChatProfile)?.takeIf(::canDisplayProfile)?.let { bot ->
                                                        profiles.summaries[bot]?.label?.takeIf(String::isNotBlank) ?: bot
                                                    }
                                                } else {
                                                    null
                                                },
                                            execution =
                                                when {
                                                    !showSessionHistory -> null
                                                    currentRoom == null -> privateStatus
                                                    !groups.canReadRoom(currentRoom) -> null
                                                    groups.history(currentRoom).actions.any { it.kind == "approval" } ->
                                                        SessionDisplayStatus.NeedsConfirmation
                                                    currentGroupWorking -> SessionDisplayStatus.Thinking
                                                    else -> null
                                                },
                                            otherSessionsAttention = otherSessionsAttention,
                                            onOpenSidebar = openSidebar,
                                            onBackToMessages =
                                                when {
                                                    wave2.splitState.activePane != null -> (
                                                        {
                                                            if (!scheduleNavigation.backInPane()) wave2.closeSplit()
                                                        }
                                                    )
                                                    navigation.canReturnFromChat(minimal) -> ::backToMessages
                                                    else -> null
                                                },
                                            splitOpen = wave2.splitState.activePane != null,
                                            onToggleSplit =
                                                if (splitWindowAllowed && availableSplitPanes.isNotEmpty()) {
                                                    { if (scheduleNavigation.canLeavePane()) wave2.toggleSplit(availableSplitPanes) }
                                                } else {
                                                    null
                                                },
                                            overflow = { showSplitInMenu ->
                                                if (minimal) {
                                                    MinimalConversationMenu(::newChat, ::navigateTab, ::openDirectory)
                                                } else {
                                                    key(uiAuth, session.key, currentRoom?.key, session.accessRevision, activeChatProfile) {
                                                        ChatOverflowMenu(
                                                            onNewChat = ::newChat,
                                                            onDirectory = ::openDirectory,
                                                            onRecents = openSidebar,
                                                            splitOpen = wave2.splitState.activePane != null,
                                                            onToggleSplit =
                                                                if (showSplitInMenu &&
                                                                    splitWindowAllowed &&
                                                                    availableSplitPanes.isNotEmpty()
                                                                ) {
                                                                    {
                                                                        if (scheduleNavigation.canLeavePane()) {
                                                                            wave2.toggleSplit(
                                                                                availableSplitPanes,
                                                                            )
                                                                        }
                                                                    }
                                                                } else {
                                                                    null
                                                                },
                                                            bubbleOpen = SessionBubbleHost.current?.session === session,
                                                            onBubble =
                                                                if (currentRoom != null || dashboardAccount == null) {
                                                                    null
                                                                } else {
                                                                    rememberBubbleAction(
                                                                        activity,
                                                                        state,
                                                                        session,
                                                                        preference = botPreferences::runningInput,
                                                                        allowed = { s ->
                                                                            state.logged &&
                                                                                state.authGeneration == uiAuth &&
                                                                                activity.dashboard.account === dashboardAccount &&
                                                                                canChat(s.botProfile) &&
                                                                                canEditTarget(s) &&
                                                                                !isSessionDenied(s) &&
                                                                                s.projectStart == null &&
                                                                                s.pendingInquiry == null &&
                                                                                roomSlot(s)?.let(groups::roomForDraft) == null
                                                                        },
                                                                        send = { s, text ->
                                                                            deliverBubbleText(
                                                                                s,
                                                                                text,
                                                                                botPreferences.runningInput(),
                                                                                steer = { turn, card ->
                                                                                    steerPrompt(state, s, turn, text, card) {
                                                                                        state.logged &&
                                                                                            state.authGeneration == uiAuth &&
                                                                                            canChat(s.botProfile) &&
                                                                                            !isSessionDenied(s)
                                                                                    }
                                                                                },
                                                                            ) { message ->
                                                                                startNative(
                                                                                    s,
                                                                                    message,
                                                                                    Api.newIdempotencyKey(),
                                                                                    attachments = emptyList(),
                                                                                    consumeDraft = false,
                                                                                )
                                                                            }
                                                                        },
                                                                        visit = { s ->
                                                                            val snapshot = localSnapshot(s)
                                                                            switchTo(s.key)
                                                                            revealDestinationChat()
                                                                            if (state.current === s) reads.entering(s, snapshot)
                                                                        },
                                                                    )
                                                                },
                                                            actions = structuredActions,
                                                            target = ::currentChatItem,
                                                            organization = organization,
                                                            mutations = sidebarMutations,
                                                            forkChildKeys = archivedForkChildKeys,
                                                        ) { tools, dismiss ->
                                                            SessionToolsSheet(
                                                                title = visibleChatTitle,
                                                                settings = displaySettings,
                                                                actions = tools,
                                                                onDismiss = dismiss,
                                                                parameterState = activeParamState,
                                                                onOpenModelParameters = openModelParameters,
                                                                contextSummary = activeContextSummary,
                                                                onOpenContextUsage = openContextUsage,
                                                            ) {
                                                                val roomReview = roomResultReview()
                                                                if (roomReview != null) {
                                                                    RoomResultTool(roomReview, resultEntries) { result ->
                                                                        if (resultInbox.currentResult(result, resultEpoch)) {
                                                                            dismiss()
                                                                            showResultDetails(result)
                                                                        }
                                                                    }
                                                                }
                                                                ConversationTools(
                                                                    profile =
                                                                        activeChatProfile?.takeIf {
                                                                            val verified =
                                                                                if (currentRoom == null) {
                                                                                    showVerifiedHistory
                                                                                } else {
                                                                                    showSessionHistory
                                                                                }
                                                                            verified && canDisplayProfile(it)
                                                                        },
                                                                    review = privateChatReview(),
                                                                    editable = canEditTarget(session),
                                                                    canUseQueue = currentRoom == null && canEditTarget(session),
                                                                    openOverlay = { target ->
                                                                        dismiss()
                                                                        if (state.logged &&
                                                                            state.authGeneration == uiAuth &&
                                                                            state.current === session
                                                                        ) {
                                                                            parity.openChatOverlay(target)
                                                                        }
                                                                    },
                                                                    openPage = { target ->
                                                                        dismiss()
                                                                        if (state.logged &&
                                                                            state.authGeneration == uiAuth &&
                                                                            state.current === session
                                                                        ) {
                                                                            parity.openRoute(target)
                                                                        }
                                                                    },
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                            },
                                            compactHeight = splitCompactHeight,
                                        )
                                    }
                                    val chatBtwCount = if (isPrivateAuthority) sprint.btwExchanges[session.key]?.size ?: 0 else 0
                                    val chatBgCount = if (isPrivateAuthority) wave2.backgroundTasksBySession[session.key]?.size ?: 0 else 0
                                    var seenBtwCount by remember(session.key) { mutableIntStateOf(chatBtwCount) }
                                    var seenBgCount by remember(session.key) { mutableIntStateOf(chatBgCount) }
                                    LaunchedEffect(session.key, chatBtwCount, chatBgCount) {
                                        val added = chatBtwCount > seenBtwCount || chatBgCount > seenBgCount
                                        seenBtwCount = chatBtwCount
                                        seenBgCount = chatBgCount
                                        if (added) sidePanel?.showTasks()
                                    }
                                    Box(Modifier.weight(1f).fillMaxWidth()) {
                                        Column(Modifier.fillMaxSize()) {
                                            val weighted = Modifier.weight(1f)
                                            if (minimal && (chatHeight >= 390.dp || chatHeight >= 260.dp && session.live == null)) {
                                                pendingGroupBanner()
                                            }
                                            val resumeComposerQueue by rememberUpdatedState<
                                                (
                                                    SessionState,
                                                    QueuedPrompt,
                                                ) -> Unit,
                                            > { target, head ->
                                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                    startNative(
                                                        target,
                                                        head.text,
                                                        head.id,
                                                        fromQueue = true,
                                                        attachments = head.attachments,
                                                    )
                                                }
                                            }
                                            // key 保证切换会话时滚动位置、打字机、跟随状态整套重建
                                            SessionDeliveryHost(session, currentRoom) {
                                                if (currentRoom == null &&
                                                    !session.placeholderSid &&
                                                    session.sessionId != null &&
                                                    isSessionDenied(session)
                                                ) {
                                                    Column(weighted.fillMaxWidth(), verticalArrangement = Arrangement.Center) {
                                                        RecheckConversations(session)
                                                    }
                                                    return@SessionDeliveryHost
                                                }
                                                val drawerLeavesChatVisible = LocalDrawerLeavesChatVisible.current
                                                val panelCoversChat by rememberUpdatedState(panelVisible)

                                                fun mayReadNow(): Boolean =
                                                    drawerLeavesChatVisible() &&
                                                        workspace == null &&
                                                        navigation.page == HomePage.Chat &&
                                                        navigation.overlay == null &&
                                                        !parity.commandPaletteController.visible &&
                                                        parity.review == null &&
                                                        parity.stopRequest == null &&
                                                        !multiSelectDeleteMode &&
                                                        !scheduleNavigation.sidePanelOpen &&
                                                        requestedRooms == null &&
                                                        !hasPendingReview() &&
                                                        !referenceControls.visible &&
                                                        !panelCoversChat &&
                                                        drawer.currentValue == DrawerValue.Closed &&
                                                        drawer.targetValue == DrawerValue.Closed &&
                                                        wave2.splitState.activePane == null &&
                                                        (if (currentRoom == null) showVerifiedHistory else showSessionHistory) &&
                                                        !isSessionDenied(session)
                                                val mayRead = mayReadNow()
                                                val liveBannerRegRevision by MobileRegistration.revision.collectAsState()
                                                val liveBannerSubject =
                                                    remember(ctx, api.origin, dashboardAccount, activeChatProfile, liveBannerRegRevision) {
                                                        resolveActiveMobileGrantSubject(ctx, api, dashboardAccount, activeChatProfile)
                                                    }
                                                val liveBannerEntries by parity.mobileCoordinator.ledgerFlow.collectAsState()
                                                val liveExecutionBannerActive =
                                                    !minimal &&
                                                        liveBannerSubject != null &&
                                                        liveBannerEntries.any {
                                                            it.subject.matches(
                                                                liveBannerSubject,
                                                            ) &&
                                                                !it.status.terminal
                                                        }
                                                mobileActions?.Banner(
                                                    session = session,
                                                    visible = mayRead && currentRoom == null,
                                                    suppressBanner = liveExecutionBannerActive,
                                                )
                                                ForegroundMobileGrantReceiver(
                                                    account = dashboardAccount,
                                                    profile = activeChatProfile,
                                                    inPrivateChatForeground =
                                                        mayRead &&
                                                            currentRoom == null &&
                                                            workspace == null &&
                                                            navigation.page == HomePage.Chat &&
                                                            !showResults &&
                                                            openResult == null &&
                                                            canChat(activeChatProfile),
                                                    hasExplicitActionChatSession = mobileActions?.current != null,
                                                    activeSessionId = session.sessionId,
                                                )

                                                fun readingAllowed() =
                                                    mayReadNow() &&
                                                        currentRoom == null &&
                                                        state.logged &&
                                                        state.authGeneration == uiAuth &&
                                                        canChat(session.botProfile) &&
                                                        canListSessions(session.botProfile) &&
                                                        navigation.page == HomePage.Chat &&
                                                        state.current === session
                                                val onConversationDisplayed: @Composable (Boolean) -> Unit = { visible ->
                                                    reads.AcknowledgeEntry(
                                                        session,
                                                        visible && mayRead,
                                                        state.authGeneration == uiAuth &&
                                                            !isSessionDenied(session) &&
                                                            if (currentRoom == null) {
                                                                canListSessions(session.botProfile)
                                                            } else {
                                                                canDisplayProfile(currentRoom.profile) && groups.canReadRoom(currentRoom)
                                                            },
                                                        currentRoom?.let(groups::captureRoomRead),
                                                    )
                                                    ReadingPresence(
                                                        activity,
                                                        api.nativeGateway,
                                                        dashboardAccount?.storage?.identity ?: accountKey,
                                                        resultInbox,
                                                        session,
                                                        visible && mayRead && readingAllowed(),
                                                        ::readingAllowed,
                                                    )
                                                }
                                                val librarySessionId = session.historySessionId
                                                val libraryProfile = session.botProfile
                                                val sharing =
                                                    if (transcriptAvailable && !minimal) {
                                                        val historyEpoch = session.historyEpoch
                                                        val roomRead = currentRoom?.let(groups::captureRoomRead)
                                                        val groupGrant =
                                                            currentRoom?.let {
                                                                api.nativeGateway.phoneProfileAccess(
                                                                    it.profile,
                                                                )
                                                            }
                                                        val privateRows = session.displayHistory
                                                        val groupRows = currentRoom?.let { groups.history(it).events }.orEmpty()
                                                        val owner = if (currentRoom == null) taskAccess.locate(session) else null

                                                        fun allowed() =
                                                            state.logged &&
                                                                uiAuth == state.authGeneration &&
                                                                state.current === session &&
                                                                historyEpoch == session.historyEpoch &&
                                                                librarySessionId == session.historySessionId &&
                                                                libraryProfile == session.botProfile &&
                                                                canDisplayProfile(libraryProfile) &&
                                                                !isSessionDenied(session) &&
                                                                (currentRoom != null || !historyLoader.crossesForkBoundary(session)) &&
                                                                (
                                                                    if (currentRoom == null) {
                                                                        session.hostedRoomKey == null &&
                                                                            taskAccess.resolve(owner) === session
                                                                    } else {
                                                                        currentRoom.key == session.hostedRoomKey &&
                                                                            roomRead?.invoke() == true &&
                                                                            groupGrant?.current == true
                                                                    }
                                                                )
                                                        TranscriptSharing(
                                                            allowed = ::allowed,
                                                            sources = { excerpt ->
                                                                allowed() &&
                                                                    if (currentRoom == null) {
                                                                        excerpt.samePrivateSources(privateRows, session.displayHistory)
                                                                    } else {
                                                                        excerpt.sameGroupSources(
                                                                            groupRows,
                                                                            groups.history(currentRoom).events,
                                                                        )
                                                                    }
                                                            },
                                                            keep =
                                                                if (currentRoom == null &&
                                                                    mayRead &&
                                                                    allowed() &&
                                                                    libraryProfile != null &&
                                                                    librarySessionId != null &&
                                                                    !session.directoryLegacy &&
                                                                    !session.showingPreview
                                                                ) {
                                                                    { message, body, image ->
                                                                        if (allowed() &&
                                                                            session.displayedOriginal(message) != null &&
                                                                            accountLibrary.keep(
                                                                                libraryProfile,
                                                                                librarySessionId,
                                                                                session,
                                                                                message,
                                                                                body,
                                                                                image,
                                                                            )
                                                                        ) {
                                                                            state.hint =
                                                                                if (image == null &&
                                                                                    body.length > MAX_LIBRARY_PAYLOAD_CHARS
                                                                                ) {
                                                                                    "内容较长。已将摘要保留到成果。"
                                                                                } else {
                                                                                    "已保留到成果"
                                                                                }
                                                                        } else if (state.current === session &&
                                                                            uiAuth == state.authGeneration
                                                                        ) {
                                                                            state.hint = "未能保留。请核对原消息和本机文件。"
                                                                        }
                                                                    }
                                                                } else {
                                                                    null
                                                                },
                                                            photos = { entry, index ->
                                                                if (!allowed()) {
                                                                    null
                                                                } else {
                                                                    accountLibrary.transcriptImage(
                                                                        session,
                                                                        currentRoom,
                                                                        entry,
                                                                        index,
                                                                        ::allowed,
                                                                    ) {
                                                                        sprint.messageAttachmentsFor(session, it)
                                                                    }
                                                                }
                                                            },
                                                            open =
                                                                if (mayRead && allowed()) {
                                                                    { origin ->
                                                                        if (allowed()) {
                                                                            transcriptRequest =
                                                                                TranscriptRequest(TranscriptTool.Share, origin)
                                                                        }
                                                                    }
                                                                } else {
                                                                    null
                                                                },
                                                        )
                                                    } else {
                                                        null
                                                    }
                                                val sessionKeys =
                                                    if (mayRead && showVerifiedHistory && currentRoom == null) {
                                                        val id = session.historySessionId?.let { profileSessionKey(session.botProfile, it) }
                                                        val index = directoryRouter.identityIndex()
                                                        if (index.crossesForkBoundary(session)) {
                                                            emptySet()
                                                        } else {
                                                            index.findDirectoryEntry(session)?.let {
                                                                index.normalizedForRouting(it).routingKeys(
                                                                    index.forkChildKeys,
                                                                    currentForkParentMap(),
                                                                )
                                                            }
                                                                ?: setOfNotNull(id)
                                                        }
                                                    } else {
                                                        emptySet()
                                                    }
                                                LaunchedEffect(timelineReading, session.historySessionId, mayRead, currentRoom) {
                                                    if (mayRead && currentRoom == null && !session.historySessionId.isNullOrBlank()) {
                                                        timelineReading.loadAllProgressively()
                                                    }
                                                }
                                                ParityChatInlineBanners(
                                                    parity = parity,
                                                    api = api,
                                                    dashboardAccount = dashboardAccount,
                                                    activeProfile = activeChatProfile ?: primaryBot,
                                                    session = session,
                                                    commandCenterSnapshot = taskSnapshot,
                                                    onRequestStop = { item -> parity.chooseStop(session, item.source.location, item) },
                                                    minimal = minimal,
                                                    onJumpToCommandCenterItem = { item ->
                                                        item.source.result?.let(::showResultDetails) ?: reviewTask(item)
                                                    },
                                                )
                                                val currentSessionHistoryError = session.historyError
                                                LaunchedEffect(currentSessionHistoryError, session.key) {
                                                    val errText =
                                                        currentSessionHistoryError?.takeIf(String::isNotBlank) ?: return@LaunchedEffect
                                                    parity.errorRecoveryController.recoveries.record(
                                                        taskAccess,
                                                        session,
                                                        ErrorSignal(
                                                            rawMessage = errText,
                                                            partialState = ErrorPartialExecutionState(draftPreserved = false),
                                                            serverOrigin = api.origin.toString().trimEnd('/'),
                                                            accountId = accountKey,
                                                            botProfile = session.botProfile,
                                                            sessionId = session.sessionId ?: session.key,
                                                        ),
                                                        RecoveryKind.History,
                                                    )
                                                }
                                                val activeChatBotKey = activeChatProfile ?: primaryBot ?: "default"
                                                val activeChatLiveMetrics =
                                                    SessionLiveMetrics(
                                                        model =
                                                            activeParamState?.model?.ifBlank { null }
                                                                ?: activeContextSummary?.model?.ifBlank { null }
                                                                ?: sprint.modelCatalogFor(activeChatBotKey)?.currentModel?.ifBlank { null },
                                                        activeProfile = activeChatBotKey,
                                                        reasoningEffort = activeParamState?.reasoningEffort,
                                                        cacheReadTokens = activeContextSummary?.cacheReadTokens,
                                                        cacheHitRate = activeParamState?.promptCacheHitPercent?.let { it / 100.0 },
                                                        contextUsedTokens = activeContextSummary?.usedTokens,
                                                        contextWindowTokens = activeContextSummary?.maxTokens,
                                                        tokensPerSecond = activeContextSummary?.tokensPerSecond,
                                                    )
                                                val reviewedTask = taskAccess.locate(session)
                                                val commandRoute = taskAccess.routeEpoch
                                                val pendingRewrite = if (isPrivateAuthority) sprint.pendingRecoveryFor(session) else null

                                                fun stillPendingRewrite(): Boolean {
                                                    val current =
                                                        pendingRewrite != null &&
                                                            state.current === session &&
                                                            state.logged &&
                                                            state.authGeneration == uiAuth &&
                                                            canEditTarget(session) &&
                                                            taskAccess.routeEpoch == commandRoute &&
                                                            canChat(session.botProfile) &&
                                                            sprint.pendingRecoveryFor(session) == pendingRewrite
                                                    if (!current && state.current === session && canEditTarget(session)) {
                                                        session.queueNotice = "恢复记录或连接已变化。请重新核对。"
                                                    }
                                                    return current
                                                }
                                                val interjectionIssue =
                                                    if (session.live?.finished == false) {
                                                        taskAccess.interjectionIssue(reviewedTask, session, commandRoute)
                                                    } else {
                                                        "请在任务执行时插话。"
                                                    }
                                                val chatSlashCaps =
                                                    if (currentRoom == null && showVerifiedHistory) {
                                                        buildSlashCommandCapabilities(
                                                            isPrivateSession = true,
                                                            isReadOnly = session.directoryViewOnly,
                                                            isSessionAuthority = isPrivateAuthority,
                                                            hasSessionId = session.sessionId != null,
                                                            isStreaming = session.live?.finished == false,
                                                            params = sessionChoices?.state ?: activeParamState,
                                                            routeIssue = privateIssue,
                                                            contextAvailable = openContextUsage != null,
                                                            contextIssue = activeParamState?.contextIssue,
                                                            hasRewindableUserMessage =
                                                                authoritativeHistoryCurrent &&
                                                                    findLastRewindableUserMessage(session.messages) != null,
                                                            canBackground = true,
                                                            canMoa = true,
                                                            supportedWorkflowCommands = WAVE2_SAFE_WORKFLOW_DISPATCH_NAMES,
                                                            canLoadHandoff = handoffProfile != null,
                                                        ).copy(
                                                            canRetryInFlight =
                                                                session.live?.finished == false &&
                                                                    session.live?.native?.recoveryAction != null,
                                                            canDiscardWaiting =
                                                                session.queue.clearableCount > 0 && session.queue.steering == null,
                                                            canReviewAttachments =
                                                                SLASH_MEDIA_CAPABILITY in activeChatRuntimeSummary?.capabilities.orEmpty(),
                                                            canSteerRunning = interjectionIssue == null,
                                                            steerIssue = interjectionIssue,
                                                        )
                                                    } else {
                                                        null
                                                    }
                                                DisposableEffect(parity, session, chatSlashCaps) {
                                                    parity.chatCommands = chatSlashCaps
                                                    onDispose { if (parity.chatCommands === chatSlashCaps) parity.chatCommands = null }
                                                }
                                                val mayReply = {
                                                    taskAccess.actionable(reviewedTask) === session &&
                                                        state.current === session &&
                                                        state.authGeneration == uiAuth &&
                                                        navigation.page == HomePage.Chat &&
                                                        mayReadNow()
                                                }
                                                val chooseCommandStop: (String) -> Unit = { stopCommandInput ->
                                                    if (mayReply() &&
                                                        session.input == stopCommandInput &&
                                                        session.live?.let(session::canRequestStop) == true
                                                    ) {
                                                        if (extractSlashOverlayQuery(stopCommandInput.trim()) != null) session.input = ""
                                                        parity.chooseStop(session, reviewedTask)
                                                    } else if (state.current === session && taskAccess.resolve(reviewedTask) === session) {
                                                        session.queueNotice = "任务或输入已变化。请重新选择。"
                                                    }
                                                }
                                                val readChild: ((SubagentReadingRequest) -> Unit)? =
                                                    if (SplitSecondaryPane.SUBAGENT !in availableSplitPanes ||
                                                        sidePanel == null &&
                                                        wave2.splitState.activePane == null ||
                                                        currentRoom != null ||
                                                        !showVerifiedHistory ||
                                                        minimal
                                                    ) {
                                                        null
                                                    } else {
                                                        { request ->
                                                            if (state.logged &&
                                                                state.authGeneration == uiAuth &&
                                                                state.current === session &&
                                                                !isSessionDenied(session) &&
                                                                !historyLoader.crossesForkBoundary(session) &&
                                                                canDisplayProfile(activeChatProfile) &&
                                                                !session.previewUnavailable &&
                                                                scheduleNavigation.canLeavePane()
                                                            ) {
                                                                if (sidePanel != null) {
                                                                    if (sidePanel.showTasks()) subagentRequest = request
                                                                } else if (wave2.splitState.activePane != null) {
                                                                    wave2.selectSplitPane(SplitSecondaryPane.SUBAGENT, availableSplitPanes)
                                                                    subagentRequest = request
                                                                }
                                                            }
                                                        }
                                                    }
                                                CompositionLocalProvider(
                                                    LocalShelfForkKeys provides archivedForkChildKeys,
                                                    LocalSubagentReader provides readChild,
                                                    LocalPromptGuard provides mayReply,
                                                    LocalComposerHistory provides inputHistoryFor(session),
                                                    LocalCapabilityManagementClient provides parity.capabilityClient,
                                                    LocalMemoryEditorClient provides parity.memoryClient,
                                                    LocalWebPreviewHost provides parity.webPreviewHost,
                                                    LocalWebDraft provides webDraft,
                                                    LocalAgentDistributionClient provides agentDistributionClient,
                                                    LocalBotProfileClient provides botProfileClient,
                                                    LocalSubagentControlClient provides subagentControlClient,
                                                    LocalAgentQuickPanelActions provides agentActions,
                                                    LocalApprovalJobSelectionStore provides approvalJobSelections,
                                                    LocalApprovalReviewContext provides
                                                        ApprovalReviewContext(
                                                            botName = activeChatProfile,
                                                            botProfile = activeChatProfile,
                                                            sessionLabel = session.title?.takeIf(String::isNotBlank),
                                                            sessionId = session.sessionId,
                                                            accountKey = accountKey,
                                                        ),
                                                    LocalTeammateTargetOpener provides { wait ->
                                                        if (wait.canNavigateToTarget && canDisplayProfile(wait.targetProfile)) {
                                                            botPreferences.select(wait.targetProfile)
                                                            nextProfile = wait.targetProfile
                                                            state.nextBot = nextRoute()
                                                            newChat()
                                                        }
                                                    },
                                                    LocalNativeApprovalWithReason provides { turn, part, choice, reason ->
                                                        answerNativeApproval(
                                                            scope,
                                                            session,
                                                            turn,
                                                            part,
                                                            choice,
                                                            reason,
                                                            allowed = mayReply,
                                                        )
                                                    },
                                                    LocalNativeApprovalWithInclude provides { turn, part, choice, reason, include ->
                                                        answerNativeApproval(
                                                            scope,
                                                            session,
                                                            turn,
                                                            part,
                                                            choice,
                                                            reason,
                                                            include,
                                                            allowed = mayReply,
                                                        )
                                                    },
                                                ) {
                                                    val recovery = parity.errorRecoveryController.recoveries.ticket(session, taskAccess)
                                                    val inlineOwner =
                                                        remember(
                                                            sprint,
                                                            session,
                                                            activeChatProfile,
                                                            uiAuth,
                                                            isPrivateAuthority,
                                                            session.sessionId,
                                                        ) {
                                                            if (isPrivateAuthority &&
                                                                activeChatProfile != null &&
                                                                !session.sessionId.isNullOrBlank() &&
                                                                !session.placeholderSid &&
                                                                !session.previewUnavailable &&
                                                                !session.directoryViewOnly
                                                            ) {
                                                                SessionActionOwner(
                                                                    controller = sprint,
                                                                    session = session,
                                                                    profile = activeChatProfile,
                                                                    auth = uiAuth,
                                                                    prefs = prefs,
                                                                    onUnauthorized = ::handle401,
                                                                    current = {
                                                                        state.logged &&
                                                                            state.authGeneration == uiAuth &&
                                                                            state.current === session &&
                                                                            !isSessionDenied(session) &&
                                                                            !historyLoader.crossesForkBoundary(session) &&
                                                                            canChat(activeChatProfile)
                                                                    },
                                                                )
                                                            } else {
                                                                null
                                                            }
                                                        }
                                                    val inlineQueueReview =
                                                        remember(inlineOwner, taskAccess) {
                                                            inlineOwner?.let { QueueReview(it, sprint, taskAccess) }
                                                        }
                                                    var inlineGoalSnapshot by remember(
                                                        inlineOwner,
                                                    ) { mutableStateOf<SessionGoalSnapshot?>(null) }
                                                    var inlineGoalDismissedRev by remember(inlineOwner) { mutableStateOf<String?>(null) }
                                                    var inlineGoalBusy by remember(inlineOwner) { mutableStateOf(false) }
                                                    var inlineDetachedHold by remember(
                                                        inlineOwner,
                                                    ) { mutableStateOf<InlineDetachedHold?>(null) }
                                                    var inlineRefreshTick by remember(inlineOwner) { mutableIntStateOf(0) }
                                                    var consumedInlineRefreshTick by remember(inlineOwner) { mutableIntStateOf(0) }
                                                    val inlineHeld = isPrivateAuthority && sprint.serverQueueHeld[session.key] == true
                                                    LaunchedEffect(inlineOwner, inlineHeld, session.historyEpoch) {
                                                        val owner = inlineOwner ?: return@LaunchedEffect
                                                        if (!owner.allowed()) return@LaunchedEffect
                                                        runCatching {
                                                            val goal = owner.readGoal(manual = false)
                                                            if (owner.allowed()) inlineGoalSnapshot = goal
                                                        }
                                                    }
                                                    LaunchedEffect(inlineOwner, inlineRefreshTick) {
                                                        val owner = inlineOwner ?: return@LaunchedEffect
                                                        val review = inlineQueueReview ?: return@LaunchedEffect
                                                        val explicit = inlineRefreshTick > consumedInlineRefreshTick
                                                        if (observationCoordinator.inlineQueueFetchMode(
                                                                inlineRefreshTick,
                                                                explicitUserAction = explicit,
                                                            ) != InlineQueueFetchMode.ExplicitUserRefresh
                                                        ) {
                                                            return@LaunchedEffect
                                                        }
                                                        // Consume once before suspending so held/historyEpoch updates never re-trigger resume.
                                                        consumedInlineRefreshTick = inlineRefreshTick
                                                        if (!owner.allowed()) return@LaunchedEffect
                                                        review.beginRead(writing = false)
                                                        try {
                                                            val fresh =
                                                                owner.attached(write = false) { _, attached ->
                                                                    attached.serverQueue()
                                                                }
                                                            if (fresh != null) review.observe(fresh)
                                                        } catch (cancelled: CancellationException) {
                                                            throw cancelled
                                                        } catch (_: Exception) {
                                                            // Leave existing hold state untouched; user may retry explicitly.
                                                        } finally {
                                                            review.endRead()
                                                        }
                                                    }
                                                    LaunchedEffect(inlineHeld, inlineOwner) {
                                                        if (!inlineHeld || inlineOwner == null) {
                                                            inlineDetachedHold = null
                                                        } else if (inlineDetachedHold == null) {
                                                            val now = System.currentTimeMillis()
                                                            inlineDetachedHold =
                                                                InlineDetachedHold(
                                                                    checkDeadlineAtMs = now + 15_000L,
                                                                    firstDetectedAtMs = now,
                                                                )
                                                        }
                                                    }
                                                    val visibleInlineGoal =
                                                        inlineGoalSnapshot?.takeIf {
                                                            it.goal != null && it.revision != inlineGoalDismissedRev
                                                        }

                                                    fun runInlineGoalAction(action: GoalAction) {
                                                        val owner = inlineOwner ?: return
                                                        val before = inlineGoalSnapshot ?: return
                                                        if (inlineGoalBusy || !owner.allowed() || before.goal == null) return
                                                        inlineGoalBusy = true
                                                        scope.launch {
                                                            try {
                                                                val change = GoalChange(before = before, action = action)
                                                                val updated =
                                                                    owner.attached(write = true) { connection, attached ->
                                                                        val reply =
                                                                            connection.call(
                                                                                "session.control.goal",
                                                                                change.params(owner.id),
                                                                                owner::verify,
                                                                            )
                                                                        owner.verify()
                                                                        val parsed =
                                                                            reply.checkedGoal(
                                                                                owner.profile,
                                                                                owner.id,
                                                                                attached.snapshot.nativeText("replay_epoch"),
                                                                            )
                                                                        if (change.acknowledged(parsed)) parsed else null
                                                                    }
                                                                if (updated != null && owner.allowed()) {
                                                                    inlineGoalSnapshot = updated
                                                                } else if (owner.allowed()) {
                                                                    session.queueNotice = "目标状态未确认，请刷新后重试"
                                                                }
                                                            } catch (cancelled: CancellationException) {
                                                                throw cancelled
                                                            } catch (_: Exception) {
                                                                if (owner.allowed()) {
                                                                    session.queueNotice = "目标操作未能完成"
                                                                }
                                                            } finally {
                                                                inlineGoalBusy = false
                                                            }
                                                        }
                                                    }

                                                    fun runInlineQueueDecision(targetRow: ServerQueueRow?) {
                                                        val review = inlineQueueReview ?: return
                                                        val queue = review.snapshot ?: return
                                                        if (review.busy) return
                                                        scope.launch {
                                                            val receipt = review.submit(QueueDecision(queue = queue, row = targetRow))
                                                            if (inlineOwner?.allowed() == true && receipt !is TaskReceipt.Completed) {
                                                                session.queueNotice = receipt.message
                                                            } else {
                                                                inlineRefreshTick++
                                                            }
                                                        }
                                                    }
                                                    ChatScreen(
                                                        p = p,
                                                        recoveryActions =
                                                            if (recovery == null || currentRoom != null) {
                                                                null
                                                            } else {
                                                                { focus ->
                                                                    val modelCommands = parity.sessionModelCommands
                                                                    ErrorRecoveryHost(
                                                                        controller = parity.errorRecoveryController,
                                                                        ticket = recovery,
                                                                        access = taskAccess,
                                                                        stillVisible = {
                                                                            state.current === session &&
                                                                                navigation.page == HomePage.Chat &&
                                                                                workspace == null &&
                                                                                parity.errorRecoveryController.recoveries.ticket(
                                                                                    session,
                                                                                    taskAccess,
                                                                                ) ===
                                                                                recovery
                                                                        },
                                                                        onRetryInPlace = {
                                                                            when (recovery.kind) {
                                                                                RecoveryKind.History -> retryHistory(session)
                                                                                RecoveryKind.Submission -> retryLast(session)
                                                                                RecoveryKind.Terminal -> Unit
                                                                            }
                                                                        },
                                                                        onRestoreDraft = {
                                                                            if (session.queue.entries.isNotEmpty()) {
                                                                                parity.openChatOverlay(ParityChatOverlay.QueueAndStop)
                                                                            } else if (session.live == null && canEditTarget(session)) {
                                                                                focus()
                                                                            } else {
                                                                                session.queueNotice = "原消息保留在对话中。停止当前轮可取回未发送的原稿。"
                                                                            }
                                                                        },
                                                                        onInspectPartialResults = { retryHistory(session) },
                                                                        onCompactContext = {
                                                                            val profile = recovery.target.owner.profile
                                                                            if (compactActiveSession != null &&
                                                                                canChat(profile) &&
                                                                                session.live == null &&
                                                                                session.controlsAvailable(profile) &&
                                                                                sprint.compactingSessionKey == null &&
                                                                                activeParamState?.applying != true
                                                                            ) {
                                                                                if (taskAccess.resolve(recovery.target) === session &&
                                                                                    session.botProfile == profile
                                                                                ) {
                                                                                    reviewSessionControl(SlashCommandId.Compact, null)
                                                                                } else {
                                                                                    session.queueNotice = "任务已变化。请核对会话。"
                                                                                }
                                                                            } else {
                                                                                session.queueNotice = "当前无法压缩。请刷新会话记录，或新建对话。"
                                                                            }
                                                                        },
                                                                        onOpenRoute = { route ->
                                                                            parity.openForBot(route, recovery.target.owner)
                                                                        },
                                                                        onSessionModel = {
                                                                            if (modelCommands == null ||
                                                                                parity.sessionModelCommands !== modelCommands ||
                                                                                state.current !== session ||
                                                                                taskAccess.resolve(recovery.target) !== session
                                                                            ) {
                                                                                "对话或权限已变。请重新选择模型。"
                                                                            } else {
                                                                                modelCommands.execute(
                                                                                    CommandPaletteScope(modelOwner = modelCommands.owner),
                                                                                    null,
                                                                                )
                                                                            }
                                                                        },
                                                                        onReconnectServer = {
                                                                            retryHistory(session)
                                                                            directoryPolling.changed(recovery.target.owner.profile)
                                                                        },
                                                                        onSwitchServer = onSwitchServer,
                                                                        onNewChat = {
                                                                            openBotDraft(
                                                                                recovery.target.owner.profile,
                                                                                recovery.target.owner.login,
                                                                            )
                                                                        },
                                                                    )
                                                                }
                                                            },
                                                        libraryActions = libraryActions,
                                                        sidePanel = sidePanel,
                                                        session = session,
                                                        resultInbox = resultInbox.takeIf { mayRead && currentRoom == null },
                                                        onConversationDisplayed = onConversationDisplayed,
                                                        readState =
                                                            markers.takeIf {
                                                                mayRead &&
                                                                    state.logged &&
                                                                    state.authGeneration == uiAuth &&
                                                                    navigation.page == HomePage.Chat &&
                                                                    state.current === session
                                                            },
                                                        toolAccount =
                                                            dashboardAccount.takeIf {
                                                                state.logged &&
                                                                    uiAuth == state.authGeneration &&
                                                                    showVerifiedHistory &&
                                                                    currentRoom == null &&
                                                                    session.hostedRoomKey == null &&
                                                                    !isSessionDenied(session)
                                                            },
                                                        phoneAssistAccount =
                                                            dashboardAccount.takeIf {
                                                                mayRead &&
                                                                    currentRoom == null &&
                                                                    canChat(session.botProfile) &&
                                                                    state.current === session
                                                            },
                                                        references =
                                                            referenceControls.takeIf {
                                                                currentRoom == null && showVerifiedHistory && toolsEditable
                                                            },
                                                        onInsertInquiry = { request ->
                                                            if (state.current === session &&
                                                                session === state.composer &&
                                                                canPrepareInquiry(request, uiAuth) &&
                                                                session.prepareInquiry(request, accountKey, prefs, confirmed = true) ==
                                                                InquiryDestination.Inserted
                                                            ) {
                                                                persist()
                                                            } else {
                                                                session.feedback.report(SessionIssue.Sending, "无法插入问询，原有草稿已保留")
                                                            }
                                                        },
                                                        minimal = minimal,
                                                        unreadResults =
                                                            if (sessionKeys.isEmpty()) {
                                                                emptyList()
                                                            } else {
                                                                resultEntries.filter {
                                                                    it.unread &&
                                                                        sessionKeys.any(it.source::belongsToSession)
                                                                }
                                                            },
                                                        hint = state.hint,
                                                        allowHistory = showVerifiedHistory,
                                                        historyBlockedMessage =
                                                            if (mixedForkHistory) {
                                                                "这份草稿关联了两个会话。请从列表重新选择原会话。"
                                                            } else {
                                                                null
                                                            },
                                                        allowDraft = showSessionHistory,
                                                        allowChat =
                                                            currentRoom?.let { room ->
                                                                profiles.directoryVerified &&
                                                                    canDisplayProfile(room.profile) &&
                                                                    groups.canReadRoom(room) &&
                                                                    groups.supports(room.profile, "groups.send") &&
                                                                    (
                                                                        if (room.created) {
                                                                            groups
                                                                                .history(
                                                                                    room,
                                                                                ).driver
                                                                        } else {
                                                                            groups.supports(room.profile, "groups.create")
                                                                        }
                                                                    )
                                                            } ?: canChat(session.botProfile),
                                                        allowAttachments =
                                                            currentRoom == null ||
                                                                groups.supports(currentRoom.profile, "groups.attachment.upload"),
                                                        modifier = weighted,
                                                        assistantProfile = session.botProfile ?: botDirectory?.defaultProfile,
                                                        loadScope = state.appScope,
                                                        loadPage = {
                                                            sid,
                                                            offset,
                                                            ->
                                                            historyLoader.loadHistoryPage(
                                                                profileSessionKey(session.botProfile, sid),
                                                                offset,
                                                                pagination = session,
                                                            )
                                                        },
                                                        onSend = sendFromComposer,
                                                        onRewriteAsNew =
                                                            when {
                                                                !mayRead || !toolsEditable || session.queue.hasSources -> null
                                                                currentRoom != null &&
                                                                    groups.pending(currentRoom) == null &&
                                                                    groups.followUp(currentRoom) == null ->
                                                                    { text, finishEdit ->
                                                                        state.logged &&
                                                                            uiAuth == state.authGeneration &&
                                                                            state.current === session &&
                                                                            groups.canReadRoom(currentRoom) &&
                                                                            roomSlot(session)?.let(groups::roomForDraft)?.key ==
                                                                            currentRoom.key &&
                                                                            groups.pending(currentRoom) == null &&
                                                                            groups.followUp(currentRoom) == null &&
                                                                            sendGroup(
                                                                                session,
                                                                                text,
                                                                                emptyList(),
                                                                                consumeDraft = false,
                                                                                finishEdit = finishEdit,
                                                                            )
                                                                    }
                                                                currentRoom == null &&
                                                                    chatContracts[activeChatProfile] == NativeChatContract.PlainDesktop ->
                                                                    { text, finishEdit ->
                                                                        val ok =
                                                                            state.logged &&
                                                                                uiAuth == state.authGeneration &&
                                                                                state.current === session &&
                                                                                canChat(session.botProfile) &&
                                                                                session.canSubmitInDirectory() &&
                                                                                session.live == null &&
                                                                                session.nativePending == null &&
                                                                                session.queue.entries.isEmpty()
                                                                        if (ok) {
                                                                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                                                var handedOff = false
                                                                                try {
                                                                                    handedOff =
                                                                                        startNative(
                                                                                            session,
                                                                                            text,
                                                                                            Api.newIdempotencyKey(),
                                                                                            attachments = emptyList(),
                                                                                            consumeDraft = false,
                                                                                            rewrittenReply = session.rewriteReply,
                                                                                        )
                                                                                } finally {
                                                                                    finishEdit(handedOff)
                                                                                }
                                                                            }
                                                                        }
                                                                        ok
                                                                    }
                                                                else -> null
                                                            },
                                                        onStop = { stop(session, it) },
                                                        queue = session.queue,
                                                        runningInput = botPreferences.runningInput(),
                                                        queueActions =
                                                            remember(state, session, historyLoader) {
                                                                composerQueueActions(
                                                                    state = state,
                                                                    session = session,
                                                                    allowSend = { canChat(session.botProfile) },
                                                                    onResumeComposer = { head -> resumeComposerQueue(session, head) },
                                                                )
                                                            },
                                                        attachmentIntake = attachmentIntake,
                                                        onSendDroppedPhoto = ::sendDroppedPhoto,
                                                        locationSharingRoom = currentRoom,
                                                        groupHistory = currentRoom?.takeIf { transcriptAvailable }?.let(groups::history),
                                                        transcriptRequest = transcriptRequest,
                                                        sharing = sharing,
                                                        onCloseTranscriptTool = { transcriptRequest = null },
                                                        onQuote = { quote ->
                                                            state.current === session &&
                                                                canEditTarget(session) &&
                                                                session.appendToDraft(quote)
                                                        },
                                                        features = if (isPrivateAuthority) wave2.hermesFeatures(api) else HermesFeatures(),
                                                        nativeActions =
                                                            if (isPrivateAuthority &&
                                                                !minimal &&
                                                                !session.sessionId.isNullOrBlank()
                                                            ) {
                                                                rememberComposerActions(
                                                                    sprint,
                                                                    taskAccess,
                                                                    wave2,
                                                                    session,
                                                                    state,
                                                                    activeChatProfile,
                                                                    uiAuth,
                                                                    prefs,
                                                                    dashboardAccount?.storage?.identity ?: accountKey,
                                                                    attachmentStore,
                                                                    ::handle401,
                                                                    features = { wave2.hermesFeatures(api) },
                                                                    canReview = {
                                                                        SLASH_MEDIA_CAPABILITY in
                                                                            activeChatRuntimeSummary?.capabilities.orEmpty()
                                                                    },
                                                                    refreshHistory = {
                                                                        if (state.current === session && !isSessionDenied(session)) {
                                                                            historyLoader.requestSessionHistory(session, force = true)
                                                                        }
                                                                    },
                                                                    follow = {
                                                                        if (state.current === session && !isSessionDenied(session)) {
                                                                            historyLoader.requestSessionHistory(session, force = true)
                                                                            observeDirectorySession(session)
                                                                        }
                                                                    },
                                                                    current = {
                                                                        state.current === session &&
                                                                            canChat(activeChatProfile) &&
                                                                            !isSessionDenied(session) &&
                                                                            canEditTarget(session) &&
                                                                            navigation.page == HomePage.Chat &&
                                                                            workspace == null &&
                                                                            !attachmentIntake.isImporting(session) &&
                                                                            session.hasVerifiedWritableSource(
                                                                                state.directory,
                                                                                sprint.routinesSnapshots,
                                                                                sprint.archivedEntries.values.flatten(),
                                                                                state.knownForkLinks,
                                                                            )
                                                                    },
                                                                )
                                                            } else {
                                                                null
                                                            },
                                                        onReplyJump = { location ->
                                                            if (state.current === session &&
                                                                (if (currentRoom == null) showVerifiedHistory else showSessionHistory) &&
                                                                !isSessionDenied(session) &&
                                                                location.belongsTo(session)
                                                            ) {
                                                                if (location.reply?.message?.author != "user") {
                                                                    timelineReading.navigator.questionsOnlyReadingMode = false
                                                                }
                                                                requestedLocation = location
                                                            }
                                                        },
                                                        onBranch = ::startFork,
                                                        onWorkgroupProposal =
                                                            if (currentRoom == null &&
                                                                (session.botProfile == null || session.botProfile == primaryBot)
                                                            ) {
                                                                { message, plan ->
                                                                    val source = workgroupStore.sourceFor(session, message)
                                                                    val originals = workgroupStore.originals(source)
                                                                    val readable = originals.filter(attachmentStore::hasFile)
                                                                    val messages = session.displayHistory
                                                                    val at = messages.indexOf(message)
                                                                    val user =
                                                                        if (at >
                                                                            0
                                                                        ) {
                                                                            messages.take(at).lastOrNull { it.role == "user" }
                                                                        } else {
                                                                            null
                                                                        }
                                                                    val origin =
                                                                        WorkgroupOrigin(
                                                                            source,
                                                                            primaryBot,
                                                                            excerpt =
                                                                                message
                                                                                    .workgroupMessageAction()
                                                                                    ?.displayed
                                                                                    ?.plainText
                                                                                    .orEmpty(),
                                                                            fileNames =
                                                                                (
                                                                                    user?.attachmentNames.orEmpty() +
                                                                                        originals.map {
                                                                                            it.name
                                                                                        }
                                                                                ).distinct() -
                                                                                    readable.map { it.name }.toSet(),
                                                                            localFiles = readable,
                                                                        )
                                                                    showMeeting(origin, plan)
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        forkingRow = forkAction.busyRow,
                                                        displayChoice = displaySettings.choice,
                                                        cachedMatch =
                                                            if (session.previewUnavailable) {
                                                                null
                                                            } else {
                                                                cachedLocation
                                                                    ?.takeIf { loc ->
                                                                        val expectedQualified =
                                                                            session.historySessionId?.let {
                                                                                profileSessionKey(
                                                                                    session.botProfile,
                                                                                    it,
                                                                                )
                                                                            }
                                                                        loc.sessionKey == session.key &&
                                                                            loc.storedId == session.historySessionId &&
                                                                            (
                                                                                loc.qualifiedSessionKey.isBlank() ||
                                                                                    loc.qualifiedSessionKey == expectedQualified
                                                                            ) &&
                                                                            (
                                                                                loc.qualifiedSessionKey.isBlank() ||
                                                                                    loc.invalidationEpoch ==
                                                                                    currentSearchInvalidationEpoch(loc.qualifiedSessionKey)
                                                                            )
                                                                    }?.message
                                                            },
                                                        sourceToReveal = requestedLocation?.takeIf { it.sessionKey == session.key },
                                                        promptToReveal = requestedPrompt?.takeIf { it.sessionKey == session.key },
                                                        onPromptRevealed = { requestedPrompt = null },
                                                        onRevealGroupEvent = { eventId ->
                                                            currentRoom?.let { requestedGroupEvent = GroupEventLocation(it.key, eventId) }
                                                        },
                                                        onSourceRevealed = { if (requestedLocation === it) requestedLocation = null },
                                                        allowSessionApproval =
                                                            !minimal && isPrivateAuthority && session.hostedRoomKey == null,
                                                        onApproval = {
                                                            turn,
                                                            part,
                                                            choice,
                                                            ->
                                                            answerNativeApproval(scope, session, turn, part, choice, allowed = mayReply)
                                                        },
                                                        onClarify = {
                                                            turn,
                                                            part,
                                                            skip,
                                                            ->
                                                            answerNativeClarification(scope, session, turn, part, skip, mayReply)
                                                        },
                                                        onRetry =
                                                            taskAccess.locate(session).let { location ->
                                                                {
                                                                    if (taskAccess.actionable(location) ===
                                                                        session
                                                                    ) {
                                                                        retryLast(session, confirmReplay = true)
                                                                    }
                                                                }
                                                            },
                                                        onRetryHistory =
                                                            taskAccess.locate(session).let { location ->
                                                                {
                                                                    if (taskAccess.resolve(location) === session) retryHistory(session)
                                                                }
                                                            },
                                                        onDeviceEngine = api.phone != null,
                                                        verifiedLiveReply = { liveTurn, parts ->
                                                            val bot = session.botProfile
                                                            val expectedOwner = bot?.let(wave2.libraryIndex::sourceOwner)
                                                            if (expectedOwner == null) {
                                                                null
                                                            } else {
                                                                artifactReconciler.buildVerifiedLiveReply(
                                                                    session = session,
                                                                    live = liveTurn,
                                                                    parts = parts,
                                                                    access = taskAccess,
                                                                    expectedOwner = expectedOwner,
                                                                )
                                                            }
                                                        },
                                                        onVerifyLiveReply = { _, verifiedRow ->
                                                            val bot = session.botProfile
                                                            val sid =
                                                                artifactReconciler.canonicalHistorySessionId(
                                                                    session,
                                                                    listOf(verifiedRow),
                                                                )
                                                            if (!bot.isNullOrBlank() &&
                                                                !sid.isNullOrBlank() &&
                                                                verifiedRow.serverId != null
                                                            ) {
                                                                val expectedHistory = session.historySessionId
                                                                val expectedEpoch = session.historyEpoch
                                                                val expectedOwner = wave2.libraryIndex.sourceOwner(bot)
                                                                val ambiguousRefreshed =
                                                                    java.util.concurrent.atomic
                                                                        .AtomicBoolean(false)
                                                                wave2.indexSessionMessages(
                                                                    bot,
                                                                    sid,
                                                                    session.displayTitle,
                                                                    listOf(verifiedRow),
                                                                    parity.receiveVerifiedTools(
                                                                        api,
                                                                        taskAccess,
                                                                        session,
                                                                        wave2.libraryIndex,
                                                                        live = true,
                                                                    ),
                                                                    onAmbiguousCallId = {
                                                                        if (ambiguousRefreshed.compareAndSet(false, true) &&
                                                                            state.current === session &&
                                                                            !isSessionDenied(session) &&
                                                                            session.historySessionId == expectedHistory &&
                                                                            session.historyEpoch == expectedEpoch &&
                                                                            wave2.libraryIndex.sourceOwner(bot) == expectedOwner
                                                                        ) {
                                                                            historyLoader.requestSessionHistory(session, force = true)
                                                                        }
                                                                    },
                                                                )
                                                            }
                                                        },
                                                        onTakeOver =
                                                            reviewedPromptTakeover(session, taskAccess) { turn ->
                                                                if (state.current === session &&
                                                                    session.live === turn &&
                                                                    canChat(session.botProfile) &&
                                                                    !isSessionDenied(session) &&
                                                                    session.hasVerifiedWritableSource(
                                                                        state.directory,
                                                                        sprint.routinesSnapshots,
                                                                        sprint.archivedEntries.values.flatten(),
                                                                        state.knownForkLinks,
                                                                    )
                                                                ) {
                                                                    if (session.observedPrompt(turn) != null) {
                                                                        observeDirectorySession(session)
                                                                        return@reviewedPromptTakeover
                                                                    }
                                                                    val route = taskAccess.routeEpoch
                                                                    val target = taskAccess.locate(session)
                                                                    val checkpoint = session.nativePending
                                                                    connectNative(session, turn, retrySubmission = false, allowTakeover = {
                                                                        target != null &&
                                                                            state.current === session &&
                                                                            session.nativePending === checkpoint &&
                                                                            route == taskAccess.routeEpoch &&
                                                                            taskAccess.maySubmit(target) &&
                                                                            taskAccess.actionable(target) === session &&
                                                                            session.hasVerifiedWritableSource(
                                                                                state.directory,
                                                                                sprint.routinesSnapshots,
                                                                                sprint.archivedEntries.values.flatten(),
                                                                                state.knownForkLinks,
                                                                            )
                                                                    })
                                                                } else {
                                                                    session.queueNotice = "当前无法接管。请先核对会话。"
                                                                }
                                                            },
                                                        onReviewRunning = { turn ->
                                                            if (taskAccess.locate(session) != null &&
                                                                session.live === turn &&
                                                                !turn.finished
                                                            ) {
                                                                val native = turn.native
                                                                if (native?.connection?.contract == NativeChatContract.SessionAuthority) {
                                                                    native.reviewStatus()
                                                                } else if (session.observedPrompt(turn) != null) {
                                                                    inspectInterrupted(session, turn, manual = true)
                                                                } else {
                                                                    retryHistory(session)
                                                                }
                                                            }
                                                        },
                                                        onTogglePart = { row, index -> toggleTimelinePart(session, row, index) },
                                                        onSettled = { commitTurn(session, it) },
                                                        groupTimeline =
                                                            currentRoom
                                                                ?.takeIf { canDisplayProfile(it.profile) && groups.canReadRoom(it) }
                                                                ?.let { room ->
                                                                    { area ->
                                                                        val canReadRoom =
                                                                            canDisplayProfile(room.profile) && groups.canReadRoom(room)
                                                                        HostedGroupTimeline(
                                                                            p,
                                                                            groups,
                                                                            room,
                                                                            area,
                                                                            workgroupStore = workgroupStore.takeIf { canReadRoom },
                                                                            readState = markers.takeIf { mayRead && canReadRoom },
                                                                            onShare = sharing?.open,
                                                                            onKeep =
                                                                                if (mayRead && canReadRoom && !minimal) {
                                                                                    { event, file ->
                                                                                        if (state.current === session &&
                                                                                            !accountLibrary.keepGroup(room, event, file)
                                                                                        ) {
                                                                                            state.hint = "暂时无法保留，请回到原消息重试"
                                                                                        }
                                                                                    }
                                                                                } else {
                                                                                    null
                                                                                },
                                                                            requestedAction =
                                                                                requestedGroupAction?.takeIf {
                                                                                    it.room.key == room.key
                                                                                },
                                                                            onActionRevealed = { requestedGroupAction = null },
                                                                            requestedEvent =
                                                                                requestedGroupEvent?.takeIf {
                                                                                    it.roomKey ==
                                                                                        room.key
                                                                                },
                                                                            onEventRevealed = { requestedGroupEvent = null },
                                                                            onOpenEvent = { source, eventId ->
                                                                                if (canDisplayProfile(source.profile) &&
                                                                                    groups.rooms.any { it.key == source.key }
                                                                                ) {
                                                                                    openGroup(source)
                                                                                    requestedGroupEvent =
                                                                                        GroupEventLocation(source.key, eventId)
                                                                                } else {
                                                                                    state.hint = "来源群已不可访问"
                                                                                }
                                                                            },
                                                                            avatars = profiles.avatars,
                                                                            onMemberApproval = ::openMemberApproval,
                                                                            onMention = {
                                                                                session.input =
                                                                                    groupMentionText(session.input, it)
                                                                            },
                                                                            onPrepareAssignment = { text ->
                                                                                canEditTarget(session) &&
                                                                                    session.appendToDraft(text)
                                                                            },
                                                                            input = session.input,
                                                                            sending = session.groupSending,
                                                                            sentRevision = session.groupSentRevision,
                                                                            canFollowUp = canReadRoom && canEditTarget(session),
                                                                            onWorkgroupProposal = { event, plan ->
                                                                                val source =
                                                                                    if (workgroupStore.stage(room)?.next == plan.stage &&
                                                                                        workgroupStore.project(room) == plan.project
                                                                                    ) {
                                                                                        "next:${room.key}:${plan.stage.wire}"
                                                                                    } else {
                                                                                        "group:${room.key}:${event.id}"
                                                                                    }
                                                                                showMeeting(
                                                                                    WorkgroupOrigin(
                                                                                        source,
                                                                                        room.profile,
                                                                                        room,
                                                                                        event,
                                                                                        excerpt =
                                                                                            event
                                                                                                .workgroupReply()
                                                                                                ?.readableText
                                                                                                .orEmpty(),
                                                                                    ),
                                                                                    plan,
                                                                                )
                                                                            },
                                                                            onResumeSend = { intent ->
                                                                                sendGroup(
                                                                                    session,
                                                                                    intent.text,
                                                                                    intent.files,
                                                                                    intent.consumeDraft,
                                                                                )
                                                                            },
                                                                            boundedState =
                                                                                if (canReadRoom) {
                                                                                    groups
                                                                                        .history(
                                                                                            room,
                                                                                        ).boundedState
                                                                                } else {
                                                                                    null
                                                                                },
                                                                            onContinueDiscussion =
                                                                                if (canReadRoom &&
                                                                                    groups.manageCapabilities(room).canContinue
                                                                                ) {
                                                                                    { eventId ->
                                                                                        try {
                                                                                            groups.continueDiscussion(
                                                                                                room,
                                                                                                expectedDiscussionEventId = eventId,
                                                                                            )
                                                                                            if (!state.logged ||
                                                                                                state.authGeneration != uiAuth
                                                                                            ) {
                                                                                                Result.failure(ApiException("登录状态已变化", 401))
                                                                                            } else {
                                                                                                Result.success(Unit)
                                                                                            }
                                                                                        } catch (cancelled: CancellationException) {
                                                                                            throw cancelled
                                                                                        } catch (error: Exception) {
                                                                                            if (error is ApiException &&
                                                                                                error.httpCode == 401
                                                                                            ) {
                                                                                                handle401(uiAuth)
                                                                                            }
                                                                                            Result.failure(error)
                                                                                        }
                                                                                    }
                                                                                } else {
                                                                                    null
                                                                                },
                                                                        )
                                                                    }
                                                                },
                                                        toolFullOutputs =
                                                            rememberToolFullOutputMap(
                                                                session.displayHistory,
                                                                session.live,
                                                                sprint.visibleToolOutput(session),
                                                            ),
                                                        onLoadToolFullOutput =
                                                            activeChatProfile?.takeIf { currentRoom == null }?.let { profile ->
                                                                val bound = TimelineLocation(session.key, null).boundTo(session)
                                                                val location = taskAccess.locate(session)
                                                                val read: (Part.Tool) -> Unit = { part ->
                                                                    if (state.current === session &&
                                                                        bound.belongsTo(session) &&
                                                                        taskAccess.resolve(location) === session
                                                                    ) {
                                                                        sprint.loadToolFullOutput(
                                                                            session,
                                                                            profile,
                                                                            part,
                                                                            uiAuth,
                                                                            ::handle401,
                                                                        )
                                                                    }
                                                                }
                                                                read
                                                            },
                                                        subagentRoster =
                                                            if (isPrivateAuthority) {
                                                                activeChatProfile
                                                                    .let(sprint.subagentRosters::get)
                                                                    .orEmpty()
                                                                    .filterNot {
                                                                        sprint.isPhysicalSessionDenied(
                                                                            activeChatProfile,
                                                                            it.sessionId,
                                                                        )
                                                                    }
                                                            } else {
                                                                emptyList()
                                                            },
                                                        teammateWaits =
                                                            if (isPrivateAuthority) {
                                                                activeChatProfile.let(sprint.teammateWaits::get).orEmpty()
                                                            } else {
                                                                emptyList()
                                                            },
                                                        onOpenTeammateTarget = { wait ->
                                                            if (wait.canNavigateToTarget && canDisplayProfile(wait.targetProfile)) {
                                                                botPreferences.select(wait.targetProfile)
                                                                nextProfile = wait.targetProfile
                                                                state.nextBot = nextRoute()
                                                                newChat()
                                                            }
                                                        },
                                                        messageAttachments = { msg -> sprint.messageAttachmentsFor(session, msg) },
                                                        canEditResend =
                                                            authoritativeHistoryCurrent &&
                                                                session.live?.finished != false,
                                                        onEditResend =
                                                            if (authoritativeHistoryCurrent) {
                                                                { targetMsg, newText, finishEdit ->
                                                                    sprint.editResend(
                                                                        retainSelection = {
                                                                            state.current === session &&
                                                                                canChat(
                                                                                    activeChatProfile,
                                                                                )
                                                                        },
                                                                        session = session,
                                                                        profile = activeChatProfile,
                                                                        targetMsg = targetMsg,
                                                                        newText = newText,
                                                                        finishEdit = finishEdit,
                                                                        authGen = uiAuth,
                                                                        onRewindConfirmed = { targetId, newHeadId ->
                                                                            applyLocalRewind(session, targetId, newHeadId)
                                                                        },
                                                                        onReloadHistory = {
                                                                            historyLoader.requestSessionHistory(
                                                                                session,
                                                                                force = true,
                                                                            )
                                                                        },
                                                                        supportsReply = {
                                                                            uiAuth == state.authGeneration &&
                                                                                state.logged &&
                                                                                chatContracts[activeChatProfile] ==
                                                                                NativeChatContract.SessionAuthority &&
                                                                                wave2.hermesFeatures(api).structuredReply
                                                                        },
                                                                        onSubmitRewound = { subId, draft, submitFiles, reply ->
                                                                            submitRewoundTurn(session, subId, draft, submitFiles, reply)
                                                                        },
                                                                        onHint = { session.feedback.report(SessionIssue.Rewrite, it) },
                                                                        onUnauthorized = ::handle401,
                                                                        expectedHistoryFingerprint = currentHistoryFingerprint,
                                                                        resolveAttachments = { verified ->
                                                                            sprint.resolveRewindAttachments(
                                                                                session.key,
                                                                                verified,
                                                                                attachmentStore,
                                                                            )
                                                                        },
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        onUndoLastTurn =
                                                            if (authoritativeHistoryCurrent) {
                                                                {
                                                                    sprint.undoLastTurn(
                                                                        retainSelection = {
                                                                            state.current === session &&
                                                                                canChat(
                                                                                    activeChatProfile,
                                                                                )
                                                                        },
                                                                        store = state.drafts,
                                                                        resolveAttachments = { verified ->
                                                                            sprint.resolveRewindAttachments(
                                                                                session.key,
                                                                                verified,
                                                                                attachmentStore,
                                                                            )
                                                                        },
                                                                        supportsReply = {
                                                                            uiAuth == state.authGeneration &&
                                                                                state.logged &&
                                                                                chatContracts[activeChatProfile] ==
                                                                                NativeChatContract.SessionAuthority &&
                                                                                wave2.hermesFeatures(api).structuredReply
                                                                        },
                                                                        session = session,
                                                                        profile = activeChatProfile,
                                                                        authGen = uiAuth,
                                                                        onRewindConfirmed = { targetId, newHeadId ->
                                                                            applyLocalRewind(session, targetId, newHeadId)
                                                                        },
                                                                        onReloadHistory = {
                                                                            historyLoader.requestSessionHistory(
                                                                                session,
                                                                                force = true,
                                                                            )
                                                                        },
                                                                        onHint = { session.feedback.report(SessionIssue.Rewrite, it) },
                                                                        onUnauthorized = ::handle401,
                                                                        expectedHistoryFingerprint = currentHistoryFingerprint,
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        canRegenerateLast =
                                                            authoritativeHistoryCurrent &&
                                                                session.live?.finished != false &&
                                                                findLastRewindableUserMessage(session.messages) != null,
                                                        regenerateBusy = sprint.regeneratingSessionKey == session.key,
                                                        onRegenerateLast =
                                                            if (authoritativeHistoryCurrent) {
                                                                { assistantMsg ->
                                                                    sprint.regenerateLast(
                                                                        retainSelection = {
                                                                            state.current === session &&
                                                                                canChat(
                                                                                    activeChatProfile,
                                                                                )
                                                                        },
                                                                        session = session,
                                                                        profile = activeChatProfile,
                                                                        assistantMsg = assistantMsg,
                                                                        authGen = uiAuth,
                                                                        onRewindConfirmed = { targetId, newHeadId ->
                                                                            applyLocalRewind(session, targetId, newHeadId)
                                                                        },
                                                                        onReloadHistory = {
                                                                            historyLoader.requestSessionHistory(
                                                                                session,
                                                                                force = true,
                                                                            )
                                                                        },
                                                                        supportsReply = {
                                                                            uiAuth == state.authGeneration &&
                                                                                state.logged &&
                                                                                chatContracts[activeChatProfile] ==
                                                                                NativeChatContract.SessionAuthority &&
                                                                                wave2.hermesFeatures(api).structuredReply
                                                                        },
                                                                        onSubmitRewound = { subId, draft, submitFiles, reply ->
                                                                            submitRewoundTurn(session, subId, draft, submitFiles, reply)
                                                                        },
                                                                        onHint = { session.feedback.report(SessionIssue.Rewrite, it) },
                                                                        onUnauthorized = ::handle401,
                                                                        resolveAttachments = { targetMsg ->
                                                                            sprint.resolveRewindAttachments(
                                                                                session.key,
                                                                                targetMsg,
                                                                                attachmentStore,
                                                                            )
                                                                        },
                                                                        expectedHistoryFingerprint = currentHistoryFingerprint,
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        contextSummary = activeContextSummary,
                                                        onOpenContextUsage = openContextUsage,
                                                        sessionChoices = sessionChoices,
                                                        onOpenModelParameters = openModelParameters,
                                                        externalChannelLabel = externalChannelDisplayLabel(session.sourceChannel),
                                                        btwExchanges =
                                                            if (isPrivateAuthority) {
                                                                sprint.btwExchanges[session.key].orEmpty()
                                                            } else {
                                                                emptyList()
                                                            },
                                                        onDismissBtw = { taskId -> sprint.dismissBtw(session.key, taskId) },
                                                        slashCapabilities = chatSlashCaps,
                                                        commandAllowed = {
                                                            !minimal &&
                                                                chatOwnsKeyboard() &&
                                                                canEditTarget(session) &&
                                                                (if (currentRoom == null) showVerifiedHistory else showSessionHistory) &&
                                                                canChat(session.botProfile) &&
                                                                !attachmentIntake.isImporting(session) &&
                                                                taskAccess.routeEpoch == commandRoute &&
                                                                (
                                                                    taskAccess.actionable(reviewedTask) === session ||
                                                                        reviewedTask == null &&
                                                                        session.sessionId == null
                                                                )
                                                        },
                                                        onSlashCommand = { request ->
                                                            val issue = request.issue()

                                                            fun unavailable() {
                                                                session.queueNotice = "当前会话暂不支持这项操作。原稿已保留。"
                                                            }
                                                            if (issue != null) {
                                                                session.queueNotice = issue
                                                            } else {
                                                                when (request.id) {
                                                                    SlashCommandId.New -> request.open { newChat() }
                                                                    SlashCommandId.Stop -> chooseCommandStop(request.draft.input)
                                                                    SlashCommandId.Compact, SlashCommandId.Fast ->
                                                                        reviewSessionControl(request.id, request)
                                                                    SlashCommandId.Journey ->
                                                                        request.open {
                                                                            parity.openRoute(
                                                                                ParityRoute.StarMap,
                                                                            )
                                                                        }
                                                                    SlashCommandId.Agents ->
                                                                        request.open {
                                                                            when {
                                                                                sidePanel?.showTasks() == true -> Unit
                                                                                wave2.splitState.activePane != null &&
                                                                                    SplitSecondaryPane.SUBAGENT in availableSplitPanes ->
                                                                                    wave2.selectSplitPane(
                                                                                        SplitSecondaryPane.SUBAGENT,
                                                                                        availableSplitPanes,
                                                                                    )
                                                                                else -> parity.openRoute(ParityRoute.CommandCenter)
                                                                            }
                                                                        }
                                                                    SlashCommandId.Title -> {
                                                                        renaming =
                                                                            ChatTitleRequest.open(
                                                                                request,
                                                                                currentChatItem(),
                                                                                sidebarMutations,
                                                                            ) {
                                                                                !minimal &&
                                                                                    chatOwnsKeyboard() &&
                                                                                    canEditTarget(session) &&
                                                                                    !attachmentIntake.isImporting(session) &&
                                                                                    taskAccess.actionable(reviewedTask) === session
                                                                            }
                                                                        if (renaming == null) {
                                                                            session.queueNotice = "请先刷新对话列表，核对当前会话。"
                                                                        }
                                                                    }
                                                                    SlashCommandId.Save ->
                                                                        request.open {
                                                                            transcriptRequest =
                                                                                TranscriptRequest(TranscriptTool.Share)
                                                                        }
                                                                    SlashCommandId.Rollback ->
                                                                        request.open {
                                                                            parity.openRoute(
                                                                                ParityRoute.VaultAndConfig(VaultConfigTab.CHECKPOINTS),
                                                                            )
                                                                        }
                                                                    SlashCommandId.Palette ->
                                                                        request.open {
                                                                            parity.commandPaletteController.open()
                                                                        }
                                                                    else -> unavailable()
                                                                }
                                                            }
                                                        },
                                                        pendingRewindRecovery = pendingRewrite,
                                                        onRestorePendingRewind =
                                                            if (isPrivateAuthority && session.sessionId != null) {
                                                                resume@{
                                                                    if (!stillPendingRewrite()) return@resume
                                                                    sprint.restorePendingRecovery(
                                                                        session = session,
                                                                        profile = activeChatProfile,
                                                                        authGen = uiAuth,
                                                                        retained = {
                                                                            state.current === session &&
                                                                                state.logged &&
                                                                                uiAuth == state.authGeneration &&
                                                                                canEditTarget(session) &&
                                                                                commandRoute == taskAccess.routeEpoch &&
                                                                                canChat(session.botProfile)
                                                                        },
                                                                        onRewindConfirmed = { targetId, newHeadId ->
                                                                            applyLocalRewind(session, targetId, newHeadId)
                                                                        },
                                                                        onReloadHistory = {
                                                                            historyLoader.requestSessionHistory(
                                                                                session,
                                                                                force = true,
                                                                            )
                                                                        },
                                                                        supportsReply = {
                                                                            uiAuth == state.authGeneration &&
                                                                                state.logged &&
                                                                                chatContracts[activeChatProfile] ==
                                                                                NativeChatContract.SessionAuthority &&
                                                                                wave2.hermesFeatures(api).structuredReply
                                                                        },
                                                                        onSubmitRewound = { subId, draft, submitFiles, reply ->
                                                                            submitRewoundTurn(session, subId, draft, submitFiles, reply)
                                                                        },
                                                                        onHint = { session.feedback.report(SessionIssue.Rewrite, it) },
                                                                        onUnauthorized = ::handle401,
                                                                        resolveAttachmentsByIds = { savedIds ->
                                                                            sprint.resolveRewindAttachmentsByIds(
                                                                                session,
                                                                                savedIds,
                                                                                attachmentStore,
                                                                            )
                                                                        },
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        onCheckPendingRewindProgress =
                                                            if (isPrivateAuthority && session.sessionId != null) {
                                                                resume@{
                                                                    if (!stillPendingRewrite()) return@resume
                                                                    sprint.checkPendingRecoveryProgress(
                                                                        session = session,
                                                                        profile = activeChatProfile,
                                                                        authGen = uiAuth,
                                                                        retained = {
                                                                            state.current === session &&
                                                                                state.logged &&
                                                                                uiAuth == state.authGeneration &&
                                                                                canEditTarget(session) &&
                                                                                commandRoute == taskAccess.routeEpoch &&
                                                                                canChat(session.botProfile)
                                                                        },
                                                                        onReloadHistory = {
                                                                            historyLoader.requestSessionHistory(
                                                                                session,
                                                                                force = true,
                                                                            )
                                                                        },
                                                                        onHint = { session.feedback.report(SessionIssue.Rewrite, it) },
                                                                        onUnauthorized = ::handle401,
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        onBringBackPendingRewindDraft =
                                                            if (isPrivateAuthority) {
                                                                { approved ->
                                                                    stillPendingRewrite() &&
                                                                        sprint.bringBackPendingRecoveryDraft(
                                                                            session,
                                                                            attachmentStore,
                                                                            approved,
                                                                        ) { session.queueNotice = it }
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        onDismissPendingRewind = {
                                                            if (stillPendingRewrite()) {
                                                                sprint.dismissPendingRecovery(
                                                                    session,
                                                                )
                                                            }
                                                        },
                                                        serverQueueHeld = inlineHeld,
                                                        serverQueueRows = inlineQueueReview?.snapshot?.rows.orEmpty(),
                                                        serverQueueCount = inlineQueueReview?.snapshot?.rows?.size ?: 0,
                                                        onDiscardLost =
                                                            if (inlineQueueReview?.writable == true) {
                                                                { row -> runInlineQueueDecision(row) }
                                                            } else {
                                                                null
                                                            },
                                                        onCancelServerRow =
                                                            if (inlineQueueReview?.writable == true) {
                                                                { row -> runInlineQueueDecision(row) }
                                                            } else {
                                                                null
                                                            },
                                                        detachedHold = inlineDetachedHold,
                                                        onRecheckDetachedHold =
                                                            if (inlineOwner != null) {
                                                                {
                                                                    val now = System.currentTimeMillis()
                                                                    inlineDetachedHold =
                                                                        inlineDetachedHold?.copy(
                                                                            checkDeadlineAtMs = now + 15_000L,
                                                                            rechecking = true,
                                                                        )
                                                                    inlineRefreshTick++
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        onInspectDetachedProgress =
                                                            if (inlineOwner != null) {
                                                                { retryHistory(session) }
                                                            } else {
                                                                null
                                                            },
                                                        onKeepDetachedPaused =
                                                            if (inlineDetachedHold != null) {
                                                                { inlineDetachedHold = null }
                                                            } else {
                                                                null
                                                            },
                                                        goalSnapshot = visibleInlineGoal,
                                                        goalBusy = inlineGoalBusy,
                                                        onPauseGoal =
                                                            if (inlineOwner != null && visibleInlineGoal?.goal?.status == "active") {
                                                                { runInlineGoalAction(GoalAction.Pause) }
                                                            } else {
                                                                null
                                                            },
                                                        onResumeGoal =
                                                            if (inlineOwner != null && visibleInlineGoal?.goal?.status == "paused") {
                                                                { runInlineGoalAction(GoalAction.Resume) }
                                                            } else {
                                                                null
                                                            },
                                                        onDismissGoal =
                                                            if (visibleInlineGoal != null) {
                                                                { inlineGoalDismissedRev = visibleInlineGoal.revision }
                                                            } else {
                                                                null
                                                            },
                                                        serverQueueUnconfirmed =
                                                            isPrivateAuthority &&
                                                                sprint.serverQueueUnconfirmed[session.key] == true,
                                                        serverQueueResuming = sprint.serverQueueResuming[session.key] == true,
                                                        serverQueueError = sprint.serverQueueError[session.key],
                                                        onResumeServerQueue =
                                                            if (inlineHeld && inlineQueueReview != null) {
                                                                {
                                                                    if (inlineQueueReview.writable) {
                                                                        runInlineQueueDecision(null)
                                                                    } else {
                                                                        inlineRefreshTick++
                                                                    }
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        moaProgress = wave2.moaProgressBySession[session.key] ?: MoaTurnProgress(),
                                                        moaReferencesByRowId = wave2.moaReferencesBySession[session.key].orEmpty(),
                                                        moaAggregatorByRowId = wave2.moaAggregatorBySession[session.key].orEmpty(),
                                                        reactionsByRowId = wave2.visibleReactions(session),
                                                        pendingReactionByRowId = wave2.pendingReactionBySession[session.key].orEmpty(),
                                                        allowReactions =
                                                            isPrivateAuthority && session.sessionId != null && !session.directoryViewOnly,
                                                        onToggleReaction =
                                                            if (isPrivateAuthority && session.sessionId != null) {
                                                                val owner = TimelineLocation(session.key, null).boundTo(session)
                                                                val location = taskAccess.locate(session)
                                                                val shown = wave2.visibleReactions(session)
                                                                val react: (Long, String?) -> Unit = { rowId, emoji ->
                                                                    wave2.toggleMessageReaction(
                                                                        session,
                                                                        activeChatProfile,
                                                                        rowId,
                                                                        emoji,
                                                                        uiAuth,
                                                                        ::handle401,
                                                                        shown[rowId].orEmpty(),
                                                                    ) {
                                                                        state.current === session &&
                                                                            owner.belongsTo(session) &&
                                                                            taskAccess.actionable(location) === session
                                                                    }
                                                                }
                                                                react
                                                            } else {
                                                                null
                                                            },
                                                        backgroundTasks =
                                                            if (isPrivateAuthority) {
                                                                wave2.backgroundTasksBySession[session.key].orEmpty()
                                                            } else {
                                                                emptyList()
                                                            },
                                                        onDismissBackgroundTask = { taskId ->
                                                            wave2.dismissBackgroundTask(session.key, taskId)
                                                        },
                                                        onConfirmWorkflowTurn =
                                                            if (isPrivateAuthority && session.sessionId != null) {
                                                                { review ->
                                                                    state.current === session &&
                                                                        state.authGeneration == uiAuth &&
                                                                        session.botProfile == activeChatProfile &&
                                                                        !isSessionDenied(session) &&
                                                                        !historyLoader.crossesForkBoundary(session) &&
                                                                        startNative(
                                                                            session,
                                                                            review.prompt,
                                                                            review.id,
                                                                            attachments = emptyList(),
                                                                            consumeDraft = false,
                                                                            displayText = review.display,
                                                                        )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        onLoadHandoff =
                                                            if (handoffProfile != null) {
                                                                { request ->
                                                                    wave2.loadHandoffPlatforms(
                                                                        session,
                                                                        handoffProfile,
                                                                        uiAuth,
                                                                        request.draft::current,
                                                                        ::handle401,
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        handoffBusy = wave2.handoffBusyBySession[session.key] == true,
                                                        handoffError = wave2.handoffErrorBySession[session.key],
                                                        onConfirmHandoff =
                                                            if (handoffProfile != null) {
                                                                { platform, configured, request, queued ->
                                                                    wave2.confirmHandoff(
                                                                        session,
                                                                        handoffProfile,
                                                                        platform,
                                                                        uiAuth,
                                                                        ::handle401,
                                                                        configured = configured,
                                                                        allowed = request.draft::current,
                                                                        onSuccess = {
                                                                            if (request.draft.current()) {
                                                                                session.queueNotice = "转交请求已受理。请在接收平台核对结果。"
                                                                                queued()
                                                                            }
                                                                        },
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        availableHeight = chatHeight,
                                                        onComposerFocusChanged = wave2::onComposerFocusChanged,
                                                        keyboardOwnerCurrent = {
                                                            state.logged &&
                                                                state.authGeneration == uiAuth &&
                                                                state.current === session &&
                                                                navigation.page == HomePage.Chat &&
                                                                workspace == null &&
                                                                canEditTarget(session)
                                                        },
                                                        keyboardSubmissionAllowed = {
                                                            chatOwnsKeyboard() &&
                                                                canEditTarget(session) &&
                                                                canChat(session.botProfile) &&
                                                                taskAccess.resolve(keyboardOwner, sameTurn = true) === session &&
                                                                !session.stale &&
                                                                currentRoom?.let(groups::canReadRoom) != false
                                                        },
                                                        voiceAction = startVoiceForCurrentSession,
                                                        voiceState = wave2.voiceState,
                                                        onCancelVoiceRecording = wave2::cancelVoiceRecording,
                                                        onFinishVoiceRecording = wave2::finishVoiceRecording,
                                                        onRetryVoiceTranscribe = wave2::retryVoiceTranscribe,
                                                        onDiscardVoiceFailed = wave2::discardVoiceFailed,
                                                        mentionCandidates = mentionCandidates,
                                                        linkPreviews = linkPreviews,
                                                        onOpenBranches = {
                                                            if (forkContext != null) {
                                                                showForkComparison()
                                                            } else {
                                                                parity.openChatOverlay(ParityChatOverlay.BranchSwitcher)
                                                            }
                                                        },
                                                        onOpenTimelineSheet = {
                                                            parity.commandPaletteController.open(
                                                                initialQuestionFilter = TopSearchQuestionFilter.QuestionsOnly,
                                                            )
                                                        },
                                                        onTimelineJumpToNode = { node -> revealQuestion(timelineReading.locate(node)) },
                                                        timelineRemoteEntries = timelineReading.index?.entries.orEmpty(),
                                                        timelineBookmarkedIds = timelineReading.bookmarks,
                                                        questionsOnlyReadingMode = timelineReading.navigator.questionsOnlyReadingMode,
                                                        onExitQuestionsOnly = {
                                                            timelineReading.navigator.questionsOnlyReadingMode = false
                                                        },
                                                        onBranchWithDraft = if (authoritativeHistoryCurrent) ::startFork else null,
                                                        statusBarConfig = parity.activeChatStatusBarConfig,
                                                        liveMetrics = activeChatLiveMetrics,
                                                        onOpenAnalytics = { parity.openRoute(ParityRoute.Analytics) },
                                                        compactingContext = sprint.compactingSessionKey == session.key,
                                                    )
                                                }
                                            }
                                            if (activeChatProfile != null &&
                                                sessionChoices?.confirmation != null &&
                                                parameterMenu == SessionMenu.Models
                                            ) {
                                                SessionModelConfirmation(
                                                    state = sessionChoices.state,
                                                    pendingConfirmation = sessionChoices.confirmation,
                                                    onConfirmModelSwitch = { confirmation ->
                                                        sprint.confirmSessionModel(
                                                            session,
                                                            activeChatProfile,
                                                            confirmation,
                                                            uiAuth,
                                                            ::handle401,
                                                        )
                                                    },
                                                    onDismissConfirmation = {
                                                        sprint.clearPendingModelConfirm()
                                                        parameterMenu = null
                                                    },
                                                )
                                            }
                                            if (sprint.contextSessionKey == session.key && activeContextSummary != null && !minimal) {
                                                ContextUsageDialog(
                                                    summary = activeContextSummary,
                                                    onDismiss = { sprint.contextSessionKey = null },
                                                )
                                            }
                                        }
                                        val dropdownTimelineEntries = timelineReading.index?.entries.orEmpty()
                                        val dropdownTimelineVisible = if (timelineReading.current()) session.displayHistory else emptyList()
                                        val dropdownTimelineBookmarks = timelineReading.bookmarks
                                        val dropdownTimelineNodes =
                                            remember(dropdownTimelineVisible, dropdownTimelineBookmarks, dropdownTimelineEntries) {
                                                if (dropdownTimelineVisible.isEmpty() && dropdownTimelineEntries.isEmpty()) {
                                                    emptyList()
                                                } else {
                                                    mergeTimelineWithServerIndex(
                                                        deriveLoadedTimelineNodes(dropdownTimelineVisible, dropdownTimelineBookmarks),
                                                        dropdownTimelineEntries,
                                                        dropdownTimelineBookmarks,
                                                    )
                                                }
                                            }
                                        TopSearchDropdownPanel(
                                            controller = parity.commandPaletteController,
                                            onSearchHistory = { query ->
                                                val allowed =
                                                    taskAccess.active &&
                                                        !minimal &&
                                                        scheduleNavigation.canLeaveWorkspace() &&
                                                        scheduleNavigation.canLeavePane()
                                                if (allowed) {
                                                    if (navigation.page != HomePage.Search) {
                                                        historySearchOrigin = navigation.captureOrigin(state.current)
                                                    }
                                                    requestedHistorySearch = HistorySearchRequest(query, sessionQuery)
                                                    workspace = null
                                                    navigation.page = HomePage.Search
                                                    scope.launch { drawer.snapTo(DrawerValue.Closed) }
                                                }
                                                allowed
                                            },
                                            scopeLabel =
                                                if (profiles.directoryVerified) {
                                                    "搜索本机已加载的对话、提问和功能"
                                                } else {
                                                    "离线 · 仅搜本机已加载内容"
                                                },
                                            timelineNodes = dropdownTimelineNodes,
                                            questionsOnlyReadingMode = timelineReading.navigator.questionsOnlyReadingMode,
                                            onToggleQuestionsOnly = { enabled ->
                                                if (timelineReading.current()) timelineReading.navigator.questionsOnlyReadingMode = enabled
                                            },
                                            onJumpToTimelineNode = { node ->
                                                parity.commandPaletteController.close()
                                                revealQuestion(timelineReading.locate(node))
                                            },
                                            onToggleTimelineBookmark = timelineReading::toggle,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            ArchiveUndoBar(
                archives,
                shelves,
                session,
                visible = !minimal && workspace == null && !showResults && openResult == null,
                list = navigation.page != HomePage.Chat || drawer.currentValue == DrawerValue.Open,
                botLabels = profiles.summaries.mapValues { (k, v) -> v.label.ifBlank { k } },
            )
        } else {
            return@WorkspaceShell
        }

        fun canUseCollaboration(target: TaskLocation): Boolean =
            !minimal &&
                state.current === session &&
                taskAccess.resolve(target) === session &&
                canEditTarget(session) &&
                !session.stale &&
                session.hostedRoomKey == null &&
                roomSlot(session)?.let(groups::roomForDraft) == null

        fun appendCollaboration(
            target: TaskLocation,
            text: String,
        ): Boolean =
            canUseCollaboration(target) &&
                !session.replacement.writing &&
                !session.workflow.writing &&
                session.sideImageDispatch == null &&
                session.queue.steering?.keptDraft != true &&
                session.appendToDraft(text)

        delegateDraft?.let { target ->
            DelegationDraft(
                owner = target.owner,
                allowed = { canUseCollaboration(target) },
                onAppend = { appendCollaboration(target, it) },
                onDismiss = { delegateDraft = null },
            )
        }
        independentReview?.let { target ->
            val source = reviewSourceKey(target)
            if (source != null) {
                IndependentReviewDialog(
                    sourceKey = source,
                    initialMaterial = session.input.takeIf { canUseCollaboration(target) }.orEmpty(),
                    profiles = profiles,
                    store = workgroupStore,
                    api = api,
                    caches = workspaces,
                    access = taskAccess,
                    sourceAllowed = { canUseCollaboration(target) },
                    sourceRetained = { taskAccess.resolve(target) === session && workgroupStore.canReviewSource(source) },
                    supportsFiles = { chatContracts[it] != NativeChatContract.PlainDesktop },
                    onSubmit = { delivery, question, files ->
                        val lane = delivery.lane
                        val reviewer = state.reserveReview(lane)
                        var started = false
                        try {
                            if (reviewer.fitsComposerAttachments(files)) {
                                started =
                                    startNative(
                                        reviewer,
                                        question,
                                        lane.submission,
                                        attachments = files,
                                        consumeDraft = false,
                                        reviewDelivery = delivery,
                                        onAdmissionOutcome = { result ->
                                            try {
                                                delivery.acknowledge(result)
                                            } catch (_: Exception) {
                                                // The persisted pending marker remains authoritative on a failed commit.
                                            }
                                        },
                                    )
                            }
                            started
                        } finally {
                            if (!started) {
                                state.releaseUnusedReview(reviewer)
                                if (reviewer.nativePending == null && reviewer.live == null) delivery.notStarted()
                            }
                        }
                    },
                    onReturn = { appendCollaboration(target, it) },
                    onUnauthorized = { if (taskAccess.active) handle401(target.owner.login) },
                    onDismiss = { independentReview = null },
                    onOpenReviewer = { lane ->
                        val id = lane.session
                        val pending =
                            state.sessions.values.singleOrNull {
                                it.botProfile == lane.profile && it.lastCreateKey == lane.submission && !isSessionDenied(it)
                            }
                        val opened =
                            when {
                                !canUseCollaboration(target) -> false
                                id != null -> openWorkspaceSession(id, profile = lane.profile)
                                pending != null && taskAccess.locate(pending) != null -> {
                                    state.currentKey = pending.key
                                    revealDestinationChat()
                                    true
                                }
                                else -> false
                            }
                        if (opened) independentReview = null
                        opened
                    },
                )
            }
        }

        val origin = meetingOrigin
        if (state.logged && inviteGroup && origin != null) {
            val manualInvite = origin.key.startsWith("manual:")
            val inviteKey =
                origin.editing?.key ?: if (manualInvite && currentRoomSlot != null) currentRoomSlot else "meeting-source:${origin.key}"
            val materialActions = key(origin.key) { rememberWorkgroupMaterialActions(origin, workgroupStore, attachmentStore) }
            HostedGroupInvite(
                p,
                groups,
                origin.host,
                inviteKey,
                profiles,
                preferredMember = session.botProfile ?: primaryBot,
                workgroup = meetingPlan,
                onWorkgroupChange = ::updateMeeting,
                onWorkgroupDone = { room, plan ->
                    check(!materialActions.busy) { "材料仍在读取，完成后即可继续" }
                    prepareMeeting(room, plan)
                },
                materials = {
                    meetingPlan?.let {
                        WorkgroupMaterials(
                            origin,
                            groups,
                            attachmentStore,
                            it,
                            ::updateMeeting,
                            materialActions,
                            workgroupStore,
                        )
                    }
                },
            ) {
                inviteGroup = false
                meetingOrigin = null
                meetingPlan = null
            }
        }
        if (state.logged && currentRoom != null) {
            val groupAuth = state.authGeneration
            val groupHist = groups.history(currentRoom)
            val groupCaps = groups.manageCapabilities(currentRoom)
            val canReadCurrentRoom = canDisplayProfile(currentRoom.profile) && groups.canReadRoom(currentRoom)
            val groupContextLoaded = canReadCurrentRoom && (currentRoom.contextLoaded || groupHist.contextLoaded)
            val groupContext =
                when {
                    !groupContextLoaded -> HostedGroupRoomContext()
                    groupHist.contextLoaded -> groupHist.roomContext
                    else -> currentRoom.context
                }
            LaunchedEffect(currentRoom.key, canReadCurrentRoom, groupContextLoaded) {
                if (!canReadCurrentRoom) {
                    showMembers = false
                    showGroupMembersSheet = false
                    memberApproval = null
                }
                if (!canReadCurrentRoom || !groupContextLoaded) showGroupContextSheet = false
            }
            val groupMemberEdit = groups.memberEditState(currentRoom)
            val groupProfileLabels =
                profiles.summaries.mapValues { (name, item) -> item.label.takeIf { it.isNotBlank() } ?: name }
            if (showMembers && canReadCurrentRoom) {
                HostedGroupMembers(
                    p = p,
                    room = currentRoom,
                    avatars = profiles.avatars,
                    onMember = ::openMemberApproval,
                    peerLinkStatus = groups.peerLinkStatus(currentRoom),
                    leadMemberId = groupContext.leadMemberId,
                    canManageMembers = groupCaps.canUpdateMembers,
                    onManageMembers =
                        if (groupCaps.canUpdateMembers) {
                            { showGroupMembersSheet = true }
                        } else {
                            null
                        },
                    hostCapabilitiesNote =
                        if (groups.cachedCapabilities(currentRoom.profile)?.supportsCreation == false) {
                            SECONDARY_BOT_MEMBER_ONLY_NOTICE
                        } else {
                            null
                        },
                ) { showMembers = false }
            }
            if (showGroupManage &&
                currentRoom.created &&
                currentRoom.members.isNotEmpty() &&
                canDisplayProfile(currentRoom.profile) &&
                groups.canReadRoom(currentRoom)
            ) {
                val manageAuth = groupAuth
                val manageCaps = groupCaps
                HostedGroupManageDialog(
                    roomName = currentRoom.name,
                    capabilities = manageCaps,
                    working = groupHist.working,
                    onRename =
                        if (manageCaps.canRename) {
                            { newName ->
                                try {
                                    groups.renameRoom(currentRoom, newName)
                                    if (!state.logged || state.authGeneration != manageAuth) {
                                        Result.failure(ApiException("登录状态已变化", 401))
                                    } else {
                                        Result.success(Unit)
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    if (error is ApiException && error.httpCode == 401) handle401(manageAuth)
                                    Result.failure(error)
                                }
                            }
                        } else {
                            null
                        },
                    onStop =
                        if (manageCaps.canStop) {
                            {
                                try {
                                    groups.stopRoom(currentRoom)
                                    if (!state.logged || state.authGeneration != manageAuth) {
                                        Result.failure(ApiException("登录状态已变化", 401))
                                    } else {
                                        Result.success(Unit)
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    if (error is ApiException && error.httpCode == 401) handle401(manageAuth)
                                    Result.failure(error)
                                }
                            }
                        } else {
                            null
                        },
                    onDisband =
                        if (manageCaps.canDisband) {
                            {
                                try {
                                    groups.disbandRoom(currentRoom)
                                    if (!state.logged || state.authGeneration != manageAuth) {
                                        Result.failure(ApiException("登录状态已变化", 401))
                                    } else {
                                        if (state.current === session) newChat()
                                        Result.success(Unit)
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    if (error is ApiException && error.httpCode == 401) handle401(manageAuth)
                                    Result.failure(error)
                                }
                            }
                        } else {
                            null
                        },
                    bounded = groupHist.boundedState,
                    memberEditState = groupMemberEdit,
                    roomContext = groupContext,
                    onManageMembers =
                        if (manageCaps.canUpdateMembers) {
                            { showGroupMembersSheet = true }
                        } else {
                            null
                        },
                    onEditContext =
                        if (manageCaps.canEditContext) {
                            { showGroupContextSheet = true }
                        } else {
                            null
                        },
                    onContinueDiscussion =
                        if (manageCaps.canContinue) {
                            { eventId ->
                                try {
                                    groups.continueDiscussion(currentRoom, expectedDiscussionEventId = eventId)
                                    if (!state.logged || state.authGeneration != manageAuth) {
                                        Result.failure(ApiException("登录状态已变化", 401))
                                    } else {
                                        Result.success(Unit)
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    if (error is ApiException && error.httpCode == 401) handle401(manageAuth)
                                    Result.failure(error)
                                }
                            }
                        } else {
                            null
                        },
                    peerLinkStatus = groups.peerLinkStatus(currentRoom),
                    peerRoom = currentRoom,
                    peerCoordinator = groupPeers,
                    onDismiss = { showGroupManage = false },
                )
            }
            if (showGroupMembersSheet && currentRoom.created && canDisplayProfile(currentRoom.profile) && groups.canReadRoom(currentRoom)) {
                HostedGroupMembersSheet(
                    roomName = currentRoom.name,
                    state = groupMemberEdit,
                    profileLabels = groupProfileLabels,
                    canChangeLead = groupCaps.canEditContext,
                    contextLoaded = groupContextLoaded,
                    onSave = { draft ->
                        try {
                            applyGroupMemberAndLeadUpdate(
                                room = currentRoom.copy(context = groupContext, contextLoaded = groupContextLoaded),
                                draft = draft,
                                labels = groupProfileLabels,
                                canEditContext = groupCaps.canEditContext,
                                updateMembers = { roomTarget, selected, labelsMap ->
                                    groups.updateMembers(roomTarget, selected, labelsMap)
                                },
                                updateContext = { roomTarget, ctxDraft ->
                                    groups.updateContext(roomTarget, ctxDraft, expected = roomTarget.context)
                                },
                            )
                            if (!state.logged || state.authGeneration != groupAuth) {
                                Result.failure(ApiException("登录状态已变化", 401))
                            } else {
                                Result.success(Unit)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            if (error is ApiException && error.httpCode == 401) handle401(groupAuth)
                            Result.failure(error)
                        }
                    },
                    onDismiss = { showGroupMembersSheet = false },
                    peerLinkStatus = groups.peerLinkStatus(currentRoom),
                )
            }
            if (showGroupContextSheet && currentRoom.created && canReadCurrentRoom && groupContextLoaded) {
                HostedGroupContextSheet(
                    roomName = currentRoom.name,
                    roomKey = currentRoom.key,
                    initial = groupContext,
                    members = currentRoom.members,
                    contextLoaded = groupContextLoaded,
                    onSave = { draft ->
                        try {
                            groups.updateContext(currentRoom, draft, expected = groupContext)
                            if (!state.logged || state.authGeneration != groupAuth) {
                                Result.failure(ApiException("登录状态已变化", 401))
                            } else {
                                Result.success(Unit)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            if (error is ApiException && error.httpCode == 401) handle401(groupAuth)
                            Result.failure(error)
                        }
                    },
                    onDismiss = { showGroupContextSheet = false },
                )
            }
            memberApproval?.takeIf { approvalActive && canDisplayProfile(it.member.profile) }?.let { active ->
                MemberApprovalSheet(profiles, currentRoom, active.member, active.owner.grant, active.allowed) {
                    memberApproval = null
                }
            }
        }
        detachedSearchMatch
            ?.takeIf { match ->
                canDisplayProfile(match.botProfile) &&
                    (
                        match.qualifiedSessionKey.isBlank() ||
                            match.invalidationEpoch == currentSearchInvalidationEpoch(match.qualifiedSessionKey)
                    )
            }?.let { match ->
                val source = match.qualifiedSessionKey.takeIf { it.sessionProfile() == match.botProfile }
                DeliveryDocumentHost(match.botProfile, source?.rawSessionId(), allowed = {
                    detachedSearchMatch === match &&
                        source != null &&
                        match.invalidationEpoch == currentSearchInvalidationEpoch(source)
                }) {
                    CachedMatchDialog(match.message) { detachedSearchMatch = null }
                }
            }
        if (state.logged) {
            val pageAuth = state.authGeneration
            CompositionLocalProvider(
                LocalShelfForkKeys provides currentForkChildKeys(forkLinks),
                LocalCapabilityManagementClient provides parity.capabilityClient,
                LocalMemoryEditorClient provides parity.memoryClient,
                LocalWebPreviewHost provides parity.webPreviewHost,
                LocalAgentDistributionClient provides agentDistributionClient,
                LocalBotProfileClient provides botProfileClient,
                LocalSubagentControlClient provides subagentControlClient,
                LocalAgentQuickPanelActions provides agentActions,
                LocalApprovalJobSelectionStore provides approvalJobSelections,
                LocalTeammateTargetOpener provides { wait ->
                    if (wait.canNavigateToTarget && canDisplayProfile(wait.targetProfile)) {
                        botPreferences.select(wait.targetProfile)
                        nextProfile = wait.targetProfile
                        state.nextBot = nextRoute()
                        newChat()
                    }
                },
            ) {
                WorkspaceLayer(
                    workspace,
                    onClose = { if (scheduleNavigation.canLeaveWorkspace()) navigation.closeWorkspace() },
                ) { page ->
                    val sourceProfile =
                        when (page) {
                            is HermesWorkspace.Schedule -> page.sourceProfile
                            is HermesWorkspace.Plans -> page.profile
                            is HermesWorkspace.Library -> page.profile
                            is HermesWorkspace.Settings, is HermesWorkspace.Directory -> null
                        }
                    if (sourceProfile != null && !canDisplayProfile(sourceProfile)) {
                        LaunchedEffect(page) { workspace = null }
                        return@WorkspaceLayer
                    }
                    when (page) {
                        is HermesWorkspace.Directory ->
                            homeState.SaveableStateProvider("directory:${page.tab.name}") { directoryContent(page.tab) }
                        is HermesWorkspace.Settings -> {
                            if (page.requestedOwner?.let { it.profile != page.profile || !taskAccess.retains(it) } == true) {
                                ProfileSettingsLayout("无法继续", onBack = navigation::closeWorkspace) {
                                    SettingsNoticeCard(CHANGED_ROUTE_OWNER)
                                }
                                return@WorkspaceLayer
                            }
                            var settingsSelectedProfile by rememberSaveable(
                                page.profile,
                                page.requestedOwner,
                            ) { mutableStateOf(page.profile) }
                            val settingsProfile = settingsSelectedProfile ?: primaryBot
                            LaunchedEffect(
                                settingsProfile,
                                profiles.directoryVerified,
                                networkRevision,
                                settingsProfile?.let(chatConnections::get),
                            ) {
                                if (settingsProfile != null) refreshCapabilities(settingsProfile, includeDetails = false)
                            }
                            val capabilitySnap = settingsProfile?.let(capabilitySnapshots::get) ?: ProfileCapabilitySnapshot()
                            val activeOriginKey = api.origin.toString()
                            val localServerLabel = hermesString(AppStringKey.TOP_THIS_PHONE)
                            val settingsServerEntries =
                                activity.dashboard.phoneSettingsEntry(localServerLabel) +
                                    activity.dashboard.servers.map { srv ->
                                        val isCurrent = srv.originKey == activeOriginKey
                                        SettingsServerEntry(
                                            originKey = srv.originKey,
                                            name = activity.dashboard.label(srv) ?: srv.display.removePrefix("https://"),
                                            address = srv.display,
                                            health = wave2.serverHealthByOrigin[srv.originKey],
                                            isCurrent = isCurrent,
                                            signedIn = isCurrent || savedLogins?.contains(srv.originKey) == true,
                                            checkingLogin = !isCurrent && savedLogins == null,
                                            authProviders = wave2.authProvidersByOrigin[srv.originKey].orEmpty(),
                                            healthCheck = wave2.serverChecksByOrigin[srv.originKey] ?: ServerCheck(),
                                            discoveryPending = !isCurrent && wave2.loginChecksByOrigin[srv.originKey]?.checking == true,
                                            discoveryChecked = !isCurrent && srv.originKey in wave2.authProvidersByOrigin,
                                            loginCheck = wave2.loginChecksByOrigin[srv.originKey] ?: ServerCheck(),
                                            discoveryError = wave2.authDiscoveryErrors[srv.originKey],
                                            lastProvider = activity.dashboard.lastProvider(srv),
                                        )
                                    }
                            ProfileSettingsScreen(
                                store = profiles,
                                phoneControlProfile = settingsProfile,
                                phoneControlSlot = { index, count ->
                                    InlinePhoneControlSwitchRow(
                                        profile = settingsProfile,
                                        profileLabel =
                                            settingsProfile?.let { id ->
                                                profiles.summaries[id]?.label?.takeIf(String::isNotBlank) ?: id
                                            },
                                        store = parity.mobileGrantStore,
                                        coordinator = parity.mobileCoordinator,
                                        index = index,
                                        count = count,
                                        wrappedInCard = true,
                                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                        leadingIcon = app.hermes.android.designsystem.HermesIcon.Pointer,
                                    )
                                },
                                botCreator = botCreator,
                                creationModels = ::creationModels,
                                onMessageBot = { target, managed ->
                                    val section =
                                        if (managed) {
                                            ConsolidatedSettingsSection.MANAGED_PROFILE
                                        } else {
                                            ConsolidatedSettingsSection.PROFILE
                                        }
                                    openBotDraft(target, pageAuth, HermesWorkspace.Settings(target, section, page.openBot))
                                },
                                chatContract = settingsProfile?.let(chatContracts::get),
                                profile = page.profile,
                                preferences = botPreferences,
                                onBack = { if (workspace === page) navigation.closeWorkspace() },
                                openBot = page.openBot,
                                initialBotField = page.requestedField,
                                usageMode = usageMode,
                                onUsageMode = { changeMode(it) },
                                onOpenModule = parity::openRoute,
                                onSearch = { parity.commandPaletteController.open() },
                                managementPage = navigation.managementPage,
                                analyticsOwner = settingsProfile?.takeUnless { minimal }?.let { wave2.analyticsOwner(it, pageAuth) },
                                usage = wave2.usage,
                                onUnauthorized = ::handle401,
                                homeScroll = settingsHomeScroll,
                                onOpenArchive =
                                    if (minimal) {
                                        null
                                    } else {
                                        {
                                            navigation.fromSettings(settingsProfile, selecting = false)
                                            workspace = null
                                        }
                                    },
                                onSignOut = { endSession(pageAuth, null) },
                                serverAddress = if (api.phone != null) localServerLabel else api.origin.toString().removeSuffix("/"),
                                connectionStatus = connectionStatus,
                                onSwitchServer = { leaveWorkspace(onSwitchServer) },
                                onClaimLegacy = onClaimLegacy?.let { claim -> { leaveWorkspace(claim) } },
                                themePreferences = activity.themePreferences,
                                storage =
                                    remember(
                                        accountKey,
                                        botPreferences,
                                        displaySettings,
                                        localSearch,
                                        workspaces,
                                        dashboardAccount,
                                        api,
                                        pageAuth,
                                        api.nativeGateway.authenticationGeneration,
                                    ) {
                                        val gatewayAuth = api.nativeGateway.authenticationGeneration
                                        StorageAccess(
                                            accountKey,
                                            PersonalSettingsStore(
                                                botPreferences,
                                                displaySettings,
                                                activity.themePreferences,
                                                voices = ctx.voicePreferences(accountKey),
                                            ),
                                            localSearch,
                                            workspaces,
                                            TemporaryFiles(ctx.cacheDir, ctx.filesDir),
                                            api.sentPhotos(),
                                            SettingsFileGrant(accountKey, dashboardAccount ?: api, pageAuth, gatewayAuth),
                                            legacyRecords =
                                                dashboardAccount?.let {
                                                    LegacyRecordsCleaner(
                                                        ctx.applicationContext,
                                                        it.storage,
                                                        activity.dashboard.migration,
                                                    )
                                                },
                                        ) {
                                            state.logged &&
                                                state.authGeneration == pageAuth &&
                                                api.nativeGateway.authenticationGeneration == gatewayAuth &&
                                                (dashboardAccount == null || activity.dashboard.account === dashboardAccount)
                                        }
                                    },
                                accountInfo = accountInfo ?: api.userId?.let { AuthAccountInfo(authenticated = true, subject = it) },
                                snapshotProfile = settingsProfile,
                                capabilitySnapshot = capabilitySnap,
                                onRefreshCapabilities = { selected, manual ->
                                    refreshCapabilities(
                                        targetProfile = selected,
                                        includeDetails = true,
                                        manual = manual,
                                    )
                                },
                                onSkillsChanged = { refreshCapabilities(it, includeDetails = true, skillsChanged = true) },
                                onSelectedProfileChange = { settingsSelectedProfile = it },
                                modelCatalog = settingsProfile?.let { sprint.modelCatalogFor(it, pageAuth) },
                                modelCatalogLoading = settingsProfile?.let { sprint.modelCatalogLoading[it] == true } == true,
                                modelCatalogError = settingsProfile?.let(sprint.modelCatalogErrors::get),
                                modelCatalogWatch =
                                    settingsProfile?.let {
                                        sprint.modelCatalogWatch(it, pageAuth, wave2.hermesFeatures(api), ::handle401)
                                    },
                                onReloadModelCatalog = { target ->
                                    sprint.loadModelCatalog(target, pageAuth, force = true, onUnauthorized = ::handle401)
                                },
                                initialExpandedSection = page.initialSection,
                                savedServers = settingsServerEntries,
                                serverNotice = serverNotice,
                                serverToLogin = page.serverToLogin,
                                onSelectSavedServer = ::selectSavedServer,
                                onRenameServer = { key, name ->
                                    val server = activity.dashboard.servers.firstOrNull { it.originKey == key }
                                    server != null && activity.dashboard.rename(server, name)
                                },
                                onOpenServers = { wave2.refreshStaleHealth(activity.dashboard.servers, pageAuth) },
                                onCheckServer = { key ->
                                    activity.dashboard.servers.firstOrNull { it.originKey == key }?.let {
                                        wave2.refreshServerHealth(listOf(it), pageAuth, force = true)
                                    }
                                },
                                onDiscoverLogin = { key ->
                                    activity.dashboard.servers.firstOrNull { it.originKey == key }?.let {
                                        wave2.probeAuthProviders(it, activity.dashboard, pageAuth)
                                    }
                                },
                                onSignOutSaved = { key ->
                                    activity.dashboard.servers.firstOrNull { it.originKey == key && it.originKey != activeOriginKey }?.let {
                                        activity.dashboard.signOutSaved(it)
                                        wave2.forgetServer(it.originKey)
                                        serverNotice = activity.dashboard.error
                                    }
                                },
                                onRetryDiscovery = { originKey ->
                                    activity.dashboard.servers.firstOrNull { it.originKey == originKey }?.let {
                                        wave2.probeAuthProviders(it, activity.dashboard, pageAuth, force = true)
                                    }
                                },
                                onAddServer = { newServer ->
                                    runCatching {
                                        if (newServer.isCleartextHttp) {
                                            activity.dashboard.confirmPrivateServer(newServer)
                                        } else {
                                            activity.dashboard.addServer(newServer)
                                        }
                                    }.fold({ Result.success(Unit) }, { Result.failure(ApiException("无法保存服务器。请重试。")) })
                                },
                                onRemoveServer = { originKey ->
                                    val target = activity.dashboard.servers.firstOrNull { it.originKey == originKey }
                                    if (target != null) {
                                        activity.dashboard.remove(target)
                                        wave2.forgetServer(target.originKey)
                                        serverNotice = activity.dashboard.error
                                    }
                                },
                                onStartNousLogin = { originKey ->
                                    val target =
                                        activity.dashboard.servers.firstOrNull { it.originKey == originKey }
                                            ?: return@ProfileSettingsScreen Result.failure(ApiException("未找到该服务器"))
                                    val err = activity.dashboard.signInSecondaryWithNous(target, activity.loginTabs)
                                    if (err == null) {
                                        wave2.forgetServer(target.originKey)
                                        wave2.refreshServerHealth(listOf(target), pageAuth, force = true)
                                        Result.success(Unit)
                                    } else {
                                        Result.failure(ApiException(err))
                                    }
                                },
                                onPasswordLogin = { originKey, provider, username, password ->
                                    val target =
                                        activity.dashboard.servers.firstOrNull { it.originKey == originKey }
                                    if (target == null) {
                                        password.fill('\u0000')
                                        Result.failure(ApiException("未找到该服务器"))
                                    } else {
                                        val err =
                                            activity.dashboard.signInSecondaryWithPassword(target, provider, username, password)
                                        if (err == null) {
                                            wave2.forgetServer(target.originKey)
                                            wave2.refreshServerHealth(listOf(target), pageAuth, force = true)
                                            Result.success(Unit)
                                        } else {
                                            Result.failure(ApiException(err))
                                        }
                                    }
                                },
                                cloudMachines = wave2.cloudSnapshot,
                                cloudDiscoveryChecked = wave2.cloudDiscoveryChecked,
                                onOpenCloudMachines =
                                    if (api.phone != null) {
                                        null
                                    } else {
                                        { wave2.refreshCloudMachines(refresh = false, authGen = pageAuth, onUnauthorized = ::handle401) }
                                    },
                                onRefreshCloudMachines = {
                                    wave2.refreshCloudMachines(refresh = true, authGen = pageAuth, onUnauthorized = ::handle401)
                                },
                                onAddCloudMachineServer = { cloudServer ->
                                    activity.dashboard.addServer(cloudServer)
                                    wave2.refreshServerHealth(listOf(cloudServer), pageAuth, force = true)
                                },
                                voiceOwner = accountKey,
                                serverTtsSupported = ListeningServerTtsBridge.serverTtsSupportedState,
                                onOpenListeningQueue = { ListeningQueue.openPanel = true },
                                listeningQueueCount = ListeningQueue.items.size,
                                onStartMultiSelectDelete = {
                                    navigation.fromSettings(settingsProfile, selecting = true)
                                    workspace = null
                                },
                                cleanupTarget = wave2.cleanupTarget(settingsProfile ?: primaryBot, pageAuth),
                                onCountEmptySessions = { wave2.countEmptySessions(it, ::handle401) },
                                onDeleteEmptySessions = { target, confirmed ->
                                    wave2.deleteEmptySessions(target, confirmed, ::handle401).also {
                                        if (it.isSuccess || (it.exceptionOrNull() as? ApiException)?.maybeAccepted == true) {
                                            directoryPolling.changed()
                                        }
                                    }
                                },
                            )
                        }
                        is HermesWorkspace.Library -> {
                            if (page.requestedOwner?.let { it.profile != page.profile || !taskAccess.retains(it) } == true ||
                                page.requestedArtifact?.let {
                                    it.id != page.artifactId || it.profile != page.profile || !accountLibrary.canRead(it)
                                } == true
                            ) {
                                ProfileSettingsLayout("无法继续", onBack = navigation::closeWorkspace) {
                                    SettingsNoticeCard("成果或访问权限已变化。请重新选择。")
                                }
                                return@WorkspaceLayer
                            }
                            LaunchedEffect(page) { wave2.refreshLibraryArtifacts() }
                            RefreshableContent(
                                refreshing = state.directory.manualRefreshing,
                                onRefresh = {
                                    wave2.refreshLibraryArtifacts()
                                    directoryPolling.pull()
                                },
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                homeState.SaveableStateProvider("library:${page.profile}:${page.artifactId}") {
                                    LibraryArtifactsScreen(
                                        artifacts = accountLibrary.visible,
                                        actions = libraryActions,
                                        initialArtifactId = page.artifactId,
                                        isSplitPane = false,
                                        onBack = navigation::closeWorkspace,
                                    )
                                }
                            }
                        }
                        is HermesWorkspace.Schedule ->
                            key(page.sourceProfile, page.blueprint, page.requestedOwner) {
                                val profile = page.sourceProfile
                                if (page.requestedOwner?.let { it.profile != profile || !taskAccess.retains(it) } == true) {
                                    ProfileSettingsLayout("定时任务", onBack = navigation::closeWorkspace) {
                                        SettingsNoticeCard(CHANGED_ROUTE_OWNER, tone = HermesBadgeTone.Neutral)
                                    }
                                } else if (profile == null) {
                                    ProfileSettingsLayout("定时任务", onBack = navigation::closeWorkspace) {
                                        SettingsNoticeCard(text = "请先选择可访问的 Bot，再打开定时任务。", tone = HermesBadgeTone.Neutral)
                                    }
                                } else {
                                    val authorizedBots =
                                        verifiedRoutes.map { prof ->
                                            val label = profiles.summaries[prof]?.label?.takeIf(String::isNotBlank) ?: prof
                                            prof to label
                                        }
                                    val hostedGroupTargets =
                                        groups.rooms
                                            .filter { it.created && canDisplayProfile(it.profile) && groups.canReadRoom(it) }
                                            .map { room ->
                                                CronRoomDeliveryOption(
                                                    roomId = room.id,
                                                    hostProfile = room.profile,
                                                    roomName = room.name,
                                                )
                                            }
                                    val authorizedRoomWires = hostedGroupTargets.mapTo(mutableSetOf()) { it.wireTarget }
                                    val client =
                                        remember(api, verifiedRoutes, profile, authorizedRoomWires) {
                                            api.scheduledTasks(
                                                profile = profile,
                                                grant = { profiles.profileGrant(profile) },
                                                authorizedRoomDeliveries = { authorizedRoomWires },
                                            )
                                        }
                                    val scheduleCache = workspaces.forProfile(profile)
                                    ScheduledTasksScreen(
                                        client,
                                        navigation::closeWorkspace,
                                        { handle401(pageAuth) },
                                        scheduleNavigation = scheduleNavigation,
                                        cache = scheduleCache,
                                        drafts = scheduledDrafts,
                                        initialPrompt = page.prompt,
                                        executionBot = profile,
                                        initialTaskId = page.taskId,
                                        initialBlueprint = page.blueprint,
                                        blueprintAllowed = { page.requestedOwner?.let { taskAccess.retains(it) } != false },
                                        inWorkbench = false,
                                        onInquiry = { openScheduledInquiry(it, pageAuth, profile) },
                                        cacheForProfile = workspaces::forProfile,
                                        avatars = profiles.avatars,
                                        authorizedBots = authorizedBots,
                                        onLoadMultiBotJobs =
                                            if (authorizedBots.size >= 2) {
                                                { force, publish ->
                                                    try {
                                                        val overview =
                                                            loadMultiBotCronOverview(
                                                                origin = api.origin,
                                                                client = api.authenticatedHttpClient,
                                                                authorizedBots = authorizedBots.filterNot { it.first == profile },
                                                                cacheForProfile = workspaces::forProfile,
                                                                force = force,
                                                                onAvailable = publish,
                                                            )
                                                        Result.success(overview)
                                                    } catch (cancelled: CancellationException) {
                                                        throw cancelled
                                                    } catch (error: ApiException) {
                                                        Result.failure(error)
                                                    } catch (error: Exception) {
                                                        Result.failure(error)
                                                    }
                                                }
                                            } else {
                                                null
                                            },
                                        clientForProfile = { owner ->
                                            api.scheduledTasks(
                                                profile = owner,
                                                grant = { profiles.profileGrant(owner) },
                                                authorizedRoomDeliveries = { if (owner == profile) authorizedRoomWires else emptySet() },
                                            )
                                        },
                                        hostedGroupTargets = hostedGroupTargets,
                                        onLoadCatalog = { owner ->
                                            sprint.loadModelCatalog(owner, pageAuth, force = true, onUnauthorized = ::handle401)
                                        },
                                        catalogForProfile = { owner -> sprint.modelCatalogFor(owner) },
                                    )
                                }
                            }
                        is HermesWorkspace.Plans ->
                            ParallelWorkspace(
                                route = page.route,
                                api = api,
                                prefs = branchPrefs(page.profile),
                                gateway = api.nativeGateway.forSession(page.profile),
                                onDismiss = { workspace = null },
                                onOpenSession = { openWorkspaceSession(it, profile = page.profile) },
                                onSubmit = submit@{ id, text, key ->
                                    if (!state.logged ||
                                        state.authGeneration != pageAuth ||
                                        id.isBlank() ||
                                        id.sessionProfile() != null ||
                                        !canChat(page.profile) ||
                                        sprint.isPhysicalSessionDenied(page.profile, id)
                                    ) {
                                        return@submit false
                                    }
                                    val hasParallelReceipt =
                                        withContext(Dispatchers.IO) {
                                            ParallelStore(branchPrefs(page.profile)).list().any { plan ->
                                                plan.lanes.any { it.child == id && it.submissionId == key }
                                            }
                                        }
                                    if (!state.logged ||
                                        state.authGeneration != pageAuth ||
                                        !canChat(page.profile) ||
                                        sprint.isPhysicalSessionDenied(page.profile, id)
                                    ) {
                                        return@submit false
                                    }
                                    val index = directoryRouter.identityIndex()
                                    val qualified = profileSessionKey(page.profile, id)
                                    val canonical = index.canonicalKey(page.profile, id) ?: return@submit false
                                    val allMatches = index.entriesMatching(qualified)
                                    if (allMatches.size > 1) return@submit false
                                    val isCanonical = !canonical.startsWith("raw:")
                                    val existingMatches =
                                        state.sessions.values.filter {
                                            !it.placeholderSid &&
                                                it.hostedRoomKey == null &&
                                                it.botProfile == page.profile &&
                                                (
                                                    it.sessionId == id ||
                                                        (
                                                            !index.crossesForkBoundary(it) &&
                                                                (
                                                                    it.storedSessionId == id ||
                                                                        (isCanonical && index.canonicalKey(it) == canonical)
                                                                )
                                                        )
                                                )
                                        }
                                    if (existingMatches.size > 1) return@submit false
                                    val existing = existingMatches.singleOrNull()
                                    val dirEntry =
                                        allMatches.singleOrNull()
                                            ?: existing?.let(index::findDirectoryEntry)
                                            ?: index.findDirectoryEntry(page.profile, id)
                                    if (dirEntry?.archived == true || index.isArchivedKey(qualified)) {
                                        existing?.let { it.writePolicy = directoryRouter.resolveWritePolicy(it, index) }
                                        return@submit false
                                    }
                                    var createdFresh = false
                                    var boundLinearStored: String? = null
                                    val target =
                                        if (existing != null) {
                                            if (index.crossesForkBoundary(existing)) {
                                                quarantineForkSession(existing)
                                                return@submit false
                                            }
                                            if (index.isArchived(existing)) {
                                                existing.writePolicy = directoryRouter.resolveWritePolicy(existing, index)
                                                return@submit false
                                            }
                                            dirEntry?.let { existing.applyMergedDirectorySource(it) }
                                            existing.writePolicy = directoryRouter.resolveWritePolicy(existing, index)
                                            if (!existing.writePolicy.canWrite) return@submit false
                                            existing
                                        } else {
                                            val canCreateLocal =
                                                allMatches.isEmpty() &&
                                                    canonical.startsWith("raw:") &&
                                                    profiles.directoryVerified &&
                                                    state.directory.hasResult &&
                                                    page.profile !in state.directory.failedProfiles &&
                                                    hasParallelReceipt
                                            val knownDirect = dirEntry != null && isVerifiedDirectSource(dirEntry.source)
                                            if (!canCreateLocal && !knownDirect) return@submit false
                                            val priorKeys = state.sessions.keys.toSet()
                                            val created =
                                                state.trackSession(
                                                    id,
                                                    page.profile,
                                                    fromNativeCreate = canCreateLocal,
                                                    exactSlotOnly = true,
                                                )
                                            createdFresh = created.key !in priorKeys
                                            dirEntry?.let { created.applyMergedDirectorySource(it) }
                                            created.writePolicy = directoryRouter.resolveWritePolicy(created, index)
                                            if (index.crossesForkBoundary(created) ||
                                                index.isArchived(created) ||
                                                !created.writePolicy.canWrite
                                            ) {
                                                if (createdFresh) {
                                                    state.discardUnusedFreshSession(created, id, page.profile)
                                                }
                                                return@submit false
                                            }
                                            val resolvedStored =
                                                dirEntry
                                                    ?.storedSessionId
                                                    ?.rawSessionId()
                                                    ?.takeIf { it.isNotBlank() && it != id }
                                            if (resolvedStored != null &&
                                                state.sessions.values.any {
                                                    it !== created &&
                                                        !it.placeholderSid &&
                                                        it.hostedRoomKey == null &&
                                                        it.botProfile == page.profile &&
                                                        (
                                                            it.sessionId == resolvedStored ||
                                                                it.storedSessionId == resolvedStored ||
                                                                it.confirmedRealSid == resolvedStored
                                                        )
                                                }
                                            ) {
                                                if (createdFresh) state.discardUnusedFreshSession(created, id, page.profile)
                                                return@submit false
                                            }
                                            if (resolvedStored != null && created.storedSessionId == null) {
                                                created.storedSessionId = resolvedStored
                                                created.writePolicy = directoryRouter.resolveWritePolicy(created, index)
                                                if (index.crossesForkBoundary(created) ||
                                                    index.isArchived(created) ||
                                                    !created.writePolicy.canWrite
                                                ) {
                                                    if (createdFresh) {
                                                        state.discardUnusedFreshSession(
                                                            created,
                                                            id,
                                                            page.profile,
                                                            expectedStoredId = resolvedStored,
                                                        )
                                                    }
                                                    return@submit false
                                                }
                                                boundLinearStored = resolvedStored
                                            }
                                            created
                                        }
                                    if (target.live?.createKey == key || (target.nativePending != null && target.lastCreateKey == key)) {
                                        true
                                    } else {
                                        val started = startNative(target, text, key, attachments = emptyList(), consumeDraft = false)
                                        if (!started && createdFresh) {
                                            state.discardUnusedFreshSession(
                                                target,
                                                id,
                                                page.profile,
                                                expectedStoredId = boundLinearStored,
                                            )
                                        }
                                        started
                                    }
                                },
                                onUnauthorized = { handle401(pageAuth) },
                                onOpenSource = { id, row -> openWorkspaceSession(id, row, page.profile) },
                                onReturnToSource = { id, draft ->
                                    pageAuth == state.authGeneration && openWorkspaceSession(id, profile = page.profile, draft = draft)
                                },
                                workScope = state.appScope,
                                cache = workspaces.forProfile(page.profile),
                                localHistory = { id -> localSearch.historyPreview(profileSessionKey(page.profile, id)) },
                            )
                    }
                }
            }
        }
        val pageDraft = activity.assistDraft
        val forwarded = pendingLibraryDraft
        val selectedTransfer = forwarded?.takeIf { pageDraft == null && !minimal && it.available(libraryActions) }
        if (forwarded != null && selectedTransfer == null) {
            LaunchedEffect(forwarded) {
                if (pendingLibraryDraft === forwarded) pendingLibraryDraft = null
            }
        }
        if (selectedTransfer != null ||
            pageDraft != null ||
            (sharedContent != null && (sharedContent.batches.isNotEmpty() || sharedContent.notice != null))
        ) {
            val page =
                remember(pageDraft) {
                    pageDraft?.let { draft ->
                        MobilePageDestination(draft) {
                            if (activity.assistDraft === draft) activity.assistDraft = null
                        }
                    }
                }
            val shareAuth = state.authGeneration

            fun allowedRecipient(profile: String?) =
                profile != null &&
                    taskAccess.owner(profile) != null &&
                    (dashboardAccount == null || activity.dashboard.account === dashboardAccount)

            fun shareDirectory() = ShareDirectorySnapshot(state, sprint.archivedEntries.values.flatten())

            fun stillOpen(target: SessionState): Boolean = shareDirectory().isOpen(target)

            fun canShareWithEditor(
                target: SessionState,
                directory: ShareDirectorySnapshot,
            ): Boolean {
                if (!state.logged || state.authGeneration != shareAuth || !allowedRecipient(target.botProfile)) return false
                if (!canEditTarget(target) ||
                    isSessionDenied(target) ||
                    directory.index.crossesForkBoundary(target) ||
                    target.stale ||
                    target.placeholderSid ||
                    target.preparingPhonePrompt ||
                    target.workflow.writing ||
                    target.replacement.writing ||
                    target.sideImageDispatch != null ||
                    target.rewrite != null ||
                    target.queue.steering?.keptDraft == true
                ) {
                    return false
                }
                val room = roomSlot(target)?.let(groups::roomForDraft)
                if (room != null) return page == null && !minimal && groups.canReadRoom(room)
                if (target.hostedRoomKey != null || isExternalChannelSource(target.sourceChannel)) return false
                if (target.sessionId != null && !canListSessions(target.botProfile)) return false
                return directory.isOpen(target)
            }

            fun canShareInto(target: SessionState): Boolean = canShareWithEditor(target, shareDirectory())

            fun canShareEntry(
                entry: DirectorySession,
                current: ShareDirectorySnapshot,
            ): Boolean {
                val owner = entry.sessionId.sessionProfile()
                return state.logged &&
                    state.authGeneration == shareAuth &&
                    allowedRecipient(owner) &&
                    canListSessions(owner) &&
                    current.isOpen(entry) &&
                    !entry.isExternalChannel &&
                    !entry.isUnknownSource &&
                    current.accessKeys(entry).none {
                        it.sessionProfile() != owner || sprint.isPhysicalSessionDenied(owner, it.rawSessionId())
                    }
            }

            fun placeIncoming(
                target: SessionState,
                batch: SharedContentBatch,
            ): Boolean {
                if (page == null) {
                    return sharedContent?.place(batch, state, target, attachmentIntake.remainingPhotoSlots(target), ::canShareInto) ==
                        true
                }
                if (activity.assistDraft !== pageDraft || batch !== page.batch || !canShareInto(target)) return false
                if (dashboardAccount != null &&
                    (activity.dashboard.account !== dashboardAccount || !PhoneAssist.policy(activity).canRead)
                ) {
                    page.dismiss()
                    state.hint = "已关闭页面读取"
                    return false
                }
                if (target !== state.composer && state.sessions[target.key] !== target && !state.savingPrivateDraft(target)) return false
                if (!page.place(target)) return false
                return true
            }

            fun place(
                target: SessionState,
                batch: SharedContentBatch,
                stillSelected: () -> Boolean = { true },
                open: () -> Unit,
            ) {
                if (!stillSelected() ||
                    !canShareInto(target) ||
                    !stillOpen(target) ||
                    !scheduleNavigation.canLeaveWorkspace() ||
                    !scheduleNavigation.canLeavePane()
                ) {
                    state.hint = "原目标已变化或暂时不可编辑。请重新选择。"
                    return
                }
                val request = selectedTransfer
                if (request == null) {
                    if (placeIncoming(target, batch)) open()
                    return
                }
                if (batch !== request.batch || pendingLibraryDraft !== request || request.busy) return
                val owner = attachmentIntake.dropOwner(target) ?: return
                scope.launch {
                    val saved =
                        request.place(libraryActions, target, attachmentStore, { attachmentIntake.remainingPhotoSlots(target) }) {
                            pendingLibraryDraft === request &&
                                activity.assistDraft == null &&
                                attachmentIntake.owns(owner) &&
                                stillOpen(target) &&
                                canShareInto(target) &&
                                stillSelected()
                        }
                    if (saved) {
                        pendingLibraryDraft = null
                        open()
                    }
                }
            }

            fun placePrivate(
                target: SessionState,
                batch: SharedContentBatch,
            ) {
                place(target, batch) {
                    revealDestinationChat()
                    switchTo(target.key)
                }
            }

            fun placeNew(
                recipient: PrivateDraftRecipient,
                batch: SharedContentBatch,
            ) {
                val profile = recipient.owner.profile
                val slot = recipient.binding.slot
                val original = state.composer

                fun permitted() =
                    state.composer === original &&
                        privateDraftRecipient(profile) == recipient &&
                        state.authGeneration == shareAuth &&
                        allowedRecipient(profile)
                if (!permitted() || !scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) return
                val target = state.privateCandidate(profile, slot) ?: return
                if (!canShareInto(target)) return

                fun finish() {
                    botPreferences.select(profile)
                    nextProfile = profile
                    state.nextBot = profile
                    state.openComposer()
                    persist()
                    wave2.closeSplit()
                    revealDestinationChat()
                }
                val request = selectedTransfer
                if (request == null) {
                    if (state.preparePrivateDraft(profile, slot, target) { permitted() && placeIncoming(it, batch) } != null) finish()
                    return
                }
                if (batch !== request.batch || pendingLibraryDraft !== request || request.busy) return
                val editor = PasteTarget(target)
                scope.launch {
                    val saved =
                        request.place(libraryActions, target, attachmentStore, { attachmentIntake.remainingPhotoSlots(target) }) {
                            pendingLibraryDraft === request &&
                                activity.assistDraft == null &&
                                permitted() &&
                                canShareInto(target) &&
                                editor.current(target)
                        }
                    if (saved) {
                        pendingLibraryDraft = null
                        if (permitted() && state.preparePrivateDraft(profile, slot, target) { true } != null) finish()
                    }
                }
            }
            SharedContentDestination(
                sharedContent,
                page,
                state,
                attachmentStore,
                library = selectedTransfer,
                showFirstQuestion = showQuestionPicker(),
                postponeFirstQuestion = { chooseQuestion = false },
                cancelLibrary = { if (pendingLibraryDraft === selectedTransfer) pendingLibraryDraft = null },
                rooms = if (minimal || page != null) emptyList() else groups.rooms.filter(groups::canReadRoom),
                currentRoom = currentRoom,
                canEdit = ::canShareWithEditor,
                canUseEntry = ::canShareEntry,
                currentDirectory = ::shareDirectory,
                canDisplayProfile = ::allowedRecipient,
                newDrafts =
                    (listOfNotNull(nextRoute()) + profiles.directory?.profiles.orEmpty())
                        .distinct()
                        .filter(::allowedRecipient)
                        .mapNotNull(::privateDraftRecipient),
                access = taskAccess,
                intake = attachmentIntake,
                groupScope = groups::attachmentScope,
                server =
                    if (firstQuestion != null &&
                        page == null &&
                        selectedTransfer == null &&
                        sharedContent?.batches?.all { it.isFirstQuestion } == true
                    ) {
                        questionServer
                    } else {
                        api.origin
                            .toString()
                            .removeSuffix("/")
                            .takeIf { activity.dashboard.servers.size > 1 }
                    },
                onNew = ::placeNew,
                onLocal = ::placePrivate,
                onRemote = { entry, batch ->
                    val directory = shareDirectory()
                    if (entry in state.directory.sessions() && canShareEntry(entry, directory)) {
                        val index = directory.index
                        val canonical = index.canonicalKey(entry)
                        val routed = index.normalizedForRouting(entry)
                        val target = directorySession(routed)
                        place(target, batch, {
                            val latest = shareDirectory()
                            entry in state.directory.sessions() &&
                                canShareEntry(entry, latest) &&
                                target.botProfile == entry.sessionId.sessionProfile() &&
                                latest.matches(entry, canonical, target, routed)
                        }) {
                            revealDestinationChat()
                            selectDirectorySession(routed)
                        }
                    }
                },
                onGroup = { group, batch ->
                    if (page == null &&
                        !minimal &&
                        groups.rooms.any { it === group } &&
                        groups.canReadRoom(group) &&
                        allowedRecipient(group.profile)
                    ) {
                        val target = draftForGroup(group)
                        val check = groups.captureRoomRead(group)
                        place(target, batch, {
                            groups.rooms.any { it === group } &&
                                check() &&
                                target.hostedRoomKey == group.key &&
                                target.botProfile == group.profile
                        }) {
                            revealDestinationChat()
                            state.currentKey = target.key
                            persist()
                        }
                    }
                },
            )
        }

        fun placePrivateDraft(
            recipient: PrivateDraftRecipient,
            text: String,
            files: List<ComposerAttachment>,
        ): Boolean {
            val profile = recipient.owner.profile
            if (privateDraftRecipient(profile) != recipient ||
                !scheduleNavigation.canLeaveWorkspace() ||
                !scheduleNavigation.canLeavePane()
            ) {
                return false
            }
            val saved =
                state.preparePrivateDraft(profile, recipient.binding.slot) { draft ->
                    canEditTarget(draft) && draft.addPreparedDraft(text, files, attachmentIntake.remainingPhotoSlots(draft))
                } ?: return false
            if (state.composer !== saved) return false
            botPreferences.select(profile)
            nextProfile = profile
            state.nextBot = profile
            state.openComposer()
            persist()
            wave2.closeSplit()
            revealDestinationChat()
            return true
        }

        fun templateSource(template: TaskTemplate): DeliveryPermission? {
            if (!taskAccess.active || template.sourceUnavailable) return null
            val profile =
                template.profile
                    ?: return if (template.room == null && template.session == null) ({ taskAccess.active }) else null
            val owner = taskAccess.owner(profile) ?: return null
            val sid = template.session
            if (sid?.sessionProfile()?.let { it != profile } == true || !taskAccess.retains(owner, sid?.rawSessionId())) return null
            val room =
                template.room?.let { id ->
                    groups.rooms.singleOrNull { it.profile == profile && it.key == id && groups.canReadRoom(it) } ?: return null
                }
            val checkRoom = room?.let(groups::captureRoomRead)
            val checkSession = sid?.let { sprint.captureDeliveryAccess(profile, it.rawSessionId()) }
            return { taskAccess.retains(owner) && checkSession?.invoke() != false && checkRoom?.invoke() != false }
        }

        fun openPaletteRecord(
            proof: PaletteProof,
            owner: TaskOwner,
        ): String? {
            val changed = "内容或权限已变化。请重新搜索。"
            val profile = owner.profile
            if (!taskAccess.retains(owner) || proof.permission?.invoke() == false || minimal || !canListSessions(profile)) return changed
            if (!scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) return "请先完成当前修改。"
            when (proof) {
                is PaletteProof.Message -> {
                    val stale = "消息已变化。请重新搜索。"
                    if (proof.history.location.owner != owner) return stale
                    val target = proof.history.resolve(taskAccess) ?: return stale
                    val location = target.locateHistoryMessage(proof.row) ?: return stale
                    if (!openLocalEntryAt(ConversationReads.Entry(target, localSnapshot(target)), location)) return stale
                    paletteConversation = target
                }
                is PaletteProof.Session -> {
                    val row = proof.entry
                    if (row != null &&
                        (
                            row.sessionId.sessionProfile() != profile ||
                                state.directory.sessions().singleOrNull { it.sessionId == row.sessionId } != row ||
                                row.allKnownKeys().any { sprint.isPhysicalSessionDenied(profile, it.rawSessionId()) }
                        )
                    ) {
                        return changed
                    }
                    val local = proof.history?.resolve(taskAccess)
                    if (proof.history != null && (local == null || proof.history.location.owner != owner)) return changed
                    if (row == null) {
                        if (local == null || !openLocalEntry(ConversationReads.Entry(local, localSnapshot(local)))) return changed
                    } else {
                        val raw = row.sessionId.rawSessionId()
                        if (raw.isBlank() ||
                            raw.sessionProfile() != null ||
                            !taskAccess.retains(owner, raw) ||
                            directoryRouter.identityIndex().findLocalSession(row, state.sessions.values) !== local
                        ) {
                            return changed
                        }
                        val opened =
                            openWorkspaceSession(raw, profile = profile, sourceHint = row.source) { target, current ->
                                current == row &&
                                    target.botProfile == profile &&
                                    !isSessionDenied(target) &&
                                    !target.stale &&
                                    (local == null || local === target) &&
                                    taskAccess.retains(owner, raw)
                            }
                        if (!opened) return changed
                    }
                    paletteConversation = state.current
                }
                is PaletteProof.Group -> {
                    val room = proof.room
                    if (room.profile != profile ||
                        groups.rooms.singleOrNull { it.key == room.key } !== room ||
                        !groups.canReadRoom(room)
                    ) {
                        return changed
                    }
                    openGroup(room)
                    revealDestinationChat()
                    paletteConversation = state.current
                }
                is PaletteProof.Project -> {
                    val catalog = paletteCatalog ?: return changed
                    val project = proof.listing.project
                    if (project.profile != profile ||
                        profile !in catalog.visible ||
                        owner.grant != catalog.grants[profile] ||
                        catalog.entries.singleOrNull { it.project.id == project.id && it.project.profile == profile } !== proof.listing
                    ) {
                        return changed
                    }
                    requestedProject = DirectedProject(owner, proof.listing)
                    navigation.openProjects()
                }
                is PaletteProof.Artifact -> {
                    val item = proof.item
                    if (item.profile != profile || !accountLibrary.canRead(item)) return changed
                    navigation.showDetail(HermesWorkspace.Library(profile, item.id, owner, item))
                }
                is PaletteProof.Tracked -> {
                    val item = proof.item
                    if (item.profile != profile ||
                        item.serverOrigin.trimEnd('/') != owner.server.trimEnd('/') ||
                        !taskAccess.retains(owner, item.sessionId.rawSessionId()) ||
                        !parity.artifactTracker.current(item, owner) ||
                        !parity.openForBot(ParityRoute.WorkspaceFiles(), owner, RouteFocus.File(item, !proof.openFile))
                    ) {
                        return changed
                    }
                }
                is PaletteProof.Schedule -> {
                    val cache = workspaces.forProfile(profile)
                    val id = proof.task.id
                    if (cache.cannotReadJob(id) || cache.cachedJobs()?.singleOrNull { it.id == id } != proof.task) return changed
                    navigation.showDetail(HermesWorkspace.Schedule(sourceProfile = profile, taskId = id, requestedOwner = owner))
                }
            }
            return null
        }

        if (updatePanelOpen) {
            AndroidUpdates.get(ctx)?.let { updates -> AppUpdateSheet(updates) { updatePanelOpen = false } }
                ?: LaunchedEffect(Unit) { updatePanelOpen = false }
        }
        val parityBot = state.current.botProfile?.takeIf(::canDisplayProfile) ?: primaryBot ?: "default"
        val parityBotLabel = profiles.summaries[parityBot]?.label?.takeIf(String::isNotBlank) ?: parityBot
        val parityAuthBots =
            verifiedRoutes.map { prof ->
                val label = profiles.summaries[prof]?.label?.takeIf(String::isNotBlank) ?: prof
                prof to label
            }
        val parityWorkgroups =
            groups.rooms.filter { canDisplayProfile(it.profile) && groups.canReadRoom(it) }
        val parityCurrentModel =
            sprint.sessionParameters[state.current.key]?.model?.ifBlank { null }
                ?: sprint.modelCatalogFor(parityBot)?.currentModel?.ifBlank { null }
        val phoneLock = remember(ctx) { AndroidPhoneLock(ctx) }
        val latestAccount by rememberUpdatedState(dashboardAccount)
        val latestSessionId by rememberUpdatedState(state.current.sessionId)
        val latestTaskId by
            rememberUpdatedState(
                state.current.live
                    ?.startedAt
                    ?.toString(),
            )
        val hostLifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(ctx, api, parity.mobileGrantStore, parity.mobileCoordinator) {
            val binding =
                PhonePermissions.bindSubjectPolicy(
                    store = parity.mobileGrantStore,
                    coordinator = parity.mobileCoordinator,
                    subjectForFolder = { folder ->
                        val account = latestAccount ?: return@bindSubjectPolicy null
                        if (folder.owner != account.storage.identity) return@bindSubjectPolicy null
                        resolveActiveMobileGrantSubject(ctx, api, account, folder.profile)
                            ?: MobileGrantSubject(
                                serverOrigin = api.origin.toString().trimEnd('/'),
                                accountIdentity = folder.owner,
                                deviceId = folder.deviceId,
                                botProfile = folder.profile,
                            )
                    },
                    inForeground = { hostLifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) },
                    screenUnlocked = { phoneLock.unlocked() },
                    taskId = { latestTaskId },
                    sessionId = { latestSessionId },
                    allowPersistentPrompt = { folder ->
                        val account = latestAccount ?: return@bindSubjectPolicy false
                        folder.owner == account.storage.identity &&
                            resolveActiveMobileGrantSubject(ctx, api, account, folder.profile) != null
                    },
                )
            onDispose { binding.close() }
        }
        val assistService = PhoneAssistService.active
        val assistRegRevision by MobileRegistration.revision.collectAsState()
        LaunchedEffect(assistRegRevision, dashboardAccount, parityBot) {
            val account = dashboardAccount ?: return@LaunchedEffect
            val reg = runCatching { MobileRegistration(ctx, account.storage, parityBot, previous = false) }.getOrNull()
            if (reg != null && (reg.withdrawn || reg.retired)) {
                val folder = runCatching { PhoneFolders(ctx).folder(account.storage.identity, parityBot) }.getOrNull()
                if (folder != null) {
                    val legacySubject =
                        MobileGrantSubject(
                            serverOrigin = api.origin.toString().trimEnd('/'),
                            accountIdentity = folder.owner,
                            deviceId = folder.deviceId,
                            botProfile = folder.profile,
                        )
                    parity.mobileCoordinator.revokeSubject(legacySubject)
                }
            }
        }
        val grantRevisionFlow = remember(parity.mobileGrantStore) { MutableStateFlow(0L) }
        val grantStoreRevision by grantRevisionFlow.collectAsState()
        DisposableEffect(parity.mobileGrantStore) {
            val handle = parity.mobileGrantStore.addListener { grantRevisionFlow.update { it + 1L } }
            onDispose {
                handle.close()
                PhoneAssistService.clearAutonomousGuideGrant()
            }
        }
        val stoppedRevision = PhoneAssistService.stoppedAutonomousRevision
        LaunchedEffect(
            assistService,
            dashboardAccount,
            api.origin,
            parityBot,
            parityBotLabel,
            state.logged,
            state.authGeneration,
            api.nativeGateway.authenticationGeneration,
            assistRegRevision,
            grantStoreRevision,
            stoppedRevision,
            latestTaskId,
            latestSessionId,
        ) {
            PhoneAssistService.initStoppedAutonomousStore(ctx)
            val account = dashboardAccount
            if (!state.logged || account == null) {
                PhoneAssistService.clearAutonomousGuideGrant()
                return@LaunchedEffect
            }
            val subjects = resolveAllScreenControlGrantSubjects(ctx, api, account, parityBot)
            val primarySubject =
                if (subjects.isNotEmpty()) {
                    resolveScreenControlGrantSubject(ctx, api, account, parityBot) ?: subjects.firstOrNull()
                } else {
                    null
                }
            val reconciled =
                if (primarySubject != null) {
                    reconcileScreenControlGrants(
                        store = parity.mobileGrantStore,
                        coordinator = parity.mobileCoordinator,
                        primarySubject = primarySubject,
                        allSubjects = (subjects + primarySubject).distinctBy { it.storageKey() },
                        activeTaskId = latestTaskId,
                        activeSessionId = latestSessionId,
                        stoppedKeyCheck = { grant, guide ->
                            isScreenControlGrantStopped(account.storage.identity, parityBot, grant, guide)
                        },
                        onPreserveStopped = { _, _, newGrant, newGuide ->
                            markScreenControlGrantStopped(account.storage.identity, parityBot, newGrant, newGuide)
                        },
                    )
                } else {
                    null
                }
            if (assistService == null) {
                PhoneAssistService.clearAutonomousGuideGrant()
                return@LaunchedEffect
            }
            val source = GuideSource(account, parityBot, parityBotLabel)
            val syncedPair =
                resolveAutonomousSyncedGrant(
                    reconciled = reconciled,
                    stoppedKeyCheck = { grant, guide ->
                        isScreenControlGrantStopped(account.storage.identity, parityBot, grant, guide)
                    },
                )
            val syncedRecord = syncedPair?.first
            val syncedGrant = syncedPair?.second
            PhoneAssistService.syncAutonomousGuideGrant(
                source = source,
                grant = syncedGrant,
                grantId = syncedRecord?.grantId,
                expiresAtWallMs = syncedRecord?.expiresAtWallMs,
                grantCreatedAtWallMs = syncedRecord?.createdAtWallMs,
            )
        }
        val localAgentProgressRuns by
            remember(state, taskAccess, sprint, profiles, verifiedRoutes, accountKey, api.origin) {
                derivedStateOf(structuralEqualityPolicy()) {
                    val botLabels =
                        verifiedRoutes.associateWith { prof ->
                            profiles.summaries[prof]?.label?.takeIf(String::isNotBlank) ?: prof
                        }
                    val allowedProfiles =
                        filterAuthorizedProgressProfiles(
                            profiles = verifiedRoutes,
                            isDirectoryDenied = { prof ->
                                !canDisplayBotProfile(
                                    prof,
                                    profiles.directory,
                                    profiles.directoryVerified,
                                    profiles.directoryDenied,
                                ) ||
                                    sprint.isDirectoryDenied(prof)
                            },
                        )
                    collectLocalAgentRunProgress(
                        sessions = (state.sessions.values + state.composer).distinctBy { it.key },
                        allowedProfiles = allowedProfiles,
                        activeServerOrigin = normalizeProgressOrigin(api.origin.toString()),
                        activeAccountId = accountKey,
                        botLabels = botLabels,
                        locateSession = taskAccess::locate,
                        isSessionDenied = ::isSessionDenied,
                    )
                }
            }
        ParityRootOverlaysHost(
            parity = parity,
            localAgentRuns = localAgentProgressRuns,
            suppressCommandPaletteOverlay = (navigation.page == HomePage.Chat && workspace == null),
            agentActions = agentActions,
            api = api,
            accountKey = accountKey,
            dashboardAccount = dashboardAccount,
            activeAccountIdentity = dashboardAccount?.storage?.identity ?: accountKey,
            activeProfile = parityBot,
            activeProfileLabel = parityBotLabel,
            authorizedBots = parityAuthBots,
            avatars = profiles.avatars,
            session = state.current,
            inputHistory = inputHistoryFor(state.current),
            addPreparedText = { target, text ->
                navigation.appendPreparedDraft(target, state.current, text, ::canEditTarget, ::revealDestinationChat)
            },
            profiles = profiles,
            templates = templates,
            templateRouting = TemplateRouting(::templateSource, ::privateDraftRecipient, ::placePrivateDraft),
            attachments = attachmentStore,
            sprint = sprint,
            wave2 = wave2,
            localeManager = activity.localeManager,
            themeLibrary = activity.themeLibrary,
            themePreferences = activity.themePreferences,
            directorySessions = state.directory.sessions(),
            batchAccess = batchAccess,
            commandCenterSnapshot = taskSnapshot,
            uiAuth = state.authGeneration,
            online = profiles.directoryVerified,
            workgroupRooms = parityWorkgroups,
            projects = paletteCatalog?.entries.orEmpty(),
            workspaces = workspaces,
            onRefreshPalette = { profile, includeProjects ->
                if (includeProjects) paletteCatalog?.refresh()
                refreshCapabilities(profile, includeDetails = true, manual = true, includeMemory = false)
            },
            onOpenManagementPage = { page, owner ->
                val model = page == "bot"
                workspace =
                    HermesWorkspace.Settings(
                        owner?.profile ?: parityBot,
                        openBot = model,
                        requestedOwner = owner,
                        requestedField = if (model) BotProfileField.Model else null,
                    )
                navigation.managementPage.value = page
            },
            onSearchHistory = { query ->
                val allowed =
                    taskAccess.active &&
                        !minimal &&
                        scheduleNavigation.canLeaveWorkspace() &&
                        scheduleNavigation.canLeavePane()
                if (allowed) {
                    if (navigation.page != HomePage.Search) historySearchOrigin = navigation.captureOrigin(state.current)
                    requestedHistorySearch = HistorySearchRequest(query, sessionQuery)
                    workspace = null
                    navigation.page = HomePage.Search
                    scope.launch { drawer.snapTo(DrawerValue.Closed) }
                }
                allowed
            },
            onOpenPaletteRecord = ::openPaletteRecord,
            onPaletteDraft = draft@{ actor, selectBot ->
                if (!taskAccess.retains(actor) || !scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) {
                    return@draft "目标已变化。请先完成当前操作。"
                }
                val profile = actor.profile
                val recipient = privateDraftRecipient(profile) ?: return@draft "请先处理该 Bot 的工作组草稿或检查权限。"
                if (selectBot) {
                    if (!canChat(profile)) return@draft "请先连接实例并刷新 Bot 列表。"
                    openBotDraft(profile, actor.login)
                } else {
                    val target =
                        state.preparePrivateDraft(profile, recipient.binding.slot) {
                            privateDraftRecipient(profile) == recipient
                        } ?: return@draft "无法打开原草稿。请重新选择。"
                    state.openComposer()
                    if (state.current !== target) return@draft CHANGED_ROUTE_OWNER
                    persist()
                    revealDestinationChat()
                }
                if (state.current === state.composer && state.current.botProfile == profile) null else CHANGED_ROUTE_OWNER
            },
            onInsertQuickCommand = quick@{ location, command ->
                val target = taskAccess.resolve(location) ?: return@quick "对话已变化。请重新选择。"
                val caps = parity.chatCommands
                val spec = caps?.let { typedSlashCommand(command.command, it) }
                if (!command.insertOnly ||
                    spec == null ||
                    spec.id != command.slashId ||
                    spec.issue != null ||
                    target !== state.current ||
                    !canEditTarget(target) ||
                    target.input.isNotEmpty() ||
                    target.draftAttachments.isNotEmpty() ||
                    target.rewrite != null ||
                    navigation.page != HomePage.Chat ||
                    !scheduleNavigation.canLeaveWorkspace() ||
                    !scheduleNavigation.canLeavePane()
                ) {
                    return@quick spec?.issueText ?: "请先处理当前草稿，再填入命令。"
                }
                if (!target.addPreparedDraft(spec.command, emptyList(), 0)) return@quick "未能保存草稿。请检查存储后重试。"
                revealDestinationChat()
                null
            },
            capabilitySnapshots = capabilitySnapshots,
            libraryArtifacts = accountLibrary.visible,
            currentModelLabel = parityCurrentModel,
            taskAccess = taskAccess,
            taskTools = subagentControlClient,
            onTaskAction = action@{ action ->
                val item = action.item
                val source = item.source
                val owner = source.owner ?: return@action
                val sid = source.sessionId
                if (!taskAccess.retains(owner, sid?.takeIf(String::isNotBlank)) ||
                    owner.profile != source.profile ||
                    source.location != null &&
                    taskAccess.resolve(source.location, true) == null
                ) {
                    return@action
                }
                when (action) {
                    is CommandCenterAction.OpenArtifacts -> reviewTask(item, showArtifacts = true)
                    is CommandCenterAction.ContinueTask, is CommandCenterAction.ModifyTask -> {
                        if (!scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) return@action
                        val sessionTarget = taskAccess.resolve(source.location, true)
                        val scheduled = source.schedule
                        val opened =
                            when {
                                source.result != null -> openResultDiscussion(source.result, resultAuth, source.result, resultEpoch, null)
                                sessionTarget != null ->
                                    openLocalEntry(
                                        ConversationReads.Entry(sessionTarget, localSnapshot(sessionTarget)),
                                    )
                                sid.isNullOrBlank() || source.location != null -> false
                                scheduled != null && (scheduled.running || !sprint.routinesInbox.canContinue(source.profile, sid)) -> false
                                else ->
                                    openWorkspaceSession(
                                        sid,
                                        profile = source.profile,
                                        sourceHint = if (scheduled == null) null else "cron",
                                        allowRoutineContinuation = scheduled != null,
                                    ) { exact, directory ->
                                        taskAccess.retains(owner, sid) &&
                                            exact.botProfile == source.profile &&
                                            !isSessionDenied(exact) &&
                                            !exact.previewUnavailable &&
                                            directory?.allKnownKeys()?.none { sprint.isPhysicalSessionDenied(source.profile, it) } != false
                                    }
                            }
                        if (opened) parity.activeRoute = null else state.hint = "未能打开原任务。请刷新后重试。"
                    }
                    else -> source.result?.let(::showResultDetails) ?: reviewTask(item)
                }
            },
            webDraft = webDraft,
            onUseExample = use@{ destination, text ->
                if (!state.logged || parity.activeRoute != ParityRoute.OnboardingReplay) {
                    return@use AppStringKey.GUIDE_SIGN_IN_CHANGED
                }
                val current = state.current
                val profile = current.botProfile ?: profiles.directory?.defaultProfile
                val grant = profile?.takeIf(profiles::canStartChat)?.let(profiles::avatarGrant)
                val editable = canEditTarget(current) && !crossesForkBoundary(current)
                destination.rejection(current, state.authGeneration, profile.orEmpty(), grant, editable)?.let { return@use it }
                if (!scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) {
                    return@use AppStringKey.GUIDE_PENDING_EDIT
                }
                if (!current.appendToDraft(text)) return@use AppStringKey.GUIDE_SAVE_DRAFT
                revealDestinationChat()
                null
            },
            onOpenSession = { prof, sid ->
                val owner = taskAccess.owner(prof)
                if (owner == null ||
                    !taskAccess.retains(owner, sid) ||
                    !openWorkspaceSession(id = sid, profile = prof) { target, _ ->
                        target.botProfile == prof && taskAccess.retains(owner, sid) && !isSessionDenied(target)
                    }
                ) {
                    state.hint = "无法打开原对话。请检查权限或刷新列表。"
                }
            },
            onStopTurn = stopTask@{ location ->
                val target = taskAccess.actionable(location)
                val turn = target?.live
                if (target == null || turn == null || !target.canRequestStop(turn)) {
                    return@stopTask TaskReceipt.Refused("任务已变化。请重新核对。")
                }
                val localOnly = target.stillBeforeSubmission(turn)
                stop(target, turn)
                val pending = target.feedback.pendingStop()
                when {
                    pending?.text == STOP_SENT -> TaskReceipt.Acknowledged(STOP_SENT)
                    pending != null -> TaskReceipt.Unconfirmed(pending.text)
                    localOnly && target.live !== turn && target.nativePending == null -> TaskReceipt.Completed("已取消本机发送。")
                    else -> TaskReceipt.Unconfirmed("尚未确认任务状态。请核对原会话。")
                }
            },
            timelineReading = timelineReading,
            onJumpToTimelineRow = ::revealQuestion,
            onSearchInConversation = { query ->
                if (query.isNotBlank() && timelineReading.current()) {
                    transcriptRequest = TranscriptRequest(TranscriptTool.Search, initialQuery = query)
                }
            },
            onExecuteBranchFromMessage = ::startFork,
            onPaste = { target -> attachmentIntake.pasteClipboard(ctx, target) },
            interjectionScreen = { request, dismiss ->
                TaskInterjectionHost(
                    request,
                    taskAccess,
                    state,
                    writable = { target ->
                        canChat(target.botProfile) &&
                            canEditTarget(target) &&
                            target.hasVerifiedWritableSource(
                                state.directory,
                                sprint.routinesSnapshots,
                                sprint.archivedEntries.values.flatten(),
                                state.knownForkLinks,
                            )
                    },
                    dismiss = dismiss,
                )
            },
            queueScreen = { dismiss ->
                QueueWorkspace(
                    api = api,
                    access = taskAccess,
                    session = state.current,
                    sprint = sprint,
                    prefs = prefs,
                    contract = chatContracts[parityBot],
                    onUnauthorized = ::handle401,
                    dismiss = dismiss,
                    onAction = { request ->
                        request.dispatch(state, taskAccess, sprint, ::commitTurn) { target, item, selected, onResult ->
                            startNative(
                                target,
                                item.text,
                                item.id,
                                fromQueue = true,
                                attachments = item.attachments,
                                singleEntry = selected,
                                onAdmissionOutcome = onResult,
                            )
                        }
                    },
                )
            },
            onRunScheduled = scheduled@{ ticket, task ->
                val scheduler = parity.errorRecoveryController.scheduler
                val target = taskAccess.actionable(ticket.target)
                val turn = target?.live
                if (target == null ||
                    turn == null ||
                    !ticket.sameOperation(task) ||
                    !scheduler.executing(task) ||
                    !ticket.eligible(taskAccess)
                ) {
                    return@scheduled Result.failure(ApiException("原任务已变化。请先核对记录。"))
                }
                val savedPrompt = target.nativePending
                val targetProfile = target.botProfile
                if (savedPrompt != null &&
                    !savedPrompt.hasSubmissionRisk &&
                    savedPrompt.phonePrompt.isNotBlank() &&
                    targetProfile != null &&
                    !botPreferences
                        .prompts(targetProfile)
                        .matchesPromptSnapshot(
                            savedPrompt.phonePrompt,
                            savedPrompt.phonePromptFingerprint,
                            savedPrompt.phonePromptFirst,
                        )
                ) {
                    return@scheduled Result.failure(
                        ApiException("手机附加说明或自定义块设置已变更，已取消旧预约并保留原稿。", httpCode = 403, maybeAccepted = false),
                    )
                }
                val receipt = kotlinx.coroutines.CompletableDeferred<Result<Unit>>()
                connectNative(
                    target,
                    turn,
                    retrySubmission = false,
                    onAdmissionOutcome = { receipt.complete(it) },
                    expectedSessionEpoch = ticket.target.sessionEpoch,
                    retryTicket = ticket,
                    allowRetry = { scheduler.executing(task) },
                )
                receipt.await()
            },
            onExportSession = {
                if (state.current !== session ||
                    !transcriptAvailable ||
                    (currentRoom?.let { !groups.canReadRoom(it) } ?: !timelineReading.current())
                ) {
                    parity.commandPaletteController.reject("请先打开有记录的对话。")
                } else {
                    revealDestinationChat()
                    transcriptRequest = TranscriptRequest(TranscriptTool.Share)
                }
            },
            onReconnectServer = {
                retryHistory(state.current)
                directoryPolling.changed(parityBot)
            },
            onCheckUpdates = {
                val updater = AndroidUpdates.get(activity)
                if (updater != null) {
                    updatePanelOpen = true
                } else {
                    android.widget.Toast
                        .makeText(activity, "当前版本无需应用内更新检查", android.widget.Toast.LENGTH_SHORT)
                        .show()
                }
            },
            onOpenScheduledTasks = { prof ->
                val owner = (prof ?: primaryBot)?.let(taskAccess::owner)
                if (owner == null) {
                    state.hint = CHANGED_ROUTE_OWNER
                } else {
                    navigation.showDetail(HermesWorkspace.Schedule(sourceProfile = owner.profile, requestedOwner = owner))
                }
            },
            onOpenLibrary = { prof ->
                val owner = (prof ?: primaryBot)?.let(taskAccess::owner)
                if (owner == null) {
                    state.hint = CHANGED_ROUTE_OWNER
                } else {
                    navigation.showDetail(HermesWorkspace.Library(profile = owner.profile, requestedOwner = owner))
                }
            },
            canChangeTab = ::canChangeTab,
            onNavigate = ::navigateTab,
            onSelectBot = { target -> openBotDraft(target, state.authGeneration) },
            onContinueRoutineInChat = { prof, sid, reply ->
                openWorkspaceSession(id = sid, profile = prof, draft = reply, allowRoutineContinuation = true)
            },
            onSwitchServer = { leaveWorkspace(onSwitchServer) },
            onSignOut = { endSession(state.authGeneration, null) },
            onUnauthorized = ::handle401,
        )
        activity.pendingParityAction?.let { delivery ->
            InboundReviewHost(
                delivery = delivery,
                account = { activity.dashboard.account },
                state = state,
                profiles = profiles,
                access = taskAccess,
                recipient = ::privateDraftRecipient,
                claim = { activity.consumeInbound(delivery) },
                onPermissions = { parity.openRoute(ParityRoute.MobileGrants) },
                notify = { Toast.makeText(activity, it, Toast.LENGTH_LONG).show() },
                onOpen = open@{ review ->
                    val owner = review.owner
                    val profile = owner.profile
                    if (!taskAccess.retains(owner) ||
                        !scheduleNavigation.canLeaveWorkspace() ||
                        !scheduleNavigation.canLeavePane()
                    ) {
                        return@open false
                    }
                    when (val link = delivery.link) {
                        is HermesDeepLink.PluginInstall ->
                            parity.openForBot(ParityRoute.Plugins, owner, RouteFocus.InstallPlugin(link))
                        is HermesDeepLink.SkillInstall ->
                            parity.openForBot(ParityRoute.Plugins, owner, RouteFocus.InstallSkill(link))
                        is HermesDeepLink.ConnectionsDone ->
                            parity.openForBot(ParityRoute.HostedConnectors, owner)
                        is HermesDeepLink.BlueprintInstantiate -> {
                            navigation.showDetail(
                                HermesWorkspace.Schedule(
                                    sourceProfile = profile,
                                    blueprint = link.blueprintName,
                                    requestedOwner = owner,
                                ),
                            )
                            true
                        }
                        is HermesDeepLink.Unsupported -> false
                        is HermesDeepLink.Launch, null -> {
                            val prompt = delivery.prompt
                            val sid = delivery.sessionId
                            val requested = review.session
                            when {
                                sid != null && requested != null -> {
                                    val local = requested.local?.let { taskAccess.resolve(it) }
                                    if (!openWorkspaceSession(sid, profile = profile, draft = prompt) { target, row ->
                                            row == requested.directory &&
                                                target.botProfile == profile &&
                                                !target.stale &&
                                                !isSessionDenied(target) &&
                                                (requested.local == null || local === target) &&
                                                taskAccess.retains(owner, sid) &&
                                                (
                                                    prompt == null ||
                                                        canEditTarget(target) &&
                                                        target.hostedRoomKey == null &&
                                                        !target.workflow.writing &&
                                                        !target.replacement.writing &&
                                                        target.sideImageDispatch == null &&
                                                        target.queue.steering?.keptDraft != true
                                                )
                                        }
                                    ) {
                                        return@open false
                                    }
                                }
                                prompt != null -> {
                                    val recipient = review.draft ?: return@open false
                                    if (!placePrivateDraft(recipient, prompt, emptyList())) return@open false
                                }
                                review.origin != null -> {
                                    if (taskAccess.resolve(review.origin) !== state.current) return@open false
                                    revealDestinationChat()
                                }
                                delivery.mode == HermesLaunchTargetMode.NEW_CHAT ||
                                    delivery.mode == HermesLaunchTargetMode.CHAT -> {
                                    if (!canChat(profile)) return@open false
                                    openBotDraft(profile, owner.login)
                                    if (state.current !== state.composer || state.current.botProfile != profile) return@open false
                                }
                            }
                            when (delivery.mode) {
                                HermesLaunchTargetMode.FILES -> parity.openForBot(ParityRoute.WorkspaceFiles(), owner)
                                HermesLaunchTargetMode.COMMAND_CENTER -> parity.openForBot(ParityRoute.CommandCenter, owner)
                                HermesLaunchTargetMode.VOICE -> parity.openForBot(ParityRoute.LiveVoice, owner)
                                else -> true
                            }
                        }
                    }
                },
            )
        }
    }
}
