package app.hermes.android

import androidx.compose.runtime.Immutable
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.node.BlockQuote
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.ThematicBreak

/**
 * Code fence bound to the exact text slice it was parsed from plus its offset in the enclosing
 * [MessagePart]. Closed fences eagerly materialize [completeCode] once so later appends at the
 * end of a streaming reply never re-slice or recompose earlier completed code blocks.
 */
@Immutable
internal class PlacedCodeFence(
    val fence: AssistantCodeFence,
    val text: String,
    val offset: Int,
    val completeCode: String? = if (fence.closed) fence.visibleCode(text, fence.endExclusive) else null,
) {
    val start: Int get() = offset + fence.start
    val endExclusive: Int get() = offset + fence.endExclusive
    val bodyStart: Int get() = offset + fence.bodyStart
    val language: String get() = fence.language
    val closed: Boolean get() = fence.closed
    val isMermaid: Boolean get() = fence.isMermaid

    fun visibleCode(visibleEnd: Int): String =
        if (completeCode != null && visibleEnd >= endExclusive) {
            completeCode
        } else {
            fence.visibleCode(text, (visibleEnd - offset).coerceIn(0, text.length))
        }
}

@Immutable
internal class MessagePart(
    val start: Int,
    val text: String,
    val blocks: List<AssistantRichBlock>,
    val fences: List<PlacedCodeFence>,
    val document: MessageDocument?,
)

internal fun parseMessageParts(
    source: String,
    documents: List<MessageDocument>? = null,
): List<MessagePart> {
    if (source.isBlank()) return emptyList()
    if (documents == null || documents.isEmpty()) {
        tryParsePlainProseBlocks(source)?.let { plainBlocks ->
            return if (plainBlocks.isEmpty()) {
                emptyList()
            } else {
                listOf(MessagePart(0, source, plainBlocks, emptyList(), null))
            }
        }
    }
    val parsed = assistantMarkdownParser.parse(source)
    val docs = documents ?: cachedMessageDocuments(source, parsed)
    val parts = mutableListOf<MessagePart>()
    var start = 0

    fun addMarkdown(end: Int) {
        val text = source.substring(start, end)
        if (text.isBlank()) return
        val tree = if (docs.isEmpty()) parsed else assistantMarkdownParser.parse(text)
        val blocks = assistantRichBlocks(text, tree)
        val fences = assistantCodeFences(text, tree).map { PlacedCodeFence(it, text, 0) }
        parts += MessagePart(start, text, blocks, fences, null)
    }

    for (doc in docs) {
        addMarkdown(doc.start)
        parts += MessagePart(doc.start, "", emptyList(), emptyList(), doc)
        start = doc.end
    }
    addMarkdown(source.length)
    return parts
}

/**
 * Per displayed reply, valid for an exact append only. A blank line between top-level
 * paragraphs or headings closes the preceding inline grammar. A later link definition
 * can still change an earlier reference, so documents, fences and references take the
 * normal full parse. Tables, lists, quotes and other containers keep the full AST path.
 */
internal class StreamingMarkdown {
    private class Previous(
        val text: String,
        val blocks: List<AssistantRichBlock>,
        val tail: Int,
    )

    private var previous: Previous? = null

    fun append(source: String): List<AssistantRichBlock>? {
        val old = previous ?: return null
        previous = null
        if (source.length <= old.text.length || !source.startsWith(old.text) || !source.canSplitMarkdown()) return null
        val tail = source.substring(old.tail)
        val tree = assistantMarkdownParser.parse(tail)
        if (!tree.onlyProse()) return null
        val blocks =
            buildList {
                for (i in 0 until old.blocks.lastIndex) add(old.blocks[i])
                for (block in assistantRichBlocks(tail, tree)) {
                    add(block.shift(old.tail))
                }
            }
        retain(source, blocks)
        return blocks
    }

    fun record(
        source: String,
        tree: Node,
        blocks: List<AssistantRichBlock>,
    ) {
        previous = null
        if (tree.onlyProse() && source.canSplitMarkdown()) retain(source, blocks)
    }

