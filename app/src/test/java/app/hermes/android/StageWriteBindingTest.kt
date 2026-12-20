package app.hermes.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StageWriteBindingTest {
    // Android 14 can expose one inode from two mounts. Only the read view tracks each edit.
    private val reader = StageVersion(3, 100, 0, 22, 14, 22, 10)
    private val writer = reader.copy(device = 8, nanos = 10)
    private val first = reader.copy(size = 32_768, nanos = 39, modifiedNanos = 39)

    @Test
    fun theSystemWriterMayRetainOldTimesWhileTheOriginalReaderSeesTheNewBytes() {
        val binding = requireNotNull(StageWriteBinding.bind(reader, writer, true))
        assertTrue(binding.matches(reader, writer))
        val staleTimes = writer.copy(size = first.size)
        assertTrue(binding.matches(first, staleTimes))
        assertTrue(binding.matches(first, staleTimes.copy(nanos = 45)))
        assertFalse(binding.matches(first, writer))
        assertFalse(binding.matches(first, staleTimes.copy(inode = 999)))
        assertFalse(binding.matches(first, staleTimes.copy(device = 9)))
        assertFalse(binding.matches(first.copy(device = 9), staleTimes))
        assertFalse(binding.matches(first.copy(inode = 999), staleTimes))
        assertFalse(binding.matches(first, null))
    }

    @Test
    fun differentMountsNeedTheSystemAuthorityAndMatchingEmptyInodeAndModificationTime() {
        assertNull(StageWriteBinding.bind(reader, writer, false))
        assertNull(StageWriteBinding.bind(reader, null, true))
        assertNull(StageWriteBinding.bind(reader, writer.copy(inode = 101), true))
        assertNull(StageWriteBinding.bind(reader, writer.copy(modifiedNanos = 11), true))
        assertNull(StageWriteBinding.bind(reader, writer.copy(modified = 23), true))
        assertNull(StageWriteBinding.bind(reader, writer.copy(size = 1), true))
        assertNull(StageWriteBinding.bind(first, writer.copy(size = first.size), true))
    }

    @Test
    fun theSameMountMustStillAgreeOnEveryVersionField() {
        for (system in listOf(false, true)) {
            val binding = requireNotNull(StageWriteBinding.bind(reader, reader, system))
            assertNull(StageWriteBinding.bind(reader, reader.copy(nanos = 15), system))
            assertTrue(binding.matches(first, first))
            assertFalse(binding.matches(first, first.copy(nanos = 40)))
            assertFalse(binding.matches(first, first.copy(modifiedNanos = 40)))
            assertFalse(binding.matches(first, first.copy(device = 8)))
        }
    }
}
