package app.hermes.android

import org.commonmark.Extension
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Node
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

/**
 * Shared CommonMark extensions (tables, GFM strikethrough, and read-only task list items).
 */
internal val assistantMarkdownExtensions: List<Extension> =
    listOf(
        TablesExtension.create(),
        StrikethroughExtension.create(),
        TaskListItemsExtension.create(),
    )

internal val assistantMarkdownParser =
    Parser
        .builder()
        .extensions(assistantMarkdownExtensions)
        .includeSourceSpans(IncludeSourceSpans.BLOCKS)
        .build()
private val lineBreaks = charArrayOf('\r', '\n')

internal class AssistantCodeFence(
    val start: Int,
    val endExclusive: Int,
    val bodyStart: Int,
    val language: String,
    /** 结束围栏已经到齐；没到齐的围栏一律按代码块显示。 */
    val closed: Boolean,
    private val sourceRanges: List<IntRange>,
) {
    val isMermaid: Boolean
        get() = language.equals("mermaid", ignoreCase = true)

    fun visibleCode(
        source: String,
        visibleEnd: Int,
    ): String =
        buildString {
            for (range in sourceRanges) {
                if (range.first >= visibleEnd) break
                append(source, range.first, minOf(range.last + 1, visibleEnd))
            }
        }
}

internal fun assistantCodeFences(
    source: String,
    document: Node? = null,
): List<AssistantCodeFence> {
    if ("```" !in source && "~~~" !in source) return emptyList()
    val pending = ArrayDeque<Node>()
    (document ?: assistantMarkdownParser.parse(source)).firstChild?.let(pending::addLast)
    return buildList {
        while (pending.isNotEmpty()) {
            val node = pending.removeLast()
            node.next?.let(pending::addLast)
            if (node is FencedCodeBlock) {
                node.sourceFence(source)?.let(::add)
            } else {
                node.firstChild?.let(pending::addLast)
            }
        }
    }
}

private fun FencedCodeBlock.sourceFence(source: String): AssistantCodeFence? {
    val spans = sourceSpans
    val opener = spans.firstOrNull() ?: return null
    val bodyStart = source.afterLine(opener.inputIndex + opener.length)
    val ranges = mutableListOf<IntRange>()
    var nextLine = bodyStart
    var nextSpan = 1
    // The AST supplies membership and column offsets, but its literal normalizes line endings
    // and removes opener indentation. Use just its line count to include empty source lines.
    repeat(literal.count { it == '\n' }) { index ->
        val ending = source.indexOfAny(lineBreaks, nextLine).takeIf { it >= 0 } ?: source.length
        val span = spans.getOrNull(nextSpan)?.takeIf { it.lineIndex == opener.lineIndex + index + 1 }
        val start = span?.inputIndex ?: ending
        if (span != null) nextSpan++
        nextLine = source.afterLine(ending)
        ranges.appendRange(start, nextLine)
    }
    val last = spans.last()
    val end = if (closingFenceLength == null) nextLine else source.afterLine(last.inputIndex + last.length)
    return AssistantCodeFence(
        start = opener.inputIndex - opener.columnIndex,
        endExclusive = end,
        bodyStart = bodyStart,
        language = info.orEmpty().takeWhile { !it.isWhitespace() },
        closed = closingFenceLength != null,
        sourceRanges = ranges,
    )
}

private fun String.afterLine(ending: Int): Int =
    when {
        ending == length -> length
        this[ending] == '\r' && getOrNull(ending + 1) == '\n' -> ending + 2
        else -> ending + 1
    }

private fun MutableList<IntRange>.appendRange(
    start: Int,
    endExclusive: Int,
) {
    if (start >= endExclusive) return
    val previous = lastOrNull()
    if (previous != null && previous.last + 1 == start) {
        this[lastIndex] = previous.first until endExclusive
    } else {
        add(start until endExclusive)
    }
}
