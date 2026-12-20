package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

// Keep the encoded upload below 8 MiB, including base64, escaped metadata and the RPC envelope.
internal const val MAX_COMPOSER_ATTACHMENT_BYTES = 6 * 1024 * 1024 - 4096
internal const val MAX_COMPOSER_IMAGES = 10
internal val composerImageMimes = setOf("image/jpeg", "image/png", "image/gif", "image/webp")
internal val composerBlobId = Regex("[A-Za-z0-9_-]{1,96}")
internal const val PROCESSED_PHOTO_NOTICE = "将发送处理后的副本，原图不变"

internal data class ComposerAttachment(
    val id: String,
    val name: String,
    val mime: String,
    val size: Long,
    val sourceUri: String? = null,
    val processedCopy: Boolean = false,
) {
    val isImage: Boolean get() = mime in composerImageMimes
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
                    .apply { item.sourceUri?.let { put("source", it) } },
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
        ComposerAttachment(id, name, mime, size, row.opt("source") as? String, row.opt("processedCopy") == true)
    }
}
