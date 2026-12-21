package app.hermes.android

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest

/** Native export-report limits the approved UTF-8 source, not its outputs. */
internal const val MAX_REPORT_SOURCE_BYTES = 8L * 1024 * 1024
private const val EXCERPT = 4096
private const val INVALID = "报告不是有效的 UTF-8 文本，可直接保存原件"
private const val INCOMPLETE = "报告内容不完整，请重新打开预览"

internal class ReportSnapshot(
    val excerpt: String,
    val truncated: Boolean,
    val digest: String,
    val escapedBytes: Long,
)

// UTF-8 continuation bytes can never be JSON syntax. Escape only the
// required ASCII bytes and pass non-ASCII text through without re-encoding.
private val jsonEscapes =
    Array(128) { code ->
        when (code) {
            '"'.code -> "\\\""
            '\\'.code -> "\\\\"
            '\n'.code -> "\\n"
            '\r'.code -> "\\r"
            '\t'.code -> "\\t"
            in 0..31 -> "\\u" + code.toString(16).padStart(4, '0')
            else -> null
        }
    }

/** Preview keeps one excerpt. Export re-reads the exact bytes into a private,
 * already unlinked stage. Neither retains the entire document on the heap. */
internal fun InputStream.readReportSnapshot(
    size: Long,
    lease: DeliveryLease,
    stage: FileChannel?,
): ReportSnapshot {
    if (size !in 1L..MAX_REPORT_SOURCE_BYTES) throw ApiException("报告超过 8 MiB，可直接保存原件")
    val hash = MessageDigest.getInstance("SHA-256")
    var received = 0L
    var encoded = size
    val source =
        object : FilterInputStream(this) {
            override fun read(): Int {
                val byte = ByteArray(1)
                return if (read(byte, 0, 1) == -1) -1 else byte[0].toInt() and 255
            }

            override fun read(
                bytes: ByteArray,
                off: Int,
                len: Int,
            ): Int {
                lease.verify()
                val count = super.read(bytes, off, minOf(len.toLong(), size - received + 1).toInt())
                if (count <= 0) return count
                received += count
                if (received > size) throw ApiException(INCOMPLETE)
                lease.verify()
                hash.update(bytes, off, count)
                if (stage != null) {
                    for (i in off until off + count) {
                        val escape = jsonEscapes.getOrNull(bytes[i].toInt()) ?: continue
                        encoded += escape.length - 1
                    }
                    val data = ByteBuffer.wrap(bytes, off, count)
                    while (data.hasRemaining()) if (stage.write(data) <= 0) throw ApiException("无法暂存报告，请检查可用空间")
                }
                return count
            }
        }
    val excerpt = StringBuilder(EXCERPT)
    var truncated = false
    var visible = false
    try {
        InputStreamReader(source, Charsets.UTF_8.newDecoder()).use { reader ->
            val chars = CharArray(8192)
            while (true) {
                lease.verify()
                val count = reader.read(chars)
                if (count < 0) break
                for (index in 0 until count) {
                    if (chars[index] == '\u0000') throw ApiException(INVALID)
                    if (!visible && !chars[index].isWhitespace()) visible = true
                }
                val keep = minOf(count, EXCERPT - excerpt.length)
                excerpt.append(chars, 0, keep)
                if (keep < count) truncated = true
            }
        }
    } catch (_: CharacterCodingException) {
        throw ApiException(INVALID)
    }
    if (received != size || stage != null && stage.size() != size) throw ApiException(INCOMPLETE)
    if (!visible) throw ApiException("报告内容为空，可直接保存原件")
    if (excerpt.last().isHighSurrogate()) excerpt.setLength(excerpt.length - 1)
    lease.verify()
    return ReportSnapshot(excerpt.toString(), truncated, hash.digest().toByteString().hex(), encoded)
}

/** A fixed-length one-shot JSON POST. Do not finish the body if the staged
 * snapshot changes or the authorization is lost during the upload. */
internal class ReportRequestBody(
    path: String,
    session: String,
    format: ReportFormat,
    private val stage: FileChannel,
    private val snapshot: ReportSnapshot,
    private val lease: DeliveryLease,
) : RequestBody() {
    private val prefix =
        (
            JSONObject()
                .put("path", path)
                .put("session_id", session)
                .put("formats", JSONArray().put(format.extension))
                .toString()
                .dropLast(1) + ",\"content\":\""
        ).encodeToByteArray()
    private val end = "\"}".encodeToByteArray()

    override fun isOneShot() = true

    override fun contentType() = "application/json".toMediaType()

    override fun contentLength() = prefix.size + snapshot.escapedBytes + end.size

    override fun writeTo(sink: BufferedSink) {
        if (!lease.current()) throw IOException(INCOMPLETE)
        sink.write(prefix)
        val bytes = ByteArray(32768)
        val buffer = ByteBuffer.wrap(bytes)
        val hash = MessageDigest.getInstance("SHA-256")
        var offset = 0L
        while (true) {
            if (!lease.current()) throw IOException(INCOMPLETE)
            buffer.clear()
            val count = stage.read(buffer, offset)
            if (count == -1) break
            if (count == 0 || offset + count > MAX_REPORT_SOURCE_BYTES) throw IOException(INCOMPLETE)
            hash.update(bytes, 0, count)
            var start = 0
            for (index in 0 until count) {
                val escape = jsonEscapes.getOrNull(bytes[index].toInt()) ?: continue
                if (index > start) sink.write(bytes, start, index - start)
                sink.writeUtf8(escape)
                start = index + 1
            }
            if (start < count) sink.write(bytes, start, count - start)
            offset += count
        }
        if (!lease.current() || hash.digest().toByteString().hex() != snapshot.digest) throw IOException(INCOMPLETE)
        sink.write(end)
    }
}
