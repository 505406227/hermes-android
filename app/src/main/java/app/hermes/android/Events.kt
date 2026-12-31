package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

// ============================================================================
// 消息模型（DESIGN_v06 §3，冻结）
// ============================================================================

sealed interface Part {
    data class Text(
        val text: String,
    ) : Part

    /** Hermes uses a model-facing user row for detached results. Its body belongs to the process timeline. */
    data class DelegationNotice(
        val rawText: String,
        val delegationId: String? = null,
        val taskCount: Int? = null,
        val failedCount: Int? = null,
        val displayText: String? = null,
    ) : Part

    /** message.interim 旁白：浅灰小字，不参与回传 */
    data class Interim(
        val text: String,
    ) : Part

    /**
     * 每个 reasoning.available 产生一段（服务端给的是快照，不是增量）。
     * userExpanded：null = 跟随全局默认；true/false = 用户手动展开/收起（§4.2）。
     */
    data class Reasoning(
        val segmentId: Int,
        val text: String,
        val startedAtMs: Long,
        val done: Boolean,
        val durationMs: Long = 0L,
        val userExpanded: Boolean? = null,
        val displayRevision: Int? = null,
    ) : Part

    data class Tool(
        val callId: String,
        val name: String,
        val status: String,
        val preview: String,
        val result: String,
        val durationMs: Long,
        val failed: Boolean,
        val open: Boolean = false,
        val progress: String = "",
        val displayRevision: Int? = null,
        val serverMessageId: Long? = null,
        val truncated: Boolean = false,
        val device: ToolDevice? = null,
        /** The request for this leading result may be on the preceding page. */
        internal val awaitsDevice: Boolean = false,
        /** Derived from an active native admission. Never accepted from history or a tool payload. */
        internal val deviceTurn: String? = null,
        /** Fingerprints of the unique preceding visible native write_file call. */
        internal val writeProof: HistoryWriteProof? = null,
        /** Authoritative LibraryArtifactIndex owner captured before the read/confirm and verified on landing. */
        internal val sourceOwner: String? = null,
        internal val sourceHistory: String? = null,
    ) : Part

    data class Subagent(
        val subagentId: String,
        val childSessionId: String?,
        val goal: String,
        val taskIndex: Int,
        val taskCount: Int,
        val model: String?,
        val status: String,
        val summary: String,
        val preview: String,
        val durationSeconds: Double,
        val filesRead: List<String>,
        val filesWritten: List<String>,
        val inputTokens: Int,
        val outputTokens: Int,
        val costUsd: Double,
        val outputTail: String,
        val reasoningTokens: Int = 0,
        val apiCalls: Int = 0,
        val currentTool: String = "",
        val toolCount: Int = 0,
        val reasoning: String = "",
        val sourceSubagentId: String = "",
        val delegationId: String = "",
        val parentSubagentId: String = "",
    ) : Part

    data class Approval(
        val requestId: String,
        val command: String,
        val description: String,
        val choices: List<String>,
        val resolved: String? = null,
        val edit: ApprovalEditPreview? = null,
        val editUnavailable: Boolean = false,
        val expiresAt: Long? = null,
        val allowPermanent: Boolean = false,
        val kind: String? = null,
        val path: String? = null,
        val access: String? = null,
        val host: String? = null,
        val risk: String? = null,
        val toolName: String? = null,
        val device: ToolDevice? = null,
        val runsOn: String? = null,
        val boundary: ApprovalBoundary? = null,
        val why: String? = null,
        val ruleProposal: ApprovalRuleProposal? = null,
        val effect: ApprovalEffect? = null,
        val jobs: List<ApprovalJobInfo> = emptyList(),
        val jobsUnavailable: Boolean = false,
    ) : Part

    data class Clarify(
        val requestId: String,
        val questions: List<ClarifyQuestion>,
        val batch: Boolean,
        val lockedAnswers: Map<String, List<String>?> = emptyMap(),
        val resolved: String? = null,
        val expiresAt: Long? = null,
        val restored: Boolean = false,
    ) : Part

