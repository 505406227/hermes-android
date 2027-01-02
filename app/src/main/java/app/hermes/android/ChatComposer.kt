package app.hermes.android

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesMotionTokens
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import java.net.URI
import java.util.Locale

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

internal fun sanitizeGuideOriginLabel(originUrl: String?): String? {
    val value = originUrl?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (value.any(Char::isISOControl) || '\\' in value || value.any(Char::isWhitespace)) return null
    val candidate = if ("://" in value) value else "https://" + value.removePrefix("//")
    val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
    if (scheme !in setOf("http", "https", "ws", "wss")) return null
    val rawHost = uri.host?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val host = if (':' in rawHost && !rawHost.startsWith('[')) "[$rawHost]" else rawHost
    val normalizedHost = host.lowercase(Locale.ROOT)
    val defaultPort = if (scheme == "https" || scheme == "wss") 443 else 80
    val port = if (uri.port > 0 && uri.port != defaultPort) ":${uri.port}" else ""
    return normalizedHost + port
}

internal fun resolvePausedBarScopeLabel(
    guideProfile: String?,
    guideDisplayName: String?,
    currentChatProfile: String?,
    guideAccountIdentity: String? = null,
    currentAccountIdentity: String? = null,
    guideOriginLabel: String? = null,
): String? {
    val label = guideDisplayName?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val targetProfile = guideProfile?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val chatProfile = currentChatProfile?.trim()?.takeIf(String::isNotEmpty)
    val guideAccount = guideAccountIdentity?.trim()?.takeIf(String::isNotEmpty)
    val currentAccount = currentAccountIdentity?.trim()?.takeIf(String::isNotEmpty)
    val origin = guideOriginLabel?.trim()?.takeIf(String::isNotEmpty)
    val accountDiffers =
        if (guideAccount != null || currentAccount != null) {
            guideAccount != currentAccount
        } else {
            false
        }
    if (accountDiffers) {
        return if (origin != null) "$label · $origin" else label
    }
    return label.takeIf { chatProfile != targetProfile }
}

