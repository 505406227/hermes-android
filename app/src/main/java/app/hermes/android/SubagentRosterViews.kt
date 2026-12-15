package app.hermes.android

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.distinctUntilChanged
import java.util.Locale

@Immutable
internal data class SubagentThreadUiState(
    val open: Boolean = false,
    val messages: List<SessionMessage>? = null,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val hasMore: Boolean = false,
    val error: String? = null,
    val denied: Boolean = false,
)

@Immutable
internal data class ToolFullOutputUiState(
    val truncated: Boolean = false,
    val sizeHint: String? = null,
    val fullText: String? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val tooLarge: Boolean = false,
)

/** Defensive UI-layer filter so host directory paths never slip into Worktree badges. */
internal fun sanitizeWorktreeShortName(raw: String?): String? {
    val clean = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
    if ('/' in clean || '\\' in clean || ':' in clean || ".." in clean) return null
    return clean.take(64)
}

internal fun sanitizeWorktreeBranch(raw: String): String {
    val clean = raw.trim()
    if (clean.startsWith("/") || clean.startsWith("\\") || clean.contains(":\\")) return "工作分支"
    return clean.take(64).ifBlank { "工作分支" }
}

private fun formatElapsedDurationMs(ms: Long): String {
    val sec = (ms / 1000L).coerceAtLeast(0L)
    val m = sec / 60L
    val r = sec % 60L
    return String.format(Locale.US, "%d:%02d", m, r)
}

internal fun isSubagentStatusActive(status: String): Boolean = subStateOf(status) == SubState.RUNNING

/**
 * Derives the latest-round bottom subagent summary state from [timeline], active [live] turn,
 * and optional [roster].
 *
 * Lifecycle invariant (Wave 2 UX Spec §4.1):
 * - Only subagents belonging to the **latest** turn are surfaced.
 * - As soon as the user sends the next message (a trailing `user` message or a new `live` turn
 *   without subagents), returns `visible = false` so the previous round's subagent line vanishes.
 */
internal fun deriveSubagentBottomRoundState(
    timeline: List<SubagentTimelineMessage>,
    live: LiveTurn?,
    roster: List<SubagentRosterItem> = emptyList(),
    ownerSessionId: String? = null,
): SubagentBottomRoundState {
    val latestParts = collectLatestRoundSubagentParts(timeline, live)
    if (latestParts.isEmpty()) {
        return SubagentBottomRoundState(visible = false)
    }
    // subagent.roster groups tasks by the owning transcript, not the child transcript.
    val rosterById =
        if (ownerSessionId.isNullOrBlank()) {
            emptyMap()
        } else {
            roster.filter { it.sessionId == ownerSessionId }.associateBy { it.subagentId }
        }
    val entries =
        latestParts.map { part ->
            val match = rosterById[part.subagentId] ?: part.sourceSubagentId.takeIf { it.isNotBlank() }?.let(rosterById::get)
            val status =
                if (part.isTerminalSubagent()) part.status else match?.status?.takeIf { it.isNotBlank() } ?: part.status
            SubagentBottomRoundEntry(
                subagentId = part.subagentId,
                childSessionId = part.childSessionId?.takeIf { it.isNotBlank() && it != ownerSessionId },
                goal = part.goal.ifBlank { match?.goal.orEmpty() }.ifBlank { part.subagentId },
                status = status,
                toolCount = part.toolCount,
                model = part.model ?: match?.model,
            )
        }
    val activeCount = entries.count { isSubagentStatusActive(it.status) }
    return SubagentBottomRoundState(
        visible = true,
        activeCount = activeCount,
        totalCount = entries.size,
        entries = entries,
    )
}

internal fun collectLatestRoundSubagentParts(
    timeline: List<SubagentTimelineMessage>,
    live: LiveTurn?,
): List<Part.Subagent> {
    if (live != null) {
        return live.parts.filterIsInstance<Part.Subagent>().distinctBy { it.subagentId }
    }
    if (timeline.isEmpty()) return emptyList()
    // Walk backward from end up to (and stopping at) the last user message.
    val collected = mutableListOf<Part.Subagent>()
    for (idx in timeline.lastIndex downTo 0) {
        val msg = timeline[idx].message
        if (msg.role == "user") {
            // Trailing user message (user sent next prompt) -> previous round subagents vanish!
            break
        }
        val parts = msg.parts.filterIsInstance<Part.Subagent>()
        for (i in parts.lastIndex downTo 0) {
            collected.add(parts[i])
        }
    }
    return collected.asReversed().distinctBy { it.subagentId }
}

