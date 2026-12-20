package app.hermes.android

import android.content.SharedPreferences
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.toByteString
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

    fun verifyDigest(
        item: SafeLibraryArtifact,
        variant: String,
        fingerprint: String,
        lease: DeliveryLease,
    ) {
        val key =
            phoneTextDigest(
                "${item.profile}\u0000${item.sessionId}\u0000${item.id}\u0000${item.messageId}\u0000$variant",
            )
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

internal fun ByteArray.completeOffice(extension: String): Boolean =
    matchesOffice(extension) && DeliveryView(size) { offset, length -> copyOfRange(offset, offset + length) }.zipIndex()

internal fun ByteArray.hasPdfIndex(): Boolean = DeliveryView(size) { offset, length -> copyOfRange(offset, offset + length) }.pdfIndex()

private val pdfEnd = Regex("""startxref\s+(\d{1,10})\s+%%EOF\s*$""")
private val pdfIndexStart = Regex("""^(?:xref\s|\d+\s+\d+\s+obj\b)""")

/** Small random reads let the in-memory report and the private disk copy share integrity checks. */
internal class DeliveryView(
    private val size: Int,
    private val slice: (Int, Int) -> ByteArray,
) {
    private fun block(
        offset: Int,
        length: Int,
    ) = ByteBuffer.wrap(slice(offset, length)).order(ByteOrder.LITTLE_ENDIAN)

    private fun ByteBuffer.shortAt(offset: Int) = getShort(offset).toInt() and 0xffff

    fun zipIndex(): Boolean {
        if (size < 22) return false
        val first = maxOf(0, size - 22 - 65535)
        val tail = block(first, size - first)
        val end =
            (tail.limit() - 22 downTo 0).firstOrNull {
                tail.getInt(it) == 0x06054b50 && it + 22 + tail.shortAt(it + 20) == tail.limit()
            } ?: return false
        val count = tail.shortAt(end + 10)
        if (count !in 2..2048 || tail.shortAt(end + 8) != count || tail.getInt(end + 4) != 0) return false
        val length = tail.getInt(end + 12)
        val start = tail.getInt(end + 16)
        val limit = end + first
        if (length !in 1..limit || start !in 1 until limit || start != limit - length) return false
        var offset = start
        repeat(count) {
            if (offset > limit - 46) return false
            val central = block(offset, 46)
            if (central.getInt(0) != 0x02014b50) return false
            val local = central.getInt(42)
            if (local !in 0..(start - 30)) return false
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
        val length = minOf(1024, size)
        val trailer = String(slice(size - length, length), Charsets.ISO_8859_1)
        val match = pdfEnd.find(trailer) ?: return false
        val offset = match.groupValues[1].toIntOrNull() ?: return false
        if (offset !in 8 until size - length + match.range.first) return false
        return pdfIndexStart.containsMatchIn(String(slice(offset, minOf(64, size - offset)), Charsets.ISO_8859_1))
    }
}

/** Have Android open the document as well. The private scratch name is unlinked before parsing. */
internal fun readableReportPdf(
    directory: File,
    bytes: ByteArray,
): Boolean {
    if (!bytes.hasPdfIndex()) return false
    val scratch = File.createTempFile("report-check-", ".tmp", directory)
    return try {
        scratch.writeBytes(bytes)
        ParcelFileDescriptor.open(scratch, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            scratch.delete()
            PdfRenderer(descriptor).use { pdf ->
                if (pdf.pageCount <= 0) return false
                for (page in setOf(0, pdf.pageCount - 1)) {
                    pdf.openPage(page).use { if (it.width <= 0 || it.height <= 0) return false }
                }
                true
            }
        }
    } catch (_: Exception) {
        false
    } finally {
        scratch.delete()
    }
}
