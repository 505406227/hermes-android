package app.hermes.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirstQuestionPlacementStateTest {
    private fun context(
        questionAuth: Int = 7,
        currentAuth: Int = 7,
        hasDashboardAccount: Boolean = true,
        dashboardAccountCurrent: Boolean = true,
        logged: Boolean = true,
        restored: Boolean = true,
        queueRestoreReady: Boolean = true,
        directoryVerified: Boolean = true,
        singleSiteWorkspace: Boolean = true,
        canChatProfile: Boolean = true,
        canEditTarget: Boolean = true,
        isCurrentComposer: Boolean = true,
        isCurrentSession: Boolean = true,
        hasComposerDraft: Boolean = false,
        hasLiveTurn: Boolean = false,
        hasNativePending: Boolean = false,
        stale: Boolean = false,
        placeholderSid: Boolean = false,
        hasHostedRoomKey: Boolean = false,
        draftHasGroupRoom: Boolean = false,
        hasSessionId: Boolean = false,
        externalChannel: Boolean = false,
    ) = FirstQuestionPlacementContext(
        questionAuth = questionAuth,
        currentAuth = currentAuth,
        hasDashboardAccount = hasDashboardAccount,
        dashboardAccountCurrent = dashboardAccountCurrent,
        logged = logged,
        restored = restored,
        queueRestoreReady = queueRestoreReady,
        directoryVerified = directoryVerified,
        singleSiteWorkspace = singleSiteWorkspace,
        canChatProfile = canChatProfile,
        canEditTarget = canEditTarget,
        isCurrentComposer = isCurrentComposer,
        isCurrentSession = isCurrentSession,
        hasComposerDraft = hasComposerDraft,
        hasLiveTurn = hasLiveTurn,
        hasNativePending = hasNativePending,
        stale = stale,
        placeholderSid = placeholderSid,
        hasHostedRoomKey = hasHostedRoomKey,
        draftHasGroupRoom = draftHasGroupRoom,
        hasSessionId = hasSessionId,
        externalChannel = externalChannel,
    )

    @Test
    fun directPlacementRequiresEveryAuthDraftRoomAndSingleSiteGuard() {
        assertTrue(context().canPlaceDirectly)
        assertFalse(context(questionAuth = 6, currentAuth = 7).canPlaceDirectly)
        assertFalse(context(hasDashboardAccount = false).canPlaceDirectly)
        assertFalse(context(dashboardAccountCurrent = false).canPlaceDirectly)
        assertFalse(context(logged = false).canPlaceDirectly)
        assertFalse(context(restored = false).canPlaceDirectly)
        assertFalse(context(queueRestoreReady = false).canPlaceDirectly)
        assertFalse(context(directoryVerified = false).canPlaceDirectly)
        assertFalse(context(singleSiteWorkspace = false).canPlaceDirectly)
        assertFalse(context(canChatProfile = false).canPlaceDirectly)
        assertFalse(context(canEditTarget = false).canPlaceDirectly)
        assertFalse(context(isCurrentComposer = false).canPlaceDirectly)
        assertFalse(context(isCurrentSession = false).canPlaceDirectly)
        assertFalse(context(hasComposerDraft = true).canPlaceDirectly)
        assertFalse(context(hasLiveTurn = true).canPlaceDirectly)
        assertFalse(context(hasNativePending = true).canPlaceDirectly)
        assertFalse(context(stale = true).canPlaceDirectly)
        assertFalse(context(placeholderSid = true).canPlaceDirectly)
        assertFalse(context(hasHostedRoomKey = true).canPlaceDirectly)
        assertFalse(context(draftHasGroupRoom = true).canPlaceDirectly)
        assertFalse(context(hasSessionId = true).canPlaceDirectly)
        assertFalse(context(externalChannel = true).canPlaceDirectly)
    }

    @Test
    fun inlinePickerAndPostponeTransitionsRespectGroupRoomAndAuth() {
        val question = SharedContentBatch("setup-question:1", emptyList(), "总结一下")
        val state = FirstQuestionPlacementState(question, questionAuth = 7)

        assertTrue(state.matchesAuth(7))
        assertFalse(state.matchesAuth(8))
        assertNull(state.chooseQuestion)

        val visiblePrivate =
            state.isVisible(
                restored = true,
                queueRestoreReady = true,
                onChatPage = true,
                workspaceOpen = false,
                inGroupRoom = false,
            )
        assertTrue(visiblePrivate)
        assertFalse(
            state.isVisible(
                restored = true,
                queueRestoreReady = true,
                onChatPage = true,
                workspaceOpen = false,
                inGroupRoom = true,
            ),
        )

        val direct = state.isDirect(visiblePrivate, context().canPlaceDirectly)
        assertTrue(direct)
        assertTrue(state.isInline(visiblePrivate, direct))
        assertFalse(
            state.showPicker(
                inline = true,
                restored = true,
                onChatPage = true,
                workspaceOpen = false,
                directoryVerified = true,
            ),
        )

        state.requestChoose()
        assertTrue(state.chooseQuestion == true)
        assertFalse(state.isInline(visiblePrivate, direct))
        assertTrue(
            state.showPicker(
                inline = false,
                restored = true,
                onChatPage = true,
                workspaceOpen = false,
                directoryVerified = false,
            ),
        )

        state.postpone()
        assertTrue(state.chooseQuestion == false)
        assertTrue(state.isInline(visiblePrivate, direct = false))
        assertFalse(
            state.showPicker(
                inline = false,
                restored = true,
                onChatPage = true,
                workspaceOpen = false,
                directoryVerified = true,
            ),
        )

        val empty = FirstQuestionPlacementState(null, questionAuth = 7)
        empty.requestChoose()
        assertNull(empty.chooseQuestion)
        assertFalse(
            empty.isVisible(
                restored = true,
                queueRestoreReady = true,
                onChatPage = true,
                workspaceOpen = false,
                inGroupRoom = false,
            ),
        )
    }

    @Test
    fun placementUiDelegatesCanPlaceAccountLabelAndPickerFlag() {
        val question = SharedContentBatch("setup-question:2", emptyList(), "整理今日重点")
        val host = FirstQuestionPlacementState(question, questionAuth = 9)
        val session = SessionState("s-1").apply { botProfile = "alpha" }
        var pickerShown = false
        var placeAllowed = true
        val ui =
            FirstQuestionPlacementUi(
                host = host,
                shareLocale = HermesLocale.ZH_CN,
                visible = true,
                direct = true,
                inline = true,
                canPlaceAction = { it === session && placeAllowed },
                accountLabelAction = { "alpha-account" },
                showPickerAction = { pickerShown },
            )

        assertTrue(ui.visible)
        assertTrue(ui.direct)
        assertTrue(ui.inline)
        assertTrue(ui.canPlace(session))
        placeAllowed = false
        assertFalse(ui.canPlace(session))
        assertFalse(ui.showPicker())
        pickerShown = true
        assertTrue(ui.showPicker())
        assertTrue(ui.shareAccountLabel() == "alpha-account")
    }
}
