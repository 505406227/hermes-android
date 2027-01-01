package app.hermes.android

import kotlin.math.abs

/** 历史分页每页条数 */
internal const val PAGE_SIZE = 50

/** 分页漂移最多推进几页再放弃（每页 = PAGE_SIZE 条），绝不把“更新的页”前插（P1-5） */
internal const val MAX_PAGE_DRIFT_RETRIES = 4

/** 单条回声的时间窗：本地 sentAt 与服务端 timestamp 都可信时，必须在这个范围内 */
internal const val ECHO_SENT_AT_WINDOW_MS = 10L * 60 * 1000

/** 方向性比较允许的小偏差（服务端落库时间通常略晚于本地发送时刻） */
internal const val ECHO_TS_SKEW_MS = 2_000L

/** 尾部对齐最多看几条（一轮 user+assistant 足够，避免长本地尾巴误对齐） */
private const val MAX_ECHO_TAIL = 8

/**
 * 服务端消息时间戳（epoch 秒，可能带小数）→ epoch 毫秒；解析不了返回 0。
 * 只用于本地回声的尾部对齐（P2-10），不参与展示。
 */
internal fun parseSentAt(timestamp: String?): Long =
    timestamp
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.toDoubleOrNull()
        ?.let { (it * 1000.0).toLong() }
        ?: 0L

/**
 * 会话记录 → 界面消息。
 *
 * - user / assistant 有正文才要；
 * - tool 结果还原成折叠的 ToolBlock（历史本来就能渲染 Part.Tool，丢掉会让工具密集的长会话
 *   看起来“一条正文都没有”，冷启动直接落到欢迎语）；
 * - session_meta 等其余角色丢弃。
 */
internal fun mapHistory(list: List<SessionMessage>): List<ChatMsg> {
    val routes = HistoryToolRoutes()
    return list.honorHiddenRows().mapNotNull { row ->
        val resolved = routes.accept(row)
        mapHistoryMessage(resolved, routes.leading)
    }
}

/** Flat history splits a request and its results into rows. Only a steer may interrupt a batch. */
internal class HistoryToolRoutes {
    private val pending = mutableMapOf<String, ToolRoute>()
    private val writes = mutableMapOf<String, HistoryWriteProof>()
    private var batchOwner: String? = null
    private var batchHistory: String? = null
    val hasPending: Boolean get() = pending.isNotEmpty()
    var leading = true
        private set

    fun consume(
        id: String?,
        name: String?,
    ): ToolRoute? {
        val route = id?.let(pending::remove) ?: return null
        return route.takeIf { name.isNullOrBlank() || name == "工具" || name == it.wireName }
    }

    fun consumeWrite(
        id: String?,
        name: String?,
        result: Long?,
    ): HistoryWriteProof? {
        val proof = id?.let(writes::remove) ?: return null
        return proof.takeIf { name == "write_file" && result != null && result > proof.row }
    }

    fun accept(row: SessionMessage): SessionMessage {
        when {
            row.role == "tool" -> {
                if (!leading && (row.sourceOwner != batchOwner || row.sourceHistory != batchHistory)) return row
                val route = consume(row.toolCallId, row.toolName)
                val proof = consumeWrite(row.toolCallId, row.toolName, row.serverId)
                if (row.toolDevice == null) {
                    if (route != null) return row.copy(toolDevice = route.device, toolName = route.wireName)
                    if (proof != null) return row.copy(writeProof = proof)
                }
            }
            row.role == "user" && row.displayKind == "steer" -> Unit
            else -> {
                leading = false
                batchOwner = row.sourceOwner
                batchHistory = row.sourceHistory
                pending.clear()
                writes.clear()
                if (row.role == "assistant") {
                    pending.putAll(row.toolDevices)
                    writes.putAll(row.writeCalls)
                }
            }
        }
        return row
    }
}

/** Resolve just this page boundary, ignoring overlapping rows. Never retain raw calls beyond this pass. */
internal fun List<ChatMsg>.bindEarlierTools(
    older: List<SessionMessage>,
    anchor: Long?,
): List<ChatMsg> {
    val firstRow = firstOrNull { it.interjectionLabel == null } ?: return this
    val first = firstRow.parts.singleOrNull() as? Part.Tool
    if (first?.awaitsDevice != true) return this
    val expectedOwner = firstRow.sourceOwner
    val expectedHistory = firstRow.sourceHistory
    val routes = HistoryToolRoutes()
    for (row in older) {
        if (anchor != null && row.serverId != null && row.serverId >= anchor) break
        if (row.role != "hidden" && (row.sourceOwner != expectedOwner || row.sourceHistory != expectedHistory)) return this
        routes.accept(row)
    }
    if (routes.leading) return this
    val copy = toMutableList()
    for ((index, message) in withIndex()) {
        if (message.interjectionLabel != null) continue
        val tool = message.parts.singleOrNull() as? Part.Tool ?: break
        if (!tool.awaitsDevice ||
            message.sourceOwner != expectedOwner ||
            message.sourceHistory != expectedHistory ||
            tool.sourceOwner != expectedOwner ||
            tool.sourceHistory != expectedHistory
        ) {
            break
        }
        val route = routes.consume(tool.callId, tool.name)?.takeIf { tool.device == null }
        val proof = routes.consumeWrite(tool.callId, tool.name, tool.serverMessageId)
        val resolved =
            tool.copy(
                name = route?.wireName ?: tool.name,
                device = route?.device ?: tool.device,
                awaitsDevice = false,
                writeProof = proof.takeIf { route == null && tool.device == null },
            )
        copy[index] = message.copy(parts = listOf(resolved))
    }
    return copy
}

