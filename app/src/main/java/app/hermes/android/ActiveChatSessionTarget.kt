package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember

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