    data class Error(
        val text: String,
        val retryable: Boolean = false,
    ) : Part

    data class Note(
        val text: String,
        val replayGap: Boolean = false,
    ) : Part
}

data class MessageReaction(
    val emoji: String,
    val author: String,
    val atEpochSec: Long? = null,
)

data class ChatMsg(
    val role: String,
    val parts: List<Part>,
    /**
     * 服务端历史消息 id（GET /api/sessions/{id}/messages 的 id 字段）。
     * 本地新建的消息（用户刚发、未确认气泡、注记）没有服务端 id，一律为 null，
     * 合并时绝不参与“已存在”判定 —— 否则同文本重发会被服务端历史吞掉（P1-3）。
     */
    val serverId: Long? = null,
    /**
     * 发生时间（epoch 毫秒）。服务端历史取 timestamp；本地消息写发送/提交时刻。
     * 用于本地回声对齐与按需显示的消息时间。0 表示时间未知。
     */
    val sentAt: Long = 0L,
    val nativeAdmissionId: String? = null,
    val attachmentNames: List<String> = emptyList(),
    val attachmentIds: List<String> = emptyList(),
    val hasHiddenOriginalAttachments: Boolean = false,
    val completedReply: Boolean = true,
    val nativeFailure: NativeFailureHistory? = null,
    val structuredSearchText: String? = null,
    val reactions: List<MessageReaction> = emptyList(),
    internal val photoPreview: SentPhotoPreview? = null,
    /** Local echo while the authority has not yet returned the typed steer in a history page. */
    internal val localInterjectionOf: String? = null,
    internal val interjectionAfterRow: Long? = null,
    /** Non-null only for the pending local bubble, never copied to the wire. */
    internal val localSubmissionId: String? = null,
    internal val inputFilesDigest: String? = null,
    internal val messageUid: String? = null,
    internal val replyTo: MessageReply? = null,
    internal val partialUserInput: Boolean = false,
    internal val sourceOwner: String? = null,
    internal val sourceHistory: String? = null,
) {
    /** 只取正文；旁白/思考/工具/错误/注记都不回传 */
    val plainText: String
        get() = parts.filterIsInstance<Part.Text>().joinToString("\n\n") { it.text }

    /** tool-only 消息没有正文：拼接定位用 callId 列表 */
    val toolCallIds: List<String>
        get() = parts.filterIsInstance<Part.Tool>().map { it.callId }.filter { it.isNotBlank() }
}

// ============================================================================
// 事件辅助数据
// ============================================================================

/** subagent.start / subagent.complete 的并集；start 时后半段为默认值 */
data class SubagentInfo(
    val subagentId: String,
    val childSessionId: String?,
    val goal: String,
    val taskIndex: Int,
    val taskCount: Int,
    val model: String?,
    val status: String,
    val preview: String,
    val delegationId: String = "",
    val parentId: String = "",
    val depth: Int = 0,
    val toolCount: Int = 0,
    val summary: String = "",
    val durationSeconds: Double = 0.0,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val reasoningTokens: Int = 0,
    val apiCalls: Int = 0,
    val costUsd: Double = 0.0,
    val filesRead: List<String> = emptyList(),
    val filesWritten: List<String> = emptyList(),
    val outputTail: String = "",
) {
    fun toPart(): Part.Subagent =
        Part.Subagent(
            subagentId = subagentId,
            childSessionId = childSessionId,
            goal = goal,
            taskIndex = taskIndex,
            taskCount = taskCount,
            model = model,
            status = status,
            summary = summary,
            preview = preview,
            durationSeconds = durationSeconds,
            filesRead = filesRead,
            filesWritten = filesWritten,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            costUsd = costUsd,
            outputTail = outputTail,
            reasoningTokens = reasoningTokens,
            apiCalls = apiCalls,
            toolCount = toolCount,
            delegationId = delegationId,
            sourceSubagentId = subagentId,
            parentSubagentId = parentId,
        )
}

