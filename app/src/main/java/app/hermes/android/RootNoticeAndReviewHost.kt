package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Result notice review, group progress banner, reading-target lifecycle, and result dialog
 * extracted out of `MainActivityKt.Root` (#1759).
 */
@Composable
internal fun RootResultNoticeHost(
    activity: MainActivity,
    state: ChatState,
    dashboardAccount: DashboardAccount?,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    groups: HostedGroups,
    resultInbox: ResultInboxStore,
    noticeOpenings: NoticeOpenings,
    resultLock: AndroidPhoneLock,
    resultProfiles: List<String>?,
    resultEntries: List<TaskResult>,
    resultEpoch: Long,
    minimal: Boolean,
    activeResult: ResultNoticeTap?,
    requestedResult: ResultNoticeTap?,
    getRequestedResult: () -> ResultNoticeTap?,
    setRequestedResult: (ResultNoticeTap?) -> Unit,
    requestedItem: TaskResult?,
    requestedSource: ResultSource?,
    hiddenResult: ResultSource?,
    canOpenResult: Boolean,
    openResult: ResultReadingTarget?,
    getOpenResult: () -> ResultReadingTarget?,
    setOpenResult: (ResultReadingTarget?) -> Unit,
    cachedNotice: String?,
    setCachedNotice: (String?) -> Unit,
    canDisplayProfile: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    canPresentResult: (ResultSource) -> Boolean,
    evictUnavailablePhysicalSession: (String) -> Unit,
    openResultDiscussion: (TaskResult, Int, TaskResult, Long, ResultReadingTarget?) -> Boolean,
) {
    val curGetRequestedResult by rememberUpdatedState(getRequestedResult)
    val curSetRequestedResult by rememberUpdatedState(setRequestedResult)
    val curGetOpenResult by rememberUpdatedState(getOpenResult)
    val curSetOpenResult by rememberUpdatedState(setOpenResult)
    val curSetCachedNotice by rememberUpdatedState(setCachedNotice)
    val curCanDisplayProfile by rememberUpdatedState(canDisplayProfile)
    val curIsSessionDenied by rememberUpdatedState(isSessionDenied)
    val curCanPresentResult by rememberUpdatedState(canPresentResult)
    val curEvictPhysical by rememberUpdatedState(evictUnavailablePhysicalSession)
    val curOpenResultDiscussion by rememberUpdatedState(openResultDiscussion)
    var retryNotice by remember(activeResult) { mutableStateOf(false) }
    ResultNoticeEffect(
        requestedResult,
        curGetRequestedResult,
        activeResult,
        state.logged,
        requestedSource,
        retryNotice,
        profiles.directoryVerified,
        profiles.directoryDenied,
        profiles.directoryError,
        minimal,
        canOpenResult,
    ) { tap ->
        if (activeResult == null || !resultLock.unlocked() || !resultInbox.validNotification(tap)) {
            curSetRequestedResult(null)
            return@ResultNoticeEffect
        }
        val key = tap.key
        if (!canOpenResult || retryNotice) return@ResultNoticeEffect
        if (!state.logged || hiddenResult != null) return@ResultNoticeEffect
        if (!profiles.directoryVerified && !profiles.directoryDenied && profiles.directoryError.isBlank()) {
            return@ResultNoticeEffect
        }
        val account = dashboardAccount
        if (account == null ||
            requestedItem == null ||
            requestedSource == null ||
            !requestedSource.visibleTo(resultProfiles) ||
            profiles.directoryDenied ||
            minimal &&
            requestedSource.kind != ResultKind.Native
        ) {
            curSetRequestedResult(null)
            state.hint = "此结果目前无法访问"
            return@ResultNoticeEffect
        }
        val generation = state.authGeneration
        val review =
            reviewResultNotice(
                account,
                requestedItem,
                profiles,
                sprint,
                groups,
                curEvictPhysical,
            ) {
                curGetRequestedResult() === tap &&
                    noticeOpenings.permitted() &&
                    state.logged &&
                    state.authGeneration == generation &&
                    activity.dashboard.account === account &&
                    resultInbox.validNotification(tap) &&
                    resultLock.unlocked()
            }
        currentCoroutineContext().ensureActive()
        if (curGetRequestedResult() !== tap) return@ResultNoticeEffect
        if (!noticeOpenings.permitted()) {
            curSetRequestedResult(null)
            return@ResultNoticeEffect
        }
        if (review.access == ResultNoticeAccess.Retry && resultInbox.validNotification(tap)) {
            retryNotice = true
            return@ResultNoticeEffect
        }
        curSetRequestedResult(null)
        if (review.result == null || !resultInbox.validNotification(tap)) {
            resultInbox.invalidateDeniedNotifications()
            state.hint = "无法核实这条通知，请回到消息列表查看"
            return@ResultNoticeEffect
        }
        curSetCachedNotice(key.takeIf { review.access == ResultNoticeAccess.Cached })
        if (resultInbox.currentResult(requestedItem, resultEpoch)) {
            curSetOpenResult(ResultReadingTarget(requestedItem, resultEpoch, review.result))
        }
    }
    if (activeResult != null &&
        state.logged &&
        canOpenResult &&
        !minimal &&
        requestedSource?.kind == ResultKind.Group
    ) {
        GroupNoticeProgress(
            retryNotice,
            onRetry = { if (curGetRequestedResult() === activeResult) retryNotice = false },
            onDismiss = { if (curGetRequestedResult() === activeResult) curSetRequestedResult(null) },
        )
    }
    val displayed = openResult
    val shownEntry =
        displayed?.let { target ->
            resultEntries.singleOrNull { entry ->
                target.stored.key == entry.key &&
                    target.display(entry) != null &&
                    noticeOpenings.permitted() &&
                    resultInbox.currentResult(entry, target.epoch)
            }
        }
    LaunchedEffect(displayed, shownEntry) {
        if (displayed != null && curGetOpenResult() === displayed && shownEntry == null) curSetOpenResult(null)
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
                    !curIsSessionDenied(it)
            }
        val checkAuth = state.authGeneration
        ResultDialog(
            item,
            resultProfiles,
            cachedOnly = cachedNotice == item.key,
            onRead = {
                if (entry.unread) {
                    resultInbox.readVisibleBatch(
                        displayed.epoch,
                        listOf(entry),
                        allowed = {
                            state.logged &&
                                state.authGeneration == checkAuth &&
                                curGetOpenResult() === displayed &&
                                noticeOpenings.permitted() &&
                                resultLock.unlocked() &&
                                curCanPresentResult(entry.source)
                        },
                        markNotes = {},
                    )
                }
            },
            onSource =
                if (cachedNotice != item.key &&
                    (source.kind == ResultKind.Native || source.kind == ResultKind.Group) &&
                    source.profile != null &&
                    curCanDisplayProfile(source.profile)
                ) {
                    {
                        if (curOpenResultDiscussion(item, checkAuth, entry, displayed.epoch, displayed)) {
                            curSetOpenResult(null)
                        } else {
                            state.hint = "无法核实原讨论，请回到消息列表查看"
                        }
                    }
                } else {
                    null
                },
            onDismiss = { if (curGetOpenResult() === displayed) curSetOpenResult(null) },
            onCheckStorage =
                storageSession?.takeUnless { cachedNotice == item.key }?.let { original ->
                    suspend {
                        resultInbox.checkReplyStorage(item, original, sprint, checkAuth) {
                            state.logged &&
                                state.authGeneration == checkAuth &&
                                curGetOpenResult() === displayed &&
                                resultInbox.currentResult(entry, displayed.epoch) &&
                                state.sessions[original.key] === original &&
                                curCanDisplayProfile(source.profile)
                        }
                    }
                },
        )
    }
}