internal fun parseSupportedSafeWorkflowCommand(
    trimmedInput: String,
    capabilities: SlashCommandCapabilities?,
): Pair<String, String>? {
    if (capabilities == null || !capabilities.sessionAuthority) return null
    if (!trimmedInput.startsWith("/")) return null
    val cmdToken = trimmedInput.substring(1).takeWhile { !it.isWhitespace() }.lowercase(Locale.ROOT)
    if (!isSafeWorkflowDispatchName(cmdToken) || cmdToken == "moa" && !capabilities.canMoa) return null
    val supportedNormalized =
        capabilities.supportedWorkflowCommands
            .map { it.trim().removePrefix("/").lowercase(Locale.ROOT) }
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
    serverQueueUnconfirmed: Boolean = false,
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
    onUpdateVoiceSlideToCancel: ((dragUpPx: Float, thresholdPx: Float) -> Boolean)? = null,
    onRetryVoiceTranscribe: (() -> Unit)? = null,
    onDiscardVoiceFailed: (() -> Unit)? = null,
    mentionCandidates: List<BotMentionCandidate> = emptyList(),
    onConfirmWorkflowTurn: (suspend (WorkflowReview) -> Boolean)? = null,
    externalChannelLabel: String? = null,
    draftOnlyNotice: String? = null,
    keyboardOwnerCurrent: () -> Boolean = { true },
    keyboardSubmissionAllowed: () -> Boolean = { false },
    layoutVariant: ComposerLayoutVariant = ComposerLayoutVariant.UnifiedTwoRow,
    serverQueueRows: List<ServerQueueRow> = emptyList(),
    onDiscardLost: ((ServerQueueRow) -> Unit)? = null,
    onCancelServerRow: ((ServerQueueRow) -> Unit)? = null,
    detachedHold: InlineDetachedHold? = null,
    onRecheckDetachedHold: (() -> Unit)? = null,
    onInspectDetachedProgress: (() -> Unit)? = null,
    onKeepDetachedPaused: (() -> Unit)? = null,
    goalSnapshot: SessionGoalSnapshot? = null,
    goalBusy: Boolean = false,
    onPauseGoal: (() -> Unit)? = null,
    onResumeGoal: (() -> Unit)? = null,
    onDismissGoal: (() -> Unit)? = null,
    goalContinuationOwner: SessionActionOwner? = null,
    onFollowGoalContinuation: (() -> Unit)? = null,
    promptMorph: ComposerPromptMorph? = null,
    phoneAssistAccountIdentity: String? = null,
) {
    if (!allowDraft) return
    val edit = session.composerEditor.text
    val input = edit.toString()
    var editorFocused by remember(session) { mutableStateOf(false) }
    val live = session.live
    val native = live?.native
    val running = live != null && !live.finished
    val pendingApproval = live?.hasOpenApproval == true
    val pendingClarify = live?.hasOpenClarification == true
    val needsAnswer = pendingApproval || pendingClarify
    val canMutateComposer =
        allowDraft &&
            !session.previewUnavailable &&
            !session.forkQuarantined &&
            !session.directoryViewOnly &&
            session.writePolicy.canWrite &&
            draftOnlyNotice.isNullOrBlank()
    val writable = canMutateComposer && allowSend && !session.directoryViewOnly && (!needsAnswer || native != null)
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
    val attachmentEnabled = canMutateComposer && allowSend && attachmentIntake != null && session.canOpenAttachmentPanel()
    val importing = attachmentIntake?.isImporting(session) == true
    val dock = attachmentDock ?: rememberAttachmentDock(session.key, attachmentEnabled)
    var previewPages by remember(session, session.accessRevision, session.composerSlot, allowDraft) {
        mutableStateOf<ComposerPhotoPages?>(null)
    }
    var pickerPages by remember(session, session.accessRevision, session.composerSlot, canMutateComposer) {
        mutableStateOf<ComposerPhotoPages?>(null)
    }
    val canMutateNow by rememberUpdatedState(canMutateComposer)
    val composerAccess = session.accessRevision
    val composerSlot = session.composerSlot

    fun allowLiveComposerMutation(
        valid: BooleanArray? = null,
        access: Long = composerAccess,
        slot: String = composerSlot,
    ): Boolean =
        (valid == null || valid[0]) &&
            canMutateNow &&
            !session.previewUnavailable &&
            !session.forkQuarantined &&
            session.writePolicy.canWrite &&
            !session.directoryViewOnly &&
            keyboardOwnerCurrent() &&
            session.accessRevision == access &&
            session.composerSlot == slot
    var lastSend by remember(session) { mutableLongStateOf(-PREVENT_SECOND_SEND_MS) }
    var clearQueue by remember(session, session.accessRevision, session.composerSlot, canMutateComposer) {
        mutableStateOf<ComposerQueue?>(null)
    }
    var discard by remember(session, session.accessRevision, session.composerSlot, canMutateComposer) {
        mutableStateOf<ComposerCommandDraft?>(null)
    }
    var delivery by remember(session, live, runningInput, hasText) { mutableStateOf(runningInput) }
    var reviewImages by remember(session, session.accessRevision, session.composerSlot, nativeActions, canMutateComposer) {
        mutableStateOf<ImageSteerRequest?>(null)
    }
    var reviewCommand by remember(session, session.accessRevision, session.composerSlot, nativeActions, canMutateComposer) {
        mutableStateOf<WorkflowReview?>(null)
    }
    var sideDraft by remember(session, session.accessRevision, session.composerSlot, nativeActions, canMutateComposer) {
        mutableStateOf<SideAttachmentDraft?>(null)
    }
    // The prefix stays in the original persisted draft. Only this editor observes every keystroke.
    val sideInput = if (locationSharingRoom == null && (hasText || hasAttachments)) SideDestination.parse(input) else null
    val btwModeActive =
        canMutateComposer &&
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
        mutableStateOf<ComposerNotice?>(null)
    }
    var dismissedBlockedNotice by remember(blockedNotice) { mutableStateOf(false) }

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
    val keyboard = LocalSoftwareKeyboardController.current
    val imeOpen = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val prelimSeparateStop =
        running &&
            native != null &&
            runningAction(
                queue,
                hasText,
                hasAttachments || importing,
                canSteer,
                delivery,
                imageChoice = !queue.hasSources && session.draftAttachments.onlyImages() && !isGroupChat,
            ).needsSeparateStop
    val viewport =
        composerViewport(
            available = availableHeight,
            lineHeight = with(LocalDensity.current) { maxOf(23.sp.toDp(), inputStyle.lineHeight.toDp()) },
            dock = dock.extraHeight,
            modelPickerOpen = sessionChoices?.menu != null,
            needsAnswer = needsAnswer,
            compact =
                (availableHeight < 220.dp && imeOpen) ||
                    imeOpen &&
                    needsAnswer &&
                    availableHeight < 580.dp ||
                    availableHeight < 380.dp &&
                    (needsAnswer || prelimSeparateStop || queue.entries.isNotEmpty()),
            recording = voiceState is VoiceDictationState.Recording || voiceState is VoiceDictationState.Transcribing,
        )
    val inline = viewport.inline
    val maxEditorLines = viewport.lines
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
    val inlinePromptSuggestion =
        if (input.isEmpty() &&
            !hasAttachments &&
            nativeActions != null &&
            allowDraft &&
            writable &&
            !needsAnswer &&
            !btwModeActive &&
            !running &&
            !importing &&
            !dock.open &&
            !serverQueueHeld &&
            serverQueueCount == 0 &&
            sessionChoices?.menu == null &&
            historyPreview?.preview == null &&
            voiceState !is VoiceDictationState.Recording &&
            voiceState !is VoiceDictationState.Transcribing &&
            replacement == null &&
            !session.replacement.hasRecord(nativeActions.owner)
        ) {
            activeInlinePromptSuggestion(nativeActions)
        } else {
            null
        }
    val canDirectSendSuggestion = inlinePromptSuggestion != null && !editorFocused && !imeOpen
    val canUseMic =
        voiceAction != null &&
            !importing &&
            writable &&
            !running &&
            !hasText &&
            !hasAttachments &&
            !paused &&
            !btwModeActive &&
            !hasQueuedMessages &&
            !canDirectSendSuggestion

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
            canDirectSendSuggestion -> ComposerAction.Send
            canUseMic -> ComposerAction.Mic
            else -> ComposerAction.Send
        }
    val separateStop = running && native != null && action.needsSeparateStop
    // The keyboard and suggestion list are independent layers. Dismissing either never
    // mutates the draft, and the next edit or cursor move can request suggestions again.
    BackHandler(
        enabled = LocalPaneBackEnabled.current && !dock.open && (slashOverlayVisible || mentionOverlayVisible),
    ) {
        if (imeOpen && keyboard != null) keyboard.hide() else dismissedSuggestions = true
    }
    val imeCoversFeed = availableHeight < 220.dp && imeOpen
    val showReview = imeCoversFeed && needsAnswer
    val foldQueue =
        imeCoversFeed &&
            queue.entries.isNotEmpty() &&
            !serverQueueHeld &&
            serverQueueRows.isEmpty() &&
            detachedHold == null
    val pendingPromptRequests =
        promptMorph
            ?.live
            ?.takeIf { !it.finished }
            ?.promptParts
            ?.filter(Part::pendingQuestionOrApproval)
            .orEmpty()
    val activePromptIndex =
        if (pendingPromptRequests.isNotEmpty()) {
            pendingPromptRequests.indexOfFirst { it.promptSection() == promptMorph?.selected }.coerceAtLeast(0)
        } else {
            -1
        }
    val activePromptPart = if (activePromptIndex >= 0) pendingPromptRequests[activePromptIndex] else null
    var promptMinimized by remember(promptMorph?.live, activePromptPart?.promptSection()) { mutableStateOf(false) }
    val isPromptMorphed = promptMorph != null && activePromptPart != null && !promptMinimized
    LaunchedEffect(isPromptMorphed, activePromptPart?.promptSection()) {
        if (isPromptMorphed && activePromptPart is Part.Approval) {
            keyboard?.hide()
        }
    }
    var minimalSheetOpen by remember(session, layoutVariant) { mutableStateOf(false) }
    var returnedRewindKey by remember(session) { mutableStateOf<String?>(null) }
    var rewindDraftReturned by remember(session, pendingRewindRecovery) { mutableStateOf(false) }
    LaunchedEffect(session, pendingRewindRecovery, canMutateComposer) {
        val recovery = pendingRewindRecovery ?: return@LaunchedEffect
        if (!canMutateComposer ||
            session.forkQuarantined ||
            session.directoryViewOnly ||
            recovery.canCheckProgressOnly ||
            recovery.draftText.isBlank()
        ) {
            return@LaunchedEffect
        }
        if (!recovery.rewoundConfirmed || recovery.attachmentIds.isNotEmpty() || recovery.reply != null) {
            rewindDraftReturned = false
            return@LaunchedEffect
        }
        val key = "${recovery.sessionId}:${recovery.targetMessageId}:${recovery.draftText}"
        if (returnedRewindKey == key) return@LaunchedEffect
        if (returnFailedDraftToComposer(session, recovery.draftText)) {
            returnedRewindKey = key
            rewindDraftReturned = true
        }
    }
    val draftReply = queue.draftReply
    val canUseReply =
        draftReply == null ||
            (features.structuredReply && draftReply.matches(session.botProfile, session.sessionId) && !isGroupChat)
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
                ComposerAction.Mic -> canMutateComposer
                ComposerAction.Send ->
                    if (typedCommand != null) {
                        writable && !importing && !session.preparingPhonePrompt
                    } else {
                        writable &&
                            !importing &&
                            !session.preparingPhonePrompt &&
                            (hasText || hasAttachments || canDirectSendSuggestion) &&
                            live == null &&
                            session.canSubmitInDirectory()
                    }
            }
    val locale = LocalHermesLocale.current
    val placeholder =
        when (val policy = session.writePolicy) {
            is SessionWritePolicy.ReadOnly ->
                when (policy.reason) {
                    ReadOnlyReason.ExternalChannel -> {
                        val channel = policy.channelLabel ?: externalChannelLabel
                        if (channel.isNullOrBlank()) {
                            stringResource(R.string.composer_read_only_plain)
                        } else {
                            stringResource(R.string.composer_read_only_channel, locale.isolateTitle(channel))
                        }
                    }
                    ReadOnlyReason.Archived -> stringResource(R.string.composer_archived)
                    ReadOnlyReason.LegacyUnattachable -> stringResource(R.string.composer_history)
                    ReadOnlyReason.LocalArchiveOnly -> stringResource(R.string.composer_local_archive)
                    ReadOnlyReason.ProfileMissing -> stringResource(R.string.composer_missing_bot)
                }
            SessionWritePolicy.PendingSourceVerification ->
                stringResource(R.string.composer_checking_permissions)
            SessionWritePolicy.Writable ->
                when {
                    !allowSend && allowDraft -> stringResource(R.string.composer_save_draft)
                    !allowSend -> stringResource(R.string.composer_cannot_send)
                    btwModeActive -> stringResource(R.string.composer_ask_side_question)
                    running && !needsAnswer ->
                        if (delivery.delivery(canSteer, hasAttachments, queue) == RunningInput.Interject) {
                            stringResource(R.string.composer_interject_prompt)
                        } else {
                            stringResource(R.string.composer_next_message)
                        }
                    needsAnswer && native != null -> stringResource(R.string.composer_next_message)
                    pendingClarify -> stringResource(R.string.composer_awaiting_reply)
                    pendingApproval -> stringResource(R.string.composer_awaiting_approval)
                    locationSharingRoom != null -> stringResource(R.string.composer_mention_member)
                    else -> stringResource(R.string.composer_message)
                }
        }
    var frame by remember { mutableStateOf(Rect.Zero) }
    var hovering by remember { mutableStateOf(false) }
    val collapse = remember { mutableIntStateOf(0) }
    LaunchedEffect(session) {
        snapshotFlow { session.input }.collect {
            if (session.flushEditorDraft()) collapse.intValue++
        }
    }
    DisposableEffect(session) { onDispose { session.flushEditorDraft() } }
    val scale by animateFloatAsState(
        targetValue = if (hovering) 1.025f else 1f,
        animationSpec = HermesMotionTokens.spatialFastSpec(),
        label = "收回消息",
    )
    val returnToEditor by rememberUpdatedState(dock.edit)
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val isDark = scheme.surface.luminance() < 0.5f
    val composerShape = RoundedCornerShape(22.dp)
    val reduced = rememberReducedMotion()

    fun holdUnsettledInput(): Boolean {
        if (!session.keyboardEdits.awaitingInput) return false
        blockedNotice = ComposerBlock.TextUpdating
        return true
    }

    fun command(
        spec: SlashCommandSpec,
        selected: Boolean,
    ) {
        if (!allowLiveComposerMutation()) return
        if (holdUnsettledInput()) return
        if (commandDraft == null || slashCapabilities == null || onSlashCommand == null) {
            blockedNotice = ComposerBlock.StandardModeRequired
            return
        }
        if (!writable || !allowDraft || importing || session.preparingPhonePrompt || retainedReplacement) {
            blockedNotice = ComposerBlock.DraftNeedsReview
            return
        }
        val request = ComposerCommand(commandDraft, spec.checkedBy(slashCapabilities), selected)
        request.issue()?.let {
            blockedNotice = ComposerNotice.Feedback(it)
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
                    blockedNotice = ComposerBlock.QueueFailed
                }
            }
            spec.id == SlashCommandId.Steer -> {
                if (nativeActions == null || live == null) {
                    blockedNotice = ComposerBlock.CheckCurrentTask
                } else if (hasAttachments) {
                    if (session.draftAttachments.onlyImages()) {
                        reviewImages =
                            ImageSteerRequest
                                .capture(session, live, nativeActions.access.locate(session))
                                .copy(caption = request.argument)
                    } else {
                        blockedNotice = ComposerBlock.ImagesOnly
                    }
                } else {
                    blockedNotice = nativeActions.steerCommand(request)?.let { ComposerNotice.Feedback(it) }
                }
            }
            sideCommand != null -> {
                when {
                    nativeActions == null || needsAnswer -> blockedNotice = ComposerBlock.AnswerFirst
                    !nativeActions.supported.mediaInput ->
                        blockedNotice = ComposerNotice.Feedback(nativeActions.supported.unavailable)
                    sideCommand.slash && !nativeActions.reviewAvailable() -> blockedNotice = ComposerBlock.CommandAttachmentsUnavailable
                    else -> sideDraft = SideAttachmentDraft.capture(session, sideCommand)
                }
            }
            sideInput != null && !sideInput.slash -> {
                if (nativeActions == null || needsAnswer) {
                    blockedNotice = ComposerBlock.AnswerFirst
                } else {
                    nativeActions.sendSideText(sideInput)
                }
            }
            spec.id == SlashCommandId.Review -> blockedNotice = ComposerBlock.AttachmentRequired
            spec.surfaceKind == SlashSurfaceKind.WorkflowDispatch -> {
                val workflow = parseSupportedSafeWorkflowCommand(input.trim(), slashCapabilities)
                val review = workflow?.let { WorkflowReview(it.first, input, "", Api.newIdempotencyKey()) }
                val issue =
                    when {
                        nativeActions == null || !nativeActions.owner.allowed() || review == null -> ComposerBlock.CommandUnavailable
                        running || needsAnswer || queue.entries.isNotEmpty() -> ComposerBlock.TasksPending
                        nativeActions.owner.workflowRaw() != null -> ComposerBlock.CheckPreviousCommand
                        else -> review.unavailable()?.let { ComposerNotice.Feedback(it) }
                    }
                if (issue == null) reviewCommand = review else blockedNotice = issue
            }
            else -> onSlashCommand(request)
        }
    }

    val density = LocalDensity.current
    val assistService = PhoneAssistService.active
    val guideToken = assistService?.activeGuideToken
    val pauseEpoch = assistService?.guidePauseEpoch
    val showPhoneControlPausedBar =
        assistService != null && assistService.guiding && assistService.guidePaused && guideToken != null
    val showReadOnlyDraftCard =
        allowDraft && (!draftOnlyNotice.isNullOrBlank() || session.forkQuarantined || session.previewUnavailable)
    val pinPausedBarBelowPrompt =
        showPhoneControlPausedBar &&
            isPromptMorphed &&
            !showReadOnlyDraftCard &&
            session.writePolicy.canWrite &&
            voiceState !is VoiceDictationState.Recording &&
            voiceState !is VoiceDictationState.Transcribing
    var measuredPausedBarHeight by remember(showPhoneControlPausedBar, density.fontScale) { mutableStateOf(0.dp) }
    val renderPhoneControlPausedBar: @Composable (Dp, Dp) -> Unit = { topPadding, bottomPadding ->
        if (assistService != null && guideToken != null) {
            val guideSource = assistService.activeGuideSource
            val guideApi = guideSource?.account?.api
            val guideOriginLabel =
                when {
                    guideApi == null -> null
                    guideApi.phone != null -> stringResource(R.string.parity_top_this_phone)
                    else -> sanitizeGuideOriginLabel(guideApi.origin.toString())
                }
            val scopeLabel =
                resolvePausedBarScopeLabel(
                    guideProfile = guideSource?.profile,
                    guideDisplayName = guideSource?.displayName,
                    currentChatProfile = session.botProfile,
                    guideAccountIdentity = guideSource?.account?.storage?.identity,
                    currentAccountIdentity = phoneAssistAccountIdentity,
                    guideOriginLabel = guideOriginLabel,
                )
            ComposerPhoneControlPausedBar(
                reason = assistService.guidePauseReason ?: GuidePauseReason.Manual,
                scopeLabel = scopeLabel,
                onResume = { assistService.resumeGuide(guideToken, pauseEpoch) },
                onStop = { assistService.finishSession(guideToken) },
                topPadding = topPadding,
                bottomPadding = bottomPadding,
                modifier =
                    Modifier.onSizeChanged { size ->
                        measuredPausedBarHeight = with(density) { size.height.toDp() }
                    },
            )
        }
    }
    val dragging = rememberQueueCardDrag(session, actions) { hovering = it }
    val visibleBlockedNotice =
        when (val notice = blockedNotice) {
            is ComposerNotice.Feedback -> notice.text
            is ComposerBlock -> stringResource(notice.messageRes)
            null -> null
        }?.takeIf { it.isNotBlank() && !dismissedBlockedNotice }
    ComposerViewportLayout(
        viewport = viewport,
        priority = priorityNotice ?: visibleBlockedNotice,
        lastFile = session.draftAttachments.lastOrNull()?.id,
        overlay = { QueueCardPreview(p, queue, dragging, reduced) },
        details = { detailLimit ->
            if (visibleBlockedNotice != null) {
                ChatErrorToastPill(
                    text = visibleBlockedNotice,
                    tone = HermesBadgeTone.Warning,
                    onDismiss = { dismissedBlockedNotice = true },
                )
            }
            status()
            if (allowDraft && writable && !isGroupChat && !running && !needsAnswer && session.sessionId == null) {
                key(session, composerAccess, composerSlot, canMutateComposer) {
                    LegacyDraftRecovery(session)
                }
            }
            if (nativeActions != null && allowDraft && writable) {
                val panelValid = remember(session, composerAccess, composerSlot) { booleanArrayOf(true) }
                DisposableEffect(session, composerAccess, composerSlot) {
                    onDispose { panelValid[0] = false }
                }
                key(session, composerAccess, composerSlot, canMutateComposer) {
                    ReplacementPanel(nativeActions, replacement, !importing && !needsAnswer && !btwModeActive && sideCommand == null)
                }
                WorkflowReviewPanel(
                    nativeActions,
                    reviewCommand,
                    { reviewCommand = null },
                    onConfirmWorkflowTurn?.let { cb ->
                        { cmd ->
                            allowLiveComposerMutation(panelValid) && cb(cmd)
                        }
                    },
                )
                SideAttachmentPanel(nativeActions, !importing && !needsAnswer && !session.replacement.writing) {
                    if (allowLiveComposerMutation(panelValid)) {
                        sideDraft = SideAttachmentDraft.capture(session, sideCommand)
                    }
                }
                sideDraft?.let { draft ->
                    key(session, composerAccess, composerSlot, canMutateComposer) {
                        SideAttachmentDialog(nativeActions, draft, { sideDraft = null })
                    }
                }
            } else if (canMutateComposer && goalContinuationOwner != null) {
                PendingGoalContinuationHost(
                    owner = goalContinuationOwner,
                    features = features,
                    onStarted = onFollowGoalContinuation ?: {},
                    showBanner = true,
                )
            }
            reviewImages?.takeIf { allowDraft && writable }?.let { request ->
                val imgValid = remember(request, composerAccess, composerSlot) { booleanArrayOf(true) }
                DisposableEffect(request, composerAccess, composerSlot) {
                    onDispose { imgValid[0] = false }
                }
                ImageSteerDialog(
                    session,
                    request,
                    features,
                    runningInput,
                    nativeActions,
                    onQueue = {
                        if (!allowLiveComposerMutation(imgValid)) return@ImageSteerDialog
                        if (request.caption == request.input) {
                            actions.enqueue(request.input)
                            dock.close()
                        } else if (commandDraft != null &&
                            typedCommand?.id == SlashCommandId.Steer &&
                            nativeActions?.queueCommand(ComposerCommand(commandDraft, typedCommand, selected = false)) == true
                        ) {
                            dock.close()
                        } else {
                            blockedNotice = ComposerBlock.TaskOrDraftChanged
                        }
                    },
                    dismiss = { reviewImages = null },
                )
            }
            if (queue.steering?.keptDraft == true) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(bottom = 6.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(scheme.surfaceContainerLow, RoundedCornerShape(14.dp))
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                ) {
                    Text(
                        text = stringResource(R.string.composer_checking_image),
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (canMutateComposer &&
                pendingRewindRecovery != null &&
                onRestorePendingRewind != null &&
                onDismissPendingRewind != null
            ) {
                val rewindAccess = session.accessRevision
                val rewindSlot = session.composerSlot
                val rewindValid =
                    remember(pendingRewindRecovery, rewindAccess, rewindSlot) { booleanArrayOf(true) }
                DisposableEffect(pendingRewindRecovery, rewindAccess, rewindSlot) {
                    onDispose { rewindValid[0] = false }
                }
                PendingRewindRecoveryBanner(
                    recovery = pendingRewindRecovery,
                    onRestoreDraft = {
                        if (allowLiveComposerMutation(rewindValid, rewindAccess, rewindSlot)) {
                            onRestorePendingRewind()
                        }
                    },
                    onBringBackDraftOnly =
                        onBringBackPendingRewindDraft?.let { cb ->
                            {
                                if (allowLiveComposerMutation(rewindValid, rewindAccess, rewindSlot)) cb()
                            }
                        },
                    onCheckProgress =
                        onCheckPendingRewindProgress?.let { cb ->
                            {
                                if (allowLiveComposerMutation(rewindValid, rewindAccess, rewindSlot)) cb()
                            }
                        },
                    onDismiss = {
                        if (allowLiveComposerMutation(rewindValid, rewindAccess, rewindSlot)) {
                            onDismissPendingRewind()
                        }
                    },
                    draftReturnedToComposer = rewindDraftReturned,
                )
            }

            if (canMutateComposer && voiceState is VoiceDictationState.Failed) {
                val voiceAccess = session.accessRevision
                val voiceSlot = session.composerSlot
                val voiceValid =
                    remember(voiceState, voiceAccess, voiceSlot) { booleanArrayOf(true) }
                DisposableEffect(voiceState, voiceAccess, voiceSlot) {
                    onDispose { voiceValid[0] = false }
                }
                VoiceFailedBanner(
                    reason = voiceState.shortReason,
                    recoverableTranscript = voiceState.recoverableTranscript,
                    canRetry = voiceState.canRetry && onRetryVoiceTranscribe != null,
                    onRetry = {
                        if (allowLiveComposerMutation(voiceValid, voiceAccess, voiceSlot)) {
                            onRetryVoiceTranscribe?.invoke()
                        }
                    },
                    onDiscard = {
                        if (allowLiveComposerMutation(voiceValid, voiceAccess, voiceSlot)) {
                            onDiscardVoiceFailed?.invoke()
                        }
                    },
                )
            }

            if (canMutateComposer) {
                val goalAccess = session.accessRevision
                val goalSlot = session.composerSlot
                val goalValid =
                    remember(
                        goalSnapshot?.epoch,
                        goalSnapshot?.revision,
                        goalSnapshot?.goal?.status,
                        goalAccess,
                        goalSlot,
                    ) { booleanArrayOf(true) }
                DisposableEffect(
                    goalSnapshot?.epoch,
                    goalSnapshot?.revision,
                    goalSnapshot?.goal?.status,
                    goalAccess,
                    goalSlot,
                ) {
                    onDispose { goalValid[0] = false }
                }
                ComposerGoalStrip(
                    snapshot = goalSnapshot,
                    onPause =
                        onPauseGoal?.let { cb ->
                            {
                                if (allowLiveComposerMutation(goalValid, goalAccess, goalSlot)) cb()
                            }
                        },
                    onResume =
                        onResumeGoal?.let { cb ->
                            {
                                if (allowLiveComposerMutation(goalValid, goalAccess, goalSlot)) cb()
                            }
                        },
                    onDismiss =
                        onDismissGoal?.let { cb ->
                            {
                                if (allowLiveComposerMutation(goalValid, goalAccess, goalSlot)) cb()
                            }
                        },
                    busy = goalBusy,
                )
            }

            if (promptMorph != null && activePromptPart != null && promptMinimized) {
                ComposerPromptMinimizedBar(
                    live = promptMorph.live,
                    part = activePromptPart,
                    requestCount = pendingPromptRequests.size,
                    onExpand = { promptMinimized = false },
                )
            }

            if (showPhoneControlPausedBar && !pinPausedBarBelowPrompt) {
                renderPhoneControlPausedBar(0.dp, 6.dp)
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
                        stringResource(
                            if (interject) R.string.composer_interject_impact else R.string.composer_queued_impact,
                        ),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    HermesButton(
                        text =
                            stringResource(
                                if (interject) R.string.composer_switch_to_queue else R.string.composer_switch_to_interject,
                            ),
                        onClick = { delivery = if (interject) RunningInput.Queue else RunningInput.Interject },
                        style = HermesButtonStyle.Text,
                    )
                }
            }
            if (btwModeActive) {
                val btwAccess = session.accessRevision
                val btwSlot = session.composerSlot
                val btwValid = remember(session, btwAccess, btwSlot, btwModeActive) { booleanArrayOf(true) }
                DisposableEffect(session, btwAccess, btwSlot, btwModeActive) {
                    onDispose { btwValid[0] = false }
                }
                BtwModeComposerBanner(
                    onCancel = {
                        if (allowLiveComposerMutation(btwValid, btwAccess, btwSlot)) {
                            val draft = session.input.trimStart()
                            if (SideDestination.parse(draft) == SideDestination.Question) {
                                session.input = draft.drop(SideDestination.Question.prefix.length).trimStart()
                            }
                        }
                    },
                )
            }

            clearQueue?.let { captured ->
                val reviewedAccess = session.accessRevision
                val reviewedSlot = session.composerSlot
                val dialogValid = remember(captured) { booleanArrayOf(true) }
                DisposableEffect(captured) { onDispose { dialogValid[0] = false } }
                val queueChangedText = stringResource(R.string.composer_queue_changed)
                val retainedText = stringResource(composerRetainedDraftRes(captured.awaitingReview))
                HermesConfirmDialog(
                    title = stringResource(R.string.composer_clear_paused_queue),
                    impact =
                        stringResource(
                            R.string.composer_clear_paused_impact,
                            locale.isolateTitle(captured.clearableCount.toString()),
                            retainedText,
                        ),
                    confirmLabel = stringResource(R.string.composer_confirm_clear),
                    cancelLabel = stringResource(R.string.parity_action_cancel),
                    destructive = true,
                    onConfirm = {
                        if (dialogValid[0] &&
                            canMutateNow &&
                            keyboardOwnerCurrent() &&
                            !session.previewUnavailable &&
                            !session.directoryViewOnly &&
                            !session.forkQuarantined &&
                            session.writePolicy.canWrite &&
                            session.accessRevision == reviewedAccess &&
                            session.composerSlot == reviewedSlot &&
                            session.queue == captured
                        ) {
                            if (!session.clearPausedQueue(captured)) session.queueNotice = queueChangedText
                        }
                        clearQueue = null
                    },
                    onDismiss = { clearQueue = null },
                )
            }

            discard?.let { reviewed ->
                val reviewedAccess = session.accessRevision
                val reviewedSlot = session.composerSlot
                val reviewedQueue = reviewed.queue
                val dialogValid = remember(reviewed) { booleanArrayOf(true) }
                DisposableEffect(reviewed) { onDispose { dialogValid[0] = false } }
                val clearFailedText = stringResource(R.string.composer_clear_failed)
                HermesConfirmDialog(
                    title = stringResource(R.string.composer_clear_waiting),
                    impact =
                        stringResource(
                            R.string.composer_clear_waiting_impact,
                            locale.isolateTitle(reviewed.queue.clearableCount.toString()),
                        ),
                    confirmLabel = stringResource(R.string.composer_confirm_clear),
                    cancelLabel = stringResource(R.string.parity_action_cancel),
                    destructive = true,
                    onConfirm = {
                        if (dialogValid[0] &&
                            canMutateNow &&
                            keyboardOwnerCurrent() &&
                            !session.previewUnavailable &&
                            !session.directoryViewOnly &&
                            !session.forkQuarantined &&
                            session.writePolicy.canWrite &&
                            session.accessRevision == reviewedAccess &&
                            session.composerSlot == reviewedSlot &&
                            session.queue === reviewedQueue
                        ) {
                            if (!reviewed.discardWaiting()) session.queueNotice = clearFailedText
                        }
                        discard = null
                    },
                    onDismiss = { discard = null },
                )
            }
            if (slashOverlayVisible && slashCapabilities != null) {
                val slashValid = remember(session, composerAccess, composerSlot) { booleanArrayOf(true) }
                DisposableEffect(session, composerAccess, composerSlot) {
                    onDispose { slashValid[0] = false }
                }
                SlashCommandOverlay(
                    input = input,
                    capabilities = slashCapabilities,
                    onSelect = { spec ->
                        if (allowLiveComposerMutation(slashValid)) command(spec, selected = true)
                    },
                    modifier = Modifier.heightIn(max = detailLimit).zIndex(2f),
                )
            } else if (mentionOverlayVisible) {
                val mentionValid = remember(session, composerAccess, composerSlot, edit) { booleanArrayOf(true) }
                DisposableEffect(session, composerAccess, composerSlot, edit) {
                    onDispose { mentionValid[0] = false }
                }
                BotMentionOverlay(
                    input = input,
                    candidates = mentionCandidates,
                    onSelect = { match, candidate ->
                        if (allowLiveComposerMutation(mentionValid) && session.composerEditor.text === edit) {
                            session.input = applyBotMentionSelection(input, match, candidate)
                        }
                    },
                    cursorIndex = mentionCursorIndex,
                    modifier = Modifier.zIndex(2f),
                )
            } else if (!foldQueue && canMutateComposer) {
                val queueValid = remember(session, composerAccess, composerSlot) { booleanArrayOf(true) }
                DisposableEffect(session, composerAccess, composerSlot) {
                    onDispose { queueValid[0] = false }
                }
                val guardedActions =
                    remember(actions, session, composerAccess, composerSlot, canMutateComposer) {
                        ComposerQueueActions(
                            enqueue = { text -> if (allowLiveComposerMutation(queueValid)) actions.enqueue(text) },
                            steerInput = { text, turn -> if (allowLiveComposerMutation(queueValid)) actions.steerInput(text, turn) },
                            resume = { id -> if (allowLiveComposerMutation(queueValid)) actions.resume(id) },
                            move = { a, b -> if (allowLiveComposerMutation(queueValid)) actions.move(a, b) },
                            edit = { id, text -> if (allowLiveComposerMutation(queueValid)) actions.edit(id, text) },
                            remove = { id -> if (allowLiveComposerMutation(queueValid)) actions.remove(id) },
                            toComposer = { id -> if (allowLiveComposerMutation(queueValid)) actions.toComposer(id) },
                            steerCard = { id, turn -> if (allowLiveComposerMutation(queueValid)) actions.steerCard(id, turn) },
                            dragging = actions.dragging,
                            reviewed = { id -> if (allowLiveComposerMutation(queueValid)) actions.reviewed(id) },
                        )
                    }
                QueueCards(
                    p = p,
                    queue = queue,
                    resumeId = if (writable) session.resumableQueueHead()?.id else null,
                    actions = guardedActions,
                    live = live,
                    composerBounds = frame,
                    drag = dragging,
                    collapseSignal = collapse,
                    canSteer = canSteer,
                    serverQueueHeld = serverQueueHeld,
                    serverQueueCount = serverQueueCount,
                    serverQueueUnconfirmed = serverQueueUnconfirmed,
                    serverQueueResuming = serverQueueResuming,
                    serverQueueError = serverQueueError,
                    onResumeServerQueue =
                        onResumeServerQueue?.let { cb ->
                            {
                                if (allowLiveComposerMutation(queueValid)) cb()
                            }
                        },
                    serverQueueRows = serverQueueRows,
                    onDiscardLost =
                        onDiscardLost?.let { cb ->
                            { id ->
                                if (allowLiveComposerMutation(queueValid)) cb(id)
                            }
                        },
                    onCancelServerRow =
                        onCancelServerRow?.let { cb ->
                            { id ->
                                if (allowLiveComposerMutation(queueValid)) cb(id)
                            }
                        },
                    detachedHold = detachedHold,
                    onRecheckDetachedHold =
                        onRecheckDetachedHold?.let { cb ->
                            {
                                if (allowLiveComposerMutation(queueValid)) cb()
                            }
                        },
                    onInspectDetachedProgress =
                        onInspectDetachedProgress?.let { cb ->
                            {
                                if (allowLiveComposerMutation(queueValid)) cb()
                            }
                        },
                    onKeepDetachedPaused =
                        onKeepDetachedPaused?.let { cb ->
                            {
                                if (allowLiveComposerMutation(queueValid)) cb()
                            }
                        },
                    modifier = Modifier.heightIn(max = detailLimit),
                )
            }

            session.pendingInquiry?.let { request ->
                if (canMutateComposer && onInsertInquiry != null && request.profile == session.botProfile) {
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
                        if (canMutateComposer) {
                            val inquiryAccess = session.accessRevision
                            val inquirySlot = session.composerSlot
                            val inquiryValid = remember(request, inquiryAccess, inquirySlot) { booleanArrayOf(true) }
                            DisposableEffect(request, inquiryAccess, inquirySlot) {
                                onDispose { inquiryValid[0] = false }
                            }
                            TextButton(
                                onClick = {
                                    if (inquiryValid[0] &&
                                        canMutateNow &&
                                        keyboardOwnerCurrent() &&
                                        !session.previewUnavailable &&
                                        !session.directoryViewOnly &&
                                        !session.forkQuarantined &&
                                        session.writePolicy.canWrite &&
                                        session.accessRevision == inquiryAccess &&
                                        session.composerSlot == inquirySlot &&
                                        session.pendingInquiry == request
                                    ) {
                                        onInsertInquiry(request)
                                    }
                                },
                                enabled = canMutateComposer && allowSend && !running,
                            ) {
                                Text(stringResource(R.string.composer_insert_question))
                            }
                            TextButton(
                                onClick = {
                                    if (inquiryValid[0] &&
                                        canMutateNow &&
                                        keyboardOwnerCurrent() &&
                                        !session.previewUnavailable &&
                                        !session.directoryViewOnly &&
                                        !session.forkQuarantined &&
                                        session.writePolicy.canWrite &&
                                        session.accessRevision == inquiryAccess &&
                                        session.composerSlot == inquirySlot &&
                                        session.pendingInquiry == request
                                    ) {
                                        session.pendingInquiry = null
                                    }
                                },
                                enabled = canMutateComposer,
                            ) {
                                Text(stringResource(R.string.parity_action_cancel))
                            }
                        }
                    }
                }
            }
            if (canMutateComposer && references != null && queue.draftReferences != null) {
                val refValid = remember(session, composerAccess, composerSlot) { booleanArrayOf(true) }
                DisposableEffect(session, composerAccess, composerSlot) {
                    onDispose { refValid[0] = false }
                }
                key(session, composerAccess, composerSlot, canMutateComposer) {
                    ReferenceDraftBar(references, canMutate = { allowLiveComposerMutation(refValid) })
                }
            }
            if (draftReply != null && canMutateComposer && !isGroupChat) {
                val replyValid = remember(session, composerAccess, composerSlot, draftReply) { booleanArrayOf(true) }
                DisposableEffect(session, composerAccess, composerSlot, draftReply) {
                    onDispose { replyValid[0] = false }
                }
                key(session, composerAccess, composerSlot, canMutateComposer) {
                    ReplyHeader(
                        draftReply.message,
                        session,
                        { msg ->
                            if (replyValid[0] &&
                                !session.forkQuarantined &&
                                keyboardOwnerCurrent() &&
                                session.accessRevision == composerAccess &&
                                session.composerSlot == composerSlot
                            ) {
                                onReplyJump(msg)
                            }
                        },
                        draftReply,
                        features,
                        canMutate = { allowLiveComposerMutation(replyValid) },
                    )
                }
            }
            if (allowDraft &&
                hasAttachments &&
                attachmentIntake != null &&
                voiceState !is VoiceDictationState.Recording &&
                voiceState !is VoiceDictationState.Transcribing
            ) {
                AttachmentTray(
                    p,
                    session,
                    attachmentIntake,
                    allowRemove = canMutateComposer,
                    keyboardOwnerCurrent = keyboardOwnerCurrent,
                ) { photos, initial ->
                    previewPages = ComposerPhotoPages(photos, initial, false)
                }
            }
        },
    ) {
        Column(Modifier.fillMaxWidth().padding(bottom = if (inline) 4.dp else 8.dp)) {
            when {
                showReadOnlyDraftCard || !session.writePolicy.canWrite -> {
                    val stripShape = RoundedCornerShape(16.dp)
                    val showText = allowDraft && input.isNotBlank()
                    // Keep recovery actions reachable and the draft selectable through the final line.
                    val scroll = remember(session, session.accessRevision, session.historySessionId, input) { ScrollState(0) }
                    val cardHeight = maxOf(HandTarget, viewport.height - HandTarget)
                    val (icon, label) =
                        if (showReadOnlyDraftCard) {
                            HermesIcon.Info to
                                stringResource(
                                    if (showText) R.string.composer_local_draft else R.string.composer_select_chat_again,
                                )
                        } else {
                            when (val policy = session.writePolicy) {
                                is SessionWritePolicy.ReadOnly ->
                                    when (policy.reason) {
                                        ReadOnlyReason.ExternalChannel -> {
                                            val channel =
                                                policy.channelLabel
                                                    ?: externalChannelLabel?.takeIf(String::isNotBlank)
                                            val name =
                                                channel?.let(locale::isolateTitle)
                                                    ?: stringResource(R.string.composer_external_channel)
                                            HermesIcon.Lock to stringResource(R.string.composer_read_only_chat, name)
                                        }
                                        ReadOnlyReason.Archived ->
                                            HermesIcon.Lock to stringResource(R.string.composer_archived_chat)
                                        ReadOnlyReason.LegacyUnattachable ->
                                            HermesIcon.Info to stringResource(R.string.composer_legacy_chat)
                                        ReadOnlyReason.LocalArchiveOnly ->
                                            HermesIcon.Info to stringResource(R.string.composer_local_archive_chat)
                                        ReadOnlyReason.ProfileMissing ->
                                            HermesIcon.Info to stringResource(R.string.composer_missing_bot_identity)
                                    }
                                SessionWritePolicy.PendingSourceVerification ->
                                    HermesIcon.Info to stringResource(R.string.composer_checking_access)
                                SessionWritePolicy.Writable -> HermesIcon.Lock to ""
                            }
                        }
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = HandTarget, max = cardHeight)
                                .onGloballyPositioned {
                                    frame = it.boundsInRoot()
                                    photoDrag?.composerBounds = frame
                                }.clip(stripShape)
                                .background(scheme.surfaceContainerLow, stripShape)
                                .border(0.5.dp, scheme.outlineVariant.copy(alpha = 0.55f), stripShape)
                                .testTag("composer-surface")
                                .verticalScroll(scroll)
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            HermesIconGlyph(
                                icon,
                                contentDescription = null,
                                size = 16.dp,
                                tint = scheme.onSurfaceVariant,
                            )
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                                maxLines = if (showReadOnlyDraftCard) Int.MAX_VALUE else 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (showText) {
                            SelectionContainer {
                                Text(
                                    text = input,
                                    modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(scheme.surface)
                                            .padding(horizontal = 10.dp, vertical = 8.dp)
                                            .testTag("composer-readonly-draft"),
                                    style = inputStyle,
                                    color = scheme.onSurface,
                                )
                            }
                        }
                        val queuedTexts = queue.entries.mapNotNull { it.text.takeIf(String::isNotBlank) }
                        if (allowDraft && queuedTexts.isNotEmpty()) {
                            Column(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(scheme.surface)
                                        .padding(horizontal = 10.dp, vertical = 8.dp)
                                        .testTag("composer-readonly-queue"),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.composer_read_only_queue),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSurfaceVariant,
                                )
                                SelectionContainer {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        queuedTexts.forEach { queuedText ->
                                            Text(
                                                text = queuedText,
                                                style = inputStyle,
                                                color = scheme.onSurface,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                voiceState is VoiceDictationState.Recording -> {
                    Column(Modifier.fillMaxWidth()) {
                        voiceState.partial?.let { transcript ->
                            Text(
                                text = transcript.ifBlank { stringResource(R.string.composer_live_transcript) },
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
                        val voiceRecValid = remember(session, composerAccess, composerSlot, voiceState) { booleanArrayOf(true) }
                        DisposableEffect(session, composerAccess, composerSlot, voiceState) {
                            onDispose { voiceRecValid[0] = false }
                        }
                        val voiceGestureValid = remember(session, composerAccess, composerSlot) { booleanArrayOf(true) }
                        DisposableEffect(session, composerAccess, composerSlot) {
                            onDispose { voiceGestureValid[0] = false }
                        }
                        // Exclude voiceState so 120ms amplitude/elapsed ticks do not abort an active drag.
                        val slideGestureKey =
                            remember(session, composerAccess, composerSlot, onUpdateVoiceSlideToCancel != null) { Any() }
                        VoiceRecordingCapsule(
                            state = voiceState,
                            onCancel = {
                                if (voiceRecValid[0] &&
                                    keyboardOwnerCurrent() &&
                                    session.accessRevision == composerAccess &&
                                    session.composerSlot == composerSlot
                                ) {
                                    onCancelVoiceRecording?.invoke()
                                }
                            },
                            onFinish = {
                                if (allowLiveComposerMutation(voiceRecValid)) onFinishVoiceRecording?.invoke()
                            },
                            onUpdateSlideToCancel = onUpdateVoiceSlideToCancel,
                            isGestureValid = {
                                voiceGestureValid[0] &&
                                    keyboardOwnerCurrent() &&
                                    session.accessRevision == composerAccess &&
                                    session.composerSlot == composerSlot
                            },
                            gestureKey = slideGestureKey,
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
                voiceState is VoiceDictationState.Transcribing -> {
                    val capsuleShape = RoundedCornerShape(22.dp)
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp)
                                .clip(capsuleShape)
                                .background(scheme.surfaceContainerHigh, capsuleShape)
                                .padding(horizontal = 16.dp)
                                .testTag("composer-surface"),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.composer_transcribing),
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (onCancelVoiceRecording != null) {
                            val transcribingValid = remember(session, composerAccess, composerSlot, voiceState) { booleanArrayOf(true) }
                            DisposableEffect(session, composerAccess, composerSlot, voiceState) {
                                onDispose { transcribingValid[0] = false }
                            }
                            HermesButton(
                                text = stringResource(R.string.parity_action_cancel),
                                style = HermesButtonStyle.Text,
                                onClick = {
                                    if (transcribingValid[0] &&
                                        keyboardOwnerCurrent() &&
                                        session.accessRevision == composerAccess &&
                                        session.composerSlot == composerSlot
                                    ) {
                                        onCancelVoiceRecording()
                                    }
                                },
                            )
                        }
                    }
                }
                else -> {
                    val showChoiceControls =
                        locationSharingRoom == null && !session.directoryViewOnly && sessionChoices != null
                    val singleRowCard =
                        inline ||
                            layoutVariant == ComposerLayoutVariant.CompactWithFooterStrip ||
                            layoutVariant == ComposerLayoutVariant.MinimalWithSheet
                    val morphBorderColor by animateColorAsState(
                        targetValue =
                            when {
                                isPromptMorphed && activePromptPart is Part.Approval -> semantic.warning.copy(alpha = 0.72f)
                                isPromptMorphed && activePromptPart is Part.Clarify -> scheme.primary.copy(alpha = 0.55f)
                                else -> scheme.outlineVariant.copy(alpha = 0.45f)
                            },
                        animationSpec = if (reduced) snap() else tween(180),
                        label = "composerMorphBorder",
                    )
                    val morphBorderWidth = if (isPromptMorphed) 1.25.dp else 0.75.dp
                    val morphTargetKey =
                        if (isPromptMorphed && activePromptPart != null) {
                            "prompt:${activePromptPart.promptSection()}"
                        } else {
                            "composer:${layoutVariant.name}"
                        }
                    val capturedFiles = session.draftAttachments
                    val capturedAccess = session.accessRevision
                    val capturedSlot = session.composerSlot
                    val ownsEditor = {
                        canMutateNow &&
                            !session.forkQuarantined &&
                            session.writePolicy.canWrite &&
                            session.accessRevision == capturedAccess &&
                            session.composerSlot == capturedSlot &&
                            !session.stale &&
                            !session.directoryViewOnly &&
                            !session.previewUnavailable &&
                            keyboardOwnerCurrent()
                    }
                    Column(Modifier.fillMaxWidth()) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .onGloballyPositioned {
                                    frame = it.boundsInRoot()
                                    photoDrag?.composerBounds = frame
                                }.graphicsLayer {
                                    scaleX = scale
                                    scaleY = scale
                                    shadowElevation = if (isDark) 0f else 1.dp.toPx()
                                    shape = composerShape
                                    clip = true
                                    ambientShadowColor = p.shadow.copy(alpha = 0.16f)
                                    spotShadowColor = p.shadow.copy(alpha = 0.22f)
                                }.background(scheme.surfaceContainerHigh, composerShape)
                                .border(morphBorderWidth, morphBorderColor, composerShape)
                                .testTag("composer-surface"),
                        ) {
                            val morphSizeSpec: FiniteAnimationSpec<IntSize> =
                                if (reduced) snap() else HermesMotionTokens.spatialDefaultSpec()
                            AnimatedContent(
                                targetState = morphTargetKey,
                                transitionSpec = {
                                    val fade =
                                        if (reduced) {
                                            fadeIn(snap()) togetherWith fadeOut(snap())
                                        } else {
                                            fadeIn(tween(170)) togetherWith fadeOut(tween(120))
                                        }
                                    fade.using(
                                        SizeTransform(
                                            clip = true,
                                            sizeAnimationSpec = { _, _ -> morphSizeSpec },
                                        ),
                                    )
                                },
                                label = "composerSurfaceMorph",
                            ) { targetKey ->
                                if (targetKey.startsWith("prompt:") && promptMorph != null && activePromptPart != null) {
                                    val desiredMax =
                                        if (availableHeight != Dp.Infinity) {
                                            (availableHeight * 0.78f).coerceAtLeast(180.dp)
                                        } else {
                                            520.dp
                                        }
                                    val actualPausedBarReserve =
                                        if (showPhoneControlPausedBar) {
                                            val fallback = if (density.fontScale >= 1.35f) 168.dp else 72.dp
                                            if (measuredPausedBarHeight > 0.dp) {
                                                measuredPausedBarHeight + 4.dp
                                            } else {
                                                fallback
                                            }
                                        } else {
                                            0.dp
                                        }
                                    val availableForPrompt =
                                        if (showPhoneControlPausedBar) {
                                            (viewport.height - 8.dp - actualPausedBarReserve).coerceAtLeast(0.dp)
                                        } else {
                                            (viewport.height - 8.dp).coerceAtLeast(0.dp)
                                        }
                                    val morphHeightLimit = minOf(desiredMax, availableForPrompt)
                                    ComposerPromptMorphBody(
                                        p = p,
                                        morph = promptMorph,
                                        requests = pendingPromptRequests,
                                        activeIndex = activePromptIndex,
                                        maxHeight = morphHeightLimit,
                                        onMinimize = {
                                            promptMinimized = true
                                            keyboard?.hide()
                                        },
                                    )
                                } else {
                                    Column(Modifier.fillMaxWidth()) {
                                        // Tap and hardware submission share every queue, authorization,
                                        // command-review, attachment and draft check below.
                                        val performComposerAction: () -> Unit = dispatch@{
                                            val now = SystemClock.uptimeMillis()
                                            val sendsInput = action.isDraftSubmission
                                            val mutatesComposer = action != ComposerAction.Stop
                                            if (mutatesComposer &&
                                                (
                                                    !canMutateNow ||
                                                        session.forkQuarantined ||
                                                        session.previewUnavailable ||
                                                        !session.writePolicy.canWrite ||
                                                        session.directoryViewOnly ||
                                                        !keyboardOwnerCurrent()
                                                )
                                            ) {
                                                return@dispatch
                                            }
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
                                                    blockedNotice = ComposerNotice.Feedback(it)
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
                                                    if (canDirectSendSuggestion && nativeActions != null) {
                                                        val currentSug = activeInlinePromptSuggestion(nativeActions)
                                                        if (currentSug != null) {
                                                            val (candidate, suggestionText) = currentSug
                                                            if (session.fillSuggestion(candidate, suggestionText)) {
                                                                if (session.suggestion === candidate) session.suggestion = null
                                                                candidate.close()
                                                                onSend(suggestionText.trim())
                                                                dock.close()
                                                            }
                                                        }
                                                    } else {
                                                        onSend(trimmed)
                                                        dock.close()
                                                    }
                                                }
                                                ComposerAction.Mic -> Unit
                                            }
                                        }
                                        ComposerInputRows(
                                            inline = singleRowCard,
                                            editor = {
                                                BasicTextField(
                                                    state = session.composerEditor,
                                                    inputTransformation = session.keyboardEdits,
                                                    enabled =
                                                        canMutateComposer &&
                                                            !session.directoryViewOnly &&
                                                            (!needsAnswer || native != null),
                                                    lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = maxEditorLines),
                                                    modifier =
                                                        Modifier
                                                            .fillMaxWidth()
                                                            .padding(horizontal = if (singleRowCard) 6.dp else 10.dp)
                                                            .padding(
                                                                top = if (singleRowCard) 2.dp else 8.dp,
                                                                bottom = 2.dp,
                                                            ).focusRequester(editorFocus)
                                                            .keepKeyboardOrder(
                                                                session.keyboardEdits,
                                                                allowed = {
                                                                    ownsEditor() && allowDraft && (!needsAnswer || native != null)
                                                                },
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
                                                                    canMutateNow &&
                                                                    !session.forkQuarantined &&
                                                                    session.writePolicy.canWrite &&
                                                                    keyboardOwnerCurrent() &&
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
                                                                    awaitFirstDown(
                                                                        requireUnconsumed = false,
                                                                        pass = PointerEventPass.Initial,
                                                                    )
                                                                    collapse.intValue++
                                                                    returnToEditor()
                                                                }
                                                            }.testTag("composer-text"),
                                                    textStyle = inputStyle,
                                                    cursorBrush = SolidColor(scheme.primary),
                                                    decorator = { inner ->
                                                        val minEditorHeight = if (singleRowCard) 36.dp else 28.dp
                                                        val activeSuggestion = if (input.isEmpty()) inlinePromptSuggestion else null
                                                        val showFillPill = activeSuggestion != null && (editorFocused || imeOpen)
                                                        val showHistoryTrail =
                                                            input.isNotEmpty() &&
                                                                historyPreview?.preview != null &&
                                                                historyPreview.current()
                                                        Box(
                                                            modifier = Modifier.fillMaxWidth().heightIn(min = minEditorHeight),
                                                            contentAlignment = Alignment.CenterStart,
                                                        ) {
                                                            if (input.isEmpty()) {
                                                                if (activeSuggestion != null) {
                                                                    Row(
                                                                        modifier = Modifier.fillMaxWidth(),
                                                                        verticalAlignment = Alignment.CenterVertically,
                                                                    ) {
                                                                        Text(
                                                                            text = activeSuggestion.second,
                                                                            style = inputStyle,
                                                                            color = p.ink2.copy(alpha = 0.72f),
                                                                            maxLines = 2,
                                                                            overflow = TextOverflow.Ellipsis,
                                                                            modifier = Modifier.weight(1f, fill = false),
                                                                        )
                                                                        if (showFillPill) {
                                                                            Spacer(Modifier.width(6.dp))
                                                                            Text(
                                                                                text =
                                                                                    stringResource(
                                                                                        R.string.composer_suggestion_fill,
                                                                                    ),
                                                                                style = MaterialTheme.typography.labelSmall,
                                                                                color = Color.Transparent,
                                                                                maxLines = 1,
                                                                                modifier =
                                                                                    Modifier
                                                                                        .clearAndSetSemantics {}
                                                                                        .padding(
                                                                                            horizontal = 7.dp,
                                                                                            vertical = 2.dp,
                                                                                        ),
                                                                            )
                                                                        }
                                                                    }
                                                                } else {
                                                                    Text(placeholder, style = inputStyle, color = p.ink2)
                                                                }
                                                            }
                                                            Box(
                                                                modifier =
                                                                    Modifier
                                                                        .fillMaxWidth()
                                                                        .padding(end = if (showHistoryTrail) 134.dp else 0.dp),
                                                            ) {
                                                                inner()
                                                            }
                                                            // Rendered after inner() so only the pill rect intercepts taps.
                                                            if (activeSuggestion != null && showFillPill && nativeActions != null) {
                                                                Row(
                                                                    modifier = Modifier.fillMaxWidth(),
                                                                    verticalAlignment = Alignment.CenterVertically,
                                                                ) {
                                                                    Text(
                                                                        text = activeSuggestion.second,
                                                                        style = inputStyle,
                                                                        color = Color.Transparent,
                                                                        maxLines = 2,
                                                                        overflow = TextOverflow.Ellipsis,
                                                                        modifier =
                                                                            Modifier
                                                                                .weight(1f, fill = false)
                                                                                .clearAndSetSemantics {},
                                                                    )
                                                                    Spacer(Modifier.width(6.dp))
                                                                    InlinePromptSuggestionFillPill(
                                                                        actions = nativeActions,
                                                                        candidate = activeSuggestion.first,
                                                                        text = activeSuggestion.second,
                                                                        editorFocus = editorFocus,
                                                                    )
                                                                }
                                                            } else if (showHistoryTrail && historyPreview != null) {
                                                                Box(modifier = Modifier.align(Alignment.CenterEnd)) {
                                                                    InlineHistoryCompletionChip(preview = historyPreview)
                                                                }
                                                            }
                                                        }
                                                    },
                                                )
                                            },
                                            leading = {
                                                if (showReview) {
                                                    HermesIconButton(
                                                        icon = if (pendingApproval) AppIconName.Shield else AppIconName.Help,
                                                        contentDescription =
                                                            stringResource(
                                                                composerReviewDescriptionRes(pendingApproval),
                                                            ),
                                                        onClick = {
                                                            promptMinimized = false
                                                            onReviewPrompt()
                                                        },
                                                    )
                                                } else if (foldQueue) {
                                                    HermesIconButton(
                                                        icon = AppIconName.Inbox,
                                                        contentDescription =
                                                            stringResource(
                                                                R.string.composer_queue_cd,
                                                                locale.isolateTitle(queue.entries.size.toString()),
                                                            ),
                                                        onClick = { keyboard?.hide() },
                                                    )
                                                } else if (attachmentIntake != null) {
                                                    HermesIconButton(
                                                        icon = AppIconName.Attach,
                                                        contentDescription =
                                                            stringResource(
                                                                composerAttachmentDescriptionRes(dock.open),
                                                            ),
                                                        selected = dock.open,
                                                        enabled = attachmentEnabled,
                                                        onClick = dock.toggle,
                                                        modifier = Modifier.testTag("attachment-toggle"),
                                                    )
                                                }
                                            },
                                            choices =
                                                if (layoutVariant == ComposerLayoutVariant.UnifiedTwoRow &&
                                                    !inline &&
                                                    showChoiceControls &&
                                                    sessionChoices != null
                                                ) {
                                                    {
                                                        androidx.compose.runtime.key(session, capturedSlot, capturedAccess) {
                                                            SessionChoiceBar(
                                                                controls = sessionChoices,
                                                                modifier = Modifier.fillMaxWidth(),
                                                                keyboardOwnerCurrent = ownsEditor,
                                                                style = ChoiceBarStyle.InlineMatte,
                                                            )
                                                        }
                                                    }
                                                } else {
                                                    null
                                                },
                                            trailing = {
                                                if (layoutVariant == ComposerLayoutVariant.MinimalWithSheet &&
                                                    showChoiceControls &&
                                                    sessionChoices != null
                                                ) {
                                                    MinimalComposerTuneButton(
                                                        controls = sessionChoices,
                                                        onOpenSheet = { minimalSheetOpen = true },
                                                    )
                                                }
                                                if (separateStop) {
                                                    ComposerStopButton(canStop) {
                                                        if (live != null &&
                                                            session.live === live &&
                                                            session.canRequestStop(live)
                                                        ) {
                                                            onStop(live)
                                                        }
                                                    }
                                                }
                                                ComposerRightActionButton(
                                                    action = action,
                                                    sendVoice = voiceAction?.sendFinal == true,
                                                    canDirectSendSuggestion = canDirectSendSuggestion,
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

                        if (!isPromptMorphed &&
                            !inline &&
                            layoutVariant == ComposerLayoutVariant.CompactWithFooterStrip &&
                            showChoiceControls &&
                            sessionChoices != null
                        ) {
                            androidx.compose.runtime.key(session, capturedSlot, capturedAccess) {
                                SessionChoiceBar(
                                    controls = sessionChoices,
                                    modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(top = 2.dp, start = 4.dp, end = 4.dp)
                                            .testTag("composer-footer-strip"),
                                    keyboardOwnerCurrent = ownsEditor,
                                    style = ChoiceBarStyle.FooterTextOnly,
                                )
                            }
                        }
                    }

                    if (layoutVariant == ComposerLayoutVariant.MinimalWithSheet &&
                        showChoiceControls &&
                        sessionChoices != null &&
                        (minimalSheetOpen || sessionChoices.menu != null)
                    ) {
                        ComposerParameterBottomSheet(
                            controls = sessionChoices,
                            keyboardOwnerCurrent = ownsEditor,
                            onDismiss = {
                                minimalSheetOpen = false
                                sessionChoices.dismiss()
                            },
                        )
                    }
                }
            }
            if (pinPausedBarBelowPrompt) {
                renderPhoneControlPausedBar(6.dp, 0.dp)
            }
        }

        if (attachmentEnabled && dock.visible) {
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
                    pickerPages = ComposerPhotoPages(photos, initial, true)
                }
            }
        }
    }
    val viewer = pickerPages?.takeIf { canMutateComposer } ?: previewPages
    if (viewer != null && attachmentIntake != null) {
        ComposerPhotoViewer(
            p,
            viewer,
            session,
            attachmentIntake,
            allowEdit = canMutateComposer,
            keyboardOwnerCurrent = keyboardOwnerCurrent,
        ) {
            if (viewer.canSelect) pickerPages = null else previewPages = null
        }
    }
}

@Composable
private fun ComposerStopButton(
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val stopLabel = stringResource(R.string.composer_stop_current)
    val scheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val circleColor = scheme.errorContainer.copy(alpha = if (enabled) 1f else 0.38f)
    val iconTint = scheme.onErrorContainer.copy(alpha = if (enabled) 1f else 0.38f)
    Box(
        modifier =
            Modifier
                .size(HandTarget)
                .testTag("stop-current-turn")
                .semantics {
                    contentDescription = stopLabel
                    role = Role.Button
                }.clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(circleColor, CircleShape)
                    .indication(interactionSource, LocalIndication.current),
            contentAlignment = Alignment.Center,
        ) {
            AppIcon(
                name = AppIconName.Stop,
                size = 18.dp,
                tint = iconTint,
            )
        }
    }
}

@Composable
private fun ComposerRightActionButton(
    action: ComposerAction,
    enabled: Boolean,
    sendVoice: Boolean,
    canDirectSendSuggestion: Boolean = false,
    command: SlashCommandSpec?,
    onClick: () -> Unit,
) {
    val locale = LocalHermesLocale.current
    val actionSemantics = Modifier.testTag("composer-action")
    if (action == ComposerAction.Send && command != null) {
        HermesIconButton(
            icon = AppIconName.Check,
            contentDescription =
                stringResource(
                    R.string.composer_command_cd,
                    locale.isolateTitle(command.command),
                    locale.isolateTitle(command.issueText ?: command.description),
                ),
            enabled = enabled,
            onClick = onClick,
            modifier = actionSemantics,
        )
        return
    }
    val label = stringResource(action.labelRes(sendVoice, canDirectSendSuggestion))
    when (action) {
        ComposerAction.Mic ->
            HermesIconButton(
                icon = AppIconName.Mic,
                contentDescription = label,
                enabled = enabled,
                onClick = onClick,
                modifier = actionSemantics,
            )
        ComposerAction.Stop, ComposerAction.Clear ->
            HermesIconButton(
                icon = if (action == ComposerAction.Clear) AppIconName.Trash else AppIconName.Stop,
                contentDescription = label,
                enabled = enabled,
                onClick = onClick,
                modifier = actionSemantics,
            )
        ComposerAction.Queue, ComposerAction.AttachmentsQueue, ComposerAction.Interject ->
            HermesButton(
                text = label,
                onClick = onClick,
                enabled = enabled,
                modifier = actionSemantics,
                maxLines = 2,
            )
        ComposerAction.ImageChoice ->
            HermesIconButton(
                icon = AppIconName.Photo,
                contentDescription = label,
                onClick = onClick,
                enabled = enabled,
                modifier = actionSemantics,
            )
        ComposerAction.Send ->
            HermesSendFab(
                onClick = onClick,
                enabled = enabled,
                contentDescription = label,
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
    onUpdateSlideToCancel: ((dragUpPx: Float, thresholdPx: Float) -> Boolean)? = null,
    isGestureValid: () -> Boolean = { true },
    gestureKey: Any? = Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val reducedMotion = rememberReducedMotion()
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val thresholdPx = with(density) { 64.dp.toPx() }
    val latestSlideToCancelActive by rememberUpdatedState(state.slideToCancelActive)
    val latestOnUpdateSlideToCancel by rememberUpdatedState(onUpdateSlideToCancel)
    val latestOnCancel by rememberUpdatedState(onCancel)
    val latestIsGestureValid by rememberUpdatedState(isGestureValid)
    val latestHaptic by rememberUpdatedState(haptic)
    val latestThresholdPx by rememberUpdatedState(thresholdPx)
    val clockColor = if (state.nearDurationLimit) semantic.warning else scheme.onPrimaryContainer
    val capsuleShape = RoundedCornerShape(22.dp)
    val dragModifier =
        if (onUpdateSlideToCancel != null) {
            Modifier.pointerInput(gestureKey) {
                var dragUpPx = 0f
                var cancelArmed = false
                detectVerticalDragGestures(
                    onDragStart = {
                        dragUpPx = 0f
                        cancelArmed = false
                    },
                    onVerticalDrag = { change, dragAmount ->
                        val threshold = latestThresholdPx
                        if (!latestIsGestureValid() || !threshold.isFinite() || threshold <= 0f) {
                            return@detectVerticalDragGestures
                        }
                        change.consume()
                        dragUpPx = (dragUpPx - dragAmount).coerceAtLeast(0f)
                        val updater = latestOnUpdateSlideToCancel ?: return@detectVerticalDragGestures
                        if (updater(dragUpPx, threshold)) {
                            cancelArmed = true
                            latestHaptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        } else if (dragUpPx < threshold) {
                            cancelArmed = false
                        }
                    },
                    onDragEnd = {
                        val threshold = latestThresholdPx
                        val shouldCancel =
                            latestIsGestureValid() &&
                                (cancelArmed || (latestSlideToCancelActive && dragUpPx >= threshold))
                        dragUpPx = 0f
                        cancelArmed = false
                        if (shouldCancel) {
                            latestOnCancel()
                        } else if (latestIsGestureValid() && threshold.isFinite() && threshold > 0f) {
                            latestOnUpdateSlideToCancel?.invoke(0f, threshold)
                        }
                    },
                    onDragCancel = {
                        val threshold = latestThresholdPx
                        dragUpPx = 0f
                        cancelArmed = false
                        if (latestIsGestureValid() && threshold.isFinite() && threshold > 0f) {
                            latestOnUpdateSlideToCancel?.invoke(0f, threshold)
                        }
                    },
                )
            }
        } else {
            Modifier
        }

    Row(
        modifier =
            modifier
                .heightIn(min = 56.dp)
                .clip(capsuleShape)
                .background(scheme.primaryContainer, capsuleShape)
                .then(dragModifier)
                .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HermesButton(
            text = stringResource(R.string.parity_action_cancel),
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
                    text = stringResource(R.string.composer_release_to_cancel),
                    color = semantic.danger,
                    style = MaterialTheme.typography.labelLarge,
                )
            } else {
                VoiceWaveformIndicator(
                    amplitude = state.amplitudeNormalized,
                    reducedMotion = reducedMotion,
                    barColor = scheme.primary,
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
            text = stringResource(if (state.sendFinal) R.string.parity_chat_send else R.string.composer_transcribe),
            style = HermesButtonStyle.Primary,
            onClick = onFinish,
        )
    }
}

@Composable
private fun VoiceWaveformIndicator(
    amplitude: Float,
    reducedMotion: Boolean,
    barColor: Color,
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
    recoverableTranscript: String? = null,
    canRetry: Boolean,
    onRetry: () -> Unit,
    onDiscard: () -> Unit,
) {
    val semantic = LocalHermesSemanticColors.current
    val shape = MaterialTheme.shapes.medium
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
                .clip(shape)
                .background(semantic.dangerContainer, shape)
                .padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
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
                    text = stringResource(R.string.composer_retry),
                    style = HermesButtonStyle.Text,
                    onClick = onRetry,
                )
            }
            HermesButton(
                text = stringResource(R.string.composer_discard),
                style = HermesButtonStyle.Text,
                destructive = true,
                onClick = onDiscard,
            )
        }
        if (!recoverableTranscript.isNullOrEmpty()) {
            Text(
                text = stringResource(R.string.composer_transcript_not_saved),
                color = semantic.onDangerContainer,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(end = 6.dp),
            )
            SelectionContainer {
                Text(
                    text = recoverableTranscript,
                    color = semantic.onDangerContainer,
                    style = MaterialTheme.typography.bodySmall,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 140.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(end = 6.dp),
                )
            }
        }
    }
}