data class ApprovalEditPreview(
    val path: String,
    val paths: List<String>,
    val oldText: String?,
    val newText: String,
    val isPatch: Boolean,
)

data class ClarifyQuestion(
    val qid: String,
    val question: String,
    val choices: List<String>,
    val multiSelect: Boolean,
)

data class ApprovalJobInfo(
    val index: Int,
    val name: String = "",
    val summary: String = "",
)

data class ApprovalBoundaryMounts(
    val scope: String,
    val source: String,
    val paths: List<String> = emptyList(),
    val hostAccess: Boolean? = null,
    val pathsTruncated: Boolean = false,
)

data class ApprovalBoundaryNetwork(
    val policy: String,
    val source: String,
)

data class ApprovalBoundary(
    val host: String,
    val availability: String,
    val mounts: ApprovalBoundaryMounts,
    val network: ApprovalBoundaryNetwork,
)

data class ApprovalRuleProposal(
    val kind: String,
    val scope: String,
    val patternKeys: List<String>,
)

data class ApprovalEffect(
    val action: String,
    val recipients: List<String> = emptyList(),
    val account: String? = null,
    val reversible: Boolean? = null,
    val unreadable: List<String> = emptyList(),
    val recipientsTruncated: Boolean = false,
    val unreadableTruncated: Boolean = false,
)

/** 审批请求（approval.request） */
data class ApprovalInfo(
    val requestId: String,
    val command: String,
    val description: String,
    val choices: List<String>,
    val edit: ApprovalEditPreview? = null,
    val editUnavailable: Boolean = false,
    val expiresAt: Long? = null,
    val allowPermanent: Boolean = false,
    val kind: String? = null,
    val path: String? = null,
    val access: String? = null,
    val host: String? = null,
    val risk: String? = null,
    val toolName: String? = null,
    val device: ToolDevice? = null,
    val runsOn: String? = null,
    val boundary: ApprovalBoundary? = null,
    val why: String? = null,
    val ruleProposal: ApprovalRuleProposal? = null,
    val effect: ApprovalEffect? = null,
    val jobs: List<ApprovalJobInfo> = emptyList(),
    val jobsUnavailable: Boolean = false,
) {
    fun toPart(resolved: String? = null): Part.Approval =
        Part.Approval(
            requestId = requestId,
            command = command,
            description = description,
            choices = choices,
            resolved = resolved,
            edit = edit,
            editUnavailable = editUnavailable,
            expiresAt = expiresAt,
            allowPermanent = allowPermanent,
            kind = kind,
            path = path,
            access = access,
            host = host,
            risk = risk,
            toolName = toolName,
            device = device,
            runsOn = runsOn,
            boundary = boundary,
            why = why,
            ruleProposal = ruleProposal,
            effect = effect,
            jobs = jobs,
            jobsUnavailable = jobsUnavailable,
        )
}

