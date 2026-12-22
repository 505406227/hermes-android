package app.hermes.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONObject

private val legacyTruncateParamKeys =
    setOf(
        "confirm_truncate",
        "confirm_empty_truncate",
        "confirm_deep_truncate",
        "truncate_before_row_id",
        "truncate_before_message_id",
        "truncate_before_user_ordinal",
        "rebind_survivor_row_ids",
    )

@Immutable
internal data class InlineMessageEditPlan(
    val sessionId: String,
    val profile: String?,
    val targetRowId: Long?,
    val targetMessageUid: String?,
    val targetUserOrdinal: Int?,
    val originalText: String,
    val editedText: String,
    val subsequentTurnCount: Int = 0,
    val submissionId: String = Api.newIdempotencyKey(),
    val durableSession: Boolean = true,
) {
    val trimmedEdit: String get() = editedText.trim()
    val hasChanges: Boolean get() = trimmedEdit.isNotEmpty() && trimmedEdit != originalText.trim()
    val hasDurableAnchor: Boolean get() = targetRowId != null && targetRowId > 0L
}

@Immutable
internal data class CanonicalInlineEditSplit(
    val rewindMutationParams: JSONObject?,
    val submitParams: JSONObject,
)

internal sealed interface InlineEditValidation {
    data object Ready : InlineEditValidation

    data class Blocked(
        val issue: ControlIssue,
        val reason: String,
    ) : InlineEditValidation
}

internal fun validateInlineMessageEdit(
    plan: InlineMessageEditPlan,
    isRunning: Boolean,
    isReadOnly: Boolean,
    features: HermesFeatures,
): InlineEditValidation {
    if (isReadOnly) return InlineEditValidation.Blocked(ControlIssue.Denied, "当前会话为只读，无法原地编辑")
    if (isRunning) return InlineEditValidation.Blocked(ControlIssue.Busy, "请等待当前回复结束或停止后再编辑")
    if (!features.inlineEditTruncate) return InlineEditValidation.Blocked(ControlIssue.Unsupported, features.unavailable)
    if (plan.sessionId.isBlank()) return InlineEditValidation.Blocked(ControlIssue.NewSession, "请先发送首条消息后再编辑")
    if (plan.trimmedEdit.isEmpty()) return InlineEditValidation.Blocked(ControlIssue.Missing, "编辑内容不能为空")
    if (plan.durableSession && !plan.hasDurableAnchor) {
        return InlineEditValidation.Blocked(ControlIssue.Missing, "该消息尚未完成服务端落盘，请稍后再试")
    }
    if (!plan.durableSession && !plan.hasDurableAnchor && (plan.targetUserOrdinal == null || plan.targetUserOrdinal < 0)) {
        return InlineEditValidation.Blocked(ControlIssue.Missing, "缺少可定位的消息位置")
    }
    return InlineEditValidation.Ready
}

/**
 * Builds `prompt.submit` parameters carrying `truncate_before_*` for gateway in-place editing
 * (`tui_gateway/methods_prompt.py:333-448,826-833`).
 * Fail-closed: durable sessions MUST supply a positive `truncate_before_row_id` so edits can
 * never cut the wrong turn after compaction.
 */
internal fun buildInlineEditSubmitParams(plan: InlineMessageEditPlan): JSONObject {
    require(plan.sessionId.isNotBlank()) { "会话编号不能为空" }
    val cleanText = plan.trimmedEdit
    require(cleanText.isNotEmpty()) { "编辑内容不能为空" }
    require(plan.submissionId.isNotBlank()) { "submission_id 不能为空" }
    if (plan.durableSession) {
        require(plan.hasDurableAnchor) { "持久会话必须提供有效的 truncate_before_row_id" }
    } else {
        require(plan.hasDurableAnchor || (plan.targetUserOrdinal != null && plan.targetUserOrdinal >= 0)) {
            "缺少有效的截断锚点"
        }
    }
    return JSONObject().apply {
        put("session_id", plan.sessionId.trim())
        put("text", cleanText)
        put("submission_id", plan.submissionId)
        val cleanProfile = plan.profile?.trim()?.takeIf(String::isNotEmpty)
        if (cleanProfile != null) put("profile", cleanProfile)
        if (plan.hasDurableAnchor) {
            put("truncate_before_row_id", requireNotNull(plan.targetRowId))
        }
        val uid = plan.targetMessageUid?.trim()?.takeIf(String::isNotEmpty)
        if (uid != null) {
            put("truncate_before_message_id", uid)
        }
        if (plan.targetUserOrdinal != null && plan.targetUserOrdinal >= 0) {
            put("truncate_before_user_ordinal", plan.targetUserOrdinal)
        }
        if (plan.subsequentTurnCount > 0) {
            put("confirm_truncate", true)
        }
    }
}