/** A latest-page refresh can drop the request at its left edge. Only copy provenance for the very same server result. */
internal fun List<ChatMsg>.retainToolOrigins(previous: List<ChatMsg>): List<ChatMsg> {
    if (previous.isEmpty()) return this
    val awaiting = mutableMapOf<Long, Int>()
    for ((index, message) in withIndex()) {
        if (message.interjectionLabel != null) continue
        val tool = message.parts.singleOrNull() as? Part.Tool ?: break
        if (!tool.awaitsDevice) break
        if (message.serverId != null && tool.device == null) awaiting[message.serverId] = index
    }
    if (awaiting.isEmpty()) return this
    var result: MutableList<ChatMsg>? = null
    for (old in previous) {
        val index = awaiting.remove(old.serverId ?: continue) ?: continue
        val source = old.parts.singleOrNull() as? Part.Tool ?: continue
        val targetRow = this[index]
        val target = targetRow.parts.single() as Part.Tool
        if (old.sourceOwner != targetRow.sourceOwner ||
            old.sourceHistory != targetRow.sourceHistory ||
            source.sourceOwner != target.sourceOwner ||
            source.sourceHistory != target.sourceHistory
        ) {
            continue
        }
        if (source.callId != target.callId || (target.name != "工具" && source.name != target.name)) continue
        val route = ToolRoute.verified(source.name, source.device)
        val restored =
            when {
                route != null -> target.copy(device = route.device, name = route.wireName)
                source.writeProof != null && !source.awaitsDevice && source.result == target.result ->
                    target.copy(writeProof = source.writeProof, awaitsDevice = false)
                else -> continue
            }
        if (result == null) result = toMutableList()
        result[index] = this[index].copy(parts = listOf(restored))
        if (awaiting.isEmpty()) break
    }
    return result ?: this
}

internal val ChatMsg.interjectionLabel: String?
    get() =
        parts
            .filterIsInstance<Part.Note>()
            .firstOrNull {
                it.text == INTERJECT_LABEL || it.text == "插话结果未确认"
            }?.text

// Older responses may contain only the model-facing copy. Only unwrap an explicitly typed, whole steer.
internal fun storedInterjection(content: String): String? {
    val text = content.trim()
    val start =
        "[OUT-OF-BAND USER MESSAGE — a direct message from the user, delivered once at this position; " +
            "not tool output and not a new delivery when replayed from conversation history]\n"
    val end = "\n[/OUT-OF-BAND USER MESSAGE]"
    if (!text.startsWith(start) || !text.endsWith(end)) return null
    return text.substring(start.length, text.length - end.length).trim().takeIf(String::isNotEmpty)
}

