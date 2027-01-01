package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.util.IdentityHashMap
import kotlin.math.roundToInt

internal data class ReadingRow(
    val role: String,
    val server: Long?,
    val admission: String?,
    val time: Long,
    val local: Any? = null,
) {
    fun matches(other: ReadingRow): Boolean {
        if (role != other.role) return false
        if (server != null && other.server != null) return server == other.server
        if (!admission.isNullOrBlank() && !other.admission.isNullOrBlank()) return admission == other.admission
        return (time > 0 && time == other.time) || (local != null && local === other.local)
    }
}

internal data class ReadingMark(
    val row: ReadingRow,
    val part: String?,
    val top: Int,
    val height: Int,
    val line: ReadingLine? = null,
)

internal data class ChatReadingPosition(
    val candidates: List<ReadingMark>,
    val scroll: Int,
) {
    fun restore(
        current: Collection<ReadingMark>,
        resolve: (ReadingMark, ReadingLine) -> ReadingLine? = { _, _ -> null },
    ): Int? {
        for (old in candidates) {
            val exact = current.firstOrNull { old.part == it.part && old.row.matches(it.row) }
            val now =
                exact
                    ?: if (old.part?.startsWith("body:") == true) {
                        matchingBody(old.part, current.filter { old.row.matches(it.row) })
                    } else {
                        null
                    }
                    ?: continue
            old.line?.let { line ->
                val next = resolve(now, line)
                if (next != null && next.block == line.block && next.height > 0 && line.height > 0) {
                    return now.top + line.target(scroll - old.top, next)
                }
            }
            return scroll + now.top - old.top
        }
        return null
    }
}

internal fun readingBodyKey(
    number: Int,
    text: String,
): String = "body:$number:${text.take(64)}"

internal fun extractReadingPositionTimestamp(raw: String): Long? {
    val len = raw.length
    var pos = 0

    fun skipWs() {
        while (pos < len && raw[pos] in " \t\r\n") pos++
    }

    fun skipString(): Boolean {
        if (pos >= len || raw[pos] != '"') return false
        pos++
        while (pos < len) {
            val ch = raw[pos++]
            if (ch == '\\') {
                if (pos >= len) return false
                val esc = raw[pos++]
                when (esc) {
                    '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                    'u' -> {
                        if (pos + 4 > len) return false
                        repeat(4) {
                            val h = raw[pos++]
                            val hex = h in '0'..'9' || h in 'a'..'f' || h in 'A'..'F'
                            if (!hex) return false
                        }
                    }
                    else -> return false
                }
            } else if (ch == '"') {
                return true
            } else if (ch.code < 0x20) {
                return false
            }
        }
        return false
    }

    fun parseIntOrSkipNumber(captureLong: Boolean): Pair<Boolean, Long?> {
        val start = pos
        if (pos < len && raw[pos] == '-') pos++
        if (pos >= len) return false to null
        val first = raw[pos]
        if (first == '0') {
            pos++
        } else if (first in '1'..'9') {
            pos++
            while (pos < len && raw[pos] in '0'..'9') pos++
        } else {
            return false to null
        }
        var isInteger = true
        if (pos < len && raw[pos] == '.') {
            isInteger = false
            pos++
            val fracStart = pos
            while (pos < len && raw[pos] in '0'..'9') pos++
            if (pos == fracStart) return false to null
        }
        if (pos < len && (raw[pos] == 'e' || raw[pos] == 'E')) {
            isInteger = false
            pos++
            if (pos < len && (raw[pos] == '+' || raw[pos] == '-')) pos++
            val expStart = pos
            while (pos < len && raw[pos] in '0'..'9') pos++
            if (pos == expStart) return false to null
        }
        val parsed = if (captureLong && isInteger) raw.substring(start, pos).toLongOrNull() else null
        return (if (captureLong) (isInteger && parsed != null) else true) to parsed
    }

    fun skipLiteral(lit: String): Boolean {
        if (!raw.startsWith(lit, pos)) return false
        pos += lit.length
        return true
    }

    fun skipValue(depth: Int): Boolean {
        if (depth > 32) return false
        skipWs()
        if (pos >= len) return false
        return when (raw[pos]) {
            '"' -> skipString()
            '{' -> {
                pos++
                skipWs()
                if (pos < len && raw[pos] == '}') {
                    pos++
                    true
                } else {
                    var open = true
                    while (open) {
                        skipWs()
                        if (!skipString()) return false
                        skipWs()
                        if (pos >= len || raw[pos++] != ':') return false
                        if (!skipValue(depth + 1)) return false
                        skipWs()
                        if (pos >= len) return false
                        val sep = raw[pos++]
                        if (sep == '}') {
                            open = false
                        } else if (sep != ',') {
                            return false
                        }
                    }
                    true
                }
            }
            '[' -> {
                pos++
                skipWs()
                if (pos < len && raw[pos] == ']') {
                    pos++
                    true
                } else {
                    var open = true
                    while (open) {
                        if (!skipValue(depth + 1)) return false
                        skipWs()
                        if (pos >= len) return false
                        val sep = raw[pos++]
                        if (sep == ']') {
                            open = false
                        } else if (sep != ',') {
                            return false
                        }
                    }
                    true
                }
            }
            't' -> skipLiteral("true")
            'f' -> skipLiteral("false")
            'n' -> skipLiteral("null")
            '-', in '0'..'9' -> parseIntOrSkipNumber(captureLong = false).first
            else -> false
        }
    }

    skipWs()
    if (pos >= len || raw[pos++] != '{') return null
    skipWs()
    if (pos < len && raw[pos] == '}') return null
    var seenAt = false
    var result: Long? = null
    while (true) {
        skipWs()
        val keyStart = pos
        if (!skipString()) return null
        val escIdx = raw.indexOf('\\', keyStart + 1)
        if (escIdx in (keyStart + 1) until (pos - 1)) return null
        val isAtKey = pos - keyStart == 4 && raw.regionMatches(keyStart, "\"at\"", 0, 4)
        skipWs()
        if (pos >= len || raw[pos++] != ':') return null
        skipWs()
        if (isAtKey) {
            if (seenAt) return null
            val (ok, parsed) = parseIntOrSkipNumber(captureLong = true)
            if (!ok || parsed == null) return null
            seenAt = true
            result = parsed
        } else {
            if (!skipValue(1)) return null
        }
        skipWs()
        if (pos >= len) return null
        val sep = raw[pos++]
        if (sep == '}') break
        if (sep != ',') return null
    }
    skipWs()
    return if (pos == len && seenAt) result else null
}

