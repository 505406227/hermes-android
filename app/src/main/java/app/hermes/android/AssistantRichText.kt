package app.hermes.android

import androidx.compose.runtime.Immutable
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListBlock
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import java.net.URI

internal data class AssistantInlineStyle(
    val strong: Boolean = false,
    val emphasis: Boolean = false,
    val code: Boolean = false,
    val url: String? = null,
    val strikethrough: Boolean = false,
)

internal data class AssistantRun(
    val text: String,
    val style: AssistantInlineStyle = AssistantInlineStyle(),
)

/**
 * Zero-network Markdown image metadata. The client never issues HTTP/DNS requests for third-party
 * image URLs; only valid public `https://` URLs expose a manual "open in browser" action.
 */
@Immutable
internal data class AssistantMarkdownImage(
    val alt: String,
    val rawUrl: String,
    val safeHttpsUrl: String?,
    val displayDomain: String?,
    val blocked: Boolean,
    val inlineFormat: WebFormat? = null,
)

/** GFM 表格。[rowEnds] 是表头和每个数据行在原文里的结束位置，流式显示时只露出已到齐的行。 */
internal class AssistantTable(
    val header: List<List<AssistantRun>>,
    val rows: List<List<List<AssistantRun>>>,
    val rightAligned: List<Boolean>,
    val rowEnds: List<Int>,
) {
    val columns: Int get() = header.size

    fun visibleRows(visible: Int): Int = rowEnds.drop(1).count { it <= visible }
}

internal data class AssistantRichBlock(
    val lineStart: Int,
    val start: Int,
    val end: Int,
    val runs: List<AssistantRun>,
    val plainSource: Boolean,
    val heading: Int = 0,
    val quoted: Boolean = false,
    val listDepth: Int = 0,
    val marker: String? = null,
    val divider: Boolean = false,
    val table: AssistantTable? = null,
    val taskChecked: Boolean? = null,
    val images: List<AssistantMarkdownImage> = emptyList(),
    val standaloneImageOnly: Boolean = false,
    val mathBlock: LatexBlockExpression? = null,
    val externalRefs: List<ExternalPreviewRef> = emptyList(),
) {
    fun visibleRuns(
        source: String,
        visible: Int,
    ): List<AssistantRun> =
        when {
            visible >= end -> runs
            visible <= start -> emptyList()
            plainSource -> listOf(AssistantRun(source.substring(start, visible)))
            // Only parse the currently revealed part of this paragraph. This also handles still-open
            // delimiters, entity references and link labels whose destinations have not arrived.
            else -> visibleProseRuns(source.substring(lineStart, visible))
        }
}

/** The full block already owns its previews and images. A partial paragraph only needs its inline runs. */
internal fun visibleProseRuns(fragment: String): List<AssistantRun> {
    val tree = assistantMarkdownParser.parse(fragment)
    val only = tree.firstChild
    if ((only is Paragraph || only is Heading) && only.next == null && only.sourceSpans.isNotEmpty()) {
        return inlineRuns(only)
    }
    return assistantRichBlocks(fragment, tree).flatMap { it.runs }
}

internal fun safeAssistantUrl(value: String): String? {
    if (value.isBlank() || value.any { it.isWhitespace() || it.isISOControl() }) return null
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    return value.takeIf {
        (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) &&
            !uri.host.isNullOrEmpty() &&
            uri.rawUserInfo == null
    }
}

/**
 * Classifies a Markdown image target strictly without performing any network or DNS operations.
 * Only well-formed `https://` URLs with no userinfo and non-host-file paths are eligible for
 * user-initiated external browser opening; `http://`, `file://`, `content://`, `javascript:`,
 * arbitrary data URLs and `/api/files*` / `/api/fs*` paths are blocked. Base64 raster images render offline.
 */
