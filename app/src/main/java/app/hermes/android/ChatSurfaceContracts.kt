package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.CoroutineScope

internal class ChatSessionAccess(
    val hint: String? = null,
    val allowHistory: Boolean = true,
    val historyBlockedMessage: String? = null,
    val allowDraft: Boolean = allowHistory,
    val allowChat: Boolean = true,
    val allowAttachments: Boolean = true,
    val minimal: Boolean = false,
    val assistantProfile: String? = null,
    val externalChannelLabel: String? = null,
    val onDeviceEngine: Boolean = false,
    val availableHeight: Dp = Dp.Infinity,
    val composerLayoutVariant: ComposerLayoutVariant = ComposerLayoutVariant.UnifiedTwoRow,
    val progressiveLongerApproval: Boolean = false,
    val selectableTranscript: Boolean = true,
)

internal class ChatHistoryPaging(
    val loadScope: CoroutineScope,
    val loadPage: suspend (String, Int) -> HistoryPage?,
    val onRetryHistory: () -> Unit,
    val cachedMatch: ChatMsg? = null,
    val sourceToReveal: TimelineLocation? = null,
    val onSourceRevealed: (TimelineLocation) -> Unit = {},
    val promptToReveal: InboxTarget.Prompt? = null,
    val onPromptRevealed: () -> Unit = {},
    val readState: MessageReadState? = null,
    val unreadResults: List<TaskResult> = emptyList(),
    val resultInbox: ResultInboxStore? = null,
    val onConversationDisplayed: (@Composable (Boolean) -> Unit)? = null,
    val displayChoice: TranscriptDisplayChoice? = null,
    val messageAttachments: (ChatMsg) -> List<UserBubbleAttachment> = { msg ->
        userBubbleAttachmentsFromNames(msg.attachmentNames)
    },
)

internal class ChatTurnActions(
    val onSend: (String) -> Unit,
    val onStop: (LiveTurn) -> Unit,
    val onRetry: () -> Unit,
    val onRetryAction: ((RetryLastRequest) -> Unit)? = null,
    val onReviewRunning: ((LiveTurn) -> Unit)? = null,
    val onTakeOver: ((LiveTurn) -> Unit)? = null,
    val onRefreshUnavailableRoute: (() -> Unit)? = null,
    val onSettled: (LiveTurn) -> Unit,
    val onTogglePart: (SubagentTimelineMessage, Int) -> Unit,
    val onApproval: (LiveTurn, Part.Approval, String) -> Unit,
    val onClarify: (LiveTurn, Part.Clarify, Boolean) -> Unit,
    val runningInput: RunningInput = RunningInput.Queue,
    val allowSessionApproval: Boolean = false,
    val verifiedLiveReply: ((LiveTurn, List<Part>) -> VerifiedLiveReply?)? = null,
    val onVerifyLiveReply: ((LiveTurn, ChatMsg) -> Unit)? = null,
    val recoveryActions: (@Composable (() -> Unit) -> Unit)? = null,
)

internal class ChatComposerSlice(
    val queue: ComposerQueue,
    val queueActions: ComposerQueueActions,
    val attachmentIntake: AttachmentIntake,
    val onSendDroppedPhoto: suspend (SessionState, ComposerAttachment) -> Boolean,
    val onQuote: ((String) -> Boolean)? = null,
    val references: ConversationReferences? = null,
    val onInsertInquiry: ((ScheduledInquiry) -> Unit)? = null,
    val nativeActions: NativeComposerActions? = null,
    val features: HermesFeatures = HermesFeatures(),
    val mentionCandidates: List<BotMentionCandidate> = emptyList(),
    val onComposerFocusChanged: ((Boolean) -> Unit)? = null,
    val keyboardOwnerCurrent: () -> Boolean = { true },
    val keyboardSubmissionAllowed: () -> Boolean = { false },
    val onRewriteAsNew: ((String, (Boolean) -> Unit) -> Boolean)? = null,
)

internal class ChoiceCardActions(
    val cardPhaseFor: (String) -> ChoiceCardPhase = { ChoiceCardPhase.Idle },
    val onChooseOption: (
        cardKey: String,
        card: AssistantCard.Choices,
        option: String,
        onSettled: (ChoiceSelectionOutcome) -> Unit,
    ) -> Boolean,
)

internal class VoiceDictationSlice(
    val voiceAction: VoiceCaptureAction? = null,
    val voiceState: VoiceDictationState = VoiceDictationState.Idle,
    val onCancelVoiceRecording: (() -> Unit)? = null,
    val onFinishVoiceRecording: (() -> Unit)? = null,
    val onUpdateVoiceSlideToCancel: ((dragUpPx: Float, thresholdPx: Float) -> Boolean)? = null,
    val onRetryVoiceTranscribe: (() -> Unit)? = null,
    val onDiscardVoiceFailed: (() -> Unit)? = null,
    val onSpeakReply: ((ChatMsg, String) -> Unit)? = null,
)

