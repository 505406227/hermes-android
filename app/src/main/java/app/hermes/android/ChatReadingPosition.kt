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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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
            val row = current.filter { old.row.matches(it.row) }
            val now = row.firstOrNull { old.part == it.part } ?: matchingBody(old.part, row) ?: continue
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
    var revision by mutableIntStateOf(0)
        private set

    fun textSection() = ReadingTextSection { revision++ }

    fun contentPlaced(coords: LayoutCoordinates) {
        val first = content !== coords
        content = coords
        if (first) for ((token, child) in geometry) update(token, child)
    }

    fun placed(
        token: Any,
        row: ReadingRow,
        part: String?,
        coords: LayoutCoordinates,
    ) {
        val child = children[token]
        if (child == null || child.first !== row || child.second != part) children[token] = row to part
        if (geometry[token] !== coords) geometry[token] = coords
        if (token is ReadingTextSection) token.root = coords
        update(token, coords)
    }

    private fun update(
        token: Any,
        coords: LayoutCoordinates,
    ) {
        val origin = content?.takeIf { it.isAttached } ?: return
        if (!coords.isAttached) return
        val (row, part) = children[token] ?: return
        val top = origin.localPositionOf(coords, Offset.Zero).y.roundToInt()
        val previous = marks[token]
        val height = coords.size.height
        if (previous != null && previous.top == top && previous.height == height && previous.row == row && previous.part == part) return
        val mark = ReadingMark(row, part, top, height)
        if (previous != null) sections.remove(previous)
        marks[token] = mark
        if (token is ReadingTextSection) sections[mark] = token
        revision++
    }

    fun remove(token: Any) {
        geometry.remove(token)
        children.remove(token)
        marks.remove(token)?.let {
            sections.remove(it)
            revision++
        }
    }

    fun capture(
        scroll: Int,
        height: Int,
    ): ChatReadingPosition? {
        val position = captureReadingPosition(marks.values, scroll, height) ?: return null
        val first = position.candidates.first()
        val line = sections[first]?.capture(scroll - first.top) ?: return position
        return position.copy(candidates = listOf(first.copy(line = line)) + position.candidates.drop(1))
    }

    fun restore(position: ChatReadingPosition): Int? = position.restore(marks.values) { mark, line -> sections[mark]?.resolve(line) }

    fun source(
        id: Long,
        role: String? = null,
    ): Int? = marks.values.firstOrNull { it.row.server == id && it.part == null && (role == null || role == it.row.role) }?.top

    fun source(row: ReadingRow): Int? = marks.values.firstOrNull { it.part == null && it.row.matches(row) }?.top

    fun previewTop(turn: Long): Int? =
        marks.values.asSequence()
            .filter { it.row.role == "assistant" && it.row.time == turn && it.part?.startsWith("page:") == true }
            .minOfOrNull { it.top }

    fun rowBottom(serverId: Long): Int? =
        marks.values.firstOrNull { it.row.server == serverId && it.part == null }?.let {
            it.top +
                it.height
        }
}

private data class ReadingContext(
    val layout: ChatReadingLayout,
    val row: ReadingRow,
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
                    Modifier.fillMaxWidth().onGloballyPositioned(reading::contentPlaced).padding(top = 16.dp, bottom = bottom),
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
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalReadingContext provides ReadingContext(layout, row),
        LocalPreviewMessage provides preview,
    ) { ReadingSection(null, content) }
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
    Box(Modifier.fillMaxWidth().onGloballyPositioned { anchor.layout.placed(token, anchor.row, part, it) }) {
        if (token is ReadingTextSection) {
            CompositionLocalProvider(LocalReadingText provides token, content = content)
        } else {
            content()
        }
    }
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

    fun peek(
        profile: String?,
        sessionId: String?,
    ): ChatReadingPosition? {
        val id = sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val key = entryKey(profile, id)
        val raw = prefs.getString(key, null) ?: return null
        val decoded = decodeEntry(raw)
        if (decoded == null) {
            prefs.edit().remove(key).apply()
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
        val raw = prefs.getString(key, null) ?: return null
        val decoded = decodeEntry(raw)
        if (decoded == null) {
            prefs.edit().remove(key).apply()
            return null
        }
        val (position, _) = decoded
        val touched = encodeEntry(position, now())
        if (touched != raw) {
            prefs.edit().putString(key, touched).apply()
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
            if (prefs.contains(key)) prefs.edit().remove(key).apply()
            return
        }
        val compact = compactReadingMarks(position.candidates)
        if (compact.isEmpty()) {
            if (prefs.contains(key)) prefs.edit().remove(key).apply()
            return
        }
        val encoded = encodeEntry(ChatReadingPosition(compact, position.scroll), now())
        val editor = prefs.edit().putString(key, encoded)
        val existing =
            prefs.all
                .filterKeys { it.startsWith(keyPrefix) && it != key }
                .map { (k, v) -> k to ((v as? String)?.let(::decodeTimestamp) ?: 0L) }
        val overflow = existing.size + 1 - maxEntries
        if (overflow > 0) {
            existing
                .sortedBy { it.second }
                .take(overflow)
                .forEach { (evictKey, _) -> editor.remove(evictKey) }
        }
        editor.apply()
    }

    fun remove(
        profile: String?,
        sessionId: String?,
    ) {
        val id = sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val key = entryKey(profile, id)
        if (prefs.contains(key)) prefs.edit().remove(key).apply()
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
        toRemove.forEach(editor::remove)
        editor.apply()
    }

    fun clear() {
        val toRemove = prefs.all.keys.filter { it.startsWith(keyPrefix) }
        if (toRemove.isEmpty()) return
        val editor = prefs.edit()
        toRemove.forEach(editor::remove)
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
}
