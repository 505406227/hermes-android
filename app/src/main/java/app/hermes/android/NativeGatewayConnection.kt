package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import org.json.JSONObject

internal enum class NativeChatContract {
    SessionAuthority,
    PlainDesktop,
}

internal data class NativeGatewayCapabilities(
    val changeEvents: Boolean,
    val heartbeat: Boolean,
)

internal data class NativeGatewaySubscription(
    val sessionId: String,
    val replayEpoch: String,
)

internal const val NATIVE_GATEWAY_INBOX_CAPACITY = 512

/** A private FIFO boundary for one live prompt.receipt. Never serialized or accepted from the peer. */
internal class NativeReceiptBoundary {
    val marker = JSONObject()

    @Volatile var arrived = false
}

/** A single caller's RPC ownership and event inbox on a shared socket. */
internal class NativeGatewayConnection internal constructor(
    private val socket: NativeGatewaySocket,
    val contract: NativeChatContract,
    internal val receivePrompts: Boolean,
    internal val allowBranch: Boolean = false,
    internal val allowSessionControl: Boolean = false,
) {
    // One live reader, at most one simultaneous receipt boundary. Keep all 512 event slots.
    internal val inbox = Channel<JSONObject>(NATIVE_GATEWAY_INBOX_CAPACITY + 1)
    internal val activity = Channel<Unit>(Channel.CONFLATED)
    internal val ended = CompletableDeferred<ApiException>()
    internal var subscription: NativeGatewaySubscription? = null

    val events: ReceiveChannel<JSONObject> get() = inbox

    val capabilities: NativeGatewayCapabilities get() = socket.capabilities
    internal val profile: String get() = socket.profile
    internal val connectionGeneration: Long get() = socket.connectionGeneration

    suspend fun call(
        method: String,
        params: JSONObject,
        beforeSend: () -> Unit = {},
    ): JSONObject {
        if (method in setOf("file.attach", "image.attach_bytes", "media.attach_bytes", "pdf.attach", "slash.exec") ||
            method in setOf("prompt.background", "prompt.btw") &&
            params.nativeText("text").contains("@file:") ||
            method == "prompt.submit" &&
            (params.has("reply_to") || params.has("goal_resume") || params.has("interrupt_admission_id")) ||
            method in setOf("prompt.submit", "session.steer", "prompt.background", "prompt.btw", "command.dispatch") &&
            params.has("attachments")
        ) {
            throw NativeGatewayRpcException(4003, "permission_denied")
        }
        return socket.call(this, method, params, beforeSend)
    }

    suspend fun promptReceipt(
        params: JSONObject,
        boundary: NativeReceiptBoundary?,
    ): JSONObject = socket.promptReceipt(this, params, boundary)

    suspend fun callBillingStepUp(
        params: JSONObject,
        timeoutMillis: Long,
        onVerification: (JSONObject) -> Unit,
        beforeSend: () -> Unit = {},
    ): JSONObject = socket.callBillingStepUp(this, params, timeoutMillis, onVerification, beforeSend)

    suspend fun sendGroupMessage(
        params: JSONObject,
        beforeSend: () -> Unit,
        onWritten: () -> Unit,
    ): JSONObject = socket.sendGroupMessage(this, params, beforeSend, onWritten)

    fun verifyUploadOwner(owner: NativeUploadOwner?) {
        val identity = socket.accountIdentity
        if (owner == null || identity == null || owner.profile != socket.profile || owner.accountKey != identity) {
            throw NativeAttachmentInvalid("附件归属与当前登录账号或 Bot 不符，请重新选择附件")
        }
    }

    fun ownsExecution(target: RunningTarget): Boolean = socket.ownsExecution(this, target)

    fun allowsFirstInput(attached: NativeAttachment) =
        socket.allowsFirstInput(this, attached.sessionId, attached.snapshot.nativeText("replay_epoch"))

    fun stopPhoneWork(target: RunningTarget) = socket.stopPhoneWork(this, target)

    fun suggestionLease(target: RunningTarget): SuggestionLease? = socket.suggestionLease(this, target)

    suspend fun submitReplacement(
        request: ReplacementRequest,
        beforeSend: () -> Unit,
    ): JSONObject {
        val params = request.params()
        if (contract != NativeChatContract.SessionAuthority || !ownsExecution(request.target) || !params.validReplacementSubmit()) {
            throw NativeGatewayRpcException(4003, "permission_denied")
        }
        // prompt.submit rejects attachments=[]. On this exact socket, runtime.describe
        // disables implicit uploads for a field-free submit. Do not issue a separate stop.
        verifyExplicitStaging(false) {
            if (!ownsExecution(request.target)) throw NativeGatewayRpcException(4003, "permission_denied")
        }
        return socket.call(this, "prompt.submit", params) {
            if (!ownsExecution(request.target)) throw NativeGatewayRpcException(4003, "permission_denied")
            beforeSend()
        }
    }

    suspend fun sendSideAttachments(
        owner: NativeUploadOwner,
        sessionId: String,
        selection: SelectedSideFiles,
        read: (ComposerAttachment) -> ByteArray,
        allowed: () -> Boolean,
        prepare: () -> Unit,
        beforeSend: () -> Unit,
    ): JSONObject {
        if (contract != NativeChatContract.SessionAuthority ||
            !allowSessionControl ||
            !selection.belongsTo(selection.chosen)
        ) {
            throw NativeGatewayRpcException(4003, "permission_denied")
        }
        val binding = subscription ?: throw NativeGatewayRpcException(4003, "permission_denied")

        fun verify() {
            verifyUploadOwner(owner)
            if (binding != subscription || binding.sessionId != sessionId || binding.replayEpoch.isBlank() || !allowed()) {
                throw NativeAttachmentInvalid("会话或附件已变化，未发送")
            }
        }
        val params =
            stageSideAttachments(owner, sessionId, selection, read, socket.onDevice, ::verify) { method, input ->
                socket.call(this, method, input, ::verify)
            }
        verify()
        prepare()
        return socket
            .call(this, selection.destination.method, params) {
                verify()
                beforeSend()
            }.also { it.requireSideOwner(sessionId, owner, binding.replayEpoch) }
    }

    suspend fun startGoalContinuation(
        sessionId: String,
        current: SessionGoalSnapshot,
        next: GoalContinuation,
        prepare: () -> Unit = {},
        beforeSend: () -> Unit,
    ): JSONObject {
        val params = next.params(sessionId)
        if (contract != NativeChatContract.SessionAuthority ||
            !allowSessionControl ||
            next.attempted ||
            subscription != NativeGatewaySubscription(sessionId, next.epoch) ||
            !current.accepts(next) ||
            !params.validGoalContinuation()
        ) {
            throw NativeGatewayRpcException(4003, "permission_denied")
        }

        fun verify() {
            if (subscription != NativeGatewaySubscription(sessionId, next.epoch)) {
                throw NativeGatewayRpcException(4003, "permission_denied")
            }
        }
        verifyExplicitStaging(false, ::verify)
        prepare()
        return socket.call(this, "prompt.submit", params) {
            verify()
            beforeSend()
        }
    }

    suspend fun steerImages(
        owner: NativeUploadOwner,
        target: RunningTarget,
        text: String,
        checkpoint: NativeCheckpoint,
        beforeSend: () -> Unit,
    ): JSONObject {
        verifyUploadOwner(owner)
        val params = checkpoint.imageSteerParams(owner, target, text)
        return socket.call(this, "session.steer", params) {
            if (!ownsExecution(target)) throw NativeAttachmentInvalid("原任务已结束，图片仍在输入框")
            verifyUploadOwner(owner)
            beforeSend()
        }
    }

    suspend fun uploadAttachment(
        owner: NativeUploadOwner?,
        method: String,
        params: JSONObject,
        beforeSend: () -> Unit = {},
    ): JSONObject {
        val allowedNonImage = method in setOf("file.attach", "media.attach_bytes", "pdf.attach") && receivePrompts
        if (method != "image.attach_bytes" && !allowedNonImage) {
            throw NativeGatewayRpcException(4003, "permission_denied")
        }
        verifyUploadOwner(owner)
        if (method == "file.attach" && socket.onDevice && socket.profile == "default") {
            params.put("name", localOfficeUploadName(params.getString("name")))
        }
        return socket.call(this, method, params, beforeSend)
    }

    suspend fun submitPrompt(
        checkpoint: NativeCheckpoint,
        owner: NativeUploadOwner?,
        sessionId: String,
        text: String,
        submissionId: String,
        batch: Boolean,
        beforeSend: () -> Unit,
    ): JSONObject {
        if (checkpoint.reply?.matches(profile, sessionId) == false) throw ReferenceUnavailable()
        if (checkpoint.attachments.isNotEmpty() || checkpoint.uploads != NativeUploadState()) {
            verifyUploadOwner(owner)
            checkpoint.verifyUploadOwner(owner)
            checkpoint.verifyUploads(sessionId)
            if (checkpoint.uploads.receipts.size != checkpoint.attachments.size) {
                throw NativeAttachmentInvalid("附件回执与当前 Bot 或会话不符，请重新选择附件")
            }
        }
        return socket.call(this, "prompt.submit", checkpoint.submitParams(sessionId, text, submissionId, batch), beforeSend)
    }

    fun recoverClarifications(
        sessionId: String,
        execution: NativeAdmission,
        reply: JSONObject,
    ): List<Part.Clarify>? = socket.recoverClarifications(this, sessionId, execution, reply)

    fun bindClarificationBatch(
        requestId: String,
        sessionId: String,
        generation: Long,
    ) = socket.bindClarification(this, requestId, sessionId, generation)

    fun forgetClarificationBatch(requestId: String) = socket.forgetClarification(this, requestId)

    fun ownsClarificationBatch(
        requestId: String,
        sessionId: String,
        generation: Long,
    ): Boolean = socket.ownsClarification(this, requestId, sessionId, generation)

    suspend fun skipClarificationBatch(
        requestId: String,
        sessionId: String,
        generation: Long,
        beforeSend: () -> Unit,
    ) = socket.skipClarification(this, requestId, sessionId, generation, beforeSend)

    fun close() = socket.release(this)

    internal fun terminate(
        error: ApiException,
        discardBuffered: Boolean = false,
    ) {
        if (discardBuffered) {
            inbox.cancel()
            activity.cancel()
        } else {
            inbox.close()
            activity.close()
        }
        ended.complete(error)
    }
}
