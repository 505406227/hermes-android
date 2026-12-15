package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.roundToInt

/** 打字机节奏：16ms 一帧，基础 1 字 / 32ms ≈ 31 字/秒 */
private const val TICK_MS = 16L
private const val BASE_CHAR_MS = 32f

/** 积压追赶窗口 ≈ 20 帧 ≈ 320ms */
private const val CATCH_UP_FRAMES = 20f

/** 流式阶段单帧最多补 10 字 */
private const val MAX_STEP = 10

/** 结束后剩余量分 12 帧（约 190ms，300ms 以内）线性倾泻完 */
private const val FLUSH_FRAMES = 12

/** 冷启动恢复已保存的阅读位置时，最多向前补拉的历史页数上限 */
private const val MAX_RESTORE_PAGES = 6

// Use the same first line for the completed reply and its actions so the transcript stays put during persistence.
private fun Modifier.replyActionLine(): Modifier = padding(top = 2.dp).heightIn(min = 32.dp)

// ============================================================================
// 聊天页：极简消息流 + 底部子代理两级就地展开 + 最底无标题审批卡 + 输入区
// ============================================================================

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ChatScreen(
    p: Palette,
    session: SessionState,
    hint: String?,
    allowHistory: Boolean = true,
    allowChat: Boolean = true,
    allowAttachments: Boolean = true,
    modifier: Modifier = Modifier,
    loadScope: CoroutineScope,
    loadPage: suspend (String, Int) -> HistoryPage?,
    onSend: (String) -> Unit,
    onStop: (LiveTurn) -> Unit,
    queue: ComposerQueue,
    queueActions: ComposerQueueActions,
    attachmentIntake: AttachmentIntake,
    references: ConversationReferences? = null,
    onInsertInquiry: ((ScheduledInquiry) -> Unit)? = null,
    onSendDroppedPhoto: suspend (SessionState, ComposerAttachment) -> Boolean,
    onBranch: (ChatMsg) -> Unit,
    locationSharingRoom: HostedGroupRoom? = null,
    forkingRow: Long? = null,
    sourceRowToReveal: Long? = null,
    onSourceRevealed: () -> Unit = {},
    promptToReveal: InboxTarget.Prompt? = null,
    onPromptRevealed: () -> Unit = {},
    displayChoice: TranscriptDisplayChoice = LocalTranscriptDisplay.current,
    cachedMatch: ChatMsg? = null,
    runningInput: RunningInput = RunningInput.Queue,
    onApproval: (LiveTurn, Part.Approval, String) -> Unit,
    onClarify: (LiveTurn, Part.Clarify, Boolean) -> Unit,
    onRetry: () -> Unit,
    onRetryHistory: () -> Unit,
    onTogglePart: (SubagentTimelineMessage, Int) -> Unit,
    onSettled: (LiveTurn) -> Unit,
    groupTimeline: (@Composable (Modifier) -> Unit)? = null,
    onWorkgroupProposal: ((ChatMsg, WorkgroupProposal) -> Unit)? = null,
    assistantProfile: String? = session.botProfile,
    transcriptRequest: TranscriptRequest? = null,
    sharing: TranscriptSharing? = null,
    onCloseTranscriptTool: () -> Unit = {},
    onQuote: (String) -> Boolean = session::appendToDraft,
    onSchedulePrompt: ((String) -> Unit)? = null,
    groupHistory: HostedGroupHistory? = null,
    onSaveTemplate: ((String) -> Unit)? = null,
    onKeep: ((ChatMsg, String, UserBubbleAttachment?) -> Unit)? = null,
    onRevealGroupEvent: (String) -> Unit = {},
    resultInbox: ResultInboxStore? = null,
    unreadResults: List<TaskResult> = emptyList(),
    readState: MessageReadState? = null,
    phoneAssistAccount: DashboardAccount? = null,
    minimal: Boolean = false,
    subagentThreads: Map<String, SubagentThreadUiState> = emptyMap(),
    onToggleSubagentThread: ((Part.Subagent) -> Unit)? = null,
    onRetrySubagentThread: ((Part.Subagent) -> Unit)? = null,
    onRefreshSubagentThread: ((Part.Subagent) -> Unit)? = null,
    onLoadEarlierSubagentThread: ((Part.Subagent) -> Unit)? = null,
    subagentScrollAnchor: ((Part.Subagent) -> Pair<String?, Int>)? = null,
    onSubagentScrollAnchorChanged: ((Part.Subagent, String?, Int) -> Unit)? = null,
    toolFullOutputs: Map<String, ToolFullOutputUiState> = emptyMap(),
    onLoadToolFullOutput: ((Part.Tool) -> Unit)? = null,
    subagentRoster: List<SubagentRosterItem> = emptyList(),
    worktrees: List<SafeWorktreeItem> = emptyList(),
    teammateWaits: List<TeammateDeliveryWait> = emptyList(),
    onOpenTeammateTarget: ((TeammateDeliveryWait) -> Unit)? = null,
    messageAttachments: (ChatMsg) -> List<UserBubbleAttachment> = { msg -> userBubbleAttachmentsFromNames(msg.attachmentNames) },
    canEditResend: Boolean = false,
    onEditResend: ((ChatMsg, String) -> Unit)? = null,
    onUndoLastTurn: (() -> Unit)? = null,
    onPrefillDraft: ((String) -> Unit)? = null,
    canRegenerateLast: Boolean = false,
    regenerateBusy: Boolean = false,
    onRegenerateLast: ((ChatMsg) -> Unit)? = null,
    contextSummary: SessionContextSummary? = null,
    onOpenContextUsage: (() -> Unit)? = null,
    onCompactContext: (() -> Unit)? = null,
    compactingContext: Boolean = false,
    sessionChoices: SessionChoiceControls? = null,
    onOpenModelParameters: (() -> Unit)? = null,
    onToggleFastMode: (() -> Unit)? = null,
    externalChannelLabel: String? = null,
    btwExchanges: List<BtwExchange> = emptyList(),
    onDismissBtw: ((String) -> Unit)? = null,
    onSendBtw: ((String) -> Unit)? = null,
    slashCapabilities: SlashCommandCapabilities? = null,
    onSlashCommand: ((SlashCommandSpec) -> Unit)? = null,
    pendingRewindRecovery: PendingRewindRecovery? = null,
    onRestorePendingRewind: (() -> Unit)? = null,
    onCheckPendingRewindProgress: (() -> Unit)? = null,
    onBringBackPendingRewindDraft: (() -> Unit)? = null,
    onDismissPendingRewind: (() -> Unit)? = null,
    serverQueueHeld: Boolean = false,
    serverQueueCount: Int = 0,
    serverQueueReason: String = "",
    serverQueueResuming: Boolean = false,
    serverQueueError: String? = null,
    onResumeServerQueue: (() -> Unit)? = null,
    moaProgress: MoaTurnProgress = MoaTurnProgress(),
    moaReferencesByRowId: Map<Long, List<MoaReferenceOutput>> = emptyMap(),
    moaAggregatorByRowId: Map<Long, String> = emptyMap(),
    reactionsByRowId: Map<Long, List<MessageReactionItem>> = emptyMap(),
    pendingReactionByRowId: Map<Long, String> = emptyMap(),
    allowReactions: Boolean = false,
    onToggleReaction: ((rowId: Long, emoji: String?) -> Unit)? = null,
    backgroundTasks: List<BackgroundTaskItem> = emptyList(),
    onDismissBackgroundTask: ((String) -> Unit)? = null,
    onSendBackground: ((String) -> Unit)? = null,
    onDispatchSafeWorkflow: ((name: String, arg: String) -> Unit)? = null,
    handoffPlatforms: List<String> = emptyList(),
    handoffBusy: Boolean = false,
    handoffError: String? = null,
    onConfirmHandoff: ((platform: String) -> Unit)? = null,
    availableHeight: Dp = Dp.Infinity,
    onComposerFocusChanged: ((Boolean) -> Unit)? = null,
    voiceAction: VoiceCaptureAction? = null,
    voiceState: VoiceDictationState = VoiceDictationState.Idle,
    onCancelVoiceRecording: (() -> Unit)? = null,
    onFinishVoiceRecording: (() -> Unit)? = null,
    onRetryVoiceTranscribe: (() -> Unit)? = null,
    onDiscardVoiceFailed: (() -> Unit)? = null,
    mentionCandidates: List<BotMentionCandidate> = emptyList(),
    onSpeakReply: ((ChatMsg, String) -> Unit)? = null,
    externalPreviews: Map<String, ExternalIssuePreviewData> = emptyMap(),
    onRequestExternalPreview: ((ExternalPreviewRef) -> Unit)? = null,
    onOpenBranches: (() -> Unit)? = null,
) {
    val fillReply = PhoneAssist.rememberReplyFiller(phoneAssistAccount.takeUnless { minimal || !allowHistory || !allowChat })
    val messages = if (allowHistory) session.displayHistory else emptyList()
    val live = if (allowHistory && !session.previewUnavailable) session.live else null
    val forkPreview = if (allowHistory) session.forkPreview else emptyList()
    val subagentTurns = if (allowHistory && !session.previewUnavailable) session.retainedSubagents else emptyList()
    val visibleCachedMatch = if (allowHistory && !session.previewUnavailable) cachedMatch else null
    val liveAdmission = live?.native?.admissionId
    val liveNotice = live?.native?.delegationNoticeMessage(live.startedAt)
    val watchStatus = session.subagentWatchStatus
    val confirmedTargets = session.confirmedSubagentTargets
    var earlierReplyUnavailable by remember(session) { mutableStateOf(false) }
    val showUnanchored = session.noMore || session.historyError != null || earlierReplyUnavailable
    val waitingForSubagentHistory =
        messages.isEmpty() && !showUnanchored && session.appliedHistory == null && subagentTurns.any { it.parentFinished }
    val childTimeline =
        remember(messages, subagentTurns, liveAdmission, watchStatus, confirmedTargets, visibleCachedMatch, liveNotice, showUnanchored) {
            subagentTimelineMessages(
                messages,
                subagentTurns,
                liveAdmission,
                observationUnconfirmed = watchStatus != null && watchStatus != NativeSubagentWatchStatus.Following,
                confirmedTargets = confirmedTargets,
                showUnanchored = showUnanchored,
            ).withLiveDelegationNotice(liveNotice).withSearchMatch(visibleCachedMatch)
        }
    val timeline = remember(forkPreview, childTimeline) { if (forkPreview.isEmpty()) childTimeline else forkPreview + childTimeline }
    val folds = rememberProcessFolds(displayChoice, timeline, live)
    val historyError =
        if (!allowHistory) {
            REVOKED_BOT_HISTORY_ERROR
        } else {
            session.historyError ?: "当前回合尚未同步，可以重新连接".takeIf {
                session.directoryNeedsAttach && !session.directoryOpening
            }
        }
    val scrollState = rememberScrollState()
    val reading = remember(session) { ChatReadingLayout() }
    ResultReading(resultInbox, unreadResults, reading, scrollState)
    val switchFade = rememberSwitchFade(session.key)
    val requestedSource by rememberUpdatedState(sourceRowToReveal)
    val clearSourceRequest by rememberUpdatedState(onSourceRevealed)
    val clearPromptRequest by rememberUpdatedState(onPromptRevealed)

    var localContextSheetOpen by remember(session.key) { mutableStateOf(false) }
    var btwModeActive by remember(session.key) { mutableStateOf(false) }
    var undoDialogOpen by remember(session.key) { mutableStateOf(false) }
    var rewindSheetOpen by remember(session.key) { mutableStateOf(false) }
    var handoffDialogOpen by remember(session.key) { mutableStateOf(false) }
    var handoffSubmittedWhileOpen by remember(session.key) { mutableStateOf(false) }
    var editingUserTarget by remember(session.key) { mutableStateOf<Pair<ChatMsg, Int>?>(null) }
    var moaSheetTarget by remember(session.key) { mutableStateOf<Pair<List<MoaReferenceOutput>, String>?>(null) }

    LaunchedEffect(handoffDialogOpen, handoffBusy, handoffError, handoffSubmittedWhileOpen) {
        if (handoffDialogOpen && handoffSubmittedWhileOpen && !handoffBusy) {
            handoffSubmittedWhileOpen = false
            if (handoffError == null) {
                handoffDialogOpen = false
            }
        }
    }

    val openContextSheet: (() -> Unit)? =
        when {
            onOpenContextUsage != null -> onOpenContextUsage
            contextSummary != null -> ({ localContextSheetOpen = true })
            else -> null
        }

    val worktreeBySubagent =
        remember(worktrees) {
            worktrees.mapNotNull { wt -> wt.subagentId?.let { id -> id to wt.branch } }.toMap()
        }

    val latestRoundSubagentParts =
        remember(timeline, live, live?.parts) {
            collectLatestRoundSubagentParts(timeline, live)
        }
    val latestRoundSubagentPartsById =
        remember(latestRoundSubagentParts) {
            latestRoundSubagentParts.associateBy { it.subagentId }
        }
    val bottomRoundSubagentState =
        remember(timeline, live, live?.parts, subagentRoster, session.historySessionId) {
            deriveSubagentBottomRoundState(timeline, live, subagentRoster, session.historySessionId)
        }

    val density = LocalDensity.current
    val nearBottomPx = with(density) { 8.dp.roundToPx() }
    val leavePx = with(density) { 48.dp.roundToPx() }
    val footerPaddingPx = with(density) { 16.dp.roundToPx() }

    val following = remember(session) { mutableStateOf(session.readingPosition == null && sourceRowToReveal == null) }
    var openingReply by remember(session) {
        mutableStateOf(following.value && live == null && (session.historySessionId != null || subagentTurns.any { it.parentFinished }))
    }
    val end = remember(timeline, openingReply) { if (openingReply) timeline.reopenedEnd() else ReopenedTranscriptEnd.Latest }
    val currentEnd by rememberUpdatedState(end)
    var pendingJump by remember { mutableStateOf(false) }
    var userMovedScroll by remember(session) { mutableStateOf(false) }
    val currentTimeline by rememberUpdatedState(timeline)

    fun holdReadingPosition() {
        userMovedScroll = true
        reading.capture(scrollState.value, scrollState.viewportSize)?.let {
            openingReply = false
            following.value = false
            session.readingPosition = it
        }
    }

    fun userScrolled(direction: Float) {
        if (direction == 0f || scrollState.viewportSize <= 0 || scrollState.maxValue == Int.MAX_VALUE) return
        userMovedScroll = true
        openingReply = false
        if (requestedSource != null) clearSourceRequest()
        val d = scrollState.maxValue - scrollState.value
        when {
            d > leavePx || (direction > 0f && d > nearBottomPx) -> following.value = false
            direction < 0f && d <= nearBottomPx -> following.value = true
        }
        if (following.value) {
            session.readingPosition = null
        } else {
            reading.capture(scrollState.value, scrollState.viewportSize)?.let { session.readingPosition = it }
        }
    }

    fun stick() {
        if (!following.value || requestedSource != null) return
        if (scrollState.isScrollInProgress) return
        if (scrollState.viewportSize <= 0) return
        val max = scrollState.maxValue
        if (max <= 0 || max == Int.MAX_VALUE) return
        val tail = currentEnd
        val target =
            if (openingReply && session.live == null && tail is ReopenedTranscriptEnd.Reply) {
                val bottom = reading.rowBottom(tail.rowId) ?: return
                (bottom + footerPaddingPx - scrollState.viewportSize).coerceIn(0, max)
            } else {
                max
            }
        scrollState.dispatchRawDelta((target - scrollState.value).toFloat())
    }

    val connection =
        remember(scrollState, leavePx, nearBottomPx) {
            object : NestedScrollConnection {
                override fun onPostScroll(
                    consumed: Offset,
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    userScrolled(consumed.y)
                    return Offset.Zero
                }
            }
        }

    fun jumpToBottom() {
        userMovedScroll = true
        openingReply = false
        if (requestedSource != null) clearSourceRequest()
        session.readingPosition = null
        following.value = true
        if (scrollState.isScrollInProgress) {
            pendingJump = true
            return
        }
        stick()
    }

    LaunchedEffect(Unit) {
        snapshotFlow {
            val marks = if (openingReply && currentEnd is ReopenedTranscriptEnd.Reply) reading.revision else 0
            Triple(scrollState.maxValue, scrollState.viewportSize, marks)
        }.collect { stick() }
    }

    LaunchedEffect(live) {
        val turn = live ?: return@LaunchedEffect
        snapshotFlow { turn.displayedPartIndex to turn.displayedChars }.collect { stick() }
    }

    LaunchedEffect(Unit) {
        snapshotFlow { scrollState.isScrollInProgress }.collect { inProgress ->
            if (!inProgress) {
                if (pendingJump) {
                    pendingJump = false
                    following.value = true
                    stick()
                } else if (following.value) {
                    stick()
                }
            }
        }
    }

    val reducedMotion = rememberReducedMotion()
    val isReducedMotion by rememberUpdatedState(reducedMotion)
    LaunchedEffect(live) {
        val turn = live ?: return@LaunchedEffect
        stick()
        try {
            var framesLeft = FLUSH_FRAMES
            var baseAcc = 0f
            while (turn.backlog > 0 || !turn.finished) {
                if (isReducedMotion) {
                    snapshotFlow { Triple(turn.backlog, turn.finished, isReducedMotion) }.first { (backlog, finished, reduced) ->
                        if (!reduced) return@first true
                        if (backlog > 0) turn.advance(backlog)
                        finished && turn.backlog <= 0
                    }
                    if (turn.finished && turn.backlog <= 0) break
                    continue
                }
                if (turn.backlog > 0) {
                    val step =
                        if (turn.finished) {
                            val per = (turn.backlog + framesLeft - 1) / framesLeft
                            framesLeft = (framesLeft - 1).coerceAtLeast(1)
                            per.coerceAtLeast(1)
                        } else {
                            baseAcc += TICK_MS.toFloat() / BASE_CHAR_MS
                            val base = baseAcc.toInt()
                            if (base > 0) baseAcc -= base
                            val adaptive = ceil(turn.backlog / CATCH_UP_FRAMES).toInt()
                            maxOf(base, adaptive, 1).coerceAtMost(MAX_STEP)
                        }
                    turn.advance(step)
                    if (turn.finished && turn.backlog <= 0) break
                }
                delay(TICK_MS)
            }
        } finally {
            if (turn.finished) onSettled(turn)
        }
    }

    suspend fun loadMore(): Boolean {
        if (!allowHistory || session.forkPreview.isNotEmpty() || (session.showingPreview && !session.awaitingEarlierReply)) return false
        val sid = session.historySessionId?.takeIf { it.isNotBlank() } ?: return false
        val epoch = session.historyEpoch
        val inserted =
            runLoadMore(
                host = session,
                fetch = { offset -> loadPage(sid, offset).takeIf { session.historyEpoch == epoch && session.historySessionId == sid } },
                merge = { older, cur -> mergeOlder(mapHistory(older), cur) },
                stillValid = { session.historyEpoch == epoch && session.historySessionId == sid },
                stillOwnsLock = { session.historyEpoch == epoch },
                onEvictHidden = { evicted ->
                    if (session.cachedPreview.isNotEmpty()) {
                        session.cachedPreview =
                            session.cachedPreview.filterNot { item -> item.serverId != null && item.serverId in evicted }
                    }
                },
            )
        if (session.historyEpoch != epoch) return false
        if (inserted || session.noMore) {
            earlierReplyUnavailable = false
            if (session.awaitingEarlierReply && (session.noMore || session.messages.any { it.replyBodyForActions() != null })) {
                session.awaitingEarlierReply = false
                session.cachedPreview = emptyList()
            }
        }
        return inserted
    }

    // A cached notice may arrive before its page. Keep displaying it, but wait for the server's
    // offset before deciding whether to fetch earlier replies. A retry can still supply that page.
    val confirmedEnd =
        when {
            !allowHistory || session.previewUnavailable || session.historyError != null -> null
            session.awaitingHistory || forkPreview.isNotEmpty() -> null
            session.awaitingEarlierReply -> ReopenedTranscriptEnd.EarlierPage
            else -> end
        }
    LaunchedEffect(session, openingReply, confirmedEnd, session.serverLoaded, live, sourceRowToReveal) {
        if (!openingReply) return@LaunchedEffect
        if (live != null || sourceRowToReveal != null) {
            openingReply = false
        } else {
            when (confirmedEnd) {
                ReopenedTranscriptEnd.Latest -> openingReply = false
                ReopenedTranscriptEnd.EarlierPage -> {
                    if (session.noMore) {
                        openingReply = false
                    } else {
                        val before = session.messages.firstNotNullOfOrNull { it.serverId }
                        val inserted = loadScope.async { loadMore() }.await()
                        val oldest = session.messages.firstNotNullOfOrNull { it.serverId }
                        if (!inserted || (!session.noMore && (oldest == null || oldest == before))) {
                            earlierReplyUnavailable = !session.noMore
                            openingReply = false
                        }
                    }
                }
                null, is ReopenedTranscriptEnd.Reply -> Unit
            }
        }
        stick()
    }

    LaunchedEffect(session, reading) {
        snapshotFlow { Triple(reading.revision, scrollState.maxValue, scrollState.isScrollInProgress) }.collect { (_, max, moving) ->
            if (moving || following.value || requestedSource != null || max == Int.MAX_VALUE) return@collect
            val wanted = session.readingPosition?.let(reading::restore) ?: return@collect
            scrollState.dispatchRawDelta((wanted.coerceIn(0, max) - scrollState.value).toFloat())
        }
    }
    LaunchedEffect(
        session,
        reading,
        allowHistory,
        session.historyError == null,
        userMovedScroll,
        following.value,
        requestedSource != null,
    ) {
        val initialPosition = session.readingPosition ?: return@LaunchedEffect
        if (!allowHistory || following.value || userMovedScroll) return@LaunchedEffect
        if (requestedSource != null || session.historyError != null) return@LaunchedEffect

        fun stillRestoring(): Boolean =
            !userMovedScroll &&
                !following.value &&
                requestedSource == null &&
                session.readingPosition === initialPosition

        fun jumpToRestored(wanted: Int) {
            val max = scrollState.maxValue
            if (max != Int.MAX_VALUE && !scrollState.isScrollInProgress) {
                scrollState.dispatchRawDelta((wanted.coerceIn(0, max) - scrollState.value).toFloat())
            }
        }

        suspend fun awaitTimelineLayout(): Boolean {
            if (currentTimeline.isEmpty() && session.messages.isEmpty()) return true
            snapshotFlow {
                !stillRestoring() ||
                    (
                        currentTimeline.isNotEmpty() &&
                            scrollState.viewportSize > 0 &&
                            scrollState.maxValue != Int.MAX_VALUE &&
                            reading.revision > 0
                    )
            }.first { it }
            if (!stillRestoring()) return false
            withFrameNanos { }
            withFrameNanos { }
            return stillRestoring()
        }

        snapshotFlow {
            if (!stillRestoring()) return@snapshotFlow true
            val waitingInitialHistory =
                session.messages.isEmpty() &&
                    session.appliedHistory == null &&
                    (session.showingPreview || session.awaitingHistory)
            val loading =
                !session.noMore &&
                    (
                        session.historyRetrying ||
                            session.loadingMore ||
                            session.directoryOpening ||
                            waitingInitialHistory
                    )
            !loading || session.historyError != null
        }.first { it }
        if (!stillRestoring() || session.historyError != null) return@LaunchedEffect

        if (!awaitTimelineLayout()) return@LaunchedEffect
        reading.restore(initialPosition)?.let {
            jumpToRestored(it)
            return@LaunchedEffect
        }

        var pagesLoaded = 0
        var loadStopped = false
        while (pagesLoaded < MAX_RESTORE_PAGES && !session.noMore) {
            if (!stillRestoring()) return@LaunchedEffect
            if (session.historyError != null) {
                loadStopped = true
                break
            }
            if (session.historyRetrying || session.loadingMore || session.directoryOpening) {
                snapshotFlow {
                    !stillRestoring() ||
                        (!session.historyRetrying && !session.loadingMore && !session.directoryOpening)
                }.first { it }
                if (!stillRestoring()) return@LaunchedEffect
                if (session.noMore) break
            }
            val beforeLoaded = session.serverLoaded
            val inserted = loadMore()
            if (!stillRestoring()) return@LaunchedEffect
            if (session.historyError != null) {
                loadStopped = true
                break
            }
            if (!inserted && session.serverLoaded <= beforeLoaded) {
                if (!session.noMore) loadStopped = true
                break
            }
            pagesLoaded++
            withFrameNanos { }
            withFrameNanos { }
            if (!stillRestoring()) return@LaunchedEffect
            reading.restore(initialPosition)?.let {
                jumpToRestored(it)
                return@LaunchedEffect
            }
        }

        if (!awaitTimelineLayout()) return@LaunchedEffect
        reading.restore(initialPosition)?.let {
            jumpToRestored(it)
            return@LaunchedEffect
        }
        if (!loadStopped && session.historyError == null && session.noMore) {
            session.readingPosition = null
            following.value = true
            stick()
        }
    }
    LaunchedEffect(session, sourceRowToReveal, allowHistory) {
        val id = sourceRowToReveal ?: return@LaunchedEffect
        if (!allowHistory) {
            clearSourceRequest()
            return@LaunchedEffect
        }
        following.value = false
        pendingJump = false
        while (visibleCachedMatch?.serverId != id && session.messages.none { it.serverId == id } && !session.noMore) {
            if (session.historyRetrying || session.loadingMore || session.directoryOpening) {
                snapshotFlow { !session.historyRetrying && !session.loadingMore && !session.directoryOpening }.first { it }
            }
            if (session.messages.any { it.serverId == id } || session.noMore) break
            val old = session.serverLoaded
            loadMore()
            if (session.serverLoaded <= old) break
        }
        if (visibleCachedMatch?.serverId == id || session.messages.any { it.serverId == id }) {
            val top =
                snapshotFlow {
                    reading.revision
                    if (scrollState.maxValue == Int.MAX_VALUE || scrollState.viewportSize <= 0) null else reading.source(id)
                }.filterNotNull().first()
            scrollState.dispatchRawDelta((top.coerceIn(0, scrollState.maxValue) - scrollState.value).toFloat())
            session.readingPosition = reading.capture(scrollState.value, scrollState.viewportSize)
        } else {
            session.queueNotice = "未能定位到原消息"
        }
        clearSourceRequest()
    }

    // A pinned request changes the card above the composer, never the transcript position.
    var selectedPrompt by remember(live) { mutableStateOf<String?>(null) }
    val pendingSection =
        promptToReveal?.let { target ->
            live
                ?.takeIf { !it.finished && (target.startedAt == null || target.startedAt == it.startedAt) }
                ?.parts
                ?.firstOrNull { it.pendingQuestionOrApproval() && (target.section == null || target.section == it.promptSection()) }
                ?.promptSection()
        }
    LaunchedEffect(promptToReveal, allowHistory, live, live?.finished, pendingSection) {
        val target = promptToReveal ?: return@LaunchedEffect
        if (!allowHistory || pendingSection == null || live == null) {
            if (!allowHistory || target.section != null || live?.finished == true) {
                if (allowHistory) session.queueNotice = "这项请求已处理或更新"
                clearPromptRequest()
            }
            return@LaunchedEffect
        }
        selectedPrompt = pendingSection
        clearPromptRequest()
    }

    val showJump by remember(session, scrollState, nearBottomPx) {
        derivedStateOf {
            !following.value && (scrollState.maxValue - scrollState.value) > nearBottomPx
        }
    }

    val canSend = allowHistory && session.canSubmitInDirectory()
    val editorFocus = remember(session) { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var focusAfterQuote by remember(session) { mutableIntStateOf(0) }
    LaunchedEffect(focusAfterQuote) {
        if (focusAfterQuote > 0 && editorFocus.requestFocus()) keyboard?.show()
    }
    val quote: ((String) -> Boolean)? =
        if (canSend) {
            { selected -> onQuote(quotedPassage(selected)).also { if (it) focusAfterQuote++ } }
        } else {
            null
        }

    val lastCompletedAssistantIndex =
        remember(timeline, live) {
            if (live != null) {
                -1
            } else {
                timeline.indexOfLast { it.message.replyBodyForActions() != null }
            }
        }

    val rewindCandidates =
        remember(timeline, session.showingPreview, session.forkPreview, visibleCachedMatch) {
            if (session.showingPreview || session.forkPreview.isNotEmpty()) {
                emptyList()
            } else {
                val userRows =
                    timeline.mapIndexedNotNull { idx, row ->
                        val msg = row.message
                        if (msg === visibleCachedMatch || !isRewindableUserRow(msg)) return@mapIndexedNotNull null
                        val sid = msg.serverId ?: return@mapIndexedNotNull null
                        if (session.messages.none { it.serverId == sid && it.role == "user" }) return@mapIndexedNotNull null
                        Triple(idx, msg, sid)
                    }
                userRows
                    .mapIndexed { ordinal, (_, msg, sid) ->
                        RewindCandidateItem(
                            message = msg,
                            serverId = sid,
                            turnNumber = ordinal + 1,
                            subsequentTurns = (userRows.size - 1 - ordinal).coerceAtLeast(0),
                            previewText =
                                msg.plainText.trim().ifBlank {
                                    msg.attachmentNames.joinToString("、").ifBlank { "附件消息" }
                                },
                        )
                    }.asReversed()
            }
        }

    if (allowHistory && transcriptRequest != null) {
        TranscriptToolDialog(
            tool = transcriptRequest.tool,
            shareFrom = transcriptRequest.origin,
            images = sharing?.photos,
            canShare = sharing?.allowed ?: { false },
            session = session,
            timeline = timeline,
            assistant = assistantProfile ?: appDisplayName(),
            room = locationSharingRoom,
            group = groupHistory,
            loadMore = ::loadMore,
            onRetryHistory = onRetryHistory,
            onReveal = { entry ->
                entry.groupEvent?.let(onRevealGroupEvent)
                entry.row?.let { row ->
                    val top = reading.source(row)
                    if (top != null) {
                        openingReply = false
                        following.value = false
                        pendingJump = false
                        scrollState.dispatchRawDelta((top.coerceIn(0, scrollState.maxValue) - scrollState.value).toFloat())
                        session.readingPosition = reading.capture(scrollState.value, scrollState.viewportSize)
                    } else {
                        session.queueNotice = "未能定位到原消息"
                    }
                }
                onCloseTranscriptTool()
            },
            onClose = onCloseTranscriptTool,
        )
    }

    val dock = rememberAttachmentDock(session.key, allowHistory && allowChat && allowAttachments && session.canOpenAttachmentPanel())
    val photoDrag = rememberChatPhotoDrag(session, dock, attachmentIntake, onSendDroppedPhoto)
    PhotoDragChatColumn(p, photoDrag, session, modifier) {
        val messageArea =
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .photoMessageArea(photoDrag, dock)
                .readingWallpaper(WallArea.Chat)
        val scheme = MaterialTheme.colorScheme
        val typography = MaterialTheme.typography

        val opening = session.projectStart?.takeIf { allowHistory && !session.previewUnavailable }
        if (opening != null) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(scheme.surfaceContainerLow, RoundedCornerShape(14.dp))
                    .padding(horizontal = 14.dp, vertical = 9.dp),
            ) {
                Text(opening.project.fields.name, color = scheme.primary, style = typography.labelLarge, maxLines = 1)
                Text(
                    opening.folder?.path ?: "跟随 Bot 的默认工作目录",
                    style = typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
                session.projectIssue?.let { Text(it, style = typography.bodySmall, color = scheme.error) }
            }
        }

        if (groupTimeline == null && session.directoryViewOnly && !externalChannelLabel.isNullOrBlank()) {
            Box(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                SettingsNoticeCard(
                    text = "外部渠道只读视图（$externalChannelLabel）· 仅支持浏览、复制与收听",
                    tone = HermesBadgeTone.Neutral,
                )
            }
        }

        if (session.stale) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(scheme.errorContainer)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    "记录失效：服务器上没有这条会话的记录",
                    color = scheme.onErrorContainer,
                    style = typography.labelMedium,
                )
            }
        }

        if (locationSharingRoom != null && groupTimeline == null) {
            Box(messageArea, contentAlignment = Alignment.Center) {
                Text("群聊已不可访问", color = scheme.onSurfaceVariant, style = typography.bodyMedium)
            }
        } else if (groupTimeline != null) {
            Box(messageArea) {
                CompositionLocalProvider(
                    LocalGroupSchedulePrompt provides onSchedulePrompt,
                    LocalSaveTaskTemplate provides onSaveTemplate,
                ) {
                    TranscriptSelection("追问这段", quote) { ReadingDensity { groupTimeline(Modifier.fillMaxSize()) } }
                }
            }
        } else if (timeline.isEmpty() && live == null) {
            Column(
                messageArea,
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                if (historyError != null) {
                    HistoryErrorBlock(historyError, session.historyRetrying, onRetryHistory)
                    Spacer(Modifier.height(22.dp))
                }
                if (session.sessionId != null && (session.directoryOpening || session.historyRetrying || waitingForSubagentHistory)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (!reducedMotion) {
                            LoadingIndicator(
                                modifier = Modifier.size(20.dp),
                                color = scheme.primary,
                            )
                        }
                        Text("正在加载历史…", color = scheme.onSurfaceVariant, style = typography.bodyMedium)
                    }
                } else if (session.sessionId != null && session.directoryViewOnly) {
                    if (historyError == null) {
                        EmptyStateArt(size = 128.dp, contentDescription = "暂无消息")
                        Spacer(Modifier.height(12.dp))
                        Text("暂无可显示的消息", color = scheme.onSurfaceVariant, fontSize = 13.5.sp)
                    }
                } else if (canSend) {
                    EmptyStateArt(size = if (opening == null) 148.dp else 106.dp)
                    if (opening == null) {
                        val botLabel = assistantProfile?.takeIf { it.isNotBlank() } ?: appDisplayName()
                        Spacer(Modifier.height(16.dp))
                        Text(
                            text = "$botLabel 已就绪，有事直接说。",
                            color = scheme.onSurfaceVariant,
                            fontSize = 13.5.sp,
                            lineHeight = 20.sp,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                if (btwExchanges.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    btwExchanges.forEach { exchange ->
                        BtwExchangeCard(
                            p = p,
                            exchange = exchange,
                            onDismiss = { onDismissBtw?.invoke(exchange.cardId) },
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    }
                }
                if (backgroundTasks.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    backgroundTasks.forEach { bg ->
                        BackgroundTaskResultCard(
                            p = p,
                            item = bg,
                            onDismiss = { onDismissBackgroundTask?.invoke(bg.taskId) },
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    }
                }
                if (teammateWaits.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    TeammateDeliveryWaitCard(
                        waits = teammateWaits,
                        onOpenTarget = onOpenTeammateTarget,
                    )
                }
            }
        } else {
            ChatWithPrompts(
                modifier = messageArea,
                p = p,
                live = live,
                readState = readState,
                notices = session.messageRequests(),
                busy = session.approvalBusy,
                selected = pendingSection ?: selectedPrompt,
                onSelect = { selectedPrompt = it },
                onApproval = onApproval,
                onClarify = onClarify,
                onJumpToBottom = if (showJump) ::jumpToBottom else null,
            ) {
                PullToRefreshBox(
                    isRefreshing = session.loadingMore || session.historyRetrying,
                    onRefresh = {
                        if (historyError != null || forkPreview.isNotEmpty() || (session.showingPreview && !session.awaitingEarlierReply)) {
                            onRetryHistory()
                        } else if (!session.loadingMore && !session.noMore) {
                            loadScope.launch { loadMore() }
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                ) {
                    val cardActions =
                        remember(canSend, session.running, onSend) {
                            CardActions(canSend && !session.running) { onSend(it) }
                        }
                    TranscriptSelection("追问这段", quote) {
                        ReadingTranscript(
                            scrollState,
                            connection,
                            reading,
                            16.dp,
                            displayChoice,
                            ::holdReadingPosition,
                            switchFade,
                            cardActions,
                        ) {
                            if (historyError != null) {
                                HistoryErrorBlock(historyError, session.historyRetrying, onRetryHistory)
                                Spacer(Modifier.height(16.dp))
                            } else if (earlierReplyUnavailable) {
                                HistoryErrorBlock("较早的回答暂时无法加载", session.loadingMore) {
                                    loadScope.launch {
                                        if (loadMore() && following.value) openingReply = true
                                    }
                                }
                                Spacer(Modifier.height(16.dp))
                            }
                            // When a reply is followed by background notices, measure its subagent row inside the same reading anchor.
                            val subagentReply =
                                remember(timeline, live, bottomRoundSubagentState.visible) {
                                    if (live == null && bottomRoundSubagentState.visible) {
                                        (timeline.reopenedEnd() as? ReopenedTranscriptEnd.Reply)?.rowId
                                    } else {
                                        null
                                    }
                                }
                            val renderSubagents: @Composable () -> Unit = {
                                SubagentBottomRoundSection(
                                    p = p,
                                    state = bottomRoundSubagentState,
                                    partsById = latestRoundSubagentPartsById,
                                    subagentThreads = subagentThreads,
                                    worktreeBySubagent = worktreeBySubagent,
                                    worktrees = worktrees,
                                    assistantProfile = assistantProfile,
                                    onEnsureThreadLoaded = onRetrySubagentThread ?: onRefreshSubagentThread ?: onToggleSubagentThread,
                                    onRetryThread = onRetrySubagentThread,
                                    onRefreshThread = onRefreshSubagentThread,
                                    onLoadEarlierThread = onLoadEarlierSubagentThread,
                                )
                            }

                            var previousRole: String? = null
                            timeline.forEachIndexed { idx, row ->
                                val fold = folds.getOrNull(idx)
                                if (fold?.isVisible(row.message.parts) == false) return@forEachIndexed
                                val m = row.message
                                // Skip synthetic history-only rows whose sole visible parts were inline subagents
                                if (m.role == "assistant" &&
                                    m.parts.isNotEmpty() &&
                                    m.parts.all { it is Part.Subagent || (it is Part.Note && it.text == "该回合的子任务") }
                                ) {
                                    return@forEachIndexed
                                }
                                if (previousRole != null) {
                                    val gap = if (previousRole == "user" && m.role == "assistant") 8.dp else 16.dp
                                    Spacer(Modifier.height(gap))
                                }
                                previousRole = m.role
                                val local = m.takeIf { m.sentAt == 0L && m.serverId == null }
                                val position = row.readingRow()
                                val isLastAssistant = idx == lastCompletedAssistantIndex
                                val userSubsequentTurns =
                                    if (m.role == "user" && m.serverId != null) {
                                        rewindCandidates.firstOrNull { it.serverId == m.serverId }?.subsequentTurns ?: 0
                                    } else {
                                        0
                                    }
                                ReadingMessage(reading, position) {
                                    Column(Modifier.fillMaxWidth().hermesEnter(local != null && m.role == "user")) {
                                        val next = timeline.nextConversationMessage(idx)
                                        val branchable =
                                            !minimal &&
                                                row.historyIndex != null &&
                                                !session.directoryViewOnly &&
                                                !session.directoryLegacy &&
                                                isForkBoundary(next, liveAfter = live != null)
                                        val forking = m.serverId != null && m.serverId == forkingRow
                                        val showRegenerate =
                                            !minimal &&
                                                isLastAssistant &&
                                                canRegenerateLast &&
                                                live == null &&
                                                !session.directoryViewOnly &&
                                                onRegenerateLast != null &&
                                                findPrecedingUserForRegenerate(session.messages, m) != null
                                        val canEditThisUser =
                                            !minimal &&
                                                canEditResend &&
                                                onEditResend != null &&
                                                live == null &&
                                                !session.directoryViewOnly &&
                                                !session.showingPreview &&
                                                session.forkPreview.isEmpty() &&
                                                locationSharingRoom == null &&
                                                m !== visibleCachedMatch &&
                                                m.role == "user" &&
                                                m.serverId != null &&
                                                session.messages.any { it.serverId == m.serverId && it.role == "user" }
                                        val rowId = m.serverId
                                        val rowReactions = rowId?.let(reactionsByRowId::get).orEmpty()
                                        val rowPendingReaction = rowId?.let(pendingReactionByRowId::get)
                                        val rowMoaRefs = rowId?.let(moaReferencesByRowId::get).orEmpty()
                                        val rowMoaAgg = rowId?.let(moaAggregatorByRowId::get).orEmpty()

                                        MinimalMessageContainer(
                                            p = p,
                                            m = m,
                                            fold = fold,
                                            references = references,
                                            sent = if (references == null) null else session.referencesFor(m),
                                            onRetry = onRetry,
                                            onTogglePart = { partIndex -> onTogglePart(row, partIndex) },
                                            onTapMessage = { if (dock.open) dock.close() },
                                            onSchedulePrompt = if (minimal) null else onSchedulePrompt,
                                            onSaveTemplate = if (minimal) null else onSaveTemplate,
                                            onShare =
                                                sharing
                                                    ?.open
                                                    ?.takeIf {
                                                        !minimal &&
                                                            row.historyIndex != null &&
                                                            m !== visibleCachedMatch &&
                                                            m.completedReply &&
                                                            m.nativeFailure == null &&
                                                            m.role in setOf("user", "assistant")
                                                    }?.let { open -> { open(ShareAnchor.Message(row.readingRow())) } },
                                            onKeep =
                                                if (!minimal &&
                                                    onKeep != null &&
                                                    row.historyIndex != null &&
                                                    m !== visibleCachedMatch &&
                                                    rowId != null &&
                                                    rowId > 0 &&
                                                    m.completedReply &&
                                                    m.nativeFailure == null
                                                ) {
                                                    { body, photo -> onKeep(m, body, photo) }
                                                } else {
                                                    null
                                                },
                                            attachments = if (m.role == "user") messageAttachments(m) else emptyList(),
                                            toolFullOutputs = toolFullOutputs,
                                            onLoadToolFullOutput = onLoadToolFullOutput,
                                            externalPreviews = externalPreviews,
                                            onRequestExternalPreview = onRequestExternalPreview,
                                            onEditResendRequest =
                                                if (canEditThisUser) {
                                                    ({ editingUserTarget = m to userSubsequentTurns })
                                                } else {
                                                    null
                                                },
                                            onPrefillDraft =
                                                if (!session.directoryViewOnly && locationSharingRoom == null) {
                                                    onPrefillDraft ?: { text: String ->
                                                        session.input = text
                                                        focusAfterQuote++
                                                        Unit
                                                    }
                                                } else {
                                                    null
                                                },
                                            onWorkgroupProposal = onWorkgroupProposal?.let { open -> { plan -> open(m, plan) } },
                                            listeningSession = session.historySessionId?.let { profileSessionKey(session.botProfile, it) },
                                            listeningProfile = assistantProfile,
                                            onSpeakReply = onSpeakReply?.let { speak -> { text -> speak(m, text) } },
                                            onFillReply =
                                                fillReply?.takeIf {
                                                    row.historyIndex != null &&
                                                        m !== visibleCachedMatch &&
                                                        !session.directoryViewOnly &&
                                                        !session.directoryLegacy &&
                                                        !session.showingPreview &&
                                                        !session.previewUnavailable &&
                                                        locationSharingRoom == null &&
                                                        session.hostedRoomKey == null
                                                },
                                            onBranch = if (branchable) ({ onBranch(m) }) else null,
                                            forkBusy = forking,
                                            onOpenBranches = if (minimal) null else onOpenBranches,
                                            onRegenerate = if (showRegenerate && !regenerateBusy) ({ onRegenerateLast(m) }) else null,
                                            reactions = rowReactions,
                                            pendingReaction = rowPendingReaction,
                                            allowReactions =
                                                canReactToMessage(
                                                    rowId,
                                                    !minimal && allowReactions && onToggleReaction != null,
                                                ),
                                            onToggleReaction =
                                                if (!minimal && rowId != null && onToggleReaction != null) {
                                                    { emoji ->
                                                        val toggle = toggleOptimisticUserReaction(rowReactions, emoji)
                                                        if (toggle != null) {
                                                            onToggleReaction(rowId, toggle.wireEmoji)
                                                        }
                                                    }
                                                } else {
                                                    null
                                                },
                                            moaReferences = rowMoaRefs,
                                            onOpenMoaReferences =
                                                if (rowMoaRefs.isNotEmpty()) {
                                                    ({ moaSheetTarget = rowMoaRefs to rowMoaAgg })
                                                } else {
                                                    null
                                                },
                                        )
                                        if (subagentReply != null && m.serverId == subagentReply) renderSubagents()
                                    }
                                }
                            }

                            if (live != null) {
                                val fold = folds.getOrNull(timeline.size)
                                val recovered = live.native?.inputMissingFromHistory(messages).orEmpty()
                                val visible = fold?.isVisible() != false || recovered.isNotBlank() || live.native?.notice != null
                                if (previousRole != null && visible) {
                                    Spacer(Modifier.height(if (previousRole == "user") 8.dp else 16.dp))
                                }
                                val position =
                                    ReadingRow(
                                        "assistant",
                                        live.native?.completion?.assistantRowId,
                                        live.native?.admissionId,
                                        live.startedAt,
                                    )
                                ReadingMessage(reading, position) {
                                    LiveItem(
                                        p = p,
                                        live = live,
                                        fold = fold,
                                        recoveredInput = recovered,
                                        moaProgress = moaProgress,
                                        onRetry = onRetry,
                                        toolFullOutputs = toolFullOutputs,
                                        onLoadToolFullOutput = onLoadToolFullOutput,
                                        externalPreviews = externalPreviews,
                                        onRequestExternalPreview = onRequestExternalPreview,
                                    )
                                }
                            }

                            if (bottomRoundSubagentState.visible && subagentReply == null) renderSubagents()

                            if (btwExchanges.isNotEmpty()) {
                                Spacer(Modifier.height(12.dp))
                                btwExchanges.forEach { exchange ->
                                    BtwExchangeCard(
                                        p = p,
                                        exchange = exchange,
                                        onDismiss = { onDismissBtw?.invoke(exchange.cardId) },
                                        modifier = Modifier.padding(vertical = 4.dp),
                                    )
                                }
                            }

                            if (backgroundTasks.isNotEmpty()) {
                                Spacer(Modifier.height(12.dp))
                                backgroundTasks.forEach { bg ->
                                    BackgroundTaskResultCard(
                                        p = p,
                                        item = bg,
                                        onDismiss = { onDismissBackgroundTask?.invoke(bg.taskId) },
                                        modifier = Modifier.padding(vertical = 4.dp),
                                    )
                                }
                            }

                            if (teammateWaits.isNotEmpty()) {
                                Spacer(Modifier.height(12.dp))
                                TeammateDeliveryWaitCard(
                                    waits = teammateWaits,
                                    onOpenTarget = onOpenTeammateTarget,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (hint != null) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(scheme.surfaceContainerHigh)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    hint,
                    color = scheme.primary,
                    style = typography.labelMedium,
                )
            }
        }

        val handleSlashSelect: ((SlashCommandSpec) -> Unit)? =
            if (slashCapabilities != null) {
                { spec ->
                    when (spec.id) {
                        SlashCommandId.Btw -> {
                            btwModeActive = true
                            session.input = ""
                            focusAfterQuote++
                        }
                        SlashCommandId.Bg -> {
                            session.input = "/bg "
                            focusAfterQuote++
                        }
                        SlashCommandId.Moa -> {
                            session.input = "/moa "
                            focusAfterQuote++
                        }
                        SlashCommandId.Goal -> {
                            session.input = "/goal "
                            focusAfterQuote++
                        }
                        SlashCommandId.Loop -> {
                            session.input = "/loop "
                            focusAfterQuote++
                        }
                        SlashCommandId.Plan -> {
                            session.input = "/plan "
                            focusAfterQuote++
                        }
                        SlashCommandId.Refine -> {
                            session.input = "/refine "
                            focusAfterQuote++
                        }
                        SlashCommandId.Handoff -> {
                            session.input = ""
                            val validPlatforms =
                                (handoffPlatforms.ifEmpty { slashCapabilities.handoffPlatforms })
                                    .map { it.trim() }
                                    .filter { it.isNotEmpty() }
                            if (validPlatforms.isNotEmpty() && onConfirmHandoff != null) {
                                handoffDialogOpen = true
                            } else {
                                onSlashCommand?.invoke(spec)
                            }
                        }
                        SlashCommandId.Undo -> {
                            session.input = ""
                            if (onUndoLastTurn != null) {
                                undoDialogOpen = true
                            } else {
                                onSlashCommand?.invoke(spec)
                            }
                        }
                        SlashCommandId.Rewind -> {
                            if (rewindCandidates.isNotEmpty() && onEditResend != null) {
                                session.input = ""
                                rewindSheetOpen = true
                            } else {
                                session.queueNotice = "当前没有可回退的用户消息"
                            }
                        }
                        SlashCommandId.Context -> {
                            session.input = ""
                            if (openContextSheet != null) {
                                openContextSheet()
                            } else {
                                onSlashCommand?.invoke(spec)
                            }
                        }
                        SlashCommandId.Model -> {
                            session.input = ""
                            if (onOpenModelParameters != null) {
                                onOpenModelParameters()
                            } else {
                                onSlashCommand?.invoke(spec)
                            }
                        }
                        SlashCommandId.Fast -> {
                            session.input = ""
                            if (onToggleFastMode != null) {
                                onToggleFastMode()
                            } else {
                                onSlashCommand?.invoke(spec)
                            }
                        }
                        SlashCommandId.Compact -> {
                            session.input = ""
                            if (live != null && !live.finished) {
                                session.queueNotice = "请等当前回答完成后再压缩"
                            } else if (onCompactContext != null) {
                                onCompactContext()
                            } else {
                                onSlashCommand?.invoke(spec)
                            }
                        }
                        SlashCommandId.Stop -> {
                            session.input = ""
                            live?.let(onStop)
                        }
                        SlashCommandId.New -> {
                            session.input = ""
                            onSlashCommand?.invoke(spec)
                        }
                    }
                }
            } else {
                onSlashCommand
            }

        ChatComposer(
            p = p,
            session = session,
            queue = queue,
            actions = queueActions,
            runningInput = runningInput,
            onSend = onSend,
            onStop = onStop,
            attachmentIntake = attachmentIntake.takeIf { allowAttachments },
            references = references,
            onInsertInquiry = onInsertInquiry,
            attachmentDock = dock,
            photoDrag = photoDrag,
            locationSharingRoom = locationSharingRoom,
            allowSend = allowChat && allowHistory && (allowAttachments || session.draftAttachments.isEmpty()),
            allowDraft = allowHistory,
            editorFocus = editorFocus,
            slashCapabilities = if (minimal) null else slashCapabilities,
            onSlashCommand = if (minimal) null else handleSlashSelect,
            btwModeActive = btwModeActive,
            onCancelBtwMode = { btwModeActive = false },
            onSendBtw = onSendBtw,
            pendingRewindRecovery = pendingRewindRecovery,
            onRestorePendingRewind =
                onRestorePendingRewind ?: pendingRewindRecovery?.let { rec ->
                    {
                        session.input = rec.draftText
                        focusAfterQuote++
                    }
                },
            onCheckPendingRewindProgress = onCheckPendingRewindProgress,
            onBringBackPendingRewindDraft =
                onBringBackPendingRewindDraft?.let { bringBack ->
                    {
                        bringBack()
                        focusAfterQuote++
                    }
                },
            onDismissPendingRewind = onDismissPendingRewind,
            serverQueueHeld = serverQueueHeld,
            serverQueueCount = serverQueueCount,
            serverQueueReason = serverQueueReason,
            serverQueueResuming = serverQueueResuming,
            serverQueueError = serverQueueError,
            onResumeServerQueue = onResumeServerQueue,
            sessionChoices = if (minimal) null else sessionChoices,
            availableHeight = availableHeight,
            onReviewPrompt = { keyboard?.hide() },
            onComposerFocusChanged = onComposerFocusChanged,
            voiceAction = voiceAction,
            voiceState = voiceState,
            onCancelVoiceRecording = onCancelVoiceRecording,
            onFinishVoiceRecording = onFinishVoiceRecording,
            onRetryVoiceTranscribe = onRetryVoiceTranscribe,
            onDiscardVoiceFailed = onDiscardVoiceFailed,
            mentionCandidates = mentionCandidates,
            onSendBackground = onSendBackground,
            onDispatchSafeWorkflow = onDispatchSafeWorkflow,
            onRequestHandoff =
                if ((handoffPlatforms.isNotEmpty() || slashCapabilities?.handoffPlatforms?.isNotEmpty() == true) &&
                    onConfirmHandoff != null
                ) {
                    ({ handoffDialogOpen = true })
                } else {
                    null
                },
        )
    }

    val activeMoaSheet = moaSheetTarget
    if (activeMoaSheet != null) {
        MoaReferencesBottomSheet(
            references = activeMoaSheet.first,
            aggregator = activeMoaSheet.second,
            onDismiss = { moaSheetTarget = null },
        )
    }

    if (localContextSheetOpen && contextSummary != null) {
        ContextUsageSheet(
            summary = contextSummary,
            canCompact = onCompactContext != null,
            isStreaming = live != null && !live.finished,
            compacting = compactingContext,
            onCompact = onCompactContext,
            onDismiss = { localContextSheetOpen = false },
        )
    }

    if (undoDialogOpen && onUndoLastTurn != null) {
        UndoConfirmDialog(
            busy = false,
            onConfirm = {
                undoDialogOpen = false
                onUndoLastTurn()
            },
            onDismiss = { undoDialogOpen = false },
        )
    }

    if (handoffDialogOpen && onConfirmHandoff != null) {
        val effectivePlatforms = handoffPlatforms.ifEmpty { slashCapabilities?.handoffPlatforms.orEmpty() }
        HandoffConfirmDialog(
            platforms = effectivePlatforms,
            busy = handoffBusy,
            error = handoffError,
            onConfirm = { platform ->
                handoffSubmittedWhileOpen = true
                onConfirmHandoff(platform)
            },
            onDismiss = {
                handoffSubmittedWhileOpen = false
                handoffDialogOpen = false
            },
        )
    }

    if (rewindSheetOpen && onEditResend != null) {
        RewindTargetSheet(
            candidates = rewindCandidates,
            onEditAndResend = { chosen ->
                editingUserTarget = chosen.message to chosen.subsequentTurns
            },
            onBranchInstead = { chosen -> onBranch(chosen.message) },
            onPrefillOnly = { text ->
                if (onPrefillDraft != null) {
                    onPrefillDraft(text)
                } else {
                    session.input = text
                    focusAfterQuote++
                }
            },
            onDismiss = { rewindSheetOpen = false },
        )
    }

    val editTarget = editingUserTarget
    if (editTarget != null && onEditResend != null) {
        val (targetMsg, subsequent) = editTarget
        EditUserMessageSheet(
            initialVisibleText = targetMsg.plainText,
            subsequentTurns = subsequent,
            onResend = { newText ->
                editingUserTarget = null
                onEditResend(targetMsg, newText)
            },
            onBranchInstead = { onBranch(targetMsg) },
            onDismiss = { editingUserTarget = null },
        )
    }
}

// ============================================================================
// 消息渲染：正文 / 工具块 / 思考块 / 错误块 / 注记（内联子代理卡片已移除）
// ============================================================================

@Composable
private fun TimelineParts(
    p: Palette,
    parts: List<Part>,
    fold: FoldedProcessRow?,
    live: Boolean = false,
    onTogglePart: (Int) -> Unit,
    content: @Composable (Int, Part) -> Unit,
) {
    var index = 0
    var bodyNumber = 0
    val awaitingReplyText = live && parts.none { it is Part.Text && it.text.isNotBlank() }
    while (index < parts.size) {
        val start = index
        val part = parts[start]
        index++
        if (part is Part.Subagent) continue
        if (live && part.pendingQuestionOrApproval()) continue
        if (fold != null) {
            fold.header(start)?.let { group ->
                ReadingSection("process:${group.key}") {
                    val open = fold.showsDetail(start)
                    val tail = parts.subList(start, parts.size)
                    val running = live && !open && tail.all(Part::isProcessPart) && (awaitingReplyText || tail.any(Part::isRunningProcess))
                    LiveProcessGroup(p, group, tail, running, open) { fold.toggle(group) }
                }
            }
            if (!fold.showsDetail(start)) continue
        }
        when (part) {
            is Part.Reasoning -> {
                while (index < parts.size && parts[index] is Part.Reasoning) index++
                val segments = parts.subList(start, index).filterIsInstance<Part.Reasoning>()
                val reasoningLive = live && !segments.last().done
                key(part.segmentId) {
                    ReadingSection("reason:${part.segmentId}") {
                        ReasoningBlock(p, segments, live = reasoningLive, onToggle = { id ->
                            val position = segments.indexOfFirst { it.segmentId == id }
                            if (position >= 0) onTogglePart(start + position)
                        })
                    }
                }
            }
            is Part.Text -> ReadingSection(readingBodyKey(bodyNumber++, part.text)) { content(start, part) }
            is Part.DelegationNotice -> ReadingSection("delegate:${part.delegationId ?: start}") { DelegationNoticeBlock(p, part) }
            is Part.Tool -> ReadingSection("tool:${part.callId.ifBlank { start.toString() }}") { content(start, part) }
            is Part.Approval -> ReadingSection("approval:${part.requestId}") { content(start, part) }
            is Part.Clarify -> ReadingSection("clarify:${part.requestId}") { content(start, part) }
            is Part.Error -> ReadingSection("failure:$start") { content(start, part) }
            else -> content(start, part)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun MinimalMessageContainer(
    p: Palette,
    m: ChatMsg,
    fold: FoldedProcessRow?,
    onRetry: () -> Unit,
    onTogglePart: (Int) -> Unit,
    onTapMessage: () -> Unit,
    references: ConversationReferences? = null,
    sent: SentReferences? = null,
    onSchedulePrompt: ((String) -> Unit)? = null,
    onSaveTemplate: ((String) -> Unit)? = null,
    onKeep: ((String, UserBubbleAttachment?) -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    attachments: List<UserBubbleAttachment> = emptyList(),
    toolFullOutputs: Map<String, ToolFullOutputUiState> = emptyMap(),
    onLoadToolFullOutput: ((Part.Tool) -> Unit)? = null,
    onEditResendRequest: (() -> Unit)? = null,
    onPrefillDraft: ((String) -> Unit)? = null,
    onWorkgroupProposal: ((WorkgroupProposal) -> Unit)? = null,
    listeningSession: String? = null,
    listeningProfile: String? = null,
    onSpeakReply: ((String) -> Unit)? = null,
    onFillReply: ((String) -> Unit)? = null,
    onBranch: (() -> Unit)? = null,
    forkBusy: Boolean = false,
    onOpenBranches: (() -> Unit)? = null,
    onRegenerate: (() -> Unit)? = null,
    reactions: List<MessageReactionItem> = emptyList(),
    pendingReaction: String? = null,
    allowReactions: Boolean = false,
    onToggleReaction: ((String) -> Unit)? = null,
    moaReferences: List<MoaReferenceOutput> = emptyList(),
    onOpenMoaReferences: (() -> Unit)? = null,
    externalPreviews: Map<String, ExternalIssuePreviewData> = emptyMap(),
    onRequestExternalPreview: ((ExternalPreviewRef) -> Unit)? = null,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val scheme = MaterialTheme.colorScheme
    val actionAccent = LocalActionAccent.current
    val typography = MaterialTheme.typography

    if (m.role == "user") {
        val body = sent?.question ?: remember(m.parts) { m.plainText }
        val archived = remember(body) { archivedDelegationText(body) }
        val interject = m.interjectionLabel
        val bubbleShape = RoundedCornerShape(16.dp)
        val hasVisualAttachments = attachments.isNotEmpty()
        val copyText = (m.structuredSearchText ?: body).trim()
        var longPressMenuOpen by remember(m.serverId, body) { mutableStateOf(false) }
        var topWindowY by remember { mutableIntStateOf(200) }
        var pressPositionY by remember { mutableIntStateOf(0) }
        val nearTopThresholdPx = with(density) { 120.dp.roundToPx() }
        val aboveOffsetPx = with(density) { 56.dp.roundToPx() }
        val belowOffsetPx = with(density) { 36.dp.roundToPx() }
        val bubbleInteraction = remember { MutableInteractionSource() }
        val editCallback: (() -> Unit)? =
            when {
                archived != null || sent != null -> null
                onEditResendRequest != null -> onEditResendRequest
                onPrefillDraft != null && copyText.isNotBlank() -> ({ onPrefillDraft(copyText) })
                else -> null
            }

        val keepText: (() -> Unit)? =
            if (archived == null && body.isNotBlank() && onKeep != null) {
                { onKeep(body, null) }
            } else {
                null
            }
        val a11yActions =
            buildList {
                if (copyText.isNotBlank()) {
                    add(
                        CustomAccessibilityAction("复制消息") {
                            copyPlainTextSilently(context, "消息", copyText)
                            true
                        },
                    )
                }
                if (editCallback != null) {
                    add(
                        CustomAccessibilityAction("编辑后重发") {
                            editCallback()
                            true
                        },
                    )
                }
                if (onShare != null) {
                    add(
                        CustomAccessibilityAction("分享这轮") {
                            onShare()
                            true
                        },
                    )
                }
                if (keepText != null) {
                    add(
                        CustomAccessibilityAction("保留到产出物") {
                            keepText()
                            true
                        },
                    )
                }
                if (archived == null && copyText.isNotBlank() && onSchedulePrompt != null) {
                    add(
                        CustomAccessibilityAction("设为定时任务") {
                            onSchedulePrompt(copyText)
                            true
                        },
                    )
                }
                if (archived == null && copyText.isNotBlank() && onSaveTemplate != null) {
                    add(
                        CustomAccessibilityAction("保存为任务模板") {
                            onSaveTemplate(copyText)
                            true
                        },
                    )
                }
            }

        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .onGloballyPositioned { topWindowY = it.positionInWindow().y.toInt() }
                    .semantics {
                        if (a11yActions.isNotEmpty()) customActions = a11yActions
                    },
            horizontalAlignment = Alignment.End,
        ) {
            Box {
                DisableSelection {
                    Box(
                        Modifier
                            .widthIn(max = 300.dp)
                            .clip(bubbleShape)
                            .background(scheme.primaryContainer, bubbleShape)
                            .pointerInput(m.serverId, body) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                    pressPositionY = down.position.y.roundToInt()
                                }
                            }.combinedClickable(
                                interactionSource = bubbleInteraction,
                                indication = null,
                                onClick = onTapMessage,
                                onLongClick = {
                                    if (copyText.isNotBlank() || editCallback != null || onShare != null) {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        longPressMenuOpen = true
                                    }
                                },
                            ).padding(
                                horizontal = if (hasVisualAttachments) 12.dp else 16.dp,
                                vertical = if (hasVisualAttachments) 10.dp else 11.dp,
                            ),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(if (hasVisualAttachments) 8.dp else 4.dp)) {
                            if (hasVisualAttachments) {
                                UserMessagePhotoGrid(
                                    p = p,
                                    attachments = attachments,
                                    onShare = onShare,
                                    onKeep =
                                        if (archived == null && onKeep != null) {
                                            { photo -> onKeep("", photo) }
                                        } else {
                                            null
                                        },
                                )
                            } else {
                                m.attachmentNames.forEach { name ->
                                    Text(name, color = scheme.onPrimaryContainer.copy(alpha = 0.78f), style = typography.labelMedium)
                                }
                            }
                            if (sent != null && references != null) SentReferenceRows(sent, references)
                            if (archived != null) {
                                DelegationNoticeBlock(p, archived, title = "委派结果原文")
                            } else if (body.isNotBlank() || (!hasVisualAttachments && m.attachmentNames.isEmpty())) {
                                Text(
                                    text = body,
                                    color = scheme.onPrimaryContainer,
                                    fontSize = 13.5.sp,
                                    lineHeight = 20.sp,
                                )
                            }
                        }
                    }
                }

                UserMessageLongPressPopup(
                    visible = longPressMenuOpen,
                    canEditResend = editCallback != null,
                    onCopy = {
                        if (copyText.isNotBlank()) {
                            copyPlainTextSilently(context, "消息", copyText)
                        }
                    },
                    onEditResend = editCallback,
                    onKeep = keepText,
                    onShare = onShare,
                    onDismiss = { longPressMenuOpen = false },
                    offset =
                        resolveMessageLongPressPopupOffset(
                            boxWindowTopY = topWindowY,
                            pressOffsetY = pressPositionY,
                            nearTopThresholdPx = nearTopThresholdPx,
                            aboveOffsetPx = aboveOffsetPx,
                            belowOffsetPx = belowOffsetPx,
                        ),
                )
            }

            if (interject != null) {
                Spacer(Modifier.height(4.dp))
                HermesTonalBadge(
                    text = interject,
                    tone = if (interject == INTERJECT_LABEL) HermesBadgeTone.Primary else HermesBadgeTone.Warning,
                    tabular = false,
                )
            }
        }
        return
    }

    // Bot 回复：无气泡纯正文 + 末尾极简操作区（复制 + 朗读 + 表情回应 + "N 模型合成"）+ 长按 6 表情胶囊
    val replyBody = remember(m) { m.replyBodyForActions() }
    val workgroup =
        remember(m, replyBody, onWorkgroupProposal != null) {
            if (replyBody != null && onWorkgroupProposal != null && "mo-workroom" in replyBody) {
                m.workgroupMessageAction()
            } else {
                null
            }
        }
    val displayedMessage = workgroup?.displayed ?: m
    val speakableBody = workgroup?.displayed?.plainText ?: replyBody ?: m.plainText
    val scope = rememberCoroutineScope()

    var reactionPopupOpen by remember(m.serverId, replyBody) { mutableStateOf(false) }
    var textSelectionMode by remember(m.serverId, replyBody) { mutableStateOf(false) }
    var copiedFlash by remember(m.serverId, replyBody) { mutableIntStateOf(0) }
    var preparingListen by remember(m.serverId, speakableBody) { mutableStateOf(false) }
    var topWindowY by remember { mutableIntStateOf(200) }
    var pressPositionY by remember { mutableIntStateOf(0) }
    val nearTopThresholdPx = with(density) { 120.dp.roundToPx() }
    val aboveOffsetPx = with(density) { 56.dp.roundToPx() }
    val belowOffsetPx = with(density) { 36.dp.roundToPx() }
    val replyInteraction = remember { MutableInteractionSource() }
    val footerInteraction = remember { MutableInteractionSource() }

    LaunchedEffect(copiedFlash) {
        if (copiedFlash > 0) {
            delay(700L)
            copiedFlash = 0
        }
    }

    val previewHead = remember(speakableBody) { speakableBody.trim().take(36) }
    val listeningMessageKey =
        remember(listeningSession, listeningProfile, m.serverId, m.sentAt, speakableBody) {
            m.speechMessageKey(listeningSession, listeningProfile, speakableBody)
        }
    val replySource =
        ListeningSource(
            profile = listeningSession?.sessionProfile() ?: listeningProfile,
            session = listeningSession,
        )
    val isReadingThis =
        ListeningQueue.isPlayingItem(
            messageKey = listeningMessageKey,
            fallbackBody = speakableBody,
            fallbackTitle = previewHead,
            source = replySource,
        )

    val reactedByUser =
        remember(reactions) {
            reactions.filter { it.author.equals("user", ignoreCase = true) }.mapTo(mutableSetOf()) { it.emoji.trim() }
        }
    val showReactionsInPopup = allowReactions && onToggleReaction != null
    val canEnableTextSelection = replyBody != null && !textSelectionMode
    val fillAction: (() -> Unit)? =
        if (onFillReply != null && replyBody != null && speakableBody.isNotBlank()) {
            { onFillReply(speakableBody) }
        } else {
            null
        }
    val keepReply: (() -> Unit)? =
        if (onKeep != null && replyBody != null && speakableBody.isNotBlank()) {
            { onKeep(speakableBody, null) }
        } else {
            null
        }
    val canOpenAssistantPopup =
        showReactionsInPopup || onRegenerate != null || canEnableTextSelection || fillAction != null || keepReply != null || onShare != null

    val assistantA11yActions =
        buildList {
            if (onShare != null) {
                add(
                    CustomAccessibilityAction("分享这轮") {
                        onShare()
                        true
                    },
                )
            }
            if (keepReply != null) {
                add(
                    CustomAccessibilityAction("保留到产出物") {
                        keepReply()
                        true
                    },
                )
            }
            if (fillAction != null) {
                add(
                    CustomAccessibilityAction("填入其他应用") {
                        fillAction()
                        true
                    },
                )
            }
            if (onRegenerate != null) {
                add(
                    CustomAccessibilityAction("重新生成回答") {
                        onRegenerate()
                        true
                    },
                )
            }
            if (onOpenBranches != null) {
                add(
                    CustomAccessibilityAction("分支对照") {
                        onOpenBranches()
                        true
                    },
                )
            }
        }

    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .onGloballyPositioned { topWindowY = it.positionInWindow().y.toInt() }
                .pointerInput(m.serverId, replyBody) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        pressPositionY = down.position.y.roundToInt()
                    }
                },
    ) {
        val bodyLongPressModifier =
            if (!textSelectionMode && canOpenAssistantPopup) {
                Modifier.combinedClickable(
                    interactionSource = replyInteraction,
                    indication = null,
                    onClick = onTapMessage,
                    onLongClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        reactionPopupOpen = true
                    },
                )
            } else {
                Modifier
            }
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .then(bodyLongPressModifier)
                    .semantics {
                        if (assistantA11yActions.isNotEmpty()) customActions = assistantA11yActions
                    },
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TimelineParts(
                p = p,
                parts = displayedMessage.parts,
                fold = fold,
                onTogglePart = onTogglePart,
            ) { i, part ->
                HistoryPart(
                    p = p,
                    part = part,
                    onRetry = onRetry,
                    onToggleTool = { onTogglePart(i) },
                    toolFullOutput = if (part is Part.Tool) toolFullOutputs[part.callId] else null,
                    onLoadToolFullOutput = if (part is Part.Tool) onLoadToolFullOutput?.let { fn -> { fn(part) } } else null,
                    externalPreviews = externalPreviews,
                    onRequestExternalPreview = onRequestExternalPreview,
                )
            }

            if (replyBody != null) {
                DisableSelection {
                    if (workgroup != null && onWorkgroupProposal != null) {
                        WorkgroupReplyAction(LocalPalette.current, workgroup.proposal, fromGroup = false) {
                            onWorkgroupProposal(workgroup.proposal)
                        }
                    }

                    ReplyCalendarAction(replyBody)

                    FlowRow(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .then(
                                    if (textSelectionMode && canOpenAssistantPopup) {
                                        Modifier.combinedClickable(
                                            interactionSource = footerInteraction,
                                            indication = null,
                                            onClick = onTapMessage,
                                            onLongClick = {
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                reactionPopupOpen = true
                                            },
                                        )
                                    } else {
                                        Modifier
                                    },
                                ).replyActionLine(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        HermesIconButton(
                            icon = AppIconName.Copy,
                            contentDescription = "复制回答",
                            compact = true,
                            tint = if (copiedFlash > 0) actionAccent else Color.Unspecified,
                            onClick = {
                                if (copyPlainTextSilently(context, "回答", replyBody)) {
                                    copiedFlash++
                                }
                            },
                            modifier =
                                Modifier
                                    .testTag("reply-copy-${m.serverId ?: "local"}")
                                    .semantics {
                                        if (copiedFlash > 0) stateDescription = "已复制"
                                    },
                        )

                        val canListen =
                            speakableBody.isNotBlank() &&
                                (
                                    onSpeakReply != null ||
                                        (
                                            ListeningQueue.signedIn &&
                                                ListeningQueue.allowed(replySource)
                                        )
                                )
                        if (canListen) {
                            HermesIconButton(
                                icon = if (isReadingThis) AppIconName.Stop else AppIconName.Speaker,
                                contentDescription = if (isReadingThis) "停止朗读" else "朗读回答",
                                compact = true,
                                enabled = !preparingListen,
                                modifier = Modifier.testTag("reply-speak-${m.serverId ?: "local"}"),
                                tint = if (isReadingThis) actionAccent else Color.Unspecified,
                                onClick = {
                                    if (isReadingThis) {
                                        ListeningQueue.pause()
                                    } else if (onSpeakReply != null) {
                                        onSpeakReply(speakableBody)
                                    } else {
                                        val source = replySource
                                        val generation = ListeningQueue.generation
                                        preparingListen = true
                                        scope.launch {
                                            try {
                                                val skipCode = ListeningQueue.voiceFor(source).skipCode
                                                val passages = withContext(Dispatchers.Default) { spokenPassages(speakableBody, skipCode) }
                                                val paragraphs = passages.paragraphs
                                                if (generation == ListeningQueue.generation) {
                                                    val existing = ListeningQueue.findReply(source, listeningMessageKey, paragraphs)
                                                    if (existing != null) {
                                                        ListeningQueue.play(context, existing.id)
                                                    } else {
                                                        ListeningQueue.add(
                                                            source = source,
                                                            title = previewHead,
                                                            passages = passages,
                                                            messageKey = listeningMessageKey,
                                                        )
                                                        val targetItem = ListeningQueue.findReply(source, listeningMessageKey, paragraphs)
                                                        if (targetItem != null) {
                                                            ListeningQueue.openPanel = false
                                                            ListeningQueue.play(context, targetItem.id)
                                                        }
                                                    }
                                                }
                                            } finally {
                                                preparingListen = false
                                            }
                                        }
                                    }
                                },
                            )
                        }

                        if (onBranch != null && (m.serverId ?: 0L) > 0L) {
                            Box(
                                modifier =
                                    Modifier
                                        .testTag("reply-fork-${m.serverId}")
                                        .size(32.dp)
                                        .clip(CircleShape)
                                        .clickable(enabled = !forkBusy, role = Role.Button, onClick = onBranch),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painterResource(R.drawable.ic_branch),
                                    contentDescription = if (forkBusy) "正在创建分支" else "从此回复创建分支",
                                    modifier = Modifier.size(17.dp),
                                    tint = if (forkBusy) scheme.outline else scheme.onSurfaceVariant,
                                )
                            }
                        }

                        if (reactions.isNotEmpty()) {
                            MessageReactionBar(
                                reactions = reactions,
                                pendingEmoji = pendingReaction,
                                enabled = allowReactions && onToggleReaction != null,
                                onToggleReaction = { emoji -> onToggleReaction?.invoke(emoji) },
                            )
                        }

                        val moaLabel = formatMoaLinkLabel(moaReferences)
                        if (moaLabel.isNotEmpty() && onOpenMoaReferences != null) {
                            Text(
                                text = moaLabel,
                                color = scheme.onSurfaceVariant,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                fontWeight = FontWeight.Medium,
                                modifier =
                                    Modifier
                                        .clip(CircleShape)
                                        .clickable(
                                            role = Role.Button,
                                            onClickLabel = "查看多模型参考稿",
                                            onClick = onOpenMoaReferences,
                                        ).padding(horizontal = 8.dp, vertical = 6.dp),
                            )
                        }
                        if (textSelectionMode) {
                            Text(
                                text = "完成划词",
                                color = actionAccent,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                fontWeight = FontWeight.Medium,
                                modifier =
                                    Modifier
                                        .clip(CircleShape)
                                        .clickable(
                                            role = Role.Button,
                                            onClickLabel = "退出划词选择模式",
                                        ) { textSelectionMode = false }
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }

        if (canOpenAssistantPopup) {
            AssistantReactionLongPressPopup(
                visible = reactionPopupOpen,
                reactedByUser = reactedByUser,
                onSelectEmoji = { emoji -> onToggleReaction?.invoke(emoji) },
                onDismiss = { reactionPopupOpen = false },
                offset =
                    resolveMessageLongPressPopupOffset(
                        boxWindowTopY = topWindowY,
                        pressOffsetY = pressPositionY,
                        nearTopThresholdPx = nearTopThresholdPx,
                        aboveOffsetPx = aboveOffsetPx,
                        belowOffsetPx = belowOffsetPx,
                    ),
                onRegenerate = onRegenerate,
                onFillReply = fillAction,
                onShare = onShare,
                onKeep = keepReply,
                onBranch = null,
                onOpenBranches = null,
                onEnableTextSelection =
                    if (canEnableTextSelection) {
                        { textSelectionMode = true }
                    } else {
                        null
                    },
                showReactions = showReactionsInPopup,
            )
        }
    }
}

internal fun copyPlainTextSilently(
    context: android.content.Context,
    label: String,
    text: String,
): Boolean =
    try {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        checkNotNull(clipboard).setPrimaryClip(ClipData.newPlainText(label, text))
        true
    } catch (_: RuntimeException) {
        Toast.makeText(context, "复制失败", Toast.LENGTH_SHORT).show()
        false
    }

@Composable
private fun HistoryPart(
    p: Palette,
    part: Part,
    onRetry: () -> Unit,
    onToggleTool: () -> Unit,
    toolFullOutput: ToolFullOutputUiState? = null,
    onLoadToolFullOutput: (() -> Unit)? = null,
    externalPreviews: Map<String, ExternalIssuePreviewData> = emptyMap(),
    onRequestExternalPreview: ((ExternalPreviewRef) -> Unit)? = null,
) {
    when (part) {
        is Part.Text ->
            if (part.text.isNotBlank()) {
                AssistantMessageBody(
                    p = p,
                    source = part.text,
                    externalPreviews = externalPreviews,
                    onRequestExternalPreview = onRequestExternalPreview,
                )
            }
        is Part.Tool ->
            ToolBlock(
                p = p,
                part = part,
                onToggle = onToggleTool,
                truncated = toolFullOutput?.truncated == true,
                truncatedSizeHint = toolFullOutput?.sizeHint,
                fullOutputText = toolFullOutput?.fullText,
                fullOutputLoading = toolFullOutput?.loading == true,
                fullOutputError = toolFullOutput?.error,
                fullOutputTooLarge = toolFullOutput?.tooLarge == true,
                onLoadFullOutput = onLoadToolFullOutput,
            )
        is Part.Approval -> ApprovalCard(p, part, busy = false, onSubmit = {})
        is Part.Clarify -> ClarificationCard(p, part, emptyMap(), false, null, { _, _ -> }, onSubmit = {})
        is Part.Error ->
            if (part.retryable) {
                ErrorRetryRow(p, part.text, onRetry)
            } else {
                ErrorLine(part.text)
            }
        is Part.Note -> NoteLine(part.text)
        is Part.Interim -> InterimBlock(p, part.text)
        is Part.Reasoning, is Part.Subagent, is Part.DelegationNotice -> Unit
    }
}

@Composable
private fun LiveItem(
    p: Palette,
    live: LiveTurn,
    fold: FoldedProcessRow?,
    recoveredInput: String,
    moaProgress: MoaTurnProgress,
    onRetry: () -> Unit,
    toolFullOutputs: Map<String, ToolFullOutputUiState> = emptyMap(),
    onLoadToolFullOutput: ((Part.Tool) -> Unit)? = null,
    externalPreviews: Map<String, ExternalIssuePreviewData> = emptyMap(),
    onRequestExternalPreview: ((ExternalPreviewRef) -> Unit)? = null,
) {
    val parts = live.parts
    Column(Modifier.fillMaxWidth().hermesEnter(!live.finished), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (moaProgress.active) {
            MoaProgressStrip(progress = moaProgress)
        }
        if (recoveredInput.isNotBlank()) {
            NoteLine("恢复的消息")
            NoteLine(recoveredInput)
        }
        if (live.isWaitingForReply(fold)) {
            ResponseWaitingDots(p)
            return@Column
        }
        val display = LocalTranscriptDisplay.current
        TimelineParts(
            p = p,
            parts = parts,
            fold = fold,
            live = !live.finished,
            onTogglePart = { live.toggleDetail(it, display) },
        ) { i, part ->
            when (part) {
                is Part.Text -> {
                    val visible = live.visibleTextLength(i, part)
                    if (visible > 0 && part.text.isNotBlank()) {
                        AssistantMessageBody(
                            p = p,
                            source = part.text,
                            visibleCharacters = visible,
                            animateReveal = !live.finished,
                            externalPreviews = externalPreviews,
                            onRequestExternalPreview = onRequestExternalPreview,
                        )
                    }
                }
                is Part.Tool ->
                    Box(Modifier.fillMaxWidth().hermesEnter(!live.finished, HermesMotion.REVEAL_MS, HermesMotion.revealRise)) {
                        val toolState = toolFullOutputs[part.callId]
                        ToolBlock(
                            p = p,
                            part = part,
                            onToggle = { live.toggleDetail(i, display) },
                            truncated = toolState?.truncated == true,
                            truncatedSizeHint = toolState?.sizeHint,
                            fullOutputText = toolState?.fullText,
                            fullOutputLoading = toolState?.loading == true,
                            fullOutputError = toolState?.error,
                            fullOutputTooLarge = toolState?.tooLarge == true,
                            onLoadFullOutput = onLoadToolFullOutput?.let { load -> { load(part) } },
                        )
                    }
                is Part.Clarify -> ClarificationCard(p, part, emptyMap(), false, null, { _, _ -> }, onSubmit = {})
                is Part.Approval -> ApprovalCard(p, part, busy = false, available = false, onSubmit = {})
                is Part.Error ->
                    if (part.retryable) {
                        ErrorRetryRow(p, part.text, onRetry)
                    } else {
                        ErrorLine(part.text)
                    }
                is Part.Note -> NoteLine(part.text)
                is Part.Interim -> if (live.native != null) InterimBlock(p, part.text)
                is Part.Reasoning, is Part.Subagent, is Part.DelegationNotice -> Unit
            }
        }
        if (live.willShowReplyActions()) Spacer(Modifier.replyActionLine())
        live.native?.let { native ->
            native.notice?.let { notice ->
                when (native.recoveryAction) {
                    NativeRecoveryAction.RetryMessage -> ErrorRetryRow(p, notice, onRetry, actionLabel = "重试此消息")
                    NativeRecoveryAction.Reconnect -> ErrorRetryRow(p, notice, onRetry, actionLabel = "重新连接")
                    null -> NoteLine(notice)
                }
            }
        }
    }
}

private fun LiveTurn.visibleTextLength(
    index: Int,
    part: Part.Text,
): Int = if (index == displayedPartIndex) displayedChars.coerceIn(0, part.text.length) else part.text.length

private fun LiveTurn.isWaitingForReply(fold: FoldedProcessRow?): Boolean {
    if (finished || streamBroken || native?.notice != null) return false
    return parts.withIndex().none { (index, part) ->
        when (part) {
            is Part.Text -> (0 until visibleTextLength(index, part)).any { !part.text[it].isWhitespace() }
            is Part.Reasoning -> part.text.isNotBlank()
            is Part.Interim -> native != null || fold != null
            else -> true
        }
    }
}

@Composable
private fun HistoryErrorBlock(
    message: String,
    retrying: Boolean,
    onRetry: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val shape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(scheme.errorContainer, shape)
            .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            message,
            color = scheme.onErrorContainer,
            style = typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
        HermesButton(
            text = if (retrying) "重试中" else "重试",
            style = HermesButtonStyle.Text,
            destructive = true,
            enabled = !retrying,
            onClick = onRetry,
        )
    }
}

@Composable
private fun ErrorLine(text: String) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(scheme.errorContainer, shape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(text, color = scheme.onErrorContainer, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun NoteLine(text: String) {
    Text(
        text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelMedium,
        modifier = Modifier.fillMaxWidth(),
    )
}