/** GET /api/sessions/{id}/messages 的单条消息 */
data class SessionMessage(
    val role: String,
    val content: String,
    val timestamp: String? = null,
    val displayKind: String? = null,
    /** role=tool 时的工具名：历史里还原成折叠的 ToolBlock，避免长会话只剩几条正文 */
    val toolName: String? = null,
    val toolCallId: String? = null,
    /** 服务端消息 id（实测接口每条都带数字 id）；拿不到时为 null */
    val serverId: Long? = null,
    val reasoning: String = "",
    val orderedParts: List<Part> = emptyList(),
    /** Visible text from a structured wire payload. Empty means it contained no searchable text blocks. */
    val structuredSearchText: String? = null,
    val delegationNotice: Part.DelegationNotice? = null,
    val truncated: Boolean = false,
    val attachmentNames: List<String> = emptyList(),
    val attachmentIds: List<String> = emptyList(),
    val hasHiddenOriginalAttachments: Boolean = false,
    val reactions: List<MessageReaction> = emptyList(),
    internal val photoPreview: SentPhotoPreview? = null,
    /** Explicit server verdict, or a result object whose metadata would be lost when rendering its text. */
    internal val toolFailed: Boolean? = null,
    internal val toolStatus: String? = null,
    internal val inputFilesDigest: String? = null,
    internal val toolDevice: ToolDevice? = null,
    internal val toolDevices: Map<String, ToolRoute> = emptyMap(),
    internal val writeCalls: Map<String, HistoryWriteProof> = emptyMap(),
    internal val writeProof: HistoryWriteProof? = null,
    internal val messageUid: String? = null,
    internal val replyTo: MessageReply? = null,
    internal val hiddenHandoffSession: String? = null,
    internal val sourceOwner: String? = null,
    internal val sourceHistory: String? = null,
) {
    /** 已有会话中的内部通知标记。 */
    val isInternalNotification: Boolean
        get() = displayKind == "internal_notification"
}

/** A profile can acquire a new owner. A live session can also change its physical transcript.
 * Only legacy rows of the original owner may lack both in-memory coordinates. */
private fun matchesSource(
    tag: String?,
    key: String?,
    history: String,
    owner: String,
) = tag.orEmpty() == owner && (key == history || key == null && owner.isEmpty())

internal fun Part.Tool.matchesArtifactSource(
    history: String,
    owner: String,
): Boolean = matchesSource(sourceOwner, sourceHistory, history, owner)

internal fun ChatMsg.matchesArtifactSource(
    history: String,
    owner: String,
): Boolean =
    matchesSource(sourceOwner, sourceHistory, history, owner) &&
        parts.all { it !is Part.Tool || it.matchesArtifactSource(history, owner) }

internal fun SessionMessage.matchesArtifactSource(
    history: String,
    owner: String,
): Boolean =
    matchesSource(sourceOwner, sourceHistory, history, owner) &&
        orderedParts.all { it !is Part.Tool || it.matchesArtifactSource(history, owner) }

private fun List<Part>.withToolSource(
    owner: String?,
    history: String?,
): List<Part> =
    if (none { it is Part.Tool }) {
        this
    } else {
        map {
            if (it is Part.Tool && it.sourceOwner == null && it.sourceHistory == null) {
                it.copy(sourceOwner = owner, sourceHistory = history)
            } else {
                it
            }
        }
    }

/** Called on accepted input and output of a captured live turn, never on a restored transcript. */
internal fun ChatMsg.withArtifactSource(
    owner: String,
    history: String,
): ChatMsg =
    if (sourceOwner != null || sourceHistory != null) {
        this
    } else {
        copy(sourceOwner = owner, sourceHistory = history, parts = parts.withToolSource(owner, history))
    }

/** Bind only freshly read rows. A prior owner or transcript survives cache reuse unchanged. */
internal fun SessionMessage.withSourceOwner(
    owner: String?,
    history: String? = null,
): SessionMessage =
    if (owner == null || sourceOwner != null || sourceHistory != null) {
        this
    } else {
        copy(sourceOwner = owner, sourceHistory = history, orderedParts = orderedParts.withToolSource(owner, history))
    }

internal fun List<SessionMessage>.verifiedTranscript(
    owner: String?,
    history: String,
): List<SessionMessage> = if (owner == null) this else map { it.withSourceOwner(owner, history) }

/** Dashboard 直接返回的会话元数据。 */
data class SessionInfo(
    val id: String,
    val title: String = "",
    val messageCount: Int = 0,
    /** 服务端 last_active，epoch 秒 */
    val lastActive: Double = 0.0,
    val endReason: String? = null,
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val source: String = "",
)

