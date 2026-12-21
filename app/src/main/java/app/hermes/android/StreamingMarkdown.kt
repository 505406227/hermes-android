package app.hermes.android

import org.commonmark.node.Heading
import org.commonmark.node.Node
import org.commonmark.node.Paragraph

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
                    add(
                        block.copy(
                            lineStart = block.lineStart + old.tail,
                            start = block.start + old.tail,
                            end = block.end + old.tail,
                        ),
                    )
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
