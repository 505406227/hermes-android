package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.CoroutineScope

internal fun buildChatSessionAccess(
    target: ActiveChatSessionTarget,
    hint: String?,
    mixedForkHistory: Boolean,
    directoryVerified: Boolean,
    defaultProfile: String?,
    groups: HostedGroups,
    onDeviceEngine: Boolean,
    availableHeight: Dp,
): ChatSessionAccess =
    ChatSessionAccess(
        hint = hint,
        allowHistory = target.showVerifiedHistory,
        historyBlockedMessage =
            if (mixedForkHistory) {
                "这份草稿关联了两个会话。请从列表重新选择原会话。"
            } else {
                null
            },
        allowDraft = target.showSessionHistory,
        allowChat =
            target.room?.let { room ->
                directoryVerified &&
                    target.canReadRoomNow(groups, room) &&
                    groups.supports(room.profile, "groups.send") &&
                    (
                        if (room.created) {
                            groups.history(room).driver
                        } else {
                            groups.supports(room.profile, "groups.create")
                        }
                    )
            } ?: target.canChatNow(target.session.botProfile),
        allowAttachments =
            target.room == null ||
                groups.supports(target.room.profile, "groups.attachment.upload"),
        minimal = target.minimal,
        assistantProfile = target.session.botProfile ?: defaultProfile,
        externalChannelLabel = externalChannelDisplayLabel(target.session.sourceChannel),
        onDeviceEngine = onDeviceEngine,
        availableHeight = availableHeight,
        progressiveLongerApproval = target.minimal,
    )

internal fun buildRetryHistoryAction(
    target: ActiveChatSessionTarget,
    taskAccess: TaskAccess,
    onRetryHistory: (SessionState) -> Unit,
): () -> Unit {
    val location = taskAccess.locate(target.session)
    return {
        if (target.ownsTask(taskAccess, location, requireActionable = false)) {
            onRetryHistory(target.session)
        }
    }
}

internal fun readStateForActiveChat(
    target: ActiveChatSessionTarget,
    markers: MessageReadState,
    mayRead: Boolean,
    navigation: MobileNavigation,
): MessageReadState? =
    markers.takeIf {
        mayRead &&
            navigation.page == HomePage.Chat &&
            target.isCurrent()
    }

internal fun buildChatHistoryPaging(
    target: ActiveChatSessionTarget,
    loadScope: CoroutineScope,
    historyLoader: SessionHistoryLoader,
    taskAccess: TaskAccess,
    searchState: RootSearchNavigationState,
    inboxState: RootResultAndInboxState,
    markers: MessageReadState,
    mayRead: Boolean,
    navigation: MobileNavigation,
    sessionKeys: Set<String>,
    resultEntries: List<TaskResult>,
    resultInbox: ResultInboxStore,
    displayChoice: TranscriptDisplayChoice?,
    onRetryHistory: (SessionState) -> Unit,
    onConversationDisplayed: @Composable (Boolean) -> Unit,
    messageAttachments: (ChatMsg) -> List<UserBubbleAttachment>,
): ChatHistoryPaging {
    val session = target.session
    return ChatHistoryPaging(
        loadScope = loadScope,
        loadPage = { sid, offset ->
            historyLoader.loadHistoryPage(
                profileSessionKey(session.botProfile, sid),
                offset,
                pagination = session,
            )
        },
        onRetryHistory =
            buildRetryHistoryAction(
                target = target,
                taskAccess = taskAccess,
                onRetryHistory = onRetryHistory,
            ),
        cachedMatch =
            searchState.resolveCachedMatchForSession(
                session,
                { target.canListSessionsNow(it) },
            ),
        sourceToReveal =
            inboxState.requestedLocation?.takeIf {
                it.sessionKey == session.key
            },
        onSourceRevealed = { inboxState.clearLocation(it) },
        promptToReveal =
            inboxState.requestedPrompt?.takeIf {
                it.sessionKey == session.key
            },
        onPromptRevealed = { inboxState.clearPrompt() },
        readState =
            readStateForActiveChat(
                target = target,
                markers = markers,
                mayRead = mayRead,
                navigation = navigation,
            ),
        unreadResults =
            unreadResultsForSession(
                sessionKeys = sessionKeys,
                entries = resultEntries,
            ),
        resultInbox = resultInbox.takeIf { mayRead && target.room == null },
        onConversationDisplayed = onConversationDisplayed,
        displayChoice = displayChoice,
        messageAttachments = messageAttachments,
    )
}