internal fun classifyAssistantImage(
    alt: String,
    rawUrl: String,
): AssistantMarkdownImage {
    val trimmedAlt = alt.trim()
    val trimmedUrl = rawUrl.trim()
    inlineImageFormat(trimmedUrl)?.let {
        return AssistantMarkdownImage(trimmedAlt, trimmedUrl, null, null, blocked = false, inlineFormat = it)
    }
    if (trimmedUrl.isEmpty() || trimmedUrl.any { it.isWhitespace() || it.isISOControl() }) {
        return AssistantMarkdownImage(trimmedAlt, trimmedUrl, safeHttpsUrl = null, displayDomain = null, blocked = true)
    }
    val lower = trimmedUrl.lowercase()
    if (lower.startsWith("/api/files") ||
        lower.startsWith("/api/fs") ||
        lower.startsWith("api/files") ||
        lower.startsWith("api/fs") ||
        lower.startsWith("file:") ||
        lower.startsWith("data:") ||
        lower.startsWith("content:") ||
        lower.startsWith("javascript:") ||
        lower.startsWith("http:") ||
        trimmedUrl.startsWith("/") ||
        trimmedUrl.startsWith(".")
    ) {
        return AssistantMarkdownImage(trimmedAlt, trimmedUrl, safeHttpsUrl = null, displayDomain = null, blocked = true)
    }
    val uri = runCatching { URI(trimmedUrl) }.getOrNull()
    val host = uri?.host?.takeIf { it.isNotBlank() }
    val pathLower = uri?.rawPath.orEmpty().lowercase()
    val blockedPath =
        pathLower.startsWith("/api/files") ||
            pathLower.startsWith("/api/fs") ||
            "/api/files/" in pathLower ||
            "/api/fs/" in pathLower
    val isSafeHttps =
        uri != null &&
            uri.scheme.equals("https", ignoreCase = true) &&
            host != null &&
            uri.rawUserInfo == null &&
            !blockedPath
    return if (isSafeHttps) {
        AssistantMarkdownImage(
            alt = trimmedAlt,
            rawUrl = trimmedUrl,
            safeHttpsUrl = trimmedUrl,
            displayDomain = host.lowercase(),
            blocked = false,
        )
    } else {
        AssistantMarkdownImage(
            alt = trimmedAlt,
            rawUrl = trimmedUrl,
            safeHttpsUrl = null,
            displayDomain = null,
            blocked = true,
        )
    }
}

