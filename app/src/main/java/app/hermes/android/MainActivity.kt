package app.hermes.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.ui.unit.dp
import androidx.core.util.Consumer
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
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
internal fun unionSessionLists(
    disk: List<SavedSession>,
    memory: List<SavedSession>,
): List<SavedSession> {
    if (memory.isEmpty()) return disk
    if (disk.isEmpty()) return memory
    val bySlot = memory.associateBy { it.localSlot }
    val out = ArrayList<SavedSession>(disk.size + memory.size)
    val seen = HashSet<String>()
    disk.forEach { item ->
        val key = item.localSlot
        if (seen.add(key)) out.add(bySlot[key] ?: item)
    }
    memory.forEach { if (seen.add(it.localSlot)) out.add(it) }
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
    val directoryNeedsAttach: Boolean = false,
    val botProfile: String? = null,
    val confirmedSid: String? = null,
    val desktopUnconfirmed: Boolean = false,
    val sourceChannel: String? = null,
    val directoryViewOnly: Boolean = false,
    val firstPhoneInput: FirstPhoneInput? = null,
) {
    val running: Boolean get() = !localArchive && (nativePending != null || observedNative != null)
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
    if (item.directoryNeedsAttach) o.put("verifyDirectory", true)
    item.botProfile?.let { o.put("botProfile", it) }
    item.confirmedSid?.takeIf { it.isNotBlank() }?.let { o.put("confirmedSid", it) }
    item.sourceChannel?.takeIf { it.isNotBlank() }?.let { o.put("sourceChannel", it) }
    if (item.directoryViewOnly) o.put("viewOnly", true)
    return o
}

