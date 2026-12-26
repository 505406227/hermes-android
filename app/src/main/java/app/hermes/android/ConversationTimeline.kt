package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToLong

internal const val TIMELINE_PREVIEW_MAX_CHARS = 120
internal const val TIMELINE_PAGE_LIMIT = 500
internal const val TIMELINE_PREFETCH_HEAD_MARGIN = 4
private const val TIMELINE_CACHE_TTL_MS = 60_000L
private const val TIMELINE_MAX_CACHED_SESSIONS = 12

private val processNotificationPattern = Regex("""^\[(?:background|delegation|subagent|system|internal)[ _-].*]""", RegexOption.IGNORE_CASE)
private val sameYearDateFormatter = DateTimeFormatter.ofPattern("M月d日", Locale.CHINA)
private val fullDateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
private val clockTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

@Immutable
internal data class ConversationTimelineNode(
    val id: String,
    val turnNumber: Int,
    val serverRowId: Long?,
    val messageUid: String?,
    val localMessageIndex: Int?,
    val sentAtMs: Long,
    val dateKey: LocalDate?,
    val preview: String,
    val fullText: String,
    val attachmentCount: Int = 0,
    val hasReply: Boolean = false,
    val bookmarked: Boolean = false,
    val loadedInTranscript: Boolean = localMessageIndex != null,
    val canBranch: Boolean = serverRowId != null || localMessageIndex != null,
    val original: ChatMsg? = null,
) {
    val timeLabel: String
        get() = formatTimelineTime(sentAtMs)
}

@Immutable
internal data class TimelineDateGroup(
    val date: LocalDate?,
    val label: String,
    val firstNodeIndex: Int,
    val count: Int,
)

@Immutable
internal data class TimelineFilter(
    val query: String = "",
    val bookmarkedOnly: Boolean = false,
    val dateFilter: LocalDate? = null,
    val questionsOnlyReadingMode: Boolean = false,
) {
    val hasActiveNarrowing: Boolean
        get() = query.isNotBlank() || bookmarkedOnly || dateFilter != null
}

@Immutable
internal data class RemoteTimelineEntry(
    val rowId: Long,
    val preview: String,
    val timestampMs: Long = 0L,
)

@Immutable
internal data class RemoteTimelinePage(
    val sessionId: String,
    val profile: String?,
    val entries: List<RemoteTimelineEntry>,
    val hasMore: Boolean,
    val nextCursor: Long?,
    val total: Int?,
)

internal data class RemoteTimelineIndex(
    val entries: List<RemoteTimelineEntry>,
    val complete: Boolean,
    val cursor: Long?,
    val expiresAtMs: Long,
)

internal data class TimelineBookmarkScope(
    val accountKey: String,
    val profile: String,
    val sessionKey: String,
) {
    init {
        require(accountKey.isNotBlank() && profile.isNotBlank() && sessionKey.isNotBlank())
    }

    val storageKey: String
        get() = "b:" + phoneTextDigest("${profile.length}:$profile\u0000$sessionKey")

    val profilePrefixTag: String
        get() = phoneTextDigest("profile:$profile")
}

internal interface TimelineKeyValueStorage {
    fun getString(key: String): String?

    fun allKeys(): Set<String>

    fun commitFields(fields: Map<String, Any?>): Boolean
}

internal class SharedPrefsTimelineStorage(
    private val prefs: SharedPreferences,
) : TimelineKeyValueStorage {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun allKeys(): Set<String> = prefs.all.keys.toSet()

    override fun commitFields(fields: Map<String, Any?>): Boolean = prefs.commitOrRestore(fields)
}

internal class InMemoryTimelineStorage : TimelineKeyValueStorage {
    private val map = linkedMapOf<String, String>()

    override fun getString(key: String): String? = map[key]

    override fun allKeys(): Set<String> = map.keys.toSet()

    override fun commitFields(fields: Map<String, Any?>): Boolean {
        for ((key, value) in fields) {
            if (value == null) {
                map.remove(key)
            } else {
                map[key] = value.toString()
            }
        }
        return true
    }
}

/**
 * Per-account, per-bot, per-session persisted bookmarks for key questions on the timeline.
 * Never shares entries across accounts or bots.
 */
