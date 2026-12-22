package app.hermes.android

internal data class TranscriptMeasure(
    val header: Int,
    val heights: List<Int>,
)

internal data class TranscriptSlice(
    val message: Int,
    val top: Int,
    val height: Int,
    val parts: IntRange,
)

/** Heights include the message's own padding. Split oversized paragraphs by line before measuring. */
internal fun transcriptPages(
    messages: List<TranscriptMeasure>,
    body: Int,
    gap: Int,
): List<List<TranscriptSlice>> {
    require(body > 0 && gap in 0..body)
    val pages = mutableListOf<List<TranscriptSlice>>()
    var page = mutableListOf<TranscriptSlice>()
    var used = 0

    fun finishPage() {
        if (page.isNotEmpty()) pages.add(page)
        page = mutableListOf()
        used = 0
    }
    messages.forEachIndexed { index, measure ->
        val heights = measure.heights
        val header = measure.header
        require(header in 0 until body && heights.isNotEmpty())
        require(heights.all { it in 1..body - header })
        val whole = header + heights.sumOf { it.toLong() }
        // Keep the speaker with at least one block. Avoid splitting any message
        // that could fit intact on the next page.
        val needed = if (whole <= body) whole.toInt() else header + heights.first()
        if (used > 0 && body - used - gap < needed) finishPage()
        var from = 0
        while (from < heights.size) {
            val top = used + if (used > 0) gap else 0
            var height = header
            var next = from
            while (next < heights.size && heights[next] <= body - top - height) {
                height += heights[next++]
            }
            check(next > from)
            page += TranscriptSlice(index, top, height, from until next)
            used = top + height
            from = next
            if (from < heights.size) finishPage()
        }
    }
    finishPage()
    return pages
}

internal sealed interface ExcerptBlock {
    val start: Int

    data class Prose(
        val block: AssistantRichBlock,
    ) : ExcerptBlock {
        override val start get() = block.start
    }

    data class Code(
        override val start: Int,
        val language: String,
        val text: String,
    ) : ExcerptBlock
}

/** The exact reply parser used on screen. Never resolve a link or remote Markdown image. */
internal fun excerptBlocks(body: String): List<ExcerptBlock> {
    if (body.isBlank()) return emptyList()
    tryParsePlainProseBlocks(body)?.let { plainBlocks ->
        return plainBlocks.map { ExcerptBlock.Prose(it) }
    }
    val document = assistantMarkdownParser.parse(body)
    return buildList {
        for (block in assistantRichBlocks(body, document)) add(ExcerptBlock.Prose(block))
        for (fence in assistantCodeFences(body, document)) {
            add(ExcerptBlock.Code(fence.start, fence.language, fence.visibleCode(body, fence.endExclusive)))
        }
    }.sortedBy { it.start }
}
