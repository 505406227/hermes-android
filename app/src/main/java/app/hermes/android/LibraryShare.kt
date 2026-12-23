package app.hermes.android

import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun LibraryTransferContent.share(
    context: Context,
    original: ByteArray?,
): StagedShare {
    val intent = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_SUBJECT, name.take(128))
    val bytes =
        if (text == null) {
            requireNotNull(original).also { verifiedSize(it) }
        } else {
            text.encodeToByteArray()
        }
    if (mime == "text/plain" && text != null && bytes.size <= 64 * 1024) {
        return StagedShare(intent.setType(mime).putExtra(Intent.EXTRA_TEXT, text))
    }
    val extension =
        when (mime) {
            "text/plain" -> "txt"
            "text/csv" -> "csv"
            "image/svg+xml" -> "svg"
            else ->
                MimeTypeMap
                    .getSingleton()
                    .getExtensionFromMimeType(mime)
                    ?.takeIf { it.matches(Regex("[a-z0-9]{1,12}")) } ?: "bin"
        }
    val display = if (mime == "text/plain" && text != null) sanitizeExportFileName(name, extension, "消息") else name
    return stagedDocumentShare(context, intent, display, mime, bytes, extension)
}

internal suspend fun shareLibraryEntry(
    context: Context,
    item: SafeLibraryArtifact,
    content: LibraryTransferContent,
    actions: LibraryActions,
    authorized: DeliveryPermission,
    show: (Intent) -> Unit = { context.startActivity(Intent.createChooser(it, "分享成果")) },
) {
    var staged: StagedShare? = null
    try {
        fun accessible() = authorized() && actions.canRead(item) && (content.text != null || actions.downloadable(item))
        check(accessible() && item.transferContent() == content)
        val original = if (content.text == null) actions.download(item) else null
        check(accessible())
        withContext(Dispatchers.IO) { staged = content.share(context, original) }
        check(accessible())
        show(requireNotNull(staged).intent)
        staged = null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        Toast.makeText(context, "无法分享，请检查原件和访问权限", Toast.LENGTH_SHORT).show()
    } finally {
        staged?.discard()
    }
}