internal class ConversationTimelineBookmarkStore(
    private val storage: TimelineKeyValueStorage,
) {
    constructor(context: Context, accountKey: String) : this(
        SharedPrefsTimelineStorage(context.applicationContext.accountPreferences("timeline_bookmarks", accountKey)),
    )

    fun bookmarksFor(scope: TimelineBookmarkScope): Set<String> {
        val raw = storage.getString(scope.storageKey) ?: return emptySet()
        return runCatching {
            val payload = JSONObject(raw)
            if (payload.optString("profile_tag") != scope.profilePrefixTag) return emptySet()
            val array = payload.optJSONArray("ids") ?: return emptySet()
            buildSet {
                for (index in 0 until array.length()) {
                    val item = (array.opt(index) as? String)?.trim()
                    if (!item.isNullOrEmpty()) add(item)
                }
            }
        }.getOrDefault(emptySet())
    }

    fun isBookmarked(
        scope: TimelineBookmarkScope,
        nodeId: String,
    ): Boolean = nodeId in bookmarksFor(scope)

    fun toggle(
        scope: TimelineBookmarkScope,
        nodeId: String,
    ): Set<String> {
        val cleanId = nodeId.trim()
        if (cleanId.isEmpty()) return bookmarksFor(scope)
        val current = bookmarksFor(scope)
        val next = if (cleanId in current) current - cleanId else current + cleanId
        save(scope, next)
        return next
    }

    fun save(
        scope: TimelineBookmarkScope,
        ids: Set<String>,
    ): Boolean {
        val clean =
            ids
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
        val value =
            if (clean.isEmpty()) {
                null
            } else {
                JSONObject()
                    .put("profile_tag", scope.profilePrefixTag)
                    .put("ids", JSONArray(clean))
                    .toString()
            }
        return storage.commitFields(mapOf(scope.storageKey to value))
    }

    fun pruneSession(scope: TimelineBookmarkScope): Boolean = storage.commitFields(mapOf(scope.storageKey to null))

    fun retainProfiles(allowedProfiles: Set<String>): Boolean {
        val allowedTags = allowedProfiles.mapTo(hashSetOf()) { phoneTextDigest("profile:$it") }
        val removals = linkedMapOf<String, Any?>()
        for (key in storage.allKeys()) {
            if (!key.startsWith("b:")) continue
            val raw = storage.getString(key) ?: continue
            val tag = runCatching { JSONObject(raw).optString("profile_tag") }.getOrNull()
            if (tag == null || tag !in allowedTags) {
                removals[key] = null
            }
        }
        return if (removals.isEmpty()) true else storage.commitFields(removals)
    }
}

internal fun timelineNodeId(
    serverRowId: Long?,
    messageUid: String?,
    nativeAdmissionId: String?,
    turnNumber: Int,
    sentAtMs: Long,
): String =
    when {
        serverRowId != null && serverRowId > 0L -> "row:$serverRowId"
        !messageUid.isNullOrBlank() -> "uid:$messageUid"
        !nativeAdmissionId.isNullOrBlank() -> "adm:$nativeAdmissionId"
        else -> "local:$turnNumber:$sentAtMs"
    }

internal fun collapseTimelinePreview(
    text: String,
    maxChars: Int = TIMELINE_PREVIEW_MAX_CHARS,
): String {
    val normalized = text.replace(Regex("\\s+"), " ").trim()
    if (normalized.length <= maxChars) return normalized
    return normalized.take((maxChars - 1).coerceAtLeast(1)).trimEnd() + "…"
}

internal fun formatTimelineDateLabel(
    date: LocalDate?,
    today: LocalDate,
): String =
    when {
        date == null -> "更早"
        date == today -> "今天"
        date == today.minusDays(1) -> "昨天"
        date.year == today.year -> date.format(sameYearDateFormatter)
        else -> date.format(fullDateFormatter)
    }

internal fun formatTimelineTime(
    sentAtMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    if (sentAtMs <= 0L) return ""
    return runCatching {
        Instant.ofEpochMilli(sentAtMs).atZone(zone).format(clockTimeFormatter)
    }.getOrDefault("")
}

/**
 * Shared localized Gaussian focus curve (aligned with Hermes Desktop's `timelineBarWidth`)
 * for tactile node sizing without a traditional persistent scrollbar.
 */