private fun matchingBody(
    old: String?,
    row: List<ReadingMark>,
): ReadingMark? {
    if (old == null || !old.startsWith("body:")) return null

    fun String?.ordinal() = orEmpty().substringAfter(':').substringBefore(':').toIntOrNull() ?: 0

    fun String?.prefix() = orEmpty().substringAfter(':').substringAfter(':', "")

    val oldPrefix = old.prefix()
    val oldOrdinal = old.ordinal()
    val bodies = row.filter { it.part?.startsWith("body:") == true }.sortedBy { kotlin.math.abs(it.part.ordinal() - oldOrdinal) }
    if (oldPrefix.isNotEmpty()) {
        bodies.firstOrNull { it.part.prefix() == oldPrefix }?.let { return it }
        val related =
            bodies.filter {
                it.part.prefix().let { prefix ->
                    prefix.isNotEmpty() &&
                        (oldPrefix.startsWith(prefix) || prefix.startsWith(oldPrefix))
                }
            }
        related.maxByOrNull { minOf(oldPrefix.length, it.part.prefix().length) }?.let { return it }
    }
    return bodies.firstOrNull { it.part.ordinal() == oldOrdinal }
}

internal fun captureReadingPosition(
    marks: Collection<ReadingMark>,
    scroll: Int,
    height: Int,
): ChatReadingPosition? {
    val visible = marks.filter { it.height > 0 && it.top < scroll + height && it.top + it.height > scroll }
    val firstRow = visible.filter { it.part == null }.minByOrNull { it.top }?.row
    val ordered =
        visible.sortedWith(
            compareBy<ReadingMark> { if (firstRow?.matches(it.row) != false) 0 else 1 }
                .thenBy { if (it.part != null) 0 else 1 }
                .thenBy { if (it.top <= scroll) 0 else 1 }
                .thenBy { kotlin.math.abs(it.top - scroll) },
        )
    return if (ordered.isEmpty()) null else ChatReadingPosition(ordered, scroll)
}

internal class ChatReadingLayout {
    private var content: LayoutCoordinates? = null
    private val children = mutableMapOf<Any, Pair<ReadingRow, String?>>()
    private val geometry = mutableMapOf<Any, LayoutCoordinates>()
    private val marks = mutableMapOf<Any, ReadingMark>()
    private val sections = IdentityHashMap<ReadingMark, ReadingTextSection>()
    private val parentOf = mutableMapOf<Any, Any>()
    private val childrenByParent = mutableMapOf<Any, MutableSet<Any>>()
    private var contentWasAttached: Boolean = false
    private var marksDirty: Boolean = false
    var revision by mutableIntStateOf(0)
        private set

    fun textSection() = ReadingTextSection { revision++ }

    fun contentPlaced(coords: LayoutCoordinates) {
        val first = content !== coords
        val attached = coords.isAttached
        val reattached = !contentWasAttached && attached
        content = coords
        contentWasAttached = attached
        if (first || reattached || !attached) {
            marksDirty = true
            var changed = false
            if (attached) {
                for ((token, child) in geometry) {
                    if (updateMark(token, child, propagateToChildren = false)) changed = true
                }
                marksDirty = false
            }
            if (changed) revision++
        }
    }

    fun placed(
        token: Any,
        row: ReadingRow,
        part: String?,
        coords: LayoutCoordinates,
        parentToken: Any? = null,
    ) {
        val child = children[token]
        val metaChanged = child == null || child.first != row || child.second != part
        if (metaChanged) children[token] = row to part
        val coordsChanged = geometry[token] !== coords
        if (coordsChanged) geometry[token] = coords
        var parentChanged = false
        if (parentToken != null && parentOf[token] !== parentToken) {
            parentOf[token]?.let { oldParent ->
                childrenByParent[oldParent]?.remove(token)
            }
            parentOf[token] = parentToken
            childrenByParent.getOrPut(parentToken) { LinkedHashSet() }.add(token)
            parentChanged = true
        }
        if (token is ReadingTextSection) token.root = coords
        val updated = updateMark(token, coords, propagateToChildren = part == null)
        if (metaChanged || coordsChanged || parentChanged || !coords.isAttached || content?.isAttached != true) {
            marksDirty = true
        }
        if (updated) {
            revision++
        }
    }

