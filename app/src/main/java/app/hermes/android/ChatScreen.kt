package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesEmptyStateArt
import app.hermes.android.designsystem.HermesMotionTokens
import app.hermes.android.designsystem.HermesShimmerChatBubbles
import app.hermes.android.designsystem.HermesWallpaperArea
import app.hermes.android.designsystem.hermesEnter
import app.hermes.android.designsystem.rememberHermesSwitchFade
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 冷启动恢复已保存的阅读位置时，最多向前补拉的历史页数上限 */
private const val MAX_RESTORE_PAGES = 6

internal fun hasPreservedComposerDraft(
    text: CharSequence,
    hasAttachments: Boolean,
    hasQueuedPrompts: Boolean,
    hasRewriteText: Boolean,
): Boolean = text.isNotEmpty() || hasAttachments || hasQueuedPrompts || hasRewriteText

internal fun isDraftPersistenceConfirmed(
    hasComposerContent: Boolean,
    composerConfirmed: Boolean,
    hasRewrite: Boolean,
    rewriteConfirmed: Boolean,
): Boolean =
    (hasComposerContent || hasRewrite) &&
        (!hasComposerContent || composerConfirmed) &&
        (!hasRewrite || rewriteConfirmed)

internal fun shouldShowRevokedDraftNotice(
    allowHistory: Boolean,
    allowDraft: Boolean,
    hasPreservedDraft: Boolean,
    draftPersistenceConfirmed: Boolean,
): Boolean = !allowHistory && !allowDraft && hasPreservedDraft && draftPersistenceConfirmed

internal fun revokedBotDraftReassurance(locale: HermesLocale = HermesLocale.ZH_CN): String =
    when (locale) {
        HermesLocale.EN -> "Your draft is saved on this device."
        HermesLocale.AR -> "تم الاحتفاظ بمسودتك على هذا الجهاز."
        else -> "草稿已保留在本机"
    }

// Use the same first line for the completed reply and its actions so the transcript stays put during persistence.
private fun Modifier.replyActionLine(): Modifier = heightIn(min = HandTarget)

// ============================================================================
// 聊天页：极简消息流 + 本轮子代理单行状态 + 最底无标题审批卡 + 输入区
// ============================================================================

/**
 * Reserves a usable transcript viewport height (`>= 120.dp` whenever the chat body permits)
 * so stacked composer chrome, attachments, replies, paused queue cards, and refusal banners
 * scroll internally instead of collapsing the transcript while the IME is open.
 */
