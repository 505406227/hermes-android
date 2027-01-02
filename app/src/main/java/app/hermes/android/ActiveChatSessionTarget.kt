package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle

@Stable
internal class ActiveChatSessionTarget(
    private val state: ChatState,
    val session: SessionState,
    val capturedAuth: Int,
    val profile: String?,
    val room: HostedGroupRoom?,
    val minimal: Boolean,
    val showVerifiedHistory: Boolean,
    val showSessionHistory: Boolean,
    val isPrivateAuthority: Boolean,
    private val access: RootSessionAccessPolicy,
    private val crossesForkBoundary: (SessionState) -> Boolean,
    val roomSlot: String? = access.roomSlot(session),
    val toolsEditable: Boolean = access.canEditTarget(session) && session.allowsTaskTools(),
    val transcriptAvailable: Boolean =
        resolveTranscriptAvailable(
            currentRoom = room,
            showVerifiedHistory = showVerifiedHistory,
            showSessionHistory = showSessionHistory,
            canDisplayProfile = access::canDisplayProfile,
        ),
    val sessionBotProfile: String? = session.botProfile,
    val composerSlot: String = session.composerSlot,
    val accessRevision: Long = session.accessRevision,
) {
    val historyReady: Boolean
        get() = if (room == null) showVerifiedHistory else showSessionHistory

    val isSessionDenied: Boolean
        get() = access.isSessionDenied(session)

    val canOfferReferences: Boolean
        get() = room == null && showVerifiedHistory && toolsEditable

    val canEnableNativeActions: Boolean
        get() = isPrivateAuthority && !minimal && !session.sessionId.isNullOrBlank()

    val handoffProfile: String?
        get() =
            profile?.takeIf {
                !minimal && isPrivateAuthority && session.botProfile == it && !session.sessionId.isNullOrBlank()
            }

    fun isAuthCurrent(): Boolean = state.logged && state.authGeneration == capturedAuth

    fun isCurrent(): Boolean = isAuthCurrent() && state.current === session

    fun isTracked(): Boolean = isAuthCurrent() && state.sessions[session.key] === session

    fun isDeniedNow(candidate: SessionState = session): Boolean = access.isSessionDenied(candidate)

    fun crossesForkNow(candidate: SessionState = session): Boolean = crossesForkBoundary(candidate)

    fun isCurrentUnforked(requirePrivateRoom: Boolean = false): Boolean =
        isCurrent() &&
            (!requirePrivateRoom || room == null) &&
            !isDeniedNow(session) &&
            !crossesForkNow(session)

    fun isCurrentForProfile(expectedProfile: String? = profile): Boolean = isCurrentUnforked() && session.botProfile == expectedProfile

    fun canReadHistoryNow(): Boolean = isCurrent() && historyReady && !isDeniedNow(session)

    fun canChatNow(candidateProfile: String? = profile): Boolean = access.canChat(candidateProfile)

    fun isVerifiedProfileNow(candidateProfile: String? = profile): Boolean =
        candidateProfile != null && candidateProfile in access.verifiedRoutes

    fun canDisplayProfileNow(candidateProfile: String? = profile): Boolean = access.canDisplayProfile(candidateProfile)

    fun canListSessionsNow(candidateProfile: String? = profile): Boolean = access.canListSessions(candidateProfile)

    fun canEditTargetNow(candidate: SessionState = session): Boolean = access.canEditTarget(candidate)

    fun canWriteNow(requireChatPermission: Boolean = true): Boolean =
        isCurrent() &&
            canEditTargetNow(session) &&
            (!requireChatPermission || canChatNow(session.botProfile))

    fun roomSlotOf(candidate: SessionState = session): String? = access.roomSlot(candidate)

    fun canReadRoomNow(
        groups: HostedGroups,
        target: HostedGroupRoom? = room,
    ): Boolean =
        target != null &&
            canDisplayProfileNow(target.profile) &&
            groups.canReadRoom(target)

    fun isCurrentRoomState(groups: HostedGroups): Boolean {
        val liveRoom = roomSlotOf(session)?.let(groups::roomForDraft)
        return if (room == null) {
            session.hostedRoomKey == null && liveRoom == null
        } else {
            liveRoom != null && liveRoom.key == room.key && canReadRoomNow(groups, liveRoom)
        }
    }

    fun hasLockedSessionIdentity(): Boolean =
        isCurrent() &&
            session.accessRevision == accessRevision &&
            session.botProfile == sessionBotProfile &&
            session.composerSlot == composerSlot &&
            roomSlotOf(session) == roomSlot

    fun isLockedTargetCurrent(groups: HostedGroups): Boolean = hasLockedSessionIdentity() && isCurrentRoomState(groups)

    fun isPrivateSessionDeniedForDelivery(): Boolean =
        room == null &&
            !session.placeholderSid &&
            session.sessionId != null &&
            isDeniedNow(session)

    fun canUseToolAccountNow(groups: HostedGroups? = null): Boolean =
        hasLockedSessionIdentity() &&
            showVerifiedHistory &&
            room == null &&
            session.hostedRoomKey == null &&
            (groups == null || isCurrentRoomState(groups)) &&
            canDisplayProfileNow(session.botProfile) &&
            !isDeniedNow(session) &&
            !crossesForkNow(session)

    fun canUsePhoneAssistAccountNow(
        mayRead: Boolean,
        groups: HostedGroups? = null,
    ): Boolean =
        mayRead &&
            hasLockedSessionIdentity() &&
            room == null &&
            session.hostedRoomKey == null &&
            (groups == null || isCurrentRoomState(groups)) &&
            !isDeniedNow(session) &&
            !crossesForkNow(session) &&
            canChatNow(session.botProfile)

    fun isKeyboardOwnerCurrent(
        navigation: MobileNavigation,
        groups: HostedGroups? = null,
    ): Boolean =
        hasLockedSessionIdentity() &&
            navigation.page == HomePage.Chat &&
            navigation.workspace == null &&
            canEditTargetNow(session) &&
            (groups == null || isCurrentRoomState(groups))

    fun isKeyboardSubmissionAllowed(
        chatOwnsKeyboard: Boolean,
        taskAccess: TaskAccess,
        keyboardOwner: TaskLocation?,
        groups: HostedGroups,
    ): Boolean =
        chatOwnsKeyboard &&
            isLockedTargetCurrent(groups) &&
            canEditTargetNow(session) &&
            canChatNow(session.botProfile) &&
            ownsTask(taskAccess, keyboardOwner, requireActionable = false, sameTurn = true) &&
            !session.stale &&
            room?.let { canReadRoomNow(groups, it) } != false

    fun canQuoteNow(groups: HostedGroups? = null): Boolean =
        hasLockedSessionIdentity() &&
            canEditTargetNow(session) &&
            (groups == null || isCurrentRoomState(groups))

    fun canRunNativeComposerActionNow(
        state: ChatState,
        sprint: SprintWorkspaceController,
        navigation: MobileNavigation,
        attachmentIntake: AttachmentIntake,
        groups: HostedGroups,
    ): Boolean =
        isAuthCurrent() &&
            isNativeComposerTargetCurrent(state, session, access::isSessionDenied) &&
            room == null &&
            isCurrentRoomState(groups) &&
            canChatNow(profile) &&
            canEditTargetNow(session) &&
            navigation.page == HomePage.Chat &&
            navigation.workspace == null &&
            !attachmentIntake.isImporting(session) &&
            session.hasVerifiedWritableSource(
                state.directory,
                sprint.routinesSnapshots,
                sprint.archivedEntries.values.flatten(),
                state.knownForkLinks,
            )

    fun canOpenManualGroupInviteNow(
        state: ChatState,
        groups: HostedGroups,
    ): Boolean =
        isLockedTargetCurrent(groups) &&
            session === state.composer &&
            canEditTargetNow(session) &&
            !session.groupSending &&
            roomSlotOf(session)?.let(groups::roomForDraft)?.created != true

    fun ownsTask(
        taskAccess: TaskAccess,
        location: TaskLocation?,
        requireActionable: Boolean = false,
        sameTurn: Boolean = false,
    ): Boolean =
        if (requireActionable) {
            taskAccess.actionable(location) === session
        } else {
            taskAccess.resolve(location, sameTurn = sameTurn) === session
        }

    fun currentForkParentMap(): Map<String, Set<String>> = access.currentForkParentMap()
}

