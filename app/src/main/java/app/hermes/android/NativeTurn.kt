package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

private val uncertainSubmitRpcCodes = setOf(408, 500, 502, 503, 504, 5001, -32603)
private val uncertainSubmitRpcReasons =
    setOf(
        "timeout",
        "gateway_timeout",
        "internal_error",
        "storage_unavailable",
        "service_unavailable",
        "runtime_draining",
        "unknown_execution",
        "profile_unavailable",
        "runtime_coordination_required",
        "overloaded",
        "admission_conflict",
        "admission_started",
    )
private val definitePreAdmissionRpcCodes =
    setOf(401, 403, 429, 4401, 4403, 4429, 4003, 4004, -32700, -32600, -32601, -32602)
private val definitePreAdmissionRpcReasons =
    setOf(
        "invalid_params",
        "not_found",
        "permission_denied",
        "unauthorized",
        "unauthenticated",
        "auth_required",
        "token_expired",
        "session_expired",
        "profile_mismatch",
        "profile_not_found",
        "session_busy",
        "queue_full",
        "revision_conflict",
        "stale_generation",
        "rate_limited",
        "rate_limit",
        "too_many_requests",
        "unknown_method",
        "method_not_found",
        "unsupported_control",
        "command_unavailable",
        "steer_unavailable",
        "execution_not_ready",
        "session_idle",
        "compacted",
    )

internal fun NativeGatewayRpcException.isDefinitePreAdmissionRejection(): Boolean {
    val normalizedReason = reason.trim().lowercase()
    if (code in uncertainSubmitRpcCodes || normalizedReason in uncertainSubmitRpcReasons) {
        return false
    }
    return code in definitePreAdmissionRpcCodes || normalizedReason in definitePreAdmissionRpcReasons
}

/** 丢失进程后从提交前的位置重播，因为流式内容只存在于内存。 */
internal data class NativeCheckpoint(
    val epoch: String = "",
    val firstSequence: Long = 0L,
    val admissionId: String = "",
    val maybeAccepted: Boolean = false,
    val clarifyBatch: Boolean? = null,
    val fromQueue: Boolean = false,
    val attachments: List<ComposerAttachment> = emptyList(),
    val uploads: NativeUploadState = NativeUploadState(),
    val phonePrompt: String = "",
    val phonePromptFingerprint: String? = null,
    val phonePromptFirst: Boolean = false,
    val plainDesktop: Boolean = false,
    val locationUse: PhoneLocationPrecision? = null,
    val references: ReferenceSelection? = null,
    val placement: ProjectPlacement? = null,
    val firstTurn: FirstTurnModel? = null,
    val inputSentAt: Long = 0L,
    val inputAfterRow: Long? = null,
    val inputQueued: Boolean = false,
    val separateDraft: Boolean = false,
    val reply: DraftReply? = null,
    val legacyInputFormat: Boolean = false,
) {
    private val hasGeneratedInput: Boolean get() = references != null || attachments.any { it.isImage }

    fun encode(): JSONObject =
        JSONObject()
            .put("epoch", epoch)
            .put("seq", firstSequence)
            .put("admission", admissionId)
            .put("maybeAccepted", maybeAccepted)
            .put("clarifyBatch", clarifyBatch)
            .apply {
                if (plainDesktop) put("plainDesktop", true)
                if (fromQueue) put("fromQueue", true)
                if (attachments.isNotEmpty()) {
                    put("attachments", attachments.toAttachmentJson())
                    put("attachmentCount", attachments.size)
                }
                if (uploads != NativeUploadState()) put("uploads", uploads.encode())
                writePhoneSnapshot(phonePrompt, locationUse, phonePromptFingerprint, phonePromptFirst)
                if (hasGeneratedInput && !legacyInputFormat) put("inputFormat", 2)
                writeReferences(references)
                writeReply(reply)
                placement?.let { put("placement", it.encode()) }
                writeFirstTurn(firstTurn)
                if (inputSentAt > 0L) put("inputSentAt", inputSentAt)
                inputAfterRow?.let { put("inputAfterRow", it) }
                if (inputQueued) put("inputQueued", true)
                if (separateDraft) put("separateDraft", true)
            }

    companion object {
        fun decode(value: JSONObject): NativeCheckpoint {
            var uploads = NativeUploadState.decode(value)
            val attachments =
                try {
                    decodeComposerAttachments(if (value.has("attachments")) value.getJSONArray("attachments") else null)
                } catch (_: Exception) {
                    uploads = uploads.copy(damaged = true)
                    val rows = value.optJSONArray("attachments") ?: JSONArray()
                    (0 until rows.length()).mapNotNull { index ->
                        val row = rows.optJSONObject(index) ?: return@mapNotNull null
                        try {
                            decodeComposerAttachments(JSONArray().put(row)).single()
                        } catch (_: IllegalArgumentException) {
                            null
                        }
                    }
                }
            if (value.has("attachmentCount") && value.nativeInteger("attachmentCount") != attachments.size.toLong()) {
                uploads = uploads.copy(damaged = true)
            }
            val restored =
                NativeCheckpoint(
                    epoch = value.clean("epoch"),
                    firstSequence = value.optLong("seq", 0L),
                    admissionId = value.clean("admission"),
                    maybeAccepted = value.optBoolean("maybeAccepted", value.clean("epoch").isNotBlank()),
                    clarifyBatch = value.opt("clarifyBatch") as? Boolean,
                    fromQueue = value.optBoolean("fromQueue"),
                    plainDesktop = value.optBoolean("plainDesktop"),
                    attachments = attachments,
                    uploads = uploads,
                    phonePrompt = value.optString("phonePrompt", ""),
                    phonePromptFingerprint = value.readPhonePromptFingerprint(),
                    phonePromptFirst = value.readPhonePromptFirst(),
                    locationUse = value.readPhoneLocationUse(),
                    references = value.readReferences(),
                    reply = value.readReply(),
                    placement = ProjectPlacement.decode(value),
                    firstTurn = value.readFirstTurn(),
                    inputSentAt = value.nativeInteger("inputSentAt")?.takeIf { it > 0L } ?: 0L,
                    inputAfterRow = value.nativeInteger("inputAfterRow")?.takeIf { it >= 0L },
                    inputQueued = value.optBoolean("inputQueued"),
                    separateDraft = value.optBoolean("separateDraft"),
                )
            // Never change text under a possibly accepted submission ID. Unsent drafts use current labels.
            return if (restored.hasSubmissionRisk && restored.hasGeneratedInput && !value.has("inputFormat")) {
                restored.copy(legacyInputFormat = true)
            } else {
                restored
            }
        }
    }
}

internal data class NativeCompletion(
    val status: String,
    val error: String = "",
    val userRowId: Long? = null,
    val assistantRowId: Long? = null,
    val delegated: List<NativeSubagentDispatch> = emptyList(),
    val persistedRowIds: List<Long> = emptyList(),
    val storageIssue: ReplyStorageIssue? = null,
    val providerInterruption: String? = null,
)

internal enum class ReplyStorageIssue(
    val notice: String,
) {
    Unsaved("回复未写入会话历史，请先复制保存。检查 Hermes 存储后再继续。"),
    DiskFull("Hermes 存储空间已满，回复未写入历史。请先复制保存，清理空间后再继续。"),
    Settlement("回复已保存。Hermes 存储空间已满，任务结束状态待补记，无需重发。"),
}

/** A missing row alone is normal on older gateways. Do not display raw storage paths. */
internal fun JSONObject.replyStorageIssue(savedRow: Long?): ReplyStorageIssue? {
    val diskFull =
        opt("failure_reason") == "disk_full" ||
            nativeText("storage_warning").isNotBlank() ||
            optJSONObject("error_surface")?.let {
                it.opt("layer") == "disk" && it.opt("code") == "disk_full" && it.opt("retryable") is Boolean
            } == true
    return when {
        diskFull && savedRow != null -> ReplyStorageIssue.Settlement
        diskFull -> ReplyStorageIssue.DiskFull
        savedRow == null && nativeText("unsaved").isNotBlank() -> ReplyStorageIssue.Unsaved
        else -> null
    }
}

internal fun nativeOutcome(outcome: String): String? =
    when (outcome) {
        "completed", "complete" -> "completed"
        "cancelled" -> "cancelled"
        "interrupted" -> "interrupted"
        "failed", "error", "abandoned", "rejected" -> "failed"
        else -> null
    }

internal class NativeReconnectNeeded : Exception()

internal class NativeTurnUnconfirmed : Exception()