internal fun computeChatBottomSectionMaxHeight(
    sectionHeight: Dp,
    imeOpen: Boolean,
): Dp {
    if (sectionHeight == Dp.Infinity) return Dp.Infinity
    val safeHeight = sectionHeight.coerceAtLeast(0.dp)
    val minTranscript =
        when {
            safeHeight >= 240.dp -> 120.dp
            imeOpen && safeHeight >= 180.dp -> (safeHeight * 0.4f).coerceAtLeast(72.dp)
            else -> (safeHeight * 0.4f).coerceAtLeast(0.dp)
        }
    return (safeHeight - minTranscript).coerceAtLeast(0.dp)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatScreen(
    p: Palette,
    session: SessionState,
    access: ChatSessionAccess,
    history: ChatHistoryPaging,
    turns: ChatTurnActions,
    composer: ChatComposerSlice,
    modifier: Modifier = Modifier,
    choices: ChoiceCardActions? = null,
    voice: VoiceDictationSlice = VoiceDictationSlice(),
    slash: ChatSlashSlice = ChatSlashSlice(),
    rewind: ChatRewindSlice = ChatRewindSlice(),
    group: ChatGroupSlice? = null,
    transcript: ChatTranscriptToolsSlice = ChatTranscriptToolsSlice(),
    branching: ChatBranchSlice = ChatBranchSlice(),
    controls: ChatStatusAndControlsSlice = ChatStatusAndControlsSlice(),
    liveTasks: ChatInlineTasksSlice = ChatInlineTasksSlice(),
    reactions: ChatReactionsSlice? = null,
    queueControls: ChatQueueControlsSlice = ChatQueueControlsSlice(),
    accounts: ChatSurfaceAccountsSlice = ChatSurfaceAccountsSlice(),
    scrollState: ScrollState = rememberScrollState(),
    readingLayout: ChatReadingLayout = remember(session) { ChatReadingLayout() },
    debug: ChatDebugHooks? = null,
) {
    val hint = access.hint
    val allowHistory = access.allowHistory
    val historyBlockedMessage = access.historyBlockedMessage
    val allowDraft = access.allowDraft
    val allowChat = access.allowChat
    val allowAttachments = access.allowAttachments
    val minimal = access.minimal
    val assistantProfile = access.assistantProfile ?: session.botProfile
    val externalChannelLabel = access.externalChannelLabel
    val availableHeight = access.availableHeight
    val composerLayoutVariant = access.composerLayoutVariant
    val progressiveLongerApproval = access.progressiveLongerApproval
    val selectableTranscript = access.selectableTranscript

    val loadScope = history.loadScope
    val loadPage = history.loadPage
    val onRetryHistory = history.onRetryHistory
    val cachedMatch = history.cachedMatch
    val sourceToReveal = history.sourceToReveal
    val onSourceRevealed = history.onSourceRevealed
    val promptToReveal = history.promptToReveal
    val onPromptRevealed = history.onPromptRevealed
    val readState = history.readState
    val unreadResults = history.unreadResults
    val resultInbox = history.resultInbox
    val onConversationDisplayed = history.onConversationDisplayed
    val displayChoice = history.displayChoice ?: LocalTranscriptDisplay.current
    val messageAttachments = history.messageAttachments

    val onSend = turns.onSend
    val onStop = turns.onStop
    val onRetry = turns.onRetry
    val onRetryAction = turns.onRetryAction
    val onReviewRunning = turns.onReviewRunning
    val onTakeOver = turns.onTakeOver
    val onRefreshUnavailableRoute = turns.onRefreshUnavailableRoute
    val onDeviceEngine = access.onDeviceEngine
    val onSettled = turns.onSettled
    val onTogglePart = turns.onTogglePart
    val onApproval = turns.onApproval
    val onClarify = turns.onClarify
    val runningInput = turns.runningInput
    val allowSessionApproval = turns.allowSessionApproval
    val verifiedLiveReply = turns.verifiedLiveReply
    val onVerifyLiveReply = turns.onVerifyLiveReply
    val recoveryActions = turns.recoveryActions

    val queue = composer.queue
    val queueActions = composer.queueActions
    val attachmentIntake = composer.attachmentIntake
    val onSendDroppedPhoto = composer.onSendDroppedPhoto
    val onQuote: (String) -> Boolean = composer.onQuote ?: { session.appendToDraft(it) }
    val references = composer.references
    val onInsertInquiry = composer.onInsertInquiry
    val nativeActions = composer.nativeActions
    val features = composer.features
    val mentionCandidates = composer.mentionCandidates
    val onComposerFocusChanged = composer.onComposerFocusChanged
    val keyboardOwnerCurrent = composer.keyboardOwnerCurrent
    val keyboardSubmissionAllowed = composer.keyboardSubmissionAllowed
    val onRewriteAsNew = composer.onRewriteAsNew

    val cardPhaseFor = choices?.cardPhaseFor
    val onChooseOption = choices?.onChooseOption

    val voiceAction = voice.voiceAction
    val voiceState = voice.voiceState
    val onCancelVoiceRecording = voice.onCancelVoiceRecording
    val onFinishVoiceRecording = voice.onFinishVoiceRecording
    val onUpdateVoiceSlideToCancel = voice.onUpdateVoiceSlideToCancel
    val onRetryVoiceTranscribe = voice.onRetryVoiceTranscribe
    val onDiscardVoiceFailed = voice.onDiscardVoiceFailed
    val onSpeakReply = voice.onSpeakReply

    val slashCapabilities = slash.slashCapabilities
    val onSlashCommand = slash.onSlashCommand
    val commandAllowed = slash.commandAllowed
    val onConfirmWorkflowTurn = slash.onConfirmWorkflowTurn
    val onLoadHandoff = slash.onLoadHandoff
    val handoffBusy = slash.handoffBusy
    val handoffError = slash.handoffError
    val onConfirmHandoff = slash.onConfirmHandoff

    val canEditResend = rewind.canEditResend
    val onEditResend = rewind.onEditResend
    val onUndoLastTurn = rewind.onUndoLastTurn
    val canRegenerateLast = rewind.canRegenerateLast
    val regenerateBusy = rewind.regenerateBusy
    val onRegenerateLast = rewind.onRegenerateLast
    val pendingRewindRecovery = rewind.pendingRewindRecovery
    val onRestorePendingRewind = rewind.onRestorePendingRewind
    val onCheckPendingRewindProgress = rewind.onCheckPendingRewindProgress
    val onBringBackPendingRewindDraft = rewind.onBringBackPendingRewindDraft
    val onDismissPendingRewind = rewind.onDismissPendingRewind

    val locationSharingRoom = group?.locationSharingRoom
    val groupHistory = group?.groupHistory
    val groupTimeline = group?.groupTimeline
    val onRevealGroupEvent = group?.onRevealGroupEvent ?: {}
    val onWorkgroupProposal = group?.onWorkgroupProposal

    val transcriptRequest = transcript.transcriptRequest
    val sharing = transcript.sharing
    val onCloseTranscriptTool = transcript.onCloseTranscriptTool
    val timelineRemoteEntries = transcript.timelineRemoteEntries
    val timelineBookmarkedIds = transcript.timelineBookmarkedIds
    val questionsOnlyReadingMode = transcript.questionsOnlyReadingMode
    val onExitQuestionsOnly = transcript.onExitQuestionsOnly
    val onOpenTimelineSheet = transcript.onOpenTimelineSheet
    val onTimelineJumpToNode = transcript.onTimelineJumpToNode
    val onReplyJump = transcript.onReplyJump

    val forkingRow = branching.forkingRow
    val onBranch = branching.onBranch
    val onBranchWithDraft = branching.onBranchWithDraft
    val onOpenBranches = branching.onOpenBranches

    val sidePanel = controls.sidePanel
    val contextSummary = controls.contextSummary
    val onOpenContextUsage = controls.onOpenContextUsage
    val sessionChoices = controls.sessionChoices
    val onOpenModelParameters = controls.onOpenModelParameters
    val statusBarConfig = controls.statusBarConfig
    val liveMetrics = controls.liveMetrics
    val onOpenAnalytics = controls.onOpenAnalytics
    val compactingContext = controls.compactingContext
    val contextCompacted = controls.contextCompacted

    val toolFullOutputs = liveTasks.toolFullOutputs
    val onLoadToolFullOutput = liveTasks.onLoadToolFullOutput
    val subagentRoster = liveTasks.subagentRoster
    val teammateWaits = liveTasks.teammateWaits
    val onOpenTeammateTarget = liveTasks.onOpenTeammateTarget
    val btwExchanges = liveTasks.btwExchanges
    val onDismissBtw = liveTasks.onDismissBtw
    val backgroundTasks = liveTasks.backgroundTasks
    val onDismissBackgroundTask = liveTasks.onDismissBackgroundTask
    val moaProgress = liveTasks.moaProgress
    val moaReferencesByRowId = liveTasks.moaReferencesByRowId
    val moaAggregatorByRowId = liveTasks.moaAggregatorByRowId

    val reactionsByRowId = reactions?.reactionsByRowId.orEmpty()
    val pendingReactionByRowId = reactions?.pendingReactionByRowId.orEmpty()
    val allowReactions = reactions?.allowReactions == true
    val onToggleReaction = reactions?.onToggleReaction

    val serverQueue = queueControls.serverQueue
    val detachedHold = queueControls.detachedHold
    val goalStrip = queueControls.goalStrip

    val toolAccount = accounts.toolAccount
    val phoneAssistAccount = accounts.phoneAssistAccount
    val libraryActions = accounts.libraryActions
    val linkPreviews = accounts.linkPreviews

    val debugScrollObserver = debug?.scrollObserver
    val debugTranscriptRecompositionCounter = debug?.transcriptRecompositionCounter

    val fillContext = androidx.compose.ui.platform.LocalContext.current
    val fillProfile = session.botProfile
    val fillSessionKey = session.key
    val fillSourceEligible =
        phoneAssistAccount != null &&
            !fillProfile.isNullOrBlank() &&
            !minimal &&
            allowHistory &&
            allowChat &&
            !session.directoryViewOnly &&
            !session.directoryLegacy &&
            !session.showingPreview &&
            !session.previewUnavailable &&
            session.hostedRoomKey == null &&
            locationSharingRoom == null
    val fillAccount = phoneAssistAccount.takeIf { fillSourceEligible }
    val fillReply =
        PhoneAssist.rememberReplyFiller(
            account = fillAccount,
            profile = fillProfile.takeIf { fillSourceEligible },
            sessionKey = fillSessionKey,
            session = session.takeIf { fillSourceEligible },
        )
    LaunchedEffect(fillAccount, fillProfile, fillSessionKey, fillSourceEligible, session.displayHistory) {
        PhoneAssist.syncActiveReplyChat(
            account = fillAccount,
            profile = fillProfile.takeIf { fillSourceEligible },
            sessionKey = fillSessionKey,
            displayed = if (fillSourceEligible) session.displayHistory else emptyList(),
        )
    }
    val latestMinimal by rememberUpdatedState(minimal)
    val latestAllowHistory by rememberUpdatedState(allowHistory)
    val latestAllowChat by rememberUpdatedState(allowChat)
    val latestLocationSharingRoom by rememberUpdatedState(locationSharingRoom)
    val latestPhoneAssistAccount by rememberUpdatedState(phoneAssistAccount)
    val invalidFillMessage = stringResource(R.string.reply_fill_source_changed)
    val editing = session.rewrite?.takeIf { allowHistory && !session.previewUnavailable }
    val savedRewrite =
        session.rewriteText?.takeIf {
            allowHistory && !session.previewUnavailable && editing == null && pendingRewindRecovery == null
        }
    if (editing != null) {
        LaunchedEffect(session, editing) {
            snapshotFlow { editing.editor.text.toString() }.collect { session.saveRewrite(editing) }
        }
        DisposableEffect(session, editing) { onDispose { session.saveRewrite(editing) } }
    }
    val canBeginRewrite =
        editing == null &&
            savedRewrite == null &&
            allowHistory &&
            allowChat &&
            !minimal &&
            !session.directoryViewOnly &&
            !session.previewUnavailable &&
            !session.groupSending &&
            !session.running &&
            !session.preparingPhonePrompt &&
            voiceState == VoiceDictationState.Idle &&
            pendingRewindRecovery == null &&
            transcriptRequest == null
    val messages = if (allowHistory) session.displayHistory else emptyList()
    val messageGap = HermesDesign.dimens.spacing.messageGap
    val timelineNodes =
        remember(messages, timelineRemoteEntries, timelineBookmarkedIds) {
            mergeTimelineWithServerIndex(
                deriveLoadedTimelineNodes(messages, timelineBookmarkedIds),
                timelineRemoteEntries,
                timelineBookmarkedIds,
            )
        }
    val live = if (allowHistory && !session.previewUnavailable) session.live else null
    val forkPreview = if (allowHistory) session.forkPreview else emptyList()
    val subagentTurns = if (allowHistory && !session.previewUnavailable) session.retainedSubagents else emptyList()
    val visibleCachedMatch = if (allowHistory && !session.previewUnavailable) cachedMatch else null
    val liveAdmission = live?.native?.admissionId
    val liveNotice = live?.native?.delegationNoticeMessage(live.startedAt)
    val watchStatus = session.subagentWatchStatus
    val confirmedTargets = session.confirmedSubagentTargets
    var pullingHistory by remember(session) { mutableStateOf(false) }
    var earlierReplyUnavailable by remember(session) { mutableStateOf(false) }
    val showUnanchored = session.noMore || session.historyError != null || earlierReplyUnavailable
    val waitingForSubagentHistory =
        messages.isEmpty() && !showUnanchored && session.appliedHistory == null && subagentTurns.any { it.parentFinished }
    val stream = live?.native
    val childTimeline =
        remember(
            messages,
            subagentTurns,
            liveAdmission,
            watchStatus,
            confirmedTargets,
            visibleCachedMatch,
            liveNotice,
            showUnanchored,
            stream,
            stream?.userMessage,
            stream?.confirmedInputRow,
            stream?.projectedRowId,
            stream?.hiddenInputRow,
            stream?.inputQueued,
            stream?.completion?.status,
        ) {
            subagentTimelineMessages(
                messages,
                subagentTurns,
                liveAdmission,
                showUnanchored = showUnanchored,
            ).withSearchMatch(visibleCachedMatch).withLiveInput(stream).withLiveDelegationNotice(liveNotice)
        }
    val completeTimeline =
        remember(forkPreview, childTimeline, editing) {
            val complete = if (forkPreview.isEmpty()) childTimeline else forkPreview + childTimeline
            val target = editing?.message?.serverId
            if (target == null) {
                complete
            } else {
                complete.takeWhile { it.message.role != "user" || it.message.serverId != target }
            }
        }
    // Keep stored calls in chronological order, even when only one of them is replayed.
    val currentTools = live?.toolParts.orEmpty()
    val matches =
        remember(
            messages,
            stream,
            stream?.userMessage,
            stream?.confirmedInputRow,
            stream?.projectedRowId,
            stream?.inputQueued,
            liveAdmission,
            currentTools,
        ) {
            messages.runningTools(stream, currentTools)
        }
    val timeline = remember(completeTimeline, matches) { completeTimeline.showRunningTools(matches) }
    // The live row owns the text subscription. Other readers need only the tools, process
    // structure or completed attachments, never each increment of the answer.
    val projection =
        remember(live, matches) {
            derivedStateOf { LivePartProjection(live?.parts.orEmpty(), matches) }
        }
    val projectedTools = remember(currentTools, matches) { LivePartProjection(currentTools, matches).parts }
    val folds = rememberProcessFolds(displayChoice, timeline, live, projection)
    val historyError =
        if (!allowHistory) {
            historyBlockedMessage ?: REVOKED_BOT_HISTORY_ERROR
        } else {
            session.historyError
        }
    val reading = readingLayout
    val switchFade = rememberHermesSwitchFade(session.key)
    val requestedSource by rememberUpdatedState(sourceToReveal)
    val currentCachedMatch by rememberUpdatedState(visibleCachedMatch)
    val clearSourceRequest by rememberUpdatedState(onSourceRevealed)
    val clearPromptRequest by rememberUpdatedState(onPromptRevealed)

    var localContextSheetOpen by remember(session.key) { mutableStateOf(false) }
    var pendingUndo by remember(session, allowHistory, allowChat) { mutableStateOf<ComposerCommand?>(null) }
    var pendingRewind by remember(session, allowHistory, allowChat) { mutableStateOf<ComposerCommand?>(null) }
    var pendingHandoff by remember(session, allowHistory, allowChat) { mutableStateOf<ComposerCommand?>(null) }
    var pendingRetry by remember(session, allowHistory, allowChat) { mutableStateOf<ComposerRetry?>(null) }
    var statusDialog by remember(session, allowHistory) { mutableStateOf(false) }
    var showMessageTime by remember(session) { mutableStateOf(false) }

    val isCompactingContext = compactingContext || sessionChoices?.compacting == true
    var recentlyCompacted by remember(session.key) { mutableStateOf(false) }
    var wasCompacting by remember(session.key) { mutableStateOf(isCompactingContext) }
    LaunchedEffect(isCompactingContext) {
        if (wasCompacting && !isCompactingContext) {
            recentlyCompacted = true
        }
        wasCompacting = isCompactingContext
    }
    LaunchedEffect(live != null) {
        if (live != null) recentlyCompacted = false
    }
    val showCompactedDivider = !isCompactingContext && (contextCompacted || recentlyCompacted)

    val railScrubbing = remember(session) { mutableStateOf(false) }
    val railVisible = remember(session) { mutableStateOf(false) }
    LaunchedEffect(scrollState, railScrubbing, railVisible) {
        snapshotFlow { scrollState.isScrollInProgress || railScrubbing.value }
            .collectLatest { active ->
                if (active) {
                    railVisible.value = true
                } else if (railVisible.value) {
                    kotlinx.coroutines.delay(1_200L)
                    railVisible.value = false
                }
            }
    }

    val openContextSheet: (() -> Unit)? =
        when {
            onOpenContextUsage != null -> onOpenContextUsage
            contextSummary != null -> ({ localContextSheetOpen = true })
            else -> null
        }

    val bottomRoundSubagentState by
        remember(timeline, live, subagentRoster, session.historySessionId) {
            derivedStateOf(structuralEqualityPolicy()) {
                deriveSubagentBottomRoundState(timeline, live, subagentRoster, session.historySessionId)
            }
        }

    val density = LocalDensity.current
    val nearBottomPx = with(density) { 8.dp.roundToPx() }
    val leavePx = with(density) { 48.dp.roundToPx() }
    val footerPaddingPx = with(density) { 16.dp.roundToPx() }

    val scrollController =
        remember(session, scrollState, reading) {
            val initial =
                when {
                    sourceToReveal != null -> ChatScrollMode.RevealingSource(sourceToReveal)
                    session.readingPosition != null -> ChatScrollMode.AnchoredReading
                    live == null && (session.historySessionId != null || subagentTurns.any { it.parentFinished }) ->
                        ChatScrollMode.OpeningReply
                    else -> ChatScrollMode.FollowLatest
                }
            ChatScrollController(session, scrollState, reading, initial)
        }
    val end =
        remember(timeline, scrollController.isOpeningReply) {
            if (scrollController.isOpeningReply) timeline.reopenedEnd() else ReopenedTranscriptEnd.Latest
        }
    val currentTimeline by rememberUpdatedState(timeline)
    SideEffect {
        scrollController.syncInputs(
            nearBottomPx = nearBottomPx,
            leavePx = leavePx,
            footerPaddingPx = footerPaddingPx,
            editingActive = editing?.message != null,
            currentEnd = end,
            requestedSource = sourceToReveal,
            onClearSource = onSourceRevealed,
            debugObserver = debugScrollObserver,
        )
    }
    LaunchedEffect(scrollController, editing?.message != null) {
        scrollController.onEditingChanged(editing?.message != null)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(scrollController, lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) {
                    scrollController.captureAnchoredPositionIfNeeded()
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            scrollController.captureAnchoredPositionIfNeeded()
        }
    }

    // Effect 1: layout, stream-advance, and scroll-idle observer (single owner).
    LaunchedEffect(scrollController, live) {
        launch {
            snapshotFlow { Triple(scrollState.maxValue, scrollState.viewportSize, reading.revision) }
                .collect { (max, _, _) ->
                    if (max == Int.MAX_VALUE) return@collect
                    when (scrollController.mode) {
                        is ChatScrollMode.FollowLatest,
                        is ChatScrollMode.OpeningReply,
                        is ChatScrollMode.RewriteTail,
                        -> scrollController.stick(ChatScrollReason.FollowStick)
                        is ChatScrollMode.AnchoredReading -> scrollController.syncAnchoredReading()
                        is ChatScrollMode.RevealingSource -> Unit
                    }
                }
        }
        if (live != null) {
            launch {
                snapshotFlow { live.displayedPartIndex to live.displayedChars }
                    .collect { scrollController.stick(ChatScrollReason.StreamAdvance) }
            }
        }
        launch {
            snapshotFlow { scrollState.isScrollInProgress }.collect { inProgress ->
                if (!inProgress) scrollController.onScrollIdle()
            }
        }
    }

    val reducedMotion = rememberReducedMotion()
    val isReducedMotion by rememberUpdatedState(reducedMotion)
    val composing =
        remember(session) {
            derivedStateOf(structuralEqualityPolicy()) {
                session.composerEditor.text.isNotEmpty() || session.draftAttachments.isNotEmpty() || session.groupSending
            }
        }
    LaunchedEffect(scrollController, live) {
        if (live != null) {
            scrollController.previewTurn = null
        } else {
            snapshotFlow { composing.value }.collect { if (it) scrollController.previewTurn = null }
        }
    }
    LaunchedEffect(scrollController, live) {
        val turn = live ?: return@LaunchedEffect
        scrollController.stick(ChatScrollReason.StreamAdvance)
        try {
            val pace = ReplyPace()
            while (true) {
                if (turn.backlog <= 0) {
                    if (turn.finished) break
                    pace.step(0, 0)
                    snapshotFlow { turn.backlog > 0 || turn.finished }.first { it }
                    continue
                }
                if (isReducedMotion) {
                    turn.snapToEnd()
                } else {
                    withFrameNanos { now -> turn.advance(pace.step(now, turn.backlog)) }
                }
            }
        } finally {
            if (turn.finished) {
                if (turn.endedStatus == "completed" && !composing.value && !isReducedMotion) {
                    scrollController.previewTurn = turn.startedAt
                }
                onSettled(turn)
            }
        }
    }

    suspend fun loadMore(): Boolean {
        if (!allowHistory) return false
        val inserted = loadEarlierMessages(session, loadPage)
        if (inserted || session.noMore) earlierReplyUnavailable = false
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
    val currentConfirmedEnd by rememberUpdatedState(confirmedEnd)
    val currentLivePresent by rememberUpdatedState(live != null)
    // Effect 2: OpeningReply coordinator (does not self-cancel on session.serverLoaded).
    LaunchedEffect(scrollController, session, scrollController.isOpeningReply, allowHistory) {
        if (!scrollController.isOpeningReply) return@LaunchedEffect
        snapshotFlow { Triple(currentConfirmedEnd, currentLivePresent, requestedSource != null) }.collect { (tail, hasLive, revealing) ->
            if (!scrollController.isOpeningReply) return@collect
            if (revealing) return@collect
            if (hasLive || tail == ReopenedTranscriptEnd.Latest) {
                scrollController.finishOpeningReplyToFollow(scrollNow = true)
            } else if (tail == ReopenedTranscriptEnd.EarlierPage) {
                if (session.loadingMore) {
                    snapshotFlow { !session.loadingMore }.first { it }
                    if (!scrollController.isOpeningReply ||
                        requestedSource != null ||
                        currentLivePresent ||
                        !session.awaitingEarlierReply ||
                        currentConfirmedEnd != ReopenedTranscriptEnd.EarlierPage
                    ) {
                        return@collect
                    }
                }
                if (session.noMore) {
                    scrollController.finishOpeningReplyToFollow(scrollNow = true)
                } else {
                    val before = session.messages.firstNotNullOfOrNull { it.serverId }
                    val inserted = loadScope.async { loadMore() }.await()
                    val oldest = session.messages.firstNotNullOfOrNull { it.serverId }
                    if (scrollController.isOpeningReply &&
                        requestedSource == null &&
                        !currentLivePresent &&
                        (!inserted || (!session.noMore && (oldest == null || oldest == before)))
                    ) {
                        earlierReplyUnavailable = !session.noMore
                        session.awaitingEarlierReply = false
                        session.cachedPreview = emptyList()
                        scrollController.finishOpeningReplyToFollow(scrollNow = true)
                    }
                }
            }
        }
    }
    // Effect 3: Multi-page AnchoredReading cold-start restore.
    LaunchedEffect(
        scrollController,
        session,
        allowHistory,
        session.historyError == null,
        scrollController.mode is ChatScrollMode.AnchoredReading,
    ) {
        val initialPosition = session.readingPosition ?: return@LaunchedEffect
        if (!allowHistory || scrollController.mode !is ChatScrollMode.AnchoredReading || scrollController.userMovedScroll) {
            return@LaunchedEffect
        }
        if (requestedSource != null || session.historyError != null) return@LaunchedEffect

        fun stillRestoring(): Boolean =
            !scrollController.userMovedScroll &&
                scrollController.mode is ChatScrollMode.AnchoredReading &&
                requestedSource == null &&
                session.readingPosition === initialPosition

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
            scrollController.restoreAnchoredReading(it)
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
                scrollController.restoreAnchoredReading(it)
                return@LaunchedEffect
            }
        }

        if (!awaitTimelineLayout()) return@LaunchedEffect
        reading.restore(initialPosition)?.let {
            scrollController.restoreAnchoredReading(it)
            return@LaunchedEffect
        }
        if (!loadStopped && session.historyError == null && session.noMore) {
            scrollController.abandonMissingReadingAnchor()
        }
    }
    // Effect 4: RevealingSource coordinator.
    LaunchedEffect(scrollController, session, sourceToReveal, allowHistory) {
        val request = sourceToReveal ?: return@LaunchedEffect

        fun current() = requestedSource === request && allowHistory && request.belongsTo(session)

        fun loaded() =
            (
                request.reply == null &&
                    request.original == null &&
                    !request.expectQuestion &&
                    request.rowId != null &&
                    currentCachedMatch?.serverId == request.rowId
            ) ||
                request.hasCandidate(session)
        if (!current()) {
            clearSourceRequest(request)
            return@LaunchedEffect
        }

        if (request.followLatest) {
            scrollController.jumpToBottom()
            return@LaunchedEffect
        }
        val (priorMode, priorPos) = scrollController.beginSourceReveal(request)
        while (current() &&
            !loaded() &&
            !session.noMore &&
            request.original == null &&
            (request.rowId == null || session.messages.none { it.serverId == request.rowId })
        ) {
            if (session.historyRetrying || session.loadingMore || session.directoryOpening) {
                snapshotFlow {
                    !current() || !session.historyRetrying && !session.loadingMore && !session.directoryOpening
                }.first { it }
            }
            if (!current() || loaded() || session.noMore) break
            if (request.reply != null && session.historyError != null) break
            val old = session.serverLoaded
            loadMore()
            if (session.serverLoaded <= old) break
        }

        // A cached search hit cannot substantiate a different quote. Check the page we actually
        // loaded, wait for it to replace any old layout, then check again before scrolling.
        val id = request.resolvedRow(session)
        val top =
            if (current() && loaded() && (id != null || request.original != null || request.returnTo != null)) {
                withTimeoutOrNull(3_000L) {
                    withFrameNanos { }
                    withFrameNanos { }
                    snapshotFlow {
                        reading.revision
                        if (scrollState.maxValue == Int.MAX_VALUE || scrollState.viewportSize <= 0) {
                            null
                        } else {
                            when {
                                request.returnTo != null -> reading.restore(request.returnTo)
                                id != null -> reading.source(id, request.reply?.message?.author ?: request.original?.role)
                                request.original != null -> session.displayedOriginal(request.original)?.let(reading::exactLocal)
                                else -> null
                            }
                        }
                    }.filterNotNull().first()
                }
            } else {
                null
            }
        if (current()) {
            if (top != null && loaded() && request.resolvedRow(session) == id) {
                scrollController.completeSourceRevealSuccess(top)
                if (request.prefetchEarlier && session.historyError == null && !session.noMore) {
                    loadScope.launch {
                        if (request.belongsTo(session) && !session.loadingMore && request.hasCandidate(session)) loadMore()
                    }
                }
            } else {
                scrollController.completeSourceRevealFallback(priorMode, priorPos)
                session.queueNotice =
                    when {
                        request.reply != null -> "无法核实原消息，仍可查看引用内容"
                        request.returnTo != null -> "原位置已变化。请重新选择提问。"
                        session.historyError != null -> "无法加载原消息。检查连接后重试。"
                        else -> "消息已变化。请重新搜索。"
                    }
            }
        }
        clearSourceRequest(request)
    }

    // A pinned request changes the card above the composer, never the transcript position.
    var selectedPrompt by remember(live) { mutableStateOf<String?>(null) }
    val pendingSection =
        promptToReveal?.let { target ->
            live
                ?.takeIf { !it.finished && (target.startedAt == null || target.startedAt == it.startedAt) }
                ?.promptParts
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

    val jumpThresholdPx = with(density) { 140.dp.roundToPx() }
    val showJump =
        remember(session, scrollController, scrollState, jumpThresholdPx) {
            derivedStateOf {
                val max = scrollState.maxValue
                !(scrollController.isFollowing || (scrollController.mode as? ChatScrollMode.RewriteTail)?.pinnedToTail == true) &&
                    scrollState.viewportSize > 0 &&
                    max != Int.MAX_VALUE &&
                    (max - scrollState.value) > jumpThresholdPx
            }
        }

    val canSend = allowHistory && session.canSubmitInDirectory()
    val reviewWorkgroup =
        onWorkgroupProposal?.takeIf {
            canSend &&
                allowChat &&
                !minimal &&
                editing == null &&
                transcriptRequest == null &&
                locationSharingRoom == null &&
                session.hostedRoomKey == null &&
                !session.directoryLegacy &&
                !session.showingPreview &&
                !session.previewUnavailable
        }
    val editorFocus = remember(session) { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var focusAfterQuote by remember(session) { mutableIntStateOf(0) }
    var replacement by remember(session, session.historySessionId, allowHistory, allowChat, pendingRewindRecovery) {
        mutableStateOf<DraftReplacement?>(null)
    }

    fun applyReplacement(request: DraftReplacement) {
        replacement = null
        if (!allowHistory || !allowChat || session.previewUnavailable) return
        val applied =
            if (request.recovery == null) {
                session.replaceDraft(request)
            } else {
                onBringBackPendingRewindDraft?.invoke(request) == true
            }
        if (applied) focusAfterQuote++
    }

    fun requestReplacement(request: DraftReplacement) {
        if (request.needsConfirmation) replacement = request else applyReplacement(request)
    }
    replacement?.let { request ->
        DraftReplacementDialog(request, onDismiss = { replacement = null }, onConfirm = { applyReplacement(request) })
    }
    LaunchedEffect(focusAfterQuote) {
        if (focusAfterQuote > 0 && editorFocus.requestFocus()) keyboard?.show()
    }
    val replySelection =
        remember(
            session,
            session.botProfile,
            session.sessionId,
            session.historySessionId,
            session.accessRevision,
            session.historyEpoch,
            allowHistory,
            session.previewUnavailable,
        ) { ReplySelection() }
    val canReply =
        canSend &&
            allowChat &&
            !minimal &&
            editing == null &&
            transcriptRequest == null &&
            locationSharingRoom == null &&
            session.hostedRoomKey == null &&
            !session.directoryLegacy &&
            !session.showingPreview &&
            !session.previewUnavailable &&
            session.forkPreview.isEmpty()
    replySelection.proposal?.takeIf { allowHistory }?.let {
        ReplyChoiceDialog(it, session, features, canReply, onQuote, { focusAfterQuote++ }) { replySelection.proposal = null }
    }
    val quote: ((String) -> Boolean)? =
        if (canSend && editing == null && transcriptRequest == null) {
            { selected ->
                if (canReply && replySelection.propose(session, selected)) {
                    true
                } else {
                    onQuote(quotedPassage(selected)).also { if (it) focusAfterQuote++ }
                }
            }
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

    val rewindById =
        remember(timeline, messages, allowHistory, session.showingPreview, session.forkPreview, visibleCachedMatch) {
            if (!allowHistory || session.showingPreview || session.forkPreview.isNotEmpty()) {
                emptyMap()
            } else {
                rewindCandidatesById(session.messages, timeline, visibleCachedMatch)
            }
        }
    val rewindCandidates = remember(rewindById) { rewindById.values.toList().asReversed() }
    val followingMessages = remember(timeline) { timeline.followingConversation() }

    val picking = allowHistory && transcriptRequest?.tool == TranscriptTool.Share
    val pick =
        if (picking && sharing != null) {
            val speaker = assistantProfile ?: appDisplayName()
            val shareResources = LocalResources.current
            val attachmentLabel: (String) -> String = { shareResources.getString(R.string.parity_share_attachment, it) }
            val untitledAttachment: (Int) -> String = {
                shareResources.getString(R.string.transcript_untitled_attachment, it)
            }
            val entries =
                remember(locationSharingRoom, groupHistory?.events, timeline, speaker, shareResources) {
                    if (locationSharingRoom == null) {
                        privateTranscript(
                            timeline.filter { row ->
                                row.historyIndex != null &&
                                    row.message !== visibleCachedMatch &&
                                    row.message.completedReply &&
                                    row.message.nativeFailure == null
                            },
                            speaker,
                            sharing = true,
                            attachmentLabel = attachmentLabel,
                            untitledAttachment = untitledAttachment,
                        )
                    } else {
                        groupTranscript(
                            locationSharingRoom,
                            groupHistory?.events.orEmpty().filter { it.canShareMessage() },
                            attachmentLabel = attachmentLabel,
                            untitledAttachment = untitledAttachment,
                        )
                    }
                }
            rememberTranscriptPick(entries, transcriptRequest.origin, sharing.allowed, sharing.sources)
        } else {
            null
        }
    if (transcriptRequest?.tool == TranscriptTool.Share && pick == null) {
        LaunchedEffect(Unit) { onCloseTranscriptTool() }
    }
    if (allowHistory && transcriptRequest?.tool == TranscriptTool.Search) {
        TranscriptToolDialog(
            session = session,
            initialQuery = transcriptRequest.initialQuery,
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
                    val target =
                        if (row.server != null) {
                            session.displayHistory.singleOrNull { it.serverId == row.server && it.role == row.role }
                        } else {
                            row.local as? ChatMsg
                        }
                    val location = target?.let(session::locateHistoryMessage)
                    if (location != null && (top == null || questionsOnlyReadingMode && row.role != "user")) {
                        if (questionsOnlyReadingMode && row.role != "user") onExitQuestionsOnly?.invoke()
                        onReplyJump(location)
                    } else if (top != null) {
                        scrollController.revealDirectTop(top)
                    } else {
                        session.queueNotice = "未能定位到原消息"
                    }
                }
                onCloseTranscriptTool()
            },
            onClose = onCloseTranscriptTool,
        )
    }

    val dock =
        rememberAttachmentDock(
            session.key,
            editing == null &&
                transcriptRequest == null &&
                allowHistory &&
                allowChat &&
                allowAttachments &&
                session.canOpenAttachmentPanel(),
        )
    val attachmentNotice = MIXED_GROUP_ATTACHMENT_NOTICE.takeIf { locationSharingRoom?.hasPeerOrUnknownMembers == true }
    val photoDrag = rememberChatPhotoDrag(session, dock, attachmentIntake, onSendDroppedPhoto, attachmentNotice)
    val currentDock by rememberUpdatedState(dock)

    fun beginRewrite(draft: InlineRewrite) {
        if (currentDock.open) currentDock.close()
        pendingRewind = null
        if (canBeginRewrite) session.rewrite = draft
    }
    PhotoDragChatColumn(p, photoDrag, session, modifier) {
        if (pick != null) {
            val partial =
                if (locationSharingRoom == null) {
                    editing != null || session.showingPreview || !session.historySessionId.isNullOrBlank() && !session.noMore
                } else {
                    groupHistory?.needsBackfill == true || groupHistory?.hasMore == true
                }
            val first =
                remember(pick.flow) {
                    reading
                        .capture(scrollState.value, scrollState.viewportSize)
                        ?.candidates
                        ?.firstOrNull()
                        ?.row
                }
            ShareMessageList(pick, first, Modifier.weight(1f).fillMaxWidth().readingWallpaper(HermesWallpaperArea.Chat))
            ShareSelectionBar(pick, locationSharingRoom?.name ?: session.displayTitle, partial, sharing?.photos, onCloseTranscriptTool)
            return@PhotoDragChatColumn
        }
        // A drawer or workspace can leave the transcript laid out and the
        // window focused. The host withdraws readState while it is covered.
        val canShowFeedback =
            readState != null &&
                editing == null &&
                replacement == null &&
                replySelection.proposal == null &&
                pendingHandoff == null &&
                !localContextSheetOpen &&
                pendingUndo == null &&
                pendingRetry == null &&
                !statusDialog &&
                pendingRewind == null &&
                scrollController.previewTurn == null &&
                sessionChoices?.menu == null &&
                sessionChoices?.confirmation == null
        var placed by remember(session, session.accessRevision, session.historySessionId) { mutableStateOf(false) }
        val conversationDisplayed =
            canShowFeedback &&
                allowHistory &&
                placed &&
                !session.previewUnavailable &&
                !session.stale &&
                !session.showingPreview &&
                (groupTimeline != null || timeline.isNotEmpty() || live != null)
        onConversationDisplayed?.invoke(conversationDisplayed)
        val readerVisible = conversationDisplayed && groupTimeline == null
        if (readerVisible) ResultReading(resultInbox, unreadResults, reading, scrollState, session)
        val activePromptMorph =
            if (editing == null && live != null && !live.finished && live.promptParts.any(Part::pendingQuestionOrApproval)) {
                ComposerPromptMorph(
                    live = live,
                    readState = readState.takeIf { readerVisible },
                    allowSessionApproval = allowSessionApproval,
                    notices = session.messageRequests(),
                    busy = session.approvalBusy,
                    selected = pendingSection ?: selectedPrompt,
                    onSelect = { selectedPrompt = it },
                    onApproval = onApproval,
                    onClarify = onClarify,
                    progressiveLongerApproval = progressiveLongerApproval,
                    stopPending = session.blocksPromptResponses(live),
                )
            } else {
                null
            }
        val scheme = MaterialTheme.colorScheme
        val typography = MaterialTheme.typography
        val sidePad = HermesDesign.windowProfile.metrics.composerHorizontalPadding
        val timelineJump = onTimelineJumpToNode
        val showTimelineRail =
            !minimal &&
                editing == null &&
                locationSharingRoom == null &&
                allowHistory &&
                timelineNodes.size >= 2 &&
                timelineJump != null
        val transcriptStartPad = maxOf(sidePad, 16.dp)
        val transcriptEndPad = maxOf(sidePad, 16.dp)
        val rowPad = Modifier.padding(start = transcriptStartPad, end = transcriptEndPad)

        val opening = session.projectStart?.takeIf { allowHistory && !session.previewUnavailable }
        if (opening != null) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = sidePad, end = sidePad, top = 6.dp)
                    .background(scheme.surfaceContainerLow, RoundedCornerShape(14.dp))
                    .padding(horizontal = 14.dp, vertical = 9.dp),
            ) {
                Text(opening.project.fields.name, color = scheme.primary, style = typography.labelLarge, maxLines = 1)
                opening.folder?.let { folder ->
                    Text(
                        folder.path,
                        style = typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                session.projectIssue?.let { Text(it, style = typography.bodySmall, color = scheme.error) }
            }
        }
        if (questionsOnlyReadingMode && onExitQuestionsOnly != null && locationSharingRoom == null && editing == null) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = HandTarget)
                        .clickable(role = Role.Button, onClick = onExitQuestionsOnly)
                        .padding(horizontal = sidePad)
                        .testTag("questions-only-mode-banner"),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(scheme.primaryContainer)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "仅看提问模式 · 点击显示全部回复",
                        style = typography.labelMedium,
                        color = scheme.onPrimaryContainer,
                    )
                }
            }
        }

        val imeOpen = WindowInsets.ime.getBottom(density) > 0
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val sectionHeight = maxHeight
            val effectiveAvailableHeight = minOf(sectionHeight, availableHeight)
            val bottomSectionMaxHeight = computeChatBottomSectionMaxHeight(sectionHeight, imeOpen)
            Column(Modifier.fillMaxSize()) {
                val messageArea =
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clipToBounds()
                        .onGloballyPositioned { placed = it.isAttached && !it.boundsInWindow().isEmpty }
                        .openChatSidePanel(sidePanel.takeIf { editing == null })
                        .photoMessageArea(photoDrag, dock)
                        .readingWallpaper(HermesWallpaperArea.Chat)

                if (locationSharingRoom != null && groupTimeline == null) {
                    Box(messageArea.padding(horizontal = sidePad), contentAlignment = Alignment.Center) {
                        Text("群聊已不可访问", color = scheme.onSurfaceVariant, style = typography.bodyMedium)
                    }
                } else if (groupTimeline != null) {
                    Box(messageArea) {
                        CompositionLocalProvider(
                            LocalGroupTyping provides composing,
                            LocalGroupRewrite provides
                                GroupRewriteActions(
                                    before = editing?.roomEvent?.seq,
                                    edit =
                                        if (canBeginRewrite && onRewriteAsNew != null) {
                                            { event -> beginRewrite(InlineRewrite(event.text, roomEvent = event)) }
                                        } else {
                                            null
                                        },
                                ),
                        ) {
                            if (selectableTranscript) {
                                TranscriptSelection("追问这段", quote) { ReadingDensity { groupTimeline(Modifier.fillMaxSize()) } }
                            } else {
                                ReadingDensity { groupTimeline(Modifier.fillMaxSize()) }
                            }
                        }
                    }
                } else if (timeline.isEmpty() && editing != null) {
                    Box(messageArea)
                } else if (timeline.isEmpty() && live == null) {
                    val openingHistory =
                        allowHistory &&
                            session.sessionId != null &&
                            (session.directoryOpening || session.historyRetrying || waitingForSubagentHistory)
                    Column(
                        messageArea.verticalScroll(rememberScrollState()).padding(horizontal = sidePad, vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = if (openingHistory) Arrangement.Top else Arrangement.Center,
                    ) {
                        when {
                            !allowHistory -> {
                                Text(
                                    historyBlockedMessage ?: REVOKED_BOT_HISTORY_ERROR,
                                    color = scheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                                val hasPreservedDraft =
                                    hasPreservedComposerDraft(
                                        text = session.composerEditor.text,
                                        hasAttachments = session.draftAttachments.isNotEmpty(),
                                        hasQueuedPrompts =
                                            session.queue.entries.isNotEmpty() ||
                                                session.queue.steering != null,
                                        hasRewriteText = session.rewriteText != null,
                                    )
                                if (shouldShowRevokedDraftNotice(
                                        allowHistory = allowHistory,
                                        allowDraft = allowDraft,
                                        hasPreservedDraft = hasPreservedDraft,
                                        draftPersistenceConfirmed = session.hasConfirmedPersistedDraft,
                                    )
                                ) {
                                    Text(
                                        text = revokedBotDraftReassurance(LocalHermesLocale.current),
                                        style = typography.bodySmall,
                                        color = scheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                        modifier =
                                            Modifier
                                                .padding(top = 6.dp)
                                                .fillMaxWidth()
                                                .semantics { liveRegion = LiveRegionMode.Polite }
                                                .testTag("revoked-bot-draft-preserved"),
                                    )
                                }
                            }
                            openingHistory ->
                                HermesShimmerChatBubbles(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                )
                            historyError != null ->
                                if (recoveryActions != null) {
                                    recoveryActions { focusAfterQuote++ }
                                } else {
                                    HistoryErrorBlock(historyError, onRetryHistory)
                                }
                            session.stale -> Text("找不到这段对话", color = scheme.onSurfaceVariant)
                            session.sessionId != null && session.directoryViewOnly ->
                                HermesEmptyStateArt(size = 128.dp, contentDescription = "暂无消息")
                            canSend -> HermesEmptyStateArt(size = if (opening == null) 148.dp else 106.dp)
                        }
                        if (isCompactingContext) {
                            Spacer(Modifier.height(12.dp))
                            ContextCompactingIndicator(p)
                        } else if (showCompactedDivider) {
                            Spacer(Modifier.height(12.dp))
                            ContextCompactedDivider()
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
                    ChatTranscriptWithPromptsHost(
                        modifier = messageArea,
                        p = p,
                        live = live,
                        readState = readState.takeIf { readerVisible },
                        allowSessionApproval = allowSessionApproval,
                        notices = session.messageRequests(),
                        busy = session.approvalBusy,
                        selected = pendingSection ?: selectedPrompt,
                        onSelect = { selectedPrompt = it },
                        onApproval = onApproval,
                        onClarify = onClarify,
                        showJump = showJump,
                        onJumpToBottom = scrollController::jumpToBottom,
                        promptHorizontalPadding = sidePad,
                        renderPromptsInline = editing != null,
                        progressiveLongerApproval = progressiveLongerApproval,
                        stopPending = live?.let(session::blocksPromptResponses) == true,
                    ) {
                        RefreshableContent(
                            refreshing = pullingHistory || session.historyRetrying || session.loadingMore,
                            onRefresh = {
                                if (session.noMore ||
                                    historyError != null ||
                                    forkPreview.isNotEmpty() ||
                                    (session.showingPreview && !session.awaitingEarlierReply)
                                ) {
                                    onRetryHistory()
                                } else if (!session.loadingMore) {
                                    loadScope.launch {
                                        pullingHistory = true
                                        try {
                                            loadMore()
                                        } finally {
                                            pullingHistory = false
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            val cardActions =
                                remember(
                                    cardPhaseFor,
                                    onChooseOption,
                                    canSend,
                                    allowChat,
                                    session.running,
                                    locationSharingRoom,
                                    session.hostedRoomKey,
                                ) {
                                    if (onChooseOption == null ||
                                        locationSharingRoom != null ||
                                        session.hostedRoomKey != null
                                    ) {
                                        null
                                    } else {
                                        CardActions(
                                            canChoose = canSend && allowChat && !session.running,
                                            phaseFor = cardPhaseFor ?: { ChoiceCardPhase.Idle },
                                            onChoose = onChooseOption,
                                        )
                                    }
                                }
                            val transcriptBody: @Composable () -> Unit = {
                                val completedLive = live?.takeIf { it.finished }
                                val liveReply =
                                    completedLive?.let { verifiedLiveReply?.invoke(it, projection.value.parts) }
                                val liveRow = liveReply?.row
                                LaunchedEffect(completedLive, liveRow?.serverId, liveRow?.sourceOwner) {
                                    if (completedLive != null && liveRow != null) {
                                        onVerifyLiveReply?.invoke(completedLive, liveRow)
                                    }
                                }
                                val replyFiles =
                                    rememberPrivateReplyFiles(
                                        toolAccount.takeIf { allowHistory && locationSharingRoom == null && forkPreview.isEmpty() },
                                        libraryActions,
                                        session,
                                        timeline,
                                        if (completedLive != null) liveReply?.parts ?: projection.value.parts else null,
                                        liveRow = liveRow,
                                    )
                                ReadingTranscript(
                                    scrollState,
                                    scrollController.nestedScrollConnection,
                                    reading,
                                    16.dp,
                                    displayChoice,
                                    scrollController::holdReadingPosition,
                                    switchFade,
                                    cardActions,
                                    rememberToolLocations(
                                        toolAccount.takeIf {
                                            allowHistory &&
                                                !session.previewUnavailable &&
                                                locationSharingRoom == null &&
                                                forkPreview.isEmpty()
                                        },
                                        session.botProfile,
                                        session.historySessionId,
                                        session.sessionId,
                                        timeline,
                                        projectedTools,
                                    ),
                                ) {
                                    debugTranscriptRecompositionCounter?.let { onRecompose ->
                                        SideEffect { onRecompose() }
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
                                        SubagentLines(p, bottomRoundSubagentState)
                                    }

                                    val renderSlice =
                                        rememberTranscriptRenderSlice(
                                            sessionKey = session.key,
                                            timeline = timeline,
                                            readingPosition = sourceToReveal?.returnTo ?: session.readingPosition,
                                            revealLocal =
                                                sourceToReveal?.original?.takeIf { it.serverId == null }?.let(
                                                    session::displayedOriginal,
                                                ),
                                            revealRowId =
                                                sourceToReveal?.takeIf { it.belongsTo(session) }?.let {
                                                    it.resolvedRow(session)
                                                        ?: it.rowId
                                                },
                                            reopenedReplyRowId = (end as? ReopenedTranscriptEnd.Reply)?.rowId,
                                            scrollState = scrollState,
                                            following = scrollController.isFollowing,
                                            ensureAnchorBeforePrepend = {
                                                session.readingPosition != null ||
                                                    reading.capture(scrollState.value, scrollState.viewportSize)?.also {
                                                        session.readingPosition = it
                                                    } != null
                                            },
                                            readingLayout = reading,
                                        )
                                    var previousRole: String? = null
                                    for (prevIdx in renderSlice.window.startIndex - 1 downTo 0) {
                                        val prevMsg = timeline[prevIdx].message
                                        if (folds.stored.getOrNull(prevIdx)?.isVisible(prevMsg.parts) == false) continue
                                        if (prevMsg.role == "assistant" &&
                                            prevMsg.parts.isNotEmpty() &&
                                            prevMsg.parts.all { it is Part.Subagent }
                                        ) {
                                            continue
                                        }
                                        previousRole = prevMsg.role
                                        break
                                    }
                                    for (idx in renderSlice.window.range) {
                                        val entry = timeline[idx]
                                        val fold = folds.stored.getOrNull(idx)
                                        val m = entry.message
                                        if (fold?.isVisible(m.parts) == false) continue
                                        if (questionsOnlyReadingMode && m.role != "user") continue
                                        // Skip synthetic history-only rows whose sole visible parts were inline subagents
                                        if (m.role == "assistant" && m.parts.isNotEmpty() && m.parts.all { it is Part.Subagent }) {
                                            continue
                                        }
                                        val spacerGap =
                                            if (previousRole != null) {
                                                if (previousRole == "user" && m.role == "assistant") {
                                                    (messageGap * 0.5f).coerceAtLeast(4.dp)
                                                } else {
                                                    messageGap
                                                }
                                            } else {
                                                null
                                            }
                                        previousRole = m.role
                                        key(renderSlice.rowKeys[idx]) {
                                            // Mapping a new history page creates new wrappers, even for unchanged rows.
                                            // Preserve a stored row only while all its content and source metadata agree.
                                            val row = if (entry.message.serverId == null) entry else remember(entry) { entry }
                                            if (spacerGap != null) {
                                                Spacer(Modifier.height(spacerGap))
                                            }
                                            val local = m.takeIf { m.sentAt == 0L && m.serverId == null }
                                            val sentAt =
                                                stream?.let {
                                                    val time = it.userMessage?.sentAt
                                                    if (m.serverId != null && time != null && time > 0L && it.ownsInput(m)) time else null
                                                }
                                            val position =
                                                if (local != null) {
                                                    entry.readingRow()
                                                } else {
                                                    remember(row, sentAt) {
                                                        val anchor = row.readingRow()
                                                        if (sentAt == null) anchor else anchor.copy(time = sentAt)
                                                    }
                                                }
                                            val hasRunningTool = entry !== completeTimeline[idx]
                                            val files = replyFiles[idx]
                                            val next = followingMessages[idx]
                                            val isLastAssistant = idx == lastCompletedAssistantIndex
                                            val editTarget = if (m.role == "user") m.serverId?.let(rewindById::get) else null
                                            val editable = editTarget?.message == m
                                            val userSubsequentTurns = editTarget?.subsequentTurns ?: 0
                                            val latest = isLastAssistant && next == null
                                            val document =
                                                if (m.role == "assistant") {
                                                    val rowKey = m.serverId?.toString() ?: m.nativeAdmissionId ?: "local-${m.sentAt}"
                                                    val conversation = session.historySessionId ?: session.key
                                                    PreviewMessage(
                                                        "chat:${session.botProfile}:${conversation.length}:$conversation:$rowKey",
                                                        fresh = latest && m.sentAt == scrollController.previewTurn && m.completedReply,
                                                        latest = latest,
                                                        typing = composing,
                                                    )
                                                } else {
                                                    null
                                                }
                                            val identityMessage = row.historyIndex?.let(messages::getOrNull) ?: m
                                            val messageCardScope =
                                                when {
                                                    m.serverId != null -> "srv:${m.serverId}"
                                                    m.localSubmissionId != null -> "loc:${m.localSubmissionId}"
                                                    m.nativeAdmissionId != null -> "adm:${m.nativeAdmissionId}"
                                                    else -> session.inProcessCardScope(identityMessage)
                                                }
                                            ReadingMessage(reading, position, document, cardScopeKey = messageCardScope) {
                                                Column(
                                                    Modifier
                                                        .fillMaxWidth()
                                                        .then(rowPad)
                                                        .hermesEnter(local != null && m.role == "user")
                                                        .then(if (canReply) Modifier.trackReplySelection(replySelection, m) else Modifier),
                                                ) {
                                                    if (showMessageTime &&
                                                        (sentAt ?: m.sentAt) > 0L &&
                                                        m.role in setOf("user", "assistant")
                                                    ) {
                                                        val context = androidx.compose.ui.platform.LocalContext.current
                                                        val time = java.util.Date(sentAt ?: m.sentAt)
                                                        Text(
                                                            android.text.format.DateFormat
                                                                .getDateFormat(context)
                                                                .format(time) + "  " +
                                                                android.text.format.DateFormat
                                                                    .getTimeFormat(context)
                                                                    .format(time),
                                                            style = MaterialTheme.typography.labelMedium,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        )
                                                    }
                                                    m.replyTo?.let { ReplyHeader(it, session, onReplyJump) }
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
                                                        canBeginRewrite &&
                                                            ((canEditResend && onEditResend != null) || onRewriteAsNew != null) &&
                                                            live == null &&
                                                            !session.directoryViewOnly &&
                                                            !session.showingPreview &&
                                                            session.forkPreview.isEmpty() &&
                                                            locationSharingRoom == null &&
                                                            m !== visibleCachedMatch &&
                                                            editable &&
                                                            (
                                                                canEditResend ||
                                                                    m.attachmentIds.isEmpty() &&
                                                                    m.attachmentNames.isEmpty() &&
                                                                    !m.hasHiddenOriginalAttachments &&
                                                                    m.replyTo == null
                                                            )
                                                    val rowId = m.serverId
                                                    val inHistory =
                                                        row.historyIndex != null &&
                                                            m !== visibleCachedMatch &&
                                                            locationSharingRoom == null &&
                                                            m.completedReply &&
                                                            m.nativeFailure == null
                                                    val messageActions = sharing?.takeIf { inHistory }
                                                    val rowReactions = rowId?.let(reactionsByRowId::get).orEmpty()
                                                    val rowPendingReaction = rowId?.let(pendingReactionByRowId::get)
                                                    val rowMoaRefs = rowId?.let(moaReferencesByRowId::get).orEmpty()
                                                    val rowMoaAgg = rowId?.let(moaAggregatorByRowId::get).orEmpty()

                                                    MinimalMessageContainer(
                                                        p = p,
                                                        m = m,
                                                        files = files,
                                                        fold = fold,
                                                        references = references,
                                                        sent = if (references == null) null else session.referencesFor(m),
                                                        onRetry = onRetryHistory,
                                                        onTogglePart = { partIndex ->
                                                            val tool = m.parts.getOrNull(partIndex) as? Part.Tool
                                                            if (tool != null && live != null && hasRunningTool) {
                                                                val source =
                                                                    live.parts.indexOfFirst {
                                                                        it is Part.Tool && it.callId == tool.callId && it.name == tool.name
                                                                    }
                                                                if (source >= 0) live.toggleDetail(source, displayChoice)
                                                            } else {
                                                                onTogglePart(row, partIndex)
                                                            }
                                                        },
                                                        onTapMessage = { if (currentDock.open) currentDock.close() },
                                                        messageAttachments = messageAttachments,
                                                        onKeep = if (rowId != null && rowId > 0L) messageActions?.keep else null,
                                                        onShare =
                                                            messageActions?.open?.let { open ->
                                                                {
                                                                    if (messageActions.allowed() && session.displayedOriginal(m) != null) {
                                                                        open(ShareAnchor.Message(row.readingRow()))
                                                                    } else {
                                                                        session.queueNotice = "消息已变化。请重新选择。"
                                                                    }
                                                                }
                                                            },
                                                        onQuoteMessage =
                                                            if (inHistory && canReply && rowId != null) {
                                                                { excerpt ->
                                                                    replySelection.touched = m
                                                                    if (!replySelection.propose(session, excerpt)) {
                                                                        session.queueNotice = "未能核对原文。请重新选择。"
                                                                    }
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        toolFullOutputs = toolFullOutputs,
                                                        onLoadToolFullOutput = onLoadToolFullOutput,
                                                        externalPreviews = linkPreviews?.states.orEmpty(),
                                                        onRequestExternalPreview =
                                                            linkPreviews?.let { links ->
                                                                { ref -> links.request(ref) { session.displayedOriginal(m) != null } }
                                                            },
                                                        onEditResendRequest =
                                                            if (canEditThisUser) {
                                                                {
                                                                    beginRewrite(
                                                                        InlineRewrite(
                                                                            m.structuredSearchText ?: m.plainText,
                                                                            message = m,
                                                                            originalReply = m.rewriteReply(session),
                                                                            revision = session.appliedHistory,
                                                                            rewind = canEditResend && onEditResend != null,
                                                                            laterTurns = userSubsequentTurns,
                                                                        ),
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        onForkQuestion =
                                                            if (onBranchWithDraft != null &&
                                                                m.isTimelineQuestion() &&
                                                                m.serverId != null &&
                                                                live == null &&
                                                                canBeginRewrite &&
                                                                !session.showingPreview &&
                                                                session.forkPreview.isEmpty() &&
                                                                locationSharingRoom == null &&
                                                                m !== visibleCachedMatch &&
                                                                row.historyIndex != null &&
                                                                forkingRow == null
                                                            ) {
                                                                { onBranch(m) }
                                                            } else {
                                                                null
                                                            },
                                                        onWorkgroupProposal =
                                                            reviewWorkgroup
                                                                ?.takeIf { row.historyIndex != null && m !== visibleCachedMatch }
                                                                ?.let { open -> { plan -> open(m, plan) } },
                                                        listeningSession =
                                                            session.historySessionId?.let {
                                                                profileSessionKey(
                                                                    session.botProfile,
                                                                    it,
                                                                )
                                                            },
                                                        listeningProfile = assistantProfile,
                                                        onSpeakReply = onSpeakReply?.let { speak -> { text -> speak(m, text) } },
                                                        onFillReply =
                                                            fillReply
                                                                ?.takeIf {
                                                                    row.historyIndex != null &&
                                                                        m !== visibleCachedMatch &&
                                                                        !session.directoryViewOnly &&
                                                                        !session.directoryLegacy &&
                                                                        !session.showingPreview &&
                                                                        !session.previewUnavailable &&
                                                                        locationSharingRoom == null &&
                                                                        session.hostedRoomKey == null
                                                                }?.let { fill ->
                                                                    { text, usesWorkgroup ->
                                                                        val stillAllowed =
                                                                            !latestMinimal &&
                                                                                latestAllowHistory &&
                                                                                latestAllowChat &&
                                                                                latestPhoneAssistAccount === fillAccount &&
                                                                                latestLocationSharingRoom == null &&
                                                                                session.botProfile == fillProfile &&
                                                                                session.key == fillSessionKey &&
                                                                                m !== currentCachedMatch &&
                                                                                session.displayedOriginal(m) != null &&
                                                                                !session.directoryViewOnly &&
                                                                                !session.directoryLegacy &&
                                                                                !session.showingPreview &&
                                                                                !session.previewUnavailable &&
                                                                                session.hostedRoomKey == null
                                                                        if (stillAllowed) {
                                                                            fill(m, text, usesWorkgroup)
                                                                        } else {
                                                                            PhoneAssist.notice(fillContext, invalidFillMessage)
                                                                        }
                                                                    }
                                                                },
                                                        onBranch = if (branchable) ({ onBranch(m) }) else null,
                                                        forkBusy = forking,
                                                        onOpenBranches = if (minimal) null else onOpenBranches,
                                                        regenerateBusy = regenerateBusy,
                                                        onRegenerate =
                                                            if (showRegenerate && inHistory) {
                                                                {
                                                                    val draft = ComposerCommandDraft(session, commandAllowed)
                                                                    val review = ComposerRetry(draft)
                                                                    val problem = review.issue()
                                                                    when {
                                                                        draft.input.isNotEmpty() || draft.files.isNotEmpty() ->
                                                                            session.queueNotice = "请先保存当前草稿，再重新生成。"
                                                                        problem != null -> session.queueNotice = problem
                                                                        review.answer != m || review.asNew || review.recovery != null ->
                                                                            session.queueNotice = "对话已变化。请重新核对回答。"
                                                                        else -> pendingRetry = review
                                                                    }
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        reactions = rowReactions,
                                                        pendingReaction = rowPendingReaction,
                                                        allowReactions =
                                                            canReactToMessage(
                                                                rowId,
                                                                !minimal &&
                                                                    allowReactions &&
                                                                    onToggleReaction != null &&
                                                                    inHistory &&
                                                                    !session.showingPreview &&
                                                                    !session.previewUnavailable &&
                                                                    !session.stale &&
                                                                    !m.partialUserInput &&
                                                                    forkPreview.isEmpty(),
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
                                                        moaAggregator = rowMoaAgg,
                                                    )
                                                    if (subagentReply != null && m.serverId == subagentReply) renderSubagents()
                                                }
                                            }
                                        }
                                    }

                                    if (live != null) {
                                        if (previousRole != null) {
                                            LiveLeadingSpacer(
                                                height = if (previousRole == "user") 5.dp else 10.dp,
                                                live = live,
                                                liveSnapshot = folds.live,
                                            )
                                        }
                                        val position =
                                            ReadingRow(
                                                "assistant",
                                                live.native?.completion?.assistantRowId,
                                                live.native?.admissionId,
                                                live.startedAt,
                                            )
                                        val liveCardScope =
                                            remember(live.native?.admissionId, live.createKey) {
                                                "live:${live.native?.admissionId?.ifBlank { null } ?: live.createKey}"
                                            }
                                        ReadingMessage(reading, position, cardScopeKey = liveCardScope) {
                                            Box(rowPad) {
                                                LiveItem(
                                                    p = p,
                                                    live = live,
                                                    files = replyFiles[timeline.size],
                                                    liveSnapshot = folds.live,
                                                    moaProgress = moaProgress,
                                                    onRetry = onRetry,
                                                    onRetryAction = onRetryAction,
                                                    onRefreshUnavailableRoute = onRefreshUnavailableRoute,
                                                    onReviewRunning = onReviewRunning,
                                                    onTakeOver = onTakeOver,
                                                    onStop = onStop.takeIf { allowChat && session.canRequestStop(live) },
                                                    pendingStop = session.feedback.pendingStop()?.text,
                                                    onDeviceEngine = onDeviceEngine,
                                                    hasRecoveryActions = recoveryActions != null,
                                                    toolFullOutputs = toolFullOutputs,
                                                    onLoadToolFullOutput = onLoadToolFullOutput,
                                                    externalPreviews = linkPreviews?.states.orEmpty(),
                                                    onRequestExternalPreview =
                                                        linkPreviews?.let { links ->
                                                            { ref -> links.request(ref) { session.live === live } }
                                                        },
                                                )
                                            }
                                        }
                                    }

                                    if (recoveryActions != null) {
                                        Box(rowPad) { recoveryActions { focusAfterQuote++ } }
                                    }

                                    if (bottomRoundSubagentState.visible && subagentReply == null) {
                                        Box(rowPad) { renderSubagents() }
                                    }

                                    if (isCompactingContext) {
                                        Spacer(Modifier.height(8.dp))
                                        Box(rowPad) { ContextCompactingIndicator(p) }
                                    } else if (showCompactedDivider) {
                                        Spacer(Modifier.height(8.dp))
                                        Box(rowPad) { ContextCompactedDivider() }
                                    }

                                    if (teammateWaits.isNotEmpty()) {
                                        Spacer(Modifier.height(12.dp))
                                        Box(rowPad) {
                                            TeammateDeliveryWaitCard(
                                                waits = teammateWaits,
                                                onOpenTarget = onOpenTeammateTarget,
                                            )
                                        }
                                    }
                                }
                            }
                            if (selectableTranscript) {
                                TranscriptSelection("追问这段", quote, transcriptBody)
                            } else {
                                transcriptBody()
                            }
                        }
                        if (showTimelineRail && timelineJump != null) {
                            TranscriptEdgeRailHost(
                                session = session,
                                nodes = timelineNodes,
                                onJumpToNode = timelineJump,
                                visible = railVisible,
                                onScrubbingChanged = { railScrubbing.value = it },
                                questionsOnlyActive = questionsOnlyReadingMode,
                                modifier =
                                    Modifier
                                        .align(Alignment.CenterEnd)
                                        .padding(end = 6.dp),
                            )
                        }
                    }
                }

                LaunchedEffect(session, allowChat, session.directoryViewOnly, session.previewUnavailable, session.queue.hasSources) {
                    if (allowChat && !session.directoryViewOnly && !session.previewUnavailable) {
                        session.feedback.resolve(SessionIssue.Access)
                        if (!session.queue.hasSources && session.queue.entries.none { it.hasSources }) {
                            session.feedback.resolve(SessionIssue.Sources)
                        }
                    }
                }
                val pendingNotice = session.queueFeedback.takeIf { canShowFeedback && !session.previewUnavailable }
                val choice =
                    sessionChoices?.takeIf {
                        canShowFeedback && !minimal && !it.state.applying && pendingNotice == null && hint == null
                    }
                val imeCoversFeed = effectiveAvailableHeight < 220.dp && imeOpen
                val foldQueue = imeCoversFeed && queue.entries.isNotEmpty() && !serverQueue.held
                val needsAnswer = live != null && !live.finished && live.promptParts.any(Part::pendingQuestionOrApproval)
                val compactComposer =
                    imeCoversFeed ||
                        imeOpen &&
                        needsAnswer &&
                        effectiveAvailableHeight < 580.dp ||
                        effectiveAvailableHeight < 380.dp &&
                        (needsAnswer || (session.running && live?.native != null) || queue.entries.isNotEmpty())
                val lineHeightDp = with(density) { maxOf(23.sp.toDp(), typography.bodyLarge.lineHeight.toDp()) }
                val composerInline =
                    composerViewport(
                        available = effectiveAvailableHeight,
                        lineHeight = lineHeightDp,
                        dock = 0.dp,
                        needsAnswer = needsAnswer,
                        compact = compactComposer,
                        recording = voiceState is VoiceDictationState.Recording || voiceState is VoiceDictationState.Transcribing,
                        modelPickerOpen = sessionChoices?.menu != null,
                    ).inline
                val choiceBarVisible =
                    !minimal &&
                        !composerInline &&
                        locationSharingRoom == null &&
                        !session.directoryViewOnly &&
                        sessionChoices != null
                val pendingResources = LocalResources.current
                val pendingLocale = LocalHermesLocale.current
                val pendingHint =
                    choice
                        ?.pending
                        ?.hint { reasoningEffortLabel(it, pendingResources, pendingLocale) }
                        ?.takeUnless { choiceBarVisible }
                val rawVisibleHint = pendingNotice?.text ?: hint ?: choice?.notice ?: pendingHint
                val queueOwnedIssue =
                    pendingNotice?.issue == null ||
                        pendingNotice.issue in setOf(SessionIssue.Receipt, SessionIssue.Sending, SessionIssue.Interjection)
                val queueOwnsPausedOrUnconfirmedNotice =
                    rawVisibleHint != null &&
                        queueOwnedIssue &&
                        !foldQueue &&
                        (queue.paused || serverQueue.held) &&
                        (
                            rawVisibleHint.contains("已暂停") ||
                                rawVisibleHint.contains("查看队列") ||
                                rawVisibleHint.contains("尚未确认")
                        )
                val visibleHint = rawVisibleHint?.takeUnless { queueOwnsPausedOrUnconfirmedNotice }
                val status: @Composable () -> Unit = {
                    if (visibleHint != null && visibleHint != historyError && visibleHint != live?.native?.notice) {
                        if (pendingNotice != null && pendingNotice.issue == null) {
                            WhileReaderFocused(session, pendingNotice) {
                                kotlinx.coroutines.delay(4_500L)
                                session.dismissQueueNotice(pendingNotice)
                            }
                        }
                        if (pendingNotice?.issue != null) {
                            val stopReview =
                                if (pendingNotice.issue == SessionIssue.Stop &&
                                    live != null
                                ) {
                                    session.stopAction(live)
                                } else {
                                    null
                                }
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 6.dp)
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(scheme.surfaceContainerHigh)
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                            ) {
                                SessionIssueRow(session.feedback, pendingNotice, stopReview?.label) {
                                    if (live != null &&
                                        session.live === live &&
                                        session.feedback.pendingStop() === pendingNotice &&
                                        stopReview != null &&
                                        session.stopAction(live) == stopReview
                                    ) {
                                        onStop(live)
                                    }
                                }
                            }
                        } else {
                            val pendingChoice = choice?.takeIf { it.notice == null && it.pending != null }?.pending
                            val triggerPendingChoice: (() -> Unit)? =
                                pendingChoice?.let { pending ->
                                    {
                                        if (pending.review == ChoiceReview.Unverified ||
                                            pending.review == ChoiceReview.Waiting &&
                                            !session.running ||
                                            pending.menu == SessionMenu.Reasoning &&
                                            choice.state.supportedReasoningEfforts.isEmpty()
                                        ) {
                                            choice.checkChoice?.invoke()
                                        } else {
                                            choice.open(pending.menu)
                                        }
                                    }
                                }
                            ChatErrorToastPill(
                                text = visibleHint,
                                tone =
                                    if (pendingChoice?.review == ChoiceReview.Unverified) {
                                        HermesBadgeTone.Warning
                                    } else {
                                        HermesBadgeTone.Primary
                                    },
                                actionLabel =
                                    when {
                                        pendingChoice == null -> null
                                        pendingChoice.review == ChoiceReview.Unverified -> "刷新"
                                        else -> "查看"
                                    },
                                onAction = triggerPendingChoice,
                            )
                        }
                    }
                    if (savedRewrite != null && allowChat && !session.directoryViewOnly) {
                        ChatErrorToastPill(
                            text = "未提交的修改 · $savedRewrite",
                            tone = HermesBadgeTone.Warning,
                            actionLabel = if (session.rewriteReply == null) "取回文字" else "取回草稿",
                            onAction = { requestReplacement(DraftReplacement(session, savedRewrite, fromEditor = true)) },
                            secondaryActionLabel = "丢弃",
                            onSecondaryAction = {
                                if (session.rewriteText == savedRewrite) session.finishRewrite(null, handedOff = true)
                            },
                        )
                    }
                }

                val handleSlashSelect: (ComposerCommand) -> Unit = handle@{ request ->
                    val issue = request.issue() ?: slashCapabilities?.issueFor(request.id)?.reason
                    if (issue != null || !allowChat || !allowHistory || minimal) {
                        session.queueNotice = issue ?: "会话状态已变化。请重新选择。"
                        return@handle
                    }

                    fun unavailable() {
                        session.queueNotice = "当前会话暂不支持这项操作。原稿已保留。"
                    }
                    keyboard?.hide()
                    when (request.id) {
                        SlashCommandId.Handoff ->
                            if (onConfirmHandoff != null && onLoadHandoff != null && !handoffBusy) {
                                pendingHandoff = request
                            } else {
                                unavailable()
                            }
                        SlashCommandId.Undo ->
                            if (!request.spec.command.startsWith(request.draft.input.trim(), ignoreCase = true)) {
                                session.queueNotice = "请先保存当前草稿，再撤销。"
                            } else if (onUndoLastTurn != null && request.draft.sameHistory()) {
                                pendingUndo = request
                            } else {
                                session.queueNotice = "请先刷新对话，核对要撤销的问答。"
                            }
                        SlashCommandId.Rewind ->
                            if (rewindCandidates.isNotEmpty() && onEditResend != null && request.draft.sameHistory()) {
                                pendingRewind = request
                            } else {
                                session.queueNotice = "没有可回退的问题。请先刷新对话。"
                            }
                        SlashCommandId.Retry -> {
                            val review = ComposerRetry(request.draft)
                            val reason = review.issue()
                            when {
                                reason != null -> session.queueNotice = reason
                                review.recovery == null && (regenerateBusy || !canRegenerateLast) -> unavailable()
                                else -> pendingRetry = review
                            }
                        }
                        SlashCommandId.Context -> if (openContextSheet == null) unavailable() else request.open(openContextSheet)
                        SlashCommandId.Model ->
                            when {
                                sessionChoices != null && sessionChoices.canShow(SessionMenu.Models) ->
                                    request.open { sessionChoices.open(SessionMenu.Models) }
                                onOpenModelParameters != null -> request.open(onOpenModelParameters)
                                else -> unavailable()
                            }
                        SlashCommandId.Reasoning ->
                            if (sessionChoices != null && sessionChoices.canShow(SessionMenu.Reasoning)) {
                                request.open { sessionChoices.open(SessionMenu.Reasoning) }
                            } else {
                                unavailable()
                            }
                        SlashCommandId.Status -> request.open { statusDialog = true }
                        SlashCommandId.Timestamps -> {
                            val show = nextMessageTimeDisplay(showMessageTime, request.argument)
                            if (show == null) {
                                session.queueNotice = "可用参数为 on、off、toggle、status。"
                            } else {
                                request.open {
                                    showMessageTime = show
                                    session.queueNotice = if (show) "已显示消息时间" else "已隐藏消息时间"
                                }
                            }
                        }
                        SlashCommandId.History -> if (onOpenTimelineSheet == null) unavailable() else request.open(onOpenTimelineSheet)
                        SlashCommandId.Branch -> {
                            val last = session.messages.lastOrNull()
                            when {
                                request.draft.sameHistory() &&
                                    !session.directoryLegacy &&
                                    live == null &&
                                    last != null &&
                                    (last.serverId ?: 0L) > 0L &&
                                    forkingRow == null -> request.open { onBranch(last) }
                                onOpenBranches != null -> request.open(onOpenBranches)
                                else -> unavailable()
                            }
                        }
                        else -> if (onSlashCommand != null) onSlashCommand(request) else unavailable()
                    }
                }

                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = bottomSectionMaxHeight)
                        .testTag("chat-bottom-section"),
                ) {
                    val hasStatusBar =
                        !minimal &&
                            allowHistory &&
                            statusBarConfig != null &&
                            liveMetrics != null &&
                            statusBarConfig
                                .liveItems(
                                    liveMetrics,
                                    modelPicker =
                                        editing == null &&
                                            sessionChoices != null &&
                                            locationSharingRoom == null &&
                                            !session.directoryViewOnly,
                                ).isNotEmpty()
                    val hasBtwOrBackground =
                        !minimal && allowHistory && (btwExchanges.isNotEmpty() || backgroundTasks.isNotEmpty())
                    val showAttachmentNotice =
                        editing == null && attachmentNotice != null && session.draftAttachments.isNotEmpty()
                    val recoveryRev = attachmentIntake.cameraRecoveryRevision
                    val recoveryAccountKey = attachmentIntake.activeAccountKey
                    val recoverableCaptures =
                        remember(
                            attachmentIntake,
                            session,
                            session.composerSlot,
                            session.botProfile,
                            session.historySessionId,
                            session.hostedRoomKey,
                            recoveryAccountKey,
                            recoveryRev,
                        ) {
                            attachmentIntake.pendingCameraCaptures(session)
                        }
                    val showRecoverableCaptures =
                        editing == null && recoverableCaptures.isNotEmpty() && locationSharingRoom == null
                    if (hasStatusBar || hasBtwOrBackground || showAttachmentNotice || showRecoverableCaptures) {
                        val preChromeFloor =
                            if (bottomSectionMaxHeight == Dp.Infinity) {
                                Dp.Infinity
                            } else {
                                val minComposerReserve =
                                    if (bottomSectionMaxHeight >= 104.dp) 104.dp else bottomSectionMaxHeight
                                (bottomSectionMaxHeight - minComposerReserve).coerceAtLeast(0.dp)
                            }
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = preChromeFloor)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            if (hasStatusBar && statusBarConfig != null && liveMetrics != null) {
                                val metricsToShow =
                                    statusBarConfig.liveItems(
                                        liveMetrics,
                                        modelPicker =
                                            editing == null &&
                                                sessionChoices != null &&
                                                locationSharingRoom == null &&
                                                !session.directoryViewOnly,
                                    )
                                Row(
                                    modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState())
                                            .padding(horizontal = sidePad, vertical = 2.dp)
                                            .testTag("chat-custom-status-bar"),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    metricsToShow.forEach { metric ->
                                        val chipText = formatChatStatusBarChip(metric, liveMetrics)
                                        Box(
                                            modifier =
                                                Modifier
                                                    .heightIn(min = if (onOpenAnalytics != null) 40.dp else 0.dp)
                                                    .then(
                                                        if (onOpenAnalytics != null) {
                                                            Modifier.clickable(onClick = onOpenAnalytics)
                                                        } else {
                                                            Modifier
                                                        },
                                                    ),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Box(
                                                modifier =
                                                    Modifier
                                                        .heightIn(min = 28.dp)
                                                        .clip(RoundedCornerShape(10.dp))
                                                        .background(scheme.surfaceContainerHigh)
                                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                                contentAlignment = Alignment.CenterStart,
                                            ) {
                                                Text(
                                                    text = chipText,
                                                    style = typography.labelSmall.tabular(),
                                                    color = scheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            if (hasBtwOrBackground) {
                                InlineBtwAndBackgroundSection(
                                    p = p,
                                    btwExchanges = btwExchanges,
                                    onDismissBtw = onDismissBtw,
                                    backgroundTasks = backgroundTasks,
                                    onDismissBackgroundTask = onDismissBackgroundTask,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = sidePad, vertical = 4.dp),
                                )
                            }
                            if (showAttachmentNotice && attachmentNotice != null) {
                                SettingsNoticeCard(
                                    attachmentNotice,
                                    Modifier.padding(horizontal = sidePad),
                                    tone = HermesBadgeTone.Warning,
                                )
                            }
                            if (showRecoverableCaptures) {
                                PendingCameraCaptureBar(
                                    captures = recoverableCaptures,
                                    onRetry = { cap -> attachmentIntake.retryPendingCameraCapture(session, cap) },
                                    onDiscard = { cap -> attachmentIntake.discardPendingCameraCapture(session, cap) },
                                )
                            }
                        }
                    }

                    if (editing == null) {
                        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = sidePad)) {
                            ChatComposer(
                                p = p,
                                session = session,
                                queue = queue,
                                actions = queueActions,
                                features = features,
                                nativeActions = nativeActions,
                                onReplyJump = onReplyJump,
                                runningInput = runningInput,
                                onSend = onSend,
                                onStop = onStop,
                                attachmentIntake = attachmentIntake.takeIf { allowAttachments },
                                references = references,
                                onInsertInquiry = onInsertInquiry,
                                attachmentDock = dock,
                                photoDrag = photoDrag,
                                locationSharingRoom = locationSharingRoom,
                                externalChannelLabel = externalChannelLabel,
                                draftOnlyNotice = historyBlockedMessage,
                                allowSend = allowChat && allowHistory && (allowAttachments || session.draftAttachments.isEmpty()),
                                allowDraft = allowDraft,
                                editorFocus = editorFocus,
                                slashCapabilities = if (minimal) null else slashCapabilities,
                                onSlashCommand = if (minimal) null else handleSlashSelect,
                                commandAllowed = commandAllowed,
                                pendingRewindRecovery = pendingRewindRecovery,
                                onRestorePendingRewind = onRestorePendingRewind,
                                onCheckPendingRewindProgress = onCheckPendingRewindProgress,
                                onBringBackPendingRewindDraft =
                                    pendingRewindRecovery?.takeIf { onBringBackPendingRewindDraft != null }?.let { record ->
                                        { requestReplacement(DraftReplacement(session, record.draftText, record)) }
                                    },
                                onDismissPendingRewind = onDismissPendingRewind,
                                serverQueueHeld = serverQueue.held,
                                serverQueueCount = serverQueue.count,
                                serverQueueUnconfirmed = serverQueue.unconfirmed,
                                serverQueueResuming = serverQueue.resuming,
                                serverQueueError = serverQueue.error,
                                onResumeServerQueue = serverQueue.onResume,
                                sessionChoices = if (minimal) null else sessionChoices,
                                availableHeight = minOf(maxHeight, effectiveAvailableHeight, bottomSectionMaxHeight),
                                status = status,
                                priorityNotice = pendingNotice,
                                onReviewPrompt = { keyboard?.hide() },
                                onComposerFocusChanged = onComposerFocusChanged,
                                keyboardOwnerCurrent = keyboardOwnerCurrent,
                                keyboardSubmissionAllowed = keyboardSubmissionAllowed,
                                voiceAction = voiceAction,
                                voiceState = voiceState,
                                onCancelVoiceRecording = onCancelVoiceRecording,
                                onFinishVoiceRecording = onFinishVoiceRecording,
                                onUpdateVoiceSlideToCancel = onUpdateVoiceSlideToCancel,
                                onRetryVoiceTranscribe = onRetryVoiceTranscribe,
                                onDiscardVoiceFailed = onDiscardVoiceFailed,
                                mentionCandidates = mentionCandidates,
                                onConfirmWorkflowTurn = onConfirmWorkflowTurn,
                                layoutVariant = composerLayoutVariant,
                                serverQueueRows = serverQueue.rows,
                                onDiscardLost = serverQueue.onDiscardLost,
                                onCancelServerRow = serverQueue.onCancelRow,
                                detachedHold = detachedHold.hold,
                                onRecheckDetachedHold = detachedHold.onRecheck,
                                onInspectDetachedProgress = detachedHold.onInspect,
                                onKeepDetachedPaused = detachedHold.onKeepPaused,
                                goalSnapshot = goalStrip.snapshot,
                                goalBusy = goalStrip.busy,
                                onPauseGoal = goalStrip.onPause,
                                onResumeGoal = goalStrip.onResume,
                                onDismissGoal = goalStrip.onDismiss,
                                goalContinuationOwner = goalStrip.continuationOwner,
                                onFollowGoalContinuation = goalStrip.onFollowContinuation,
                                promptMorph = activePromptMorph,
                                phoneAssistAccountIdentity = phoneAssistAccount?.storage?.identity ?: toolAccount?.storage?.identity,
                            )
                        }
                    } else {
                        val valid =
                            allowChat &&
                                allowHistory &&
                                !session.directoryViewOnly &&
                                !session.running &&
                                !session.groupSending &&
                                when {
                                    editing.roomEvent != null ->
                                        onRewriteAsNew != null &&
                                            groupHistory?.events?.any {
                                                it.id == editing.roomEvent.id &&
                                                    it.mine &&
                                                    it.text == editing.roomEvent.text
                                            } == true
                                    else ->
                                        editing.message != null &&
                                            session.appliedHistory == editing.revision &&
                                            editing.originalReply?.matches(session.botProfile, session.sessionId) != false &&
                                            session.messages
                                                .singleOrNull { it.serverId == editing.message.serverId }
                                                ?.sameRewriteSource(editing.message) == true &&
                                            (
                                                if (editing.rewind) {
                                                    canEditResend && onEditResend != null
                                                } else {
                                                    onRewriteAsNew != null
                                                }
                                            )
                                }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = sidePad)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            InlineRewriteComposer(
                                draft = editing,
                                valid = valid,
                                branch =
                                    if (editing.rewind &&
                                        editing.message != null &&
                                        onBranchWithDraft != null &&
                                        forkingRow == null
                                    ) {
                                        { text ->
                                            if (valid && !editing.submitting && session.saveRewrite(editing, sync = true)) {
                                                onBranchWithDraft(editing.message, text)
                                            } else {
                                                session.queueNotice = "请先核对原提问。修改已保留。"
                                            }
                                        }
                                    } else {
                                        null
                                    },
                                onCancel = {
                                    if (session.leaveRewrite(editing)) onComposerFocusChanged?.invoke(false)
                                },
                                onFocusChanged = onComposerFocusChanged,
                            ) { text ->
                                if (!valid || editing.submitting || !session.saveRewrite(editing, sync = true)) {
                                    false
                                } else {
                                    editing.submitting = true
                                    editing.failed = false
                                    val complete: (Boolean) -> Unit = { accepted ->
                                        session.finishRewrite(editing, handedOff = accepted)
                                    }
                                    onComposerFocusChanged?.invoke(false)
                                    if (editing.rewind && editing.message != null && onEditResend != null) {
                                        onEditResend(editing.message, text, complete)
                                    } else {
                                        if (onRewriteAsNew?.invoke(text, complete) != true) complete(false)
                                    }
                                    !editing.failed
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (localContextSheetOpen && contextSummary != null) {
        ContextUsageDialog(
            summary = contextSummary,
            onDismiss = { localContextSheetOpen = false },
        )
    }

    if (statusDialog && allowHistory) {
        ComposerStatusDialog(session, sessionChoices?.state, serverQueue.held, serverQueue.count) { statusDialog = false }
    }

    pendingRetry?.let { review ->
        ComposerRetryDialog(
            review,
            confirm = {
                runIfPendingRetryCurrent(
                    current = { pendingRetry },
                    expected = review,
                    clear = { pendingRetry = null },
                ) { active ->
                    val reason = active.issue()
                    val question = active.question
                    when {
                        reason != null -> session.queueNotice = reason
                        active.recovery != null ->
                            if (active.draft.place("")) {
                                val req = active.retryRequest()
                                if (req != null && onRetryAction != null) onRetryAction(req) else onRetry()
                            }
                        question == null || !canRegenerateLast || regenerateBusy ->
                            session.queueNotice = "请先核对上次问题。"
                        active.asNew -> if (active.draft.place(question.plainText)) onSend(question.plainText)
                        active.answer != null && onRegenerateLast != null ->
                            if (active.draft.place("")) onRegenerateLast(active.answer)
                        canEditResend && onEditResend != null ->
                            if (active.draft.place("")) onEditResend(question, question.plainText) {}
                        else -> session.queueNotice = "未能核对问题。请刷新对话。"
                    }
                }
            },
            dismiss = {
                runIfPendingRetryCurrent(
                    current = { pendingRetry },
                    expected = review,
                    clear = { pendingRetry = null },
                )
            },
        )
    }

    pendingUndo?.let { request ->
        UndoConfirmDialog(
            busy = false,
            onConfirm = {
                pendingUndo = null
                if (request.draft.sameHistory() && onUndoLastTurn != null) {
                    request.open(onUndoLastTurn)
                } else {
                    session.queueNotice = "对话已变化。请重新核对要撤销的问答。"
                }
            },
            onDismiss = { pendingUndo = null },
        )
    }

    pendingHandoff?.let { request ->
        var platforms by remember(request) { mutableStateOf<List<String>?>(null) }
        var read by remember(request) { mutableIntStateOf(0) }
        val current = request.draft.current() && onLoadHandoff != null && onConfirmHandoff != null
        LaunchedEffect(request, read, current) {
            if (current) {
                platforms = onLoadHandoff?.invoke(request).orEmpty()
            } else {
                pendingHandoff = null
                session.queueNotice = "会话或网络已变化。请重新核对接收平台。"
            }
        }
        val effectivePlatforms = platforms.orEmpty()
        HandoffConfirmDialog(
            platforms = effectivePlatforms,
            requested = request.argument,
            loading = platforms == null,
            reload = {
                platforms = null
                read++
            },
            busy = handoffBusy,
            error = handoffError,
            onConfirm = { platform ->
                if (request.draft.current() && onConfirmHandoff != null && platform in effectivePlatforms) {
                    onConfirmHandoff(platform, effectivePlatforms.toSet(), request) {
                        if (pendingHandoff === request) {
                            request.draft.place("")
                            pendingHandoff = null
                        }
                    }
                } else {
                    pendingHandoff = null
                    session.queueNotice = "会话或接收平台已变化。请重新选择。"
                }
            },
            onDismiss = { pendingHandoff = null },
        )
    }

    pendingRewind?.let { request ->
        fun withReviewedHistory(action: () -> Unit) {
            pendingRewind = null
            if (request.draft.sameHistory() && onEditResend != null) {
                request.open(action)
            } else {
                session.queueNotice = "对话已变化。请重新核对要回退的问题。"
            }
        }
        RewindTargetSheet(
            candidates = rewindCandidates,
            onEditAndResend = { chosen ->
                withReviewedHistory {
                    beginRewrite(
                        InlineRewrite(
                            chosen.message.plainText,
                            message = chosen.message,
                            originalReply = chosen.message.rewriteReply(session),
                            revision = session.appliedHistory,
                            rewind = true,
                            laterTurns = chosen.subsequentTurns,
                        ),
                    )
                }
            },
            onBranchInstead = { chosen -> withReviewedHistory { onBranch(chosen.message) } },
            onPrefillOnly = { row -> withReviewedHistory { requestReplacement(DraftReplacement(session, row.plainText, original = row)) } },
            onDismiss = { pendingRewind = null },
        )
    }
}

@Composable
private fun ChatTranscriptWithPromptsHost(
    modifier: Modifier,
    p: Palette,
    live: LiveTurn?,
    readState: MessageReadState?,
    allowSessionApproval: Boolean,
    notices: List<MessageRequest>,
    busy: String?,
    selected: String?,
    onSelect: (String?) -> Unit,
    onApproval: (LiveTurn, Part.Approval, String) -> Unit,
    onClarify: (LiveTurn, Part.Clarify, Boolean) -> Unit,
    showJump: State<Boolean>,
    onJumpToBottom: () -> Unit,
    promptHorizontalPadding: Dp,
    renderPromptsInline: Boolean,
    progressiveLongerApproval: Boolean = false,
    stopPending: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    ChatWithPrompts(
        modifier = modifier,
        p = p,
        live = live,
        readState = readState,
        allowSessionApproval = allowSessionApproval,
        notices = notices,
        busy = busy,
        selected = selected,
        onSelect = onSelect,
        onApproval = onApproval,
        onClarify = onClarify,
        onJumpToBottom = if (showJump.value) onJumpToBottom else null,
        promptHorizontalPadding = promptHorizontalPadding,
        renderPromptsInline = renderPromptsInline,
        progressiveLongerApproval = progressiveLongerApproval,
        stopPending = stopPending,
        content = content,
    )
}

@Composable
private fun TranscriptEdgeRailHost(
    session: SessionState,
    nodes: List<ConversationTimelineNode>,
    onJumpToNode: (ConversationTimelineNode) -> Unit,
    visible: State<Boolean>,
    onScrubbingChanged: (Boolean) -> Unit,
    questionsOnlyActive: Boolean,
    modifier: Modifier = Modifier,
) {
    val activeIndex =
        remember(session, nodes, session.readingPositionRevision) {
            session.activeQuestion(nodes)
        }
    ConversationTimelineEdgeRail(
        nodes = nodes,
        activeIndex = activeIndex,
        onJumpToNode = onJumpToNode,
        visible = visible.value,
        onScrubbingChanged = onScrubbingChanged,
        questionsOnlyActive = questionsOnlyActive,
        modifier = modifier,
    )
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
    val effectiveFold = fold?.takeIf { it.matches(parts) }
    var index = 0
    var bodyNumber = 0
    while (index < parts.size) {
        val start = index
        val part = parts[start]
        index++
        if (part is Part.Subagent) continue
        if (live && part.pendingQuestionOrApproval()) continue
        if (effectiveFold != null) {
            effectiveFold.header(start)?.let { group ->
                ReadingSection("process:${group.key}") {
                    val open = effectiveFold.showsDetail(start)
                    ProcessSummary(p, group, open) { effectiveFold.toggle(group) }
                }
            }
            if (!effectiveFold.showsDetail(start)) continue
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
    files: PrivateReplyFiles?,
    fold: FoldedProcessRow?,
    onRetry: () -> Unit,
    onTogglePart: (Int) -> Unit,
    onTapMessage: () -> Unit,
    references: ConversationReferences? = null,
    sent: SentReferences? = null,
    messageAttachments: (ChatMsg) -> List<UserBubbleAttachment>,
    toolFullOutputs: Map<ToolOutputKey, ToolFullOutputUiState> = emptyMap(),
    onLoadToolFullOutput: ((Part.Tool) -> Unit)? = null,
    onEditResendRequest: (() -> Unit)? = null,
    onForkQuestion: (() -> Unit)? = null,
    onKeep: ((ChatMsg, String, UserBubbleAttachment?) -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    onQuoteMessage: ((String) -> Unit)? = null,
    onWorkgroupProposal: ((WorkgroupProposal) -> Unit)? = null,
    listeningSession: String? = null,
    listeningProfile: String? = null,
    onSpeakReply: ((String) -> Unit)? = null,
    onFillReply: ((String, Boolean) -> Unit)? = null,
    onBranch: (() -> Unit)? = null,
    forkBusy: Boolean = false,
    onOpenBranches: (() -> Unit)? = null,
    regenerateBusy: Boolean = false,
    onRegenerate: (() -> Unit)? = null,
    reactions: List<MessageReactionItem> = emptyList(),
    pendingReaction: String? = null,
    allowReactions: Boolean = false,
    onToggleReaction: ((String) -> Unit)? = null,
    moaReferences: List<MoaReferenceOutput> = emptyList(),
    moaAggregator: String = "",
    externalPreviews: Map<String, LinkPreviewState> = emptyMap(),
    onRequestExternalPreview: ((ExternalPreviewRef) -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    var readerText by remember(m) { mutableStateOf<String?>(null) }

    fun quoteMessage(text: String): (() -> Unit)? =
        if (onQuoteMessage != null && m.selectedReply(text) != null) ({ onQuoteMessage(text) }) else null

    fun retainText(text: String): (() -> Unit)? =
        if (onKeep != null && text.isNotBlank() && m.plainText.isNotBlank()) ({ onKeep(m, text, null) }) else null

    val myReaction = reactions.singleOrNull { it.author == "user" }?.emoji
    val react = onToggleReaction?.takeIf { allowReactions && pendingReaction == null }

    readerText?.let { activeReaderText ->
        SingleMessageReaderDialog(
            text = activeReaderText,
            onDismiss = { readerText = null },
        )
    }

    @Composable
    fun Marks() {
        if (pendingReaction != null) {
            Text("正在保存回应…", style = typography.labelSmall, color = scheme.onSurfaceVariant)
        }
        if (reactions.isNotEmpty()) {
            MessageReactionBar(
                reactions = reactions,
                pendingEmoji = pendingReaction,
                enabled = react != null,
                onToggleReaction = { emoji -> react?.invoke(emoji) },
            )
        }
    }

    if (m.role == "user") {
        val body = sent?.question ?: remember(m.parts) { m.plainText }
        val archived = remember(body) { archivedDelegationText(body) }
        if (archived != null) {
            DelegationNoticeBlock(p, archived)
            return
        }
        val interject = m.interjectionLabel
        val spacing = HermesDesign.dimens.spacing
        val bubbleShape = userMessageShape(interject == INTERJECT_LABEL)
        // Resolve in the row, retaining the lookup's live account, access and local-file reads.
        val attachments = if (m.attachmentNames.isEmpty()) emptyList() else messageAttachments(m)
        val hasVisualAttachments = attachments.isNotEmpty()
        val copyText = (m.structuredSearchText ?: body).trim()
        val editCallback = onEditResendRequest?.takeIf { sent == null && copyText.isNotBlank() }
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            Column(
                Modifier
                    .widthIn(max = if (LocalDensity.current.fontScale >= 1.3f) 600.dp else 480.dp)
                    .then(if (interject == INTERJECT_LABEL) Modifier.semantics { stateDescription = INTERJECT_LABEL } else Modifier)
                    .clip(bubbleShape)
                    .background(scheme.primaryContainer)
                    .padding(
                        horizontal = if (hasVisualAttachments) spacing.md else spacing.bubbleHorizontal,
                        vertical = if (hasVisualAttachments) 10.dp else spacing.bubbleVertical,
                    ),
                verticalArrangement = Arrangement.spacedBy(if (hasVisualAttachments) 8.dp else 4.dp),
            ) {
                if (hasVisualAttachments) {
                    UserMessagePhotoGrid(
                        p = p,
                        attachments = attachments,
                        onKeep = onKeep?.let { keep -> { photo -> keep(m, "", photo) } },
                        onShare = onShare,
                    )
                } else {
                    m.attachmentNames.forEach { name ->
                        Text(name, color = scheme.onPrimaryContainer.copy(alpha = 0.78f), style = typography.labelMedium)
                    }
                }
                if (sent != null && references != null) SentReferenceRows(sent, references)
                if (body.isNotBlank()) {
                    ReadableMessage(copyText, onTapMessage) {
                        val readingText = rememberReadingText(0)
                        Text(
                            body,
                            modifier = readingText?.modifier ?: Modifier,
                            onTextLayout = readingText?.onLayout,
                            color = scheme.onPrimaryContainer,
                            style = typography.bodyLarge,
                        )
                    }
                }
                if (interject != null && interject != INTERJECT_LABEL) {
                    Text(interject, style = typography.labelMedium, color = scheme.error)
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.End),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                if (copyText.isNotBlank()) {
                    OwnMessageActions(
                        text = copyText,
                        onRewrite = editCallback,
                        onShare = onShare,
                        showShare = true,
                    )
                } else if (onShare != null) {
                    ShareMessageButton(text = "", reply = false, onShare = onShare)
                }
                TranscriptItemActions(
                    message = m,
                    keep = retainText(copyText),
                    share = onShare,
                    quote = quoteMessage(copyText),
                    branch = onForkQuestion,
                    forkBusy = forkBusy,
                    readAlone = if (copyText.isNotBlank()) ({ readerText = copyText }) else null,
                    myReaction = myReaction,
                    onReact = react,
                    modifier = Modifier.testTag("user-more-${m.serverId ?: "local"}"),
                )
                Marks()
            }
        }
        return
    }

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
    val speakableBody = workgroup?.readableBody ?: replyBody ?: m.plainText

    val previewHead = remember(speakableBody) { speakableBody.trim().take(36) }
    val listeningMessageKey =
        remember(listeningSession, listeningProfile, m.serverId, m.sentAt, speakableBody) {
            m.speechMessageKey(listeningSession, listeningProfile, speakableBody)
        }
    val fillLabel = stringResource(R.string.reply_fill_other_app)
    val fillAction: (() -> Unit)? =
        if (onFillReply != null && replyBody != null && speakableBody.isNotBlank()) {
            { onFillReply(speakableBody, workgroup != null) }
        } else {
            null
        }
    val assistantA11yActions =
        buildList {
            if (fillAction != null) {
                add(
                    CustomAccessibilityAction(fillLabel) {
                        fillAction()
                        true
                    },
                )
            }
            if (onRegenerate != null && !regenerateBusy) {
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

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .semantics { if (assistantA11yActions.isNotEmpty()) customActions = assistantA11yActions },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (moaReferences.isNotEmpty()) {
            MoaReferencesBlock(
                p = p,
                references = moaReferences,
                aggregator = moaAggregator,
            )
        }
        ReadableMessage(speakableBody, onTapMessage) {
            Column(
                Modifier.fillMaxWidth().assistantReadingSurface(),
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
                        partIndex = i,
                        onRetry = onRetry,
                        onToggleTool = { onTogglePart(i) },
                        toolFullOutput = if (part is Part.Tool) toolFullOutputs[part.outputKey] else null,
                        onLoadToolFullOutput = if (part is Part.Tool) onLoadToolFullOutput?.let { fn -> { fn(part) } } else null,
                        externalPreviews = externalPreviews,
                        onRequestExternalPreview = onRequestExternalPreview,
                    )
                }
            }
        }
        PrivateReplyDocuments(files)
        if (replyBody != null) {
            DisableSelection {
                if (workgroup != null && onWorkgroupProposal != null) {
                    WorkgroupReplyAction(p, workgroup.proposal, fromGroup = false) {
                        onWorkgroupProposal(workgroup.proposal)
                    }
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth().replyActionLine(),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    CopyMessageButton(
                        text = speakableBody,
                        reply = true,
                        modifier = Modifier.testTag("reply-copy-${m.serverId ?: "local"}"),
                    )
                    ListeningAction(
                        body = speakableBody,
                        title = previewHead,
                        profile = listeningSession?.sessionProfile() ?: listeningProfile,
                        session = listeningSession,
                        messageKey = listeningMessageKey,
                        modifier = Modifier.testTag("reply-speak-${m.serverId ?: "local"}"),
                        onSpeak = onSpeakReply,
                    )
                    ShareMessageButton(
                        text = speakableBody,
                        reply = true,
                        onShare = onShare,
                        modifier = Modifier.testTag("reply-share-${m.serverId ?: "local"}"),
                    )
                    if (onRegenerate != null) {
                        HermesIconButton(
                            icon = AppIconName.Refresh,
                            contentDescription = if (regenerateBusy) "正在重新生成" else "重新生成回答",
                            compact = true,
                            enabled = !regenerateBusy,
                            onClick = onRegenerate,
                            modifier = Modifier.testTag("reply-regenerate-${m.serverId ?: "local"}"),
                        )
                    }
                    TranscriptItemActions(
                        message = m,
                        keep = retainText(speakableBody),
                        share = onShare,
                        quote = quoteMessage(speakableBody),
                        branches = onOpenBranches,
                        branch = if (onBranch != null && (m.serverId ?: 0L) > 0L) onBranch else null,
                        forkBusy = forkBusy,
                        readAlone = if (speakableBody.isNotBlank()) ({ readerText = speakableBody }) else null,
                        fillReply = fillAction,
                        myReaction = myReaction,
                        onReact = react,
                        modifier = Modifier.testTag("reply-more-${m.serverId ?: "local"}"),
                    )
                    Marks()
                }
            }
        }
    }
}

@Composable
internal fun ContextCompactingIndicator(
    p: Palette,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp)
                .testTag("chat-compacting-indicator"),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ResponseWaitingDots(p, description = "正在压缩上下文")
        Text(
            text = "正在压缩上下文…",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

@Composable
internal fun ContextCompactedDivider(modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp)
                .testTag("chat-compacted-divider")
                .semantics(mergeDescendants = true) { contentDescription = "当前会话已压缩" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            color = scheme.outlineVariant.copy(alpha = 0.65f),
        )
        Text(
            text = "当前会话已压缩",
            color = scheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall,
        )
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            color = scheme.outlineVariant.copy(alpha = 0.65f),
        )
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
    partIndex: Int,
    onRetry: () -> Unit,
    onToggleTool: () -> Unit,
    toolFullOutput: ToolFullOutputUiState? = null,
    onLoadToolFullOutput: (() -> Unit)? = null,
    externalPreviews: Map<String, LinkPreviewState> = emptyMap(),
    onRequestExternalPreview: ((ExternalPreviewRef) -> Unit)? = null,
) {
    when (part) {
        is Part.Text ->
            if (part.text.isNotBlank()) {
                AssistantMessageBody(
                    p = p,
                    source = part.text,
                    calendarActions = true,
                    documentPart = partIndex,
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
        is Part.Approval -> {
            val feedbackText =
                if (LocalHermesLocale.current == HermesLocale.ZH_CN) {
                    "历史记录。请在原任务中查看请求。"
                } else {
                    "Historical record. Check the original task."
                }
            ApprovalCard(p, part, busy = false, available = false, feedback = feedbackText, onSubmit = {})
        }
        is Part.Clarify ->
            ClarificationCard(p, part, emptyMap(), false, "历史记录。请在原任务中查看问题。", { _, _ -> }, onSubmit = {})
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
private fun LiveLeadingSpacer(
    height: Dp,
    live: LiveTurn,
    liveSnapshot: State<LiveFoldedDisplaySnapshot>,
) {
    val visible by
        remember(live, liveSnapshot) {
            derivedStateOf(structuralEqualityPolicy()) {
                liveSnapshot.value.fold?.isVisible() != false || live.native?.notice != null
            }
        }
    if (visible) {
        Spacer(Modifier.height(height))
    }
}

@Composable
private fun LiveItem(
    p: Palette,
    live: LiveTurn,
    files: PrivateReplyFiles?,
    liveSnapshot: State<LiveFoldedDisplaySnapshot>,
    moaProgress: MoaTurnProgress,
    onReviewRunning: ((LiveTurn) -> Unit)?,
    onTakeOver: ((LiveTurn) -> Unit)?,
    onStop: ((LiveTurn) -> Unit)?,
    onDeviceEngine: Boolean,
    pendingStop: String?,
    hasRecoveryActions: Boolean,
    onRetry: () -> Unit,
    onRetryAction: ((RetryLastRequest) -> Unit)? = null,
    onRefreshUnavailableRoute: (() -> Unit)? = null,
    toolFullOutputs: Map<ToolOutputKey, ToolFullOutputUiState> = emptyMap(),
    onLoadToolFullOutput: ((Part.Tool) -> Unit)? = null,
    externalPreviews: Map<String, LinkPreviewState> = emptyMap(),
    onRequestExternalPreview: ((ExternalPreviewRef) -> Unit)? = null,
) {
    val snapshot = liveSnapshot.value
    val projection = snapshot.projection
    val parts = projection.parts
    val fold = snapshot.fold
    Column(
        Modifier.fillMaxWidth().assistantReadingSurface().hermesEnter(!live.finished),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (moaProgress.active) {
            MoaProgressStrip(progress = moaProgress)
        }
        if (live.isWaitingForReply(fold)) {
            var prolonged by remember(live) { mutableStateOf(false) }
            LaunchedEffect(live) {
                kotlinx.coroutines.delay((live.startedAt + 15_000L - System.currentTimeMillis()).coerceIn(0L, 15_000L))
                prolonged = true
            }
            if (!prolonged || live.native == null) {
                ResponseWaitingDots(p)
            } else {
                WaitingForTask(live, onDeviceEngine, onReviewRunning, onStop, pendingStop)
            }
            return@Column
        }
        val display = LocalTranscriptDisplay.current
        TimelineParts(
            p = p,
            parts = parts,
            fold = fold,
            live = !live.finished,
            onTogglePart = { live.toggleDetail(projection.sourceIndex(it), display) },
        ) { i, part ->
            when (part) {
                is Part.Text -> {
                    val visible = live.visibleTextLength(projection.sourceIndex(i), part)
                    if (visible > 0 && part.text.isNotBlank()) {
                        AssistantMessageBody(
                            p = p,
                            source = part.text,
                            calendarActions = true,
                            visibleCharacters = visible,
                            animateReveal = !live.finished || visible < part.text.length,
                            generating = true,
                            externalPreviews = externalPreviews,
                            onRequestExternalPreview = onRequestExternalPreview,
                        )
                    }
                }
                is Part.Tool ->
                    Box(
                        Modifier.fillMaxWidth().hermesEnter(
                            !live.finished,
                            HermesMotionTokens.Durations.RevealMs,
                            HermesMotionTokens.Displacements.RevealRise,
                        ),
                    ) {
                        val toolState = toolFullOutputs[part.outputKey]
                        ToolBlock(
                            p = p,
                            part = part,
                            onToggle = { live.toggleDetail(projection.sourceIndex(i), display) },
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
                is Part.Error -> {
                    val native = live.native
                    if (part.retryable && native?.recoveryAction == NativeRecoveryAction.Reconnect) {
                        val retryIdentity =
                            remember(live, native, live.createKey, native.admissionId, native.generation) {
                                RetryLastIdentity(
                                    turn = live,
                                    native = native,
                                    createKey = live.createKey,
                                    admissionId = native.admissionId,
                                    generation = native.generation,
                                    recoveryAction = NativeRecoveryAction.Reconnect,
                                )
                            }
                        ErrorRetryRow(
                            p,
                            part.text,
                            onRefreshUnavailableRoute ?: {
                                val inspectRequest = RetryLastRequest(RetryLastIntent.InspectOnly, retryIdentity)
                                onRetryAction?.invoke(inspectRequest) ?: onRetry()
                            },
                            actionLabel = if (onRefreshUnavailableRoute != null) "刷新状态" else "核对结果",
                        )
                    } else {
                        ErrorLine(part.text)
                    }
                }
                is Part.Note -> NoteLine(part.text)
                is Part.Interim -> if (live.native != null) InterimBlock(p, part.text)
                is Part.Reasoning, is Part.Subagent, is Part.DelegationNotice -> Unit
            }
        }
        if (live.finished) PrivateReplyDocuments(files)
        if (live.willShowReplyActions()) Spacer(Modifier.replyActionLine())
        live.native?.let { native ->
            native.notice?.let { notice ->
                when (native.recoveryAction) {
                    NativeRecoveryAction.RetryMessage ->
                        if (!hasRecoveryActions) {
                            if (onRefreshUnavailableRoute != null) {
                                ErrorRetryRow(p, notice, onRefreshUnavailableRoute, actionLabel = "刷新状态")
                            } else {
                                val retryIdentity =
                                    remember(live, native, live.createKey, native.admissionId, native.generation) {
                                        RetryLastIdentity(
                                            turn = live,
                                            native = native,
                                            createKey = live.createKey,
                                            admissionId = native.admissionId,
                                            generation = native.generation,
                                            recoveryAction = NativeRecoveryAction.RetryMessage,
                                        )
                                    }
                                var pendingConfirm by
                                    remember(live, native, live.createKey, native.admissionId, native.generation) {
                                        mutableStateOf<RetryLastRequest?>(null)
                                    }
                                ErrorRetryRow(
                                    p,
                                    notice,
                                    {
                                        val inspectRequest =
                                            RetryLastRequest(RetryLastIntent.InspectOnly, retryIdentity)
                                        onRetryAction?.invoke(inspectRequest) ?: onRetry()
                                    },
                                    actionLabel = "核对结果",
                                )
                                androidx.compose.material3.TextButton(
                                    onClick = {
                                        pendingConfirm =
                                            RetryLastRequest(RetryLastIntent.ConfirmReplay, retryIdentity)
                                    },
                                ) {
                                    Text("核对后重试")
                                }
                                pendingConfirm?.let { confirmRequest ->
                                    HermesConfirmDialog(
                                        title = "再次提交原消息？",
                                        impact = "Hermes 可能已经收到消息。请先检查原记录和工具结果，避免重复执行或扣费。",
                                        confirmLabel = "确认重试",
                                        cancelLabel = "返回查看",
                                        destructive = true,
                                        onConfirm = {
                                            runIfPendingRetryCurrent(
                                                current = { pendingConfirm },
                                                expected = confirmRequest,
                                                clear = { pendingConfirm = null },
                                            ) { active ->
                                                if (onRetryAction != null) {
                                                    onRetryAction(active)
                                                } else {
                                                    onRetry()
                                                }
                                            }
                                        },
                                        onDismiss = {
                                            runIfPendingRetryCurrent(
                                                current = { pendingConfirm },
                                                expected = confirmRequest,
                                                clear = { pendingConfirm = null },
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    NativeRecoveryAction.BeforeAdmission ->
                        if (!hasRecoveryActions) {
                            val retryIdentity =
                                remember(live, native, live.createKey, native.admissionId, native.generation) {
                                    RetryLastIdentity(
                                        turn = live,
                                        native = native,
                                        createKey = live.createKey,
                                        admissionId = native.admissionId,
                                        generation = native.generation,
                                        recoveryAction = NativeRecoveryAction.BeforeAdmission,
                                    )
                                }
                            ErrorRetryRow(
                                p,
                                notice,
                                onRefreshUnavailableRoute ?: {
                                    val retryRequest =
                                        RetryLastRequest(RetryLastIntent.ConfirmReplay, retryIdentity)
                                    onRetryAction?.invoke(retryRequest) ?: onRetry()
                                },
                                actionLabel = if (onRefreshUnavailableRoute != null) "刷新状态" else "重试原消息",
                            )
                        }
                    NativeRecoveryAction.Reconnect ->
                        if (!hasRecoveryActions) {
                            val retryIdentity =
                                remember(live, native, live.createKey, native.admissionId, native.generation) {
                                    RetryLastIdentity(
                                        turn = live,
                                        native = native,
                                        createKey = live.createKey,
                                        admissionId = native.admissionId,
                                        generation = native.generation,
                                        recoveryAction = NativeRecoveryAction.Reconnect,
                                    )
                                }
                            ErrorRetryRow(
                                p,
                                notice,
                                onRefreshUnavailableRoute ?: {
                                    val inspectRequest =
                                        RetryLastRequest(RetryLastIntent.InspectOnly, retryIdentity)
                                    onRetryAction?.invoke(inspectRequest) ?: onRetry()
                                },
                                actionLabel = if (onRefreshUnavailableRoute != null) "刷新状态" else "核对结果",
                            )
                        }
                    null ->
                        if (!hasRecoveryActions) {
                            NoteLine(notice)
                        }
                }
                if (onTakeOver != null) {
                    androidx.compose.material3.TextButton(onClick = { onTakeOver(live) }) { Text("接管会话") }
                }
            }
        }
    }
}

/**
 * Clears and dispatches a pending retry dialog only when [current] is still the exact
 * dialog instance [expected], preventing stale callbacks from affecting a newer dialog.
 */
internal fun <T : Any> runIfPendingRetryCurrent(
    current: () -> T?,
    expected: T,
    clear: () -> Unit,
    action: (T) -> Unit = {},
): Boolean {
    if (current() !== expected) return false
    clear()
    action(expected)
    return true
}

@Composable
private fun InlineBtwAndBackgroundSection(
    p: Palette,
    btwExchanges: List<BtwExchange>,
    onDismissBtw: ((String) -> Unit)?,
    backgroundTasks: List<BackgroundTaskItem>,
    onDismissBackgroundTask: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    var bgExpanded by remember(backgroundTasks.size) { mutableStateOf(false) }
    val runningCount = remember(backgroundTasks) { backgroundTasks.count { it.pending } }
    val failedCount = remember(backgroundTasks) { backgroundTasks.count { !it.pending && !it.error.isNullOrBlank() } }
    Column(
        modifier = modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (backgroundTasks.isNotEmpty()) {
            val chipShape = RoundedCornerShape(14.dp)
            val statusLabel =
                when {
                    runningCount > 0 -> "后台任务执行中 · $runningCount"
                    failedCount > 0 -> "后台任务异常 · $failedCount"
                    else -> "后台任务已完成 · ${backgroundTasks.size}"
                }
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 38.dp)
                        .clip(chipShape)
                        .background(scheme.surfaceContainerLow, chipShape)
                        .clickable(role = Role.Button, onClickLabel = if (bgExpanded) "收起后台任务" else "展开后台任务") {
                            bgExpanded = !bgExpanded
                        }.padding(horizontal = 12.dp, vertical = 6.dp)
                        .testTag("inline-bg-status-chip"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                failedCount > 0 -> scheme.error
                                runningCount > 0 -> scheme.primary
                                else -> scheme.tertiary
                            },
                            CircleShape,
                        ),
                )
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                AppIcon(
                    name = if (bgExpanded) AppIconName.ChevronDown else AppIconName.ChevronRight,
                    size = 14.dp,
                    tint = scheme.onSurfaceVariant,
                )
            }
            if (bgExpanded) {
                backgroundTasks.forEach { task ->
                    BackgroundTaskResultCard(
                        p = p,
                        item = task,
                        onDismiss = { onDismissBackgroundTask?.invoke(task.taskId) },
                    )
                }
            }
        }
        btwExchanges.forEach { exchange ->
            BtwExchangeCard(
                p = p,
                exchange = exchange,
                onDismiss = { onDismissBtw?.invoke(exchange.taskId) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun WaitingForTask(
    live: LiveTurn,
    onDeviceEngine: Boolean,
    onReviewRunning: ((LiveTurn) -> Unit)?,
    onStop: ((LiveTurn) -> Unit)?,
    pendingStop: String? = null,
) {
    val stream = live.native ?: return
    val accepted = stream.admissionId.isNotBlank()
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val cardShape = RoundedCornerShape(16.dp)
    val headline =
        when {
            pendingStop != null -> pendingStop
            stream.stopping -> "正在停止…"
            stream.inputQueued -> "排队处理中…"
            !accepted && stream.confirmedInputRow == null -> "正在等待回复…"
            else -> "正在等待回复…"
        }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(scheme.surfaceContainerLow, cardShape)
                .padding(horizontal = 14.dp, vertical = 12.dp)
                .testTag("task.wait"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!reducedMotion && !stream.stopping) {
                LoadingIndicator(modifier = Modifier.size(16.dp), color = scheme.primary)
            } else {
                Box(Modifier.size(7.dp).clip(CircleShape).background(scheme.primary, CircleShape))
            }
            Text(
                text = headline,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
        stream.receiptHint?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
        if ((accepted && onReviewRunning != null) || onStop != null) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (accepted && onReviewRunning != null) {
                    HermesButton(
                        text = "查看状态",
                        style = HermesButtonStyle.Tonal,
                        enabled = !stream.stopping,
                        onClick = { onReviewRunning(live) },
                        modifier = Modifier.testTag("task.wait.review"),
                    )
                }
                if (onStop != null) {
                    HermesButton(
                        text = "停止",
                        style = HermesButtonStyle.Tonal,
                        destructive = true,
                        enabled = !stream.stopping,
                        onClick = { onStop(live) },
                        modifier = Modifier.testTag("task.wait.stop"),
                    )
                }
            }
        }
    }
}

private fun LiveTurn.isWaitingForReply(fold: FoldedProcessRow?): Boolean {
    if (finished || native?.notice != null) return false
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
            text = "重试",
            style = HermesButtonStyle.Text,
            destructive = true,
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

internal suspend fun loadEarlierMessages(
    session: SessionState,
    loadPage: suspend (String, Int) -> HistoryPage?,
): Boolean {
    if (session.forkPreview.isNotEmpty() || (session.showingPreview && !session.awaitingEarlierReply)) return false
    if (session.loadingMore || session.noMore) return false
    val sid = session.historySessionId?.takeIf { it.isNotBlank() } ?: return false
    val epoch = session.historyEpoch
    val token = ++session.loadMoreToken

    fun current(): Boolean = session.loadMoreToken == token && session.historyEpoch == epoch && session.historySessionId == sid

    val inserted =
        runLoadMore(
            host = session,
            fetch = { offset -> loadPage(sid, offset).takeIf { current() } },
            stillValid = ::current,
            stillOwnsLock = { session.loadMoreToken == token },
            onEvictHidden = { evicted ->
                session.reconcileLiveInput(evicted)
                if (session.cachedPreview.isNotEmpty()) {
                    session.cachedPreview =
                        session.cachedPreview.filterNot { item -> item.serverId != null && item.serverId in evicted }
                }
            },
        )
    if (!current()) return false
    if (inserted) session.reconcileLiveInput()
    if (inserted || session.noMore) {
        if (session.awaitingEarlierReply && (session.noMore || session.messages.any { it.replyBodyForActions() != null })) {
            session.awaitingEarlierReply = false
            session.cachedPreview = emptyList()
        }
    }
    return inserted
}
