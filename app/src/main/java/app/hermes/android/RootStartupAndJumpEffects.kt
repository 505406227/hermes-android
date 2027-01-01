package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.material3.DrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle

/**
 * External quick-reply return and agent progress notification jump handlers
 * extracted out of `MainActivityKt.Root` (#1759).
 */
@Composable
internal fun RootQuickReplyAndProgressJumpEffects(
    activity: MainActivity,
    ctx: Context,
    state: ChatState,
    api: Api,
    accountKey: String,
    dashboardAccount: DashboardAccount?,
    profiles: BotProfileStore,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    scheduleNavigation: ScheduleNavigation,
    verifiedRoutes: List<String>,
    canListSessions: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    localSnapshot: (SessionState) -> UnreadSnapshot,
    openLocalEntry: (ConversationReads.Entry) -> Boolean,
    openWorkspaceSession: (String, String?, ((SessionState, DirectorySession?) -> Boolean)) -> Boolean,
) {
    val curCanListSessions by rememberUpdatedState(canListSessions)
    val curIsSessionDenied by rememberUpdatedState(isSessionDenied)
    val curLocalSnapshot by rememberUpdatedState(localSnapshot)
    val curOpenLocalEntry by rememberUpdatedState(openLocalEntry)
    val curOpenWorkspaceSession by rememberUpdatedState(openWorkspaceSession)
    LaunchedEffect(activity.pendingQuickReplyReturn, profiles.directoryVerified, state.logged) {
        val record = activity.pendingQuickReplyReturn ?: return@LaunchedEffect
        if (!state.logged || !profiles.directoryVerified) return@LaunchedEffect
        if (!activity.consumeQuickReplyReturn(record)) return@LaunchedEffect
        val activeAccount = dashboardAccount
        val matchesAccount =
            activeAccount != null &&
                externalHandoffAccountHash(activeAccount.storage.identity) == record.accountKeyHash &&
                activeAccount.api.origin
                    .toString()
                    .trimEnd('/') == record.origin.trimEnd('/')
        if (!matchesAccount ||
            !curCanListSessions(record.profile) ||
            taskAccess.sessionHidden(record.profile, record.sessionId)
        ) {
            Toast.makeText(ctx, "请连接原账号后打开原会话核对草稿。", Toast.LENGTH_LONG).show()
            return@LaunchedEffect
        }
        val opened =
            curOpenWorkspaceSession(record.sessionId, record.profile) { target, directory ->
                target.botProfile == record.profile &&
                    target.hostedRoomKey == null &&
                    !target.previewUnavailable &&
                    !curIsSessionDenied(target) &&
                    directory?.archived != true &&
                    directory?.allKnownKeys()?.any { taskAccess.sessionHidden(record.profile, it) } != true
            }
        if (opened) {
            val current = state.current
            if (current.botProfile == record.profile &&
                current.sessionId == record.sessionId &&
                current.hostedRoomKey == null &&
                !current.placeholderSid &&
                !current.previewUnavailable &&
                !curIsSessionDenied(current) &&
                !taskAccess.sessionHidden(record.profile, record.sessionId)
            ) {
                current.absorbPendingExternalDrafts(
                    state.drafts,
                    localSessionSlot(record.profile, record.sessionId, localArchive = false),
                )
            }
        }
    }
    val currentProgressJumpLocale by rememberUpdatedState(LocalHermesLocale.current)
    LaunchedEffect(
        activity.pendingAgentProgressJump,
        profiles.directoryVerified,
        profiles.directoryDenied,
        state.logged,
        state.restored,
        parity.agentProgressPublisher,
    ) {
        val route = activity.pendingAgentProgressJump ?: return@LaunchedEffect
        if (!state.logged) {
            if (activity.consumeAgentProgressJump(route)) {
                Toast
                    .makeText(ctx, AgentProgressCopy.staleJumpNoAccount(currentProgressJumpLocale), Toast.LENGTH_LONG)
                    .show()
            }
            return@LaunchedEffect
        }
        if (profiles.directoryDenied) {
            if (activity.consumeAgentProgressJump(route)) {
                Toast
                    .makeText(ctx, AgentProgressCopy.staleJumpDenied(currentProgressJumpLocale), Toast.LENGTH_LONG)
                    .show()
            }
            return@LaunchedEffect
        }
        if (!state.restored || !profiles.directoryVerified) return@LaunchedEffect
        if (!activity.consumeAgentProgressJump(route)) return@LaunchedEffect
        val authorizedSet =
            filterAuthorizedProgressProfiles(
                profiles = verifiedRoutes,
                isDirectoryDenied = { prof -> !curCanListSessions(prof) },
            )
        val localCandidates =
            buildList {
                addAll(state.sessions.values)
                if (state.sessions[state.composer.key] !== state.composer) add(state.composer)
            }
        val localMatches =
            localCandidates.filter { target ->
                target.botProfile == route.profileKey &&
                    target.hostedRoomKey == null &&
                    !target.stale &&
                    !target.archivedKnown &&
                    !curIsSessionDenied(target) &&
                    (
                        target.sessionId == route.sessionKey ||
                            target.storedSessionId == route.sessionKey ||
                            target.key == route.sessionKey
                    )
            }
        val localTarget = localMatches.singleOrNull()
        val dirKey = profileSessionKey(route.profileKey, route.sessionKey)
        val dirMatches =
            state.directory.sessions().filter { row ->
                row.sessionId == dirKey || row.storedSessionId == dirKey
            }
        val dirTarget = dirMatches.singleOrNull()
        val validation =
            validateAgentProgressJumpRoute(
                route = route,
                activeAccountId = accountKey,
                activeServerOrigin = api.origin.toString(),
                authorizedProfiles = authorizedSet,
                isExpiredOrDismissed = parity.agentProgressPublisher.isRouteDismissedOrSuperseded(route),
                isSessionValid = { profileKey, sessionKey, runKey ->
                    when {
                        localMatches.size > 1 || dirMatches.size > 1 -> false
                        localTarget != null -> {
                            val live = localTarget.live
                            val runValid =
                                isAgentProgressLocalRunValid(
                                    routeRunKey = runKey,
                                    routeSessionKey = sessionKey,
                                    liveRunKey = live?.startedAt?.toString(),
                                    liveFinished = live?.finished == true,
                                )
                            val dirBlocked =
                                dirTarget != null &&
                                    (
                                        dirTarget.archived ||
                                            !dirTarget.allowsWorkspaceTarget(profileKey) {
                                                taskAccess.sessionHidden(profileKey, it)
                                            }
                                    )
                            runValid && !dirBlocked
                        }
                        dirTarget != null ->
                            !dirTarget.archived &&
                                dirTarget.allowsWorkspaceTarget(profileKey) {
                                    taskAccess.sessionHidden(profileKey, it)
                                } &&
                                !taskAccess.sessionHidden(profileKey, sessionKey)
                        else -> false
                    }
                },
            )
        if (validation !is AgentProgressJumpValidation.Valid) {
            Toast
                .makeText(ctx, AgentProgressCopy.staleJumpDenied(currentProgressJumpLocale), Toast.LENGTH_LONG)
                .show()
            return@LaunchedEffect
        }
        if (!scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) {
            Toast
                .makeText(ctx, AgentProgressCopy.staleJumpFinishEdit(currentProgressJumpLocale), Toast.LENGTH_LONG)
                .show()
            return@LaunchedEffect
        }
        val opened =
            when {
                localTarget != null ->
                    curOpenLocalEntry(
                        ConversationReads.Entry(localTarget, curLocalSnapshot(localTarget)),
                    )
                dirTarget != null -> {
                    val sid = dirTarget.sessionId.rawSessionId().ifBlank { route.sessionKey }
                    curOpenWorkspaceSession(sid, route.profileKey) { target, directory ->
                        target.botProfile == route.profileKey &&
                            target.hostedRoomKey == null &&
                            !target.previewUnavailable &&
                            !curIsSessionDenied(target) &&
                            directory?.archived != true &&
                            directory?.allKnownKeys()?.any {
                                taskAccess.sessionHidden(route.profileKey, it)
                            } != true
                    }
                }
                else -> false
            }
        if (!opened) {
            Toast
                .makeText(ctx, AgentProgressCopy.staleJumpOpenFailed(currentProgressJumpLocale), Toast.LENGTH_LONG)
                .show()
        }
    }
}

