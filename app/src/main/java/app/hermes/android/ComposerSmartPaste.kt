package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.UUID

/**
 * Large-paste collapse & clipboard image paste policy aligned with Hermes Desktop (`large-paste.ts`):
 * - Pastes > 4 KiB UTF-8 bytes OR >= 20 lines automatically collapse into an attachable file pill
 *   with expandable preview and one-tap "convert to inline text" toggle.
 * - Clipboard image URIs are detected cleanly for composer attachment intake.
 */
internal object SmartPastePolicy {
    const val LARGE_PASTE_BYTE_THRESHOLD: Int = 4 * 1024
    const val LARGE_PASTE_LINE_THRESHOLD: Int = 20
    const val MAX_PASTE_BYTES: Long = MAX_COMPOSER_ATTACHMENT_BYTES.toLong()
    const val PREVIEW_MAX_LINES: Int = 8
    const val PREVIEW_MAX_CHARS: Int = 480

    private val pastedContentNameRegex = Regex("""(?:^|[\\/])pasted_content_[\w-]+\.[a-z0-9]+$""", RegexOption.IGNORE_CASE)

    val supportedClipboardImageMimes: Set<String> =
        setOf("image/png", "image/jpeg", "image/webp", "image/gif", "image/avif")

    fun isSupportedImageMime(mime: String?): Boolean {
        val clean = mime?.trim()?.lowercase()?.substringBefore(';') ?: return false
        return clean in supportedClipboardImageMimes
    }

    fun isSafeClipboardImageUri(uriString: String?): Boolean {
        val trimmed = uriString?.trim() ?: return false
        if (trimmed.isEmpty() || trimmed.any { it.isISOControl() || it.isWhitespace() }) return false
        val scheme = trimmed.substringBefore(':', "").lowercase()
        return scheme == "content"
    }

    fun isPastedContentFileName(nameOrPath: String): Boolean =
        pastedContentNameRegex.containsMatchIn(nameOrPath.trim())

    fun formatByteSize(bytes: Long): String =
        when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
            else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
        }

    fun inferExtensionAndMime(text: String): Pair<String, String> {
        val sample = text.trimStart()
        return when {
            (sample.startsWith("{") && sample.trimEnd().endsWith("}")) ||
                (sample.startsWith("[") && sample.trimEnd().endsWith("]")) ->
                "json" to "application/json"
            sample.startsWith("<!doctype html", ignoreCase = true) ||
                sample.startsWith("<html", ignoreCase = true) ->
                "html" to "text/html"
            sample.startsWith("<?xml", ignoreCase = true) || sample.startsWith("<svg", ignoreCase = true) ->
                "xml" to "application/xml"
            sample.startsWith("package ") && ("fun " in sample || "class " in sample) ->
                "kt" to "text/plain"
            sample.startsWith("def ") || sample.startsWith("import ") && ":" in sample.lineSequence().take(8).joinToString("\n") ->
                "py" to "text/plain"
            sample.startsWith("# ") || sample.startsWith("## ") ->
                "md" to "text/markdown"
            else -> "txt" to "text/plain"
        }
    }

    fun evaluateTextPaste(
        rawText: String,
        byteThreshold: Int = LARGE_PASTE_BYTE_THRESHOLD,
        lineThreshold: Int = LARGE_PASTE_LINE_THRESHOLD,
        maxBytes: Long = MAX_PASTE_BYTES,
        nowMs: Long = System.currentTimeMillis(),
    ): SmartPasteDecision {
        if (rawText.isEmpty()) return SmartPasteDecision.InsertInline("")
        val normalized = rawText.replace("\r\n", "\n").replace('\r', '\n')
        val utf8Bytes = normalized.toByteArray(Charsets.UTF_8).size.toLong()
        if (utf8Bytes > maxBytes) {
            return SmartPasteDecision.TooLarge(byteCount = utf8Bytes, maxBytes = maxBytes)
        }
        val lineCount = normalized.count { it == '\n' } + 1
        val shouldCollapse =
            (byteThreshold > 0 && utf8Bytes > byteThreshold.toLong()) ||
                (lineThreshold > 0 && lineCount >= lineThreshold)
        if (!shouldCollapse) {
            return SmartPasteDecision.InsertInline(rawText)
        }
        val (ext, mime) = inferExtensionAndMime(normalized)
        val shortHex = UUID.randomUUID().toString().replace("-", "").take(8)
        val fileName = "pasted_content_${nowMs}_$shortHex.$ext"
        val preview = buildPreviewExcerpt(normalized)
        return SmartPasteDecision.CollapseAsAttachment(
            PastedTextAttachment(
                id = "paste-$shortHex",
                fileName = fileName,
                mimeType = mime,
                fullText = normalized,
                utf8Bytes = utf8Bytes,
                lineCount = lineCount,
                previewExcerpt = preview,
                expanded = false,
                createdAtMs = nowMs,
            ),
        )
    }

    fun buildPreviewExcerpt(text: String): String {
        val lines = text.lineSequence().take(PREVIEW_MAX_LINES + 1).toList()
        val joined = lines.take(PREVIEW_MAX_LINES).joinToString("\n")
        val clipped =
            if (joined.length > PREVIEW_MAX_CHARS) {
                joined.take(PREVIEW_MAX_CHARS - 1) + "…"
            } else if (lines.size > PREVIEW_MAX_LINES) {
                "$joined\n…"
            } else {
                joined
            }
        return clipped
    }

    fun classifyClipboardEntries(
        imageItems: List<Pair<String, String>>,
        text: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): ClipboardPastePayload {
        val validImages =
            imageItems.filter { (uri, mime) ->
                isSafeClipboardImageUri(uri) && isSupportedImageMime(mime)
            }
        if (validImages.isNotEmpty()) {
            return ClipboardPastePayload.Images(
                uris = validImages.map { it.first },
                mimeTypes = validImages.map { it.second.lowercase().substringBefore(';') },
            )
        }
        val rawText = text.orEmpty()
        if (rawText.isEmpty()) return ClipboardPastePayload.Empty
        return when (val decision = evaluateTextPaste(rawText, nowMs = nowMs)) {
            is SmartPasteDecision.InsertInline -> ClipboardPastePayload.InlineText(decision.text)
            is SmartPasteDecision.CollapseAsAttachment -> ClipboardPastePayload.CollapsedText(decision.attachment)
            is SmartPasteDecision.TooLarge -> ClipboardPastePayload.Error("粘贴内容超过 ${formatByteSize(decision.maxBytes)} 上限")
        }
    }
}