internal fun timelineNodeFocusWeight(
    index: Int,
    activeIndex: Int,
    scrubIndex: Int? = null,
): Float {
    fun curve(distance: Int): Float =
        if (abs(distance) > 3) {
            0f
        } else {
            exp(-(distance * distance) / 1.35).toFloat()
        }
    val activeWeight = curve(index - activeIndex)
    val scrubWeight = if (scrubIndex == null) 0f else curve(index - scrubIndex)
    return 0.5f + 0.5f * maxOf(activeWeight, scrubWeight)
}

internal fun ChatMsg.isTimelineQuestion(): Boolean {
    if (role != "user") return false
    if (parts.any { it is Part.DelegationNotice } && plainText.isBlank()) return false
    val cleaned = imageCaption(plainText).trim()
    if (cleaned.isNotEmpty() && processNotificationPattern.containsMatchIn(cleaned)) return false
    return cleaned.isNotEmpty() || attachmentNames.isNotEmpty() || attachmentIds.isNotEmpty() || hasHiddenOriginalAttachments
}

internal fun ChatMsg.timelineDisplayBody(): String {
    val cleaned = imageCaption(plainText).trim()
    if (cleaned.isNotEmpty()) return cleaned
    val attachmentCount = maxOf(attachmentNames.size, attachmentIds.size)
    return when {
        attachmentNames.size == 1 -> "（附件 · ${attachmentNames.first()}）"
        attachmentCount > 0 -> "（$attachmentCount 个附件）"
        hasHiddenOriginalAttachments -> "（附件消息）"
        else -> ""
    }
}

/**
 * Extracts all user question nodes from the currently loaded transcript in chronological order.
 */
internal fun deriveLoadedTimelineNodes(
    messages: List<ChatMsg>,
    bookmarks: Set<String> = emptySet(),
    zone: ZoneId = ZoneId.systemDefault(),
): List<ConversationTimelineNode> {
    val userIndices = messages.indices.filter { messages[it].isTimelineQuestion() }
    if (userIndices.isEmpty()) return emptyList()
    return userIndices.mapIndexed { order, msgIndex ->
        val message = messages[msgIndex]
        val nextUserIndex = userIndices.getOrNull(order + 1) ?: messages.size
        val hasReply =
            (msgIndex + 1 until nextUserIndex).any { replyIdx ->
                val candidate = messages[replyIdx]
                candidate.role == "assistant" && (candidate.plainText.isNotBlank() || candidate.parts.isNotEmpty())
            }
        val body = message.timelineDisplayBody()
        val turnNumber = order + 1
        val id =
            timelineNodeId(
                serverRowId = message.serverId,
                messageUid = message.messageUid,
                nativeAdmissionId = message.nativeAdmissionId,
                turnNumber = turnNumber,
                sentAtMs = message.sentAt,
            )
        val dateKey =
            if (message.sentAt > 0L) {
                runCatching { Instant.ofEpochMilli(message.sentAt).atZone(zone).toLocalDate() }.getOrNull()
            } else {
                null
            }
        val attachmentCount = maxOf(message.attachmentNames.size, message.attachmentIds.size)
        ConversationTimelineNode(
            id = id,
            turnNumber = turnNumber,
            serverRowId = message.serverId,
            messageUid = message.messageUid,
            localMessageIndex = msgIndex,
            sentAtMs = message.sentAt,
            dateKey = dateKey,
            preview = collapseTimelinePreview(body),
            fullText = body,
            attachmentCount = attachmentCount,
            hasReply = hasReply,
            bookmarked = id in bookmarks,
            loadedInTranscript = true,
            canBranch = message.serverId != null,
            original = message,
        )
    }
}

/**
 * Merges remote `/api/sessions/{id}/timeline` entries (which include earlier unloaded and compacted turns)
 * with loaded transcript nodes, preserving remote display order while attaching local message indexes
 * and full text for already-loaded turns.
 */