    /**
     * Synchronizes updated [ReadingRow] / [part] metadata (e.g., an optimistic message receiving
     * its persisted `serverId` or `sentAt`) even when layout geometry did not change and
     * `Modifier.onPlaced` did not re-fire.
     */
    fun updateMeta(
        token: Any,
        row: ReadingRow,
        part: String?,
        parentToken: Any? = null,
    ) {
        if (parentToken != null && parentOf[token] !== parentToken) {
            parentOf[token]?.let { oldParent ->
                childrenByParent[oldParent]?.remove(token)
            }
            parentOf[token] = parentToken
            childrenByParent.getOrPut(parentToken) { LinkedHashSet() }.add(token)
            marksDirty = true
        }
        val child = children[token]
        if (child != null && child.first == row && child.second == part) return
        children[token] = row to part
        marksDirty = true
        val existing = marks[token] ?: return
        if (existing.row == row && existing.part == part) return
        val updated = existing.copy(row = row, part = part)
        val section = sections.remove(existing)
        marks[token] = updated
        if (section != null) sections[updated] = section
        revision++
    }

    private fun updateMark(
        token: Any,
        coords: LayoutCoordinates,
        propagateToChildren: Boolean,
    ): Boolean {
        val origin = content?.takeIf { it.isAttached } ?: return false
        if (!coords.isAttached) return false
        val (row, part) = children[token] ?: return false
        val top = origin.localPositionOf(coords, Offset.Zero).y.roundToInt()
        val previous = marks[token]
        val height = coords.size.height
        if (previous != null && previous.top == top && previous.height == height && previous.row == row && previous.part == part) {
            return false
        }
        val mark = ReadingMark(row, part, top, height)
        if (previous != null) sections.remove(previous)
        marks[token] = mark
        if (token is ReadingTextSection) sections[mark] = token
        val topChanged = previous != null && previous.top != top
        if (topChanged && (propagateToChildren || part != null)) {
            marksDirty = true
        }
        if (propagateToChildren && topChanged) {
            val delta = top - previous.top
            childrenByParent[token]?.forEach { childToken ->
                val childMark = marks[childToken] ?: return@forEach
                val shifted = childMark.copy(top = childMark.top + delta)
                val section = sections.remove(childMark)
                marks[childToken] = shifted
                if (section != null) sections[shifted] = section
            }
        }
        return true
    }

    private fun refreshIfDirty() {
        if (marksDirty) refreshAttachedMarks()
    }

    private fun refreshAttachedMarks() {
        val origin = content?.takeIf { it.isAttached } ?: return
        for ((token, coords) in geometry) {
            if (!coords.isAttached) continue
            val (row, part) = children[token] ?: continue
            val top = origin.localPositionOf(coords, Offset.Zero).y.roundToInt()
            val height = coords.size.height
            val previous = marks[token]
            if (previous != null && previous.top == top && previous.height == height && previous.row == row && previous.part == part) {
                continue
            }
            val mark = ReadingMark(row, part, top, height)
            if (previous != null) sections.remove(previous)
            marks[token] = mark
            if (token is ReadingTextSection) sections[mark] = token
        }
        marksDirty = false
    }

    fun remove(token: Any) {
        val hadGeometry = geometry.remove(token) != null
        val hadChild = children.remove(token) != null
        parentOf.remove(token)?.let { parent ->
            val siblings = childrenByParent[parent]
            siblings?.remove(token)
            if (siblings != null && siblings.isEmpty()) childrenByParent.remove(parent)
        }
        childrenByParent.remove(token)?.forEach { childToken ->
            parentOf.remove(childToken)
        }
        val removed = marks.remove(token)
        if (hadGeometry || hadChild || removed != null) {
            marksDirty = true
        }
        removed?.let {
            sections.remove(it)
            revision++
        }
    }

    fun capture(
        scroll: Int,
        height: Int,
    ): ChatReadingPosition? {
        refreshIfDirty()
        val position = captureReadingPosition(marks.values, scroll, height) ?: return null
        val first = position.candidates.first()
        val line = sections[first]?.capture(scroll - first.top) ?: return position
        return position.copy(candidates = listOf(first.copy(line = line)) + position.candidates.drop(1))
    }

    fun restore(position: ChatReadingPosition): Int? {
        refreshIfDirty()
        return position.restore(marks.values) { mark, line -> sections[mark]?.resolve(line) }
    }

    fun source(
        id: Long,
        role: String? = null,
    ): Int? {
        refreshIfDirty()
        return marks.values.firstOrNull { it.row.server == id && it.part == null && (role == null || role == it.row.role) }?.top
    }

    fun source(row: ReadingRow): Int? {
        refreshIfDirty()
        if (row.local != null && row.server == null) {
            return marks.values.singleOrNull { it.part == null && it.row.local === row.local }?.top
        }
        return marks.values.firstOrNull { it.part == null && it.row.matches(row) }?.top
    }

    fun exactLocal(message: ChatMsg): Int? {
        refreshIfDirty()
        return marks.values.singleOrNull { it.part == null && it.row.local === message }?.top
    }

    fun previewTop(turn: Long): Int? {
        refreshIfDirty()
        return marks.values
            .asSequence()
            .filter { it.row.role == "assistant" && it.row.time == turn && it.part?.startsWith("page:") == true }
            .minOfOrNull { it.top }
    }

    fun rowBottom(serverId: Long): Int? {
        refreshIfDirty()
        return marks.values.firstOrNull { it.row.server == serverId && it.part == null }?.let {
            it.top + it.height
        }
    }
}

private data class ReadingContext(
    val layout: ChatReadingLayout,
    val row: ReadingRow,
    val parentToken: Any? = null,
)

private val LocalReadingContext = staticCompositionLocalOf<ReadingContext?> { null }
internal val LocalHoldReadingPosition = staticCompositionLocalOf<() -> Unit> { {} }

