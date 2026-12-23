package app.hermes.android

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesMotionTokens
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.launch

private const val PREVENT_SECOND_SEND_MS = 500L

internal fun shouldShowBotMentionOverlay(
    input: String,
    cursorIndex: Int,
    candidates: List<BotMentionCandidate>,
    isGroupChat: Boolean,
): Boolean {
    if (!isGroupChat && candidates.size < 2) return false
    if (candidates.isEmpty()) return false
    val match = extractBotMentionMatch(input, cursorIndex) ?: return false
    return filterBotMentionCandidates(match.query, candidates).isNotEmpty()
}

internal fun parseSupportedSafeWorkflowCommand(
    trimmedInput: String,
    capabilities: SlashCommandCapabilities?,
): Pair<String, String>? {
    if (capabilities == null || !capabilities.sessionAuthority) return null
    if (!trimmedInput.startsWith("/")) return null
    val cmdToken = trimmedInput.substring(1).takeWhile { !it.isWhitespace() }.lowercase()
    if (!isSafeWorkflowDispatchName(cmdToken) || cmdToken == "moa" && !capabilities.canMoa) return null
    val supportedNormalized =
        capabilities.supportedWorkflowCommands
            .map { it.trim().removePrefix("/").lowercase() }
            .toSet()
    if (cmdToken !in supportedNormalized) return null
    val arg = trimmedInput.substring(1 + cmdToken.length).trim()
    return cmdToken to arg
}

