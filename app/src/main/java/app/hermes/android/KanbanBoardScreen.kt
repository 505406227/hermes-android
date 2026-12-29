package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesEmptyStateArt
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.hermesChevron
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal val KANBAN_ALLOWED_CREATE_FIELDS: Set<String> =
    setOf(
        "title",
        "body",
        "assignee",
        "priority",
        "triage",
        "model_override",
        "provider_override",
        "reasoning_effort",
        "idempotency_key",
    )

internal val KANBAN_ALLOWED_PATCH_FIELDS: Set<String> =
    setOf(
        "status",
        "assignee",
        "priority",
        "title",
        "body",
        "block_reason",
        "summary",
        "model_override",
        "provider_override",
        "clear_model_override",
        "reasoning_effort",
        "clear_reasoning_effort",
    )

private val kanbanDefaultColumns = listOf("backlog", "in_progress", "review", "done")

internal fun resolveVisibleKanbanColumns(snapshot: KanbanBoardSnapshot): List<String> =
    if (snapshot.columns.isNotEmpty()) {
        snapshot.columns.distinct()
    } else if (snapshot.tasksByColumn.isNotEmpty()) {
        snapshot.tasksByColumn.keys.toList()
    } else {
        kanbanDefaultColumns
    }

internal fun kanbanColumnDisplayLabel(column: String): String =
    when (column.trim().lowercase()) {
        "backlog", "todo", "pending", "queued", "triage" -> "待处理"
        "in_progress", "doing", "running", "active" -> "进行中"
        "review", "in_review", "qa", "verify" -> "待验收"
        "done", "completed", "closed" -> "已完成"
        "blocked" -> "已阻塞"
        else -> column.trim().ifEmpty { "未分类" }
    }

internal fun nextKanbanColumn(
    columns: List<String>,
    currentStatus: String,
): String? {
    val idx = columns.indexOfFirst { it.equals(currentStatus, ignoreCase = true) }
    if (idx < 0 || idx >= columns.lastIndex) return null
    return columns[idx + 1]
}

internal fun kanbanPriorityLabel(priority: Int): String =
    when {
        priority >= 3 -> "紧急"
        priority == 2 -> "高"
        priority == 1 -> "中"
        else -> "普通"
    }

internal fun kanbanPriorityTone(priority: Int): HermesBadgeTone =
    when {
        priority >= 3 -> HermesBadgeTone.Danger
        priority == 2 -> HermesBadgeTone.Warning
        priority == 1 -> HermesBadgeTone.Primary
        else -> HermesBadgeTone.Neutral
    }

internal fun sanitizeKanbanText(raw: String): String = sanitizeMaintenanceDisplayText(raw)

internal fun validateKanbanTaskDraft(
    draft: KanbanTaskWriteDraft,
    authorizedProfiles: Set<String> = emptySet(),
): String? {
    val cleanTitle = draft.title.trim()
    if (cleanTitle.isEmpty() || cleanTitle.codePointCount(0, cleanTitle.length) > 200) {
        return "任务标题须为 1 至 200 字"
    }
    if (draft.body.codePointCount(0, draft.body.length) > 20_000) {
        return "任务说明最多 20000 字"
    }
    if (draft.priority !in 0..10) {
        return "优先级超出有效范围"
    }
    val assignee = draft.assignee?.trim()?.takeIf(String::isNotEmpty)
    if (assignee != null) {
        if (!nativeProfileName.matches(assignee)) {
            return "指派 Bot 名称格式无效"
        }
        if (authorizedProfiles.isNotEmpty() && assignee !in authorizedProfiles) {
            return "所选 Bot 不在当前账号已授权列表中"
        }
    }
    val effort = draft.reasoningEffort?.trim()?.takeIf(String::isNotEmpty)
    if (effort != null && effort !in allowedReasoningEfforts) {
        return "不支持的推理档位"
    }
    val model = draft.modelOverride?.trim()?.takeIf(String::isNotEmpty)
    if (model != null && (model.any(Char::isISOControl) || model.length > 160)) {
        return "模型名称格式无效"
    }
    val provider = draft.providerOverride?.trim()?.takeIf(String::isNotEmpty)
    if (provider != null && (provider.any(Char::isISOControl) || '/' in provider || '\\' in provider)) {
        return "服务商名称格式无效"
    }
    return null
}

internal fun resolveKanbanMoveConflictMessage(
    httpCode: Int,
    blockReason: String?,
    fallback: String? = null,
): String {
    val cleanFallback = sanitizeKanbanText(fallback.orEmpty())
    val cleanReason = sanitizeKanbanText(blockReason.orEmpty())
    val conflictReason = cleanFallback.ifBlank { cleanReason }
    return when {
        httpCode == 409 && conflictReason.isNotBlank() -> conflictReason
        httpCode == 409 -> "看板状态冲突，暂不可移入目标列，请刷新核对"
        cleanReason.isNotBlank() -> cleanReason
        cleanFallback.isNotBlank() -> cleanFallback
        else -> "状态流转失败，请刷新重试"
    }
}

internal enum class KanbanReassignAction {
    DIRECT_NO_RECLAIM,
    CONFIRM_STOP_AND_RECLAIM,
    BLOCKED_RUNNING_NO_RECLAIM,
}

internal fun resolveKanbanReassignAction(
    hasActiveRun: Boolean,
    supportsReclaimReassign: Boolean,
): KanbanReassignAction =
    when {
        !hasActiveRun -> KanbanReassignAction.DIRECT_NO_RECLAIM
        supportsReclaimReassign -> KanbanReassignAction.CONFIRM_STOP_AND_RECLAIM
        else -> KanbanReassignAction.BLOCKED_RUNNING_NO_RECLAIM
    }

internal data class KanbanReassignConfirmTarget(
    val boardSlug: String,
    val taskId: String,
    val expectedRunId: String,
    val targetProfile: String,
    val expectedCurrentProfile: String? = null,
)

internal data class KanbanTerminateTarget(
    val boardSlug: String,
    val taskId: String,
    val runId: String,
)

internal fun canTerminateKanbanRun(
    boardSlug: String,
    taskId: String,
    runId: String?,
): Boolean = boardSlug.isNotBlank() && taskId.isNotBlank() && !runId.isNullOrBlank()

internal fun shouldApplyKanbanDetailUpdate(
    activeTaskId: String?,
    requestTaskId: String,
    currentSeq: Int,
    requestSeq: Int,
): Boolean = activeTaskId == requestTaskId && currentSeq == requestSeq

internal fun buildSafeKanbanQuote(detail: KanbanTaskDetail): String {
    val title = sanitizeKanbanText(detail.card.title)
    val summary = sanitizeKanbanText(detail.fullSummary.ifBlank { detail.body })
    return buildString {
        append("关于看板任务「$title」（${kanbanColumnDisplayLabel(detail.card.status)}）：\n")
        if (summary.isNotBlank()) {
            append(summary.take(400))
            append("\n")
        }
        append("请帮我分析下一步推进方案。")
    }
}

internal data class KanbanPendingComment(
    val boardSlug: String,
    val taskId: String,
    val body: String,
    val unknownMessage: String,
    val createdAtReadSeq: Int = 0,
    val verifiedAfterUnknown: Boolean = false,
    val foundInDetail: Boolean = false,
)

internal data class KanbanPendingCommentState(
    val pendingByTask: Map<Pair<String, String>, KanbanPendingComment> = emptyMap(),
    val draftByTask: Map<Pair<String, String>, String> = emptyMap(),
    val nextReadStartSeqByTask: Map<Pair<String, String>, Int> = emptyMap(),
) {
    fun pendingFor(
        boardSlug: String,
        taskId: String,
    ): KanbanPendingComment? = pendingByTask[boardSlug to taskId]

    fun draftFor(
        boardSlug: String,
        taskId: String,
    ): String = draftByTask[boardSlug to taskId].orEmpty()

    fun updateDraft(
        boardSlug: String,
        taskId: String,
        draft: String,
    ): KanbanPendingCommentState {
        val key = boardSlug to taskId
        val nextDrafts = if (draft.isEmpty()) draftByTask - key else draftByTask + (key to draft)
        return copy(draftByTask = nextDrafts)
    }

    fun recordUnknown(
        boardSlug: String,
        taskId: String,
        body: String,
        unknownMessage: String,
    ): KanbanPendingCommentState {
        val key = boardSlug to taskId
        val startedWatermark = nextReadStartSeqByTask[key] ?: 0
        val record =
            KanbanPendingComment(
                boardSlug = boardSlug,
                taskId = taskId,
                body = body.trim(),
                unknownMessage = unknownMessage,
                createdAtReadSeq = startedWatermark,
                verifiedAfterUnknown = false,
                foundInDetail = false,
            )
        return copy(
            pendingByTask = pendingByTask + (key to record),
            draftByTask = draftByTask + (key to body),
        )
    }

    fun startDetailRead(
        boardSlug: String,
        taskId: String,
    ): Pair<KanbanPendingCommentState, Int> {
        val key = boardSlug to taskId
        val startedSeq = (nextReadStartSeqByTask[key] ?: 0) + 1
        return copy(nextReadStartSeqByTask = nextReadStartSeqByTask + (key to startedSeq)) to startedSeq
    }

    fun markDetailReadSucceeded(
        boardSlug: String,
        taskId: String,
        startedAtSeq: Int,
        comments: List<KanbanCommentItem>,
    ): KanbanPendingCommentState {
        val key = boardSlug to taskId
        val pending = pendingByTask[key] ?: return this
        if (startedAtSeq <= pending.createdAtReadSeq) return this
        val found = comments.any { it.body.trim() == pending.body.trim() }
        val updatedMessage =
            if (found) {
                "刷新核对：当前任务评论中已存在相同内容，请勿重复发送；确认后可点击「已核对」。"
            } else {
                "刷新核对：当前任务评论中暂未找到该内容，确认无误后可点击「已核对」再手动重试。"
            }
        val updated =
            pending.copy(
                verifiedAfterUnknown = true,
                foundInDetail = found,
                unknownMessage = updatedMessage,
            )
        return copy(pendingByTask = pendingByTask + (key to updated))
    }

    fun dismissPending(
        boardSlug: String,
        taskId: String,
    ): KanbanPendingCommentState = copy(pendingByTask = pendingByTask - (boardSlug to taskId))

    fun onCommentConfirmed(
        boardSlug: String,
        taskId: String,
        submittedBody: String,
    ): KanbanPendingCommentState {
        val key = boardSlug to taskId
        val pending = pendingByTask[key]
        val nextPending =
            if (pending != null && pending.body.trim() == submittedBody.trim()) {
                pendingByTask - key
            } else {
                pendingByTask
            }
        val nextDrafts =
            if (draftByTask[key]?.trim() == submittedBody.trim()) {
                draftByTask - key
            } else {
                draftByTask
            }
        return copy(pendingByTask = nextPending, draftByTask = nextDrafts)
    }
}

