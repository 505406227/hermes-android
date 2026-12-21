package app.hermes.android

import okhttp3.Response
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Base64

// GET /api/media on the original Dashboard only serves this many decoded
// bytes. Larger workspace images use the independent, receipt-bound file API.
internal const val MAX_NATIVE_IMAGE_BYTES = 25L * 1024 * 1024
private const val INVALID = "图片数据不完整或格式不符，请核对原消息"
private const val LARGE = "图片超过预览或转发限制，请选择分块另存"

private fun malformed(): Nothing = throw ApiException(INVALID)

private fun tooLarge(limit: Long): Nothing =
    throw ApiException(if (limit < MAX_NATIVE_IMAGE_BYTES) LARGE else "图片超过服务端 25 MiB 限制")

/** The media endpoint has one ASCII field. Parse exactly that shape, including
 * its closing quote, object and EOF. No string or byte array scales with size. */
private class DataUrl(
    private val input: InputStream,
    mime: String,
    private val limit: Long,
    private val verify: () -> Unit,
) : InputStream() {
    private val scratch = ByteArray(8192)
    private var availableBytes = 0
    private var offset = 0
    private var blanks = 0
    private var encoded = 0L
    private var ended = false
    private val maximum = ((limit + 2) / 3) * 4

    init {
        token("{")
        token("\"data_url\"")
        token(":")
        token("\"data:$mime;base64,")
    }

    private fun next(): Int {
        if (offset >= availableBytes) {
            verify()
            availableBytes = input.read(scratch)
            if (availableBytes < 0) return -1
            if (availableBytes == 0) malformed()
            offset = 0
        }
        return scratch[offset++].toInt() and 255
    }

    private fun nonblank(): Int {
        var ch = next()
        while (ch == 32 || ch == 9 || ch == 10 || ch == 13) {
            if (++blanks > 128) malformed()
            ch = next()
        }
        return ch
    }

    private fun token(text: String) {
        if (nonblank() != text.first().code) malformed()
        for (index in 1 until text.length) if (next() != text[index].code) malformed()
    }

    override fun read(): Int {
        if (ended) return -1
        val ch = next()
        if (ch == '"'.code) {
            if (encoded == 0L || encoded % 4L != 0L) malformed()
            token("}")
            if (nonblank() != -1) malformed()
            ended = true
            return -1
        }
        if (ch !in 33..126) malformed()
        if (++encoded > maximum) tooLarge(limit)
        return ch
    }
}

internal fun Response.readGeneratedImage(
    mime: String,
    limit: Long,
    verify: () -> Unit,
    consume: (InputStream) -> Unit,
) {
    require(limit in 1L..MAX_NATIVE_IMAGE_BYTES && mime in setOf("image/png", "image/jpeg", "image/gif", "image/webp"))
    if (body.contentType()?.subtype != "json" || header("Content-Range") != null) malformed()
    if (body.contentLength() > ((limit + 2) / 3) * 4 + 256) tooLarge(limit)
    val encoded = DataUrl(body.byteStream(), mime, limit, verify)
    val decoded =
        object : FilterInputStream(Base64.getDecoder().wrap(encoded)) {
            private var count = 0L

            private fun checkLength(read: Int) {
                if (read > 0) count += read
                if (count > limit) tooLarge(limit)
            }

            override fun read(): Int {
                val byte = super.read()
                if (byte != -1) checkLength(1)
                return byte
            }

            override fun read(
                buffer: ByteArray,
                offset: Int,
                length: Int,
            ): Int = super.read(buffer, offset, length).also(::checkLength)
        }
    try {
        verify()
        consume(decoded)
        // The Java decoder may stop at '=' without reading the JSON suffix.
        if (decoded.read() != -1 || encoded.read() != -1) malformed()
        verify()
    } catch (_: IOException) {
        malformed()
    }
}
