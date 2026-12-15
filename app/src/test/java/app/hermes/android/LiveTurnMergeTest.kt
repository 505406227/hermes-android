package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LiveTurn 的纯数据合并：流式 delta 拼段、工具块按 call_id 配对、旁白/审批/错误/注记的顺序。
 * 这些逻辑决定“同一回合里消息怎么合并、插话与工具块排在哪”，不需要 Android 环境。
 */
class LiveTurnMergeTest {
    @Test
    fun consecutiveDeltasMergeIntoOneTextPart() {
        val turn = LiveTurn()
        turn.appendText("你")
        turn.appendText("好")
        turn.appendText("呀")

        assertEquals(1, turn.parts.size)
        assertEquals("你好呀", (turn.parts[0] as Part.Text).text)
        assertEquals("打字机游标指向第一段", 0, turn.displayedPartIndex)
        assertEquals("新段从第一个字开始显示", 0, turn.displayedChars)
        assertEquals(3, turn.targetChars)
        assertEquals(3, turn.backlog)
    }

    @Test
    fun emptyDeltaIsIgnored() {
        val turn = LiveTurn()
        turn.appendText("")
        assertTrue(turn.parts.isEmpty())
        assertEquals(-1, turn.displayedPartIndex)
    }

    @Test
    fun textAfterToolStartsANewPart() {
        val turn = LiveTurn()
        turn.appendText("先说话")
        turn.toolStarted("c1", "bash", "ls")
        turn.appendText("再说话")

        assertEquals(3, turn.parts.size)
        assertTrue(turn.parts[1] is Part.Tool)
        assertEquals("再说话", (turn.parts[2] as Part.Text).text)
        assertEquals(0, turn.displayedPartIndex)
        assertEquals(6, turn.backlog)
        assertEquals(0, turn.visibleTextLength(2, turn.parts[2] as Part.Text))
        turn.advance(4)
        assertEquals(2, turn.displayedPartIndex)
        assertEquals(1, turn.displayedChars)
        assertEquals(2, turn.backlog)
    }

    @Test
    fun toolStartedAppendsRunningBlock() {
        val turn = LiveTurn()
        turn.toolStarted("c1", "bash", "ls -l")

        val tool = turn.parts.single() as Part.Tool
        assertEquals("c1", tool.callId)
        assertEquals("bash", tool.name)
        assertEquals("started", tool.status)
        assertEquals("ls -l", tool.preview)
        assertEquals("", tool.result)
        assertEquals(0L, tool.durationMs)
        assertFalse(tool.failed)
        assertFalse(tool.open)
    }

    @Test
    fun toolCompletedPairsByCallId() {
        val turn = LiveTurn()
        turn.toolStarted("c1", "bash", "ls")
        turn.toolStarted("c2", "read_file", "a.kt")
        turn.toolCompleted("c1", "bash", 1.5, failed = false, result = "file.txt")

        val first = turn.parts[0] as Part.Tool
        assertEquals("completed", first.status)
        assertEquals(1500L, first.durationMs)
        assertEquals("file.txt", first.result)
        assertFalse(first.failed)
        assertEquals("同回合的另一个工具块不能被误配对", "started", (turn.parts[1] as Part.Tool).status)
    }

    @Test
    fun toolCompletedMarksFailure() {
        val turn = LiveTurn()
        turn.toolStarted("c1", "bash", "ls")
        turn.toolCompleted("c1", "bash", 0.25, failed = true, result = "exit 1")

        val tool = turn.parts.single() as Part.Tool
        assertEquals("failed", tool.status)
        assertTrue(tool.failed)
        assertEquals(250L, tool.durationMs)
    }

    @Test
    fun toolCompletedFallsBackToSameNameWhenCallIdMissing() {
        val turn = LiveTurn()
        turn.toolStarted("", "bash", "ls")
        turn.toolCompleted("", "bash", 0.1, failed = false, result = "ok")

        assertEquals("缺少 call_id 时按“同名且仍在运行”配对", 1, turn.parts.size)
        assertEquals("completed", (turn.parts[0] as Part.Tool).status)
    }