private fun mapHistoryMessage(
    m: SessionMessage,
    awaitsDevice: Boolean,
): ChatMsg? {
    if (m.role == "hidden") return null
    m.delegationNoticeMessage()?.let { return it.copy(sourceOwner = m.sourceOwner, sourceHistory = m.sourceHistory) }
    val text = m.content.trim()
    val sentAt = parseSentAt(m.timestamp)
    return when (m.role) {
        "user" ->
            if (text.isEmpty() && m.attachmentNames.isEmpty() && m.attachmentIds.isEmpty() && !m.hasHiddenOriginalAttachments) {
                null
            } else {
                val body = if (text.hasDelegationBatchHeader()) m.content else text
                val parts =
                    buildList {
                        if (body.isNotEmpty()) add(Part.Text(body))
                        if (m.displayKind == "steer") add(Part.Note(INTERJECT_LABEL))
                    }
                ChatMsg(
                    "user",
                    parts,
                    serverId = m.serverId,
                    sentAt = sentAt,
                    attachmentNames = m.attachmentNames,
                    attachmentIds = m.attachmentIds,
                    hasHiddenOriginalAttachments = m.hasHiddenOriginalAttachments,
                    structuredSearchText = m.structuredSearchText,
                    photoPreview = m.photoPreview,
                    inputFilesDigest = m.inputFilesDigest,
                    messageUid = m.messageUid,
                    reactions = m.reactions,
                    replyTo = m.replyTo,
                    partialUserInput = m.truncated,
                    sourceOwner = m.sourceOwner,
                    sourceHistory = m.sourceHistory,
                )
            }
        "assistant" -> {
            val parts =
                buildList {
                    if (m.reasoning.isNotBlank() && m.orderedParts.none { it is Part.Reasoning }) {
                        add(Part.Reasoning(0, m.reasoning, sentAt, done = true))
                    }
                    if (m.orderedParts.isNotEmpty()) {
                        addAll(m.orderedParts)
                    } else if (text.isNotEmpty()) {
                        add(Part.Text(text))
                    }
                }
            if (parts.isEmpty()) {
                null
            } else {
                ChatMsg(
                    "assistant",
                    parts,
                    serverId = m.serverId,
                    sentAt = sentAt,
                    structuredSearchText = m.structuredSearchText,
                    completedReply = !m.truncated,
                    reactions = m.reactions,
                    messageUid = m.messageUid,
                    sourceOwner = m.sourceOwner,
                    sourceHistory = m.sourceHistory,
                )
            }
        }
        "tool" -> {
            val name = m.toolName?.takeIf { it.isNotBlank() } ?: "工具"
            val fallbackOutcome =
                if (m.toolStatus == null && !m.truncated) {
                    classifyNativeToolOutcome(name, text, verdict = m.toolFailed)
                } else {
                    null
                }
            val failed = fallbackOutcome?.countsAsFailed ?: m.toolFailed ?: false
            val status = m.toolStatus ?: fallbackOutcome?.wireStatus ?: if (failed) "failed" else "completed"
            ChatMsg(
                "assistant",
                listOf(
                    Part.Tool(
                        callId = m.toolCallId?.takeIf { it.isNotBlank() } ?: m.serverId?.let { "msg:$it" }.orEmpty(),
                        name = name,
                        status = status,
                        preview = "",
                        result = text,
                        durationMs = 0L,
                        failed = failed,
                        open = false,
                        serverMessageId = m.serverId,
                        truncated = m.truncated,
                        device = m.toolDevice,
                        awaitsDevice = awaitsDevice,
                        writeProof = m.writeProof,
                        sourceOwner = m.sourceOwner,
                        sourceHistory = m.sourceHistory,
                    ),
                ),
                serverId = m.serverId,
                sentAt = sentAt,
                sourceOwner = m.sourceOwner,
                sourceHistory = m.sourceHistory,
            )
        }
        else -> null
    }
}

/** Dashboard 历史页保留物理行数，供调用方按 offset 继续读取。 */
data class HistoryPage(
    val messages: List<SessionMessage>,
    val hasMore: Boolean,
)

/**
 * Pure local rewind state transition on SessionState (called by MainActivity.applyLocalRewind).
 * Preserves earlier pages & earlier hidden raw IDs below [targetMessageId], releases loadingMore
 * via loadMoreToken bump, and preserves reachedBeginning iff a non-empty prefix remains.
 */
internal fun SessionState.applyLocalRewindState(
    targetMessageId: Long,
    newHeadId: Long?,
) {
    val pruned = pruneMessagesForRewind(messages, targetMessageId, newHeadId)
    val cutoff = newHeadId ?: (targetMessageId - 1L)
    val baseRawIds = knownRawServerIds.ifEmpty { messages.mapNotNull { it.serverId }.toSet() }
    val keptRawIds = baseRawIds.filterTo(LinkedHashSet()) { it < targetMessageId && it <= cutoff }
    val retainedBeginning = reachedBeginning && (keptRawIds.isNotEmpty() || pruned.isNotEmpty())

    historyEpoch++
    historyRequestToken++
    loadMoreToken++
    loadingMore = false
    replaceHistoryOnNextFetch = true
    historyRequest = null
    historyRetrying = false
    messages = pruned
    cachedPreview = pruneMessagesForRewind(cachedPreview, targetMessageId, newHeadId)
    pruneInProcessCardScopes()
    awaitingEarlierReply = false
    appliedHistory = null
    knownRawServerIds = keptRawIds
    if (pruned.isEmpty()) earlierRawNonIdCount = 0
    serverLoaded = maxOf(keptRawIds.size + earlierRawNonIdCount, knownServerCount(pruned))
    reachedBeginning = retainedBeginning
    noMore = retainedBeginning
    historyError = null
}

/** Reset all pagination cursors when switching/clearing transcript. */
internal fun SessionState.resetHistoryPaginationState() {
    loadMoreToken++
    loadingMore = false
    replaceHistoryOnNextFetch = false
    knownRawServerIds = emptySet()
    earlierRawNonIdCount = 0
    serverLoaded = 0
    reachedBeginning = false
    noMore = false
}

/** Pure predicate gating whether a cached preview may be shown/applied for [this] session. */
internal fun SessionState.canShowCachedPreview(): Boolean =
    !previewUnavailable &&
        live == null &&
        nativePending == null &&
        messages.none { it.serverId == null } &&
        (awaitingHistory || awaitingEarlierReply)

/** A cached or indexed page may precede window merging. Keep wire offsets and tool boundaries intact. */
internal fun List<SessionMessage>.honorHiddenRows(): List<SessionMessage> {
    if (size < 2 || none { it.role == "hidden" && it.serverId != null }) return this
    val hidden = filter { it.role == "hidden" }.mapNotNullTo(mutableSetOf()) { it.serverId }
    if (none { it.role != "hidden" && it.serverId in hidden }) return this
    return map { row ->
        if (row.role != "hidden" && row.serverId in hidden) SessionMessage("hidden", "", serverId = row.serverId) else row
    }
}

