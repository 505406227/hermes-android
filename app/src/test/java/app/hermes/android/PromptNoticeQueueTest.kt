package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class PromptNoticeQueueTest {
    private fun notice(section: String) =
        PrivatePromptNotice(
            "lab",
            "demo-session",
            InboxTarget.Prompt("open-session", 123L, section),
            "request-$section",
            0L,
        )

    private val approval = notice("approval:one")
    private val clarify = notice("clarify:two")
    private val published = mutableListOf<String>()
    private val removed = mutableListOf<String>()
    private val queue = PromptNoticeQueue({ token, _ -> published.add(token) }, { removed.add(it) })

    private fun awaiting(
        key: String,
        native: Boolean,
    ) = SessionState(key).apply {
        botProfile = "lab"
        sessionId = "session-$key"
        live =
            LiveTurn("submit-$key").also { turn ->
                if (native) turn.native = NativeTurnStream(NativeCheckpoint("epoch", 0, "turn"))
                turn.parts = listOf(Part.Approval("question", "private", "", listOf("once", "deny")))
            }
    }

    @Test fun openingAWithdrawsOnlyItsReadAlertWithoutResolvingItOrConsumingTheNextQuestion() {
        val markers = MessageReadState(ChatReadingPositionStoreTest.InMemoryReadingPrefs(), "owner")
        val a = awaiting("a", true)
        val b = awaiting("b", false)

        fun active() = privatePromptNotices(listOf(a, b), { true }, { _, _ -> false }, markers::hasRead)
        queue.refresh(emptySet(), background = false)
        queue.refresh(active(), background = true)
        val old = published.toList()
        assertEquals(2, old.size)
        val entry =
            ConversationReads.Entry(
                a,
                privateEntrySnapshot(a, null, emptyList(), markers::marked, markers::hasRead),
            )
        val turn = requireNotNull(a.live)
        turn.parts = turn.parts + Part.Clarify("later", emptyList(), false)
        markers.read(entry.snapshot.notices)
        queue.refresh(active(), background = true)
        assertEquals(listOf(old.first()), removed)
        assertEquals(3, published.size)
        assertEquals("b", queue.take(old.last(), active())?.target?.sessionKey)
        assertEquals("clarify:later", queue.take(published.last(), active())?.target?.section)
        assertTrue(turn.parts.all { it.pendingQuestionOrApproval() })
        assertTrue(b.messageRequests().single().key !in entry.snapshot.notices)
        markers.read(b.messageRequests().map { it.key })
        assertEquals("a", active().single().target.sessionKey)
    }

    @Test fun aPermissionRoundTripOrReplacementWithTheSameKeyInvalidatesTheTap() {
        val a = awaiting("a", false)
        val entry = ConversationReads.Entry(a, UnreadSnapshot())
        assertTrue(entry.matches(a))
        assertFalse(entry.matches(awaiting("a", false)))
        a.holdForAccessLoss()
        a.live = awaiting("a", false).live
        assertFalse(entry.matches(a))
    }

    @Test fun noOldOrForegroundReplayAndAOneTimeHandlePerBackgroundRequest() {
        queue.refresh(setOf(approval), background = true)
        queue.refresh(setOf(approval, clarify), background = false)
        assertTrue(published.isEmpty())
        queue.refresh(setOf(approval, clarify), background = true)
        assertEquals(1, published.size)
        val deferredToken = published.single()
        assertEquals(UUID.fromString(deferredToken).toString(), deferredToken)
        queue.refresh(emptySet(), background = false)
        queue.refresh(setOf(approval, clarify), background = true)
        assertEquals(1, published.size)
        val next = approval.copy(requestKey = "next")
        val other = clarify.copy(requestKey = "other")
        queue.refresh(setOf(next, other), background = true)
        queue.refresh(setOf(next, other), background = true)
        assertEquals(3, published.size)
        assertEquals(3, published.toSet().size)
        for (token in published) assertEquals(UUID.fromString(token).toString(), token)
        assertNull(queue.take("open-session", setOf(approval)))
        val token = published[1]
        assertEquals(next, queue.take(token, setOf(next)))
        assertNull(queue.take(token, setOf(next)))
        queue.refresh(emptySet(), background = false)
        assertEquals(published, removed)
        assertNull(queue.take(published.last(), setOf(other)))
    }

    @Test fun replacingARequestOrLosingAndRegainingPermissionCancelsTheOriginalTap() {
        queue.refresh(emptySet(), background = false)
        queue.refresh(setOf(approval), background = true)
        val replacement = approval.copy(requestKey = "new-admission")
        queue.refresh(setOf(replacement), background = true)
        assertEquals(2, published.size)
        assertNull(queue.take(published.first(), setOf(approval)))
        val regained = replacement.copy(accessRevision = 1)
        queue.refresh(setOf(regained), background = true)
        assertEquals(published, removed)
        assertNull(queue.take(published.last(), setOf(regained)))
        assertEquals(2, published.size)
    }

    @Test fun staleTokensDoNotCrossAccountsBotsSessionsOrChangedTurns() {
        for (wrong in listOf(
            approval.copy(profile = "different"),
            approval.copy(sessionId = "different"),
            approval.copy(accessRevision = 1),
            approval.copy(requestKey = "different"),
            approval.copy(target = approval.target.copy(startedAt = 124)),
            clarify,
        )) {
            queue.clear()
            queue.refresh(emptySet(), background = false)
            queue.refresh(setOf(approval), background = true)
            val token = published.last()
            assertNull(queue.take(token, setOf(wrong)))
        }
        queue.clear()
        queue.refresh(emptySet(), background = false)
        queue.refresh(setOf(approval), background = true)
        queue.clear()
        assertNull(queue.take(published.last(), setOf(approval)))
        assertEquals(published, removed)
        assertFalse(approval.toString().contains("lab"))
        assertFalse(approval.toString().contains("session"))
    }

    @Test fun replacingTheLiveRouteBetweenSnapshotsCannotReopenAQuestion() {
        val session = awaiting("a", false)
        val routes = PhoneProfileGrants()

        fun visible() = privatePromptNotices(listOf(session), { true }, { _, _ -> false }, route = routes::capture)
        queue.refresh(emptySet(), background = false)
        queue.refresh(visible(), background = true)
        val old = published.single()
        routes.retain(emptyList())
        routes.retain(listOf("lab"))
        assertNull(queue.take(old, visible()))
        queue.refresh(visible(), background = true)
        assertEquals(listOf(old), published)
    }

    @Test fun disabledChannelNeverCreatesAnOpenableToken() {
        val disabled =
            PromptNoticeQueue({ token, _ ->
                published += token
                false
            }, { removed += it })
        disabled.refresh(emptySet(), background = true)
        disabled.refresh(setOf(approval), background = true)
        assertEquals(published, removed)
        assertNull(disabled.take(published.single(), setOf(approval)))
    }

    @Test fun unreadNewForegroundRequestNotifiesOnceWhenMovingToBackground() {
        val markers = MessageReadState(ChatReadingPositionStoreTest.InMemoryReadingPrefs(), "owner")
        val session = awaiting("fg", true)

        fun active() = privatePromptNotices(listOf(session), { true }, { _, _ -> false }, markers::hasRead)
        queue.refresh(emptySet(), background = false)
        queue.refresh(active(), background = false)
        queue.refresh(active(), background = false)
        assertTrue(published.isEmpty())

        queue.refresh(active(), background = true)
        assertEquals(1, published.size)
        val token = published.single()
        assertEquals(UUID.fromString(token).toString(), token)

        // Staying in background or cycling foreground/background never replays the same request.
        queue.refresh(active(), background = true)
        queue.refresh(active(), background = false)
        queue.refresh(active(), background = true)
        assertEquals(1, published.size)
        assertEquals("fg", queue.take(token, active())?.target?.sessionKey)
        assertNull(queue.take(token, active()))
    }

    @Test fun readResolvedBaselineReconnectPermissionRoundTripAndExpiredNeverReplayOnBackground() {
        val markers = MessageReadState(ChatReadingPositionStoreTest.InMemoryReadingPrefs(), "owner")
        val baselineSession = awaiting("base", true)
        val readSession = awaiting("read", true)
        val resolvedSession = awaiting("resolved", true)
        val permSession = awaiting("perm", true)
        val routeSession = awaiting("route", true)
        val expiredSession = awaiting("expired", true)
        val routes = PhoneProfileGrants().apply { retain(listOf("lab")) }

        // Baseline present before first observation never notifies on backgrounding.
        queue.refresh(privatePromptNotices(listOf(baselineSession), { true }, { _, _ -> false }, markers::hasRead), background = false)
        val allNew =
            privatePromptNotices(
                listOf(baselineSession, readSession, resolvedSession, permSession, routeSession, expiredSession),
                { true },
                { _, _ -> false },
                markers::hasRead,
                route = { routes.capture("lab") },
            )
        queue.refresh(allNew, background = false)
        assertTrue(published.isEmpty())

        // Read, resolved, expired, permission round-trip, and route revocation before backgrounding.
        markers.read(readSession.messageRequests().map { it.key })
        resolvedSession.live = null
        expiredSession.live = null
        val permLive = permSession.live
        permSession.holdForAccessLoss()
        permSession.live = permLive
        routes.retain(emptyList())
        routes.retain(listOf("lab"))
        val afterEvents =
            privatePromptNotices(
                listOf(baselineSession, readSession, resolvedSession, permSession, routeSession, expiredSession),
                { true },
                { _, _ -> false },
                markers::hasRead,
                route = { routes.capture("lab") },
            )
        queue.refresh(afterEvents, background = false)
        queue.refresh(afterEvents, background = true)
        assertTrue(published.isEmpty())

        // Reconnect / reappearing read or expired request still never replays.
        val reappeared =
            privatePromptNotices(
                listOf(baselineSession, readSession, permSession, routeSession),
                { true },
                { _, _ -> false },
                hasRead = { false },
                route = { routes.capture("lab") },
            )
        queue.refresh(reappeared, background = true)
        assertTrue(published.isEmpty())
    }

    @Test fun mutedOrDisabledChannelOnForegroundToBackgroundDoesNotReplayWhenReenabled() {
        var allowPublish = false
        val attempts = mutableListOf<String>()
        val gated =
            PromptNoticeQueue(
                publish = { token, _ ->
                    attempts += token
                    allowPublish
                },
                cancel = { removed += it },
            )
        gated.refresh(emptySet(), background = false)
        gated.refresh(setOf(approval), background = false)
        assertTrue(attempts.isEmpty())

        gated.refresh(setOf(approval), background = true)
        assertEquals(1, attempts.size)
        assertNull(gated.take(attempts.single(), setOf(approval)))

        // Re-enabling the channel must not replay the already-attempted request.
        allowPublish = true
        gated.refresh(setOf(approval), background = false)
        gated.refresh(setOf(approval), background = true)
        assertEquals(1, attempts.size)
        assertNull(gated.take(attempts.single(), setOf(approval)))
    }

    @Test fun bubbleOpenDefersAlertAndClosingBubbleNotifiesOnceWithoutReplayingOtherOrReadItems() {
        val markers = MessageReadState(ChatReadingPositionStoreTest.InMemoryReadingPrefs(), "owner")
        val bubbleSession = awaiting("bubble", true)
        val readBubbleSession = awaiting("bubble-read", true)
        val otherSession = awaiting("other", true)

        fun active() =
            privatePromptNotices(
                listOf(bubbleSession, readBubbleSession, otherSession),
                { true },
                { _, _ -> false },
                markers::hasRead,
            )
        queue.refresh(emptySet(), background = true)
        queue.refresh(
            active(),
            background = true,
            visibleSessionKeys = setOf("bubble", "bubble-read"),
        )
        // Other background session alerts immediately; both visible bubble sessions are deferred.
        assertEquals(1, published.size)
        val otherToken = published.single()
        assertEquals("other", queue.take(otherToken, active())?.target?.sessionKey)

        // Read bubble-read before closing the bubble.
        markers.read(readBubbleSession.messageRequests().map { it.key })
        queue.refresh(
            active(),
            background = true,
            visibleSessionKeys = setOf("bubble", "bubble-read"),
        )
        assertEquals(1, published.size)

        // Closing the bubble alerts only the remaining unread bubble session once.
        queue.refresh(active(), background = true, visibleSessionKeys = emptySet())
        assertEquals(2, published.size)
        val bubbleToken = published.last()
        assertEquals("bubble", queue.take(bubbleToken, active())?.target?.sessionKey)

        // Re-entering background or cycling visibility never replays either item.
        queue.refresh(active(), background = true, visibleSessionKeys = setOf("bubble"))
        queue.refresh(active(), background = true, visibleSessionKeys = emptySet())
        assertEquals(2, published.size)
    }

    @Test fun backgroundArrivalSurvivesRecreateRebindSameIdReplayAndRetractsCleanly() {
        val initialPublished = mutableListOf<String>()
        val initialCancelled = mutableListOf<String>()
        val scope = PromptNoticeSessionScope("acct-a", chatAuthGeneration = 3, gatewayAuthGeneration = 7L)
        PromptNoticeSessionRegistry.clear()
        try {
            val first =
                PromptNoticeSessionRegistry.acquireOrRebind(
                    scope,
                    publish = { token, _ -> initialPublished.add(token) },
                    cancel = { initialCancelled.add(it) },
                )
            assertFalse(first.rebound)
            first.queue.refresh(emptySet(), background = true)
            first.queue.refresh(setOf(approval), background = true)
            assertEquals(1, initialPublished.size)
            val originalToken = initialPublished.single()

            // Simulate Activity recreate: rebind same scope without double-alerting if still posted.
            val reboundPublished = mutableListOf<String>()
            val reboundCancelled = mutableListOf<String>()
            val second =
                PromptNoticeSessionRegistry.acquireOrRebind(
                    scope,
                    publish = { token, _ -> reboundPublished.add(token) },
                    cancel = { reboundCancelled.add(it) },
                )
            assertTrue(second.rebound)
            assertTrue(second.queue === first.queue)
            val silentRepublished = mutableListOf<String>()
            second.queue.restoreMissingVisible(
                now = setOf(approval),
                background = true,
                isStillPosted = { it == originalToken },
                republishSilent = { token, _ ->
                    silentRepublished.add(token)
                    true
                },
            )
            assertTrue(silentRepublished.isEmpty())
            assertTrue(reboundPublished.isEmpty())

            // Same-ID replay does not alert again.
            second.queue.refresh(setOf(approval), background = true)
            assertTrue(reboundPublished.isEmpty())

            // Missing notification after recreate silently republishes the same token once.
            second.queue.restoreMissingVisible(
                now = setOf(approval),
                background = true,
                isStillPosted = { false },
                republishSilent = { token, _ ->
                    silentRepublished.add(token)
                    true
                },
            )
            assertEquals(listOf(originalToken), silentRepublished)
            assertTrue(reboundPublished.isEmpty())

            // If silent republish fails, the unshown token is dropped from posted.
            second.queue.restoreMissingVisible(
                now = setOf(approval),
                background = true,
                isStillPosted = { false },
                republishSilent = { _, _ -> false },
            )
            assertNull(second.queue.take(originalToken, setOf(approval)))

            // Re-publish a new request, then retract it and confirm cancel fires immediately.
            val next = clarify.copy(requestKey = "bg-retract-2")
            second.queue.refresh(setOf(next), background = true)
            assertEquals(1, reboundPublished.size)
            val secondToken = reboundPublished.single()
            second.queue.refresh(emptySet(), background = true)
            assertEquals(listOf(originalToken, secondToken), reboundCancelled)
            assertNull(second.queue.take(secondToken, setOf(next)))
        } finally {
            PromptNoticeSessionRegistry.clear()
        }
    }

    @Test fun mutedOrRevokedNotificationsCancelPostedTokensImmediatelyAndNeverReplay() {
        queue.refresh(emptySet(), background = true)
        queue.refresh(setOf(approval), background = true, canNotify = true)
        assertEquals(1, published.size)
        val firstToken = published.single()

        // Revoking/muting cancels already-posted token immediately.
        queue.refresh(setOf(approval), background = true, canNotify = false)
        assertEquals(listOf(firstToken), removed)
        assertNull(queue.take(firstToken, setOf(approval)))

        // New arrival while muted is suppressed and marked handled.
        val mutedArrival = clarify.copy(requestKey = "muted-arrival")
        queue.refresh(setOf(approval, mutedArrival), background = true, canNotify = false)
        assertEquals(1, published.size)

        // Restoring permission never replays either the cancelled token or the muted arrival.
        queue.refresh(setOf(approval, mutedArrival), background = true, canNotify = true)
        assertEquals(1, published.size)

        // Deferred foreground item that moves to background while muted also never replays later.
        val fgDeferred = notice("clarify:deferred-muted").copy(requestKey = "deferred-muted")
        queue.refresh(setOf(approval, mutedArrival, fgDeferred), background = false, canNotify = true)
        assertEquals(1, published.size)
        queue.refresh(setOf(approval, mutedArrival, fgDeferred), background = true, canNotify = false)
        queue.refresh(setOf(approval, mutedArrival, fgDeferred), background = true, canNotify = true)
        assertEquals(1, published.size)
    }

    @Test fun promptNoticeSessionRegistryRebindsSameScopeAndClearsOnScopeChange() {
        val cancelledA = mutableListOf<String>()
        val publishedA = mutableListOf<String>()
        val scopeA = PromptNoticeSessionScope("acct-a", chatAuthGeneration = 1, gatewayAuthGeneration = 10L)
        val scopeB = PromptNoticeSessionScope("acct-b", chatAuthGeneration = 1, gatewayAuthGeneration = 10L)
        PromptNoticeSessionRegistry.clear()
        try {
            val first =
                PromptNoticeSessionRegistry.acquireOrRebind(
                    scopeA,
                    publish = { token, _ -> publishedA.add(token) },
                    cancel = { cancelledA.add(it) },
                )
            assertFalse(first.rebound)
            first.queue.refresh(emptySet(), background = true)
            first.queue.refresh(setOf(approval), background = true)
            val tokenA = publishedA.single()

            val rebound =
                PromptNoticeSessionRegistry.acquireOrRebind(
                    scopeA,
                    publish = { token, _ -> publishedA.add(token) },
                    cancel = { cancelledA.add(it) },
                )
            assertTrue(rebound.rebound)
            assertTrue(rebound.queue === first.queue)
            assertTrue(cancelledA.isEmpty())

            // Switching scope clears the previous queue and cancels its posted token.
            val switched =
                PromptNoticeSessionRegistry.acquireOrRebind(
                    scopeB,
                    publish = { _, _ -> true },
                    cancel = {},
                )
            assertFalse(switched.rebound)
            assertFalse(switched.queue === first.queue)
            assertEquals(listOf(tokenA), cancelledA)

            // Clearing a stale scope does not clear the newly active scope.
            assertFalse(PromptNoticeSessionRegistry.clear(scopeA))
            assertTrue(PromptNoticeSessionRegistry.clear(scopeB))
        } finally {
            PromptNoticeSessionRegistry.clear()
        }
    }

    @Test fun coldRecreateNotReadyReattachSameIdReplayDismissNullCheckAndOwnerGuard() {
        val cancelled = mutableListOf<String>()
        val scope = PromptNoticeSessionScope("acct-r", chatAuthGeneration = 0, gatewayAuthGeneration = 5L)
        PromptNoticeSessionRegistry.clear()
        try {
            val firstPublished = mutableListOf<String>()
            val first =
                PromptNoticeSessionRegistry.acquireOrRebind(
                    scope,
                    publish = { token, _ -> firstPublished.add(token) },
                    cancel = { cancelled.add(it) },
                )
            first.queue.refresh(emptySet(), background = true)
            first.queue.refresh(setOf(approval), background = true)
            val originalToken = firstPublished.single()

            // Cold recreate emits empty pending() before directory/session restore finishes: keep token.
            val second =
                PromptNoticeSessionRegistry.acquireOrRebind(
                    scope,
                    publish = { _, _ -> error("must not loudly republish on recreate") },
                    cancel = { cancelled.add(it) },
                )
            assertTrue(second.rebound)
            second.queue.restoreMissingVisible(
                now = emptySet(),
                background = true,
                canNotify = true,
                snapshotReady = false,
                isStillPosted = { error("must not probe before ready") },
                republishSilent = { _, _ -> error("must not republish before ready") },
            )
            second.queue.refresh(emptySet(), background = true, canNotify = true, snapshotReady = false)
            assertTrue(cancelled.isEmpty())
            assertTrue(second.queue.hasPosted(originalToken))

            // Stale binding cannot unbind or clear the newer active binding for the same scope.
            assertFalse(PromptNoticeSessionRegistry.unbind(scope, first.bindingId) { error("stale unbind") })
            assertFalse(PromptNoticeSessionRegistry.clear(scope, first.bindingId))
            assertTrue(second.queue.hasPosted(originalToken))

            // Session still reattaching keeps token alive even after snapshotReady turns true.
            val reattaching = mapOf(approval.target.sessionKey to approval.accessRevision)
            assertFalse(
                second.queue.restoreMissingVisible(
                    now = emptySet(),
                    background = true,
                    snapshotReady = true,
                    reattachingSessionRevisions = reattaching,
                    isStillPosted = { true },
                    republishSilent = { _, _ -> error("must not republish while reattaching") },
                ),
            )
            assertTrue(cancelled.isEmpty())
            assertTrue(second.queue.hasPosted(originalToken))
            assertTrue(second.queue.hasPostedMatchingReattach(reattaching))

            // Stale accessRevision (e.g., after holdForAccessLoss) does not protect the old token.
            val staleReattach = mapOf(approval.target.sessionKey to approval.accessRevision + 1L)
            assertFalse(second.queue.hasPostedMatchingReattach(staleReattach))
            val revCheckCancelled = mutableListOf<String>()
            val revCheckPublished = mutableListOf<String>()
            val revQueue = PromptNoticeQueue({ t, _ -> revCheckPublished.add(t) }, { revCheckCancelled.add(it) })
            revQueue.refresh(emptySet(), background = true)
            revQueue.refresh(setOf(approval), background = true)
            revQueue.refresh(
                now = emptySet(),
                background = true,
                snapshotReady = true,
                reattachingSessionRevisions = staleReattach,
            )
            assertEquals(revCheckPublished, revCheckCancelled)

            // isStillPosted returning null skips republish and signals hasUnchecked = true.
            assertTrue(
                second.queue.restoreMissingVisible(
                    now = setOf(approval),
                    background = true,
                    snapshotReady = true,
                    isStillPosted = { null },
                    republishSilent = { _, _ -> error("must not republish on unknown notification state") },
                ),
            )
            assertTrue(cancelled.isEmpty())
            assertTrue(second.queue.hasPosted(originalToken))

            // Same-ID replay with refreshed startedAt swaps silently without audible alert.
            val replayed = approval.copy(target = approval.target.copy(startedAt = 999L))
            val silentTokens = mutableListOf<String>()
            assertFalse(
                second.queue.restoreMissingVisible(
                    now = setOf(replayed),
                    background = true,
                    snapshotReady = true,
                    isStillPosted = { true },
                    republishSilent = { token, notice ->
                        assertEquals(replayed, notice)
                        silentTokens.add(token)
                        true
                    },
                ),
            )
            assertEquals(listOf(originalToken), cancelled)
            assertEquals(1, silentTokens.size)
            val replayedToken = silentTokens.single()
            assertTrue(second.queue.hasPosted(replayedToken))

            // User-dismissed token is never re-posted on subsequent recreate.
            second.queue.markDismissed(replayedToken)
            assertFalse(second.queue.hasPosted(replayedToken))
            second.queue.restoreMissingVisible(
                now = setOf(replayed),
                background = true,
                snapshotReady = true,
                isStillPosted = { false },
                republishSilent = { _, _ -> error("dismissed alert must not repost") },
            )

            // Mute/revoke during not-ready recreate still cancels immediately.
            val mutePublished = mutableListOf<String>()
            val muteCancelled = mutableListOf<String>()
            val muteQueue = PromptNoticeQueue({ t, _ -> mutePublished.add(t) }, { muteCancelled.add(it) })
            muteQueue.refresh(emptySet(), background = true)
            muteQueue.refresh(setOf(clarify), background = true)
            muteQueue.restoreMissingVisible(
                now = emptySet(),
                background = true,
                canNotify = false,
                snapshotReady = false,
                isStillPosted = { true },
                republishSilent = { _, _ -> true },
            )
            assertEquals(mutePublished, muteCancelled)
            assertFalse(muteQueue.hasPosted(mutePublished.single()))
        } finally {
            PromptNoticeSessionRegistry.clear()
        }
    }

    @Test fun failedPublishCancelsHandleAndRestoreGuardsConcurrentMuteAndDismiss() {
        val cancelled = mutableListOf<String>()
        val attempts = mutableListOf<String>()
        val failQueue =
            PromptNoticeQueue(
                publish = { token, _ ->
                    attempts.add(token)
                    false
                },
                cancel = { cancelled.add(it) },
            )
        failQueue.refresh(emptySet(), background = true)
        failQueue.refresh(setOf(approval), background = true)
        assertEquals(attempts, cancelled)

        // Concurrent mute (snapshotReady = false, canNotify = false) during missingCheck cancels safely.
        val livePublished = mutableListOf<String>()
        val liveCancelled = mutableListOf<String>()
        lateinit var raceQueue: PromptNoticeQueue
        raceQueue =
            PromptNoticeQueue(
                publish = { token, _ -> livePublished.add(token) },
                cancel = { liveCancelled.add(it) },
            )
        raceQueue.refresh(emptySet(), background = true)
        raceQueue.refresh(setOf(approval), background = true)
        val liveToken = livePublished.single()
        var republished = false
        raceQueue.restoreMissingVisible(
            now = setOf(approval),
            background = true,
            isStillPosted = {
                raceQueue.refresh(emptySet(), background = true, canNotify = false, snapshotReady = false)
                false
            },
            republishSilent = { _, _ ->
                republished = true
                true
            },
        )
        assertFalse(republished)
        assertEquals(listOf(liveToken), liveCancelled)
        assertFalse(raceQueue.hasPosted(liveToken))

        // Concurrent dismiss during missingCheck must not republish or orphan a dismissed token.
        val dismissPublished = mutableListOf<String>()
        val dismissCancelled = mutableListOf<String>()
        lateinit var dismissQueue: PromptNoticeQueue
        dismissQueue =
            PromptNoticeQueue(
                publish = { token, _ -> dismissPublished.add(token) },
                cancel = { dismissCancelled.add(it) },
            )
        dismissQueue.refresh(emptySet(), background = true)
        dismissQueue.refresh(setOf(approval), background = true)
        val dismissToken = dismissPublished.single()
        var dismissedRepublished = false
        dismissQueue.restoreMissingVisible(
            now = setOf(approval),
            background = true,
            isStillPosted = {
                dismissQueue.markDismissed(dismissToken)
                false
            },
            republishSilent = { _, _ ->
                dismissedRepublished = true
                true
            },
        )
        assertFalse(dismissedRepublished)
        assertFalse(dismissQueue.hasPosted(dismissToken))

        // Foreground same-ID replay matches via takeMatching once, then rejects subsequent reuse and clear().
        val fgPublished = mutableListOf<String>()
        val fgCancelled = mutableListOf<String>()
        val fgQueue = PromptNoticeQueue({ t, _ -> fgPublished.add(t) }, { fgCancelled.add(it) })
        fgQueue.refresh(emptySet(), background = true)
        fgQueue.refresh(setOf(approval), background = true)
        val fgToken = fgPublished.single()
        val fgTap = requireNotNull(fgQueue.captureTap(fgToken))
        val replayed = approval.copy(target = approval.target.copy(startedAt = 777L))
        fgQueue.restoreMissingVisible(
            now = setOf(replayed),
            background = false,
            snapshotReady = true,
            isStillPosted = { true },
            republishSilent = { _, _ -> error("foreground replay should not republish") },
        )
        assertEquals(listOf(fgToken), fgCancelled)
        assertEquals(replayed, fgQueue.takeMatching(fgToken, fgTap, setOf(replayed)))
        assertNull(fgQueue.takeMatching(fgToken, fgTap, setOf(replayed)))

        // Direct branch matches same-ID replay before restoreMissingVisible runs.
        val prePublished = mutableListOf<String>()
        val preCancelled = mutableListOf<String>()
        val preQueue = PromptNoticeQueue({ t, _ -> prePublished.add(t) }, { preCancelled.add(it) })
        preQueue.refresh(emptySet(), background = true)
        preQueue.refresh(setOf(approval), background = true)
        val preToken = prePublished.single()
        val preTap = requireNotNull(preQueue.captureTap(preToken))
        assertEquals(replayed, preQueue.takeMatching(preToken, preTap, setOf(replayed)))
        assertEquals(listOf(preToken), preCancelled)

        // Dismissed or revoked-then-restored tokens must be rejected by takeMatching.
        val rejectPublished = mutableListOf<String>()
        val rejectQueue = PromptNoticeQueue({ t, _ -> rejectPublished.add(t) }, {})
        rejectQueue.refresh(emptySet(), background = true)
        rejectQueue.refresh(setOf(approval), background = true)
        val dismissedTapToken = rejectPublished.single()
        val dismissedTap = requireNotNull(rejectQueue.captureTap(dismissedTapToken))
        rejectQueue.markDismissed(dismissedTapToken)
        assertNull(rejectQueue.takeMatching(dismissedTapToken, dismissedTap, setOf(approval)))

        rejectQueue.refresh(setOf(clarify), background = true)
        val revokeTapToken = rejectPublished.last()
        val revokeTap = requireNotNull(rejectQueue.captureTap(revokeTapToken))
        rejectQueue.refresh(emptySet(), background = true, canNotify = false)
        rejectQueue.refresh(setOf(clarify), background = true, canNotify = true)
        assertNull(rejectQueue.takeMatching(revokeTapToken, revokeTap, setOf(clarify)))

        // Clear invalidates prior tap snapshot atomically.
        rejectQueue.refresh(setOf(approval.copy(requestKey = "after-revoke")), background = true)
        val clearTapToken = rejectPublished.last()
        val clearTap = requireNotNull(rejectQueue.captureTap(clearTapToken))
        rejectQueue.clear()
        assertNull(rejectQueue.takeMatching(clearTapToken, clearTap, setOf(approval.copy(requestKey = "after-revoke"))))

        // Background silent-replace alias: match once, cancel newToken, reject reuse/dismiss/fail.
        val aliasPublished = mutableListOf<String>()
        val aliasCancelled = mutableListOf<String>()
        val aliasQueue = PromptNoticeQueue({ t, _ -> aliasPublished.add(t) }, { aliasCancelled.add(it) })
        aliasQueue.refresh(emptySet(), background = true)
        aliasQueue.refresh(setOf(approval), background = true)
        val oldAliasToken = aliasPublished.single()
        val oldAliasTap = requireNotNull(aliasQueue.captureTap(oldAliasToken))
        var newAliasToken = ""
        aliasQueue.restoreMissingVisible(
            now = setOf(replayed),
            background = true,
            snapshotReady = true,
            isStillPosted = { true },
            republishSilent = { token, _ ->
                newAliasToken = token
                true
            },
        )
        assertEquals(listOf(oldAliasToken), aliasCancelled)
        assertEquals(replayed, aliasQueue.takeMatching(oldAliasToken, oldAliasTap, setOf(replayed)))
        assertEquals(listOf(oldAliasToken, newAliasToken), aliasCancelled)
        assertNull(aliasQueue.takeMatching(oldAliasToken, oldAliasTap, setOf(replayed)))

        // Failed silent-replace republish drops alias; dismiss on old/new token rejects alias tap.
        aliasQueue.refresh(setOf(clarify), background = true)
        val failOld = aliasPublished.last()
        val failTap = requireNotNull(aliasQueue.captureTap(failOld))
        val clarifyReplay = clarify.copy(target = clarify.target.copy(startedAt = 888L))
        aliasQueue.restoreMissingVisible(
            now = setOf(clarifyReplay),
            background = true,
            snapshotReady = true,
            isStillPosted = { true },
            republishSilent = { _, _ -> false },
        )
        assertNull(aliasQueue.takeMatching(failOld, failTap, setOf(clarifyReplay)))

        val dismissOld = clarify.copy(requestKey = "alias-dismiss")
        val dismissOldReplay = dismissOld.copy(target = dismissOld.target.copy(startedAt = 999L))
        aliasQueue.refresh(setOf(dismissOld), background = true)
        val dmOldToken = aliasPublished.last()
        val dmOldTap = requireNotNull(aliasQueue.captureTap(dmOldToken))
        var dmNewToken = ""
        aliasQueue.restoreMissingVisible(
            now = setOf(dismissOldReplay),
            background = true,
            snapshotReady = true,
            isStillPosted = { true },
            republishSilent = { token, _ ->
                dmNewToken = token
                true
            },
        )
        aliasQueue.markDismissed(dmNewToken)
        assertNull(aliasQueue.takeMatching(dmOldToken, dmOldTap, setOf(dismissOldReplay)))
    }

    @Test fun freshQueueNonEmptyFirstFrameAlertsOnlyVerifiableFreshRequestsWithoutReplayingOldReadOrMuted() {
        val observedSince = PromptArrivalClock.current()
        val oldSession = awaiting("old-base", native = true)
        val freshBgSession = awaiting("fresh-bg", native = true)
        requireNotNull(freshBgSession.live).markLivePromptArrival("approval:question")
        val markers = MessageReadState(ChatReadingPositionStoreTest.InMemoryReadingPrefs(), "owner")

        fun active() =
            privatePromptNotices(
                listOf(oldSession, freshBgSession),
                { true },
                { _, _ -> false },
                markers::hasRead,
            )

        fun freshKeys() =
            freshPrivatePromptKeys(
                listOf(oldSession, freshBgSession),
                { true },
                { _, _ -> false },
                markers::hasRead,
                observedSince,
            )

        val firstPublished = mutableListOf<String>()
        val firstCancelled = mutableListOf<String>()
        val bgQueue = PromptNoticeQueue({ t, _ -> firstPublished.add(t) }, { firstCancelled.add(it) })
        // NO pre-fed emptySet(): non-empty first frame with both stale baseline and fresh live approval.
        bgQueue.refresh(active(), background = true, freshRequestKeys = freshKeys())
        assertEquals(1, firstPublished.size)
        val freshToken = firstPublished.single()
        val freshKey =
            bgQueue
                .captureTap(freshToken)
                ?.notice
                ?.target
                ?.sessionKey
        assertEquals("fresh-bg", freshKey)
        // Old baseline never rang yet remains discoverable in active().
        assertTrue(active().any { it.target.sessionKey == "old-base" })
        // Subsequent refresh never replays either request.
        bgQueue.refresh(active(), background = true, freshRequestKeys = freshKeys())
        assertEquals(1, firstPublished.size)
        // Retracting the fresh background approval cancels its token immediately.
        freshBgSession.live = null
        bgQueue.refresh(active(), background = true, freshRequestKeys = freshKeys())
        assertEquals(listOf(freshToken), firstCancelled)

        // Fresh approval on non-empty first frame inside foreground/bubble defers until background & bubble close.
        val since2 = PromptArrivalClock.current()
        val fgSession = awaiting("fresh-fg", native = true)
        requireNotNull(fgSession.live).markLivePromptArrival("approval:question")
        val readBeforeBg = awaiting("fresh-read", native = true)
        requireNotNull(readBeforeBg.live).markLivePromptArrival("approval:question")
        val mutedFresh = awaiting("fresh-muted", native = true)
        requireNotNull(mutedFresh.live).markLivePromptArrival("approval:question")

        fun active2() =
            privatePromptNotices(
                listOf(fgSession, readBeforeBg),
                { true },
                { _, _ -> false },
                markers::hasRead,
            )

        fun fresh2() =
            freshPrivatePromptKeys(
                listOf(fgSession, readBeforeBg),
                { true },
                { _, _ -> false },
                markers::hasRead,
                since2,
            )

        val fgPublished = mutableListOf<String>()
        val fgQueue = PromptNoticeQueue({ t, _ -> fgPublished.add(t) }, {})
        fgQueue.refresh(
            active2(),
            background = true,
            visibleSessionKeys = setOf("fresh-fg", "fresh-read"),
            freshRequestKeys = fresh2(),
        )
        assertTrue(fgPublished.isEmpty())
        markers.read(readBeforeBg.messageRequests().map { it.key })
        fgQueue.refresh(
            active2(),
            background = true,
            visibleSessionKeys = emptySet(),
            freshRequestKeys = fresh2(),
        )
        assertEquals(1, fgPublished.size)
        val fgKey =
            fgQueue
                .captureTap(fgPublished.single())
                ?.notice
                ?.target
                ?.sessionKey
        assertEquals("fresh-fg", fgKey)

        // Muted on first non-empty frame suppresses and never replays when re-enabled.
        val mutedPub = mutableListOf<String>()
        val mutedQueue = PromptNoticeQueue({ t, _ -> mutedPub.add(t) }, {})
        val mutedNow = privatePromptNotices(listOf(mutedFresh), { true }, { _, _ -> false })
        val mutedKeys =
            freshPrivatePromptKeys(
                listOf(mutedFresh),
                { true },
                { _, _ -> false },
                observedSinceSeq = since2,
            )
        mutedQueue.refresh(mutedNow, background = true, canNotify = false, freshRequestKeys = mutedKeys)
        mutedQueue.refresh(mutedNow, background = true, canNotify = true, freshRequestKeys = mutedKeys)
        assertTrue(mutedPub.isEmpty())
    }

    @Test fun parseDismissedPromptTokenAndSameRecreateIdentityRejectMismatches() {
        val id = "550e8400-e29b-41d4-a716-446655440000"
        val action = "app.hermes.android.DISMISS_PRIVATE_PROMPT"
        assertNull(parseDismissedPromptToken("wrong.action", "hermes-prompt://open/$id"))
        assertEquals(id, parseDismissedPromptToken(action, "hermes-prompt://open/$id"))
        assertNull(parseDismissedPromptToken(action, "hermes-handoff://open/$id"))
        assertNull(parseDismissedPromptToken(action, "hermes-prompt://other/$id"))
        assertNull(parseDismissedPromptToken(action, "hermes-prompt://open/$id?extra=1"))
        assertNull(parseDismissedPromptToken(action, "hermes-prompt://open/$id#frag"))
        assertNull(parseDismissedPromptToken(action, "hermes-prompt://open/$id/sub"))
        assertNull(parseDismissedPromptToken(action, "hermes-prompt://open/${id.uppercase()}"))
        assertNull(parseDismissedPromptToken(action, "hermes-prompt://open/not-a-uuid"))
        assertNull(parseDismissedPromptToken(action, null))

        // Distinct accessRevision, requestKey, sessionId, or section must not match sameRecreateIdentity.
        for (other in listOf(
            approval.copy(accessRevision = approval.accessRevision + 1L),
            approval.copy(requestKey = "different-key"),
            approval.copy(sessionId = "different-session"),
            approval.copy(target = approval.target.copy(section = "clarify:other")),
        )) {
            assertFalse(approval.sameRecreateIdentity(other))
        }
        assertTrue(approval.sameRecreateIdentity(approval.copy(target = approval.target.copy(startedAt = 555L))))
    }
}
