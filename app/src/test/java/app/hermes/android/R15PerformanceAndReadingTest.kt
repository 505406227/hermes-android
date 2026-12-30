package app.hermes.android

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class R15PerformanceAndReadingTest {
    private fun assertPartsEquivalent(
        label: String,
        expected: List<MessagePart>,
        actual: List<MessagePart>,
    ) {
        assertEquals("$label part count", expected.size, actual.size)
        for (i in expected.indices) {
            val exp = expected[i]
            val act = actual[i]
            assertEquals("$label part[$i].start", exp.start, act.start)
            assertEquals("$label part[$i].text", exp.text, act.text)
            assertEquals("$label part[$i].blocks", exp.blocks, act.blocks)
            assertEquals("$label part[$i].fences.size", exp.fences.size, act.fences.size)
            for (f in exp.fences.indices) {
                val ef = exp.fences[f]
                val af = act.fences[f]
                assertEquals("$label fence[$f].start", ef.start, af.start)
                assertEquals("$label fence[$f].endExclusive", ef.endExclusive, af.endExclusive)
                assertEquals("$label fence[$f].bodyStart", ef.bodyStart, af.bodyStart)
                assertEquals("$label fence[$f].language", ef.language, af.language)
                assertEquals("$label fence[$f].closed", ef.closed, af.closed)
                assertEquals(
                    "$label fence[$f].code",
                    ef.visibleCode(exp.text.length),
                    af.visibleCode(act.text.length),
                )
            }
            assertEquals("$label part[$i].document?.start", exp.document?.start, act.document?.start)
            assertEquals("$label part[$i].document?.end", exp.document?.end, act.document?.end)
            assertEquals("$label part[$i].document?.format", exp.document?.format, act.document?.format)
            assertEquals("$label part[$i].document?.complete", exp.document?.complete, act.document?.complete)
        }
    }

    @Test
    fun streamingReplyCacheMatchesFullParseAcrossCodeFencesTablesListsLinksAndMath() {
        val sample =
            buildString {
                append("## 架构说明\n\n")
                append("先看 [官方文档](https://example.org/docs) 与 **核心结论**。\n\n")
                append("- [x] 保持阅读位置\n- [ ] 减少首屏开销\n\n")
                append("上面列表已经结束。\n\n")
                append("```kotlin\nfun render(items: List<String>): Int {\n    return items.size\n}\n```\n\n")
                append("| 阶段 | 耗时 |\n| --- | ---: |\n| 首屏 | 120ms |\n| 流式 | 12ms |\n\n")
                append("> 引用段落与 `inline`、~~旧方案~~、\$x^2 + y^2\$。\n\n")
                append("最后一段包含 👋🏽、e\u0301、&amp; 与中文持续输出，用来验证尾部增量追加。")
            }
        val cache = StreamingReplyCache()
        var previousParts: List<MessagePart>? = null
        var reusedFirstBlockCount = 0
        var reusedClosedFenceCount = 0

        for (n in 1..sample.length) {
            val prefix = sample.take(n)
            val expected = parseMessageParts(prefix)
            val actual = cache.parse(prefix)
            assertPartsEquivalent("utf16=$n", expected, actual)

            val prev = previousParts
            if (prev != null &&
                prev.size == 1 &&
                actual.size == 1 &&
                prev[0].blocks.size >= 2 &&
                actual[0].blocks.size >= 2 &&
                prev[0].blocks[0] === actual[0].blocks[0]
            ) {
                reusedFirstBlockCount++
            }
            if (prev != null &&
                prev.size == 1 &&
                actual.size == 1 &&
                prev[0].fences.isNotEmpty() &&
                actual[0].fences.isNotEmpty() &&
                prev[0].fences[0].closed &&
                prev[0].fences[0] === actual[0].fences[0]
            ) {
                reusedClosedFenceCount++
            }
            previousParts = actual
        }

        assertTrue("Expected sealed prefix hits, got ${cache.sealedPrefixHits}", cache.sealedPrefixHits > 20)
        assertTrue("Expected plain append hits, got ${cache.plainAppendHits}", cache.plainAppendHits > 40)
        assertTrue("Expected first block reference reuse", reusedFirstBlockCount > 100)
        assertTrue("Expected closed Kotlin code fence reference reuse", reusedClosedFenceCount > 50)
        val naiveQuadraticChars = sample.length.toLong() * (sample.length + 1L) / 2L
        assertTrue(
            "Expected sub-quadratic parsing: parsed=${cache.totalParsedChars}, naive=$naiveQuadraticChars",
            cache.totalParsedChars < naiveQuadraticChars / 3,
        )
    }

    @Test
    fun singleLongRichParagraphStreamingAvoidsQuadraticReparsingAndMatchesFullParse() {
        val singleParagraph =
            buildString {
                repeat(24) { idx ->
                    if (idx > 0) append(" ")
                    append("第${idx + 1}节说明 **加粗重点$idx** 与 `code_$idx` 还有 _斜体_ 以及普通中文叙述，继续展开细节。")
                }
            }
        assertTrue(singleParagraph.length > 1200)
        assertFalse("\n\n" in singleParagraph)

        val cache = StreamingReplyCache()
        var pos = 0
        while (pos < singleParagraph.length) {
            pos = (pos + 7).coerceAtMost(singleParagraph.length)
            val prefix = singleParagraph.substring(0, pos)
            val expected = parseMessageParts(prefix)
            val actual = cache.parse(prefix)
            assertPartsEquivalent("chunk=$pos", expected, actual)
        }

        assertTrue("Expected O(delta) plain append hits", cache.plainAppendHits > 40)
        assertTrue("Expected inline-sealed tail parses", cache.inlineTailHits > 10)
        val naiveTotal =
            (7..singleParagraph.length step 7).sumOf { it.toLong() } + singleParagraph.length.toLong()
        assertTrue(
            "Expected bounded parsed chars: actual=${cache.totalParsedChars}, naive=$naiveTotal",
            cache.totalParsedChars < naiveTotal / 2,
        )
    }

    @Test
    fun incrementalProseRunsMatchesCommonMarkAtEveryUtf16BoundaryAndSealsLongParagraphs() {
        val tortureCases =
            listOf(
                "中文**加粗**结尾 👋🏾、`inline`、&amp;、~~删除~~、*斜体*。",
                "Underscores _a_b_ stay intraword, while _a_ b_ closes cleanly before b_.",
                "Multi-backtick ``a ` b`` and nested **_bold italic_ end** plus **a**b**c**.",
                "[引用](https://example.org) ![图](https://example.org/a.png) \$x + y\$ and \\(a_1\\)",
                "# 标题与 [资料][链接]\n\n[链接]: https://example.org/target",
                "第一行说明\n第二行继续\n===",
                "任务\n\n- [x] 做好\n- [ ] 未做",
                "> 引用\n>\n> 第二行",
                "甲 | 乙\n---|---\n1|2",
                "  缩进\n换行\n\n    代码",
                "Escaped \\*not italic\\* and &lt;tag&gt; and \$5 to \$10.",
            )
        for (sample in tortureCases) {
            val incremental = IncrementalProseRuns()
            for (n in 0..sample.length) {
                val fragment = sample.take(n)
                assertEquals("sample=[$sample] cutoff=$n", visibleProseRuns(fragment), incremental.runsFor(fragment))
            }
        }

        // Long single rich paragraph reveal (every 4 chars) verifies both exactness and O(1) amortized tail work.
        val longParagraph =
            (1..28).joinToString(" ") { idx ->
                "Sentence $idx with **emphasis $idx** and `token_$idx` plus 中文说明。"
            }
        val reveal = IncrementalProseRuns()
        var naiveChars = 0L
        var pos = 0
        while (pos < longParagraph.length) {
            pos = (pos + 4).coerceAtMost(longParagraph.length)
            val fragment = longParagraph.substring(0, pos)
            naiveChars += fragment.length
            assertEquals("long cutoff=$pos", visibleProseRuns(fragment), reveal.runsFor(fragment))
        }
        assertTrue("Expected fast append hits: ${reveal.fastAppendHits}", reveal.fastAppendHits > 100)
        assertTrue("Expected sealed tail parses: ${reveal.sealedTailParses}", reveal.sealedTailParses > 30)
        assertTrue(
            "Expected sub-quadratic reveal parsing: parsed=${reveal.totalParsedChars}, naive=$naiveChars",
            reveal.totalParsedChars < naiveChars / 4,
        )
    }

    @Test
    fun incrementalAnnotatedTextMatchesFullBuildAndReusesPrefixAcrossStreamingRuns() {
        val open: (String) -> Unit = {}
        val builder = IncrementalAnnotatedText()
        val fullRuns =
            listOf(
                AssistantRun("前半段 "),
                AssistantRun("加粗", AssistantInlineStyle(strong = true)),
                AssistantRun(" 公式 \$x^2 + y^2 = z^2\$ 与 "),
                AssistantRun("代码", AssistantInlineStyle(code = true)),
                AssistantRun(" 还有 "),
                AssistantRun("删除", AssistantInlineStyle(strikethrough = true)),
                AssistantRun(" 与 "),
                AssistantRun("文档", AssistantInlineStyle(url = "https://example.org/doc")),
                AssistantRun(" 裸链 https://example.org/bare 继续"),
            )
        // Simulate growing prefix + active tail run growing character-by-character.
        for (runCount in 1..fullRuns.size) {
            val prefix = fullRuns.subList(0, runCount - 1)
            val tail = fullRuns[runCount - 1]
            for (len in 1..tail.text.length) {
                val current = prefix + tail.copy(text = tail.text.substring(0, len))
                for (linksReady in listOf(false, true)) {
                    val expected = assistantAnnotatedText(current, LightPalette, linksReady, 15.5.sp, open)
                    val actual =
                        if (!linksReady) {
                            builder.build(current, LightPalette, false, 15.5.sp, open)
                        } else {
                            assistantAnnotatedText(current, LightPalette, true, 15.5.sp, open)
                        }
                    assertEquals(expected.text, actual.text)
                    assertEquals(expected.spanStyles, actual.spanStyles)
                    assertEquals(
                        expected.getLinkAnnotations(0, expected.length).map {
                            Triple(it.start, it.end, (it.item as LinkAnnotation.Url).url)
                        },
                        actual.getLinkAnnotations(0, actual.length).map {
                            Triple(it.start, it.end, (it.item as LinkAnnotation.Url).url)
                        },
                    )
                }
            }
        }
        assertTrue("Expected prefix reuse hits, got ${builder.prefixReuseHits}", builder.prefixReuseHits > 30)
        assertEquals("Only single-run prefix steps should full-build", fullRuns.first().text.length, builder.fullBuilds)

        // Switching linksReady=true invalidates cleanly and produces exact link annotations.
        val readyExpected = assistantAnnotatedText(fullRuns, LightPalette, true, 15.5.sp, open)
        val readyActual = builder.build(fullRuns, LightPalette, true, 15.5.sp, open)
        assertEquals(readyExpected.text, readyActual.text)
        assertEquals(readyExpected.spanStyles, readyActual.spanStyles)
        assertEquals(
            readyExpected.getLinkAnnotations(0, readyExpected.length).map {
                Triple(it.start, it.end, (it.item as LinkAnnotation.Url).url)
            },
            readyActual.getLinkAnnotations(0, readyActual.length).map {
                Triple(it.start, it.end, (it.item as LinkAnnotation.Url).url)
            },
        )
    }

    @Test
    fun streamingReplyCacheHandlesEdgeCasesReferencesListsGrowingUrlsAndCorrections() {
        val edgeSamples =
            listOf(
                // Late reference link definition changing earlier paragraph
                "[前文][target]\n\n中间段落。\n\n[target]: https://example.org/final",
                // Tight-to-loose list transition across blank line
                "- 第一项\n\n- 第二项\n\n收尾段落。",
                // Ordered list transition
                "1. 第一步\n\n2. 第二步\n\n完成。",
                // Indented code block spanning blank line
                "    val a = 1\n\n    val b = 2\n\n正常段落。",
                // Growing GitHub PR URL digits must update externalRefs
                "参考 https://github.com/nousresearch/hermes-agent/pull/1234 继续说明。",
                // Bare SVG document
                "看图：\n\n<svg width=\"40\" height=\"40\"><circle cx=\"20\" cy=\"20\" r=\"10\"/></svg>\n\n图后说明。",
                // CRLF line endings
                "第一段。\r\n\r\n第二段 **重点**。",
                // Standalone LaTeX block
                "公式如下：\n\n\$\$\\frac{a}{b} + c\$\$\n\n解释。",
            )
        for (sample in edgeSamples) {
            val cache = StreamingReplyCache()
            for (n in 1..sample.length) {
                val prefix = sample.take(n)
                assertPartsEquivalent("edge=[$sample] n=$n", parseMessageParts(prefix), cache.parse(prefix))
            }
        }

        // Verify corrections and rewinds never return stale cached blocks.
        val cache = StreamingReplyCache()
        val draft = "开头。\n\n第二段草稿"
        cache.parse(draft)
        val corrected = "修订开头。\n\n第二段定稿"
        assertPartsEquivalent("corrected", parseMessageParts(corrected), cache.parse(corrected))
        val shorter = "修订开头。"
        assertPartsEquivalent("rewind", parseMessageParts(shorter), cache.parse(shorter))
    }

    @Test
    fun plainProseFastPathMatchesCommonMarkAndRejectsAllMarkdownConstructs() {
        val plainCases =
            listOf(
                "",
                "\n\n",
                "第2条。保留上文。".repeat(5),
                "第一段中文说明。\n\n第二段第一行\n第二段第二行。\n\n\n第三段👋🏽完成。",
                "Plain English sentence with commas, question marks? And numbers 42 inside.",
            )
        for (text in plainCases) {
            val fast = tryParsePlainProseBlocks(text)
            assertNotNull("Expected fast path for [$text]", fast)
            assertEquals("Fast path mismatch for [$text]", assistantRichBlocks(text), fast)
        }

        val markdownCases =
            listOf(
                " leading space",
                "trailing space ",
                "line1  \nline2",
                "1. ordered item",
                "2) ordered paren",
                "See https://example.org",
                "Has **bold** text",
                "Has _italic_ text",
                "Has `code` span",
                "Has [link](https://example.org)",
                "Has <tag>",
                "> quote",
                "# heading",
                "a | b\n---|---\n1 | 2",
                "price \$5",
                "entity &amp;",
                "line1\r\nline2",
                "null\u0000char",
            )
        for (text in markdownCases) {
            assertNull("Expected CommonMark fallback for [$text]", tryParsePlainProseBlocks(text))
        }
    }

    @Test
    fun documentRevealPrefilterSkipsNonDocumentCodeFencesAndDetectsHtmlSvgDocuments() {
        assertFalse(mayContainMessageDocument("普通正文与 **加粗**"))
        assertFalse(mayContainMessageDocument("```kotlin\nfun main() { println(1) }\n```"))
        assertFalse(mayContainMessageDocument("~~~python\nprint(5)\n~~~"))
        assertFalse(mayContainMessageDocument("```json\n{\"ok\": true}\n```"))
        assertTrue(mayContainMessageDocument("```html\nplain text without tags\n```"))
        assertTrue(mayContainMessageDocument("~~~SVG\nplain\n~~~"))
        assertTrue(mayContainMessageDocument("开头\n<svg width=\"10\" height=\"10\"></svg>"))
        assertTrue(mayContainMessageDocument("```kotlin\nval xs: List<String> = emptyList()\n```"))

        val reveal = DocumentReveal()
        val kotlinFence = "开头\n```kotlin\nfun f() = 42\n```\n结尾"
        assertEquals(5, reveal.end(kotlinFence, 5))

        val htmlFence = "开头\n```html\n<p>ok</p>\n```\n结尾"
        val doc = messageDocuments(htmlFence).single()
        assertEquals(doc.end, reveal.end(htmlFence, doc.start + 1))
    }

    @Test
    fun transcriptWindowAndRowKeysPreserveReadingAnchorAcrossOpenPrependAppendAndReflow() {
        // Short history renders completely on frame 1.
        val shortWindow = initialTranscriptWindow(totalCount = 12)
        assertTrue(shortWindow.isComplete)
        assertEquals(0 until 12, shortWindow.range)

        // 62-message history opens tail window on frame 1 and expands smoothly to complete.
        var w = initialTranscriptWindow(totalCount = 62)
        assertEquals(46 until 62, w.range)
        assertFalse(w.isComplete)
        w = expandTranscriptWindow(w, 62)
        assertEquals(30 until 62, w.range)
        w = expandTranscriptWindow(w, 62)
        assertEquals(14 until 62, w.range)
        w = expandTranscriptWindow(w, 62)
        assertEquals(0 until 62, w.range)
        assertTrue(w.isComplete)

        // Restoring a saved reading anchor at index 10 opens centered on index 10 immediately.
        val anchored = initialTranscriptWindow(totalCount = 100, anchorIndex = 10)
        assertTrue(10 in anchored.range)
        assertEquals(INITIAL_TRANSCRIPT_WINDOW, anchored.endExclusive - anchored.startIndex)

        // Prepending 30 earlier rows while partially expanded keeps the exact same visible keys anchored.
        val initialRows = (31L..92L).map { ReadingRow(if (it % 2L == 1L) "user" else "assistant", it, null, it * 10L) }
        val initialKeys = transcriptRowKeys(initialRows)
        val partial = initialTranscriptWindow(initialKeys.size)
        val firstVisibleKey = initialKeys[partial.startIndex]

        val prependedRows = (1L..30L).map { ReadingRow(if (it % 2L == 1L) "user" else "assistant", it, null, it * 10L) } + initialRows
        val prependedKeys = transcriptRowKeys(prependedRows)
        val afterPrepend = reconcileTranscriptWindow(partial, initialKeys, prependedKeys)
        assertEquals(firstVisibleKey, prependedKeys[afterPrepend.startIndex])
        assertEquals(prependedKeys.size, afterPrepend.endExclusive)

        // Appending a new message at bottom extends endExclusive immediately.
        val appendedRows = prependedRows + ReadingRow("assistant", 93L, null, 930L)
        val appendedKeys = transcriptRowKeys(appendedRows)
        val afterAppend = reconcileTranscriptWindow(afterPrepend, prependedKeys, appendedKeys)
        assertEquals(firstVisibleKey, appendedKeys[afterAppend.startIndex])
        assertEquals(appendedKeys.size, afterAppend.endExclusive)

        // Duplicate local rows still get distinct keys.
        val dupKeys =
            transcriptRowKeys(
                listOf(
                    ReadingRow("user", null, null, 0L),
                    ReadingRow("user", null, null, 0L),
                    ReadingRow("assistant", 5L, null, 100L),
                ),
            )
        assertEquals(3, dupKeys.toSet().size)

        // Reading position anchor survives prepend height shift and font-scale reflow (e.g. 1.45x).
        val targetRow = ReadingRow("assistant", server = 50L, admission = "adm-50", time = 500L)
        val partKey = readingBodyKey(0, "这是一段用于测试阅读锚点稳定的长回复。")
        val beforeMarks =
            listOf(
                ReadingMark(ReadingRow("user", 49L, null, 490L), null, 800, 120),
                ReadingMark(targetRow, null, 930, 900),
                ReadingMark(targetRow, partKey, 940, 880, ReadingLine(block = 0, character = 120, top = 300, height = 36)),
            )
        val captured =
            ChatReadingPosition(
                candidates = listOf(beforeMarks[2], beforeMarks[1]),
                scroll = 1258, // 940 + 300 + 18 (middle of line)
            )
        // Prepending earlier messages shifts targetRow down by +2400px, and 1.45x font scale makes the line taller.
        val shiftedAfterPrepend =
            listOf(
                ReadingMark(ReadingRow("user", 1L, null, 10L), null, 0, 100),
                ReadingMark(targetRow, null, 3330, 1300),
                ReadingMark(targetRow, partKey, 3340, 1280),
            )
        val restored =
            captured.restore(shiftedAfterPrepend) { _, requested ->
                assertEquals(120, requested.character)
                ReadingLine(block = 0, character = 112, top = 440, height = 52)
            }
        // 18 / 36 = 0.5 of line height -> 440 + (18 * 52 / 36) = 440 + 26 = 466; 3340 + 466 = 3806.
        assertEquals(3806, restored)
    }

    @Test
    fun assistantTableSupportsStructuralEqualityAndOffsetShift() {
        val t1 =
            AssistantTable(
                header = listOf(listOf(AssistantRun("A")), listOf(AssistantRun("B"))),
                rows = listOf(listOf(listOf(AssistantRun("1")), listOf(AssistantRun("2")))),
                rightAligned = listOf(false, true),
                rowEnds = listOf(10, 20),
            )
        val t2 =
            AssistantTable(
                header = listOf(listOf(AssistantRun("A")), listOf(AssistantRun("B"))),
                rows = listOf(listOf(listOf(AssistantRun("1")), listOf(AssistantRun("2")))),
                rightAligned = listOf(false, true),
                rowEnds = listOf(10, 20),
            )
        assertEquals(t1, t2)
        assertEquals(t1.hashCode(), t2.hashCode())
        assertEquals(listOf(110, 120), t1.shift(100).rowEnds)

        // Static history LRU parse cache reuses parsed parts by reference on repeated opens.
        val historyBody = "## 历史标题\n\n第一段包含 **加粗** 与 `code`。"
        val first = cachedStaticMessageParts(historyBody)
        val second = cachedStaticMessageParts(historyBody)
        assertSame(first, second)
    }

    @Test
    fun transcriptWindowControllerExpandsAcrossMultipleBatchesToCompleteAndGuardsUnanchoredPrepend() {
        val rows = (1L..62L).map { ReadingRow(if (it % 2L == 1L) "user" else "assistant", it, null, it * 10L) }
        val keys = transcriptRowKeys(rows)
        val controller = TranscriptWindowController()

        // Frame 1: pure computeWindow does not mutate state; commit applies the initial tail slice [46, 62).
        val frame1 = controller.computeWindow(keys, anchorIndex = null)
        assertEquals(46 until 62, frame1.range)
        assertFalse(controller.isComplete(keys.size))
        controller.commit(frame1, keys)

        // When detached with no anchor, upward prepend is safely blocked instead of jumping viewport.
        assertFalse(controller.expandOnce(keys.size, allowUpwardPrepend = { false }))
        assertEquals(46 until 62, controller.currentWindow.range)

        // Multi-batch expansion loops cleanly until all 62 rows are mounted.
        var steps = 0
        while (!controller.isComplete(keys.size)) {
            assertTrue(controller.expandOnce(keys.size, allowUpwardPrepend = { true }))
            val synced = controller.computeWindow(keys, anchorIndex = null)
            controller.commit(synced, keys)
            steps++
            assertTrue("Expansion must terminate quickly", steps <= 10)
        }
        assertEquals(3, steps)
        assertEquals(0 until 62, controller.currentWindow.range)
        assertTrue(controller.isComplete(keys.size))
        assertFalse(controller.expandOnce(keys.size))
    }

    @Test
    fun readingLayoutUpdateMetaRefreshesServerIdAndPropagatesRowShiftToChildSections() {
        val layout = ChatReadingLayout()
        val root = FakeLayoutCoordinates(y = 0f, height = 1000)
        val rowCoords = FakeLayoutCoordinates(y = 200f, height = 120)
        val bodyCoords = FakeLayoutCoordinates(y = 216f, height = 96)
        layout.contentPlaced(root)

        val rowToken = Any()
        val bodyToken = Any()
        val optimisticRow = ReadingRow("assistant", server = null, admission = "adm-1", time = 100L)
        layout.placed(rowToken, optimisticRow, null, rowCoords)
        layout.placed(bodyToken, optimisticRow, readingBodyKey(0, "流式回复正文"), bodyCoords, parentToken = rowToken)
        assertNull(layout.source(88L))

        // Optimistic message receives persisted serverId in place without re-placement: updateMeta updates marks immediately.
        val persistedRow = optimisticRow.copy(server = 88L)
        val revisionBefore = layout.revision
        layout.updateMeta(rowToken, persistedRow, null)
        layout.updateMeta(bodyToken, persistedRow, readingBodyKey(0, "流式回复正文"), parentToken = rowToken)
        assertEquals(200, layout.source(88L))
        assertEquals(320, layout.rowBottom(88L))
        assertTrue(layout.revision > revisionBefore)

        // Repeating updateMeta with identical metadata is a no-op (zero extra revision bump).
        val stableRevision = layout.revision
        layout.updateMeta(rowToken, persistedRow, null)
        layout.updateMeta(bodyToken, persistedRow, readingBodyKey(0, "流式回复正文"), parentToken = rowToken)
        assertEquals(stableRevision, layout.revision)

        // When earlier rows prepend and move the row down by +300px, row placement shifts child section marks too.
        val captured = requireNotNull(layout.capture(scroll = 230, height = 400))
        rowCoords.y = 500f
        bodyCoords.y = 516f
        layout.placed(rowToken, persistedRow, null, rowCoords)
        assertEquals(500, layout.source(88L))
        assertEquals(530, layout.restore(captured))
    }

    @Test
    fun readingLayoutMarksDirtySkipsFullRescansWhenUnchangedAndRefreshesAfterMutations() {
        val layout = ChatReadingLayout()
        val root = FakeLayoutCoordinates(y = 0f, height = 1000)
        val rowCoords = FakeLayoutCoordinates(y = 200f, height = 120)
        val bodyCoords = FakeLayoutCoordinates(y = 216f, height = 96)
        layout.contentPlaced(root)

        val rowToken = Any()
        val bodyToken = Any()
        val row = ReadingRow("assistant", server = 42L, admission = "adm-42", time = 100L)
        layout.placed(rowToken, row, null, rowCoords)
        layout.placed(bodyToken, row, readingBodyKey(0, "稳定阅读"), bodyCoords, parentToken = rowToken)

        // Initial placement marked dirty; first read refreshes once and clears marksDirty.
        val captured = requireNotNull(layout.capture(scroll = 220, height = 400))
        assertTrue(root.localPositionOfCalls > 0)

        // Subsequent reads with no layout mutations must not rescan geometry.
        root.localPositionOfCalls = 0
        assertNotNull(layout.capture(scroll = 240, height = 400))
        assertEquals(220, layout.restore(captured))
        assertEquals(200, layout.source(42L))
        assertEquals(320, layout.rowBottom(42L))
        assertEquals(0, root.localPositionOfCalls)

        // Streaming height growth at unchanged top updates only the growing node, keeping marksDirty false.
        bodyCoords.height = 160
        layout.placed(bodyToken, row, readingBodyKey(0, "稳定阅读"), bodyCoords, parentToken = rowToken)
        root.localPositionOfCalls = 0
        val grownHeight =
            layout
                .capture(scroll = 220, height = 400)
                ?.candidates
                ?.firstOrNull { it.part != null }
                ?.height
        assertEquals(160, grownHeight)
        assertEquals(0, root.localPositionOfCalls)
        // New coords instance marks dirty and refreshes once on next read.
        val growingBody = FakeLayoutCoordinates(y = 216f, height = 160)
        layout.placed(bodyToken, row, readingBodyKey(0, "稳定阅读"), growingBody, parentToken = rowToken)
        root.localPositionOfCalls = 0
        assertEquals(200, layout.source(42L))
        assertTrue(root.localPositionOfCalls > 0)
        root.localPositionOfCalls = 0
        assertEquals(200, layout.source(42L))
        assertEquals(0, root.localPositionOfCalls)

        // Top shift propagates and marks dirty so sibling coordinates reconcile on next read.
        rowCoords.y = 350f
        growingBody.y = 366f
        layout.placed(rowToken, row, null, rowCoords)
        root.localPositionOfCalls = 0
        assertEquals(350, layout.source(42L))
        assertTrue(root.localPositionOfCalls > 0)

        // updateMeta marks dirty and refreshes once.
        val updatedRow = row.copy(server = 43L)
        layout.updateMeta(rowToken, updatedRow, null)
        root.localPositionOfCalls = 0
        assertEquals(350, layout.source(43L))
        assertTrue(root.localPositionOfCalls > 0)

        // remove marks dirty and refreshes once.
        layout.remove(bodyToken)
        root.localPositionOfCalls = 0
        assertEquals(350, layout.source(43L))
        assertTrue(root.localPositionOfCalls > 0)
        root.localPositionOfCalls = 0
        assertEquals(350, layout.source(43L))
        assertEquals(0, root.localPositionOfCalls)

        // Replacing content origin recalculates marks against the new origin immediately.
        val shiftedRoot = FakeLayoutCoordinates(y = 50f, height = 1000)
        layout.contentPlaced(shiftedRoot)
        shiftedRoot.localPositionOfCalls = 0
        assertEquals(300, layout.source(43L))
        assertEquals(0, shiftedRoot.localPositionOfCalls)
    }

    @Test
    fun readingLayoutMarksDirtyWhenNestedSectionShiftsWithinUnmovedMessage() {
        val layout = ChatReadingLayout()
        val root = FakeLayoutCoordinates(y = 0f, height = 1200)
        val rowCoords = FakeLayoutCoordinates(y = 100f, height = 400)
        val bodyCoords = FakeLayoutCoordinates(y = 120f, height = 200)
        val pageCoords = FakeLayoutCoordinates(y = 220f, height = 60)
        layout.contentPlaced(root)

        val rowToken = Any()
        val bodyToken = Any()
        val pageToken = Any()
        val row = ReadingRow("assistant", server = 99L, admission = "adm-99", time = 777L)
        layout.placed(rowToken, row, null, rowCoords)
        layout.placed(bodyToken, row, readingBodyKey(0, "包含分页的长回复"), bodyCoords, parentToken = rowToken)
        layout.placed(pageToken, row, "page:1", pageCoords, parentToken = rowToken)

        assertEquals(220, layout.previewTop(777L))
        root.localPositionOfCalls = 0
        assertEquals(220, layout.previewTop(777L))
        assertEquals(0, root.localPositionOfCalls)

        // Enclosing message stays at y=100, while body:* shifts down by +80px with nested page:1 moving to y=300.
        // Only bodyToken receives placed(); marksDirty must be set so previewTop refreshes page:1 accurately.
        bodyCoords.y = 200f
        pageCoords.y = 300f
        layout.placed(bodyToken, row, readingBodyKey(0, "包含分页的长回复"), bodyCoords, parentToken = rowToken)

        root.localPositionOfCalls = 0
        assertEquals(300, layout.previewTop(777L))
        assertTrue(root.localPositionOfCalls > 0)
        root.localPositionOfCalls = 0
        assertEquals(300, layout.previewTop(777L))
        assertEquals(0, root.localPositionOfCalls)
    }

    @Test
    fun transcriptWindowControllerDistinguishesBlockedByAnchorFromComplete() {
        val rows = (1L..62L).map { ReadingRow(if (it % 2L == 1L) "user" else "assistant", it, null, it * 10L) }
        val keys = transcriptRowKeys(rows)
        val controller = TranscriptWindowController()
        val frame1 = controller.computeWindow(keys, anchorIndex = null)
        controller.commit(frame1, keys)

        assertEquals(
            TranscriptExpandResult.BlockedByAnchor,
            controller.expandStep(keys.size, allowUpwardPrepend = { false }),
        )
        assertFalse(controller.isComplete(keys.size))
        assertEquals(
            TranscriptExpandResult.Expanded,
            controller.expandStep(keys.size, allowUpwardPrepend = { true }),
        )
        while (!controller.isComplete(keys.size)) {
            controller.commit(controller.computeWindow(keys, anchorIndex = null), keys)
            if (!controller.isComplete(keys.size)) {
                assertEquals(TranscriptExpandResult.Expanded, controller.expandStep(keys.size))
            }
        }
        assertEquals(TranscriptExpandResult.Complete, controller.expandStep(keys.size))
    }

    private class FakeLayoutCoordinates(
        var y: Float,
        var height: Int,
        private val width: Int = 360,
    ) : LayoutCoordinates {
        var localPositionOfCalls: Int = 0
        override val size: IntSize get() = IntSize(width, height)
        override val providedAlignmentLines: Set<AlignmentLine> get() = emptySet()
        override val parentLayoutCoordinates: LayoutCoordinates? get() = null
        override val parentCoordinates: LayoutCoordinates? get() = null
        override val isAttached: Boolean get() = true

        override fun windowToLocal(relativeToWindow: Offset): Offset = Offset(relativeToWindow.x, relativeToWindow.y - y)

        override fun localToWindow(relativeToLocal: Offset): Offset = Offset(relativeToLocal.x, relativeToLocal.y + y)

        override fun localToRoot(relativeToLocal: Offset): Offset = Offset(relativeToLocal.x, relativeToLocal.y + y)

        override fun localPositionOf(
            sourceCoordinates: LayoutCoordinates,
            relativeToSource: Offset,
        ): Offset {
            localPositionOfCalls++
            val source = sourceCoordinates as FakeLayoutCoordinates
            return Offset(relativeToSource.x, source.y + relativeToSource.y - y)
        }

        override fun localBoundingBoxOf(
            sourceCoordinates: LayoutCoordinates,
            clipBounds: Boolean,
        ): Rect {
            val top = localPositionOf(sourceCoordinates, Offset.Zero).y
            return Rect(0f, top, sourceCoordinates.size.width.toFloat(), top + sourceCoordinates.size.height)
        }

        override fun get(alignmentLine: AlignmentLine): Int = AlignmentLine.Unspecified
    }
}