/** Bar shown above the composer while autonomous phone control is paused, stacking actions at large font scales. */
@Composable
private fun ComposerPhoneControlPausedBar(
    reason: GuidePauseReason,
    onResume: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    scopeLabel: String? = null,
    topPadding: Dp = 0.dp,
    bottomPadding: Dp = 6.dp,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val shape = RoundedCornerShape(14.dp)
    val stackActions = LocalDensity.current.fontScale >= 1.35f
    val headingText =
        if (scopeLabel != null) {
            stringResource(R.string.parity_phone_control_paused_banner, scopeLabel)
        } else {
            stringResource(R.string.parity_phone_control_paused_title)
        }
    val reasonLabel = stringResource(reason.labelResId)
    val resumeLabel = stringResource(R.string.parity_phone_control_resume)
    val stopLabel = stringResource(R.string.parity_phone_control_stop)
    val containerModifier =
        modifier
            .fillMaxWidth()
            .padding(top = topPadding, bottom = bottomPadding)
            .heightIn(min = 52.dp)
            .clip(shape)
            .background(scheme.surfaceContainerLow, shape)
            .border(0.75.dp, semantic.warning.copy(alpha = 0.45f), shape)
            .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp)
            .testTag("composer-phone-control-paused-bar")
    if (stackActions) {
        Column(modifier = containerModifier) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesIconGlyph(
                    icon = HermesIcon.Pause,
                    contentDescription = null,
                    modifier = Modifier.padding(top = 2.dp),
                    size = 16.dp,
                    tint = semantic.warning,
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Text(
                        text = headingText,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        color = scheme.onSurface,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = reasonLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ComposerPhoneControlPill(
                    label = resumeLabel,
                    contentColor = scheme.onPrimaryContainer,
                    horizontalPadding = 12.dp,
                    testTag = "composer-phone-control-resume",
                    onClick = onResume,
                    backgroundColor = scheme.primaryContainer,
                )
                ComposerPhoneControlPill(
                    label = stopLabel,
                    contentColor = semantic.danger,
                    horizontalPadding = 10.dp,
                    testTag = "composer-phone-control-stop",
                    onClick = onStop,
                )
            }
        }
    } else {
        Row(
            modifier = containerModifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HermesIconGlyph(
                icon = HermesIcon.Pause,
                contentDescription = null,
                size = 16.dp,
                tint = semantic.warning,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = headingText,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = reasonLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            ComposerPhoneControlPill(
                label = resumeLabel,
                contentColor = scheme.onPrimaryContainer,
                horizontalPadding = 12.dp,
                testTag = "composer-phone-control-resume",
                onClick = onResume,
                backgroundColor = scheme.primaryContainer,
            )
            ComposerPhoneControlPill(
                label = stopLabel,
                contentColor = semantic.danger,
                horizontalPadding = 10.dp,
                testTag = "composer-phone-control-stop",
                onClick = onStop,
            )
        }
    }
}

@Composable
private fun ComposerPhoneControlPill(
    label: String,
    contentColor: Color,
    horizontalPadding: Dp,
    testTag: String,
    onClick: () -> Unit,
    backgroundColor: Color? = null,
) {
    val pillShape = RoundedCornerShape(10.dp)
    val baseModifier =
        Modifier
            .heightIn(min = 40.dp)
            .clip(pillShape)
    val surfaceModifier =
        if (backgroundColor != null) baseModifier.background(backgroundColor, pillShape) else baseModifier
    Box(
        modifier =
            surfaceModifier
                .clickable(role = Role.Button, onClick = onClick)
                .semantics { contentDescription = label }
                .padding(horizontal = horizontalPadding)
                .testTag(testTag),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = contentColor,
            maxLines = 1,
        )
    }
}