internal fun assistantRichBlocks(
    source: String,
    document: Node = assistantMarkdownParser.parse(source),
): List<AssistantRichBlock> {
    if (source.isBlank()) return emptyList()
    val blocks = mutableListOf<AssistantRichBlock>()

    fun leaf(
        node: Node,
        quoted: Boolean,
        listDepth: Int,
    ) {
        val first = node.sourceSpans.firstOrNull() ?: return
        val last = node.sourceSpans.last()
        val start = first.inputIndex
        val end = last.inputIndex + last.length
        val extractedImages = mutableListOf<AssistantMarkdownImage>()
        val runs =
            when (node) {
                is HtmlBlock -> listOf(AssistantRun(node.literal.trimEnd('\r', '\n')))
                is IndentedCodeBlock -> listOf(AssistantRun(node.literal.trimEnd('\r', '\n'), AssistantInlineStyle(code = true)))
                else -> inlineRuns(node, extractedImages)
            }
        val standaloneImageOnly = extractedImages.isNotEmpty() && isStandaloneImageNode(node)
        val mathBlock =
            if (node is Paragraph && extractedImages.isEmpty() && !quoted && listDepth == 0) {
                parseStandaloneLatexBlock(source.substring(start, end))
            } else {
                null
            }
        val externalRefs =
            if (node is IndentedCodeBlock || node is HtmlBlock) {
                emptyList()
            } else {
                extractExternalPreviewRefs(runs)
            }
        val hasSpecialSyntax =
            extractedImages.isNotEmpty() ||
                mathBlock != null ||
                externalRefs.isNotEmpty() ||
                runs.any { it.style.strikethrough || '$' in it.text || "\\(" in it.text || "~~" in it.text }
        val simple =
            !hasSpecialSyntax &&
                runs.singleOrNull()?.let { run ->
                    run.style == AssistantInlineStyle() &&
                        run.text.length == end - start &&
                        source.regionMatches(start, run.text, 0, run.text.length)
                } == true
        blocks +=
            AssistantRichBlock(
                lineStart = start - first.columnIndex,
                start = start,
                end = end,
                runs = runs,
                plainSource = simple,
                heading = (node as? Heading)?.level ?: 0,
                quoted = quoted,
                listDepth = listDepth,
                divider = node is ThematicBreak,
                images = extractedImages,
                standaloneImageOnly = standaloneImageOnly,
                mathBlock = mathBlock,
                externalRefs = externalRefs,
            )
    }

    fun table(
        node: TableBlock,
        quoted: Boolean,
        listDepth: Int,
    ) {
        val first = node.sourceSpans.firstOrNull() ?: return
        val last = node.sourceSpans.last()
        val rows = mutableListOf<List<List<AssistantRun>>>()
        val ends = mutableListOf<Int>()
        val aligns = mutableListOf<Boolean>()
        var header: List<List<AssistantRun>> = emptyList()
        var section = node.firstChild
        while (section != null) {
            var row = section.firstChild
            while (row is TableRow) {
                val cells = mutableListOf<List<AssistantRun>>()
                var cell = row.firstChild
                while (cell is TableCell) {
                    cells += inlineRuns(cell)
                    if (header.isEmpty()) aligns += cell.alignment == TableCell.Alignment.RIGHT
                    cell = cell.next
                }
                val span = row.sourceSpans.lastOrNull()
                ends += if (span != null) span.inputIndex + span.length else last.inputIndex + last.length
                if (header.isEmpty()) header = cells else rows += cells
                row = row.next
            }
            section = section.next
        }
        if (header.isEmpty()) return
        blocks +=
            AssistantRichBlock(
                lineStart = first.inputIndex - first.columnIndex,
                start = first.inputIndex,
                end = last.inputIndex + last.length,
                runs = emptyList(),
                plainSource = false,
                quoted = quoted,
                listDepth = listDepth,
                table = AssistantTable(header, rows, aligns, ends),
            )
    }

    fun collect(
        parent: Node,
        quoted: Boolean,
        listDepth: Int,
        depth: Int,
    ) {
        var child = parent.firstChild
        while (child != null) {
            val node = child
            when {
                depth >= 48 -> leaf(node, quoted, listDepth)
                node is BlockQuote -> collect(node, true, listDepth, depth + 1)
                node is TableBlock -> table(node, quoted, listDepth)
                node is ListBlock -> {
                    var ordinal = (node as? OrderedList)?.markerStartNumber ?: 1
                    var item = node.firstChild
                    while (item != null) {
                        val before = blocks.size
                        val astTaskChecked = if (node is BulletList) readTaskListExtensionMarker(item) else null
                        collect(item, quoted, listDepth + 1, depth + 1)
                        if (before < blocks.size) {
                            val marker = if (node is BulletList) "•" else "${ordinal++}."
                            val firstBlock = blocks[before]
                            blocks[before] =
                                if (astTaskChecked != null) {
                                    firstBlock.copy(marker = marker, taskChecked = astTaskChecked, plainSource = false)
                                } else if (node is BulletList) {
                                    applyFallbackTaskCheckbox(firstBlock, marker)
                                } else {
                                    firstBlock.copy(marker = marker)
                                }
                        }
                        item = item.next
                    }
                }
                node is Paragraph || node is Heading || node is ThematicBreak || node is HtmlBlock || node is IndentedCodeBlock ->
                    leaf(node, quoted, listDepth)
            }
            child = node.next
        }
    }
    collect(document, false, 0, 0)
    return blocks
}

private fun isStandaloneImageNode(node: Node): Boolean {
    if (node !is Paragraph) return false
    var hasImage = false
    var child = node.firstChild
    while (child != null) {
        when (child) {
            is Image -> hasImage = true
            is SoftLineBreak, is HardLineBreak -> Unit
            is Text -> if (child.literal.isNotBlank()) return false
            else -> return false
        }
        child = child.next
    }
    return hasImage
}

private fun readTaskListExtensionMarker(listItem: Node): Boolean? {
    val first = listItem.firstChild ?: return null
    val markerNode =
        when {
            first.javaClass.simpleName == "TaskListItemMarker" -> first
            first is Paragraph && first.firstChild?.javaClass?.simpleName == "TaskListItemMarker" -> first.firstChild
            else -> null
        } ?: return null
    return runCatching {
        markerNode.javaClass.getMethod("isChecked").invoke(markerNode) as? Boolean
    }.getOrNull()
}