/** 读盘（纯函数）：一条 JSON → SavedSession；sid 必须为非空字符串，否则返回 null（调用方按 sid 去重） */
internal fun decodeSavedSession(o: JSONObject): SavedSession? {
    val sid = (o.opt("sid") as? String)?.trim().orEmpty()
    if (sid.isEmpty()) return null
    val localArchive = o.optBoolean("localArchive") || LegacySessionData.isArchive(o)
    return SavedSession(
        sid = sid,
        localArchive = localArchive,
        title = o.str("title").ifBlank { null },
        updatedAt = o.optLong("updatedAt", 0L),
        createKey = o.str("ck").ifBlank { null },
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
        directoryNeedsAttach = o.optBoolean("verifyDirectory"),
        botProfile = o.clean("botProfile").ifBlank { null },
        confirmedSid = o.clean("confirmedSid").ifBlank { null },
        sourceChannel = o.clean("sourceChannel").ifBlank { null },
        directoryViewOnly = o.optBoolean("viewOnly"),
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
        out.add(
            SavedSession(
                sid = sid,
                localArchive = s.placeholderSid,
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
                desktopUnconfirmed = s.desktopUnconfirmed,
                directoryNeedsAttach = s.directoryNeedsAttach,
                botProfile = s.botProfile,
                confirmedSid = s.confirmedRealSid,
                sourceChannel = s.sourceChannel,
                directoryViewOnly = s.directoryViewOnly || isExternalChannelSource(s.sourceChannel),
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
            writePhoneSnapshot(d.phonePrompt, d.locationUse)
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
    internal var botProfile by mutableStateOf<String?>(null)
    internal var hostedRoomKey: String? = null
    internal var groupSending by mutableStateOf(false)
    internal var groupSentRevision by mutableIntStateOf(0)
    internal var preparingPhonePrompt by mutableStateOf(false)
    var sessionId by mutableStateOf<String?>(null)
    internal var confirmedRealSid by mutableStateOf<String?>(null)
    internal var storedSessionId by mutableStateOf<String?>(null)
    internal var replacedDesktopRow: Pair<String, String>? = null
    internal val historySessionId: String? get() = if (placeholderSid) null else storedSessionId ?: sessionId
    internal var observedNative by mutableStateOf<NativeCheckpoint?>(null)

    internal var directoryOpening by mutableStateOf(false)
    internal var directoryNeedsAttach by mutableStateOf(false)
    internal var directoryLegacy by mutableStateOf(false)
    internal var directoryViewOnly by mutableStateOf(false)
    internal var routineContinuationUnlocked by mutableStateOf(false)
    internal var sourceChannel by mutableStateOf<String?>(null)
    internal var localMessageActivityAt by mutableLongStateOf(0L)

    /** 服务器标题；拿到非空值才替换顶部栏的本地标题 */
    var title by mutableStateOf<String?>(null)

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
    internal val showingPreview: Boolean get() = (awaitingHistory || awaitingEarlierReply) && cachedPreview.isNotEmpty()
    internal val displayHistory: List<ChatMsg> get() = if (showingPreview) cachedPreview else messages
    internal var pendingForkSnapshot: String? = null
    var live by mutableStateOf<LiveTurn?>(null)
    internal val composerEditor = TextFieldState()
    private var inputText: String
        get() = composerEditor.text.toString()
        set(value) {
            if (composerEditor.text.toString() != value) composerEditor.setTextAndPlaceCursorAtEnd(value)
        }

    private var savedInput = ""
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
        if (rewrite !== edit || previewUnavailable) return false
        val text = edit.editor.text.toString()
        val reply = edit.originalReply?.takeIf { text.isNotEmpty() }
        if (!sync && text == rewriteText && reply == rewriteReply) return true
        if (inputDraftStore?.writeRewrite(composerSlot, text, sync, reply) == false) return false
        rewriteText = text.takeIf { it.isNotEmpty() }
        rewriteReply = reply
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
        inputDraftStore?.writeRewrite(composerSlot, null, sync = true)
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
        val next = inputDraftStore?.recoverLegacy(offer, queue) ?: return false
        setSavedComposer(next)
        return true
    }

    internal var draftAttachments by mutableStateOf<List<ComposerAttachment>>(emptyList())
        private set
    internal var queue by mutableStateOf(ComposerQueue())
        private set
    internal val hasComposerDraft by derivedStateOf(structuralEqualityPolicy()) {
        composerEditor.text.isNotEmpty() || draftAttachments.isNotEmpty() || queue != ComposerQueue() || rewriteText != null
    }
    internal var holdingQueue by mutableStateOf(false)
        private set
    private var unsavedQueueOrder = false
    internal var queueIdleConfirmed by mutableStateOf(false)
    internal var desktopUnconfirmed by mutableStateOf(false)
    internal var accessRevision = 0L
        private set

    internal fun holdForAccessLoss() {
        accessRevision++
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
        if (value == savedInput) return false
        inputSlot?.let { inputDraftStore?.write(it, value) }
        savedInput = value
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
        val merged = (draftAttachments + attachments).distinctBy { it.sourceUri ?: it.id }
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
        val previous = inputSlot
        var moved = true
        if (previous != null) {
            flushEditorDraft()
            if (store != null && store === inputDraftStore) moved = store.move(previous, slot, botProfile)
        }
        inputDraftStore = store
        inputSlot = slot
        if (store != null) {
            feedback.bind(store.readIssues(slot))
            rewriteText = store.readRewrite(slot)
            rewriteReply = store.readRewriteReply(slot)
            inputText = store.read(slot)
            savedInput = inputText
            draftAttachments = store.readAttachments(slot)
            queue = store.readQueue(slot, ::unverifiedQueue)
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
        }
    }

    /** 重新读取该会话的本地输入、附件和队列。 */
    internal fun reloadDraftFromStore(
        store: ComposerDraftStore? = inputDraftStore,
        slot: String? = inputSlot,
    ) {
        if (store == null || slot == null) return
        inputDraftStore = store
        inputSlot = slot
        feedback.bind(store.readIssues(slot))
        rewriteText = store.readRewrite(slot)
        rewriteReply = store.readRewriteReply(slot)
        inputText = store.read(slot)
        savedInput = inputText
        draftAttachments = store.readAttachments(slot)
        queue = store.readQueue(slot, ::unverifiedQueue)
        unsavedQueueOrder = false
    }

    private fun unverifiedQueue() {
        feedback.report(SessionIssue.DraftStore, "未能核实上次待发授权，已暂停。请核对后手动继续。", "queue")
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
        rewrite?.let { saveRewrite(it) }
        rewrite = null
        rewriteText = null
        rewriteReply = null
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
        if (slot != null && inputDraftStore?.save(slot, next, draft, attachments) == false) {
            feedback.report(SessionIssue.DraftStore, "待发消息未能保存，请检查手机存储", "queue")
            return false
        }
        feedback.resolve(SessionIssue.DraftStore, "queue")
        setSavedComposer(next, draft, attachments)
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
        inputText = draft
        savedInput = draft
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
        if (this === target || !hasComposerDraft && rewriteText == null) return true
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
        if (sourceSlot != targetSlot && !store.move(sourceSlot, targetSlot, botProfile)) {
            queueNotice = "草稿未能转入原会话，已保留原文"
            return false
        }
        target.reloadDraftFromStore(store, targetSlot)
        setSavedComposer(ComposerQueue(), "", emptyList())
        rewriteText = null
        rewriteReply = null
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
    internal var historyEpoch: Long = 0L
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
    var logged by mutableStateOf(false)
    internal var directory by mutableStateOf(SessionDirectory())

    /** 所有活着的会话：并行 run 各自独立，切走不取消 */
    val sessions = mutableStateMapOf<String, SessionState>()
    val order = mutableStateListOf<String>()
    var currentKey by mutableStateOf("")

    /** 输入区一次性提示（插话 409 等），2.5s 自动消失 */
    var hint by mutableStateOf<String?>(null)

    /** 冷启动恢复只做一次（失败时不置位，下次进页面还能再试） */
    var restored: Boolean = false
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
        composer = SessionState("signed-out")
        currentKey = composer.key
        nextBot = null
        queueRestoreReady = false
        restored = false
        restoring = false
        hint = null
    }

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
            if (allowed.isEmpty() || session.botProfile?.let { it !in allowed } == true) session.holdForAccessLoss()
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

    private fun freshComposer(profile: String?) =
        SessionState("editor-${++seq}").also {
            it.botProfile = profile ?: drafts?.initialProfile
            it.bindDraft(drafts, drafts?.newSlot(it.botProfile) ?: newComposerSlot(it.botProfile))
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
        session.sessionId?.let { session.bindDraft(drafts, localSessionSlot(session.botProfile, it, session.placeholderSid)) }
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
            val activeComposer = composer.takeIf { it.botProfile == session.botProfile }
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
                if (activeComposer != null) {
                    activeComposer.also { it.reloadDraftFromStore(store, editorSlot) }
                } else if (currentKey == session.key) {
                    composerFor(session.botProfile)
                } else {
                    null
                }
            if (!committed) {
                editor?.setSavedComposer(mergedQueue, recovered.text, recovered.files)
                val warning = "未能确认本机原稿已保存，请先保留这份内容并检查手机存储"
                if (editor != null) {
                    editor.feedback.report(SessionIssue.DraftStore, warning, submissionId)
                } else {
                    store.recordRecovery(editorSlot, submissionId, warning)
                }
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
    ): SessionState {
        val existing =
            sessions.values.firstOrNull {
                it.placeholderSid == localArchive &&
                    it.sessionId == sessionId &&
                    it.botProfile == profile
            }
        if (existing != null) return existing
        val s = SessionState("s${++seq}")
        s.botProfile = profile
        s.sessionId = sessionId
        s.placeholderSid = localArchive
        // Only a new local slot backed by session.create may acquire the local source here.
        if (fromNativeCreate && !localArchive) s.sourceChannel = "local"
        useSessionDraft(s)
        sessions[s.key] = s
        order.add(s.key)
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

    internal fun visibleTextLength(index: Int, part: Part.Text): Int =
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
                list.indexOfLast { it is Part.Tool && it.callId == callId && (name.isBlank() || it.name == name) && it.status == "started" }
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
                Part.Tool(callId, name, if (failed) "failed" else "completed", "", result, durMs, failed, false, device = device, deviceTurn = activeDeviceTurn(device)),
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
            val old = list[idx] as Part.Subagent
            list[idx] = info.toPart(open = old.open, threadOpen = old.threadOpen)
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
        is Part.Subagent -> part.copy(open = !part.open)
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
    internal val themeV2Store by lazy { ThemeV2Store.create(this) }
    internal val localeManager by lazy { AppLocaleManager(this) }
    internal var pendingParityAction by mutableStateOf<ParityInboundAction?>(null)
    private val unassigned by lazy {
        SharedContentInbox(this, getSharedPreferences(LocalDataMigration.SHARE_INBOX, MODE_PRIVATE), lifecycleScope)
    }

    private inner class Workspace(
        val account: DashboardAccount,
    ) {
        val prefs = account.storage.chatPreferences(this@MainActivity)
        val preferences = BotProfilePreferences(prefs, account.storage.key)
        val state = ChatState(ComposerDraftStore(this@MainActivity, account.storage)).apply { logged = true }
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
            }
            workspace = account?.let { Workspace(it) }
        }
        return workspace
    }

    private fun visibleAppearance(): HermesAppearanceConfig =
        if (currentWorkspace()?.preferences?.activeMode == UsageMode.Minimal) HermesAppearanceConfig() else themePreferences.config

    private fun systemDark(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        }
        // 窗口底色与系统栏跟主题偏好一致：键盘弹出 / 冷启动 / 转场都不会闪出错误底色
        applyWindowAppearance(
            resolveWindowAppearance(this, visibleAppearance(), systemDark(), themeV2Store.active.value),
            force = true,
        )
        receiveSharedContent(intent, savedInstanceState?.getString("mo.shareDelivery"), savedInstanceState?.getString("mo.shareRecipient"))
        if (dashboard.account == null) {
            ResultReminders.take(intent, null)
            RelayNotifications.consume(intent)
        }
        receiveAssistPage(intent)
        receiveParityIntent(intent)
        setContent {
            val current = currentWorkspace()
            val effectiveLocale by localeManager.effectiveLocale.collectAsState()
            ProvideHermesLocaleLayoutDirection(effectiveLocale = effectiveLocale) {
                HermesThemeWithV2(
                    preferences = themePreferences,
                    minimal = current?.preferences?.activeMode == UsageMode.Minimal,
                    themeV2Store = themeV2Store,
                ) {
                    val appearanceConfig = LocalHermesAppearance.current
                    val systemDark = isSystemInDarkTheme()
                    val activeThemeV2 = LocalActiveThemePackV2.current
                    val windowAppearance =
                        remember(appearanceConfig, systemDark, activeThemeV2) {
                            resolveWindowAppearance(this@MainActivity, appearanceConfig, systemDark, activeThemeV2)
                        }
                    SideEffect { applyWindowAppearance(windowAppearance) }
                    if (current == null) {
                        LaunchedEffect(Unit) {
                            WorkspaceWidgets.clear(this@MainActivity)
                            SystemIntegrationShortcuts.clearAccountShortcuts(this@MainActivity)
                            HermesQuickTilePrefs.updateRuntimeStatus(this@MainActivity, signedIn = false, activeRunCount = 0)
                        }
                        val entry = rememberSaveableStateHolder()
                        val draft = remember { PhoneEntryDraft() }
                        entry.SaveableStateProvider(if (dashboard.phoneSheet) "phone" else "remote") {
                            if (dashboard.phoneSheet) PhoneGatewaySheet(dashboard, draft) else Login()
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
                onSignOut = { dashboard.signOut(account.api, it) },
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
        receiveSharedContent(intent, null, null)
        if (dashboard.account == null) {
            ResultReminders.take(intent, null)
            RelayNotifications.consume(intent)
        }
        receiveAssistPage(intent)
        receiveParityIntent(intent)
    }

    private fun receiveParityIntent(intent: Intent?) {
        val activeIdentity = dashboard.account?.storage?.identity ?: dashboard.account?.storage?.key
        val expectedHash = activeIdentity?.takeIf(String::isNotBlank)?.let(::externalHandoffAccountHash)
        extractParityInboundAction(intent, expectedHash)?.let { action ->
            pendingParityAction = action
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
    ) {
        shareDeliveryId = null
        if (intent == null || (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE)) return
        if (restoredId == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val current = currentWorkspace()
        val recipient = current?.account?.storage?.identity ?: LocalDataMigration.SHARE_INBOX
        if (restoredId != null && restoredRecipient != recipient) return
        val id = restoredId ?: Api.newIdempotencyKey()
        shareDeliveryId = id
        shareRecipient = recipient
        (current?.inbox ?: unassigned).receive(intent, id)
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
            resolveWindowAppearance(this, visibleAppearance(), dark, themeV2Store.active.value),
            force = true,
        )
    }

    private var lastAppliedWindowAppearance: HermesWindowAppearance? = null

    /**
     * 系统栏与窗口底色统一样式：通过 AndroidX [enableEdgeToEdge] 与 Compose [HermesTheme]
     * 解析出的 [HermesWindowAppearance] 保持同步，兼容 Android 14–16（targetSdk 36）全面屏与挖孔区。
     */
    private fun applyWindowAppearance(
        appearance: HermesWindowAppearance,
        force: Boolean = false,
    ) {
        if (!force && lastAppliedWindowAppearance == appearance) return
        lastAppliedWindowAppearance = appearance
        val statusBarStyle =
            if (appearance.lightStatusBars) {
                SystemBarStyle.light(appearance.statusBarArgb, appearance.statusBarArgb)
            } else {
                SystemBarStyle.dark(appearance.statusBarArgb)
            }
        val navigationBarStyle =
            if (appearance.lightNavigationBars) {
                SystemBarStyle.light(appearance.navigationBarArgb, appearance.navigationBarArgb)
            } else {
                SystemBarStyle.dark(appearance.navigationBarArgb)
            }
        enableEdgeToEdge(
            statusBarStyle = statusBarStyle,
            navigationBarStyle = navigationBarStyle,
        )
        window.setBackgroundDrawable(ColorDrawable(appearance.backgroundArgb))
        WindowInsetsControllerCompat(window, window.decorView)
            .show(WindowInsetsCompat.Type.statusBars())
    }

    private val updateChecks by lazy {
        ForegroundUpdateChecks(lifecycleScope) { AndroidUpdates.get(this)?.foreground() }
    }

    override fun onResume() {
        super.onResume()
        if (AndroidUpdates.get(this) != null) updateChecks.resume()
    }

    override fun onPause() {
        updateChecks.pause()
        super.onPause()
    }

    private var networkWake: ConnectivityManager.NetworkCallback? = null

    override fun onStart() {
        super.onStart()
        // 回到前台或网络恢复时，叫醒正在退避的实况重连。
        NativeReconnectWake.fire()
        val manager = getSystemService(ConnectivityManager::class.java)
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                // Registration immediately replays the current route. onResume already covers that case.
                private var current = runCatching { manager.activeNetwork }.getOrNull()

                override fun onAvailable(network: Network) {
                    NativeReconnectWake.fire()
                    if (network != current) AndroidUpdates.get(applicationContext)?.foreground(reconnected = true)
                    current = network
                }

                override fun onLost(network: Network) {
                    if (network == current) current = null
                }
            }
        runCatching { manager.registerDefaultNetworkCallback(callback) }
            .onSuccess { networkWake = callback }
    }

    override fun onStop() {
        networkWake?.let { callback ->
            try {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback)
            } catch (_: Exception) {
                // Best-effort startup download recovery.
            }
        }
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
            applyWindowAppearance(resolveWindowAppearance(this, visibleAppearance(), systemDark()))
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
    initialPage: HomePage = HomePage.Messages,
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
    val scheduleNavigation = remember(accountKey, state.authGeneration) { ScheduleNavigation() }
    val navigation =
        rememberMobileNavigation(
            accountKey,
            initialPage,
            usageMode,
            botPreferences.lastMessageTabIsGroups(),
        )
    val homeState = key(accountKey) { rememberSaveableStateHolder() }
    val markers = remember(prefs, accountKey) { MessageReadState(prefs, accountKey) }
    val groupPresets = remember(prefs, accountKey) { GroupPresets(prefs, accountKey) }
    var pendingManageRoom by remember(accountKey) { mutableStateOf<String?>(null) }
    var nextProfile by remember(botPreferences) { mutableStateOf(botPreferences.selected()) }
    val profiles =
        remember(api, state.logged, state.authGeneration) {
            BotProfileStore(ctx.applicationContext, accountKey, api.nativeGateway, botPreferences, state::holdUnauthorizedQueues)
        }
    val botCreator = remember(profiles) { DashboardBotCreator(api) }
    val chatContracts = remember(profiles) { mutableStateMapOf<String, NativeChatContract>() }
    val botDirectory = profiles.directory
    val workspaces = remember(profiles) { WorkspaceReadStores(ctx.applicationContext, accountKey) }
    val resultInbox = remember(api) { ResultInboxStore.get(ctx, accountKey) }
    val groups = remember(profiles) { HostedGroups(ctx.applicationContext, accountKey, api.nativeGateway::withProfile) }
    val workgroupStore = remember(profiles) { WorkgroupDraftStore(ctx.applicationContext, accountKey) }
    val organization = remember(api) { SessionOrganization(ctx.accountPreferences("shelves", accountKey)) }
    val archives = remember(organization, state.authGeneration) { ArchiveChanges() }
    val templates = remember(api) { TaskTemplateStore(ctx.accountPreferences("templates", accountKey)) }
    val personalAccess = remember(api) { PersonalSessionAccess(ctx.accountPreferences("personalAccess", accountKey)) }
    val readingPositions = remember(api) { ChatReadingPositionStore(ctx.accountPreferences("readingPositions", accountKey), accountKey) }

    fun canDisplayProfile(name: String?): Boolean =
        canDisplayBotProfile(name, profiles.directory, profiles.directoryVerified, profiles.directoryDenied)

    fun sessionAliases(
        profile: String,
        id: String?,
    ): Set<String> {
        val key = id?.let { profileSessionKey(profile, it) } ?: return emptySet()
        val entry = state.directory.sessions().singleOrNull { key in it.aliases } ?: return emptySet()
        return entry.aliases.mapTo(mutableSetOf()) { it.rawSessionId() }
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
                onContractObserved = { profile, contract -> chatContracts[profile] = contract },
            )
        }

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
    val parity = rememberParityRootState(ctx, api, accountKey)
    val agentDistributionClient =
        remember(api.origin, accountKey) {
            runCatching { AgentDistributionClient(api.origin, api.authenticatedHttpClient) }.getOrNull()
        }
    val botProfileClient =
        remember(api, accountKey) {
            BotProfileClient(api.nativeGateway::callProfile)
        }
    val subagentControlClient =
        remember(api, accountKey) {
            SubagentControlClient { prof, method, params ->
                api.nativeGateway.callParityTool(prof, method, params)
            }
        }
    var latestProjects by remember(accountKey) { mutableStateOf<List<ProjectListing>>(emptyList()) }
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
    DisposableEffect(accountLibrary) {
        groups.onForgetRoom = accountLibrary::forgetRoom
        onDispose { groups.onForgetRoom = null }
    }
    LaunchedEffect(accountLibrary) { accountLibrary.collectGroupResults() }
    val multiSelectDeleteMode = navigation.settingsOrigin?.selecting == true
    val checkingBulkDeletes = remember(api, state.authGeneration) { mutableStateMapOf<String, Boolean>() }
    ListeningSession(accountKey, state.logged, profiles, groups, workspaces)
    var meetingOrigin by remember(profiles) { mutableStateOf<WorkgroupOrigin?>(null) }
    var meetingPlan by remember(profiles) { mutableStateOf<WorkgroupProposal?>(null) }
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
        if (s.hostedRoomKey != null || s.stale || s.placeholderSid) return null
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
        if (s.directoryViewOnly || isSessionDenied(s) || !canDisplayProfile(s.botProfile)) return false
        val room = roomSlot(s)?.let(groups::roomForDraft) ?: return s.hostedRoomKey == null
        return room.members.isNotEmpty() && canDisplayProfile(room.profile) && groups.canReadRoom(room)
    }

    fun hydrateReadingPosition(
        s: SessionState,
        touch: Boolean = true,
    ) {
        if (!state.logged || s.readingPosition != null || s.hostedRoomKey != null || s.stale || s.placeholderSid) return
        if (!canDisplayProfile(s.botProfile)) return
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
        if (!canDisplayProfile(s.botProfile)) return
        readingPositions.readAny(s.botProfile, s.storedSessionId, s.sessionId)
    }

    fun saveReadingPositionNow(s: SessionState) {
        if (!state.logged || !canDisplayProfile(s.botProfile)) return
        val sid = stableReadingSessionId(s) ?: return
        if (s.readingPosition == null && s.readingPositionRevision == 0) return
        readingPositions.save(s.botProfile, sid, s.readingPosition)
    }
    val localSearch = remember(ctx, searchDatabaseName, state.logged, state.authGeneration) { LocalSessionSearch(ctx, searchDatabaseName) }
    val networkOnline = rememberNetworkOnline(ctx, activity.lifecycle)
    val networkRevision = if (state.logged) rememberNetworkRevision(ctx, activity.lifecycle) else 0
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
    var workspace by rememberWorkspace(accountKey, state.authGeneration)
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
        if (workspace is HermesWorkspace.SidebarPage) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { drawer.snapTo(DrawerValue.Closed) }
        }
        val library = workspace as? HermesWorkspace.Library
        navigation.chat()
        navigation.libraryReturn = library
        workspace = null
    }

    var requestedLocation by remember(state, state.authGeneration) { mutableStateOf<TimelineLocation?>(null) }
    var requestedRooms by remember(state, state.authGeneration, minimal) { mutableStateOf<Set<String>?>(null) }
    var showResults by remember(state, state.authGeneration) { mutableStateOf(false) }
    var openResult by remember(state, state.authGeneration) { mutableStateOf<TaskResult?>(null) }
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
        val snapshot = readSavedSessionIndex(prefs)
        val merged =
            persistPlan(
                restored = state.restored,
                diskHasEntries = snapshot.diskHasEntries,
                disk = snapshot.entries,
                memory = memory,
                replacedDesktopRows = state.sessions.values.mapNotNullTo(mutableSetOf()) { it.replacedDesktopRow },
            ) ?: return false
        val curSid =
            state.current.sessionId
                ?.takeIf { it.isNotBlank() }
                ?.let { localSessionSlot(state.current.botProfile, it, state.current.placeholderSid) }
        val e = prefs.edit()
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
        if (sync) {
            return e.commit()
        }
        e.apply()
        return true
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
        fromQueue: Boolean = false,
        locationUse: PhoneLocationPrecision? = null,
        firstTurn: FirstTurnModel? = null,
        separateDraft: Boolean = false,
        editComposer: ((SharedPreferences.Editor) -> Unit)? = null,
    ): Boolean {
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
                    fromQueue,
                    locationUse,
                    firstTurn,
                    separateDraft,
                ),
            )
        val editor = prefs.edit().putString(KEY_DRAFT, encodeDraftTable(table).toString())
        editComposer?.invoke(editor)
        return editor.commit()
    }

    fun clearDraft(slot: String) {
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
    ) {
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
    val savedLogins = rememberServerLogins(
        activity.dashboard, api.origin.toString(), state.authGeneration,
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
                workspace = HermesWorkspace.Settings(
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
            snapshot = sprint.modelCatalogs[owner],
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
    ) {
        val profile = targetProfile ?: primaryBot ?: return
        val auth = state.authGeneration
        val gatewayAuth = api.nativeGateway.authenticationGeneration
        val grant = profiles.avatarGrant(profile) ?: return
        fun allowed() = state.logged && state.authGeneration == auth && !profiles.loginExpired &&
            api.nativeGateway.authenticationGeneration == gatewayAuth && profiles.directoryVerified &&
            canDisplayProfile(profile) && profiles.avatarGrant(profile) == grant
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
            val transient = retryableNativeFailure(error) || error is java.io.IOException ||
                error is ApiException && (error.httpCode in 500..599 || error.httpCode in setOf(408, 429))
            val keep = transient && !error.isBotPermissionDenied()
            val message = when {
                error.isBotPermissionDenied() -> "没有查看权限"
                error is ApiException && error.httpCode in setOf(404, 405) -> "此服务器暂不支持"
                error is NativeGatewayRpcException && error.code == -32601 -> "此服务器暂不支持"
                else -> "暂时无法查看"
            }
            return when (part) {
                CapabilityPart.Runtime -> previous.copy(
                    runtimeSummary = previous.runtimeSummary.takeIf { keep }, runtimeLoading = false,
                    runtimeError = message,
                    runtimeIssue = error.controlIssue(),
                )
                CapabilityPart.Skills -> previous.copy(
                    skills = previous.skills.takeIf { keep }, skillsLoading = false,
                    skillsError = message.takeUnless { keep && previous.skills != null },
                )
                CapabilityPart.Mcp -> previous.copy(
                    mcpServers = previous.mcpServers.takeIf { keep }, mcpLoading = false,
                    mcpError = message.takeUnless { keep && previous.mcpServers != null },
                )
                CapabilityPart.Memory -> previous.copy(
                    memorySummary = previous.memorySummary.takeIf { keep }, memoryLoading = false,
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
            profile, CapabilityPart.Skills, manual, replaced = skillsChanged, allowed = ::allowed,
            start = { it.copy(skillsLoading = true, skillsError = null) },
            request = { api.capabilities.skills(profile) },
            accept = { prev, items -> prev.copy(skills = items, skillsLoading = false, skillsError = null) },
            fail = { prev, error -> failure(CapabilityPart.Skills, prev, error) },
        )
        if (skillsChanged) return
        if (api.phone == null || profile != "default") capabilityReads.read(
            profile, CapabilityPart.Mcp, manual, allowed = ::allowed,
            start = { it.copy(mcpLoading = true, mcpError = null) },
            request = {
                val existing = if (manual || profiles.errors[profile] != null) null else profiles.details[profile]?.readMcpServers()
                existing ?: profiles.reload(profile).readMcpServers()
            },
            accept = { prev, items -> prev.copy(
                mcpServers = items, mcpLoading = false,
                mcpError = if (items == null) "此服务器暂不支持" else null,
            ) },
            fail = { prev, error -> failure(CapabilityPart.Mcp, prev, error) },
        )
        capabilityReads.read(
            profile, CapabilityPart.Memory, manual, allowed = ::allowed,
            start = { it.copy(memoryLoading = true, memoryError = null) },
            request = { api.capabilities.memorySummary(profile) },
            accept = { prev, summary -> prev.copy(memorySummary = summary, memoryLoading = false, memoryError = null) },
            fail = { prev, error -> failure(CapabilityPart.Memory, prev, error) },
        )
    }

    fun evictUnavailableSessionArtifacts(sid: String) {
        sid.sessionProfile()?.let { archives.forget(it, sid.rawSessionId()) }
        personalAccess.resolved(sid)
        organization.forget(sid)
        templates.forget(sid)
        ListeningQueue.forgetSession(accountKey, sid)
        workgroupStore.forgetReviewSession(sid, workspaces)
        resultInbox.forget { it.belongsToSession(sid) }
        purgeUnavailableReadingPositions(readingPositions, state.sessions.values, sid, state.directory)
        val matchedSessions = state.sessions.values.filter { it.matchesSessionKey(sid) }
        val owners = listOfNotNull(sid.sessionProfile()) + matchedSessions.mapNotNull { it.botProfile }
        owners.distinct().forEach { owner ->
            val ids =
                buildSet {
                    add(sid.rawSessionId())
                    addAll(sessionAliases(owner, sid.rawSessionId()))
                    matchedSessions.filter { it.botProfile == owner }.forEach { row ->
                        row.sessionId?.let { add(it.rawSessionId()) }
                        row.storedSessionId?.let { add(it.rawSessionId()) }
                    }
                }
            wave2.libraryIndex.removeSessions(owner, ids)
        }
        wave2.refreshLibraryArtifacts()
        matchedSessions.forEach { matched ->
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
    val historySearch = remember(localSearch) { localSearch.asHistorySearch() }
    val historyLoader =
        remember(api, profiles, state.authGeneration) {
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
    historyLoader.update(historySearch, ::canDisplayProfile, ::handle401)

    fun evictUnavailablePhysicalSession(sid: String) {
        val unavailableKeys = collectUnavailableSessionKeys(state.sessions.values, state.directory, sid)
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
        val requestedAt = System.currentTimeMillis()
        state.directory = state.directory.copy(loading = true)
        try {
            val previous = state.directory.sessions() + sprint.archivedEntries.values.flatten()
            val byProfile = previous.groupBy { it.sessionId.sessionProfile() }
            val pages = mutableMapOf<String, DirectoryResponse>()
            val deleted = mutableMapOf<String, MutableSet<String>>()
            val grants = roster.profiles.associateWith(profiles::profileGrant)

            fun validRead() =
                auth == state.authGeneration &&
                    state.logged &&
                    profiles.directoryVerified &&
                    profiles.directory?.profiles == roster.profiles &&
                    includeExternalChannels == includeExternal

            fun preview(
                owner: String,
                window: List<DirectorySession>,
            ) {
                if (window.isEmpty() ||
                    !validRead() ||
                    !request.current(owner) ||
                    profiles.profileGrant(owner) != grants[owner] ||
                    sprint.isDirectoryDenied(owner)
                ) {
                    return
                }
                val current = state.directory
                val (same, others) = current.sessions().partition { it.sessionId.sessionProfile() == owner }
                val merged = mergeHistoryPreview(same + sprint.archivedEntries[owner].orEmpty(), window)
                val (archived, active) = merged.partition { it.archived }
                sprint.archivedEntries[owner] = archived
                state.directory = current.copy(stored = (others + active).sortedWith(mostRecentDirectorySession), error = null)
            }

            val aggregate = if (request.all) api.profileHistory(grants.keys, includeExternal, ::preview) else null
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
                        ?: api.refreshHistoryDirectory(profile, read, prior, includeExternal) { preview(profile, it) }
                currentCoroutineContext().ensureActive()
                if (!validRead() || profiles.profileGrant(profile) != grants[profile]) return false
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
                val page = pages[profile]?.takeIf { request.current(profile) && profiles.profileGrant(profile) == grants[profile] }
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
                if (request.forProfile(profile)?.full == true) checkingBulkDeletes.remove(profile)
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
            for (entry in snapshot) {
                val local = entry.findLocal(state.sessions.values) ?: continue
                val resolved = resolveSessionSourceChannel(entry.source, local.sourceChannel)
                if (!resolved.isNullOrBlank()) local.sourceChannel = resolved
                if (shouldLockDirectorySessionViewOnly(entry, local.routineContinuationUnlocked) ||
                    (
                        isExternalChannelSource(local.sourceChannel) &&
                            !(local.routineContinuationUnlocked && local.sourceChannel.equals("cron", ignoreCase = true))
                    )
                ) {
                    local.directoryViewOnly = true
                } else if (!entry.isUnknownSource &&
                    !entry.isExternalChannel &&
                    !isExternalChannelSource(local.sourceChannel) &&
                    !local.directoryLegacy &&
                    !local.placeholderSid &&
                    local.botProfile != null
                ) {
                    local.directoryViewOnly = false
                }
            }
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
        remember(api, profiles, state, referenceAuth, sprint, historyLoader) {
            ReferenceAccess(
                api.nativeGateway,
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
                history = { historyLoader.loadHistory(it, 0) },
            )
        }
    val transcripts = historyLoader.transcripts
    DisposableEffect(transcripts) { onDispose { transcripts.clear() } }
    var visibleSessions by remember(transcripts) { mutableStateOf(emptyList<DirectorySession>()) }
    val activeProfiles = remember(transcripts) { mutableStateMapOf<String?, Boolean>() }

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
            )
        s.messages = s.messages.commitAssistant(message)
        foregroundReplies.committed(s, turn, message)
        wave2.commitMoaProgressForRow(s.key, row)
        val indexedProfile = s.botProfile
        val indexedSid = s.historySessionId ?: s.sessionId
        if (!indexedProfile.isNullOrBlank() && !indexedSid.isNullOrBlank()) {
            wave2.indexSessionMessages(indexedProfile, indexedSid, s.displayTitle, listOf(message))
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
        scope.launch {
            val t = withContext(Dispatchers.IO) { api.getSessionTitle(sid, profile) }
            if (state.sessions[s.key] === s && s.historySessionId == sid && !t.isNullOrBlank() && t != s.title) {
                s.title = t
                s.searchEntry(state.directory)?.takeIf { canDisplayProfile(s.botProfile) }?.copy(title = t)?.let { entry ->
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
        if (s.placeholderSid) return
        val sessionId = s.sessionId ?: return
        val target = s.botProfile ?: return
        if (!state.logged || !canChat(target) || s.retainedSubagents.watchTargets().isEmpty()) return
        if (!restart && s.subagentWatchJob?.isActive == true) return
        val cursor = s.subagentCursor ?: s.retainedSubagents.first { it.parentFinished && it.hasActiveCards() }.cursor
        val auth = state.authGeneration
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
                        state.authGeneration == auth &&
                        !s.previewUnavailable &&
                        canDisplayProfile(s.botProfile) &&
                        !sprint.isPhysicalSessionDenied(s.botProfile, sessionId)
                try {
                    api.nativeGateway.withProfile(target).followSubagents(
                        sessionId,
                        cursor,
                        tracked = { if (ownsSession()) s.retainedSubagents.watchTargets() else emptySet() },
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
                                val updated = s.retainedSubagents.updateChildRoster(snapshot.subagents)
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
        var draft = tempDraft
        var files = tempFiles
        val unsent = s.nativePending?.takeIf { refusal != null && !it.maybeAccepted && native.admissionId.isBlank() }
        val hasUnsentContent = unsent != null && (unsent.attachments.isNotEmpty() || unsent.uploads.damaged || s.pendingText.isNotBlank())
        val unsentNewSession = hasUnsentContent && s.sessionId.isNullOrBlank()
        var recoveredNotice: String? = null
        var unsentTurnForNewSession: QueuedPrompt? = null
        var unsentFromQueueForNewSession = false
        if (unsentNewSession) {
            finishedQueue = finishedQueue.copy(firstTurn = unsent.firstTurn)
            val returnedFiles =
                when {
                    unsent.attachments.isNotEmpty() -> unsent.attachments
                    unsent.uploads.damaged -> listOf(damagedComposerAttachment)
                    else -> emptyList()
                }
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
            val recovered = recoverUnsubmittedNativeTurn(unsent, submissionId, s.pendingText, finishedQueue, draft, files)
            finishedQueue = recovered.queue
            draft = recovered.draft
            files = recovered.files
            val notice = if (refusal is FirstPhoneInputChanged) refusal.message ?: recovered.notice else recovered.notice
            recoveredNotice = notice
            s.feedback.report(SessionIssue.Sending, notice, submissionId)
            s.messages = s.messages.filterNot { it.isLocalCopyOf(native.userMessage) }
            native.userMessage = null
        }
        if (native.admissionId.isNotBlank()) {
            s.localMessageActivityAt = System.currentTimeMillis()
            directoryPolling.changed(s.botProfile)
            if (submissionId.isNotBlank()) {
                sprint.completeRewindSubmittedRecovery(s, submissionId)
            }
        }
        s.nativePending = null
        s.observedNative = null
        applyRunEnded(s, turn, result.status, result.error, System.currentTimeMillis())
        if (refusal != null || result.status == "error" || !result.error.isNullOrBlank()) {
            parity.errorRecoveryController.presentError(
                ErrorSignal(
                    throwable = refusal,
                    httpStatus = (refusal as? ApiException)?.httpCode,
                    rawMessage = result.error ?: refusal?.message,
                    isStreamingPhase = native.admissionId.isNotBlank(),
                    serverOrigin = api.origin.toString().trimEnd('/'),
                    accountId = accountKey,
                    botProfile = s.botProfile,
                    sessionId = s.sessionId ?: s.key,
                ),
            )
        }
        if (canDisplayProfile(s.botProfile)) resultInbox.captureTurn(s, turn, result)
        if (result.status == "completed" &&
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
        if (finishedQueue == s.queue && draft == s.input && files == s.draftAttachments) {
            persist(sync = true)
        } else {
            if (persist(sync = true) { s.writeComposerCheckpoint(it, finishedQueue, draft, files) }) {
                s.setSavedComposer(finishedQueue, draft, files)
            } else {
                s.saveComposer(finishedQueue, draft, files)
            }
        }
        if (submissionId.isNotBlank()) clearDraft(submissionId)
        if (state.currentKey != s.key ||
            (SessionBubbleHost.current?.session === s && !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        ) commitTurn(s, turn)
        if (childCursor != null) watchSubagents(s, restart = true)
        fetchTitle(s)
    }

    fun holdDesktopDelivery(
        s: SessionState,
        turn: LiveTurn? = s.live,
    ) {
        val pending = s.nativePending ?: return
        val keep = recoverDesktopDraft(pending, s.lastCreateKey, s.pendingText, s.queue, s.input, s.draftAttachments)
        val paused = keep.queue
        s.desktopUnconfirmed = true
        s.feedback.pendingStop()?.let { stop ->
            s.feedback.resolve(SessionIssue.Stop, stop.operation)
            s.feedback.report(SessionIssue.StopOutcome, "旧版服务未确认停止，请核对原会话。本机待发已暂停。", stop.operation)
        }
        s.feedback.report(SessionIssue.Receipt, DESKTOP_DELIVERY_NOTICE, "desktop")
        val text = s.pendingText
        val key = s.lastCreateKey
        s.nativePending = null
        s.pendingText = ""
        s.lastCreateKey = ""
        if (persist(sync = true) { s.writeComposerCheckpoint(it, paused, keep.draft, keep.files) }) {
            s.setSavedComposer(paused, keep.draft, keep.files)
            s.messages = s.messages.filterNot { it.isLocalCopyOf(turn?.native?.userMessage) }
            s.live = null
            clearDraft(key)
            historyLoader.requestSessionHistory(s, force = true)
        } else {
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

    fun connectNative(
        s: SessionState,
        turn: LiveTurn,
        retrySubmission: Boolean = false,
        onAdmissionOutcome: ((Result<Unit>) -> Unit)? = null,
        expectedSessionEpoch: Long? = null,
        prepared: PreparedProjectSession? = null,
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
        val grant = profiles.profileGrant(target)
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
                sprint.isSessionEpochCurrent(s.key, requiredSessionEpoch) &&
                (attached == null || !sprint.isAttachedSessionDenied(target, attached))

        fun readyToConnect(attached: NativeAttachment? = null): Boolean {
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
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val reconnect = NativeReconnectBudget(SystemClock::elapsedRealtime)
                while (true) {
                    reconnect.beginAttempt()
                    if (!readyToConnect()) return@launch
                    val checkpoint = s.nativePending ?: return@launch
                    var connection: NativeGatewayConnection? = null
                    try {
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
                                    if (!ownsTurn() || !canChat(target)) throw FirstTurnMismatch("会话目标已变化，原稿已保留")
                                }
                        if (!readyToConnect(attached)) return@launch
                        if (!canChat(target)) throw NativeReconnectNeeded()
                        if (!checkpoint.maybeAccepted && checkpoint.admissionId.isBlank()) {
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
                        s.useNativeAttachmentIdentity(attached)
                        sprint.recordAttachmentSnapshot(s.key, attached, target)
                        s.searchEntry(state.directory)?.storedSessionId?.let { boundStoredId ->
                            if (turn.searchInvalidationStoredId != boundStoredId) {
                                turn.searchInvalidationStoredId = boundStoredId
                                turn.searchInvalidationEpoch = localSearch.sessionInvalidationEpoch(boundStoredId)
                                turn.searchLocalSupersedeEpoch = localSearch.sessionLocalSupersedeEpoch(boundStoredId)
                            }
                        }
                        state.useSessionDraft(s)
                        s.placeholderSid = false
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

                        fun canSubmit(): Boolean = canReceive() && canChat(target) && s.feedback.pendingStop() == null

                        if (!persist(sync = true)) throw ApiException("发送记录未能保存")
                        clearDraft(submissionId)
                        val saved = checkNotNull(s.nativePending)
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
                                    canSubmit() &&
                                        s.hasVerifiedWritableSource(state.directory, sprint.routinesSnapshots)
                                },
                                onSubmitAccepted = {
                                    if (canReceive()) {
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
                            val refusalMessage =
                                when {
                                    target in profiles.chatUnavailable -> "这个 Bot 暂时无法回复"
                                    error is NativeAttachmentInvalid -> "请重新选择附件"
                                    error is FirstPhoneInputChanged -> error.message ?: "会话已变化，请核对原稿"
                                    error is FirstTurnMismatch -> "请重新选择模型"
                                    error is ReferenceUnavailable -> "请重新选择引用的会话"
                                    error is ProjectOpeningError -> "请重新选择项目"
                                    else -> "消息未发出，草稿已保留"
                                }
                            reportOutcome(Result.failure(preserveNativePermissionError(error, refusalMessage)))
                            finishNative(s, turn, NativeCompletion("failed", refusalMessage), refusal = error)
                            if (s.queueNotice == null) s.feedback.report(SessionIssue.Sending, refusalMessage, submissionId)
                            return@launch
                        }
                        if (reconnect.failed(retryableNativeFailure(error))) {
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
            if (s.runJob === job) s.runJob = null
            reportOutcome(Result.failure(cause as? Exception ?: ApiException("发送未完成，草稿已保留")))
        }
        job.start()
    }

    suspend fun observeDirectoryTurn(
        s: SessionState,
        connection: NativeGatewayConnection,
        attached: NativeAttachment,
        checkpoint: NativeCheckpoint,
        active: NativeAdmission?,
        onLive: () -> Unit,
        observeSessionEpoch: Long? = null,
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
                it.native = NativeTurnStream(checkpoint)
                s.live = it
            }
        val native = checkNotNull(turn.native)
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
            s.directoryNeedsAttach = false
            s.directoryViewOnly = true
            persist()
            return true
        }
        if (!reconnect.failed(retryableNativeFailure(error))) return false
        val native = s.live?.native
        if (native != null) {
            native.notice = "无法取得这次回复"
            native.recoveryAction = NativeRecoveryAction.Reconnect
        } else {
            if (!canDisplayProfile(s.botProfile)) {
                clearRevokedProfileHistory(listOf(s), ::canDisplayProfile)
            } else {
                s.historyError = "会话暂时无法打开，可以重试"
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
        s.directoryOpening = true
        val job =
            state.appScope.launch(start = CoroutineStart.LAZY) {
                val reconnect = NativeReconnectBudget(SystemClock::elapsedRealtime)
                while (true) {
                    reconnect.beginAttempt()
                    if (isSessionDenied(s) || !sprint.isSessionEpochCurrent(s.key, observeSessionEpoch)) {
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
                        val requested = s.resumeSessionId(connection.contract)?.takeIf(String::isNotBlank) ?: return@launch
                        if (sprint.isPhysicalSessionDenied(target, requested)) return@launch
                        val resolveDirectoryId = s.directoryNeedsAttach && observed == null && s.retainedSubagents.isEmpty()
                        val attached =
                            attachNative(
                                connection,
                                requested,
                                requestId = "",
                                allowResolvedSession = resolveDirectoryId && s.pendingForkSnapshot != requested,
                                aliases = sessionAliases(target, requested),
                            )
                        if (state.sessions[s.key] !== s ||
                            auth != state.authGeneration ||
                            s.runJob !== coroutineContext[Job] ||
                            isSessionDenied(s) ||
                            !sprint.isSessionEpochCurrent(s.key, observeSessionEpoch) ||
                            sprint.isAttachedSessionDenied(target, attached)
                        ) {
                            return@launch
                        }
                        if ((observed != null || s.retainedSubagents.isNotEmpty() || s.forkPreview.isNotEmpty()) &&
                            attached.resumeSessionId != requested
                        ) {
                            throw NativeTurnUnconfirmed()
                        }
                        val same =
                            state.sessions.values.firstOrNull {
                                it !== s &&
                                    it.botProfile == s.botProfile &&
                                    it.resumeSessionId(attached.contract) == attached.resumeSessionId
                            }
                        if (same != null) {
                            if (isSessionDenied(same)) return@launch
                            if (!s.transferQueuedComposerTo(same)) return@launch
                            if (state.currentKey == s.key) state.currentKey = same.key
                            if (s.messages.isEmpty() && s.input.isBlank() && s.live == null) {
                                state.sessions.remove(s.key)
                                state.order.remove(s.key)
                            }
                            observeDirectorySession(same)
                            return@launch
                        }
                        val previousTranscript = s.historySessionId
                        s.useDirectoryAttachment(attached)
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
                                            // Keep the receipt for the next open or comparison.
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
                            s.directoryNeedsAttach = attached.snapshot.optBoolean("running")
                            s.queueIdleConfirmed = !s.directoryNeedsAttach
                            persist()
                            return@launch
                        }
                        observeDirectoryTurn(s, connection, attached, checkpoint, active, reconnect::connected, observeSessionEpoch)
                        return@launch
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (s.runJob !== coroutineContext[Job]) return@launch
                        profiles.reportChatRouteFailure(target, error)
                        if (directoryObservationFailed(s, auth, reconnect, error)) return@launch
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
            val settings = workspace as? HermesWorkspace.Settings ?: return@rememberMobileActionChat null
            planMobileChat(
                owner,
                profile,
                newChat,
                state,
                profiles,
                sprint,
                inSettings = { workspace === settings },
                inChat = { workspace == null && navigation.page == HomePage.Chat && !showResults && openResult == null },
                privateSession = { canEditTarget(it) && !isSessionDenied(it) && groups.roomForDraft(it.composerSlot) == null },
                privateDraft = { groups.roomForDraft(state.privateDraftSlot(profile)) == null },
            ) {
                botPreferences.select(profile)
                nextProfile = profile
                persist()
                wave2.closeSplit()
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
    ): Boolean {
        if (!restoring) {
            mobileActions?.holdFirstSend(s)?.let { reason ->
                state.hint = reason
                return false
            }
        }
        if ((text.isBlank() && attachments.isEmpty() && s.nativePending?.uploads?.damaged != true) ||
            key.isBlank() ||
            s.live != null ||
            s.preparingPhonePrompt
        ) {
            return false
        }
        if (!canChat(s.botProfile)) {
            if (!restoring) s.feedback.report(SessionIssue.Access, "当前不可对话，草稿已保留")
            return false
        }
        if (s.previewUnavailable ||
            sprint.isPhysicalSessionDenied(s.botProfile, s.sessionId) ||
            sprint.isPhysicalSessionDenied(s.botProfile, s.storedSessionId) ||
            s.directoryViewOnly ||
            s.placeholderSid ||
            !s.hasVerifiedWritableSource(state.directory, sprint.routinesSnapshots)
        ) {
            s.feedback.report(SessionIssue.Access, "此记录仅支持查看，请在绑定 Bot 的会话中发送")
            return false
        }
        s.feedback.resolve(SessionIssue.Access)
        if (!restoring && fromQueue && (!s.verifyAutomaticQueue() || s.reviewedQueueHead()?.id != key)) return false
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
        val resumingPausedComposer = fromQueue && newSession && state.composer === s
        var locationUse = s.nativePending?.locationUse
        var ordinaryPhonePreview: PhonePromptPreview? = null
        val phonePrompt =
            s.nativePending?.phonePrompt ?: run {
                if (s.botProfile?.let(chatContracts::get) == NativeChatContract.PlainDesktop) return@run ""
                val auth = startAuth
                val originalSession = startPhysicalSid
                s.preparingPhonePrompt = true
                try {
                    val profile = s.botProfile ?: return false
                    val settings = botPreferences.prompts(profile)
                    val snapshot = preparePhonePrompt(activity, settings, first = needsFirstPhoneInput) { ordinaryPhonePreview = it }
                    if (s.botProfile != profile || settings != botPreferences.prompts(profile)) {
                        if (!restoring) s.feedback.report(SessionIssue.Sending, "目标或提示词设置已变更，请核对草稿")
                        return false
                    }
                    locationUse = snapshot.locationUse
                    if (!canDisplayProfile(s.botProfile) || !canChat(s.botProfile)) {
                        if (!restoring) s.feedback.report(SessionIssue.Access, REVOKED_BOT_HISTORY_ERROR)
                        return false
                    }
                    val currentHead = s.reviewedQueueHead()
                    val queueHeadValid =
                        currentHead != null &&
                            currentHead.id == key &&
                            currentHead.text == text &&
                            currentHead.attachments == attachments &&
                            currentHead.references == sources &&
                            currentHead.reply == reply
                    val queueInvalid =
                        fromQueue && (!queueHeadValid || (!resumingPausedComposer && (s.queue.paused || !s.verifyAutomaticQueue())))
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
                        !s.hasVerifiedWritableSource(state.directory, sprint.routinesSnapshots) ||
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
            state.authGeneration != startAuth ||
            s.accessRevision != startAccess ||
            !canChat(s.botProfile) ||
            !sprint.isSessionEpochCurrent(s.key, startSessionEpoch) ||
            s.sessionId != startPhysicalSid ||
            s.storedSessionId != startStoredSid ||
            isSessionDenied(s) ||
            s.directoryViewOnly ||
            s.placeholderSid ||
            !s.hasVerifiedWritableSource(state.directory, sprint.routinesSnapshots)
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
        val remainingBase =
            when {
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
        val clearDraft = consumeDraft && !fromQueue && !restoring
        val nextText = if (clearDraft && s.input.trim() == text.trim()) "" else s.input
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
                sentAt = s.nativePending?.inputSentAt?.takeIf { it > 0L }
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
        turn.native = NativeTurnStream(checkpoint).also { stream ->
            stream.ordinaryPhonePreview = ordinaryPhonePreview
            stream.userMessage = user
            stream.onInputEvidence = { if (s.live === turn) s.reconcileLiveInput() }
        }
        s.live = turn
        s.invalidateStaleStop(turn)
        s.reconcileLiveInput()
        foregroundReplies.started(s, turn, restoring)
        s.queueIdleConfirmed = false
        connectNative(s, turn, onAdmissionOutcome = onAdmissionOutcome, expectedSessionEpoch = startSessionEpoch, prepared = ready)
        return true
    }

    fun applyLocalRewind(
        target: SessionState,
        targetMessageId: Long,
        newHeadId: Long?,
    ) {
        target.live?.takeIf { it.finished }?.let { commitTurn(target, it) }
        val pruned = pruneMessagesForRewind(target.messages, targetMessageId, newHeadId)
        target.historyEpoch++
        target.historyRequestToken++
        target.replaceHistoryOnNextFetch = true
        target.historyRequest = null
        target.messages = pruned
        target.cachedPreview = pruneMessagesForRewind(target.cachedPreview, targetMessageId, newHeadId)
        target.appliedHistory = null
        target.serverLoaded = knownServerCount(pruned)
        target.noMore = false
        target.historyError = null
        val rewindSessionKeys = target.knownSessionKeys()
        historyLoader.evictSessions(rewindSessionKeys)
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
    ) {
        mobileActions?.holdFirstSend(s)?.let { reason ->
            state.hint = reason
            return
        }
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
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            startNative(s, text.trim(), Api.newIdempotencyKey())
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
                s.observedNative != null -> observeDirectorySession(s)
                s.nativePending?.maybeAccepted == true -> connectNative(s, turn, retrySubmission = false)
                else -> s.feedback.report(SessionIssue.Stop, "本机待发已暂停，请查阅原会话确认任务状态", key)
            }
            return
        }
        val auth = state.authGeneration
        val access = s.accessRevision
        val sessionEpoch = sprint.captureSessionEpoch(s.key)
        val grant = profiles.profileGrant(record.profile)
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

    fun retryLast(s: SessionState) {
        val turn = s.live ?: return
        val action = turn.native?.recoveryAction ?: return
        if (turn.native?.reviewHeldTurn() == true) return
        if (s.observedNative != null) {
            observeDirectorySession(s)
        } else {
            connectNative(s, turn, retrySubmission = action == NativeRecoveryAction.RetryMessage && s.feedback.pendingStop() == null)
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
        val part = row.message.parts.getOrNull(partIndex) as? Part.Subagent ?: return
        val origin = row.admissionId ?: return
        s.retainedSubagents =
            s.retainedSubagents.map { turn ->
                if (turn.admissionId == origin) {
                    turn.copy(cards = turn.cards.map { if (it.sameChild(part)) it.copy(open = !part.open) else it })
                } else {
                    turn
                }
            }
        persist()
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
        val s =
            entry.findLocal(state.sessions.values)
                ?: state.trackSession(entry.sessionId.rawSessionId(), entry.sessionId.sessionProfile()).also {
                    it.directoryNeedsAttach =
                        true
                }
        if (entry.title.isNotBlank()) s.title = entry.title
        val resolvedSource = resolveSessionSourceChannel(entry.source, s.sourceChannel)
        if (!resolvedSource.isNullOrBlank()) s.sourceChannel = resolvedSource
        if (shouldLockDirectorySessionViewOnly(entry, s.routineContinuationUnlocked) ||
            (
                isExternalChannelSource(s.sourceChannel) &&
                    !(s.routineContinuationUnlocked && s.sourceChannel.equals("cron", ignoreCase = true))
            )
        ) {
            s.directoryViewOnly = true
        } else if (!entry.isUnknownSource &&
            !entry.isExternalChannel &&
            !isExternalChannelSource(s.sourceChannel) &&
            !s.directoryLegacy &&
            !s.placeholderSid &&
            s.botProfile != null
        ) {
            s.directoryViewOnly = false
        }
        if (s.runJob?.isActive != true && s.live?.finished != false && s.nativePending == null) {
            s.useDirectoryTranscript(entry.storedSessionId.rawSessionId())
        }
        if (s.messages.isEmpty()) hydrateReadingPosition(s, touch = false)
        return s
    }

    fun selectDirectorySession(
        entry: DirectorySession,
        skipObserve: Boolean = false,
    ) {
        val s = directorySession(entry)
        val id = s.sessionId?.let { profileSessionKey(s.botProfile, it) }
        if (forkLinks.any { it.needsForkSnapshot && it.childSessionId == id }) s.pendingForkSnapshot = s.sessionId
        val status = entry.activityIn(state.directory.activities) ?: state.directory.activities[id]
        val idle = activeProfiles[s.botProfile] == true && (status == null || status == NativeSessionActivity.Idle)
        // A later send reattaches and verifies the session id before submitting.
        val readOnlyOpen = skipObserve || (idle && !s.directoryLegacy && s.observedNative == null && s.pendingForkSnapshot == null)
        if (readOnlyOpen) s.directoryNeedsAttach = false
        touchReadingPosition(s)
        switchTo(s.key)
        historyLoader.requestSessionHistory(s)
        if (!readOnlyOpen && (!s.directoryViewOnly || s.observedNative != null)) {
            observeDirectorySession(s)
        }
    }

    fun openWorkspaceSession(
        id: String,
        rowId: Long? = null,
        profile: String? = state.current.botProfile,
        draft: String? = null,
        allowRoutineContinuation: Boolean = false,
        sourceHint: String? = null,
        revealChat: Boolean = true,
        beforeOpen: ((SessionState, DirectorySession?) -> Boolean)? = null,
    ): Boolean {
        if (!state.logged || !canDisplayProfile(profile)) return false
        val qualified = profileSessionKey(profile, id)
        val entry = state.directory.sessions().firstOrNull { it.sessionId == qualified || it.storedSessionId == qualified }
        val target =
            entry?.let(::directorySession)
                ?: state.sessions.values.firstOrNull {
                    !it.placeholderSid &&
                        it.botProfile == profile &&
                        (it.sessionId == id || it.storedSessionId == id)
                }
                ?: state.trackSession(id, profile).also { it.directoryNeedsAttach = true }
        if (beforeOpen?.invoke(target, entry) == false) return false
        val resolvedSource = resolveSessionSourceChannel(entry?.source, sourceHint, target.sourceChannel)
        if (!resolvedSource.isNullOrBlank()) target.sourceChannel = resolvedSource
        val unlockRoutine = canUnlockRoutineContinuation(resolvedSource, allowRoutineContinuation)
        if (unlockRoutine) {
            target.routineContinuationUnlocked = true
            target.directoryViewOnly = false
            target.directoryNeedsAttach = false
        } else if (shouldLockWorkspaceSessionViewOnly(resolvedSource, unlockRoutine, target.routineContinuationUnlocked)) {
            target.directoryViewOnly = true
            target.directoryNeedsAttach = false
        }
        if (draft != null &&
            (target.directoryViewOnly || target.placeholderSid || target.stale || !target.appendToDraft(draft))
        ) {
            return false
        }
        if (entry != null) {
            selectDirectorySession(entry, skipObserve = unlockRoutine || target.directoryViewOnly)
        } else {
            if (rowId == null && target.messages.isEmpty()) hydrateReadingPosition(target)
            switchTo(target.key)
            historyLoader.requestSessionHistory(target)
            if (!unlockRoutine &&
                !target.directoryViewOnly &&
                (target.directoryNeedsAttach || target.observedNative != null || target.pendingForkSnapshot != null)
            ) {
                observeDirectorySession(target)
            }
        }
        requestedLocation = rowId?.let { TimelineLocation(state.currentKey, it) }
        if (revealChat) revealDestinationChat()
        return true
    }

    var pendingLibraryDraft by remember(accountLibrary) { mutableStateOf<LibraryDraft?>(null) }
    val libraryActions =
        accountLibrary.actions(
            forward = { item, content ->
                if (accountLibrary.canRead(item) && !minimal) pendingLibraryDraft = LibraryDraft(item, content)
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

    fun openSearchResult(hit: LocalSessionSearchHit) {
        val hitProfile = hit.entry.sessionId.sessionProfile()
        if (!canListSessions(hitProfile)) return
        cachedLocation = null
        selectDirectorySession(hit.entry)
        val target = state.current
        val generation = state.authGeneration
        val qualifiedStoredKey = hit.entry.storedSessionId
        val startEpoch = currentSearchInvalidationEpoch(qualifiedStoredKey)
        scope.launch {
            val match = localSearch.cachedMessage(hit)
            if (!state.logged ||
                state.authGeneration != generation ||
                state.current !== target ||
                !canListSessions(hitProfile) ||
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
                requestedLocation = TimelineLocation(target.key, hit.messageId)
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

    fun followActiveDirectorySessions() {
        val activities = state.directory.activities
        for (entry in state.directory.sessions()) {
            val entryProfile = entry.sessionId.sessionProfile()
            if (activeProfiles[entryProfile] != true) continue
            if (sprint.isPhysicalSessionDenied(entryProfile, entry.sessionId) ||
                sprint.isPhysicalSessionDenied(entryProfile, entry.storedSessionId)
            ) {
                continue
            }
            val status =
                entry.activityIn(activities) ?: entry.findLocal(state.sessions.values)?.let { s ->
                    s.sessionId?.let { activities[profileSessionKey(s.botProfile, it)] }
                }
            if (status != NativeSessionActivity.Working && status != NativeSessionActivity.Waiting) continue
            val s = directorySession(entry)
            if (s.directoryViewOnly || s.runJob?.isActive == true || isSessionDenied(s)) continue
            s.live?.takeIf { it.finished }?.let { commitTurn(s, it) }
            historyLoader.requestSessionHistory(s)
            observeDirectorySession(s)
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
                val keep = recoverUnsubmittedNativeTurn(pending, key, original, s.queue, s.input, s.draftAttachments)
                val held = keep.queue.pauseWaiting()
                s.pendingText = ""
                s.lastCreateKey = ""
                s.nativePending = null
                if (persist(sync = true) { s.writeComposerCheckpoint(it, held, keep.draft, keep.files) }) {
                    s.setSavedComposer(held, keep.draft, keep.files)
                    s.feedback.report(SessionIssue.Sending, keep.notice, key)
                } else {
                    s.pendingText = original
                    s.lastCreateKey = key
                    s.nativePending = pending
                    s.feedback.report(SessionIssue.DraftStore, "原稿恢复尚未保存，请检查手机存储", "send")
                }
            }
            return
        }
        if (pending?.plainDesktop == true && pending.maybeAccepted && s.live == null) {
            holdDesktopDelivery(s)
            return
        }
        if (s.observedNative != null && pending == null && s.botProfile != null && !s.placeholderSid) {
            historyLoader.requestSessionHistory(s)
            observeDirectorySession(s)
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
            val keep = recoverDesktopDraft(pending ?: NativeCheckpoint(), key, original, s.queue, s.input, s.draftAttachments)
            s.pendingText = ""
            s.lastCreateKey = ""
            s.nativePending = null
            if (persist(sync = true) { s.writeComposerCheckpoint(it, keep.queue, keep.draft, keep.files) }) {
                s.setSavedComposer(keep.queue, keep.draft, keep.files)
                s.feedback.report(SessionIssue.Sending, notice, key)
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
        saved.sortedByDescending { it.updatedAt }.forEach { item ->
            val s = state.trackSession(item.sid, item.botProfile, item.localArchive)
            if (!item.title.isNullOrBlank()) s.title = item.title
            if (item.updatedAt > 0L) s.updatedAt = item.updatedAt
            if (s.confirmedRealSid == null) s.confirmedRealSid = item.confirmedSid
            if (s.storedSessionId == null) s.storedSessionId = item.historySid
            if (item.localArchive && item.nativePending == null && s.live == null && s.nativePending == null) {
                s.placeholderSid = true
                s.directoryViewOnly = true
                s.historyError = "此旧任务已保存在本机，无法核对发送结果"
            } else {
                hydrateReadingPosition(s, touch = false)
            }
            if (item.desktopUnconfirmed) {
                if (s.queue.entries.isNotEmpty() && !s.queue.paused) s.saveComposer(s.queue.copy(paused = true))
                s.desktopUnconfirmed = true
                s.feedback.report(SessionIssue.Receipt, DESKTOP_DELIVERY_NOTICE, "desktop")
            }
            if (item.directoryLegacy) s.directoryLegacy = true
            if (!item.sourceChannel.isNullOrBlank()) s.sourceChannel = item.sourceChannel
            if (shouldLockColdStartSessionViewOnly(item)) {
                s.directoryViewOnly = true
            }
            if (s.botProfile == null && s.sessionId != null) s.directoryViewOnly = true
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
                if (s.live == null && (item.directoryNeedsAttach || (s.directoryLegacy && !s.directoryViewOnly))) {
                    s.directoryNeedsAttach = true
                }
                if (s.live == null && s.nativePending == null) s.observedNative = item.observedNative
                if (s.retainedSubagents.isEmpty()) {
                    item.subagents?.let {
                        s.retainedSubagents = it.turns
                        s.subagentCursor = it.cursor
                    }
                }
                watchSubagents(s)
            }
            targets.add(item to s)
        }
        // 建会话窗口留下的草稿（还没有 sid，不在会话列表里）：每条在飞的发送单独建一个会话壳，
        val drafts = loadDrafts()
        val sendDrafts = drafts.filter { it.createKey.isNotBlank() }
        val draftSessions = ArrayList<SessionState>()
        sendDrafts.forEach { draft ->
            if (!draftAlreadySaved(draft, saved) && !draftAlreadyShown(draft, state.sessions.values)) {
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
                            locationUse = draft.locationUse,
                            firstTurn = draft.firstTurn,
                        )
                }
                draftSessions.add(s)
            }
        }
        // 已经恢复进某个会话条目（ck/pt 都在盘上）的槽位可以清了；
        // 仅存在于内存草稿会话时不能清 —— 那是它唯一的持久化副本。只清自己的槽位（P1-8）。
        sendDrafts.filter { draftAlreadySaved(it, saved) }.forEach { clearDraft(it.slot) }
        // 当前会话指针：上次显示的那个，找不到就取最近活动的；草稿更新则显示草稿
        val cur =
            targets.firstOrNull { (item, _) -> localSessionSlot(item.botProfile, item.sid, item.localArchive) == curSid }
                ?: targets.firstOrNull { (item, _) -> !item.localArchive && profileSessionKey(item.botProfile, item.sid) == curSid }
                ?: targets.firstOrNull { (item, _) -> profileSessionKey(item.botProfile, item.sid) == curSid }
                ?: targets.first()
        val latestDraft = draftSessions.maxByOrNull { it.updatedAt }
        val activeComposer = state.composer
        val hasComposerDraft = activeComposer.hasComposerDraft
        state.currentKey =
            if (latestDraft != null && latestDraft.updatedAt > cur.second.updatedAt) {
                latestDraft.key
            } else if (curSid == null && hasComposerDraft) {
                activeComposer.key
            } else {
                cur.second.key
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
                    if (isSessionDenied(s)) return@forEach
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
                            s.historyEpoch != epoch || s.historyRequestToken != request ||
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
                            if (s.historySessionId != historySid || gen != state.authGeneration ||
                                s.historyEpoch != epoch || s.historyRequestToken != request
                            ) return@withContext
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
                if (state.current.directoryNeedsAttach && !isSessionDenied(state.current)) observeDirectorySession(state.current)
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
        historyLoader.requestSessionHistory(s, force = true)
        if (s.directoryNeedsAttach || s.observedNative != null) {
            observeDirectorySession(s)
        }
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
                        (!current.hasResult || profile in current.failedProfiles && profile !in loaded || current.loading && profile !in loaded)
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
        val savedOrigins = activity.dashboard.servers
        val lastObservedNetwork = remember(wave2, state.authGeneration) { mutableStateOf(networkRevision) }
        LaunchedEffect(activity, wave2, state.authGeneration, networkRevision, savedOrigins) {
            val auth = state.authGeneration
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                val changed = lastObservedNetwork.value != networkRevision
                lastObservedNetwork.value = networkRevision
                wave2.refreshServerHealth(savedOrigins, auth, force = changed)
            }
        }
        LaunchedEffect(activity, profiles, networkRevision) {
            val auth = state.authGeneration
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { pollWorkspaceReads(0, 60_000, { handle401(auth) }) { profiles.refresh(preferredBot) } }
                launch {
                    pollWorkspaceReads(750, 60_000, { handle401(auth) }) {
                        val profile = state.current.botProfile ?: profiles.directory?.defaultProfile ?: return@pollWorkspaceReads
                        if (!profiles.directoryVerified || profile !in profiles.directory?.profiles.orEmpty()) return@pollWorkspaceReads
                        prewarmScheduledTasks(api.scheduledTasks(profile), workspaces.forProfile(profile))
                        scheduleCacheRevision++
                    }
                }
                launch {
                    try {
                        val info = api.capabilities.accountInfo()
                        if (state.logged && state.authGeneration == auth) {
                            accountInfo = info
                            connectionStatus = ServerHealthState.HEALTHY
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
        LaunchedEffect(activity, groups, verifiedRoutes, profiles.directoryVerified, networkRevision) {
            if (!profiles.directoryVerified || verifiedRoutes.isEmpty()) return@LaunchedEffect
            val auth = state.authGeneration
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                for (host in verifiedRoutes) {
                    launch { pollWorkspaceReads(150, 60_000, { handle401(auth) }) { groups.seats(host) } }
                    launch { pollWorkspaceReads(400, 45_000, { handle401(auth) }) { groups.refreshRooms(host) } }
                }
            }
        }
        LaunchedEffect(activity, workspaces, verifiedRoutes, networkRevision) {
            val auth = state.authGeneration
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                pollWorkspaceReads(1_500, 90_000, { handle401(auth) }) {
                    for (profile in verifiedRoutes) {
                        prewarmParallelComparisons(
                            ParallelStore(branchPrefs(profile)),
                            api.parallelBackend(api.nativeGateway.forSession(profile)),
                            workspaces.forProfile(profile),
                        )
                    }
                }
            }
        }
        DisposableEffect(activity, transcripts, directoryPolling, verifiedRoutes, networkRevision) {
            val auth = state.authGeneration
            val lifecycle = activity.lifecycle
            var visible by mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            val observer = LifecycleEventObserver { owner, _ ->
                visible = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            }
            lifecycle.addObserver(observer)
            // One dispatcher for the composer and bubble. Directory polling still stops with the activity.
            val worker = state.appScope.launch {
                val probed = mutableSetOf<SessionState>()

                fun dispatchFor(s: SessionState): QueueDispatch? {
                    if (s.queue.entries.isEmpty() || !canChat(s.botProfile) || isSessionDenied(s)) return null
                    // Keep FIFO through the last explicit bubble reply, even if its window has since closed.
                    if (!visible && s.queue.entries.none { it.fromBubble }) return null
                    val states = state.directory.activities
                    val known = activeProfiles[s.botProfile] == true
                    val status =
                        s.sessionId?.let { states[profileSessionKey(s.botProfile, it)] }
                            ?: s.storedSessionId?.let { states[profileSessionKey(s.botProfile, it)] }
                    if (status != null) return s.queueDispatch(known, status)
                    val row = state.directory.sessions().firstOrNull { it.findLocal(listOf(s)) === s }
                    return s.queueDispatch(known, row?.activityIn(states))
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
                            if (probed.add(s)) observeDirectorySession(s)
                        } else {
                            probed.remove(s)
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
                                .collect { hint ->
                                    groups.handleGroupChangeHint(hint)
                                    try {
                                        if (hint.roomIds.isEmpty()) {
                                            groups.refreshRooms(profile)
                                        } else {
                                            groups.refreshRooms(profile, hint.roomIds)
                                        }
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
                                        state.directory.sessions().any {
                                            qualified in it.aliases ||
                                                qualified == it.storedSessionId ||
                                                qualified == it.sessionId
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
                                            val otherProfiles = state.directory.activities.filterKeys { it.sessionProfile() != profile }
                                            state.directory =
                                                state.directory.copy(
                                                    activities =
                                                        otherProfiles + snapshot.states.mapKeys { profileSessionKey(profile, it.key) },
                                                )
                                            followActiveDirectorySessions()
                                            for (s in state.sessions.values) {
                                                if (s.botProfile != profile) continue
                                                val id = s.sessionId ?: continue
                                                val turn = s.live ?: continue
                                                if (reconnected &&
                                                    turn.native?.recoveryAction != null &&
                                                    s.runJob?.isActive != true &&
                                                    (s.queue.entries.isNotEmpty() || s.nativePending?.fromQueue == true)
                                                ) {
                                                    if (s.nativePending != null) connectNative(s, turn) else observeDirectorySession(s)
                                                }
                                                val status = snapshot.states[id]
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
                        snapshotFlow { state.directory.checkedThrough to visibleSessions }.collect { (checkedThrough, visible) ->
                            val rows = state.directory.sessions()
                            val selected = state.current
                            rows.firstOrNull { it.findLocal(listOf(selected)) === selected }?.let { entry ->
                                if (selected.live?.finished != false || selected.messages.isEmpty()) {
                                    directorySession(entry)
                                    historyLoader.requestSessionHistory(selected)
                                }
                            }
                            followActiveDirectorySessions()
                            val visibleIds = visible.mapTo(mutableSetOf()) { it.storedSessionId }
                            val candidates = if (visibleIds.isEmpty()) rows.take(6) else rows.filter { it.storedSessionId in visibleIds }
                            transcripts.prefetch(
                                candidates.mapNotNull { entry ->
                                    val s = entry.findLocal(state.sessions.values)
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
                    state.sessions.values.forEach { it.queueIdleConfirmed = false }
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
    val showSessionHistory = canDisplayProfile(session.botProfile) && !isSessionDenied(session)
    val interjection =
        if (showSessionHistory && session.live == null && session.queue.steering == null && !session.previewUnavailable) {
            remember(session.messages) { session.messages.lastOrNull { it.localInterjectionOf != null }?.localInterjectionOf }
        } else {
            null
        }
    LaunchedEffect(session, session.historySessionId, interjection) {
        if (state.logged && interjection != null && !isSessionDenied(session)) {
            historyLoader.requestSessionHistory(session, interjection = interjection)
        }
    }
    LaunchedEffect(localSearch, session, session.historySessionId, showSessionHistory) {
        clearRevokedProfileHistory(listOf(session), ::canDisplayProfile)
        if (!showSessionHistory) {
            historyLoader.evictRevokedProfiles()
            return@LaunchedEffect
        }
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
        if (!state.logged || (!session.awaitingHistory && !session.awaitingEarlierReply)) return@LaunchedEffect
        val page = localSearch.historyPreview(profileSessionKey(session.botProfile, sid)) ?: return@LaunchedEffect
        if (session.historySessionId == sid && !session.previewUnavailable && state.logged && canDisplayProfile(session.botProfile)) {
            val cached = mapHistory(page.messages)
            if (session.awaitingHistory || (session.awaitingEarlierReply && cached.any { it.replyBodyForActions() != null })) {
                session.cachedPreview = cached
            }
        }
    }
    val currentRoomSlot = roomSlot(session)
    val currentRoom = currentRoomSlot?.let(groups::roomForDraft)
    LaunchedEffect(currentRoom?.key, state.authGeneration) {
        showGroupManage = pendingManageRoom != null && pendingManageRoom == currentRoom?.key
        pendingManageRoom = null
        showGroupMembersSheet = false
        showGroupContextSheet = false
    }
    LaunchedEffect(session, session.historySessionId, showSessionHistory, state.logged) {
        if (!state.logged || !showSessionHistory) return@LaunchedEffect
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
    DisposableEffect(activity, state.logged) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) saveReadingPositionNow(state.current)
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
            showSessionHistory &&
            currentRoom == null &&
            !session.directoryViewOnly &&
            !isSessionDenied(session) &&
            canChat(activeChatProfile)
    var choiceRecheck by remember(session, state.authGeneration) { mutableIntStateOf(0) }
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
        if (!canReadSessionControls) return@LaunchedEffect
        val profile = activeChatProfile ?: return@LaunchedEffect
        val sid = session.sessionId?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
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
        showSessionHistory &&
            (currentRoom == null || (currentRoom.created && currentRoom.members.isNotEmpty() && canDisplayProfile(currentRoom.profile)))
    var transcriptRequest by remember(
        session,
        session.historySessionId,
        session.botProfile,
        currentRoom?.key,
        state.authGeneration,
        transcriptAvailable,
    ) {
        mutableStateOf<TranscriptRequest?>(null)
    }
    val inboxItems = rememberInboxItems(state, groups, ::canDisplayProfile, sprint::isPhysicalSessionDenied)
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
    val reads = remember(resultInbox, markers, state.authGeneration) {
        val generation = state.authGeneration
        ConversationReads(resultInbox, markers) { state.logged && state.authGeneration == generation }
    }

    fun localSnapshot(target: SessionState): UnreadSnapshot {
        if (!canListSessions(target.botProfile)) return UnreadSnapshot()
        val match = state.directory.sessions().singleOrNull { it.findLocal(listOf(target)) === target }
        return reads.snapshot(target, match, ::canPresentResult)
    }

    fun openLocalEntry(entry: ConversationReads.Entry): Boolean {
        val key = entry.target.key
        val target = state.sessions[key] ?: state.composer.takeIf { it.key == key } ?: return false
        if (!entry.matches(target) || isSessionDenied(target) || !canListSessions(target.botProfile)) return false
        switchTo(key)
        if (state.current !== target) return false
        if (target.hostedRoomKey == null) historyLoader.requestSessionHistory(target)
        if (target.directoryNeedsAttach || target.observedNative != null) observeDirectorySession(target)
        revealDestinationChat()
        reads.entering(entry)
        return true
    }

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
            val target = state.sessions.values.singleOrNull { key in it.knownSessionKeys() }
            val directory = state.directory.sessions().singleOrNull { key in it.allKnownKeys() }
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
        if (scheduleNavigation.canLeaveWorkspace() && scheduleNavigation.canLeavePane()) {
            if (openLocalEntry(captured)) {
                requestedPrompt = target
            } else {
                state.hint = "无法核实原请求，请回到消息列表查看"
            }
        } else {
            state.hint = "请先完成当前页面的修改，再到消息列表查看请求"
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
        openResult = review.result
    }
    if (activeResult != null && state.logged && canOpenResult && !minimal && requestedSource?.kind == ResultKind.Group) {
        GroupNoticeProgress(
            retryNotice,
            onRetry = { if (requestedResult === activeResult) retryNotice = false },
            onDismiss = { if (requestedResult === activeResult) requestedResult = null },
        )
    }
    val openKey = openResult?.key
    val canShowResult = openKey != null && noticeOpenings.permitted() && resultEntries.any { it.key == openKey }
    LaunchedEffect(openKey, canShowResult) {
        if (openKey != null && openResult?.key == openKey && !canShowResult) openResult = null
    }

    fun openResultDiscussion(
        item: TaskResult,
        generation: Int,
    ): Boolean {
        val source = item.source
        val profile = source.profile ?: return false
        if (!state.logged ||
            generation != state.authGeneration ||
            openResult?.key != item.key ||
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

    resultEntries.firstOrNull { canShowResult && it.key == openKey }?.let { entry ->
        // Only a currently visible receipt can display an in-memory, freshly verified group body.
        val item = openResult?.takeIf { entry.body.isBlank() && entry.source.kind == ResultKind.Group && it.key == entry.key } ?: entry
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
                if (state.logged &&
                    state.authGeneration == checkAuth &&
                    openResult?.key == item.key &&
                    noticeOpenings.permitted() &&
                    resultLock.unlocked()
                ) {
                    resultInbox.read(item.key)
                }
            },
            onSource =
                if (cachedNotice != item.key &&
                    (source.kind == ResultKind.Native || source.kind == ResultKind.Group) &&
                    source.profile != null &&
                    canDisplayProfile(source.profile)
                ) {
                    {
                        if (openResultDiscussion(item, checkAuth)) {
                            openResult = null
                        } else {
                            state.hint = "无法核实原讨论，请回到消息列表查看"
                        }
                    }
                } else {
                    null
                },
            onDismiss = { if (openResult?.key == item.key) openResult = null },
            onCheckStorage =
                storageSession?.takeUnless { cachedNotice == item.key }?.let { original ->
                    suspend {
                        resultInbox.checkReplyStorage(item, original, sprint, checkAuth) {
                            state.logged &&
                                state.authGeneration == checkAuth &&
                                openResult?.key == item.key &&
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
                    is InboxTarget.Directory -> origin.entry.findLocal(state.sessions.values)?.key == target.sessionKey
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
    if (showResults && state.logged) {
        ActionInboxDialog(
            p = p,
            items = emptyList(),
            onSelect = {},
            onDismiss = { showResults = false },
            results = resultEntries,
            onResult = {
                if (it.source.kind == ResultKind.Group) {
                    val granted = noticeOpenings.begin(groups.captureNoticeRoom(it.source))
                    val room = groups.noticeRoom(it.source) ?: return@ActionInboxDialog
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
                openResult = it
            },
        )
    }
    var approvalMemberId by remember(profiles, currentRoom?.key) { mutableStateOf<String?>(null) }
    LaunchedEffect(currentRoom?.members, approvalMemberId) {
        if (approvalMemberId != null && currentRoom?.members?.none { it.id == approvalMemberId } != false) approvalMemberId = null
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

    fun startFork(
        message: ChatMsg,
        initialDraft: String? = null,
    ) {
        val auth = state.authGeneration
        forkAction.start(
            state.appScope,
            ForkSource(session, message),
            canNavigate = {
                state.logged &&
                    state.authGeneration == auth &&
                    state.current === session &&
                    workspace == null &&
                    navigation.page == HomePage.Chat
            },
            onOpen = { destination ->
                val id = destination.child
                val child =
                    state.sessions.values.firstOrNull {
                        it.botProfile == session.botProfile &&
                            (it.sessionId == id || it.storedSessionId == id)
                    }
                        ?: state.trackSession(id, session.botProfile).also {
                            // Only a verified branch receipt inherits its direct parent's channel before directory refresh.
                            it.sourceChannel = session.sourceChannel?.takeIf(::isVerifiedDirectSource)
                            it.directoryNeedsAttach = true
                        }
                if (child.title.isNullOrBlank()) child.title = destination.title
                if (destination.watermark == null) child.pendingForkSnapshot = id
                if (child.messages.isEmpty() && child.appliedHistory == null) {
                    child.forkPreview = forkPreview(session.displayHistory, destination.sourceRowIds)
                }
                val cleanDraft = initialDraft?.takeIf(String::isNotBlank)
                if (!openWorkspaceSession(id, destination.watermark, session.botProfile, draft = cleanDraft) && cleanDraft != null) {
                    openWorkspaceSession(id, destination.watermark, session.botProfile)
                }
            },
            onFailure = { error ->
                if (error is ApiException && error.httpCode == 401) handle401(auth) else state.hint = parallelError(error)
            },
        )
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

    fun workbenchOwner(): String? =
        state.current.takeIf { it.hostedRoomKey == null && groups.roomForDraft(it.composerSlot) == null }
            ?.botProfile?.takeIf { it in verifiedRoutes } ?: nextRoute()

    val homeMotion = rememberSlidingMotion(
        when (workspace) {
            is HermesWorkspace.Library, is HermesWorkspace.Schedule -> HomeTab.Workbench
            is HermesWorkspace.Settings -> HomeTab.Settings
            else -> HomeTab.Messages
        }.ordinal,
    )
    val workbenchMotion = rememberTabPosition(if (workspace is HermesWorkspace.Schedule) 1 else 0)

    fun navigateTab(tab: HomeTab) {
        if (!scheduleNavigation.canLeaveWorkspace()) return
        workspace =
            when (tab) {
                HomeTab.Messages -> null
                HomeTab.Workbench ->
                    when (val open = workspace) {
                        is HermesWorkspace.Library, is HermesWorkspace.Schedule -> open
                        else -> HermesWorkspace.Library(workbenchOwner())
                    }
                HomeTab.Settings -> HermesWorkspace.Settings(nextRoute())
            }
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
                        entry.findLocal(state.sessions.values)?.let(::allowed) != false
                }.maxByOrNull { it.lastActiveAt }
        if (recent != null && (latest == null || recent.lastActiveAt > latest.updatedAt)) {
            selectDirectorySession(recent)
        } else if (latest != null) {
            switchTo(latest.key)
            historyLoader.requestSessionHistory(latest)
            if (latest.directoryNeedsAttach || latest.observedNative != null) observeDirectorySession(latest)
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

    if (hiddenResult != null) {
        val label = if (hiddenResult.kind == ResultKind.Group) "群聊" else "定时任务"
        StandardModeRequest(
            "这条通知来自$label，当前私聊草稿会保留。",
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
                    only?.let { "打开「${it.room.name}」查看待处理事项，当前私聊草稿会保留。" }
                        ?: "打开群聊列表查看待处理事项，当前私聊草稿会保留。",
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

    var startupModeChecked by remember(state, accountKey) { mutableStateOf(false) }
    LaunchedEffect(state.restored, profiles.directoryVerified, usageMode, state.directory.hasResult, state.directory.error) {
        if (!startupModeChecked && state.restored && profiles.directoryVerified) {
            if (minimal && navigation.page == HomePage.Chat && requestedResult == null && openResult == null) {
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
    LaunchedEffect(navigation.page, workspace) {
        val listVisible = navigation.page == HomePage.Messages || navigation.page == HomePage.History
        directoryPolling.drawer(listVisible && workspace == null || drawer.isOpen)
    }

    fun backToMessages() {
        saveReadingPositionNow(state.current)
        forkAction.leave()
        val schedule = navigation.scheduleReturn
        val library = navigation.libraryReturn
        val bot = navigation.botReturn
        navigation.backFromChat()
        if (schedule != null && schedule in verifiedRoutes) {
            workspace = HermesWorkspace.Schedule(sourceProfile = schedule)
        } else if (library != null && canDisplayProfile(library.profile)) {
            workspace = library
        } else if (bot != null && canDisplayProfile(bot.profile)) {
            workspace = bot
        }
    }
    BackHandler(
        navigation.page == HomePage.Chat &&
            navigation.canReturnFromChat(minimal) &&
            !multiSelectDeleteMode &&
            workspace == null &&
            !drawer.isOpen &&
            !showMembers &&
            !showGroupManage &&
            !inviteGroup,
    ) { backToMessages() }

    AccountSurface(profiles, Modifier.fillMaxSize().background(p.bg), accountLibrary, mobileActions) {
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
            val cloudArchivedItems =
                sprint.archivedEntries.values
                    .flatten()
                    .filter { canListSessions(it.sessionId.sessionProfile()) }
                    .distinctBy { it.lineageRootId }
                    .sortedByDescending { it.lastActiveAt }
                    .map { entry ->
                        val local = entry.findLocal(state.sessions.values)
                        SessionSidebarItem(
                            key = sidebarSessionKey(entry.lineageRootId, local),
                            title = entry.title,
                            status = local?.directoryStatus(),
                            selected = currentRoom?.created != true && local?.key == state.currentKey,
                            lastActiveAt = entry.lastActiveAt,
                            onSelect = {
                                val bot = entry.sessionId.sessionProfile()
                                if (state.authGeneration == uiAuth &&
                                    canListSessions(bot) &&
                                    entry.allKnownKeys().none { sprint.isPhysicalSessionDenied(bot, it) }
                                ) {
                                    val snapshot = reads.snapshot(local, entry, ::canPresentResult)
                                    selectDirectorySession(entry, skipObserve = true)
                                    state.current.directoryViewOnly = true
                                    revealDestinationChat()
                                    if (entry.findLocal(listOf(state.current)) === state.current) reads.entering(state.current, snapshot)
                                }
                            },
                            directoryEntry = entry,
                            sessionIds = entry.allKnownKeys(),
                            profileName = entry.sessionId.sessionProfile(),
                            sourceChannel = entry.source,
                            cloudPinned = entry.pinned,
                            cloudArchived = true,
                            hasLocalDraft = local?.hasComposerDraft == true,
                        )
                    }

            fun evictDeletedSessions(
                profile: String,
                deletedIds: Set<String>,
            ) {
                if (deletedIds.isEmpty()) return
                val qualifiedIds = deletedIds.mapTo(mutableSetOf()) { profileSessionKey(profile, it) }
                val matches =
                    state.sessions.values.filter {
                        it.botProfile == profile &&
                            (it.sessionId in deletedIds || it.storedSessionId in deletedIds)
                    }
                if (matches.any { it.key == state.currentKey }) newChat()
                matches.forEach { doomed ->
                    doomed.runJob?.cancel()
                    doomed.subagentWatchJob?.cancel()
                    doomed.saveComposer(ComposerQueue(), "", emptyList())
                    state.sessions.remove(doomed.key)
                    state.order.remove(doomed.key)
                }
                state.appScope.launch {
                    qualifiedIds.forEach { localSearch.forget(it) }
                }
                historyLoader.evictSessions(qualifiedIds)
                clearSearchMatchesForKeys(qualifiedIds, matches.map { it.key }.toSet())
                qualifiedIds.forEach { qualified ->
                    sprint.evictParentSession(qualified)
                    organization.forget(qualified)
                    ListeningQueue.forgetSession(accountKey, qualified)
                    resultInbox.forget { it.belongsToSession(qualified) }
                }
                deletedIds.forEach { deletedId ->
                    archives.forget(profile, deletedId)
                    readingPositions.save(profile, deletedId, null)
                }
                wave2.libraryIndex.removeSessions(profile, deletedIds)
                wave2.refreshLibraryArtifacts()
                directoryPolling.changed(profile)
                persist()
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
                            profiles.directoryVerified -> null
                            api.phone == null && !networkOnline -> ControlIssue.Offline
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
            val sidebarMutations =
                SidebarMutationCallbacks(
                    onRename = { item, newTitle ->
                        sprint.renameRemoteSession(
                            item = item,
                            newTitle = newTitle,
                            authGen = uiAuth,
                            onUpdated = { profile, physicalId, updatedTitle ->
                                state.sessions.values
                                    .filter {
                                        it.botProfile == profile &&
                                            (it.sessionId == physicalId || it.storedSessionId == physicalId)
                                    }.forEach { it.title = updatedTitle }
                                directoryPolling.changed(profile)
                            },
                            onUnauthorized = ::handle401,
                        )
                    },
                    onDelete = { item ->
                        sprint.deleteRemoteSession(
                            item = item,
                            authGen = uiAuth,
                            onDeleted = ::evictDeletedSessions,
                            onUnauthorized = ::handle401,
                        )
                    },
                    onCloudPin = shelves::pin,
                    onCloudArchive = shelves::archive,
                    onGroupArchive = shelves::archive,
                    shelfIssue = shelves::issue,
                )
            val currentServerOriginKey = api.origin.toString()
            val savedSidebarServers =
                activity.dashboard.phoneQuickEntry() +
                    activity.dashboard.servers.map { srv ->
                        SidebarServerQuickOption(
                            originKey = srv.originKey,
                            name = activity.dashboard.label(srv) ?: srv.display.removePrefix("https://"),
                            address = srv.display,
                            health = wave2.serverHealthByOrigin[srv.originKey],
                            isCurrent = srv.originKey == currentServerOriginKey,
                        )
                    }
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
            val pendingApprovalSessionKeys =
                buildSet {
                    for (s in state.sessions.values) {
                        if (s.live?.hasOpenApproval == true) {
                            add(s.key)
                            s.sessionId?.let { add(profileSessionKey(s.botProfile, it)) }
                            s.storedSessionId?.let { add(profileSessionKey(s.botProfile, it)) }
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
                        val sid = s.sessionId ?: s.storedSessionId ?: return@mapNotNull null
                        profileSessionKey(s.botProfile, sid)
                    }.toSet()
            val openLocal: (String) -> Unit = { key ->
                val target = state.sessions[key] ?: state.composer.takeIf { it.key == key }
                if (target != null) openLocalEntry(ConversationReads.Entry(target, localSnapshot(target)))
            }
            val openDirect: (DirectorySession) -> Unit = { entry ->
                val owner = entry.sessionId.sessionProfile()
                if (canListSessions(owner) && entry.allKnownKeys().none { sprint.isPhysicalSessionDenied(owner, it) }) {
                    val snapshot = reads.snapshot(entry.findLocal(state.sessions.values), entry, ::canPresentResult)
                    selectDirectorySession(entry)
                    if (entry.archived) state.current.directoryViewOnly = true
                    revealDestinationChat()
                    if (entry.findLocal(listOf(state.current)) === state.current) reads.entering(state.current, snapshot)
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
                    target.sessionIds.any { sprint.isPhysicalSessionDenied(row.profile, it) }
                ) {
                    return
                }
                val snapshot = reads.snapshot(row)
                target.onSelect()
                if (navigation.page != HomePage.Chat || !row.namesDestination(state.current)) return
                reads.entering(state.current, snapshot)
                if (row.archived && row.room == null) state.current.directoryViewOnly = true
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
                    required = navigation.page == HomePage.Projects || navigation.projectFilter != null,
                    onUnauthorized = { handle401(uiAuth) },
                )
            SideEffect { latestProjects = catalog.entries }
            val widget = rememberWorkspaceWidgetEnabled(activity, dashboardAccount)
            val showFeed = navigation.page != HomePage.Chat
            val feed =
                if (widget || showFeed) {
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
                    )
                } else emptyList()
            val totals = if (widget || showFeed) inboxUnread(feed, markers, resultEntries) else UnreadSnapshot()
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
                    onMessages = { backToMessages(); navigateTab(HomeTab.Messages) },
                    onNewChat = { openBotDraft(it, uiAuth) },
                    onOpen = ::openMessage,
                )
            }
            if (showFeed) {
                androidx.compose.runtime.SideEffect { reads.total = totals }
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
                var fetchingRooms by remember(groups, uiAuth) { mutableStateOf(false) }
                val home =
                    MessageHomeActions(
                        fetchingRooms = fetchingRooms,
                        tab = ::navigateTab,
                        newPrivate = { openBotDraft(it, uiAuth) },
                        newGroup = { room ->
                            if (profiles.directoryVerified &&
                                room.profile in profiles.directory?.profiles.orEmpty() &&
                                groups.canCreateAsHost(room.profile)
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
                        navigationPosition = homeMotion,
                        covered = workspace != null,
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
                                        if (accountLibrary.canRead(item)) workspace = HermesWorkspace.Library(item.profile, item.id)
                                    },
                                    scheduled = { owner, id ->
                                        if (canDisplayProfile(owner) && !workspaces.forProfile(owner).cannotReadJob(id)) {
                                            workspace = HermesWorkspace.Schedule(sourceProfile = owner, taskId = id)
                                        }
                                    },
                                    local = { hit ->
                                        val profile = hit.entry.sessionId.sessionProfile()
                                        if (canListSessions(profile) &&
                                            hit.entry.allKnownKeys().none { sprint.isPhysicalSessionDenied(profile, it) }
                                        ) {
                                            openSearchResult(hit)
                                            if (hit.entry.archived) state.current.directoryViewOnly = true
                                            revealDestinationChat()
                                        }
                                    },
                                    remote = { hit ->
                                        if (canListSessions(hit.profile) &&
                                            !sprint.isPhysicalSessionDenied(hit.profile, hit.sessionId) &&
                                            openWorkspaceSession(hit.sessionId, profile = hit.profile, sourceHint = hit.source) &&
                                            hit.archived
                                        ) {
                                            state.current.directoryViewOnly = true
                                        }
                                    },
                                    query = { query, profile ->
                                        sprint.searchRemoteSessions(query, profile, listOf(profile), false, uiAuth, ::handle401)
                                    },
                                    canListSessions = ::canListSessions,
                                    denied = sprint::isPhysicalSessionDenied,
                                ),
                                onBack = { navigation.page = HomePage.Messages },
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
                                onBack = { navigation.page = HomePage.Messages },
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
                SessionDrawer(
                    scheduleNavigation = scheduleNavigation,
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
                    onScheduledTasks = { workspace = HermesWorkspace.Schedule(sourceProfile = scheduleProfile) },
                    onOpenInbox = null,
                    inboxLabel = "待我处理",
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
                    serverName = api.origin.host,
                    serverHealth = wave2.serverHealthByOrigin[currentServerOriginKey],
                    savedServers = savedSidebarServers,
                    onQuickSwitchServer = switcher.select,
                    onOpenServerSettings = switcher.manage,
                    onOpenLibrary = {
                        wave2.refreshLibraryArtifacts()
                        workspace = HermesWorkspace.Library(activeChatProfile ?: primaryBot)
                    },
                    multiSelectDeleteMode = multiSelectDeleteMode,
                    onExitMultiSelectDelete = ::leaveSelection,
                    onBulkDeleteSessions = { selectedItems ->
                        if (selectedItems.any { checkingBulkDeletes[it.resolvedProfileName()] == true }) {
                            directoryPolling.pull()
                            Result.failure(ApiException("上次删除仍在核对，请刷新后重新选择"))
                        } else {
                            wave2
                                .bulkDeleteSidebarItems(
                                    items = selectedItems,
                                    runningQualifiedIds = runningQualifiedIds,
                                    authGen = uiAuth,
                                    onDeleted = ::evictDeletedSessions,
                                    onReview = { owner, _ ->
                                        checkingBulkDeletes[owner] = true
                                        directoryPolling.changed(owner)
                                    },
                                    onUnauthorized = ::handle401,
                                ).also { if (it.isSuccess) leaveSelection() }
                        }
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
                    remoteSearch = { query, profileFilter ->
                        sprint.searchRemoteSessions(
                            query = query,
                            profileFilter = profileFilter,
                            profiles = verifiedRoutes.filter(::canListSessions),
                            includeExternal = includeExternalChannels,
                            authGen = uiAuth,
                            onUnauthorized = ::handle401,
                        )
                    },
                    onRemoteSearchHit = { hit ->
                        if (canListSessions(hit.profile)) {
                            openWorkspaceSession(
                                hit.sessionId,
                                profile = hit.profile,
                                sourceHint = hit.source,
                            )
                        }
                    },
                    supportsCloudArchive = verifiedRoutes.isNotEmpty(),
                    cloudArchivedItems = cloudArchivedItems,
                    cloudArchivedLoading = state.directory.loading,
                    onLoadArchivedSessions = {
                        if (state.directory.error != null || !state.directory.hasResult) directoryPolling.pull()
                    },
                    mutations = sidebarMutations,
                    forkLinks = forkLinks,
                    extraItems =
                        groups.rooms.filter { canDisplayProfile(it.profile) && groups.canReadRoom(it) }.map { room ->
                            SessionSidebarItem(
                                key = room.key,
                                title = room.name,
                                status = if (room.needsAction) "待输入" else "群聊",
                                selected = currentRoom?.key == room.key,
                                lastActiveAt = room.updatedAt,
                                onSelect = { openRoom(room) },
                                profileName = room.profile,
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
                            workspace = HermesWorkspace.Settings(nextProfile ?: primaryBot)
                        })
                    },
                ) { openSidebar ->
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
                                    handleParityExternalShortcut(
                                        action = action,
                                        parity = parity,
                                        authorizedBots = parityShortcutAuthBots,
                                        onNewChat = ::newChat,
                                        onOpenSettings = { workspace = HermesWorkspace.Settings(nextProfile ?: primaryBot) },
                                        onToggleSidebar = openSidebar,
                                        onSelectBot = { target -> openBotDraft(target, uiAuth) },
                                        onOpenTimelineSearch = { parity.openChatOverlay(ParityChatOverlay.Timeline) },
                                    )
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
                                subagentAvailable = currentRoom == null && showSessionHistory && !session.previewUnavailable &&
                                    (isSessionAuthorityActive || session.retainedSubagents.isNotEmpty() ||
                                        session.displayHistory.any { msg ->
                                            msg.parts.any { it is Part.Subagent || it is Part.DelegationNotice } ||
                                                msg.role == "user" && msg.plainText.hasDelegationBatchHeader()
                                        }),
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
                                .filter { it.sessionId in setOfNotNull(session.sessionId, session.historySessionId, session.storedSessionId) }
                                .filterNot { item ->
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
                            remember(referenceAccess, session, destination, uiAuth, minimal) {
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
                        val structuredActions =
                            buildConversationActions(
                                transcriptAvailable = transcriptAvailable,
                                editable = toolsEditable,
                                hasBranches = forkContext != null,
                                canInviteGroup = canInviteGroup,
                                canViewGroup = canViewGroup,
                                groupManage = currentGroupManage,
                                onTranscriptTool = { tool -> transcriptRequest = TranscriptRequest(tool) },
                                onOpenBranches = ::showForkComparison,
                                onInviteGroup = openInviteGroup,
                                onViewGroup = { showMembers = true },
                                onOpenGroupManage = { showGroupManage = true },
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
                                showSessionHistory &&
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
                                )
                            }
                        val activeParamState =
                            if (currentRoom == null &&
                                showSessionHistory &&
                                activeChatProfile != null &&
                                session.sessionId != null &&
                                !session.placeholderSid &&
                                !session.previewUnavailable &&
                                !session.directoryViewOnly &&
                                !isSessionDenied(session)
                            ) {
                                val known = sprint.sessionParameters[session.key]?.takeIf { isPrivateAuthority }
                                val catalog = sprint.modelCatalogs[activeChatProfile]
                                val catalogIssue =
                                    sprint.modelCatalogIssues[activeChatProfile]
                                        ?: if (catalog == null) ControlIssue.Checking else null
                                (known?.forCatalog(catalog) ?: SessionParameterState()).withRestrictions(
                                    privateIssue ?: if (known == null) ControlIssue.Checking else null,
                                    catalogIssue,
                                )
                            } else {
                                null
                            }
                        val activeContextSummary =
                            if (isPrivateAuthority) {
                                sprint.contextSummaries[session.key]
                            } else {
                                null
                            }
                        var parameterMenu by remember(session.key, activeChatProfile, isPrivateAuthority, uiAuth, minimal) {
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
                        val sessionChoices =
                            if (!minimal &&
                                activeChatProfile != null &&
                                session.sessionId == null &&
                                currentRoom == null &&
                                showSessionHistory
                            ) {
                                rememberFirstTurnChoices(
                                    state,
                                    session,
                                    activeChatProfile,
                                    isPrivateAuthority,
                                    activeChatRuntimeSummary,
                                    sprint,
                                    wave2.hermesFeatures(api),
                                    profiles,
                                    uiAuth,
                                    networkRevision,
                                    ::handle401,
                                    issue = privateIssue ?: capabilitySnapshots[activeChatProfile]?.runtimeIssue,
                                    recheck = { refreshCapabilities(activeChatProfile, includeDetails = false, manual = true) },
                                )
                            } else if (!minimal &&
                                activeChatProfile != null &&
                                activeParamState?.visible == true
                            ) {
                                SessionChoiceControls(
                                    state = activeParamState,
                                    menu = parameterMenu,
                                    catalog = sprint.modelCatalogs[activeChatProfile]?.takeIf { isPrivateAuthority },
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
                                    error = sprint.parameterErrors[session.key] ?: sprint.modelCatalogErrors[activeChatProfile],
                                    pending = pendingChoice?.takeIf { isPrivateAuthority },
                                    recheck = {
                                        refreshCapabilities(activeChatProfile, includeDetails = false, manual = true)
                                        choiceRecheck++
                                    },
                                    notice = sprint.parameterErrors[session.key],
                                    checkChoice = { choiceRecheck++ },
                                    confirmation = sprint.pendingModelConfirmFor(session),
                                    open = { target ->
                                        sprint.parameterErrors.remove(session.key)
                                        when (target) {
                                            SessionMenu.Models -> openModelParameters?.invoke()
                                            SessionMenu.Reasoning -> parameterMenu = target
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
                                    toggleFast = toggleFastMode.takeIf { session.controlsAvailable(activeChatProfile) },
                                )
                            } else {
                                null
                            }
                        val activeSidForWave2 = session.historySessionId ?: session.sessionId ?: session.storedSessionId
                        LaunchedEffect(session.key, activeChatProfile, activeSidForWave2, session.messages) {
                            wave2.trackSessionIdentity(session.key, activeChatProfile, activeSidForWave2)
                            wave2.seedReactionsFromHistory(session.key, session.messages)
                            if (currentRoom == null &&
                                !activeChatProfile.isNullOrBlank() &&
                                !activeSidForWave2.isNullOrBlank() &&
                                session.messages.isNotEmpty()
                            ) {
                                wave2.indexSessionMessages(activeChatProfile, activeSidForWave2, session.displayTitle, session.messages)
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
                        LaunchedEffect(handoffProfile, uiAuth) {
                            handoffProfile?.let { wave2.loadHandoffPlatforms(it, uiAuth, ::handle401) }
                        }
                        val activeHandoffPlatforms =
                            handoffProfile?.let(wave2.handoffPlatformsByProfile::get).orEmpty()
                        val sendFromComposer: (String) -> Unit = { text ->
                            send(session, text, fromEditor = true)
                        }

                        fun currentVoiceGrant() = activeChatProfile?.takeIf(::canChat)?.let { profiles.profileGrant(it) }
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
                                        sendFromComposer(text)
                                    }
                                },
                                onUnauthorized = ::handle401,
                            )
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
                                    if (currentRoom == null && showSessionHistory && !session.previewUnavailable &&
                                        activeChatProfile != null && !isSessionDenied(session)
                                    ) {
                                        val profile = activeChatProfile
                                        val parent = session.sessionId ?: session.key
                                        fun stillCurrent() = state.authGeneration == uiAuth && state.logged &&
                                            state.current === session && canDisplayProfile(profile) && !isSessionDenied(session) &&
                                            parent == (session.sessionId ?: session.key) && !session.previewUnavailable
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
                                                session = session,
                                                profile = profile,
                                                roster = splitSubagentRoster,
                                                worktrees = splitWorktrees,
                                                controller = sprint,
                                                sessionActions =
                                                    if (isPrivateAuthority && !minimal && !session.sessionId.isNullOrBlank()) {
                                                        {
                                                            SessionActivityControls(
                                                                sprint,
                                                                session,
                                                                profile,
                                                                uiAuth,
                                                                prefs,
                                                                ::handle401,
                                                                features = wave2.hermesFeatures(api),
                                                                onGoalStarted = {
                                                                    if (stillCurrent()) {
                                                                        historyLoader.requestSessionHistory(session, force = true)
                                                                        observeDirectorySession(session)
                                                                    }
                                                                },
                                                                current = { stillCurrent() && canChat(profile) },
                                                            )
                                                        }
                                                    } else {
                                                        null
                                                    },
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
                                                            .loadHistoryPage(profileSessionKey(profile, sid), offset)
                                                            .takeIf { stillCurrent() }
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
                                                                    authorizedBots = authorizedBotPairs.filterNot { it.first == splitCronProfile },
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
                                            catalogForProfile = { owner -> sprint.modelCatalogs[owner] },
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
                                        onBack = closePane,
                                    )
                                }
                            }
                        }
                        ChatSidePanel(
                            scheduleNavigation = scheduleNavigation,
                            owner = "$uiAuth:${session.key}:${currentRoom?.key.orEmpty()}",
                            enabled =
                                !minimal &&
                                    showSessionHistory &&
                                    wave2.splitState.activePane == null &&
                                    transcriptRequest == null &&
                                    drawer.currentValue == DrawerValue.Closed &&
                                    drawer.targetValue == DrawerValue.Closed &&
                                    workspace == null,
                            panes = availableSplitPanes,
                            secondary = panelContent,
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
                            ) {
                                Column(Modifier.fillMaxSize()) {
                                    val privateStatus =
                                        if (currentRoom == null && showSessionHistory && !session.previewUnavailable) {
                                            val activity =
                                                activeChatProfile?.takeIf(::canDisplayProfile)?.let { bot ->
                                                    val states = state.directory.activities
                                                    session.sessionId?.let { states[profileSessionKey(bot, it)] }
                                                        ?: session.storedSessionId?.let { states[profileSessionKey(bot, it)] }
                                                }
                                            session.directoryStatus(activity)
                                        } else {
                                            null
                                        }
                                    if (transcriptRequest?.tool != TranscriptTool.Share) {
                                        TopBar(
                                            p = p,
                                            title = currentRoom?.name ?: if (showSessionHistory) session.displayTitle else "会话暂不可用",
                                            cutoutTopDp = 0.dp,
                                            onNewChat = { newChat() },
                                            botIdentity = {
                                                if (!minimal && currentRoom == null && showSessionHistory && !session.previewUnavailable) {
                                                    activeChatProfile?.takeIf(::canDisplayProfile)?.let { bot ->
                                                        AgentAvatarLongPressTarget(
                                                            profileId = bot,
                                                            size = 22.dp,
                                                            onClick = { parity.openChatOverlay(ParityChatOverlay.AgentQuickPanel(bot)) },
                                                            onLongPress = { parity.openChatOverlay(ParityChatOverlay.AgentQuickPanel(bot)) },
                                                            modifier = Modifier.testTag("chat-bot-avatar"),
                                                            bitmap = profiles.avatars[bot],
                                                            working = privateStatus == RUNNING_LABEL,
                                                        )
                                                    }
                                                }
                                            },
                                            botLabel =
                                                if (currentRoom == null && showSessionHistory) {
                                                    activeChatProfile?.takeIf(::canDisplayProfile)?.let { bot ->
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
                                                    groups.history(currentRoom).actions.any { it.kind == "approval" } -> "等待审批"
                                                    currentGroupWorking -> "运行中"
                                                    else -> null
                                                },
                                            onOpenSidebar = openSidebar,
                                            onBackToMessages =
                                                when {
                                                wave2.splitState.activePane != null -> ({
                                                    if (!scheduleNavigation.backInPane()) wave2.closeSplit()
                                                })
                                                navigation.canReturnFromChat(minimal) -> ::backToMessages
                                                else -> null
                                            },
                                            displaySettings = displaySettings,
                                            structuredActions = structuredActions,
                                            splitOpen = wave2.splitState.activePane != null,
                                            splitAllowed = splitWindowAllowed,
                                            onToggleSplit =
                                                if (splitWindowAllowed && availableSplitPanes.isNotEmpty()) {
                                                    { if (scheduleNavigation.canLeavePane()) wave2.toggleSplit(availableSplitPanes) }
                                                } else {
                                                    null
                                                },
                                            overflow =
                                                if (minimal) {
                                                    null
                                                } else {
                                                    {
                                                        key(uiAuth, session.key, currentRoom?.key) {
                                                            ChatOverflowMenu(
                                                                bubbleOpen = SessionBubbleHost.current?.session === session,
                                                                onBubble = if (currentRoom != null || dashboardAccount == null) null else
                                                                    rememberBubbleAction(
                                                                        activity, state, session,
                                                                        preference = botPreferences::runningInput,
                                                                        allowed = { s ->
                                                                            state.logged && state.authGeneration == uiAuth &&
                                                                                activity.dashboard.account === dashboardAccount &&
                                                                                canChat(s.botProfile) && canEditTarget(s) && !isSessionDenied(s) &&
                                                                                s.projectStart == null && s.pendingInquiry == null &&
                                                                                roomSlot(s)?.let(groups::roomForDraft) == null
                                                                        },
                                                                        send = { s, text ->
                                                                            deliverBubbleText(
                                                                                s, text, botPreferences.runningInput(),
                                                                                steer = { turn, card ->
                                                                                    steerPrompt(state, s, turn, text, card) {
                                                                                        state.logged && state.authGeneration == uiAuth &&
                                                                                            canChat(s.botProfile) && !isSessionDenied(s)
                                                                                    }
                                                                                },
                                                                            ) { message ->
                                                                                startNative(s, message, Api.newIdempotencyKey(),
                                                                                    attachments = emptyList(), consumeDraft = false)
                                                                            }
                                                                        },
                                                                        visit = { s ->
                                                                            val snapshot = localSnapshot(s)
                                                                            switchTo(s.key)
                                                                            revealDestinationChat()
                                                                            if (state.current === s) reads.entering(s, snapshot)
                                                                        },
                                                                    ),
                                                                actions = structuredActions,
                                                                target = {
                                                                    if (currentRoom != null ||
                                                                        !showSessionHistory ||
                                                                        session.directoryViewOnly ||
                                                                        session.directoryLegacy ||
                                                                        session.botProfile !in verifiedRoutes
                                                                    ) {
                                                                        null
                                                                    } else {
                                                                        val active =
                                                                            cloudArchivedItems.singleOrNull { it.selected }
                                                                                ?: sessionSidebarItems(
                                                                                    state,
                                                                                    onLocal = {},
                                                                                    onRemote = {},
                                                                                    canDisplayProfile = ::canDisplayProfile,
                                                                                ).singleOrNull { it.selected }
                                                                        active?.copy(
                                                                            hasPendingApproval =
                                                                                active.matchesPendingApproval(
                                                                                    pendingApprovalSessionKeys,
                                                                                ),
                                                                            deletionBlockedReason =
                                                                                if (active.sessionIds.any {
                                                                                        it in runningQualifiedIds
                                                                                    }
                                                                                ) {
                                                                                    "请先停止回复"
                                                                                } else {
                                                                                    null
                                                                                },
                                                                        )
                                                                    }
                                                                },
                                                                organization = organization,
                                                                mutations = sidebarMutations,
                                                            ) { tools, dismiss ->
                                                                SessionToolsSheet(
                                                                    title = currentRoom?.name ?: session.displayTitle,
                                                                    settings = displaySettings,
                                                                    actions = tools,
                                                                    onDismiss = dismiss,
                                                                    parameterState = activeParamState,
                                                                    onOpenModelParameters = openModelParameters,
                                                                    contextSummary = activeContextSummary,
                                                                    onOpenContextUsage = openContextUsage,
                                                                )
                                                            }
                                                        }
                                                    }
                                                },
                                            parameterState = activeParamState,
                                            onOpenModelParameters = openModelParameters,
                                            contextSummary = activeContextSummary,
                                            onOpenContextUsage = openContextUsage,
                                            compactHeight = splitCompactHeight,
                                        )
                                    }
                                    val weighted = Modifier.weight(1f)
                                    if (minimal && (chatHeight >= 390.dp || chatHeight >= 260.dp && session.live == null)) {
                                        pendingGroupBanner()
                                    }
                                    val resumeComposerQueue by rememberUpdatedState<(SessionState, QueuedPrompt) -> Unit> { target, head ->
                                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                            startNative(target, head.text, head.id, fromQueue = true, attachments = head.attachments)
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
                                        val mayRead =
                                            workspace == null &&
                                                requestedRooms == null &&
                                                requestedResult == null &&
                                                !showResults &&
                                                openResult == null &&
                                                transcriptRequest == null &&
                                                !referenceControls.visible &&
                                                !panelVisible &&
                                                !showGroupMembersSheet &&
                                                approvalMemberId == null &&
                                                !inviteGroup &&
                                                !showMembers &&
                                                !showGroupManage &&
                                                drawer.currentValue == DrawerValue.Closed &&
                                                drawer.targetValue == DrawerValue.Closed &&
                                                wave2.splitState.activePane == null &&
                                                showSessionHistory &&
                                                !isSessionDenied(session)
                                        mobileActions?.Banner(session, mayRead && currentRoom == null)
                                        reads.AcknowledgeEntry(
                                            session,
                                            mayRead,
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
                                            mayRead &&
                                                currentRoom == null &&
                                                state.logged &&
                                                state.authGeneration == uiAuth &&
                                                canChat(session.botProfile) &&
                                                navigation.page == HomePage.Chat &&
                                                state.current === session,
                                        )
                                        val librarySessionId = session.historySessionId
                                        val libraryProfile = session.botProfile
                                        val sharing =
                                            if (transcriptAvailable && !minimal) {
                                                fun allowed() =
                                                    state.logged &&
                                                        uiAuth == state.authGeneration &&
                                                        state.current === session &&
                                                        librarySessionId == session.historySessionId &&
                                                        libraryProfile == session.botProfile &&
                                                        canDisplayProfile(libraryProfile) &&
                                                        !isSessionDenied(session) &&
                                                        (
                                                            currentRoom == null ||
                                                                (currentRoom.key == session.hostedRoomKey && groups.canReadRoom(currentRoom))
                                                        )
                                                TranscriptSharing(
                                                    allowed = ::allowed,
                                                    photos = { entry, index ->
                                                        if (!allowed()) {
                                                            null
                                                        } else {
                                                            accountLibrary.transcriptImage(session, currentRoom, entry, index) {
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
                                            if (mayRead && currentRoom == null) {
                                                val id = session.historySessionId?.let { profileSessionKey(session.botProfile, it) }
                                                state.directory
                                                    .sessions()
                                                    .singleOrNull { id in it.aliases }
                                                    ?.allKnownKeys() ?: setOfNotNull(id)
                                            } else {
                                                emptySet()
                                            }
                                        val parityCommandCenterSnap =
                                            buildParityCommandCenterSnapshot(
                                                serverOrigin = api.origin.toString().trimEnd('/'),
                                                serverLabel = if (api.phone != null) "本机" else api.origin.host,
                                                activeProfile = activeChatProfile ?: primaryBot ?: "default",
                                                allowedProfiles = verifiedRoutes.toSet(),
                                                session = session,
                                                directorySessions = state.directory.sessions(),
                                            )
                                        ParityChatInlineBanners(
                                            parity = parity,
                                            api = api,
                                            dashboardAccount = dashboardAccount,
                                            activeProfile = activeChatProfile ?: primaryBot,
                                            session = session,
                                            commandCenterSnapshot = parityCommandCenterSnap,
                                            minimal = minimal,
                                            onJumpToCommandCenterItem = { item ->
                                                val sid = item.source.sessionId
                                                if (!sid.isNullOrBlank()) openWorkspaceSession(id = sid, profile = item.source.profile)
                                            },
                                            onInsertDraft = { text ->
                                                if (canEditTarget(session)) session.appendToDraft(text)
                                            },
                                        )
                                        val currentSessionHistoryError = session.historyError
                                        LaunchedEffect(currentSessionHistoryError, session.key) {
                                            val errText = currentSessionHistoryError?.takeIf(String::isNotBlank) ?: return@LaunchedEffect
                                            parity.errorRecoveryController.presentError(
                                                ErrorSignal(
                                                    rawMessage = errText,
                                                    serverOrigin = api.origin.toString().trimEnd('/'),
                                                    accountId = accountKey,
                                                    botProfile = session.botProfile,
                                                    sessionId = session.sessionId ?: session.key,
                                                ),
                                            )
                                        }
                                        val activeChatBotKey = activeChatProfile ?: primaryBot ?: "default"
                                        val activeChatSid = session.sessionId ?: session.key
                                        val activeTimelineBookmarks =
                                            remember(accountKey, activeChatBotKey, activeChatSid, parity.activeChatOverlay) {
                                                runCatching {
                                                    val bStore = ConversationTimelineBookmarkStore(ctx, accountKey)
                                                    val bScope = TimelineBookmarkScope(accountKey, activeChatBotKey, activeChatSid)
                                                    bStore.bookmarksFor(bScope)
                                                }.getOrDefault(emptySet())
                                            }
                                        val activeChatLiveMetrics =
                                            SessionLiveMetrics(
                                                model =
                                                    activeParamState?.model?.ifBlank { null }
                                                        ?: activeContextSummary?.model?.ifBlank { null }
                                                        ?: sprint.modelCatalogs[activeChatBotKey]?.currentModel?.ifBlank { null },
                                                activeProfile = activeChatBotKey,
                                                reasoningEffort = activeParamState?.reasoningEffort,
                                                cacheReadTokens = activeContextSummary?.cacheReadTokens,
                                                cacheHitRate = activeParamState?.promptCacheHitPercent?.let { it / 100.0 },
                                                contextUsedTokens = activeContextSummary?.usedTokens,
                                                contextWindowTokens = activeContextSummary?.maxTokens,
                                                tokensPerSecond = activeContextSummary?.tokensPerSecond,
                                            )
                                        val chatLegacySlashCaps =
                                            if (currentRoom == null && showSessionHistory) {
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
                                                    handoffPlatforms = activeHandoffPlatforms,
                                                )
                                            } else {
                                                null
                                            }
                                        val chatUpstreamSlashCaps = chatLegacySlashCaps?.let { UpstreamSlashCapabilities(legacy = it) }
                                        CompositionLocalProvider(
                                            LocalCapabilityManagementClient provides parity.capabilityClient,
                                            LocalMemoryEditorClient provides parity.memoryClient,
                                            LocalWebPreviewHost provides parity.webPreviewHost,
                                            LocalAgentDistributionClient provides agentDistributionClient,
                                            LocalBotProfileClient provides botProfileClient,
                                            LocalSubagentControlClient provides subagentControlClient,
                                            LocalAgentQuickPanelActions provides
                                                AgentQuickPanelNavigationActions(
                                                    onNewChat = { target -> openBotDraft(target, uiAuth) },
                                                    onSwitchModel = { parity.openRoute(ParityRoute.ModelAdvanced) },
                                                    onOpenTasks = { target ->
                                                        workspace = HermesWorkspace.Schedule(sourceProfile = target)
                                                    },
                                                    onOpenMemory = { parity.openRoute(ParityRoute.MemoryEditor) },
                                                    onOpenCapabilities = { parity.openRoute(ParityRoute.Plugins) },
                                                    onOpenStats = { parity.openRoute(ParityRoute.Analytics) },
                                                    onOpenSettings = { target -> workspace = HermesWorkspace.Settings(profile = target) },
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
                                                answerNativeApproval(scope, session, turn, part, choice, reason)
                                            },
                                        ) {
                                            ChatScreen(
                                                p = p,
                                                libraryActions = libraryActions,
                                                sidePanel = sidePanel,
                                                session = session,
                                                resultInbox = resultInbox.takeIf { mayRead && currentRoom == null },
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
                                                        state.logged && uiAuth == state.authGeneration && showSessionHistory &&
                                                            currentRoom == null && session.hostedRoomKey == null && !isSessionDenied(session)
                                                    },
                                                phoneAssistAccount =
                                                    dashboardAccount.takeIf {
                                                        mayRead && currentRoom == null && canChat(session.botProfile) && state.current === session
                                                    },
                                                references =
                                                    referenceControls.takeIf {
                                                        currentRoom == null && showSessionHistory && toolsEditable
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
                                                        resultEntries.filter { it.unread && sessionKeys.any(it.source::belongsToSession) }
                                                    },
                                                hint = state.hint,
                                                allowHistory = showSessionHistory,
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
                                                    currentRoom == null || groups.supports(currentRoom.profile, "groups.attachment.upload"),
                                                modifier = weighted,
                                                assistantProfile = session.botProfile ?: botDirectory?.defaultProfile,
                                                loadScope = state.appScope,
                                                loadPage = {
                                                    sid,
                                                    offset,
                                                    ->
                                                    historyLoader.loadHistoryPage(profileSessionKey(session.botProfile, sid), offset)
                                                },
                                                onSend = sendFromComposer,
                                                onRewriteAsNew =
                                                    when {
                                                        !mayRead || !toolsEditable || session.queue.hasSources -> null
                                                        currentRoom != null && groups.pending(currentRoom) == null && groups.followUp(currentRoom) == null ->
                                                            { text, finishEdit ->
                                                                state.logged && uiAuth == state.authGeneration &&
                                                                    state.current === session && groups.canReadRoom(currentRoom) &&
                                                                    roomSlot(session)?.let(groups::roomForDraft)?.key == currentRoom.key &&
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
                                                        currentRoom == null && chatContracts[activeChatProfile] == NativeChatContract.PlainDesktop ->
                                                            { text, finishEdit ->
                                                                val ok =
                                                                    state.logged && uiAuth == state.authGeneration &&
                                                                        state.current === session && canChat(session.botProfile) &&
                                                                        session.canSubmitInDirectory() && session.live == null &&
                                                                        session.nativePending == null && session.queue.entries.isEmpty()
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
                                                    state.current === session && canEditTarget(session) && session.appendToDraft(quote)
                                                },
                                                features = if (isPrivateAuthority) wave2.hermesFeatures(api) else HermesFeatures(),
                                                nativeActions =
                                                    if (isPrivateAuthority &&
                                                        !minimal &&
                                                        !session.sessionId.isNullOrBlank()
                                                    ) {
                                                        rememberComposerActions(
                                                            sprint,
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
                                                                SLASH_MEDIA_CAPABILITY in activeChatRuntimeSummary?.capabilities.orEmpty()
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
                                                                    session.hasVerifiedWritableSource(state.directory, sprint.routinesSnapshots)
                                                            },
                                                        )
                                                    } else {
                                                        null
                                                    },
                                                onReplyJump = { location ->
                                                    if (state.current === session &&
                                                        showSessionHistory &&
                                                        !isSessionDenied(session) &&
                                                        location.belongsTo(session)
                                                    ) {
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
                                                            val user = if (at > 0) messages.take(at).lastOrNull { it.role == "user" } else null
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
                                                                        (user?.attachmentNames.orEmpty() + originals.map { it.name }).distinct() -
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
                                                                    session.historySessionId?.let { profileSessionKey(session.botProfile, it) }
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
                                                allowSessionApproval = !minimal && isPrivateAuthority && session.hostedRoomKey == null,
                                                onApproval = { turn, part, choice -> answerNativeApproval(scope, session, turn, part, choice) },
                                                onClarify = { turn, part, skip -> answerNativeClarification(scope, session, turn, part, skip) },
                                                onRetry = { retryLast(session) },
                                                onRetryHistory = { retryHistory(session) },
                                                onTogglePart = { row, index -> toggleTimelinePart(session, row, index) },
                                                onSettled = { commitTurn(session, it) },
                                                groupTimeline =
                                                    currentRoom
                                                        ?.takeIf { canDisplayProfile(it.profile) && groups.canReadRoom(it) }
                                                        ?.let { room ->
                                                            { area ->
                                                                val canReadRoom = canDisplayProfile(room.profile) && groups.canReadRoom(room)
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
                                                                    requestedAction = requestedGroupAction?.takeIf { it.room.key == room.key },
                                                                    onActionRevealed = { requestedGroupAction = null },
                                                                    requestedEvent = requestedGroupEvent?.takeIf { it.roomKey == room.key },
                                                                    onEventRevealed = { requestedGroupEvent = null },
                                                                    onOpenEvent = { source, eventId ->
                                                                        if (canDisplayProfile(source.profile) &&
                                                                            groups.rooms.any { it.key == source.key }
                                                                        ) {
                                                                            openGroup(source)
                                                                            requestedGroupEvent = GroupEventLocation(source.key, eventId)
                                                                        } else {
                                                                            state.hint = "来源群已不可访问"
                                                                        }
                                                                    },
                                                                    avatars = profiles.avatars,
                                                                    onMemberApproval = { member ->
                                                                        if (member.isLocal && canDisplayProfile(member.profile)) {
                                                                            approvalMemberId = member.id
                                                                        }
                                                                    },
                                                                    onMention = { session.input = groupMentionText(session.input, it) },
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
                                                                                excerpt = event.workgroupReply()?.readableText.orEmpty(),
                                                                            ),
                                                                            plan,
                                                                        )
                                                                    },
                                                                    onResumeSend = { intent ->
                                                                        sendGroup(session, intent.text, intent.files, intent.consumeDraft)
                                                                    },
                                                                    boundedState = if (canReadRoom) groups.history(room).boundedState else null,
                                                                    onContinueDiscussion =
                                                                        if (canReadRoom && groups.manageCapabilities(room).canContinue) {
                                                                            { eventId ->
                                                                                try {
                                                                                    groups.continueDiscussion(
                                                                                        room,
                                                                                        expectedDiscussionEventId = eventId,
                                                                                    )
                                                                                    if (!state.logged || state.authGeneration != uiAuth) {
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
                                                        sprint.toolExpanded[session.key].orEmpty(),
                                                    ),
                                                onLoadToolFullOutput =
                                                    activeChatProfile?.takeIf { currentRoom == null }?.let { profile ->
                                                        { part -> sprint.loadToolFullOutput(session, profile, part, uiAuth, ::handle401) }
                                                    },
                                                subagentRoster =
                                                    if (isPrivateAuthority) {
                                                        activeChatProfile
                                                            .let(sprint.subagentRosters::get)
                                                            .orEmpty()
                                                            .filterNot { sprint.isPhysicalSessionDenied(activeChatProfile, it.sessionId) }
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
                                                                session = session,
                                                                profile = activeChatProfile,
                                                                targetMsg = targetMsg,
                                                                newText = newText,
                                                                finishEdit = finishEdit,
                                                                authGen = uiAuth,
                                                                onRewindConfirmed = { targetId, newHeadId ->
                                                                    applyLocalRewind(session, targetId, newHeadId)
                                                                },
                                                                onReloadHistory = { historyLoader.requestSessionHistory(session, force = true) },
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
                                                                    sprint.resolveRewindAttachments(session.key, verified, attachmentStore)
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
                                                                session = session,
                                                                profile = activeChatProfile,
                                                                authGen = uiAuth,
                                                                onRewindConfirmed = { targetId, newHeadId ->
                                                                    applyLocalRewind(session, targetId, newHeadId)
                                                                },
                                                                onReloadHistory = { historyLoader.requestSessionHistory(session, force = true) },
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
                                                                session = session,
                                                                profile = activeChatProfile,
                                                                assistantMsg = assistantMsg,
                                                                authGen = uiAuth,
                                                                onRewindConfirmed = { targetId, newHeadId ->
                                                                    applyLocalRewind(session, targetId, newHeadId)
                                                                },
                                                                onReloadHistory = { historyLoader.requestSessionHistory(session, force = true) },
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
                                                                    sprint.resolveRewindAttachments(session.key, targetMsg, attachmentStore)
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
                                                onToggleFastMode = toggleFastMode,
                                                externalChannelLabel = externalChannelDisplayLabel(session.sourceChannel),
                                                btwExchanges =
                                                    if (isPrivateAuthority) sprint.btwExchanges[session.key].orEmpty() else emptyList(),
                                                onDismissBtw = { taskId -> sprint.dismissBtw(session.key, taskId) },
                                                slashCapabilities =
                                                    if (currentRoom == null && showSessionHistory) {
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
                                                            handoffPlatforms = activeHandoffPlatforms,
                                                        )
                                                    } else {
                                                        null
                                                    },
                                                onSlashCommand = { spec ->
                                                    when (spec.id) {
                                                        SlashCommandId.New -> newChat()
                                                        SlashCommandId.Stop -> session.live?.let { stop(session, it) }
                                                        SlashCommandId.Model ->
                                                            sessionChoices
                                                                ?.takeIf { it.canShow(SessionMenu.Models) }
                                                                ?.open
                                                                ?.invoke(SessionMenu.Models)
                                                        SlashCommandId.Fast -> toggleFastMode?.invoke()
                                                        SlashCommandId.Context -> openContextUsage?.invoke()
                                                        SlashCommandId.Compact -> compactActiveSession?.invoke()
                                                        else -> Unit
                                                    }
                                                },
                                                pendingRewindRecovery =
                                                    if (isPrivateAuthority) sprint.pendingRecoveryFor(session) else null,
                                                onRestorePendingRewind =
                                                    if (isPrivateAuthority && session.sessionId != null) {
                                                        {
                                                            sprint.restorePendingRecovery(
                                                                session = session,
                                                                profile = activeChatProfile,
                                                                authGen = uiAuth,
                                                                onRewindConfirmed = { targetId, newHeadId ->
                                                                    applyLocalRewind(session, targetId, newHeadId)
                                                                },
                                                                onReloadHistory = { historyLoader.requestSessionHistory(session, force = true) },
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
                                                                    sprint.resolveRewindAttachmentsByIds(session, savedIds, attachmentStore)
                                                                },
                                                            )
                                                        }
                                                    } else {
                                                        null
                                                    },
                                                onCheckPendingRewindProgress =
                                                    if (isPrivateAuthority && session.sessionId != null) {
                                                        {
                                                            sprint.checkPendingRecoveryProgress(
                                                                session = session,
                                                                profile = activeChatProfile,
                                                                authGen = uiAuth,
                                                                onRewindConfirmed = { targetId, newHeadId ->
                                                                    applyLocalRewind(session, targetId, newHeadId)
                                                                },
                                                                onReloadHistory = { historyLoader.requestSessionHistory(session, force = true) },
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
                                                            sprint.bringBackPendingRecoveryDraft(
                                                                session,
                                                                attachmentStore,
                                                                approved,
                                                            ) { session.queueNotice = it }
                                                        }
                                                    } else {
                                                        null
                                                    },
                                                onDismissPendingRewind = { sprint.dismissPendingRecovery(session) },
                                                serverQueueHeld = isPrivateAuthority && sprint.serverQueueHeld[session.key] == true,
                                                serverQueueResuming = sprint.serverQueueResuming[session.key] == true,
                                                serverQueueError = sprint.serverQueueError[session.key],
                                                onResumeServerQueue =
                                                    if (isPrivateAuthority &&
                                                        sprint.serverQueueHeld[session.key] == true
                                                    ) {
                                                        {
                                                            sprint.resumeServerQueue(
                                                                session = session,
                                                                profile = activeChatProfile,
                                                                authGen = uiAuth,
                                                                onHint = { session.queueNotice = it },
                                                                onUnauthorized = ::handle401,
                                                            )
                                                        }
                                                    } else {
                                                        null
                                                    },
                                                moaProgress = wave2.moaProgressBySession[session.key] ?: MoaTurnProgress(),
                                                moaReferencesByRowId = wave2.moaReferencesBySession[session.key].orEmpty(),
                                                moaAggregatorByRowId = wave2.moaAggregatorBySession[session.key].orEmpty(),
                                                reactionsByRowId = wave2.reactionsBySession[session.key].orEmpty(),
                                                pendingReactionByRowId = wave2.pendingReactionBySession[session.key].orEmpty(),
                                                allowReactions = isPrivateAuthority && session.sessionId != null && !session.directoryViewOnly,
                                                onToggleReaction =
                                                    if (isPrivateAuthority && session.sessionId != null) {
                                                        { rowId, emoji ->
                                                            wave2.toggleMessageReaction(
                                                                session,
                                                                activeChatProfile,
                                                                rowId,
                                                                emoji,
                                                                uiAuth,
                                                                ::handle401,
                                                            )
                                                        }
                                                    } else {
                                                        null
                                                    },
                                                backgroundTasks =
                                                    if (isPrivateAuthority) wave2.backgroundTasksBySession[session.key].orEmpty() else emptyList(),
                                                onDismissBackgroundTask = { taskId -> wave2.dismissBackgroundTask(session.key, taskId) },
                                                onConfirmWorkflowTurn =
                                                    if (isPrivateAuthority && session.sessionId != null) {
                                                        { review ->
                                                            state.current === session &&
                                                                state.authGeneration == uiAuth &&
                                                                session.botProfile == activeChatProfile &&
                                                                !isSessionDenied(session) &&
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
                                                handoffPlatforms = activeHandoffPlatforms,
                                                handoffBusy = wave2.handoffBusyBySession[session.key] == true,
                                                handoffError = wave2.handoffErrorBySession[session.key],
                                                onConfirmHandoff =
                                                    if (handoffProfile != null) {
                                                        { platform ->
                                                            wave2.confirmHandoff(session, handoffProfile, platform, uiAuth, ::handle401)
                                                        }
                                                    } else {
                                                        null
                                                    },
                                                availableHeight = chatHeight,
                                                onComposerFocusChanged = wave2::onComposerFocusChanged,
                                                voiceAction = startVoiceForCurrentSession,
                                                voiceState = wave2.voiceState,
                                                onCancelVoiceRecording = wave2::cancelVoiceRecording,
                                                onFinishVoiceRecording = wave2::finishVoiceRecording,
                                                onRetryVoiceTranscribe = wave2::retryVoiceTranscribe,
                                                onDiscardVoiceFailed = wave2::discardVoiceFailed,
                                                mentionCandidates = mentionCandidates,
                                                externalPreviews = wave2.externalPreviews,
                                                onRequestExternalPreview = { ref ->
                                                    wave2.requestExternalPreview(ref, activeChatProfile ?: primaryBot, uiAuth, ::handle401)
                                                },
                                                onOpenBranches = {
                                                    if (forkContext != null) {
                                                        showForkComparison()
                                                    } else {
                                                        parity.openChatOverlay(ParityChatOverlay.BranchSwitcher)
                                                    }
                                                },
                                                onOpenTimelineSheet = { parity.openChatOverlay(ParityChatOverlay.Timeline) },
                                                onTimelineJumpToNode = { node ->
                                                    val plan =
                                                        parity.timelineNavigator.planJump(
                                                            sessionKey = session.key,
                                                            node = node,
                                                            remoteEntries = emptyList(),
                                                            hasMoreEarlierHistory = !session.noMore,
                                                            currentReadingPosition = session.readingPosition,
                                                        )
                                                    when (plan) {
                                                        is TimelineJumpPlan.RevealLoaded -> {
                                                            requestedLocation = plan.location
                                                            if (plan.shouldLoadEarlierHistory) {
                                                                historyLoader.requestSessionHistory(session, force = false)
                                                            }
                                                        }
                                                        is TimelineJumpPlan.LoadAndRevealRemote -> {
                                                            historyLoader.requestSessionHistory(session, force = true)
                                                            requestedLocation = TimelineLocation(session.key, plan.aroundRowId)
                                                        }
                                                    }
                                                },
                                                timelineBookmarkedIds = activeTimelineBookmarks,
                                                questionsOnlyReadingMode = parity.timelineNavigator.questionsOnlyReadingMode,
                                                onExitQuestionsOnly = { parity.timelineNavigator.questionsOnlyReadingMode = false },
                                                onOpenInlineEditModal = { msg ->
                                                    parity.openChatOverlay(ParityChatOverlay.InlineEdit(msg))
                                                },
                                                statusBarConfig = parity.activeChatStatusBarConfig,
                                                liveMetrics = activeChatLiveMetrics,
                                                onOpenAnalytics = { parity.openRoute(ParityRoute.Analytics) },
                                                upstreamSlashCapabilities = chatUpstreamSlashCaps,
                                                onUpstreamSlashCommand = { spec ->
                                                    val issue = chatUpstreamSlashCaps?.issueFor(spec.id) ?: spec.issue
                                                    if (issue != null) {
                                                        session.queueNotice = issue.reason
                                                    } else {
                                                        when (spec.id) {
                                                            UpstreamSlashCommandId.Btw -> session.input = "/btw "
                                                            UpstreamSlashCommandId.Bg -> session.input = "/bg "
                                                            UpstreamSlashCommandId.Moa -> session.input = "/moa "
                                                            UpstreamSlashCommandId.Goal -> session.input = "/goal "
                                                            UpstreamSlashCommandId.Loop -> session.input = "/loop "
                                                            UpstreamSlashCommandId.Plan -> session.input = "/plan "
                                                            UpstreamSlashCommandId.Refine -> session.input = "/refine "
                                                            UpstreamSlashCommandId.Steer -> {
                                                                session.input = ""
                                                                parity.openChatOverlay(ParityChatOverlay.QueueAndStop)
                                                            }
                                                            UpstreamSlashCommandId.Queue -> {
                                                                session.input = ""
                                                                parity.openChatOverlay(ParityChatOverlay.QueueAndStop)
                                                            }
                                                            UpstreamSlashCommandId.Stop -> {
                                                                session.input = ""
                                                                parity.showFourTierStop = true
                                                            }
                                                            UpstreamSlashCommandId.Discard -> {
                                                                session.input = ""
                                                                session.saveComposer(session.queue.discardWaiting(), "")
                                                            }
                                                            UpstreamSlashCommandId.New -> {
                                                                session.input = ""
                                                                newChat()
                                                            }
                                                            UpstreamSlashCommandId.Model,
                                                            UpstreamSlashCommandId.Reasoning,
                                                            -> {
                                                                session.input = ""
                                                                if (openModelParameters != null) {
                                                                    openModelParameters()
                                                                } else {
                                                                    parity.openRoute(ParityRoute.ModelAdvanced)
                                                                }
                                                            }
                                                            UpstreamSlashCommandId.Fast -> {
                                                                session.input = ""
                                                                toggleFastMode?.invoke()
                                                            }
                                                            UpstreamSlashCommandId.Context -> {
                                                                session.input = ""
                                                                openContextUsage?.invoke()
                                                            }
                                                            UpstreamSlashCommandId.Compact -> {
                                                                session.input = ""
                                                                compactActiveSession?.invoke()
                                                            }
                                                            UpstreamSlashCommandId.Undo -> {
                                                                session.input = ""
                                                                if (activeChatProfile != null) {
                                                                    sprint.undoLastTurn(
                                                                        session = session,
                                                                        profile = activeChatProfile,
                                                                        authGen = uiAuth,
                                                                        onRewindConfirmed = { tid, headId ->
                                                                            applyLocalRewind(session, tid, headId)
                                                                        },
                                                                        onReloadHistory = {
                                                                            historyLoader.requestSessionHistory(session, force = true)
                                                                        },
                                                                        onHint = { session.feedback.report(SessionIssue.Rewrite, it) },
                                                                        onUnauthorized = ::handle401,
                                                                        expectedHistoryFingerprint = currentHistoryFingerprint,
                                                                    )
                                                                }
                                                            }
                                                            UpstreamSlashCommandId.Rewind -> {
                                                                session.input = ""
                                                                val lastUser = findLastRewindableUserMessage(session.messages)
                                                                if (lastUser != null) {
                                                                    parity.openChatOverlay(ParityChatOverlay.InlineEdit(lastUser))
                                                                } else {
                                                                    session.queueNotice = "当前没有可回退的用户消息"
                                                                }
                                                            }
                                                            UpstreamSlashCommandId.Retry -> {
                                                                session.input = ""
                                                                if (session.live?.native?.recoveryAction != null) {
                                                                    retryLast(session)
                                                                } else {
                                                                    retryHistory(session)
                                                                }
                                                            }
                                                            UpstreamSlashCommandId.Branch -> {
                                                                session.input = ""
                                                                parity.openChatOverlay(ParityChatOverlay.BranchSwitcher)
                                                            }
                                                            UpstreamSlashCommandId.Journey -> {
                                                                session.input = ""
                                                                parity.openRoute(ParityRoute.StarMap)
                                                            }
                                                            UpstreamSlashCommandId.Status -> {
                                                                session.input = ""
                                                                parity.openRoute(ParityRoute.SystemDiagnostics)
                                                            }
                                                            UpstreamSlashCommandId.History -> {
                                                                session.input = ""
                                                                parity.openChatOverlay(ParityChatOverlay.InputHistory)
                                                            }
                                                            UpstreamSlashCommandId.Agents -> {
                                                                session.input = ""
                                                                parity.openRoute(ParityRoute.CommandCenter)
                                                            }
                                                            UpstreamSlashCommandId.Save -> {
                                                                session.input = ""
                                                                transcriptRequest = TranscriptRequest(TranscriptTool.Share)
                                                            }
                                                            UpstreamSlashCommandId.Rollback -> {
                                                                session.input = ""
                                                                parity.openRoute(ParityRoute.VaultAndConfig(VaultConfigTab.CHECKPOINTS))
                                                            }
                                                            UpstreamSlashCommandId.Palette,
                                                            UpstreamSlashCommandId.Help,
                                                            -> {
                                                                session.input = ""
                                                                parity.commandPaletteController.open()
                                                            }
                                                            UpstreamSlashCommandId.Handoff -> {
                                                                session.input = ""
                                                                parity.openRoute(ParityRoute.MessagingChannels)
                                                            }
                                                            UpstreamSlashCommandId.Title,
                                                            UpstreamSlashCommandId.Timestamps,
                                                            -> {
                                                                session.input = ""
                                                                parity.openChatOverlay(ParityChatOverlay.Timeline)
                                                            }
                                                        }
                                                    }
                                                },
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
                                                sprint.confirmSessionModel(session, activeChatProfile, confirmation, uiAuth, ::handle401)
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
            )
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
                    approvalMemberId = null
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
                    onMember = { member ->
                        if (member.isLocal && canDisplayProfile(member.profile)) {
                            approvalMemberId = member.id
                        }
                    },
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
                    savedSignedInServers =
                        activity.dashboard.servers.map { srv ->
                            PeerServerTargetOption(
                                originKey = srv.originKey,
                                displayName = srv.display.removePrefix("https://"),
                                signedIn = savedLogins?.contains(srv.originKey) == true,
                            )
                        },
                    currentServerOriginKey = api.origin.toString(),
                    onPairPeerServer =
                        if (groups.canLinkPeer(currentRoom, activity.dashboard.servers)) {
                            { targetOriginKey ->
                                try {
                                    activity.dashboard.withSavedPeerApi(targetOriginKey) { peerApi ->
                                        val peerDir = peerApi.nativeGateway.profileDirectory()
                                        val peerProfile =
                                            peerDir.defaultProfile.ifBlank { peerDir.profiles.firstOrNull().orEmpty() }
                                        if (peerProfile.isBlank()) throw ApiException("对端服务器暂无可用 Bot")
                                        groups.linkPeerMember(
                                            room = currentRoom,
                                            peerOrigin = peerApi.origin,
                                            peerProfile = peerProfile,
                                            peerGateway = peerApi.nativeGateway,
                                            savedServers = activity.dashboard.servers,
                                            hostOrigin = api.origin,
                                            handle = peerProfile,
                                            displayName = peerProfile,
                                        )
                                    }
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
                    onRevokePeerRoute =
                        if (groups.supports(currentRoom.profile, "groups.peer.revoke")) {
                            { memberId ->
                                try {
                                    groups.revokePeerMember(currentRoom, confirmed = true, memberId = memberId)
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
                                room = currentRoom,
                                draft = draft,
                                labels = groupProfileLabels,
                                canEditContext = groupCaps.canEditContext,
                                updateMembers = { roomTarget, selected, labelsMap ->
                                    groups.updateMembers(roomTarget, selected, labelsMap)
                                },
                                updateContext = { roomTarget, ctxDraft ->
                                    groups.updateContext(roomTarget, ctxDraft)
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
                            groups.updateContext(currentRoom, draft)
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
            currentRoom.members
                .firstOrNull { it.id == approvalMemberId && it.isLocal && canDisplayProfile(it.profile) }
                ?.let { member ->
                    MemberApprovalSheet(profiles, currentRoom, member) { approvalMemberId = null }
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
            val rootTab = !minimal && navigation.page == HomePage.Messages
            CompositionLocalProvider(
                LocalCapabilityManagementClient provides parity.capabilityClient,
                LocalMemoryEditorClient provides parity.memoryClient,
                LocalWebPreviewHost provides parity.webPreviewHost,
                LocalAgentDistributionClient provides agentDistributionClient,
                LocalBotProfileClient provides botProfileClient,
                LocalSubagentControlClient provides subagentControlClient,
                LocalAgentQuickPanelActions provides
                    AgentQuickPanelNavigationActions(
                        onNewChat = { target -> openBotDraft(target, pageAuth) },
                        onSwitchModel = { parity.openRoute(ParityRoute.ModelAdvanced) },
                        onOpenTasks = { target -> workspace = HermesWorkspace.Schedule(sourceProfile = target) },
                        onOpenMemory = { parity.openRoute(ParityRoute.MemoryEditor) },
                        onOpenCapabilities = { parity.openRoute(ParityRoute.Plugins) },
                        onOpenStats = { parity.openRoute(ParityRoute.Analytics) },
                        onOpenSettings = { target -> workspace = HermesWorkspace.Settings(profile = target) },
                    ),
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
                    onClose = { if (scheduleNavigation.canLeaveWorkspace()) workspace = null },
                    frame = { screen, body ->
                        if (rootTab && (screen is HermesWorkspace.Schedule || screen is HermesWorkspace.Library)) {
                            val library = screen is HermesWorkspace.Library
                            HomeFrame(
                                HomeTab.Workbench,
                                ::navigateTab,
                                reads = reads,
                                navigationPosition = homeMotion,
                                position = { workbenchMotion.value },
                                header = {
                                    Column {
                                        HomePageTabs(
                                            first = "产物",
                                            second = "定时任务",
                                            secondSelected = !library,
                                            position = { workbenchMotion.value },
                                            onSwitch = { schedule ->
                                                val owner = when (screen) {
                                                    is HermesWorkspace.Schedule -> screen.sourceProfile
                                                    is HermesWorkspace.Library -> screen.profile ?: workbenchOwner()
                                                }
                                                if (scheduleNavigation.canLeaveWorkspace()) workspace = if (schedule) HermesWorkspace.Schedule(sourceProfile = owner) else HermesWorkspace.Library(owner)
                                            },
                                        )
                                        ParityWorkbenchQuickBar(
                                            routinesUnreadCount = countRoutinesInboxUnread(sprint.routinesSnapshots, verifiedRoutes.toSet()),
                                            onOpenRoute = parity::openRoute,
                                            onOpenCommandPalette = { parity.commandPaletteController.open() },
                                        )
                                    }
                                },
                            ) {
                                val owner =
                                    when (screen) {
                                        is HermesWorkspace.Schedule -> screen.sourceProfile
                                        is HermesWorkspace.Library -> screen.profile
                                    }
                                val key = if (library) "library" else "schedule:$owner"
                                homeState.SaveableStateProvider("desk:$accountKey:$key") { body() }
                            }
                        } else {
                            body()
                        }
                    },
                ) { page ->
                    val sourceProfile =
                        when (page) {
                            is HermesWorkspace.Schedule -> page.sourceProfile
                            is HermesWorkspace.Plans -> page.profile
                            is HermesWorkspace.Library -> page.profile
                            is HermesWorkspace.Settings -> null
                        }
                    if (!canDisplayProfile(sourceProfile)) {
                        LaunchedEffect(page) { workspace = null }
                        return@WorkspaceLayer
                    }
                    when (page) {
                        is HermesWorkspace.Settings -> {
                            var settingsSelectedProfile by rememberSaveable(page.profile) { mutableStateOf(page.profile) }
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
                            val settingsServerEntries =
                                activity.dashboard.phoneSettingsEntry() +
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
                                            discoveryPending = srv.originKey !in wave2.authProvidersByOrigin,
                                            discoveryError = wave2.authDiscoveryErrors[srv.originKey],
                                            lastProvider = activity.dashboard.lastProvider(srv),
                                        )
                                    }
                            ProfileSettingsScreen(
                                store = profiles,
                                botCreator = botCreator,
                                creationModels = ::creationModels,
                                onMessageBot = { target, managed ->
                                    val section = if (managed) ConsolidatedSettingsSection.MANAGED_PROFILE else ConsolidatedSettingsSection.PROFILE
                                    openBotDraft(target, pageAuth, HermesWorkspace.Settings(target, section, page.openBot))
                                },
                                chatContract = settingsProfile?.let(chatContracts::get),
                                profile = page.profile,
                                preferences = botPreferences,
                                onBack = { workspace = null },
                                openBot = page.openBot,
                                usageMode = usageMode,
                                onUsageMode = { changeMode(it) },
                                bottom =
                                    if (!minimal && navigation.page == HomePage.Messages) {
                                        {
                                            Column {
                                                ParitySettingsHubTriggerBar(
                                                    onOpenHub = parity::openHub,
                                                    onOpenRoute = parity::openRoute,
                                                    onOpenCommandPalette = { parity.commandPaletteController.open() },
                                                )
                                                HomeNavigationBar(HomeTab.Settings, ::navigateTab, reads, homeMotion)
                                            }
                                        }
                                    } else if (!minimal) {
                                        {
                                            ParitySettingsHubTriggerBar(
                                                onOpenHub = parity::openHub,
                                                onOpenRoute = parity::openRoute,
                                                onOpenCommandPalette = { parity.commandPaletteController.open() },
                                            )
                                        }
                                    } else {
                                        null
                                    },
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
                                serverAddress = if (api.phone != null) "本机" else api.origin.toString().removeSuffix("/"),
                                connectionStatus = connectionStatus,
                                onSwitchServer = { leaveWorkspace(onSwitchServer) },
                                onClaimLegacy = onClaimLegacy?.let { claim -> { leaveWorkspace(claim) } },
                                themePreferences = activity.themePreferences,
                                storage =
                                    remember(accountKey, botPreferences, displaySettings, localSearch, workspaces, pageAuth) {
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
                                        ) { state.logged && state.authGeneration == pageAuth }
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
                                modelCatalog = settingsProfile?.let(sprint.modelCatalogs::get),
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
                                onCheckServer = if (api.phone != null) null else { key ->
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
                                    activity.dashboard.addServer(newServer)
                                    wave2.refreshServerHealth(listOf(newServer), pageAuth, force = true)
                                    Result.success(Unit)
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
                                onOpenCloudMachines = if (api.phone != null) null else {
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
                                        isSplitPane = rootTab,
                                        onBack = { workspace = null },
                                    )
                                }
                            }
                        }
                        is HermesWorkspace.Schedule ->
                            key(page.sourceProfile) {
                                val profile = page.sourceProfile ?: workbenchOwner().takeIf { rootTab }
                                if (profile == null) {
                                    ProfileSettingsLayout("定时任务", onBack = { workspace = null }) {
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
                                        { workspace = null },
                                        { handle401(pageAuth) },
                                        scheduleNavigation = scheduleNavigation,
                                        cache = scheduleCache,
                                        drafts =
                                            remember(
                                                accountKey,
                                            ) { ScheduledDraftStore(ctx.accountPreferences("scheduledDrafts", accountKey)) },
                                        initialPrompt = page.prompt,
                                        executionBot = profile,
                                        initialTaskId = page.taskId,
                                        inWorkbench = rootTab,
                                        onInquiry = { openScheduledInquiry(it, pageAuth, profile.takeIf { rootTab }) },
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
                                        catalogForProfile = { owner -> sprint.modelCatalogs[owner] },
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
                                    if (!state.logged || state.authGeneration != pageAuth) return@submit false
                                    val target = state.trackSession(id, page.profile)
                                    val qualified = profileSessionKey(page.profile, id)
                                    val dirEntry =
                                        state.directory.sessions().firstOrNull {
                                            it.sessionId == qualified || it.storedSessionId == qualified
                                        }
                                    if (dirEntry != null) {
                                        if (!dirEntry.source.isNullOrBlank()) target.sourceChannel = dirEntry.source
                                        if (dirEntry.isExternalChannel || dirEntry.isUnknownSource) target.directoryViewOnly = true
                                    } else if (target.sourceChannel.isNullOrBlank() && !target.directoryViewOnly) {
                                        target.sourceChannel = "local"
                                    }
                                    if (target.live?.createKey == key || (target.nativePending != null && target.lastCreateKey == key)) {
                                        true
                                    } else {
                                        startNative(target, text, key, attachments = emptyList(), consumeDraft = false)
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
        val selectedTransfer = forwarded?.takeIf { pageDraft == null && !minimal && accountLibrary.canRead(it.source) }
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
            val archivedKeys =
                state.directory
                    .sessions()
                    .filter { it.archived }
                    .flatMapTo(mutableSetOf()) { it.allKnownKeys() }

            fun canShareInto(target: SessionState): Boolean {
                if (!state.logged || state.authGeneration != shareAuth || !canChat(target.botProfile)) return false
                if (!canEditTarget(target) || isSessionDenied(target) || target.stale || target.placeholderSid) return false
                val room = roomSlot(target)?.let(groups::roomForDraft)
                if (room != null) return page == null && !minimal && groups.canReadRoom(room)
                if (target.hostedRoomKey != null || isExternalChannelSource(target.sourceChannel)) return false
                if (target.sessionId != null && !canListSessions(target.botProfile)) return false
                return listOfNotNull(target.sessionId, target.storedSessionId, target.confirmedRealSid).none {
                    profileSessionKey(target.botProfile, it) in archivedKeys
                }
            }

            fun canShareEntry(entry: DirectorySession): Boolean {
                val owner = entry.sessionId.sessionProfile()
                return state.logged &&
                    state.authGeneration == shareAuth &&
                    canChat(owner) &&
                    canListSessions(owner) &&
                    !entry.archived &&
                    !entry.isExternalChannel &&
                    !entry.isUnknownSource &&
                    entry.allKnownKeys().none { sprint.isPhysicalSessionDenied(owner, it) }
            }

            fun placeIncoming(
                target: SessionState,
                batch: SharedContentBatch,
            ): Boolean {
                if (page == null) {
                    return sharedContent?.place(batch.id, state, target, attachmentIntake.remainingPhotoSlots(target), ::canShareInto) ==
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
                if (target !== state.composer && state.sessions[target.key] !== target) return false
                if (!page.place(target)) return false
                return true
            }

            fun place(
                target: SessionState,
                batch: SharedContentBatch,
                stillSelected: () -> Boolean = { true },
                open: () -> Unit,
            ) {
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
            SharedContentDestination(
                sharedContent,
                page,
                state,
                attachmentStore,
                library = selectedTransfer,
                cancelLibrary = { if (pendingLibraryDraft === selectedTransfer) pendingLibraryDraft = null },
                rooms = if (minimal || page != null) emptyList() else groups.rooms.filter(groups::canReadRoom),
                currentRoom = currentRoom,
                canEdit = ::canShareInto,
                canUseEntry = ::canShareEntry,
                canDisplayProfile = ::canChat,
                newBot = nextRoute()?.takeIf { canChat(it) && groups.roomForDraft(newComposerSlot(it)) == null },
                server =
                    api.origin
                        .toString()
                        .removeSuffix("/")
                        .takeIf { activity.dashboard.servers.size > 1 },
                onNew = { profile, batch ->
                    if (canChat(profile) &&
                        groups.roomForDraft(newComposerSlot(profile)) == null &&
                        profile == nextRoute() &&
                        state.authGeneration == shareAuth
                    ) {
                        val target = state.composerFor(profile)
                        if (target.botProfile == profile && groups.roomForDraft(target.composerSlot) == null) {
                            placePrivate(target, batch)
                        }
                    }
                },
                onLocal = ::placePrivate,
                onRemote = { entry, batch ->
                    if (entry in state.directory.sessions() && canShareEntry(entry)) {
                        val target = directorySession(entry)
                        place(target, batch, { entry in state.directory.sessions() && canShareEntry(entry) }) {
                            revealDestinationChat()
                            selectDirectorySession(entry)
                        }
                    }
                },
                onGroup = { group, batch ->
                    if (page == null && !minimal && group in groups.rooms && groups.canReadRoom(group) && canChat(group.profile)) {
                        val target = draftForGroup(group)
                        place(target, batch, { group in groups.rooms && groups.canReadRoom(group) }) {
                            revealDestinationChat()
                            state.currentKey = target.key
                            persist()
                        }
                    }
                },
            )
        }
        val parityBot = state.current.botProfile?.takeIf(::canDisplayProfile) ?: primaryBot ?: "default"
        val parityBotLabel = profiles.summaries[parityBot]?.label?.takeIf(String::isNotBlank) ?: parityBot
        val parityAuthBots =
            verifiedRoutes.map { prof ->
                val label = profiles.summaries[prof]?.label?.takeIf(String::isNotBlank) ?: prof
                prof to label
            }
        val parityCmdCenterSnap =
            buildParityCommandCenterSnapshot(
                serverOrigin = api.origin.toString().trimEnd('/'),
                serverLabel = if (api.phone != null) "本机" else api.origin.host,
                activeProfile = parityBot,
                allowedProfiles = verifiedRoutes.toSet(),
                session = state.current,
                directorySessions = state.directory.sessions(),
            )
        val parityStopSubagents =
            sprint.subagentRosters[parityBot]
                .orEmpty()
                .filterNot { sprint.isPhysicalSessionDenied(parityBot, it.sessionId) }
                .map { item ->
                    ActiveStopSubagent(
                        subagentId = item.subagentId,
                        label = item.goal.ifBlank { item.subagentId },
                        status = item.status,
                    )
                }
        val parityStopProcesses =
            wave2.backgroundTasksBySession[state.current.key]
                .orEmpty()
                .map { bg ->
                    ActiveStopProcess(
                        processId = bg.taskId,
                        commandPreview = bg.prompt,
                        running = bg.pending,
                    )
                }
        val parityWorkgroups =
            groups.rooms.filter { canDisplayProfile(it.profile) && groups.canReadRoom(it) }
        val parityCurrentModel =
            sprint.sessionParameters[state.current.key]?.model?.ifBlank { null }
                ?: sprint.modelCatalogs[parityBot]?.currentModel?.ifBlank { null }
        ParityRootOverlaysHost(
            parity = parity,
            api = api,
            accountKey = accountKey,
            dashboardAccount = dashboardAccount,
            activeAccountIdentity = dashboardAccount?.storage?.identity ?: accountKey,
            activeProfile = parityBot,
            activeProfileLabel = parityBotLabel,
            authorizedBots = parityAuthBots,
            avatars = profiles.avatars,
            session = state.current,
            profiles = profiles,
            templates = templates,
            attachments = attachmentStore,
            sprint = sprint,
            wave2 = wave2,
            localeManager = activity.localeManager,
            themeV2Store = activity.themeV2Store,
            themePreferences = activity.themePreferences,
            directorySessions = state.directory.sessions(),
            commandCenterSnapshot = parityCmdCenterSnap,
            pendingInboundAction = activity.pendingParityAction,
            onConsumeInboundAction = { activity.pendingParityAction = null },
            uiAuth = state.authGeneration,
            online = profiles.directoryVerified,
            workgroupRooms = parityWorkgroups,
            projects = latestProjects,
            capabilitySnapshots = capabilitySnapshots,
            libraryArtifacts = accountLibrary.visible,
            currentModelLabel = parityCurrentModel,
            activeSubagents = parityStopSubagents,
            activeProcesses = parityStopProcesses,
            onInsertDraft = { text ->
                if (canEditTarget(state.current)) state.current.appendToDraft(text)
            },
            onSendSlashCommand = { cmd ->
                if (canEditTarget(state.current)) state.current.appendToDraft(cmd)
            },
            onOpenSession = { prof, sid -> openWorkspaceSession(id = sid, profile = prof) },
            onStopCurrentTurn = {
                val target = state.current
                target.live?.let { stop(target, it) }
            },
            onJumpToTimelineRow = { rowId ->
                if (rowId != null) requestedLocation = TimelineLocation(state.current.key, rowId)
            },
            onRestoreReadingPosition = { pos ->
                state.current.readingPosition = pos
                pos.candidates.firstOrNull()?.row?.server?.let { rid ->
                    requestedLocation = TimelineLocation(state.current.key, rid)
                }
            },
            onLoadEarlierHistory = {
                historyLoader.requestSessionHistory(state.current, force = true)
            },
            onSearchInConversation = { query ->
                if (query.isNotBlank()) {
                    historyLoader.requestSessionHistory(state.current, force = false)
                    val match =
                        state.current.displayHistory.lastOrNull {
                            it.plainText.contains(query, ignoreCase = true)
                        }
                    match?.serverId?.let { rid ->
                        requestedLocation = TimelineLocation(state.current.key, rid)
                    }
                }
            },
            onExecuteInlineEdit = { targetMsg, newText ->
                val target = state.current
                val pBot = target.botProfile?.takeIf(::canDisplayProfile) ?: parityBot
                val sid = target.sessionId
                val rowId = targetMsg.serverId
                if (!sid.isNullOrBlank() && rowId != null && rowId > 0L) {
                    val splitCheck =
                        runCatching {
                            splitCanonicalRewindAndSubmit(
                                params =
                                    JSONObject()
                                        .put("session_id", sid)
                                        .put("text", newText)
                                        .put("truncate_before_row_id", rowId),
                                expectedRevision = target.messages.size.toLong().coerceAtLeast(0L),
                                expectedGeneration = (target.live?.native?.generation ?: 0L).coerceAtLeast(0L),
                            )
                        }.getOrNull()
                    if (splitCheck?.rewindMutationParams != null) {
                        val fp =
                            target.historySessionId
                                ?.takeIf(String::isNotBlank)
                                ?.let { hsid -> historyLoader.fingerprint(profileSessionKey(pBot, hsid)) }
                        sprint.editResend(
                            session = target,
                            profile = pBot,
                            targetMsg = targetMsg,
                            newText = newText,
                            finishEdit = {},
                            authGen = state.authGeneration,
                            onRewindConfirmed = { targetId, newHeadId ->
                                applyLocalRewind(target, targetId, newHeadId)
                            },
                            onReloadHistory = { historyLoader.requestSessionHistory(target, force = true) },
                            supportsReply = {
                                state.logged &&
                                    chatContracts[pBot] == NativeChatContract.SessionAuthority &&
                                    wave2.hermesFeatures(api).structuredReply
                            },
                            onSubmitRewound = { subId, draft, submitFiles, reply ->
                                submitRewoundTurn(target, subId, draft, submitFiles, reply)
                            },
                            onHint = { target.feedback.report(SessionIssue.Rewrite, it) },
                            onUnauthorized = ::handle401,
                            expectedHistoryFingerprint = fp,
                            resolveAttachments = { verified ->
                                sprint.resolveRewindAttachments(target.key, verified, attachmentStore)
                            },
                        )
                    } else if (canEditTarget(target)) {
                        target.appendToDraft(newText)
                    }
                } else if (canEditTarget(target)) {
                    target.appendToDraft(newText)
                }
            },
            onExecuteBranchFromMessage = { targetMsg, editedDraft ->
                val target = state.current
                val sid = target.sessionId
                val rowId = targetMsg.serverId
                if (!sid.isNullOrBlank() && rowId != null && rowId > 0L) {
                    startFork(targetMsg, initialDraft = editedDraft)
                } else if (!editedDraft.isNullOrBlank() && canEditTarget(target)) {
                    target.appendToDraft(editedDraft)
                }
            },
            onAttachImageUris = { uris ->
                val target = state.current
                uris.forEach { uri -> attachmentIntake.selectRecent(target, uri) }
            },
            onPauseLocalQueue = {
                val target = state.current
                if (state.logged && (state.sessions[target.key] === target || state.composer === target)) {
                    target.saveComposer(target.queue.pauseWaiting())
                }
            },
            onResumeQueue = {
                val target = state.current
                if (sprint.serverQueueHeld[target.key] == true) {
                    sprint.resumeServerQueue(
                        session = target,
                        profile = parityBot,
                        authGen = state.authGeneration,
                        onHint = { target.queueNotice = it },
                        onUnauthorized = ::handle401,
                    )
                } else {
                    val head = target.resumableQueueHead()
                    if (head != null) {
                        composerQueueActions(
                            state = state,
                            session = target,
                            allowSend = { canChat(target.botProfile) },
                            onResumeComposer = { item ->
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    startNative(target, item.text, item.id, fromQueue = true, attachments = item.attachments)
                                }
                            },
                        ).resume(head.id)
                    }
                }
            },
            onRunSingleLocalQueued = { entryId ->
                val target = state.current
                val actions =
                    composerQueueActions(
                        state = state,
                        session = target,
                        allowSend = { canChat(target.botProfile) },
                        onResumeComposer = { item ->
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                startNative(target, item.text, item.id, fromQueue = true, attachments = item.attachments)
                            }
                        },
                    )
                val head = target.resumableQueueHead()
                if (head != null && head.id != entryId) {
                    actions.move(entryId, head.id)
                }
                actions.resume(entryId)
            },
            onRemoveLocalQueued = { entryId ->
                composerQueueActions(
                    state = state,
                    session = state.current,
                    allowSend = { canChat(state.current.botProfile) },
                ).remove(entryId)
            },
            onRetryLastError = {
                val target = state.current
                if (target.live?.native?.recoveryAction != null) {
                    retryLast(target)
                } else {
                    retryHistory(target)
                }
            },
            onRestoreRecoveredDraft = {
                val target = state.current
                if (target.input.isBlank() && target.pendingText.isNotBlank() && canEditTarget(target)) {
                    target.input = target.pendingText
                }
            },
            onInspectPartialResults = {
                retryHistory(state.current)
            },
            onCompactContext = {
                val target = state.current
                val pBot = target.botProfile?.takeIf(::canDisplayProfile)
                if (pBot != null && !target.sessionId.isNullOrBlank()) {
                    sprint.compactSession(
                        session = target,
                        profile = pBot,
                        authGen = state.authGeneration,
                        onSuccess = {
                            historyLoader.requestSessionHistory(target, force = true)
                            directoryPolling.changed(pBot)
                            sprint.refreshContextSummary(target, pBot, state.authGeneration, ::handle401)
                        },
                        onHint = { target.queueNotice = it },
                        onUnauthorized = ::handle401,
                    )
                }
            },
            onOpenAgentManagement = { prof ->
                workspace =
                    HermesWorkspace.Settings(
                        profile = prof ?: primaryBot,
                        initialSection = ConsolidatedSettingsSection.MANAGED_PROFILE,
                        openBot = true,
                    )
            },
            onExportSession = {
                transcriptRequest = TranscriptRequest(TranscriptTool.Share)
            },
            onReconnectServer = {
                retryHistory(state.current)
                directoryPolling.changed(parityBot)
            },
            onCheckUpdates = {
                val updater = AndroidUpdates.get(activity)
                if (updater != null) {
                    updater.foreground(reconnected = true)
                    android.widget.Toast.makeText(activity, "正在检查应用更新…", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    android.widget.Toast.makeText(activity, "当前版本无需应用内更新检查", android.widget.Toast.LENGTH_SHORT).show()
                }
            },
            onOpenScheduledTasks = { prof -> workspace = HermesWorkspace.Schedule(sourceProfile = prof ?: primaryBot) },
            onOpenLibrary = { prof -> workspace = HermesWorkspace.Library(profile = prof ?: primaryBot) },
            onOpenSettings = { prof -> workspace = HermesWorkspace.Settings(profile = prof ?: primaryBot) },
            onSelectBot = { target -> openBotDraft(target, state.authGeneration) },
            onNewChat = ::newChat,
            onContinueRoutineInChat = { prof, sid, reply ->
                openWorkspaceSession(id = sid, profile = prof, draft = reply, allowRoutineContinuation = true)
            },
            onSwitchServer = onSwitchServer,
            onSignOut = { endSession(state.authGeneration, null) },
            onUnauthorized = ::handle401,
        )
    }
}
