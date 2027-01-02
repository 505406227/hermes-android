package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.stringResource

@Composable
internal fun RootResultAndNoticeOverlaysHost(
    state: ChatState,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    inboxState: RootResultAndInboxState,
    resultAccess: RootResultAndInboxAccess,
    resultCoordinator: RootResultAndInboxCoordinator,
    retryNotice: Boolean,
    minimal: Boolean,
    inboxItems: List<InboxItem>,
    sessionKey: String,
    currentRoomKey: String?,
) {
    val resultInbox = directory.resultInbox
    val directoryRouter = directory.directoryOwner.directoryRouter
    val sessionAccess = workspace.access
    val sprint = workspace.sprint
    val activeResult = resultCoordinator.activeResult
    val requestedSource = resultCoordinator.requestedSource
    val canOpenResult = resultCoordinator.canOpenResult
    val displayed = resultCoordinator.displayed
    val shownEntry = resultCoordinator.shownEntry
    val resultLock = resultCoordinator.resultLock

    if (activeResult != null &&
        state.logged &&
        canOpenResult &&
        !minimal &&
        requestedSource?.kind == ResultKind.Group
    ) {
        GroupNoticeProgress(
            retryNotice,
            onRetry = { inboxState.clearRetryNotice(activeResult) },
            onDismiss = { inboxState.clearRequestedResult(activeResult) },
        )
    }

    LaunchedEffect(displayed, shownEntry) {
        if (displayed != null) {
            inboxState.clearOpenResultIfHidden(displayed, shownEntry)
        }
    }

    if (displayed != null && shownEntry != null) {
        val entry = shownEntry
        val item = requireNotNull(displayed.display(entry))
        val source = item.source
        val storageSession =
            state.sessions.values.singleOrNull {
                item.storageIssue != null &&
                    source.kind == ResultKind.Native &&
                    source.profile == it.botProfile &&
                    source.owner == it.sessionId &&
                    !it.previewUnavailable &&
                    !sessionAccess.isSessionDenied(it)
            }
        val checkAuth = state.authGeneration
        ResultDialog(
            item,
            resultAccess.resultProfiles,
            cachedOnly = inboxState.cachedNotice == item.key,
            onRead = {
                if (entry.unread) {
                    resultInbox.readVisibleBatch(
                        displayed.epoch,
                        listOf(entry),
                        allowed = {
                            inboxState.isOwnerCurrent() &&
                                state.logged &&
                                state.authGeneration == checkAuth &&
                                inboxState.openResult === displayed &&
                                inboxState.noticeOpenings.permitted() &&
                                resultLock.unlocked() &&
                                resultAccess.canPresentResult(entry.source)
                        },
                        markNotes = {},
                    )
                }
            },
            onSource =
                if (inboxState.cachedNotice != item.key &&
                    (source.kind == ResultKind.Native || source.kind == ResultKind.Group) &&
                    source.profile != null &&
                    sessionAccess.canDisplayProfile(source.profile)
                ) {
                    {
                        val opened =
                            resultCoordinator.openResultDiscussion(
                                item,
                                checkAuth,
                                entry,
                                displayed.epoch,
                                displayed,
                            )
                        if (opened) {
                            inboxState.clearOpenResult(displayed)
                        } else {
                            state.hint = "无法核实原讨论，请回到消息列表查看"
                        }
                    }
                } else {
                    null
                },
            onDismiss = { inboxState.clearOpenResult(displayed) },
            onCheckStorage =
                storageSession?.takeUnless { inboxState.cachedNotice == item.key }?.let { original ->
                    suspend {
                        resultInbox.checkReplyStorage(item, original, sprint, checkAuth) {
                            inboxState.isOwnerCurrent() &&
                                state.logged &&
                                state.authGeneration == checkAuth &&
                                inboxState.openResult === displayed &&
                                resultInbox.currentResult(entry, displayed.epoch) &&
                                state.sessions[original.key] === original &&
                                sessionAccess.canDisplayProfile(source.profile)
                        }
                    }
                },
        )
    }

    LaunchedEffect(inboxState.requestedPrompt, inboxItems) {
        val target = inboxState.requestedPrompt ?: return@LaunchedEffect
        val cleared =
            inboxState.clearStalePromptIfMissing(target, inboxItems) { entry ->
                directoryRouter
                    .identityIndex()
                    .findLocalSession(entry, state.sessions.values)
                    ?.key == target.sessionKey
            }
        if (cleared && sessionKey == target.sessionKey) {
            state.hint = "这项请求已处理或更新"
        }
    }

    LaunchedEffect(sessionKey, currentRoomKey) {
        inboxState.clearForSessionOrRoomChange(sessionKey, currentRoomKey)
    }

    if (inboxState.showResults && state.logged) {
        ResultHistoryDialog(
            onDismiss = { inboxState.closeResultsHistory() },
            results = resultAccess.resultEntries,
            onResult = { result -> resultCoordinator.showResultDetails(result) },
        )
    }
}

