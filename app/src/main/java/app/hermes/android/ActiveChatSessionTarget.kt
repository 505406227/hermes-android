package app.hermes.android

import androidx.compose.runtime.Stable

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
) {
    val historyReady: Boolean
        get() = if (room == null) showVerifiedHistory else showSessionHistory

    val isSessionDenied: Boolean
        get() = access.isSessionDenied(session)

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

    fun ownsTask(
        taskAccess: TaskAccess,
        location: TaskLocation?,
        requireActionable: Boolean = false,
    ): Boolean =
        if (requireActionable) {
            taskAccess.actionable(location) === session
        } else {
            taskAccess.resolve(location) === session
        }

    fun currentForkParentMap(): Map<String, Set<String>> = access.currentForkParentMap()
}