internal const val DESKTOP_DELIVERY_NOTICE = "发送结果待核对。原稿已保留，待发队列已暂停，请先查看会话历史。"

internal fun recoverDesktopDraft(
    pending: NativeCheckpoint,
    key: String,
    text: String,
    queue: ComposerQueue,
    draft: String,
    files: List<ComposerAttachment>,
): UnsubmittedNativeRecovery {
    val keepSeparate = draft.isNotBlank() || files.isNotEmpty()
    val held = recoverUnsubmittedNativeTurn(pending.copy(fromQueue = pending.fromQueue || keepSeparate), key, text, queue, draft, files)
    return held.copy(
        queue = held.queue.copy(paused = held.queue.entries.isNotEmpty(), resumedTurn = null),
        notice = DESKTOP_DELIVERY_NOTICE,
    )
}

internal class DesktopDeliveryUnknown : Exception(DESKTOP_DELIVERY_NOTICE)

internal class NativeSubmissionUnconfirmed(
    message: String = "消息送达情况待确认",
) : Exception(message)

internal enum class NativeRecoveryAction { Reconnect, RetryMessage, BeforeAdmission }

/** 用户的一次重试仅允许重发一次结果未知的上传或消息提交。 */
internal class NativeSubmissionRetry {
    var available = true
        private set

    fun consume() {
        check(available)
        available = false
    }
}

internal data class NativeAttachment(
    val sessionId: String,
    val storedSessionId: String,
    val snapshot: JSONObject,
    val contract: NativeChatContract = NativeChatContract.SessionAuthority,
) {
    // Desktop events and live controls use sessionId. A later session.resume takes the stored id.
    val resumeSessionId: String get() = if (contract == NativeChatContract.PlainDesktop) storedSessionId else sessionId
    val supportsHoldQueue: Boolean
        get() = contract == NativeChatContract.SessionAuthority && snapshot.opt("queue_held") is Boolean
    val queueHeld: Boolean
        get() = contract == NativeChatContract.SessionAuthority && snapshot.opt("queue_held") == true

    fun matches(
        requested: String,
        aliases: Set<String>,
    ): Boolean =
        requested == resumeSessionId ||
            requested == storedSessionId ||
            (requested in aliases && resumeSessionId in aliases)
}

internal data class NativeAdmission(
    val id: String,
    val generation: Long,
)

internal fun JSONObject.nativeInteger(key: String): Long? =
    when (val value = opt(key)) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }

internal fun JSONObject.nativeAdmission(): NativeAdmission? {
    val id = nativeText("admission_id").takeIf(String::isNotBlank) ?: return null
    val generation = nativeInteger("execution_generation")?.takeIf { it >= 0L } ?: return null
    return NativeAdmission(id, generation)
}

internal fun JSONObject.activeAdmission(
    sessionId: String,
    allowMissingOwner: Boolean = false,
): NativeAdmission? {
    if (opt("running") != true) return null
    val generation = nativeInteger("execution_generation") ?: return null
    val pending = optJSONArray("pending") ?: return null
    return (0 until pending.length())
        .mapNotNull { index ->
            val row = pending.optJSONObject(index) ?: return@mapNotNull null
            val owner = row.optJSONObject("ref")?.nativeText("session_id")
            row.nativeAdmission()?.takeIf {
                it.generation == generation &&
                    row.opt("status") == "started" &&
                    !row.optBoolean("steering") &&
                    (owner == sessionId || (allowMissingOwner && owner == null))
            }
        }.singleOrNull()
}

internal fun ordinaryCreateParams(
    contract: NativeChatContract,
    requestId: String,
): JSONObject =
    when (contract) {
        NativeChatContract.SessionAuthority -> JSONObject().put("source", "cli").put("request_id", requestId)
        NativeChatContract.PlainDesktop -> JSONObject().put("idempotency_key", requestId)
    }

internal suspend fun attachNative(
    connection: NativeGatewayConnection,
    sessionId: String?,
    requestId: String,
    allowResolvedSession: Boolean = false,
    aliases: Set<String> = emptySet(),
    project: ProjectOpening? = null,
    firstTurn: FirstTurnModel? = null,
    beforeSend: () -> Unit = {},
): NativeAttachment {
    val reply =
        if (sessionId.isNullOrBlank()) {
            val params = project?.createParams(connection.contract, requestId) ?: ordinaryCreateParams(connection.contract, requestId)
            if (firstTurn != null) {
                firstTurn.checkForCreate(connection.profile, connection.contract) { method, input ->
                    connection.call(method, input, beforeSend)
                }
                firstTurn.writeTo(params)
            }
            connection.call("session.create", params, beforeSend)
        } else {
            connection.call("session.resume", JSONObject().put("session_id", sessionId), beforeSend)
        }
    val canonical = reply.clean("session_id")
    val stored =
        if (connection.contract == NativeChatContract.PlainDesktop) {
            reply
                .nativeText("session_key")
                .ifBlank { reply.nativeText("stored_session_id") }
                .ifBlank { reply.optJSONObject("info")?.nativeText("stored_session_id").orEmpty() }
                .ifBlank { reply.nativeText("resumed") }
                .ifBlank { sessionId?.takeIf { it == canonical }.orEmpty() }
        } else {
            reply.clean("stored_session_id").ifBlank { canonical }
        }
    val attachment = NativeAttachment(canonical, stored, reply, connection.contract)
    check(canonical.isNotBlank() && stored.isNotBlank())
    val mayResolveOwner = allowResolvedSession && connection.contract == NativeChatContract.SessionAuthority
    check(sessionId.isNullOrBlank() || attachment.matches(sessionId, aliases) || mayResolveOwner)
    if (connection.contract == NativeChatContract.SessionAuthority) {
        check(reply.clean("replay_epoch").isNotBlank() && reply.optLong("last_sequence", -1L) >= 0L)
    }
    return attachment
}

private fun pendingAdmission(
    snapshot: JSONObject,
    submissionId: String,
): JSONObject? {
    val pending = snapshot.optJSONArray("pending") ?: return null
    return (0 until pending.length())
        .asSequence()
        .mapNotNull { pending.optJSONObject(it) }
        .singleOrNull {
            (it.opt("input_id") == submissionId || it.opt("submission_id") == submissionId) &&
                it.nativeText("admission_id").isNotBlank()
        }
}

/** An unacknowledged submit may have completed and disappeared from session.resume.pending. */
internal fun replayAdmissionId(
    replay: JSONObject,
    sessionId: String,
    checkpoint: NativeCheckpoint,
    submissionId: String,
    profile: String,
): String? = DetachedPrompt(profile, sessionId, submissionId, checkpoint).findAdmission(replay)

private fun JSONObject.executionGeneration(): Long? = optLong("execution_generation", -1L).takeIf { it >= 0L }

private val positiveAuthorityReceiptStatuses =
    setOf(
        "admitted",
        "queued",
        "running",
        "started",
        "accepted",
        "terminal",
    )

internal fun JSONObject.matchesExpectedSubmissionId(
    key: String,
    submissionId: String,
): Boolean {
    if (!has(key) || isNull(key)) return true
    val value = (opt(key) as? String)?.trim() ?: return false
    return value.isEmpty() || value == submissionId
}

internal fun JSONObject.hasReceiptError(): Boolean {
    if (has("ok") && opt("ok") != true) return true
    if (!has("error") || isNull("error")) return false
    return when (val raw = opt("error")) {
        is Boolean -> raw
        is String -> raw.isNotBlank()
        else -> true
    }
}

/** An admission and its terminal outcome are separate facts. Inspect the envelope and owner,
 * not result.success/result.error, which describe the work the agent performed. */
internal fun NativeAttachment.acceptsPromptEnvelope(
    row: JSONObject,
    profile: String,
    submission: String = "",
): Boolean {
    if (!row.actionSignalsAgree() || !row.matchesActionOwner(profile, sessionId)) return false
    val ref = row.optJSONObject("ref")
    if (contract == NativeChatContract.SessionAuthority && ref?.opt("session_id") != sessionId) return false
    if (ref != null &&
        (
            ref.has("ref") ||
                listOf("admission_id", "status", "outcome", "execution_generation", "authority_epoch", "sequence")
                    .any { ref.has(it) && (!row.has(it) || ref.opt(it) != row.opt(it)) }
        )
    ) {
        return false
    }
    // An authority can report its home path as an opaque profile_id. Compare it only with
    // authenticated witnesses for this session. Never display, persist or infer a name from it.
    val info = snapshot.optJSONObject("info")
    val epoch = snapshot.opt("replay_epoch") as? String ?: info?.opt("replay_epoch") as? String
    if (!snapshot.matchesReplayEpoch(epoch) || info?.matchesReplayEpoch(epoch) == false || !row.matchesReplayEpoch(epoch)) {
        return false
    }
    var witness: String? = null
    for (owner in listOfNotNull(snapshot, info, row, ref)) {
        if (listOf("profile_name", "bot_profile").any { owner.has(it) && owner.opt(it) != profile }) return false
        if (owner.has("profile_id")) {
            val value = (owner.opt("profile_id") as? String)?.takeIf(String::isNotBlank) ?: return false
            if (nativeProfileName.matches(value) && value != profile || witness != null && witness != value) return false
            witness = value
        }
    }
    return submission.isBlank() ||
        listOfNotNull(row, ref).all {
            it.matchesExpectedSubmissionId("input_id", submission) && it.matchesExpectedSubmissionId("submission_id", submission)
        }
}