@Composable
internal fun ChatComposer(
    p: Palette,
    session: SessionState,
    queue: ComposerQueue,
    actions: ComposerQueueActions,
    runningInput: RunningInput,
    onSend: (String) -> Unit,
    onStop: (LiveTurn) -> Unit,
    attachmentIntake: AttachmentIntake? = null,
    attachmentDock: AttachmentDock? = null,
    references: ConversationReferences? = null,
    features: HermesFeatures = HermesFeatures(),
    nativeActions: NativeComposerActions? = null,
    onReplyJump: (TimelineLocation) -> Unit = {},
    onInsertInquiry: ((ScheduledInquiry) -> Unit)? = null,
    photoDrag: ComposerPhotoDrag? = null,
    locationSharingRoom: HostedGroupRoom? = null,
    allowSend: Boolean = true,
    allowDraft: Boolean = allowSend,
    editorFocus: FocusRequester = remember { FocusRequester() },
    slashCapabilities: SlashCommandCapabilities? = null,
    onSlashCommand: ((ComposerCommand) -> Unit)? = null,
    commandAllowed: () -> Boolean = { true },
    pendingRewindRecovery: PendingRewindRecovery? = null,
    onRestorePendingRewind: (() -> Unit)? = null,
    onCheckPendingRewindProgress: (() -> Unit)? = null,
    onBringBackPendingRewindDraft: (() -> Unit)? = null,
    onDismissPendingRewind: (() -> Unit)? = null,
    serverQueueHeld: Boolean = false,
    serverQueueCount: Int = 0,
    serverQueueResuming: Boolean = false,
    serverQueueError: String? = null,
    onResumeServerQueue: (() -> Unit)? = null,
    sessionChoices: SessionChoiceControls? = null,
    availableHeight: Dp = Dp.Infinity,
    status: @Composable () -> Unit = {},
    priorityNotice: SessionNotice? = null,
    onReviewPrompt: () -> Unit = {},
    onComposerFocusChanged: ((Boolean) -> Unit)? = null,
    voiceAction: VoiceCaptureAction? = null,
    voiceState: VoiceDictationState = VoiceDictationState.Idle,
    onCancelVoiceRecording: (() -> Unit)? = null,
    onFinishVoiceRecording: (() -> Unit)? = null,
    onRetryVoiceTranscribe: (() -> Unit)? = null,
    onDiscardVoiceFailed: (() -> Unit)? = null,
    mentionCandidates: List<BotMentionCandidate> = emptyList(),
    onConfirmWorkflowTurn: (suspend (WorkflowReview) -> Boolean)? = null,
    externalChannelLabel: String? = null,
    keyboardOwnerCurrent: () -> Boolean = { true },
    keyboardSubmissionAllowed: () -> Boolean = { false },
) {
    val edit = session.composerEditor.text
    val input = edit.toString()
    var editorFocused by remember(session) { mutableStateOf(false) }
    val live = session.live
    val native = live?.native
    val running = live != null && !live.finished
    val pendingApproval = live?.hasOpenApproval == true
    val pendingClarify = live?.hasOpenClarification == true
    val needsAnswer = pendingApproval || pendingClarify
    val writable = allowSend && !session.directoryViewOnly && (!needsAnswer || native != null)
    val haptic = LocalHapticFeedback.current
    val messageScale = LocalHermesAppearance.current.readingSize.factor
    val bodyStyle = MaterialTheme.typography.bodyMedium
    val inputStyle =
        bodyStyle.copy(
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = bodyStyle.fontSize * messageScale,
            lineHeight = bodyStyle.lineHeight * messageScale,
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
        )
    val nativeCanAct =
        native?.canControl == true &&
            native.generation != null &&
            !native.stopping &&
            !native.steering &&
            session.feedback.pendingStop() == null
    val canSteer =
        writable &&
            running &&
            nativeCanAct &&
            !needsAnswer &&
            !session.sessionId.isNullOrBlank() &&
            !session.directoryViewOnly &&
            slashCapabilities?.canSteerRunning != false
    // History access can be revoked while the old turn is still attached. Offline chat, on the
    // other hand, still permits pausing the local queue and asking to check the original turn.
    val canStop = allowDraft && live != null && session.canRequestStop(live)
    val hasText = input.isNotBlank()
    val hasAttachments = session.draftAttachments.isNotEmpty()
    val attachmentEnabled = allowSend && attachmentIntake != null && session.canOpenAttachmentPanel()
    val importing = attachmentIntake?.isImporting(session) == true
    val dock = attachmentDock ?: rememberAttachmentDock(session.key, attachmentEnabled)
    var pages by remember(session) { mutableStateOf<ComposerPhotoPages?>(null) }
    var lastSend by remember(session) { mutableLongStateOf(-PREVENT_SECOND_SEND_MS) }
    var clearQueue by remember(session) { mutableStateOf<ComposerQueue?>(null) }
    var discard by remember(session) { mutableStateOf<ComposerCommandDraft?>(null) }
    var delivery by remember(session, live, runningInput, hasText) { mutableStateOf(runningInput) }
    var reviewImages by remember(session, nativeActions) { mutableStateOf<ImageSteerRequest?>(null) }
    var reviewCommand by remember(session, nativeActions) { mutableStateOf<WorkflowReview?>(null) }
    var sideDraft by remember(session, nativeActions) { mutableStateOf<SideAttachmentDraft?>(null) }
    // The prefix stays in the original persisted draft. Only this editor observes every keystroke.
    val sideInput = if (locationSharingRoom == null && (hasText || hasAttachments)) SideDestination.parse(input) else null
    val btwModeActive =
        nativeActions != null &&
            sideInput == SideDestination.Question &&
            input.trimStart().length > SideDestination.Question.prefix.length
    val sideCommand = sideInput?.takeIf { hasAttachments }
    val commandDraft =
        if (locationSharingRoom == null && input.trimStart().startsWith("/")) ComposerCommandDraft(session, commandAllowed) else null
    val typedCommand = if (commandDraft == null) null else typedSlashCommand(input, slashCapabilities ?: SlashCommandCapabilities())
    val mentionCursorIndex = session.composerEditor.selection.end
    var dismissedSuggestions by remember(session.key, input, mentionCursorIndex) { mutableStateOf(false) }
    var blockedNotice by remember(session.key, input, slashCapabilities, btwModeActive, queue.hasSources, hasAttachments) {
        mutableStateOf<String?>(null)
    }

    val slashOverlayVisible =
        writable &&
            commandDraft != null &&
            slashCapabilities != null &&
            onSlashCommand != null &&
            !btwModeActive &&
            voiceState !is VoiceDictationState.Recording &&
            voiceState !is VoiceDictationState.Transcribing &&
            !dismissedSuggestions &&
            remember(input, slashCapabilities) { filterSlashCommands(input, slashCapabilities).isNotEmpty() }

    val isGroupChat = locationSharingRoom != null
    val mentionOverlayVisible =
        writable &&
            !slashOverlayVisible &&
            !dismissedSuggestions &&
            !btwModeActive &&
            voiceState !is VoiceDictationState.Recording &&
            voiceState !is VoiceDictationState.Transcribing &&
            remember(input, mentionCursorIndex, mentionCandidates, isGroupChat) {
                shouldShowBotMentionOverlay(
                    input = input,
                    cursorIndex = mentionCursorIndex,
                    candidates = mentionCandidates,
                    isGroupChat = isGroupChat,
                )
            }

    val hasQueuedMessages = queue.entries.isNotEmpty() && !session.onlySavedFirstDrafts
    val paused = queue.paused && hasQueuedMessages
    val canUseMic =
        voiceAction != null &&
            !importing &&
            writable &&
            !running &&
            !hasText &&
            !hasAttachments &&
            !paused &&
            !btwModeActive &&
            !hasQueuedMessages

    val action =
        when {
            typedCommand != null -> ComposerAction.Send
            running && native != null ->
                runningAction(
                    queue,
                    hasText,
                    hasAttachments || importing,
                    canSteer,
                    delivery,
                    imageChoice = !queue.hasSources && session.draftAttachments.onlyImages() && !isGroupChat,
                )
            running -> ComposerAction.Stop
            (hasAttachments || importing) && hasQueuedMessages -> ComposerAction.AttachmentsQueue
            hasText && hasQueuedMessages -> ComposerAction.Queue
            paused && queue.clearableCount > 0 -> ComposerAction.Clear
            canUseMic -> ComposerAction.Mic
            else -> ComposerAction.Send
        }
    val keyboard = LocalSoftwareKeyboardController.current
    val separateStop = running && native != null && action.needsSeparateStop
    val imeOpen = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    // The keyboard and suggestion list are independent layers. Dismissing either never
    // mutates the draft, and the next edit or cursor move can request suggestions again.
    BackHandler(
        enabled = LocalPaneBackEnabled.current && !dock.open && (slashOverlayVisible || mentionOverlayVisible),
    ) {
        if (imeOpen && keyboard != null) keyboard.hide() else dismissedSuggestions = true
    }
    val imeCoversFeed = availableHeight < 220.dp && imeOpen
    val showReview = imeCoversFeed && needsAnswer
    val foldQueue = imeCoversFeed && queue.entries.isNotEmpty() && !serverQueueHeld
    val viewport =
        composerViewport(
            available = availableHeight,
            lineHeight = with(LocalDensity.current) { maxOf(23.sp.toDp(), inputStyle.lineHeight.toDp()) },
            dock = dock.extraHeight,
            modelPickerOpen = sessionChoices?.menu != null,
            needsAnswer = needsAnswer,
            compact =
                imeCoversFeed ||
                    imeOpen &&
                    needsAnswer &&
                    availableHeight < 580.dp ||
                    availableHeight < 380.dp &&
                    (needsAnswer || separateStop || queue.entries.isNotEmpty()),
            recording = voiceState is VoiceDictationState.Recording || voiceState is VoiceDictationState.Transcribing,
        )
    val inline = viewport.inline
    val maxEditorLines = viewport.lines
    val draftReply = queue.draftReply
    val canUseReply =
        draftReply == null ||
            (features.structuredReply && draftReply.matches(session.botProfile, session.sessionId) && !isGroupChat)
    val replacement =
        remember(nativeActions, session.replacement.revision) {
            nativeActions?.let { session.replacement.read(it.owner) }
        }
    val retainedReplacement =
        remember(input, nativeActions, session.replacement.revision) {
            if (replacement == null) {
                nativeActions != null && session.replacement.hasRecord(nativeActions.owner)
            } else {
                input.isNotBlank() && phoneTextDigest(input) == replacement.draftDigest
            }
        }
    val enabled =
        !session.replacement.writing &&
            (!retainedReplacement || action == ComposerAction.Stop) &&
            (!session.workflow.writing || action == ComposerAction.Stop) &&
            (queue.steering?.keptDraft != true && session.sideImageDispatch == null || action == ComposerAction.Stop) &&
            (canUseReply || action in setOf(ComposerAction.Clear, ComposerAction.Stop, ComposerAction.Mic)) &&
            when (action) {
                ComposerAction.Clear -> queue.steering == null
                ComposerAction.Stop -> canStop
                ComposerAction.Interject -> canSteer && !importing
                ComposerAction.Queue -> writable && !importing
                ComposerAction.ImageChoice, ComposerAction.AttachmentsQueue -> attachmentEnabled && !importing
                ComposerAction.Mic -> true
                ComposerAction.Send ->
                    if (typedCommand != null) {
                        writable && !importing && !session.preparingPhonePrompt
                    } else {
                        writable &&
                            !importing &&
                            !session.preparingPhonePrompt &&
                            (hasText || hasAttachments) &&
                            live == null &&
                            session.canSubmitInDirectory()
                    }
            }
    val placeholder =
        when {
            session.directoryViewOnly -> externalChannelLabel?.takeIf { it.isNotBlank() }?.let { "$it · 只读" } ?: "只读"
            !allowSend && allowDraft -> "保存草稿"
            !allowSend -> "暂时无法发送"
            btwModeActive -> "输入问题"
            running && !needsAnswer ->
                if (delivery.delivery(canSteer, hasAttachments, queue) == RunningInput.Interject) "输入文字插话" else "输入下一条消息"
            needsAnswer && native != null -> "输入下一条消息"
            pendingClarify -> "等待回答"
            pendingApproval -> "等待审批"
            locationSharingRoom != null -> "发消息，@ 成员"
            else -> "发消息"
        }
    var frame by remember { mutableStateOf(Rect.Zero) }
    var hovering by remember { mutableStateOf(false) }
    var collapse by remember { mutableIntStateOf(0) }
    LaunchedEffect(session) {
        snapshotFlow { session.input }.collect {
            if (session.flushEditorDraft()) collapse++
        }
    }
    DisposableEffect(session) { onDispose { session.flushEditorDraft() } }
    val scale by animateFloatAsState(
        targetValue = if (hovering) 1.025f else 1f,
        animationSpec = HermesMotionTokens.spatialFastSpec(),
        label = "收回消息",
    )
    val split = remember { Animatable(1f) }
    val currentEntries by rememberUpdatedState(queue.entries)
    val returnToEditor by rememberUpdatedState(dock.edit)
    val scheme = MaterialTheme.colorScheme
    val composerShape = MaterialTheme.shapes.large
    val reduced = rememberReducedMotion()
    LaunchedEffect(session, session.composerSlot, reduced) {
        split.snapTo(1f)
        if (reduced) return@LaunchedEffect
        var previous = currentEntries.mapTo(mutableSetOf()) { it.id }
        snapshotFlow { currentEntries.map { it.id } }.collect { ids ->
            if (ids.any { it !in previous }) {
                launch {
                    split.snapTo(0f)
                    split.animateTo(1f, tween(380))
                }
            }
            previous = ids.toMutableSet()
        }
    }

    fun holdUnsettledInput(): Boolean {
        if (!session.keyboardEdits.awaitingInput) return false
        blockedNotice = "文字还在更新。请核对后重试。"
        return true
    }

    fun command(
        spec: SlashCommandSpec,
        selected: Boolean,
    ) {
        if (holdUnsettledInput()) return
        if (commandDraft == null || slashCapabilities == null || onSlashCommand == null) {
            blockedNotice = "请在标准模式下使用指令。原稿已保留。"
            return
        }
        if (!writable || !allowDraft || importing || session.preparingPhonePrompt || retainedReplacement) {
            blockedNotice = "请先处理当前草稿。"
            return
        }
        val request = ComposerCommand(commandDraft, spec.checkedBy(slashCapabilities), selected)
        request.issue()?.let {
            blockedNotice = it
            return
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastSend < PREVENT_SECOND_SEND_MS) return
        val composeMore =
            spec.surfaceKind == SlashSurfaceKind.ComposerPrefix ||
                spec.surfaceKind == SlashSurfaceKind.WorkflowDispatch
        if (selected &&
            composeMore ||
            request.argument.isBlank() &&
            !hasAttachments &&
            spec.surfaceKind == SlashSurfaceKind.ComposerPrefix
        ) {
            if (request.prefix()) {
                dismissedSuggestions = true
                editorFocus.requestFocus()
                keyboard?.show()
            }
            return
        }
        lastSend = now
        dismissedSuggestions = true
        when {
            spec.id == SlashCommandId.Help -> {
                if (commandDraft.place("/")) {
                    dismissedSuggestions = false
                    editorFocus.requestFocus()
                    keyboard?.show()
                }
            }
            spec.id == SlashCommandId.Discard -> discard = commandDraft
            spec.id == SlashCommandId.Queue -> {
                if (nativeActions?.queueCommand(request) == true) {
                    dock.close()
                } else {
                    blockedNotice = "未能排队。请核对会话和手机存储。"
                }
            }
            spec.id == SlashCommandId.Steer -> {
                if (nativeActions == null || live == null) {
                    blockedNotice = "请先核对本轮任务。"
                } else if (hasAttachments) {
                    if (session.draftAttachments.onlyImages()) {
                        reviewImages =
                            ImageSteerRequest
                                .capture(session, live, nativeActions.access.locate(session))
                                .copy(caption = request.argument)
                    } else {
                        blockedNotice = "插话只能附图片。其他文件可排队发送。"
                    }
                } else {
                    blockedNotice = nativeActions.steerCommand(request)
                }
            }
            sideCommand != null -> {
                when {
                    nativeActions == null || needsAnswer -> blockedNotice = "请先处理待答问题并核对会话。"
                    !nativeActions.supported.mediaInput -> blockedNotice = nativeActions.supported.unavailable
                    sideCommand.slash && !nativeActions.reviewAvailable() -> blockedNotice = "当前连接不支持指令附件。"
                    else -> sideDraft = SideAttachmentDraft.capture(session, sideCommand)
                }
            }
            sideInput != null && !sideInput.slash -> {
                if (nativeActions == null || needsAnswer) {
                    blockedNotice = "请先处理待答问题并核对会话。"
                } else {
                    nativeActions.sendSideText(sideInput)
                }
            }
            spec.id == SlashCommandId.Review -> blockedNotice = "请先添加要审阅的附件。"
            spec.surfaceKind == SlashSurfaceKind.WorkflowDispatch -> {
                val workflow = parseSupportedSafeWorkflowCommand(input.trim(), slashCapabilities)
                val review = workflow?.let { WorkflowReview(it.first, input, "", Api.newIdempotencyKey()) }
                val issue =
                    when {
                        nativeActions == null || !nativeActions.owner.allowed() || review == null -> "当前会话不支持这条指令。"
                        running || needsAnswer || queue.entries.isNotEmpty() -> "请先处理正在执行或排队的任务。"
                        nativeActions.owner.workflowRaw() != null -> "请先核对上次指令。"
                        else -> review.unavailable()
                    }
                if (issue == null) reviewCommand = review else blockedNotice = issue
            }
            else -> onSlashCommand(request)
        }
    }

    val historyPreview =
        rememberHistoryPreview(
            session,
            enabled =
                editorFocused &&
                    allowDraft &&
                    !isGroupChat &&
                    !session.directoryViewOnly &&
                    !needsAnswer &&
                    !importing &&
                    !dock.open &&
                    !hasAttachments &&
                    !queue.hasSources &&
                    !slashOverlayVisible &&
                    !mentionOverlayVisible &&
                    sessionChoices?.menu == null &&
                    voiceState is VoiceDictationState.Idle &&
                    replacement == null &&
                    !retainedReplacement &&
                    !inline,
        )
    val dragging = rememberQueueCardDrag(session, actions) { hovering = it }
    ComposerViewportLayout(
        viewport = viewport,
        priority = priorityNotice ?: blockedNotice,
        lastFile = session.draftAttachments.lastOrNull()?.id,
        overlay = { QueueCardPreview(p, queue, dragging, reduced) },
        details = { detailLimit ->
            status()
            if (historyPreview != null) HistoryCompletion(historyPreview)
            if (allowDraft && writable && !isGroupChat && !running && !needsAnswer && session.sessionId == null) {
                LegacyDraftRecovery(session)
            }
            if (nativeActions != null && allowDraft && writable) {
                if (!needsAnswer &&
                    !btwModeActive &&
                    !running &&
                    !importing &&
                    !dock.open &&
                    !serverQueueHeld &&
                    serverQueueCount == 0 &&
                    sessionChoices?.menu == null &&
                    voiceState !is VoiceDictationState.Recording &&
                    voiceState !is VoiceDictationState.Transcribing &&
                    replacement == null &&
                    !session.replacement.hasRecord(nativeActions.owner)
                ) {
                    if (historyPreview?.preview == null) PromptSuggestionChip(nativeActions, editorFocus)
                }
                ReplacementPanel(nativeActions, replacement, !importing && !needsAnswer && !btwModeActive && sideCommand == null)
                WorkflowReviewPanel(nativeActions, reviewCommand, { reviewCommand = null }, onConfirmWorkflowTurn)
                SideAttachmentPanel(nativeActions, !importing && !needsAnswer && !session.replacement.writing) {
                    sideDraft = SideAttachmentDraft.capture(session, sideCommand)
                }
                sideDraft?.let { draft ->
                    SideAttachmentDialog(nativeActions, draft, { sideDraft = null })
                }
            }
            reviewImages?.takeIf { allowDraft && writable }?.let { request ->
                ImageSteerDialog(
                    session,
                    request,
                    features,
                    runningInput,
                    nativeActions,
                    onQueue = {
                        if (request.caption == request.input) {
                            actions.enqueue(request.input)
                            dock.close()
                        } else if (commandDraft != null &&
                            typedCommand?.id == SlashCommandId.Steer &&
                            nativeActions?.queueCommand(ComposerCommand(commandDraft, typedCommand, selected = false)) == true
                        ) {
                            dock.close()
                        } else {
                            blockedNotice = "任务或草稿已变化。请核对后再排队。"
                        }
                    },
                    dismiss = { reviewImages = null },
                )
            }
            if (queue.steering?.keptDraft == true) Text("正在核对图片插话…", style = MaterialTheme.typography.labelMedium)
            if (pendingRewindRecovery != null && onRestorePendingRewind != null && onDismissPendingRewind != null) {
                PendingRewindRecoveryBanner(
                    recovery = pendingRewindRecovery,
                    onRestoreDraft = onRestorePendingRewind,
                    onBringBackDraftOnly = onBringBackPendingRewindDraft,
                    onCheckProgress = onCheckPendingRewindProgress,
                    onDismiss = onDismissPendingRewind,
                )
            }

            if (serverQueueHeld && onResumeServerQueue != null && !slashOverlayVisible) {
                ServerQueueHeldBanner(
                    queuedCount = serverQueueCount,
                    resuming = serverQueueResuming,
                    error = serverQueueError,
                    onResume = onResumeServerQueue,
                )
            }

            if (!blockedNotice.isNullOrBlank()) {
                Box(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                    SettingsNoticeCard(text = blockedNotice.orEmpty(), tone = HermesBadgeTone.Secondary)
                }
            }

            if (voiceState is VoiceDictationState.Failed) {
                VoiceFailedBanner(
                    reason = voiceState.shortReason,
                    canRetry = voiceState.canRetry && onRetryVoiceTranscribe != null,
                    onRetry = { onRetryVoiceTranscribe?.invoke() },
                    onDiscard = { onDiscardVoiceFailed?.invoke() },
                )
            }

            if (action in setOf(ComposerAction.Queue, ComposerAction.Interject) &&
                running &&
                canSteer &&
                !queue.hasSources &&
                !hasAttachments &&
                !paused &&
                queue.steering == null
            ) {
                val interject = action == ComposerAction.Interject
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        if (interject) "插话可能暂停当前目标" else "本轮结束后发送",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    HermesButton(
                        text = if (interject) "改为排队" else "改为插话",
                        onClick = { delivery = if (interject) RunningInput.Queue else RunningInput.Interject },
                        style = HermesButtonStyle.Text,
                    )
                }
            }
            if (btwModeActive) {
                BtwModeComposerBanner(
                    onCancel = {
                        val draft = session.input.trimStart()
                        if (SideDestination.parse(draft) == SideDestination.Question) {
                            session.input = draft.drop(SideDestination.Question.prefix.length).trimStart()
                        }
                    },
                )
            }

            clearQueue?.let { captured ->
                AlertDialog(
                    onDismissRequest = { clearQueue = null },
                    title = { Text("清空本机待发消息？") },
                    text = {
                        val retained = if (captured.awaitingReview) "草稿和待核对消息" else "输入框中的草稿"
                        Text("将移除当前会话的 ${captured.clearableCount} 条待发消息，保留$retained。")
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                if (!session.clearPausedQueue(captured)) session.queueNotice = "队列状态已变更，请重新核对"
                                clearQueue = null
                            },
                        ) { Text("确认清空") }
                    },
                    dismissButton = { TextButton(onClick = { clearQueue = null }) { Text("取消") } },
                )
            }

            discard?.let { reviewed ->
                AlertDialog(
                    onDismissRequest = { discard = null },
                    title = { Text("清空手机待发消息？") },
                    text = {
                        Text(
                            "将移除这段对话的 " + reviewed.queue.clearableCount +
                                " 条待发消息。保留草稿、待核对消息和服务器队列。",
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            if (!reviewed.discardWaiting()) session.queueNotice = "未清空。请核对队列和手机存储。"
                            discard = null
                        }) { Text("确认清空") }
                    },
                    dismissButton = { TextButton(onClick = { discard = null }) { Text("取消") } },
                )
            }
            if (slashOverlayVisible && slashCapabilities != null) {
                SlashCommandOverlay(
                    input = input,
                    capabilities = slashCapabilities,
                    onSelect = { spec -> command(spec, selected = true) },
                    modifier = Modifier.heightIn(max = detailLimit).zIndex(2f),
                )
            } else if (mentionOverlayVisible) {
                BotMentionOverlay(
                    input = input,
                    candidates = mentionCandidates,
                    onSelect = { match, candidate ->
                        session.input = applyBotMentionSelection(input, match, candidate)
                    },
                    cursorIndex = mentionCursorIndex,
                    modifier = Modifier.zIndex(2f),
                )
            } else if (!serverQueueHeld && !foldQueue) {
                QueueCards(
                    p = p,
                    queue = queue,
                    resumeId = if (writable) session.resumableQueueHead()?.id else null,
                    actions = actions,
                    live = live,
                    composerBounds = frame,
                    drag = dragging,
                    collapseSignal = collapse,
                    canSteer = canSteer,
                    modifier = Modifier.heightIn(max = detailLimit),
                )
            }

            session.pendingInquiry?.let { request ->
                if (onInsertInquiry != null && request.profile == session.botProfile) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = request.message.lineSequence().first(),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                        TextButton(onClick = { onInsertInquiry(request) }, enabled = allowDraft && !running) { Text("插入问询") }
                        TextButton(onClick = { if (session.pendingInquiry == request) session.pendingInquiry = null }) { Text("取消") }
                    }
                }
            }
            if (references != null && queue.draftReferences != null) ReferenceDraftBar(references)
            if (draftReply != null && allowDraft && !isGroupChat) {
                ReplyHeader(draftReply.message, session, onReplyJump, draftReply, features)
            }
            if (hasAttachments &&
                attachmentIntake != null &&
                voiceState !is VoiceDictationState.Recording &&
                voiceState !is VoiceDictationState.Transcribing
            ) {
                AttachmentTray(p, session, attachmentIntake) { photos, initial ->
                    pages = ComposerPhotoPages(photos, initial, false)
                }
            }
        },
    ) {
        Box(Modifier.fillMaxWidth().padding(bottom = if (inline) 2.dp else 4.dp)) {
            when (voiceState) {
                is VoiceDictationState.Recording -> {
                    Column(Modifier.fillMaxWidth()) {
                        voiceState.partial?.let { transcript ->
                            Text(
                                text = transcript.ifBlank { "正在实时转写…" },
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            horizontal = 16.dp,
                                            vertical = 8.dp,
                                        ).testTag("voice-preview"),
                                maxLines = 1,
                                overflow = TextOverflow.StartEllipsis,
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        VoiceRecordingCapsule(
                            state = voiceState,
                            onCancel = { onCancelVoiceRecording?.invoke() },
                            onFinish = { onFinishVoiceRecording?.invoke() },
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .onGloballyPositioned {
                                        frame = it.boundsInRoot()
                                        photoDrag?.composerBounds = frame
                                    }.testTag("composer-surface"),
                        )
                    }
                }
                is VoiceDictationState.Transcribing -> {
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp)
                                .clip(CircleShape)
                                .background(scheme.surfaceContainerHigh, CircleShape)
                                .padding(horizontal = 16.dp)
                                .testTag("composer-surface"),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "正在转成文字…",
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (voiceState.tempFilePath == null && onCancelVoiceRecording != null) {
                            HermesButton(
                                text = "取消",
                                style = HermesButtonStyle.Text,
                                onClick = onCancelVoiceRecording,
                            )
                        }
                    }
                }
                else -> {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .onGloballyPositioned {
                                frame = it.boundsInRoot()
                                photoDrag?.composerBounds = frame
                            }.hermesFloat(p, composerShape)
                            .testTag("composer-surface"),
                    ) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .graphicsLayer {
                                    scaleX = scale
                                    scaleY = scale
                                }.composerMembrane(scheme.surfaceContainerHigh) { split.value },
                        ) {
                            // Tap and hardware submission share every queue, authorization,
                            // command-review, attachment and draft check below.
                            val capturedFiles = session.draftAttachments
                            val capturedAccess = session.accessRevision
                            val capturedSlot = session.composerSlot
                            val ownsEditor = {
                                session.accessRevision == capturedAccess &&
                                    session.composerSlot == capturedSlot &&
                                    !session.stale &&
                                    !session.directoryViewOnly &&
                                    !session.previewUnavailable &&
                                    keyboardOwnerCurrent()
                            }
                            val performComposerAction: () -> Unit = dispatch@{
                                val now = SystemClock.uptimeMillis()
                                val sendsInput = action.isDraftSubmission
                                if (sendsInput && holdUnsettledInput()) return@dispatch
                                if (!enabled ||
                                    now - lastSend < PREVENT_SECOND_SEND_MS ||
                                    session.live !== live ||
                                    queue !== session.queue ||
                                    session.composerEditor.text !== edit ||
                                    session.draftAttachments !== capturedFiles ||
                                    session.accessRevision != capturedAccess ||
                                    session.composerSlot != capturedSlot
                                ) {
                                    return@dispatch
                                }
                                val trimmed = input.trim()
                                if (sendsInput && locationSharingRoom == null) {
                                    blockedCommandNotice(trimmed)?.let {
                                        blockedNotice = it
                                        return@dispatch
                                    }
                                    if (typedCommand != null) {
                                        command(typedCommand, selected = false)
                                        return@dispatch
                                    }
                                }
                                if (action == ComposerAction.Mic) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    voiceAction?.start?.invoke()
                                    return@dispatch
                                }
                                if (sendsInput) lastSend = now
                                when (action) {
                                    ComposerAction.Queue -> actions.enqueue(input)
                                    ComposerAction.Interject -> live?.let { actions.steerInput(input, it) }
                                    ComposerAction.ImageChoice ->
                                        live?.let {
                                            reviewImages =
                                                ImageSteerRequest.capture(session, it, nativeActions?.access?.locate(session))
                                        }
                                    ComposerAction.AttachmentsQueue -> {
                                        actions.enqueue(input)
                                        dock.close()
                                    }
                                    ComposerAction.Stop -> live?.let(onStop)
                                    ComposerAction.Clear -> clearQueue = queue
                                    ComposerAction.Send -> {
                                        onSend(trimmed)
                                        dock.close()
                                    }
                                    ComposerAction.Mic -> Unit
                                }
                            }
                            ComposerInputRows(
                                inline = inline,
                                editor = {
                                    BasicTextField(
                                        state = session.composerEditor,
                                        inputTransformation = session.keyboardEdits,
                                        enabled = allowDraft && !session.directoryViewOnly && (!needsAnswer || native != null),
                                        lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = maxEditorLines),
                                        modifier =
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 8.dp)
                                                .padding(top = if (inline) 0.dp else 4.dp, bottom = 0.dp)
                                                .focusRequester(editorFocus)
                                                .keepKeyboardOrder(
                                                    session.keyboardEdits,
                                                    allowed = { ownsEditor() && allowDraft && (!needsAnswer || native != null) },
                                                    onUnsettledSend = { holdUnsettledInput() },
                                                ).historyKeys(historyPreview)
                                                .hermesExternalKeyboardShortcuts(composerFocused = editorFocused) {
                                                    if (it != ExternalShortcutAction.SendMessage ||
                                                        !editorFocused ||
                                                        session.composerEditor.composition != null
                                                    ) {
                                                        return@hermesExternalKeyboardShortcuts false
                                                    }
                                                    if (enabled &&
                                                        action.isDraftSubmission &&
                                                        keyboardSubmissionAllowed() &&
                                                        !session.stale &&
                                                        !session.directoryViewOnly &&
                                                        !session.previewUnavailable &&
                                                        session.composerSlot == capturedSlot &&
                                                        session.accessRevision == capturedAccess &&
                                                        input == session.input &&
                                                        capturedFiles === session.draftAttachments &&
                                                        session.live === live &&
                                                        running == (live != null && !live.finished) &&
                                                        SystemClock.uptimeMillis() - lastSend >= PREVENT_SECOND_SEND_MS
                                                    ) {
                                                        performComposerAction()
                                                    }
                                                    true
                                                }.onFocusChanged {
                                                    editorFocused = it.isFocused
                                                    onComposerFocusChanged?.invoke(it.isFocused)
                                                    if (it.isFocused) returnToEditor()
                                                }.pointerInput(Unit) {
                                                    awaitEachGesture {
                                                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                                        collapse++
                                                        returnToEditor()
                                                    }
                                                }.testTag("composer-text"),
                                        textStyle = inputStyle,
                                        cursorBrush = SolidColor(scheme.primary),
                                        decorator = { inner ->
                                            Box(
                                                modifier = Modifier.fillMaxWidth().heightIn(min = if (inline) 36.dp else 46.dp),
                                                contentAlignment = Alignment.CenterStart,
                                            ) {
                                                if (input.isEmpty()) {
                                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                                        if (session.directoryViewOnly) {
                                                            HermesIconGlyph(
                                                                HermesIcon.Lock,
                                                                contentDescription = null,
                                                                modifier = Modifier.padding(end = 6.dp),
                                                                tint = p.ink2,
                                                            )
                                                        }
                                                        Text(placeholder, style = inputStyle, color = p.ink2)
                                                    }
                                                }
                                                inner()
                                            }
                                        },
                                    )
                                },
                                leading = {
                                    if (showReview) {
                                        HermesIconButton(
                                            icon = if (pendingApproval) AppIconName.Shield else AppIconName.Help,
                                            contentDescription = if (pendingApproval) "收起键盘，查看审批" else "收起键盘，查看问题",
                                            onClick = onReviewPrompt,
                                        )
                                    } else if (foldQueue) {
                                        HermesIconButton(
                                            icon = AppIconName.Inbox,
                                            contentDescription = "收起键盘，查看 ${queue.entries.size} 条待发",
                                            onClick = { keyboard?.hide() },
                                        )
                                    } else if (attachmentIntake != null) {
                                        HermesIconButton(
                                            icon = AppIconName.Attach,
                                            contentDescription = if (dock.open) "收起附件面板" else "添加附件",
                                            selected = dock.open,
                                            enabled = attachmentEnabled,
                                            onClick = dock.toggle,
                                            modifier = Modifier.testTag("attachment-toggle"),
                                        )
                                    }
                                },
                                choices =
                                    if (!inline && locationSharingRoom == null && !session.directoryViewOnly && sessionChoices != null) {
                                        {
                                            androidx.compose.runtime.key(session, capturedSlot, capturedAccess) {
                                                SessionChoiceBar(sessionChoices, Modifier.fillMaxWidth(), ownsEditor)
                                            }
                                        }
                                    } else {
                                        null
                                    },
                                trailing = {
                                    if (separateStop) {
                                        ComposerStopButton(canStop) {
                                            if (live != null && session.live === live && session.canRequestStop(live)) onStop(live)
                                        }
                                    }
                                    ComposerRightActionButton(
                                        action = action,
                                        sendVoice = voiceAction?.sendFinal == true,
                                        command = typedCommand,
                                        enabled = enabled,
                                        onClick = performComposerAction,
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }

        if (attachmentIntake != null && dock.visible) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .clipToBounds()
                    .testTag("attachment-dock")
                    .heightIn(max = viewport.dockLimit)
                    .then(dock.size),
            ) {
                AttachmentPanel(
                    p = p,
                    session = session,
                    intake = attachmentIntake,
                    gesturesEnabled = dock.open,
                    photoDrag = photoDrag,
                ) { photos, initial ->
                    pages = ComposerPhotoPages(photos, initial, true)
                }
            }
        }
    }
    val viewer = pages
    if (viewer != null && attachmentIntake != null) {
        ComposerPhotoViewer(p, viewer, session, attachmentIntake) { pages = null }
    }
}

