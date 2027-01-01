package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ReferenceTailTest {
    private val owner = TaskOwner("local", "test", 1, 1L, "alpha", 1L, 0L to 0L)
    private val question = SessionMessage("user", "exact", serverId = 10L)
    private val answer = SessionMessage("assistant", "result", serverId = 11L)
    private val latest = ReferenceTail(owner, "source").prepend(HistoryPage(listOf(answer), true))

    @Test
    fun pageBoundaryExcerptsRequireWholeQuestionAndAnswer() {
        assertTrue(latest.excerpts().isEmpty())
        val combined = latest.prepend(HistoryPage(listOf(question), false))
        assertEquals(2, combined.offset)
        assertEquals(listOf(ReferenceExcerpt(10L, "exact", 11L, "result")), combined.excerpts())
        val hidden = latest.prepend(HistoryPage(listOf(question.copy(truncated = true)), false))
        assertTrue(hidden.excerpts().isEmpty())
    }

    @Test
    fun refusesOverlapsOrNonProgressingPages() {
        for (history in listOf(listOf(answer), listOf(question.copy(serverId = 15L)), emptyList())) {
            try {
                latest.prepend(HistoryPage(history, true))
                fail("duplicated rows or unexpected order")
            } catch (_: ReferenceUnavailable) {
                assertEquals(1, latest.offset)
            }
        }
    }

    @Test
    fun canMutateDraftReferencesBlocksQuarantinedViewOnlyPreviewAndReadOnlySessions() {
        val writable = SessionState("s1")
        assertTrue(writable.canMutateDraftReferences())

        assertFalse(SessionState("s2").apply { forkQuarantined = true }.canMutateDraftReferences())
        assertFalse(SessionState("s3").apply { receiptEditorKey = "receipt-1" }.canMutateDraftReferences())
        assertFalse(SessionState("s4").apply { previewUnavailable = true }.canMutateDraftReferences())
        assertFalse(
            SessionState("s5")
                .apply { writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived) }
                .canMutateDraftReferences(),
        )
        assertFalse(
            SessionState("s6")
                .apply { writePolicy = SessionWritePolicy.PendingSourceVerification }
                .canMutateDraftReferences(),
        )
    }
}