internal fun retryableNativeFailure(error: Exception): Boolean =
    error is NativeReconnectNeeded ||
        (error is ApiException && error.retryable) ||
        (error is NativeGatewayRpcException && error.code == 5001)

internal const val SILENT_RUNNING_LIVENESS_INITIAL_MS = 45_000L
internal const val SILENT_RUNNING_LIVENESS_MAX_MS = 120_000L

private val silentRunningLivenessScheduleMs =
    longArrayOf(
        SILENT_RUNNING_LIVENESS_INITIAL_MS,
        60_000L,
        90_000L,
        SILENT_RUNNING_LIVENESS_MAX_MS,
    )

internal fun nextSilentLivenessDelayMs(attempt: Int): Long =
    silentRunningLivenessScheduleMs[attempt.coerceIn(0, silentRunningLivenessScheduleMs.lastIndex)]

internal class NativeTurnStream(
    initial: NativeCheckpoint,
) {
    private sealed interface LoopSignal {
        data class Frame(
            val params: JSONObject,
        ) : LoopSignal

        data class CheckReceipt(
            val manual: Boolean,
            val silent: Boolean,
        ) : LoopSignal
    }

    internal var silentClockMs: () -> Long = { System.nanoTime() / 1_000_000L }

    // Only until admission. Both variants use the same sensor readings and prompt settings.
    var ordinaryPhonePreview: PhonePromptPreview? = null
    var ordinaryPhonePromptFingerprint: String? = null
    var userMessage by mutableStateOf<ChatMsg?>(null)
    var submittedRowId by mutableStateOf<Long?>(null)
        private set
    var projectedRowId by mutableStateOf<Long?>(null)
    var inputEvidence: NativeInputEvidence? = null
    private var hiddenRows by mutableStateOf<Set<Long>>(emptySet())
    val hiddenInputRow: Long? get() = (confirmedInputRow ?: projectedRowId)?.takeIf { it in hiddenRows }

    fun rememberHiddenRows(
        evicted: Set<Long>,
        messages: List<ChatMsg>,
    ) {
        if (evicted.isEmpty() && hiddenRows.isEmpty()) return
        val retained = (hiddenRows + evicted).toMutableSet()
        for (row in messages) {
            if (row.role == "user") row.serverId?.let { retained.remove(it) }
        }
        hiddenRows = retained
    }

    var queuedThroughRow: Long? = null
    var queueConfirmed = false
        private set
    var onInputEvidence: (() -> Unit)? = null
    var inputQueued by mutableStateOf(initial.inputQueued)
        private set
    val referenceReads = initial.references?.let { ReferenceReads(it, initial.legacyInputFormat) }
    var completion by mutableStateOf<NativeCompletion?>(null)
    var delegationNotice by mutableStateOf<Part.DelegationNotice?>(null)
        private set
    var epoch by mutableStateOf(initial.epoch)
        private set
    var sequence: Long = initial.firstSequence
        private set
    var admissionId by mutableStateOf(initial.admissionId)
        private set
    var generation by mutableStateOf<Long?>(null)
        private set
    var connection by mutableStateOf<NativeGatewayConnection?>(null)
    var notice by mutableStateOf<String?>(null)
    var recoveryAction by mutableStateOf<NativeRecoveryAction?>(null)
    var held by mutableStateOf<NativeHeldTurn?>(null)
        private set
    val canControl: Boolean
        get() = held == null && connection?.let { it.contract == NativeChatContract.PlainDesktop || generation != null } == true

    fun canAnswer(prompt: Part): Boolean = if (held == null) canControl else prompt is Part.Clarify && prompt.restored && connection != null

    fun reviewHeldTurn(): Boolean {
        if (held == null || connection == null) return false
        checkReceipt.trySend(true)
        return true
    }

    var stopping by mutableStateOf(false)
    var stopCheckedOn by mutableStateOf<NativeGatewayConnection?>(null)
    var autoApprovePhoneControl: ((LiveTurn, Part.Approval, NativeGatewayConnection) -> Boolean)? = null
    private val autoApprovedIds = ConcurrentHashMap.newKeySet<String>()
    private val settledApprovalIds = ConcurrentHashMap.newKeySet<String>()
    private var activeApprovalScope: CoroutineScope? = null

    var receiptHint by mutableStateOf<String?>(null)
        private set

    fun reviewStatus() {
        if (connection == null || admissionId.isBlank() || stopping || held != null) return
        val now = System.currentTimeMillis()
        if (now - lastReceiptCheck < 3_000L || receiptHint == "正在核对记录…") return
        lastReceiptCheck = now
        receiptHint = "正在核对记录…"
        checkReceipt.trySend(false)
    }

    fun checkStopReceipt() {
        checkReceipt.trySend(true)
    }

    var steering by mutableStateOf(false)
    var supportsHoldQueue by mutableStateOf(false)
        private set
    var queueHeld by mutableStateOf(false)
        private set
    var replayIncomplete = false
        private set
    private var bodyBoundary = false
    private val replySegments = NativeReplySegments()
    private var promptClaim: Pair<String, Long>? = null
    private var promptClaimGeneration = -1L
    private var promptSnapshot: Pair<String, Long>? = null
    private val checkReceipt = Channel<Boolean>(Channel.CONFLATED)
    private var lastReceiptCheck = 0L

    fun checkAfterSilence(
        turn: LiveTurn,
        now: Long = System.currentTimeMillis(),
    ) {
        if (turn.finished || connection == null || admissionId.isBlank()) return
        if (now - maxOf(turn.lastEventAt, turn.startedAt, lastReceiptCheck) < SILENT_RUNNING_LIVENESS_INITIAL_MS) return
        lastReceiptCheck = now
        checkReceipt.trySend(false)
    }

    val confirmedInputRow: Long? get() = completion?.userRowId ?: submittedRowId

    fun ownsInput(row: ChatMsg): Boolean {
        val user = userMessage ?: return false
        val id = confirmedInputRow ?: projectedRowId
        return row.isLocalCopyOf(user) || (row.role == "user" && id != null && row.serverId == id)
    }

    fun beginAt(
        replayEpoch: String,
        lastSequence: Long,
    ) {
        epoch = replayEpoch
        sequence = lastSequence
    }

    fun bind(
        admission: String,
        execution: Long?,
        queued: Boolean? = null,
    ) {
        check(admission.isNotBlank() && (admissionId.isBlank() || admissionId == admission))
        if (queued != null) {
            inputQueued = queued
            queueConfirmed = queued
        }
        admissionId = admission
        if (generation == null) generation = execution
    }

    fun markGap(turn: LiveTurn) {
        if (replayIncomplete) return
        replayIncomplete = true
        turn.sealReasoning(System.currentTimeMillis())
        bodyBoundary = true
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun read(
        connection: NativeGatewayConnection,
        attached: NativeAttachment,
        turn: LiveTurn,
        text: String,
        submissionId: String,
        recovery: Boolean,
        checkpoint: NativeCheckpoint,
        retry: NativeSubmissionRetry? = null,
        onSubagentEvent: (NativeEvent) -> Unit = {},
        readAttachment: (ComposerAttachment) -> ByteArray = { throw NativeAttachmentInvalid("无法读取附件，请重新选择") },
        allowSubmit: () -> Boolean = { true },
        uploadOwner: NativeUploadOwner? = null,
        onSubmitAccepted: () -> Unit = {},
        checkReferences: suspend (ReferenceSelection) -> Unit = { throw ReferenceUnavailable() },
        checkPlacement: suspend (ProjectPlacement, Boolean) -> Unit = { _, _ -> throw ProjectOpeningError("项目归属未确认") },
        onLive: () -> Unit = {},
        onReceipt: (JSONObject) -> Unit = {},
        onReplayTruncated: () -> Unit = {},
        firstPhoneInput: FirstPhoneInput? = null,
        save: (NativeCheckpoint) -> Boolean,
    ): NativeCompletion {
        receiptHint = null
        if ((checkpoint.references != null || checkpoint.reply != null) && connection.contract != NativeChatContract.SessionAuthority) {
            throw ReferenceUnavailable()
        }
        if (checkpoint.plainDesktop && checkpoint.maybeAccepted) throw DesktopDeliveryUnknown()
        if (connection.contract == NativeChatContract.PlainDesktop) {
            if (checkpoint.maybeAccepted || checkpoint.epoch.isNotBlank() || checkpoint.admissionId.isNotBlank()) {
                throw NativeTurnUnconfirmed()
            }
            supportsHoldQueue = false
            queueHeld = false
            checkpoint.placement?.let { checkPlacement(it, false) }
            return readDesktop(connection, attached, turn, text, checkpoint, allowSubmit, onSubmitAccepted, onLive, save)
        }
        supportsHoldQueue = attached.supportsHoldQueue
        queueHeld = attached.queueHeld
        if (checkpoint.attachments.isNotEmpty() || checkpoint.uploads != NativeUploadState()) {
            connection.verifyUploadOwner(uploadOwner)
            checkpoint.verifyUploadOwner(uploadOwner)
        }

        fun sessionParams(): JSONObject = JSONObject().put("session_id", attached.sessionId)

        val receiptEpoch = attached.snapshot.nativeText("replay_epoch").ifBlank { checkpoint.epoch }

        suspend fun getReceipt(includeResult: Boolean = false): JSONObject =
            connection
                .call(
                    "prompt.receipt",
                    sessionParams().put("admission_id", admissionId).apply { if (includeResult) put("include_result", true) },
                ).also { receipt ->
                    if (!receipt.matchesReplayEpoch(receiptEpoch) ||
                        !attached.acceptsPromptEnvelope(receipt, connection.profile, submissionId) ||
                        receipt.clean("admission_id") != admissionId ||
                        generation != null &&
                        receipt.has("execution_generation") &&
                        receipt.executionGeneration() != generation
                    ) {
                        throw NativeTurnUnconfirmed()
                    }
                }
        // Replay may stream before the RPC response. The reader buffers live events until we have
        // the matching admission and have applied the replay cursor.
        var submitCheckpoint = checkpoint
        val pending = if (admissionId.isBlank()) pendingAdmission(attached.snapshot, submissionId) else null
        if (admissionId.isBlank() &&
            pending == null &&
            checkpoint.maybeAccepted &&
            checkpoint.epoch.isNotBlank() &&
            attached.snapshot.clean("replay_epoch") == checkpoint.epoch &&
            attached.snapshot.optLong("last_sequence") > checkpoint.firstSequence
        ) {
            val events =
                connection.call(
                    "session.events.since",
                    sessionParams().put("replay_epoch", checkpoint.epoch).put("last_sequence", checkpoint.firstSequence),
                )
            replayAdmissionId(events, attached.sessionId, checkpoint, submissionId, connection.profile)?.let { bind(it, null) }
        }
        val receipt =
            when {
                admissionId.isNotBlank() -> getReceipt()
                pending != null -> pending
                else -> {
                    val uncertain = checkpoint.maybeAccepted
                    if (uncertain && retry?.available != true) {
                        checkpoint.verifyUploads(attached.sessionId)
                        throw NativeSubmissionUnconfirmed()
                    }

                    suspend fun verifyReferences() {
                        if (checkpoint.reply?.matches(connection.profile, attached.sessionId) == false) throw ReferenceUnavailable()
                        val selection = checkpoint.references ?: return
                        if (!selection.valid || selection.target.session != attached.storedSessionId) throw ReferenceUnavailable()
                        try {
                            checkReferences(selection)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            if (error is AuthRefreshBackoffApiException ||
                                error is ServiceReadDeferred ||
                                (error is ApiException && error.httpCode == 401)
                            ) {
                                throw error
                            }
                            throw ReferenceUnavailable()
                        }
                    }
                    checkpoint.placement?.let { checkPlacement(it, false) }
                    verifyReferences()

                    fun ensureSubmitAllowed() {
                        if (firstPhoneInput != null &&
                            (firstPhoneInput.attempt != submissionId || !connection.allowsFirstInput(attached))
                        ) {
                            if (uncertain) throw NativeSubmissionUnconfirmed()
                            throw FirstPhoneInputChanged()
                        }
                        if (!allowSubmit()) {
                            throw ApiException(REVOKED_BOT_HISTORY_ERROR, httpCode = 403, retryable = false, maybeAccepted = false)
                        }
                    }
                    ensureSubmitAllowed()
                    connection.call(
                        "config.set",
                        sessionParams().put("key", "show_reasoning").put("value", true),
                        beforeSend = ::ensureSubmitAllowed,
                    )
                    val batch = checkpoint.clarifyBatch ?: !checkpoint.maybeAccepted
                    ensureSubmitAllowed()
                    val prepared =
                        checkpoint
                            .copy(
                                uploads = checkpoint.uploads.copy(owner = uploadOwner.takeIf { checkpoint.attachments.isNotEmpty() }),
                            ).stageAttachments(
                                sessionId = attached.sessionId,
                                rpc = { method, params -> connection.uploadAttachment(uploadOwner, method, params, ::ensureSubmitAllowed) },
                                read = readAttachment,
                                retry = retry,
                                save = save,
                                allowUpload = allowSubmit,
                            )
                    ensureSubmitAllowed()
                    if (prepared.attachments.isNotEmpty() && (prepared.references != null || prepared.placement != null)) {
                        verifyReferences()
                        prepared.placement?.let { checkPlacement(it, true) }
                        ensureSubmitAllowed()
                    }
                    submitCheckpoint = prepared.copy(maybeAccepted = true, clarifyBatch = batch)
                    if (!save(submitCheckpoint)) throw ApiException("发送记录未能保存")
                    if (uncertain) checkNotNull(retry).consume()
                    try {
                        withContext(Dispatchers.IO) {
                            connection.submitPrompt(
                                prepared,
                                uploadOwner,
                                attached.sessionId,
                                text,
                                submissionId,
                                batch,
                                ::ensureSubmitAllowed,
                            )
                        }
                    } catch (_: NativeReceiptScopeMismatch) {
                        // The frame was written. Keep the uncertain checkpoint, like any other
                        // contradictory authority receipt. The caller may only look it up.
                        throw NativeTurnUnconfirmed()
                    } catch (error: Exception) {
                        if ((error is NativeGatewayRpcException && error.isDefinitePreAdmissionRejection()) ||
                            (error is ApiException && !error.maybeAccepted)
                        ) {
                            save(prepared)
                        }
                        throw error
                    }
                }
            }
        val ref = receipt.optJSONObject("ref")
        val target = (ref?.opt("session_id") as? String)?.trim().orEmpty()
        val receiptStatus = (receipt.opt("status") as? String)?.trim()?.lowercase().orEmpty()
        val receiptAdmissionId = (receipt.opt("admission_id") as? String)?.trim().orEmpty()
        val pendingHold =
            if (receiptStatus == "unknown" && (recovery || checkpoint.maybeAccepted)) {
                attached.heldTurn(receiptAdmissionId, receipt.executionGeneration())
            } else {
                null
            }
        if (target.isEmpty() ||
            target != attached.sessionId ||
            !receipt.matchesReplayEpoch(receiptEpoch) ||
            !attached.acceptsPromptEnvelope(receipt, connection.profile, submissionId) ||
            (pendingHold == null && receiptStatus !in positiveAuthorityReceiptStatuses) ||
            (pendingHold != null && generation != null && generation != pendingHold.generation) ||
            (generation != null && receipt.has("execution_generation") && receipt.executionGeneration() != generation) ||
            receiptAdmissionId.isBlank() ||
            (admissionId.isNotBlank() && admissionId != receiptAdmissionId)
        ) {
            throw NativeTurnUnconfirmed()
        }
        bind(receiptAdmissionId, receipt.executionGeneration(), queued = receiptStatus == "queued")
        held = pendingHold
        if (pendingHold != null) {
            // A restored question belongs to the current snapshot, even when the owner restarted.
            // Keep the saved origin for a later replay, but listen for settlements on this subscription.
            val attachedEpoch = attached.snapshot.clean("replay_epoch")
            val cursor = attached.snapshot.nativeInteger("last_sequence")
            if (attachedEpoch.isNotBlank() && cursor != null && cursor >= 0L && (epoch != attachedEpoch || sequence < cursor)) {
                markGap(turn)
                beginAt(attachedEpoch, cursor)
            }
        }
        save(submitCheckpoint.copy(admissionId = admissionId, maybeAccepted = true, inputQueued = inputQueued))
        ordinaryPhonePreview = null
        ordinaryPhonePromptFingerprint = null
        onSubmitAccepted()
        restorePrompts(turn, attached)
        if (held == null) restoreBatches(connection, attached.sessionId, turn, attached.snapshot)
        if (held == null && (recovery || receiptStatus == "terminal")) {
            replay(connection, attached, turn, onSubagentEvent, onReplayTruncated)?.let { return it }
        }
        if (receiptStatus == "terminal") {
            markGap(turn)
            return completeFromReceipt(turn, attached.sessionId, getReceipt(includeResult = true), receiptEpoch)
        }
        if (held == null) bindKnownClarifications(connection, attached.sessionId, turn)
        val approvalScope = CoroutineScope(currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]))
        activeApprovalScope = approvalScope
        try {
            this.connection = connection
            notice = pendingHold?.notice
            onReceipt(receipt)
            recoveryAction = if (pendingHold == null) null else NativeRecoveryAction.Reconnect
            val budget = NativeReconnectBudget.startLive(onLive)
            var silentCheckAttempt = 0
            var lastSilentBaselineMs = silentClockMs()
            while (true) {
                val intervalMs = nextSilentLivenessDelayMs(silentCheckAttempt)
                val remainingMs = (lastSilentBaselineMs + intervalMs - silentClockMs()).coerceAtLeast(1L)
                val signal =
                    select<LoopSignal> {
                        connection.events.onReceiveCatching {
                            LoopSignal.Frame(it.getOrNull() ?: throw NativeReconnectNeeded())
                        }
                        checkReceipt.onReceive { manual ->
                            if (manual && pendingHold != null) notice = pendingHold.recheck(connection)
                            LoopSignal.CheckReceipt(manual = manual, silent = false)
                        }
                        onTimeout(remainingMs) {
                            LoopSignal.CheckReceipt(manual = false, silent = true)
                        }
                    }
                if (signal is LoopSignal.CheckReceipt) {
                    if (signal.silent) {
                        lastReceiptCheck = System.currentTimeMillis()
                    }
                    // active_list can be idle while a completion is in transit. Only the matching receipt settles this turn.
                    budget?.checkingReceipt()
                    val confirmed = getReceipt(includeResult = true)
                    onReceipt(confirmed)
                    val status = confirmed.clean("status")
                    val validTerminal =
                        status == "terminal" &&
                            !confirmed.hasReceiptError() &&
                            confirmed.clean("admission_id") == admissionId &&
                            confirmed.optJSONObject("ref")?.clean("session_id") == attached.sessionId &&
                            (generation == null || !confirmed.has("execution_generation") || confirmed.executionGeneration() == generation)
                    if ((receiptHint != null || (signal.silent && pendingHold == null)) && !validTerminal) {
                        receiptHint =
                            when {
                                confirmed.hasReceiptError() ||
                                    confirmed.clean("admission_id") != admissionId ||
                                    confirmed.optJSONObject("ref")?.clean("session_id") != attached.sessionId ||
                                    confirmed.has("execution_generation") &&
                                    confirmed.executionGeneration() != generation ||
                                    status == "unknown" ->
                                    "进度暂未确认。请稍后核对。"
                                status == "queued" -> "消息仍在排队。"
                                status == "started" || status == "running" ->
                                    if (signal.silent) {
                                        "仍在执行，暂未收到新输出。"
                                    } else {
                                        "Hermes 已开始执行。还没有最终结果。"
                                    }
                                else -> "还没有最终结果。"
                            }
                    }
                    if (pendingHold != null) {
                        if (confirmed.hasReceiptError() ||
                            confirmed.clean("admission_id") != admissionId ||
                            confirmed.optJSONObject("ref")?.clean("session_id") != attached.sessionId ||
                            confirmed.has("execution_generation") &&
                            confirmed.executionGeneration() != pendingHold.generation
                        ) {
                            throw NativeTurnUnconfirmed()
                        }
                        if (status in setOf("started", "queued")) throw NativeReconnectNeeded()
                    }
                    if (validTerminal) {
                        receiptHint = null
                        val completion =
                            if (pendingHold == null) {
                                replay(connection, attached, turn, onSubagentEvent, onReplayTruncated)
                            } else {
                                null
                            }
                        budget?.receiptChecked()
                        if (completion != null) return completion
                        markGap(turn)
                        return completeFromReceipt(turn, attached.sessionId, confirmed, receiptEpoch)
                    }
                    budget?.receiptChecked()
                    lastSilentBaselineMs = silentClockMs()
                    if (signal.silent) {
                        silentCheckAttempt = (silentCheckAttempt + 1).coerceAtMost(silentRunningLivenessScheduleMs.lastIndex)
                    }
                    continue
                }
                val params = (signal as LoopSignal.Frame).params
                if (params.opt("method") == "clarify") {
                    if (held == null) {
                        params.nativeReverseClarification()?.let { request ->
                            acceptClarification(connection, attached.sessionId, turn, request)
                            if (request.sessionId == attached.sessionId) {
                                silentCheckAttempt = 0
                                lastSilentBaselineMs = silentClockMs()
                            }
                        }
                    }
                    continue
                }
                val event = NativeEvent.read(params)
                if (event.sessionId == attached.sessionId &&
                    (event.type == "session.replay_gap" || (event.seq >= 0L && event.epoch != epoch))
                ) {
                    throw NativeReconnectNeeded()
                }
                val previousSeq = sequence
                apply(turn, attached.sessionId, event, onSubagentEvent)?.let {
                    receiptHint = null
                    return it
                }
                val progressedThisTurn =
                    event.sessionId == attached.sessionId &&
                        sequence > previousSeq &&
                        (
                            event.admissionId == admissionId ||
                                (event.type in nativePromptEventTypes && event.payload.executionGeneration() == generation)
                        )
                if (progressedThisTurn) {
                    silentCheckAttempt = 0
                    lastSilentBaselineMs = silentClockMs()
                }
            }
        } finally {
            if (activeApprovalScope === approvalScope) activeApprovalScope = null
            approvalScope.cancel()
        }
    }

    private suspend fun readDesktop(
        link: NativeGatewayConnection,
        attached: NativeAttachment,
        turn: LiveTurn,
        text: String,
        checkpoint: NativeCheckpoint,
        allowSubmit: () -> Boolean,
        onSubmitAccepted: () -> Unit,
        onLive: () -> Unit,
        save: (NativeCheckpoint) -> Boolean,
    ): NativeCompletion {
        if (checkpoint.attachments.isNotEmpty() || checkpoint.uploads != NativeUploadState()) {
            throw NativeAttachmentInvalid("此聊天连接不支持附件上传，原稿已保留")
        }
        if (attached.snapshot.optBoolean("running")) throw NativeAttachmentInvalid("此会话正在运行，请稍后发送")

        fun verifyTarget() {
            if (!allowSubmit()) throw ApiException(REVOKED_BOT_HISTORY_ERROR, httpCode = 403, maybeAccepted = false)
        }
        verifyTarget()
        if (!save(checkpoint.copy(plainDesktop = true, maybeAccepted = true))) throw ApiException("发送记录未能保存")
        val reply =
            try {
                link.call(
                    "prompt.submit",
                    desktopSubmitParams(attached.sessionId, text),
                    beforeSend = ::verifyTarget,
                )
            } catch (error: Exception) {
                if ((error is NativeGatewayRpcException && error.isDefinitePreAdmissionRejection()) ||
                    (error is ApiException && !error.maybeAccepted)
                ) {
                    save(checkpoint)
                    throw error
                }
                if (error is CancellationException) throw error
                throw DesktopDeliveryUnknown()
            }
        if (reply.nativeText("status") != "streaming" || !attached.acceptsPromptEnvelope(reply, link.profile)) {
            throw DesktopDeliveryUnknown()
        }
        submittedRowId = reply.nativeInteger("user_row_id")?.takeIf { it > 0L }
        onSubmitAccepted()
        connection = link
        notice = null
        return coroutineScope {
            val approvalScope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
            activeApprovalScope = approvalScope
            val polling =
                launch {
                    link.pollDesktopApprovals(attached.sessionId, turn) { approval ->
                        handleIncomingApproval(turn, approval, approvalScope)
                    }
                }
            try {
                onLive()
                readDesktopEvents(link, attached, turn, approvalScope)
            } finally {
                polling.cancel()
                if (activeApprovalScope === approvalScope) activeApprovalScope = null
                approvalScope.cancel()
            }
        }
    }

    private suspend fun readDesktopEvents(
        link: NativeGatewayConnection,
        attached: NativeAttachment,
        turn: LiveTurn,
        approvalScope: CoroutineScope,
    ): NativeCompletion {
        while (true) {
            val frame = link.events.receiveCatching().getOrNull() ?: throw DesktopDeliveryUnknown()
            if (frame.optString("method") == "approval") {
                val params = frame.optJSONObject("params") ?: continue
                if (params.nativeText("session_id") == attached.sessionId) {
                    desktopApproval(params)?.let { handleIncomingApproval(turn, it, approvalScope) }
                }
                continue
            }
            val event = NativeEvent.read(frame)
            if (event.sessionId != attached.sessionId) continue
            when (event.type) {
                "approval.request" -> desktopApproval(event.payload)?.let { handleIncomingApproval(turn, it, approvalScope) }
                "error" -> throw DesktopDeliveryUnknown()
                "message.delta", "message.interim", "reasoning.delta", "tool.start", "tool.complete", "tool.progress", "status.update",
                "message.complete",
                ->
                    renderEvent(turn, event) {}?.let { return it }
            }
        }
    }

    suspend fun observeAttached(
        connection: NativeGatewayConnection,
        attached: NativeAttachment,
        turn: LiveTurn,
        onSubagentEvent: (NativeEvent) -> Unit = {},
        onLive: () -> Unit = {},
        onReceipt: (JSONObject) -> Unit = {},
        onReplayTruncated: () -> Unit = {},
        save: (NativeCheckpoint) -> Boolean,
    ): NativeCompletion {
        check(admissionId.isNotBlank() && epoch.isNotBlank())
        val checkpoint = NativeCheckpoint(epoch, sequence, admissionId, maybeAccepted = true)
        return read(
            connection,
            attached,
            turn,
            "",
            "",
            true,
            checkpoint,
            onSubagentEvent = onSubagentEvent,
            onLive = onLive,
            onReceipt = onReceipt,
            onReplayTruncated = onReplayTruncated,
            save = save,
        )
    }

    private suspend fun replay(
        connection: NativeGatewayConnection,
        attached: NativeAttachment,
        turn: LiveTurn,
        onSubagentEvent: (NativeEvent) -> Unit,
        onReplayTruncated: () -> Unit,
    ): NativeCompletion? {
        val reply =
            connection.call(
                "session.events.since",
                JSONObject()
                    .put("session_id", attached.sessionId)
                    .put("last_sequence", sequence)
                    .put("replay_epoch", epoch),
            )
        if (reply.optBoolean("snapshot_required") || reply.optBoolean("truncated")) {
            markGap(turn)
            // The new socket was already attached and its replay watermark is atomic with the snapshot.
            // Keep buffered events after that watermark, including a completion that lands during replay.
            val snapshot = attached.snapshot
            beginAt(snapshot.clean("replay_epoch"), snapshot.optLong("last_sequence"))
            onReplayTruncated()
            return null
        }
        val events = reply.optJSONArray("events") ?: return null
        for (index in 0 until events.length()) {
            val params = events.optJSONObject(index) ?: continue
            apply(turn, attached.sessionId, NativeEvent.read(params), onSubagentEvent)?.let { return it }
        }
        restoreBatches(connection, attached.sessionId, turn, reply)
        return null
    }

    fun apply(
        turn: LiveTurn,
        sessionId: String,
        event: NativeEvent,
        onSubagentEvent: (NativeEvent) -> Unit = {},
    ): NativeCompletion? {
        if (event.sessionId != sessionId || event.epoch != epoch || event.seq <= sequence) return null
        sequence = event.seq
        if (event.type == "session.info" && event.payload.opt("queue_held") is Boolean) {
            supportsHoldQueue = true
            queueHeld = event.payload.opt("queue_held") == true
        }
        updatePromptClaim(turn, event)
        if (event.type == "request.cancel") {
            cancelBatchPrompt(turn, event.payload)
            return null
        }
        if (admissionId.isBlank()) return null
        if (event.type in nativePromptEventTypes) {
            if (held != null && event.type != "clarify.settled") return null
            val execution = generation ?: return null
            // A reconnect restores the owner's open requests atomically. Earlier replay
            // rows may be missing their settlements or refer to a previous use of an id.
            if (promptClaimGeneration > execution && held == null) return null
            promptSnapshot?.let { (owner, cursor) ->
                if (event.epoch == owner && event.seq <= cursor) return null
            }
            if (event.payload.executionGeneration() == execution &&
                (event.admissionId.isBlank() || event.admissionId == admissionId) &&
                (event.generation == null || event.generation == execution)
            ) {
                val oldSize = turn.parts.size
                applyPrompt(turn, event.type, event.payload)
                turn.expirePrompts()
                if (turn.parts.size > oldSize) {
                    turn.sealReasoning(System.currentTimeMillis())
                    bodyBoundary = true
                }
            }
            return null
        }
        if (event.admissionId != admissionId) return null
        if (event.generation == null &&
            generation == null &&
            event.type == "message.complete" &&
            event.payload.clean("outcome") == "cancelled"
        ) {
            receiptHint = null
            return complete(turn, event.payload, System.currentTimeMillis())
        }
        val execution = event.generation ?: return null
        if (generation != null && generation != execution) return null
        generation = execution
        if (inputQueued) {
            inputQueued = false
            onInputEvidence?.invoke()
        }
        when (event.type) {
            "tool.start" -> referenceReads?.start(event.payload)
            "tool.complete" -> referenceReads?.complete(event.payload)
        }
        return renderEvent(turn, event, onSubagentEvent)
    }

    private fun renderEvent(
        turn: LiveTurn,
        event: NativeEvent,
        onSubagentEvent: (NativeEvent) -> Unit,
    ): NativeCompletion? {
        val payload = event.payload
        val now = System.currentTimeMillis()
        turn.lastEventAt = now
        if (receiptHint != null) receiptHint = null
        when (event.type) {
            "message.start" -> payload.startDelegationNotice()?.let { delegationNotice = it }
            "reasoning.delta" -> {
                bodyBoundary = true
                turn.appendReasoningDelta(payload.nativeText("text"), now)
            }
            "agent.step", "tool.generating" -> turn.sealReasoning(now)
            "message.delta" -> {
                val text = if (payload.isNull("text")) null else replySegments.delta(payload) { markGap(turn) } ?: return null
                turn.sealReasoning(now)
                if (text == null) {
                    bodyBoundary = true
                } else if (text.isNotEmpty()) {
                    turn.appendText(text, newSegment = bodyBoundary)
                    bodyBoundary = false
                }
            }
            "message.interim" -> {
                if (!replySegments.seal(payload)) return null
                turn.sealReasoning(now)
                if (payload.nativeText("text").isNotBlank()) bodyBoundary = true
                turn.addInterim(payload.nativeText("text"), payload.optBoolean("already_streamed"))
            }
            "tool.start" -> {
                bodyBoundary = true
                turn.sealReasoning(now)
                val preview =
                    payload
                        .nativeText("preview")
                        .ifBlank { payload.nativeText("args_text") }
                        .ifBlank { payload.optJSONObject("args")?.toString().orEmpty() }
                turn.toolStarted(payload.clean("tool_id"), payload.clean("name"), preview, payload.toolDevice())
                if (projectedRowId == null) onInputEvidence?.invoke()
            }
            "tool.complete" -> {
                turn.sealReasoning(now)
                val result = payload.nativeToolResult()
                val name = payload.clean("name")
                val failed = nativeToolFailed(name, payload.opt("result"), payload.opt("is_error") as? Boolean)
                turn.toolCompleted(
                    payload.clean("tool_id"),
                    name,
                    payload.optDouble("duration_s", 0.0),
                    failed,
                    result,
                    payload.toolDevice(),
                )
                if (projectedRowId == null) onInputEvidence?.invoke()
                if (event.nativeSubagentDispatch().isNotEmpty()) onSubagentEvent(event)
            }
            "tool.progress" -> {
                val percent = payload.optInt("percent", -1).takeIf { it in 0..100 }?.let { "$it%" }
                val message = payload.nativeText("message").takeIf { it.isNotBlank() }
                turn.updateNativeToolProgress(payload.clean("tool_id"), listOfNotNull(percent, message).joinToString(" · "))
            }
            "status.update" -> {
                if (payload.clean("kind") == "schedule_outcome") {
                    val outcome = sanitizeFreeTextHostPaths(payload.nativeText("text")).trim()
                    if (outcome.isNotEmpty() && turn.parts.none { it is Part.Note && it.text == outcome }) {
                        turn.addNote(outcome)
                    }
                }
            }
            "subagent.spawn_requested", "subagent.start", "subagent.progress", "subagent.tool",
            "subagent.thinking", "subagent.complete",
            -> {
                turn.updateNativeSubagent(event.type, payload)
                onSubagentEvent(event)
            }
            "message.complete" -> return complete(turn, payload, now)
        }
        return null
    }

    private fun applyPrompt(
        turn: LiveTurn,
        type: String,
        payload: JSONObject,
    ) {
        when (type) {
            "approval.request" -> showApproval(turn, payload)
            "approval.settled" -> {
                val promptId = payload.clean("prompt_id")
                if (promptId.isNotBlank()) settledApprovalIds.add(promptId)
                if (turn.parts.any { it is Part.Approval && it.requestId == promptId && it.resolved == null }) {
                    turn.resolveApproval(promptId, "已处理")
                }
            }
            "clarify.request" -> nativeSingleClarification(payload)?.let(turn::showClarification)
            "clarify.settled" -> turn.resolveClarification(payload.clean("prompt_id"), "resolved")
        }
    }

    private fun ownedPromptGeneration(): Long? = generation?.takeIf { admissionId.isNotBlank() && promptClaim == (admissionId to it) }

    private fun updatePromptClaim(
        turn: LiveTurn,
        event: NativeEvent,
    ) {
        if (event.type != "message.start" && event.type != "message.complete") return
        val execution = event.generation ?: return
        if (event.admissionId.isBlank() || execution < promptClaimGeneration) return
        val claim = event.admissionId to execution
        if (event.type == "message.start") {
            promptClaimGeneration = execution
            promptClaim = claim
            if (event.admissionId != admissionId || (generation != null && execution != generation)) {
                expireBatchPrompts(turn)
                if (generation?.let { execution > it } == true) expireApprovals(turn)
            }
        } else if (promptClaim == claim) {
            promptClaim = null
            expireBatchPrompts(turn)
        }
    }

    internal fun acceptClarification(
        connection: NativeGatewayConnection,
        sessionId: String,
        turn: LiveTurn,
        request: NativeReverseClarification,
    ) {
        val execution = ownedPromptGeneration() ?: return
        if (request.sessionId != sessionId) return
        turn.showClarification(request.prompt)
        if (turn.parts.filterIsInstance<Part.Clarify>().any { it.requestId == request.prompt.requestId && it.resolved == null }) {
            connection.bindClarificationBatch(request.prompt.requestId, sessionId, execution)
        }
    }

    private fun restoreBatches(
        connection: NativeGatewayConnection,
        sessionId: String,
        turn: LiveTurn,
        snapshot: JSONObject,
    ) {
        val execution = NativeAdmission(admissionId, ownedPromptGeneration() ?: return)
        val open = connection.recoverClarifications(sessionId, execution, snapshot) ?: return
        for (part in turn.parts.filterIsInstance<Part.Clarify>()) {
            if (part.batch && part.resolved == null && open.none { it.requestId == part.requestId }) {
                // No longer present does not tell us which viewer (if any) supplied the last answer.
                connection.forgetClarificationBatch(part.requestId)
                turn.resolveClarification(part.requestId, "expired")
            }
        }
        for (prompt in open) {
            turn.showClarification(prompt)
            turn.awaitingClarify.remove(prompt.requestId)
            turn.promptFeedback.remove(prompt.requestId)
        }
    }

    private fun bindKnownClarifications(
        connection: NativeGatewayConnection,
        sessionId: String,
        turn: LiveTurn,
    ) {
        val execution = ownedPromptGeneration() ?: return
        turn.parts.filterIsInstance<Part.Clarify>().filter { it.batch && it.resolved == null }.forEach {
            connection.bindClarificationBatch(it.requestId, sessionId, execution)
        }
    }

    private fun cancelBatchPrompt(
        turn: LiveTurn,
        payload: JSONObject,
    ) {
        if (payload.clean("method") != "clarify") return
        val id = payload.clean("id")
        if (turn.parts.filterIsInstance<Part.Clarify>().none { it.batch && it.requestId == id }) return
        val reason = payload.clean("reason").takeIf { it == "timeout" || it == "interrupted" || it == "resolved" } ?: "expired"
        connection?.forgetClarificationBatch(id)
        turn.resolveClarification(id, reason)
    }

    private fun expireBatchPrompts(turn: LiveTurn) {
        for (part in turn.parts.filterIsInstance<Part.Clarify>().filter { it.batch && it.resolved == null }) {
            connection?.forgetClarificationBatch(part.requestId)
            turn.resolveClarification(part.requestId, "expired")
        }
    }

    private fun expireApprovals(turn: LiveTurn) {
        for (part in turn.parts.filterIsInstance<Part.Approval>()) {
            if (part.resolved == null) turn.resolveApproval(part.requestId, "invalid")
        }
    }

    internal fun restorePrompts(
        turn: LiveTurn,
        attached: NativeAttachment,
    ) {
        val snapshot = attached.snapshot
        val fromSnapshot = snapshot.executionGeneration()
        promptSnapshot = null
        promptClaimGeneration = fromSnapshot ?: -1L
        promptClaim = snapshot.activeAdmission(attached.sessionId, allowMissingOwner = true)?.let { it.id to it.generation }
        if (fromSnapshot != null && (fromSnapshot != generation || snapshot.opt("running") == false)) expireBatchPrompts(turn)
        val execution = generation ?: return
        if ((fromSnapshot != null && fromSnapshot > execution) || held != null) expireApprovals(turn)
        if (fromSnapshot != execution && held == null) return
        if (held != null) expireBatchPrompts(turn)
        val array = snapshot.optJSONArray("prompts") ?: if (held != null) JSONArray() else return
        val owner = snapshot.clean("replay_epoch")
        val cursor = snapshot.nativeInteger("last_sequence")
        if (owner.isNotBlank() && cursor != null && cursor >= 0L) promptSnapshot = owner to cursor
        val prompts =
            (0 until array.length()).mapNotNull { array.optJSONObject(it) }.filter {
                it.executionGeneration() == execution && (held == null || it.opt("kind") == "clarify" && it.opt("restored") == true)
            }
        val questions = prompts.filter { it.opt("kind") == "clarify" }.associateWith(::nativeSingleClarification)
        val openQuestions = questions.values.mapNotNullTo(mutableSetOf()) { it?.requestId }
        val approvals = prompts.filter { it.opt("kind") == "approval" }.associateWith(::nativeApproval)
        val openApprovals = approvals.values.mapNotNullTo(mutableSetOf()) { it?.requestId } - openQuestions
        for (part in turn.parts) {
            when {
                part is Part.Approval && part.resolved == null && part.requestId !in openApprovals ->
                    turn.resolveApproval(part.requestId, "invalid")
                part is Part.Clarify && !part.batch && part.resolved == null && part.requestId !in openQuestions ->
                    turn.resolveClarification(part.requestId, "resolved")
            }
        }
        for (row in prompts) {
            // Replayed approvals intentionally stay manual (fail-closed) after reconnect.
            approvals[row]?.takeIf { it.requestId in openApprovals }?.let(turn::addApproval)
            questions[row]?.let(turn::showClarification)
        }
        turn.waitingApproval = turn.parts.any { it is Part.Approval && it.resolved == null }
        turn.expirePrompts()
    }

    private fun showApproval(
        turn: LiveTurn,
        payload: JSONObject,
    ) {
        if (payload.executionGeneration() != generation) return
        val info = nativeApproval(payload)
        if (info != null) {
            handleIncomingApproval(turn, info, activeApprovalScope)
        } else {
            turn.waitingApproval = turn.parts.any { it is Part.Approval && it.resolved == null }
        }
    }

    private fun handleIncomingApproval(
        turn: LiveTurn,
        info: ApprovalInfo,
        approvalScope: CoroutineScope?,
    ) {
        val activeConn = connection
        val part = info.toPart()
        val requestId = part.requestId
        if (requestId in settledApprovalIds) return
        val sid = activeConn?.subscription?.sessionId
        if (approvalScope != null &&
            activeConn != null &&
            !sid.isNullOrBlank() &&
            requestId !in autoApprovedIds &&
            !turn.finished &&
            !stopping &&
            canAnswer(part) &&
            autoApprovePhoneControl?.invoke(turn, part, activeConn) == true &&
            autoApprovedIds.add(requestId)
        ) {
            val capturedGeneration = generation
            approvalScope.launch {
                try {
                    val status =
                        activeConn.respondNativeApproval(
                            sessionId = sid,
                            generation = capturedGeneration,
                            prompt = part,
                            choice = "once",
                            reason = null,
                            include = null,
                        ) {
                            check(
                                canAnswer(part) &&
                                    !turn.finished &&
                                    !stopping &&
                                    connection === activeConn &&
                                    activeConn.subscription?.sessionId == sid &&
                                    requestId !in settledApprovalIds &&
                                    autoApprovePhoneControl?.invoke(turn, part, activeConn) == true,
                            )
                        }
                    when (status) {
                        NativePromptStatus.Resolved,
                        NativePromptStatus.AlreadyResolved,
                        NativePromptStatus.Expired,
                        -> {
                            settledApprovalIds.add(requestId)
                            if (turn.parts.any { it is Part.Approval && it.requestId == requestId && it.resolved == null }) {
                                val label = if (status == NativePromptStatus.Expired) "已过期" else "已处理"
                                turn.resolveApproval(requestId, label)
                            }
                            turn.waitingApproval = turn.parts.any { it is Part.Approval && it.resolved == null }
                        }
                        else -> fallbackManualApproval(turn, info, requestId)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    fallbackManualApproval(turn, info, requestId)
                }
            }
            return
        }
        if (requestId in autoApprovedIds) return
        turn.addApproval(info)
        turn.waitingApproval = turn.parts.any { it is Part.Approval && it.resolved == null }
    }

    private fun fallbackManualApproval(
        turn: LiveTurn,
        info: ApprovalInfo,
        requestId: String,
    ) {
        if (!turn.finished && requestId !in settledApprovalIds) {
            turn.addApproval(info)
            turn.waitingApproval = turn.parts.any { it is Part.Approval && it.resolved == null }
        }
    }

    private fun complete(
        turn: LiveTurn,
        payload: JSONObject,
        now: Long,
    ): NativeCompletion? {
        val status = nativeOutcome(payload.clean("status")) ?: nativeOutcome(payload.clean("outcome")) ?: return null
        turn.sealReasoning(now)
        turn.completeMissingReasoning(payload.nativeText("reasoning"), beforeLastBody = !bodyBoundary)
        val wireText = payload.nativeText("text").ifEmpty { payload.nativeText("content") }
        val rows = payload.optJSONObject("persisted_turn")
        val answerId = rows?.nativeInteger("final_assistant_row_id")?.takeIf { it > 0L }
        val storage = payload.replyStorageIssue(answerId)
        val error = payload.nativeText("error").ifBlank { payload.nativeText("failure_reason") }
        val failed = status == "failed"
        val providerInterruption =
            if (status in setOf("failed", "interrupted", "cancelled")) {
                listOf(error, wireText).firstOrNull(::providerWaitInterrupted)
            } else {
                null
            }
        val notice =
            if (providerInterruption != null) {
                PROVIDER_WAIT_INTERRUPTED
            } else if (failed && storage == null) {
                payload.failureSurfaceNotice(now) ?: transcriptNotice(wireText) ?: conversationFailure(error.ifBlank { wireText })
            } else {
                null
            }
        val finalText =
            if (providerInterruption != null && (wireText == providerInterruption || transcriptNotice(wireText) != null)) {
                PROVIDER_WAIT_INTERRUPTED
            } else if (status in setOf("interrupted", "cancelled") && transcriptNotice(wireText) != null) {
                transcriptNotice(wireText).orEmpty()
            } else if (failed &&
                (wireText == error || storage == null && (wireText.startsWith("⚠") || transcriptNotice(wireText) != null))
            ) {
                notice.orEmpty()
            } else {
                wireText
            }
        val lastText = turn.parts.lastOrNull { it is Part.Text } as? Part.Text
        if (lastText == null || !payload.optBoolean("response_reused")) {
            when (val output = finalOutputAction(lastText?.text.orEmpty(), finalText)) {
                is FinalOutputAction.Append ->
                    if (lastText != null && bodyBoundary && !replayIncomplete) {
                        turn.appendText(output.text, newSegment = true)
                    } else {
                        turn.setNativeFinalText(finalText, newSegment = false)
                    }
                FinalOutputAction.Incomplete -> {
                    // Some receipts contain all body fragments joined across tool calls, others only the final fragment.
                    when (val cumulative = finalOutputAction(turn.streamedText, finalText)) {
                        FinalOutputAction.None -> Unit
                        is FinalOutputAction.Append -> turn.appendText(cumulative.text, newSegment = bodyBoundary && !replayIncomplete)
                        FinalOutputAction.Incomplete -> turn.setNativeFinalText(finalText, newSegment = bodyBoundary && !replayIncomplete)
                    }
                }
                FinalOutputAction.None -> Unit
            }
        }
        if (status == "completed" && answerId != null && !replayIncomplete && !payload.optBoolean("response_reused")) {
            // A tool can leave a separator in the first delta after it. Preserve the stored indentation exactly.
            if (lastText != null && finalText.isNotBlank() && lastText.text != finalText && lastText.text.trim() == finalText.trim()) {
                turn.setNativeFinalText(finalText, newSegment = false)
            }
            turn.separateToolCommentary(finalText)
        }
        val ids = rows?.optJSONArray("row_ids")
        val persisted = ids?.let { (0 until it.length()).map(it::optLong).filter { id -> id > 0L } }.orEmpty()
        if (storage != null && turn.parts.none { it is Part.Note && it.text == storage.notice }) {
            turn.addNote(storage.notice)
        }
        return NativeCompletion(
            status = status,
            error = if (storage == null) notice ?: error else "",
            providerInterruption = providerInterruption,
            userRowId = rows?.optLong("user_row_id", 0L)?.takeIf { it > 0L },
            assistantRowId = answerId,
            persistedRowIds = persisted,
            storageIssue = storage,
        )
    }

    // Some native routes only seal the pre-tool segment with a null delta. The stored answer
    // must agree with the entire post-tool body before any earlier text is reclassified.
    private fun LiveTurn.separateToolCommentary(finalText: String) {
        val lastTool = parts.indexOfLast { it is Part.Tool }
        if (lastTool <= 0 || finalText.isBlank() || parts.take(lastTool).none { it is Part.Text }) return
        val tail = parts.drop(lastTool + 1).filterIsInstance<Part.Text>().joinToString("\n\n") { it.text }
        if (tail.trim() != finalText.trim()) return
        parts =
            parts.mapIndexed { index, part ->
                if (index < lastTool && part is Part.Text) Part.Interim(part.text) else part
            }
    }

    fun completeFromReceipt(
        turn: LiveTurn,
        sessionId: String,
        receipt: JSONObject,
        expectedEpoch: String = epoch,
    ): NativeCompletion {
        if (admissionId.isBlank() ||
            !receipt.actionSignalsAgree() ||
            !receipt.matchesReplayEpoch(expectedEpoch) ||
            receipt.has("session_id") &&
            receipt.opt("session_id") != sessionId ||
            receipt.clean("admission_id") != admissionId ||
            receipt.clean("status") != "terminal" ||
            generation != null &&
            receipt.has("execution_generation") &&
            receipt.executionGeneration() != generation ||
            receipt.optJSONObject("ref")?.clean("session_id") != sessionId
        ) {
            throw NativeTurnUnconfirmed()
        }
        val result = receipt.optJSONObject("result") ?: JSONObject()
        val payload =
            JSONObject()
                .put("outcome", receipt.clean("outcome"))
                .put("text", result.nativeText("final_response"))
                .put(
                    "reasoning",
                    result
                        .nativeText("last_reasoning")
                        .ifBlank {
                            result.nativeText("reasoning_content")
                        }.ifBlank { result.nativeText("reasoning") },
                ).put("unsaved", result.opt("unsaved"))
                .put("storage_warning", result.opt("storage_warning"))
                .put("failure_reason", result.opt("failure_reason"))
                .put("error_surface", result.optJSONObject("error_surface"))
                .put("response_reused", result.opt("response_reused"))
                .put("error", result.nativeText("error"))
                .put("persisted_turn", result.optJSONObject("persisted_turn"))
        val completion = complete(turn, payload, System.currentTimeMillis()) ?: throw NativeTurnUnconfirmed()
        return completion.copy(delegated = result.nativeRecoveredSubagentDispatch())
    }
}
