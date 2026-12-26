package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArtifactHistoryWindowTest {
    @get:Rule val temp = TemporaryFolder()

    private val profile = "rose"
    private val physical = "stored"
    private val history = profileSessionKey(profile, physical)
    private val index by lazy { LibraryArtifactIndex(DeliveryPersistenceTest.Device(temp.newFolder()), "test-account") }
    private val confirmed by lazy { ConfirmedDeliveries(index::sourceOwner) }
    private val reconciler by lazy { SessionArtifactReconciler(index, confirmed) }
    private val published = mutableListOf<Part.Tool>()
    private val owner by lazy {
        // Force a real replacement owner. A blank legacy tag would accept unstamped history.
        index.retireProfile(profile)
        index.verifiedProfiles(setOf(profile))
        requireNotNull(index.sourceOwner(profile)).also { assertTrue(it.isNotEmpty()) }
    }

    private val body = "report"
    private val receipt =
        """{"resolved_path":"/opt/data/report.md","files_modified":["/opt/data/report.md"],"bytes_written":6,"verified":true}"""

    private fun pending(answer: Long): ChatMsg =
        ChatMsg(
            "assistant",
            listOf(Part.Tool("call", "write_file", "completed", "", receipt, 1L, false), Part.Text("done")),
            serverId = answer,
            nativeAdmissionId = "committed-$answer",
        ).withArtifactSource(owner, history)

    private fun lookup(message: ChatMsg) = requireNotNull((message.parts.first() as Part.Tool).deliveryLookup(profile, physical, message))

    private fun request(id: Long) =
        SessionMessage(
            "assistant",
            "",
            serverId = id,
            writeCalls = mapOf("call" to HistoryWriteProof.compute(id, body)),
        )

    private fun result(id: Long) = SessionMessage("tool", receipt, toolName = "write_file", toolCallId = "call", serverId = id)

    private fun turn() =
        listOf(
            SessionMessage("user", "make report", serverId = 1L),
            request(2L),
            result(3L),
            SessionMessage("assistant", "done", serverId = 4L),
        )

    private suspend fun reconcile(
        message: ChatMsg,
        verify: () -> Unit = {},
        ambiguous: () -> Unit = { error("unexpected ambiguity") },
        fetch: suspend (Int, Int) -> SessionMessagesOutcome,
    ): DeliveryResolutionPlan =
        reconciler.reconcileMessages(
            profile = profile,
            canonicalHistoryId = physical,
            sessionTitle = "report",
            messages = listOf(message),
            verify = verify,
            fetchPage = fetch,
            expand = { error("streamed calls have no tool row to expand") },
            onVerifiedTools = { published.addAll(it) },
            onAmbiguousCallId = ambiguous,
        )

    private fun assertNoPublication(message: ChatMsg) {
        assertNull(confirmed.get(lookup(message)))
        assertTrue(index.all().isEmpty())
        assertTrue(published.isEmpty())
    }

    @Test
    fun longTurnCrossesSixFullPagesAndBindsWriteProofAcrossTheSeventhBoundary() =
        runBlocking {
            // Row 3 carries the request only, row 4 is at the leading edge of a different page.
            // Hidden rows consume physical offsets. Steers cannot substitute for the original user.
            val rows =
                (1L..703L).map { id ->
                    when (id) {
                        1L -> SessionMessage("user", "make report", serverId = id)
                        3L -> request(id)
                        4L -> result(id)
                        650L -> SessionMessage("user", "also check it", displayKind = "steer", serverId = id)
                        703L -> SessionMessage("assistant", "done", serverId = id)
                        else ->
                            if (id % 9L == 0L) {
                                SessionMessage("hidden", "", serverId = id)
                            } else {
                                SessionMessage("assistant", "same", serverId = id)
                            }
                    }
                }
            val message = pending(703L)
            val offsets = mutableListOf<Int>()
            var checks = 0
            val plan =
                reconcile(message, verify = { checks++ }) { offset, limit ->
                    val required = if (offsets.isEmpty()) 1 else 2
                    assertTrue("expected checks after previous GET and before this GET", checks >= required)
                    checks = 0
                    assertEquals(100, limit)
                    assertEquals(offsets.size * 100, offset)
                    offsets += offset
                    val remaining = rows.dropLast(offset)
                    SessionMessagesOutcome.Success(remaining.takeLast(limit), remaining.size > limit)
                }
            assertTrue("missing final authority check", checks > 0)
            assertEquals((0..700 step 100).toList(), offsets)
            assertEquals(DeliveryResolutionPlan.Resolved(1), plan)
            val file = index.all().single()
            assertEquals(4L, file.messageId)
            assertEquals(physical, file.sessionId)
            assertEquals(profile, file.profile)
            assertEquals(owner, file.indexOwner)
            assertEquals(phoneTextDigest(body), file.writeDigest)
            assertTrue(index.currentReceipt(file))
            assertTrue(file.sameDeliveryAs(requireNotNull(confirmed.get(lookup(message)))))
            val tool = published.single()
            assertEquals(4L, tool.serverMessageId)
            assertTrue(tool.matchesArtifactSource(history, owner))
            assertEquals(phoneTextDigest(body), tool.writeProof?.original)
            reconcile(message) { _, _ -> error("already verified") }
            assertEquals(1, index.all().size)
            assertEquals(1, published.size)
        }

    @Test
    fun multipleAnswersRequireEachTurnStartAndStopBeforeAnUnrelatedOlderTurn() =
        runBlocking {
            val first = pending(4L)
            val second = pending(8L)
            val firstTurn = turn()
            val secondTurn =
                listOf(
                    SessionMessage("user", "make report", serverId = 5L),
                    request(6L),
                    result(7L),
                    SessionMessage("assistant", "done", serverId = 8L),
                )
            val offsets = mutableListOf<Int>()
            val rows =
                reconciler.fetchTurnWindow(profile, physical, owner, setOf(4L, 8L), {}) { offset, _ ->
                    offsets += offset
                    val page =
                        when (offset) {
                            0 -> secondTurn
                            4 -> firstTurn.takeLast(2)
                            6 -> firstTurn.take(2)
                            else -> error("read past both starts at offset $offset")
                        }
                    SessionMessagesOutcome.Success(page, true)
                }
            assertEquals(listOf(0, 4, 6), offsets)
            assertTrue(rows.all { it.matchesArtifactSource(history, owner) })
            assertEquals(3L, lookup(first).confirmedResult(rows)?.row)
            assertEquals(7L, lookup(second).confirmedResult(rows)?.row)
            val session =
                SessionState("local").apply {
                    botProfile = profile
                    sessionId = "alias"
                    storedSessionId = physical
                }
            assertEquals(physical, reconciler.canonicalHistorySessionId(session, rows))
        }

    @Test
    fun foreignOwnerOrPhysicalTranscriptInsideTheTurnCannotBeRestamped() =
        runBlocking {
            val message = pending(4L)
            val foreign =
                listOf(
                    result(3L).withSourceOwner("previous", history),
                    result(3L).withSourceOwner(owner, profileSessionKey(profile, "fork")),
                    result(3L).withSourceOwner(owner, profileSessionKey("other", physical)),
                )
            for (row in foreign) {
                val rows = turn().toMutableList().apply { set(2, row) }
                reconcile(message) { offset, _ ->
                    assertEquals(0, offset)
                    SessionMessagesOutcome.Success(rows, false)
                }
                assertNoPublication(message)
            }
            // The failed attempt must not leave an active lookup blocking a later authorized read.
            reconcile(message) { _, _ -> SessionMessagesOutcome.Success(turn(), false) }
            assertEquals(3L, index.all().single().messageId)
        }

    @Test
    fun revocationAndSameNameRegrantDuringTheLastReadCannotPublishTheOldTurn() =
        runBlocking {
            val message = pending(4L)
            var rejected = false
            val offsets = mutableListOf<Int>()
            try {
                reconcile(
                    message,
                    verify = {
                        if (index.sourceOwner(profile) != owner) {
                            rejected = true
                            throw ApiException("access changed", 403)
                        }
                    },
                ) { offset, _ ->
                    offsets += offset
                    when (offset) {
                        0 -> SessionMessagesOutcome.Success(turn().takeLast(2), true)
                        2 -> {
                            index.retireProfile(profile)
                            index.verifiedProfiles(setOf(profile))
                            assertNotEquals(owner, requireNotNull(index.sourceOwner(profile)))
                            SessionMessagesOutcome.Success(turn().take(2), false)
                        }
                        else -> error("unexpected request after revocation")
                    }
                }
            } catch (denied: ApiException) {
                assertEquals(403, denied.httpCode)
            }
            assertTrue(rejected)
            assertEquals(listOf(0, 2), offsets)
            assertNoPublication(message)
        }

    @Test
    fun repeatedPageWithoutTurnStartStopsWithoutInventingAReceipt() =
        runBlocking {
            val message = pending(4L)
            var reads = 0
            reconcile(message) { _, _ ->
                reads++
                assertTrue("no progress after repeating the same page", reads <= 2)
                SessionMessagesOutcome.Success(turn().takeLast(2), true)
            }
            assertEquals(2, reads)
            assertNoPublication(message)
        }

    @Test
    fun partialOverlapKeepsOneToolAndRebindsItsEarlierCall() =
        runBlocking {
            val message = pending(4L)
            val offsets = mutableListOf<Int>()
            reconcile(message) { offset, _ ->
                offsets += offset
                when (offset) {
                    0 -> SessionMessagesOutcome.Success(turn().takeLast(2), true)
                    2 -> SessionMessagesOutcome.Success(turn().take(3), false)
                    else -> error("read past the beginning")
                }
            }
            assertEquals(listOf(0, 2), offsets)
            assertEquals(3L, published.single().serverMessageId)
            assertEquals(phoneTextDigest(body), index.all().single().writeDigest)
        }

    @Test
    fun cancellationDuringLookbackPropagatesAndReleasesLookupForRetry() =
        runBlocking {
            val message = pending(4L)
            var cancelled = false
            try {
                reconcile(message) { offset, _ ->
                    if (offset != 0) throw CancellationException("left page")
                    SessionMessagesOutcome.Success(turn().takeLast(2), true)
                }
            } catch (stop: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
            assertNoPublication(message)
            reconcile(message) { _, _ -> SessionMessagesOutcome.Success(turn(), false) }
            assertEquals(3L, published.single().serverMessageId)
        }

    @Test
    fun duplicatedWriteRequiresRefreshButOtherToolWithSameCallDoesNotMaskWrite() =
        runBlocking {
            val message = pending(5L)
            val wire = turn().take(3) + result(4L) + SessionMessage("assistant", "done", serverId = 5L)
            var refreshes = 0
            val plan =
                reconcile(message, ambiguous = { refreshes++ }) { _, _ ->
                    SessionMessagesOutcome.Success(wire, false)
                }
            assertTrue(plan is DeliveryResolutionPlan.NeedsFlatHistoryRefresh)
            assertEquals(1, refreshes)
            assertNoPublication(message)
            val different = wire.toMutableList().apply { set(3, result(4L).copy(toolName = "terminal", content = "ok")) }
            val resolved = reconcile(message) { _, _ -> SessionMessagesOutcome.Success(different, false) }
            assertEquals(DeliveryResolutionPlan.Resolved(1), resolved)
            assertEquals(3L, published.single().serverMessageId)
        }

    @Test
    fun aUserWithoutARowNumberStillSeparatesTwoTurnsUsingTheSameCallId() =
        runBlocking {
            val last = pending(5L)
            val batch =
                turn() +
                    listOf(
                        SessionMessage("user", "new request without a physical row id"),
                        SessionMessage("assistant", "other answer", serverId = 5L),
                    )
            reconcile(last) { _, _ -> SessionMessagesOutcome.Success(batch, false) }
            assertNoPublication(last)
        }

    @Test
    fun anIdLessPageCannotCauseAnEndlessReadOrReassignAReceipt() =
        runBlocking {
            var reads = 0
            val message = pending(4L)
            val batch = listOf(SessionMessage("assistant", "unindexed response"))
            reconcile(message) { _, _ ->
                check(++reads <= 2) { "repeated page was read again" }
                SessionMessagesOutcome.Success(batch, true)
            }
            assertTrue(reads in 1..2)
            assertNoPublication(message)
        }

    @Test
    fun allSeventeenCommittedAnswersAcquireOnlyTheirOwnToolRow() =
        runBlocking {
            val messages = (1L..17L).map { pending(it * 4L) }
            val batch =
                (1L..17L).flatMap { ordinal ->
                    val id = ordinal * 4L
                    listOf(
                        SessionMessage("user", "make report", serverId = id - 3L),
                        request(id - 2L),
                        result(id - 1L),
                        SessionMessage("assistant", "done", serverId = id),
                    )
                }
            val plan =
                reconciler.reconcileMessages(
                    profile = profile,
                    canonicalHistoryId = physical,
                    sessionTitle = "report",
                    messages = messages,
                    verify = {},
                    fetchPage = { _, _ -> SessionMessagesOutcome.Success(batch, false) },
                    expand = { error("unexpected expand") },
                )
            assertEquals(DeliveryResolutionPlan.Resolved(17), plan)
            for (message in messages) {
                assertEquals(requireNotNull(message.serverId) - 1L, confirmed.get(lookup(message))?.messageId)
            }
        }
}