@Composable
internal fun ReadingTranscript(
    state: ScrollState,
    connection: NestedScrollConnection,
    reading: ChatReadingLayout,
    bottom: Dp,
    display: TranscriptDisplayChoice,
    holdReadingPosition: () -> Unit,
    fade: () -> Float = { 1f },
    cardActions: CardActions? = null,
    devices: ToolLocations = ToolLocations(),
    content: @Composable ColumnScope.() -> Unit,
) {
    // An independent content node gives every measurement an unscrolled coordinate system.
    // Using onPlaced avoids per-scroll-pixel callbacks across every message in a long transcript.
    Box(
        Modifier
            .fillMaxSize()
            .testTag("chat-transcript")
            .graphicsLayer { alpha = fade() }
            .nestedScroll(connection)
            .verticalScroll(state),
    ) {
        CompositionLocalProvider(
            LocalTranscriptDisplay provides display,
            LocalHoldReadingPosition provides holdReadingPosition,
            LocalCardActions provides cardActions,
            LocalToolLocations provides devices,
        ) {
            ReadingDensity {
                Column(
                    Modifier.fillMaxWidth().onPlaced(reading::contentPlaced).padding(top = 16.dp, bottom = bottom),
                    content = content,
                )
            }
        }
    }
}

@Composable
internal fun ReadingMessage(
    layout: ChatReadingLayout,
    row: ReadingRow,
    preview: PreviewMessage? = null,
    cardScopeKey: String? = null,
    content: @Composable () -> Unit,
) {
    val trackText = row.role == "user"
    val token = remember(layout, trackText) { if (trackText) layout.textSection() else Any() }
    DisposableEffect(layout, token) { onDispose { layout.remove(token) } }
    SideEffect { layout.updateMeta(token, row, null) }
    val ctx = remember(layout, row, token) { ReadingContext(layout, row, token) }
    Box(Modifier.fillMaxWidth().onPlaced { layout.placed(token, row, null, it) }) {
        if (token is ReadingTextSection) {
            CompositionLocalProvider(
                LocalReadingContext provides ctx,
                LocalPreviewMessage provides preview,
                LocalReadingText provides token,
                LocalAssistantCardScopeKey provides cardScopeKey,
                content = content,
            )
        } else {
            CompositionLocalProvider(
                LocalReadingContext provides ctx,
                LocalPreviewMessage provides preview,
                LocalAssistantCardScopeKey provides cardScopeKey,
                content = content,
            )
        }
    }
}

@Composable
internal fun ReadingSection(
    part: String?,
    content: @Composable () -> Unit,
) {
    val anchor = LocalReadingContext.current
    if (anchor == null) {
        content()
        return
    }
    val trackText = part?.startsWith("body:") == true || (part == null && anchor.row.role == "user")
    val token = remember(anchor.layout, trackText) { if (trackText) anchor.layout.textSection() else Any() }
    DisposableEffect(anchor.layout, token) { onDispose { anchor.layout.remove(token) } }
    SideEffect { anchor.layout.updateMeta(token, anchor.row, part, anchor.parentToken) }
    Box(Modifier.fillMaxWidth().onPlaced { anchor.layout.placed(token, anchor.row, part, it, anchor.parentToken) }) {
        if (token is ReadingTextSection) {
            CompositionLocalProvider(LocalReadingText provides token, content = content)
        } else {
            content()
        }
    }
}

internal const val INITIAL_TRANSCRIPT_WINDOW = 16
internal const val TRANSCRIPT_EXPAND_BATCH = 16

internal data class TranscriptWindow(
    val startIndex: Int,
    val endExclusive: Int,
    val totalCount: Int,
) {
    val isComplete: Boolean get() = startIndex <= 0 && endExclusive >= totalCount
    val range: IntRange get() = startIndex until endExclusive
}

internal fun initialTranscriptWindow(
    totalCount: Int,
    anchorIndex: Int? = null,
    initialSize: Int = INITIAL_TRANSCRIPT_WINDOW,
): TranscriptWindow {
    require(initialSize > 0)
    if (totalCount <= 0) return TranscriptWindow(0, 0, 0)
    if (totalCount <= initialSize) return TranscriptWindow(0, totalCount, totalCount)
    if (anchorIndex == null || anchorIndex !in 0 until totalCount) {
        return TranscriptWindow(totalCount - initialSize, totalCount, totalCount)
    }
    val before = initialSize / 3
    val start = (anchorIndex - before).coerceIn(0, totalCount - initialSize)
    return TranscriptWindow(start, start + initialSize, totalCount)
}

internal fun expandTranscriptWindow(
    current: TranscriptWindow,
    totalCount: Int,
    batchSize: Int = TRANSCRIPT_EXPAND_BATCH,
): TranscriptWindow {
    require(batchSize > 0)
    if (totalCount <= 0) return TranscriptWindow(0, 0, 0)
    val clampedStart = current.startIndex.coerceIn(0, totalCount)
    val clampedEnd = current.endExclusive.coerceIn(clampedStart, totalCount)
    if (clampedStart <= 0 && clampedEnd >= totalCount) {
        return TranscriptWindow(0, totalCount, totalCount)
    }
    // Expand downward to tail first if anchored near the top, then expand upward in bounded batches.
    if (clampedEnd < totalCount) {
        val nextEnd = (clampedEnd + batchSize).coerceAtMost(totalCount)
        val remaining = batchSize - (nextEnd - clampedEnd)
        val nextStart = if (remaining > 0) (clampedStart - remaining).coerceAtLeast(0) else clampedStart
        return TranscriptWindow(nextStart, nextEnd, totalCount)
    }
    val nextStart = (clampedStart - batchSize).coerceAtLeast(0)
    return TranscriptWindow(nextStart, totalCount, totalCount)
}

