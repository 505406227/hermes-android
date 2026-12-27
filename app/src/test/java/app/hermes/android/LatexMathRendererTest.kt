package app.hermes.android

import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LatexMathRendererTest {
    @Test
    fun pureNumbersInInlineDollarRenderAsMathWhileCurrencyStaysPlain() {
        for (expr in listOf("\$0\$", "\$1\$", "\$-1\$", "\$3.14\$", "\$100\$", "\$0.5\$")) {
            val segments = splitInlineLatexSegments("结果是 $expr 结束")
            val math = segments.filterIsInstance<InlineMathSegment.Math>()
            assertEquals("Expected math for $expr", 1, math.size)
            assertTrue("Expected Parsed for $expr", math.single().result is LatexParseResult.Parsed)
        }
        val currencyCases =
            listOf(
                "价格 \$5 到 \$10 之间",
                "预算 \$5-\$10",
                "价格 USD \$100",
                "总价 \$1,000\$",
                "大额 \$12,500.00\$",
                "cost \$5 and \$10",
                "转义 \\\$0\\\$ 保留",
                "单独 \$5 不闭合",
            )
        for (text in currencyCases) {
            val segments = splitInlineLatexSegments(text)
            assertTrue(
                "Expected no math segment in currency text: $text -> $segments",
                segments.none { it is InlineMathSegment.Math },
            )
        }
    }

    @Test
    fun boxedIdentityParsesAsBoxedAstNodeWithScriptsAndLn() {
        val raw = """\boxed{\,x^{x}=e^{x\ln x}\,}"""
        val res = parseLatexExpression(raw)
        assertTrue("Expected Parsed, got $res", res is LatexParseResult.Parsed)
        val nodes = (res as LatexParseResult.Parsed).nodes
        assertEquals(1, nodes.size)
        val boxed = nodes.single() as LatexNode.Boxed
        val flat = boxed.flattenPlain()
        assertTrue("Expected x^x in $flat", flat.contains("x^x"))
        assertTrue("Expected ln in $flat", flat.contains("ln"))
        assertTrue("Expected e^ in $flat", flat.contains("e^"))
        val block = parseStandaloneLatexBlock("$$\n$raw\n$$")
        assertNotNull(block)
        assertTrue(block!!.closed)
        assertTrue(block.result is LatexParseResult.Parsed)
    }

    @Test
    fun commonMarkPreservesMathBackslashesSubscriptsStarsAndCodeSpans() {
        val source =
            "行内 \\(x^2 + 1\\)、下标 \$x_1 + x_2\$、星标 \$a^* + b^*\$、" +
                "集合 \$\\{1, 2\\}\$、微距 \$\\,x\\,\$、范数 \$\\|v\\|\$、加粗 **\$x_1 + x_2\$**、" +
                "代码 `\$x_1 + x_2\$` 以及 https://example.com 和 \$y^2\$。"
        val blocks = assistantRichBlocks(source)
        assertEquals(1, blocks.size)
        val runs = blocks.single().runs
        val prose = runs.filterNot { it.style.code }.joinToString("") { it.text }
        assertTrue("Missing \\(x^2 + 1\\) in: $prose", """\(x^2 + 1\)""" in prose)
        assertTrue("Missing \$x_1 + x_2\$ in: $prose", "\$x_1 + x_2\$" in prose)
        assertTrue("Missing \$a^* + b^*\$ in: $prose", "\$a^* + b^*\$" in prose)
        assertTrue("Missing \$\\{1, 2\\}\$ in: $prose", """$\{1, 2\}$""" in prose)
        assertTrue("Missing \$\\,x\\,\$ in: $prose", """$\,x\,$""" in prose)
        assertTrue("Missing \$\\|v\\|\$ in: $prose", """$\|v\|$""" in prose)
        assertTrue("Missing \$y^2\$ in: $prose", "\$y^2\$" in prose)
        assertTrue(runs.any { it.style.strong && "\$x_1 + x_2\$" in it.text })
        val codeRuns = runs.filter { it.style.code }
        assertEquals(1, codeRuns.size)
        assertEquals("\$x_1 + x_2\$", codeRuns.single().text)
        assertTrue(blocks.single().hasLinks)

        val annotated = assistantAnnotatedText(runs, palette, linksReady = true, baseFontSize = 15.5.sp) {}
        assertFalse("Raw \\( should be rendered: ${annotated.text}", "\\(" in annotated.text)
        assertFalse("Raw \\| should be rendered: ${annotated.text}", "\\|" in annotated.text)
        assertTrue("URL should remain visible: ${annotated.text}", "https://example.com" in annotated.text)
        assertTrue("Superscript y2 should render cleanly: ${annotated.text}", "y2" in annotated.text)
        assertTrue("Inline code should stay intact: ${annotated.text}", "\$x_1 + x_2\$" in annotated.text)
    }

    @Test
    fun standaloneDisplayBlocksWorkInEnvironmentsListsQuotesAndMixedParagraphs() {
        val envCases =
            listOf(
                """\begin{equation}x = \frac{1}{2}\end{equation}""",
                """\begin{dcases}x & x \geqslant 0 \\ -x & x < 0\end{dcases}""",
                """\[a + b = c\]""",
                """$$\boxed{\,x^{x}=e^{x\ln x}\,}$$""",
            )
        for (expr in envCases) {
            val block = parseStandaloneLatexBlock(expr)
            assertNotNull("Expected standalone block for $expr", block)
            assertTrue("Expected Parsed for $expr -> $block", block!!.result is LatexParseResult.Parsed)
        }

        val listBlocks = assistantRichBlocks("1. $$\n   x_1 + x_2 = 0\n   $$")
        assertTrue("Expected mathBlock inside list: $listBlocks", listBlocks.any { it.mathBlock?.result is LatexParseResult.Parsed })

        val quoteBlocks = assistantRichBlocks("> $$\n> x^2 + 1 = 0\n> $$")
        assertTrue("Expected mathBlock inside quote: $quoteBlocks", quoteBlocks.any { it.mathBlock?.result is LatexParseResult.Parsed })

        val mixed = "推导如下：\n$$\n\\boxed{\\,x^{x}=e^{x\\ln x}\\,}\n$$\n其中 \$x>0\$。"
        val splitBlocks = assistantRichBlocks(mixed)
        assertEquals("Expected 3 split blocks: $splitBlocks", 3, splitBlocks.size)
        assertNull(splitBlocks[0].mathBlock)
        assertTrue(splitBlocks[0].runs.joinToString("") { it.text }.contains("推导如下"))
        assertTrue(splitBlocks[1].mathBlock?.result is LatexParseResult.Parsed)
        assertNull(splitBlocks[2].mathBlock)
        assertTrue(splitBlocks[2].runs.joinToString("") { it.text }.contains("\$x>0\$"))
    }

    @Test
    fun expandedMacrosFontsArrowsCancelAndDeepNestingParseCleanly() {
        val macros =
            listOf(
                """\leqslant""",
                """\geqslant""",
                """\lvert x \rvert""",
                """\lVert v \rVert""",
                """\underbrace{x+\cdots+x}_{n}""",
                """\overbrace{a+b}^{c}""",
                """\overset{\text{def}}{=}""",
                """\xrightarrow[n\to\infty]{p}""",
                """\cancel{x}""",
                """\cancelto{0}{x}""",
                """\textcolor{red}{x^2}""",
                """\mathbf{x^2}""",
                """x = 1 \tag{1}\label{eq:1}""",
                """f'(x)""",
                """\argmax_x f(x)""",
                """\operatorname{rank}(A)""",
                """\coloneqq""",
                """\nmid""",
                """\rightleftharpoons""",
            )
        for (expr in macros) {
            val res = parseLatexExpression(expr)
            assertTrue("Expected Parsed for $expr, got $res", res is LatexParseResult.Parsed)
        }

        // Depth 18 nested braces should parse cleanly now that LATEX_MAX_DEPTH is 24.
        val nested = "{".repeat(18) + "x" + "}".repeat(18)
        val deepRes = parseLatexExpression(nested)
        assertTrue("Expected depth 18 to parse, got $deepRes", deepRes is LatexParseResult.Parsed)

        val boldPower = (parseLatexExpression("""\mathbf{x^2}""") as LatexParseResult.Parsed).nodes.single()
        assertTrue(boldPower is LatexNode.Styled)
        assertTrue((boldPower as LatexNode.Styled).body is LatexNode.Group)
        val prime = (parseLatexExpression("f'(x)") as LatexParseResult.Parsed).nodes.joinToString("") { it.flattenPlain() }
        assertTrue("Expected typographic prime in $prime", '′' in prime)
    }

    @Test
    fun batch5b1HardenedMathMacrosUnbracedArgsAndEnvironmentsParseCleanly() {
        assertTrue("Expected \\mbox CJK to be math", isLikelyMathNotCurrency("""\mbox{最大值} = 1"""))
        val samples =
            listOf(
                """\mathbb R""",
                """\mathrm d x""",
                """\operatorname{arg\,max}_{x} f(x)""",
                """\scriptscriptstyle x""",
                """a \> b""",
                """a \lt b \gt c""",
                """\iiiint_V f""",
                """\overrightarrow{AB}""",
                """\overleftarrow{BA}""",
                """\overleftrightarrow{CD}""",
                """A \xRightarrow[below]{above} B""",
                """A \xLeftarrow{back} B""",
                """A \xleftrightarrow{both} B""",
                """A \xLeftrightarrow{iff} B""",
                """\sum_{\substack{i=1 \\ j=2}}^{n} x_{ij}""",
                """\intertext{and also}""",
                """\shortintertext{or}""",
                """\begin{alignedat}{2} x &= 1 & y &= 2 \\ \hline z &= 3 & w &= 4 \end{alignedat}""",
                """\begin{alignedat*}{2} x &= 1 \\ \hdashline y &= 2 \end{alignedat*}""",
                """\begin{cases*} 1 & if x > 0 \\ 0 & otherwise \end{cases*}""",
                """\begin{dcases*} a & b \end{dcases*}""",
                """\begin{rcases*} a & b \end{rcases*}""",
                """\begin{drcases*} a & b \end{drcases*}""",
            )
        for (expr in samples) {
            val res = parseLatexExpression(expr)
            assertTrue("Expected Parsed for $expr, got $res", res is LatexParseResult.Parsed)
        }
        val argMax =
            (parseLatexExpression("""\operatorname{arg\,max}""") as LatexParseResult.Parsed)
                .nodes
                .joinToString("") { it.flattenPlain() }
        assertEquals("arg max", argMax)

        // Verify inline \mathbf{x} applies upright bold via applyLatexStyle.
        val styled = (parseLatexExpression("""\mathbf{x}""") as LatexParseResult.Parsed).nodes.single() as LatexNode.Styled
        val applied = applyLatexStyle(styled.body, styled.bold, styled.upright)
        val inner = (applied as LatexNode.Group).children.single() as LatexNode.Symbol
        assertTrue("Expected bold", inner.bold)
        assertFalse("Expected upright", inner.italic)
    }

    private val palette: Palette by lazy {
        Palette(
            bg = androidx.compose.ui.graphics.Color.White,
            ink = androidx.compose.ui.graphics.Color.Black,
            ink2 = androidx.compose.ui.graphics.Color.DarkGray,
            line = androidx.compose.ui.graphics.Color.Gray,
            field = androidx.compose.ui.graphics.Color.LightGray,
            chip = androidx.compose.ui.graphics.Color.LightGray,
            accent = androidx.compose.ui.graphics.Color.Blue,
            waitingInput = androidx.compose.ui.graphics.Color.Yellow,
            accentInk = androidx.compose.ui.graphics.Color.White,
            bubble = androidx.compose.ui.graphics.Color.Cyan,
        )
    }
}