/**
 * Mirrors Desktop `canonical-protocol.ts::splitRewindSubmit` and matches Android's
 * strict `sessionMutateAllowed` (`NativeProfileRoutes.kt:675-691`) and `prompt.submit`
 * SessionAuthority allowlists:
 * 1) Revision-fenced `session.mutate` (`operation="rewind"`, `payload.target_message_id = rowId`,
 *    with mandatory `request_id`, `expected_revision`, `expected_generation` and zero forbidden keys), and
 * 2) Clean `prompt.submit` stripped of legacy `truncate_*` and top-level `profile` keys.
 * Returns `null` when [params] contains no truncation keys.
 */
internal fun splitCanonicalRewindAndSubmit(
    params: JSONObject,
    expectedRevision: Long,
    expectedGeneration: Long,
    requestId: String = Api.newIdempotencyKey(),
): CanonicalInlineEditSplit? {
    val hasAnyTruncateKey = legacyTruncateParamKeys.any { params.has(it) }
    if (!hasAnyTruncateKey) return null
    require(expectedRevision >= 0L) { "expected_revision 必须为非负整数" }
    require(expectedGeneration >= 0L) { "expected_generation 必须为非负整数" }
    require(requestId.isNotBlank()) { "request_id 不能为空" }

    val cleanSubmit = JSONObject()
    val keys = params.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        if (key !in legacyTruncateParamKeys && key != "profile") {
            cleanSubmit.put(key, params.get(key))
        }
    }

    val rawRow = params.opt("truncate_before_row_id")
    val validRowId =
        when (rawRow) {
            is Long -> rawRow.takeIf { it > 0L }
            is Int -> rawRow.toLong().takeIf { it > 0L }
            else -> null
        }
    if (validRowId != null) {
        val sid = (params.opt("session_id") as? String)?.trim().orEmpty()
        require(sid.isNotEmpty()) { "缺少 session_id" }
        val rewind =
            JSONObject()
                .put("session_id", sid)
                .put("request_id", requestId.trim())
                .put("expected_revision", expectedRevision)
                .put("expected_generation", expectedGeneration)
                .put("operation", "rewind")
                .put("payload", JSONObject().put("target_message_id", validRowId))
        return CanonicalInlineEditSplit(rewindMutationParams = rewind, submitParams = cleanSubmit)
    }

    val hasAnchorAttempt =
        params.has("truncate_before_row_id") ||
            params.has("truncate_before_message_id") ||
            params.has("truncate_before_user_ordinal")
    if (hasAnchorAttempt) {
        throw IllegalArgumentException("消息尚未完成服务端落盘，无法执行安全截断，请稍后重试")
    }
    return CanonicalInlineEditSplit(rewindMutationParams = null, submitParams = cleanSubmit)
}

/**
 * Non-destructive alternative to inline edit: creates a sibling branch up through [throughRowId]
 * matching strict `sessionMutateAllowed` (`NativeProfileRoutes.kt:675-691`).
 */
