package app.hermes.android

import android.content.SharedPreferences
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.toByteString

private const val VERSION_CHANGED = "文件内容与上次取回时不同，请核对当前路径和最新消息"

/** Pin bytes to one receipt, not just the path, without persisting paths or report data. */
internal class DeliveryVersions(
    private val read: (String) -> String?,
    private val write: (String, String) -> Boolean
) {
    constructor(prefs: SharedPreferences) : this(
        read = { prefs.getString(it, null) },
        write = { key, value -> prefs.edit().putString(key, value).commit() }
    )

    suspend fun verify(
        item: SafeLibraryArtifact,
        variant: String,
        bytes: ByteArray,
        lease: DeliveryLease
    ) = withContext(Dispatchers.IO) {
        val key =
            phoneTextDigest(
                "${item.profile}\u0000${item.sessionId}\u0000${item.id}\u0000${item.messageId}\u0000$variant"
            )
        val fingerprint = bytes.toByteString().sha256().hex()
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

/** A decodable ZIP prefix alone does not imply that the archive was delivered in full. */
internal fun ByteArray.completeOffice(extension: String): Boolean {
    if (size < 22 || !matchesOffice(extension)) return false
    val bytes = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
    fun short(offset: Int) = bytes.getShort(offset).toInt() and 0xffff
    val first = maxOf(0, size - 22 - 65535)
    val end = (size - 22 downTo first).firstOrNull {
        bytes.getInt(it) == 0x06054b50 && it + 22 + short(it + 20) == size
    } ?: return false
    val count = short(end + 10)
    if (count !in 2..2048 || short(end + 8) != count || bytes.getInt(end + 4) != 0) return false
    val length = bytes.getInt(end + 12)
    val start = bytes.getInt(end + 16)
    if (length !in 1..end || start !in 1 until end || start != end - length) return false
    var offset = start
    repeat(count) {
        if (offset > end - 46 || bytes.getInt(offset) != 0x02014b50) return false
        val local = bytes.getInt(offset + 42)
        if (local !in 0..(start - 30) || bytes.getInt(local) != 0x04034b50) return false
        val nameLength = short(offset + 28)
        if (nameLength == 0 ||
            short(local + 26) != nameLength ||
            local + 30 + nameLength > start ||
            offset + 46 + nameLength > end
        ) {
            return false
        }
        for (i in 0 until nameLength) {
            if (this[local + 30 + i] !=
                this[offset + 46 + i]
            ) {
                return false
            }
        }
        offset += 46 + nameLength + short(offset + 30) + short(offset + 32)
    }
    return offset == end
}

private val pdfEnd = Regex("""startxref\s+(\d{1,10})\s+%%EOF\s*$""")
private val pdfIndex = Regex("""^(?:xref\s|\d+\s+\d+\s+obj\b)""")

internal fun ByteArray.hasPdfIndex(): Boolean {
    if (size < 48 || String(this, 0, 5, Charsets.US_ASCII) != "%PDF-") return false
    val length = minOf(1024, size)
    val trailer = String(this, size - length, length, Charsets.ISO_8859_1)
    val match = pdfEnd.find(trailer) ?: return false
    val offset = match.groupValues[1].toIntOrNull() ?: return false
    if (offset !in 8 until size - length + match.range.first) return false
    return pdfIndex.containsMatchIn(
        String(this, offset, minOf(64, size - offset), Charsets.ISO_8859_1)
    )
}

/** Have Android open the document as well. The private scratch name is unlinked before parsing. */
internal fun readableReportPdf(directory: File, bytes: ByteArray): Boolean {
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
