package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptVisualRenderTest {
    @Test
    fun shareStateDefaultsDirectlyToPicture() {
        assertEquals(TranscriptFormat.Picture, TranscriptShareState().format)
    }

    @Test
    fun excerptBlocksAndPickerDisplaySeparateSvgHtmlFromProseAndPreserveCodeAndPlainText() {
        val sample =
            """
            Intro value $0$ and boxed formula.

            ```svg
            <svg width="80" height="40"><rect width="80" height="40" fill="#2266cc"/></svg>
            ```

            Middle note with code:

            ```kotlin
            val answer = 42
            ```

            ```html
            <!doctype html><html><body><h2>Card</h2></body></html>
            ```

            End note.
            """.trimIndent()

        val blocks = excerptBlocks(sample)
        val docs = blocks.filterIsInstance<ExcerptBlock.Document>()
        val codes = blocks.filterIsInstance<ExcerptBlock.Code>()
        assertEquals(2, docs.size)
        assertEquals(WebFormat.SVG, docs[0].format)
        assertTrue("<svg" in docs[0].source)
        assertEquals(WebFormat.HTML, docs[1].format)
        assertTrue("<h2>Card</h2>" in docs[1].source)
        assertEquals(listOf("kotlin"), codes.map { it.language })
        assertTrue(blocks.any { it is ExcerptBlock.Prose })

        val enAttachment = TranscriptExcerptStrings.from(TestXmlResources.resourcesFor(HermesLocale.EN)).attachmentLabel
        val display = sharePickerDisplay(sample, listOf("note.txt"), attachmentLabel = enAttachment)
        assertEquals(2, display.documents.size)
        assertEquals(WebFormat.SVG, display.documents[0].format)
        assertEquals(WebFormat.HTML, display.documents[1].format)
        assertTrue("Intro value" in display.text)
        assertTrue("End note." in display.text)
        assertTrue("Attachment · note.txt" in display.text)
        assertFalse("<svg" in display.text)
        assertFalse("<!doctype" in display.text)
        assertFalse("<h2>" in display.text)
        assertTrue("$0$" !in display.text)

        // Plain-text messages without documents or math stay byte-for-byte intact.
        val plain = "Price is $1,250.00 today."
        val plainDisplay = sharePickerDisplay(plain, emptyList(), attachmentLabel = enAttachment)
        assertEquals(plain, plainDisplay.text)
        assertTrue(plainDisplay.documents.isEmpty())
    }

    @Test
    fun flattenInlineMathForPickerHandlesBoxedMathAndLeavesCurrencyAlone() {
        assertEquals("Cost $1,000 today", flattenInlineMathForPicker("Cost $1,000 today"))
        val math = flattenInlineMathForPicker("""Value is $0$ and $\boxed{\,x^{x}=e^{x\ln x}\,}$.""")
        assertTrue("Value is 0 and " in math)
        assertTrue("x^x=e^(x ln x)" in math)
        assertTrue("\\boxed" !in math)
        assertTrue("$" !in math)
    }

    @Test
    fun pickerPreservesTheScopeOfGroupedScriptsAndNamedFunctions() {
        val examples =
            listOf(
                """x^x=e^{x\ln x}""" to "x^x=e^(x ln x)",
                """e^{i\pi}+1=0""" to "e^(iπ)+1=0",
                """a_{n+1}=b_{k}^{n-1}""" to "a_(n+1)=b_k^(n−1)",
                """{a+b}^{2}+c^{12}""" to "(a+b)^2+c^12",
                """{x^2}^3+x^{2^3}""" to "(x^2)^3+x^(2^3)",
                """a^{\frac{n+1}{2}}""" to "a^((n+1)/(2))",
                """\sin^2 x+\cos^2 x=1""" to "sin^2 x+cos^2 x=1",
                """\log_{10}x+\ln(y)""" to "log_10 x+ln(y)",
                """\frac{e^{x+y}}{x_{i+1}}""" to "(e^(x+y))/(x_(i+1))",
                """x^{\mathbf{a+b}}""" to "x^(a+b)",
                """x^{\ln x}+y^{\sin t}""" to "x^(ln x)+y^(sin t)",
                """x^2 3+a_i y""" to "x^2 3+a_i y",
                """lnx+\text{literal}""" to "lnx+literal",
            )
        for ((tex, expected) in examples) {
            assertEquals(tex, expected, flattenInlineMathForPicker("\\[$tex\\]"))
            assertEquals(tex, expected, flattenInlineMathForPicker("$$" + tex + "$$"))
        }
    }

    @Test
    fun onlyParsedMathInAssistantProseGetsThePickerNotation() {
        val tex = """e^{x\ln x}"""
        val formula = "\\($tex\\)"
        val message = "See $formula, then `$formula`."
        val enAttachment = TranscriptExcerptStrings.from(TestXmlResources.resourcesFor(HermesLocale.EN)).attachmentLabel
        val display = sharePickerDisplay(message, emptyList(), attachmentLabel = enAttachment)
        assertEquals("See e^(x ln x), then `$formula`.", display.text)
        assertEquals(message, sharePickerDisplay(message, emptyList(), mine = true, attachmentLabel = enAttachment).text)
        val unknown = """\[x^{a\unknown b}\]"""
        assertEquals(unknown, flattenInlineMathForPicker(unknown))
        val parsed = parseLatexExpression(tex) as LatexParseResult.Parsed
        assertEquals("e^xlnx", parsed.nodes.single().flattenPlain())
    }

    @Test
    fun documentFallbackPieceNeverDumpsMarkupAndLocalizes() {
        for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
            val res = TestXmlResources.resourcesFor(locale)
            val svgLabel = TranscriptInk.documentFallbackLabel(res, WebFormat.SVG)
            val htmlLabel = TranscriptInk.documentFallbackLabel(res, WebFormat.HTML)
            assertTrue(svgLabel.isNotBlank())
            assertTrue(htmlLabel.isNotBlank())
            assertFalse(svgLabel == htmlLabel)
            assertFalse('<' in svgLabel || '>' in svgLabel || '<' in htmlLabel || '>' in htmlLabel)
            if (locale != HermesLocale.ZH_CN) {
                assertFalse(svgLabel.any { it in '\u4e00'..'\u9fff' })
                assertFalse(htmlLabel.any { it in '\u4e00'..'\u9fff' })
            }
            val piece = TranscriptInk.documentFallbackPiece(res, WebFormat.HTML, 800, locale)
            assertTrue(piece.height in 1..3996)
        }
    }

    @Test
    fun previewFailureLabelsFollowTheWritingDirectionAndStayInsideTheirInset() {
        for (locale in HermesLocale.entries) {
            val expected = if (locale.isRtl) 172f else 12f
            assertEquals(locale.name, expected, TranscriptInk.fallbackTextX(locale, 240f, 56f, 12f), 0f)
            assertEquals(locale.name, 16f, TranscriptInk.fallbackTextX(locale, 40f, 68f, 16f), 0f)
        }
    }

    @Test
    fun documentFailureNamesTheCorrectFormatInEveryAppLanguage() {
        val expected =
            mapOf(
                HermesLocale.ZH_CN to ("SVG 图预览暂不可用" to "HTML 网页预览暂不可用"),
                HermesLocale.EN to ("SVG preview unavailable" to "HTML preview unavailable"),
                HermesLocale.AR to ("تعذّر عرض معاينة SVG" to "تعذّر عرض معاينة HTML"),
                HermesLocale.JA to ("SVG をプレビューできません" to "HTML をプレビューできません"),
                HermesLocale.KO to ("SVG 미리보기를 표시할 수 없습니다" to "HTML 미리보기를 표시할 수 없습니다"),
                HermesLocale.DE to ("SVG-Vorschau nicht verfügbar" to "HTML-Vorschau nicht verfügbar"),
                HermesLocale.FR to ("Aperçu SVG indisponible" to "Aperçu HTML indisponible"),
                HermesLocale.ES to ("Vista previa SVG no disponible" to "Vista previa HTML no disponible"),
                HermesLocale.PT_BR to ("Prévia de SVG indisponível" to "Prévia de HTML indisponível"),
            )
        assertEquals(HermesLocale.explicitLocales.toSet(), expected.keys)
        for (locale in HermesLocale.entries) {
            val res = TestXmlResources.resourcesFor(locale)
            val (svg, html) = expected.getValue(if (locale == HermesLocale.SYSTEM) HermesLocale.ZH_CN else locale)
            assertEquals(svg, TranscriptInk.documentFallbackLabel(res, WebFormat.SVG))
            assertEquals(html, TranscriptInk.documentFallbackLabel(res, WebFormat.HTML))
        }
    }

    @Test
    fun estimateSvgFallbackHeightHandlesHyphenatedAttrsSciNotationAndOverflow() {
        assertEquals(371, estimateSvgFallbackHeight("""<svg viewBox="0 0 240 96"></svg>""", 928, 3200))
        // Must NOT confuse stroke-width="2" with width="2"!
        assertEquals(
            371,
            estimateSvgFallbackHeight("""<svg stroke-width="2" line-height="1" width="240" height="96"></svg>""", 928, 3200),
        )
        assertEquals(464, estimateSvgFallbackHeight("""<svg viewBox="0 0 1e2 5e1"></svg>""", 928, 3200))
        // Huge 50-digit numbers parse to Infinity; must gracefully return defaultH (580) without throwing.
        val huge = "9".repeat(50)
        assertEquals(580, estimateSvgFallbackHeight("""<svg width="$huge" height="$huge"></svg>""", 928, 3200))
        assertEquals(580, estimateSvgFallbackHeight("""<svg><rect/></svg>""", 928, 3200))
    }

    @Test
    fun flattenInlineMathOutsideCodeProtectsMultilineSpansIndentedCodeAndEscapedBackticks() {
        val multiLineCode = "Value $0$ and `cost is\n${'$'}x + y${'$'} total` done."
        val flatMulti = flattenInlineMathOutsideCode(multiLineCode)
        assertTrue("Value 0 and " in flatMulti)
        assertTrue("`cost is\n${'$'}x + y${'$'} total`" in flatMulti)

        val indented = "Intro $0$:\n\n    ${'$'}a${'$'} + ${'$'}b${'$'}\n\nOutro $1$."
        val flatIndented = flattenInlineMathOutsideCode(indented)
        assertTrue("Intro 0:" in flatIndented)
        assertTrue("    ${'$'}a${'$'} + ${'$'}b${'$'}" in flatIndented)
        assertTrue("Outro 1." in flatIndented)

        val escaped = "Literal \\`${'$'}0${'$'} and real `code ${'$'}y${'$'}` here."
        val flatEscaped = flattenInlineMathOutsideCode(escaped)
        assertTrue("Literal \\`0 and real " in flatEscaped)
        assertTrue("`code ${'$'}y${'$'}`" in flatEscaped)
    }

    @Test
    fun sharePickerDisplayPreservesIndentedCodeAdjacentToSvgAndHtml() {
        val sample =
            """
                ${'$'}a${'$'} + ${'$'}b${'$'}

            ```svg
            <svg width="40" height="20"><rect width="40" height="20"/></svg>
            ```

                ${'$'}c${'$'} + ${'$'}d${'$'}
            """.trimIndent()
        val display =
            sharePickerDisplay(
                sample,
                emptyList(),
                attachmentLabel = TranscriptExcerptStrings.from(TestXmlResources.resourcesFor(HermesLocale.EN)).attachmentLabel,
            )
        assertEquals(1, display.documents.size)
        assertTrue("    ${'$'}a${'$'} + ${'$'}b${'$'}" in display.text)
        assertTrue("    ${'$'}c${'$'} + ${'$'}d${'$'}" in display.text)
    }

    @Test
    fun sharePickerDisplayFlattensMultilineDisplayMathOnlyOutsideCodeAndUserMessages() {
        val assistant =
            """
            Before

            $$
            \boxed{\,x^{x}=e^{x\ln x}\,}
            $$

            ```tex
            $$
            \boxed{keep}
            $$
            ```
            """.trimIndent()
        val enAttachment = TranscriptExcerptStrings.from(TestXmlResources.resourcesFor(HermesLocale.EN)).attachmentLabel
        val display = sharePickerDisplay(assistant, emptyList(), attachmentLabel = enAttachment)
        val proseOnly = display.text.substringBefore("```tex")
        assertTrue("Before" in proseOnly)
        assertEquals("Before\n\nx^x=e^(x ln x)", proseOnly.trim())
        assertFalse("x^x=e^xlnx" in proseOnly)
        assertFalse("$$" in proseOnly)
        assertFalse("\\boxed" in proseOnly)
        assertTrue("$$" in display.text.substringAfter("```tex"))
        assertTrue("\\boxed{keep}" in display.text)

        val userLiteral = "$$\n\\boxed{\\,x^{x}=e^{x\\ln x}\\,}\n$$"
        val userDisplay = sharePickerDisplay(userLiteral, emptyList(), mine = true, attachmentLabel = enAttachment)
        assertEquals(userLiteral, userDisplay.text)
    }

    @Test
    fun flattenInlineMathForPickerIsLinearOnPathologicalUnclosedDelimitersAndPreservesEscapes() {
        val spacesPayload = "$$" + " ".repeat(10_000)
        val bracketsPayload = "\\[".repeat(20_000)
        val startNs = System.nanoTime()
        assertEquals(spacesPayload, flattenInlineMathForPicker(spacesPayload))
        assertEquals(bracketsPayload, flattenInlineMathForPicker(bracketsPayload))
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("Expected linear scan (< 500ms), took ${elapsedMs}ms", elapsedMs < 500L)

        val escapedDisplay = "\\${'$'}${'$'} \\frac{1}{2} \\${'$'}${'$'}"
        assertTrue("\\frac{1}{2}" in flattenInlineMathForPicker(escapedDisplay))
        assertEquals("""\\[4pt] a \]""", flattenInlineMathForPicker("""\\[4pt] a \]"""))
        assertEquals("$$   $$", flattenInlineMathForPicker("$$   $$"))
    }

    @Test
    fun sharePickerDisplayPreservesCodeSpansUserLiteralsAndDollarFilenames() {
        val assistant =
            """
            Inline math $0$ and code `echo ${'$'}a ${'$'}b` stay clean.

            ```bash
            echo ${'$'}HOME to ${'$'}PATH
            ```
            """.trimIndent()
        val enAttachment = TranscriptExcerptStrings.from(TestXmlResources.resourcesFor(HermesLocale.EN)).attachmentLabel
        val display = sharePickerDisplay(assistant, listOf("invoice_${'$'}10_${'$'}20.pdf"), attachmentLabel = enAttachment)
        assertTrue("Inline math 0 and code `echo ${'$'}a ${'$'}b` stay clean." in display.text)
        assertTrue("echo ${'$'}HOME to ${'$'}PATH" in display.text)
        assertTrue("invoice_${'$'}10_${'$'}20.pdf" in display.text)

        val userRaw = "<svg><rect/></svg> and <html><body>hi</body></html> and price $0$"
        val userDisplay = sharePickerDisplay(userRaw, listOf("a_${'$'}b.txt"), mine = true, attachmentLabel = enAttachment)
        assertEquals(0, userDisplay.documents.size)
        assertTrue(userRaw in userDisplay.text)
        assertTrue("a_${'$'}b.txt" in userDisplay.text)
    }

    @Test
    fun mathBlockPaginationAndDeepFractionTowerRespectTranscriptHeightInvariant() {
        val alignedRows = (1..60).joinToString(" \\\\ ") { i -> "x_{$i}&=\\frac{1}{$i}" }
        val tallRaw = "\\begin{aligned}\n$alignedRows\n\\end{aligned}"
        assertTrue("tallRaw must stay within LATEX_MAX_LENGTH (was ${tallRaw.length})", tallRaw.length <= LATEX_MAX_LENGTH)
        val tallAligned = LatexBlockExpression(rawLatex = tallRaw, closed = true, result = parseLatexExpression(tallRaw))
        assertTrue("Expected tallAligned to parse instead of TooComplex fallback", tallAligned.result is LatexParseResult.Parsed)
        val alignedPieces = renderMathBlockPieces(tallAligned, width = 952)
        assertTrue("Expected multi-piece pagination for 60-row aligned block", alignedPieces.size > 1)
        assertTrue(alignedPieces.all { it.height in 1..3996 })
        val pages = transcriptPages(listOf(TranscriptMeasure(100, alignedPieces.map { it.height })), 4096, 32)
        assertTrue(pages.isNotEmpty())

        // 6-level nested fraction fits inside LATEX_MAX_DEPTH (24) and exercises parsed layout on JVM.
        val parsedTower = (1..6).fold("x") { acc, _ -> "\\frac{1}{$acc}" }
        val parsedResult = parseLatexExpression(parsedTower)
        assertTrue(parsedResult is LatexParseResult.Parsed)
        val towerPieces = renderMathBlockPieces(LatexBlockExpression(parsedTower, true, parsedResult), width = 952)
        assertEquals(1, towerPieces.size)
        assertTrue(towerPieces.single().height in 1..3996)

        // 35-level nested fraction exceeds LATEX_MAX_DEPTH (24) and safely falls back as TooComplex.
        val deepFrac = (1..35).fold("x") { acc, _ -> "\\frac{1}{$acc}" }
        val deepResult = parseLatexExpression(deepFrac)
        assertTrue(deepResult is LatexParseResult.Fallback)
        assertEquals(LatexFallbackReason.TooComplex, (deepResult as LatexParseResult.Fallback).reason)
    }

    @Test
    fun latexStyleEnvironmentsArrowsAndSubstackParseAccurately() {
        fun unwrapGroups(node: LatexNode): LatexNode {
            var current = node
            while (current is LatexNode.Group) {
                current = current.children.single()
            }
            return current
        }

        val styled = parseLatexExpression("""\mathbf{\frac{x}{y}}""") as LatexParseResult.Parsed
        val styledNode = styled.nodes.single() as LatexNode.Styled
        val frac = unwrapGroups(applyLatexStyle(styledNode.body, styledNode.bold, styledNode.upright)) as LatexNode.Fraction
        val numSym = unwrapGroups(frac.numerator) as LatexNode.Symbol
        assertTrue(numSym.bold)
        assertFalse(numSym.italic)

        val boldItalic = parseLatexExpression("""\mathbf{\boldsymbol{x}}""") as LatexParseResult.Parsed
        val outer = boldItalic.nodes.single() as LatexNode.Styled
        val innerSym = unwrapGroups(applyLatexStyle(outer.body, outer.bold, outer.upright)) as LatexNode.Symbol
        assertTrue(innerSym.bold)
        assertTrue(innerSym.italic)

        assertTrue("alignedat" in STANDALONE_MATH_ENVIRONMENTS)
        assertTrue("cases*" in STANDALONE_MATH_ENVIRONMENTS)
        assertEquals("alignedat", matchingStandaloneEnvName("""\begin{alignedat}{2}a &= b\end{alignedat}"""))
        assertEquals("cases*", matchingStandaloneEnvName("""\begin{cases*}a & b\end{cases*}"""))

        val leftVec = (parseLatexExpression("""\overleftarrow{AB}""") as LatexParseResult.Parsed).nodes.single() as LatexNode.Accent
        val bothVec = (parseLatexExpression("""\overleftrightarrow{AB}""") as LatexParseResult.Parsed).nodes.single() as LatexNode.Accent
        assertEquals("\u20D6", leftVec.mark)
        assertEquals("\u20E1", bothVec.mark)

        val substack =
            (parseLatexExpression("""\substack{i \ge 0 \\ {j \le n} \\}""") as LatexParseResult.Parsed)
                .nodes
                .single() as LatexNode.Matrix
        assertEquals(2, substack.rows.size)

        val bracketRow =
            (parseLatexExpression("""\substack{a \\ [b]}""") as LatexParseResult.Parsed)
                .nodes
                .single() as LatexNode.Matrix
        assertEquals(2, bracketRow.rows.size)
        assertTrue("[b]" in bracketRow.flattenPlain())

        val escapedBreak =
            (parseLatexExpression("""\mathrm{a\\,b\\quad c}""") as LatexParseResult.Parsed)
                .nodes
                .single() as LatexNode.TextRun
        assertTrue("""\\,""" in escapedBreak.text)
        assertTrue("""\\quad""" in escapedBreak.text)

        val alignedBracket =
            (parseLatexExpression("""\begin{aligned}a \\ [b] &= c\end{aligned}""") as LatexParseResult.Parsed)
                .nodes
                .single() as LatexNode.Matrix
        assertEquals(2, alignedBracket.rows.size)
        assertTrue("[b]" in alignedBracket.rows[1].first().flattenPlain())
    }

    @Test
    fun sharePickerDisplayDoesNotDoubleLabelAnonymousAttachments() {
        val enStrings = TranscriptExcerptStrings.from(TestXmlResources.resourcesFor(HermesLocale.EN))
        val display =
            sharePickerDisplay(
                body = "see attached",
                files = listOf("附件 1", "photo.png"),
                mine = true,
                anonymousFileIndices = setOf(0),
                untitledAttachment = enStrings.untitledAttachment,
                attachmentLabel = enStrings.attachmentLabel,
            )
        assertEquals("see attached\n\nAttachment 1\n\nAttachment · photo.png", display.text)
        assertFalse("Attachment · Attachment 1" in display.text)
        assertFalse("Attachment · 附件 1" in display.text)
    }
}
