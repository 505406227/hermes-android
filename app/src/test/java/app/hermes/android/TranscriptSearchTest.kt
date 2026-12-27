package app.hermes.android

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class TranscriptSearchTest {
    private fun row(
        key: String,
        text: String,
    ) = TranscriptEntry(key, "Writer", true, text)

    @Test
    fun matchesKeepOriginalOffsetsAcrossSurrogatesCaseFoldingAndReaderChunks() {
        val first = row("first", "x".repeat(2047) + "👋Hello")
        val second = row("second", "👋hEllo👋HELLO")
        val hits = findTranscriptMatches(listOf(first, second), "👋Hello")
        assertEquals(3, hits.size)
        assertEquals(TranscriptMatch("first", 2047, 2054), hits[0])
        assertEquals(TranscriptMatch("second", 0, 7), hits[1])
        assertEquals(TranscriptMatch("second", 7, 14), hits[2])
        assertEquals(2047, transcriptTextRanges(first.text)[1].first)
        val changed = findTranscriptMatches(listOf(row("old", "👋hello"), first, second), "👋Hello")
        assertEquals(3, changed.indexOf(hits[2]))
        assertEquals(-1, changed.indexOf(hits[2].copy(end = 99)))
        assertEquals(-1, changed.indexOf(hits[2].copy(entryKey = "gone")))
        assertTrue(findTranscriptMatches(listOf(first, second), "  ").isEmpty())
    }

    @Test
    fun compactIndexMatchesTheLiteralNonOverlappingScanInBothDirections() {
        val random = Random(34719)
        val text = listOf("A", "a", "b", "B", "中", "👋", "γ", "ς", "Σ", "i", "İ", "ي", " ", ".", "[", "\n")
        repeat(120) {
            val rows = List(12) { row(it.toString(), List(random.nextInt(130)) { text.random(random) }.joinToString("")) }
            val query = List(random.nextInt(1, 4)) { text.random(random) }.joinToString("")
            val expected = mutableListOf<TranscriptMatch>()
            if (query.isNotBlank()) {
                for (entry in rows) {
                    var from = 0
                    while (true) {
                        val index = entry.text.indexOf(query, from, ignoreCase = true)
                        if (index == -1) break
                        from = index + query.length
                        expected.add(TranscriptMatch(entry.key, index, from))
                    }
                }
            }
            val actual = findTranscriptMatches(rows, query)
            assertEquals(expected, actual)
            for ((i, hit) in expected.withIndex()) assertEquals(i, actual.indexOf(hit))
        }
    }

    @Test
    fun aDenseLogKeepsTheLastResultReachableWithoutTruncation() {
        val count = 1_048_576
        val entries = listOf(row("a", "a".repeat(count + 1)), row("b", "A".repeat(count)))
        val hits = findTranscriptMatches(entries, "Aa")
        assertEquals(count, hits.size)
        assertEquals(TranscriptMatch("a", count - 2, count), hits[count / 2 - 1])
        assertEquals(TranscriptMatch("b", 0, 2), hits[count / 2])
        assertEquals(TranscriptMatch("b", count - 2, count), hits.last())
        assertEquals(count - 1, hits.indexOf(hits.last()))
    }

    @Test
    fun aSupersededSearchStopsBeforeCompletingOneLargeMessage() {
        var calls = 0
        val entries = listOf(row("log", "a".repeat(200_000)))
        val result =
            runCatching {
                findTranscriptMatches(entries, "a") {
                    if (++calls == 4) throw CancellationException("Query replaced")
                }
            }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(4, calls)
    }

    @Test
    fun cancellingAnUnmatchedQueryDoesNotHaveToWaitForTheWholeLog() {
        val entries = listOf(row("log", "a".repeat(200_000)))
        var checks = 0
        val result =
            runCatching {
                findTranscriptMatches(entries, "not here") {
                    if (++checks == 2) throw CancellationException("New search")
                }
            }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(2, checks)
    }

    @Test
    fun aLongQuestionOnlyShortensTheContextLabelAndEveryLaterHitRemainsReachable() {
        val prefix = "x".repeat(2047)
        val original = prefix + "👋" + "y".repeat(512 * 1024) + "tail"
        assertEquals(prefix + "…", transcriptQuestionPreview(original))
        assertEquals(prefix + "b", transcriptQuestionPreview(prefix + "b"))
        val item = row("long", original)
        assertEquals(original.length - 4, findTranscriptMatches(listOf(item), "tail").single().start)
        assertEquals(original, transcriptTextRanges(original).joinToString("") { original.substring(it) })
    }
}