internal fun shouldBlockKanbanCommentResend(
    pending: KanbanPendingComment?,
    draftText: String,
): Boolean {
    if (pending == null || draftText.isBlank()) return false
    if (draftText.trim() != pending.body.trim()) return false
    return !pending.verifiedAfterUnknown || pending.foundInDetail
}

internal data class KanbanPendingCreateState(
    val pendingByBoard: Map<String, List<KanbanPendingCreate>> = emptyMap(),
    val draftByBoard: Map<String, KanbanTaskWriteDraft> = emptyMap(),
    val refreshSeqByBoard: Map<String, Int> = emptyMap(),
    val nextReadStartSeqByBoard: Map<String, Int> = emptyMap(),
    val inFlightReadStartSeqByBoard: Map<String, Int> = emptyMap(),
    val refreshingBoards: Set<String> = emptySet(),
    val retiredKeysByBoard: Map<String, Set<String>> = emptyMap(),
) {
    fun pendingFor(boardSlug: String): List<KanbanPendingCreate> = pendingByBoard[boardSlug].orEmpty()

    fun refreshSeqFor(boardSlug: String): Int = refreshSeqByBoard[boardSlug] ?: 0

    fun inFlightReadStartSeqFor(boardSlug: String): Int = inFlightReadStartSeqByBoard[boardSlug] ?: 0

    fun retiredKeysFor(boardSlug: String): Set<String> = retiredKeysByBoard[boardSlug].orEmpty()

    fun recordUnknown(
        boardSlug: String,
        draft: KanbanTaskWriteDraft,
        idempotencyKey: String,
        unknownMessage: String,
    ): KanbanPendingCreateState {
        val existing = pendingByBoard[boardSlug].orEmpty()
        // Stamp with the latest read-start seq already issued so any read in flight before this write cannot verify it.
        val startedSeqWatermark = nextReadStartSeqByBoard[boardSlug] ?: 0
        val record =
            KanbanPendingCreate(
                boardSlug = boardSlug,
                draft = draft.copy(idempotencyKey = idempotencyKey),
                idempotencyKey = idempotencyKey,
                unknownMessage = unknownMessage,
                createdAtRefreshSeq = startedSeqWatermark,
                verifiedAfterUnknown = false,
            )
        val nextList =
            if (existing.any { it.idempotencyKey == idempotencyKey }) {
                existing.map { if (it.idempotencyKey == idempotencyKey) record else it }
            } else {
                existing + record
            }
        val nextRetired = retiredKeysByBoard[boardSlug].orEmpty() + idempotencyKey
        val existingDraft = draftByBoard[boardSlug]
        // Never overwrite an ordinary unsent draft B when retrying pending A hits unknown outcome again.
        val nextDrafts =
            if (existingDraft == null || existingDraft.matchesContent(draft)) {
                draftByBoard + (boardSlug to draft.copy(idempotencyKey = idempotencyKey))
            } else {
                draftByBoard
            }
        return copy(
            pendingByBoard = pendingByBoard + (boardSlug to nextList),
            draftByBoard = nextDrafts,
            retiredKeysByBoard = retiredKeysByBoard + (boardSlug to nextRetired),
        )
    }

    fun startRead(boardSlug: String): Pair<KanbanPendingCreateState, Int> {
        val startedSeq = (nextReadStartSeqByBoard[boardSlug] ?: 0) + 1
        val nextState =
            copy(
                nextReadStartSeqByBoard = nextReadStartSeqByBoard + (boardSlug to startedSeq),
                inFlightReadStartSeqByBoard = inFlightReadStartSeqByBoard + (boardSlug to startedSeq),
                refreshingBoards = refreshingBoards + boardSlug,
            )
        return nextState to startedSeq
    }

    fun markRefreshStarted(boardSlug: String): KanbanPendingCreateState = startRead(boardSlug).first

    fun markRefreshSucceeded(
        boardSlug: String,
        startedAtSeq: Int = inFlightReadStartSeqByBoard[boardSlug] ?: 0,
    ): KanbanPendingCreateState {
        val nextSeq = maxOf(refreshSeqByBoard[boardSlug] ?: 0, startedAtSeq)
        val nextList =
            pendingByBoard[boardSlug].orEmpty().map { entry ->
                if (startedAtSeq > entry.createdAtRefreshSeq) {
                    entry.copy(verifiedAfterUnknown = true)
                } else {
                    entry
                }
            }
        val clearRefreshing = inFlightReadStartSeqByBoard[boardSlug] == null || inFlightReadStartSeqByBoard[boardSlug] == startedAtSeq
        return copy(
            pendingByBoard = if (nextList.isEmpty()) pendingByBoard - boardSlug else pendingByBoard + (boardSlug to nextList),
            refreshSeqByBoard = refreshSeqByBoard + (boardSlug to nextSeq),
            inFlightReadStartSeqByBoard =
                if (clearRefreshing) inFlightReadStartSeqByBoard - boardSlug else inFlightReadStartSeqByBoard,
            refreshingBoards = if (clearRefreshing) refreshingBoards - boardSlug else refreshingBoards,
        )
    }

    fun markRefreshFailed(
        boardSlug: String,
        startedAtSeq: Int = inFlightReadStartSeqByBoard[boardSlug] ?: 0,
    ): KanbanPendingCreateState {
        val clearRefreshing = inFlightReadStartSeqByBoard[boardSlug] == null || inFlightReadStartSeqByBoard[boardSlug] == startedAtSeq
        return copy(
            inFlightReadStartSeqByBoard =
                if (clearRefreshing) inFlightReadStartSeqByBoard - boardSlug else inFlightReadStartSeqByBoard,
            refreshingBoards = if (clearRefreshing) refreshingBoards - boardSlug else refreshingBoards,
        )
    }

    fun dismissPending(
        boardSlug: String,
        idempotencyKey: String,
    ): KanbanPendingCreateState {
        val remaining = pendingByBoard[boardSlug].orEmpty().filterNot { it.idempotencyKey == idempotencyKey }
        val nextPending = if (remaining.isEmpty()) pendingByBoard - boardSlug else pendingByBoard + (boardSlug to remaining)
        val nextRetired = retiredKeysByBoard[boardSlug].orEmpty() + idempotencyKey
        return copy(
            pendingByBoard = nextPending,
            retiredKeysByBoard = retiredKeysByBoard + (boardSlug to nextRetired),
        )
    }

    fun onSaveSuccess(
        boardSlug: String,
        submittedDraft: KanbanTaskWriteDraft,
        submittedKey: String,
    ): KanbanPendingCreateState {
        val remaining =
            pendingByBoard[boardSlug].orEmpty().filterNot {
                it.idempotencyKey == submittedKey && submittedDraft.matchesContent(it.draft)
            }
        val nextPending = if (remaining.isEmpty()) pendingByBoard - boardSlug else pendingByBoard + (boardSlug to remaining)
        val currentDraft = draftByBoard[boardSlug]
        val nextDrafts =
            if (currentDraft != null && currentDraft.matchesContent(submittedDraft)) {
                draftByBoard - boardSlug
            } else {
                draftByBoard
            }
        return copy(pendingByBoard = nextPending, draftByBoard = nextDrafts)
    }

    fun updateDraft(
        boardSlug: String,
        draft: KanbanTaskWriteDraft,
    ): KanbanPendingCreateState = copy(draftByBoard = draftByBoard + (boardSlug to draft))
}

internal data class KanbanRefreshReconcileState(
    val pendingState: KanbanPendingCreateState,
    val lastLoadingByBoard: Map<String, Boolean>,
    val lastReadSeqByBoard: Map<String, Int>,
    val lastActiveBoardSlug: String?,
)

internal fun reconcileKanbanBoardRefreshState(
    state: KanbanPendingCreateState,
    lastLoadingByBoard: Map<String, Boolean>,
    lastReadSeqByBoard: Map<String, Int>,
    lastActiveBoardSlug: String?,
    available: Boolean,
    boards: List<KanbanBoardSummary>,
    activeBoardSlug: String,
    loading: Boolean,
    error: String?,
    boardReadSeq: Int,
): KanbanRefreshReconcileState {
    if (!available && boards.isEmpty() && activeBoardSlug.isEmpty() && !loading) {
        return KanbanRefreshReconcileState(
            pendingState = KanbanPendingCreateState(),
            lastLoadingByBoard = emptyMap(),
            lastReadSeqByBoard = emptyMap(),
            lastActiveBoardSlug = "",
        )
    }
    var nextState = state
    var nextLoading = lastLoadingByBoard
    var nextReadSeq = lastReadSeqByBoard
    val switchedBoard = lastActiveBoardSlug != null && lastActiveBoardSlug != activeBoardSlug

    // Clear the board we navigated away from so switching mid-refresh cannot deadlock refreshingBoards.
    if (switchedBoard && lastActiveBoardSlug.isNotBlank()) {
        val prevInFlight = nextState.inFlightReadStartSeqFor(lastActiveBoardSlug)
        if (lastActiveBoardSlug in nextState.refreshingBoards || prevInFlight > 0) {
            nextState = nextState.markRefreshFailed(lastActiveBoardSlug, startedAtSeq = prevInFlight)
        }
        nextLoading = nextLoading - lastActiveBoardSlug
    }

    if (activeBoardSlug.isNotBlank()) {
        val wasLoading = lastLoadingByBoard[activeBoardSlug] == true
        val prevReadSeq = lastReadSeqByBoard[activeBoardSlug] ?: 0
        val loadFinished = wasLoading && !loading
        val readSeqAdvanced = boardReadSeq > prevReadSeq
        val startedAt = nextState.inFlightReadStartSeqFor(activeBoardSlug)
        if (readSeqAdvanced) {
            if (startedAt > 0 || activeBoardSlug in nextState.refreshingBoards) {
                nextState = nextState.markRefreshSucceeded(activeBoardSlug, startedAtSeq = startedAt)
            }
        } else if (loadFinished && error == null) {
            if (startedAt > 0 || activeBoardSlug in nextState.refreshingBoards) {
                nextState = nextState.markRefreshSucceeded(activeBoardSlug, startedAtSeq = startedAt)
            }
        } else if (loadFinished && error != null) {
            if (startedAt > 0 || activeBoardSlug in nextState.refreshingBoards) {
                nextState = nextState.markRefreshFailed(activeBoardSlug, startedAtSeq = startedAt)
            }
        } else if (switchedBoard && !loading && (activeBoardSlug in nextState.refreshingBoards || startedAt > 0)) {
            nextState = nextState.markRefreshFailed(activeBoardSlug, startedAtSeq = startedAt)
        }
        nextLoading = nextLoading + (activeBoardSlug to loading)
        nextReadSeq = nextReadSeq + (activeBoardSlug to maxOf(prevReadSeq, boardReadSeq))
    }

    if (!loading) {
        val validSlugs = boards.mapTo(HashSet()) { it.slug }
        val orphans =
            (nextState.refreshingBoards + nextState.inFlightReadStartSeqByBoard.keys).filter { slug ->
                when {
                    boards.isEmpty() && activeBoardSlug.isEmpty() -> true
                    boards.isNotEmpty() -> slug !in validSlugs
                    else -> slug != activeBoardSlug
                }
            }
        orphans.forEach { orphan ->
            nextState = nextState.markRefreshFailed(orphan, startedAtSeq = nextState.inFlightReadStartSeqFor(orphan))
            nextLoading = nextLoading - orphan
        }
    }

    return KanbanRefreshReconcileState(
        pendingState = nextState,
        lastLoadingByBoard = nextLoading,
        lastReadSeqByBoard = nextReadSeq,
        lastActiveBoardSlug = activeBoardSlug,
    )
}

