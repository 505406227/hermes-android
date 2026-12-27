package app.hermes.android

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

internal class StagedShare(
    val intent: Intent,
    private val files: List<File> = emptyList(),
) {
    /** Only for an unpublished copy. A published URI may be opened asynchronously. */
    fun discard() {
        files.forEach { it.delete() }
    }
}

private class ShareCopies(
    private val context: Context,
) {
    private val files = mutableListOf<File>()
    private val uris = arrayListOf<Uri>()

    fun add(
        name: String,
        extension: String,
        write: (File) -> Unit,
    ) {
        require(extension.matches(Regex("[a-z0-9]{1,12}")))
        val folder = File(context.cacheDir, "transcript-shares")
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("无法创建分享文件")
        val file = File(folder, "excerpt-${UUID.randomUUID()}.$extension")
        writeStagedDocument(file, write)
        files += file
        uris += FileProvider.getUriForFile(context, "${context.packageName}.composer", file, name)
    }

    fun finish(
        intent: Intent,
        name: String,
        mime: String,
    ): StagedShare {
        val clip = ClipData.newRawUri(name, uris.first())
        if (uris.size == 1) {
            intent.putExtra(Intent.EXTRA_STREAM, uris.first())
        } else {
            intent.action = Intent.ACTION_SEND_MULTIPLE
            intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
        }
        intent.setType(mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = clip
        return StagedShare(intent, files)
    }

    fun discard() {
        files.forEach { it.delete() }
    }
}

private inline fun withShareCopies(
    context: Context,
    intent: Intent,
    name: String,
    mime: String,
    write: ShareCopies.() -> Unit,
): StagedShare {
    val copies = ShareCopies(context)
    try {
        copies.write()
        return copies.finish(intent, name, mime)
    } catch (failure: Throwable) {
        copies.discard()
        throw failure
    }
}

internal fun stagedDocumentShare(
    context: Context,
    intent: Intent,
    name: String,
    mime: String,
    bytes: ByteArray,
    extension: String,
): StagedShare =
    withShareCopies(context, intent, name, mime) {
        add(name, extension) { it.writeBytes(bytes) }
    }

internal data class TranscriptSlot(
    val entry: String,
    val index: Int,
)

internal class TranscriptImage(
    val available: () -> Boolean,
    // Only the local, receipt-matched copy already used in the chat bubble may supply a thumbnail.
    val thumbnailUri: Uri? = null,
    val fromGroup: Boolean = false,
    val read: suspend () -> ByteArray,
)

internal class TranscriptPage(
    val file: File,
    val width: Int,
    val height: Int,
)

/** The same immutable PNG files supply the preview, system share, and document output. */
internal class PreparedTranscript(
    val excerpt: TranscriptExcerpt,
    val format: TranscriptFormat,
    val text: String?,
    val pages: List<TranscriptPage>,
    private val images: Collection<TranscriptImage>,
) : java.io.Closeable {
    private val archive = pages.size > 1
    val mime = if (archive) "application/zip" else format.mime
    val name = excerpt.fileName(format).let { if (archive) it.removeSuffix(".png") + ".zip" else it }
    val asFile = text == null || text.toByteArray().size > 64 * 1024

    @Volatile private var closed = false

    fun readable(): Boolean = !closed && images.all { it.available() }

    private fun pageName(index: Int): String = excerpt.fileName(TranscriptFormat.Picture, if (archive) index + 1 else null)

    private fun InputStream.writeChecked(
        output: OutputStream,
        allowed: () -> Boolean,
    ) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = read(buffer)
            if (read < 0) break
            check(allowed() && readable())
            output.write(buffer, 0, read)
        }
    }

    fun write(
        output: OutputStream,
        allowed: () -> Boolean = { true },
    ) {
        check(readable() && allowed())
        when {
            text != null -> text.byteInputStream().use { it.writeChecked(output, allowed) }
            archive ->
                ZipOutputStream(output).use { zip ->
                    zip.setLevel(0)
                    pages.forEachIndexed { index, page ->
                        check(readable() && allowed())
                        zip.putNextEntry(ZipEntry(pageName(index)))
                        page.file.inputStream().use { it.writeChecked(zip, allowed) }
                        zip.closeEntry()
                    }
                }
            else ->
                pages
                    .single()
                    .file
                    .inputStream()
                    .use { it.writeChecked(output, allowed) }
        }
        check(readable() && allowed())
    }

    fun stage(context: Context): StagedShare {
        check(readable())
        val intent = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_SUBJECT, excerpt.subject)
        if (!asFile) {
            intent.setType("text/plain").putExtra(Intent.EXTRA_TEXT, checkNotNull(text))
            return StagedShare(intent)
        }
        return withShareCopies(context, intent, name, format.mime) {
            if (text != null) {
                add(name, format.extension) { it.writeText(text) }
            } else {
                pages.forEachIndexed { index, page ->
                    check(readable())
                    add(pageName(index), format.extension) { target ->
                        page.file.inputStream().use { input -> target.outputStream().use { input.copyTo(it) } }
                    }
                }
            }
            check(readable())
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        pages.forEach { TemporaryUse.discard(it.file) }
    }
}

internal suspend fun prepareTranscript(
    context: Context,
    excerpt: TranscriptExcerpt,
    format: TranscriptFormat,
    selected: Map<TranscriptSlot, TranscriptImage> = emptyMap(),
    rasterizeDocument: TranscriptDocumentRasterizer = { fmt, src, w -> renderOfflineDocumentBitmaps(context, fmt, src, w) },
    allowed: () -> Boolean = { true },
): PreparedTranscript {
    check(allowed())
    require(excerpt.messages.isNotEmpty())
    if (format != TranscriptFormat.Picture) {
        val body = if (format == TranscriptFormat.Markdown) excerpt.markdown() else excerpt.plainText()
        return PreparedTranscript(excerpt, format, body, emptyList(), emptyList())
    }
    val slots = excerpt.messages.flatMap { row -> row.files.indices.map { TranscriptSlot(row.key, it) } }.toSet()
    require(slots.containsAll(selected.keys))
    check(selected.values.all { it.available() })
    val files = mutableListOf<File>()

    fun reserve(): File {
        val folder = File(context.cacheDir, "transcript-previews")
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("无法创建长图预览")
        val file = File(folder, "preview-${UUID.randomUUID()}.part")
        TemporaryUse.reserve(file)
        files += file
        return file
    }
    try {
        val sources =
            selected.mapValues { (_, item) ->
                coroutineContext.ensureActive()
                check(allowed() && item.available())
                val bytes = item.read()
                check(bytes.size in 1..MAX_COMPOSER_ATTACHMENT_BYTES && imageMime(bytes) != null && allowed() && item.available())
                reserve().also { it.writeBytes(bytes) }
            }
        val pages = renderTranscript(context, excerpt, sources, ::reserve, rasterizeDocument)
        coroutineContext.ensureActive()
        check(pages.isNotEmpty() && allowed() && selected.values.all { it.available() })
        val result = PreparedTranscript(excerpt, format, null, pages, selected.values.toList())
        files.removeAll(pages.map { it.file }.toSet())
        return result
    } finally {
        files.forEach(TemporaryUse::discard)
    }
}