    private fun retain(
        source: String,
        blocks: List<AssistantRichBlock>,
    ) {
        if (blocks.size < 2) return
        val tail = blocks.last().lineStart
        if (tail < 2 || source[tail - 1] != '\n' || source[tail - 2] != '\n') return
        if (blocks[blocks.lastIndex - 1].end > tail - 2) return
        previous = Previous(source, blocks, tail)
    }

    private fun String.canSplitMarkdown(): Boolean = '[' !in this && '<' !in this && '\r' !in this && "```" !in this && "~~~" !in this

    private fun Node.onlyProse(): Boolean {
        var node = firstChild
        while (node != null) {
            if (node !is Paragraph && node !is Heading) return false
            node = node.next
        }
        return true
    }
}

private const val STREAM_INLINE_SEAL_MIN_LENGTH = 192

/**
 * Full-featured incremental Markdown cache for streaming replies in [AssistantMessageBody]:
 * 1. Exact-hit shortcut when the same string arrives again.
 * 2. O(delta) plain-character tail extension on the active trailing paragraph/heading (including
 *    single long paragraphs with no blank lines yet) — zero CommonMark parse.
 * 3. Inline-sealed prefix checkpointing for single long rich paragraphs so syntax characters
 *    arriving near the end only reparse the short unsealed tail instead of the full paragraph.
 * 4. Sealed top-level prefix reuse across blank lines for paragraphs, headings, dividers, tables,
 *    blockquotes, closed code fences (with pre-extracted code), and lists/indented code once
 *    closed by a following sealed block — including inline links and task checkboxes.
 * Any edit, rewind, `\r`, reference link definition (`]:`), or HTML/SVG document cleanly falls back
 * to the exact shared CommonMark parser.
 */
internal class StreamingReplyCache {
    private class InlineParagraphSeal(
        val blockIndex: Int,
        val blockStart: Int,
        val blockLineStart: Int,
        val sealedEnd: Int,
        val sealedRuns: List<AssistantRun>,
        val sealedHasLinks: Boolean,
        val sealedHasSpecialSyntax: Boolean,
    )

    private class Snapshot(
        val source: String,
        val parts: List<MessagePart>,
        val noCrOrRefDef: Boolean,
        val sealedTailStart: Int,
        val sealedBlocks: List<AssistantRichBlock>,
        val sealedFences: List<PlacedCodeFence>,
        val canFastExtendLastBlock: Boolean,
        val inlineSeal: InlineParagraphSeal?,
    )

    private var snapshot: Snapshot? = null

    internal var exactHits: Int = 0
        private set
    internal var plainAppendHits: Int = 0
        private set
    internal var inlineTailHits: Int = 0
        private set
    internal var sealedPrefixHits: Int = 0
        private set
    internal var fullParses: Int = 0
        private set
    internal var totalParsedChars: Long = 0L
        private set

    fun parse(source: String): List<MessagePart> {
        val old = snapshot
        if (old != null && (source === old.source || source == old.source)) {
            exactHits++
            return old.parts
        }
        if (source.isBlank()) {
            snapshot = null
            return emptyList()
        }
        if (old != null && source.length > old.source.length && source.startsWith(old.source)) {
            val deltaStart = old.source.length
            val safeNewDelta = old.noCrOrRefDef && deltaHasNoCrOrRefDef(source, deltaStart)
            if (safeNewDelta) {
                tryFastPlainExtend(old, source, deltaStart)?.let { return it }
                tryInlineSealedTail(old, source)?.let { return it }
                trySealedTopLevelPrefix(old, source)?.let { return it }
            }
        }
        return parseFull(source)
    }