internal fun buildBranchFromMessageParams(
    sessionId: String,
    throughRowId: Long,
    expectedRevision: Long,
    expectedGeneration: Long,
    requestId: String = Api.newIdempotencyKey(),
): JSONObject {
    require(sessionId.isNotBlank()) { "会话编号不能为空" }
    require(throughRowId > 0L) { "分支截断点 row_id 必须为正整数" }
    require(expectedRevision >= 0L) { "expected_revision 必须为非负整数" }
    require(expectedGeneration >= 0L) { "expected_generation 必须为非负整数" }
    require(requestId.isNotBlank()) { "request_id 不能为空" }
    return JSONObject()
        .put("session_id", sessionId.trim())
        .put("request_id", requestId.trim())
        .put("expected_revision", expectedRevision)
        .put("expected_generation", expectedGeneration)
        .put("operation", "branch")
        .put("payload", JSONObject().put("through_message_id", throughRowId))
}

// ============================================================================
// Sibling Branch Tree & BranchPicker (aligned with Desktop `session-branch-tree.ts`)
// ============================================================================

@Immutable
internal data class SessionBranchMeta(
    val sessionId: String,
    val profile: String = "default",
    val title: String = "",
    val parentSessionId: String? = null,
    val branchedFrom: String? = null,
    val resetFrom: String? = null,
    val lineageRootId: String? = null,
    val forkAfterRowId: Long? = null,
    val firstBranchMessage: String? = null,
    val lastActiveSec: Long = 0L,
    val startedAtSec: Long = 0L,
    val source: String = "gui",
    val isInternalChild: Boolean = false,
) {
    val recency: Long get() = if (lastActiveSec > 0L) lastActiveSec else startedAtSec
    val canonicalProfile: String get() = profile.trim().ifEmpty { "default" }
    val lineageKey: String get() = "$canonicalProfile::${lineageRootId?.trim()?.ifEmpty { sessionId } ?: sessionId}"
}

/**
 * Resolves the true fork parent ID matching Desktop `session-branch-tree.ts::forkParentId`.
 * Subagents, internal children, and `/new` rotations (`resetFrom != null`) are never nested as forks.
 */
internal fun forkParentId(session: SessionBranchMeta): String? {
    if (session.source == "subagent" || session.isInternalChild) return null
    if (!session.resetFrom.isNullOrBlank()) return null
    val branched = session.branchedFrom?.trim()
    if (!branched.isNullOrEmpty()) return branched
    return session.parentSessionId?.trim()?.takeIf(String::isNotEmpty)
}

/**
 * Collapses compression-rotated segments sharing one `(profile, lineageRootId)` onto their active tip
 * so compaction rotations are never surfaced as fake sibling branches.
 */
internal fun collapseCompressionLineages(sessions: List<SessionBranchMeta>): List<SessionBranchMeta> {
    if (sessions.size <= 1) return sessions
    val groups = LinkedHashMap<String, MutableList<SessionBranchMeta>>()
    for (session in sessions) {
        groups.getOrPut(session.lineageKey) { mutableListOf() }.add(session)
    }
    if (groups.size == sessions.size) return sessions

    val winners = LinkedHashSet<String>()
    for (group in groups.values) {
        val continuedIds = group.mapNotNullTo(HashSet()) { it.parentSessionId?.trim()?.takeIf(String::isNotEmpty) }
        var best = group.first()
        var bestScore = if (best.sessionId in continuedIds) Long.MIN_VALUE else maxOf(best.lastActiveSec, best.startedAtSec)
        for (index in 1 until group.size) {
            val candidate = group[index]
            val score = if (candidate.sessionId in continuedIds) Long.MIN_VALUE else maxOf(candidate.lastActiveSec, candidate.startedAtSec)
            if (score > bestScore) {
                best = candidate
                bestScore = score
            }
        }
        winners.add(best.sessionId)
    }
    return sessions.filter { it.sessionId in winners }
}

