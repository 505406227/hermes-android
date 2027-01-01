package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryWindowInvariantTest {
    private val session =
        SessionState("fixture").apply {
            botProfile = "alpha"
            sessionId = "thread"
        }

    private val pending = ChatMsg("user", listOf(Part.Text("repeat")), localSubmissionId = "pending")

    private fun page(
        ids: List<Long>,
        more: Boolean,
        hidden: Set<Long> = emptySet(),
    ) = HistoryPage(
        ids.map {
            if (it in hidden) SessionMessage("hidden", "", serverId = it) else SessionMessage("user", "repeat", serverId = it)
        },
        more,
    )

    // Expected physical coverage is specified by each transcript, independently of the merge implementation.
    private fun checkWindow(
        raw: List<Long>,
        beginning: Boolean,
        visible: List<Long> = raw,
        waiting: Boolean = false,
    ) {
        assertEquals(raw.toSet(), session.knownRawServerIds)
        assertEquals(raw.size, session.serverLoaded)
        assertEquals(0, session.earlierRawNonIdCount)
        assertEquals(beginning, session.reachedBeginning)
        assertEquals(beginning, session.noMore)
        val expected: List<Long?> = if (waiting) visible + listOf(null) else visible
        assertEquals(expected, session.messages.map { it.serverId })
        assertEquals(if (waiting) listOf("pending") else emptyList<String>(), session.messages.mapNotNull { it.localSubmissionId })
    }

    @Test
    fun disconnectedTailReopensPagingAndBridgesMissingMiddleWithoutDroppingPendingInput() =
        runBlocking {
            session.applyLatestPage(page(listOf(10L, 20L), more = false))
            session.messages = session.messages + pending
            session.applyLatestPage(page(listOf(50L, 60L), more = true, hidden = setOf(50L)))
            checkWindow(listOf(50L, 60L), beginning = false, visible = listOf(60L), waiting = true)
            assertTrue(
                loadEarlierMessages(session) { _, offset ->
                    assertEquals(2, offset)
                    page(listOf(30L, 40L), more = true)
                },
            )
            assertTrue(
                loadEarlierMessages(session) { _, offset ->
                    assertEquals(4, offset)
                    page(listOf(10L, 20L), more = false)
                },
            )
            checkWindow(
                listOf(10L, 20L, 30L, 40L, 50L, 60L),
                beginning = true,
                visible = listOf(10L, 20L, 30L, 40L, 60L),
                waiting = true,
            )
        }

    @Test
    fun cachedPreviewAndSummaryRespectHiddenRowsInBothWireOrders() =
        runBlocking {
            val safe = SessionMessage("user", "allowed", serverId = 1L)
            val shadow = SessionMessage("user", "withdrawn", serverId = 2L)
            val hidden = SessionMessage("hidden", "", serverId = 2L)
            for (rows in listOf(listOf(safe, hidden, shadow), listOf(safe, shadow, hidden))) {
                val stamp = TranscriptFingerprint("thread", 1L, rows.size)
                val cache = SessionTranscriptCache(this) { _, _ -> SessionMessagesOutcome.Success(rows, false) }
                cache.load(stamp)
                val page = requireNotNull(cache.peek(stamp))
                assertEquals(listOf(1L), mapHistory(page.messages).map { it.serverId })
                assertEquals(1L, cache.summaries().getValue(stamp).serverId)
                session.applyLatestPage(page)
                checkWindow(listOf(1L, 2L), beginning = true, visible = listOf(1L))
            }
        }

    @Test
    fun authoritativeHiddenTailEvictsPreviouslyVisibleRowsAndDeletedIdsFromPreview() {
        session.applyLatestPage(page(listOf(1L, 2L, 4L, 7L, 9L), more = false))
        session.cachedPreview = session.messages
        repeat(2) {
            session.applyLatestPage(page(listOf(4L, 7L), more = true, hidden = setOf(4L, 7L)))
            checkWindow(listOf(1L, 2L, 4L, 7L), beginning = true, visible = listOf(1L, 2L))
            assertTrue(session.cachedPreview.none { it.serverId in setOf(4L, 7L, 9L) })
        }
        session.applyLatestPage(page(listOf(7L, 12L), more = true))
        checkWindow(listOf(1L, 2L, 4L, 7L, 12L), beginning = true, visible = listOf(1L, 2L, 7L, 12L))
    }

    @Test
    fun completeReplacementAndEmptyConfirmationRemoveObsoleteRowsButKeepInFlightSubmission() {
        session.applyLatestPage(page(listOf(1L, 2L, 4L, 5L), more = true))
        session.nativePending = NativeCheckpoint(maybeAccepted = true)
        session.messages = session.messages + pending
        session.applyLatestPage(page(listOf(2L, 4L), more = false))
        checkWindow(listOf(2L, 4L), beginning = true, waiting = true)
        session.applyLatestPage(page(emptyList(), more = false), clearConfirmedOnEmpty = true)
        checkWindow(emptyList(), beginning = true, waiting = true)
    }

    @Test
    fun hiddenOnlyMiddlePageCountsEvenWhenPaginationContinuesToFindAVisibleRow() =
        runBlocking {
            session.applyLatestPage(page(listOf(5L, 6L), more = true))
            val offsets = mutableListOf<Int>()
            assertTrue(
                loadEarlierMessages(session) { _, offset ->
                    offsets += offset
                    when (offset) {
                        2 -> page(listOf(3L, 4L), more = true, hidden = setOf(3L, 4L))
                        4 -> page(listOf(1L, 2L), more = false)
                        else -> error("Unexpected offset $offset")
                    }
                },
            )
            assertEquals(listOf(2, 4), offsets)
            checkWindow((1L..6L).toList(), beginning = true, visible = listOf(1L, 2L, 5L, 6L))
            session.applyLatestPage(page(listOf(6L, 7L), more = true))
            checkWindow((1L..7L).toList(), beginning = true, visible = listOf(1L, 2L, 5L, 6L, 7L))
        }

    @Test
    fun lateOlderPageCannotReconnectAnUnbridgedGapOrAssertFalseBeginning() =
        runBlocking {
            session.applyLatestPage(page(listOf(3L, 4L), more = true))
            val inserted =
                loadEarlierMessages(session) { _, offset ->
                    assertEquals(2, offset)
                    session.applyLatestPage(page(listOf(9L, 10L), more = true))
                    page(listOf(1L, 2L), more = false)
                }
            assertFalse(inserted)
            assertFalse(session.loadingMore)
            checkWindow(listOf(9L, 10L), beginning = false)
        }

    @Test
    fun oldFinallyAndReentrantLoadCannotUnlockNewRequestAfterRewind() =
        runBlocking {
            session.applyLatestPage(page(listOf(3L, 4L, 5L, 6L), more = true, hidden = setOf(4L)))
            val oldReply = CompletableDeferred<HistoryPage>()
            val newReply = CompletableDeferred<HistoryPage>()
            val old =
                async(start = CoroutineStart.UNDISPATCHED) {
                    loadEarlierMessages(session) { _, offset ->
                        assertEquals(4, offset)
                        oldReply.await()
                    }
                }
            assertTrue(session.loadingMore)
            session.applyLocalRewindState(targetMessageId = 5L, newHeadId = 4L)
            assertFalse(session.loadingMore)
            checkWindow(listOf(3L, 4L), beginning = false, visible = listOf(3L))
            val current =
                async(start = CoroutineStart.UNDISPATCHED) {
                    loadEarlierMessages(session) { _, offset ->
                        assertEquals(2, offset)
                        newReply.await()
                    }
                }
            assertTrue(session.loadingMore)
            oldReply.complete(page(listOf(1L, 2L), more = false))
            assertFalse(old.await())
            assertTrue(session.loadingMore)
            assertFalse(loadEarlierMessages(session) { _, _ -> error("Concurrent page read") })
            assertTrue(session.loadingMore)
            checkWindow(listOf(3L, 4L), beginning = false, visible = listOf(3L))
            newReply.complete(page(listOf(1L, 2L), more = false))
            assertTrue(current.await())
            assertFalse(session.loadingMore)
            checkWindow((1L..4L).toList(), beginning = true, visible = listOf(1L, 2L, 3L))
        }

    @Test
    fun replayingAnUnnumberedTailKeepsTheEarlierPageOnce() =
        runBlocking {
            val tail = HistoryPage(listOf(SessionMessage("user", "C"), SessionMessage("assistant", "D")), true)
            session.applyLatestPage(tail)
            assertTrue(
                loadEarlierMessages(session) { _, offset ->
                    assertEquals(2, offset)
                    HistoryPage(listOf(SessionMessage("user", "A"), SessionMessage("assistant", "B")), false)
                },
            )
            repeat(2) {
                session.applyLatestPage(tail)
                assertEquals(4, session.serverLoaded)
                assertEquals(listOf("A", "B", "C", "D"), session.messages.map { it.plainText })
                assertTrue(session.noMore)
            }
        }

    @Test
    fun hiddenPrefixStillCountsAsReachedAfterRewind() {
        session.applyLatestPage(page(listOf(2L, 4L, 5L), more = false, hidden = setOf(2L, 4L)))
        session.applyLocalRewindState(targetMessageId = 5L, newHeadId = 4L)
        checkWindow(listOf(2L, 4L), beginning = true, visible = emptyList())
    }

    @Test
    fun changingStoredTranscriptCannotBorrowRowsOrOffsetsFromTheOldOne() {
        session.applyLatestPage(page(listOf(1L, 2L, 3L), more = false))
        session.input = "unsent"
        session.useDirectoryTranscript("new-thread")
        session.applyLatestPage(page(listOf(100L, 110L), more = true))
        checkWindow(listOf(100L, 110L), beginning = false)
        assertEquals("unsent", session.input)
    }

    @Test
    fun sortedUniquePageAndDuplicateOutOfOrderPageProduceIdenticalWindowAndPreserveRichRow() {
        val sorted = (1L..5L).map { SessionMessage(if (it % 2L == 0L) "assistant" else "user", "msg-$it", serverId = it) }
        session.applyLatestPage(HistoryPage(sorted, hasMore = false))
        checkWindow(listOf(1L, 2L, 3L, 4L, 5L), beginning = true)
        val rich = session.messages[1].copy(parts = listOf(Part.Reasoning(0, "thought", 1L, true), Part.Text("msg-2")))
        session.messages = session.messages.toMutableList().apply { set(1, rich) }
        val refreshed =
            mergeHistoryWindow(
                fetched = listOf(session.messages[1].copy(parts = listOf(Part.Text("msg-2")))),
                local = session.messages,
                evictedServerIds = emptySet(),
                rawPageMinServerId = 2L,
                pageHasMore = true,
            )
        assertTrue(refreshed.messages.any { it.serverId == 2L && it.parts.any { part -> part is Part.Reasoning } })
        assertEquals(listOf(1L, 2L), refreshed.messages.map { it.serverId })
        assertEquals(2, refreshed.serverLoaded)
    }

    // JVM invariant only (not a real-device conclusion): an unordered 5-row page with duplicates
    // normalizes to the same history window as the ordered unique 5-row page.
    @Test
    fun jvmInvariantUnorderedDuplicateFiveRowPageMatchesOrderedFiveRowWindow() {
        val sorted =
            (1L..5L).map {
                SessionMessage(if (it % 2L == 0L) "assistant" else "user", "msg-$it", serverId = it)
            }
        val unorderedDuplicates =
            listOf(sorted[3], sorted[1], sorted[4], sorted[0], sorted[1], sorted[2], sorted[4])
        val orderedState =
            SessionState("ordered").apply {
                botProfile = "alpha"
                sessionId = "thread"
            }
        val unorderedState =
            SessionState("unordered").apply {
                botProfile = "alpha"
                sessionId = "thread"
            }
        orderedState.applyLatestPage(HistoryPage(sorted, hasMore = false))
        unorderedState.applyLatestPage(HistoryPage(unorderedDuplicates, hasMore = false))
        assertEquals(orderedState.knownRawServerIds, unorderedState.knownRawServerIds)
        assertEquals(orderedState.serverLoaded, unorderedState.serverLoaded)
        assertEquals(orderedState.earlierRawNonIdCount, unorderedState.earlierRawNonIdCount)
        assertEquals(orderedState.reachedBeginning, unorderedState.reachedBeginning)
        assertEquals(orderedState.noMore, unorderedState.noMore)
        assertEquals(
            orderedState.messages.map { Triple(it.serverId, it.role, it.plainText) },
            unorderedState.messages.map { Triple(it.serverId, it.role, it.plainText) },
        )
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), unorderedState.messages.map { it.serverId })
        assertEquals(5, unorderedState.serverLoaded)
    }

    @Test
    fun physicalRowsRetainsLegacyNullIdRowsAfterHiddenRowAndDropsShadowedDuplicate() {
        val mixed =
            HistoryPage(
                listOf(
                    SessionMessage("hidden", "", serverId = 1L),
                    SessionMessage("user", "shadowed", serverId = 1L),
                    SessionMessage("user", "legacy-tail", serverId = null),
                ),
                hasMore = false,
            )
        session.applyLatestPage(mixed, replaceExisting = true)
        assertEquals(setOf(1L), session.knownRawServerIds)
        assertEquals(2, session.serverLoaded)
        assertEquals(listOf("legacy-tail"), session.messages.map { it.plainText })
        assertEquals(listOf(null), session.messages.map { it.serverId })

        val hiddenThenNull =
            HistoryPage(
                listOf(
                    SessionMessage("hidden", "", serverId = 1L),
                    SessionMessage("user", "legacy-only", serverId = null),
                ),
                hasMore = false,
            )
        session.applyLatestPage(hiddenThenNull, replaceExisting = true)
        assertEquals(setOf(1L), session.knownRawServerIds)
        assertEquals(2, session.serverLoaded)
        assertEquals(listOf("legacy-only"), session.messages.map { it.plainText })
    }

    @Test
    fun inProcessCardScopePreservesIdentityAcrossPrependNeverPersistsAndPrunesDroppedRefs() =
        runBlocking {
            val anchor = ChatMsg("user", listOf(Part.Text("anchor")), serverId = 10L)
            val cardMsg = ChatMsg("assistant", listOf(Part.Text("choice card")))
            val duplicateTextCopy = cardMsg.copy()
            session.messages = listOf(anchor, cardMsg)
            session.knownRawServerIds = setOf(10L)
            session.serverLoaded = 1
            session.reachedBeginning = false
            session.noMore = false

            val originalScope = session.inProcessCardScope(cardMsg)
            assertTrue(originalScope.startsWith("mem:"))
            assertFalse(isPersistableChoiceCardKey(originalScope))
            assertNotEquals(originalScope, session.inProcessCardScope(duplicateTextCopy))

            assertTrue(
                loadEarlierMessages(session) { _, _ ->
                    HistoryPage(
                        listOf(
                            SessionMessage("user", "older-1", serverId = 1L),
                            SessionMessage("assistant", "choice card", serverId = 2L),
                        ),
                        hasMore = false,
                    )
                },
            )

            // Prepending shifted cardMsg from index 1 to index 3; its object identity keeps the exact mem: scope.
            assertEquals(3, session.messages.indexOfFirst { it === cardMsg })
            assertEquals(originalScope, session.inProcessCardScope(cardMsg))
            val prependedScope = session.inProcessCardScope(session.messages[1])
            assertTrue(prependedScope.startsWith("mem:"))
            assertNotEquals(originalScope, prependedScope)

            // Dropped references are pruned after applyLatestPage so they never leak.
            session.applyLatestPage(
                HistoryPage(listOf(SessionMessage("user", "anchor", serverId = 10L)), hasMore = false),
                replaceExisting = true,
            )
            assertNotEquals(originalScope, session.inProcessCardScope(cardMsg))
            assertNotEquals(prependedScope, session.inProcessCardScope(duplicateTextCopy))
        }

    @Test
    fun mergeHistoryWindowRetainsLocalAdmissionTailWhenFetchedAdmissionIsMissingOrDifferent() {
        val localAdmA =
            ChatMsg(
                role = "assistant",
                parts = listOf(Part.Text("same text")),
                serverId = null,
                sentAt = 1_000L,
                nativeAdmissionId = "adm-A",
            )
        val fetchedMissingAdm =
            ChatMsg(
                role = "assistant",
                parts = listOf(Part.Text("same text")),
                serverId = 99L,
                sentAt = 1_000L,
                nativeAdmissionId = null,
            )
        val fetchedOtherAdm = fetchedMissingAdm.copy(nativeAdmissionId = "adm-B")
        val fetchedSameAdm = fetchedMissingAdm.copy(nativeAdmissionId = "adm-A")

        // Case 1: fetched lacks nativeAdmissionId -> keep local adm-A row.
        val missingMerged = mergeHistoryWindow(listOf(fetchedMissingAdm), listOf(localAdmA), emptySet(), 99L, true)
        assertEquals(listOf(99L, null), missingMerged.messages.map { it.serverId })
        assertEquals(listOf(null, "adm-A"), missingMerged.messages.map { it.nativeAdmissionId })

        // Case 2: fetched has different nativeAdmissionId -> keep local adm-A row.
        val otherMerged = mergeHistoryWindow(listOf(fetchedOtherAdm), listOf(localAdmA), emptySet(), 99L, true)
        assertEquals(listOf(99L, null), otherMerged.messages.map { it.serverId })
        assertEquals(listOf("adm-B", "adm-A"), otherMerged.messages.map { it.nativeAdmissionId })

        // Case 3: fetched has exact matching nativeAdmissionId -> local duplicate may be stripped safely.
        val sameMerged = mergeHistoryWindow(listOf(fetchedSameAdm), listOf(localAdmA), emptySet(), 99L, true)
        assertEquals(listOf(99L), sameMerged.messages.map { it.serverId })
        assertEquals(listOf("adm-A"), sameMerged.messages.map { it.nativeAdmissionId })

        // Multi-row echo block with mismatched admissionId must also stay retained.
        val localUser = ChatMsg("user", listOf(Part.Text("ask")), serverId = null, sentAt = 900L)
        val fetchedUser = ChatMsg("user", listOf(Part.Text("ask")), serverId = 98L, sentAt = 900L)
        val blockMerged =
            mergeHistoryWindow(
                listOf(fetchedUser, fetchedOtherAdm),
                listOf(localUser, localAdmA),
                emptySet(),
                98L,
                true,
            )
        assertEquals(listOf(98L, 99L, null, null), blockMerged.messages.map { it.serverId })
        assertEquals(listOf(null, "adm-B", null, "adm-A"), blockMerged.messages.map { it.nativeAdmissionId })
    }
}
