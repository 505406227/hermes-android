package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RootGroupAndWorkgroupHostTest {
    @Before
    fun setUpMainDispatcher() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDownMainDispatcher() {
        Dispatchers.resetMain()
    }

    private fun taskLocation(
        profile: String = "bot-a",
        submission: String = "sub-1",
    ): TaskLocation =
        TaskLocation(
            owner =
                TaskOwner(
                    server = "https://example.invalid",
                    account = "acct-1",
                    login = 1,
                    authentication = 1L,
                    profile = profile,
                    grant = 1L,
                    profileEpoch = 1L to 1L,
                ),
            sessionKey = "editor-1",
            sessionId = "sid-1",
            historySessionId = "sid-1",
            accessRevision = 1L,
            sessionEpoch = 1L,
            startedAt = null,
            admission = null,
            generation = null,
            replayEpoch = null,
            submission = submission,
            session = SessionState("editor-1"),
            turn = null,
            stream = null,
            connection = null,
            subscription = null,
        )

    private fun room(
        profile: String = "bot-a",
        id: String = "room-1",
        name: String = "Draft",
        members: List<HostedGroupMember> = listOf(HostedGroupMember(profile = profile)),
        created: Boolean = false,
        updatedAt: Long = 10L,
    ): HostedGroupRoom =
        HostedGroupRoom(
            profile = profile,
            id = id,
            name = name,
            members = members,
            created = created,
            updatedAt = updatedAt,
        )

    private fun proposal(
        project: String = "Alpha",
        stage: WorkgroupStage = WorkgroupStage.DESIGN,
    ): WorkgroupProposal =
        WorkgroupProposal(
            project = project,
            stage = stage,
            brief = "Brief",
        )

    private fun detachedMatch(
        botProfile: String? = "bot-a",
        qualifiedKey: String = profileSessionKey("bot-a", "sid-1"),
        epoch: Long = 3L,
        canStillList: () -> Boolean = { true },
    ): DetachedSearchMatch =
        DetachedSearchMatch(
            botProfile = botProfile,
            message = ChatMsg(role = "assistant", parts = listOf(Part.Text("match"))),
            qualifiedSessionKey = qualifiedKey,
            invalidationEpoch = epoch,
            canStillList = canStillList,
        )

    @Test
    fun stateOpenCloseTransitionsAndOverlayFlagsTrackAllNineVars() {
        val state = GroupAndWorkgroupState()
        val origin = WorkgroupOrigin(key = "manual:1", host = "bot-a")
        val plan = proposal()
        val review = taskLocation(submission = "review-1")
        val delegate = taskLocation(submission = "delegate-1")

        assertFalse(state.hasBackBlockingSheet)
        assertFalse(state.hasPendingOverlay)

        val invite = state.meeting.open(origin, boundSlot = "slot-1", plan = plan)
        state.sheets.openInvite()
        assertSame(invite, state.activeInvite)
        assertSame(origin, state.meetingOrigin)
        assertSame(plan, state.meetingPlan)
        assertEquals("slot-1", invite.inviteKey)
        assertTrue(state.inviteGroup)
        assertTrue(state.hasBackBlockingSheet)
        assertTrue(state.hasPendingOverlay)

        val updatedPlan = proposal(project = "Beta", stage = WorkgroupStage.DEVELOPMENT)
        assertTrue(state.meeting.updatePlan(invite, updatedPlan))
        assertSame(updatedPlan, state.meetingPlan)

        assertTrue(state.dismissInvite(invite))
        assertFalse(state.inviteGroup)
        assertNull(state.activeInvite)
        assertNull(state.meetingOrigin)
        assertNull(state.meetingPlan)
        assertFalse(state.hasBackBlockingSheet)
        assertFalse(state.hasPendingOverlay)

        state.openIndependentReview(review)
        state.openDelegateDraft(delegate)
        assertSame(review, state.independentReview)
        assertSame(delegate, state.delegateDraft)
        assertFalse(state.hasBackBlockingSheet)
        assertTrue(state.hasPendingOverlay)

        state.dismissIndependentReview()
        assertNull(state.independentReview)
        assertTrue(state.hasPendingOverlay)

        state.dismissDelegateDraft()
        assertNull(state.delegateDraft)
        assertFalse(state.hasPendingOverlay)

        state.openMembers()
        state.openGroupManage()
        state.openGroupMembersSheet()
        state.openGroupContextSheet()
        assertTrue(state.showMembers)
        assertTrue(state.showGroupManage)
        assertTrue(state.showGroupMembersSheet)
        assertTrue(state.showGroupContextSheet)
        assertTrue(state.hasBackBlockingSheet)
        assertTrue(state.hasPendingOverlay)

        state.closeMembers()
        state.closeGroupManage()
        assertFalse(state.hasBackBlockingSheet)
        assertTrue(state.hasPendingOverlay)

        state.closeGroupMembersSheet()
        assertTrue(state.hasPendingOverlay)

        state.closeGroupContextSheet()
        assertFalse(state.hasPendingOverlay)
    }

    @Test
    fun staleInviteCannotUpdatePrepareOrDismissNewerInviteAndKeepsOriginalBoundKey() {
        val state = GroupAndWorkgroupState()
        val manualOrigin = WorkgroupOrigin(key = "manual:slot-a", host = "bot-a")
        val planA = proposal(project = "Project A")
        val planB = proposal(project = "Project B")

        val inviteA = state.meeting.open(manualOrigin, boundSlot = "slot-a", plan = planA)
        state.sheets.openInvite()
        assertEquals("slot-a", inviteA.boundSlot)
        assertEquals("slot-a", inviteA.inviteKey)

        // Switching the active slot externally must never alter the already-opened invite key.
        val editingRoom = room(id = "existing-9")
        val editingOrigin = manualOrigin.copy(editing = editingRoom)
        assertEquals(editingRoom.key, resolveWorkgroupInviteKey(editingOrigin, boundSlot = "slot-b"))
        assertEquals("meeting-source:inbox:9", resolveWorkgroupInviteKey(WorkgroupOrigin("inbox:9", "bot-a"), "slot-b"))
        assertEquals("slot-a", inviteA.inviteKey)

        // Close A and reopen with identical values: reference-scoped identity still isolates A from B.
        assertTrue(state.dismissInvite(inviteA))
        val inviteB = state.meeting.open(manualOrigin, boundSlot = "slot-a", plan = planB)
        state.sheets.openInvite()
        assertNotSame(inviteA, inviteB)
        assertEquals("slot-a", inviteB.inviteKey)

        val saved = mutableListOf<Pair<String, WorkgroupProposal?>>()
        var prepareCalls = 0

        assertFalse(updateMeetingPlanIfCurrent(state.meeting, inviteA, planA) { k, p -> saved += k to p })
        assertFalse(runIfInviteCurrent(state.meeting, inviteA) { prepareCalls++ })
        assertFalse(state.dismissInvite(inviteA))

        assertTrue(saved.isEmpty())
        assertEquals(0, prepareCalls)
        assertTrue(state.inviteGroup)
        assertSame(inviteB, state.activeInvite)
        assertSame(planB, state.meetingPlan)

        val planBUpdated = proposal(project = "Project B2", stage = WorkgroupStage.VALIDATION)
        assertTrue(updateMeetingPlanIfCurrent(state.meeting, inviteB, planBUpdated) { k, p -> saved += k to p })
        assertTrue(runIfInviteCurrent(state.meeting, inviteB) { prepareCalls++ })
        assertEquals(listOf(manualOrigin.key to planBUpdated), saved)
        assertEquals(1, prepareCalls)
        assertSame(planBUpdated, state.meetingPlan)

        assertTrue(state.dismissInvite(inviteB))
        assertFalse(state.inviteGroup)
        assertNull(state.activeInvite)
        assertNull(state.meetingPlan)
    }

    @Test
    fun syncRoomStateAndSyncRoomAccessEnforceVisibilityAndRevocation() {
        val state = GroupAndWorkgroupState()
        state.openMembers()
        state.openGroupManage()
        state.openGroupMembersSheet()
        state.openGroupContextSheet()

        state.requestGroupManage("group:room-a", "host", authGeneration = 0, canRead = { true })
        state.syncRoomState(
            currentRoomKey = "group:room-b",
            activeSessionRoomKey = "group:room-b",
            authGeneration = 0,
            canDisplayProfile = { true },
            canReadCurrentRoom = true,
        )
        assertFalse(state.showGroupManage)
        assertNull(state.sheets.pendingManageRequest)
        assertFalse(state.showGroupMembersSheet)
        assertFalse(state.showGroupContextSheet)
        assertTrue(state.showMembers)

        state.requestGroupManage("group:room-b", "host", authGeneration = 0, canRead = { true })
        state.syncRoomState(
            currentRoomKey = "group:room-b",
            activeSessionRoomKey = "group:room-b",
            authGeneration = 0,
            canDisplayProfile = { true },
            canReadCurrentRoom = true,
        )
        assertTrue(state.showGroupManage)
        assertNull(state.sheets.pendingManageRequest)

        var revokedCount = 0
        state.openGroupMembersSheet()
        state.openGroupContextSheet()
        state.sheets.syncRoomAccess(
            canReadCurrentRoom = true,
            groupContextLoaded = false,
            onApprovalRevoked = { revokedCount++ },
        )
        assertTrue(state.showMembers)
        assertTrue(state.showGroupMembersSheet)
        assertFalse(state.showGroupContextSheet)
        assertTrue(state.showGroupManage)
        assertEquals(0, revokedCount)

        state.openGroupContextSheet()
        state.requestGroupManage("group:room-b", "host", authGeneration = 0, canRead = { true })
        state.sheets.syncRoomAccess(
            canReadCurrentRoom = false,
            groupContextLoaded = true,
            onApprovalRevoked = { revokedCount++ },
        )
        assertFalse(state.showMembers)
        assertFalse(state.showGroupManage)
        assertNull(state.sheets.pendingManageRequest)
        assertFalse(state.showGroupMembersSheet)
        assertFalse(state.showGroupContextSheet)
        assertEquals(1, revokedCount)

        // Re-granting read access must NOT resurrect the closed dialog or pending request.
        state.sheets.syncRoomAccess(
            canReadCurrentRoom = true,
            groupContextLoaded = true,
            onApprovalRevoked = { revokedCount++ },
        )
        state.syncRoomState(
            currentRoomKey = "group:room-b",
            activeSessionRoomKey = "group:room-b",
            authGeneration = 0,
            canDisplayProfile = { true },
            canReadCurrentRoom = true,
        )
        assertFalse(state.showGroupManage)
        assertNull(state.sheets.pendingManageRequest)
    }

    @Test
    fun sameGroupManageRequestReopensOnceAndNeverReopensAfterDismiss() {
        val state = GroupAndWorkgroupState()
        val firstRequest =
            state.requestGroupManage("group:room-a", "host", authGeneration = 0, canRead = { true })
        state.syncRoomState(
            currentRoomKey = "group:room-a",
            activeSessionRoomKey = "group:room-a",
            authGeneration = 0,
            canDisplayProfile = { true },
            canReadCurrentRoom = true,
        )
        assertTrue(state.showGroupManage)
        assertNull(state.sheets.pendingManageRequest)

        state.closeGroupManage()
        state.syncRoomState(
            currentRoomKey = "group:room-a",
            activeSessionRoomKey = "group:room-a",
            authGeneration = 0,
            canDisplayProfile = { true },
            canReadCurrentRoom = true,
        )
        assertFalse(state.showGroupManage)

        // Returning from Messages and long-pressing the same room A creates a new request identity.
        val secondRequest =
            state.requestGroupManage("group:room-a", "host", authGeneration = 0, canRead = { true })
        assertNotSame(firstRequest, secondRequest)
        state.syncRoomState(
            currentRoomKey = "group:room-a",
            activeSessionRoomKey = "group:room-a",
            authGeneration = 0,
            canDisplayProfile = { true },
            canReadCurrentRoom = true,
        )
        assertTrue(state.showGroupManage)
        assertNull(state.sheets.pendingManageRequest)

        state.closeGroupManage()
        state.syncRoomState(
            currentRoomKey = "group:room-a",
            activeSessionRoomKey = "group:room-a",
            authGeneration = 0,
            canDisplayProfile = { true },
            canReadCurrentRoom = true,
        )
        assertFalse(state.showGroupManage)
    }

    @Test
    fun crossRoomManageRequestWaitsOneTransientFrameAndDiscardsOnSwitchOrAuthRevoke() {
        val state = GroupAndWorkgroupState()
        state.syncRoomState(
            currentRoomKey = "group:room-a",
            activeSessionRoomKey = "group:room-a",
            authGeneration = 0,
            canDisplayProfile = { true },
            canReadCurrentRoom = true,
        )

        val requestB =
            state.requestGroupManage("group:room-b", "host", authGeneration = 0, canRead = { true })
        // Transient frame: activeSession already switched to B while currentRoom is still A.
        state.syncRoomState(
            currentRoomKey = "group:room-a",
            activeSessionRoomKey = "group:room-b",
            authGeneration = 0,
            canDisplayProfile = { true },
            canReadCurrentRoom = true,
        )
        assertFalse(state.showGroupManage)
        assertSame(requestB, state.sheets.pendingManageRequest)

        // Next frame: currentRoom catches up to B and consumes the request once.
        state.syncRoomState(
            currentRoomKey = "group:room-b",
            activeSessionRoomKey = "group:room-b",
            authGeneration = 0,
            canDisplayProfile = { true },
            canReadCurrentRoom = true,
        )
        assertTrue(state.showGroupManage)
        assertNull(state.sheets.pendingManageRequest)

        // Failed open / switch to C discards pending request for A with zero resurrection on return.
        state.requestGroupManage("group:room-a", "host", authGeneration = 0, canRead = { true })
        state.syncRoomState(
            currentRoomKey = "group:room-b",
            activeSessionRoomKey = "group:room-c",
            authGeneration = 0,
            canDisplayProfile = { true },
            canReadCurrentRoom = true,
        )
        assertFalse(state.showGroupManage)
        assertNull(state.sheets.pendingManageRequest)

        state.syncRoomState(
            currentRoomKey = "group:room-a",
            activeSessionRoomKey = "group:room-a",
            authGeneration = 0,
            canDisplayProfile = { true },
            canReadCurrentRoom = true,
        )
        assertFalse(state.showGroupManage)

        // Revoked read permission or authGeneration mismatch discards pending request permanently.
        var readable = true
        state.requestGroupManage("group:room-a", "host", authGeneration = 0, canRead = { readable })
        readable = false
        state.syncRoomState(
            currentRoomKey = "group:room-a",
            activeSessionRoomKey = "group:room-a",
            authGeneration = 0,
            canDisplayProfile = { true },
            canReadCurrentRoom = true,
        )
        assertFalse(state.showGroupManage)
        assertNull(state.sheets.pendingManageRequest)

        readable = true
        state.syncRoomState(
            currentRoomKey = "group:room-a",
            activeSessionRoomKey = "group:room-a",
            authGeneration = 0,
            canDisplayProfile = { true },
            canReadCurrentRoom = true,
        )
        assertFalse(state.showGroupManage)

        state.requestGroupManage("group:room-a", "host", authGeneration = 0, canRead = { true })
        state.syncRoomState(
            currentRoomKey = "group:room-a",
            activeSessionRoomKey = "group:room-a",
            authGeneration = 1,
            canDisplayProfile = { true },
            canReadCurrentRoom = true,
        )
        assertFalse(state.showGroupManage)
        assertNull(state.sheets.pendingManageRequest)

        // With pendingManageRequest == null and same room key, losing read access (logout / empty members)
        // must immediately clear showGroupManage so it never resurrects when access returns.
        state.openGroupManage()
        assertTrue(state.showGroupManage)
        state.syncRoomState(
            currentRoomKey = "group:room-a",
            activeSessionRoomKey = "group:room-a",
            authGeneration = 1,
            canDisplayProfile = { true },
            canReadCurrentRoom = false,
        )
        assertFalse(state.showGroupManage)
        state.syncRoomState(
            currentRoomKey = "group:room-a",
            activeSessionRoomKey = "group:room-a",
            authGeneration = 1,
            canDisplayProfile = { true },
            canReadCurrentRoom = true,
        )
        assertFalse(state.showGroupManage)
    }

    @Test
    fun scopeAdvancePreservesIndependentResetSemanticsForProfilesTaskAccessAndAuthGeneration() {
        val profilesA = Any()
        val profilesB = Any()
        val accessA = Any()
        val accessB = Any()
        val keys1 = GroupAndWorkgroupScopeKeys(profilesA, accessA, authGeneration = 1)
        val initial = advanceGroupAndWorkgroupState(previous = null, previousKeys = null, nextKeys = keys1)

        val origin = WorkgroupOrigin(key = "inbox:1", host = "bot-a")
        val plan = proposal()
        val review = taskLocation(submission = "rev-1")
        val delegate = taskLocation(submission = "del-1")
        initial.meeting.open(origin, boundSlot = null, plan = plan)
        initial.openIndependentReview(review)
        initial.openDelegateDraft(delegate)
        initial.sheets.openInvite()
        initial.openMembers()
        initial.openGroupManage()
        initial.openGroupMembersSheet()
        initial.openGroupContextSheet()

        assertSame(
            initial,
            advanceGroupAndWorkgroupState(previous = initial, previousKeys = keys1, nextKeys = keys1),
        )

        val keysAuthChanged = GroupAndWorkgroupScopeKeys(profilesA, accessA, authGeneration = 2)
        val afterAuthChange =
            advanceGroupAndWorkgroupState(
                previous = initial,
                previousKeys = keys1,
                nextKeys = keysAuthChanged,
            )
        assertNotSame(initial, afterAuthChange)
        assertEquals(2, afterAuthChange.sheets.authGeneration)
        assertSame(origin, afterAuthChange.meetingOrigin)
        assertSame(plan, afterAuthChange.meetingPlan)
        assertSame(review, afterAuthChange.independentReview)
        assertSame(delegate, afterAuthChange.delegateDraft)
        assertFalse(afterAuthChange.inviteGroup)
        assertFalse(afterAuthChange.showMembers)
        assertFalse(afterAuthChange.showGroupManage)
        assertFalse(afterAuthChange.showGroupMembersSheet)
        assertFalse(afterAuthChange.showGroupContextSheet)

        afterAuthChange.openMembers()
        val keysAccessChanged = GroupAndWorkgroupScopeKeys(profilesA, accessB, authGeneration = 2)
        val afterAccessChange =
            advanceGroupAndWorkgroupState(
                previous = afterAuthChange,
                previousKeys = keysAuthChanged,
                nextKeys = keysAccessChanged,
            )
        assertSame(origin, afterAccessChange.meetingOrigin)
        assertNull(afterAccessChange.independentReview)
        assertNull(afterAccessChange.delegateDraft)
        assertTrue(afterAccessChange.showMembers)

        afterAccessChange.openIndependentReview(review)
        val keysProfilesChanged = GroupAndWorkgroupScopeKeys(profilesB, accessB, authGeneration = 2)
        val afterProfilesChange =
            advanceGroupAndWorkgroupState(
                previous = afterAccessChange,
                previousKeys = keysAccessChanged,
                nextKeys = keysProfilesChanged,
            )
        assertNull(afterProfilesChange.activeInvite)
        assertNull(afterProfilesChange.meetingOrigin)
        assertNull(afterProfilesChange.meetingPlan)
        assertSame(review, afterProfilesChange.independentReview)
        assertTrue(afterProfilesChange.showMembers)
    }

    @Test
    fun collaborationGuardsRejectEveryDisallowedCondition() {
        assertTrue(
            canUseCollaborationTarget(
                minimal = false,
                isCurrentSession = true,
                matchesTaskAccess = true,
                canEdit = true,
                stale = false,
                hostedRoomKey = null,
                hasBoundRoom = false,
            ),
        )
        assertFalse(canUseCollaborationTarget(true, true, true, true, false, null, false))
        assertFalse(canUseCollaborationTarget(false, false, true, true, false, null, false))
        assertFalse(canUseCollaborationTarget(false, true, false, true, false, null, false))
        assertFalse(canUseCollaborationTarget(false, true, true, false, false, null, false))
        assertFalse(canUseCollaborationTarget(false, true, true, true, true, null, false))
        assertFalse(canUseCollaborationTarget(false, true, true, true, false, "group:1", false))
        assertFalse(canUseCollaborationTarget(false, true, true, true, false, null, true))

        assertTrue(
            canAppendCollaborationText(
                allowed = true,
                replacementWriting = false,
                workflowWriting = false,
                hasSideImageDispatch = false,
                keptSteeringDraft = false,
            ),
        )
        assertFalse(canAppendCollaborationText(false, false, false, false, false))
        assertFalse(canAppendCollaborationText(true, true, false, false, false))
        assertFalse(canAppendCollaborationText(true, false, true, false, false))
        assertFalse(canAppendCollaborationText(true, false, false, true, false))
        assertFalse(canAppendCollaborationText(true, false, false, false, true))
    }

    @Test
    fun clearGroupReadingAnchorGuardMatchesExactSendConditions() {
        val anchor = 12L to 40
        assertTrue(shouldClearGroupReadingAnchor(true, true, false, anchor, anchor))
        assertFalse(shouldClearGroupReadingAnchor(false, true, false, anchor, anchor))
        assertFalse(shouldClearGroupReadingAnchor(true, false, false, anchor, anchor))
        assertFalse(shouldClearGroupReadingAnchor(true, true, true, anchor, anchor))
        assertFalse(shouldClearGroupReadingAnchor(true, true, false, 13L to 0, anchor))
    }

    @Test
    fun meetingGuardsPreventInaccessibleRoomsAndDuplicateGroupCreation() {
        val validRoom = room(profile = "bot-a", id = "cand-1")
        assertTrue(canAccessLinkedMeetingRoom(validRoom) { it == "bot-a" })
        assertFalse(canAccessLinkedMeetingRoom(null) { true })
        assertFalse(canAccessLinkedMeetingRoom(validRoom.copy(members = emptyList())) { true })
        assertFalse(canAccessLinkedMeetingRoom(validRoom) { false })

        ensureMeetingRoomPreparable(bound = validRoom.copy(created = false), pending = null)
        ensureMeetingRoomPreparable(bound = null, pending = null)

        try {
            ensureMeetingRoomPreparable(bound = validRoom.copy(created = true), pending = null)
            fail("Expected already-created room to fail preparation guard")
        } catch (expected: IllegalStateException) {
            assertEquals("已有建群请求，请先确认上次发送结果", expected.message)
        }

        val pendingIntent =
            HostedGroupIntent(
                id = "intent-1",
                roomId = "cand-1",
                text = "opening",
                files = emptyList(),
                threadId = "t1",
            )
        try {
            ensureMeetingRoomPreparable(bound = null, pending = pendingIntent)
            fail("Expected pending intent to fail preparation guard")
        } catch (expected: IllegalStateException) {
            assertEquals("已有建群请求，请先确认上次发送结果", expected.message)
        }

        var draftLookupCount = 0
        val newOrigin = WorkgroupOrigin(key = "inbox:1", host = "bot-a")
        val plan = proposal(project = "  Launch  ", stage = WorkgroupStage.DESIGN)
        val builtNew =
            buildPreparedMeetingRoom(
                origin = newOrigin,
                candidate = validRoom,
                plan = plan,
                resolveDraftId = { sourceKey, proposed ->
                    draftLookupCount++
                    assertEquals("inbox:1", sourceKey)
                    assertEquals("cand-1", proposed)
                    "reserved-1"
                },
                nowMillis = 1234L,
            )
        assertEquals(1, draftLookupCount)
        assertEquals("reserved-1", builtNew.id)
        assertEquals("Launch · ${WorkgroupStage.DESIGN.label}", builtNew.name)
        assertTrue(builtNew.workroom)
        assertEquals(1234L, builtNew.updatedAt)

        val editingOrigin = newOrigin.copy(editing = validRoom.copy(id = "existing-9"))
        val builtEdit =
            buildPreparedMeetingRoom(
                origin = editingOrigin,
                candidate = validRoom,
                plan = plan,
                resolveDraftId = { _, _ ->
                    draftLookupCount++
                    "unexpected"
                },
                nowMillis = 5678L,
            )
        assertEquals(1, draftLookupCount)
        assertEquals("existing-9", builtEdit.id)
        assertEquals(5678L, builtEdit.updatedAt)
    }

    @Test
    fun detachedSearchMatchLiveCheckAndDismissPreserveNewerMatch() {
        val matchA = detachedMatch(botProfile = "bot-a", epoch = 4L)
        val matchB = detachedMatch(botProfile = "bot-a", epoch = 4L)
        var current: DetachedSearchMatch? = matchA

        assertTrue(isDetachedSearchMatchVisible(matchA, { it == "bot-a" }, { 4L }))
        assertFalse(isDetachedSearchMatchVisible(matchA, { false }, { 4L }))
        assertFalse(isDetachedSearchMatchVisible(matchA, { true }, { 5L }))
        assertFalse(isDetachedSearchMatchVisible(matchA, { true }, { 4L }, canListSessions = { false }))

        var directoryAllowed = true
        val revocableMatch = detachedMatch(botProfile = "bot-a", epoch = 4L, canStillList = { directoryAllowed })
        assertTrue(isDetachedSearchMatchVisible(revocableMatch, { true }, { 4L }, canListSessions = { true }))
        assertTrue(isDetachedSearchMatchAllowed({ revocableMatch }, revocableMatch, currentEpoch = { 4L }, canListSessions = { true }))
        assertFalse(isDetachedSearchMatchAllowed({ revocableMatch }, revocableMatch, currentEpoch = { 4L }, canListSessions = { false }))
        directoryAllowed = false
        assertFalse(isDetachedSearchMatchVisible(revocableMatch, { true }, { 4L }, canListSessions = { true }))
        assertFalse(isDetachedSearchMatchAllowed({ revocableMatch }, revocableMatch, currentEpoch = { 4L }, canListSessions = { true }))

        val unkeyed = detachedMatch(botProfile = "bot-a", qualifiedKey = "", epoch = 9L)
        assertTrue(isDetachedSearchMatchVisible(unkeyed, { true }, { 0L }))
        assertFalse(isDetachedSearchMatchAllowed({ unkeyed }, unkeyed, currentEpoch = { 0L }))

        val mismatchedPrefix = detachedMatch(botProfile = "bot-b", qualifiedKey = profileSessionKey("bot-a", "sid-1"))
        assertFalse(isDetachedSearchMatchAllowed({ mismatchedPrefix }, mismatchedPrefix, currentEpoch = { 3L }))

        // Live getter checks synchronous state before recomposition.
        assertTrue(isDetachedSearchMatchAllowed({ current }, matchA, currentEpoch = { 4L }))
        assertFalse(isDetachedSearchMatchAllowed({ current }, matchA, currentEpoch = { 5L }))

        current = null
        assertFalse(isDetachedSearchMatchAllowed({ current }, matchA, currentEpoch = { 4L }))

        current = matchB
        assertFalse(isDetachedSearchMatchAllowed({ current }, matchA, currentEpoch = { 4L }))
        assertTrue(isDetachedSearchMatchAllowed({ current }, matchB, currentEpoch = { 4L }))

        // Dismissing stale match A must leave newer match B intact.
        var clearCalls = 0
        assertFalse(dismissDetachedSearchMatchIfCurrent(current, matchA) { clearCalls++ })
        assertEquals(0, clearCalls)
        assertSame(matchB, current)

        assertTrue(
            dismissDetachedSearchMatchIfCurrent(current, matchB) {
                clearCalls++
                current = null
            },
        )
        assertEquals(1, clearCalls)
        assertNull(current)
    }

    private fun snapshot(session: SessionState): GroupSendDraftSnapshot {
        session.flushEditorDraft()
        val marker = session.ensureDraftMarker()
        return GroupSendDraftSnapshot(
            initialEditorText = session.composerEditor.text,
            initialInput = session.input,
            initialAttachments = session.draftAttachments,
            initialQueue = session.queue,
            initialDraftEditVersion = session.draftEditVersion,
            originDraftMarker = marker,
            originDraftSlot = session.composerSlot,
            isResumeAttempt = false,
        )
    }

    private fun resumeSnapshot(): GroupSendDraftSnapshot =
        GroupSendDraftSnapshot(
            initialEditorText = null,
            initialInput = "",
            initialAttachments = emptyList(),
            initialQueue = ComposerQueue(),
            initialDraftEditVersion = -1L,
            originDraftMarker = null,
            originDraftSlot = null,
            isResumeAttempt = true,
        )

    @Test
    fun normalFirstGroupSendWithDeliverBindingAndCopyClearsDraftPromotesSelectsAndUnbinds() {
        val slot = newComposerSlot("bot-a")
        val fileA = ComposerAttachment("file-a", "a.txt", "text/plain", 10)
        val sourceRoom = room(profile = "bot-a", id = "draft-1", created = false)
        val confirmed = sourceRoom.copy(created = true)
        val confirmedCopy = confirmed.copy(updatedAt = 99L)
        val differentRoom = room(profile = "bot-a", id = "draft-2", created = false)

        assertTrue(isSameGroupSendBinding(sourceRoom, sourceRoom, confirmed))
        assertTrue(isSameGroupSendBinding(confirmed, sourceRoom, confirmed))
        assertTrue(isSameGroupSendBinding(confirmedCopy, sourceRoom, confirmed))
        assertFalse(isSameGroupSendBinding(sourceRoom.copy(created = false, updatedAt = 77L), sourceRoom, confirmed))
        assertFalse(isSameGroupSendBinding(null, sourceRoom, confirmed))
        assertFalse(isSameGroupSendBinding(differentRoom, sourceRoom, confirmed))

        val deliverBindings = listOf(confirmed, confirmedCopy)
        for ((index, boundRoom) in deliverBindings.withIndex()) {
            val prefs = OfflineComposerFixture().getSharedPreferences("drafts-ok-$index", 0)
            val drafts = ComposerDraftStore(prefs)
            val appState = ChatState(drafts)
            val sessionA = appState.newChatFor("bot-a")
            assertEquals(slot, sessionA.composerSlot)
            sessionA.saveComposer(ComposerQueue(), "A", listOf(fileA))
            val origin = snapshot(sessionA)

            val bindings = mutableMapOf<String, HostedGroupRoom?>(slot to boundRoom)
            val finished = mutableListOf<String>()
            val savedReadings = mutableListOf<Triple<HostedGroupRoom, Long?, Int>>()
            var persists = 0
            val plan =
                settleConfirmedGroupSend(
                    slot = slot,
                    sourceRoom = sourceRoom,
                    confirmed = confirmed,
                    origin = origin,
                    resolvedOriginMarker = origin.originDraftMarker,
                    sentText = "A",
                    session = sessionA,
                    files = listOf(fileA),
                    consumeDraft = true,
                    newSend = true,
                    initialReading = 5L to 12,
                    appState = appState,
                    roomForDraft = bindings::get,
                    bindRoom = { key, value -> bindings[key] = value },
                    finishSend = { finished += it },
                    reading = { 5L to 12 },
                    saveReading = { target, seq, offset -> savedReadings += Triple(target, seq, offset) },
                    hasPendingGroupEvent = { false },
                    persist = { persists++ },
                )
            assertEquals(
                GroupSendSettlementPlan(
                    consumeTarget = GroupDraftConsumeTarget.Live(sessionA),
                    promoteTarget = sessionA,
                    unbindSlot = slot,
                    followToConfirmedRoom = true,
                ),
                plan,
            )
            assertSame(confirmed, bindings[confirmed.key])
            assertNull(bindings[slot])
            assertEquals(listOf(confirmed.key), finished)
            assertEquals(listOf(Triple(confirmed, null, 0)), savedReadings)
            assertEquals(1, sessionA.groupSentRevision)
            assertEquals(1, persists)
            assertEquals(sessionA.key, appState.currentKey)
            assertEquals(confirmed.key, sessionA.hostedRoomKey)
            val reopened = ComposerDraftStore(prefs)
            assertEquals("", reopened.read(slot))
            assertTrue(reopened.readAttachments(slot).isEmpty())
            assertEquals(ComposerQueue(), reopened.readQueue(slot))
        }
    }

    @Test
    fun groupFirstSendTakeoverPreservesNewEditorAndPersistedOnlyDraftAndBinding() {
        val slot = newComposerSlot("bot-a")
        val fileA = ComposerAttachment("file-a", "a.txt", "text/plain", 10)
        val fileA2 = ComposerAttachment("file-a2", "a2.txt", "text/plain", 24)
        val queueA2 = ComposerQueue(entries = listOf(QueuedPrompt("q2", "queued follow-up")), paused = true)
        val sourceRoom = room(profile = "bot-a", id = "draft-1", created = false)
        val confirmed = sourceRoom.copy(created = true)

        // Case 1: new editor in RAM + new draft/attachments/queue + rebound group room on the same slot.
        val prefs1 = OfflineComposerFixture().getSharedPreferences("drafts-ram", 0)
        val drafts1 = ComposerDraftStore(prefs1)
        val appState1 = ChatState(drafts1)
        val sessionA1 = appState1.newChatFor("bot-a")
        assertEquals(slot, sessionA1.composerSlot)
        sessionA1.saveComposer(ComposerQueue(), "A", listOf(fileA))
        val origin1 = snapshot(sessionA1)
        val composerB = appState1.newChatFor("bot-b")
        assertNotSame(sessionA1, composerB)
        val sessionA2 = appState1.newChatFor("bot-a")
        assertNotSame(sessionA1, sessionA2)
        assertEquals(slot, sessionA2.composerSlot)
        sessionA2.saveComposer(queueA2, "A2", listOf(fileA2))
        val reboundRoom = room(profile = "bot-a", id = "draft-2", created = false)
        val sidebarB =
            SessionState("sidebar-b").apply {
                botProfile = "bot-a"
                bindDraft(drafts1, "mo-bot/bot-a/sid-b")
            }
        appState1.sessions[sidebarB.key] = sidebarB
        appState1.currentKey = sidebarB.key

        val bindings1 = mutableMapOf<String, HostedGroupRoom?>(slot to reboundRoom)
        val finished1 = mutableListOf<String>()
        var persists1 = 0
        val plan1 =
            settleConfirmedGroupSend(
                slot = slot,
                sourceRoom = sourceRoom,
                confirmed = confirmed,
                origin = origin1,
                resolvedOriginMarker = origin1.originDraftMarker,
                sentText = "A",
                session = sessionA1,
                files = listOf(fileA),
                consumeDraft = true,
                newSend = true,
                initialReading = 1L to 0,
                appState = appState1,
                roomForDraft = bindings1::get,
                bindRoom = { key, value -> bindings1[key] = value },
                finishSend = { finished1 += it },
                reading = { 1L to 0 },
                saveReading = { _, _, _ -> fail("Must not clear reading anchor on takeover") },
                hasPendingGroupEvent = { false },
                persist = { persists1++ },
            )
        assertEquals(
            GroupSendSettlementPlan(
                consumeTarget = null,
                promoteTarget = null,
                unbindSlot = null,
                followToConfirmedRoom = false,
            ),
            plan1,
        )
        val reopened1 = ComposerDraftStore(prefs1)
        assertEquals("A2", reopened1.read(slot))
        assertEquals(listOf(fileA2), reopened1.readAttachments(slot))
        assertEquals(queueA2, reopened1.readQueue(slot))
        assertSame(reboundRoom, bindings1[slot])
        assertSame(confirmed, bindings1[confirmed.key])
        assertEquals(listOf(confirmed.key), finished1)
        assertEquals(1, persists1)
        assertSame(sessionA2, appState1.composer)
        val settledTarget1 = appState1.sessions.values.first { it.hostedRoomKey == confirmed.key }
        assertNotSame(sessionA1, settledTarget1)
        assertNotSame(sessionA2, settledTarget1)

        // Case 2: persisted-only replacement (s2 evicted to C; bindings[slot] holds confirmed from deliver:1485).
        val prefs2 = OfflineComposerFixture().getSharedPreferences("drafts-disk", 0)
        val drafts2 = ComposerDraftStore(prefs2)
        val appState2 = ChatState(drafts2)
        val sessionDiskA = appState2.newChatFor("bot-a")
        assertEquals(slot, sessionDiskA.composerSlot)
        sessionDiskA.saveComposer(ComposerQueue(), "A", listOf(fileA))
        val origin2 = snapshot(sessionDiskA)
        appState2.newChatFor("bot-b")
        val evictedA2 = appState2.newChatFor("bot-a")
        assertNotSame(sessionDiskA, evictedA2)
        assertEquals(slot, evictedA2.composerSlot)
        evictedA2.saveComposer(queueA2, "A2", listOf(fileA2))
        val sessionC = appState2.newChatFor("bot-c")
        assertNotSame(evictedA2, sessionC)
        assertEquals("mo-bot/bot-c/new", sessionC.composerSlot)

        val bindings2 = mutableMapOf<String, HostedGroupRoom?>(slot to confirmed)
        val finished2 = mutableListOf<String>()
        var persists2 = 0
        val plan2 =
            settleConfirmedGroupSend(
                slot = slot,
                sourceRoom = sourceRoom,
                confirmed = confirmed,
                origin = origin2,
                resolvedOriginMarker = origin2.originDraftMarker,
                sentText = "A",
                session = sessionDiskA,
                files = listOf(fileA),
                consumeDraft = true,
                newSend = true,
                initialReading = null,
                appState = appState2,
                roomForDraft = bindings2::get,
                bindRoom = { key, value -> bindings2[key] = value },
                finishSend = { finished2 += it },
                reading = { null },
                saveReading = { _, _, _ -> fail("Must not clear reading anchor on persisted takeover") },
                hasPendingGroupEvent = { false },
                persist = { persists2++ },
            )
        assertEquals(
            GroupSendSettlementPlan(
                consumeTarget = null,
                promoteTarget = null,
                unbindSlot = null,
                followToConfirmedRoom = false,
            ),
            plan2,
        )
        val reopened2 = ComposerDraftStore(prefs2)
        assertEquals("A2", reopened2.read(slot))
        assertEquals(listOf(fileA2), reopened2.readAttachments(slot))
        assertEquals(queueA2, reopened2.readQueue(slot))
        assertSame(confirmed, bindings2[slot])
        assertSame(confirmed, bindings2[confirmed.key])
        assertEquals(listOf(confirmed.key), finished2)
        assertEquals(1, persists2)
        assertEquals(sessionC.key, appState2.currentKey)
    }

    @Test
    fun groupFirstSendNormalSwitchAwayConsumesDraftPromotesSessionAndUnbindsSlot() {
        val slot = newComposerSlot("bot-a")
        val fileA = ComposerAttachment("file-a", "a.txt", "text/plain", 10)
        val sourceRoom = room(profile = "bot-a", id = "draft-1", created = false)
        val confirmed = sourceRoom.copy(created = true)
        val prefs = OfflineComposerFixture().getSharedPreferences("drafts-normal", 0)
        val drafts = ComposerDraftStore(prefs)
        val appState = ChatState(drafts)
        val sessionA = appState.newChatFor("bot-a")
        assertEquals(slot, sessionA.composerSlot)
        sessionA.saveComposer(ComposerQueue(), "A", listOf(fileA))
        val origin = snapshot(sessionA)
        val sidebarB = appState.newChatFor("bot-b")
        assertNotSame(sessionA, sidebarB)
        assertEquals("mo-bot/bot-b/new", sidebarB.composerSlot)

        val bindings = mutableMapOf<String, HostedGroupRoom?>(slot to confirmed)
        val finished = mutableListOf<String>()
        var persists = 0
        val plan =
            settleConfirmedGroupSend(
                slot = slot,
                sourceRoom = sourceRoom,
                confirmed = confirmed,
                origin = origin,
                resolvedOriginMarker = origin.originDraftMarker,
                sentText = "A",
                session = sessionA,
                files = listOf(fileA),
                consumeDraft = true,
                newSend = true,
                initialReading = null,
                appState = appState,
                roomForDraft = bindings::get,
                bindRoom = { key, value -> bindings[key] = value },
                finishSend = { finished += it },
                reading = { null },
                saveReading = { _, _, _ -> fail("Must not clear reading anchor after switch-away") },
                hasPendingGroupEvent = { false },
                persist = { persists++ },
            )
        assertEquals(
            GroupSendSettlementPlan(
                consumeTarget = GroupDraftConsumeTarget.Live(sessionA),
                promoteTarget = sessionA,
                unbindSlot = slot,
                followToConfirmedRoom = false,
            ),
            plan,
        )
        assertSame(confirmed, bindings[confirmed.key])
        assertNull(bindings[slot])
        assertEquals(listOf(confirmed.key), finished)
        assertEquals(1, persists)
        assertSame(sessionA, appState.sessions[sessionA.key])
        assertEquals(confirmed.key, sessionA.hostedRoomKey)
        assertEquals(sidebarB.key, appState.currentKey)
        val reopened = ComposerDraftStore(prefs)
        assertEquals("", reopened.read(slot))
        assertTrue(reopened.readAttachments(slot).isEmpty())
        assertEquals(ComposerQueue(), reopened.readQueue(slot))
    }

    @Test
    fun earlySidebarPromotionHandlesOccupiedAndEmptyOriginalSlotIndependently() {
        val slot = newComposerSlot("bot-a")
        val fileA = ComposerAttachment("file-a", "a.txt", "text/plain", 10)
        val fileA2 = ComposerAttachment("file-a2", "a2.txt", "text/plain", 18)
        val queueA2 = ComposerQueue(entries = listOf(QueuedPrompt("q2", "queued")), paused = true)
        val sourceRoom = room(profile = "bot-a", id = "draft-1", created = false)
        val confirmed = sourceRoom.copy(created = true)

        // (a) Promoted session owns unmodified "A"; s2 on original slot wrote "A2".
        val prefsA = OfflineComposerFixture().getSharedPreferences("drafts-early-a", 0)
        val draftsA = ComposerDraftStore(prefsA)
        val appStateA = ChatState(draftsA)
        val initialA = appStateA.newChatFor("bot-a")
        assertEquals(slot, initialA.composerSlot)
        initialA.saveComposer(ComposerQueue(), "A", listOf(fileA))
        val originA = snapshot(initialA)
        val promotedA = appStateA.groupSession(confirmed.key, "bot-a", promoted = initialA)
        assertSame(initialA, promotedA)
        assertEquals("group:${confirmed.key}", promotedA.composerSlot)
        val s2Occupied = appStateA.composer
        assertNotSame(promotedA, s2Occupied)
        assertEquals(slot, s2Occupied.composerSlot)
        s2Occupied.saveComposer(queueA2, "A2", listOf(fileA2))
        appStateA.currentKey = promotedA.key

        val bindingsA = mutableMapOf<String, HostedGroupRoom?>(slot to confirmed)
        val planA =
            settleConfirmedGroupSend(
                slot = slot,
                sourceRoom = sourceRoom,
                confirmed = confirmed,
                origin = originA,
                resolvedOriginMarker = originA.originDraftMarker,
                sentText = "A",
                session = promotedA,
                files = listOf(fileA),
                consumeDraft = true,
                newSend = true,
                initialReading = null,
                appState = appStateA,
                roomForDraft = bindingsA::get,
                bindRoom = { key, value -> bindingsA[key] = value },
                finishSend = {},
                reading = { null },
                saveReading = { _, _, _ -> },
                hasPendingGroupEvent = { false },
                persist = {},
            )
        assertEquals(
            GroupSendSettlementPlan(
                consumeTarget = GroupDraftConsumeTarget.Live(promotedA),
                promoteTarget = promotedA,
                unbindSlot = null,
                followToConfirmedRoom = true,
            ),
            planA,
        )
        assertEquals("", promotedA.input)
        assertTrue(promotedA.draftAttachments.isEmpty())
        val reopenedA = ComposerDraftStore(prefsA)
        assertEquals("A2", reopenedA.read(slot))
        assertEquals(listOf(fileA2), reopenedA.readAttachments(slot))
        assertEquals(queueA2, reopenedA.readQueue(slot))
        assertSame(confirmed, bindingsA[slot])

        // (b) Promoted session owns unmodified "A"; s2 on original slot is empty -> unbind stale confirmed.
        val prefsB = OfflineComposerFixture().getSharedPreferences("drafts-early-b", 0)
        val draftsB = ComposerDraftStore(prefsB)
        val appStateB = ChatState(draftsB)
        val initialB = appStateB.newChatFor("bot-a")
        assertEquals(slot, initialB.composerSlot)
        initialB.saveComposer(ComposerQueue(), "A", listOf(fileA))
        val originB = snapshot(initialB)
        val promotedB = appStateB.groupSession(confirmed.key, "bot-a", promoted = initialB)
        assertSame(initialB, promotedB)
        assertEquals("group:${confirmed.key}", promotedB.composerSlot)
        assertNotSame(promotedB, appStateB.composer)
        assertEquals(slot, appStateB.composer.composerSlot)
        appStateB.currentKey = promotedB.key

        val bindingsB = mutableMapOf<String, HostedGroupRoom?>(slot to confirmed)
        val planB =
            settleConfirmedGroupSend(
                slot = slot,
                sourceRoom = sourceRoom,
                confirmed = confirmed,
                origin = originB,
                resolvedOriginMarker = originB.originDraftMarker,
                sentText = "A",
                session = promotedB,
                files = listOf(fileA),
                consumeDraft = true,
                newSend = true,
                initialReading = null,
                appState = appStateB,
                roomForDraft = bindingsB::get,
                bindRoom = { key, value -> bindingsB[key] = value },
                finishSend = {},
                reading = { null },
                saveReading = { _, _, _ -> },
                hasPendingGroupEvent = { false },
                persist = {},
            )
        assertEquals(
            GroupSendSettlementPlan(
                consumeTarget = GroupDraftConsumeTarget.Live(promotedB),
                promoteTarget = promotedB,
                unbindSlot = slot,
                followToConfirmedRoom = true,
            ),
            planB,
        )
        assertEquals("", promotedB.input)
        assertNull(bindingsB[slot])
        assertSame(confirmed, bindingsB[confirmed.key])
    }

    @Test
    fun existingCreatedGroupDraftPreservesRetypedOrEditedReplyAndClearsUntouched() {
        val confirmed = room(profile = "bot-a", id = "room-live", created = true)

        fun settleExisting(
            tag: String,
            editInFlight: (SessionState) -> Unit,
        ): Triple<GroupSendSettlementPlan, String, String> {
            val prefs = OfflineComposerFixture().getSharedPreferences("drafts-existing-$tag", 0)
            val drafts = ComposerDraftStore(prefs)
            val appState = ChatState(drafts)
            val session =
                SessionState("group:${confirmed.key}").apply {
                    botProfile = "bot-a"
                    hostedRoomKey = confirmed.key
                    bindDraft(drafts, "group:${confirmed.key}")
                    saveComposer(ComposerQueue(), "收到", emptyList())
                }
            val origin = snapshot(session)
            appState.sessions[session.key] = session
            appState.currentKey = session.key
            editInFlight(session)
            val bindings = mutableMapOf<String, HostedGroupRoom?>(confirmed.key to confirmed)
            val plan =
                settleConfirmedGroupSend(
                    slot = confirmed.key,
                    sourceRoom = confirmed,
                    confirmed = confirmed,
                    origin = origin,
                    resolvedOriginMarker = origin.originDraftMarker,
                    sentText = "收到",
                    session = session,
                    files = emptyList(),
                    consumeDraft = true,
                    newSend = true,
                    initialReading = null,
                    appState = appState,
                    roomForDraft = bindings::get,
                    bindRoom = { key, value -> bindings[key] = value },
                    finishSend = {},
                    reading = { null },
                    saveReading = { _, _, _ -> },
                    hasPendingGroupEvent = { false },
                    persist = {},
                )
            return Triple(plan, session.input, ComposerDraftStore(prefs).read("group:${confirmed.key}"))
        }

        // (a) Clear and retype identical "收到" while in flight -> draftEditVersion bumped -> NOT cleared.
        val (retypedPlan, retypedInput, retypedDisk) =
            settleExisting("retype") { s ->
                s.input = ""
                s.input = "收到"
            }
        assertFalse(retypedPlan.consumeOriginalDraft)
        assertFalse(retypedPlan.unbindOriginalSlot)
        assertEquals("收到", retypedInput)
        assertEquals("收到", retypedDisk)

        // (b) Append newline while in flight (even un-flushed in composerEditor) -> NOT cleared.
        val (newlinePlan, newlineInput, newlineDisk) =
            settleExisting("newline") { s ->
                s.composerEditor.edit { replace(0, length, "收到\n") }
            }
        assertFalse(newlinePlan.consumeOriginalDraft)
        assertFalse(newlinePlan.unbindOriginalSlot)
        assertEquals("收到\n", newlineInput)
        assertEquals("收到\n", newlineDisk)

        // (c) Untouched "收到" while in flight -> cleared cleanly.
        val (untouchedPlan, untouchedInput, untouchedDisk) = settleExisting("untouched") {}
        assertTrue(untouchedPlan.consumeOriginalDraft)
        assertFalse(untouchedPlan.unbindOriginalSlot)
        assertEquals("", untouchedInput)
        assertEquals("", untouchedDisk)
    }

    @Test
    fun resumeSendOfOtherTextPreservesCurrentDraftAndRejectsMovedSessionSlotFollow() {
        val confirmed = room(profile = "bot-a", id = "room-live", created = true)

        // H1: retrying sentText="A" while the live draft is unrelated "B" must preserve "B".
        val resumePrefs = OfflineComposerFixture().getSharedPreferences("drafts-resume-h1", 0)
        val resumeDrafts = ComposerDraftStore(resumePrefs)
        val resumeState = ChatState(resumeDrafts)
        val resumeSession =
            SessionState("group:${confirmed.key}").apply {
                botProfile = "bot-a"
                hostedRoomKey = confirmed.key
                bindDraft(resumeDrafts, "group:${confirmed.key}")
                saveComposer(ComposerQueue(), "B", emptyList())
            }
        val resumeOrigin = snapshot(resumeSession)
        resumeState.sessions[resumeSession.key] = resumeSession
        resumeState.currentKey = resumeSession.key
        val resumeBindings = mutableMapOf<String, HostedGroupRoom?>(confirmed.key to confirmed)
        val resumePlan =
            settleConfirmedGroupSend(
                slot = confirmed.key,
                sourceRoom = confirmed,
                confirmed = confirmed,
                origin = resumeOrigin,
                resolvedOriginMarker = resumeOrigin.originDraftMarker,
                sentText = "A",
                session = resumeSession,
                files = emptyList(),
                consumeDraft = true,
                newSend = false,
                initialReading = null,
                appState = resumeState,
                roomForDraft = resumeBindings::get,
                bindRoom = { key, value -> resumeBindings[key] = value },
                finishSend = {},
                reading = { null },
                saveReading = { _, _, _ -> },
                hasPendingGroupEvent = { false },
                persist = {},
            )
        assertFalse(resumePlan.consumeOriginalDraft)
        assertEquals("B", resumeSession.input)
        assertEquals("B", ComposerDraftStore(resumePrefs).read("group:${confirmed.key}"))

        // M1: session moved away from original slot must not be promoted or hijack currentKey.
        val originalSlot = newComposerSlot("bot-a")
        val draftRoom = room(profile = "bot-a", id = "room-moved", created = false)
        val movedConfirmed = draftRoom.copy(created = true)
        val movedPrefs = OfflineComposerFixture().getSharedPreferences("drafts-moved-m1", 0)
        val movedDrafts = ComposerDraftStore(movedPrefs)
        val movedState = ChatState(movedDrafts)
        val movedSession = movedState.newChatFor("bot-a")
        assertEquals(originalSlot, movedSession.composerSlot)
        movedSession.saveComposer(ComposerQueue(), "A", emptyList())
        val movedOrigin = snapshot(movedSession)
        movedSession.bindDraft(movedDrafts, "mo-bot/bot-a/moved")
        val movedBindings = mutableMapOf<String, HostedGroupRoom?>(originalSlot to movedConfirmed)
        val movedPlan =
            settleConfirmedGroupSend(
                slot = originalSlot,
                sourceRoom = draftRoom,
                confirmed = movedConfirmed,
                origin = movedOrigin,
                resolvedOriginMarker = movedOrigin.originDraftMarker,
                sentText = "A",
                session = movedSession,
                files = emptyList(),
                consumeDraft = true,
                newSend = true,
                initialReading = null,
                appState = movedState,
                roomForDraft = movedBindings::get,
                bindRoom = { key, value -> movedBindings[key] = value },
                finishSend = {},
                reading = { null },
                saveReading = { _, _, _ -> fail("Must not clear reading anchor when session does not own send") },
                hasPendingGroupEvent = { false },
                persist = {},
            )
        assertFalse(movedPlan.consumeOriginalDraft)
        assertFalse(movedPlan.promoteSession)
        assertFalse(movedPlan.followToConfirmedRoom)
        assertEquals(movedSession.key, movedState.currentKey)
        assertNull(movedSession.hostedRoomKey)
    }

    @Test
    fun sameFrameEditorEditWithoutFlushPreservesDraftViaEditorTextIdentity() {
        val confirmed = room(profile = "bot-a", id = "room-same-frame", created = true)
        val prefs = OfflineComposerFixture().getSharedPreferences("drafts-same-frame", 0)
        val drafts = ComposerDraftStore(prefs)
        val appState = ChatState(drafts)
        val session =
            SessionState("group:${confirmed.key}").apply {
                botProfile = "bot-a"
                hostedRoomKey = confirmed.key
                bindDraft(drafts, "group:${confirmed.key}")
                saveComposer(ComposerQueue(), "收到", emptyList())
            }
        val origin = snapshot(session)
        appState.sessions[session.key] = session
        appState.currentKey = session.key

        // Two separate same-frame edits (clear then retype identical text) without an intervening flushEditorDraft().
        session.composerEditor.edit { replace(0, length, "") }
        session.composerEditor.edit { append("收到") }
        assertNotSame(origin.initialEditorText, session.composerEditor.text)

        val bindings = mutableMapOf<String, HostedGroupRoom?>(confirmed.key to confirmed)
        val plan =
            settleConfirmedGroupSend(
                slot = confirmed.key,
                sourceRoom = confirmed,
                confirmed = confirmed,
                origin = origin,
                resolvedOriginMarker = origin.originDraftMarker,
                sentText = "收到",
                session = session,
                files = emptyList(),
                consumeDraft = true,
                newSend = true,
                initialReading = null,
                appState = appState,
                roomForDraft = bindings::get,
                bindRoom = { key, value -> bindings[key] = value },
                finishSend = {},
                reading = { null },
                saveReading = { _, _, _ -> },
                hasPendingGroupEvent = { false },
                persist = {},
            )
        assertNull(plan.consumeTarget)
        assertFalse(plan.consumeOriginalDraft)
        assertEquals("收到", session.input)
        assertEquals("收到", ComposerDraftStore(prefs).read("group:${confirmed.key}"))
    }

    @Test
    fun switchAwayClearRetypeIdenticalTextAndAttachmentsPreservesDraftViaMarker() {
        val slot = newComposerSlot("bot-a")
        val fileA = ComposerAttachment("img-a", "photo.png", "image/png", 42)
        val sourceRoom = room(profile = "bot-a", id = "draft-retype", created = false)
        val confirmed = sourceRoom.copy(created = true)
        val prefs = OfflineComposerFixture().getSharedPreferences("drafts-retype-marker", 0)
        val drafts = ComposerDraftStore(prefs)
        val appState = ChatState(drafts)

        val sessionA1 = appState.newChatFor("bot-a")
        assertEquals(slot, sessionA1.composerSlot)
        sessionA1.saveComposer(ComposerQueue(), "A", listOf(fileA))
        val origin = snapshot(sessionA1)
        val marker1 = requireNotNull(origin.originDraftMarker)

        appState.newChatFor("bot-b")
        val sessionA2 = appState.newChatFor("bot-a")
        assertNotSame(sessionA1, sessionA2)
        assertEquals(marker1, drafts.readMarker(slot))

        // Clear and retype identical text + identical attachment, then switch away to C.
        sessionA2.saveComposer(ComposerQueue(), "", emptyList())
        assertNull(drafts.readMarker(slot))
        sessionA2.saveComposer(ComposerQueue(), "A", listOf(fileA))
        assertNull(drafts.readMarker(slot))
        val sessionC = appState.newChatFor("bot-c")

        val bindings = mutableMapOf<String, HostedGroupRoom?>(slot to confirmed)
        val plan =
            settleConfirmedGroupSend(
                slot = slot,
                sourceRoom = sourceRoom,
                confirmed = confirmed,
                origin = origin,
                resolvedOriginMarker = marker1,
                sentText = "A",
                session = sessionA1,
                files = listOf(fileA),
                consumeDraft = true,
                newSend = true,
                initialReading = null,
                appState = appState,
                roomForDraft = bindings::get,
                bindRoom = { key, value -> bindings[key] = value },
                finishSend = {},
                reading = { null },
                saveReading = { _, _, _ -> },
                hasPendingGroupEvent = { false },
                persist = {},
            )
        assertNull(plan.consumeTarget)
        assertNull(plan.promoteTarget)
        assertFalse(plan.unbindOriginalSlot)
        assertFalse(plan.followToConfirmedRoom)
        assertEquals(sessionC.key, appState.currentKey)
        assertSame(confirmed, bindings[slot])
        val reopened = ComposerDraftStore(prefs)
        assertEquals("A", reopened.read(slot))
        assertEquals(listOf(fileA), reopened.readAttachments(slot))
        assertNull(reopened.readMarker(slot))
    }

    @Test
    fun switchAwayUneditedContinuationClearsAndPromotesContinuationWithoutDuplicate() {
        val slot = newComposerSlot("bot-a")
        val fileA = ComposerAttachment("img-a", "photo.png", "image/png", 42)
        val sourceRoom = room(profile = "bot-a", id = "draft-cont", created = false)
        val confirmed = sourceRoom.copy(created = true)
        val prefs = OfflineComposerFixture().getSharedPreferences("drafts-cont", 0)
        val drafts = ComposerDraftStore(prefs)
        val appState = ChatState(drafts)

        val sessionA1 = appState.newChatFor("bot-a")
        sessionA1.saveComposer(ComposerQueue(), "A", listOf(fileA))
        val origin = snapshot(sessionA1)
        val marker1 = requireNotNull(origin.originDraftMarker)

        appState.newChatFor("bot-b")
        val sessionA2 = appState.newChatFor("bot-a")
        assertNotSame(sessionA1, sessionA2)
        assertEquals(slot, sessionA2.composerSlot)
        assertEquals(marker1, drafts.readMarker(slot))

        val bindings = mutableMapOf<String, HostedGroupRoom?>(slot to confirmed)
        val plan =
            settleConfirmedGroupSend(
                slot = slot,
                sourceRoom = sourceRoom,
                confirmed = confirmed,
                origin = origin,
                resolvedOriginMarker = marker1,
                sentText = "A",
                session = sessionA1,
                files = listOf(fileA),
                consumeDraft = true,
                newSend = true,
                initialReading = 3L to 8,
                appState = appState,
                roomForDraft = bindings::get,
                bindRoom = { key, value -> bindings[key] = value },
                finishSend = {},
                reading = { 3L to 8 },
                saveReading = { _, _, _ -> },
                hasPendingGroupEvent = { false },
                persist = {},
            )
        assertSame(sessionA2, plan.consumeLiveSession)
        assertSame(sessionA2, plan.promoteTarget)
        assertTrue(plan.unbindOriginalSlot)
        assertTrue(plan.followToConfirmedRoom)
        assertEquals("", sessionA2.input)
        assertTrue(sessionA2.draftAttachments.isEmpty())
        assertEquals(confirmed.key, sessionA2.hostedRoomKey)
        assertEquals(sessionA2.key, appState.currentKey)
        assertNull(bindings[slot])
        assertSame(confirmed, bindings[confirmed.key])
        val reopened = ComposerDraftStore(prefs)
        assertEquals("", reopened.read(slot))
        assertTrue(reopened.readAttachments(slot).isEmpty())
        assertNull(reopened.readMarker(slot))
    }

    @Test
    fun resumeSendWithOriginDraftMarkerProtectsModifiedRetypedAndSwappedAttachmentDrafts() {
        val img1 = ComposerAttachment("img-1", "first.png", "image/png", 100)
        val img2 = ComposerAttachment("img-2", "second.png", "image/png", 120)
        val confirmed = room(profile = "bot-a", id = "room-resume-marker", created = true)

        val prepared =
            HostedGroupIntent.prepare(
                roomId = confirmed.id,
                text = "A",
                files = listOf(img1),
                consumeDraft = true,
                originDraftMarker = "marker-origin-1",
            )
        val roundTripped = HostedGroupIntent.read(JSONObject(prepared.saved()))
        assertEquals("marker-origin-1", roundTripped.originDraftMarker)
        val legacyJson = JSONObject(prepared.saved()).apply { remove("origin_draft_marker") }
        assertNull(HostedGroupIntent.read(legacyJson).originDraftMarker)

        fun settleResume(
            tag: String,
            mutateDraft: (SessionState) -> Unit,
            persistedMarkerOverride: String? = null,
            useLegacyNullMarker: Boolean = false,
        ): Pair<GroupSendSettlementPlan, ComposerDraftStore> {
            val prefs = OfflineComposerFixture().getSharedPreferences("drafts-resume-marker-$tag", 0)
            val drafts = ComposerDraftStore(prefs)
            val appState = ChatState(drafts)
            val session =
                SessionState("group:${confirmed.key}").apply {
                    botProfile = "bot-a"
                    hostedRoomKey = confirmed.key
                    bindDraft(drafts, "group:${confirmed.key}")
                    saveComposer(ComposerQueue(), "A", listOf(img1))
                }
            val marker = requireNotNull(session.ensureDraftMarker())
            appState.sessions[session.key] = session
            appState.currentKey = session.key
            mutateDraft(session)
            val bindings = mutableMapOf<String, HostedGroupRoom?>(confirmed.key to confirmed)
            val intent =
                HostedGroupIntent
                    .prepare(
                        roomId = confirmed.id,
                        text = "A",
                        files = listOf(img1),
                        consumeDraft = true,
                        originDraftMarker = if (useLegacyNullMarker) null else persistedMarkerOverride ?: marker,
                    ).copy(accepted = true)
            val plan =
                settleConfirmedGroupSend(
                    slot = confirmed.key,
                    sourceRoom = confirmed,
                    confirmed = confirmed,
                    origin = resumeSnapshot(),
                    resolvedOriginMarker = intent.originDraftMarker,
                    sentText = "A",
                    session = session,
                    files = listOf(img1),
                    consumeDraft = true,
                    newSend = false,
                    initialReading = null,
                    appState = appState,
                    roomForDraft = bindings::get,
                    bindRoom = { key, value -> bindings[key] = value },
                    finishSend = {},
                    reading = { null },
                    saveReading = { _, _, _ -> },
                    hasPendingGroupEvent = { false },
                    persist = {},
                )
            return plan to ComposerDraftStore(prefs)
        }

        // (a) User typed "B" -> preserved.
        val (typedBPlan, typedBStore) =
            settleResume("typed-b", { s -> s.composerEditor.edit { replace(0, length, "B") } })
        assertFalse(typedBPlan.consumeOriginalDraft)
        assertEquals("B", typedBStore.read("group:${confirmed.key}"))
        assertNull(typedBStore.readMarker("group:${confirmed.key}"))

        // (b) User cleared and retyped identical "A" via same-frame composerEditor.edit -> marker cleared -> preserved.
        val (retypedPlan, retypedStore) =
            settleResume(
                "retyped-a",
                { s ->
                    s.composerEditor.edit { replace(0, length, "") }
                    s.composerEditor.edit { append("A") }
                },
            )
        assertFalse(retypedPlan.consumeOriginalDraft)
        assertEquals("A", retypedStore.read("group:${confirmed.key}"))
        assertEquals(listOf(img1), retypedStore.readAttachments("group:${confirmed.key}"))
        assertNull(retypedStore.readMarker("group:${confirmed.key}"))

        // (c) User kept text "A" and swapped image attachment -> preserved.
        val (swappedPlan, swappedStore) =
            settleResume("swapped-img", { s -> s.saveComposer(s.queue, "A", listOf(img2)) })
        assertFalse(swappedPlan.consumeOriginalDraft)
        assertEquals("A", swappedStore.read("group:${confirmed.key}"))
        assertEquals(listOf(img2), swappedStore.readAttachments("group:${confirmed.key}"))

        // (d) Untouched "A" + [img1] with matching origin marker -> cleared cleanly.
        val (untouchedPlan, untouchedStore) = settleResume("untouched", {})
        assertTrue(untouchedPlan.consumeOriginalDraft)
        assertEquals("", untouchedStore.read("group:${confirmed.key}"))
        assertTrue(untouchedStore.readAttachments("group:${confirmed.key}").isEmpty())
        assertNull(untouchedStore.readMarker("group:${confirmed.key}"))

        // (e) Legacy intent with null originDraftMarker -> preserved.
        val (legacyPlan, legacyStore) = settleResume("legacy-null", {}, useLegacyNullMarker = true)
        assertFalse(legacyPlan.consumeOriginalDraft)
        assertEquals("A", legacyStore.read("group:${confirmed.key}"))
    }

    @Test
    fun fourStepComboSidebarPromotesUntouchedContinuationConsumesPromotedDraft() {
        val slot = newComposerSlot("bot-a")
        val fileA = ComposerAttachment("img-a", "photo.png", "image/png", 42)
        val sourceRoom = room(profile = "bot-a", id = "draft-4step", created = false)
        val confirmed = sourceRoom.copy(created = true)
        val prefs = OfflineComposerFixture().getSharedPreferences("drafts-4step-ok", 0)
        val drafts = ComposerDraftStore(prefs)
        val appState = ChatState(drafts)

        val sessionA1 = appState.newChatFor("bot-a")
        sessionA1.saveComposer(ComposerQueue(), "A", listOf(fileA))
        val origin = snapshot(sessionA1)
        val marker1 = requireNotNull(origin.originDraftMarker)

        appState.newChatFor("bot-b")
        val sessionA2 = appState.newChatFor("bot-a")
        assertNotSame(sessionA1, sessionA2)
        assertEquals(marker1, drafts.readMarker(slot))

        val promotedA2 = appState.groupSession(confirmed.key, "bot-a", promoted = sessionA2)
        assertSame(sessionA2, promotedA2)
        assertEquals("group:${confirmed.key}", sessionA2.composerSlot)
        assertEquals(marker1, drafts.readMarker("group:${confirmed.key}"))
        assertNull(drafts.readMarker(slot))

        val bindings = mutableMapOf<String, HostedGroupRoom?>(slot to confirmed)
        val plan =
            settleConfirmedGroupSend(
                slot = slot,
                sourceRoom = sourceRoom,
                confirmed = confirmed,
                origin = origin,
                resolvedOriginMarker = marker1,
                resolvedOriginSlot = slot,
                sentText = "A",
                session = sessionA1,
                files = listOf(fileA),
                consumeDraft = true,
                newSend = true,
                initialReading = null,
                appState = appState,
                roomForDraft = bindings::get,
                bindRoom = { key, value -> bindings[key] = value },
                finishSend = {},
                reading = { null },
                saveReading = { _, _, _ -> },
                hasPendingGroupEvent = { false },
                persist = {},
            )
        assertEquals(GroupDraftConsumeTarget.Live(sessionA2), plan.consumeTarget)
        assertSame(sessionA2, plan.promoteTarget)
        assertTrue(plan.unbindOriginalSlot)
        assertEquals("", sessionA2.input)
        assertTrue(sessionA2.draftAttachments.isEmpty())
        assertNull(bindings[slot])
        val reopened = ComposerDraftStore(prefs)
        assertEquals("", reopened.read("group:${confirmed.key}"))
        assertTrue(reopened.readAttachments("group:${confirmed.key}").isEmpty())
        assertNull(reopened.readMarker("group:${confirmed.key}"))
    }

    @Test
    fun fourStepComboEditedAfterSidebarPromotionPreservesPromotedDraft() {
        val slot = newComposerSlot("bot-a")
        val fileA = ComposerAttachment("img-a", "photo.png", "image/png", 42)
        val sourceRoom = room(profile = "bot-a", id = "draft-4step-edit", created = false)
        val confirmed = sourceRoom.copy(created = true)
        val prefs = OfflineComposerFixture().getSharedPreferences("drafts-4step-edit", 0)
        val drafts = ComposerDraftStore(prefs)
        val appState = ChatState(drafts)

        val sessionA1 = appState.newChatFor("bot-a")
        sessionA1.saveComposer(ComposerQueue(), "A", listOf(fileA))
        val origin = snapshot(sessionA1)
        val marker1 = requireNotNull(origin.originDraftMarker)

        appState.newChatFor("bot-b")
        val sessionA2 = appState.newChatFor("bot-a")
        appState.groupSession(confirmed.key, "bot-a", promoted = sessionA2)
        assertEquals(marker1, drafts.readMarker("group:${confirmed.key}"))

        sessionA2.composerEditor.edit { append(" edited") }

        val bindings = mutableMapOf<String, HostedGroupRoom?>(slot to confirmed)
        val plan =
            settleConfirmedGroupSend(
                slot = slot,
                sourceRoom = sourceRoom,
                confirmed = confirmed,
                origin = origin,
                resolvedOriginMarker = marker1,
                resolvedOriginSlot = slot,
                sentText = "A",
                session = sessionA1,
                files = listOf(fileA),
                consumeDraft = true,
                newSend = true,
                initialReading = null,
                appState = appState,
                roomForDraft = bindings::get,
                bindRoom = { key, value -> bindings[key] = value },
                finishSend = {},
                reading = { null },
                saveReading = { _, _, _ -> },
                hasPendingGroupEvent = { false },
                persist = {},
            )
        assertNull(plan.consumeTarget)
        assertSame(sessionA2, plan.promoteTarget)
        assertEquals("A edited", sessionA2.input)
        val reopened = ComposerDraftStore(prefs)
        assertEquals("A edited", reopened.read("group:${confirmed.key}"))
        assertEquals(listOf(fileA), reopened.readAttachments("group:${confirmed.key}"))
        assertNull(reopened.readMarker("group:${confirmed.key}"))
    }

    @Test
    fun reverseColdStartConsumesOriginalOriginDraftSlotWithoutTouchingNewGroupDraft() {
        val originSlot = newComposerSlot("bot-a")
        val fileA = ComposerAttachment("img-a", "a.png", "image/png", 42)
        val fileNew = ComposerAttachment("img-new", "new.png", "image/png", 64)
        val confirmed = room(profile = "bot-a", id = "room-cold", created = true)
        val prefs = OfflineComposerFixture().getSharedPreferences("drafts-cold-start", 0)
        val initialDrafts = ComposerDraftStore(prefs)
        val initialState = ChatState(initialDrafts)

        val sessionA = initialState.newChatFor("bot-a")
        sessionA.saveComposer(ComposerQueue(), "A", listOf(fileA))
        val marker1 = requireNotNull(sessionA.ensureDraftMarker())
        val prepared =
            HostedGroupIntent.prepare(
                roomId = confirmed.id,
                text = "A",
                files = listOf(fileA),
                consumeDraft = true,
                originDraftMarker = marker1,
                originDraftSlot = originSlot,
            )
        val roundTripped = HostedGroupIntent.read(JSONObject(prepared.saved()))
        assertEquals(originSlot, roundTripped.originDraftSlot)
        val legacyJson = JSONObject(prepared.saved()).apply { remove("origin_draft_slot") }
        assertNull(HostedGroupIntent.read(legacyJson).originDraftSlot)

        // Cold start opens the created room directly and types a new draft there.
        val restartedDrafts = ComposerDraftStore(prefs)
        val restartedState = ChatState(restartedDrafts)
        val liveGroup = restartedState.groupSession(confirmed.key, "bot-a")
        liveGroup.saveComposer(ComposerQueue(), "new draft", listOf(fileNew))
        restartedState.currentKey = liveGroup.key

        val bindings =
            mutableMapOf<String, HostedGroupRoom?>(
                originSlot to confirmed,
                confirmed.key to confirmed,
            )
        val plan =
            settleConfirmedGroupSend(
                slot = confirmed.key,
                sourceRoom = confirmed,
                confirmed = confirmed,
                origin = resumeSnapshot(),
                resolvedOriginMarker = roundTripped.originDraftMarker,
                resolvedOriginSlot = roundTripped.originDraftSlot,
                sentText = "A",
                session = liveGroup,
                files = listOf(fileA),
                consumeDraft = true,
                newSend = false,
                initialReading = null,
                appState = restartedState,
                roomForDraft = bindings::get,
                bindRoom = { key, value -> bindings[key] = value },
                finishSend = {},
                reading = { null },
                saveReading = { _, _, _ -> },
                hasPendingGroupEvent = { false },
                persist = {},
            )
        assertEquals(GroupDraftConsumeTarget.Disk(originSlot), plan.consumeTarget)
        assertEquals(originSlot, plan.unbindSlot)
        assertTrue(plan.unbindOriginalSlot)
        assertNull(bindings[originSlot])
        assertEquals(confirmed, bindings[confirmed.key])
        assertEquals("new draft", liveGroup.input)
        assertEquals(listOf(fileNew), liveGroup.draftAttachments)
        val reopened = ComposerDraftStore(prefs)
        assertEquals("", reopened.read(originSlot))
        assertTrue(reopened.readAttachments(originSlot).isEmpty())
        assertNull(reopened.readMarker(originSlot))
        assertEquals("new draft", reopened.read("group:${confirmed.key}"))
        assertEquals(listOf(fileNew), reopened.readAttachments("group:${confirmed.key}"))
    }

    @Test
    fun reverseColdStartWithReplacedOriginSlotDraftKeepsOriginSlotBoundAndPreserved() {
        val originSlot = newComposerSlot("bot-a")
        val fileA = ComposerAttachment("img-a", "a.png", "image/png", 42)
        val confirmed = room(profile = "bot-a", id = "room-cold-replaced", created = true)
        val prefs = OfflineComposerFixture().getSharedPreferences("drafts-cold-replaced", 0)
        val initialDrafts = ComposerDraftStore(prefs)
        val initialState = ChatState(initialDrafts)

        val sessionA = initialState.newChatFor("bot-a")
        sessionA.saveComposer(ComposerQueue(), "A", listOf(fileA))
        val marker1 = requireNotNull(sessionA.ensureDraftMarker())
        assertTrue(initialDrafts.save(originSlot, ComposerQueue(), "A2", listOf(fileA)))
        assertNull(initialDrafts.readMarker(originSlot))

        val restartedDrafts = ComposerDraftStore(prefs)
        val restartedState = ChatState(restartedDrafts)
        val liveGroup = restartedState.groupSession(confirmed.key, "bot-a")
        restartedState.currentKey = liveGroup.key

        val bindings =
            mutableMapOf<String, HostedGroupRoom?>(
                originSlot to confirmed,
                confirmed.key to confirmed,
            )
        val plan =
            settleConfirmedGroupSend(
                slot = confirmed.key,
                sourceRoom = confirmed,
                confirmed = confirmed,
                origin = resumeSnapshot(),
                resolvedOriginMarker = marker1,
                resolvedOriginSlot = originSlot,
                sentText = "A",
                session = liveGroup,
                files = listOf(fileA),
                consumeDraft = true,
                newSend = false,
                initialReading = null,
                appState = restartedState,
                roomForDraft = bindings::get,
                bindRoom = { key, value -> bindings[key] = value },
                finishSend = {},
                reading = { null },
                saveReading = { _, _, _ -> },
                hasPendingGroupEvent = { false },
                persist = {},
            )
        assertNull(plan.consumeTarget)
        assertNull(plan.unbindSlot)
        assertFalse(plan.unbindOriginalSlot)
        assertEquals(confirmed, bindings[originSlot])
        assertEquals(confirmed, bindings[confirmed.key])
        assertEquals("A2", ComposerDraftStore(prefs).read(originSlot))
    }

    @Test
    fun retiredSenderAndLiveSuccessorOnSameSlotAreNotDoubleCountedAsAmbiguous() {
        val slot = newComposerSlot("bot-a")
        val fileA = ComposerAttachment("img-a", "photo.png", "image/png", 42)
        val sourceRoom = room(profile = "bot-a", id = "draft-dedup", created = false)
        val confirmed = sourceRoom.copy(created = true)
        val prefs = OfflineComposerFixture().getSharedPreferences("drafts-dedup", 0)
        val drafts = ComposerDraftStore(prefs)
        val appState = ChatState(drafts)

        val sessionA1 = appState.newChatFor("bot-a")
        sessionA1.saveComposer(ComposerQueue(), "A", listOf(fileA))
        val origin = snapshot(sessionA1)
        val marker1 = requireNotNull(origin.originDraftMarker)

        appState.newChatFor("bot-b")
        val sessionA2 = appState.newChatFor("bot-a")
        assertNotSame(sessionA1, sessionA2)
        assertEquals(slot, sessionA1.composerSlot)
        assertEquals(slot, sessionA2.composerSlot)
        // Retired sender A1 is neither composer nor in sessions while live successor A2 owns the slot.
        assertFalse(sessionA1.key in appState.sessions)
        assertSame(sessionA2, appState.composer)
        assertEquals(marker1, drafts.readMarker(slot))

        val bindings = mutableMapOf<String, HostedGroupRoom?>(slot to confirmed)
        val plan =
            settleConfirmedGroupSend(
                slot = slot,
                sourceRoom = sourceRoom,
                confirmed = confirmed,
                origin = origin,
                resolvedOriginMarker = marker1,
                resolvedOriginSlot = slot,
                sentText = "A",
                session = sessionA1,
                files = listOf(fileA),
                consumeDraft = true,
                newSend = true,
                initialReading = null,
                appState = appState,
                roomForDraft = bindings::get,
                bindRoom = { key, value -> bindings[key] = value },
                finishSend = {},
                reading = { null },
                saveReading = { _, _, _ -> },
                hasPendingGroupEvent = { false },
                persist = {},
            )
        assertEquals(GroupDraftConsumeTarget.Live(sessionA2), plan.consumeTarget)
        assertSame(sessionA2, plan.promoteTarget)
        assertEquals(slot, plan.unbindSlot)
        assertNull(bindings[slot])
        assertEquals("", sessionA2.input)
        assertTrue(sessionA2.draftAttachments.isEmpty())
        assertEquals("", ComposerDraftStore(prefs).read(slot))
        assertNull(ComposerDraftStore(prefs).readMarker(slot))
    }

    @Test
    fun ambiguousMatchingHoldersAcrossOriginAndGroupSlotsPreserveBothDrafts() {
        val originSlot = newComposerSlot("bot-a")
        val fileA = ComposerAttachment("img-a", "a.png", "image/png", 42)
        val confirmed = room(profile = "bot-a", id = "room-ambiguous", created = true)
        val prefs = OfflineComposerFixture().getSharedPreferences("drafts-ambiguous", 0)
        val drafts = ComposerDraftStore(prefs)
        val appState = ChatState(drafts)

        val liveGroup = appState.groupSession(confirmed.key, "bot-a")
        liveGroup.saveComposer(ComposerQueue(), "A", listOf(fileA))
        val marker1 = requireNotNull(liveGroup.ensureDraftMarker())
        assertTrue(drafts.save(originSlot, ComposerQueue(), "A", listOf(fileA)))
        prefs.edit().putString("mo_draft_marker:$originSlot", marker1).commit()

        val bindings = mutableMapOf<String, HostedGroupRoom?>(confirmed.key to confirmed)
        val plan =
            settleConfirmedGroupSend(
                slot = confirmed.key,
                sourceRoom = confirmed,
                confirmed = confirmed,
                origin = resumeSnapshot(),
                resolvedOriginMarker = marker1,
                resolvedOriginSlot = originSlot,
                sentText = "A",
                session = liveGroup,
                files = listOf(fileA),
                consumeDraft = true,
                newSend = false,
                initialReading = null,
                appState = appState,
                roomForDraft = bindings::get,
                bindRoom = { key, value -> bindings[key] = value },
                finishSend = {},
                reading = { null },
                saveReading = { _, _, _ -> },
                hasPendingGroupEvent = { false },
                persist = {},
            )
        assertNull(plan.consumeTarget)
        assertFalse(plan.consumeOriginalDraft)
        assertFalse(plan.unbindOriginalSlot)
        assertEquals("A", liveGroup.input)
        val reopened = ComposerDraftStore(prefs)
        assertEquals("A", reopened.read(originSlot))
        assertEquals(marker1, reopened.readMarker(originSlot))
        assertEquals("A", reopened.read("group:${confirmed.key}"))
        assertEquals(marker1, reopened.readMarker("group:${confirmed.key}"))
    }

    @Test
    fun ordinaryPrivateDraftWriteAndSaveDoNotCreateLazyMarker() {
        val prefs = OfflineComposerFixture().getSharedPreferences("drafts-lazy-marker", 0)
        val drafts = ComposerDraftStore(prefs)
        val privateSlot = newComposerSlot("bot-a")
        val targetSlot = "group:room-lazy"
        val fileA = ComposerAttachment("img-a", "a.png", "image/png", 42)

        drafts.write(privateSlot, "hello")
        assertNull(drafts.readMarker(privateSlot))
        assertFalse(prefs.contains("mo_draft_marker:$privateSlot"))

        assertTrue(drafts.save(privateSlot, ComposerQueue(), "hello 2", listOf(fileA)))
        assertNull(drafts.readMarker(privateSlot))
        assertFalse(prefs.contains("mo_draft_marker:$privateSlot"))

        val createdMarker = requireNotNull(drafts.ensureMarker(privateSlot))
        assertEquals(createdMarker, drafts.readMarker(privateSlot))

        // Ordinary edit lazily removes the marker instead of generating a new UUID.
        drafts.write(privateSlot, "hello 3")
        assertNull(drafts.readMarker(privateSlot))
        assertFalse(prefs.contains("mo_draft_marker:$privateSlot"))

        // Conflicting move clears destination marker and removes source marker.
        val sourceMarker = requireNotNull(drafts.ensureMarker(privateSlot))
        assertTrue(drafts.save(targetSlot, ComposerQueue(), "existing target", emptyList()))
        val targetMarker = requireNotNull(drafts.ensureMarker(targetSlot))
        assertEquals(sourceMarker, drafts.readMarker(privateSlot))
        assertEquals(targetMarker, drafts.readMarker(targetSlot))
        assertTrue(drafts.move(privateSlot, targetSlot, boundProfile = "bot-a"))
        assertNull(drafts.readMarker(privateSlot))
        assertNull(drafts.readMarker(targetSlot))
    }

    @Test
    fun ensureMarkerReturnsNullOnFailedCommitAndPersistsOnceStorageRecovers() {
        var failCommits = true
        val disk = mutableMapOf<String, Any?>()
        lateinit var prefs: SharedPreferences
        prefs =
            ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                if (failCommits) {
                    false
                } else {
                    disk.clear()
                    disk.putAll(prefs.all)
                    true
                }
            }
        val drafts = ComposerDraftStore(prefs)
        val slot = newComposerSlot("bot-a")

        // Android SharedPreferences mutates RAM even when commit() returns false; publish() hides/rolls it back.
        assertNull(drafts.ensureMarker(slot))
        assertNull(drafts.readMarker(slot))
        assertNull(drafts.ensureMarker(slot))
        assertNull(drafts.readMarker(slot))
        assertFalse(disk.containsKey("mo_draft_marker:$slot"))

        failCommits = false
        val marker = requireNotNull(drafts.ensureMarker(slot))
        assertEquals(marker, drafts.readMarker(slot))
        assertEquals(marker, disk["mo_draft_marker:$slot"])

        // Simulate process reboot reading only the last successful disk commit.
        val rebootedPrefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val edit = rebootedPrefs.edit()
        for ((key, value) in disk) {
            if (value is String) edit.putString(key, value)
        }
        assertTrue(edit.commit())
        assertEquals(marker, ComposerDraftStore(rebootedPrefs).readMarker(slot))
    }

    @Test
    fun canCommitInviteDraftBindingRejectsStaleSameKeyReentryAuthAndProfileChanges() {
        val state = GroupAndWorkgroupState()
        val manualOrigin = WorkgroupOrigin(key = "manual:slot-x", host = "bot-a")
        val nextRoom =
            room(
                profile = "bot-a",
                id = "draft-x",
                members = listOf(HostedGroupMember(profile = "bot-a"), HostedGroupMember(profile = "bot-b")),
            )

        val inviteA = state.meeting.open(manualOrigin, boundSlot = "slot-x", plan = null)
        state.sheets.openInvite()
        assertTrue(state.dismissInvite(inviteA))

        val inviteB = state.meeting.open(manualOrigin, boundSlot = "slot-x", plan = null)
        state.sheets.openInvite()
        assertEquals(inviteA.inviteKey, inviteB.inviteKey)
        assertNotSame(inviteA, inviteB)

        // Stale invite A must be rejected on both Finish (nextRoom != null) and Private Chat (nextRoom == null).
        assertFalse(
            canCommitInviteDraftBinding(
                meeting = state.meeting,
                inviteSession = inviteA,
                logged = true,
                capturedAuth = 3,
                currentAuth = 3,
                currentRoomSlot = "slot-x",
                nextRoom = nextRoom,
                canDisplayProfile = { true },
            ),
        )
        assertFalse(
            canCommitInviteDraftBinding(
                meeting = state.meeting,
                inviteSession = inviteA,
                logged = true,
                capturedAuth = 3,
                currentAuth = 3,
                currentRoomSlot = "slot-x",
                nextRoom = null,
                canDisplayProfile = { true },
            ),
        )

        // Current invite B succeeds only while logged, auth unchanged, slot unchanged, and profiles displayable.
        assertTrue(
            canCommitInviteDraftBinding(
                meeting = state.meeting,
                inviteSession = inviteB,
                logged = true,
                capturedAuth = 3,
                currentAuth = 3,
                currentRoomSlot = "slot-x",
                nextRoom = nextRoom,
                canDisplayProfile = { true },
            ),
        )
        assertTrue(
            canCommitInviteDraftBinding(
                meeting = state.meeting,
                inviteSession = inviteB,
                logged = true,
                capturedAuth = 3,
                currentAuth = 3,
                currentRoomSlot = "slot-x",
                nextRoom = null,
                canDisplayProfile = { false },
            ),
        )
        assertFalse(
            canCommitInviteDraftBinding(
                meeting = state.meeting,
                inviteSession = inviteB,
                logged = false,
                capturedAuth = 3,
                currentAuth = 3,
                currentRoomSlot = "slot-x",
                nextRoom = nextRoom,
                canDisplayProfile = { true },
            ),
        )
        assertFalse(
            canCommitInviteDraftBinding(
                meeting = state.meeting,
                inviteSession = inviteB,
                logged = true,
                capturedAuth = 3,
                currentAuth = 4,
                currentRoomSlot = "slot-x",
                nextRoom = nextRoom,
                canDisplayProfile = { true },
            ),
        )
        assertFalse(
            canCommitInviteDraftBinding(
                meeting = state.meeting,
                inviteSession = inviteB,
                logged = true,
                capturedAuth = 3,
                currentAuth = 3,
                currentRoomSlot = "slot-y",
                nextRoom = nextRoom,
                canDisplayProfile = { true },
            ),
        )
        assertFalse(
            canCommitInviteDraftBinding(
                meeting = state.meeting,
                inviteSession = inviteB,
                logged = true,
                capturedAuth = 3,
                currentAuth = 3,
                currentRoomSlot = "slot-x",
                nextRoom = nextRoom,
                canDisplayProfile = { it != "bot-b" },
            ),
        )

        // Non-manual source invites stay valid even after the active composer slot changes.
        val inboxInvite = state.meeting.open(WorkgroupOrigin("inbox:42", "bot-a"), boundSlot = "slot-x", plan = null)
        assertTrue(
            canCommitInviteDraftBinding(
                meeting = state.meeting,
                inviteSession = inboxInvite,
                logged = true,
                capturedAuth = 3,
                currentAuth = 3,
                currentRoomSlot = "slot-z",
                nextRoom = nextRoom,
                canDisplayProfile = { true },
            ),
        )
    }

    @Test
    fun runAuthorizedGroupMutationEnforcesAuthGenerationAnd401Handling() =
        runTest {
            var currentAuth = 7
            var logged = true
            var successes = 0
            val unauthorizedCalls = mutableListOf<Int>()

            val ok =
                runAuthorizedGroupMutation(
                    capturedAuth = 7,
                    isLogged = { logged },
                    currentAuth = { currentAuth },
                    onUnauthorized = { unauthorizedCalls += it },
                    onSuccess = { successes++ },
                ) {}
            assertTrue(ok.isSuccess)
            assertEquals(1, successes)
            assertTrue(unauthorizedCalls.isEmpty())

            val staleAuth =
                runAuthorizedGroupMutation(
                    capturedAuth = 7,
                    isLogged = { logged },
                    currentAuth = { currentAuth },
                    onUnauthorized = { unauthorizedCalls += it },
                    onSuccess = { successes++ },
                ) {
                    currentAuth = 8
                }
            assertTrue(staleAuth.isFailure)
            assertEquals(401, (staleAuth.exceptionOrNull() as? ApiException)?.httpCode)
            assertEquals(1, successes)
            assertTrue(unauthorizedCalls.isEmpty())

            currentAuth = 7
            logged = true
            val loggedOut =
                runAuthorizedGroupMutation(
                    capturedAuth = 7,
                    isLogged = { logged },
                    currentAuth = { currentAuth },
                    onUnauthorized = { unauthorizedCalls += it },
                    onSuccess = { successes++ },
                ) {
                    logged = false
                }
            assertTrue(loggedOut.isFailure)
            assertEquals(1, successes)

            val http401 =
                runAuthorizedGroupMutation(
                    capturedAuth = 7,
                    isLogged = { true },
                    currentAuth = { 7 },
                    onUnauthorized = { unauthorizedCalls += it },
                ) {
                    throw ApiException("expired", 401)
                }
            assertTrue(http401.isFailure)
            assertEquals(listOf(7), unauthorizedCalls)

            val server500 =
                runAuthorizedGroupMutation(
                    capturedAuth = 7,
                    isLogged = { true },
                    currentAuth = { 7 },
                    onUnauthorized = { unauthorizedCalls += it },
                ) {
                    throw ApiException("boom", 500)
                }
            assertTrue(server500.isFailure)
            assertEquals(listOf(7), unauthorizedCalls)

            try {
                runAuthorizedGroupMutation(
                    capturedAuth = 7,
                    isLogged = { true },
                    currentAuth = { 7 },
                    onUnauthorized = { unauthorizedCalls += it },
                    onSuccess = { successes++ },
                ) {
                    throw CancellationException("stop")
                }
                fail("Expected CancellationException to be rethrown")
            } catch (_: CancellationException) {
                assertEquals(1, successes)
                assertEquals(listOf(7), unauthorizedCalls)
            }
        }
}
