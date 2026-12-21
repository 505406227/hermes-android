package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingMarkdownTest {
    private fun initial(
        stream: StreamingMarkdown,
        source: String,
    ): List<AssistantRichBlock> {
        val tree = assistantMarkdownParser.parse(source)
        val blocks = assistantRichBlocks(source, tree)
        stream.record(source, tree, blocks)
        return blocks
    }

    @Test
    fun appendedParagraphsMatchCompleteParseAtEveryUtf16Boundary() {
        val stream = StreamingMarkdown()
        val first = "开头 **强调**。\n\n## 段落\n\n中文"
        val rest =
            "与 _倾斜_、`inline`、~~删除~~、👋🏽、e\u0301 和 &amp;。\n下一行。" +
                "\n\n空两行\n\n\n再一段。\n\n  缩进两格\n\n标题\n===\n\n\$x + y\$\n\n尾部。"
        var last = initial(stream, first)
        var hits = 0
        for (n in 1..rest.length) {
            val source = first + rest.take(n)
            val full = assistantRichBlocks(source)
            val actual = stream.append(source)
            if (actual == null) {
                last = initial(stream, source)
                continue
            }
            hits++
            assertSame(last.first(), actual.first())
            assertEquals("append $n", full, actual)
            val tail = actual.last()
            for (visible in maxOf(tail.start, tail.end - 2)..tail.end) {
                assertEquals(full.last().visibleRuns(source, visible), tail.visibleRuns(source, visible))
            }
            last = actual
        }
        assertTrue(hits > rest.length / 2)
    }

    @Test
    fun laterReferencesAndStructuralMarkdownKeepTheSharedParser() {
        val start = "已读。\n\n正在显示。"
        val stream = StreamingMarkdown()
        val suffixes =
            listOf(
                "[链接](https://example.org)",
                "\n\n[目标]: https://example.org",
                "\n\n<html><body>示例</body></html>",
                "\n\n```md\n正文\n```",
                "\n\n~~~text\n正文\n~~~",
                "\n\n> 引用",
                "\n\n- 列表",
                "\n\n1. 第一行",
                "\n\n    代码块",
                "\n\n甲 | 乙\n---|---\n1|2",
                "\r\n换行",
            )
        for (suffix in suffixes) {
            initial(stream, start)
            assertNull(suffix, stream.append(start + suffix))
        }
        val ref = "[前文][目标]\n\n正在显示。"
        initial(stream, ref)
        val complete = ref + "\n\n[目标]: https://example.org"
        assertNull(stream.append(complete))
        assertEquals(
            "https://example.org",
            assistantRichBlocks(complete)
                .first()
                .runs
                .single()
                .style.url,
        )
    }

    @Test
    fun partialRunsMatchTheOriginalCommonMarkPathForEveryCutoff() {
        val samples =
            listOf(
                "中文**加粗**结尾 👋🏾、`inline`、&amp;、~~删除~~、*斜体*。",
                "[引用](https://example.org) ![图](https://example.org/a.png) $1 + 2$",
                "# 标题与 [资料][链接]\n\n[链接]: https://example.org/target",
                "任务\n\n- [x] 做好\n- [ ] 未做",
                "> 引用\n>\n> 第二行",
                "甲 | 乙\n---|---\n1|2",
                "  缩进\n换行\n\n    代码",
                "```kotlin\nfun main() {}\n```",
            )
        for (sample in samples) {
            for (n in 0..sample.length) {
                val fragment = sample.take(n)
                assertEquals("cutoff $n", assistantRichBlocks(fragment).flatMap { it.runs }, visibleProseRuns(fragment))
            }
        }
    }

    @Test
    fun correctionsRewindsAndIncompleteSingleParagraphsCannotReuseAStalePrefix() {
        val stream = StreamingMarkdown()
        val start = "旧稿。\n\n内容"
        for (replacement in listOf("新稿。\n\n内容", "新稿。\n\n内容后续", start, start.dropLast(1), "")) {
            initial(stream, start)
            assertNull(stream.append(replacement))
            assertNull(stream.append(start + "增量"))
        }
        initial(stream, "尚未分段")
        assertNull(stream.append("尚未分段。"))
        initial(stream, start)
        assertNotNull(stream.append(start + "继续"))
    }
}
