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

    @Test
    fun resolveTranscriptAvailableAndStructuredActionsRespectRoomAndManageFlags() {
        assertTrue(resolveTranscriptAvailable(null, showVerifiedHistory = true, showSessionHistory = false) { false })
        assertFalse(resolveTranscriptAvailable(null, showVerifiedHistory = false, showSessionHistory = true) { true })

        val emptyGroup = HostedGroupRoom("alpha", "r1", "Empty", emptyList(), created = true, updatedAt = 1L)
        assertFalse(resolveTranscriptAvailable(emptyGroup, true, true) { true })

        val group =
            HostedGroupRoom("alpha", "r2", "Team", listOf(HostedGroupMember("alpha")), created = true, updatedAt = 1L)
        assertFalse(resolveTranscriptAvailable(group, true, showSessionHistory = false) { true })
        assertFalse(resolveTranscriptAvailable(group, true, showSessionHistory = true) { false })
        assertTrue(resolveTranscriptAvailable(group, false, showSessionHistory = true) { true })

        val groupActions =
            buildConversationActions(
                transcriptAvailable = true,
                editable = true,
                hasBranches = false,
                canInviteGroup = false,
                canViewGroup = true,
                groupManage = HostedGroupManageCapabilities(canRename = true, canStop = true, canDisband = true),
                onTranscriptTool = {},
                onOpenBranches = {},
                onInviteGroup = {},
                onViewGroup = {},
                onReference = {},
                onReview = {},
                onDelegate = {},
            )
        assertTrue(groupActions.any { it.id == ConversationActionId.ViewGroup })
        assertTrue(groupActions.any { it.id == ConversationActionId.DisbandGroup && it.destructive })
        assertFalse(groupActions.any { it.id == ConversationActionId.InviteGroup })
        assertFalse(groupActions.any { it.id == ConversationActionId.Delegate })
        assertFalse(groupActions.any { it.id == ConversationActionId.IndependentReview })

        val privateActions =
            buildConversationActions(
                transcriptAvailable = true,
                editable = true,
                hasBranches = true,
                canInviteGroup = true,
                canViewGroup = false,
                onTranscriptTool = {},
                onOpenBranches = {},
                onInviteGroup = {},
                onViewGroup = {},
                onReference = {},
                onReview = {},
                onDelegate = {},
            )
        assertTrue(privateActions.any { it.id == ConversationActionId.Reference })
        assertTrue(privateActions.any { it.id == ConversationActionId.Branches })
        assertTrue(privateActions.any { it.id == ConversationActionId.Delegate })
        assertTrue(privateActions.any { it.id == ConversationActionId.IndependentReview })
        assertTrue(privateActions.any { it.id == ConversationActionId.InviteGroup })
    }
}