internal fun resolveNextKanbanDraftKey(
    currentKey: String,
    currentDraft: KanbanTaskWriteDraft,
    pendingCreates: List<KanbanPendingCreate>,
    retiredKeys: Set<String>,
    mintKey: () -> String = Api::newIdempotencyKey,
): String {
    val matchingPending = pendingCreates.firstOrNull { currentDraft.matchesContent(it.draft) }
    if (matchingPending != null) return matchingPending.idempotencyKey
    val occupied = retiredKeys + pendingCreates.map { it.idempotencyKey }
    if (currentKey.isNotBlank() && currentKey !in occupied) return currentKey
    var candidate = mintKey()
    while (candidate in occupied) {
        candidate = mintKey()
    }
    return candidate
}

private fun KanbanTaskWriteDraft.matchesContent(other: KanbanTaskWriteDraft): Boolean =
    title.trim() == other.title.trim() &&
        body == other.body &&
        status == other.status &&
        assignee == other.assignee &&
        priority == other.priority &&
        modelOverride?.trim().orEmpty() == other.modelOverride?.trim().orEmpty() &&
        providerOverride?.trim().orEmpty() == other.providerOverride?.trim().orEmpty() &&
        reasoningEffort?.trim().orEmpty() == other.reasoningEffort?.trim().orEmpty()

internal fun resolveKanbanCreateSubmissionKey(
    pendingCreate: KanbanPendingCreate?,
    currentDraft: KanbanTaskWriteDraft,
    draftKey: String,
): String = resolveNextKanbanDraftKey(draftKey, currentDraft, listOfNotNull(pendingCreate), emptySet())

internal fun shouldClearPendingCreateOnSaveSuccess(
    pendingCreate: KanbanPendingCreate?,
    submittedDraft: KanbanTaskWriteDraft,
): Boolean = pendingCreate != null && submittedDraft.matchesContent(pendingCreate.draft)

internal fun kanbanPendingCreateBannerText(pendingCreate: KanbanPendingCreate): String =
    "「${sanitizeKanbanText(pendingCreate.draft.title)}」创建结果尚未确认，可能已在服务端创建。请先核对创建结果，系统不会自动重发。"