/** Collapse repeated physical rows before projection. Hidden wins regardless of wire order. */
private fun HistoryPage.physicalRows(): List<SessionMessage> {
    if (messages.isEmpty()) return messages
    var hasNullId = false
    var hasHidden = false
    var sortedUnique = true
    var prevId = Long.MIN_VALUE
    var seenFirstId = false
    for (row in messages) {
        if (row.role == "hidden") {
            hasHidden = true
            sortedUnique = false
        }
        val id = row.serverId
        if (id == null) {
            hasNullId = true
            sortedUnique = false
        } else if (sortedUnique) {
            if (seenFirstId && id <= prevId) sortedUnique = false
            prevId = id
            seenFirstId = true
        }
        if (hasHidden && hasNullId) break
    }
    if (!hasHidden && sortedUnique && !hasNullId) return messages
    val byId = HashMap<Long, SessionMessage>(messages.size)
    for (row in messages) {
        val id = row.serverId ?: continue
        if (byId[id]?.role != "hidden") byId[id] = row
    }
    // Preserve the position of legacy rows lacking an ID.
    if (hasNullId) {
        return messages.mapNotNull { row -> row.serverId?.let { byId.remove(it) } ?: row.takeIf { it.serverId == null } }
    }
    return byId.values.sortedBy { it.serverId }
}

/** An earlier page may contain filtered rows, so its raw count is not a visible split point. */
private fun mergeLegacyReplay(
    rows: List<ChatMsg>,
    local: List<ChatMsg>,
): List<ChatMsg> {
    val end = local.indexOfLast { it.localSubmissionId == null && it.nativeFailure == null } + 1
    val start = end - rows.size
    if (start >= 0 && rows.indices.all { sameMessageForStitch(rows[it], local[start + it]) }) {
        return local.take(start) + mergeHistoryPages(rows, local.drop(start)).messages
    }
    return mergeHistoryPages(rows, local).messages
}

internal fun SessionState.applyLatestPage(
    page: HistoryPage,
    replaceExisting: Boolean = false,
    clearConfirmedOnEmpty: Boolean = false,
) {
    val raw = page.physicalRows()
    val rawIds = HashSet<Long>(raw.size)
    var first: Long? = null
    var rawNonIdCount = 0
    for (item in raw) {
        val id = item.serverId
        if (id == null) {
            rawNonIdCount++
        } else {
            rawIds.add(id)
            if (first == null || id < first) first = id
        }
    }
    val previous = knownRawServerIds
    // A restored preview alone carries no proof that the client paged through a contiguous window.
    val last = knownRawServerIds.maxOrNull()
    val gap = page.hasMore && first != null && last != null && first > last
    val reset = replaceExisting || gap || !page.hasMore
    val earlier =
        if (reset) {
            emptySet()
        } else {
            previous.filterTo(LinkedHashSet()) { first == null || it < first }
        }
    val fetched = mapHistory(raw)
    val rows = if (reset) fetched else fetched.retainToolOrigins(messages)
    val visible = rows.mapNotNull { it.serverId }.toSet()
    val removed = previous - earlier - rawIds
    val stale =
        messages.mapNotNull { it.serverId }.filterTo(mutableSetOf()) { id ->
            id !in rawIds && (reset || first != null && id >= first)
        }
    val evicted = (rawIds - visible) + removed + stale
    val clear = clearConfirmedOnEmpty && raw.isEmpty() && !page.hasMore
    if (reset || removed.isNotEmpty()) {
        // A reply using a now-obsolete offset must neither restore the old tail nor unlock a newer load.
        loadMoreToken++
        loadingMore = false
    }
    messages =
        when {
            replaceExisting -> rows
            clear && live == null && nativePending == null -> emptyList()
            !reset && rawIds.isEmpty() && earlierRawNonIdCount > 0 -> mergeLegacyReplay(rows, messages)
            else -> mergeHistoryWindow(rows, messages, evicted, first, page.hasMore).messages
        }
    forkPreview = emptyList()
    awaitingEarlierReply =
        page.hasMore &&
        rows.isNotEmpty() &&
        rows.all { it.delegationNoticePart()?.isBackgroundFailure() == false } &&
        messages.none { it.replyBodyForActions() != null }
    cachedPreview =
        if (reset || !awaitingEarlierReply) {
            emptyList()
        } else {
            cachedPreview
                .filterNot { it.serverId != null && it.serverId in evicted }
                .takeIf { preview -> preview.any { it.replyBodyForActions() != null } }
                .orEmpty()
        }
    previewUnavailable = false
    reconcileLiveInput(evicted)
    pruneInProcessCardScopes()
    knownRawServerIds = earlier + rawIds
    if (reset) earlierRawNonIdCount = 0
    serverLoaded = knownRawServerIds.size + earlierRawNonIdCount + rawNonIdCount
    reachedBeginning = !page.hasMore || (!reset && reachedBeginning)
    noMore = reachedBeginning
    historyError = null
}

internal fun DirectorySession.transcriptFingerprint() = TranscriptFingerprint(storedSessionId, lastActiveAt, messageCount)

