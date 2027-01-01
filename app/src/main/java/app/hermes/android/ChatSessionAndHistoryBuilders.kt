package app.hermes.android

import androidx.compose.ui.unit.Dp

internal fun buildChatSessionAccess(
    hint: String?,
    showVerifiedHistory: Boolean,
    mixedForkHistory: Boolean,
    showSessionHistory: Boolean,
    currentRoom: HostedGroupRoom?,
    directoryVerified: Boolean,
    defaultProfile: String?,
    groups: HostedGroups,
    session: SessionState,
    minimal: Boolean,
    onDeviceEngine: Boolean,
    availableHeight: Dp,
    canDisplayProfile: (String?) -> Boolean,
    canChat: (String?) -> Boolean,
): ChatSessionAccess =
    ChatSessionAccess(
        hint = hint,
        allowHistory = showVerifiedHistory,
        historyBlockedMessage =
            if (mixedForkHistory) {
                "这份草稿关联了两个会话。请从列表重新选择原会话。"
            } else {
                null
            },
        allowDraft = showSessionHistory,
        allowChat =
            currentRoom?.let { room ->
                directoryVerified &&
                    canDisplayProfile(room.profile) &&
                    groups.canReadRoom(room) &&
                    groups.supports(room.profile, "groups.send") &&
                    (
                        if (room.created) {
                            groups.history(room).driver
                        } else {
                            groups.supports(room.profile, "groups.create")
                        }
                    )
            } ?: canChat(session.botProfile),
        allowAttachments =
            currentRoom == null ||
                groups.supports(currentRoom.profile, "groups.attachment.upload"),
        minimal = minimal,
        assistantProfile = session.botProfile ?: defaultProfile,
        externalChannelLabel = externalChannelDisplayLabel(session.sourceChannel),
        onDeviceEngine = onDeviceEngine,
        availableHeight = availableHeight,
        progressiveLongerApproval = minimal,
    )

internal fun buildRetryHistoryAction(
    taskAccess: TaskAccess,
    session: SessionState,
    onRetryHistory: (SessionState) -> Unit,
): () -> Unit {
    val location = taskAccess.locate(session)
    return {
        if (taskAccess.resolve(location) === session) {
            onRetryHistory(session)
        }
    }
}

internal fun readStateForActiveChat(
    markers: MessageReadState,
    mayRead: Boolean,
    state: ChatState,
    uiAuth: Int,
    navigation: MobileNavigation,
    session: SessionState,
): MessageReadState? =
    markers.takeIf {
        mayRead &&
            state.logged &&
            state.authGeneration == uiAuth &&
            navigation.page == HomePage.Chat &&
            state.current === session
    }