internal fun formatSubagentBottomRoundLabel(state: SubagentBottomRoundState): String {
    if (!state.visible || state.totalCount <= 0) return ""
    if (state.activeCount > 0) return "活跃子代理 ${state.activeCount}"
    val prefix = "子代理 ${state.totalCount}"
    val states = state.entries.map { subStateOf(it.status) }
    return when {
        SubState.FAILED in states -> "$prefix · 含失败"
        SubState.UNCONFIRMED in states || states.size != state.totalCount -> "$prefix · 状态待确认"
        SubState.QUEUED in states -> "$prefix · 排队中"
        SubState.INTERRUPTED in states -> "$prefix · 已中断"
        else -> "子代理已完成 ${state.totalCount}"
    }
}

internal fun resolveSubagentThreadTargetPart(
    entry: SubagentBottomRoundEntry,
    part: Part.Subagent?,
): Part.Subagent? {
    val resolvedChildId = entry.childSessionId?.takeIf(String::isNotBlank) ?: return null
    if (part != null) {
        if (part.subagentId != entry.subagentId || (!part.childSessionId.isNullOrBlank() && part.childSessionId != resolvedChildId)) {
            return null
        }
        return if (part.childSessionId == resolvedChildId) part else part.copy(childSessionId = resolvedChildId)
    }
    return Part.Subagent(
        subagentId = entry.subagentId,
        childSessionId = resolvedChildId,
        goal = entry.goal,
        taskIndex = 0,
        taskCount = 1,
        model = entry.model,
        status = entry.status,
        summary = "",
        preview = "",
        durationSeconds = 0.0,
        filesRead = emptyList(),
        filesWritten = emptyList(),
        inputTokens = 0,
        outputTokens = 0,
        costUsd = 0.0,
        outputTail = "",
        toolCount = entry.toolCount,
    )
}

internal fun shouldTriggerSubagentThreadLoad(existing: SubagentThreadUiState?): Boolean =
    existing == null || (existing.messages == null && !existing.loading)

/**
 * Strictly read-only v1.0.0 teammate wait status card (`bot_delivery.list`).
 * Red line: NEVER exposes cancel or `bot_relay.*` write actions, and never displays raw relay preview/error.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TeammateDeliveryWaitCard(
    waits: List<TeammateDeliveryWait>,
    onOpenTarget: ((TeammateDeliveryWait) -> Unit)? = null,
    nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    modifier: Modifier = Modifier,
) {
    if (waits.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val typography = MaterialTheme.typography
    val reducedMotion = rememberReducedMotion()
    val shape = RoundedCornerShape(16.dp)

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerHigh, shape)
                .border(BorderStroke(1.5.dp, semantic.waiting.copy(alpha = 0.55f)), shape)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (reducedMotion) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(semantic.waiting))
            } else {
                LoadingIndicator(modifier = Modifier.size(16.dp), color = semantic.waiting)
            }
            Text(
                text = "正在等待队友回复",
                style = typography.titleSmallEmphasized,
                color = scheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            HermesTonalBadge(
                text = "${waits.size} 位队友",
                tone = HermesBadgeTone.Waiting,
                tabular = true,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            waits.forEach { item ->
                val canJump = item.canNavigateToTarget && onOpenTarget != null
                val elapsed = item.sinceEpochSec?.takeIf { it > 0L }?.let { (nowEpochSec - it).coerceAtLeast(0L) }
                val stateLabel =
                    buildString {
                        val base =
                            when (item.state.lowercase()) {
                                "processing", "running", "working" -> "处理中"
                                "queued", "pending" -> "等待处理"
                                else -> "等待回复"
                            }
                        append(base)
                        if (elapsed != null && elapsed > 0L) {
                            append(" · ")
                            append(formatElapsedDurationMs(elapsed * 1000L))
                        }
                    }
                val title =
                    if (item.targetHandle.isNotBlank() && item.targetHandle != item.targetProfile) {
                        "${item.targetProfile} (@${item.targetHandle.removePrefix("@")})"
                    } else {
                        item.targetProfile.ifBlank { item.targetHandle.ifBlank { "队友 Bot" } }
                    }
                val detail = item.waitingOn?.takeIf(String::isNotBlank) ?: "跨 Bot 协作进行中"
                HermesListRow(
                    title = title,
                    subtitle = "$detail · $stateLabel",
                    leadingContent = { SmallAvatar(botKey = item.targetProfile, size = 28.dp) },
                    trailingContent =
                        if (canJump) {
                            { AppIcon(name = AppIconName.ChevronRight, size = 16.dp, tint = scheme.onSurfaceVariant) }
                        } else {
                            null
                        },
                    onClick = if (canJump) ({ onOpenTarget?.invoke(item) }) else null,
                )
            }
        }
    }
}

/**
 * Upgraded layer-3 subagent thread row: user (`指令`), assistant (`子任务`), and collapsible
 * single-line tool cards (`AppIconName.Tool` + `工具名 · 点开看结果`).
 */