internal fun readSubagent(obj: JSONObject): SubagentInfo =
    SubagentInfo(
        subagentId = obj.clean("subagent_id"),
        childSessionId = obj.str("child_session_id").ifBlank { null },
        goal = obj.str("goal"),
        taskIndex = obj.optInt("task_index", 0),
        taskCount = obj.optInt("task_count", 0),
        model = obj.str("model").ifBlank { null },
        status = obj.clean("status"),
        preview = obj.str("preview"),
        delegationId = obj.clean("delegation_id"),
        parentId = obj.clean("parent_id"),
        depth = obj.optInt("depth", 0),
        toolCount = obj.optInt("tool_count", 0),
        summary = obj.str("summary"),
        durationSeconds = obj.optDouble("duration_seconds", 0.0),
        inputTokens = obj.optInt("input_tokens", 0),
        outputTokens = obj.optInt("output_tokens", 0),
        reasoningTokens = obj.optInt("reasoning_tokens", 0),
        apiCalls = obj.optInt("api_calls", 0),
        costUsd = obj.optDouble("cost_usd", 0.0),
        filesRead = obj.optJSONArray("files_read").toStringList(),
        filesWritten = obj.optJSONArray("files_written").toStringList(),
        outputTail = obj.str("output_tail"),
    )

/** 回放返回展开后的 params，实时通道也交付相同的字段。 */
internal data class NativeEvent(
    val type: String,
    val sessionId: String,
    val seq: Long,
    val epoch: String,
    val admissionId: String,
    val generation: Long?,
    val payload: JSONObject,
) {
    companion object {
        fun read(params: JSONObject): NativeEvent =
            NativeEvent(
                type = params.clean("type"),
                sessionId = params.clean("session_id"),
                seq = params.optLong("seq", -1L),
                epoch = params.clean("replay_epoch"),
                admissionId = params.clean("admission_id"),
                generation = params.optLong("execution_generation", -1L).takeIf { it >= 0L },
                payload = params.optJSONObject("payload") ?: JSONObject(),
            )
    }
}

internal fun JSONObject.nativeText(key: String): String = opt(key) as? String ?: ""

/** Hermes 原生工具的 result 可以是字符串或结构化 JSON。 */
internal fun JSONObject.nativeToolResult(): String =
    nativeText("result_text").ifBlank {
        when (val value = opt("result")) {
            is JSONObject, is JSONArray -> value.toString()
            is String -> value
            else -> ""
        }.ifBlank { nativeText("summary") }
    }

// ============================================================================
// JSON 取值小工具（org.json 对 JSONObject.NULL 会给出字符串 "null"）
// ============================================================================

internal fun JSONObject.str(key: String): String {
    if (!has(key) || isNull(key)) return ""
    val v = optString(key, "")
    return if (v == "null") "" else v
}

/** 工具名 / 状态这类字段，额外去掉首尾空白 */
internal fun JSONObject.clean(key: String): String = str(key).trim()

internal fun JSONArray?.toStringList(): List<String> {
    if (this == null) return emptyList()
    val out = ArrayList<String>(length())
    for (i in 0 until length()) {
        val v = opt(i)
        if (v != null && v != JSONObject.NULL) out.add(v.toString())
    }
    return out
}

internal const val MAX_MOA_REFERENCE_TEXT_CHARS = 8_000
internal const val MAX_MOA_REFERENCES = 16

internal fun MessageReaction.toReactionItem(): MessageReactionItem =
    MessageReactionItem(emoji = emoji, author = author, atEpochSec = atEpochSec)

internal fun MessageReactionItem.toMessageReaction(): MessageReaction =
    MessageReaction(emoji = emoji, author = author, atEpochSec = atEpochSec)

internal fun parseMessageReactions(arr: JSONArray?): List<MessageReactionItem> {
    if (arr == null) return emptyList()
    return buildList {
        for (index in 0 until arr.length()) {
            val row = arr.optJSONObject(index) ?: continue
            val emoji = (row.opt("emoji") as? String)?.trim()?.takeIf(::isValidMessageReactionEmoji) ?: continue
            val author = (row.opt("author") as? String)?.trim()?.takeIf { it == "user" || it == "agent" } ?: continue
            val at =
                when (val rawAt = row.opt("at")) {
                    is Long -> rawAt.takeIf { it > 0L }
                    is Int -> rawAt.toLong().takeIf { it > 0L }
                    is Double -> rawAt.takeIf { it.isFinite() && it > 0.0 }?.toLong()
                    else -> null
                }
            add(MessageReactionItem(emoji = emoji, author = author, atEpochSec = at))
        }
    }
}

