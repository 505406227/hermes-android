package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

internal data class RunningTarget(
    val profile: String,
    val sessionId: String,
    val epoch: String,
    val admission: NativeAdmission,
) {
    fun matches(
        session: SessionState,
        turn: LiveTurn,
        connection: NativeGatewayConnection,
    ): Boolean =
        session.botProfile == profile &&
            session.sessionId == sessionId &&
            session.live === turn &&
            session.feedback.pendingStop() == null &&
            !turn.finished &&
            !session.directoryViewOnly &&
            !session.previewUnavailable &&
            session.hostedRoomKey == null &&
            turn.parts.none { it.pendingQuestionOrApproval() } &&
            turn.native?.let {
                it.connection === connection &&
                    it.canControl &&
                    !it.stopping &&
                    !it.inputQueued &&
                    it.admissionId == admission.id &&
                    it.generation == admission.generation &&
                    it.epoch == epoch
            } == true &&
            connection.ownsExecution(this)

    companion object {
        fun capture(session: SessionState): RunningTarget? {
            val turn = session.live ?: return null
            val native = turn.native ?: return null
            val connection = native.connection ?: return null
            if (connection.contract != NativeChatContract.SessionAuthority ||
                native.steering ||
                native.admissionId.isBlank() ||
                native.epoch.isBlank()
            ) {
                return null
            }
            return RunningTarget(
                session.botProfile ?: return null,
                session.sessionId ?: return null,
                native.epoch,
                NativeAdmission(native.admissionId, native.generation ?: return null),
            ).takeIf { it.matches(session, turn, connection) }
        }
    }
}

internal fun List<ComposerAttachment>.onlyImages(): Boolean =
    size in 1..MAX_COMPOSER_IMAGES && all { it.isImage } && distinctBy { it.id }.size == size

/** Side-channel media must never become an implicit attachment on the next ordinary prompt.
 * On both 1.0.7 and 1.0.8, runtime.describe opts this exact socket into explicit attachment selection.
 * This is separate from the command-specific slash-exec-attachments-v1 capability. */
internal suspend fun NativeGatewayConnection.stageExplicitImages(
    owner: NativeUploadOwner,
    sessionId: String,
    files: List<ComposerAttachment>,
    read: (ComposerAttachment) -> ByteArray,
    allowed: () -> Boolean,
): NativeCheckpoint {
    fun verify() {
        verifyUploadOwner(owner)
        if (contract != NativeChatContract.SessionAuthority ||
            subscription?.sessionId != sessionId ||
            !files.onlyImages() ||
            !allowed()
        ) {
            throw NativeAttachmentInvalid("任务、权限或图片已变化，未提交")
        }
    }
    verifyExplicitStaging(false, ::verify)
    return stageVerifiedImages(owner, sessionId, files, read, ::verify)
}

internal suspend fun NativeGatewayConnection.verifyExplicitStaging(
    requireSlash: Boolean,
    verify: () -> Unit,
) {
    verify()
    val describe = call("runtime.describe", JSONObject(), verify)
    val capabilities = describe.optJSONArray("capabilities")
    if (capabilities == null ||
        (0 until capabilities.length()).none { capabilities.opt(it) == "durable-admission-v1" }
    ) {
        throw NativeAttachmentInvalid("当前连接无法确认本次输入范围，未提交，原稿已保留")
    }
    if (requireSlash &&
        (0 until capabilities.length()).none { capabilities.opt(it) == SLASH_MEDIA_CAPABILITY }
    ) {
        throw NativeAttachmentInvalid("当前服务不支持命令附件，原稿已保留")
    }
    verify()
}

internal suspend fun NativeGatewayConnection.stageVerifiedImages(
    owner: NativeUploadOwner,
    sessionId: String,
    files: List<ComposerAttachment>,
    read: (ComposerAttachment) -> ByteArray,
    verify: () -> Unit,
): NativeCheckpoint {
    if (!files.onlyImages()) throw NativeAttachmentInvalid("请重新选择图片")
    // Keep the original draft durable. These receipts are valid only inside this operation and never reused on restart.
    return NativeCheckpoint(
        attachments = files,
        uploads = NativeUploadState(owner = owner),
    ).stageAttachments(
        sessionId = sessionId,
        rpc = { method, params -> uploadAttachment(owner, method, params, verify) },
        read = read,
        retry = null,
        save = {
            verify()
            true
        },
        allowUpload = {
            verify()
            true
        },
    ).also { verify() }
}

internal fun NativeCheckpoint.explicitImageReceipts(
    owner: NativeUploadOwner,
    sessionId: String,
): JSONArray {
    verifyUploadOwner(owner)
    verifyUploads(sessionId)
    if (!attachments.onlyImages() ||
        uploads.inFlight.isNotEmpty() ||
        uploads.receipts.size != attachments.size ||
        uploads.receipts.any { it.imageMime == null } ||
        uploads.receipts.distinctBy { it.reference }.size != attachments.size
    ) {
        throw NativeAttachmentInvalid("图片上传回执不完整，原稿已保留")
    }
    return JSONArray().apply {
        for (receipt in uploads.receipts) {
            put(
                JSONObject().put("path", receipt.reference).put("mime", receipt.imageMime),
            )
        }
    }
}

internal fun NativeCheckpoint.imageSteerParams(
    owner: NativeUploadOwner,
    target: RunningTarget,
    text: String,
): JSONObject {
    if (owner.profile != target.profile ||
        target.admission.id.isBlank() ||
        target.admission.generation < 0L ||
        target.epoch.isBlank() ||
        references != null ||
        reply != null
    ) {
        throw NativeAttachmentInvalid("任务或引用已变化，原稿已保留")
    }
    return JSONObject()
        .put(
            "session_id",
            target.sessionId,
        ).put("execution_generation", target.admission.generation)
        .put("text", text)
        .put("attachments", explicitImageReceipts(owner, target.sessionId))
}