    private fun tryFastPlainExtend(
        old: Snapshot,
        source: String,
        deltaStart: Int,
    ): List<MessagePart>? {
        if (!old.canFastExtendLastBlock) return null
        if (!isSafePlainInlineDelta(source, deltaStart, source.length)) return null
        val oldPart = old.parts.singleOrNull()?.takeIf { it.document == null } ?: return null
        val oldBlocks = oldPart.blocks
        val last = oldBlocks.lastOrNull() ?: return null
        val delta = source.substring(deltaStart)
        val updatedLast =
            last.copy(
                end = source.length,
                runs = appendPlainRun(last.runs, delta),
            )
        val updatedBlocks =
            ArrayList<AssistantRichBlock>(oldBlocks.size).apply {
                for (i in 0 until oldBlocks.lastIndex) add(oldBlocks[i])
                add(updatedLast)
            }
        val parts = listOf(MessagePart(0, source, updatedBlocks, oldPart.fences, null))
        snapshot =
            Snapshot(
                source = source,
                parts = parts,
                noCrOrRefDef = true,
                sealedTailStart = old.sealedTailStart,
                sealedBlocks = old.sealedBlocks,
                sealedFences = old.sealedFences,
                canFastExtendLastBlock = true,
                inlineSeal = old.inlineSeal,
            )
        plainAppendHits++
        return parts
    }

    private fun tryInlineSealedTail(
        old: Snapshot,
        source: String,
    ): List<MessagePart>? {
        val seal = old.inlineSeal ?: return null
        val oldPart = old.parts.singleOrNull()?.takeIf { it.document == null } ?: return null
        val oldBlocks = oldPart.blocks
        if (seal.blockIndex != oldBlocks.lastIndex) return null
        if (!canParseWithSealedPrefix(source, seal.sealedEnd)) return null
        // Any blank line, image syntax, or https URL in the unsealed suffix takes the structural path.
        if (hasBlankLine(source, seal.sealedEnd) ||
            containsSubstring(source, seal.sealedEnd, "![") ||
            containsIgnoreCase(source, seal.sealedEnd, "https://")
        ) {
            return null
        }
        val tail = source.substring(seal.sealedEnd)
        val tailMasked = maskInlineMathForMarkdown(tail)
        if (tailMasked?.hasDisplay == true) return null
        val useInlineSpans = tailMasked != null || (tail.length >= STREAM_INLINE_SEAL_MIN_LENGTH && isEligibleForInlineSeal(tail))
        val tailTree = tailMasked?.document ?: (if (useInlineSpans) assistantInlineSpanParser else assistantMarkdownParser).parse(tail)
        val only = tailTree.firstChild
        if (only !is Paragraph || only.next != null || only.sourceSpans.isEmpty()) return null
        val tailImages = mutableListOf<AssistantMarkdownImage>()
        val tailRuns = inlineRuns(only, tailImages, tailMasked?.let(::MaskedMathCursor))
        if (tailImages.isNotEmpty()) return null

        val lastSpan = only.sourceSpans.last()
        val tailEnd = seal.sealedEnd + lastSpan.inputIndex + lastSpan.length
        val mergedRuns = mergeRuns(seal.sealedRuns, tailRuns)

        var hasLinks = seal.sealedHasLinks
        var hasSpecialSyntax = seal.sealedHasSpecialSyntax
        for (run in tailRuns) {
            if (!hasLinks && (run.style.url != null || "://" in run.text)) hasLinks = true
            if (!hasSpecialSyntax &&
                (run.style.strikethrough || '$' in run.text || "\\(" in run.text || "\\[" in run.text || "~~" in run.text)
            ) {
                hasSpecialSyntax = true
            }
        }
        val simple =
            !hasSpecialSyntax &&
                mergedRuns.singleOrNull()?.let { run ->
                    run.style == AssistantInlineStyle() &&
                        run.text.length == tailEnd - seal.blockStart &&
                        source.regionMatches(seal.blockStart, run.text, 0, run.text.length)
                } == true

        val updatedLast =
            AssistantRichBlock(
                lineStart = seal.blockLineStart,
                start = seal.blockStart,
                end = tailEnd,
                runs = mergedRuns,
                plainSource = simple,
                hasLinks = hasLinks,
            )
        val updatedBlocks =
            ArrayList<AssistantRichBlock>(oldBlocks.size).apply {
                for (i in 0 until oldBlocks.lastIndex) add(oldBlocks[i])
                add(updatedLast)
            }
        val parts = listOf(MessagePart(0, source, updatedBlocks, oldPart.fences, null))
        val nextSeal =
            if (useInlineSpans && tailMasked == null) {
                advanceParagraphSeal(source, only, seal) ?: seal
            } else {
                seal
            }
        val lastRun = mergedRuns.lastOrNull()
        val canFastExtend =
            tailEnd == source.length &&
                lastRun?.style == AssistantInlineStyle() &&
                !endsInsideUrl(lastRun.text) &&
                isSafeTailChar(source.last())
        inlineTailHits++
        totalParsedChars += tail.length
        snapshot =
            Snapshot(
                source = source,
                parts = parts,
                noCrOrRefDef = true,
                sealedTailStart = old.sealedTailStart,
                sealedBlocks = old.sealedBlocks,
                sealedFences = old.sealedFences,
                canFastExtendLastBlock = canFastExtend,
                inlineSeal = nextSeal,
            )
        return parts
    }

