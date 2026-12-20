package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.text.TextLayoutResult
import kotlin.math.roundToInt

/** A block is identified by its Markdown source offset, a character by its displayed UTF-16 offset. */
internal data class ReadingLine(
    val block: Int,
    val character: Int,
    val top: Int,
    val height: Int,
) {
    fun target(
        oldScrollInPart: Int,
        now: ReadingLine,
    ): Int {
        val clipped = (oldScrollInPart - top).coerceIn(0, height - 1)
        return now.top + (clipped.toLong() * now.height / height).toInt()
    }
}

internal val LocalReadingText = staticCompositionLocalOf<ReadingTextSection?> { null }

/** Layouts belong to this composition only. Positions retained by the session contain numbers only. */
internal class ReadingTextSection(
    private val changed: () -> Unit,
) {
    var root: LayoutCoordinates? = null
    private val leaves = sortedMapOf<Int, ReadingTextLeaf>()
    private var ordered: List<ReadingTextLeaf>? = null

    fun attach(leaf: ReadingTextLeaf) {
        leaves[leaf.start] = leaf
        ordered = null
    }

    fun detach(leaf: ReadingTextLeaf) {
        if (leaves[leaf.start] === leaf) {
            leaves.remove(leaf.start)
            ordered = null
        }
    }

    fun leaf(start: Int) = ReadingTextLeaf(start, changed)

    fun capture(y: Int): ReadingLine? {
        val origin = root?.takeIf { it.isAttached } ?: return null
        val blocks = ordered ?: leaves.values.toList().also { ordered = it }
        // Paragraphs and code fences are laid out in document order. Avoid walking a long answer
        // on every scroll event. Gaps (images, tables and cards) retain the section fallback.
        var low = 0
        var high = blocks.lastIndex
        while (low <= high) {
            val middle = (low + high) ushr 1
            val leaf = blocks[middle]
            val coords = leaf.coords?.takeIf { it.isAttached } ?: return null
            val top = origin.localPositionOf(coords, Offset.Zero).y.roundToInt()
            when {
                top > y -> high = middle - 1
                top + coords.size.height <= y -> low = middle + 1
                else -> return leaf.locate(origin, y, null)
            }
        }
        return null
    }

    fun resolve(line: ReadingLine): ReadingLine? {
        val origin = root?.takeIf { it.isAttached } ?: return null
        return leaves[line.block]?.locate(origin, 0, line.character)
    }
}

internal class ReadingTextLeaf(
    val start: Int,
    changed: () -> Unit,
) {
    var coords: LayoutCoordinates? = null
        private set
    private var result: TextLayoutResult? = null
    val modifier = Modifier.onPlaced { coords = it }
    val onLayout: (TextLayoutResult) -> Unit = { fresh ->
        val old = result
        result = fresh
        if (old == null || old.size != fresh.size || old.lineCount != fresh.lineCount) changed()
    }

    fun locate(
        origin: LayoutCoordinates,
        y: Int,
        character: Int?,
    ): ReadingLine? {
        val placed = coords?.takeIf { it.isAttached } ?: return null
        val text = result ?: return null
        if (text.lineCount <= 0) return null
        val top = origin.localPositionOf(placed, Offset.Zero).y
        val index =
            if (character == null) {
                text.getLineForVerticalPosition(y - top)
            } else {
                if (character !in 0..text.layoutInput.text.length) return null
                text.getLineForOffset(character)
            }
        val lineTop = text.getLineTop(index)
        val height = (text.getLineBottom(index) - lineTop).roundToInt().coerceAtLeast(1)
        return ReadingLine(start, text.getLineStart(index), (top + lineTop).roundToInt(), height)
    }
}

@Composable
internal fun rememberReadingText(start: Int?): ReadingTextLeaf? {
    val section = LocalReadingText.current ?: return null
    if (start == null) return null
    val leaf = remember(section, start) { section.leaf(start) }
    DisposableEffect(leaf) {
        section.attach(leaf)
        onDispose { section.detach(leaf) }
    }
    return leaf
}
