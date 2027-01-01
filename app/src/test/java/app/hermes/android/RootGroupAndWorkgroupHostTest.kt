package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RootGroupAndWorkgroupHostTest {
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
    ): DetachedSearchMatch =
        DetachedSearchMatch(
            botProfile = botProfile,
            message = ChatMsg(role = "assistant", parts = listOf(Part.Text("match"))),
            qualifiedSessionKey = qualifiedKey,
            invalidationEpoch = epoch,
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
    fun syncRoomChangeAndSyncRoomAccessEnforceVisibilityAndRevocation() {
        val state = GroupAndWorkgroupState()
        state.openMembers()
        state.openGroupManage()
        state.openGroupMembersSheet()
        state.openGroupContextSheet()

        state.syncRoomChange(pendingManageRoom = "group:room-a", currentRoomKey = "group:room-b")
        assertFalse(state.showGroupManage)
        assertFalse(state.showGroupMembersSheet)
        assertFalse(state.showGroupContextSheet)
        assertTrue(state.showMembers)

        state.syncRoomChange(pendingManageRoom = "group:room-b", currentRoomKey = "group:room-b")
        assertTrue(state.showGroupManage)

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
        assertEquals(0, revokedCount)

        state.openGroupContextSheet()
        state.sheets.syncRoomAccess(
            canReadCurrentRoom = false,
            groupContextLoaded = true,
            onApprovalRevoked = { revokedCount++ },
        )
        assertFalse(state.showMembers)
        assertFalse(state.showGroupMembersSheet)
        assertFalse(state.showGroupContextSheet)
        assertEquals(1, revokedCount)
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

        val unkeyed = detachedMatch(botProfile = "bot-a", qualifiedKey = "", epoch = 9L)
        assertTrue(isDetachedSearchMatchVisible(unkeyed, { true }, { 0L }))
        assertFalse(isDetachedSearchMatchAllowed({ unkeyed }, unkeyed) { 0L })

        val mismatchedPrefix = detachedMatch(botProfile = "bot-b", qualifiedKey = profileSessionKey("bot-a", "sid-1"))
        assertFalse(isDetachedSearchMatchAllowed({ mismatchedPrefix }, mismatchedPrefix) { 3L })

        // Live getter checks synchronous state before recomposition.
        assertTrue(isDetachedSearchMatchAllowed({ current }, matchA) { 4L })
        assertFalse(isDetachedSearchMatchAllowed({ current }, matchA) { 5L })

        current = null
        assertFalse(isDetachedSearchMatchAllowed({ current }, matchA) { 4L })

        current = matchB
        assertFalse(isDetachedSearchMatchAllowed({ current }, matchA) { 4L })
        assertTrue(isDetachedSearchMatchAllowed({ current }, matchB) { 4L })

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