/**
 * Temporary task review sheet and result history dialog extracted out of `MainActivityKt.Root` (#1759).
 * Preserves the parent-scoped [approvalJobSelections] store without creating a replacement.
 */
@Composable
internal fun RootTemporaryTaskSheetHost(
    state: ChatState,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    scope: CoroutineScope,
    markers: MessageReadState,
    accountLibrary: AccountLibrary,
    chatContracts: Map<String, NativeChatContract>,
    minimal: Boolean,
    showResults: Boolean,
    onDismissResults: () -> Unit,
    resultEntries: List<TaskResult>,
    onShowResultDetails: (TaskResult) -> Unit,
    setRequestedPrompt: (InboxTarget.Prompt?) -> Unit,
    canChat: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    localSnapshot: (SessionState) -> UnreadSnapshot,
    openLocalEntry: (ConversationReads.Entry) -> Boolean,
    openWorkspaceSession: (String, String?, String?, ((SessionState, DirectorySession?) -> Boolean)) -> Boolean,
    approvalJobSelections: ApprovalJobSelectionStore,
    accountKey: String,
) {
    parity.review?.let { selection ->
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
            scope = scope,
            markers = markers,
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
            allowSessionApproval = canChat(targetProfile) && isPrivateAuthorityContract(chatContracts[targetProfile]),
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
                        exact != null -> openLocalEntry(ConversationReads.Entry(exact, localSnapshot(exact)))
                        source.location != null || sid.isNullOrBlank() -> false
                        else ->
                            openWorkspaceSession(
                                sid,
                                targetProfile,
                                if (source.schedule != null) "cron" else null,
                            ) { target, entry ->
                                taskAccess.retains(owner, sid) &&
                                    target.botProfile == targetProfile &&
                                    !isSessionDenied(target) &&
                                    !target.previewUnavailable &&
                                    entry?.allKnownKeys()?.none { taskAccess.sessionHidden(targetProfile, it) } != false
                            }
                    }
                parity.review = null
                if (!entered) {
                    state.hint = "无法核实原对话。请刷新后查看。"
                    return@enter
                }
                parity.activeRoute = null
                if (exact != null && item.source.pendingCard(exact) != null) {
                    setRequestedPrompt(
                        InboxTarget.Prompt(exact.key, exact.live?.startedAt, source.prompt?.promptSection()),
                    )
                }
            },
            onDismiss = { if (parity.review === selection) parity.review = null },
            approvalJobSelections = approvalJobSelections,
            approvalAccountKey = accountKey,
        )
    }

    if (showResults && state.logged) {
        ResultHistoryDialog(
            onDismiss = onDismissResults,
            results = resultEntries,
            onResult = onShowResultDetails,
        )
    }
}

