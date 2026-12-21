package app.hermes.android

import java.io.FilterInputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException

private const val INVALID_FILE = "文件内容与格式不符或不完整，请在原会话让 Bot 检查后重新生成"

/** No decoding into bitmaps, document models or a full text buffer at this size. */
internal fun FileChannel.verifyManagedFormat(
    name: String,
    mime: String,
    verify: () -> Unit,
) {
    verify()
    val length = size().takeIf { it > 0L } ?: throw ApiException(INVALID_FILE)

    fun slice(
        start: Long,
        count: Int,
    ): ByteArray {
        if (start < 0 || count !in 1..65557 || start > length - count) throw ApiException(INVALID_FILE)
        val data = ByteBuffer.allocate(count)
        while (data.hasRemaining()) {
            verify()
            if (read(data, start + data.position()) <= 0) throw ApiException(INVALID_FILE)
        }
        return data.array()
    }
    val view = DeliveryView(length, ::slice)
    position(0)
    val stream =
        object : FilterInputStream(Channels.newInputStream(this)) {
            override fun close() = Unit // The owning save still needs the same unlinked file.
        }
    val valid =
        when {
            generatedMime(name) != mime -> false
            mime.startsWith("image/") ->
                imageMime(slice(0, 12)) == mime &&
                    when (mime) {
                        "image/png" ->
                            slice(length - 12, 12).contentEquals(
                                byteArrayOf(0, 0, 0, 0, 73, 69, 78, 68, -82, 66, 96, -126),
                            )
                        "image/gif" -> slice(length - 1, 1)[0] == 59.toByte()
                        "image/jpeg" -> slice(length - 2, 2).contentEquals(byteArrayOf(-1, -39))
                        "image/webp" -> {
                            val declared = ByteBuffer.wrap(slice(4, 4)).order(ByteOrder.LITTLE_ENDIAN).int
                            (declared.toLong() and 0xffff_ffffL) == length - 8
                        }
                        else -> false
                    }
            mime == "application/pdf" -> view.pdfIndex()
            mime.startsWith("text/") ->
                try {
                    InputStreamReader(stream, Charsets.UTF_8.newDecoder()).use { text ->
                        val buffer = CharArray(8192)
                        while (true) {
                            verify()
                            val count = text.read(buffer)
                            if (count < 0) break
                            for (index in 0 until count) if (buffer[index] == '\u0000') throw ApiException(INVALID_FILE)
                        }
                    }
                    true
                } catch (_: CharacterCodingException) {
                    false
                }
            else -> view.zipIndex() && stream.matchesOffice(name.substringAfterLast('.').lowercase(), 384 * 1024 * 1024, verify)
        }
    verify()
    if (!valid) throw ApiException(INVALID_FILE)
}
