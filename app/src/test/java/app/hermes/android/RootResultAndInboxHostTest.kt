package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RootResultAndInboxHostTest {
    private fun sampleResult(
        task: String = "task-1",
        kind: ResultKind = ResultKind.Native,
        profile: String = "alpha",
        owner: String = "room-1",
        body: String = "result body",
    ): TaskResult =
        TaskResult(
            source = ResultSource(kind, profile, owner, task, "title-$task"),
            occurred = 100L,
            label = "done",
            body = body,
        )

    private fun sampleTap(
        result: TaskResult = sampleResult(),
        tag: String = "tag-1",
    ): ResultNoticeTap = ResultNoticeTap(ResultNotice(tag = tag, key = result.key))

    private fun sampleRoom(
        keyId: String = "room-a",
        profile: String = "alpha",
    ): HostedGroupRoom =
        HostedGroupRoom(
            profile = profile,
            id = keyId,
            name = "Group $keyId",
            members = listOf(HostedGroupMember(profile = profile, id = "m1")),
            created = true,
            updatedAt = 1L,
        )

    private fun sampleDirectory(sessionId: String = "sid-dir"): DirectorySession =
        DirectorySession(
            sessionId = sessionId,
            aliases = emptySet(),
            title = "dir",
            startedAt = 10L,
            running = false,
        )

    @Test
    fun dismissNoticeStateAndClearAllResetExpectedFieldsAndRevokeActiveTap() {
        val state = RootResultAndInboxState(ownerAuthGeneration = 1, currentAuthGeneration = { 1 })
        val result = sampleResult()
        val tap = sampleTap(result)
        val target = ResultReadingTarget(result, epoch = 4L)
        val location = TimelineLocation(sessionKey = "s1", rowId = 7L)
        val prompt = InboxTarget.Prompt(sessionKey = "s1")
        val room = sampleRoom()
        val groupAction = InboxTarget.Group(room = room)
        val groupEvent = GroupEventLocation(roomKey = room.key, eventId = "evt-1")

        assertTrue(state.requestLocation(location))
        assertTrue(state.requestRooms(setOf(room.key), minimal = true))
        assertTrue(state.openResultsHistory())
        assertTrue(state.openResultTarget(target))
        assertTrue(state.hasResultOverlay)
        assertTrue(state.beginNoticeIntent(tap, isGroup = false, captureGroupRoom = { { true } }))
        assertFalse(state.hasResultOverlay)
        assertTrue(state.hasResultOverlayOrTap)
        assertTrue(state.hasResultOrPromptOpening)
        assertTrue(state.hasColdStartPendingTarget)
        assertTrue(state.markRetryNotice(tap))
        assertTrue(state.requestPrompt(prompt))
        assertTrue(state.requestGroupAction(groupAction))
        assertTrue(state.requestGroupEvent(groupEvent))

        state.dismissNoticeState()

        assertFalse(tap.current)
        assertNull(state.requestedResult)
        assertFalse(state.retryNotice)
        assertFalse(state.effectiveRetryNotice(tap))
        assertNull(state.requestedPrompt)
        assertNull(state.cachedNotice)
        assertNull(state.openResult)
        assertFalse(state.showResults)
        assertSame(location, state.requestedLocation)
        assertEquals(setOf(room.key), state.effectiveRequestedRooms(minimal = true))
        assertSame(groupAction, state.requestedGroupAction)
        assertSame(groupEvent, state.requestedGroupEvent)
        assertFalse(state.hasResultOverlay)
        assertFalse(state.hasResultOverlayOrTap)
        assertFalse(state.hasResultOrPromptOpening)

        state.clearAll()

        assertNull(state.requestedLocation)
        assertNull(state.requestedRooms)
        assertNull(state.requestedGroupAction)
        assertNull(state.requestedGroupEvent)
    }

    @Test
    fun staleOwnerRejectsMutationsWithoutCapturingGroupOrOverwritingState() {
        var auth = 1
        var logged = true
        val owner = Any()
        var currentOwner = owner
        val inbox = Any()
        var currentInbox = inbox
        val state =
            RootResultAndInboxState(
                ownerAuthGeneration = 1,
                currentAuthGeneration = { auth },
                isLogged = { logged },
                ownerIdentity = owner,
                currentOwnerIdentity = { currentOwner },
                ownerInboxIdentity = inbox,
                currentInboxIdentity = { currentInbox },
            )
        val initialResult = sampleResult(task = "initial")
        val initialTap = sampleTap(initialResult, tag = "tag-init")
        val otherTap = sampleTap(sampleResult(task = "other"), tag = "tag-other")
        val target = ResultReadingTarget(initialResult, epoch = 1L)
        val room = sampleRoom()

        assertTrue(state.beginNoticeIntent(initialTap, isGroup = false, captureGroupRoom = { { true } }))
        assertTrue(state.openResultTarget(target))
        var groupCaptured = 0

        // Auth generation bump rejects every mutator.
        auth = 2
        assertFalse(state.isOwnerCurrent())
        assertFalse(state.requestLocation(TimelineLocation("s1", 1L)))
        assertFalse(state.requestRooms(setOf(room.key), minimal = true))
        assertFalse(state.openResultsHistory())
        assertFalse(state.openResultTarget(ResultReadingTarget(sampleResult(task = "x"), epoch = 2L)))
        assertFalse(
            state.beginNoticeIntent(
                otherTap,
                isGroup = true,
                captureGroupRoom = {
                    groupCaptured++
                    { true }
                },
            ),
        )
        assertFalse(state.markRetryNotice(initialTap))
        assertFalse(state.requestPrompt(InboxTarget.Prompt("s1")))
        assertFalse(state.requestGroupAction(InboxTarget.Group(room)))
        assertFalse(state.requestGroupEvent(GroupEventLocation(room.key, "evt")))
        assertEquals(0, groupCaptured)
        assertSame(initialTap, state.requestedResult)
        assertSame(target, state.openResult)
        assertFalse(state.showResults)

        // Clears still succeed when stale.
        state.clearRequestedResult(initialTap)
        state.clearOpenResult(target)
        assertNull(state.requestedResult)
        assertNull(state.openResult)

        // Logged-out, owner identity mismatch, and inbox identity mismatch are all rejected.
        auth = 1
        logged = false
        assertFalse(state.isOwnerCurrent())
        assertFalse(state.openResultsHistory())

        logged = true
        currentOwner = Any()
        assertFalse(state.isOwnerCurrent())
        assertFalse(state.requestPrompt(InboxTarget.Prompt("s2")))

        currentOwner = owner
        currentInbox = Any()
        assertFalse(state.isOwnerCurrent())
        assertFalse(state.requestGroupEvent(GroupEventLocation(room.key, "evt-2")))
    }

    @Test
    fun beginNoticeIntentCapturesGroupGrantOnlyForGroupAndRevokesPreviousTap() {
        val state = RootResultAndInboxState(ownerAuthGeneration = 3, currentAuthGeneration = { 3 })
        val firstTap = sampleTap(sampleResult(task = "first"), tag = "t1")
        val groupResult = sampleResult(task = "group", kind = ResultKind.Group)
        val groupTap = sampleTap(groupResult, tag = "t2")
        var groupAllowed = true
        var captures = 0

        assertTrue(state.openResultsHistory())
        assertTrue(state.requestPrompt(InboxTarget.Prompt("s1")))
        assertTrue(
            state.beginNoticeIntent(
                firstTap,
                isGroup = false,
                captureGroupRoom = {
                    captures++
                    { groupAllowed }
                },
            ),
        )
        assertEquals(0, captures)
        assertFalse(state.showResults)
        assertNull(state.requestedPrompt)
        assertSame(firstTap, state.activeResult())
        assertTrue(state.markRetryNotice(firstTap))

        assertTrue(
            state.beginNoticeIntent(
                groupTap,
                isGroup = true,
                captureGroupRoom = {
                    captures++
                    { groupAllowed }
                },
            ),
        )
        assertEquals(1, captures)
        assertFalse(firstTap.current)
        assertFalse(state.retryNotice)
        assertFalse(state.effectiveRetryNotice(firstTap))
        assertSame(groupTap, state.activeResult())

        groupAllowed = false
        assertNull(state.activeResult())
    }

    @Test
    fun applyNoticeReviewHandlesStaleRevokedRetryDeniedCachedAndSuperseded() {
        var auth = 1
        val state = RootResultAndInboxState(ownerAuthGeneration = 1, currentAuthGeneration = { auth })
        val result = sampleResult(task = "r1")
        val tap1 = sampleTap(result, tag = "t1")
        val tap2 = sampleTap(sampleResult(task = "r2"), tag = "t2")

        assertTrue(state.beginNoticeIntent(tap1, isGroup = false, captureGroupRoom = { { true } }))

        // Stale tap cannot affect active tap.
        assertEquals(
            NoticeReviewOutcome.Stale,
            state.applyNoticeReview(
                tap = tap2,
                review = ReviewedNotice(ResultNoticeAccess.Current, result),
                isStillValid = { true },
                isResultCurrent = { true },
                buildTarget = { ResultReadingTarget(result, epoch = 1L, preview = it) },
            ),
        )
        assertSame(tap1, state.requestedResult)
        assertNull(state.openResult)

        // Retry scopes strictly to tap1 and clears when retry is dismissed or active tap changes.
        assertEquals(
            NoticeReviewOutcome.Retry,
            state.applyNoticeReview(
                tap = tap1,
                review = ReviewedNotice(ResultNoticeAccess.Retry),
                isStillValid = { true },
                isResultCurrent = { true },
                buildTarget = { ResultReadingTarget(result, epoch = 1L, preview = it) },
            ),
        )
        assertTrue(state.effectiveRetryNotice(tap1))
        assertFalse(state.effectiveRetryNotice(tap2))
        state.clearRetryNotice(tap2)
        assertTrue(state.effectiveRetryNotice(tap1))
        state.syncActiveResult(null)
        assertFalse(state.retryNotice)
        assertFalse(state.effectiveRetryNotice(tap1))

        // Denied clears requestedResult without touching openResult.
        assertEquals(
            NoticeReviewOutcome.Denied,
            state.applyNoticeReview(
                tap = tap1,
                review = ReviewedNotice(ResultNoticeAccess.Denied),
                isStillValid = { true },
                isResultCurrent = { true },
                buildTarget = { ResultReadingTarget(result, epoch = 1L, preview = it) },
            ),
        )
        assertNull(state.requestedResult)
        assertNull(state.openResult)

        // Cached opens target and records cachedNotice key.
        assertTrue(state.beginNoticeIntent(tap2, isGroup = false, captureGroupRoom = { { true } }))
        assertEquals(
            NoticeReviewOutcome.Opened,
            state.applyNoticeReview(
                tap = tap2,
                review = ReviewedNotice(ResultNoticeAccess.Cached, sampleResult(task = "r2")),
                isStillValid = { true },
                isResultCurrent = { true },
                buildTarget = { ResultReadingTarget(sampleResult(task = "r2"), epoch = 5L, preview = it) },
            ),
        )
        assertNull(state.requestedResult)
        assertEquals(tap2.key, state.cachedNotice)
        assertEquals(5L, state.openResult?.epoch)

        // Superseded clears requestedResult and does not overwrite openResult.
        val previousOpen = state.openResult
        val tap3 = sampleTap(sampleResult(task = "r3"), tag = "t3")
        assertTrue(state.beginNoticeIntent(tap3, isGroup = false, captureGroupRoom = { { true } }))
        assertEquals(
            NoticeReviewOutcome.Superseded,
            state.applyNoticeReview(
                tap = tap3,
                review = ReviewedNotice(ResultNoticeAccess.Current, sampleResult(task = "r3")),
                isStillValid = { true },
                isResultCurrent = { false },
                buildTarget = { ResultReadingTarget(sampleResult(task = "r3"), epoch = 6L, preview = it) },
            ),
        )
        assertNull(state.requestedResult)
        assertNull(state.cachedNotice)
        assertNull(state.openResult)
        assertTrue(previousOpen !== state.openResult)

        // Owner change before apply yields Revoked and clears requested tap.
        val tap4 = sampleTap(sampleResult(task = "r4"), tag = "t4")
        assertTrue(state.beginNoticeIntent(tap4, isGroup = false, captureGroupRoom = { { true } }))
        auth = 2
        assertEquals(
            NoticeReviewOutcome.Revoked,
            state.applyNoticeReview(
                tap = tap4,
                review = ReviewedNotice(ResultNoticeAccess.Current, sampleResult(task = "r4")),
                isStillValid = { true },
                isResultCurrent = { true },
                buildTarget = { ResultReadingTarget(sampleResult(task = "r4"), epoch = 7L, preview = it) },
            ),
        )
        assertNull(state.requestedResult)
        assertNull(state.openResult)
    }

    @Test
    fun promptAndResultSelectionsClearOnlyWhenStaleOrScopeChanges() {
        val state =
            RootResultAndInboxState(
                ownerAuthGeneration = 1,
                currentAuthGeneration = { 1 },
                initialMinimal = true,
            )
        val promptA = InboxTarget.Prompt(sessionKey = "s1")
        val promptWithSection = InboxTarget.Prompt(sessionKey = "s1", section = "approval")
        val roomA = sampleRoom(keyId = "room-a")
        val roomB = sampleRoom(keyId = "room-b")
        val groupAction = InboxTarget.Group(room = roomA)
        val groupEvent = GroupEventLocation(roomKey = roomA.key, eventId = "evt-1")
        val location = TimelineLocation(sessionKey = "s1", rowId = 2L)
        val firstOpen = ResultReadingTarget(sampleResult(task = "one"), epoch = 1L)
        val secondOpen = ResultReadingTarget(sampleResult(task = "two"), epoch = 2L)

        // Minimal mode rooms do not leak into standard mode and reset on syncMode.
        assertTrue(state.requestRooms(setOf(roomA.key), minimal = true))
        assertEquals(setOf(roomA.key), state.effectiveRequestedRooms(minimal = true))
        assertNull(state.effectiveRequestedRooms(minimal = false))
        state.syncMode(minimal = false)
        assertNull(state.requestedRooms)

        // Expected-instance clears ignore stale callers.
        assertTrue(state.requestLocation(location))
        state.clearLocation(TimelineLocation(sessionKey = "s1", rowId = 2L))
        assertSame(location, state.requestedLocation)
        state.clearLocation(location)
        assertNull(state.requestedLocation)

        assertTrue(state.openResultTarget(secondOpen))
        state.clearOpenResultIfHidden(firstOpen, shownEntry = null)
        assertSame(secondOpen, state.openResult)
        state.clearOpenResultIfHidden(secondOpen, shownEntry = sampleResult(task = "two"))
        assertSame(secondOpen, state.openResult)
        state.clearOpenResultIfHidden(secondOpen, shownEntry = null)
        assertNull(state.openResult)

        // Non-null section prompts are never cleared by missing inbox rows.
        assertTrue(state.requestPrompt(promptWithSection))
        assertFalse(state.clearStalePromptIfMissing(promptWithSection, emptyList()) { false })
        assertSame(promptWithSection, state.requestedPrompt)

        // Directory match keeps prompt; group item alone does not.
        assertTrue(state.requestPrompt(promptA))
        val dirItem = InboxItem("dir", "d", "detail", InboxTarget.Directory(sampleDirectory()))
        assertFalse(state.clearStalePromptIfMissing(promptA, listOf(dirItem)) { it.sessionId == "sid-dir" })
        assertSame(promptA, state.requestedPrompt)
        val groupOnly = InboxItem("grp", "g", "detail", groupAction)
        assertTrue(state.clearStalePromptIfMissing(promptA, listOf(groupOnly)) { true })
        assertNull(state.requestedPrompt)

        // Session/room change clears only mismatched items.
        assertTrue(state.requestPrompt(promptA))
        assertTrue(state.requestGroupAction(groupAction))
        assertTrue(state.requestGroupEvent(groupEvent))
        state.clearForSessionOrRoomChange(sessionKey = "s1", roomKey = roomB.key)
        assertSame(promptA, state.requestedPrompt)
        assertNull(state.requestedGroupAction)
        assertNull(state.requestedGroupEvent)

        state.clearForSessionOrRoomChange(sessionKey = "s2", roomKey = roomB.key)
        assertNull(state.requestedPrompt)
    }

    @Test
    fun retireAndReplacedOwnerOrInboxImmediatelyInvalidateOwnerAndColdStartFlagTracksFiveTargets() {
        var auth = 1
        var logged = true
        val owner = Any()
        var currentOwner = owner
        val inbox = Any()
        var currentInbox = inbox
        val state =
            RootResultAndInboxState(
                ownerAuthGeneration = 1,
                currentAuthGeneration = { auth },
                isLogged = { logged },
                ownerIdentity = owner,
                currentOwnerIdentity = { currentOwner },
                ownerInboxIdentity = inbox,
                currentInboxIdentity = { currentInbox },
            )
        val result = sampleResult(task = "cold-start")
        val tap = sampleTap(result, tag = "cold-tag")
        val room = sampleRoom()

        assertFalse(state.hasColdStartPendingTarget)
        assertTrue(state.requestLocation(TimelineLocation("s1", 1L)))
        assertTrue(state.hasColdStartPendingTarget)
        state.clearLocation()
        assertFalse(state.hasColdStartPendingTarget)

        assertTrue(state.requestGroupAction(InboxTarget.Group(room)))
        assertTrue(state.hasColdStartPendingTarget)
        state.clearGroupAction()
        assertFalse(state.hasColdStartPendingTarget)

        assertTrue(state.requestPrompt(InboxTarget.Prompt("s1")))
        assertTrue(state.hasColdStartPendingTarget)
        state.clearPrompt()
        assertFalse(state.hasColdStartPendingTarget)

        assertTrue(state.openResultTarget(ResultReadingTarget(result, epoch = 1L)))
        assertTrue(state.hasColdStartPendingTarget)
        state.clearOpenResult()
        assertFalse(state.hasColdStartPendingTarget)

        assertTrue(state.beginNoticeIntent(tap, isGroup = false, captureGroupRoom = { { true } }))
        assertTrue(state.hasColdStartPendingTarget)
        state.clearRequestedResult(tap)
        assertFalse(state.hasColdStartPendingTarget)

        // Replaced owner, replaced inbox, logout, and auth bump invalidate before retire().
        currentOwner = Any()
        assertFalse(state.isOwnerCurrent())
        currentOwner = owner
        currentInbox = Any()
        assertFalse(state.isOwnerCurrent())
        currentInbox = inbox
        logged = false
        assertFalse(state.isOwnerCurrent())
        logged = true
        auth = 2
        assertFalse(state.isOwnerCurrent())
        auth = 1
        assertTrue(state.isOwnerCurrent())

        // Explicit retire() permanently invalidates even when all external keys still match.
        state.retire()
        assertFalse(state.isOwnerCurrent())
        assertFalse(state.openResultsHistory())
        assertFalse(state.requestPrompt(InboxTarget.Prompt("after-retire")))
        assertFalse(state.openResultTarget(ResultReadingTarget(result, epoch = 2L)))
        assertFalse(state.beginNoticeIntent(tap, isGroup = false, captureGroupRoom = { { true } }))
    }

    @Test
    fun staleListACallbackAfterNoticeBDoesNotDismissOrRotateOpeningsAndValidChecksRunBeforeAccept() {
        val state = RootResultAndInboxState(ownerAuthGeneration = 1, currentAuthGeneration = { 1 })
        val roomA = sampleRoom(keyId = "room-a")
        val roomB = sampleRoom(keyId = "room-b")
        val resultA = sampleResult(task = "task-a", kind = ResultKind.Group, owner = roomA.key)
        val resultB = sampleResult(task = "task-b", kind = ResultKind.Group, owner = roomB.key)

        var currentEpoch = 10L
        var liveEntries = listOf(resultA)
        var staleAAccepted = 0
        var staleACaptured = 0
        var staleARefreshed = 0
        val staleListASnapshot = liveEntries
        val staleEpochA = currentEpoch
        val invokeStaleA: () -> Boolean = {
            openResultDetailsIfCurrent(
                inboxState = state,
                result = resultA,
                resultEntries = staleListASnapshot,
                resultEpoch = staleEpochA,
                isLogged = true,
                authGeneration = 1,
                navigationGeneration = 1,
                isResultCurrent = { item, epoch -> epoch == currentEpoch && item in liveEntries },
                canPresentResult = { true },
                resolveGroupRoom = { source -> roomA.takeIf { it.key == source.owner } },
                captureGroupRoom = {
                    staleACaptured++
                    { true }
                },
                onAccepted = { staleAAccepted++ },
                onRefreshGroup = { _, _, _ -> staleARefreshed++ },
            )
        }

        // Replace result list and advance epoch, then open notice B.
        currentEpoch = 11L
        liveEntries = listOf(resultB)
        var noticeBGranted: DeliveryPermission? = null
        var noticeBAccepted = 0
        var noticeBRefreshed = 0
        val openedB =
            openResultDetailsIfCurrent(
                inboxState = state,
                result = resultB,
                resultEntries = liveEntries,
                resultEpoch = currentEpoch,
                isLogged = true,
                authGeneration = 1,
                navigationGeneration = 1,
                isResultCurrent = { item, epoch -> epoch == currentEpoch && item in liveEntries },
                canPresentResult = { true },
                resolveGroupRoom = { source -> roomB.takeIf { it.key == source.owner } },
                captureGroupRoom = { { true } },
                onAccepted = { noticeBAccepted++ },
                onRefreshGroup = { room, granted, _ ->
                    assertEquals(roomB.key, room.key)
                    noticeBGranted = granted
                    noticeBRefreshed++
                },
            )
        assertTrue(openedB)
        assertEquals(1, noticeBAccepted)
        assertEquals(1, noticeBRefreshed)
        val openTargetB = requireNotNull(state.openResult)
        assertEquals(resultB.key, openTargetB.stored.key)
        assertEquals(11L, openTargetB.epoch)
        assertTrue(requireNotNull(noticeBGranted).invoke())

        // Trigger stale list-A callback: rejected without side effects; notice B stays active.
        assertFalse(invokeStaleA())
        assertEquals(0, staleAAccepted)
        assertEquals(0, staleACaptured)
        assertEquals(0, staleARefreshed)
        assertSame(openTargetB, state.openResult)
        assertTrue(requireNotNull(noticeBGranted).invoke())

        // TOCTOU race: entry turns stale between first check and pre-accept recheck.
        var checkCount = 0
        var toctouAccepted = 0
        var toctouCaptured = 0
        val toctouOpened =
            openResultDetailsIfCurrent(
                inboxState = state,
                result = resultB,
                resultEntries = liveEntries,
                resultEpoch = currentEpoch,
                isLogged = true,
                authGeneration = 1,
                navigationGeneration = 1,
                isResultCurrent = { _, _ ->
                    checkCount++
                    checkCount == 1
                },
                canPresentResult = { true },
                resolveGroupRoom = { source -> roomB.takeIf { it.key == source.owner } },
                captureGroupRoom = {
                    toctouCaptured++
                    { true }
                },
                onAccepted = { toctouAccepted++ },
            )
        assertFalse(toctouOpened)
        assertEquals(2, checkCount)
        assertEquals(0, toctouAccepted)
        assertEquals(0, toctouCaptured)
        assertSame(openTargetB, state.openResult)
        assertTrue(requireNotNull(noticeBGranted).invoke())
    }

    @Test
    fun conversationReadEntrySnapshotExcludesLateArrivalAndRejectsSwitchOrRevocation() {
        val liveA = profileSessionKey("alpha", "live-a")
        val storedA = profileSessionKey("alpha", "stored-a")
        val sessionA =
            SessionState("local-a").apply {
                botProfile = "alpha"
                sessionId = "live-a"
                storedSessionId = "stored-a"
            }
        val sessionB =
            SessionState("local-b").apply {
                botProfile = "alpha"
                sessionId = "live-b"
                storedSessionId = "stored-b"
            }
        val dirA =
            DirectorySession(
                sessionId = liveA,
                aliases = setOf(storedA),
                title = "Session A",
                startedAt = 1L,
                running = false,
                storedSessionId = storedA,
            )
        val initialA = sampleResult(task = "old-a", profile = "alpha", owner = "live-a")
        val lateA = sampleResult(task = "late-a", profile = "alpha", owner = "live-a")
        val arrivals = mutableListOf(initialA)
        val markKeyA = "lineage:$liveA"
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val markers = MessageReadState(prefs, "acct-1")
        markers.mark(markKeyA, true)

        // Capture entry for A before late result arrives.
        val capturedA =
            ConversationReads.Entry(
                target = sessionA,
                snapshot =
                    privateEntrySnapshot(
                        sessionA,
                        dirA,
                        arrivals,
                        markers::marked,
                        markers::hasRead,
                    ),
            )
        arrivals += lateA
        assertEquals(setOf(initialA.key), capturedA.snapshot.results)
        assertFalse(lateA.key in capturedA.snapshot.results)
        assertEquals(setOf(markKeyA), capturedA.snapshot.marks)

        val unreadKeys = mutableSetOf(initialA.key, lateA.key)

        fun tryConsumeVisible(
            visibleSession: SessionState,
            active: Boolean,
            entry: ConversationReads.Entry = capturedA,
        ): Boolean {
            if (!active || !entry.matches(visibleSession)) return false
            unreadKeys.removeAll(entry.snapshot.results)
            markers.clearMarks(entry.snapshot.marks)
            return true
        }

        // Switching to B or revoking active access must NOT consume old A or late A.
        assertFalse(tryConsumeVisible(sessionB, active = true))
        assertFalse(tryConsumeVisible(sessionA, active = false))
        assertEquals(setOf(initialA.key, lateA.key), unreadKeys)
        assertTrue(markers.marked(markKeyA))

        // Revoking session A preview availability or access revision rejects consumption.
        sessionA.previewUnavailable = true
        assertFalse(capturedA.matches(sessionA))
        assertFalse(tryConsumeVisible(sessionA, active = true))
        assertEquals(setOf(initialA.key, lateA.key), unreadKeys)
        assertTrue(markers.marked(markKeyA))

        sessionA.previewUnavailable = false
        sessionA.holdForAccessLoss()
        assertFalse(capturedA.matches(sessionA))
        assertFalse(tryConsumeVisible(sessionA, active = true))
        assertEquals(setOf(initialA.key, lateA.key), unreadKeys)
        assertTrue(markers.marked(markKeyA))

        // Restored valid A with fresh snapshot consumes only captured old A, keeping late A unread.
        val recapturedA =
            ConversationReads.Entry(
                target = sessionA,
                snapshot =
                    privateEntrySnapshot(
                        sessionA,
                        dirA,
                        listOf(initialA),
                        markers::marked,
                        markers::hasRead,
                    ),
            )
        assertTrue(tryConsumeVisible(sessionA, active = true, entry = recapturedA))
        assertEquals(setOf(lateA.key), unreadKeys)
        assertFalse(markers.marked(markKeyA))
    }

    @Test
    fun unreadResultsForSessionFiltersByUnreadAndQualifiedSessionKeys() {
        val targetUnread = sampleResult(task = "t-1", profile = "alpha", owner = "sid-1")
        val targetRead = sampleResult(task = "t-2", profile = "alpha", owner = "sid-1").copy(unread = false)
        val otherSession = sampleResult(task = "t-3", profile = "alpha", owner = "sid-2")
        val otherProfile = sampleResult(task = "t-4", profile = "beta", owner = "sid-1")
        val groupResult = sampleResult(task = "t-5", kind = ResultKind.Group, profile = "alpha", owner = "sid-1")
        val all = listOf(targetUnread, targetRead, otherSession, otherProfile, groupResult)

        assertEquals(emptyList<TaskResult>(), unreadResultsForSession(emptySet(), all))
        assertEquals(
            listOf(targetUnread),
            unreadResultsForSession(setOf(profileSessionKey("alpha", "sid-1")), all),
        )
    }

    @Test
    fun pendingGroupsForReturnsDistinctGroupsOnlyInMinimalMode() {
        val roomA = sampleRoom(keyId = "room-a")
        val roomB = sampleRoom(keyId = "room-b")
        val firstA = InboxTarget.Group(room = roomA)
        val duplicateA = InboxTarget.Group(room = roomA, pendingSend = true)
        val targetB = InboxTarget.Group(room = roomB)
        val items =
            listOf(
                InboxItem("a1", "Group A", "", firstA),
                InboxItem("p", "Prompt", "", InboxTarget.Prompt("s1")),
                InboxItem("a2", "Group A", "", duplicateA),
                InboxItem("d", "Dir", "", InboxTarget.Directory(sampleDirectory())),
                InboxItem("b1", "Group B", "", targetB),
            )

        assertEquals(emptyList<InboxTarget.Group>(), pendingGroupsFor(items, minimal = false))
        assertEquals(listOf(firstA, targetB), pendingGroupsFor(items, minimal = true))
    }
}