@Composable
private fun ComposerStopButton(
    enabled: Boolean,
    onClick: () -> Unit,
) {
    HermesIconButton(
        icon = AppIconName.Stop,
        contentDescription = "停止当前任务",
        enabled = enabled,
        onClick = onClick,
        modifier = Modifier.testTag("stop-current-turn"),
    )
}

@Composable
private fun ComposerRightActionButton(
    action: ComposerAction,
    enabled: Boolean,
    sendVoice: Boolean,
    command: SlashCommandSpec?,
    onClick: () -> Unit,
) {
    val actionSemantics = Modifier.testTag("composer-action")
    if (action == ComposerAction.Send && command != null) {
        HermesIconButton(
            icon = AppIconName.Check,
            contentDescription = command.command + " · " + (command.issueText ?: command.description),
            enabled = enabled,
            onClick = onClick,
            modifier = actionSemantics,
        )
        return
    }
    when (action) {
        ComposerAction.Mic ->
            HermesIconButton(
                icon = AppIconName.Mic,
                contentDescription = if (sendVoice) "语音输入，识别后自动发送" else action.label,
                enabled = enabled,
                onClick = onClick,
                modifier = actionSemantics,
            )
        ComposerAction.Stop, ComposerAction.Clear ->
            HermesIconButton(
                icon = if (action == ComposerAction.Clear) AppIconName.Trash else AppIconName.Stop,
                contentDescription = action.label,
                enabled = enabled,
                onClick = onClick,
                modifier = actionSemantics,
            )
        ComposerAction.Queue, ComposerAction.AttachmentsQueue, ComposerAction.Interject ->
            HermesButton(
                text = if (action == ComposerAction.Interject) "插话" else "排队",
                onClick = onClick,
                enabled = enabled,
                modifier = actionSemantics,
                maxLines = 2,
            )
        ComposerAction.ImageChoice ->
            HermesIconButton(
                icon = AppIconName.Photo,
                contentDescription = action.label,
                onClick = onClick,
                enabled = enabled,
                modifier = actionSemantics,
            )
        ComposerAction.Send ->
            HermesSendFab(
                onClick = onClick,
                enabled = enabled,
                contentDescription = action.label,
                modifier = actionSemantics,
            )
    }
}

