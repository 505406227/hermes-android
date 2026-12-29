package app.hermes.android

import androidx.compose.runtime.Immutable

@Immutable
internal data class SubagentTailSnapshot(
    val subagentId: String,
    val available: Boolean,
    val text: String,
    val truncated: Boolean = false,
)

@Immutable
internal data class KanbanBoardSummary(
    val slug: String,
    val name: String,
    val taskCount: Int = 0,
    val isCurrent: Boolean = false,
)

@Immutable
internal data class KanbanTaskCard(
    val id: String,
    val title: String,
    val status: String,
    val priority: Int = 0,
    val assignee: String? = null,
    val summaryPreview: String = "",
    val commentCount: Int = 0,
    val activeRunId: String? = null,
    val currentRunStartedAt: Long? = null,
    val blockReason: String? = null,
    val modelOverride: String? = null,
    val providerOverride: String? = null,
    val reasoningEffort: String? = null,
)

@Immutable
internal data class KanbanCommentItem(
    val id: String,
    val author: String,
    val body: String,
    val createdAt: Long = 0L,
)

@Immutable
internal data class KanbanTaskRunSummary(
    val runId: String,
    val profile: String? = null,
    val endedAt: Long? = null,
    val outcome: String? = null,
)

@Immutable
internal data class KanbanTaskDetail(
    val card: KanbanTaskCard,
    val body: String = "",
    val fullSummary: String = "",
    val comments: List<KanbanCommentItem> = emptyList(),
    val runs: List<KanbanTaskRunSummary> = emptyList(),
    val runLogTail: String = "",
    val runLogTruncated: Boolean = false,
    val detailLoaded: Boolean = false,
)

@Immutable
internal data class KanbanTaskWriteDraft(
    val title: String,
    val body: String = "",
    val status: String? = null,
    val assignee: String? = null,
    val priority: Int = 0,
    val modelOverride: String? = null,
    val providerOverride: String? = null,
    val reasoningEffort: String? = null,
    val idempotencyKey: String? = null,
)

@Immutable
internal data class KanbanPendingCreate(
    val boardSlug: String,
    val draft: KanbanTaskWriteDraft,
    val idempotencyKey: String,
    val unknownMessage: String,
    val createdAtRefreshSeq: Int = 0,
    val verifiedAfterUnknown: Boolean = false,
)

@Immutable
internal data class KanbanReassignReceipt(
    val taskId: String,
    val assignee: String?,
    val card: KanbanTaskCard? = null,
)

@Immutable
internal data class KanbanBoardSnapshot(
    val available: Boolean = false,
    val boards: List<KanbanBoardSummary> = emptyList(),
    val activeBoardSlug: String = "",
    val columns: List<String> = emptyList(),
    val tasksByColumn: Map<String, List<KanbanTaskCard>> = emptyMap(),
    val columnTotals: Map<String, Int> = emptyMap(),
    val pendingCreates: List<KanbanPendingCreate> = emptyList(),
    val savedCreateDraft: KanbanTaskWriteDraft? = null,
    val boardReadSeq: Int = 0,
    val loading: Boolean = false,
    val error: String? = null,
)

@Immutable
internal data class SubagentBottomRoundEntry(
    val subagentId: String,
    val childSessionId: String? = null,
    val goal: String,
    val status: String,
    val toolCount: Int = 0,
    val model: String? = null,
    val delegationId: String = "",
    val taskIndex: Int = 0,
)

@Immutable
internal data class SubagentBottomRoundState(
    val visible: Boolean = false,
    val activeCount: Int = 0,
    val totalCount: Int = 0,
    val entries: List<SubagentBottomRoundEntry> = emptyList(),
)

@Immutable
internal data class ForeignSessionItem(
    val id: String,
    val source: String,
    val label: String,
    val title: String,
    val mtimeEpochSec: Long,
    val modifiedAt: Double = mtimeEpochSec.toDouble(),
    val turnCount: Int = 0,
    val excerpt: String = "",
    val alreadyImported: Boolean = false,
)

@Immutable
internal data class ForeignSessionPreviewData(
    val id: String,
    val total: Int,
    val truncated: Boolean,
    val alreadyImported: Boolean,
    val messages: List<Pair<String, String>>,
    val existingSessionId: String? = null,
)