internal fun sanitizeMoaPayload(
    type: String,
    rawPayload: JSONObject,
): JSONObject {
    fun boundedText(
        key: String,
        maxChars: Int,
    ): String? {
        val raw = (rawPayload.opt(key) as? String) ?: return null
        val cleaned = sanitizeFreeTextHostPaths(raw)
        return if (cleaned.length > maxChars) cleaned.take(maxChars) else cleaned
    }

    return JSONObject().apply {
        when (type) {
            "moa.phase" -> {
                boundedText("phase", 64)?.takeIf { it.isNotEmpty() }?.let { put("phase", it) }
                boundedText("label", 160)?.takeIf { it.isNotEmpty() }?.let { put("label", it) }
                boundedText("aggregator", 160)?.takeIf { it.isNotEmpty() }?.let { put("aggregator", it) }
                rawPayload.nativeInteger("refs_done")?.takeIf { it >= 0L }?.let { put("refs_done", it) }
                rawPayload.nativeInteger("refs_total")?.takeIf { it >= 0L }?.let { put("refs_total", it) }
                rawPayload.nativeInteger("count")?.takeIf { it >= 0L }?.let { put("count", it) }
            }
            "moa.progress" -> {
                boundedText("phase", 64)?.takeIf { it.isNotEmpty() }?.let { put("phase", it) }
                boundedText("label", 160)?.takeIf { it.isNotEmpty() }?.let { put("label", it) }
                boundedText("aggregator", 160)?.takeIf { it.isNotEmpty() }?.let { put("aggregator", it) }
                rawPayload.nativeInteger("refs_done")?.takeIf { it >= 0L }?.let { put("refs_done", it) }
                rawPayload.nativeInteger("refs_total")?.takeIf { it >= 0L }?.let { put("refs_total", it) }
                rawPayload.nativeInteger("index")?.takeIf { it >= 0L }?.let { put("index", it) }
                rawPayload.nativeInteger("count")?.takeIf { it >= 0L }?.let { put("count", it) }
            }
            "moa.reference" -> {
                rawPayload.nativeInteger("index")?.takeIf { it >= 0L }?.let { put("index", it) }
                rawPayload.nativeInteger("count")?.takeIf { it >= 0L }?.let { put("count", it) }
                rawPayload.nativeInteger("refs_done")?.takeIf { it >= 0L }?.let { put("refs_done", it) }
                rawPayload.nativeInteger("refs_total")?.takeIf { it >= 0L }?.let { put("refs_total", it) }
                boundedText("label", 160)?.takeIf { it.isNotEmpty() }?.let { put("label", it) }
                boundedText("text", MAX_MOA_REFERENCE_TEXT_CHARS)?.let { put("text", it) }
            }
            "moa.aggregating" -> {
                boundedText("aggregator", 160)?.takeIf { it.isNotEmpty() }?.let { put("aggregator", it) }
                boundedText("label", 160)?.takeIf { it.isNotEmpty() }?.let { put("label", it) }
                rawPayload.nativeInteger("refs_done")?.takeIf { it >= 0L }?.let { put("refs_done", it) }
                rawPayload.nativeInteger("refs_total")?.takeIf { it >= 0L }?.let { put("refs_total", it) }
                rawPayload.nativeInteger("count")?.takeIf { it >= 0L }?.let { put("count", it) }
            }
        }
    }
}