@Immutable
internal data class SiblingBranchGroup(
    val rootSessionId: String,
    val forkAnchorRowId: Long?,
    val branches: List<SessionBranchMeta>,
    val currentIndex: Int,
) {
    val totalCount: Int get() = branches.size
    val canSwitch: Boolean get() = branches.size > 1 && currentIndex in branches.indices
    val current: SessionBranchMeta? get() = branches.getOrNull(currentIndex)
    val hasPrevious: Boolean get() = canSwitch && currentIndex > 0
    val hasNext: Boolean get() = canSwitch && currentIndex < branches.lastIndex

    fun previousSibling(): SessionBranchMeta? = if (hasPrevious) branches[currentIndex - 1] else null

    fun nextSibling(): SessionBranchMeta? = if (hasNext) branches[currentIndex + 1] else null
}

/**
 * Resolves the sibling branch switcher group for [currentSessionId] within one profile's sessions.
 * Includes the shared parent (origin branch) plus all sibling forks (optionally narrowed to a specific
 * message anchor [forkAnchorRowId] when displayed inline on a branched message).
 */
internal fun resolveSiblingBranches(
    currentSessionId: String,
    allSessions: List<SessionBranchMeta>,
    forkAnchorRowId: Long? = null,
): SiblingBranchGroup? {
    val cleanId = currentSessionId.trim()
    if (cleanId.isEmpty() || allSessions.isEmpty()) return null

    val collapsed = collapseCompressionLineages(allSessions)
    val byId = LinkedHashMap<String, SessionBranchMeta>(collapsed.size * 2)
    for (session in collapsed) {
        byId[session.sessionId] = session
        session.lineageRootId?.trim()?.takeIf(String::isNotEmpty)?.let { byId.putIfAbsent(it, session) }
    }
    val survivorByLineage = collapsed.associateBy { it.lineageKey }
    for (raw in allSessions) {
        val survivor = survivorByLineage[raw.lineageKey] ?: continue
        byId.putIfAbsent(raw.sessionId, survivor)
    }

    val current = byId[cleanId] ?: return null
    val currentProfile = current.canonicalProfile
    val scoped = collapsed.filter { it.canonicalProfile == currentProfile }

    // Walk up fork parent chain (cycle-guarded) to determine the fork root or immediate sibling parent.
    val directParentId = forkParentId(current)?.let { parentId ->
        byId[parentId]?.takeIf { it.lineageKey != current.lineageKey }?.sessionId
    }
    val parentSession = directParentId?.let { byId[it] }
    val groupRoot = parentSession ?: current

    // Collect children forked from groupRoot (excluding compression siblings of the same lineage).
    val children =
        scoped
            .filter { candidate ->
                val p = forkParentId(candidate)?.let { byId[it] }
                p != null && p.sessionId == groupRoot.sessionId && candidate.lineageKey != groupRoot.lineageKey
            }.filter { candidate ->
                forkAnchorRowId == null || candidate.forkAfterRowId == null || candidate.forkAfterRowId == forkAnchorRowId
            }.sortedWith(compareBy<SessionBranchMeta> { it.startedAtSec }.thenBy { it.sessionId })

    val members =
        buildList {
            add(groupRoot)
            addAll(children)
        }.distinctBy { it.sessionId }

    val idx = members.indexOfFirst { it.sessionId == current.sessionId }
    if (idx < 0) return null
    return SiblingBranchGroup(
        rootSessionId = groupRoot.sessionId,
        forkAnchorRowId = forkAnchorRowId ?: current.forkAfterRowId,
        branches = members,
        currentIndex = idx,
    )
}

/**
 * Compact `< 2 / 3 >` BranchPicker pill for switching sibling forks directly from a branched message
 * or conversation header without leaving context.
 */
