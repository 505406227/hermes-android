package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MathContainerRecoveryTest {
    private val dollars = "\$\$"
    private val first = "\\text{``first''}"
    private val second = "\\text{``second''}"

    private fun text(block: AssistantRichBlock) = block.runs.joinToString("") { it.text }

    private fun rendered(block: AssistantRichBlock) = assistantAnnotatedText(block.runs, LightPalette, linksReady = true) {}.text

    private fun formula(
        block: AssistantRichBlock,
        expected: String,
        closed: Boolean,
    ) {
        val math = requireNotNull(block.mathBlock) { "Expected a formula, got $block" }
        assertEquals(expected, math.rawLatex)
        assertEquals(expected, closed, math.closed)
    }

    private fun inlineBodies(block: AssistantRichBlock): List<String> =
        block.runs
            .filterNot { it.style.code }
            .flatMap { splitInlineLatexSegments(it.text) }
            .filterIsInstance<InlineMathSegment.Math>()
            .map { it.rawLatex }

    @Test
    fun laterDelimitersCannotPromoteBulletsIntoAnEquation() {
        for ((open, close) in listOf(dollars to dollars, "\\[" to "\\]")) {
            for (marker in listOf("-", "*")) {
                val raw = "$open\nx\n$marker item\n$close"
                val blocks = assistantRichBlocks(raw)
                formula(blocks.first(), "$open\nx", closed = false)
                val item = blocks.single { it.marker == "•" }
                assertTrue(raw, item.listDepth > 0)
                assertEquals(raw, "item", text(item).lineSequence().first())
            }
        }
    }

    @Test
    fun aListItemOwnsItsOwnCompleteFormula() {
        val blocks = assistantRichBlocks("\$\$\nx\n- item\n  \$\$y\$\$")
        formula(blocks.first(), "\$\$\nx", closed = false)
        val item = blocks.single { it.marker == "•" }
        assertEquals("item", text(item))
        assertTrue(item.listDepth > 0)
        formula(blocks.last(), "y", closed = true)
        assertEquals(item.listDepth, blocks.last().listDepth)
    }

    @Test
    fun aNestedBulletCannotCloseItsParentsFormula() {
        val blocks = assistantRichBlocks("- \$\$\n  x\n  - nested\n  \$\$")
        formula(blocks.first(), "\$\$\nx", closed = false)
        val child = blocks.single { text(it).lineSequence().first() == "nested" }
        assertEquals("•", child.marker)
        assertTrue(child.listDepth > blocks.first().listDepth)
    }

    @Test
    fun aPlusContinuationStillBelongsToTheEquation() {
        val raw = "- \$\$\n  x^2\n  + y^2\n  = z^2\n  \$\$\n- next"
        val blocks = assistantRichBlocks(raw)
        assertEquals(2, blocks.size)
        formula(blocks.first(), "x^2\n+ y^2\n= z^2", closed = true)
        assertEquals("next", text(blocks.last()))
        assertEquals(listOf("•", "•"), blocks.map { it.marker })
    }

    @Test
    fun evenNestedQuoteBlankLinesSeparateMathAndStrongText() {
        for (blank in listOf(">", "> ", "> >", "> > ")) {
            val prefix = blank.trimEnd() + " "
            val raw = "$prefix\$\$\n${prefix}x\n$blank\n$prefix**bold** \$\$"
            val blocks = assistantRichBlocks(raw)
            assertEquals(raw, 2, blocks.size)
            assertTrue(raw, blocks.all { it.quoted })
            formula(blocks.first(), "\$\$\nx", closed = false)
            val tail = blocks.last()
            assertEquals(raw, "bold \$\$", rendered(tail))
            assertEquals(raw, "bold", tail.runs.single { it.style.strong }.text)
        }
    }

    @Test
    fun aLaterCompleteDisplayOwnsBothOfItsDelimiters() {
        val raw = "\$\$\nx\n \$\$y\$\$"
        val blocks = assistantRichBlocks(raw)
        assertEquals(2, blocks.size)
        formula(blocks.first(), "\$\$\nx", closed = false)
        formula(blocks.last(), "y", closed = true)
    }

    @Test
    fun aLaterInlinePairDoesNotDonateOneDelimiterToAnEarlierDisplay() {
        val cases =
            listOf(
                Triple("\$\$\nx", "foo \$\$y\$\$", "foo y"),
                Triple("\\[\nx", "\\[y\\] end", "y end"),
                Triple("\$\$", "<em>\$\$x\$\$ now", "<em>x now"),
            )
        for ((prefix, rest, visible) in cases) {
            val raw = "$prefix\n$rest"
            val blocks = assistantRichBlocks(raw)
            assertEquals(raw, 2, blocks.size)
            formula(blocks.first(), prefix, closed = false)
            assertEquals(raw, rest, text(blocks.last()))
            assertEquals(raw, visible, rendered(blocks.last()))
        }
    }

    @Test
    fun anEnvironmentCloserInsideAnotherTokenIsNotAStandaloneCloser() {
        val rest = "<m>\\[\\end{align}\\]"
        val blocks = assistantRichBlocks("\\begin{align}\n$rest")
        assertEquals(2, blocks.size)
        formula(blocks.first(), "\\begin{align}", closed = false)
        assertEquals(rest, text(blocks.last()))
        assertEquals(listOf("\\end{align}"), inlineBodies(blocks.last()))
    }

    @Test
    fun emptyLinkAndAdjacentDollarsAfterCarriageReturnStayIntact() {
        val rest = "[]()\\[\$\$\$p\$"
        val blocks = assistantRichBlocks("$dollars\r$rest")
        formula(blocks.first(), dollars, closed = false)
        val tail = blocks.last()
        assertEquals(assistantRichBlocks(rest).single().runs, tail.runs)
        assertTrue(text(tail).endsWith("\$\$\$p\$"))
    }

    @Test
    fun pairedTexQuotationMarksDoNotCreateMarkdownCodeAcrossFormulas() {
        val raw = "\$$first\$ and \$$second\$"
        val block = assistantRichBlocks(raw).single()
        assertEquals(raw, text(block))
        assertFalse(block.runs.any { it.style.code })
        assertEquals(listOf(first, second), inlineBodies(block))
        assertEquals("``first'' and ``second''", rendered(block))
    }

    @Test
    fun trueDoubleBacktickCodeStaysIndependentOfTexQuotesOnEitherSide() {
        val code = "literal \$x\$ ` here"
        val token = "``$code``"
        val cases =
            listOf(
                "\$$first\$ then $token" to "``first'' then $code",
                "$token then \$$first\$" to "$code then ``first''",
                "\$$first\$ and $token then \$$second\$" to "``first'' and $code then ``second''",
            )
        for ((raw, visible) in cases) {
            val block = assistantRichBlocks(raw).single()
            assertEquals(raw, code, block.runs.single { it.style.code }.text)
            assertEquals(raw, if (second in raw) listOf(first, second) else listOf(first), inlineBodies(block))
            assertEquals(raw, visible, rendered(block))
        }
    }

    @Test
    fun aQuoteMarkerMayShiftRightOnContinuationAndClosingLines() {
        for (indent in 1..3) {
            val shifted = " ".repeat(indent) + "> "
            val raw = "> \$\$\n${shifted}x\n$shifted\$\$"
            val block = assistantRichBlocks(raw).single()
            assertTrue(raw, block.quoted)
            formula(block, "x", closed = true)
        }
    }

    @Test
    fun slashPairsRenderExactlyOnceAcrossLinkAndEmphasisBoundaries() {
        val url = "https://example.org/path"
        for (pairs in 1..3) {
            val saved = "\\".repeat(pairs * 2)
            val visible = "\\".repeat(pairs)
            val linked = assistantRichBlocks("see $saved[a]($url) and \$x\$").single()
            assertEquals(
                url,
                linked.runs
                    .single { it.style.url != null }
                    .style.url,
            )
            assertEquals("see ${visible}a and x", rendered(linked))
            for (end in listOf(")", "]")) {
                val styled = assistantRichBlocks("see $saved$end **then** \$x\$").single()
                assertEquals("then", styled.runs.single { it.style.strong }.text)
                assertEquals("see $visible$end then x", rendered(styled))
            }
        }
    }

    @Test
    fun proseBetweenTexQuotesIsNotADoubleBacktickCodeSpan() {
        val a = "\\text{She said ``hello''}"
        val b = "\\text{He said ``there''}"
        val raw = "\$$a\$ and \$$b\$"
        val block = assistantRichBlocks(raw).single()
        assertEquals(raw, text(block))
        assertFalse(block.runs.any { it.style.code })
        assertEquals(listOf(a, b), inlineBodies(block))
        val mixed = assistantRichBlocks("``quoted '' \$literal\$`` then \$$b\$").single()
        assertEquals("quoted '' \$literal\$", mixed.runs.single { it.style.code }.text)
        assertEquals(listOf(b), inlineBodies(mixed))
    }

    @Test
    fun mathOperatorsAreDistinctFromBulletItemsWithText() {
        for (operator in listOf("+", "-")) {
            val continued = "x^2\n$operator y^2\n= z^2"
            formula(assistantRichBlocks("\$\$\n$continued\n\$\$").single(), continued, closed = true)
            val list = assistantRichBlocks("\$\$\nx\n$operator **item**\n$operator next\n\$\$")
            formula(list.first(), "\$\$\nx", closed = false)
            assertEquals(listOf("item", "next"), list.filter { it.marker == "•" }.map { text(it).lineSequence().first() })
            assertTrue(list[1].runs.any { it.style.strong && it.text == "item" })
        }
    }

    @Test
    fun aSecondCompleteEquationRetainsItsOwnSpacedPairOrEnvironment() {
        val spaced = assistantRichBlocks("\$\$\nx\n\$\$ y \$\$")
        assertEquals(2, spaced.size)
        formula(spaced.first(), "\$\$\nx", closed = false)
        formula(spaced.last(), "y", closed = true)
        val env = "\\begin{align}y\\end{align}"
        val repeated = assistantRichBlocks("\\begin{align}\nx\n$env")
        assertEquals(2, repeated.size)
        formula(repeated.first(), "\\begin{align}\nx", closed = false)
        formula(repeated.last(), env, closed = true)
    }

    @Test
    fun completePrivateUseAlphabetAndEncodedFallbackMarkersSurviveOneAnother() {
        val alphabet = (0xE000..0xF8FF).joinToString("") { it.toChar().toString() }
        val math = " \\(a_1 + b_2\\) and \$a~~b~~c\$"
        val input = alphabet + "&#x3400;&#x3401;&#x3402;" + math
        val block = assistantRichBlocks(input).single()
        assertEquals(alphabet + "\u3400\u3401\u3402" + math, text(block))
        assertEquals(listOf("a_1 + b_2", "a~~b~~c"), inlineBodies(block))
        assertFalse(block.runs.any { it.style.strikethrough })
    }

    @Test
    fun appendingAnEncodedMarkerToASealedParagraphIsLossless() {
        val prefix = "Start \$a~~b~~c\$ " + "word ".repeat(63) + "more"
        val suffix = " &#xE000;&#xE001;&#xE002; then **done**"
        val cache = StreamingReplyCache()
        val reveal = IncrementalProseRuns()
        cache.parse(prefix)
        reveal.runsFor(prefix)
        for (end in 1..suffix.length) {
            val current = prefix + suffix.take(end)
            assertEquals(current, parseMessageParts(current).flatMap { it.blocks }, cache.parse(current).flatMap { it.blocks })
            assertEquals(current, visibleProseRuns(current), reveal.runsFor(current))
        }
        assertTrue(cache.inlineTailHits > 0)
        val final = cache.parse(prefix + suffix).flatMap { it.blocks }.single()
        assertEquals(prefix + " \uE000\uE001\uE002 then done", text(final))
        assertEquals("done", final.runs.single { it.style.strong }.text)
    }

    @Test
    fun comparisonsAndSingleLineHtmlKeepTheSuppliedDocument() {
        for (source in listOf("one < two\nplain", "x<y\nplain", "<em>one</em>\nplain", "a <b<c\nplain")) {
            assertEquals(source, null, maskInlineMathForMarkdown(source))
        }
        val comment = "value <!-- x > y\n   exact --> and done"
        assertEquals(comment, text(assistantRichBlocks(comment).single()))
        assertEquals(comment, visibleProseRuns(comment).joinToString("") { it.text })
    }

    @Test
    fun plainStreamingAfterComparisonsTagsAndCompleteInlineMathReusesStableRuns() {
        for (start in listOf("one < two\nplain", "one <em>two</em>\nplain", "given \$x\$ then plain", "compare \\(x_1\\)\nplain")) {
            val reveal = IncrementalProseRuns()
            val initial = reveal.runsFor(start)
            assertEquals(start, visibleProseRuns(start), initial)
            for (length in 1..512) {
                val input = start + "文".repeat(length)
                val runs = reveal.runsFor(input)
                if (length == 1 || length % 64 == 0) assertEquals(start, visibleProseRuns(input), runs)
            }
            assertEquals(start, 512, reveal.fastAppendHits)
            assertEquals(start, 1, reveal.fullParses)
            assertEquals(start, start.length.toLong(), reveal.totalParsedChars)
            for (suffix in listOf(" **more**", " \$next\$", " `code`", "\n\nnext")) {
                val changed = start + "文".repeat(512) + suffix
                assertEquals(start, visibleProseRuns(changed), reveal.runsFor(changed))
            }
        }
    }

    @Test
    fun aLongTailOfShortLinesStaysEligibleUntilAnActualDisplayOpener() {
        val source = "a value " + "plain\n".repeat(20000)
        assertTrue(canParseWithSealedPrefix(source, 2))
        for (token in listOf("\$\$", "\\[", "\\begin{align}")) {
            assertFalse(token, canParseWithSealedPrefix(source + "  $token", 2))
        }
        val mixed = source + "\$x_1\$ and \\(x_2\\)"
        val masked = requireNotNull(maskInlineMathForMarkdown(mixed))
        assertEquals(mixed.length, masked.text.length)
        assertEquals(listOf("\$x_1\$", "\\(x_2\\)"), masked.spans.map { it.raw })
        val cache = StreamingReplyCache()
        cache.parse(mixed)
        assertEquals(parseMessageParts(mixed).flatMap { it.blocks }, cache.parse(mixed).flatMap { it.blocks })
        assertEquals(1, cache.exactHits)
    }

    @Test
    fun signedOperandsCanBeSupplementaryLettersProductsAndCommands() {
        for (body in listOf("𝑥\n+ 𝑦\n= 𝑧", "xy\n+ yz\n+ zx", "A\n+ BC", "x\n- 2y\n+ \\sqrt{3}", "x\n- 𝑦^2")) {
            val raw = "$dollars\n$body\n$dollars"
            formula(assistantRichBlocks(raw).single(), body, closed = true)
            val quoted = raw.lines().joinToString("\n") { "> $it" }
            val block = assistantRichBlocks(quoted).single()
            assertTrue(quoted, block.quoted)
            formula(block, body, closed = true)
        }
    }

    @Test
    fun proseWithNumbersOrPunctuationIsStillAList() {
        for (item in listOf("follow-up", "1st item", "2 apples", "note (optional)", "read/write", "sub-item", "下一步", "1. review")) {
            for (sign in listOf("+", "-")) {
                val raw = "$dollars\nx\n$sign $item\n$dollars"
                val blocks = assistantRichBlocks(raw)
                formula(blocks.first(), "$dollars\nx", closed = false)
                assertTrue(raw, blocks.any { it.marker == "•" && it.listDepth > 0 })
                assertEquals(
                    raw,
                    assistantRichBlocks("$sign $item\n$dollars").map { it.runs },
                    blocks.drop(1).map { it.runs },
                )
            }
        }
        val nested = assistantRichBlocks("- $dollars\n  x\n  - sub-item\n  $dollars")
        formula(nested.first(), "$dollars\nx", closed = false)
        val sub = nested.single { text(it).lineSequence().first() == "sub-item" }
        assertTrue(sub.listDepth > nested.first().listDepth)
    }

    @Test
    fun aListIsNotMathJustBecauseItsFirstEntryLooksLikeASign() {
        for (sign in listOf("+", "-")) {
            for (later in listOf("read/write", "2 apples", "", "下一步")) {
                val raw = "$dollars\nx\n$sign y\n$sign $later\n$dollars"
                val blocks = assistantRichBlocks(raw)
                formula(blocks.first(), "$dollars\nx", closed = false)
                assertEquals("y", text(blocks.first { it.marker == "•" }))
            }
        }
    }

    @Test
    fun aCompleteSpacedPairWithSurroundingProseStaysTogether() {
        for (rest in listOf("foo \$\$ y \$\$", "\$\$ a \$\$ then", "prefix \$\$ a \$\$ suffix")) {
            val raw = "\$\$\nx\n$rest"
            val blocks = assistantRichBlocks(raw)
            assertEquals(raw, 2, blocks.size)
            formula(blocks.first(), "\$\$\nx", closed = false)
            assertEquals(rest, text(blocks.last()))
            assertEquals(assistantRichBlocks(rest).single().runs, blocks.last().runs)
        }
        val valid = assistantRichBlocks("\$\$\nx^2\$\$ then \$\$y\$\$")
        formula(valid.first(), "x^2", closed = true)
        assertEquals("then \$\$y\$\$", text(valid.last()).trim())
    }

    @Test
    fun pairedQuotesNeedNotFollowAnOpeningBrace() {
        val a = "a ``one''"
        val b = "b ``two''"
        val raw = "\$$a\$ and \$$b\$"
        val block = assistantRichBlocks(raw).single()
        assertEquals(raw, text(block))
        assertEquals(listOf(a, b), inlineBodies(block))
        assertFalse(block.runs.any { it.style.code })
        for ((open, close) in listOf("\\(" to "\\)", "\\[" to "\\]", dollars to dollars)) {
            val input = "before $open$a$close and $open$b$close"
            val result = assistantRichBlocks(input).single()
            assertEquals(input, text(result))
            assertEquals(input, listOf(a, b), inlineBodies(result))
        }
        val first = "\\text{\n``one''\n}"
        val second = "\\text{\n``two''\n}"
        val stream = "$dollars\n$first\n$dollars\n$dollars\n$second\n$dollars"
        val blocks = assistantRichBlocks(stream)
        assertEquals(2, blocks.size)
        formula(blocks.first(), first, closed = true)
        formula(blocks.last(), second, closed = true)
        val code = "literal '' \$hidden\$"
        val after = assistantRichBlocks("or ``$code`` and \$$a\$").single()
        assertEquals(code, after.runs.single { it.style.code }.text)
        assertEquals(listOf(a), inlineBodies(after))
    }

    @Test
    fun indentedGreaterThanAfterAQuoteCanBeALiteralOperator() {
        val result = assistantRichBlocks("> \$\$\n    > x\n> \$\$").single()
        assertTrue(result.quoted)
        formula(result, "> x", closed = true)
        val nested = assistantRichBlocks("- > \$\$\n    > x\n    > \$\$").single()
        assertTrue(nested.quoted)
        formula(nested, "x", closed = true)
    }
}
