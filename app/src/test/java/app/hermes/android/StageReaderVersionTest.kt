package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Arrays

class StageReaderVersionTest {
    private val planned = ByteArray(368_000) { (it % 251).toByte() }
    private val first = StageVersion(3, 140, 32_768, 41, 661_868_807, 41, 661_868_807)
    private val reopened = first.copy(nanos = 669_868_807)

    @Test
    fun reopenedSystemReaderNeedsAllWrittenBytesAndAStableVersion() {
        for (count in listOf(19, 32_768, 32_769, planned.size)) {
            val original = first.copy(size = count.toLong())
            val current = reopened.copy(size = count.toLong())
            val bytes = planned.copyOf(count)
            var next = 0
            val verified =
                original.verifyReader(count, planned, { current }) { expected, offset, size ->
                    assertEquals(next, offset)
                    next += size
                    (offset until next).all { bytes[it] == expected[it] }
                }
            assertEquals(count, next)
            assertEquals(current, verified)
            assertTrue(requireNotNull(verified).ownsPrefix(current, count, planned, bytes))
            assertFalse(original.ownsPrefix(current, count, planned, bytes))
        }
    }

    @Test
    fun editsAndReplacementsCannotQualifyEvenWithTheSamePayload() {
        val rejected =
            listOf(
                null,
                reopened.copy(inode = 141),
                reopened.copy(device = 9),
                reopened.copy(size = first.size + 1),
                reopened.copy(modified = 42),
                reopened.copy(modifiedNanos = reopened.modifiedNanos + 1),
                reopened.copy(changed = 40),
                reopened.copy(nanos = first.nanos - 1),
            )
        for (candidate in rejected) {
            assertNull(first.verifyReader(32_768, planned, { candidate }) { _, _, _ -> error("Identity mismatch") })
        }
        assertNull(first.verifyReader(32_768, null, { reopened }) { _, _, _ -> error("Not a split mount") })
        assertNull(first.copy(size = 0).verifyReader(0, planned, { reopened.copy(size = 0) }) { _, _, _ -> true })
        assertNull(first.verifyReader(32_767, planned, { reopened }) { _, _, _ -> true })
        assertNull(first.verifyReader(32_768, planned.copyOf(19), { reopened }) { _, _, _ -> true })
    }

    @Test
    fun aChangedEarlierBlockCannotBeHiddenByMatchingTailBytesOrMetadata() {
        val full = first.copy(size = planned.size.toLong())
        val published = full.copy(changed = full.changed + 9)
        for (index in listOf(0, 32_767, 32_768, 120_000, planned.lastIndex)) {
            val bytes = planned.copyOf()
            bytes[index]++
            val verified =
                full.verifyReader(planned.size, planned, { published }) { expected, offset, count ->
                    (offset until offset + count).all { expected[it] == bytes[it] }
                }
            assertNull(verified)
        }
    }

    @Test
    fun largestDocumentChecksOneStablePrefixPerPublicationWithoutSkippingAnyBytes() {
        val contents = ByteArray(PHONE_FILE_LIMIT) { (it % 251).toByte() }
        val stored = contents.copyOf()
        val block = 32 * 1024
        for (eachBlock in listOf(false, true)) {
            var checked = 0L
            var reads = 0
            var size = 0
            var republished = false
            var writes = 0
            while (size < contents.size) {
                val appended = appendStageBlock(contents.size, size, republished) { it }
                assertTrue(appended > 0)
                size += appended
                writes++
                val version = first.copy(size = size.toLong())
                val current = if (size == block || eachBlock) reopened.copy(size = version.size) else version
                val verified =
                    version.verifyReader(size, contents, { current }) { expected, offset, count ->
                        assertTrue(count in 1..524_288)
                        checked += count
                        reads++
                        Arrays.equals(expected, offset, offset + count, stored, offset, offset + count)
                    }
                assertEquals(current, verified)
                if (verified != version) republished = true
                // The pinned view sees the stable version that was just verified.
                requireNotNull(verified).verifyReader(size, contents, { current }) { _, _, _ -> error("Repeated scan") }
            }
            assertEquals(17, writes)
            assertEquals(if (eachBlock) 47_644_672L else block.toLong(), checked)
            assertEquals(if (eachBlock) 94 else 1, reads)
        }
    }