    private fun trySealedTopLevelPrefix(
        old: Snapshot,
        source: String,
    ): List<MessagePart>? {
        val tailStart = old.sealedTailStart
        if (tailStart < 2 || tailStart >= source.length) return null
        if (source[tailStart - 1] != '\n' || source[tailStart - 2] != '\n') return null
        val tail = source.substring(tailStart)
        val tailTree = parseNodeForStream(tail)
        if (cachedMessageDocuments(tail, tailTree).isNotEmpty()) return null
        val tailBlocks = assistantRichBlocks(tail, tailTree).map { it.shift(tailStart) }
        val tailFences = assistantCodeFences(tail, tailTree).map { PlacedCodeFence(it, tail, tailStart) }
        val blocks =
            ArrayList<AssistantRichBlock>(old.sealedBlocks.size + tailBlocks.size).apply {
                addAll(old.sealedBlocks)
                addAll(tailBlocks)
            }
        val fences =
            ArrayList<PlacedCodeFence>(old.sealedFences.size + tailFences.size).apply {
                addAll(old.sealedFences)
                addAll(tailFences)
            }
        val parts = listOf(MessagePart(0, source, blocks, fences, null))
        sealedPrefixHits++
        totalParsedChars += tail.length
        snapshot =
            buildSnapshot(
                source = source,
                parts = parts,
                tree = tailTree,
                treeBaseOffset = tailStart,
                noCrOrRefDef = true,
                priorSealedStart = tailStart,
                priorSealedBlocks = old.sealedBlocks,
                priorSealedFences = old.sealedFences,
            )
        return parts
    }

    private fun parseFull(source: String): List<MessagePart> {
        fullParses++
        val noCrOrRefDef = '\r' !in source && "]:" !in source
        val plain = tryParsePlainProseBlocks(source)
        if (plain != null) {
            val parts = if (plain.isEmpty()) emptyList() else listOf(MessagePart(0, source, plain, emptyList(), null))
            val last = plain.lastOrNull()
            val canFast = last != null && last.end == source.length && isSafeTailChar(source.last())
            val sealedStart =
                if (plain.size >= 2) {
                    val candidate = last!!.lineStart
                    if (candidate >= 2 &&
                        source[candidate - 1] == '\n' &&
                        source[candidate - 2] == '\n' &&
                        plain[plain.lastIndex - 1].end <= candidate - 2
                    ) {
                        candidate
                    } else {
                        0
                    }
                } else {
                    0
                }
            val sealedBlocks = if (sealedStart > 0) plain.subList(0, plain.lastIndex).toList() else emptyList()
            snapshot =
                Snapshot(
                    source = source,
                    parts = parts,
                    noCrOrRefDef = noCrOrRefDef,
                    sealedTailStart = sealedStart,
                    sealedBlocks = sealedBlocks,
                    sealedFences = emptyList(),
                    canFastExtendLastBlock = canFast,
                    inlineSeal = null,
                )
            return parts
        }
        totalParsedChars += source.length
        val tree = parseNodeForStream(source)
        val docs = cachedMessageDocuments(source, tree)
        val parts = parseMessagePartsWithTree(source, tree, docs)
        snapshot =
            if (docs.isEmpty() && parts.size == 1 && parts[0].document == null) {
                buildSnapshot(
                    source = source,
                    parts = parts,
                    tree = tree,
                    treeBaseOffset = 0,
                    noCrOrRefDef = noCrOrRefDef,
                    priorSealedStart = 0,
                    priorSealedBlocks = emptyList(),
                    priorSealedFences = emptyList(),
                )
            } else {
                Snapshot(
                    source = source,
                    parts = parts,
                    noCrOrRefDef = false,
                    sealedTailStart = 0,
                    sealedBlocks = emptyList(),
                    sealedFences = emptyList(),
                    canFastExtendLastBlock = false,
                    inlineSeal = null,
                )
            }
        return parts
    }

