package app.hermes.android

import org.junit.Assert.*
import org.junit.Test

class WorkgroupReplyRecoveryTest {
    private val proposal = """~~~mo-workroom
{"project":"样例项目","stage":"requirements","brief":"确认交付范围"}
~~~"""
    private fun reply(text: String) = ChatMsg("assistant", listOf(Part.Text(text)), serverId = 9L)

    @Test fun onlyACompletedFinalProposalCanReplaceItsOriginalFence() {
        val original = reply("可供讨论的建议。\n\n$proposal")
        val action = requireNotNull(original.workgroupMessageAction())
        assertEquals(WorkgroupStage.REQUIREMENTS, action.proposal.stage)
        assertEquals("可供讨论的建议。", action.displayed.plainText)
        assertEquals(action.displayed.plainText, action.readableBody)
        assertTrue(original.plainText.endsWith(proposal))
        assertNull(original.copy(role = "user").workgroupMessageAction())
        assertNull(original.copy(completedReply = false).workgroupMessageAction())
        assertNull(original.copy(parts = original.parts + Part.Error("failed")).workgroupMessageAction())
    }

    @Test fun proposalWithoutAnIntroductionStillHasTextForCopyAndSpeech() {
        val action = requireNotNull(reply(proposal).workgroupMessageAction())
        assertEquals("样例项目\n确认交付范围", action.readableBody)
    }

    @Test fun examplesBrokenOrDuplicateProposalsStayReadable() {
        for (raw in listOf(
            proposal.removeSuffix("~~~"),
            "$proposal\n\n仍在说明",
            "$proposal\n\n$proposal",
            "~~~~markdown\n$proposal\n~~~~",
            proposal.replace("requirements", "unsupported-stage"),
            proposal.replace("确认交付范围", ""),
        )) {
            val message = reply(raw)
            assertNull(message.workgroupMessageAction())
            assertEquals(raw, message.replyBodyForActions())
        }
    }
}