/**
 * Startup usage-mode selection, phone editor persistence, handoff, task destination,
 * and drawer directory polling effects extracted out of `MainActivityKt.Root` (#1759).
 */
@Composable
internal fun RootStartupModeAndHandoffEffects(
    activity: MainActivity,
    state: ChatState,
    api: Api,
    prefs: SharedPreferences,
    accountKey: String,
    dashboardAccount: DashboardAccount?,
    session: SessionState,
    profiles: BotProfileStore,
    startupProfiles: BotProfileCache?,
    sprint: SprintWorkspaceController,
    groups: HostedGroups,
    personalAccess: PersonalSessionAccess,
    taskAccess: TaskAccess,
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    directoryPolling: DirectoryPolling,
    drawer: DrawerState,
    workspace: HermesWorkspace?,
    resultLock: AndroidPhoneLock,
    usageMode: UsageMode,
    minimal: Boolean,
    initialPage: HomePage?,
    foreground: Lifecycle.State,
    getRequestedResult: () -> ResultNoticeTap?,
    getRequestedPrompt: () -> InboxTarget.Prompt?,
    getRequestedGroupAction: () -> InboxTarget.Group?,
    getRequestedLocation: () -> GroupEventLocation?,
    getOpenResult: () -> ResultReadingTarget?,
    canDisplayProfile: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    roomSlot: (SessionState) -> String?,
    chooseRecentPrivate: () -> Unit,
    savePhoneEditor: () -> Unit,
    saveReadingPositionNow: (SessionState) -> Unit,
    openWorkspaceSession: (String, String?, String?, ((SessionState, DirectorySession?) -> Boolean)) -> Boolean,
) {
    val curGetRequestedResult by rememberUpdatedState(getRequestedResult)
    val curGetRequestedPrompt by rememberUpdatedState(getRequestedPrompt)
    val curGetRequestedGroupAction by rememberUpdatedState(getRequestedGroupAction)
    val curGetRequestedLocation by rememberUpdatedState(getRequestedLocation)
    val curGetOpenResult by rememberUpdatedState(getOpenResult)
    val curCanDisplayProfile by rememberUpdatedState(canDisplayProfile)
    val curIsSessionDenied by rememberUpdatedState(isSessionDenied)
    val curRoomSlot by rememberUpdatedState(roomSlot)
    val curChooseRecentPrivate by rememberUpdatedState(chooseRecentPrivate)
    val curSavePhoneEditor by rememberUpdatedState(savePhoneEditor)
    val curSaveReadingPositionNow by rememberUpdatedState(saveReadingPositionNow)
    val curOpenWorkspaceSession by rememberUpdatedState(openWorkspaceSession)
    var startupModeChecked by remember(state, accountKey, state.authGeneration) { mutableStateOf(false) }
    LaunchedEffect(state.restored, profiles.directoryVerified, usageMode, state.directory.hasResult, state.directory.error) {
        if (!startupModeChecked && state.restored && profiles.directoryVerified) {
            val savedNewChat =
                prefs.getString("mo_current_editor:$accountKey", null) != null && state.current === state.composer
            if (minimal &&
                navigation.page == HomePage.Chat &&
                initialPage == null &&
                !savedNewChat &&
                curGetRequestedResult() == null &&
                curGetRequestedPrompt() == null &&
                curGetRequestedGroupAction() == null &&
                curGetRequestedLocation() == null &&
                curGetOpenResult() == null
            ) {
                if (!state.directory.hasResult &&
                    state.directory.error == null &&
                    state.current === state.composer &&
                    !state.composer.hasComposerDraft
                ) {
                    return@LaunchedEffect
                }
                curChooseRecentPrivate()
            }
            startupModeChecked = true
        }
    }
    LaunchedEffect(
        state.logged,
        state.queueRestoreReady,
        startupModeChecked,
        state.currentKey,
        state.composer.botProfile,
        state.composer.hasComposerDraft,
    ) {
        if (startupModeChecked || state.composer.hasComposerDraft) curSavePhoneEditor()
    }
    val openedAtInteraction = remember(dashboardAccount) { activity.lastInteractionAt }
    LaunchedEffect(
        dashboardAccount,
        state.logged,
        state.queueRestoreReady,
        state.currentKey,
        state.current.botProfile,
        profiles.directoryVerified,
        profiles.directoryDenied,
        foreground,
    ) {
        val account = dashboardAccount ?: return@LaunchedEffect
        val handoff = account.startupHandoff ?: return@LaunchedEffect
        if (!state.logged ||
            activity.dashboard.account !== account ||
            api.phone?.identity?.userId != handoff.home ||
            activity.lastInteractionAt != openedAtInteraction ||
            startupProfiles?.phonePreviewEpoch(handoff.bot) != handoff.previewEpoch ||
            foreground != Lifecycle.State.RESUMED ||
            !resultLock.unlocked()
        ) {
            account.startupHandoff = null
            return@LaunchedEffect
        }
        if (!state.queueRestoreReady || state.current !== session) return@LaunchedEffect
        if (state.current === state.composer && state.current.botProfile == null && !profiles.directoryDenied) {
            return@LaunchedEffect
        }
        account.startupHandoff = null
        val (_, readingApplied) =
            applyPhoneStartupHandoff(
                handoff = handoff,
                accountKey = accountKey,
                current = state.current,
                isComposer = state.current === state.composer,
                canDisplay = { bot ->
                    bot != null &&
                        curCanDisplayProfile(bot) &&
                        bot in
                        api.nativeGateway.knownDirectory
                            ?.profiles
                            .orEmpty() &&
                        !sprint.isDirectoryDenied(bot)
                },
                sessionDenied = { target ->
                    curIsSessionDenied(target) ||
                        target.knownSessionKeys().any {
                            it in personalAccess.pending || taskAccess.sessionHidden(target.botProfile, it)
                        } ||
                        curRoomSlot(target)?.let(groups::roomForDraft) != null
                },
            )
        if (readingApplied) curSaveReadingPositionNow(state.current)
    }
    LaunchedEffect(dashboardAccount, startupModeChecked, profiles.directoryVerified) {
        val account = dashboardAccount ?: return@LaunchedEffect
        val destination = account.taskDestination ?: return@LaunchedEffect
        if (!startupModeChecked || !profiles.directoryVerified || activity.dashboard.account !== account) {
            return@LaunchedEffect
        }
        account.taskDestination = null
        val profile = destination.owner.profile
        val sid = destination.sessionId
        val owner = taskAccess.owner(profile)
        if (owner == null ||
            owner.account != destination.owner.account ||
            !taskAccess.retains(owner, sid) ||
            navigation.workspace != null ||
            navigation.overlay != null ||
            !scheduleNavigation.canLeavePane() ||
            !scheduleNavigation.canLeaveWorkspace() ||
            curGetRequestedResult() != null ||
            curGetRequestedPrompt() != null ||
            curGetOpenResult() != null
        ) {
            state.hint = "未打开原任务。请在动态中重新选择。"
            return@LaunchedEffect
        }
        val opened =
            curOpenWorkspaceSession(
                sid,
                profile,
                if (destination.scheduled) "cron" else null,
            ) { target, entry ->
                taskAccess.retains(owner, sid) &&
                    target.botProfile == profile &&
                    !curIsSessionDenied(target) &&
                    !target.previewUnavailable &&
                    entry?.allKnownKeys()?.none { taskAccess.sessionHidden(profile, it) } != false
            }
        if (!opened) state.hint = "无法核对原任务。请在动态中刷新。"
    }
    LaunchedEffect(navigation.page, workspace) {
        val listVisible = navigation.page == HomePage.Messages || navigation.page == HomePage.History
        val activityVisible = (workspace as? HermesWorkspace.Directory)?.tab == HomeTab.Activity
        directoryPolling.drawer(listVisible && workspace == null || activityVisible || drawer.isOpen)
    }
}