internal fun ensureIndexInTranscriptWindow(
    current: TranscriptWindow,
    index: Int,
    totalCount: Int,
): TranscriptWindow {
    if (totalCount <= 0) return TranscriptWindow(0, 0, 0)
    if (index !in 0 until totalCount) return current.copy(totalCount = totalCount)
    val start = minOf(current.startIndex.coerceIn(0, totalCount), index)
    val end = maxOf(current.endExclusive.coerceIn(start, totalCount), index + 1)
    return TranscriptWindow(start, end, totalCount)
}

/**
 * Reconciles an active [TranscriptWindow] across list appends, prepends (`loadMore`), edits, or
 * session resets without losing the visible range or jumping the user's reading anchor.
 */
internal fun reconcileTranscriptWindow(
    previous: TranscriptWindow,
    previousKeys: List<Any>,
    newKeys: List<Any>,
    anchorIndex: Int? = null,
    initialSize: Int = INITIAL_TRANSCRIPT_WINDOW,
): TranscriptWindow {
    val total = newKeys.size
    if (total <= 0) return TranscriptWindow(0, 0, 0)
    if (total <= initialSize) return TranscriptWindow(0, total, total)
    if (previousKeys.isEmpty() || previous.totalCount <= 0) {
        return initialTranscriptWindow(total, anchorIndex, initialSize)
    }
    val prevStart = previous.startIndex.coerceIn(0, previousKeys.size)
    val prevEnd = previous.endExclusive.coerceIn(prevStart, previousKeys.size)
    if (prevStart == 0 && prevEnd >= previousKeys.size) {
        // Already fully expanded: keep all rows visible including newly prepended or appended pages.
        return TranscriptWindow(0, total, total)
    }
    val firstKey = previousKeys.getOrNull(prevStart)
    val mappedStart = if (firstKey != null) newKeys.indexOf(firstKey) else -1
    if (mappedStart < 0) {
        return initialTranscriptWindow(total, anchorIndex, initialSize)
    }
    val wasAtTail = prevEnd >= previousKeys.size
    val width = (prevEnd - prevStart).coerceAtLeast(initialSize)
    val nextEnd = if (wasAtTail) total else (mappedStart + width).coerceIn(mappedStart + 1, total)
    val nextStart = mappedStart.coerceIn(0, (nextEnd - 1).coerceAtLeast(0))
    val base = TranscriptWindow(nextStart, nextEnd, total)
    return if (anchorIndex != null && anchorIndex in 0 until total) {
        ensureIndexInTranscriptWindow(base, anchorIndex, total)
    } else {
        base
    }
}

internal fun findTranscriptAnchorIndex(
    rows: List<ReadingRow>,
    readingPosition: ChatReadingPosition?,
    revealRowId: Long?,
    reopenedReplyRowId: Long?,
): Int? {
    if (rows.isEmpty()) return null
    if (revealRowId != null) {
        val hit = rows.indexOfFirst { it.server == revealRowId }
        if (hit >= 0) return hit
    }
    if (readingPosition != null) {
        for (candidate in readingPosition.candidates) {
            val hit = rows.indexOfFirst { candidate.row.matches(it) }
            if (hit >= 0) return hit
        }
    }
    if (reopenedReplyRowId != null) {
        val hit = rows.indexOfFirst { it.server == reopenedReplyRowId }
        if (hit >= 0) return hit
    }
    return null
}

/**
 * Generates prepend/append-stable unique Compose `key(...)` tokens for every row in a transcript
 * timeline so prepending earlier history pages or expanding an initial window reuses existing
 * row compositions and reading anchors without re-parsing or recreating them.
 */
internal fun transcriptRowKeys(rows: List<ReadingRow>): List<Any> {
    if (rows.isEmpty()) return emptyList()
    val counts = HashMap<String, Int>(rows.size * 2)
    return ArrayList<Any>(rows.size).apply {
        for (row in rows) {
            val base =
                when {
                    row.server != null -> "s:${row.server}:${row.role}"
                    !row.admission.isNullOrBlank() -> "a:${row.admission}:${row.role}"
                    row.time > 0L -> "t:${row.time}:${row.role}"
                    row.local != null -> "l:${System.identityHashCode(row.local)}:${row.role}"
                    else -> "r:${row.role}"
                }
            val ordinal = counts.getOrDefault(base, 0)
            counts[base] = ordinal + 1
            add(if (ordinal == 0) base else "$base#$ordinal")
        }
    }
}

internal class TranscriptWindowController {
    private var committedWindow: TranscriptWindow = TranscriptWindow(0, 0, 0)
    private var committedKeys: List<Any> = emptyList()
    internal var expandTick by mutableIntStateOf(0)
        private set

    val currentWindow: TranscriptWindow get() = committedWindow

    /**
     * Pure computation safe to call during composition (never mutates Compose snapshot state).
     */
    fun computeWindow(
        keys: List<Any>,
        anchorIndex: Int?,
    ): TranscriptWindow {
        // Subscribe callers in composition to effect-driven batch expansions.
        if (expandTick < 0) return committedWindow
        return if (keys == committedKeys) {
            if (anchorIndex != null && anchorIndex in 0 until keys.size && anchorIndex !in committedWindow.range) {
                ensureIndexInTranscriptWindow(committedWindow, anchorIndex, keys.size)
            } else {
                committedWindow
            }
        } else {
            reconcileTranscriptWindow(committedWindow, committedKeys, keys, anchorIndex)
        }
    }

    /** Called strictly from [SideEffect] after composition succeeds. */
    fun commit(
        window: TranscriptWindow,
        keys: List<Any>,
    ) {
        committedWindow = window
        committedKeys = keys
    }

    fun isComplete(totalCount: Int): Boolean =
        totalCount <= 0 || (committedWindow.startIndex <= 0 && committedWindow.endExclusive >= totalCount)

