package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.utf8Size
import org.json.JSONObject
import java.util.Base64

internal class NativeAttachmentInvalid(
    message: String,
) : Exception(message)

internal fun NativeCheckpoint.verifyUploadOwner(expected: NativeUploadOwner?) {
    if (expected == null || (uploads != NativeUploadState() && uploads.owner != expected)) {
        throw NativeAttachmentInvalid("附件回执与当前账号或 Bot 不符，请重新选择附件")
    }
}

internal fun NativeCheckpoint.verifyUploads(sessionId: String) {
    val confirmed = uploads.receipts
    val valid =
        !uploads.damaged &&
            (uploads.copy(owner = null) == NativeUploadState() || (attachments.isNotEmpty() && uploads.sessionId == sessionId)) &&
            attachments.distinctBy { it.id }.size == attachments.size &&
            confirmed.size <= attachments.size &&
            confirmed.indices.all { confirmed[it].matches(attachments[it]) } &&
            (uploads.inFlight.isEmpty() || uploads.inFlight == attachments.getOrNull(confirmed.size)?.id) &&
            (!maybeAccepted || confirmed.size == attachments.size)
    if (!valid) throw NativeAttachmentInvalid("附件发送记录不完整或与会话不符，请重新选择附件")
    if (attachments.count { it.isImage } > MAX_COMPOSER_IMAGES) throw NativeAttachmentInvalid("一条消息最多可发送 $MAX_COMPOSER_IMAGES 张图片")
}

private fun uploadNotConfirmed(item: ComposerAttachment) = NativeSubmissionUnconfirmed("「${item.name}」的上传回执未确认。消息尚未发送，可以重试上传。")

internal suspend fun NativeCheckpoint.stageAttachments(
    sessionId: String,
    rpc: suspend (String, JSONObject) -> JSONObject,
    read: (ComposerAttachment) -> ByteArray,
    retry: NativeSubmissionRetry?,
    save: (NativeCheckpoint) -> Boolean,
): NativeCheckpoint = stageAttachments(sessionId, rpc, read, retry, save) { true }

internal suspend fun NativeCheckpoint.stageAttachments(
    sessionId: String,
    rpc: suspend (String, JSONObject) -> JSONObject,
    read: (ComposerAttachment) -> ByteArray,
    retry: NativeSubmissionRetry?,
    save: (NativeCheckpoint) -> Boolean,
    allowUpload: () -> Boolean,
): NativeCheckpoint {
    fun ensureAllowed() {
        if (!allowUpload()) {
            throw ApiException(REVOKED_BOT_HISTORY_ERROR, httpCode = 403, retryable = false, maybeAccepted = false)
        }
    }
    verifyUploads(sessionId)
    var current = this
    for (item in attachments.drop(uploads.receipts.size)) {
        ensureAllowed()
        val uncertain = current.uploads.inFlight.isNotEmpty()
        if (uncertain && retry?.available != true) throw uploadNotConfirmed(item)
        val (params, digest) = withContext(Dispatchers.IO) { attachmentParams(sessionId, item, read) }
        ensureAllowed()
        val uploading = current.uploads.copy(sessionId = sessionId, inFlight = item.id)
        if (!save(current.copy(uploads = uploading))) throw ApiException("附件上传记录未能保存")
        if (uncertain) checkNotNull(retry).consume()
        val response =
            try {
                withContext(Dispatchers.IO) { rpc(if (item.isImage) "image.attach_bytes" else "file.attach", params) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e.isUploadAuthOrPermissionError()) {
                    throw e
                }
                if (e !is NativeGatewayRpcException && e !is NativeAttachmentInvalid && (e !is ApiException || e.maybeAccepted)) {
                    throw uploadNotConfirmed(item)
                }
                save(current.copy(uploads = uploading.copy(inFlight = "")))
                if (e is NativeGatewayRpcException && !retryableNativeFailure(e)) {
                    throw NativeAttachmentInvalid("网关拒绝上传「${item.name}」（${e.code}），请检查附件后重试")
                }
                throw e
            }
        if (listOfNotNull(response, response.optJSONObject("ref")).any {
                (it.has("session_id") && it.opt("session_id") != sessionId) ||
                    (it.has("profile") && it.opt("profile") != current.uploads.owner?.profile)
            }
        ) {
            throw NativeAttachmentInvalid("附件回执属于其他 Bot 或会话，请重新选择附件")
        }
        val receipt =
            if (item.isImage) {
                NativeUploadReceipt(item.id, response.nativeText("path"), response.nativeText("mime"), digest)
            } else {
                NativeUploadReceipt(item.id, response.nativeText("ref_text"))
            }
        if (response.opt("attached") != true || !receipt.matches(item)) throw uploadNotConfirmed(item)
        current = current.copy(uploads = uploading.copy(receipts = uploading.receipts + receipt, inFlight = ""))
        if (!save(current)) throw ApiException("附件上传回执未能保存")
    }
    return current
}

private fun Exception.isUploadAuthOrPermissionError(): Boolean =
    (this is ApiException && httpCode in setOf(401, 403)) ||
        (
            this is NativeGatewayRpcException &&
                (code == 4003 || reason in setOf("permission_denied", "profile_mismatch", "profile_not_found"))
        )

private fun attachmentParams(
    sessionId: String,
    item: ComposerAttachment,
    read: (ComposerAttachment) -> ByteArray,
): Pair<JSONObject, String?> {
    val bytes =
        try {
            read(item)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw NativeAttachmentInvalid("无法读取「${item.name}」，请重新选择附件")
        }
    if (bytes.size.toLong() != item.size || bytes.size > MAX_COMPOSER_ATTACHMENT_BYTES) {
        throw NativeAttachmentInvalid("「${item.name}」的大小已改变或超过上限，请重新选择附件")
    }
    val content = Base64.getEncoder().encodeToString(bytes)
    val params = JSONObject().put("session_id", sessionId)
    return if (item.isImage) {
        params.put("filename", item.name).put("content_base64", content) to imageDigest(bytes)
    } else {
        params.put("name", item.name).put("data_url", "data:${item.mime};base64,$content") to null
    }
}

/** Android's JSONStringer escapes every slash, which can double the base64 portion of an otherwise valid upload. */
internal fun compactUploadFrame(json: String): String {
    val compact =
        if ("\\/" in json) {
            buildString(json.length) {
                var escape = false
                for (char in json) {
                    if (escape) {
                        if (char != '/') append('\\')
                        append(char)
                        escape = false
                    } else if (char == '\\') {
                        escape = true
                    } else {
                        append(char)
                    }
                }
            }
        } else {
            json
        }
    if (compact.utf8Size() > 8L * 1024 * 1024) throw NativeAttachmentInvalid("附件超过当前上传大小上限，请选择较小的文件")
    return compact
}