@Composable
internal fun rememberActiveChatSessionTarget(
    state: ChatState,
    session: SessionState,
    capturedAuth: Int,
    profile: String?,
    room: HostedGroupRoom?,
    minimal: Boolean,
    showVerifiedHistory: Boolean,
    showSessionHistory: Boolean,
    isPrivateAuthority: Boolean,
    access: RootSessionAccessPolicy,
    historyLoader: SessionHistoryLoader,
    roomSlot: String? = access.roomSlot(session),
    toolsEditable: Boolean = access.canEditTarget(session) && session.allowsTaskTools(),
    transcriptAvailable: Boolean =
        resolveTranscriptAvailable(
            currentRoom = room,
            showVerifiedHistory = showVerifiedHistory,
            showSessionHistory = showSessionHistory,
            canDisplayProfile = access::canDisplayProfile,
        ),
    sessionBotProfile: String? = session.botProfile,
    composerSlot: String = session.composerSlot,
    accessRevision: Long = session.accessRevision,
): ActiveChatSessionTarget =
    remember(
        state,
        session,
        capturedAuth,
        profile,
        room,
        minimal,
        showVerifiedHistory,
        showSessionHistory,
        isPrivateAuthority,
        access,
        historyLoader,
        roomSlot,
        toolsEditable,
        transcriptAvailable,
        sessionBotProfile,
        composerSlot,
        accessRevision,
    ) {
        ActiveChatSessionTarget(
            state = state,
            session = session,
            capturedAuth = capturedAuth,
            profile = profile,
            room = room,
            minimal = minimal,
            showVerifiedHistory = showVerifiedHistory,
            showSessionHistory = showSessionHistory,
            isPrivateAuthority = isPrivateAuthority,
            access = access,
            crossesForkBoundary = historyLoader::crossesForkBoundary,
            roomSlot = roomSlot,
            toolsEditable = toolsEditable,
            transcriptAvailable = transcriptAvailable,
            sessionBotProfile = sessionBotProfile,
            composerSlot = composerSlot,
            accessRevision = accessRevision,
        )
    }

