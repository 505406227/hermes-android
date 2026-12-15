package app.hermes.android

import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Android 8 can decode standard still WebP. Read the animation frame boundaries without loading all pixels. */
internal class WebpFrames(
    private val input: RandomAccessFile,
    maxSide: Int = 2048,
) {
    data class Frame(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val delayMillis: Long,
        val clearAfter: Boolean,
        val replace: Boolean,
        val offset: Long,
        val size: Int,
    )

    val width: Int
    val height: Int
    val frames: List<Frame>

    private fun tag(): String = ByteArray(4).also { input.readFully(it) }.decodeToString()

    private fun size() = Integer.reverseBytes(input.readInt())

    private fun small(): Int = input.readUnsignedByte() or (input.readUnsignedByte() shl 8) or (input.readUnsignedByte() shl 16)

    init {
        require(tag() == "RIFF" && size() + 8L == input.length() && tag() == "WEBP")
        require(tag() == "VP8X" && size() == 10 && input.readUnsignedByte() and 2 != 0)
        input.skipBytes(3)
        width = small() + 1
        height = small() + 1
        require(width in 1..maxSide && height in 1..maxSide)

        var animation = false
        val entries = mutableListOf<Frame>()
        while (input.filePointer < input.length()) {
            val name = tag()
            val count = size()
            val end = input.filePointer + count + (count and 1)
            require(count >= 0 && end <= input.length())
            when (name) {
                "ANIM" -> {
                    require(!animation && count == 6)
                    animation = true
                }
                "ANMF" -> {
                    require(animation && entries.size < 4096 && count >= 24)
                    val x = small() * 2
                    val y = small() * 2
                    val w = small() + 1
                    val h = small() + 1
                    require(x + w <= width && y + h <= height)
                    val duration = small().toLong().coerceAtLeast(20L)
                    val flags = input.readUnsignedByte()
                    val offset = input.filePointer
                    require(tag() in setOf("VP8 ", "VP8L", "ALPH") && size() in 1..(count - 24))
                    entries += Frame(x, y, w, h, duration, flags and 1 != 0, flags and 2 != 0, offset, count - 16)
                }
            }
            input.seek(end)
        }
        require(entries.size > 1)
        frames = entries
    }

    /** Reuse the platform decoder for the compressed pixels. Lossy frames with ALPH require a VP8X header. */
    fun still(frame: Frame): ByteArray {
        input.seek(frame.offset)
        val alpha = tag() == "ALPH"
        val bytes = ByteArray(12 + (if (alpha) 18 else 0) + frame.size)
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".encodeToByteArray()).putInt(bytes.size - 8).put("WEBP".encodeToByteArray())
        if (alpha) {
            header.put("VP8X".encodeToByteArray()).putInt(10).putInt(16)
            for (n in intArrayOf(frame.width - 1, frame.height - 1)) {
                header.putShort(n.toShort()).put((n shr 16).toByte())
            }
        }
        input.seek(frame.offset)
        input.readFully(bytes, header.position(), frame.size)
        return bytes
    }
}