/**
 * “加载更早”状态机读写的会话字段。
 * 抽成接口是为了让状态机能在普通单测里用朴素变量驱动，不依赖 Compose 运行时。
 */
interface LoadMoreHost {
    var loadingMore: Boolean
    var noMore: Boolean
    var serverLoaded: Int
    var messages: List<ChatMsg>

    var reachedBeginning: Boolean
        get() = noMore
        set(value) {
            noMore = value
        }

    var knownRawServerIds: Set<Long>
        get() = messages.mapNotNull { it.serverId }.toSet()
        set(_) {}

    var earlierRawNonIdCount: Int
        get() = 0
        set(_) {}
}

/**
 * 返回页是否**不是严格更老**：最老一条 ≥ 本地锚点说明 offset 漂移（期间服务端新增
 * 恰好为 PAGE_SIZE 整数倍时，返回页最老 id 会==锚点），这一页整页都落在本地窗口之内，
 * 必须丢弃重试，不能前插，也不能据此判“到底”。
 * 任一侧没有 id 时无法判断，返回 false（保持旧行为，由 serverId 去重兜底）。
 */
internal fun pageDriftedPastAnchor(
    pageOldestId: Long?,
    anchorId: Long?,
): Boolean = pageOldestId != null && anchorId != null && pageOldestId >= anchorId

/**
 * 到顶下拉加载更早一页（B2 状态机）：成功、失败、协程取消都在 finally 复位 loadingMore。
 * 返回 true 表示确实插入了更早的消息（调用方据此恢复滚动位置）。
 * 是否到底只看服务端 hasMore（或空页），不再用条数猜。
 *
 * offset 漂移（P1-5）：offset 是“从最新往回数”，期间服务端新增 d 条消息会让整页后移。
 * d≥PAGE_SIZE 时返回页比本地锚点还新，mergeOlder 找不到接缝 → 整页前插（重复+乱序），
 * 或者整页判重 → noMore=true（更早历史本进程内再也拉不出）。
 * 这里先判断漂移：丢弃该页、offset 推进一页重试（最多 [MAX_PAGE_DRIFT_RETRIES] 次）；
 * 仍漂移就推进 offset 后放弃本次（不置 noMore），下次继续往更早翻。
 */
internal suspend fun runLoadMore(
    host: LoadMoreHost,
    fetch: suspend (offset: Int) -> HistoryPage?,
    pageSize: Int = PAGE_SIZE,
    stillValid: () -> Boolean = { true },
    stillOwnsLock: () -> Boolean = { true },
    onEvictHidden: (Set<Long>) -> Unit = {},
): Boolean {
    if (host.loadingMore || host.noMore || !stillValid()) return false
    val session = host as? SessionState
    val token = session?.loadMoreToken

    fun ownsLoad() = session?.loadMoreToken == token && stillOwnsLock()
    var offset = host.serverLoaded
    host.loadingMore = true
    try {
        var driftRetries = 0
        while (true) {
            // 失败返回 null：不动 messages/noMore，保持可重试
            // （401 已在 fetch 里回登录页，取消异常原样抛给调用方）
            val page = fetch(offset) ?: return false
            if (!stillValid() || !ownsLoad() || host.noMore) return false
            if (page.messages.isEmpty()) {
                // 成功但没数据：确实到底了
                host.reachedBeginning = true
                host.noMore = true
                return false
            }
            // 锚点 = 本地最老的一条带 serverId 的消息（列表头部）；
            // 先按原始页撤回 hidden 及映射丢弃的同号行（含正文与 cachedPreview），再判定偏移漂移。
            val anchorId = host.knownRawServerIds.minOrNull() ?: host.messages.firstNotNullOfOrNull { it.serverId }
            val raw = page.physicalRows()
            val rawPageIds = raw.mapNotNull { it.serverId }.toSet()
            val known = host.knownRawServerIds.ifEmpty { host.messages.mapNotNull { it.serverId }.toSet() }
            val mapped = mapHistory(raw)
            val hiddenOrDroppedIds = rawPageIds - mapped.mapNotNull { it.serverId }.toSet()
            if (hiddenOrDroppedIds.isNotEmpty()) {
                val filteredHost = host.messages.filterNot { it.serverId != null && it.serverId in hiddenOrDroppedIds }
                if (filteredHost.size != host.messages.size) {
                    host.messages = filteredHost
                    session?.pruneInProcessCardScopes()
                }
                onEvictHidden(hiddenOrDroppedIds)
            }
            val pageOldestId = rawPageIds.minOrNull()
            if (pageDriftedPastAnchor(pageOldestId, anchorId)) {
                if (driftRetries < MAX_PAGE_DRIFT_RETRIES) {
                    driftRetries++
                    offset += pageSize.coerceAtLeast(1)
                    continue
                }
                // 推进 offset 让下次能继续往更早翻；绝不 noMore（更早历史必须还能拉）
                host.serverLoaded = maxOf(host.serverLoaded, offset)
                return false
            }
            // Restored rows outside the confirmed window are not an anchor. Replace them as their page arrives.
            val (unverified, original) =
                host.messages.partition { row ->
                    val id = row.serverId
                    id != null && anchorId != null && id < anchorId && id !in known
                }
            val prefix =
                unverified.filter { row ->
                    page.hasMore && (pageOldestId == null || requireNotNull(row.serverId) < pageOldestId)
                }
            val bound = original.bindEarlierTools(raw, original.firstNotNullOfOrNull { it.serverId })
            val fresh = mergeOlder(mapped, bound).filter { it.serverId == null || it.serverId !in known }
            if (fresh.isNotEmpty() || unverified.isNotEmpty() || bound !== original) {
                host.messages = prefix + fresh + bound
                session?.pruneInProcessCardScopes()
            }
            val updated = known + rawPageIds
            val nonIdCount = raw.count { it.serverId == null }
            host.knownRawServerIds = updated
            host.earlierRawNonIdCount += nonIdCount
            // A concurrent page-zero refresh may already have extended the opposite end.
            host.serverLoaded =
                maxOf(
                    host.serverLoaded + (updated.size - known.size) + nonIdCount,
                    offset + raw.size,
                    updated.size + host.earlierRawNonIdCount,
                )
            if (!page.hasMore) {
                host.reachedBeginning = true
                host.noMore = true
            }
            if (fresh.isNotEmpty()) return true
            if (!page.hasMore || driftRetries >= MAX_PAGE_DRIFT_RETRIES) return false
            driftRetries++
            offset = host.serverLoaded
        }
    } finally {
        // 切换 historySessionId 仍需解锁当前代际的 loadingMore；仅在跨撤权代际作废时不动新代际锁
        if (ownsLoad()) host.loadingMore = false
    }
}