@Composable
internal fun SubagentThreadMessageRow(
    p: Palette,
    message: SessionMessage,
) {
    val typography = MaterialTheme.typography
    val role = message.role.lowercase()
    if (role == "tool") {
        var expanded by remember(message.serverId, message.toolCallId, message.content) { mutableStateOf(false) }
        val toolTitle = message.toolName?.takeIf(String::isNotBlank) ?: "工具调用"
        val shape = RoundedCornerShape(10.dp)
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(p.surface, shape),
        ) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 40.dp)
                        .clickable(role = Role.Button, onClickLabel = if (expanded) "收起工具结果" else "展开工具结果") {
                            expanded = !expanded
                        }.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AppIcon(name = AppIconName.Tool, size = 14.dp, tint = p.ink2)
                Text(
                    text = if (expanded) toolTitle else "$toolTitle · 点开看结果",
                    style = typography.labelMedium,
                    color = p.ink2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                AppIcon(
                    name = AppIconName.ChevronRight,
                    size = 14.dp,
                    tint = p.ink2,
                    modifier = Modifier.hermesChevron(expanded),
                )
            }
            if (expanded) {
                Text(
                    text = sanitizeFreeTextHostPaths(message.content).ifBlank { "（无输出）" },
                    color = p.ink,
                    style = HermesCodeTextStyle,
                    modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
                )
            }
        }
        return
    }

    val (badgeLabel, badgeTone) =
        when (role) {
            "user" -> "指令" to HermesBadgeTone.Neutral
            "assistant" -> "子任务" to HermesBadgeTone.Primary
            "system" -> "系统" to HermesBadgeTone.Secondary
            else -> message.role to HermesBadgeTone.Neutral
        }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        HermesTonalBadge(text = badgeLabel, tone = badgeTone, tabular = false)
        Text(
            text = sanitizeFreeTextHostPaths(message.content),
            color = p.ink,
            fontSize = 13.5.sp,
            lineHeight = 20.sp,
        )
    }
}

internal fun subagentThreadMessageKeys(messages: List<SessionMessage>): List<String> {
    if (messages.isEmpty()) return emptyList()
    val rawKeys = messages.map(::subagentMessageBaseKey)
    val seenFromEnd = HashMap<String, Int>(messages.size)
    val result = arrayOfNulls<String>(messages.size)
    for (index in messages.lastIndex downTo 0) {
        val base = rawKeys[index]
        val occurrenceFromEnd = seenFromEnd[base] ?: 0
        seenFromEnd[base] = occurrenceFromEnd + 1
        result[index] = if (occurrenceFromEnd == 0) base else "$base#$occurrenceFromEnd"
    }
    return result.map { it.orEmpty() }
}

private fun subagentMessageBaseKey(message: SessionMessage): String {
    val sid = message.serverId
    if (sid != null) return "sid:$sid"
    val contentHash = stableFnv1a64(message.content)
    return buildString {
        append("msg:")
        append(message.role)
        append('|')
        append(message.toolCallId.orEmpty())
        append('|')
        append(message.toolName.orEmpty())
        append('|')
        append(message.timestamp.orEmpty())
        append('|')
        append(message.displayKind.orEmpty())
        append('|')
        append(message.content.length)
        append('|')
        append(contentHash.toULong().toString(16))
    }
}

