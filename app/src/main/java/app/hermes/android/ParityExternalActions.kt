package app.hermes.android

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.browser.customtabs.CustomTabsIntent
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream

internal inline fun safeLaunchActivityContract(
    onLaunch: () -> Unit,
    onUnavailable: (Throwable) -> Unit,
): Boolean =
    try {
        onLaunch()
        true
    } catch (err: ActivityNotFoundException) {
        onUnavailable(err)
        false
    } catch (err: SecurityException) {
        onUnavailable(err)
        false
    }

internal fun isAllowedExternalBrowserUrl(rawUrl: String?): Boolean {
    val clean = rawUrl?.trim()?.takeIf { it.isNotEmpty() && it.none(Char::isISOControl) } ?: return false
    val parsed = clean.toHttpUrlOrNull() ?: return false
    return parsed.isHttps && parsed.username.isEmpty() && parsed.password.isEmpty()
}

internal fun launchExternalBrowserUrl(
    rawUrl: String,
    launchCustomTab: (String) -> Unit,
    launchActionView: (String) -> Unit,
): Boolean {
    val clean = rawUrl.trim()
    if (!isAllowedExternalBrowserUrl(clean)) return false
    return try {
        launchCustomTab(clean)
        true
    } catch (_: Exception) {
        try {
            launchActionView(clean)
            true
        } catch (_: Exception) {
            false
        }
    }
}

internal fun openExternalUrlWithCustomTabs(
    context: Context,
    rawUrl: String,
): Boolean =
    launchExternalBrowserUrl(
        rawUrl = rawUrl,
        launchCustomTab = { clean ->
            val uri = Uri.parse(clean)
            val customTabs =
                CustomTabsIntent
                    .Builder()
                    .setShareState(CustomTabsIntent.SHARE_STATE_ON)
                    .build()
            if (context !is Activity) {
                customTabs.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            customTabs.launchUrl(context, uri)
        },
        launchActionView = { clean ->
            val uri = Uri.parse(clean)
            context.startActivity(
                Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        },
    )

internal fun buildRedactedLogShareIntent(
    redactedText: String,
    subject: String = "Hermes 脱敏运行日志",
): Intent =
    Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, subject)
        putExtra(Intent.EXTRA_TEXT, redactedText)
    }

internal fun shareRedactedLogText(
    context: Context,
    redactedText: String,
    fallbackCopy: (String) -> Unit,
): Boolean {
    val safeText = LocalLogRedactor.redactFailClosed(redactedText, includeBanner = false)
    val shareIntent = buildRedactedLogShareIntent(safeText)
    val chooser =
        Intent.createChooser(shareIntent, "分享脱敏日志").apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    return try {
        context.startActivity(chooser)
        true
    } catch (_: Exception) {
        fallbackCopy(safeText)
        false
    }
}

internal fun readDocumentBytesBounded(
    context: Context,
    uri: Uri,
    maxBytes: Long,
): Pair<String, ByteArray> {
    val fileName =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.takeIf(String::isNotEmpty) else null
            }
        }.getOrNull() ?: uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.trim()
            ?.takeIf(String::isNotEmpty) ?: "document.bin"
    val input = context.contentResolver.openInputStream(uri) ?: throw IllegalStateException("无法读取所选文件")
    return fileName to readDocumentBytesBounded(input, maxBytes)
}

internal fun readDocumentBytesBounded(
    input: InputStream,
    maxBytes: Long,
): ByteArray =
    input.use {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            require(total <= maxBytes) { "文件超过允许的最大读取上限" }
            out.write(buf, 0, n)
        }
        out.toByteArray()
    }