internal fun mergeTimelineWithServerIndex(
    loadedNodes: List<ConversationTimelineNode>,
    remoteEntries: List<RemoteTimelineEntry>,
    bookmarks: Set<String> = emptySet(),
    zone: ZoneId = ZoneId.systemDefault(),
): List<ConversationTimelineNode> {
    if (remoteEntries.isEmpty()) return loadedNodes
    val loadedByRowId =
        loadedNodes
            .mapNotNull { node -> node.serverRowId?.let { it to node } }
            .toMap()
    val merged = ArrayList<ConversationTimelineNode>(remoteEntries.size + loadedNodes.size)
    val coveredRowIds = HashSet<Long>(remoteEntries.size)

    for (entry in remoteEntries) {
        coveredRowIds.add(entry.rowId)
        val loaded = loadedByRowId[entry.rowId]
        if (loaded != null) {
            merged.add(loaded.copy(bookmarked = loaded.id in bookmarks))
        } else {
            val id = timelineNodeId(entry.rowId, null, null, merged.size + 1, entry.timestampMs)
            val dateKey =
                if (entry.timestampMs > 0L) {
                    runCatching { Instant.ofEpochMilli(entry.timestampMs).atZone(zone).toLocalDate() }.getOrNull()
                } else {
                    null
                }
            val cleanedPreview = collapseTimelinePreview(imageCaption(entry.preview))
            merged.add(
                ConversationTimelineNode(
                    id = id,
                    turnNumber = merged.size + 1,
                    serverRowId = entry.rowId,
                    messageUid = null,
                    localMessageIndex = null,
                    sentAtMs = entry.timestampMs,
                    dateKey = dateKey,
                    preview = cleanedPreview.ifBlank { "（历史提问 #${entry.rowId}）" },
                    fullText = imageCaption(entry.preview).trim().ifBlank { "（历史提问 #${entry.rowId}）" },
                    attachmentCount = 0,
                    hasReply = false,
                    bookmarked = id in bookmarks,
                    loadedInTranscript = false,
                    canBranch = false,
                ),
            )
        }
    }

    // Append any newly sent local turns or loaded turns not yet reflected in the cached server index.
    for (loaded in loadedNodes) {
        if (loaded.serverRowId == null || loaded.serverRowId !in coveredRowIds) {
            merged.add(loaded.copy(bookmarked = loaded.id in bookmarks))
        }
    }

    return merged.mapIndexed { index, node -> node.copy(turnNumber = index + 1) }
}

internal fun filterTimelineNodes(
    nodes: List<ConversationTimelineNode>,
    filter: TimelineFilter,
): List<ConversationTimelineNode> {
    val cleanQuery = filter.query.trim().lowercase(Locale.ROOT)
    return nodes.filter { node ->
        val matchesBookmark = !filter.bookmarkedOnly || node.bookmarked
        val matchesDate = filter.dateFilter == null || node.dateKey == filter.dateFilter
        val matchesQuery =
            cleanQuery.isEmpty() ||
                node.preview.lowercase(Locale.ROOT).contains(cleanQuery) ||
                node.fullText.lowercase(Locale.ROOT).contains(cleanQuery) ||
                "第${node.turnNumber}问".contains(cleanQuery) ||
                "第 ${node.turnNumber} 问".contains(cleanQuery) ||
                "第${node.turnNumber}轮".contains(cleanQuery) ||
                "#${node.turnNumber}".contains(cleanQuery)
        matchesBookmark && matchesDate && matchesQuery
    }
}

internal fun timelineDateGroups(
    nodes: List<ConversationTimelineNode>,
    today: LocalDate = LocalDate.now(),
): List<TimelineDateGroup> {
    if (nodes.isEmpty()) return emptyList()
    val groups = mutableListOf<TimelineDateGroup>()
    var currentDate: LocalDate? = nodes.first().dateKey
    var startIndex = 0
    var count = 0
    var initialized = false

    for ((index, node) in nodes.withIndex()) {
        if (!initialized) {
            initialized = true
            currentDate = node.dateKey
            startIndex = index
            count = 1
        } else if (node.dateKey == currentDate) {
            count++
        } else {
            groups += TimelineDateGroup(currentDate, formatTimelineDateLabel(currentDate, today), startIndex, count)
            currentDate = node.dateKey
            startIndex = index
            count = 1
        }
    }
    if (initialized) {
        groups += TimelineDateGroup(currentDate, formatTimelineDateLabel(currentDate, today), startIndex, count)
    }
    return groups
}

/**
 * Resolves the active timeline node index corresponding to the currently visible transcript rows.
 * Chooses the last question at or above the viewport top; falls back to the first visible or last node.
 */