    @Test
    fun toolCompletedWithoutMatchAppendsFinishedBlock() {
        val turn = LiveTurn()
        turn.appendText("hi")
        turn.toolCompleted("c9", "bash", 2.0, failed = true, result = "boom")

        assertEquals(2, turn.parts.size)
        val tool = turn.parts[1] as Part.Tool
        assertEquals("c9", tool.callId)
        assertEquals("failed", tool.status)
        assertEquals(2000L, tool.durationMs)
        assertEquals("", tool.preview)
    }

    @Test
    fun toolCompletedNegativeDurationClampsToZero() {
        val turn = LiveTurn()
        turn.toolStarted("c1", "bash", "")
        turn.toolCompleted("c1", "bash", -3.0, failed = false, result = "")
        assertEquals(0L, (turn.parts.single() as Part.Tool).durationMs)
    }

    @Test
    fun interimIsKeptInArrivalOrderUnlessAlreadyStreamed() {
        val turn = LiveTurn()
        turn.appendText("正文")
        turn.addInterim("旁白一", alreadyStreamed = false)
        turn.addInterim("旁白二", alreadyStreamed = true)
        turn.addInterim("   ", alreadyStreamed = false)

        assertEquals(2, turn.parts.size)
        assertTrue(turn.parts[0] is Part.Text)
        assertEquals("旁白一", (turn.parts[1] as Part.Interim).text)
    }

    @Test
    fun approvalIsDeduplicatedByRequestIdAndResolvedInPlace() {
        val turn = LiveTurn()
        val info = ApprovalInfo("req1", "rm -rf /", "危险", listOf("once", "deny"))
        turn.addApproval(info)
        turn.addApproval(info)
        turn.addApproval(ApprovalInfo("req2", "ls", "看看", listOf("once")))

        assertEquals(2, turn.parts.size)
        assertNull((turn.parts[0] as Part.Approval).resolved)

        turn.resolveApproval("req1", "deny")
        assertEquals("deny", (turn.parts[0] as Part.Approval).resolved)
        assertNull("别的审批不能被一起改成已处理", (turn.parts[1] as Part.Approval).resolved)
    }

    @Test
    fun consecutiveErrorsCollapseIntoSingleBlock() {
        val turn = LiveTurn()
        turn.addError("连不上服务器", retryable = true)
        turn.addError("还是连不上", retryable = true)
        turn.addError("   ")

        assertEquals(1, turn.parts.size)
        val error = turn.parts.single() as Part.Error
        assertEquals("还是连不上", error.text)
        assertTrue(error.retryable)
    }

    @Test
    fun errorAfterTextIsAppendedNotMerged() {
        val turn = LiveTurn()
        turn.appendText("回答")
        turn.addError("断了")
        assertEquals(2, turn.parts.size)
        assertTrue(turn.parts[0] is Part.Text)
        assertTrue(turn.parts[1] is Part.Error)
    }

    @Test
    fun noteIsAppendedAtTheEndToMarkInterjection() {
        val turn = LiveTurn()
        turn.appendText("正文")
        turn.addNote("插话")

        assertEquals(2, turn.parts.size)
        assertEquals("插话", (turn.parts.last() as Part.Note).text)
        assertEquals("注记不参与回传", "正文", turn.parts.filterIsInstance<Part.Text>().joinToString("") { it.text })
    }

    @Test
    fun snapToEndPointsAtLastTextPart() {
        val turn = LiveTurn()
        turn.appendText("第一段")
        turn.toolStarted("c1", "bash", "")
        turn.appendText("第二段")

        turn.snapToEnd()
        assertEquals(2, turn.displayedPartIndex)
        assertEquals(3, turn.displayedChars)
        assertEquals(0, turn.backlog)
    }
}