internal fun reduceMoaTurnProgress(
    current: MoaTurnProgress,
    eventType: String,
    payload: JSONObject,
): MoaTurnProgress {
    val safe = sanitizeMoaPayload(eventType, payload)
    return when (eventType) {
        "moa.phase" -> {
            val phase = safe.clean("phase").ifBlank { current.phase }
            val aggregator = safe.clean("aggregator").ifBlank { current.aggregator }
            val refsDone = safe.nativeInteger("refs_done")?.toInt() ?: current.refsDone
            val refsTotal = safe.nativeInteger("refs_total")?.toInt() ?: safe.nativeInteger("count")?.toInt() ?: current.refsTotal
            current.copy(
                active = true,
                phase = phase,
                aggregator = aggregator,
                refsDone = refsDone.coerceAtLeast(0),
                refsTotal = refsTotal.coerceAtLeast(0),
            )
        }
        "moa.progress" -> {
            val phase = safe.clean("phase").ifBlank { current.phase.ifBlank { "references" } }
            val aggregator = safe.clean("aggregator").ifBlank { current.aggregator }
            val refsDone = safe.nativeInteger("refs_done")?.toInt() ?: current.refsDone
            val refsTotal = safe.nativeInteger("refs_total")?.toInt() ?: safe.nativeInteger("count")?.toInt() ?: current.refsTotal
            current.copy(
                active = true,
                phase = phase,
                aggregator = aggregator,
                refsDone = refsDone.coerceAtLeast(0),
                refsTotal = refsTotal.coerceAtLeast(0),
            )
        }
        "moa.reference" -> {
            val index = safe.nativeInteger("index")?.toInt() ?: current.references.size
            val label = safe.clean("label").ifBlank { "参考模型 ${index + 1}" }
            val text = safe.nativeText("text")
            val nextRefs =
                (current.references.filterNot { it.index == index } + MoaReferenceOutput(index = index, label = label, text = text))
                    .sortedBy { it.index }
                    .take(MAX_MOA_REFERENCES)
            val refsDone = safe.nativeInteger("refs_done")?.toInt() ?: maxOf(current.refsDone, nextRefs.size)
            val refsTotal =
                safe.nativeInteger("refs_total")?.toInt()
                    ?: safe.nativeInteger("count")?.toInt()
                    ?: maxOf(current.refsTotal, nextRefs.size)
            current.copy(
                active = true,
                phase = current.phase.ifBlank { "references" },
                refsDone = refsDone.coerceAtLeast(0),
                refsTotal = refsTotal.coerceAtLeast(0),
                references = nextRefs,
            )
        }
        "moa.aggregating" -> {
            val aggregator = safe.clean("aggregator").ifBlank { safe.clean("label").ifBlank { current.aggregator } }
            val refsTotal = safe.nativeInteger("refs_total")?.toInt() ?: safe.nativeInteger("count")?.toInt() ?: current.refsTotal
            val refsDone = safe.nativeInteger("refs_done")?.toInt() ?: maxOf(current.refsDone, refsTotal)
            current.copy(
                active = true,
                phase = "aggregator",
                aggregator = aggregator,
                refsDone = refsDone.coerceAtLeast(0),
                refsTotal = refsTotal.coerceAtLeast(0),
            )
        }
        else -> current
    }
}

internal fun sanitizeMessageReactionPayload(rawPayload: JSONObject): JSONObject? {
    val rowId = rawPayload.nativeInteger("row_id")?.takeIf { it > 0L } ?: return null
    val reactions = parseMessageReactions(rawPayload.optJSONArray("reactions"))
    val role = (rawPayload.opt("role") as? String)?.trim()?.takeIf { it in setOf("user", "assistant", "tool") }
    return JSONObject().apply {
        put("row_id", rowId)
        put(
            "reactions",
            JSONArray(
                reactions.map { item ->
                    JSONObject()
                        .put("emoji", item.emoji)
                        .put("author", item.author)
                        .apply { item.atEpochSec?.let { put("at", it) } }
                },
            ),
        )
        if (role != null) put("role", role)
    }
}