private fun stableFnv1a64(text: String): Long {
    var hash = -3750763034362895579L // 0xcbf29ce484222325
    for (ch in text) {
        hash = hash xor ch.code.toLong()
        hash *= 1099511628211L // 0x100000001b3
    }
    return hash
}

internal const val SUBAGENT_LOAD_EARLIER_ITEM_KEY = "load-earlier"

internal data class SubagentScrollAnchor(
    val key: String,
    val offset: Int,
)

internal fun resolveSubagentListIndex(
    messageKeys: List<String>,
    anchorKey: String?,
    hasLoadEarlierHeader: Boolean,
): Int? {
    if (anchorKey.isNullOrBlank()) return null
    val messageIndex = messageKeys.indexOf(anchorKey)
    if (messageIndex < 0) return null
    return messageIndex + if (hasLoadEarlierHeader) 1 else 0
}

internal fun resolveVisibleSubagentAnchor(
    messageKeys: List<String>,
    firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffset: Int,
    hasLoadEarlierHeader: Boolean,
    visibleItemKeysAndOffsets: List<Pair<Any, Int>> = emptyList(),
): SubagentScrollAnchor? {
    if (visibleItemKeysAndOffsets.isNotEmpty()) {
        val firstMessage =
            visibleItemKeysAndOffsets.firstOrNull { (key, _) ->
                key is String && key != SUBAGENT_LOAD_EARLIER_ITEM_KEY
            }
        if (firstMessage != null) {
            val key = firstMessage.first as String
            val scrollOffset = (-firstMessage.second).coerceAtLeast(0)
            return SubagentScrollAnchor(key = key, offset = scrollOffset)
        }
    }
    val headerCount = if (hasLoadEarlierHeader) 1 else 0
    val messageIndex = (firstVisibleItemIndex - headerCount).coerceAtLeast(0)
    val key = messageKeys.getOrNull(messageIndex) ?: return null
    val offset = if (firstVisibleItemIndex < headerCount) 0 else firstVisibleItemScrollOffset.coerceAtLeast(0)
    return SubagentScrollAnchor(key = key, offset = offset)
}

internal fun computePrependedAnchorIndex(
    previousKeys: List<String>,
    newKeys: List<String>,
    anchorKey: String?,
    hasLoadEarlierHeader: Boolean,
): Int? {
    if (previousKeys.isEmpty() || newKeys.size <= previousKeys.size) return null
    val previousHead = previousKeys.first()
    val shiftedHead = newKeys.indexOf(previousHead)
    if (shiftedHead <= 0) return null
    val targetKey = anchorKey?.takeIf { it in newKeys } ?: previousHead
    return resolveSubagentListIndex(newKeys, targetKey, hasLoadEarlierHeader)
}

internal enum class SubagentInitialAnchorOutcome {
    ReadyToTrack,
    RestoredToTarget,
    PendingEarlierPage,
    TargetMissingConfirmed,
    WaitingForMessages,
}

@Immutable
internal data class SubagentInitialAnchorDecision(
    val outcome: SubagentInitialAnchorOutcome,
    val scrollToIndex: Int? = null,
    val restoredInitialAnchor: Boolean,
    val allowAnchorWriteBack: Boolean,
)

internal fun resolveSubagentInitialAnchorDecision(
    initialAnchorKey: String?,
    messageKeys: List<String>,
    hasLoadEarlierHeader: Boolean,
    hasMore: Boolean,
    alreadyRestored: Boolean,
    userInitiatedScroll: Boolean,
): SubagentInitialAnchorDecision {
    if (alreadyRestored || userInitiatedScroll || initialAnchorKey.isNullOrBlank()) {
        return SubagentInitialAnchorDecision(
            outcome = SubagentInitialAnchorOutcome.ReadyToTrack,
            scrollToIndex = null,
            restoredInitialAnchor = true,
            allowAnchorWriteBack = messageKeys.isNotEmpty(),
        )
    }
    if (messageKeys.isEmpty()) {
        return SubagentInitialAnchorDecision(
            outcome = SubagentInitialAnchorOutcome.WaitingForMessages,
            scrollToIndex = null,
            restoredInitialAnchor = false,
            allowAnchorWriteBack = false,
        )
    }
    val targetIndex = resolveSubagentListIndex(messageKeys, initialAnchorKey, hasLoadEarlierHeader)
    if (targetIndex != null) {
        return SubagentInitialAnchorDecision(
            outcome = SubagentInitialAnchorOutcome.RestoredToTarget,
            scrollToIndex = targetIndex,
            restoredInitialAnchor = true,
            allowAnchorWriteBack = true,
        )
    }
    if (hasMore) {
        return SubagentInitialAnchorDecision(
            outcome = SubagentInitialAnchorOutcome.PendingEarlierPage,
            scrollToIndex = null,
            restoredInitialAnchor = false,
            allowAnchorWriteBack = false,
        )
    }
    return SubagentInitialAnchorDecision(
        outcome = SubagentInitialAnchorOutcome.TargetMissingConfirmed,
        scrollToIndex = null,
        restoredInitialAnchor = true,
        allowAnchorWriteBack = true,
    )
}

