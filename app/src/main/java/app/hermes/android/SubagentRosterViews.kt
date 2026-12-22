package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.distinctUntilChanged
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

@Immutable
internal data class SubagentThreadUiState(
    val open: Boolean = false,
    val messages: List<SessionMessage>? = null,
    val loading: Boolean = false,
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
    existing == null || (!existing.denied && !existing.loading && (existing.messages == null || existing.hasMore))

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
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
                HermesListRow(
                    title = title,
                    subtitle = stateLabel,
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
        val toolTitle = message.toolName?.takeIf(String::isNotBlank) ?: "工具"
        val output = remember(message.content) { sanitizeFreeTextHostPaths(message.content) }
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
                        .heightIn(min = 48.dp)
                        .clickable(enabled = output.isNotBlank(), role = Role.Button, onClickLabel = if (expanded) "收起工具结果" else "展开工具结果") {
                            expanded = !expanded
                        }.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AppIcon(name = AppIconName.Tool, size = 14.dp, tint = p.ink2)
                Text(
                    text = toolTitle,
                    style = typography.labelMedium,
                    color = p.ink2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (output.isNotBlank()) {
                    AppIcon(
                        name = AppIconName.ChevronRight,
                        size = 14.dp,
                        tint = p.ink2,
                        modifier = Modifier.hermesChevron(expanded),
                    )
                }
            }
            if (expanded) {
                Text(
                    text = output,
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

internal data class SubagentScrollAnchor(
    val key: String,
    val offset: Int,
)

internal fun resolveSubagentListIndex(
    messageKeys: List<String>,
    anchorKey: String?,
): Int? {
    if (anchorKey.isNullOrBlank()) return null
    val messageIndex = messageKeys.indexOf(anchorKey)
    if (messageIndex < 0) return null
    return messageIndex
}

internal fun resolveVisibleSubagentAnchor(
    messageKeys: List<String>,
    firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffset: Int,
    visibleItemKeysAndOffsets: List<Pair<Any, Int>> = emptyList(),
): SubagentScrollAnchor? {
    if (visibleItemKeysAndOffsets.isNotEmpty()) {
        val firstMessage =
            visibleItemKeysAndOffsets.firstOrNull { (key, _) ->
                key is String && key in messageKeys
            }
        if (firstMessage != null) {
            val key = firstMessage.first as String
            val scrollOffset = (-firstMessage.second).coerceAtLeast(0)
            return SubagentScrollAnchor(key = key, offset = scrollOffset)
        }
    }
    val key = messageKeys.getOrNull(firstVisibleItemIndex) ?: return null
    return SubagentScrollAnchor(key, firstVisibleItemScrollOffset.coerceAtLeast(0))
}

internal fun computePrependedAnchorIndex(
    previousKeys: List<String>,
    newKeys: List<String>,
    anchorKey: String?,
): Int? {
    if (previousKeys.isEmpty() || newKeys.size <= previousKeys.size) return null
    val previousHead = previousKeys.first()
    val shiftedHead = newKeys.indexOf(previousHead)
    if (shiftedHead <= 0) return null
    val targetKey = anchorKey?.takeIf { it in newKeys } ?: previousHead
    return resolveSubagentListIndex(newKeys, targetKey)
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
    val targetIndex = resolveSubagentListIndex(messageKeys, initialAnchorKey)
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
    val showMessages: Boolean,
    val showRefreshAction: Boolean,
)

internal fun resolveSubagentFullscreenDisplayState(
    messageCount: Int,
    error: String?,
    denied: Boolean,
    running: Boolean,
    hasRefreshHandler: Boolean,
): SubagentFullscreenDisplayState {
    if (denied) {
        return SubagentFullscreenDisplayState(
            mode = SubagentFullscreenBodyMode.Denied,
            statusTitle = "无法查看这项任务",
            showMessages = false,
            showRefreshAction = false,
        )
    }
    if (messageCount <= 0 && !error.isNullOrBlank()) {
        return SubagentFullscreenDisplayState(
            mode = SubagentFullscreenBodyMode.UnavailableError,
            statusTitle = "暂时无法读取记录",
            showMessages = false,
            showRefreshAction = hasRefreshHandler,
        )
    }
    return SubagentFullscreenDisplayState(
        mode = SubagentFullscreenBodyMode.Messages,
        statusTitle = "",
        showMessages = true,
        showRefreshAction = (running || !error.isNullOrBlank()) && hasRefreshHandler,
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
    onRefresh: (() -> Unit)?,
    onDismiss: () -> Unit,
    initialAnchorKey: String? = null,
    initialAnchorOffset: Int = 0,
    onAnchorChanged: (String?, Int) -> Unit = { _, _ -> },
    error: String? = null,
    denied: Boolean = false,
    onSteer: ((String) -> Unit)? = null,
    onInterrupt: (() -> Unit)? = null,
    interventionBusy: Boolean = false,
    interventionFeedback: String? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val displayState =
        resolveSubagentFullscreenDisplayState(
            messageCount = messages.size,
            error = error,
            denied = denied,
            running = running,
            hasRefreshHandler = onRefresh != null,
        )
    val visibleMessages = if (displayState.showMessages) messages else emptyList()
    val listState = rememberLazyListState()
    val keyedMessages =
        remember(visibleMessages) {
            val keys = subagentThreadMessageKeys(visibleMessages)
            visibleMessages.mapIndexed { index, msg -> keys[index] to msg }
        }
    val messageKeys = remember(keyedMessages) { keyedMessages.map { it.first } }
    val currentKeys by rememberUpdatedState(messageKeys)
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

    LaunchedEffect(messageKeys, hasMore) {
        if (!restoredInitialAnchor) {
            val decision =
                resolveSubagentInitialAnchorDecision(
                    initialAnchorKey = initialAnchorKey,
                    messageKeys = messageKeys,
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
                if (displayState.showMessages) {
                    Text(status.label, style = typography.labelSmall, color = scheme.onSurfaceVariant)
                }
            }
        }
        if (!displayState.showMessages) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(displayState.statusTitle, style = typography.bodyMedium, color = scheme.onSurfaceVariant)
                    if (displayState.showRefreshAction && onRefresh != null) {
                        HermesButton(text = "重试", style = HermesButtonStyle.Text, onClick = onRefresh)
                    }
                }
            }
            return@Column
        }
        RefreshableContent(
            refreshing = loading,
            onRefresh = onRefresh.takeIf { displayState.showRefreshAction },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            if (visibleMessages.isEmpty()) {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (loading && summary.isBlank()) ResponseWaitingDots(p, description = "读取任务")
                    if (summary.isNotBlank()) {
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            Text(summary, style = typography.bodyMedium, color = scheme.onSurface)
                        }
                    }
                }
                return@RefreshableContent
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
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
        if (running && (onSteer != null || onInterrupt != null)) {
            SubagentInterventionBar(
                busy = interventionBusy,
                feedback = interventionFeedback,
                onSteer = onSteer,
                onInterrupt = onInterrupt,
            )
        }
    }
}

internal enum class SubagentSteerStatus(
    val wire: String,
    val label: String,
) {
    QUEUED("queued", "已加入子代理引导队列"),
    REJECTED("rejected", "子代理已结束或不再接受引导"),
}

@Immutable
internal data class SubagentSteerOutcome(
    val status: SubagentSteerStatus,
    val subagentId: String,
    val text: String,
)

@Immutable
internal data class SubagentInterruptOutcome(
    val found: Boolean,
    val subagentId: String,
)

internal enum class ProcessKillStatus(
    val wire: String,
    val label: String,
) {
    KILLED("killed", "已终止"),
    ALREADY_EXITED("already_exited", "已提前退出"),
    NOT_FOUND("not_found", "未找到该进程"),
    ERROR("error", "终止失败"),
}

@Immutable
internal data class BackgroundProcessEntry(
    val sessionId: String,
    val processId: String,
    val command: String,
    val cwdShortName: String? = null,
    val pid: Int? = null,
    val ownerTaskId: String? = null,
    val startedAt: String? = null,
    val uptimeSeconds: Int? = null,
    val status: String = "running",
    val outputPreview: String = "",
    val outputTail: String? = null,
    val exitCode: Int? = null,
    val completionReason: String? = null,
    val detached: Boolean = false,
) {
    val isRunning: Boolean get() = status.lowercase() in setOf("running", "starting", "active")
}

@Immutable
internal data class ProcessStopOutcome(
    val killed: Int,
    val delegations: Int = 0,
)

@Immutable
internal data class ProcessKillOutcome(
    val status: ProcessKillStatus,
    val processId: String,
    val command: String? = null,
    val exitCode: Int? = null,
    val error: String? = null,
)

/**
 * Canonical Hermes `v1.0.8` JSON-RPC controller for subagent steering/interruption and
 * background process inspection/termination (`subagent.steer`, `subagent.interrupt`,
 * `subagent.tail`, `process.list`, `process.stop`, `process.kill`).
 */
internal class SubagentControlClient(
    private val call: suspend (profile: String, method: String, params: JSONObject) -> JSONObject,
) {
    suspend fun steerSubagent(
        profile: String,
        sessionId: String,
        subagentId: String,
        text: String,
    ): SubagentSteerOutcome {
        val cleanSession = sessionId.trim()
        val cleanSubagent = subagentId.trim()
        val cleanText = text.trim()
        require(cleanSession.isNotEmpty()) { "会话 ID 不能为空" }
        require(cleanSubagent.isNotEmpty()) { "子代理 ID 不能为空" }
        require(cleanText.isNotEmpty()) { "请输入引导指令内容" }
        val params =
            JSONObject()
                .put("session_id", cleanSession)
                .put("profile", profile)
                .put("subagent_id", cleanSubagent)
                .put("text", cleanText)
        val result = call(profile, "subagent.steer", params)
        val statusWire = (result.opt("status") as? String)?.trim()?.lowercase().orEmpty()
        val status =
            SubagentSteerStatus.entries.firstOrNull { it.wire == statusWire }
                ?: throw ApiException("子代理引导回执状态无效", 502)
        return SubagentSteerOutcome(
            status = status,
            subagentId = (result.opt("subagent_id") as? String)?.takeIf(String::isNotBlank) ?: cleanSubagent,
            text = (result.opt("text") as? String).orEmpty().ifBlank { cleanText },
        )
    }

    suspend fun interruptSubagent(
        profile: String,
        sessionId: String,
        subagentId: String,
    ): SubagentInterruptOutcome {
        val cleanSession = sessionId.trim()
        val cleanSubagent = subagentId.trim()
        require(cleanSession.isNotEmpty()) { "会话 ID 不能为空" }
        require(cleanSubagent.isNotEmpty()) { "子代理 ID 不能为空" }
        val params =
            JSONObject()
                .put("session_id", cleanSession)
                .put("profile", profile)
                .put("subagent_id", cleanSubagent)
        val result = call(profile, "subagent.interrupt", params)
        return SubagentInterruptOutcome(
            found = result.optBoolean("found", false),
            subagentId = (result.opt("subagent_id") as? String)?.takeIf(String::isNotBlank) ?: cleanSubagent,
        )
    }

    suspend fun tailSubagent(
        profile: String,
        sessionId: String,
        subagentId: String,
    ): SubagentTailSnapshot {
        val cleanSession = sessionId.trim()
        val cleanSubagent = subagentId.trim()
        require(cleanSession.isNotEmpty() && cleanSubagent.isNotEmpty())
        val params =
            JSONObject()
                .put("session_id", cleanSession)
                .put("profile", profile)
                .put("subagent_id", cleanSubagent)
        val result = call(profile, "subagent.tail", params)
        val text = sanitizeFreeTextHostPaths((result.opt("text") as? String) ?: (result.opt("output") as? String).orEmpty())
        return SubagentTailSnapshot(
            subagentId = cleanSubagent,
            available = result.optBoolean("available", text.isNotEmpty()),
            text = text,
            truncated = result.optBoolean("truncated", false),
        )
    }

    suspend fun listProcesses(
        profile: String,
        sessionId: String,
    ): List<BackgroundProcessEntry> {
        val cleanSession = sessionId.trim()
        require(cleanSession.isNotEmpty()) { "会话 ID 不能为空" }
        val params =
            JSONObject()
                .put("session_id", cleanSession)
                .put("profile", profile)
        val result = call(profile, "process.list", params)
        val rows = result.optJSONArray("processes") ?: JSONArray()
        return buildList {
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val procId =
                    (row.opt("process_id") as? String)?.trim()?.takeIf(String::isNotEmpty)
                        ?: (row.opt("session_id") as? String)?.trim()?.takeIf(String::isNotEmpty)
                        ?: continue
                val rawCwd = (row.opt("cwd") as? String)?.trim()?.takeIf(String::isNotEmpty)
                val cwdShort =
                    rawCwd?.substringAfterLast('/')?.substringAfterLast('\\')?.let(::sanitizeWorktreeShortName)
                add(
                    BackgroundProcessEntry(
                        sessionId = (row.opt("session_id") as? String)?.trim().orEmpty().ifBlank { cleanSession },
                        processId = procId,
                        command = sanitizeFreeTextHostPaths((row.opt("command") as? String).orEmpty()),
                        cwdShortName = cwdShort,
                        pid = (row.opt("pid") as? Number)?.toInt(),
                        ownerTaskId = (row.opt("owner_task_id") as? String)?.takeIf(String::isNotBlank),
                        startedAt = (row.opt("started_at") as? String)?.takeIf(String::isNotBlank),
                        uptimeSeconds = (row.opt("uptime_seconds") as? Number)?.toInt(),
                        status = (row.opt("status") as? String)?.takeIf(String::isNotBlank) ?: "running",
                        outputPreview = sanitizeFreeTextHostPaths((row.opt("output_preview") as? String).orEmpty()),
                        outputTail = (row.opt("output_tail") as? String)?.let(::sanitizeFreeTextHostPaths),
                        exitCode = (row.opt("exit_code") as? Number)?.toInt(),
                        completionReason = (row.opt("completion_reason") as? String)?.takeIf(String::isNotBlank),
                        detached = row.optBoolean("detached", false),
                    ),
                )
            }
        }
    }

    suspend fun stopProcesses(
        profile: String,
        sessionId: String? = null,
    ): ProcessStopOutcome {
        val params = JSONObject().put("profile", profile)
        sessionId?.trim()?.takeIf(String::isNotEmpty)?.let { params.put("session_id", it) }
        val result = call(profile, "process.stop", params)
        return ProcessStopOutcome(
            killed = (result.opt("killed") as? Number)?.toInt()?.coerceAtLeast(0) ?: 0,
            delegations = (result.opt("delegations") as? Number)?.toInt()?.coerceAtLeast(0) ?: 0,
        )
    }

    suspend fun killProcess(
        profile: String,
        sessionId: String,
        processId: String,
    ): ProcessKillOutcome {
        val cleanSession = sessionId.trim()
        val cleanProcess = processId.trim()
        require(cleanSession.isNotEmpty()) { "会话 ID 不能为空" }
        require(cleanProcess.isNotEmpty()) { "进程 ID 不能为空" }
        val params =
            JSONObject()
                .put("session_id", cleanSession)
                .put("process_id", cleanProcess)
                .put("profile", profile)
        val result = call(profile, "process.kill", params)
        val wire = (result.opt("status") as? String)?.trim()?.lowercase().orEmpty()
        val status = ProcessKillStatus.entries.firstOrNull { it.wire == wire } ?: ProcessKillStatus.ERROR
        return ProcessKillOutcome(
            status = status,
            processId = cleanProcess,
            command = (result.opt("command") as? String)?.let(::sanitizeFreeTextHostPaths),
            exitCode = (result.opt("exit_code") as? Number)?.toInt(),
            error = (result.opt("error") as? String)?.let(::sanitizeFreeTextHostPaths),
        )
    }
}

@Composable
internal fun SubagentInterventionBar(
    busy: Boolean,
    feedback: String?,
    onSteer: ((String) -> Unit)?,
    onInterrupt: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    var draft by rememberSaveable { mutableStateOf("") }
    var confirmInterrupt by remember { mutableStateOf(false) }
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(10.dp)
                .testTag("subagent-intervention-bar"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!feedback.isNullOrBlank()) {
            Text(
                text = feedback,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (onSteer != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    enabled = !busy,
                    placeholder = { Text("向运行中的子代理发送引导...") },
                    singleLine = true,
                    modifier = Modifier.weight(1f).testTag("subagent-steer-input"),
                )
                HermesButton(
                    text = "引导",
                    enabled = !busy && draft.isNotBlank(),
                    style = HermesButtonStyle.Primary,
                    onClick = {
                        val text = draft.trim()
                        if (text.isNotEmpty()) {
                            onSteer(text)
                            draft = ""
                        }
                    },
                    modifier = Modifier.testTag("subagent-steer-send"),
                )
            }
        }
        if (onInterrupt != null) {
            HermesButton(
                text = "中断子代理",
                enabled = !busy,
                style = HermesButtonStyle.Danger,
                leadingIcon = AppIconName.Stop,
                onClick = { confirmInterrupt = true },
                modifier = Modifier.fillMaxWidth().testTag("subagent-interrupt-btn"),
            )
        }
    }
    if (confirmInterrupt && onInterrupt != null) {
        AlertDialog(
            onDismissRequest = { confirmInterrupt = false },
            title = { Text("中断此子代理？") },
            text = { Text("将请求立即停止该子代理当前执行，已产生的工具副作用不会自动回滚。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmInterrupt = false
                        onInterrupt()
                    },
                ) { Text("确认中断") }
            },
            dismissButton = { TextButton(onClick = { confirmInterrupt = false }) { Text("取消") } },
        )
    }
}

