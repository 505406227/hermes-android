package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptRefreshRaceTest {
    private val stamp = TranscriptFingerprint(profileSessionKey("alpha", "chat"), 100L, 1)

    private fun page(id: Long) = SessionMessagesOutcome.Success(listOf(SessionMessage("user", "same", serverId = id)), false)

    @Test
    fun forcedReadDoesNotJoinAnOlderPrefetchEvenWhenDirectoryMetadataHasNotChanged() =
        runTest {
            val release = CompletableDeferred<Unit>()
            val reads = mutableListOf<Boolean>()
            val cache =
                SessionTranscriptCache(this) { id, manual ->
                    assertEquals(stamp.transcriptId, id)
                    reads += manual
                    if (reads.size == 1) {
                        withContext(NonCancellable) { release.await() }
                        page(1)
                    } else {
                        page(2)
                    }
                }
            try {
                cache.prefetch(listOf(stamp))
                runCurrent()
                assertEquals(listOf(false), reads)
                val fresh = async { cache.load(stamp, force = true, manual = true) }
                runCurrent()
                assertEquals(listOf(false, true), reads)
                assertTrue(fresh.isCompleted)
                assertEquals(page(2), fresh.await())
            } finally {
                release.complete(Unit)
                runCurrent()
            }
            assertEquals(
                2L,
                cache
                    .peek(stamp)
                    ?.messages
                    ?.single()
                    ?.serverId,
            )
            assertEquals(page(2), cache.load(stamp))
            assertEquals(2, reads.size)
        }

    @Test
    fun twoReadersShareOneRequestAndPausingPrefetchDoesNotCancelTheForegroundRead() =
        runTest {
            val release = CompletableDeferred<Unit>()
            var calls = 0
            val cache =
                SessionTranscriptCache(this) { _, _ ->
                    calls++
                    release.await()
                    page(7)
                }
            cache.prefetch(listOf(stamp))
            runCurrent()
            val first = async { cache.load(stamp) }
            val second = async { cache.load(stamp) }
            runCurrent()
            cache.pausePrefetch()
            release.complete(Unit)
            assertEquals(page(7), first.await())
            assertEquals(page(7), second.await())
            assertEquals(1, calls)
        }

    @Test
    fun clearingTheAccountKeepsAnOldUncooperativeResponseOutOfTheNewLogin() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            val cache =
                SessionTranscriptCache(this) { _, _ ->
                    calls++
                    if (calls == 1) {
                        withContext(NonCancellable) { gate.await() }
                        page(3)
                    } else {
                        page(9)
                    }
                }
            val old = async { cache.load(stamp) }
            try {
                runCurrent()
                assertFalse(old.isCompleted)
                cache.clear()
                assertNull(cache.peek(stamp))
                assertEquals(page(9), cache.load(stamp))
            } finally {
                gate.complete(Unit)
                runCurrent()
            }
            assertTrue(old.isCancelled)
            assertEquals(
                9L,
                cache
                    .peek(stamp)
                    ?.messages
                    ?.single()
                    ?.serverId,
            )
            assertEquals(2, calls)
        }
}
