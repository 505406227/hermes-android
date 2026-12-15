package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WebpFramesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun container(
        x: Int = 1,
        flags: Int = 3,
    ): ByteArray {
        fun le(value: Int) =
            ByteBuffer
                .allocate(4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(value)
                .array()

        fun small(value: Int) = le(value).copyOf(3)

        fun chunk(
            name: String,
            body: ByteArray,
        ) = name.encodeToByteArray() + le(body.size) + body

        val header = chunk("VP8X", le(2) + small(9) + small(9)) + chunk("ANIM", ByteArray(6))
        val coords = small(x) + small(2) + small(4) + small(2)
        val pixels = chunk("VP8L", byteArrayOf(0, 0))
        val a = chunk("ANMF", coords + small(120) + byteArrayOf(flags.toByte()) + pixels)
        val b = chunk("ANMF", coords + small(0) + byteArrayOf(0) + pixels)
        return chunk("RIFF", "WEBP".encodeToByteArray() + header + a + b)
    }

    private fun read(
        data: ByteArray,
        check: (WebpFrames) -> Unit = {},
    ) {
        val file = folder.newFile().apply { writeBytes(data) }
        RandomAccessFile(file, "r").use { check(WebpFrames(it)) }
    }

    @Test
    fun frameOffsetsBlendDisposalDelaysAndSimplePayload() {
        read(container()) { source ->
            assertEquals(10, source.width)
            assertEquals(10, source.height)
            assertEquals(2, source.frames.size)
            val first = source.frames.first()
            assertEquals(2, first.left)
            assertEquals(4, first.top)
            assertEquals(5, first.width)
            assertEquals(3, first.height)
            assertEquals(120L, first.delayMillis)
            assertTrue(first.clearAfter)
            assertTrue(first.replace)
            assertFalse(source.frames.last().replace)
            assertTrue(source.frames.last().delayMillis >= 20)
            val data = source.still(first)
            assertEquals("RIFF", data.decodeToString(0, 4))
            assertEquals("WEBPVP8L", data.decodeToString(8, 16))
            assertEquals(22, data.size)
        }
    }

    @Test
    fun truncatedDataOversizedCanvasAndOutOfBoundsFramesFailBeforePixelAllocation() {
        val sample = container()
        for (length in listOf(0, 10, 30, sample.size - 1)) {
            assertThrows(Exception::class.java) { read(sample.copyOf(length)) }
        }
        assertThrows(IllegalArgumentException::class.java) { read(container(x = 6)) }
        assertThrows(IllegalArgumentException::class.java) { read(container().also { it[25] = 0x7f }) }
        assertThrows(IllegalArgumentException::class.java) { read(container().also { it[48] = 0x7f }) }
    }
}