/**
 * 拼接更早一页：在返回页里找到当前列表第一条，它之后的部分是重叠的旧内容，丢掉。
 * offset 是从最新往回数，期间来了新消息会整体后移，这样合并最稳。
 *
 * 定位优先用服务端 id（重复文本不会错切）；两侧都没有 id 时才退回文本，
 * tool-only 消息没有正文，用 callId 列表定位（P1-3）。
 */
internal fun mergeOlder(
    mapped: List<ChatMsg>,
    cur: List<ChatMsg>,
): List<ChatMsg> {
    val anchor = cur.firstNotNullOfOrNull { it.serverId }
    if (anchor != null && mapped.any { it.serverId != null }) {
        return mapped.takeWhile { it.serverId == null || it.serverId < anchor }
    }
    val head = cur.firstOrNull() ?: return mapped
    val cut = mapped.indexOfFirst { sameMessageForStitch(it, head) }
    return if (cut >= 0) mapped.take(cut) else mapped
}

/** 拼接旧页时的“同一条消息”判据：id 优先，其次正文，最后 tool-only 的 callId */
internal fun sameMessageForStitch(
    a: ChatMsg,
    b: ChatMsg,
): Boolean {
    if (a.serverId != null || b.serverId != null) return a.serverId == b.serverId
    if (a.role != b.role || b.localSubmissionId != null || !a.sameInputKind(b)) return false
    if (a.role == DELEGATION_NOTICE_ROLE) return a.sameDelegationNotice(b)
    if (a.plainText.isNotBlank() || b.plainText.isNotBlank()) return a.plainText == b.plainText
    val ids = a.toolCallIds
    return ids.isNotEmpty() && ids == b.toolCallIds
}

/**
 * 历史合并结果：合并后的列表 + “服务端已知条数”（下一次 loadMore 的 offset）。
 * offset 语义是从最新往回数，所以只数带 serverId 的消息，本地未回显的用户气泡不算。
 */
internal data class MergedHistory(
    val messages: List<ChatMsg>,
    val serverLoaded: Int,
)

/** 已从服务端拉到、带 id 的消息条数（offset 基准） */
internal fun knownServerCount(list: List<ChatMsg>): Int = list.count { it.serverId != null }

/**
 * 本地消息是否是与服务端历史重复的“回声”（P2-10）。判据只有 role + 正文（或 tool-only 的
 * callId），绝不按“任意位置包含”折叠。正文为空且没有 callId 的本地消息（错误块/注记）
 * 永远不算回声。
 */
private fun sameEchoTail(
    fetched: ChatMsg,
    local: ChatMsg,
): Boolean {
    if (local.serverId != null || local.localInterjectionOf != null || fetched.serverId == null || local.nativeFailure != null) return false
    if (local.localSubmissionId != null || !local.sameInputKind(fetched)) return false
    if (local.nativeAdmissionId != null && fetched.nativeAdmissionId != local.nativeAdmissionId) return false
    if (fetched.role != local.role) return false
    if (fetched.messageUid != null && local.messageUid != null && fetched.messageUid != local.messageUid) return false
    val ft = fetched.plainText
    val lt = local.plainText
    if (ft.isNotBlank() || lt.isNotBlank()) return ft == lt
    return ft.isBlank() && lt.isBlank() && local.toolCallIds.isNotEmpty() && local.toolCallIds == fetched.toolCallIds
}