@Composable
internal fun RootTemporaryTaskReviewSheetHost(
    selection: TemporaryTaskReview,
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    collaboration: CollaborationStoresHandle,
    homeNav: RootHomeNavigationOwner,
    resultAccess: RootResultAndInboxAccess,
    minimal: Boolean,
    approvalJobSelections: ApprovalJobSelectionStore,
) {
    val state = identity.state
    val taskAccess = workspace.taskAccess
    val sessionAccess = workspace.access
    val accountLibrary = collaboration.accountLibrary
    val parity = homeNav.parity
    val navigation = homeNav.navigation
    val scheduleNavigation = homeNav.scheduleNavigation
    val sessionNavigation = homeNav.sessionNavigation
    val inboxState = homeNav.inboxState
    val source = selection.item.source
    val owner = source.owner
    val targetProfile = source.profile

    fun currentReview() =
        parity.review === selection &&
            taskAccess.active &&
            navigation.overlay == selection.origin.overlay &&
            navigation.workspace == selection.origin.workspace &&
            state.current.key == selection.origin.sessionKey

    TemporaryTaskSheet(
        selection = selection,
        access = taskAccess,
        scope = identity.scope,
        markers = directory.markers,
        artifacts = accountLibrary.visible,
        onOpenArtifact = { artifact ->
            if (currentReview() &&
                navigation.isCurrentOrigin(selection.origin, state.current) &&
                accountLibrary.canRead(artifact)
            ) {
                parity.review = null
                parity.activeRoute = null
                navigation.showDetail(HermesWorkspace.Library(artifact.profile, artifact.id))
            }
        },
        allowSessionApproval =
            sessionAccess.canChat(targetProfile) &&
                isPrivateAuthorityContract(workspace.chatContracts[targetProfile]),
        progressiveLongerApproval = minimal,
        current = ::currentReview,
        onStop = { item ->
            if (currentReview()) {
                parity.review = null
                parity.chooseStop(state.current, source.location, item)
            }
        },
        onEnter = enter@{ item ->
            if (!currentReview() ||
                !navigation.isCurrentOrigin(selection.origin, state.current) ||
                owner == null ||
                !taskAccess.retains(owner, source.sessionId?.takeIf(String::isNotBlank)) ||
                !scheduleNavigation.canLeaveWorkspace() ||
                !scheduleNavigation.canLeavePane()
            ) {
                parity.review = null
                state.hint = "原页面已变化。请重新选择任务。"
                return@enter
            }
            val exact = taskAccess.resolve(source.location, true)
            val sid = source.sessionId
            val entered =
                when {
                    exact != null ->
                        sessionNavigation.openLocalEntry(
                            ConversationReads.Entry(exact, resultAccess.localSnapshot(exact)),
                        )
                    source.location != null || sid.isNullOrBlank() -> false
                    else ->
                        sessionNavigation.openSession(
                            id = sid,
                            rowId = null,
                            profile = targetProfile,
                            sourceHint = if (source.schedule != null) "cron" else null,
                        ) { target, entry ->
                            taskAccess.retains(owner, sid) &&
                                target.botProfile == targetProfile &&
                                !sessionAccess.isSessionDenied(target) &&
                                !target.previewUnavailable &&
                                entry?.allKnownKeys()?.none {
                                    taskAccess.sessionHidden(targetProfile, it)
                                } != false
                        }
                }
            parity.review = null
            if (!entered) {
                state.hint = "无法核实原对话。请刷新后查看。"
                return@enter
            }
            parity.activeRoute = null
            if (exact != null && item.source.pendingCard(exact) != null) {
                inboxState.requestPrompt(
                    InboxTarget.Prompt(
                        exact.key,
                        exact.live?.startedAt,
                        source.prompt?.promptSection(),
                    ),
                )
            }
        },
        onDismiss = { if (parity.review === selection) parity.review = null },
        approvalJobSelections = approvalJobSelections,
        approvalAccountKey = identity.accountKey,
    )
}

@Composable
internal fun RootHiddenResultAndRoomsHost(
    resultInbox: ResultInboxStore,
    groups: HostedGroups,
    access: RootSessionAccessPolicy,
    minimal: Boolean,
    homeNav: RootHomeNavigationOwner,
    coordinator: RootResultAndInboxCoordinator,
    pendingGroups: List<InboxTarget.Group>,
) {
    val inboxState = homeNav.inboxState
    val navigation = homeNav.navigation
    val canDisplayProfile = access::canDisplayProfile
    val hiddenResult = coordinator.hiddenResult
    val activeResult = coordinator.activeResult
    if (hiddenResult != null) {
        StandardModeRequest(
            stringResource(
                if (hiddenResult.kind == ResultKind.Group) {
                    R.string.parity_mode_review_group
                } else {
                    R.string.parity_mode_review_task
                },
            ),
            onCancel = { inboxState.clearRequestedResult(activeResult) },
            onContinue = {
                if (inboxState.isOwnerCurrent() &&
                    inboxState.requestedResult === activeResult &&
                    activeResult != null &&
                    inboxState.noticeOpenings.permitted() &&
                    resultInbox.validNotification(activeResult)
                ) {
                    homeNav.changeMode(UsageMode.Standard, false)
                }
            },
        )
    } else if (minimal) {
        inboxState.effectiveRequestedRooms(minimal)?.let { keys ->
            val pending = pendingGroups.filter { it.room.key in keys }
            val only = pending.singleOrNull()
            if (pending.isEmpty()) {
                LaunchedEffect(keys) { inboxState.clearRooms() }
            } else {
                StandardModeRequest(
                    only?.let {
                        stringResource(
                            R.string.parity_mode_review_room,
                            LocalHermesLocale.current.isolateTitle(it.room.name),
                        )
                    } ?: stringResource(R.string.parity_mode_review_rooms),
                    onCancel = { inboxState.clearRooms() },
                    onContinue = {
                        inboxState.clearRooms()
                        if (only != null &&
                            groups.canReadRoom(only.room) &&
                            canDisplayProfile(only.room.profile)
                        ) {
                            homeNav.changeMode(UsageMode.Standard, true)
                            homeNav.sessionNavigation.openGroup(only.room)
                            inboxState.requestGroupAction(only)
                        } else if (pending.size > 1) {
                            homeNav.changeMode(UsageMode.Standard, false)
                            navigation.page = HomePage.Messages
                            navigation.groups = true
                        }
                    },
                )
            }
        }
    }
}