@Composable
private fun VoiceRecordingCapsule(
    state: VoiceDictationState.Recording,
    onCancel: () -> Unit,
    onFinish: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val actionAccent = LocalActionAccent.current
    val reducedMotion = rememberReducedMotion()
    val clockColor = if (state.nearDurationLimit) semantic.warning else scheme.onPrimaryContainer

    Row(
        modifier =
            modifier
                .heightIn(min = 56.dp)
                .clip(CircleShape)
                .background(scheme.primaryContainer.copy(alpha = 0.72f), CircleShape)
                .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HermesButton(
            text = "取消",
            style = HermesButtonStyle.Text,
            destructive = true,
            onClick = onCancel,
        )

        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.slideToCancelActive) {
                Text(
                    text = "松手取消",
                    color = semantic.danger,
                    style = MaterialTheme.typography.labelLarge,
                )
            } else {
                VoiceWaveformIndicator(
                    amplitude = state.amplitudeNormalized,
                    reducedMotion = reducedMotion,
                    barColor = actionAccent,
                )
            }
            Text(
                text = formatVoiceDurationClock(state.elapsedSec),
                color = clockColor,
                style = MaterialTheme.typography.labelLarge.tabular(),
                fontWeight = FontWeight.SemiBold,
            )
        }

        HermesButton(
            text =
                when {
                    state.partial != null && state.sendFinal -> "完成发送"
                    state.partial != null -> "完成"
                    state.sendFinal -> "转写发送"
                    else -> "转文字"
                },
            style = HermesButtonStyle.Primary,
            onClick = onFinish,
        )
    }
}

