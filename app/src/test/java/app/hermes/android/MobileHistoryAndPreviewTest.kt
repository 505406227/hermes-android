package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileHistoryAndPreviewTest {
    private fun row(id: Long, role: String = "user") = SessionMessage(role, "row $id", serverId = id)

    @Test
    fun openingHistoryConsumesEveryPageAndResumesAtTheLastConfirmedOffset() = runBlocking {
        val session = SessionState("demo").apply {
            sessionId = "test"
            messages = mapHistory(listOf(row(12)))
            serverLoaded = 1
        }
        val called = mutableListOf<Int>()
        completeParentHistory(session) { _, start ->
            called.add(start)
            when (start) {
                1 -> HistoryPage(listOf(row(11)), true)
                2 -> null
                else -> error("unexpected $start")
            }
        }
        assertEquals(2, session.serverLoaded)
        assertFalse(session.noMore)
        completeParentHistory(session) { _, start ->
            called.add(start)
            HistoryPage(listOf(row(12L - start, if (start in 3..8) "hidden" else "user")), start < 11)
        }
        assertEquals(listOf(1, 2) + (2..11), called)
        assertTrue(session.noMore)
        assertEquals(listOf(1L, 2L, 3L, 10L, 11L, 12L), session.messages.map { it.serverId })
        assertFalse(session.loadingMore)
    }

    @Test
    fun oldSessionCannotPublishOrStartAnotherPage() = runBlocking {
        val session = SessionState("demo").apply { sessionId = "first" }
        completeParentHistory(session) { _, _ ->
            session.sessionId = "second"
            HistoryPage(listOf(row(1)), true)
        }
        assertTrue(session.messages.isEmpty())
        assertFalse(session.loadingMore)
        assertEquals(0, session.serverLoaded)
    }

    @Test
    fun childHistoryCountsRawRowsEvictsHiddenRecordsAndKeepsTheOldCacheUntilConfirmed() = runBlocking {
        val seen = mutableListOf<List<Long?>>()
        val reads = mutableListOf<Int>()
        readSubagentHistory(
            cached = listOf(row(1), row(4), row(6)),
            current = { true },
            fetch = { offset ->
                reads.add(offset)
                when (offset) {
                    0 -> SessionMessagesOutcome.Success(listOf(row(5), row(6)), true)
                    2 -> SessionMessagesOutcome.Success(listOf(row(4, "hidden"), row(5)), true)
                    4 -> SessionMessagesOutcome.Success(listOf(row(3, "hidden")), true)
                    5 -> SessionMessagesOutcome.Success(listOf(row(2)), false)
                    else -> error("unexpected $offset")
                }
            },
            publish = { rows, _ -> seen.add(rows.map { it.serverId }) },
            failure = { error(it.message) }, unauthorized = { error("unauthorized") },
        )
        assertEquals(listOf(0, 2, 4, 5), reads)
        assertEquals(listOf(1L, 4L, 5L, 6L), seen.first())
        assertEquals(listOf(1L, 5L, 6L), seen[1])
        assertEquals(listOf(2L, 5L, 6L), seen.last())
    }

    @Test
    fun childStopsOnRepeatedPageAndDropsLateResultsAfterRevocation() = runBlocking {
        var active = true
        var failures = 0
        var published = 0
        var calls = 0
        suspend fun read(revoke: Boolean) {
            readSubagentHistory(
                null, { active }, {
                    check(++calls <= 3)
                    if (revoke) active = false
                    SessionMessagesOutcome.Success(listOf(row(1)), true)
                }, { _, _ -> published++ }, { failures++ }, { error("unauthorized") },
            )
        }
        read(false)
        read(true)
        assertEquals(3, calls)
        assertEquals(1, published)
        assertEquals(1, failures)
    }

    @Test
    fun sampleKeepsQuotedValuesAndRejectsBrokenOrTruncatedContents() {
        val table = SafeLibraryArtifact(
            "demo", LibraryArtifactKind.TABLE, "Budget", "CSV", "item,total\nroom,\"1,200\"\nfood,20\nbus,70\ntrain,40",
            sessionId = "test", profile = "sample", sessionTitle = "Trip", timestampMs = 1L,
        )
        val sample = requireNotNull(libraryTableSample(table))
        assertEquals(4, sample.size)
        assertEquals("1,200", sample[1][1])
        assertNull(libraryTableSample(table.copy(previewOnly = true)))
        assertNull(libraryTableSample(table.copy(payloadText = "a,b\n\"bad")))
    }

    @Test
    fun svgKeepsTheStandardNamespaceWithoutAllowingExternalImages() {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg"><image href="https://example.org/logo"/></svg>"""
        val clean = sanitizeLibrarySvgPayload(svg)
        assertTrue("xmlns=\"http://www.w3.org/2000/svg\"" in clean)
        assertFalse("example.org" in clean)
        assertEquals(clean, sanitizeLibrarySvgPayload(clean))
    }
}