internal fun shouldPersistSubagentVisibleAnchor(
    restoredInitialAnchor: Boolean,
    userInitiatedScroll: Boolean,
    keysSynced: Boolean,
    hasMessages: Boolean,
): Boolean = hasMessages && keysSynced && (restoredInitialAnchor || userInitiatedScroll)

internal enum class SubagentFullscreenBodyMode {
    Messages,
    Denied,
    UnavailableError,
}

@Immutable
internal data class SubagentFullscreenDisplayState(
    val mode: SubagentFullscreenBodyMode,
    val statusTitle: String,
    val statusDetail: String,
    val showMessages: Boolean,
    val showRefreshAction: Boolean,
    val showLoadEarlier: Boolean,
)

internal fun resolveSubagentFullscreenDisplayState(
    messageCount: Int,
    error: String?,
    denied: Boolean,
    running: Boolean,
    hasMore: Boolean,
    hasRefreshHandler: Boolean,
    hasLoadEarlierHandler: Boolean,
): SubagentFullscreenDisplayState {
    val cleanError = error?.trim()?.takeIf { it.isNotEmpty() }
    if (denied) {
        return SubagentFullscreenDisplayState(
            mode = SubagentFullscreenBodyMode.Denied,
            statusTitle = "无权查看此子任务记录",
            statusDetail = cleanError ?: "该子任务记录已失效或当前账号无访问权限，原有内容已清除。",
            showMessages = false,
            showRefreshAction = false,
            showLoadEarlier = false,
        )
    }
    if (messageCount <= 0 && cleanError != null) {
        return SubagentFullscreenDisplayState(
            mode = SubagentFullscreenBodyMode.UnavailableError,
            statusTitle = "暂时无法读取子任务记录",
            statusDetail = cleanError,
            showMessages = false,
            showRefreshAction = hasRefreshHandler,
            showLoadEarlier = false,
        )
    }
    return SubagentFullscreenDisplayState(
        mode = SubagentFullscreenBodyMode.Messages,
        statusTitle = "",
        statusDetail = cleanError.orEmpty(),
        showMessages = true,
        showRefreshAction = running && hasRefreshHandler,
        showLoadEarlier = hasMore && hasLoadEarlierHandler,
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SubagentThreadReader(
    p: Palette,
    title: String,
    summary: String,
    status: SubState,
    loading: Boolean,
    messages: List<SessionMessage>,
    running: Boolean,
    hasMore: Boolean,
    loadingMore: Boolean,
    onRefresh: (() -> Unit)?,
    onLoadEarlier: (() -> Unit)?,
    onDismiss: () -> Unit,
    initialAnchorKey: String? = null,
    initialAnchorOffset: Int = 0,
    onAnchorChanged: (String?, Int) -> Unit = { _, _ -> },
    error: String? = null,
    denied: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val displayState =
        resolveSubagentFullscreenDisplayState(
            messageCount = messages.size,
            error = error,
            denied = denied,
            running = running,
            hasMore = hasMore,
            hasRefreshHandler = onRefresh != null,
            hasLoadEarlierHandler = onLoadEarlier != null,
        )
    val visibleMessages = if (displayState.showMessages) messages else emptyList()
    val showLoadEarlier = displayState.showLoadEarlier
    val listState = rememberLazyListState()
    val keyedMessages =
        remember(visibleMessages) {
            val keys = subagentThreadMessageKeys(visibleMessages)
            visibleMessages.mapIndexed { index, msg -> keys[index] to msg }
        }
    val messageKeys = remember(keyedMessages) { keyedMessages.map { it.first } }
    val currentKeys by rememberUpdatedState(messageKeys)
    val currentHasHeader by rememberUpdatedState(showLoadEarlier)
    val currentOnAnchorChanged by rememberUpdatedState(onAnchorChanged)
    var restoredInitialAnchor by remember { mutableStateOf(false) }
    var userInitiatedScroll by remember { mutableStateOf(false) }
    var syncedKeys by remember { mutableStateOf<List<String>>(emptyList()) }
    var lastObservedAnchor by remember {
        mutableStateOf(
            initialAnchorKey?.takeIf(String::isNotBlank)?.let {
                SubagentScrollAnchor(it, initialAnchorOffset.coerceAtLeast(0))
            },
        )
    }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress && currentKeys.isNotEmpty() && syncedKeys == currentKeys }
            .collect { scrolling ->
                if (scrolling && !userInitiatedScroll) {
                    userInitiatedScroll = true
                    restoredInitialAnchor = true
                }
            }
    }

    LaunchedEffect(messageKeys, showLoadEarlier, hasMore) {
        if (!restoredInitialAnchor) {
            val decision =
                resolveSubagentInitialAnchorDecision(
                    initialAnchorKey = initialAnchorKey,
                    messageKeys = messageKeys,
                    hasLoadEarlierHeader = showLoadEarlier,
                    hasMore = hasMore,
                    alreadyRestored = restoredInitialAnchor,
                    userInitiatedScroll = userInitiatedScroll,
                )
            when (decision.outcome) {
                SubagentInitialAnchorOutcome.RestoredToTarget -> {
                    val targetIndex = decision.scrollToIndex
                    if (targetIndex != null && !initialAnchorKey.isNullOrBlank()) {
                        val safeOffset = initialAnchorOffset.coerceAtLeast(0)
                        listState.scrollToItem(targetIndex, safeOffset)
                        lastObservedAnchor = SubagentScrollAnchor(initialAnchorKey, safeOffset)
                    }
                    restoredInitialAnchor = true
                }
                SubagentInitialAnchorOutcome.ReadyToTrack,
                SubagentInitialAnchorOutcome.TargetMissingConfirmed,
                -> {
                    restoredInitialAnchor = true
                }
                SubagentInitialAnchorOutcome.PendingEarlierPage,
                SubagentInitialAnchorOutcome.WaitingForMessages,
                -> Unit
            }
            syncedKeys = messageKeys
            return@LaunchedEffect
        }
        val previous = syncedKeys
        val prependedIndex =
            computePrependedAnchorIndex(
                previousKeys = previous,
                newKeys = messageKeys,
                anchorKey = lastObservedAnchor?.key,
                hasLoadEarlierHeader = showLoadEarlier,
            )
        if (prependedIndex != null) {
            val safeOffset = (lastObservedAnchor?.offset ?: 0).coerceAtLeast(0)
            listState.scrollToItem(prependedIndex, safeOffset)
            val resolvedKey = lastObservedAnchor?.key?.takeIf { it in messageKeys } ?: previous.firstOrNull()
            if (resolvedKey != null) {
                lastObservedAnchor = SubagentScrollAnchor(resolvedKey, safeOffset)
                currentOnAnchorChanged(resolvedKey, safeOffset)
            }
        }
        syncedKeys = messageKeys
    }

    LaunchedEffect(listState) {
        snapshotFlow {
            if (!shouldPersistSubagentVisibleAnchor(
                    restoredInitialAnchor = restoredInitialAnchor,
                    userInitiatedScroll = userInitiatedScroll,
                    keysSynced = syncedKeys == currentKeys,
                    hasMessages = currentKeys.isNotEmpty(),
                )
            ) {
                null
            } else {
                val visible = listState.layoutInfo.visibleItemsInfo.map { info -> info.key to info.offset }
                resolveVisibleSubagentAnchor(
                    messageKeys = currentKeys,
                    firstVisibleItemIndex = listState.firstVisibleItemIndex,
                    firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset,
                    hasLoadEarlierHeader = currentHasHeader,
                    visibleItemKeysAndOffsets = visible,
                )
            }
        }.distinctUntilChanged().collect { anchor ->
            if (anchor != null) {
                lastObservedAnchor = anchor
                currentOnAnchorChanged(anchor.key, anchor.offset)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (shouldPersistSubagentVisibleAnchor(
                    restoredInitialAnchor = restoredInitialAnchor,
                    userInitiatedScroll = userInitiatedScroll,
                    keysSynced = syncedKeys == currentKeys,
                    hasMessages = currentKeys.isNotEmpty(),
                )
            ) {
                val visible = listState.layoutInfo.visibleItemsInfo.map { info -> info.key to info.offset }
                val latest =
                    resolveVisibleSubagentAnchor(
                        messageKeys = currentKeys,
                        firstVisibleItemIndex = listState.firstVisibleItemIndex,
                        firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset,
                        hasLoadEarlierHeader = currentHasHeader,
                        visibleItemKeysAndOffsets = visible,
                    ) ?: lastObservedAnchor
                if (latest != null) {
                    currentOnAnchorChanged(latest.key, latest.offset)
                }
            }
        }
    }

    Column(
        Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            HermesIconButton(AppIconName.Back, "返回子代理记录", onClick = onDismiss)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title.ifBlank { "子任务过程" },
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitle =
                    when (displayState.mode) {
                        SubagentFullscreenBodyMode.Denied -> "访问受限或已失效"
                        SubagentFullscreenBodyMode.UnavailableError -> "当前不可用"
                        SubagentFullscreenBodyMode.Messages -> when {
                        loading -> "读取中…"
                        visibleMessages.isEmpty() -> status.label
                        else -> "${status.label} · ${visibleMessages.size} 条记录"
                    }
                    }
                Text(
                    text = subtitle,
                    style = typography.labelSmall.tabular(),
                    color = scheme.onSurfaceVariant,
                )
            }
            if (displayState.showRefreshAction && onRefresh != null) {
                HermesIconButton(
                    icon = AppIconName.Refresh,
                    contentDescription = "刷新子任务过程",
                    compact = true,
                    onClick = onRefresh,
                )
            }
        }
        if (displayState.showMessages && visibleMessages.isEmpty()) {
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (loading) androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
                androidx.compose.foundation.text.selection.SelectionContainer {
                    Text(summary, style = typography.bodyMedium, color = scheme.onSurface)
                }
            }
        } else if (!displayState.showMessages) {
            val isDenied = displayState.mode == SubagentFullscreenBodyMode.Denied
            val cardShape = RoundedCornerShape(16.dp)
            val containerColor = if (isDenied) scheme.errorContainer else scheme.surfaceContainerHigh
            val titleColor = if (isDenied) scheme.onErrorContainer else scheme.onSurface
            val detailColor = if (isDenied) scheme.onErrorContainer else scheme.onSurfaceVariant
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp)
                            .clip(cardShape)
                            .background(containerColor, cardShape)
                            .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(text = displayState.statusTitle, style = typography.titleSmallEmphasized, color = titleColor)
                    Text(text = displayState.statusDetail, style = typography.bodySmall, color = detailColor)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!isDenied && onRefresh != null) {
                            HermesButton(
                                text = "重试",
                                style = HermesButtonStyle.Tonal,
                                onClick = onRefresh,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        HermesButton(
                            text = "关闭",
                            style = HermesButtonStyle.Tonal,
                            onClick = onDismiss,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        } else {
            if (displayState.statusDetail.isNotEmpty()) {
                SettingsNoticeCard(text = displayState.statusDetail, tone = HermesBadgeTone.Danger)
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (showLoadEarlier && onLoadEarlier != null) {
                    item(key = SUBAGENT_LOAD_EARLIER_ITEM_KEY) {
                        HermesButton(
                            text = if (loadingMore) "加载中" else "加载更早",
                            style = HermesButtonStyle.Text,
                            enabled = !loadingMore,
                            onClick = onLoadEarlier,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                items(keyedMessages, key = { it.first }) { (_, message) ->
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(scheme.surfaceContainerLow)
                                .padding(12.dp),
                    ) {
                        SubagentThreadMessageRow(p = p, message = message)
                    }
                }
                if (summary.isNotBlank() && summary != title && visibleMessages.none { it.content == summary }) {
                    item(key = "local-agent-summary") {
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            Text(summary, style = typography.bodySmall, color = scheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}