private fun applyFallbackTaskCheckbox(
    block: AssistantRichBlock,
    marker: String,
): AssistantRichBlock {
    val firstRun = block.runs.firstOrNull() ?: return block.copy(marker = marker)
    if (firstRun.style.code || firstRun.style.url != null) return block.copy(marker = marker)
    val text = firstRun.text
    val checked =
        when {
            text.startsWith("[ ] ") -> false
            text.startsWith("[x] ") || text.startsWith("[X] ") -> true
            else -> return block.copy(marker = marker)
        }
    val remainder = text.substring(4)
    val updatedRuns =
        if (remainder.isEmpty()) {
            block.runs.drop(1)
        } else {
            listOf(firstRun.copy(text = remainder)) + block.runs.drop(1)
        }
    return block.copy(
        marker = marker,
        runs = updatedRuns,
        taskChecked = checked,
        plainSource = false,
    )
}

private fun extractNodePlainText(root: Node): String =
    buildString {
        val stack = ArrayDeque<Node>()
        root.firstChild?.let(stack::addLast)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            current.next?.let(stack::addLast)
            when (current) {
                is Text -> append(current.literal)
                is Code -> append(current.literal)
                is SoftLineBreak, is HardLineBreak -> append(' ')
                else -> current.firstChild?.let(stack::addLast)
            }
        }
    }

private fun inlineRuns(
    root: Node,
    images: MutableList<AssistantMarkdownImage>? = null,
): List<AssistantRun> =
    buildList {
        val pending = ArrayDeque<Pair<Node, AssistantInlineStyle>>()
        root.firstChild?.let { pending.addLast(it to AssistantInlineStyle()) }
        while (pending.isNotEmpty()) {
            val (node, inherited) = pending.removeLast()
            node.next?.let { pending.addLast(it to inherited) }
            if (node.javaClass.simpleName == "TaskListItemMarker") {
                continue
            }
            if (node is Image && images != null) {
                images += classifyAssistantImage(extractNodePlainText(node), node.destination.orEmpty())
            }
            val style =
                when {
                    node is StrongEmphasis -> inherited.copy(strong = true)
                    node is Emphasis -> inherited.copy(emphasis = true)
                    node is Code -> inherited.copy(code = true)
                    node is Link -> inherited.copy(url = safeAssistantUrl(node.destination))
                    node.javaClass.simpleName == "Strikethrough" -> inherited.copy(strikethrough = true)
                    else -> inherited
                }
            val literal =
                when (node) {
                    is Text -> node.literal
                    is Code -> node.literal
                    is HtmlInline -> node.literal
                    is HardLineBreak, is SoftLineBreak -> "\n"
                    else -> null
                }
            if (literal == null) {
                node.firstChild?.let { pending.addLast(it to style) }
            } else if (node is Text && !style.code && !style.strikethrough && "~~" in literal) {
                addAll(splitFallbackStrikethrough(literal, style))
            } else {
                add(AssistantRun(literal, style))
            }
        }
    }

/**
 * Lightweight GFM strikethrough (`~~text~~`) fallback when the optional CommonMark strikethrough
 * extension is not yet registered. Never interprets inside inline code spans.
 */
private fun splitFallbackStrikethrough(
    text: String,
    baseStyle: AssistantInlineStyle,
): List<AssistantRun> {
    val out = mutableListOf<AssistantRun>()
    var i = 0
    val n = text.length
    val plain = StringBuilder()

    fun flushPlain() {
        if (plain.isNotEmpty()) {
            out += AssistantRun(plain.toString(), baseStyle)
            plain.setLength(0)
        }
    }

    while (i < n) {
        if (i + 1 < n && text[i] == '~' && text[i + 1] == '~') {
            val close = text.indexOf("~~", i + 2)
            if (close > i + 2) {
                val inner = text.substring(i + 2, close)
                if (inner.isNotBlank() && !inner.first().isWhitespace() && !inner.last().isWhitespace()) {
                    flushPlain()
                    out += AssistantRun(inner, baseStyle.copy(strikethrough = true))
                    i = close + 2
                    continue
                }
            }
        }
        plain.append(text[i])
        i++
    }
    flushPlain()
    return out
}
