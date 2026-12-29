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

private fun uploadNotConfirmed(item: ComposerAttachment) = NativeSubmissionUnconfirmed("「${item.name}」未能确认上传，请重试。消息尚未发出")

internal fun attachmentUploadMethod(item: ComposerAttachment): String =
    when {
        item.isImage -> "image.attach_bytes"
        item.isMediaAttachment -> "media.attach_bytes"
        item.isPdfAttachment -> "pdf.attach"
        else -> "file.attach"
    }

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
        val primaryMethod = attachmentUploadMethod(item)
        val (primaryParams, buildFallbackFileParams, digest) =
            withContext(Dispatchers.IO) { attachmentParams(sessionId, item, primaryMethod, read) }
        ensureAllowed()
        val uploading = current.uploads.copy(sessionId = sessionId, inFlight = item.id)
        if (!save(current.copy(uploads = uploading))) throw ApiException("附件上传记录未能保存")
        try {
            ensureAllowed()
        } catch (e: ApiException) {
            if (!uncertain && !e.maybeAccepted) {
                save(current.copy(uploads = uploading.copy(inFlight = "")))
            }
            throw e
        }
        if (uncertain) checkNotNull(retry).consume()
        var effectiveMethod = primaryMethod
        val response =
            try {
                try {
                    withContext(Dispatchers.IO) { rpc(primaryMethod, primaryParams) }
                } catch (e: NativeGatewayRpcException) {
                    val canFallbackToFile =
                        primaryMethod in setOf("media.attach_bytes", "pdf.attach") &&
                            (e.code == -32601 || e.reason in setOf("method_not_found", "unknown_method")) &&
                            buildFallbackFileParams != null
                    if (canFallbackToFile) {
                        ensureAllowed()
                        effectiveMethod = "file.attach"
                        val fallbackFileParams = withContext(Dispatchers.IO) { buildFallbackFileParams() }
                        withContext(Dispatchers.IO) { rpc("file.attach", fallbackFileParams) }
                    } else {
                        throw e
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e.isUploadAuthOrPermissionError()) {
                    if (!uncertain && e is ApiException && !e.maybeAccepted) {
                        save(current.copy(uploads = uploading.copy(inFlight = "")))
                    }
                    throw e
                }
                if (e !is NativeGatewayRpcException && e !is NativeAttachmentInvalid && (e !is ApiException || e.maybeAccepted)) {
                    throw uploadNotConfirmed(item)
                }
                if (!uncertain) {
                    save(current.copy(uploads = uploading.copy(inFlight = "")))
                }
                if (e is NativeGatewayRpcException && !retryableNativeFailure(e)) {
                    throw NativeAttachmentInvalid("「${item.name}」未上传，请检查文件")
                }
                throw e
            }
        if (listOfNotNull(response, response.optJSONObject("ref")).any {
                (it.has("session_id") && it.opt("session_id") != sessionId) ||
                    (it.has("profile") && it.opt("profile") != current.uploads.owner?.profile)
            }
        ) {
            throw NativeAttachmentInvalid("请为当前会话重新选择附件")
        }
        if (!response.actionSignalsAgree() ||
            response.opt("attached") != true ||
            response.optJSONObject("ref")?.let { it.has("attached") && it.opt("attached") != true } == true
        ) {
            throw uploadNotConfirmed(item)
        }
        val receipt =
            when (effectiveMethod) {
                "image.attach_bytes" ->
                    NativeUploadReceipt(item.id, response.nativeText("path"), response.nativeText("mime"), digest)
                "media.attach_bytes" -> {
                    val mediaPath = response.nativeText("path")
                    val mediaMime =
                        response.nativeText("mime").ifBlank {
                            sideClipMime(item.sideExtension, item.mime) ?: item.mime
                        }
                    if (!matchesSideClip(mediaPath, mediaMime)) {
                        throw uploadNotConfirmed(item)
                    }
                    NativeUploadReceipt(item.id, mediaPath, mediaMime, digest)
                }
                "pdf.attach" -> {
                    val pages = response.optJSONArray("pages")
                    if (response.has("pages") &&
                        pages == null ||
                        response.has("pages_attached") &&
                        response.nativeInteger("pages_attached") != (pages?.length() ?: 0).toLong()
                    ) {
                        throw uploadNotConfirmed(item)
                    }
                    val pagePaths =
                        buildList {
                            if (pages != null) {
                                for (i in 0 until pages.length()) {
                                    val page = pages.optJSONObject(i) ?: throw uploadNotConfirmed(item)
                                    val path = page.nativeText("path")
                                    if (!page.actionSignalsAgree() || !validPromptAttachmentPath(path)) throw uploadNotConfirmed(item)
                                    add(path)
                                }
                            }
                        }
                    if (pagePaths.isNotEmpty()) {
                        NativeUploadReceipt(
                            localId = item.id,
                            reference = pagePaths.first(),
                            imageMime = "image/png",
                            imageDigest = digest,
                            mediaPaths = pagePaths,
                        )
                    } else {
                        val refText = response.nativeText("ref_text")
                        if (!refText.startsWith("@file:") || refText.length <= "@file:".length) {
                            throw uploadNotConfirmed(item)
                        }
                        NativeUploadReceipt(item.id, refText)
                    }
                }
                else -> NativeUploadReceipt(item.id, response.nativeText("ref_text"))
            }
        if (!receipt.matches(item)) throw uploadNotConfirmed(item)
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

private fun buildFileAttachParams(
    sessionId: String,
    item: ComposerAttachment,
    contentBase64: String,
): JSONObject =
    JSONObject()
        .put("session_id", sessionId)
        .put("name", item.name)
        .put("data_url", "data:${item.mime};base64,$contentBase64")

internal fun attachmentParams(
    sessionId: String,
    item: ComposerAttachment,
    method: String,
    read: (ComposerAttachment) -> ByteArray,
): Triple<JSONObject, (() -> JSONObject)?, String?> {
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
    return when (method) {
        "image.attach_bytes" -> {
            val params =
                JSONObject()
                    .put("session_id", sessionId)
                    .put("filename", item.name)
                    .put("content_base64", content)
            Triple(params, null, imageDigest(bytes))
        }
        "media.attach_bytes", "pdf.attach" -> {
            val params =
                JSONObject()
                    .put("session_id", sessionId)
                    .put("filename", item.name)
                    .put("content_base64", content)
            val fallback: () -> JSONObject = {
                buildFileAttachParams(sessionId, item, params.getString("content_base64"))
            }
            Triple(params, fallback, imageDigest(bytes))
        }
        else -> Triple(buildFileAttachParams(sessionId, item, content), null, null)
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
