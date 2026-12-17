package app.hermes.android

import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.CustomNode
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text

private const val MAX_SPOKEN_PARAGRAPH = 800
private val speechBreaks = "。！？；，.!?;、, \t\n".toCharArray()

internal data class SpokenPassages(
    val paragraphs: List<String>,
    val codeIndices: Set<Int> = emptySet(),
) {
    fun prose(): List<String> = if (codeIndices.isEmpty()) paragraphs else paragraphs.filterIndexed { i, _ -> i !in codeIndices }
}

internal fun listeningParagraphs(body: String): List<String> = spokenPassages(body, skipCode = true).paragraphs

/** Only complete, visible code blocks are eligible. Tool, reasoning and interim parts never enter this parser. */
internal fun spokenPassages(
    body: String,
    skipCode: Boolean,
): SpokenPassages {
    val codeIndices = mutableSetOf<Int>()
    val paragraphs =
        buildList<String> {
            fun paragraph(raw: String) {
                val value = raw.trim()
                var start = 0
                while (start < value.length) {
                    var end = minOf(start + MAX_SPOKEN_PARAGRAPH, value.length)
                    if (end < value.length) {
                        val middle = start + MAX_SPOKEN_PARAGRAPH / 2
                        var split = end - 1
                        while (split >= middle && value[split] !in speechBreaks) split--
                        if (split >= middle) end = split + 1
                        if (value[end - 1].isHighSurrogate() && value[end].isLowSurrogate()) end--
                    }
                    value
                        .substring(start, end)
                        .trim()
                        .takeIf { it.isNotEmpty() }
                        ?.let(::add)
                    start = end
                }
            }

            fun speakCalendar(calendar: ReplyCalendar) {
                val zone = java.time.ZoneId.systemDefault()
                calendar.events.forEach { event -> paragraph(event.labelIn(zone).spoken(event)) }
            }
            if (body.startsWithCalendar()) {
                parseReplyCalendar(body)?.let {
                    speakCalendar(it)
                    return@buildList
                }
            }

            fun code(raw: String) {
                if (skipCode) return
                val start = size
                paragraph(raw)
                codeIndices.addAll(start until size)
            }
            assistantMarkdownParser.parse(body).accept(
                object : AbstractVisitor() {
                    override fun visit(node: Heading) = paragraph(node.spokenText())

                    override fun visit(node: Paragraph) = paragraph(node.spokenText())

                    override fun visit(node: CustomNode) {
                        if (node is TableRow) {
                            val cells = generateSequence(node.firstChild) { it.next }.map { it.spokenText() }
                            paragraph(cells.filter(String::isNotBlank).joinToString("，"))
                        } else {
                            visitChildren(node)
                        }
                    }

                    override fun visit(node: IndentedCodeBlock) = code(node.literal)

                    override fun visit(node: FencedCodeBlock) {
                        if (node.closingFenceLength == null) return
                        calendarFence(node.info.orEmpty(), node.literal, java.time.ZoneId.systemDefault())?.let {
                            speakCalendar(it)
                            return
                        }
                        when (val card = parseAssistantCard(node.info.orEmpty(), node.literal)) {
                            is AssistantCard.Callout -> {
                                card.title?.let(::paragraph)
                                paragraph(card.text)
                            }
                            is AssistantCard.Choices -> {
                                card.title?.let(::paragraph)
                                card.options.forEach(::paragraph)
                            }
                            null ->
                                if (!node.info
                                        .orEmpty()
                                        .trim()
                                        .startsWith("mo-", ignoreCase = true)
                                ) {
                                    code(node.literal)
                                }
                        }
                    }
                },
            )
        }
    return SpokenPassages(paragraphs, codeIndices)
}

private fun Node.spokenText(): String =
    buildString {
        accept(
            object : AbstractVisitor() {
                override fun visit(text: Text) {
                    append(text.literal)
                }

                override fun visit(softLineBreak: SoftLineBreak) {
                    append(' ')
                }

                override fun visit(hardLineBreak: HardLineBreak) {
                    append(' ')
                }
            },
        )
    }