@Composable
internal fun BackgroundProcessControlList(
    processes: List<BackgroundProcessEntry>,
    busy: Boolean = false,
    onKillProcess: ((BackgroundProcessEntry) -> Unit)? = null,
    onStopAllProcesses: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (processes.isEmpty()) return
    var confirmKill by remember { mutableStateOf<BackgroundProcessEntry?>(null) }
    var confirmStopAll by remember { mutableStateOf(false) }
    val runningCount = processes.count { it.isRunning }
    Column(
        modifier = modifier.fillMaxWidth().testTag("background-process-list"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SettingsSectionHeader("后台进程 ($runningCount 运行中)")
            if (runningCount > 0 && onStopAllProcesses != null) {
                HermesButton(
                    text = "全部停止",
                    style = HermesButtonStyle.Danger,
                    enabled = !busy,
                    onClick = { confirmStopAll = true },
                )
            }
        }
        SettingsSegmentedGroup {
            processes.forEachIndexed { index, proc ->
                val subtitle =
                    listOfNotNull(
                        if (proc.isRunning) "运行中" else "已结束${proc.exitCode?.let { " (exit $it)" }.orEmpty()}",
                        proc.uptimeSeconds?.takeIf { it > 0 }?.let { formatElapsedDurationMs(it * 1000L) },
                        proc.cwdShortName,
                        proc.outputPreview.takeIf(String::isNotBlank)?.take(80),
                    ).joinToString(" · ")
                HermesListRow(
                    title = proc.command.ifBlank { proc.processId },
                    subtitle = subtitle,
                    icon = AppIconName.Terminal,
                    modifier = Modifier.hermesSegmentedCard(index, processes.size),
                    trailingContent = {
                        if (proc.isRunning && onKillProcess != null) {
                            HermesIconButton(
                                icon = AppIconName.Stop,
                                contentDescription = "终止后台进程",
                                compact = true,
                                enabled = !busy,
                                onClick = { confirmKill = proc },
                            )
                        } else {
                            HermesTonalBadge(
                                text = if (proc.isRunning) "运行" else "已停",
                                tone = if (proc.isRunning) HermesBadgeTone.Primary else HermesBadgeTone.Neutral,
                                tabular = false,
                            )
                        }
                    },
                )
            }
        }
    }
    confirmKill?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmKill = null },
            title = { Text("终止后台进程？") },
            text = { Text(target.command.ifBlank { target.processId }) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmKill = null
                        onKillProcess?.invoke(target)
                    },
                ) { Text("确认终止") }
            },
            dismissButton = { TextButton(onClick = { confirmKill = null }) { Text("取消") } },
        )
    }
    if (confirmStopAll && onStopAllProcesses != null) {
        AlertDialog(
            onDismissRequest = { confirmStopAll = false },
            title = { Text("停止全部后台进程？") },
            text = { Text("将通过 process.stop 终止当前会话下所有运行中的后台任务。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmStopAll = false
                        onStopAllProcesses()
                    },
                ) { Text("确认停止") }
            },
            dismissButton = { TextButton(onClick = { confirmStopAll = false }) { Text("取消") } },
        )
    }
}