    private fun parseMessagePartsWithTree(
        source: String,
        parsed: Node,
        docs: List<MessageDocument>,
    ): List<MessagePart> {
        val parts = mutableListOf<MessagePart>()
        var start = 0

        fun addMarkdown(end: Int) {
            val text = source.substring(start, end)
            if (text.isBlank()) return
            val tree = if (docs.isEmpty()) parsed else assistantMarkdownParser.parse(text)
            val blocks = assistantRichBlocks(text, tree)
            val fences = assistantCodeFences(text, tree).map { PlacedCodeFence(it, text, 0) }
            parts += MessagePart(start, text, blocks, fences, null)
        }

        for (doc in docs) {
            addMarkdown(doc.start)
            parts += MessagePart(doc.start, "", emptyList(), emptyList(), doc)
            start = doc.end
        }
        addMarkdown(source.length)
        return parts
    }

    private fun parseNodeForStream(text: String): Node {
        val useInlineSpans = text.length >= STREAM_INLINE_SEAL_MIN_LENGTH && isEligibleForInlineSeal(text)
        return (if (useInlineSpans) assistantInlineSpanParser else assistantMarkdownParser).parse(text)
    }

    private fun buildSnapshot(
        source: String,
        parts: List<MessagePart>,
        tree: Node,
        treeBaseOffset: Int,
        noCrOrRefDef: Boolean,
        priorSealedStart: Int,
        priorSealedBlocks: List<AssistantRichBlock>,
        priorSealedFences: List<PlacedCodeFence>,
    ): Snapshot {
        val part = parts.single()
        val blocks = part.blocks
        val fences = part.fences
        val children = topLevelChildren(tree)
        val lastChild = children.lastOrNull()
        val lastBlock = blocks.lastOrNull()
        val lastRun = lastBlock?.runs?.lastOrNull()
        val canFastExtend =
            noCrOrRefDef &&
                (lastChild is Paragraph || lastChild is Heading) &&
                lastBlock != null &&
                lastBlock.end == source.length &&
                lastBlock.table == null &&
                lastBlock.mathBlock == null &&
                !lastBlock.divider &&
                lastBlock.images.isEmpty() &&
                lastRun?.style == AssistantInlineStyle() &&
                !endsInsideUrl(lastRun.text) &&
                source.indexOf('<', lastBlock.lineStart) < 0 &&
                isSafeTailChar(source.last())

        var sealedStart = priorSealedStart
        var sealedBlocks = priorSealedBlocks
        var sealedFences = priorSealedFences
        if (noCrOrRefDef && children.size >= 2) {
            val split = findLatestSealableTopLevelOffset(source, children, treeBaseOffset, fences)
            if (split > sealedStart) {
                val candidateBlocks = blocks.filter { it.end <= split - 2 }
                val candidateFences = fences.filter { it.endExclusive <= split }
                val blocksCoverPrefix = blocks.all { it.end <= split - 2 || it.lineStart >= split }
                val fencesCoverPrefix = fences.all { (it.closed && it.endExclusive <= split) || it.start >= split }
                if (blocksCoverPrefix && fencesCoverPrefix) {
                    sealedStart = split
                    sealedBlocks = candidateBlocks
                    sealedFences = candidateFences
                }
            }
        }

        val inlineSeal =
            if (noCrOrRefDef &&
                lastChild is Paragraph &&
                lastBlock != null &&
                lastBlock.quoted.not() &&
                lastBlock.listDepth == 0 &&
                lastBlock.mathBlock == null &&
                lastBlock.images.isEmpty() &&
                lastBlock.externalRefs.isEmpty() &&
                !lastBlock.isContinuation(source) &&
                lastBlock.end - lastBlock.start >= STREAM_INLINE_SEAL_MIN_LENGTH &&
                isEligibleForInlineSeal(source.substring(lastBlock.lineStart))
            ) {
                buildInitialParagraphSeal(source, lastChild, treeBaseOffset, blocks.lastIndex, lastBlock)
            } else {
                null
            }

        return Snapshot(
            source = source,
            parts = parts,
            noCrOrRefDef = noCrOrRefDef,
            sealedTailStart = sealedStart,
            sealedBlocks = sealedBlocks,
            sealedFences = sealedFences,
            canFastExtendLastBlock = canFastExtend,
            inlineSeal = inlineSeal,
        )
    }

