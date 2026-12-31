package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

// Keep the encoded upload below 8 MiB, including base64, escaped metadata and the RPC envelope.
internal const val MAX_COMPOSER_ATTACHMENT_BYTES = 6 * 1024 * 1024 - 4096
internal const val MAX_COMPOSER_IMAGES = 10
internal val composerImageMimes = setOf("image/jpeg", "image/png", "image/gif", "image/webp")
internal val composerBlobId = Regex("[A-Za-z0-9_-]{1,96}")
internal const val PROCESSED_PHOTO_NOTICE = "将发送处理后的副本，原图不变"
internal const val PROCESSED_PHOTO_UNKNOWN_ORIGINAL_NOTICE = "将发送处理后的图片副本"
internal const val PROCESSED_PHOTO_NO_ORIGINAL_NOTICE = "将发送处理后的压缩副本（未保留原图）"
internal const val PROCESSED_PHOTO_MIXED_ORIGINAL_NOTICE = "将发送处理后的图片副本（部分原图未保留）"

internal enum class ProcessedPhotoOriginalState {
    EXTERNAL_SOURCE,
    UNKNOWN,
    IN_APP_DELETED,
}

internal fun classifyProcessedPhotoOriginal(sourceUri: String?): ProcessedPhotoOriginalState {
    if (sourceUri.isNullOrBlank()) return ProcessedPhotoOriginalState.UNKNOWN
    val trimmed = sourceUri.trim()
    if (!trimmed.startsWith("content://")) return ProcessedPhotoOriginalState.UNKNOWN
    val withoutScheme = trimmed.removePrefix("content://")
    val authority = withoutScheme.substringBefore('/')
    val path = withoutScheme.substringAfter('/', "")
    return if (authority.endsWith(".composer") && path.startsWith("camera/")) {
        ProcessedPhotoOriginalState.IN_APP_DELETED
    } else {
        ProcessedPhotoOriginalState.EXTERNAL_SOURCE
    }
}

internal fun processedPhotoNoticeFor(item: ComposerAttachment): String =
    when (classifyProcessedPhotoOriginal(item.sourceUri)) {
        ProcessedPhotoOriginalState.EXTERNAL_SOURCE -> PROCESSED_PHOTO_NOTICE
        ProcessedPhotoOriginalState.UNKNOWN -> PROCESSED_PHOTO_UNKNOWN_ORIGINAL_NOTICE
        ProcessedPhotoOriginalState.IN_APP_DELETED -> PROCESSED_PHOTO_NO_ORIGINAL_NOTICE
    }

internal fun processedPhotoNoticeFor(
    items: Collection<ComposerAttachment>,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String {
    val processed = items.filter { it.processedCopy && it.isImage }
    if (processed.isEmpty()) return PROCESSED_PHOTO_NOTICE
    val states = processed.map { classifyProcessedPhotoOriginal(it.sourceUri) }.toSet()
    val copy =
        when {
            states == setOf(ProcessedPhotoOriginalState.EXTERNAL_SOURCE) -> ShareText.ORIGINAL_KEPT
            states == setOf(ProcessedPhotoOriginalState.IN_APP_DELETED) -> ShareText.ORIGINAL_REMOVED
            ProcessedPhotoOriginalState.IN_APP_DELETED in states -> ShareText.SOME_REMOVED
            else -> ShareText.UNKNOWN_ORIGINAL
        }
    return copy.localized(locale)
}

internal data class ComposerAttachment(
    val id: String,
    val name: String,
    val mime: String,
    val size: Long,
    val sourceUri: String? = null,
    val processedCopy: Boolean = false,
    val contentDigest: String? = null,
) {
    val isImage: Boolean get() = mime in composerImageMimes
}

private val attachmentDigest = Regex("[0-9a-f]{64}")

/** A provider may serve new bytes at the same URI. Missing version evidence is not a match. */
internal fun ComposerAttachment.sameImport(
    other: ComposerAttachment,
    readable: (ComposerAttachment) -> Boolean = { true },
): Boolean =
    id == other.id ||
        sourceUri != null &&
        sourceUri == other.sourceUri &&
        name == other.name &&
        mime == other.mime &&
        size == other.size &&
        contentDigest != null &&
        contentDigest == other.contentDigest &&
        readable(this)

/** Keep every existing version in order, including selections made before digests were stored. */
internal fun List<ComposerAttachment>.addingImports(
    additions: List<ComposerAttachment>,
    readable: (ComposerAttachment) -> Boolean = { true },
): List<ComposerAttachment> =
    buildList {
        addAll(this@addingImports)
        for (item in additions) {
            if (none { it.sameImport(item, readable) }) add(item)
        }
    }

/** Only the editor may replace a missing copy after the user selects that exact version again. */
internal fun List<ComposerAttachment>.mergeDraftImports(
    additions: List<ComposerAttachment>,
    readable: (ComposerAttachment) -> Boolean,
): List<ComposerAttachment> =
    buildList {
        addAll(this@mergeDraftImports)
        for (item in additions) {
            if (any { it.sameImport(item, readable) }) continue
            val lost = indexOfFirst { it.sameImport(item) }
            if (lost < 0) add(item) else set(lost, item)
        }
    }

/** Keep the original file name for export. Distinguish same-name copies in the editor. */
internal fun List<ComposerAttachment>.selectionLabel(item: ComposerAttachment): String {
    val matches = filter { it.name == item.name }
    if (matches.size < 2) return item.name
    val position = matches.indexOfFirst { it.id == item.id }
    return if (position < 0) item.name else "第 ${position + 1} 份 · ${item.name}"
}

internal fun List<ComposerAttachment>.toAttachmentJson(): JSONArray =
    JSONArray().apply {
        for (item in this@toAttachmentJson) {
            put(
                JSONObject()
                    .put("id", item.id)
                    .put("name", item.name)
                    .put("mime", item.mime)
                    .put("size", item.size)
                    .apply { if (item.processedCopy) put("processedCopy", true) }
                    .apply { item.sourceUri?.let { put("source", it) } }
                    .apply { item.contentDigest?.let { put("contentDigest", it) } },
            )
        }
    }

internal fun decodeComposerAttachments(array: JSONArray?): List<ComposerAttachment> {
    if (array == null) return emptyList()
    return List(array.length()) { index ->
        val row = requireNotNull(array.optJSONObject(index)) { "附件记录损坏" }
        val id = row.opt("id") as? String
        val name = row.opt("name") as? String
        val mime = row.opt("mime") as? String
        val size = (row.opt("size") as? Number)?.toString()?.toLongOrNull()
        require(id != null && composerBlobId.matches(id) && !name.isNullOrBlank() && !mime.isNullOrBlank()) { "附件记录损坏" }
        require(size != null && size in 0L..MAX_COMPOSER_ATTACHMENT_BYTES.toLong()) { "附件大小记录损坏" }
        val digest = (row.opt("contentDigest") as? String)?.takeIf(attachmentDigest::matches)
        ComposerAttachment(id, name, mime, size, row.opt("source") as? String, row.opt("processedCopy") == true, digest)
    }
}
