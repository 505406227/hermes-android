package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp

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
    port: ChatReadingRestorePort,
    searchState: RootSearchNavigationState,
    inboxState: RootResultAndInboxState,
    mayRead: Boolean,
    navigation: MobileNavigation,
    sessionKeys: Set<String>,
    resultEntries: List<TaskResult>,
    displayChoice: TranscriptDisplayChoice?,
    onRetryHistory: (SessionState) -> Unit,
    onConversationDisplayed: @Composable (Boolean) -> Unit,
): ChatHistoryPaging {
    val session = target.session
    return ChatHistoryPaging(
        loadScope = port.state.appScope,
        loadPage = { sid, offset ->
            port.historyLoader.loadHistoryPage(
                profileSessionKey(session.botProfile, sid),
                offset,
                pagination = session,
            )
        },
        onRetryHistory =
            buildRetryHistoryAction(
                target = target,
                taskAccess = port.taskAccess,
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
                markers = port.markers,
                mayRead = mayRead,
                navigation = navigation,
            ),
        unreadResults =
            unreadResultsForSession(
                sessionKeys = sessionKeys,
                entries = resultEntries,
            ),
        resultInbox = port.resultInbox.takeIf { mayRead && target.room == null },
        onConversationDisplayed = onConversationDisplayed,
        displayChoice = displayChoice,
        messageAttachments = { msg -> port.sprint.messageAttachmentsFor(session, msg) },
    )
}

internal fun buildChatSurfaceAccountsSlice(
    target: ActiveChatSessionTarget,
    dashboardAccount: DashboardAccount?,
    mayRead: Boolean,
    groups: HostedGroups,
    libraryActions: LibraryActions?,
    linkPreviews: SessionLinkPreviews?,
): ChatSurfaceAccountsSlice =
    ChatSurfaceAccountsSlice(
        toolAccount = dashboardAccount.takeIf { target.canUseToolAccountNow(groups) },
        phoneAssistAccount = dashboardAccount.takeIf { target.canUsePhoneAssistAccountNow(mayRead, groups) },
        libraryActions = libraryActions,
        linkPreviews = linkPreviews,
    )

internal fun buildChatTranscriptToolsSlice(
    target: ActiveChatSessionTarget,
    transcriptTools: TranscriptToolController,
    sharing: TranscriptSharing?,
    timelineReading: TimelineReading,
    inboxState: RootResultAndInboxState,
    parity: ParityRootState,
): ChatTranscriptToolsSlice =
    ChatTranscriptToolsSlice(
        transcriptRequest = transcriptTools.request,
        sharing = sharing,
        onCloseTranscriptTool = transcriptTools::close,
        timelineRemoteEntries = timelineReading.index?.entries.orEmpty(),
        timelineBookmarkedIds = timelineReading.bookmarks,
        questionsOnlyReadingMode = timelineReading.navigator.questionsOnlyReadingMode,
        onExitQuestionsOnly = {
            if (target.isCurrent()) {
                timelineReading.navigator.questionsOnlyReadingMode = false
            }
        },
        onOpenTimelineSheet = {
            parity.commandPaletteController.open(
                initialQuestionFilter = TopSearchQuestionFilter.QuestionsOnly,
            )
        },
        onTimelineJumpToNode = { node ->
            if (target.canReadHistoryNow()) {
                timelineReading.revealQuestion(
                    location = timelineReading.locate(node),
                    onRequestLocation = inboxState::requestLocation,
                )
            }
        },
        onReplyJump = { location ->
            handleChatReplyJump(
                target = target,
                location = location,
                timelineReading = timelineReading,
                inboxState = inboxState,
            )
        },
    )

internal fun handleChatReplyJump(
    target: ActiveChatSessionTarget,
    location: TimelineLocation,
    timelineReading: TimelineReading,
    inboxState: RootResultAndInboxState,
) {
    if (target.canReadHistoryNow() &&
        location.belongsTo(target.session)
    ) {
        if (location.reply?.message?.author != "user") {
            timelineReading.navigator.questionsOnlyReadingMode = false
        }
        inboxState.requestLocation(location)
    }
}