    @Test
    fun oneStablePublicationPerSuccessfulWriteCostsUnderNinePassesEvenWithLateOnset() {
        val block = 32 * 1024
        for (firstChange in block..PHONE_FILE_LIMIT step block) {
            var written = 0
            var prefixBytes = 0L
            while (written < PHONE_FILE_LIMIT) {
                val count = appendStageBlock(PHONE_FILE_LIMIT, written, written >= firstChange) { it }
                assertTrue(count > 0)
                written += count
                if (written >= firstChange) prefixBytes += written
            }
            assertTrue(prefixBytes < 9L * PHONE_FILE_LIMIT)
        }
    }

    @Test
    fun stableMountsStaySmallAndGrowingWritesNeverExceedOneVerificationBuffer() {
        val block = 32 * 1024
        val sizes = listOf(1, 19, block - 1, block, block + 1, 3 * block + 1, 368_000, PHONE_FILE_LIMIT - 1, PHONE_FILE_LIMIT)
        for (length in sizes) {
            for (driftAt in listOf(0, block, 5 * block, Int.MAX_VALUE)) {
                var written = 0
                while (written < length) {
                    val count = appendStageBlock(length, written, written >= driftAt) { it }
                    assertTrue(count in 1..minOf(524_288, length - written))
                    if (written == 0 || written < driftAt) assertEquals(minOf(block, length - written), count)
                    if (written + count == length) assertTrue(count <= block)
                    written += count
                }
                assertEquals(length, written)
            }
        }
    }

    @Test
    fun shortWritesReturnTheExactPrefixWithoutAnImplicitRetry() {
        for (offset in listOf(0, 17, 32_768, 524_288, PHONE_FILE_LIMIT - 32_768)) {
            var calls = 0
            var requested = 0
            val count =
                appendStageBlock(PHONE_FILE_LIMIT, offset, true) { bytes ->
                    calls++
                    requested = bytes
                    37
                }
            assertEquals(1, calls)
            assertEquals(37, count)
            if (offset == 524_288) assertEquals(524_288, requested)
            if (offset < 32_768) {
                val remaining = appendStageBlock(PHONE_FILE_LIMIT, offset + count, true) { it }
                assertEquals(32_768 - offset - count, remaining)
            }
            for (invalid in listOf(-1, 0, requested + 1)) {
                assertEquals(0, appendStageBlock(PHONE_FILE_LIMIT, offset, true) { invalid })
            }
        }
    }

    @Test
    fun aLargerPrefixStillRequiresEverySegmentAndStopsOnRevocationOrAnyEarlierEdit() {
        val contents = ByteArray(2 * 524_288 + 37) { (it % 251).toByte() }
        val before = first.copy(size = contents.size.toLong())
        val current = reopened.copy(size = before.size)
        for (index in listOf(0, 524_287, 524_288, contents.lastIndex)) {
            val edited = contents.copyOf()
            edited[index]++
            val result =
                before.verifyReader(contents.size, contents, { current }) { expected, offset, count ->
                    Arrays.equals(expected, offset, offset + count, edited, offset, offset + count)
                }
            assertNull(result)
        }
        val revoked = SecurityException()
        var checked = 0
        val failure =
            runCatching {
                before.verifyReader(contents.size, contents, { current }) { _, offset, count ->
                    if (offset == 524_288) throw revoked
                    checked += count
                    true
                }
            }.exceptionOrNull()
        assertTrue(failure === revoked)
        assertEquals(524_288, checked)
    }

    @Test
    fun anUnstableReaderMustRepeatAllBytesAndNeverPromoteAnUnverifiedVersion() {
        val published = reopened.copy(changed = 51)
        val settling = listOf(reopened, published, published).iterator()
        var bytes = 0
        val verified =
            first.verifyReader(32_768, planned, { settling.next() }) { _, _, count ->
                bytes += count
                true
            }
        assertEquals(published, verified)
        assertEquals(65_536, bytes)
        for (changed in listOf(published.copy(inode = 700), published.copy(modifiedNanos = 1), null)) {
            val racing = listOf(reopened, changed).iterator()
            assertNull(first.verifyReader(32_768, planned, { racing.next() }) { _, _, _ -> true })
        }
        var revision = 42L
        assertNull(first.verifyReader(32_768, planned, { reopened.copy(changed = revision++) }) { _, _, _ -> true })
    }
}
