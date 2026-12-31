package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.TextRange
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

    fun isSafeClipboardImageUri(
        uriString: String?,
        ownComposerAuthority: String? = null,
    ): Boolean {
        val trimmed = uriString?.trim() ?: return false
        if (trimmed.isEmpty() || trimmed.any { it.isISOControl() || it.isWhitespace() }) return false
        if (!trimmed.startsWith("content://", ignoreCase = true)) return false
        val rawAuthority =
            trimmed
                .substring(10)
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
        val authority = normalizedContentAuthority(rawAuthority) ?: return false
        if (ownComposerAuthority != null && authority.equals(ownComposerAuthority, ignoreCase = true)) return false
        return true
    }

    fun isPastedContentFileName(nameOrPath: String): Boolean = pastedContentNameRegex.containsMatchIn(nameOrPath.trim())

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
        val shortHex =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(8)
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
        ownComposerAuthority: String? = null,
    ): ClipboardPastePayload {
        val validImages =
            imageItems.filter { (uri, mime) ->
                isSafeClipboardImageUri(uri, ownComposerAuthority) && isSupportedImageMime(mime)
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
    val ownAuthority = "${context.packageName}.composer"
    val myUid = Process.myUid()

    fun isAllowedExternalUri(uri: Uri): Boolean {
        val authority = normalizedContentAuthority(uri.authority) ?: return false
        if (!isAllowedExternalContentAuthority(uri.authority, ownAuthority)) return false
        val provider = context.packageManager.resolveContentProvider(authority, PackageManager.ComponentInfoFlags.of(0))
        return !isSameProcessContentProvider(provider?.applicationInfo?.uid, myUid)
    }
    val imagePairs = ArrayList<Pair<String, String>>()
    val textBuilder = StringBuilder()

    for (i in 0 until clip.itemCount) {
        val item = clip.getItemAt(i)
        val uri: Uri? = item.uri
        val allowedContentUri = uri != null && uri.scheme.equals("content", ignoreCase = true) && isAllowedExternalUri(uri)
        if (allowedContentUri) {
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
        // Avoid coercing arbitrary URI providers or serializing intents into a message.
        val coerced =
            item.text?.toString() ?: when {
                uri == null -> null
                allowedContentUri && resolver.getType(uri)?.startsWith("text/") == true -> {
                    val bytes = resolver.openInputStream(uri)?.use { it.readNBytes(SmartPastePolicy.MAX_PASTE_BYTES.toInt() + 1) }
                    if (bytes == null || bytes.size.toLong() > SmartPastePolicy.MAX_PASTE_BYTES) {
                        return ClipboardPastePayload.Error("文件无法读取或过大。请从文件选择。")
                    }
                    bytes.decodeToString(throwOnInvalidSequence = true)
                }
                uri.scheme == "http" || uri.scheme == "https" -> uri.toString()
                else -> null
            }
        if (!coerced.isNullOrEmpty()) {
            if (textBuilder.isNotEmpty()) textBuilder.append('\n')
            if (textBuilder.length.toLong() + coerced.length > SmartPastePolicy.MAX_PASTE_BYTES) {
                return ClipboardPastePayload.Error("内容过长。请从文件选择。")
            }
            textBuilder.append(coerced)
        }
    }
    return SmartPastePolicy.classifyClipboardEntries(
        imageItems = imagePairs,
        text = textBuilder.toString().takeIf { it.isNotEmpty() },
        ownComposerAuthority = ownAuthority,
    )
}

internal fun inspectSystemClipboard(context: Context): ClipboardPastePayload {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return ClipboardPastePayload.Empty
    return inspectAndroidClipData(context, manager.primaryClip)
}

private const val PASTE_PREFIX = "hermes-paste:"

internal val ComposerAttachment.isClipboardText: Boolean
    get() = !isImage && sourceUri?.startsWith(PASTE_PREFIX) == true && SmartPastePolicy.isPastedContentFileName(name)

internal fun ComposerAttachmentStore.importPastedText(text: PastedTextAttachment): ComposerAttachment =
    importFile(text.fileName, text.mimeType, text.utf8Bytes, text.toBytes(), PASTE_PREFIX + text.id)

/** A clipboard read may finish after another draft, grant, or selection has taken its place. */
internal class PasteTarget(
    private val owner: SessionState,
) {
    private val profile = owner.botProfile
    private val slot = owner.composerSlot
    private val access = owner.accessRevision
    private val editor = owner.composerEditor.text
    private val cursor = owner.composerEditor.selection
    private val attachments = owner.draftAttachments
    private val queue = owner.queue

    fun current(session: SessionState): Boolean =
        session === owner &&
            session.botProfile == profile &&
            session.composerSlot == slot &&
            session.accessRevision == access &&
            !session.stale &&
            !session.previewUnavailable &&
            !session.directoryViewOnly &&
            session.composerEditor.text === editor &&
            session.composerEditor.selection == cursor &&
            session.draftAttachments === attachments &&
            session.queue === queue &&
            !session.preparingPhonePrompt &&
            !session.workflow.writing &&
            !session.replacement.writing &&
            session.sideImageDispatch == null &&
            queue.steering?.keptDraft != true

    fun insert(text: String): Boolean {
        if (!current(owner) || text.isEmpty()) return false
        val draft = editor.toString().replaceRange(cursor.min, cursor.max, text)
        if (!owner.saveComposer(queue, draft)) return false
        owner.composerEditor.edit { selection = TextRange(cursor.min + text.length) }
        return true
    }

    /** Remove the file and add its full text in a single commit. Never overwrite another selection. */
    fun expand(
        file: ComposerAttachment,
        text: String,
    ): Boolean {
        if (!current(owner) ||
            !file.isClipboardText ||
            file !in attachments ||
            text.toByteArray().size.toLong() != file.size
        ) {
            return false
        }
        val draft = if (editor.isEmpty()) text else editor.toString() + "\n\n" + text
        return owner.saveComposer(queue, draft, attachments - file, editingAttachments = true)
    }
}