    private fun buildInitialParagraphSeal(
        source: String,
        paragraph: Paragraph,
        treeBaseOffset: Int,
        blockIndex: Int,
        block: AssistantRichBlock,
    ): InlineParagraphSeal? {
        val blockSlice = source.substring(block.lineStart)
        val masked = maskInlineMathForMarkdown(blockSlice)
        if (masked?.hasDisplay == true) return null
        val boundary =
            if (masked != null) {
                val maskedParagraph = masked.document.firstChild as? Paragraph ?: return null
                val rawBoundary = findInlineSealBoundary(masked.text, maskedParagraph, 0) ?: return null
                InlineSealBoundary(
                    offset = block.lineStart + rawBoundary.offset,
                    runs = unmaskInlineMathRuns(rawBoundary.runs, masked),
                )
            } else {
                findInlineSealBoundary(source, paragraph, treeBaseOffset) ?: return null
            }
        if (boundary.offset <= block.start) return null
        var hasLinks = false
        var hasSpecialSyntax = false
        for (run in boundary.runs) {
            if (!hasLinks && (run.style.url != null || "://" in run.text)) hasLinks = true
            if (!hasSpecialSyntax &&
                (run.style.strikethrough || '$' in run.text || "\\(" in run.text || "\\[" in run.text || "~~" in run.text)
            ) {
                hasSpecialSyntax = true
            }
        }
        return InlineParagraphSeal(
            blockIndex = blockIndex,
            blockStart = block.start,
            blockLineStart = block.lineStart,
            sealedEnd = boundary.offset,
            sealedRuns = boundary.runs,
            sealedHasLinks = hasLinks,
            sealedHasSpecialSyntax = hasSpecialSyntax,
        )
    }

    private fun advanceParagraphSeal(
        source: String,
        tailParagraph: Paragraph,
        prior: InlineParagraphSeal,
    ): InlineParagraphSeal? {
        val boundary = findInlineSealBoundary(source, tailParagraph, prior.sealedEnd) ?: return null
        if (boundary.offset <= prior.sealedEnd) return null
        val mergedSealed = mergeRuns(prior.sealedRuns, boundary.runs)
        var hasLinks = prior.sealedHasLinks
        var hasSpecialSyntax = prior.sealedHasSpecialSyntax
        for (run in boundary.runs) {
            if (!hasLinks && (run.style.url != null || "://" in run.text)) hasLinks = true
            if (!hasSpecialSyntax &&
                (run.style.strikethrough || '$' in run.text || "\\(" in run.text || "~~" in run.text)
            ) {
                hasSpecialSyntax = true
            }
        }
        return InlineParagraphSeal(
            blockIndex = prior.blockIndex,
            blockStart = prior.blockStart,
            blockLineStart = prior.blockLineStart,
            sealedEnd = boundary.offset,
            sealedRuns = mergedSealed,
            sealedHasLinks = hasLinks,
            sealedHasSpecialSyntax = hasSpecialSyntax,
        )
    }
}