/**
 * 方向性时间判据：服务端副本不能比本地这一段旧（允许 [ECHO_TS_SKEW_MS] 的小偏差）。
 * 任一侧时间戳不可信（<=0）时返回 true —— 由“同文块在本地唯一”这条判据兜底。
 */
private fun sameEchoTime(
    fetched: ChatMsg,
    local: ChatMsg,
): Boolean {
    if (fetched.messageUid != null && local.messageUid != null) return fetched.messageUid == local.messageUid
    if (fetched.sentAt <= 0L || local.sentAt <= 0L) return true
    if (abs(fetched.sentAt - local.sentAt) > ECHO_SENT_AT_WINDOW_MS) return false
    return fetched.sentAt + ECHO_TS_SKEW_MS >= local.sentAt
}

/**
 * 丢掉“服务端已有同一份”的本地回声（P2-10）。
 *
 * 只认**连续整段**对齐：本地 null-id 序列里与服务端末尾 n 条 role+正文完全一致的一段。
 * - n≥2：必须同时满足“这一段在本地只出现一次”+“服务端时间不早于本地”，
 *   同文多轮（本地连发两次同样的话）无法判断服务端收录的是哪一轮 —— 宁可重复，绝不吞掉最新一轮；
 * - n==1 太容易误判：只认正尾部，两侧 sentAt 都可信、在 10 分钟窗口内，且服务端副本不旧于本地
 *   （用户刚发的同文本重发，服务端那条是旧的，必须保留）。
 * 对不上的一律保留 —— 宁可重复显示，也绝不吞掉用户刚发/未确认的消息。
 */
internal fun dropEchoedLocalTail(
    fetched: List<ChatMsg>,
    local: List<ChatMsg>,
): List<ChatMsg> {
    if (fetched.isEmpty() || local.isEmpty()) return local
    val max = minOf(fetched.size, local.size, MAX_ECHO_TAIL)
    // 优先找最长的一段连续回声（≥2 条 = 一整轮对话，误判概率极低）。
    // 允许这段出现在本地 null-id 序列的任意位置：服务端刷新落后时，回声后面
    // 可能还跟着用户刚发的新消息，只按“正尾部”对齐会留下可见的重复回合。
    // 仍然只认“连续整段”，绝不按“任意位置出现过同文本”折叠。
    for (n in max downTo 2) {
        val block = fetched.takeLast(n)
        val starts = blockStarts(block, local, n)
        // 同文块在本地出现多次 = 分不清服务端收录的是哪一轮：整段保留（p09d）
        if (starts.size != 1) continue
        val start = starts[0]
        // 方向性时间比较：服务端副本比本地这一段旧，说明是用户刚重发的同文消息，不能删
        if ((0 until n).any { i -> !sameEchoTime(block[i], local[start + i]) }) continue
        return ArrayList<ChatMsg>(local.size - n).apply {
            addAll(local.subList(0, start))
            addAll(local.subList(start + n, local.size))
        }
    }
    // 单条太容易误判：只认正尾部，且服务端副本必须不旧于本地并在时间窗内。
    if (max >= 1 && sameEchoTail(fetched.last(), local.last())) {
        val f = fetched.last()
        val l = local.last()
        if (f.messageUid != null &&
            f.messageUid == l.messageUid ||
            f.sentAt > 0L &&
            l.sentAt > 0L &&
            sameEchoTime(f, l)
        ) {
            return local.dropLast(1)
        }
    }
    return local
}

/** 在 local 里找与 block 逐条对齐的所有连续片段起点（同文多轮时会有多个） */
private fun blockStarts(
    block: List<ChatMsg>,
    local: List<ChatMsg>,
    n: Int,
): List<Int> {
    val out = ArrayList<Int>(1)
    for (start in 0..local.size - n) {
        var ok = true
        for (i in 0 until n) {
            if (!sameEchoTail(block[i], local[start + i])) {
                ok = false
                break
            }
        }
        if (ok) out.add(start)
    }
    return out
}

/**
 * 恢复历史与本地已有消息的合并（纯函数，P1-3/P1-7）。
 *
 * 判重只看服务端 id：
 * - 本地消息有 serverId 且出现在新页里 → 是同一批历史，丢掉本地副本；
 * - 本地消息有 serverId 但不在新页里 → 是更早的分页，必须排在最新页之前；
 * - 本地消息 serverId=null（刚发/未确认/注记）→ 绝不参与“已存在”判定：
 *   先按“尾部连续对齐”丢掉已被服务端收录的本地回声（P2-10），其余原序接在最后。
 */
internal fun mergeHistoryPages(
    fetched: List<ChatMsg>,
    local: List<ChatMsg>,
    evictedServerIds: Set<Long> = emptySet(),
): MergedHistory = mergeHistoryWindow(fetched, local, evictedServerIds, null, true)

