package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptToolControllerTest {
    private fun session(
        key: String = "s1",
        profile: String = "alpha",
        historyId: String = "h1",
        roomKey: String? = null,
    ) = SessionState(key).apply {
        botProfile = profile
        sessionId = historyId
        hostedRoomKey = roomKey
    }

    @Test
    fun openChecksActiveTargetAndPreventsReplacingAnOpenRequest() {
        val original = session()
        var current = original
        var readable = true
        val target = ConversationTranscriptTarget(original, null) { readable }
        val controller =
            TranscriptToolController(
                target = target,
                currentSession = { current },
                canRead = { readable },
                isAvailable = true,
            )

        assertTrue(controller.canOpen())
        assertTrue(controller.open(TranscriptTool.Search, initialQuery = "周报"))
        assertTrue(controller.isOpen)
        assertFalse(controller.isShareActive)
        assertEquals(TranscriptTool.Search, controller.request?.tool)
        assertEquals("周报", controller.request?.initialQuery)

        assertFalse(controller.open(TranscriptTool.Share))
        assertEquals(TranscriptTool.Search, controller.request?.tool)

        controller.close()
        controller.close()
        assertFalse(controller.isOpen)
        assertNull(controller.request)

        readable = false
        assertFalse(controller.canOpen())
        assertFalse(controller.open(TranscriptTool.Search))
        assertFalse(controller.openShare(null))
        assertFalse(controller.openSearchQuery("周报"))

        readable = true
        current = session("s2", historyId = "h2")
        assertFalse(controller.open(TranscriptTool.Search))
    }

    @Test
    fun groupReadRevocationAndUnavailableTargetRejectOpenAndShare() {
        val group = session("g1", roomKey = "group:alpha:r1")
        var groupReadable = true
        val target = ConversationTranscriptTarget(group, group.hostedRoomKey) { groupReadable }
        val controller =
            TranscriptToolController(
                target = target,
                currentSession = { group },
                canRead = { groupReadable },
                isAvailable = true,
            )

        assertTrue(controller.openShare(null))
        assertTrue(controller.isShareActive)
        controller.close()

        groupReadable = false
        assertFalse(controller.open(TranscriptTool.Search))
        assertFalse(controller.openShare(null))
        assertFalse(controller.openSearchQuery("会议"))

        val unavailable =
            TranscriptToolController(
                target = null,
                currentSession = { group },
                canRead = { true },
                isAvailable = false,
            )
        assertFalse(unavailable.canOpen())
        assertFalse(unavailable.open(TranscriptTool.Search))
        assertFalse(unavailable.openShare(null))
        assertFalse(unavailable.openSearchQuery("会议"))
    }
}
