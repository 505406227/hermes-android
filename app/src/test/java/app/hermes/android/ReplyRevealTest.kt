package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyRevealTest {
    @Test
    fun receiptOnlyAnswerDoesNotFlashAndDoesNotRepeatAReadPrefix() {
        val reply = LiveTurn()
        reply.appendText("已经读过")
        reply.advance(4)
        reply.setNativeFinalText("已经读过" + "补回的正文".repeat(20), false)
        reply.finished = true
        assertEquals(4, reply.displayedChars)
        val pace = ReplyPace()
        repeat(13) { reply.advance(pace.step(1L + it * 16_000_000L, reply.backlog)) }
        assertTrue(reply.displayedChars in 5..48)
        repeat(250) { reply.advance(pace.step(208_000_001L + it * 16_000_000L, reply.backlog)) }
        assertEquals(0, reply.backlog)
        assertEquals(104, reply.displayedChars)
    }

    @Test
    fun readingPositionSurvivesWhitespaceChangesAtEveryStep() {
        val draft = "\n\n  结果\r\n👩🏽‍💻 已完成。"
        val saved = "结果\n👩🏽‍💻已完成。\n下一条"
        val turn = LiveTurn().also { it.appendText(draft) }
        val letters = { text: String -> text.filterNot(Char::isWhitespace) }
        do {
            val end = saved.reconciledReplyEnd(draft, turn.displayedChars)
            assertEquals(letters(draft.take(turn.displayedChars)), letters(saved.take(end)))
            if (turn.backlog == 0) break
            turn.advance(1)
        } while (true)
    }

    @Test
    fun correctedHeadingKeepsUnreadBodyAndAnUnseenReplyStillStartsAtZero() {
        val rest = "后面的内容".repeat(40)
        val saved = "结论\n$rest"
        val draft = "**结论**\n$rest"
        assertEquals(0, saved.reconciledReplyEnd(draft, 0))
        assertEquals("结论\n".length, saved.reconciledReplyEnd(draft, draft.length - rest.length))
        assertEquals(0, saved.reconciledReplyEnd("\n\n", 2))
        assertEquals("👩🏽‍💻".length, "👩🏽‍💻收到".reconciledReplyEnd("\n👩", 3))
    }

    @Test
    fun oneBurstKeepsSegmentsInOrderAcrossToolEvents() {
        val turn = LiveTurn()
        turn.appendText("前半段")
        turn.toolStarted("t", "read", "")
        turn.appendText("后半段")
        turn.appendText("。")
        turn.advance(2)
        assertEquals(0, turn.visibleTextLength(2, turn.parts[2] as Part.Text))
        turn.advance(2)
        assertEquals(1, turn.visibleTextLength(2, turn.parts[2] as Part.Text))
        turn.advance(100)
        assertEquals(0, turn.backlog)
    }

    @Test
    fun frameRateAndPausedClocksDoNotChangeTextOrDumpTheWholeMessage() {
        fun step(rate: Int): Int {
            val pace = ReplyPace()
            var rest = 110
            for (n in 0..rate) rest -= pace.step(1 + n * 1_000_000_000L / rate, rest)
            val afterPause = pace.step(300_000_000_000L, rest)
            assertTrue(afterPause in 1 until rest)
            return rest
        }
        assertEquals(step(60).toDouble(), step(120).toDouble(), 1.0)
    }

    @Test
    fun eachStepKeepsEmojiAndAccentsIntact() {
        val turn = LiveTurn()
        turn.appendText("👩🏽‍💻a\u0301🧶好")
        for (prefix in listOf("👩🏽‍💻", "👩🏽‍💻a\u0301", "👩🏽‍💻a\u0301🧶", "👩🏽‍💻a\u0301🧶好")) {
            turn.advance(1)
            assertEquals(prefix, turn.streamedText.take(turn.displayedChars))
        }
    }

    @Test
    fun groupCatchupAdvancesOneSpeakerAtATimeAndNeverDelaysMyNextSend() {
        fun reply(seq: Long) = HostedGroupEvent(
            seq, "reply-$seq", "member", "甲", "内容", false, "topic", emptyList(), memberReply = true,
        )
        val rows = listOf(reply(1), reply(3), reply(4), reply(6))
        assertEquals(null, rows.nextGroupReply(null))
        assertEquals(1, rows.nextGroupReply(1))
        assertEquals(2, rows.nextGroupReply(3))
        assertEquals(3, rows.nextGroupReply(4))
        assertEquals(null, rows.nextGroupReply(6))
        val mine = rows + reply(7).copy(mine = true, memberReply = false)
        assertEquals(null, mine.nextGroupReply(1))
        assertEquals(5, (mine + reply(8)).nextGroupReply(1))
        assertEquals(null, (rows + reply(7).copy(notice = true)).nextGroupReply(1))
    }
}