@Stable
internal class ChatDraftTargets(
    val destination: ReferenceTarget?,
    val referenceControls: ConversationReferences,
    val voiceAction: VoiceCaptureAction?,
)

@Composable
internal fun rememberChatDraftTargets(
    target: ActiveChatSessionTarget,
    port: ChatInputTaskPort,
    homeNav: RootHomeNavigationOwner,
    lifecycle: Lifecycle,
    turnCommands: RootTurnCommands,
): ChatDraftTargets {
    val (destination, referenceControls) =
        rememberBoundConversationReferences(
            target = target,
            port = port,
            navigation = homeNav.navigation,
            sessionNavigation = homeNav.sessionNavigation,
        )
    val voiceAction =
        rememberBoundVoiceInput(
            target = target,
            port = port,
            lifecycle = lifecycle,
            navigation = homeNav.navigation,
            drawerOpen = homeNav.drawer.isOpen,
            attachmentIntake = port.attachmentIntake,
            turnCommands = turnCommands,
        )
    return remember(destination, referenceControls, voiceAction) {
        ChatDraftTargets(
            destination = destination,
            referenceControls = referenceControls,
            voiceAction = voiceAction,
        )
    }
}

@Stable
internal class RootActiveChatPrep(
    val target: ActiveChatSessionTarget,
    val authority: ChatSessionAuthoritySnapshot,
    val controlSync: RootChatControlSync,
    val readingSession: RootReadingSession,
    val webDraft: WebDraftDelivery?,
    val mixedForkHistory: Boolean,
    val fallbackBotProfile: String?,
    val revealQuestion: (TimelineLocation?) -> Unit,
    val retryHistory: (SessionState) -> Unit,
)