internal class ChatSlashSlice(
    val slashCapabilities: SlashCommandCapabilities? = null,
    val onSlashCommand: ((ComposerCommand) -> Unit)? = null,
    val commandAllowed: () -> Boolean = { true },
    val onConfirmWorkflowTurn: (suspend (WorkflowReview) -> Boolean)? = null,
    val onLoadHandoff: (suspend (ComposerCommand) -> List<String>)? = null,
    val handoffBusy: Boolean = false,
    val handoffError: String? = null,
    val onConfirmHandoff: (
        (
            platform: String,
            configured: Set<String>,
            request: ComposerCommand,
            queued: () -> Unit,
        ) -> Unit
    )? = null,
)

internal class ChatRewindSlice(
    val canEditResend: Boolean = false,
    val onEditResend: ((ChatMsg, String, (Boolean) -> Unit) -> Unit)? = null,
    val onUndoLastTurn: (() -> Unit)? = null,
    val canRegenerateLast: Boolean = false,
    val regenerateBusy: Boolean = false,
    val onRegenerateLast: ((ChatMsg) -> Unit)? = null,
    val pendingRewindRecovery: PendingRewindRecovery? = null,
    val onRestorePendingRewind: (() -> Unit)? = null,
    val onCheckPendingRewindProgress: (() -> Unit)? = null,
    val onBringBackPendingRewindDraft: ((DraftReplacement) -> Boolean)? = null,
    val onDismissPendingRewind: (() -> Unit)? = null,
)

internal class ChatGroupSlice(
    val locationSharingRoom: HostedGroupRoom? = null,
    val groupHistory: HostedGroupHistory? = null,
    val groupTimeline: (@Composable (androidx.compose.ui.Modifier) -> Unit)? = null,
    val onRevealGroupEvent: (String) -> Unit = {},
    val onWorkgroupProposal: ((ChatMsg, WorkgroupProposal) -> Unit)? = null,
)

internal class ChatTranscriptToolsSlice(
    val transcriptRequest: TranscriptRequest? = null,
    val sharing: TranscriptSharing? = null,
    val onCloseTranscriptTool: () -> Unit = {},
    val timelineRemoteEntries: List<RemoteTimelineEntry> = emptyList(),
    val timelineBookmarkedIds: Set<String> = emptySet(),
    val questionsOnlyReadingMode: Boolean = false,
    val onExitQuestionsOnly: (() -> Unit)? = null,
    val onOpenTimelineSheet: (() -> Unit)? = null,
    val onTimelineJumpToNode: ((ConversationTimelineNode) -> Unit)? = null,
    val onReplyJump: (TimelineLocation) -> Unit = {},
)

internal class ChatBranchSlice(
    val forkingRow: Long? = null,
    val onBranch: (ChatMsg) -> Unit = {},
    val onBranchWithDraft: ((ChatMsg, String) -> Unit)? = null,
    val onOpenBranches: (() -> Unit)? = null,
)

internal class ChatStatusAndControlsSlice(
    val sidePanel: ChatPanelMotion? = null,
    val contextSummary: SessionContextSummary? = null,
    val onOpenContextUsage: (() -> Unit)? = null,
    val sessionChoices: SessionChoiceControls? = null,
    val onOpenModelParameters: (() -> Unit)? = null,
    val statusBarConfig: ChatStatusBarConfig? = null,
    val liveMetrics: SessionLiveMetrics? = null,
    val onOpenAnalytics: (() -> Unit)? = null,
    val compactingContext: Boolean = false,
    val contextCompacted: Boolean = false,
)

internal class ChatInlineTasksSlice(
    val toolFullOutputs: Map<ToolOutputKey, ToolFullOutputUiState> = emptyMap(),
    val onLoadToolFullOutput: ((Part.Tool) -> Unit)? = null,
    val subagentRoster: List<SubagentRosterItem> = emptyList(),
    val teammateWaits: List<TeammateDeliveryWait> = emptyList(),
    val onOpenTeammateTarget: ((TeammateDeliveryWait) -> Unit)? = null,
    val btwExchanges: List<BtwExchange> = emptyList(),
    val onDismissBtw: ((String) -> Unit)? = null,
    val backgroundTasks: List<BackgroundTaskItem> = emptyList(),
    val onDismissBackgroundTask: ((String) -> Unit)? = null,
    val moaProgress: MoaTurnProgress = MoaTurnProgress(),
    val moaReferencesByRowId: Map<Long, List<MoaReferenceOutput>> = emptyMap(),
    val moaAggregatorByRowId: Map<Long, String> = emptyMap(),
)

internal class ChatReactionsSlice(
    val reactionsByRowId: Map<Long, List<MessageReactionItem>> = emptyMap(),
    val pendingReactionByRowId: Map<Long, String> = emptyMap(),
    val allowReactions: Boolean = false,
    val onToggleReaction: ((rowId: Long, emoji: String?) -> Unit)? = null,
)

internal class ChatQueueControlsSlice(
    val serverQueue: ServerQueueControls = ServerQueueControls(),
    val detachedHold: DetachedHoldControls = DetachedHoldControls(),
    val goalStrip: GoalStripControls = GoalStripControls(),
)

internal class ChatSurfaceAccountsSlice(
    val toolAccount: DashboardAccount? = null,
    val phoneAssistAccount: DashboardAccount? = null,
    val libraryActions: LibraryActions? = null,
    val linkPreviews: SessionLinkPreviews? = null,
)

internal class ChatDebugHooks(
    val scrollObserver: ((ChatScrollEvent) -> Unit)? = null,
    val transcriptRecompositionCounter: (() -> Unit)? = null,
)
