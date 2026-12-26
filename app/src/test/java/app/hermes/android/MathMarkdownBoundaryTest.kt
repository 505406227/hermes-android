package app.hermes.android

import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MathMarkdownBoundaryTest {
    @Test
    fun displayAtTheStartOfAParagraphKeepsTheFollowingFormattedText() {
        val blocks = assistantRichBlocks("\$\$x^2\$\$\nExplanation: **bold**")
        assertEquals("display then text", 2, blocks.size)
        assertEquals("x^2", blocks.first().mathBlock?.rawLatex)
        assertTrue(blocks.last().runs.any { it.style.strong && it.text == "bold" })
    }

    @Test
    fun twoDisplaysWithTextBetweenRemainIndependent() {
        val blocks = assistantRichBlocks("\\[x\\]\nthen\n\\[z\\]")
        assertEquals("x and z are independent", listOf("x", "z"), blocks.mapNotNull { it.mathBlock?.rawLatex })
    }

    @Test
    fun indentedCodeKeepsItsLiteralDollarSigns() {
        val code = "    literal \$x_1\$"
        val first = assistantRichBlocks(code + "\n\nthen \$y^2\$").first().runs.single()
        assertTrue(first.style.code)
        assertEquals(code.trimStart(), first.text)
    }

    @Test
    fun inlineFormulaCannotRewriteAnExplicitLinkDestination() {
        val url = "https://example.org/q/\$id\$/"
        val raw = "[ref]($url) + \$a^2\$"
        val runs = assistantRichBlocks(raw).first().runs
        assertEquals(url, runs.first().style.url)
        assertEquals("ref + \$a^2\$", runs.joinToString("") { it.text })
    }

    @Test
    fun hiddenLinkTextCannotBecomeTheNextVisibleFormula() {
        val url = "https://example.org/q/\$id\$/"
        val raw = "[ref]($url) + \$a^2\$"
        val runs = visibleProseRuns(raw)
        assertEquals("ref + \$a^2\$", runs.joinToString("") { it.text })
        assertEquals(url, runs.first().style.url)
    }

    @Test
    fun imageDescriptionAndDestinationKeepTheirOriginalText() {
        val url = "https://example.org/\$media\$/sample.png"
        val block = assistantRichBlocks("![\$x_1\$]($url)").single()
        assertEquals("\$x_1\$", block.images.single().alt)
        assertEquals(url, block.images.single().rawUrl)
    }

    @Test
    fun escapedDollarSignsStayVisibleThroughTheFinalRender() {
        val raw = "Literal \\\$5\\\$ plus \$x^2\$"
        val rendered =
            assistantAnnotatedText(assistantRichBlocks(raw).single().runs, LightPalette, linksReady = true, baseFontSize = 15.5.sp) {}
        assertTrue(rendered.text, "Literal \$5\$ plus" in rendered.text)
    }

    @Test
    fun pricesAndShellCodeCanShareALineWithMath() {
        val raw = "Price \$5 and `echo \$USER` here. Then \$x^2\$"
        val runs = assistantRichBlocks(raw).single().runs
        assertEquals("echo \$USER", runs.singleOrNull { it.style.code }?.text)
        assertTrue("\$x^2\$" in runs.last().text)
    }

    @Test
    fun shellVariablesRemainLiteralBeforeAFormula() {
        val raw = "shell `echo \$HOME` then \$x^2\$"
        val runs = assistantRichBlocks(raw).single().runs
        assertEquals("echo \$HOME", runs.single { it.style.code }.text)
        assertTrue("\$x^2\$" in runs.last().text)
    }

    @Test
    fun linkFollowingADisplayRemainsClickable() {
        val src = "pre\n\$\$\nx^2\n\$\$\n[ref](https://example.org/) and \$a_2\$"
        val blocks = assistantRichBlocks(src)
        assertEquals(3, blocks.size)
        assertEquals(
            "https://example.org/",
            blocks
                .last()
                .runs
                .first()
                .style.url,
        )
        assertTrue(
            blocks
                .last()
                .runs
                .last()
                .text
                .endsWith("\$a_2\$"),
        )
    }

    @Test
    fun longProseTailMustMatchAFullReveal() {
        val prefix = "Some **important** words with a `token` here and more plain words. ".repeat(7) + "tail"
        val next = prefix + " plus \\(x_1 + x_2\\) and \\[y^2\\] end"
        val reveal = IncrementalProseRuns()
        reveal.runsFor(prefix)
        val actual = reveal.runsFor(next)
        val expected = visibleProseRuns(next)
        assertEquals(expected.joinToString("") { it.text }.takeLast(48), actual.joinToString("") { it.text }.takeLast(48))
        assertEquals(expected, actual)
    }

    @Test
    fun streamedSealedPrefixKeepsItsFormula() {
        val prefix = "prefix \\(a_1+a_2\\) followed by " + "**strong** words and normal prose. ".repeat(9) + "tail"
        val next = prefix + " **more**"
        val stream = StreamingReplyCache()
        stream.parse(prefix)
        val actual =
            stream
                .parse(next)
                .single()
                .blocks
                .flatMap { it.runs }
        val expected = parseMessageParts(next).single().blocks.flatMap { it.runs }
        assertEquals(expected.joinToString("") { it.text }.take(30), actual.joinToString("") { it.text }.take(30))
        assertEquals(expected, actual)
    }

    @Test
    fun dollarBeforeShellCodeCannotMaskTheCode() {
        val raw = "Price \$5; run `p=\$USER` now. Then \$x^2\$."
        val runs = assistantRichBlocks(raw).single().runs
        assertEquals("p=\$USER", runs.singleOrNull { it.style.code }?.text)
        assertTrue(runs.last().text.endsWith("\$x^2\$."))
    }

    @Test
    fun displayPairOnSameLineDoesNotHideItsExplanation() {
        val src = "\$\$x^2\$\$ then **next** \$a_1\$"
        val blocks = assistantRichBlocks(src)
        assertTrue("closing delimiter was present", blocks.none { it.mathBlock?.closed == false })
        assertTrue(blocks.flatMap { it.runs }.any { it.text == "next" && it.style.strong })
    }

    @Test
    fun multiLineLinkReferenceAfterMathSurvives() {
        val src = "intro\n\\[x^2\\]\n[proof][target]\n\n[target]: https://example.org/ok"
        val blocks = assistantRichBlocks(src)
        assertTrue(blocks.flatMap { it.runs }.any { it.text == "proof" && it.style.url == "https://example.org/ok" })
    }
}