/**
 * Standard-mode escalation prompts for hidden results and pending group requests
 * extracted out of `MainActivityKt.Root` (#1759).
 */
@Composable
internal fun RootStandardModeRequests(
    hiddenResult: ResultSource?,
    activeResult: ResultNoticeTap?,
    getRequestedResult: () -> ResultNoticeTap?,
    setRequestedResult: (ResultNoticeTap?) -> Unit,
    noticeOpenings: NoticeOpenings,
    resultInbox: ResultInboxStore,
    minimal: Boolean,
    requestedRooms: Set<String>?,
    clearRequestedRooms: () -> Unit,
    pendingGroups: List<InboxTarget.Group>,
    groups: HostedGroups,
    navigation: MobileNavigation,
    canDisplayProfile: (String?) -> Boolean,
    changeMode: (UsageMode, Boolean) -> Unit,
    openGroup: (HostedGroupRoom) -> Unit,
    setRequestedGroupAction: (InboxTarget.Group?) -> Unit,
) {
    val currentClearRequestedRooms by rememberUpdatedState(clearRequestedRooms)
    if (hiddenResult != null) {
        StandardModeRequest(
            stringResource(
                if (hiddenResult.kind == ResultKind.Group) {
                    R.string.parity_mode_review_group
                } else {
                    R.string.parity_mode_review_task
                },
            ),
            onCancel = { if (getRequestedResult() === activeResult) setRequestedResult(null) },
            onContinue = {
                if (getRequestedResult() === activeResult &&
                    activeResult != null &&
                    noticeOpenings.permitted() &&
                    resultInbox.validNotification(activeResult)
                ) {
                    changeMode(UsageMode.Standard, false)
                }
            },
        )
    } else if (minimal) {
        requestedRooms?.let { keys ->
            val pending = pendingGroups.filter { it.room.key in keys }
            val only = pending.singleOrNull()
            if (pending.isEmpty()) {
                LaunchedEffect(keys) { currentClearRequestedRooms() }
            } else {
                StandardModeRequest(
                    only?.let {
                        stringResource(
                            R.string.parity_mode_review_room,
                            LocalHermesLocale.current.isolateTitle(it.room.name),
                        )
                    } ?: stringResource(R.string.parity_mode_review_rooms),
                    onCancel = clearRequestedRooms,
                    onContinue = {
                        clearRequestedRooms()
                        if (only != null && groups.canReadRoom(only.room) && canDisplayProfile(only.room.profile)) {
                            changeMode(UsageMode.Standard, true)
                            openGroup(only.room)
                            setRequestedGroupAction(only)
                        } else if (pending.size > 1) {
                            changeMode(UsageMode.Standard, false)
                            navigation.page = HomePage.Messages
                            navigation.groups = true
                        }
                    },
                )
            }
        }
    }
}