internal fun mergeBoardPendingCreates(
    localPending: List<KanbanPendingCreate>,
    snapshotPending: List<KanbanPendingCreate>,
    dismissedKeys: Set<String>,
): List<KanbanPendingCreate> {
    val merged = LinkedHashMap<String, KanbanPendingCreate>()
    // Authoritative controller snapshot entries take precedence so a stale local flag cannot override read-start gating.
    localPending.forEach { entry ->
        if (entry.idempotencyKey !in dismissedKeys) {
            merged[entry.idempotencyKey] = entry
        }
    }
    snapshotPending.forEach { entry ->
        if (entry.idempotencyKey !in dismissedKeys) {
            merged[entry.idempotencyKey] = entry
        }
    }
    return merged.values.toList()
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun KanbanBoardScreen(
    snapshot: KanbanBoardSnapshot,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    isSplitSecondary: Boolean = false,
    authorizedBots: List<Pair<String, String>> = emptyList(),
    onSelectBoard: ((String) -> Unit)? = null,
    onRefresh: (() -> Unit)? = null,
    onLoadTaskDetail: (suspend (taskId: String) -> Result<KanbanTaskDetail>)? = null,
    onCreateTask: (suspend (KanbanTaskWriteDraft) -> Result<KanbanTaskCard>)? = null,
    onUpdateTask: (suspend (taskId: String, KanbanTaskWriteDraft) -> Result<KanbanTaskCard>)? = null,
    onCreateTaskForBoard: (suspend (expectedBoardSlug: String, KanbanTaskWriteDraft) -> Result<KanbanTaskCard>)? = null,
    onUpdateTaskForBoard: (
        suspend (
            expectedBoardSlug: String,
            taskId: String,
            draft: KanbanTaskWriteDraft,
            existingDetail: KanbanTaskDetail?,
        ) -> Result<KanbanTaskCard>
    )? = null,
    onCreateDraftChanged: ((boardSlug: String, KanbanTaskWriteDraft) -> Unit)? = null,
    onMoveTask: (suspend (taskId: String, targetStatus: String) -> Result<KanbanTaskCard>)? = null,
    onReassignTask: (suspend (taskId: String, targetProfile: String) -> Result<KanbanReassignReceipt>)? = null,
    onReassignTaskWithReclaim: (
        suspend (taskId: String, targetProfile: String, reclaimFirst: Boolean) -> Result<KanbanReassignReceipt>
    )? = null,
    onReassignTaskPinned: (suspend (KanbanReassignConfirmTarget) -> Result<KanbanReassignReceipt>)? = null,
    onAddComment: (suspend (taskId: String, body: String) -> Result<KanbanCommentItem?>)? = null,
    onTerminateRun: (suspend (runId: String) -> Result<Unit>)? = null,
    onTerminateTaskRun: (suspend (boardSlug: String, taskId: String, runId: String) -> Result<Unit>)? = null,
    onQuoteToChat: ((String) -> Unit)? = null,
    onDismissPendingCreate: ((boardSlug: String, idempotencyKey: String) -> Unit)? = null,
    accountKey: String = "",
) {
    val canCreateTask = onCreateTaskForBoard != null || onCreateTask != null
    val canUpdateTask = onUpdateTaskForBoard != null || onUpdateTask != null
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val columns = remember(snapshot) { resolveVisibleKanbanColumns(snapshot) }
    var selectedColumn by rememberSaveable(snapshot.activeBoardSlug) { mutableStateOf(columns.firstOrNull().orEmpty()) }
    LaunchedEffect(columns) {
        if (selectedColumn !in columns) selectedColumn = columns.firstOrNull().orEmpty()
    }

    var activeTaskId by rememberSaveable(snapshot.activeBoardSlug) { mutableStateOf<String?>(null) }
    var activeDetail by remember(snapshot.activeBoardSlug) { mutableStateOf<KanbanTaskDetail?>(null) }
    var detailRequestSeq by remember { mutableIntStateOf(0) }
    var detailLoading by remember(snapshot.activeBoardSlug) { mutableStateOf(false) }
    var detailError by remember(snapshot.activeBoardSlug) { mutableStateOf<String?>(null) }
    var boardNotice by remember(accountKey) { mutableStateOf<String?>(null) }
    var movingTaskIds by remember(accountKey) { mutableStateOf(emptySet<Pair<String, String>>()) }
    var showCreateSheet by remember(accountKey, snapshot.activeBoardSlug) { mutableStateOf(false) }
    var createSheetNonce by remember(accountKey, snapshot.activeBoardSlug) { mutableIntStateOf(0) }
    // Keyed on accountKey (not activeBoardSlug) so pending creates survive board switches and reset on account switch.
    var localPendingState by remember(accountKey) { mutableStateOf(KanbanPendingCreateState()) }
    var pendingCommentState by remember(accountKey) { mutableStateOf(KanbanPendingCommentState()) }
    var dismissedPendingKeys by remember(accountKey) { mutableStateOf(emptySet<String>()) }
    var inspectingPendingKey by remember(accountKey, snapshot.activeBoardSlug) { mutableStateOf<String?>(null) }
    var inspectingDraftByKey by remember(accountKey, snapshot.activeBoardSlug) {
        mutableStateOf<Map<String, KanbanTaskWriteDraft>>(emptyMap())
    }
    var lastBoardLoadingByBoard by remember(accountKey) { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var lastBoardReadSeqByBoard by remember(accountKey) { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var lastActiveBoardSlug by remember(accountKey) { mutableStateOf<String?>(null) }
    var editingDetail by remember(accountKey, snapshot.activeBoardSlug) { mutableStateOf<KanbanTaskDetail?>(null) }

    LaunchedEffect(
        accountKey,
        snapshot.available,
        snapshot.boards,
        snapshot.activeBoardSlug,
        snapshot.loading,
        snapshot.error,
        snapshot.boardReadSeq,
    ) {
        if (!snapshot.available && snapshot.boards.isEmpty() && snapshot.activeBoardSlug.isEmpty() && !snapshot.loading) {
            pendingCommentState = KanbanPendingCommentState()
            dismissedPendingKeys = emptySet()
            boardNotice = null
        }
        val reconciled =
            reconcileKanbanBoardRefreshState(
                state = localPendingState,
                lastLoadingByBoard = lastBoardLoadingByBoard,
                lastReadSeqByBoard = lastBoardReadSeqByBoard,
                lastActiveBoardSlug = lastActiveBoardSlug,
                available = snapshot.available,
                boards = snapshot.boards,
                activeBoardSlug = snapshot.activeBoardSlug,
                loading = snapshot.loading,
                error = snapshot.error,
                boardReadSeq = snapshot.boardReadSeq,
            )
        localPendingState = reconciled.pendingState
        lastBoardLoadingByBoard = reconciled.lastLoadingByBoard
        lastBoardReadSeqByBoard = reconciled.lastReadSeqByBoard
        lastActiveBoardSlug = reconciled.lastActiveBoardSlug
    }

    val activePendingCreates =
        mergeBoardPendingCreates(
            localPending = localPendingState.pendingFor(snapshot.activeBoardSlug),
            snapshotPending = snapshot.pendingCreates,
            dismissedKeys = dismissedPendingKeys,
        )
    val activeRetiredKeys =
        localPendingState.retiredKeysFor(snapshot.activeBoardSlug) +
            snapshot.pendingCreates.map { it.idempotencyKey } +
            dismissedPendingKeys
    val activeDraftCache = localPendingState.draftByBoard[snapshot.activeBoardSlug] ?: snapshot.savedCreateDraft

    fun requestBoardRefreshForVerification(slug: String) {
        if (onRefresh == null) return
        localPendingState = localPendingState.markRefreshStarted(slug)
        onRefresh()
    }

    fun dismissSinglePending(
        slug: String,
        idempotencyKey: String,
    ) {
        dismissedPendingKeys = dismissedPendingKeys + idempotencyKey
        if (inspectingPendingKey == idempotencyKey) inspectingPendingKey = null
        inspectingDraftByKey = inspectingDraftByKey - idempotencyKey
        localPendingState = localPendingState.dismissPending(slug, idempotencyKey)
        onDismissPendingCreate?.invoke(slug, idempotencyKey)
    }

    val botLabels = remember(authorizedBots) { authorizedBots.toMap() }
    val authorizedProfileSet = remember(authorizedBots) { authorizedBots.mapTo(mutableSetOf()) { it.first } }

    fun closeTaskDetail() {
        detailRequestSeq++
        activeTaskId = null
        activeDetail = null
        detailLoading = false
        detailError = null
    }

    fun openTask(card: KanbanTaskCard) {
        val reqSeq = ++detailRequestSeq
        activeTaskId = card.id
        activeDetail = KanbanTaskDetail(card = card, detailLoaded = onLoadTaskDetail == null)
        detailError = null
        boardNotice = null
        if (onLoadTaskDetail != null) {
            val boardSlug = snapshot.activeBoardSlug
            val (nextCommentsState, readSeq) = pendingCommentState.startDetailRead(boardSlug, card.id)
            pendingCommentState = nextCommentsState
            detailLoading = true
            scope.launch {
                val res = onLoadTaskDetail(card.id)
                if (!shouldApplyKanbanDetailUpdate(activeTaskId, card.id, detailRequestSeq, reqSeq)) return@launch
                detailLoading = false
                res
                    .onSuccess { loaded ->
                        activeDetail = loaded
                        pendingCommentState =
                            pendingCommentState.markDetailReadSucceeded(boardSlug, card.id, readSeq, loaded.comments)
                    }.onFailure { err ->
                        detailError = sanitizeKanbanText(err.message.orEmpty()).ifBlank { "读取任务详情失败" }
                    }
            }
        } else {
            detailLoading = false
        }
    }

    fun moveCardTo(
        card: KanbanTaskCard,
        targetColumn: String,
    ) {
        val mover = onMoveTask ?: return
        val moveKey = snapshot.activeBoardSlug to card.id
        if (moveKey in movingTaskIds) return
        movingTaskIds = movingTaskIds + moveKey
        boardNotice = null
        detailError = null
        scope.launch {
            val res = mover(card.id, targetColumn)
            movingTaskIds = movingTaskIds - moveKey
            res
                .onSuccess { updated ->
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    if (activeTaskId == updated.id && activeDetail?.card?.id == updated.id) {
                        activeDetail = activeDetail?.copy(card = updated)
                    }
                }.onFailure { err ->
                    val code = (err as? ApiException)?.httpCode ?: 0
                    val msg = resolveKanbanMoveConflictMessage(code, card.blockReason, err.message)
                    if (activeTaskId == card.id) detailError = msg else boardNotice = msg
                }
        }
    }

    BackHandler(enabled = activeTaskId != null) {
        closeTaskDetail()
    }

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(scheme.surface)
                .then(
                    if (!isSplitSecondary) {
                        Modifier.windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                    } else {
                        Modifier
                    },
                ).imePadding(),
    ) {
        // Standalone full-screen top bar; strictly omitted in split secondary pane!
        if (!isSplitSecondary) {
            HermesPageTopBar(
                title = if (activeTaskId != null) "任务详情" else "任务看板",
                onBack = {
                    if (activeTaskId != null) {
                        closeTaskDetail()
                    } else {
                        onBack()
                    }
                },
            ) {
                if (activeTaskId == null && canCreateTask) {
                    HermesIconButton(
                        icon = AppIconName.Add,
                        contentDescription = "新建任务",
                        onClick = {
                            inspectingPendingKey = null
                            createSheetNonce++
                            showCreateSheet = true
                        },
                    )
                }
            }
        }

        if (!snapshot.error.isNullOrBlank()) {
            SettingsNoticeCard(
                text = sanitizeKanbanText(snapshot.error),
                tone = HermesBadgeTone.Danger,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }
        if (!boardNotice.isNullOrBlank() && activeTaskId == null) {
            SettingsNoticeCard(
                text = boardNotice.orEmpty(),
                tone = HermesBadgeTone.Warning,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }
        if (activePendingCreates.isNotEmpty()) {
            val verifyingNow = snapshot.loading || snapshot.activeBoardSlug in localPendingState.refreshingBoards
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                activePendingCreates.forEach { pending ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SettingsNoticeCard(
                            text = kanbanPendingCreateBannerText(pending),
                            tone = HermesBadgeTone.Warning,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            HermesButton(
                                text = if (verifyingNow) "核对中…" else "核对创建结果",
                                style = HermesButtonStyle.Tonal,
                                enabled = !verifyingNow && onRefresh != null,
                                onClick = { requestBoardRefreshForVerification(snapshot.activeBoardSlug) },
                                modifier = Modifier.weight(1f),
                            )
                            if (canCreateTask) {
                                HermesButton(
                                    text = if (activeDraftCache != null) "继续编辑草稿" else "查看草稿",
                                    style = HermesButtonStyle.Text,
                                    onClick = {
                                        inspectingPendingKey = null
                                        showCreateSheet = true
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            HermesButton(
                                text = "已核对",
                                style = HermesButtonStyle.Text,
                                enabled = pending.verifiedAfterUnknown && !verifyingNow,
                                onClick = { dismissSinglePending(pending.boardSlug, pending.idempotencyKey) },
                            )
                        }
                    }
                }
            }
        }

        val currentDetail = activeDetail
        if (activeTaskId != null && currentDetail != null) {
            KanbanTaskDetailView(
                boardSlug = snapshot.activeBoardSlug,
                detail = currentDetail,
                columns = columns,
                loading = detailLoading,
                error = detailError,
                moving = (snapshot.activeBoardSlug to currentDetail.card.id) in movingTaskIds,
                isSplitSecondary = isSplitSecondary,
                authorizedBots = authorizedBots,
                supportsReclaimReassign = onReassignTaskPinned != null || onReassignTaskWithReclaim != null,
                pendingComment = pendingCommentState.pendingFor(snapshot.activeBoardSlug, currentDetail.card.id),
                savedCommentDraft = pendingCommentState.draftFor(snapshot.activeBoardSlug, currentDetail.card.id),
                onCommentDraftChanged = { draft ->
                    pendingCommentState = pendingCommentState.updateDraft(snapshot.activeBoardSlug, currentDetail.card.id, draft)
                },
                onDismissPendingComment = {
                    pendingCommentState = pendingCommentState.dismissPending(snapshot.activeBoardSlug, currentDetail.card.id)
                },
                onBackToList = { closeTaskDetail() },
                onMoveStatus = { nextStatus -> moveCardTo(currentDetail.card, nextStatus) },
                onRefreshDetail =
                    if (onLoadTaskDetail != null) {
                        {
                            val boardSlug = snapshot.activeBoardSlug
                            val taskId = currentDetail.card.id
                            val reqSeq = ++detailRequestSeq
                            val (nextCommentsState, readSeq) = pendingCommentState.startDetailRead(boardSlug, taskId)
                            pendingCommentState = nextCommentsState
                            detailLoading = true
                            detailError = null
                            scope.launch {
                                val res = onLoadTaskDetail(taskId)
                                if (!shouldApplyKanbanDetailUpdate(activeTaskId, taskId, detailRequestSeq, reqSeq)) return@launch
                                detailLoading = false
                                res
                                    .onSuccess { loaded ->
                                        activeDetail = loaded
                                        pendingCommentState =
                                            pendingCommentState.markDetailReadSucceeded(boardSlug, taskId, readSeq, loaded.comments)
                                    }.onFailure { err ->
                                        detailError = sanitizeKanbanText(err.message.orEmpty()).ifBlank { "刷新失败" }
                                    }
                            }
                        }
                    } else {
                        null
                    },
                onEditTask =
                    if (canUpdateTask) {
                        {
                            if (!detailLoading && currentDetail.detailLoaded && detailError == null) {
                                editingDetail = currentDetail
                            }
                        }
                    } else {
                        null
                    },
                onReassign =
                    if (onReassignTaskPinned != null || onReassignTaskWithReclaim != null || onReassignTask != null) {
                        { profile, reclaimTarget ->
                            val taskId = currentDetail.card.id
                            val reqSeq = detailRequestSeq
                            scope.launch {
                                val res =
                                    when {
                                        reclaimTarget != null -> {
                                            if (reclaimTarget.boardSlug != snapshot.activeBoardSlug ||
                                                reclaimTarget.taskId != currentDetail.card.id ||
                                                reclaimTarget.expectedRunId != currentDetail.card.activeRunId
                                            ) {
                                                Result.failure(
                                                    ApiException("任务运行状态已变化，已取消改派，请刷新任务详情后再操作。", 409),
                                                )
                                            } else if (onReassignTaskPinned != null) {
                                                onReassignTaskPinned(reclaimTarget)
                                            } else if (onReassignTaskWithReclaim != null) {
                                                onReassignTaskWithReclaim(taskId, profile, true)
                                            } else {
                                                Result.failure(ApiException("当前页面暂不支持停止并改派", 400))
                                            }
                                        }
                                        onReassignTaskWithReclaim != null ->
                                            onReassignTaskWithReclaim(taskId, profile, false)
                                        onReassignTask != null -> onReassignTask(taskId, profile)
                                        else -> Result.failure(ApiException("当前页面暂不支持改派", 400))
                                    }
                                if (!shouldApplyKanbanDetailUpdate(activeTaskId, taskId, detailRequestSeq, reqSeq)) return@launch
                                res
                                    .onSuccess { receipt ->
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        if (activeDetail?.card?.id == taskId) {
                                            activeDetail =
                                                activeDetail?.let { d ->
                                                    val updatedCard = receipt.card ?: d.card.copy(assignee = receipt.assignee)
                                                    d.copy(card = updatedCard)
                                                }
                                        }
                                        if (receipt.card == null && onLoadTaskDetail != null) {
                                            val refreshSeq = ++detailRequestSeq
                                            detailLoading = true
                                            val reloaded = onLoadTaskDetail(taskId)
                                            if (shouldApplyKanbanDetailUpdate(activeTaskId, taskId, detailRequestSeq, refreshSeq)) {
                                                detailLoading = false
                                                reloaded
                                                    .onSuccess { activeDetail = it }
                                                    .onFailure { err ->
                                                        detailError = sanitizeKanbanText(err.message.orEmpty()).ifBlank { "刷新任务详情失败" }
                                                    }
                                            }
                                        }
                                    }.onFailure { err ->
                                        detailError = sanitizeKanbanText(err.message.orEmpty()).ifBlank { "改派失败" }
                                    }
                            }
                        }
                    } else {
                        null
                    },
                onAddComment =
                    if (onAddComment != null) {
                        { text ->
                            val boardSlug = snapshot.activeBoardSlug
                            val taskId = currentDetail.card.id
                            val reqSeq = detailRequestSeq
                            val pending = pendingCommentState.pendingFor(boardSlug, taskId)
                            if (shouldBlockKanbanCommentResend(pending, text)) {
                                Result.failure(
                                    ApiException("上次相同评论结果尚未核对，请先刷新当前任务详情后再操作，不会自动重发。", 409),
                                )
                            } else {
                                val res = onAddComment(taskId, text)
                                res
                                    .onSuccess { newComment ->
                                        pendingCommentState = pendingCommentState.onCommentConfirmed(boardSlug, taskId, text)
                                        if (!shouldApplyKanbanDetailUpdate(activeTaskId, taskId, detailRequestSeq, reqSeq) ||
                                            activeDetail?.card?.id != taskId
                                        ) {
                                            return@onSuccess
                                        }
                                        if (newComment != null) {
                                            activeDetail =
                                                activeDetail?.let { d ->
                                                    d.copy(
                                                        card = d.card.copy(commentCount = d.card.commentCount + 1),
                                                        comments = d.comments + newComment,
                                                    )
                                                }
                                        } else if (onLoadTaskDetail != null) {
                                            // Upstream returned {"ok": true} without a comment row; re-read detail.
                                            val refreshSeq = ++detailRequestSeq
                                            val (nextCommentsState, readSeq) = pendingCommentState.startDetailRead(boardSlug, taskId)
                                            pendingCommentState = nextCommentsState
                                            detailLoading = true
                                            scope.launch {
                                                val reloaded = onLoadTaskDetail(taskId)
                                                if (!shouldApplyKanbanDetailUpdate(activeTaskId, taskId, detailRequestSeq, refreshSeq)) {
                                                    return@launch
                                                }
                                                detailLoading = false
                                                reloaded
                                                    .onSuccess { loaded ->
                                                        activeDetail = loaded
                                                        pendingCommentState =
                                                            pendingCommentState.markDetailReadSucceeded(
                                                                boardSlug,
                                                                taskId,
                                                                readSeq,
                                                                loaded.comments,
                                                            )
                                                    }.onFailure { err ->
                                                        detailError =
                                                            sanitizeKanbanText(err.message.orEmpty()).ifBlank { "评论已提交，但刷新列表失败" }
                                                    }
                                            }
                                        }
                                    }.onFailure { err ->
                                        if ((err as? ApiException)?.maybeAccepted == true) {
                                            pendingCommentState =
                                                pendingCommentState.recordUnknown(
                                                    boardSlug = boardSlug,
                                                    taskId = taskId,
                                                    body = text,
                                                    unknownMessage = "评论发送结果未知（可能已送达服务端），已保留草稿；请先刷新核对当前任务详情，不会自动重发。",
                                                )
                                        }
                                    }
                                res
                            }
                        }
                    } else {
                        null
                    },
                onTerminateRun =
                    if (onTerminateTaskRun != null || onTerminateRun != null) {
                        { target ->
                            if (!canTerminateKanbanRun(target.boardSlug, target.taskId, target.runId) ||
                                target.boardSlug != snapshot.activeBoardSlug ||
                                target.taskId != currentDetail.card.id ||
                                target.runId != currentDetail.card.activeRunId
                            ) {
                                Result.failure(ApiException("运行绑定状态已变化，请刷新任务详情后再操作", 409))
                            } else {
                                val taskId = target.taskId
                                val reqSeq = detailRequestSeq
                                val res =
                                    when {
                                        onTerminateTaskRun != null ->
                                            onTerminateTaskRun(target.boardSlug, target.taskId, target.runId)
                                        onTerminateRun != null -> onTerminateRun(target.runId)
                                        else -> Result.failure(ApiException("当前页面暂不支持终止运行", 400))
                                    }
                                res.onSuccess {
                                    if (shouldApplyKanbanDetailUpdate(activeTaskId, taskId, detailRequestSeq, reqSeq) &&
                                        activeDetail?.card?.id == taskId &&
                                        activeDetail?.card?.activeRunId == target.runId
                                    ) {
                                        activeDetail =
                                            activeDetail?.let { d ->
                                                d.copy(card = d.card.copy(activeRunId = null))
                                            }
                                    }
                                }
                                res
                            }
                        }
                    } else {
                        null
                    },
                onQuoteToChat =
                    if (onQuoteToChat != null) {
                        { onQuoteToChat(buildSafeKanbanQuote(currentDetail)) }
                    } else {
                        null
                    },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        } else {
            // Board switcher (standalone full-screen only when >= 2 boards)
            if (!isSplitSecondary && snapshot.boards.size >= 2 && onSelectBoard != null) {
                LazyRow(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(snapshot.boards, key = { it.slug }) { board ->
                        HermesFilterChip(
                            label = board.name.ifBlank { board.slug },
                            selected = board.slug == snapshot.activeBoardSlug,
                            count = board.taskCount,
                            onClick = { onSelectBoard(board.slug) },
                        )
                    }
                }
            }

            RefreshableContent(
                refreshing = snapshot.loading,
                onRefresh = onRefresh,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val useMultiColumnBoard = !isSplitSecondary && maxWidth >= 600.dp && columns.size >= 2
                    if (useMultiColumnBoard) {
                        LazyRow(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(columns, key = { it }) { col ->
                                val colTasks = snapshot.tasksByColumn[col].orEmpty()
                                Column(
                                    modifier =
                                        Modifier
                                            .width(292.dp)
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(16.dp))
                                            .background(scheme.surfaceContainer, RoundedCornerShape(16.dp))
                                            .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = kanbanColumnDisplayLabel(col),
                                            fontSize = 13.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = scheme.onSurface,
                                        )
                                        val colTotal = snapshot.columnTotals[col] ?: colTasks.size
                                        HermesTonalBadge(text = colTotal.toString(), tone = HermesBadgeTone.Neutral, tabular = true)
                                    }
                                    LazyColumn(
                                        modifier = Modifier.weight(1f).fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        if (colTasks.isEmpty() && snapshot.loading) {
                                            item(key = "shimmer-$col") {
                                                HermesShimmerList(count = 3, lines = 2)
                                            }
                                        } else if (colTasks.isEmpty()) {
                                            item(key = "empty-$col") {
                                                Text(
                                                    text = "暂无任务",
                                                    fontSize = 12.sp,
                                                    color = scheme.onSurfaceVariant,
                                                    modifier = Modifier.padding(12.dp),
                                                )
                                            }
                                        } else {
                                            items(colTasks, key = { it.id }) { card ->
                                                val nextCol = nextKanbanColumn(columns, card.status)
                                                KanbanTaskCardItem(
                                                    card = card,
                                                    botLabels = botLabels,
                                                    moving = (snapshot.activeBoardSlug to card.id) in movingTaskIds,
                                                    canAdvance = nextCol != null && onMoveTask != null,
                                                    nextColumnLabel = nextCol?.let(::kanbanColumnDisplayLabel),
                                                    onOpen = { openTask(card) },
                                                    onAdvance = { if (nextCol != null) moveCardTo(card, nextCol) },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Column(modifier = Modifier.fillMaxSize()) {
                            // Column filter HermesFilterChip strip (+ split-pane "新建" entry so create stays reachable).
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                LazyRow(
                                    modifier = Modifier.weight(1f),
                                    contentPadding =
                                        PaddingValues(
                                            start = 16.dp,
                                            end = if (isSplitSecondary && canCreateTask) 8.dp else 16.dp,
                                        ),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    items(columns, key = { it }) { col ->
                                        val count = snapshot.columnTotals[col] ?: snapshot.tasksByColumn[col]?.size ?: 0
                                        HermesFilterChip(
                                            label = kanbanColumnDisplayLabel(col),
                                            selected = col == selectedColumn,
                                            count = count,
                                            onClick = { selectedColumn = col },
                                        )
                                    }
                                }
                                if (isSplitSecondary && canCreateTask) {
                                    HermesButton(
                                        text = "新建",
                                        onClick = {
                                            inspectingPendingKey = null
                                            createSheetNonce++
                                            showCreateSheet = true
                                        },
                                        style = HermesButtonStyle.Tonal,
                                        leadingIcon = AppIconName.Add,
                                        modifier = Modifier.padding(end = 16.dp),
                                    )
                                }
                            }

                            val visibleTasks = snapshot.tasksByColumn[selectedColumn].orEmpty()
                            LazyColumn(
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (visibleTasks.isEmpty() && snapshot.loading) {
                                    item(key = "shimmer-col") {
                                        HermesShimmerList(count = 4, lines = 2)
                                    }
                                } else if (visibleTasks.isEmpty()) {
                                    item(key = "empty-col") {
                                        Column(
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            HermesEmptyStateArt(size = if (isSplitSecondary) 96.dp else 132.dp)
                                            Text(
                                                text = "「${kanbanColumnDisplayLabel(selectedColumn)}」还没有任务",
                                                fontSize = 12.sp,
                                                color = scheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                } else {
                                    items(visibleTasks, key = { it.id }) { card ->
                                        val nextCol = nextKanbanColumn(columns, card.status)
                                        KanbanTaskCardItem(
                                            card = card,
                                            botLabels = botLabels,
                                            moving = (snapshot.activeBoardSlug to card.id) in movingTaskIds,
                                            canAdvance = nextCol != null && onMoveTask != null,
                                            nextColumnLabel = nextCol?.let(::kanbanColumnDisplayLabel),
                                            onOpen = { openTask(card) },
                                            onAdvance = { if (nextCol != null) moveCardTo(card, nextCol) },
                                        )
                                    }
                                }
                                item(key = "bottom-spacer") { Spacer(Modifier.height(16.dp)) }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreateSheet && canCreateTask) {
        val sheetBoardSlug = snapshot.activeBoardSlug
        val sheetNonce = createSheetNonce
        val activeInspectKey = inspectingPendingKey?.takeIf { key -> activePendingCreates.any { it.idempotencyKey == key } }
        val activeInspectPending = activeInspectKey?.let { key -> activePendingCreates.firstOrNull { it.idempotencyKey == key } }
        val verifyingNow = snapshot.loading || sheetBoardSlug in localPendingState.refreshingBoards
        val sheetInitialDraft =
            if (activeInspectPending != null) {
                inspectingDraftByKey[activeInspectPending.idempotencyKey] ?: activeInspectPending.draft
            } else {
                activeDraftCache
            }
        key(sheetBoardSlug, sheetNonce, activeInspectKey) {
            KanbanTaskEditorSheet(
                boardSlug = sheetBoardSlug,
                sheetNonce = sheetNonce,
                initialDetail = null,
                initialDraft = sheetInitialDraft,
                pendingCreates = activePendingCreates,
                retiredKeys = activeRetiredKeys,
                inspectingPendingKey = activeInspectKey,
                verifyingBoard = verifyingNow,
                canRefreshBoard = onRefresh != null,
                authorizedBots = authorizedBots,
                authorizedProfileSet = authorizedProfileSet,
                onRefreshBoard = { requestBoardRefreshForVerification(sheetBoardSlug) },
                onInspectPending = { key -> inspectingPendingKey = key },
                onDraftChanged = { latest ->
                    if (activeInspectKey != null) {
                        inspectingDraftByKey = inspectingDraftByKey + (activeInspectKey to latest)
                    } else {
                        localPendingState = localPendingState.updateDraft(sheetBoardSlug, latest)
                        onCreateDraftChanged?.invoke(sheetBoardSlug, latest)
                    }
                },
                onClearPendingCreate = { key -> dismissSinglePending(sheetBoardSlug, key) },
                onSave = { draft ->
                    if (snapshot.activeBoardSlug != sheetBoardSlug) {
                        return@KanbanTaskEditorSheet Result.failure(ApiException("看板已切换，请重新核对后再提交", 409))
                    }
                    val submittedKey = draft.idempotencyKey?.takeIf(String::isNotBlank) ?: Api.newIdempotencyKey()
                    val frozenDraft = draft.copy(idempotencyKey = submittedKey)
                    val priorPending = activePendingCreates
                    val res =
                        when {
                            onCreateTaskForBoard != null -> onCreateTaskForBoard(sheetBoardSlug, frozenDraft)
                            onCreateTask != null -> onCreateTask(frozenDraft)
                            else -> Result.failure(ApiException("当前页面暂不支持创建任务", 400))
                        }
                    res.onSuccess {
                        val clearedAny = priorPending.any { it.idempotencyKey == submittedKey && frozenDraft.matchesContent(it.draft) }
                        if (clearedAny) {
                            dismissedPendingKeys = dismissedPendingKeys + submittedKey
                            if (inspectingPendingKey == submittedKey) inspectingPendingKey = null
                            inspectingDraftByKey = inspectingDraftByKey - submittedKey
                        }
                        localPendingState = localPendingState.onSaveSuccess(sheetBoardSlug, frozenDraft, submittedKey)
                        val remaining =
                            mergeBoardPendingCreates(
                                localPending = localPendingState.pendingFor(sheetBoardSlug),
                                snapshotPending = snapshot.pendingCreates,
                                dismissedKeys = dismissedPendingKeys,
                            )
                        if (!clearedAny && remaining.isNotEmpty()) {
                            boardNotice = "新任务已创建；另有 ${remaining.size} 项原待核对任务仍需核对创建结果。"
                        }
                        showCreateSheet = false
                    }
                    res.onFailure { err ->
                        if ((err as? ApiException)?.maybeAccepted == true) {
                            dismissedPendingKeys = dismissedPendingKeys - submittedKey
                            localPendingState =
                                localPendingState.recordUnknown(
                                    boardSlug = sheetBoardSlug,
                                    draft = frozenDraft,
                                    idempotencyKey = submittedKey,
                                    unknownMessage = "请求结果未知，可能已在服务端创建，请先核对创建结果；确认未创建后再重试。",
                                )
                        }
                    }
                    res.map {}
                },
                onDismiss = {
                    showCreateSheet = false
                    inspectingPendingKey = null
                },
            )
        }
    }

    val editTarget = editingDetail
    if (editTarget != null && canUpdateTask) {
        val sheetBoardSlug = snapshot.activeBoardSlug
        key(sheetBoardSlug, editTarget.card.id, editTarget.detailLoaded) {
            KanbanTaskEditorSheet(
                boardSlug = sheetBoardSlug,
                sheetNonce = 0,
                initialDetail = editTarget,
                authorizedBots = authorizedBots,
                authorizedProfileSet = authorizedProfileSet,
                onSave = { draft ->
                    if (snapshot.activeBoardSlug != sheetBoardSlug) {
                        return@KanbanTaskEditorSheet Result.failure(ApiException("看板已切换，请重新核对后再提交", 409))
                    }
                    val res =
                        when {
                            onUpdateTaskForBoard != null -> onUpdateTaskForBoard(sheetBoardSlug, editTarget.card.id, draft, editTarget)
                            onUpdateTask != null -> onUpdateTask(editTarget.card.id, draft)
                            else -> Result.failure(ApiException("当前页面暂不支持编辑任务", 400))
                        }
                    res.onSuccess { updated ->
                        if (activeTaskId == updated.id && activeDetail?.card?.id == updated.id) {
                            activeDetail =
                                activeDetail?.copy(
                                    card = updated,
                                    body = if (editTarget.detailLoaded) draft.body else activeDetail?.body.orEmpty(),
                                )
                        }
                        editingDetail = null
                    }
                    res.map {}
                },
                onDismiss = { editingDetail = null },
            )
        }
    }
}

@Composable
private fun KanbanTaskCardItem(
    card: KanbanTaskCard,
    botLabels: Map<String, String>,
    moving: Boolean,
    canAdvance: Boolean,
    onOpen: () -> Unit,
    onAdvance: () -> Unit,
    nextColumnLabel: String? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val running = !card.activeRunId.isNullOrBlank()
    val pulseAlpha =
        if (running && !reducedMotion) {
            val transition = rememberInfiniteTransition(label = "kanbanRunPulse")
            val animated by transition.animateFloat(
                initialValue = 0.4f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse),
                label = "kanbanRunAlpha",
            )
            animated
        } else {
            1f
        }
    val safeTitle = remember(card.title) { sanitizeKanbanText(card.title) }
    val safePreview = remember(card.summaryPreview) { sanitizeKanbanText(card.summaryPreview) }
    val safeBlock = remember(card.blockReason) { card.blockReason?.let(::sanitizeKanbanText)?.takeIf(String::isNotBlank) }
    val assigneeLabel = card.assignee?.let { botLabels[it]?.ifBlank { it } ?: it }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                .clickable(role = Role.Button, onClick = onOpen)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (running) {
                Box(
                    modifier =
                        Modifier
                            .size(8.dp)
                            .graphicsLayer { alpha = pulseAlpha }
                            .clip(CircleShape)
                            .background(LocalActionAccent.current, CircleShape)
                            .clearAndSetSemantics {},
                )
            }
            Text(
                text = safeTitle.ifBlank { "未命名任务" },
                modifier = Modifier.weight(1f),
                fontSize = 13.5.sp,
                lineHeight = 19.sp,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (card.priority > 0) {
                HermesTonalBadge(
                    text = kanbanPriorityLabel(card.priority),
                    tone = kanbanPriorityTone(card.priority),
                    tabular = false,
                )
            }
        }

        if (safePreview.isNotBlank()) {
            Text(
                text = safePreview,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = scheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (safeBlock != null) {
            Text(
                text = "阻塞：$safeBlock",
                fontSize = 11.sp,
                lineHeight = 15.sp,
                color = LocalHermesSemanticColors.current.warning,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (assigneeLabel != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f, fill = false),
                ) {
                    SmallAvatar(botKey = card.assignee, size = 20.dp)
                    Text(
                        text = assigneeLabel,
                        fontSize = 12.sp,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                Text(
                    text = "未指派",
                    fontSize = 12.sp,
                    color = scheme.onSurfaceVariant,
                )
            }
            if (card.commentCount > 0) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    AppIcon(
                        name = AppIconName.Comment,
                        size = 14.dp,
                        tint = scheme.onSurfaceVariant,
                    )
                    Text(
                        text = card.commentCount.toString(),
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            if (canAdvance) {
                HermesButton(
                    text = if (moving) "移动中" else nextColumnLabel?.let { "移至$it" } ?: "下一列",
                    onClick = onAdvance,
                    style = HermesButtonStyle.Tonal,
                    enabled = !moving,
                    maxLines = 2,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KanbanTaskDetailView(
    boardSlug: String,
    detail: KanbanTaskDetail,
    columns: List<String>,
    loading: Boolean,
    error: String?,
    moving: Boolean,
    isSplitSecondary: Boolean,
    authorizedBots: List<Pair<String, String>>,
    supportsReclaimReassign: Boolean,
    pendingComment: KanbanPendingComment?,
    savedCommentDraft: String,
    onCommentDraftChanged: (String) -> Unit,
    onDismissPendingComment: () -> Unit,
    onBackToList: () -> Unit,
    onMoveStatus: (String) -> Unit,
    onRefreshDetail: (() -> Unit)?,
    onEditTask: (() -> Unit)?,
    onReassign: ((profile: String, reclaimTarget: KanbanReassignConfirmTarget?) -> Unit)?,
    onAddComment: (suspend (String) -> Result<KanbanCommentItem?>)?,
    onTerminateRun: (suspend (KanbanTerminateTarget) -> Result<Unit>)?,
    onQuoteToChat: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val card = detail.card
    val safeTitle = remember(card.title) { sanitizeKanbanText(card.title) }
    val safeBody = remember(detail.body) { sanitizeKanbanText(detail.body) }
    val safeSummary = remember(detail.fullSummary) { sanitizeKanbanText(detail.fullSummary) }
    val safeLog = remember(detail.runLogTail) { sanitizeKanbanText(detail.runLogTail) }
    val safeBlock = remember(card.blockReason) { card.blockReason?.let(::sanitizeKanbanText)?.takeIf(String::isNotBlank) }

    var commentDraft by remember(boardSlug, card.id) { mutableStateOf(savedCommentDraft) }
    var postingComment by remember(card.id) { mutableStateOf(false) }
    var commentError by remember(card.id) { mutableStateOf<String?>(null) }
    var pendingReassignTarget by remember(boardSlug, card.id, card.activeRunId) { mutableStateOf<KanbanReassignConfirmTarget?>(null) }
    var confirmTerminateTarget by remember(boardSlug, card.id, card.activeRunId) { mutableStateOf<KanbanTerminateTarget?>(null) }
    var terminating by remember(card.id) { mutableStateOf(false) }
    var terminateError by remember(card.id) { mutableStateOf<String?>(null) }
    val canTerminate = canTerminateKanbanRun(boardSlug, card.id, card.activeRunId) && onTerminateRun != null

    RefreshableContent(
        refreshing = loading,
        onRefresh = onRefreshDetail,
        modifier = modifier,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (isSplitSecondary) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Start,
                ) {
                    HermesButton(
                        text = "返回列表",
                        onClick = onBackToList,
                        style = HermesButtonStyle.Text,
                        leadingIcon = AppIconName.Back,
                    )
                }
            }

            if (!error.isNullOrBlank()) {
                SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger)
            }
            if (safeBlock != null) {
                SettingsNoticeCard(text = "阻塞原因：$safeBlock", tone = HermesBadgeTone.Warning)
            }

            // Main card: title, priority, status segmented switch
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                        .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = safeTitle.ifBlank { "未命名任务" },
                        modifier = Modifier.weight(1f),
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                    )
                    HermesTonalBadge(
                        text = kanbanPriorityLabel(card.priority),
                        tone = kanbanPriorityTone(card.priority),
                        tabular = false,
                    )
                }

                if (columns.size in 2..4) {
                    val activeIndex = columns.indexOfFirst { it.equals(card.status, ignoreCase = true) }.coerceAtLeast(0)
                    HermesSegmentedControl(
                        options = columns.map(::kanbanColumnDisplayLabel),
                        selectedIndex = activeIndex,
                        enabled = !moving,
                        onSelect = { idx ->
                            val nextCol = columns.getOrNull(idx) ?: return@HermesSegmentedControl
                            if (!nextCol.equals(card.status, ignoreCase = true)) {
                                onMoveStatus(nextCol)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (columns.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        columns.forEach { col ->
                            HermesFilterChip(
                                label = kanbanColumnDisplayLabel(col),
                                selected = col.equals(card.status, ignoreCase = true),
                                enabled = !moving,
                                onClick = { if (!col.equals(card.status, ignoreCase = true)) onMoveStatus(col) },
                            )
                        }
                    }
                }

                // Bot assignment row
                if (authorizedBots.isNotEmpty() && onReassign != null) {
                    Text(
                        text = "指派 Bot",
                        fontSize = 11.sp,
                        color = scheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        authorizedBots.forEach { (profile, label) ->
                            HermesFilterChip(
                                label = label.ifBlank { profile },
                                selected = card.assignee == profile,
                                leadingContent = { SmallAvatar(botKey = profile, size = 16.dp) },
                                onClick = {
                                    if (card.assignee != profile) {
                                        when (
                                            resolveKanbanReassignAction(
                                                hasActiveRun = !card.activeRunId.isNullOrBlank(),
                                                supportsReclaimReassign = supportsReclaimReassign,
                                            )
                                        ) {
                                            KanbanReassignAction.DIRECT_NO_RECLAIM -> onReassign(profile, null)
                                            KanbanReassignAction.CONFIRM_STOP_AND_RECLAIM ->
                                                pendingReassignTarget =
                                                    KanbanReassignConfirmTarget(
                                                        boardSlug = boardSlug,
                                                        taskId = card.id,
                                                        expectedRunId = card.activeRunId.orEmpty(),
                                                        targetProfile = profile,
                                                        expectedCurrentProfile = card.assignee,
                                                    )
                                            KanbanReassignAction.BLOCKED_RUNNING_NO_RECLAIM ->
                                                terminateError = "当前任务正在运行中，改派前需先停止运行；请先终止运行后再改派。"
                                        }
                                    }
                                },
                            )
                        }
                    }
                } else if (!card.assignee.isNullOrBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        SmallAvatar(botKey = card.assignee, size = 20.dp)
                        Text(
                            text = card.assignee,
                            fontSize = 12.sp,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }

                if (safeBody.isNotBlank()) {
                    Text(
                        text = safeBody,
                        fontSize = 13.5.sp,
                        lineHeight = 20.sp,
                        color = scheme.onSurface,
                    )
                } else if (loading) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.92f).height(13.dp))
                        HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.68f).height(13.dp))
                    }
                }
                if (safeSummary.isNotBlank() && safeSummary != safeBody) {
                    HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))
                    Text(
                        text = safeSummary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = scheme.onSurfaceVariant,
                    )
                }

                // Action buttons row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (onQuoteToChat != null) {
                        HermesButton(
                            text = "引用提问",
                            onClick = onQuoteToChat,
                            style = HermesButtonStyle.Tonal,
                            leadingIcon = AppIconName.NewChat,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (onEditTask != null) {
                        val canEdit = !loading && detail.detailLoaded && error == null
                        HermesButton(
                            text = "编辑任务",
                            onClick = onEditTask,
                            enabled = canEdit,
                            style = HermesButtonStyle.Tonal,
                            leadingIcon = AppIconName.Edit,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (onEditTask != null && !loading && (!detail.detailLoaded || error != null)) {
                    Text(
                        text = "请先刷新加载完整任务详情后再编辑",
                        fontSize = 11.5.sp,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }

            // Desensitized worker run log tail & terminate action
            if (!card.activeRunId.isNullOrBlank() || safeLog.isNotBlank()) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                            .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = if (!card.activeRunId.isNullOrBlank()) "运行日志（进行中）" else "最近运行日志尾段",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = scheme.onSurface,
                        )
                        if (detail.runLogTruncated) {
                            HermesTonalBadge(text = "已截断", tone = HermesBadgeTone.Neutral, tabular = false)
                        }
                    }
                    if (safeLog.isNotBlank()) {
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(scheme.surfaceContainer, RoundedCornerShape(12.dp))
                                    .padding(10.dp),
                        ) {
                            Text(
                                text = safeLog,
                                style = HermesCodeTextStyle,
                                color = scheme.onSurface,
                            )
                        }
                    } else {
                        Text(
                            text = "暂无运行日志输出",
                            fontSize = 12.sp,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    if (!terminateError.isNullOrBlank()) {
                        SettingsNoticeCard(text = terminateError.orEmpty(), tone = HermesBadgeTone.Danger)
                    }
                    if (canTerminate) {
                        val boundTarget = KanbanTerminateTarget(boardSlug, card.id, card.activeRunId.orEmpty())
                        HermesButton(
                            text = if (terminating) "终止中…" else "终止运行",
                            onClick = { confirmTerminateTarget = boundTarget },
                            style = HermesButtonStyle.Danger,
                            enabled = !terminating,
                            leadingIcon = AppIconName.Stop,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            // Comments section
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                        .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "评论（${detail.comments.size}）",
                    style = MaterialTheme.typography.titleSmall.tabular(),
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                )
                if (detail.comments.isEmpty() && loading) {
                    HermesShimmerList(count = 2, lines = 2)
                } else if (detail.comments.isEmpty()) {
                    Text(
                        text = "还没有评论",
                        fontSize = 12.sp,
                        color = scheme.onSurfaceVariant,
                    )
                } else {
                    detail.comments.forEach { comment ->
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(scheme.surfaceContainer, RoundedCornerShape(12.dp))
                                    .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = sanitizeKanbanText(comment.author).ifBlank { "成员" },
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = scheme.primary,
                                )
                                if (comment.createdAt > 0L) {
                                    Text(
                                        text = formatKanbanTimestamp(comment.createdAt),
                                        style = MaterialTheme.typography.labelSmall.tabular(),
                                        color = scheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Text(
                                text = sanitizeKanbanText(comment.body),
                                fontSize = 12.5.sp,
                                lineHeight = 18.sp,
                                color = scheme.onSurface,
                            )
                        }
                    }
                }
                if (pendingComment != null) {
                    SettingsNoticeCard(text = pendingComment.unknownMessage, tone = HermesBadgeTone.Warning)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (onRefreshDetail != null) {
                            HermesButton(
                                text = if (loading) "核对中…" else "刷新核对评论",
                                style = HermesButtonStyle.Tonal,
                                enabled = !loading && !postingComment,
                                onClick = onRefreshDetail,
                            )
                        }
                        HermesButton(
                            text = "已核对",
                            style = HermesButtonStyle.Text,
                            enabled = !loading && !postingComment && pendingComment.verifiedAfterUnknown,
                            onClick = onDismissPendingComment,
                        )
                    }
                }
                if (!commentError.isNullOrBlank()) {
                    SettingsNoticeCard(text = commentError.orEmpty(), tone = HermesBadgeTone.Danger)
                }
                if (onAddComment != null) {
                    val resendBlocked = shouldBlockKanbanCommentResend(pendingComment, commentDraft)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = commentDraft,
                            onValueChange = {
                                commentDraft = it
                                onCommentDraftChanged(it)
                                commentError = null
                            },
                            enabled = !postingComment,
                            placeholder = { Text("写一条评论…", fontSize = 13.sp) },
                            maxLines = 4,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(20.dp),
                        )
                        HermesSendFab(
                            enabled = !postingComment && commentDraft.isNotBlank() && !resendBlocked,
                            contentDescription = "发表评论",
                            onClick = {
                                val trimmed = commentDraft.trim()
                                if (trimmed.isEmpty() || shouldBlockKanbanCommentResend(pendingComment, trimmed)) return@HermesSendFab
                                postingComment = true
                                commentError = null
                                scope.launch {
                                    val res = onAddComment(trimmed)
                                    postingComment = false
                                    res
                                        .onSuccess {
                                            commentDraft = ""
                                            onCommentDraftChanged("")
                                        }.onFailure { err ->
                                            commentError = sanitizeKanbanText(err.message.orEmpty()).ifBlank { "发表评论失败" }
                                        }
                                }
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    pendingReassignTarget?.let { target ->
        if (onReassign != null) {
            val targetStillValid =
                target.boardSlug == boardSlug &&
                    target.taskId == card.id &&
                    target.expectedRunId.isNotBlank() &&
                    target.expectedRunId == card.activeRunId
            // Upstream kanban_db.py:2459-2470 rejects reassigning a running task without reclaiming the confirmed run first.
            HermesConfirmDialog(
                title = "停止运行并改派？",
                confirmLabel = "停止并改派",
                cancelLabel = "取消",
                impact =
                    "「$safeTitle」正在运行中（运行：${target.expectedRunId}）。" +
                        "将先终止该运行，再改派给 ${target.targetProfile}；请确认。",
                destructive = true,
                confirmEnabled = targetStillValid,
                onDismiss = { pendingReassignTarget = null },
                onConfirm = {
                    pendingReassignTarget = null
                    if (targetStillValid) {
                        onReassign(target.targetProfile, target)
                    } else {
                        terminateError = "任务运行状态已变化（原运行 ${target.expectedRunId} 已变更），已取消改派。"
                    }
                },
            )
        }
    }

    confirmTerminateTarget?.let { target ->
        if (onTerminateRun != null) {
            val bindingValid =
                canTerminateKanbanRun(target.boardSlug, target.taskId, target.runId) &&
                    target.boardSlug == boardSlug &&
                    target.taskId == card.id &&
                    target.runId == card.activeRunId
            HermesConfirmDialog(
                title = "终止当前任务运行？",
                confirmLabel = if (terminating) "终止中…" else "确认终止",
                cancelLabel = "取消",
                impact = "将立即请求停止「$safeTitle」（看板：${target.boardSlug}，运行：${target.runId}）正在进行的执行，未完成的步骤不会自动恢复。",
                destructive = true,
                confirmEnabled = !terminating && bindingValid,
                onDismiss = { if (!terminating) confirmTerminateTarget = null },
                onConfirm = {
                    if (!bindingValid) {
                        confirmTerminateTarget = null
                        terminateError = "运行绑定已变化，请刷新后再核对"
                        return@HermesConfirmDialog
                    }
                    terminating = true
                    terminateError = null
                    scope.launch {
                        val res = onTerminateRun(target)
                        terminating = false
                        res
                            .onSuccess { confirmTerminateTarget = null }
                            .onFailure { err ->
                                confirmTerminateTarget = null
                                terminateError = sanitizeKanbanText(err.message.orEmpty()).ifBlank { "终止失败" }
                            }
                    }
                },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun KanbanTaskEditorSheet(
    boardSlug: String,
    sheetNonce: Int,
    initialDetail: KanbanTaskDetail?,
    authorizedBots: List<Pair<String, String>>,
    authorizedProfileSet: Set<String>,
    onSave: suspend (KanbanTaskWriteDraft) -> Result<Unit>,
    onDismiss: () -> Unit,
    initialDraft: KanbanTaskWriteDraft? = null,
    pendingCreates: List<KanbanPendingCreate> = emptyList(),
    retiredKeys: Set<String> = emptySet(),
    inspectingPendingKey: String? = null,
    verifyingBoard: Boolean = false,
    canRefreshBoard: Boolean = true,
    onRefreshBoard: (() -> Unit)? = null,
    onInspectPending: ((String?) -> Unit)? = null,
    onDraftChanged: ((KanbanTaskWriteDraft) -> Unit)? = null,
    onClearPendingCreate: ((String) -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val reducedMotion = rememberReducedMotion()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val sheetKey = listOf<Any?>(boardSlug, initialDetail?.card?.id, sheetNonce, inspectingPendingKey)
    val rawInitialPriority = initialDetail?.card?.priority ?: initialDraft?.priority ?: 0
    var title by remember(sheetKey) { mutableStateOf(initialDetail?.card?.title ?: initialDraft?.title.orEmpty()) }
    var body by remember(sheetKey) { mutableStateOf(initialDetail?.body ?: initialDraft?.body.orEmpty()) }
    var priority by remember(sheetKey) { mutableIntStateOf(rawInitialPriority.coerceIn(0, 3)) }
    var priorityTouched by remember(sheetKey) { mutableStateOf(false) }
    var assignee by remember(sheetKey) { mutableStateOf(initialDetail?.card?.assignee ?: initialDraft?.assignee) }
    var showAdvanced by remember(sheetKey) { mutableStateOf(false) }
    var modelOverride by remember(sheetKey) {
        mutableStateOf(initialDetail?.card?.modelOverride ?: initialDraft?.modelOverride.orEmpty())
    }
    var providerOverride by remember(sheetKey) {
        mutableStateOf(initialDetail?.card?.providerOverride ?: initialDraft?.providerOverride.orEmpty())
    }
    var reasoningEffort by remember(sheetKey) { mutableStateOf(initialDetail?.card?.reasoningEffort ?: initialDraft?.reasoningEffort) }
    var ownDraftKey by remember(sheetKey) {
        mutableStateOf(
            if (initialDetail == null) {
                initialDraft?.idempotencyKey?.takeIf { it.isNotBlank() && it !in retiredKeys } ?: Api.newIdempotencyKey()
            } else {
                ""
            },
        )
    }
    var saving by remember(sheetKey) { mutableStateOf(false) }
    var errorText by remember(sheetKey) { mutableStateOf<String?>(null) }

    val effectiveBody =
        if (initialDetail != null && body == initialDetail.body) {
            initialDetail.body
        } else {
            body.trim()
        }
    val effectivePriority =
        if (initialDetail != null && !priorityTouched) {
            rawInitialPriority
        } else {
            priority
        }
    val effectiveProvider =
        when {
            providerOverride.trim().isNotEmpty() -> providerOverride.trim()
            initialDetail != null && !initialDetail.card.providerOverride.isNullOrBlank() -> ""
            else -> null
        }
    val previewDraft =
        KanbanTaskWriteDraft(
            title = title.trim(),
            body = effectiveBody,
            status = initialDetail?.card?.status,
            assignee = assignee,
            priority = effectivePriority,
            modelOverride = modelOverride.trim().takeIf(String::isNotEmpty),
            providerOverride = effectiveProvider,
            reasoningEffort = reasoningEffort,
        )
    val matchingPending =
        if (initialDetail == null) pendingCreates.firstOrNull { previewDraft.matchesContent(it.draft) } else null
    val otherPendings =
        if (initialDetail == null) pendingCreates.filterNot { it.idempotencyKey == matchingPending?.idempotencyKey } else emptyList()
    val resolvedKey =
        if (initialDetail == null) {
            resolveNextKanbanDraftKey(
                currentKey = ownDraftKey,
                currentDraft = previewDraft,
                pendingCreates = pendingCreates,
                retiredKeys = retiredKeys,
            )
        } else {
            null
        }
    // Pin B's fresh key into state so dismissing A later NEVER reverts B back to A's retired key.
    LaunchedEffect(resolvedKey, matchingPending, retiredKeys) {
        if (initialDetail == null && matchingPending == null && resolvedKey != null && resolvedKey != ownDraftKey) {
            ownDraftKey = resolvedKey
        }
    }
    LaunchedEffect(
        sheetKey,
        title,
        body,
        priority,
        assignee,
        modelOverride,
        providerOverride,
        reasoningEffort,
        resolvedKey,
    ) {
        if (initialDetail == null && onDraftChanged != null) {
            onDraftChanged(previewDraft.copy(body = body, idempotencyKey = resolvedKey))
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!saving) onDismiss() },
        sheetState = sheetState,
        containerColor = scheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .imePadding()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                value = title,
                onValueChange = {
                    title = it
                    errorText = null
                },
                enabled = !saving,
                singleLine = true,
                label = { Text("任务标题") },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            )
            OutlinedTextField(
                value = body,
                onValueChange = {
                    body = it
                    errorText = null
                },
                enabled = !saving,
                minLines = 3,
                maxLines = 8,
                label = { Text("任务说明") },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            )

            Text(
                text =
                    if (initialDetail != null && rawInitialPriority > 3 && !priorityTouched) {
                        "优先级（当前：$rawInitialPriority，未修改将保持原值）"
                    } else {
                        "优先级"
                    },
                fontSize = 12.sp,
                color = scheme.onSurfaceVariant,
            )
            HermesSegmentedControl(
                options = listOf("普通", "中", "高", "紧急"),
                selectedIndex = priority,
                enabled = !saving,
                onSelect = {
                    priority = it
                    priorityTouched = true
                },
                modifier = Modifier.fillMaxWidth(),
            )

            if (authorizedBots.isNotEmpty()) {
                Text("指派 Bot", fontSize = 12.sp, color = scheme.onSurfaceVariant)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HermesFilterChip(
                        label = "未指派",
                        selected = assignee.isNullOrEmpty(),
                        enabled = !saving,
                        onClick = {
                            assignee = if (initialDetail != null && !initialDetail.card.assignee.isNullOrEmpty()) "" else null
                        },
                    )
                    authorizedBots.forEach { (profile, label) ->
                        HermesFilterChip(
                            label = label.ifBlank { profile },
                            selected = assignee == profile,
                            enabled = !saving,
                            leadingContent = { SmallAvatar(botKey = profile, size = 16.dp) },
                            onClick = { assignee = profile },
                        )
                    }
                }
            }

            HermesListRow(
                title = "模型与推理覆盖（可选）",
                subtitle = "按需指定模型或推理强度",
                trailingContent = {
                    AppIcon(
                        name = AppIconName.ChevronDown,
                        size = 16.dp,
                        tint = scheme.onSurfaceVariant,
                        modifier = Modifier.hermesChevron(open = showAdvanced, closedDegrees = 0f, openDegrees = 180f),
                    )
                },
                onClick = { showAdvanced = !showAdvanced },
            )
            AnimatedVisibility(
                visible = showAdvanced,
                enter = if (reducedMotion) EnterTransition.None else fadeIn(tween(160)) + expandVertically(tween(160)),
                exit = if (reducedMotion) ExitTransition.None else fadeOut(tween(140)) + shrinkVertically(tween(140)),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = modelOverride,
                        onValueChange = { modelOverride = it },
                        enabled = !saving,
                        singleLine = true,
                        label = { Text("模型覆盖（留空跟随默认）") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                    )
                    OutlinedTextField(
                        value = providerOverride,
                        onValueChange = { providerOverride = it },
                        enabled = !saving,
                        singleLine = true,
                        label = { Text("服务商覆盖（留空跟随默认）") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        HermesFilterChip(
                            label = "默认推理",
                            selected = reasoningEffort == null,
                            enabled = !saving,
                            onClick = { reasoningEffort = null },
                        )
                        listOf("low", "medium", "high", "xhigh").forEach { effort ->
                            HermesFilterChip(
                                label = reasoningEffortLabel(effort),
                                selected = reasoningEffort == effort,
                                enabled = !saving,
                                onClick = { reasoningEffort = effort },
                            )
                        }
                    }
                }
            }

            if (!errorText.isNullOrBlank()) {
                SettingsNoticeCard(text = errorText.orEmpty(), tone = HermesBadgeTone.Danger)
            }
            if (initialDetail == null && pendingCreates.isNotEmpty()) {
                val displayPendings = listOfNotNull(matchingPending) + otherPendings
                displayPendings.forEach { entry ->
                    val isCurrentMatch = entry.idempotencyKey == matchingPending?.idempotencyKey
                    val isInspecting = entry.idempotencyKey == inspectingPendingKey
                    SettingsNoticeCard(
                        text =
                            if (isCurrentMatch) {
                                entry.unknownMessage
                            } else {
                                "原待核对创建「${sanitizeKanbanText(entry.draft.title)}」已保留；当前修改将作为新任务草稿，不会覆盖原记录。"
                            },
                        tone = HermesBadgeTone.Warning,
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        HermesButton(
                            text = if (verifyingBoard) "核对中…" else "核对创建结果",
                            style = HermesButtonStyle.Tonal,
                            enabled = !saving && !verifyingBoard && canRefreshBoard,
                            onClick = {
                                onRefreshBoard?.invoke()
                                errorText = "正在读取最新看板状态，请等待刷新完成后再核对。"
                            },
                        )
                        if (onInspectPending != null) {
                            HermesButton(
                                text = if (isInspecting) "返回新草稿" else "查看并重试",
                                style = HermesButtonStyle.Text,
                                enabled = !saving,
                                onClick = { onInspectPending(if (isInspecting) null else entry.idempotencyKey) },
                            )
                        }
                        if (onClearPendingCreate != null) {
                            HermesButton(
                                text = "已核对",
                                style = HermesButtonStyle.Text,
                                enabled = !saving && !verifyingBoard && entry.verifiedAfterUnknown,
                                onClick = { onClearPendingCreate(entry.idempotencyKey) },
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesButton(
                    text = "取消",
                    onClick = onDismiss,
                    style = HermesButtonStyle.Tonal,
                    enabled = !saving,
                    modifier = Modifier.weight(1f),
                )
                val retryBlocked = matchingPending != null && (!matchingPending.verifiedAfterUnknown || verifyingBoard)
                val saveLabel =
                    when {
                        saving -> "保存中…"
                        matchingPending != null -> "重新提交"
                        otherPendings.isNotEmpty() -> "创建新任务"
                        initialDetail == null -> "创建任务"
                        else -> "保存修改"
                    }
                HermesButton(
                    text = saveLabel,
                    onClick = {
                        if (retryBlocked) return@HermesButton
                        val draft = previewDraft.copy(idempotencyKey = resolvedKey)
                        val validationErr = validateKanbanTaskDraft(draft, authorizedProfileSet)
                        if (validationErr != null) {
                            errorText = validationErr
                            return@HermesButton
                        }
                        saving = true
                        errorText = null
                        scope.launch {
                            val res = onSave(draft)
                            saving = false
                            res.onFailure { err ->
                                if ((err as? ApiException)?.maybeAccepted == true && initialDetail == null) {
                                    errorText = "请求结果未知，可能已在服务端创建，请先核对创建结果；等待看板刷新完成后再决定是否重试。"
                                } else {
                                    errorText = sanitizeKanbanText(err.message.orEmpty()).ifBlank { "保存失败" }
                                }
                            }
                        }
                    },
                    style = HermesButtonStyle.Primary,
                    enabled = !saving && title.isNotBlank() && !retryBlocked,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

private fun formatKanbanTimestamp(epochSec: Long): String {
    if (epochSec <= 0L) return ""
    return runCatching {
        DateTimeFormatter
            .ofPattern("MM-dd HH:mm")
            .withZone(ZoneId.systemDefault())
            .format(Instant.ofEpochSecond(epochSec))
    }.getOrDefault("")
}