internal fun SessionState.activeQuestion(nodes: List<ConversationTimelineNode>): Int {
    val position = readingPosition ?: return nodes.lastIndex.coerceAtLeast(0)
    val rows = displayHistory
    val first =
        position.candidates.firstNotNullOfOrNull { candidate ->
            val row = candidate.row
            rows
                .indexOfFirst { message ->
                    message.role == row.role &&
                        when {
                            row.server != null -> message.serverId == row.server
                            row.local != null -> message === row.local
                            !row.admission.isNullOrBlank() -> message.nativeAdmissionId == row.admission
                            else -> row.time > 0 && message.sentAt == row.time
                        }
                }.takeIf { it >= 0 }
        }
    return activeTimelineNodeIndex(nodes, emptySet(), first)
}

internal fun activeTimelineNodeIndex(
    nodes: List<ConversationTimelineNode>,
    visibleRowIds: Set<Long>,
    firstVisibleMessageIndex: Int?,
): Int {
    if (nodes.isEmpty()) return 0
    if (visibleRowIds.isNotEmpty()) {
        val byRow = nodes.indexOfLast { it.serverRowId != null && it.serverRowId in visibleRowIds }
        if (byRow >= 0) return byRow
    }
    if (firstVisibleMessageIndex != null) {
        val atOrBefore = nodes.indexOfLast { it.localMessageIndex != null && it.localMessageIndex <= firstVisibleMessageIndex }
        if (atOrBefore >= 0) return atOrBefore
        val firstLoaded = nodes.indexOfFirst { it.localMessageIndex != null }
        if (firstLoaded >= 0) return firstLoaded
    }
    return nodes.lastIndex
}

/**
 * Finds the prompt immediately preceding [rowId] in the timeline's canonical order
 * (handles compacted histories where row IDs are not strictly monotonic).
 */
internal fun previousTimelinePromptRowId(
    entries: List<RemoteTimelineEntry>,
    rowId: Long,
): Long? {
    val at = entries.indexOfFirst { it.rowId == rowId }
    if (at > 0) return entries[at - 1].rowId
    if (at == 0) return null
    return entries.filter { it.rowId < rowId }.maxOfOrNull { it.rowId }
}

internal sealed interface TimelineJumpPlan {
    val node: ConversationTimelineNode

    data class RevealLoaded(
        override val node: ConversationTimelineNode,
        val location: TimelineLocation,
        val shouldLoadEarlierHistory: Boolean,
        val earlierAnchorRowId: Long?,
    ) : TimelineJumpPlan

    data class LoadAndRevealRemote(
        override val node: ConversationTimelineNode,
        val aroundRowId: Long,
        val previousPromptRowId: Long?,
    ) : TimelineJumpPlan
}

/**
 * Coordinates timeline jumps, reading-position preservation ("回到刚才位置"),
 * upward pagination triggers after landing near the top of loaded history,
 * and "questions only" reading mode state.
 */
internal class ConversationTimelineNavigator {
    var returnReadingPosition by mutableStateOf<ChatReadingPosition?>(null)
        private set

    var lastJumpedNodeId by mutableStateOf<String?>(null)
        private set

    var questionsOnlyReadingMode by mutableStateOf(false)

    val canReturnToPreviousPosition: Boolean
        get() = lastJumpedNodeId != null

    fun destination(
        session: SessionState,
        node: ConversationTimelineNode,
        entries: List<RemoteTimelineEntry> = emptyList(),
    ): TimelineLocation? {
        val location =
            if (node.original != null) {
                session.locateHistoryMessage(node.original) ?: return null
            } else {
                // A server index contains questions only. Never infer an address from a turn number or preview.
                val id = node.serverRowId?.takeIf { rid -> entries.count { it.rowId == rid } == 1 } ?: return null
                session.locateHistoryRow(id) ?: return null
            }
        val plan = planJump(session.key, node, entries, !session.noMore, session.readingPosition)
        return location.copy(
            expectQuestion = true,
            prefetchEarlier = plan is TimelineJumpPlan.RevealLoaded && plan.shouldLoadEarlierHistory,
        )
    }

    fun returnDestination(session: SessionState): TimelineLocation? {
        if (!canReturnToPreviousPosition || session.previewUnavailable) return null
        val previous = consumeReturnPosition()
        return TimelineLocation(session.key, null, returnTo = previous, followLatest = previous == null).boundTo(session)
    }