private fun endsInsideUrl(text: String): Boolean {
    val scheme = text.lastIndexOf("://")
    if (scheme < 0) return false
    for (i in scheme + 3 until text.length) {
        if (text[i].isWhitespace()) return false
    }
    return true
}

private fun topLevelChildren(tree: Node): List<Node> {
    val out = mutableListOf<Node>()
    var node = tree.firstChild
    while (node != null) {
        out += node
        node = node.next
    }
    return out
}

private fun findLatestSealableTopLevelOffset(
    source: String,
    children: List<Node>,
    baseOffset: Int,
    fences: List<PlacedCodeFence>,
): Int {
    for (split in children.lastIndex downTo 1) {
        val prev = children[split - 1]
        if (!isTopLevelSelfClosing(prev)) continue
        val nextSpan = children[split].sourceSpans.firstOrNull() ?: continue
        val prevSpan = prev.sourceSpans.lastOrNull() ?: continue
        val tailStart = baseOffset + nextSpan.inputIndex - nextSpan.columnIndex
        if (tailStart < 2 || tailStart >= source.length) continue
        if (source[tailStart - 1] != '\n' || source[tailStart - 2] != '\n') continue
        val prevEnd = baseOffset + prevSpan.inputIndex + prevSpan.length
        if (prevEnd > tailStart - 2) continue
        if (hasHtmlBlockBefore(children, split)) continue
        if (hasBareOpenAngleOutsideFences(source, baseOffset, tailStart, fences)) continue
        return tailStart
    }
    return 0
}

private fun isTopLevelSelfClosing(node: Node): Boolean =
    when (node) {
        is Paragraph, is Heading, is ThematicBreak, is TableBlock, is BlockQuote -> true
        is FencedCodeBlock -> node.closingFenceLength != null
        else -> false
    }

private fun hasHtmlBlockBefore(
    children: List<Node>,
    limitExclusive: Int,
): Boolean {
    for (i in 0 until limitExclusive) {
        if (children[i] is HtmlBlock) return true
    }
    return false
}

private fun hasBareOpenAngleOutsideFences(
    source: String,
    start: Int,
    endExclusive: Int,
    fences: List<PlacedCodeFence>,
): Boolean {
    var pos = start
    var fenceIdx = 0
    while (pos < endExclusive) {
        while (fenceIdx < fences.size && fences[fenceIdx].endExclusive <= pos) fenceIdx++
        val fence = fences.getOrNull(fenceIdx)
        if (fence != null && fence.start <= pos) {
            if (!fence.closed) return true
            pos = maxOf(pos + 1, fence.endExclusive)
            continue
        }
        val nextStop = if (fence != null && fence.start < endExclusive) fence.start else endExclusive
        val angle = source.indexOf('<', pos)
        if (angle in pos until nextStop) return true
        pos = nextStop
    }
    return false
}

private fun deltaHasNoCrOrRefDef(
    source: String,
    deltaStart: Int,
): Boolean {
    if (deltaStart > 0 && source[deltaStart - 1] == ']' && source[deltaStart] == ':') return false
    for (i in deltaStart until source.length) {
        val c = source[i]
        if (c == '\r') return false
        if (c == ']' && i + 1 < source.length && source[i + 1] == ':') return false
    }
    return true
}

private fun hasBlankLine(
    source: String,
    start: Int,
): Boolean {
    val scanFrom = maxOf(0, start - 1)
    for (i in scanFrom until source.length - 1) {
        if (source[i] == '\n' && source[i + 1] == '\n') return true
    }
    return false
}

private fun containsSubstring(
    source: String,
    start: Int,
    needle: String,
): Boolean = source.indexOf(needle, maxOf(0, start - needle.length + 1)) >= 0

private fun containsIgnoreCase(
    source: String,
    start: Int,
    needle: String,
): Boolean = source.indexOf(needle, maxOf(0, start - needle.length + 1), ignoreCase = true) >= 0