    /**
     * Expands by one batch (called strictly from [LaunchedEffect], never during composition).
     * Returns `true` when the window expanded, or `false` if already complete or blocked from
     * unanchored upward prepending.
     */
    fun expandOnce(
        totalCount: Int,
        batchSize: Int = TRANSCRIPT_EXPAND_BATCH,
        allowUpwardPrepend: () -> Boolean = { true },
    ): Boolean = expandStep(totalCount, batchSize, allowUpwardPrepend) == TranscriptExpandResult.Expanded

    internal fun expandStep(
        totalCount: Int,
        batchSize: Int = TRANSCRIPT_EXPAND_BATCH,
        allowUpwardPrepend: () -> Boolean = { true },
    ): TranscriptExpandResult {
        if (isComplete(totalCount)) return TranscriptExpandResult.Complete
        val next = expandTranscriptWindow(committedWindow, totalCount, batchSize)
        if (next == committedWindow) return TranscriptExpandResult.Complete
        if (next.startIndex < committedWindow.startIndex && !allowUpwardPrepend()) {
            return TranscriptExpandResult.BlockedByAnchor
        }
        committedWindow = next
        expandTick++
        return TranscriptExpandResult.Expanded
    }
}

internal enum class TranscriptExpandResult {
    Expanded,
    BlockedByAnchor,
    Complete,
}

internal data class TranscriptRenderSlice(
    val window: TranscriptWindow,
    val rowKeys: List<Any>,
)

@Composable
internal fun rememberTranscriptRenderSlice(
    sessionKey: String,
    timeline: List<SubagentTimelineMessage>,
    readingPosition: ChatReadingPosition?,
    revealRowId: Long?,
    reopenedReplyRowId: Long?,
    scrollState: ScrollState,
    following: Boolean = true,
    ensureAnchorBeforePrepend: () -> Boolean = { true },
    revealLocal: ChatMsg? = null,
    readingLayout: ChatReadingLayout? = null,
): TranscriptRenderSlice {
    val rows = remember(timeline) { timeline.map { it.readingRow() } }
    val rowKeys = remember(rows) { transcriptRowKeys(rows) }
    val anchorIndex =
        remember(rows, readingPosition, revealRowId, reopenedReplyRowId, revealLocal) {
            revealLocal?.let { message -> rows.indexOfFirst { it.local === message }.takeIf { it >= 0 } }
                ?: findTranscriptAnchorIndex(rows, readingPosition, revealRowId, reopenedReplyRowId)
        }
    val controller = remember(sessionKey) { TranscriptWindowController() }
    val active = controller.computeWindow(rowKeys, anchorIndex)
    SideEffect { controller.commit(active, rowKeys) }
    val canPrependSafely by rememberUpdatedState(
        newValue = { following || ensureAnchorBeforePrepend() },
    )
    val hasAnchorOrFollow = following || readingPosition != null
    LaunchedEffect(sessionKey, rowKeys.size, hasAnchorOrFollow) {
        while (!controller.isComplete(rowKeys.size)) {
            if (scrollState.isScrollInProgress) {
                snapshotFlow { !scrollState.isScrollInProgress }.first { it }
            }
            withFrameNanos { }
            if (scrollState.isScrollInProgress) continue
            when (controller.expandStep(rowKeys.size, allowUpwardPrepend = canPrependSafely)) {
                TranscriptExpandResult.Expanded -> Unit
                TranscriptExpandResult.Complete -> break
                TranscriptExpandResult.BlockedByAnchor -> {
                    val lastRev = readingLayout?.revision
                    val lastScroll = scrollState.value
                    val lastViewport = scrollState.viewportSize
                    val lastInProgress = scrollState.isScrollInProgress
                    snapshotFlow {
                        scrollState.isScrollInProgress != lastInProgress ||
                            scrollState.viewportSize != lastViewport ||
                            scrollState.value != lastScroll ||
                            (readingLayout != null && readingLayout.revision != lastRev)
                    }.first { it }
                }
            }
        }
    }
    return TranscriptRenderSlice(active, rowKeys)
}

internal const val DEFAULT_READING_POSITION_CAP = 80
private const val READING_POS_KEY_PREFIX = "pos:"

internal fun readingPositionPrefix(owner: String): String {
    val scope = owner.trim().trimEnd('/')
    return "$READING_POS_KEY_PREFIX${scope.length}:$scope|"
}

private const val MAX_PERSISTED_MARKS = 6
private const val MAX_PERSISTED_PART_CHARS = 128

internal fun compactReadingMarks(candidates: List<ReadingMark>): List<ReadingMark> {
    val durable =
        candidates
            .filter { mark ->
                mark.row.server != null || !mark.row.admission.isNullOrBlank() || mark.row.time > 0L
            }.map { mark ->
                mark.copy(
                    row = mark.row.copy(local = null),
                    part = mark.part?.take(MAX_PERSISTED_PART_CHARS),
                )
            }.distinctBy { listOf(it.row.role, it.row.server, it.row.admission, it.row.time, it.part) }
    if (durable.size <= MAX_PERSISTED_MARKS) return durable
    val selected = LinkedHashSet<ReadingMark>(MAX_PERSISTED_MARKS)
    val primary = durable.first()
    selected.add(primary)
    durable.firstOrNull { it.part == null && it.row.matches(primary.row) }?.let(selected::add)
    durable.firstOrNull { !it.row.matches(primary.row) }?.let(selected::add)
    for (mark in durable) {
        if (selected.size >= MAX_PERSISTED_MARKS) break
        selected.add(mark)
    }
    return selected.toList()
}