    fun planJump(
        sessionKey: String,
        node: ConversationTimelineNode,
        remoteEntries: List<RemoteTimelineEntry>,
        hasMoreEarlierHistory: Boolean,
        currentReadingPosition: ChatReadingPosition?,
        prefetchHeadMargin: Int = TIMELINE_PREFETCH_HEAD_MARGIN,
    ): TimelineJumpPlan {
        // Preserve the user's pre-jump reading position (keep original anchor across chained jumps).
        if (!canReturnToPreviousPosition && currentReadingPosition != null) {
            returnReadingPosition = currentReadingPosition
        }
        lastJumpedNodeId = node.id

        val localIdx = node.localMessageIndex
        if (localIdx != null) {
            val shouldLoadEarlier = hasMoreEarlierHistory && localIdx <= prefetchHeadMargin
            val earlierAnchor =
                if (shouldLoadEarlier && node.serverRowId != null) {
                    previousTimelinePromptRowId(remoteEntries, node.serverRowId)
                } else {
                    null
                }
            return TimelineJumpPlan.RevealLoaded(
                node = node,
                location = TimelineLocation(sessionKey = sessionKey, rowId = node.serverRowId),
                shouldLoadEarlierHistory = shouldLoadEarlier,
                earlierAnchorRowId = earlierAnchor,
            )
        }
        val targetRowId = requireNotNull(node.serverRowId) { "未加载的历史节点缺少服务端 rowId" }
        return TimelineJumpPlan.LoadAndRevealRemote(
            node = node,
            aroundRowId = targetRowId,
            previousPromptRowId = previousTimelinePromptRowId(remoteEntries, targetRowId),
        )
    }

    fun consumeReturnPosition(): ChatReadingPosition? {
        val saved = returnReadingPosition
        returnReadingPosition = null
        lastJumpedNodeId = null
        return saved
    }

    fun resetForSessionChange() {
        returnReadingPosition = null
        lastJumpedNodeId = null
        questionsOnlyReadingMode = false
    }
}

internal fun parseRemoteTimelineTimestampMs(raw: Any?): Long =
    when (raw) {
        is Long -> if (raw > 10_000_000_000L) raw else raw * 1000L
        is Int -> raw.toLong() * 1000L
        is Double ->
            if (raw.isFinite() && raw > 0.0) {
                if (raw > 10_000_000_000.0) raw.roundToLong() else (raw * 1000.0).roundToLong()
            } else {
                0L
            }
        is String -> {
            val trimmed = raw.trim()
            trimmed.toDoubleOrNull()?.let { parseRemoteTimelineTimestampMs(it) }
                ?: runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrDefault(0L)
        }
        else -> 0L
    }

internal fun parseRemoteTimelinePage(
    json: JSONObject,
    expectedSessionId: String,
    expectedProfile: String?,
): RemoteTimelinePage {
    val returnedSid = (json.opt("session_id") as? String)?.trim().orEmpty()
    if (returnedSid != expectedSessionId ||
        json.has("ok") &&
        json.opt("ok") != true ||
        json.has("error") &&
        !json.isNull("error")
    ) {
        throw ApiException("返回的时间轴与当前会话不一致", 502)
    }
    val returnedProfile = (json.opt("profile") as? String)?.trim()?.takeIf { it.isNotEmpty() }
    if (expectedProfile != null && returnedProfile != expectedProfile) {
        throw ApiException("返回的时间轴与当前 Bot 不一致", 502)
    }
    val rows = json.optJSONArray("entries") ?: throw ApiException("时间轴数据格式无效", 502)
    val entries =
        buildList(rows.length()) {
            val seen = HashSet<Long>(rows.length())
            for (index in 0 until rows.length()) {
                val item = rows.optJSONObject(index) ?: continue
                val rowId =
                    when (val rawId = item.opt("row_id")) {
                        is Long -> rawId
                        is Int -> rawId.toLong()
                        else -> continue
                    }
                if (rowId <= 0L || !seen.add(rowId)) continue
                val preview = (item.opt("preview") as? String).orEmpty()
                val timestampMs = parseRemoteTimelineTimestampMs(item.opt("timestamp"))
                add(RemoteTimelineEntry(rowId = rowId, preview = preview, timestampMs = timestampMs))
            }
        }
    val pagination = json.optJSONObject("pagination") ?: throw ApiException("时间轴缺少分页信息", 502)
    val hasMore = pagination.opt("has_more") as? Boolean ?: throw ApiException("时间轴分页信息无效", 502)
    val nextCursor =
        when (val rawCursor = pagination.opt("next_cursor")) {
            is Long -> rawCursor.takeIf { it > 0L }
            is Int -> rawCursor.toLong().takeIf { it > 0L }
            else -> null
        }
    val total =
        when (val rawTotal = pagination.opt("total")) {
            is Int -> rawTotal.takeIf { it >= 0 }
            is Long -> rawTotal.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()
            else -> null
        }
    if (hasMore &&
        (nextCursor == null || entries.isEmpty()) ||
        entries.size != rows.length() ||
        pagination.has("returned") &&
        pagination.nativeInteger("returned") != entries.size.toLong()
    ) {
        throw ApiException("时间轴数据不完整。请重试。", 502)
    }
    return RemoteTimelinePage(
        sessionId = returnedSid,
        profile = returnedProfile ?: expectedProfile,
        entries = entries,
        hasMore = hasMore,
        nextCursor = nextCursor,
        total = total,
    )
}

