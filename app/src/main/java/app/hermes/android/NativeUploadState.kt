package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

internal val ComposerAttachment.isMediaAttachment: Boolean
    get() = !isImage && sideClipMime(sideExtension, mime) != null

internal val ComposerAttachment.isPdfAttachment: Boolean
    get() = mime.equals("application/pdf", ignoreCase = true) || sideExtension == "pdf"

/** The server's image/media/PDF path(s) or exact @file: token belongs to this submission and session. */
internal data class NativeUploadReceipt(
    val localId: String,
    val reference: String,
    val imageMime: String? = null,
    val imageDigest: String? = null,
    val mediaPaths: List<String> = emptyList(),
) {
    fun matches(item: ComposerAttachment): Boolean {
        if (localId != item.id || reference.isBlank()) return false
        return when {
            item.isImage -> imageMime in composerImageMimes && validPromptAttachmentPath(reference)
            item.isMediaAttachment ->
                (imageMime != null && matchesSideClip(reference, imageMime)) ||
                    (imageMime == null && reference.startsWith("@file:") && reference.length > "@file:".length)
            item.isPdfAttachment ->
                (
                    imageMime == "image/png" &&
                        (
                            mediaPaths.isNotEmpty() &&
                                mediaPaths.all(::validPromptAttachmentPath) ||
                                mediaPaths.isEmpty() &&
                                validPromptAttachmentPath(reference)
                        )
                ) ||
                    (imageMime == null && reference.startsWith("@file:") && reference.length > "@file:".length)
            else -> imageMime == null && reference.startsWith("@file:") && reference.length > "@file:".length
        }
    }
}

internal data class NativeUploadOwner(
    val accountKey: String,
    val profile: String,
) {
    init {
        require(accountKey.isNotBlank() && profile.isNotBlank())
    }
}

internal data class NativeUploadState(
    val sessionId: String = "",
    val receipts: List<NativeUploadReceipt> = emptyList(),
    val inFlight: String = "",
    val damaged: Boolean = false,
    val owner: NativeUploadOwner? = null,
) {
    fun encode(): JSONObject {
        val rows = JSONArray()
        receipts.forEach { r ->
            rows.put(
                JSONObject()
                    .put("id", r.localId)
                    .put("ref", r.reference)
                    .put("imageMime", r.imageMime)
                    .put("sha256", r.imageDigest)
                    .apply {
                        if (r.mediaPaths.isNotEmpty()) put("mediaPaths", JSONArray(r.mediaPaths))
                    },
            )
        }
        return JSONObject().put("session", sessionId).put("receipts", rows).put("inFlight", inFlight).apply {
            if (damaged) put("damaged", true)
            owner?.let { put("account", it.accountKey).put("profile", it.profile) }
        }
    }

    companion object {
        fun decode(checkpoint: JSONObject): NativeUploadState {
            if (!checkpoint.has("uploads")) return NativeUploadState()
            return try {
                val saved = checkpoint.getJSONObject("uploads")
                val rows = saved.getJSONArray("receipts")
                val receipts =
                    List(rows.length()) { i ->
                        val row = rows.getJSONObject(i)
                        val pathsArray = row.optJSONArray("mediaPaths")
                        val paths =
                            if (pathsArray != null) {
                                List(pathsArray.length()) { idx -> pathsArray.getString(idx) }
                            } else {
                                emptyList()
                            }
                        NativeUploadReceipt(
                            row.get("id") as String,
                            row.get("ref") as String,
                            if (row.has("imageMime")) row.get("imageMime") as String else null,
                            row.opt("sha256") as? String,
                            paths,
                        )
                    }
                val owner =
                    if (saved.has("account") ||
                        saved.has("profile")
                    ) {
                        NativeUploadOwner(saved.getString("account"), saved.getString("profile"))
                    } else {
                        null
                    }
                NativeUploadState(
                    saved.get("session") as String,
                    receipts,
                    saved.get("inFlight") as String,
                    saved.optBoolean("damaged"),
                    owner,
                )
            } catch (_: Exception) {
                NativeUploadState(damaged = true)
            }
        }
    }
}

internal fun desktopSubmitParams(
    sessionId: String,
    text: String,
): JSONObject = JSONObject().put("session_id", sessionId).put("text", text)

internal fun NativeCheckpoint.submitParams(
    sessionId: String,
    text: String,
    submissionId: String,
    batch: Boolean,
): JSONObject {
    val refs = uploads.receipts.filter { it.imageMime == null }.joinToString("\n") { it.reference }
    val images = JSONArray()
    uploads.receipts.filter { it.imageMime != null }.forEach { receipt ->
        if (receipt.mediaPaths.isNotEmpty()) {
            receipt.mediaPaths.forEach { pagePath ->
                images.put(JSONObject().put("path", pagePath).put("mime", receipt.imageMime))
            }
        } else {
            images.put(JSONObject().put("path", receipt.reference).put("mime", receipt.imageMime))
        }
    }
    val prompt = references?.message(text, legacyInputFormat) ?: text
    val body =
        when {
            refs.isNotEmpty() -> withUploadReferences(prompt, refs)
            prompt.isBlank() && images.length() > 0 -> if (legacyInputFormat) "请查看所附图片。" else "【附图】"
            else -> prompt
        }
    return JSONObject().put("session_id", sessionId).put("text", body).put("submission_id", submissionId).apply {
        if (phonePrompt.isNotBlank()) put("api_text", phonePrompt + "\n\n" + body)
        reply?.let { put("reply_to", it.message.wire()) }
        if (images.length() > 0) put("attachments", images)
        if (batch) put("clarify_batch", true)
        if (fromQueue) put("queued", true)
    }
}
