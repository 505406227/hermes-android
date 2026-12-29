package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

private val maxReceiptAge = TimeUnit.DAYS.toMillis(1)
private val sha256Text = Regex("[0-9a-f]{64}")

/** The only authority for a thumbnail is a local upload bound to a confirmed physical user row. */
internal data class SentPhotoTarget(
    val owner: NativeUploadOwner,
    val session: String,
    val row: Long,
) {
    val key: String = sessionPrefix(owner, session) + row

    fun record(
        uploadSession: String,
        checkpoint: NativeCheckpoint,
        input: String,
        now: Long,
    ): String? {
        val uploads = checkpoint.uploads
        if (session.isBlank() ||
            uploadSession.isBlank() ||
            row <= 0 ||
            checkpoint.admissionId.isBlank() ||
            !checkpoint.maybeAccepted ||
            uploads.owner != owner ||
            uploads.inFlight.isNotEmpty() ||
            checkpoint.attachments.none { it.isImage } ||
            runCatching { checkpoint.verifyUploads(uploadSession) }.isFailure
        ) {
            return null
        }
        val imagePairs = checkpoint.attachments.zip(uploads.receipts).filter { (attachment, _) -> attachment.isImage }
        val images =
            imagePairs.map { (_, receipt) ->
                val name = receipt.reference.substringAfterLast('/').substringAfterLast('\\')
                if (!uploadImageName.matches(name)) return null
                RetainedImage(receipt.imageDigest?.takeIf(sha256Text::matches) ?: return null, name)
            }
        val files = imagePairs.map { (attachment, _) -> attachment.copy(sourceUri = null) }
        if (files.size != images.size) return null
        val params = checkpoint.submitParams(uploadSession, input, "", false)
        val caption = params.getString("text")
        val enriched = params.opt("api_text") as? String ?: caption
        val payload =
            JSONObject()
                .put("caption", phoneTextDigest(caption))
                .put("full", phoneTextDigest(enriched))
                .put("length", caption.length)
                .put("files", files.toAttachmentJson())
                .put("image_hashes", JSONArray(images.map { it.sha256 }))
                .toString()
        val data = "$now:$payload"
        return stamp(images, data) + data
    }

    /** No host filename, media path, picker URI, user text or phone context is saved in this receipt. */
    fun match(
        encoded: String,
        history: NativeImageHistory,
        now: Long,
    ): SentPhotoMatch? =
        runCatching {
            if (history.images.size !in 1..MAX_COMPOSER_IMAGES || !fresh(encoded, now)) return null
            val body = encoded.substring(64)
            if (!encoded.startsWith(stamp(history.images, body))) return null
            val data = JSONObject(body.substringAfter(':'))
            val text = history.text
            val clean = data.getString("caption")
            val hash = phoneTextDigest(text)
            if (hash != clean && (!history.native || hash != data.getString("full"))) return null
            val length = data.getInt("length")
            if (length !in 0..text.length) return null
            val caption = text.takeLast(length)
            if (phoneTextDigest(caption) != clean) return null
            val files = decodeComposerAttachments(data.getJSONArray("files"))
            if (files.size != history.images.size || files.any { !it.isImage || it.sourceUri != null }) return null
            val sources =
                files.mapIndexed { index, file ->
                    LibrarySentPhoto.from(this, encoded, index, file, history.images[index].sha256)
                }
            SentPhotoMatch(caption, files, sources)
        }.getOrNull()

    /** A bubble created on this device still has the original attachment IDs. Names alone are never sufficient. */
    fun liveSource(
        encoded: String,
        localId: String,
        now: Long,
    ): LibrarySentPhoto? =
        runCatching {
            if (!fresh(encoded, now) || localId.isBlank()) return null
            val body = JSONObject(encoded.substringAfter(':'))
            val files = decodeComposerAttachments(body.getJSONArray("files"))
            val hashes = body.getJSONArray("image_hashes")
            if (files.size !in 1..MAX_COMPOSER_IMAGES || files.size != hashes.length()) return null
            val position = files.indices.singleOrNull { files[it].id == localId } ?: return null
            val file = files[position].takeIf { it.sourceUri == null && it.isImage } ?: return null
            LibrarySentPhoto.from(this, encoded, position, file, hashes.getString(position)).takeIf { it.valid }
        }.getOrNull()

    private fun stamp(
        images: List<RetainedImage>,
        body: String,
    ): String {
        val ordered = images.joinToString("\n") { it.sha256 + "/" + it.upload }
        return phoneTextDigest("$key\n$ordered\n$body")
    }

    companion object {
        fun profilePrefix(owner: NativeUploadOwner): String = phoneTextDigest(owner.accountKey) + "." + phoneTextDigest(owner.profile) + "."

        fun sessionPrefix(
            owner: NativeUploadOwner,
            session: String,
        ): String = profilePrefix(owner) + phoneTextDigest(session) + "."

        fun timestamp(value: String): Long? {
            val end = value.indexOf(':', 64)
            return if (end in 65..83) value.substring(64, end).toLongOrNull() else null
        }

        fun fresh(
            value: String,
            now: Long,
        ): Boolean {
            val created = timestamp(value) ?: return false
            return created >= 0 && created <= now && now - created < maxReceiptAge
        }
    }
}

internal class SentPhotoMatch(
    val caption: String,
    val files: List<ComposerAttachment>,
    val sources: List<LibrarySentPhoto>,
)
