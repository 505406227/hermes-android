package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Receipts are confined to this request. No ordinary checkpoint can inherit a staged file,
 * no previous @file path can be replayed, and uploads alone never acknowledge delivery.
 */
internal suspend fun NativeGatewayConnection.stageSideAttachments(
    owner: NativeUploadOwner,
    sessionId: String,
    selection: SelectedSideFiles,
    read: (ComposerAttachment) -> ByteArray,
    onDevice: Boolean,
    verify: () -> Unit,
    rpc: suspend (String, JSONObject) -> JSONObject,
): JSONObject {
    verifyExplicitStaging(selection.destination.slash, verify)
    val files = selection.chosen
    val office = files.filter { it.sideKind() == SideFileKind.Office }
    if (office.isNotEmpty()) {
        if (selection.destination != SideDestination.Background ||
            onDevice &&
            owner.profile != "default"
        ) {
            throw NativeAttachmentInvalid("本机 Office 附件仅支持默认 Bot 的后台任务，附件已保留")
        }
        if (!onDevice && office.any { it.sideExtension == "pptx" }) {
            throw NativeAttachmentInvalid("无法确认服务器能读取演示文稿，请保留附件或改用手机默认 Bot")
        }
        val tools = call("session.info", JSONObject().put("session_id", sessionId), verify)
        verify()
        tools.requireSideOwner(sessionId, owner)
        if (!tools.supportsOffice(office, onDevice, owner, sessionId)) {
            throw NativeAttachmentInvalid("当前会话未提供可核验的 Office 读取工具，附件未上传")
        }
    }

    // Check every selection before uploading the first one. Do not retain ten byte arrays
    // in RAM. Recheck the private copy against the inspected bytes just before encoding.
    val inspected = mutableMapOf<String, String>()

    fun verifiedBytes(item: ComposerAttachment): ByteArray {
        val bytes =
            try {
                read(item)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw NativeAttachmentInvalid("无法读取「${item.name}」，请重新选择")
            }
        val previous = inspected[item.id]
        if (previous == null) {
            item.requireSideContent(bytes)
            inspected[item.id] = imageDigest(bytes)
        } else if (bytes.size.toLong() != item.size || previous != imageDigest(bytes)) {
            throw NativeAttachmentInvalid("附件已变化，请重新确认")
        }
        return bytes
    }
    for (item in files) {
        verify()
        withContext(Dispatchers.IO) {
            verifiedBytes(item)
            Unit
        }
    }
    verify()
    val images = files.filter { it.isImage }
    val photos =
        if (images.isEmpty()) {
            JSONArray()
        } else {
            stageVerifiedImages(
                owner,
                sessionId,
                images,
                ::verifiedBytes,
                verify,
            ).explicitImageReceipts(owner, sessionId)
        }
    val references = mutableListOf<String>()
    val media = JSONArray()
    val paths = mutableSetOf<String>()
    var imageIndex = 0
    for (file in files) {
        verify()
        val entry =
            if (file.isImage) {
                photos.getJSONObject(imageIndex++).also {
                    if (it.opt("mime") != file.mime) throw NativeAttachmentInvalid("图片类型发生变化，任务未提交")
                }
            } else {
                val clip = sideClipMime(file.sideExtension) != null
                val name = if (clip) "clip.${file.sideExtension}" else file.sideUploadName(onDevice)
                val method = if (clip) "media.attach_bytes" else "file.attach"
                val answer =
                    withContext(Dispatchers.IO) {
                        val data = Base64.getEncoder().encodeToString(verifiedBytes(file))
                        val params = JSONObject().put("session_id", sessionId)
                        if (clip) {
                            params.put("filename", name).put("content_base64", data)
                        } else {
                            params.put("name", name).put("data_url", "data:${file.mime};base64,$data")
                        }
                        verify()
                        rpc(method, params)
                    }
                verify()
                answer.requireSideOwner(sessionId, owner)
                if (clip) {
                    answer.checkedClip(file)
                } else {
                    references += answer.checkedSideRef(name)
                    continue
                }
            }
        if (!paths.add(entry.nativeText("path")) ||
            !validPromptAttachmentPath(entry.nativeText("path"))
        ) {
            throw NativeAttachmentInvalid("媒体回执无法核对，任务未提交")
        }
        media.put(entry)
    }

    val prompt =
        if (references.isEmpty()) {
            selection.text
        } else {
            selection.text + "\n\n" +
                references.joinToString("\n")
        }
    if (!prompt.validSideText()) throw NativeAttachmentInvalid("说明和文件引用合计超过 4000 字，请缩短说明或减少附件")
    val target = selection.destination
    return JSONObject().put("session_id", sessionId).apply {
        if (target.slash) put("command", target.command(prompt)) else put("text", prompt)
        // A command receives [] for a reference-only payload. Background and BTW reject [].
        if (media.length() > 0 || target.slash) put("attachments", media)
        if (!chatCallAllowed(NativeChatContract.SessionAuthority, target.method, this)) {
            throw NativeAttachmentInvalid("当前附件无法交给此任务，草稿已保留")
        }
    }
}