internal fun mergeHistoryWindow(
    fetched: List<ChatMsg>,
    local: List<ChatMsg>,
    evictedServerIds: Set<Long>,
    rawPageMinServerId: Long?,
    pageHasMore: Boolean,
): MergedHistory {
    val fetchedIds = HashSet<Long>(fetched.size)
    var fetchedServerCount = 0
    for (row in fetched) {
        val id = row.serverId ?: continue
        fetchedIds.add(id)
        fetchedServerCount++
    }
    var droppedAny = false
    for (row in local) {
        val id = row.serverId ?: continue
        if (id in evictedServerIds ||
            (id !in fetchedIds && (!pageHasMore || rawPageMinServerId != null && id >= rawPageMinServerId))
        ) {
            droppedAny = true
            break
        }
    }
    val available =
        if (!droppedAny) {
            local
        } else {
            local.filterNot { row ->
                val id = row.serverId ?: return@filterNot false
                id in evictedServerIds ||
                    (id !in fetchedIds && (!pageHasMore || rawPageMinServerId != null && id >= rawPageMinServerId))
            }
        }
    val update = available.matchNativeTurns(fetched)
    val activeLocal = update.local.reconcileReplyStorage(fetched)
    if (fetched.isEmpty()) return MergedHistory(activeLocal, knownServerCount(activeLocal))
    if (activeLocal.isEmpty()) return MergedHistory(fetched, fetchedServerCount)
    val remaining = activeLocal.withoutPersistedDelegationEchoes(fetched)
    // 服务端一条 id 都没给（极老版本/异常响应）：没有可靠判据，退回按前缀文本对齐，
    // 只做“整段重叠”的拼接，绝不按“任意位置出现过”折叠（那会吞掉用户重发的同文本消息）。
    if (fetchedIds.isEmpty()) return MergedHistory(mergeWithoutIds(fetched, remaining), 0)
    val older = ArrayList<ChatMsg>()
    val unknown = ArrayList<ChatMsg>()
    val seenOlder = HashSet<Long>()
    remaining.forEach { item ->
        val id = item.serverId
        when {
            id == null -> unknown.add(item)
            id !in fetchedIds && id !in evictedServerIds && seenOlder.add(id) -> older.add(item)
            else -> Unit
        }
    }
    // 本地 null-id 尾部如果是服务端历史的回声，丢掉它（刷新/冷启动不显示两份）
    val keptUnknown = dropEchoedLocalTail(fetched, unknown)
    var richById: HashMap<Long, ChatMsg>? = null
    for (item in activeLocal) {
        val id = item.serverId ?: continue
        if (id in evictedServerIds) continue
        val isRich =
            item.nativeFailure != null ||
                item.parts.any {
                    it is Part.Reasoning || it is Part.Subagent || it is Part.Interim || it is Part.DelegationNotice
                }
        if (isRich) {
            val map = richById ?: HashMap<Long, ChatMsg>().also { richById = it }
            map[id] = item
        }
    }
    val projected =
        fetched.map { row ->
            // Never copy the verified owner onto richer cached text, files or a tool with a matching ID.
            // A fresh physical row is already a complete source for the replacement owner.
            val previousTool = update.tools[row.serverId]
            if (previousTool != null &&
                (previousTool.sourceOwner != row.sourceOwner || previousTool.sourceHistory != row.sourceHistory)
            ) {
                return@map row
            }
            val known = richById?.get(row.serverId) ?: return@map update.restoreTool(row)
            if (known.sourceOwner != row.sourceOwner || known.sourceHistory != row.sourceHistory) return@map row
            row.authoritativeReplyOver(known)?.let { return@map it }
            val notice = known.delegationNoticePart()
            when {
                row.isSparseProjectionOf(known) -> known
                notice == null && known.role == row.role -> known
                else -> row
            }
        }
    return MergedHistory((older + projected + keptUnknown).positionNativeFailures(activeLocal), older.size + fetchedServerCount)
}

/**
 * 无 serverId 时的兜底合并：只在“整段前缀/后缀完全对齐”时去重，其余一律保留。
 * 不实现“local 的每条在 fetched 任意位置出现过就丢”——同文本重发会被误吞（P1-3）。
 */
internal fun mergeWithoutIds(
    fetched: List<ChatMsg>,
    local: List<ChatMsg>,
): List<ChatMsg> {
    fun same(
        a: ChatMsg,
        b: ChatMsg,
    ) = if (a.role == DELEGATION_NOTICE_ROLE) {
        a.sameDelegationNotice(b)
    } else {
        b.localSubmissionId == null && a.role == b.role && a.sameInputKind(b) && a.plainText == b.plainText
    }
    val max = minOf(fetched.size, local.size)
    for (n in max downTo 1) {
        if ((0 until n).all { i -> same(fetched[fetched.size - n + i], local[i]) }) {
            return fetched + local.drop(n)
        }
    }
    for (n in max downTo 1) {
        if ((0 until n).all { i -> same(fetched[i], local[i]) }) {
            return fetched + local.drop(n)
        }
    }
    return fetched + local
}

/** Keep transport errors out of the conversation. */
internal fun historyErrorMessage(
    httpCode: Int,
    @Suppress("UNUSED_PARAMETER") detail: String?,
): String =
    when (httpCode) {
        401 -> "请重新登录"
        403 -> "暂时无法查看这段对话"
        429 -> "服务正忙，稍后再试"
        else -> "暂时无法读取历史消息"
    }