@Composable
internal fun rememberRootActiveChatPrep(
    sessionControl: ChatSessionControlPort,
    readingRestore: ChatReadingRestorePort,
    inputTask: ChatInputTaskPort,
    coldStartRestore: ColdStartRestoreCoordinator,
    activity: MainActivity,
    chatConnections: Map<String, Long>,
    onRequestLocation: (TimelineLocation) -> Unit,
): RootActiveChatPrep {
    val state = readingRestore.state
    val session = state.current
    val uiAuth = state.authGeneration
    val historyVisibility =
        computeSessionHistoryVisibility(
            session,
            readingRestore.historyLoader,
            readingRestore.access,
        )
    val showSessionHistory = historyVisibility.showSessionHistory
    val showVerifiedHistory = historyVisibility.showVerifiedHistory
    RootSessionHistorySyncEffects(
        port = readingRestore,
        session = session,
        coldStartRestore = coldStartRestore,
        visibility = historyVisibility,
    )
    val currentRoomSlot = readingRestore.access.roomSlot(session)
    val currentRoom = currentRoomSlot?.let(readingRestore.groups::roomForDraft)
    val activeChatProfile = session.botProfile ?: sessionControl.profiles.directory?.defaultProfile
    val chatConnection = activeChatProfile?.let(chatConnections::get)
    val controlSync =
        rememberRootChatControlSync(
            lifecycle = activity.lifecycle,
            port = sessionControl,
            directoryOwner = readingRestore.directoryOwner,
            session = session,
            activeChatProfile = activeChatProfile,
            currentRoom = currentRoom,
            showSessionHistory = showSessionHistory,
            showVerifiedHistory = showVerifiedHistory,
            chatConnection = chatConnection,
            resources = activity::currentHermesResources,
        )
    val readingSession =
        rememberRootReadingSession(
            port = readingRestore,
            session = session,
            currentRoom = currentRoom,
            currentRoomSlot = currentRoomSlot,
            visibility = historyVisibility,
            resources = activity::currentHermesResources,
        )
    val authority =
        resolveChatSessionAuthority(
            port = sessionControl,
            session = session,
            currentRoom = currentRoom,
            uiAuth = uiAuth,
            showVerifiedHistory = showVerifiedHistory,
            showSessionHistory = showSessionHistory,
            activeChatProfile = activeChatProfile,
        )
    val target =
        rememberActiveChatSessionTarget(
            state = state,
            session = session,
            capturedAuth = uiAuth,
            profile = activeChatProfile,
            room = currentRoom,
            minimal = sessionControl.botPreferences.activeMode == UsageMode.Minimal,
            showVerifiedHistory = showVerifiedHistory,
            showSessionHistory = showSessionHistory,
            isPrivateAuthority = authority.isPrivateAuthority,
            access = readingRestore.access,
            historyLoader = readingRestore.historyLoader,
            roomSlot = currentRoomSlot,
            transcriptAvailable = readingSession.transcriptAvailable,
        )
    val webDraft =
        rememberWebDraftDelivery(
            readingRestore.accountKey,
            state,
            session,
            readingRestore.taskAccess,
            inputTask.attachmentIntake,
        )
    val fallbackBotProfile =
        currentRoom?.profile
            ?: session.botProfile
            ?: sessionControl.access.nextRoute()
            ?: sessionControl.profiles.directory?.defaultProfile
    val currentOnRequestLocation by rememberUpdatedState(onRequestLocation)
    val revealQuestion: (TimelineLocation?) -> Unit =
        remember(readingSession.timelineReading) {
            { location: TimelineLocation? ->
                readingSession.timelineReading.revealQuestion(location) { currentOnRequestLocation(it) }
            }
        }
    val retryHistory: (SessionState) -> Unit =
        remember(coldStartRestore) {
            coldStartRestore::retryHistory
        }
    return remember(
        target,
        authority,
        controlSync,
        readingSession,
        webDraft,
        historyVisibility.mixedForkHistory,
        fallbackBotProfile,
        revealQuestion,
        retryHistory,
    ) {
        RootActiveChatPrep(
            target = target,
            authority = authority,
            controlSync = controlSync,
            readingSession = readingSession,
            webDraft = webDraft,
            mixedForkHistory = historyVisibility.mixedForkHistory,
            fallbackBotProfile = fallbackBotProfile,
            revealQuestion = revealQuestion,
            retryHistory = retryHistory,
        )
    }
}