@Immutable
internal data class PastedTextAttachment(
    val id: String,
    val fileName: String,
    val mimeType: String,
    val fullText: String,
    val utf8Bytes: Long,
    val lineCount: Int,
    val previewExcerpt: String,
    val expanded: Boolean = false,
    val createdAtMs: Long = 0L,
) {
    val sizeLabel: String get() = SmartPastePolicy.formatByteSize(utf8Bytes)
    fun toBytes(): ByteArray = fullText.toByteArray(Charsets.UTF_8)
}

internal sealed interface SmartPasteDecision {
    data class InsertInline(
        val text: String,
    ) : SmartPasteDecision

    data class CollapseAsAttachment(
        val attachment: PastedTextAttachment,
    ) : SmartPasteDecision

    data class TooLarge(
        val byteCount: Long,
        val maxBytes: Long,
    ) : SmartPasteDecision
}

internal sealed interface ClipboardPastePayload {
    data object Empty : ClipboardPastePayload

    data class Images(
        val uris: List<String>,
        val mimeTypes: List<String>,
    ) : ClipboardPastePayload

    data class InlineText(
        val text: String,
    ) : ClipboardPastePayload

    data class CollapsedText(
        val attachment: PastedTextAttachment,
    ) : ClipboardPastePayload

    data class Error(
        val message: String,
    ) : ClipboardPastePayload
}

/**
 * Inspects Android 14+ [ClipData] for pasted images or text (supports Gboard / browser / screenshot paste).
 */
internal fun inspectAndroidClipData(
    context: Context,
    clip: ClipData?,
): ClipboardPastePayload {
    if (clip == null || clip.itemCount == 0) return ClipboardPastePayload.Empty
    val resolver = context.contentResolver
    val imagePairs = ArrayList<Pair<String, String>>()
    val textBuilder = StringBuilder()

    for (i in 0 until clip.itemCount) {
        val item = clip.getItemAt(i)
        val uri: Uri? = item.uri
        if (uri != null && uri.scheme.equals("content", ignoreCase = true)) {
            val mime =
                runCatching { resolver.getType(uri) }.getOrNull()
                    ?: (0 until clip.description.mimeTypeCount)
                        .map { clip.description.getMimeType(it) }
                        .firstOrNull(SmartPastePolicy::isSupportedImageMime)
            if (SmartPastePolicy.isSupportedImageMime(mime)) {
                imagePairs += uri.toString() to mime!!
                continue
            }
        }
        val coerced = runCatching { item.coerceToText(context)?.toString() }.getOrNull()
        if (!coerced.isNullOrEmpty()) {
            if (textBuilder.isNotEmpty()) textBuilder.append('\n')
            textBuilder.append(coerced)
        }
    }
    return SmartPastePolicy.classifyClipboardEntries(
        imageItems = imagePairs,
        text = textBuilder.toString().takeIf { it.isNotEmpty() },
    )
}

internal fun inspectSystemClipboard(context: Context): ClipboardPastePayload {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return ClipboardPastePayload.Empty
    return inspectAndroidClipData(context, manager.primaryClip)
}

/**
 * Per-session isolated controller for collapsed large-paste pills & clipboard image paste detection.
 * Never auto-sends; user can preview, expand back to inline text, or remove before submitting.
 */
