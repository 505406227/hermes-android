package app.hermes.android

import android.content.SharedPreferences
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.toByteString
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val VERSION_CHANGED = "文件内容与上次取回时不同，请核对当前路径和最新消息"

/** Pin bytes to one receipt, not just the path, without persisting paths or report data. */
internal class DeliveryVersions(
    private val read: (String) -> String?,
    private val write: (String, String) -> Boolean,
) {
    constructor(prefs: SharedPreferences) : this(
        read = { prefs.getString(it, null) },
        write = { key, value -> prefs.edit().putString(key, value).commit() },
    )

    suspend fun verify(
        item: SafeLibraryArtifact,
        variant: String,
        bytes: ByteArray,
        lease: DeliveryLease,
    ) = withContext(Dispatchers.IO) {
        verifyDigest(item, variant, bytes.toByteString().sha256().hex(), lease)
    }

    private fun key(
        item: SafeLibraryArtifact,
        variant: String,
    ) = phoneTextDigest(
        "${item.profile}\u0000${item.sessionId}\u0000${item.inIndexScope(item.id)}\u0000${item.messageId}\u0000$variant",
    )

    /** Opening an editor may verify an earlier receipt, never create one. */
    fun pinnedSource(
        item: SafeLibraryArtifact,
        lease: DeliveryLease,
    ): String =
        synchronized(lock) {
            lease.verify()
            val value = read(key(item, "source")) ?: throw ApiException("请先在成果中打开原件，再编辑。")
            if (item.writeDigest != null && value !in item.writeDigest.writeFingerprints().orEmpty()) {
                throw ApiException(VERSION_CHANGED)
            }
            lease.verify()
            value
        }

    fun verifyDigest(
        item: SafeLibraryArtifact,
        variant: String,
        fingerprint: String,
        lease: DeliveryLease,
    ) {
        lease.verify()
        if (variant == "source" && item.writeDigest != null && fingerprint !in item.writeDigest.writeFingerprints().orEmpty()) {
            throw ApiException("文件内容与原始写入记录不符，请回到原会话核对")
        }
        val key = key(item, variant)
        synchronized(lock) {
            lease.verify()
            when (read(key)) {
                null -> if (!write(key, fingerprint)) throw ApiException("无法记录文件版本，请检查手机存储空间")
                fingerprint -> Unit
                else -> throw ApiException(VERSION_CHANGED)
            }
        }
        lease.verify()
    }

    companion object {
        private val lock = Any()
    }
}

private fun ByteArray.deliveryView() =
    DeliveryView(size.toLong()) { offset, length ->
        require(offset >= 0 && length >= 0 && offset <= size - length)
        copyOfRange(offset.toInt(), offset.toInt() + length)
    }

internal fun ByteArray.completeOffice(extension: String): Boolean = matchesOffice(extension) && deliveryView().zipIndex()

internal fun ByteArray.hasPdfIndex(): Boolean = deliveryView().pdfIndex()

private val pdfEnd = Regex("""startxref\s+(\d{1,19})\s+%%EOF\s*$""")
private val pdfIndexStart = Regex("""^(?:xref\s|\d+\s+\d+\s+obj\b)""")

/** Small random reads let the in-memory report and the private disk copy share integrity checks. */
internal class DeliveryView(
    private val size: Long,
    private val slice: (Long, Int) -> ByteArray,
) {
    private fun block(
        offset: Long,
        length: Int,
    ) = ByteBuffer.wrap(slice(offset, length)).order(ByteOrder.LITTLE_ENDIAN)

    private fun ByteBuffer.shortAt(offset: Int) = getShort(offset).toInt() and 0xffff

    private fun ByteBuffer.unsignedAt(offset: Int) = getInt(offset).toLong() and 0xffff_ffffL

    fun zipIndex(): Boolean {
        if (size < 22) return false
        val first = maxOf(0L, size - 22 - 65535)
        val tail = block(first, (size - first).toInt())
        val end =
            (tail.limit() - 22 downTo 0).firstOrNull {
                tail.getInt(it) == 0x06054b50 && it + 22 + tail.shortAt(it + 20) == tail.limit()
            } ?: return false
        val count = tail.shortAt(end + 10)
        if (count !in 2..2048 || tail.shortAt(end + 8) != count || tail.getInt(end + 4) != 0) return false
        val length = tail.unsignedAt(end + 12)
        val start = tail.unsignedAt(end + 16)
        val limit = end + first
        if (length !in 1L..limit || start !in 1L until limit || start != limit - length) return false
        var offset = start
        repeat(count) {
            if (offset > limit - 46) return false
            val central = block(offset, 46)
            if (central.getInt(0) != 0x02014b50) return false
            val local = central.unsignedAt(42)
            if (local !in 0L..(start - 30)) return false
            val header = block(local, 30)
            if (header.getInt(0) != 0x04034b50) return false
            val nameLength = central.shortAt(28)
            if (nameLength !in 1..1024 ||
                header.shortAt(26) != nameLength ||
                local + 30 + nameLength > start ||
                offset + 46 + nameLength > limit ||
                !slice(local + 30, nameLength).contentEquals(slice(offset + 46, nameLength))
            ) {
                return false
            }
            offset += 46 + nameLength + central.shortAt(30) + central.shortAt(32)
        }
        return offset == limit
    }

    fun pdfIndex(): Boolean {
        if (size < 48 || String(slice(0, 5), Charsets.US_ASCII) != "%PDF-") return false
        val length = minOf(1024L, size).toInt()
        val trailer = String(slice(size - length, length), Charsets.ISO_8859_1)
        val match = pdfEnd.find(trailer) ?: return false
        val offset = match.groupValues[1].toLongOrNull() ?: return false
        if (offset !in 8L until size - length + match.range.first) return false
        return pdfIndexStart.containsMatchIn(String(slice(offset, minOf(64L, size - offset).toInt()), Charsets.ISO_8859_1))
    }
}

internal interface StagedPdfReader : Closeable {
    fun readable(): Boolean
}

/** Hold a read-only descriptor to the empty stage before unlinking it. Android
 * checks the first and last pages in place, without a second copy of the PDF. */
internal class AndroidReportPdf(
    file: File,
) : StagedPdfReader {
    private val input = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)

    override fun readable(): Boolean =
        try {
            PdfRenderer(input).use { pdf ->
                pdf.pageCount > 0 &&
                    setOf(0, pdf.pageCount - 1).all { page ->
                        pdf.openPage(page).use { it.width > 0 && it.height > 0 }
                    }
            }
        } catch (_: Exception) {
            false
        }

    override fun close() = input.close()
}
