package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MathSourceIntegrityTest {
    @Test
    fun plainWordsBeforeStyledTextSurviveTheClosingDisplayDelimiter() {
        val raw = "\$\$\nx^2\n\$\$ then **note**"
        val blocks = assistantRichBlocks(raw)
        assertEquals("x^2", blocks.first().mathBlock?.rawLatex)
        val runs = blocks.drop(1).flatMap { it.runs }
        assertEquals("then note", runs.joinToString("") { it.text }.trim())
        assertTrue(runs.any { it.style.strong && it.text == "note" })
    }

    @Test
    fun aPureTextExplanationCannotDisappear() {
        val raw = "前文\n\\[\na+b\n\\]所以是三。"
        val blocks = assistantRichBlocks(raw)
        assertEquals("a+b", blocks.single { it.mathBlock != null }.mathBlock?.rawLatex)
        assertEquals("所以是三。", blocks.last().runs.joinToString("") { it.text })
    }

    @Test
    fun formulaAndExplanationCanShareTheLastLine() {
        val raw = "\$\$\nx^2+y^2=z^2\$\$ then **note**"
        val blocks = assistantRichBlocks(raw)
        assertEquals("x^2+y^2=z^2", blocks.first().mathBlock?.rawLatex)
        assertEquals(
            "then note",
            blocks
                .drop(1)
                .flatMap { it.runs }
                .joinToString("") { it.text }
                .trim(),
        )
    }

    @Test
    fun linkDefinitionWithDestinationOnFollowingLineKeepsTheExactTarget() {
        val url = "https://example.org/p/\$name\$/pic"
        val raw = "[photo][key] then \$x_1\$\n\n[key]:\n  $url"
        assertEquals(
            url,
            assistantRichBlocks(raw)
                .first()
                .runs
                .first()
                .style.url,
        )
    }

    @Test
    fun referenceIdentifiersAreComparedAsOriginallyWritten() {
        val raw = "[go][\$id\$] and \$a_1\$\n\n[\$id\$]: https://example.org/abc"
        val run = assistantRichBlocks(raw).first().runs.first()
        assertEquals("https://example.org/abc", run.style.url)
        assertEquals("go", run.text)
    }

    @Test
    fun htmlBlockKeepsBothLiteralMathAndEscapedPrice() {
        val raw = "<div>\nLiteral: \$x_1\$ and \\\$5.\n</div>"
        assertEquals(
            raw,
            assistantRichBlocks(raw + "\n\nNow \$y_2\$")
                .first()
                .runs
                .single()
                .text,
        )
    }

    @Test
    fun multilineCommentRetainsItsSource() {
        val raw = "a <!--\n \$name\$ here --> then \$x_1\$"
        assertEquals(raw, assistantRichBlocks(raw).flatMap { it.runs }.joinToString("") { it.text })
    }

    @Test
    fun quoteWithIndentedCodeCanImmediatelyFollowProse() {
        val raw = "text\n>     echo \$name\$\n\nNow \$y^2\$"
        val code = assistantRichBlocks(raw).flatMap { it.runs }.single { it.style.code }
        assertEquals("echo \$name\$", code.text)
    }

    @Test
    fun closingAQuotedFenceDoesNotDisableFollowingInlineMath() {
        val raw = "> ~~~\n> \$raw\$\n> ~~~\n\nNow \\(x_1\\)"
        val runs = assistantRichBlocks(raw).last().runs
        assertEquals("Now \\(x_1\\)", runs.joinToString("") { it.text })
    }

    @Test
    fun displayInsideListPreservesItsOperatorAndNextItem() {
        val raw = "- \$\$\n  x^2\n  + y^2\n  = z^2\n  \$\$\n- next"
        val blocks = assistantRichBlocks(raw)
        assertEquals(listOf("x^2\n+ y^2\n= z^2"), blocks.mapNotNull { it.mathBlock?.rawLatex })
        assertEquals(
            "next",
            blocks
                .last()
                .runs
                .joinToString("") { it.text }
                .trim(),
        )
    }

    @Test
    fun revealMustNeverExposeInternalPlaceholderCharacters() {
        val raw = "explain\n\$\$\nx^2\n+ 1\n\$\$ end"
        val reveal = IncrementalProseRuns()
        for (size in 1..raw.length) {
            val fragment = raw.take(size)
            for (runs in listOf(visibleProseRuns(fragment), reveal.runsFor(fragment))) {
                assertFalse("unrestored mask at length $size", runs.any { run -> run.text.any { it in '\uE000'..'\uE004' } })
            }
        }
    }

    @Test
    fun explanationRevealNeverRestartsInsideTheFormula() {
        val raw = "\$\$\nsecret^2\$\$ Now **continue**"
        val tail = assistantRichBlocks(raw).last()
        val cut = raw.indexOf(" **")
        assertEquals("Now", tail.visibleRuns(raw, cut).joinToString("") { it.text }.trim())
        val reveal = IncrementalProseRuns()
        for (size in tail.start + 1 until tail.end) {
            val part = reveal.runsFor(raw.substring(tail.lineStart, size)).joinToString("") { it.text }
            assertFalse("old formula at $size", part.contains("secret") || part.contains("\$\$"))
        }
    }

    @Test
    fun proseKeepsSoftAndHardBreaksOnEitherSideOfDisplay() {
        val raw = "line1\nline2  \nline3\n\$\$\nx\n\$\$ line4\nline5  \nline6"
        val blocks = assistantRichBlocks(raw)
        assertEquals(3, blocks.size)
        assertEquals("line1\nline2\nline3", blocks.first().runs.joinToString("") { it.text })
        assertEquals("x", blocks[1].mathBlock?.rawLatex)
        assertEquals(
            "line4\nline5\nline6",
            blocks
                .last()
                .runs
                .joinToString("") { it.text }
                .trim(),
        )
    }

    @Test
    fun closingLineCanContainAnEntityAndAReference() {
        val raw = "\\[\r\nα+β\r\n\\] A &amp; [B][ref]\r\n\r\n[ref]: https://example.org/\$id\$/"
        val runs = assistantRichBlocks(raw).last().runs
        assertEquals("A & B", runs.joinToString("") { it.text }.trim())
        assertEquals("https://example.org/\$id\$/", runs.last().style.url)
    }

    @Test
    fun quoteRetainsEquationOperatorAndDoesNotExtendIntoNextParagraph() {
        val raw = "> \$\$\n> x\n> + y\n> = z\n> \$\$\n\nNext \\(x_1\\)"
        val blocks = assistantRichBlocks(raw)
        assertEquals("x\n+ y\n= z", blocks.first().mathBlock?.rawLatex)
        assertTrue(blocks.first().quoted)
        assertFalse(blocks.last().quoted)
        assertEquals("Next \\(x_1\\)", blocks.last().runs.joinToString("") { it.text })
    }

    @Test
    fun linkCaptionMathAndEscapedCodeAreIndependentOfTarget() {
        val target = "https://example.org/\$name\$/page"
        val raw = "[\\(x_1 + x_2\\) and `\$id\$`]($target) plus \$a^2\$"
        val runs = assistantRichBlocks(raw).single().runs
        assertEquals("\\(x_1 + x_2\\) and \$id\$ plus \$a^2\$", runs.joinToString("") { it.text })
        assertEquals(target, runs.first().style.url)
        assertEquals(target, runs.single { it.style.code }.style.url)
    }

    @Test
    fun aSealedParagraphCannotSwallowALaterStandaloneFormula() {
        val first = "**start** " + "safe words and **more**. ".repeat(15) + "tail"
        val variants =
            listOf(
                "\n\$\$x^2\$\$\n**note**",
                "\n\\[\nx_1 + x_2\n\\] then [go](https://example.org/)",
                "\n\$\$\nx\n+ y\n\$\$ then **more**",
                "\n\\begin{align}\nx &= y\n\\end{align} 说明",
            )
        for (suffix in variants) {
            val cache = StreamingReplyCache()
            cache.parse(first)
            val whole = first + suffix
            val full = parseMessageParts(whole).flatMap { it.blocks }
            assertTrue(full.any { it.mathBlock != null })
            assertEquals(suffix, full, cache.parse(whole).flatMap { it.blocks })
        }
    }

    @Test
    fun maskRoundTripKeepsOffsetsAndSingleCharacterLines() {
        val raw = "𝑥 before \$a_1\$\r\n\$\$\r\nx\r\n+\r\ny\r\n\$\$ then \\\$5"
        val masked = requireNotNull(maskInlineMathForMarkdown(raw))
        assertEquals(raw.length, masked.text.length)
        for (i in raw.indices) {
            if (raw[i] == '\r' || raw[i] == '\n') assertEquals(raw[i], masked.text[i])
        }
        assertEquals(raw, MaskedMathCursor(masked).unmask(masked.text, 0))
    }

    @Test
    fun displayAndLinkStreamingStayConsistentAcrossAppendAndRewrite() {
        val cases =
            listOf(
                "intro\n\$\$\nx^2\n+ y^2\n\$\$ so **yes**",
                "\$x_1\$ [go][\$id\$]\n\n[\$id\$]:\n  https://example.org/\$key\$/",
                "> \$\$\n> a\n> + b\n> \$\$ **result**",
            )
        val cache = StreamingReplyCache()
        val reveal = IncrementalProseRuns()
        for (raw in cases) {
            val variants = (1..raw.length).map { raw.take(it) } + raw.take(4) + raw.replace("x", "𝑥") + raw
            for (next in variants) {
                assertEquals("reveal $next", visibleProseRuns(next), reveal.runsFor(next))
                assertEquals("stream $next", parseMessageParts(next).flatMap { it.blocks }, cache.parse(next).flatMap { it.blocks })
            }
        }
    }

    @Test
    fun displayMarkersInsideMultilineCodeOrLinkTitleNeverStartMath() {
        val code = assistantRichBlocks("`a\n\$\$x\$\$\nb`").single()
        assertEquals("a \$\$x\$\$ b", code.runs.single().text)
        assertTrue(
            code.runs
                .single()
                .style.code,
        )
        val link = assistantRichBlocks("[go](https://example.org/ \"a\n\$\$x\$\$\nb\")").single()
        assertEquals("go", link.runs.single().text)
        assertEquals(
            "https://example.org/",
            link.runs
                .single()
                .style.url,
        )
    }

    @Test
    fun unterminatedDisplayCannotCrossItsListItemOrQuote() {
        val list = assistantRichBlocks("- \$\$\n  x\n- next")
        assertTrue(list.first().mathBlock?.closed == false)
        assertFalse(
            list
                .first()
                .mathBlock
                ?.rawLatex
                .orEmpty()
                .contains("next"),
        )
        assertEquals(
            "next",
            list
                .last()
                .runs
                .single()
                .text,
        )
        assertTrue(list.last().listDepth > 0)
        val quote = assistantRichBlocks("> \$\$\n> x\n# next")
        assertEquals(1, quote.last().heading)
        assertFalse(quote.last().quoted)
        assertEquals(
            "next",
            quote
                .last()
                .runs
                .single()
                .text,
        )
    }

    @Test
    fun doubleTildeInsideFormulaIsNeverStrikethrough() {
        val raw = "\$a~~b~~c\$"
        val runs = assistantRichBlocks(raw).single().runs
        assertEquals(raw, runs.joinToString("") { it.text })
        assertFalse(runs.any { it.style.strikethrough })
        val prefix = raw + " " + "word ".repeat(65)
        val cache = StreamingReplyCache()
        cache.parse(prefix)
        val next = prefix + "**end**"
        assertEquals(parseMessageParts(next).flatMap { it.blocks }, cache.parse(next).flatMap { it.blocks })
    }

    @Test
    fun entityEncodedPrivateUseCharactersRemainUserText() {
        for (encoded in listOf("&#xE003;&#xE004;", "&#57347;&#57348;")) {
            val runs = assistantRichBlocks("$encoded \$x\$").single().runs
            assertEquals("\uE003\uE004 \$x\$", runs.joinToString("") { it.text })
        }
    }

    @Test
    fun closingTextAfterProtectedSyntaxMustNotCutThroughAnotherMathToken() {
        val raw = "\$\$\n<em>\$\$x\$\$ now"
        val blocks = assistantRichBlocks(raw)
        assertTrue(blocks.first().mathBlock?.closed == false)
        assertEquals("<em>\$\$x\$\$ now", blocks.last().runs.joinToString("") { it.text })
        val cases = listOf("\$\$\n<e>\$\$x\$\$", "\\begin{align}\n<m>\\[\\end{align}\\]", "\$\$\r[]()\\[\$\$\$p\$")
        for (input in cases) {
            val split = assistantRichBlocks(input)
            val parts = input.lines()
            assertEquals(input, 2, split.size)
            assertEquals(input, false, split.first().mathBlock?.closed)
            assertEquals(input, parts.first(), split.first().mathBlock?.rawLatex)
            assertEquals(input, assistantRichBlocks(parts.last()).single().runs, split.last().runs)
            val text = split.flatMap { it.runs }.joinToString("") { it.text }
            assertFalse(input, text.any { it in '\uE000'..'\uE004' })
        }
    }
}