/**
 * Read-only HTTP client for upstream `GET /api/sessions/{session_id}/timeline`
 * (hermes_cli/web_routers/sessions.py:1150). Coalesces metadata pages and caches per (session, profile).
 */
internal class ConversationTimelineClient(
    private val base: HttpUrl,
    client: OkHttpClient,
    private val identity: () -> NativeAccountIdentity?,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val readHttp =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()

    private data class TimelineCacheKey(
        val provider: String,
        val userId: String,
        val profile: String?,
        val sessionId: String,
    )

    private val cacheLock = Any()
    private val cache = LinkedHashMap<TimelineCacheKey, RemoteTimelineIndex>(TIMELINE_MAX_CACHED_SESSIONS, 0.75f, true)

    private fun cacheKey(
        owner: NativeAccountIdentity,
        profile: String?,
        sessionId: String,
    ): TimelineCacheKey = TimelineCacheKey(owner.provider, owner.userId, profile, sessionId)

    fun cached(
        profile: String?,
        sessionId: String,
    ): RemoteTimelineIndex? {
        val owner = identity() ?: return null
        val key = cacheKey(owner, profile, sessionId)
        return synchronized(cacheLock) {
            cache[key]?.takeIf { it.expiresAtMs > clockMs() }
        }
    }

    internal fun hasCursor(
        profile: String?,
        sessionId: String,
        cursor: Long,
    ): Boolean {
        val owner = identity() ?: return false
        val key = cacheKey(owner, profile?.trim()?.takeIf(String::isNotEmpty), sessionId.trim())
        return synchronized(cacheLock) { cache[key]?.cursor == cursor }
    }

    fun invalidate(
        profile: String? = null,
        sessionId: String? = null,
    ) {
        synchronized(cacheLock) {
            if (profile == null && sessionId == null) {
                cache.clear()
                return
            }
            val keys = cache.keys.toList()
            for (key in keys) {
                val matchesProfile = profile == null || key.profile == profile
                val matchesSession = sessionId == null || key.sessionId == sessionId
                if (matchesProfile && matchesSession) cache.remove(key)
            }
        }
    }

    suspend fun fetchIndex(
        sessionId: String,
        profile: String? = null,
        afterRowId: Long? = null,
        limit: Int = TIMELINE_PAGE_LIMIT,
        forceRefresh: Boolean = false,
        guard: () -> Unit = {},
    ): RemoteTimelineIndex {
        guard()
        val owner = identity() ?: throw ApiException("请重新登录", 401)
        val cleanSid = sessionId.trim()
        require(validatePhysicalSessionIdForMutation(cleanSid) == null && cleanSid == sessionId) { "会话编号无效" }
        val cleanProfile =
            profile?.trim()?.takeIf { it.isNotEmpty() }?.also {
                require(nativeProfileName.matches(it) && it != "current" && it != "all") { "Bot 名称格式无效" }
            }
        val key = cacheKey(owner, cleanProfile, cleanSid)
        val previous =
            synchronized(cacheLock) {
                if (forceRefresh) {
                    null
                } else {
                    cache[key]?.takeIf { it.expiresAtMs > clockMs() || afterRowId != null && it.cursor == afterRowId }
                }
            }
        if (previous != null && previous.complete && afterRowId == null) {
            return previous
        }

        val cursor = afterRowId ?: previous?.cursor
        val urlBuilder =
            requireNotNull(base.resolve("/api/sessions"))
                .newBuilder()
                .addPathSegment(cleanSid)
                .addPathSegment("timeline")
                .addQueryParameter("limit", limit.coerceIn(1, TIMELINE_PAGE_LIMIT).toString())
        if (cleanProfile != null) urlBuilder.addQueryParameter("profile", cleanProfile)
        if (cursor != null && cursor > 0L) urlBuilder.addQueryParameter("after_row_id", cursor.toString())

        val request =
            Request
                .Builder()
                .url(urlBuilder.build())
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .tag(NativeWriteGuard::class.java, NativeWriteGuard(guard))
                .build()

        val page =
            suspendCancellableCoroutine { continuation ->
                guard()
                val call = readHttp.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(
                    object : Callback {
                        override fun onFailure(
                            call: Call,
                            e: IOException,
                        ) = continuation.resumeWith(Result.failure(ApiException("暂时无法读取提问时间轴", 503, retryable = true)))

                        override fun onResponse(
                            call: Call,
                            response: Response,
                        ) {
                            val result =
                                runCatching {
                                    response.use {
                                        if (it.code != 200) {
                                            throw when (it.code) {
                                                401 -> ApiException("登录已过期，请重新登录", 401)
                                                403 -> ApiException("当前账号无权查看此会话时间轴", 403)
                                                404, 405 -> ApiException("当前服务不支持提问时间轴接口", it.code)
                                                else -> ApiException("暂时无法读取提问时间轴", it.code, retryable = true)
                                            }
                                        }
                                        val parsed = it.readCapabilityJson() as? JSONObject ?: throw ApiException("时间轴数据格式无效", 502)
                                        if (identity() != owner) throw ApiException("登录状态已更改", 401)
                                        val pagination = parsed.optJSONObject("pagination")
                                        if (pagination?.has("after_row_id") == true &&
                                            pagination.nativeInteger("after_row_id") != (cursor ?: 0L)
                                        ) {
                                            throw ApiException("时间轴位置已变化。请重新打开。", 502)
                                        }
                                        parseRemoteTimelinePage(parsed, cleanSid, cleanProfile)
                                    }
                                }.recoverCatching { error ->
                                    when (error) {
                                        is ApiException -> throw error
                                        is JSONException,
                                        is IllegalArgumentException,
                                        is CharacterCodingException,
                                        -> throw ApiException("时间轴数据格式无效", 502)
                                        is IOException -> throw ApiException("暂时无法读取提问时间轴", 503, retryable = true)
                                        else -> throw error
                                    }
                                }
                            continuation.resumeWith(result)
                        }
                    },
                )
            }

        guard()
        if (identity() != owner) throw ApiException("登录状态已更改", 401)
        if (page.hasMore && (page.nextCursor ?: 0L) <= (cursor ?: 0L)) throw ApiException("时间轴没有推进。请重试。", 502)
        val coversFromHead = afterRowId == null || (previous != null && afterRowId == previous.cursor)
        if (!coversFromHead) {
            return RemoteTimelineIndex(
                entries = page.entries,
                complete = false,
                cursor = page.nextCursor,
                expiresAtMs = clockMs() + TIMELINE_CACHE_TTL_MS,
            )
        }

        val mergedById = LinkedHashMap<Long, RemoteTimelineEntry>()
        previous?.entries?.forEach { mergedById[it.rowId] = it }
        page.entries.forEach { mergedById[it.rowId] = it }
        val updated =
            RemoteTimelineIndex(
                entries = mergedById.values.toList(),
                complete = !page.hasMore,
                cursor = page.nextCursor ?: previous?.cursor,
                expiresAtMs = clockMs() + TIMELINE_CACHE_TTL_MS,
            )
        synchronized(cacheLock) {
            cache[key] = updated
            while (cache.size > TIMELINE_MAX_CACHED_SESSIONS) {
                val eldest = cache.keys.firstOrNull() ?: break
                cache.remove(eldest)
            }
        }
        return updated
    }
}