@Composable
private fun VoiceWaveformIndicator(
    amplitude: Float,
    reducedMotion: Boolean,
    barColor: androidx.compose.ui.graphics.Color,
) {
    if (reducedMotion) {
        AppIcon(name = AppIconName.Mic, size = 18.dp, tint = barColor)
        return
    }
    val transition = rememberInfiniteTransition(label = "voiceWave")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(720), RepeatMode.Reverse),
        label = "voiceWavePhase",
    )
    val base = amplitude.coerceIn(0.18f, 1f)
    val multipliers = listOf(0.55f, 0.95f, 0.72f, 1.0f, 0.62f)
    Row(
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        multipliers.forEachIndexed { idx, factor ->
            val wave = if (idx % 2 == 0) phase else (1f - phase)
            val heightDp = (6f + 14f * base * factor * (0.45f + 0.55f * wave)).dp
            Box(
                modifier =
                    Modifier
                        .width(3.dp)
                        .height(heightDp)
                        .clip(CircleShape)
                        .background(barColor, CircleShape),
            )
        }
    }
}

@Composable
private fun VoiceFailedBanner(
    reason: String,
    canRetry: Boolean,
    onRetry: () -> Unit,
    onDiscard: () -> Unit,
) {
    val semantic = LocalHermesSemanticColors.current
    val shape = MaterialTheme.shapes.medium
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
                .clip(shape)
                .background(semantic.dangerContainer, shape)
                .padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = reason,
            color = semantic.onDangerContainer,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
        if (canRetry) {
            HermesButton(
                text = "重试",
                style = HermesButtonStyle.Text,
                onClick = onRetry,
            )
        }
        HermesButton(
            text = "丢弃",
            style = HermesButtonStyle.Text,
            destructive = true,
            onClick = onDiscard,
        )
    }
}
