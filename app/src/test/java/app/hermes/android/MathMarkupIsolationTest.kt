package app.hermes.android

import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MathMarkupIsolationTest {
    private fun prose(block: AssistantRichBlock) = block.runs.joinToString("") { it.text }

    private fun annotated(source: String) =
        assistantAnnotatedText(
            assistantRichBlocks(source).single().runs,
            LightPalette,
            linksReady = true,
            baseFontSize = 15.5.sp,
        ) {}.text

    @Test
    fun unterminatedMathLeavesFollowingBlocksAlone() {
        for (prefix in listOf("\$\$\nx\n", "\\[\nx\n", "\\begin{align}\nx\n")) {
            for (suffix in listOf("# Heading", "- item", "> quote", "***", "| a | b |\n|---|---|\n| 1 | 2 |")) {
                val one = assistantRichBlocks(suffix).single()
                val raw = prefix + suffix
                val blocks = assistantRichBlocks(raw)
                assertEquals(raw, false, blocks.first().mathBlock?.closed)
                assertEquals(raw, one.shift(prefix.length), blocks.last())
            }
        }
    }

    @Test
    fun missingCloserPreservesSetextStructureAndNestedItems() {
        val heading = assistantRichBlocks("\$\$\nx\n---\nnext")
        assertEquals(2, heading.first().heading)
        assertEquals("next", prose(heading.last()))
        val nested = assistantRichBlocks("- \$\$\n  - nested")
        assertTrue(nested.last().listDepth > nested.first().listDepth)
        assertEquals("nested", prose(nested.last()))
        val quotation = assistantRichBlocks("> \$\$\n# next")
        assertEquals(1, quotation.last().heading)
        assertFalse(quotation.last().quoted)
    }

    @Test
    fun unclosedFormulaCannotSuppressSubsequentMathInAnotherBlock() {
        val raw = "> \$\$\n> x\n# next\n\$\$\ny\n+ z\n\$\$"
        val blocks = assistantRichBlocks(raw)
        assertEquals(listOf(false, true), blocks.mapNotNull { it.mathBlock?.closed })
        assertEquals("y\n+ z", blocks.last().mathBlock?.rawLatex)
        assertEquals("next", prose(blocks.single { it.heading == 1 }))
    }

    @Test
    fun displayWinsOverAnApparentHtmlTagReferenceOrQuotedTexString() {
        for (body in listOf("f<T>(x)", "x <y\ny> z", "\\text{``quoted''}", "x[i] + y[j]", "a<b>c")) {
            val raw = "\$\$\n$body\n\$\$\n\n[i]: https://example.org"
            val block = assistantRichBlocks(raw).single()
            assertEquals(raw, body, block.mathBlock?.rawLatex)
            assertEquals(true, block.mathBlock?.closed)
            assertFalse(block.hasLinks)
        }
    }

    @Test
    fun inlineMathKeepsTagsTexQuotesAndReferenceNamesTogether() {
        for (body in listOf("f<T>(x_1 * y_2 * z)", "x[i] + z", "\\text{``quoted''}", "x<y>z")) {
            for (inline in listOf("\$$body\$", "\\($body\\)")) {
                val raw = "see $inline and [i]\n\n[i]: https://example.org"
                val runs = assistantRichBlocks(raw).single().runs
                assertEquals(raw, "see $inline and ", runs.first().text)
                assertEquals(raw, "i", runs.last().text)
                assertEquals("https://example.org", runs.last().style.url)
                assertEquals(1, splitInlineLatexSegments(runs.first().text).filterIsInstance<InlineMathSegment.Math>().size)
            }
        }
    }

    @Test
    fun realCodeAndLinkDestinationsRemainLiteral() {
        val raw = "Use ``a \$x\$ ` b`` or [go](https://example.org/\$x\$/) then \\(a<T> + b\\)"
        val runs = assistantRichBlocks(raw).single().runs
        assertEquals("a \$x\$ ` b", runs.single { it.style.code }.text)
        assertEquals("https://example.org/\$x\$/", runs.single { it.style.url != null }.style.url)
        assertEquals(" then \\(a<T> + b\\)", runs.last().text)
    }

    @Test
    fun maskIncludesSingleLineEnvironment() {
        val raw = "\\begin{align}x[i] &< y_1 * z_2 * 2\\end{align}"
        val mask = requireNotNull(maskInlineMathForMarkdown(raw))
        assertTrue(mask.hasDisplay)
        assertEquals(raw, MaskedMathCursor(mask).unmask(mask.text, 0))
        assertEquals(raw, assistantRichBlocks(raw).single().mathBlock?.rawLatex)
    }

    @Test
    fun standaloneHtmlIndentationDoesNotDependOnAnotherFormula() {
        for (raw in listOf("a <!--\n   keep me --> then", "a <!--\n   \$name\$ --> then")) {
            assertEquals(raw, prose(assistantRichBlocks(raw).single()))
            assertEquals(raw, visibleProseRuns(raw).joinToString("") { it.text })
            assertEquals(raw, IncrementalProseRuns().runsFor(raw).joinToString("") { it.text })
        }
    }

    @Test
    fun literalAndDecodedPrivateUseTextDoNotDisableFormulas() {
        val literal = "\uE000\uE001\uE002\uE003\uE004"
        val decimal = "&#57344;&#57345;&#57346;&#57347;&#57348;"
        val hex = "&#xE000;&#xe001;&#x0e002;&#X00e003;&#xE004;"
        val pre = "Before \\(x_1 + y_2\\) and \$a~~b~~c\$ after "
        for (suffix in listOf(literal, decimal, hex)) {
            val source = pre + suffix
            assertEquals(pre + literal, prose(assistantRichBlocks(source).single()))
            val reversed = suffix + " " + pre.trim()
            assertEquals(literal + " " + pre.trim(), prose(assistantRichBlocks(reversed).single()))
            val cache = StreamingReplyCache()
            cache.parse(pre.trimEnd())
            val reveal = IncrementalProseRuns()
            reveal.runsFor(pre.trimEnd())
            for (length in 1..suffix.length) {
                val next = pre + suffix.take(length)
                assertEquals(next, parseMessageParts(next).flatMap { it.blocks }, cache.parse(next).flatMap { it.blocks })
                assertEquals(next, visibleProseRuns(next), reveal.runsFor(next))
            }
        }
    }

    @Test
    fun midLineRevealNeverInterpretsATrailingMarkerAsANewBlock() {
        for (tail in listOf(" - note", " # note", " > note", " 1. note", " ---", "    indented", " + item", " * item")) {
            val raw = "\$\$\nx\n\$\$$tail **next**"
            val block = assistantRichBlocks(raw).last()
            assertEquals(raw, tail + " next", prose(block))
            val cut = raw.indexOf(" **next**")
            assertFalse(raw, block.plainSource)
            val visible = block.visibleRuns(raw, cut)
            assertEquals(raw, tail, visible.joinToString("") { it.text })
            assertFalse(raw, visible.any { it.style.code })
            val reveal = IncrementalProseRuns()
            for (end in block.start + 1 until block.end) {
                val partial = raw.substring(block.lineStart, end)
                assertEquals(raw, block.visibleRuns(raw, end), revealProse(partial, block.isContinuation(raw), reveal))
            }
        }
    }

    @Test
    fun slashParitySurvivesMarkdownAndFinalAnnotation() {
        for (pairs in 1..4) {
            val prefix = "\\".repeat(pairs * 2)
            val visible = "\\".repeat(pairs)
            assertEquals("see " + visible + "x end", annotated("see " + prefix + "\$x\$ end"))
            assertEquals("see " + visible + "\$x\$ end", annotated("see " + prefix + "\\\$x\\\$ end"))
            assertEquals("see " + visible + "x end", annotated("see " + prefix + "\\(x\\) end"))
            assertEquals("see " + visible + "(x" + visible + ") end", annotated("see " + prefix + "(x" + prefix + ") end"))
        }
    }

    @Test
    fun repeatedDelimiterMissesScanALinearNumberOfCharacters() {
        val raw = "\\( ".repeat(10000) + "\n\\(x\\)"
        var reads = 0
        val observed =
            object : CharSequence by raw {
                override fun get(index: Int): Char {
                    reads++
                    return raw[index]
                }
            }
        val index = LatexDelimiters(observed)
        repeat(10000) { assertEquals(-1, index.onLine(3 * it + 2, "\\)")) }
        assertEquals(raw.length - 2, index.onLine(raw.length - 3, "\\)"))
        assertTrue("read $reads characters for input of length " + raw.length, reads < raw.length * 8)
    }

    @Test
    fun unmatchedInlineDelimitersAndBlankLinesReachTheEndWithoutTruncation() {
        val raw = "\\( ".repeat(10000) + "end"
        assertEquals(raw, (splitInlineLatexSegments(raw).single() as InlineMathSegment.Plain).text)
        assertEquals(null, maskInlineMathForMarkdown(raw))
        val text = "ok x" + "\n".repeat(20000)
        assertTrue(canParseWithSealedPrefix(text, 3))
        assertFalse(canParseWithSealedPrefix(text + "  \\[", 3))
    }

    @Test
    fun laterStandaloneEquationIsNotAnEarlierClosingDelimiter() {
        val prefix = "\$\$\nx\n# next\n"
        val suffix = "\$\$y\$\$"
        val cache = StreamingReplyCache()
        for (length in 0..suffix.length) {
            val raw = prefix + suffix.take(length)
            val blocks = parseMessageParts(raw).flatMap { it.blocks }
            assertEquals(raw, blocks, cache.parse(raw).flatMap { it.blocks })
            assertEquals(raw, "next", prose(blocks.single { it.heading == 1 }))
            assertEquals(raw, false, blocks.first().mathBlock?.closed)
        }
        val final = assistantRichBlocks(prefix + suffix)
        assertEquals("y", final.last().mathBlock?.rawLatex)
        assertEquals(true, final.last().mathBlock?.closed)
        for (tail in listOf("\$\$x\$\$ then", "\$\$x\$\$\u0000", "\$\$𝑥\$\$\$")) {
            val next = assistantRichBlocks("\$\$\n$tail")
            assertEquals(false, next.first().mathBlock?.closed)
            assertEquals(tail.replace('\u0000', '\uFFFD'), prose(next.last()))
        }
        val adjacent = assistantRichBlocks("\$\$\nx\n\$\$y\$\$")
        assertEquals(listOf(false, true), adjacent.mapNotNull { it.mathBlock?.closed })
    }

    @Test
    fun functionApplicationIsNotARelativeLink() {
        val raw = "see \$f[x](t)\$ and [go](https://example.org/)"
        val runs = assistantRichBlocks(raw).single().runs
        assertEquals("see \$f[x](t)\$ and go", runs.joinToString("") { it.text })
        assertEquals("https://example.org/", runs.single { it.style.url != null }.style.url)
    }

    @Test
    fun alternatingProseAndEquationsRetainEverySegmentAndStyle() {
        val raw =
            buildString {
                repeat(2000) {
                    append("第 **$it** 行\n\$\$x_$it\$\$\n")
                }
            }
        val blocks = assistantRichBlocks(raw)
        assertEquals(4000, blocks.size)
        repeat(2000) {
            assertEquals(it.toString(), blocks[it * 2].runs.single { run -> run.style.strong }.text)
            assertEquals("x_$it", blocks[it * 2 + 1].mathBlock?.rawLatex)
        }
    }

    @Test
    fun maskingSpacesCannotManufactureAClickableDestination() {
        val unsafe =
            listOf(
                "[t]:https://example.org/\$\$ `\$\$\n[t]",
                "[t]:https://example.org/\\[+ \\]\n[t]",
                "[t](https://example.org/\$x + y\$)",
                "![t](https://example.org/\$x + y\$)",
                "<https://example.org/\$x + y\$>",
            )
        for (candidate in unsafe) {
            val raw = candidate + "\n\nLater \\(x_1 + y_2\\)"
            val parts = assistantRichBlocks(raw)
            assertTrue(raw, parts.flatMap { it.images }.isEmpty())
            assertTrue(raw, parts.flatMap { it.runs }.none { it.style.url != null })
            assertTrue(raw, "example.org" in prose(parts.first()))
            assertEquals(raw, "Later \\(x_1 + y_2\\)", prose(parts.last()))
            assertTrue(raw, visibleProseRuns(raw).none { it.style.url != null })
        }
    }
}