@Composable
internal fun BranchPickerBar(
    group: SiblingBranchGroup,
    onSelectBranch: (SessionBranchMeta) -> Unit,
    onOpenList: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (!group.canSwitch) return
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = CircleShape,
        color = scheme.surfaceContainerHigh,
        border = BorderStroke(0.5.dp, scheme.outlineVariant.copy(alpha = 0.6f)),
        modifier = modifier.testTag("branch-picker-bar"),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
        ) {
            HermesIconButton(
                icon = AppIconName.Back,
                contentDescription = "上一分支",
                compact = true,
                enabled = group.hasPrevious,
                glyphSize = 15.dp,
                onClick = { group.previousSibling()?.let(onSelectBranch) },
            )
            Row(
                modifier =
                    Modifier
                        .clip(CircleShape)
                        .clickable(enabled = onOpenList != null, role = Role.Button) { onOpenList?.invoke() }
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .semantics {
                            role = Role.Button
                            contentDescription = "当前第 ${group.currentIndex + 1} 个分支，共 ${group.totalCount} 个分支"
                        },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                AppIcon(AppIconName.Branch, size = 14.dp, tint = scheme.primary)
                Text(
                    text = "${group.currentIndex + 1} / ${group.totalCount}",
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    color = scheme.onSurface,
                    fontWeight = FontWeight.Medium,
                )
            }
            HermesIconButton(
                icon = AppIconName.ChevronRight,
                contentDescription = "下一分支",
                compact = true,
                enabled = group.hasNext,
                glyphSize = 15.dp,
                onClick = { group.nextSibling()?.let(onSelectBranch) },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SiblingBranchSwitcherSheet(
    group: SiblingBranchGroup,
    onSelectBranch: (SessionBranchMeta) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "切换同级分支",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                HermesTonalBadge(text = "${group.totalCount} 个分支", tone = HermesBadgeTone.Primary)
            }

            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                contentPadding = PaddingValues(vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(group.branches, key = { _, item -> item.sessionId }) { idx, branch ->
                    val selected = idx == group.currentIndex
                    HermesListRow(
                        title = branch.title.ifBlank { if (idx == 0) "主线会话" else "分支 #$idx" },
                        subtitle = branch.firstBranchMessage?.take(80)?.ifBlank { null },
                        selected = selected,
                        onClick = {
                            onSelectBranch(branch)
                            onDismiss()
                        },
                        leadingContent = {
                            AppIcon(
                                name = AppIconName.Branch,
                                size = 18.dp,
                                tint = if (selected) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
                            )
                        },
                        trailingContent =
                            if (selected) {
                                {
                                    AppIcon(AppIconName.Check, size = 18.dp, tint = scheme.onPrimaryContainer)
                                }
                            } else {
                                null
                            },
                    )
                }
            }
        }
    }
}

/**
 * Inline message edit card rendered directly on a user message bubble.
 * Offers both in-place edit (via `truncate_before_row_id` / canonical rewind+submit) and
 * a one-tap non-destructive "改为新建分支" escape hatch.
 */
@Composable
internal fun InlineMessageEditCard(
    initialText: String,
    subsequentTurnCount: Int,
    busy: Boolean = false,
    error: String? = null,
    onSubmitInPlace: (editedText: String) -> Unit,
    onBranchInstead: ((editedText: String) -> Unit)? = null,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    var draft by remember(initialText) { mutableStateOf(initialText) }
    val trimmed = draft.trim()
    val canSubmit = !busy && trimmed.isNotEmpty()

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = scheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, scheme.primary.copy(alpha = 0.4f)),
        modifier = modifier.fillMaxWidth().testTag("inline-message-edit-card"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text("原地修改这条提问") },
                minLines = 2,
                maxLines = 8,
                enabled = !busy,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().testTag("inline-edit-input"),
            )
            if (subsequentTurnCount > 0) {
                Text(
                    text = "原地提交会从这条消息重新生成（覆盖后续 $subsequentTurnCount 轮）；若想保留原对话，可点「新建分支」。",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!error.isNullOrBlank()) {
                SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Text,
                    enabled = !busy,
                    onClick = onCancel,
                )
                if (onBranchInstead != null) {
                    HermesButton(
                        text = "新建分支",
                        style = HermesButtonStyle.Tonal,
                        leadingIcon = AppIconName.Branch,
                        enabled = canSubmit,
                        onClick = { onBranchInstead(trimmed) },
                    )
                }
                HermesButton(
                    text = if (busy) "提交中" else "重新发送",
                    style = HermesButtonStyle.Primary,
                    enabled = canSubmit,
                    onClick = { onSubmitInPlace(trimmed) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
