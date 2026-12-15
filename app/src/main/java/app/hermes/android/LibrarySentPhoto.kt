package app.hermes.android

import org.json.JSONObject

/**
 * An index into one previously verified send receipt. No URI, local blob ID or upload path
 * is retained here. Keeping the index doesn't extend the lifetime of the receipt or bytes.
 */
internal data class LibrarySentPhoto(
    val index: Int,
    val mime: String,
    val size: Long,
    val digest: String,
    val proof: String,
) {
    val valid: Boolean
        get() =
            index in 0 until MAX_COMPOSER_IMAGES &&
                mime in composerImageMimes &&
                size in 1L..MAX_COMPOSER_ATTACHMENT_BYTES.toLong() &&
                sha256.matches(digest) &&
                sha256.matches(proof)

    fun encode(): JSONObject =
        JSONObject()
            .put("index", index)
            .put("mime", mime)
            .put("size", size)
            .put("sha256", digest)
            .put("proof", proof)

    fun matches(
        target: SentPhotoTarget,
        receipt: String?,
        now: Long,
    ): Boolean =
        valid &&
            receipt != null &&
            SentPhotoTarget.fresh(receipt, now) &&
            proof == stamp(target, receipt, index, digest, size, mime)

    fun resolve(
        target: SentPhotoTarget,
        receipt: String?,
        now: Long,
    ): ComposerAttachment? {
        if (receipt == null || !matches(target, receipt, now)) return null
        return runCatching {
            val recorded = JSONObject(receipt.substringAfter(':')).getJSONArray("files")
            decodeComposerAttachments(recorded).getOrNull(index)?.takeIf {
                it.isImage && it.mime == mime && it.size == size && it.sourceUri == null
            }
        }.getOrNull()
    }

    companion object {
        private val sha256 = Regex("[0-9a-f]{64}")

        private fun stamp(
            target: SentPhotoTarget,
            receipt: String,
            index: Int,
            digest: String,
            size: Long,
            mime: String,
        ): String = phoneTextDigest("${target.key}\n$index\n$digest\n$size\n$mime\n$receipt")

        fun from(
            target: SentPhotoTarget,
            receipt: String,
            index: Int,
            file: ComposerAttachment,
            digest: String,
        ): LibrarySentPhoto =
            LibrarySentPhoto(index, file.mime, file.size, digest, stamp(target, receipt, index, digest, file.size, file.mime))

        fun decode(row: JSONObject): LibrarySentPhoto? =
            runCatching {
                LibrarySentPhoto(
                    row.getInt("index"),
                    row.getString("mime"),
                    row.getLong("size"),
                    row.getString("sha256"),
                    row.getString("proof"),
                ).takeIf { it.valid }
            }.getOrNull()
    }
}
