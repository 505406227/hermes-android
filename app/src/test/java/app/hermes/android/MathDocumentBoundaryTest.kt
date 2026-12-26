package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MathDocumentBoundaryTest {
    @Test
    fun autolinkMatchingUrlNeverChanges() {
        val url = "https://example.org/q/\$id\$/"
        val runs = assistantRichBlocks("<$url> then \$x^2\$").single().runs
        assertEquals(url, runs.first().style.url)
        assertEquals(url, runs.first().text)
    }

    @Test
    fun quoteContainingIndentedCodeDoesNotLeakPlaceholders() {
        val raw = ">     echo \$x_1\$\n\nthen \$y^2\$"
        val block = assistantRichBlocks(raw).first()
        assertTrue(
            block.runs
                .single()
                .style.code,
        )
        assertEquals("echo \$x_1\$", block.runs.single().text)
    }

    @Test
    fun inlineHtmlMathAttributesUnchanged() {
        val raw = "<span data-id=\"\$id\$\">example</span> then \$y^2\$"
        val runs = assistantRichBlocks(raw).single().runs
        assertEquals(raw, runs.joinToString("") { it.text })
    }

    @Test
    fun followingTextCanStartOnSameLineAsMultiLineClose() {
        val raw = "intro\n\$\$\nx+y\n\$\$ end **tail**"
        val blocks = assistantRichBlocks(raw)
        assertTrue(
            "do not turn a closed formula and its explanation into an unclosed fallback",
            blocks.none { it.mathBlock?.closed == false },
        )
        assertTrue(blocks.flatMap { it.runs }.any { it.style.strong && it.text == "tail" })
    }

    @Test
    fun leadingPlusInDisplayDoesNotCreateAList() {
        val src = "Start\n\$\$\nx^2\n+ y^2\n= z^2\n\$\$\nDone"
        val blocks = assistantRichBlocks(src)
        assertEquals(listOf("x^2\n+ y^2\n= z^2"), blocks.mapNotNull { it.mathBlock?.rawLatex })
        assertTrue(
            blocks
                .last()
                .runs
                .last()
                .text
                .endsWith("Done"),
        )
    }

    @Test
    fun tableKeepsColumnsAcrossNormNotation() {
        val src = "Name | Formula\n---|---\nA | \$\\|x\\|\$\nB | \$b_2\$"
        val table = requireNotNull(assistantRichBlocks(src).single().table)
        assertEquals(2, table.columns)
        assertEquals("\$\\|x\\|\$", table.rows.first()[1].joinToString("") { it.text })
        assertEquals("\$b_2\$", table.rows.last()[1].joinToString("") { it.text })
    }

    @Test
    fun sameLengthSpansAfterHiddenLinks() {
        val src = "A &amp; [ref](https://example.org/q/\$id\$/) and \$ab\$ plus **\$cd\$**"
        val expected = "A & ref and \$ab\$ plus \$cd\$"
        assertEquals(expected, visibleProseRuns(src).joinToString("") { it.text })
        assertEquals(expected, IncrementalProseRuns().runsFor(src).joinToString("") { it.text })
    }

    @Test
    fun resetAfterTruncationOfMathAndReferences() {
        val src = "plain `code` \\(x_1\\) and **\$b_2\$** [ref](https://example.org/) plus \\[z_3\\]."
        val stream = StreamingReplyCache()
        val reveal = IncrementalProseRuns()
        val data = (1..src.length).map { src.take(it) } + src.take(20) + src.replace("x_1", "n") + src
        for (next in data) {
            assertEquals("reveal length " + next.length, visibleProseRuns(next), reveal.runsFor(next))
            assertEquals(
                "stream length " + next.length,
                parseMessageParts(next).flatMap { it.blocks },
                stream.parse(next).flatMap { it.blocks },
            )
        }
    }

    @Test
    fun nativeMathLettersStayTogetherInSeparateDisplayNodes() {
        val nodes = (parseLatexExpression("𝑥 + 𝑦") as LatexParseResult.Parsed).nodes
        for (node in nodes) {
            val text = node.flattenPlain()
            assertFalse("isolated UTF16 half found", text.length == 1 && text[0].isSurrogate())
        }
    }
}