/**
 * Persists compact content-anchored 1:1 chat reading positions per `(accountKey, profile, stableSessionId)`
 * with bounded LRU eviction so cold restarts return to the exact read paragraph and fall back safely if
 * the anchor row/section was removed or truncated.
 */
internal class ChatReadingPositionStore(
    private val prefs: SharedPreferences,
    accountKey: String,
    private val maxEntries: Int = DEFAULT_READING_POSITION_CAP,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val keyPrefix = readingPositionPrefix(accountKey)
    private val timestampCache = HashMap<String, Pair<String, Long>>()

    init {
        require(maxEntries > 0)
    }

    private fun entryKey(
        profile: String?,
        sessionId: String,
    ): String {
        val normalizedProfile = profile?.trim().orEmpty()
        return "$keyPrefix${normalizedProfile.length}:$normalizedProfile:$sessionId"
    }

    private fun entryProfile(key: String): String? {
        if (!key.startsWith(keyPrefix)) return null
        val rest = key.removePrefix(keyPrefix)
        val colon = rest.indexOf(':')
        if (colon <= 0) return null
        val len = rest.substring(0, colon).toIntOrNull() ?: return null
        val start = colon + 1
        if (len < 0 || start + len > rest.length) return null
        return rest.substring(start, start + len)
    }

    private fun readRawEntry(key: String): String? =
        try {
            prefs.getString(key, null)
        } catch (_: ClassCastException) {
            prefs.edit().remove(key).apply()
            synchronized(timestampCache) { timestampCache.remove(key) }
            null
        }

    fun peek(
        profile: String?,
        sessionId: String?,
    ): ChatReadingPosition? {
        val id = sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val key = entryKey(profile, id)
        val raw = readRawEntry(key) ?: return null
        val decoded = decodeEntry(raw)
        if (decoded == null) {
            prefs.edit().remove(key).apply()
            synchronized(timestampCache) { timestampCache.remove(key) }
            return null
        }
        return decoded.first
    }

    fun peekAny(
        profile: String?,
        vararg sessionIds: String?,
    ): ChatReadingPosition? {
        val seen = HashSet<String>()
        for (raw in sessionIds) {
            val id = raw?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (!seen.add(id)) continue
            peek(profile, id)?.let { return it }
        }
        return null
    }

    fun read(
        profile: String?,
        sessionId: String?,
    ): ChatReadingPosition? {
        val id = sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val key = entryKey(profile, id)
        val raw = readRawEntry(key) ?: return null
        val decoded = decodeEntry(raw)
        if (decoded == null) {
            prefs.edit().remove(key).apply()
            synchronized(timestampCache) { timestampCache.remove(key) }
            return null
        }
        val (position, _) = decoded
        val timestamp = now()
        val touched = encodeEntry(position, timestamp)
        if (touched != raw) {
            prefs.edit().putString(key, touched).apply()
            synchronized(timestampCache) { timestampCache[key] = touched to timestamp }
        }
        return position
    }

    fun readAny(
        profile: String?,
        vararg sessionIds: String?,
    ): ChatReadingPosition? {
        val seen = HashSet<String>()
        for (raw in sessionIds) {
            val id = raw?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (!seen.add(id)) continue
            read(profile, id)?.let { return it }
        }
        return null
    }

    fun save(
        profile: String?,
        sessionId: String?,
        position: ChatReadingPosition?,
    ) {
        val id = sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val key = entryKey(profile, id)
        if (position == null) {
            if (prefs.contains(key)) {
                prefs.edit().remove(key).apply()
                synchronized(timestampCache) { timestampCache.remove(key) }
            }
            return
        }
        val compact = compactReadingMarks(position.candidates)
        if (compact.isEmpty()) {
            if (prefs.contains(key)) {
                prefs.edit().remove(key).apply()
                synchronized(timestampCache) { timestampCache.remove(key) }
            }
            return
        }
        val timestamp = now()
        val encoded = encodeEntry(ChatReadingPosition(compact, position.scroll), timestamp)
        val editor = prefs.edit().putString(key, encoded)
        val all = prefs.all
        val otherKeys = all.keys.filter { it.startsWith(keyPrefix) && it != key }
        val overflow = otherKeys.size + 1 - maxEntries
        synchronized(timestampCache) {
            timestampCache.keys.retainAll { it == key || it in all }
            timestampCache[key] = encoded to timestamp
            if (overflow > 0) {
                val existing =
                    otherKeys.map { k ->
                        val raw = all[k] as? String
                        val at =
                            if (raw == null) {
                                0L
                            } else {
                                val cached = timestampCache[k]
                                if (cached != null && cached.first == raw) {
                                    cached.second
                                } else {
                                    decodeTimestampFast(raw).also { timestampCache[k] = raw to it }
                                }
                            }
                        k to at
                    }
                existing
                    .sortedBy { it.second }
                    .take(overflow)
                    .forEach { (evictKey, _) ->
                        editor.remove(evictKey)
                        timestampCache.remove(evictKey)
                    }
            }
        }
        editor.apply()
    }

    fun remove(
        profile: String?,
        sessionId: String?,
    ) {
        val id = sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val key = entryKey(profile, id)
        if (prefs.contains(key)) {
            prefs.edit().remove(key).apply()
            synchronized(timestampCache) { timestampCache.remove(key) }
        }
    }

    fun retainProfiles(
        allowedProfiles: Set<String>,
        defaultProfile: String? = null,
    ) {
        val allowDefault = defaultProfile == null || defaultProfile in allowedProfiles
        val toRemove =
            prefs.all.keys.filter { key ->
                val storedProfile = entryProfile(key) ?: return@filter false
                if (storedProfile.isEmpty()) !allowDefault else storedProfile !in allowedProfiles
            }
        if (toRemove.isEmpty()) return
        val editor = prefs.edit()
        synchronized(timestampCache) {
            toRemove.forEach {
                editor.remove(it)
                timestampCache.remove(it)
            }
        }
        editor.apply()
    }

    fun clear() {
        val toRemove = prefs.all.keys.filter { it.startsWith(keyPrefix) }
        if (toRemove.isEmpty()) return
        val editor = prefs.edit()
        synchronized(timestampCache) {
            toRemove.forEach {
                editor.remove(it)
                timestampCache.remove(it)
            }
        }
        editor.apply()
    }

    private fun encodeEntry(
        position: ChatReadingPosition,
        at: Long,
    ): String {
        val marks = JSONArray()
        for (mark in position.candidates) {
            val row =
                JSONObject()
                    .put("role", mark.row.role)
                    .put("time", mark.row.time)
                    .put("top", mark.top)
                    .put("height", mark.height)
            mark.row.server?.let { row.put("server", it) }
            val admission = mark.row.admission?.takeIf { it.isNotBlank() }
            if (admission != null) row.put("admission", admission)
            val part = mark.part?.takeIf { it.isNotEmpty() }
            if (part != null) row.put("part", part)
            mark.line?.let {
                row.put(
                    "line",
                    JSONArray()
                        .put(it.block)
                        .put(it.character)
                        .put(it.top)
                        .put(it.height),
                )
            }
            marks.put(row)
        }
        return JSONObject()
            .put("at", at)
            .put("scroll", position.scroll)
            .put("marks", marks)
            .toString()
    }

    private fun decodeTimestampFast(raw: String): Long = extractReadingPositionTimestamp(raw) ?: decodeTimestamp(raw)

    private fun decodeTimestamp(raw: String): Long = runCatching { JSONObject(raw).optLong("at", 0L) }.getOrDefault(0L)

    private fun decodeEntry(raw: String): Pair<ChatReadingPosition, Long>? =
        runCatching {
            val json = JSONObject(raw)
            val scroll = json.getInt("scroll")
            val at = json.optLong("at", 0L)
            val array = json.getJSONArray("marks")
            val marks =
                buildList {
                    for (index in 0 until array.length()) {
                        val obj = array.getJSONObject(index)
                        val role = obj.getString("role")
                        if (role.isBlank()) continue
                        val server = if (obj.has("server") && !obj.isNull("server")) obj.getLong("server") else null
                        val admission = (obj.opt("admission") as? String)?.takeIf { it.isNotBlank() }
                        val time = obj.optLong("time", 0L)
                        if (server == null && admission == null && time <= 0L) continue
                        val part = (obj.opt("part") as? String)?.takeIf { it.isNotEmpty() }
                        val top = obj.getInt("top")
                        val height = obj.getInt("height")
                        val line =
                            obj.optJSONArray("line")?.let { parts ->
                                val block = parts.optInt(0, -1)
                                val character = parts.optInt(1, -1)
                                val offset = parts.optInt(2, -1)
                                val size = parts.optInt(3, 0)
                                if (block < 0 || character < 0 || offset !in 0 until height || size !in 1..height) {
                                    null
                                } else {
                                    ReadingLine(block, character, offset, size)
                                }
                            }
                        add(ReadingMark(ReadingRow(role, server, admission, time), part, top, height, line))
                    }
                }
            if (marks.isEmpty()) null else ChatReadingPosition(marks, scroll) to at
        }.getOrNull()

    fun hydrateSession(
        session: SessionState,
        logged: Boolean,
        canDisplayProfile: (String?) -> Boolean,
        crossesForkBoundary: (SessionState) -> Boolean,
        touch: Boolean = true,
    ) {
        if (!logged ||
            session.readingPosition != null ||
            session.hostedRoomKey != null ||
            session.stale ||
            session.placeholderSid
        ) {
            return
        }
        if (!canDisplayProfile(session.botProfile) || crossesForkBoundary(session)) return
        val restored =
            if (touch) {
                readAny(session.botProfile, session.storedSessionId, session.sessionId)
            } else {
                peekAny(session.botProfile, session.storedSessionId, session.sessionId)
            }
        if (restored != null) session.readingPosition = restored
    }

    fun touchSession(
        session: SessionState,
        logged: Boolean,
        canDisplayProfile: (String?) -> Boolean,
        crossesForkBoundary: (SessionState) -> Boolean,
    ) {
        if (!logged ||
            session.readingPosition == null ||
            session.hostedRoomKey != null ||
            session.stale ||
            session.placeholderSid
        ) {
            return
        }
        if (!canDisplayProfile(session.botProfile) || crossesForkBoundary(session)) return
        readAny(session.botProfile, session.storedSessionId, session.sessionId)
    }

    fun saveSessionNow(
        session: SessionState,
        logged: Boolean,
        canDisplayProfile: (String?) -> Boolean,
        crossesForkBoundary: (SessionState) -> Boolean,
    ) {
        if (!logged || !canDisplayProfile(session.botProfile)) return
        val sid = stableReadingSessionId(session, crossesForkBoundary) ?: return
        if (session.readingPosition == null && session.readingPositionRevision == 0) return
        save(session.botProfile, sid, session.readingPosition)
    }
}

internal fun stableReadingSessionId(
    session: SessionState,
    crossesForkBoundary: (SessionState) -> Boolean,
): String? {
    if (session.hostedRoomKey != null || session.stale || session.placeholderSid || crossesForkBoundary(session)) {
        return null
    }
    return (session.storedSessionId ?: session.sessionId)?.takeIf { it.isNotBlank() }
}