internal class SmartPasteController(
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val pastesBySession = mutableStateMapOf<String, List<PastedTextAttachment>>()
    private val noticeBySession = mutableStateMapOf<String, String>()

    fun pastesFor(sessionKey: String): List<PastedTextAttachment> = pastesBySession[sessionKey].orEmpty()

    fun noticeFor(sessionKey: String): String? = noticeBySession[sessionKey]

    fun handleTextPaste(
        sessionKey: String,
        rawText: String,
        onInsertInline: (String) -> Unit,
    ): SmartPasteDecision {
        noticeBySession.remove(sessionKey)
        val decision = SmartPastePolicy.evaluateTextPaste(rawText, nowMs = clock())
        when (decision) {
            is SmartPasteDecision.InsertInline -> onInsertInline(decision.text)
            is SmartPasteDecision.CollapseAsAttachment -> {
                val existing = pastesBySession[sessionKey].orEmpty()
                pastesBySession[sessionKey] = existing + decision.attachment
                noticeBySession[sessionKey] =
                    "已将大段粘贴折叠为附件（${decision.attachment.sizeLabel} · ${decision.attachment.lineCount} 行）"
            }
            is SmartPasteDecision.TooLarge -> {
                noticeBySession[sessionKey] =
                    "粘贴内容过大（${SmartPastePolicy.formatByteSize(decision.byteCount)}），超过上限"
            }
        }
        return decision
    }

    fun handleClipboardPayload(
        sessionKey: String,
        payload: ClipboardPastePayload,
        onInsertInline: (String) -> Unit,
        onAttachImageUris: (List<String>) -> Unit,
    ) {
        noticeBySession.remove(sessionKey)
        when (payload) {
            ClipboardPastePayload.Empty -> Unit
            is ClipboardPastePayload.Images -> {
                onAttachImageUris(payload.uris)
                noticeBySession[sessionKey] = "已从剪贴板识别 ${payload.uris.size} 张图片"
            }
            is ClipboardPastePayload.InlineText -> onInsertInline(payload.text)
            is ClipboardPastePayload.CollapsedText -> {
                pastesBySession[sessionKey] = pastesBySession[sessionKey].orEmpty() + payload.attachment
                noticeBySession[sessionKey] =
                    "已折叠粘贴内容（${payload.attachment.sizeLabel} · ${payload.attachment.lineCount} 行）"
            }
            is ClipboardPastePayload.Error -> noticeBySession[sessionKey] = payload.message
        }
    }

    fun togglePreviewExpanded(
        sessionKey: String,
        pasteId: String,
    ) {
        val list = pastesBySession[sessionKey] ?: return
        pastesBySession[sessionKey] =
            list.map { item -> if (item.id == pasteId) item.copy(expanded = !item.expanded) else item }
    }

    fun convertToInlineText(
        sessionKey: String,
        pasteId: String,
        onInsertInline: (String) -> Unit,
    ): Boolean {
        val list = pastesBySession[sessionKey] ?: return false
        val target = list.firstOrNull { it.id == pasteId } ?: return false
        pastesBySession[sessionKey] = list.filterNot { it.id == pasteId }
        onInsertInline(target.fullText)
        return true
    }

    fun removePaste(
        sessionKey: String,
        pasteId: String,
    ) {
        val list = pastesBySession[sessionKey] ?: return
        val next = list.filterNot { it.id == pasteId }
        if (next.isEmpty()) pastesBySession.remove(sessionKey) else pastesBySession[sessionKey] = next
    }

    fun clearSession(sessionKey: String) {
        pastesBySession.remove(sessionKey)
        noticeBySession.remove(sessionKey)
    }

    fun clearNotice(sessionKey: String) {
        noticeBySession.remove(sessionKey)
    }
}

/**
 * Compact composer pill tray for collapsed large pastes, with inline preview expand toggle
 * and one-tap convert-to-inline-text or remove actions.
 */
@Composable
internal fun CollapsedPasteTray(
    p: Palette,
    pastes: List<PastedTextAttachment>,
    onToggleExpand: (String) -> Unit,
    onConvertToInline: (String) -> Unit,
    onRemove: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (pastes.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth().testTag("collapsed-paste-tray"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (item in pastes) {
                Row(
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (item.expanded) p.accentSoft else p.chip)
                            .border(1.dp, if (item.expanded) p.accent else p.line, RoundedCornerShape(14.dp))
                            .clickable { onToggleExpand(item.id) }
                            .padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp)
                            .testTag("paste-pill-${item.id}"),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppIcon(AppIconName.Doc, size = 14.dp, tint = p.accent)
                    Text(
                        text = "已粘贴内容 · ${item.sizeLabel} · ${item.lineCount}行",
                        color = p.ink,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    AppIcon(
                        name = AppIconName.Close,
                        size = 14.dp,
                        tint = p.ink2,
                        contentDescription = "移除粘贴内容",
                        modifier = Modifier.clickable { onRemove(item.id) },
                    )
                }
            }
        }
        for (item in pastes) {
            if (!item.expanded) continue
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(p.surface)
                        .border(1.dp, p.line, RoundedCornerShape(12.dp))
                        .padding(10.dp)
                        .testTag("paste-preview-${item.id}"),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "${item.fileName} (${item.sizeLabel})",
                        color = p.ink2,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "展开为正文",
                        color = p.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier =
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onConvertToInline(item.id) }
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
                Text(
                    text = item.previewExcerpt,
                    color = p.ink,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    lineHeight = 15.sp,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 140.dp)
                            .verticalScroll(rememberScrollState()),
                )
            }
        }
    }
}
