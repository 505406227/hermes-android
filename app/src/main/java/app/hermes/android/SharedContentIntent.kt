package app.hermes.android

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.text.Html
import kotlinx.coroutines.CancellationException

internal sealed interface SharedContentInput {
    data class Payload(
        val text: String = "",
        val uris: List<Uri> = emptyList(),
        val pdf: Boolean = false,
    ) : SharedContentInput

    data class Invalid(
        val reason: ShareText,
    ) : SharedContentInput
}

internal fun parseSharedContentIntent(intent: Intent?): SharedContentInput? {
    val action = intent?.action
    if (intent == null || (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE)) return null
    return try {
        val clip = intent.clipData
        val mime =
            intent.type
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()

        fun matches(type: String): Boolean =
            if (mime == null || mime == "*/*") {
                clip?.description?.hasMimeType(type) == true
            } else {
                android.content.ClipDescription.compareMimeTypes(mime, type)
            }
        val image = matches("image/*")
        val pdf = matches("application/pdf")
        val textual = matches("text/plain") || matches("text/html") || matches("text/uri-list")
        if (!image && !pdf && !textual) return SharedContentInput.Invalid(ShareText.UNSUPPORTED)
        val text = sharedIntentText(intent, textual)
        if (!image && !pdf) {
            return if (action == Intent.ACTION_SEND && text.isNotBlank()) {
                SharedContentInput.Payload(text = text)
            } else {
                SharedContentInput.Invalid(ShareText.NO_TEXT)
            }
        }
        if (pdf && action != Intent.ACTION_SEND) return SharedContentInput.Invalid(ShareText.ONE_PDF)
        val uris = linkedSetOf<Uri>()
        if (action == Intent.ACTION_SEND) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)?.let(uris::add)
        } else {
            intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)?.let(uris::addAll)
        }
        if (clip != null) {
            for (index in 0 until clip.itemCount) {
                clip.getItemAt(index).uri?.let(uris::add)
                if (uris.size > MAX_COMPOSER_IMAGES) break
            }
        }
        when {
            uris.isEmpty() -> SharedContentInput.Invalid(ShareText.NO_FILE)
            uris.size > MAX_COMPOSER_IMAGES -> SharedContentInput.Invalid(ShareText.TOO_MANY)
            action == Intent.ACTION_SEND && uris.size != 1 -> SharedContentInput.Invalid(ShareText.FILE_COUNT)
            uris.any { it.scheme != "content" || it.authority.isNullOrBlank() } -> SharedContentInput.Invalid(ShareText.INVALID_SOURCE)
            else -> SharedContentInput.Payload(text, uris.toList(), pdf)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        SharedContentInput.Invalid(ShareText.INVALID)
    }
}

private fun sharedIntentText(
    intent: Intent,
    includeWebUris: Boolean,
): String {
    val plain = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
    if (!plain.isNullOrBlank()) return plain

    fun fromHtml(html: String?): String? = html?.let { Html.fromHtml(it, Html.FROM_HTML_MODE_COMPACT).toString().trimEnd() }
    fromHtml(intent.getStringExtra(Intent.EXTRA_HTML_TEXT))?.takeIf(String::isNotBlank)?.let { return it }
    val clip = intent.clipData ?: return ""
    return (0 until clip.itemCount)
        .mapNotNull {
            val item = clip.getItemAt(it)
            item.text?.toString()?.takeIf(String::isNotBlank)
                ?: fromHtml(item.htmlText)?.takeIf(String::isNotBlank)
                ?: item.uri?.takeIf { uri -> includeWebUris && (uri.scheme == "http" || uri.scheme == "https") }?.toString()
        }.distinct()
        .joinToString("\n")
}

/** The exported share target can use only external URIs explicitly granted to this process. */
internal fun canReceiveSharedFile(
    context: Context,
    uri: Uri,
): Boolean {
    val authority = uri.authority?.substringAfterLast('@') ?: return false
    if (uri.scheme != "content" || authority.isBlank() || authority == "${context.packageName}.composer") return false
    val uid = Process.myUid()
    if (context.checkUriPermission(uri, Process.myPid(), uid, Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
        return false
    }
    val provider = context.packageManager.resolveContentProvider(authority, PackageManager.ComponentInfoFlags.of(0)) ?: return false
    return provider.applicationInfo.uid != uid
}
