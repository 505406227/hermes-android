package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LogQueryIsolationTest {
    private val local = ServerLogFile.LOCAL_ANDROID
    private val row = ParsedLogEntry(0, null, LogLevelFilter.INFO, "phone", null, "private", "private")
    private val localBatch = Result.success(LogBatchResult(local, listOf(row), listOf("phone")))
    private val original =
        LogsViewerUiState(
            selectedFile = local,
            componentFilter = "phone",
            searchQuery = "private",
            entries = listOf(row),
            availableComponents = listOf("phone"),
            error = "previous",
        )

    @Test
    fun switchingSourcesNeverCarriesKeywordsOrExportableEntries() {
        ServerLogFile.entries.filterNot { it.isLocal }.forEach { remote ->
            val next = original.changeLogFilter(file = remote)
            assertEquals(remote, next.selectedFile)
            assertEquals("", next.searchQuery)
            assertNull(next.componentFilter)
            assertNull(next.error)
            assertTrue(next.availableComponents.isEmpty())
            assertTrue(next.entries.isEmpty())
            assertTrue(next.loading)
            assertSame(next, next.acceptLogResult(original, localBatch, silent = false))
            assertSame(next, next.acceptLogResult(original, localBatch, silent = true))
            val back = next.changeLogFilter(search = "remote").changeLogFilter(file = local)
            assertEquals("", back.searchQuery)
            assertTrue(back.entries.isEmpty())
        }
    }

    @Test
    fun revisitingTheSameQueryRejectsStaleSuccessAndFailure() {
        val back = original.changeLogFilter(search = "other").changeLogFilter(search = original.searchQuery)
        val stale = Result.failure<LogBatchResult>(IllegalStateException("late"))
        assertSame(back, back.acceptLogResult(original, localBatch, silent = false))
        assertSame(back, back.acceptLogResult(original, stale, silent = false))
        val accepted = back.acceptLogResult(back, localBatch, silent = false)
        assertEquals(listOf(row), accepted.entries)
        assertFalse(accepted.loading)
        assertNull(accepted.error)
    }

    @Test
    fun manualRefreshInvalidatesOutstandingPollAndRespectsStoppedLiveFollow() {
        val refresh = original.changeLogFilter(refresh = true)
        assertSame(refresh, refresh.acceptLogResult(original, localBatch, silent = true))
        val stopped = refresh.copy(liveFollow = false)
        assertSame(stopped, stopped.acceptLogResult(refresh, localBatch, silent = true))
        val done = stopped.acceptLogResult(refresh, localBatch, silent = false)
        assertFalse(done.liveFollow)
        assertFalse(done.loading)
        assertEquals(listOf(row), done.entries)
    }

    @Test
    fun wrongFileAndNonmatchingRowsAreNeverPresented() {
        val remote = original.changeLogFilter(file = ServerLogFile.AGENT)
        val mismatch = remote.acceptLogResult(remote, localBatch, silent = false)
        assertTrue(mismatch.entries.isEmpty())
        assertFalse(mismatch.error.isNullOrEmpty())
        val filter = original.changeLogFilter(level = LogLevelFilter.ERROR)
        assertTrue(filter.acceptLogResult(filter, localBatch, silent = false).entries.isEmpty())
    }

    @Test
    fun accessDeniedClearsExportableContentAndStopsPollingEvenDuringSilentRefresh() {
        for (code in listOf(401, 403)) {
            for (silent in listOf(true, false)) {
                val denied = Result.failure<LogBatchResult>(ApiException("denied", code))
                assertTrue(denied.deniedLogAccess())
                val next = original.acceptLogResult(original, denied, silent)
                assertTrue(next.entries.isEmpty())
                assertTrue(next.availableComponents.isEmpty())
                assertFalse(next.liveFollow)
                assertFalse(next.loading)
                assertFalse(next.error.isNullOrEmpty())
            }
        }
        val outage = Result.failure<LogBatchResult>(ApiException("offline", 503))
        assertSame(original, original.acceptLogResult(original, outage, silent = true))
    }
}
