package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop

@Stable
private class PhoneEditorPersistenceOwner(
    val startupProfiles: BotProfileCache?,
    val savePhoneEditor: () -> Unit,
)

internal fun savePhoneEditorIfAllowed(
    isPhone: Boolean,
    prefs: SharedPreferences,
    accountKey: String,
    state: ChatState,
    knownDirectoryProfiles: Collection<String>,
    isDirectoryDenied: (String) -> Boolean,
    hasDraftGroupRoom: (String) -> Boolean,
    canEditTarget: (SessionState) -> Boolean,
    previewEpoch: (String) -> String?,
): Boolean {
    if (!isPhone || !state.logged || !state.queueRestoreReady || state.current !== state.composer) return false
    val editor = state.composer
    val bot = editor.botProfile ?: return false
    if (!canEditTarget(editor) ||
        hasDraftGroupRoom(editor.composerSlot) ||
        bot !in knownDirectoryProfiles ||
        isDirectoryDenied(bot)
    ) {
        return false
    }
    val epoch = previewEpoch(bot) ?: return false
    val drafts = state.drafts ?: return false
    savePhoneStartupEditor(prefs, accountKey, drafts, editor, epoch)
    return true
}

internal fun flushPhoneEditorAndReadingPositionOnStop(
    isPhone: Boolean,
    logged: Boolean,
    current: SessionState,
    savePhoneEditor: () -> Unit,
    saveReadingPositionNow: (SessionState) -> Unit,
) {
    if (isPhone && logged) {
        current.flushEditorDraft()
        if (current.hasComposerDraft) savePhoneEditor()
    }
    saveReadingPositionNow(current)
}

@Composable
private fun rememberPhoneEditorPersistence(
    activity: MainActivity,
    api: Api,
    accountKey: String,
    prefs: SharedPreferences,
    state: ChatState,
    session: SessionState,
    showVerifiedHistory: Boolean,
    groups: HostedGroups,
    sprint: SprintWorkspaceController,
    access: RootSessionAccessPolicy,
): PhoneEditorPersistenceOwner {
    val ctx = LocalContext.current
    val latestAccess by rememberUpdatedState(access)
    LaunchedEffect(session, session.historySessionId, showVerifiedHistory, state.logged) {
        if (!state.logged || !showVerifiedHistory) return@LaunchedEffect
        snapshotFlow { session.readingPositionRevision }
            .drop(1)
            .collectLatest {
                delay(300L)
                latestAccess.saveReadingPositionNow(session)
            }
    }
    DisposableEffect(session, state.logged) {
        onDispose { latestAccess.saveReadingPositionNow(session) }
    }
    val startupProfiles =
        remember(api, accountKey) {
            api.phone?.let { BotProfileCache(ctx.applicationContext, accountKey) }
        }

    fun savePhoneEditor() {
        savePhoneEditorIfAllowed(
            isPhone = api.phone != null,
            prefs = prefs,
            accountKey = accountKey,
            state = state,
            knownDirectoryProfiles =
                api.nativeGateway.knownDirectory
                    ?.profiles
                    .orEmpty(),
            isDirectoryDenied = sprint::isDirectoryDenied,
            hasDraftGroupRoom = { slot -> groups.roomForDraft(slot) != null },
            canEditTarget = latestAccess::canEditTarget,
            previewEpoch = { bot -> startupProfiles?.phonePreviewEpoch(bot) },
        )
    }
    val latestSavePhoneEditor by rememberUpdatedState(::savePhoneEditor)
    DisposableEffect(activity, state.logged) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) {
                    flushPhoneEditorAndReadingPositionOnStop(
                        isPhone = api.phone != null,
                        logged = state.logged,
                        current = state.current,
                        savePhoneEditor = { latestSavePhoneEditor() },
                        saveReadingPositionNow = latestAccess::saveReadingPositionNow,
                    )
                }
            }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }
    return PhoneEditorPersistenceOwner(
        startupProfiles = startupProfiles,
        savePhoneEditor = ::savePhoneEditor,
    )
}

@Stable
internal class RootStartupModeState {
    var checked by mutableStateOf(false)
}

@Composable
private fun MinimalStartupModeEffect(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    startupModeState: RootStartupModeState,
    usageMode: UsageMode,
    navigation: MobileNavigation,
    initialPage: HomePage?,
    inboxState: RootResultAndInboxState,
    chooseRecentPrivate: () -> Unit,
    savePhoneEditor: () -> Unit,
) {
    val state = identity.state
    val profiles = workspace.profiles
    val minimal = usageMode == UsageMode.Minimal
    val latestChooseRecentPrivate by rememberUpdatedState(chooseRecentPrivate)
    val latestSavePhoneEditor by rememberUpdatedState(savePhoneEditor)
    LaunchedEffect(
        state.restored,
        profiles.directoryVerified,
        usageMode,
        state.directory.hasResult,
        state.directory.error,
    ) {
        if (!startupModeState.checked && state.restored && profiles.directoryVerified) {
            val savedNewChat =
                identity.prefs.getString("mo_current_editor:${identity.accountKey}", null) != null &&
                    state.current === state.composer
            if (minimal &&
                navigation.page == HomePage.Chat &&
                initialPage == null &&
                !savedNewChat &&
                !inboxState.hasColdStartPendingTarget
            ) {
                if (!state.directory.hasResult &&
                    state.directory.error == null &&
                    state.current === state.composer &&
                    !state.composer.hasComposerDraft
                ) {
                    return@LaunchedEffect
                }
                latestChooseRecentPrivate()
            }
            startupModeState.checked = true
        }
    }
    LaunchedEffect(
        state.logged,
        state.queueRestoreReady,
        startupModeState.checked,
        state.currentKey,
        state.composer.botProfile,
        state.composer.hasComposerDraft,
    ) {
        if (startupModeState.checked || state.composer.hasComposerDraft) latestSavePhoneEditor()
    }
}

internal enum class StartupHandoffDecision {
    Wait,
    Clear,
    ApplyAndClear,
}

internal data class StartupHandoffLifecycleState(
    val seenStarted: Boolean = false,
    val seenResumed: Boolean = false,
    val leftForeground: Boolean = false,
) {
    fun onState(lifecycleState: Lifecycle.State): StartupHandoffLifecycleState {
        if (leftForeground) return this
        return when (lifecycleState) {
            Lifecycle.State.DESTROYED -> copy(leftForeground = true)
            Lifecycle.State.INITIALIZED,
            Lifecycle.State.CREATED,
            -> if (seenStarted || seenResumed) copy(leftForeground = true) else this
            Lifecycle.State.STARTED ->
                if (seenResumed) {
                    copy(leftForeground = true)
                } else {
                    copy(seenStarted = true)
                }
            Lifecycle.State.RESUMED ->
                copy(
                    seenStarted = true,
                    seenResumed = true,
                )
        }
    }

    fun onEvent(event: Lifecycle.Event): StartupHandoffLifecycleState =
        when (event) {
            Lifecycle.Event.ON_CREATE -> onState(Lifecycle.State.CREATED)
            Lifecycle.Event.ON_START -> onState(Lifecycle.State.STARTED)
            Lifecycle.Event.ON_RESUME -> onState(Lifecycle.State.RESUMED)
            Lifecycle.Event.ON_PAUSE,
            Lifecycle.Event.ON_STOP,
            Lifecycle.Event.ON_DESTROY,
            -> copy(leftForeground = true)
            Lifecycle.Event.ON_ANY -> this
        }
}

internal class StartupHandoffLifecycleGate(
    var state: StartupHandoffLifecycleState = StartupHandoffLifecycleState(),
)

internal fun evaluateStartupHandoffGate(
    logged: Boolean,
    sameAccount: Boolean,
    sameHome: Boolean,
    interacted: Boolean,
    previewEpochMatches: Boolean,
    unlocked: Boolean,
    lifecycleState: StartupHandoffLifecycleState,
    foreground: Lifecycle.State,
    queueRestoreReady: Boolean,
    currentMatchesSession: Boolean,
    composerAwaitingBot: Boolean,
): StartupHandoffDecision {
    val effectiveLifecycle = lifecycleState.onState(foreground)
    if (!logged ||
        !sameAccount ||
        !sameHome ||
        interacted ||
        !previewEpochMatches ||
        !unlocked ||
        effectiveLifecycle.leftForeground
    ) {
        return StartupHandoffDecision.Clear
    }
    if (foreground != Lifecycle.State.RESUMED) {
        return StartupHandoffDecision.Wait
    }
    if (!queueRestoreReady || !currentMatchesSession || composerAwaitingBot) {
        return StartupHandoffDecision.Wait
    }
    return StartupHandoffDecision.ApplyAndClear
}

internal fun isComposerAwaitingBot(
    state: ChatState,
    directoryDenied: Boolean,
): Boolean =
    state.current === state.composer &&
        state.current.botProfile == null &&
        !directoryDenied

@Composable
private fun PhoneStartupHandoffEffect(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    activity: MainActivity,
    session: SessionState,
    startupProfiles: BotProfileCache?,
    resultLock: AndroidPhoneLock,
) {
    val dashboardAccount = identity.dashboardAccount
    val api = identity.api
    val state = identity.state
    val profiles = workspace.profiles
    val foreground by activity.lifecycle.currentStateFlow.collectAsState()
    val latestAccess by rememberUpdatedState(workspace.access)
    val openedAtInteraction = remember(dashboardAccount, activity) { activity.lastInteractionAt }
    val lifecycleGate =
        remember(dashboardAccount, activity) {
            StartupHandoffLifecycleGate(StartupHandoffLifecycleState().onState(activity.lifecycle.currentState))
        }
    DisposableEffect(dashboardAccount, activity, api, resultLock) {
        val account = dashboardAccount ?: return@DisposableEffect onDispose {}
        val lockWatch =
            if (api.phone != null) {
                resultLock.observe {
                    lifecycleGate.state = lifecycleGate.state.copy(leftForeground = true)
                    account.startupHandoff = null
                }
            } else {
                null
            }
        var registering = true
        val observer =
            LifecycleEventObserver { _, event ->
                if (registering &&
                    (
                        event == Lifecycle.Event.ON_CREATE ||
                            event == Lifecycle.Event.ON_START ||
                            event == Lifecycle.Event.ON_RESUME
                    )
                ) {
                    lifecycleGate.state = lifecycleGate.state.onState(activity.lifecycle.currentState)
                    return@LifecycleEventObserver
                }
                lifecycleGate.state = lifecycleGate.state.onEvent(event)
                if (lifecycleGate.state.leftForeground ||
                    (event == Lifecycle.Event.ON_RESUME && !resultLock.unlocked())
                ) {
                    account.startupHandoff = null
                }
            }
        activity.lifecycle.addObserver(observer)
        registering = false
        lifecycleGate.state = lifecycleGate.state.onState(activity.lifecycle.currentState)
        if (lifecycleGate.state.leftForeground ||
            (activity.lifecycle.currentState == Lifecycle.State.RESUMED && !resultLock.unlocked())
        ) {
            account.startupHandoff = null
        }
        onDispose {
            activity.lifecycle.removeObserver(observer)
            lockWatch?.close()
        }
    }
    LaunchedEffect(
        activity,
        foreground,
        dashboardAccount,
        state.logged,
        state.queueRestoreReady,
        state.currentKey,
        state.current.botProfile,
        profiles.directoryVerified,
        profiles.directoryDenied,
    ) {
        val account = dashboardAccount ?: return@LaunchedEffect
        val handoff = account.startupHandoff ?: return@LaunchedEffect
        val effectiveForeground = activity.lifecycle.currentState
        lifecycleGate.state = lifecycleGate.state.onState(effectiveForeground)
        val decision =
            evaluateStartupHandoffGate(
                logged = state.logged,
                sameAccount = activity.dashboard.account === account,
                sameHome =
                    api.phone
                        ?.identity
                        ?.userId == handoff.home,
                interacted = activity.lastInteractionAt != openedAtInteraction,
                previewEpochMatches = startupProfiles?.phonePreviewEpoch(handoff.bot) == handoff.previewEpoch,
                unlocked = resultLock.unlocked(),
                lifecycleState = lifecycleGate.state,
                foreground = effectiveForeground,
                queueRestoreReady = state.queueRestoreReady,
                currentMatchesSession = state.current === session,
                composerAwaitingBot =
                    isComposerAwaitingBot(
                        state = state,
                        directoryDenied = profiles.directoryDenied,
                    ),
            )
        when (decision) {
            StartupHandoffDecision.Wait -> return@LaunchedEffect
            StartupHandoffDecision.Clear -> {
                account.startupHandoff = null
                return@LaunchedEffect
            }
            StartupHandoffDecision.ApplyAndClear -> {
                account.startupHandoff = null
                val (_, readingApplied) =
                    applyPhoneStartupHandoff(
                        handoff = handoff,
                        accountKey = account.storage.key,
                        current = state.current,
                        isComposer = state.current === state.composer,
                        canDisplay = { bot ->
                            bot != null &&
                                latestAccess.canDisplayProfile(bot) &&
                                bot in
                                api.nativeGateway.knownDirectory
                                    ?.profiles
                                    .orEmpty() &&
                                latestAccess.canListSessions(bot)
                        },
                        sessionDenied = latestAccess::isStartupHandoffSessionDenied,
                    )
                if (readingApplied) latestAccess.saveReadingPositionNow(state.current)
            }
        }
    }
}

@Composable
private fun StartupTaskDestinationEffect(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    currentDashboardAccount: () -> DashboardAccount?,
    startupModeChecked: Boolean,
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    inboxState: RootResultAndInboxState,
    sessionOpener: WorkspaceSessionOpener,
) {
    val dashboardAccount = identity.dashboardAccount
    val state = identity.state
    val profiles = workspace.profiles
    val taskAccess = workspace.taskAccess
    val access = workspace.access
    val latestCurrentAccount by rememberUpdatedState(currentDashboardAccount)
    val latestSessionOpener by rememberUpdatedState(sessionOpener)
    LaunchedEffect(dashboardAccount, startupModeChecked, profiles.directoryVerified) {
        val account = dashboardAccount ?: return@LaunchedEffect
        val destination = account.taskDestination ?: return@LaunchedEffect
        if (!startupModeChecked || !profiles.directoryVerified || latestCurrentAccount() !== account) {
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
            inboxState.requestedResult != null ||
            inboxState.requestedPrompt != null ||
            inboxState.openResult != null
        ) {
            state.hint = "未打开原任务。请在动态中重新选择。"
            return@LaunchedEffect
        }
        val opened =
            latestSessionOpener.openSession(
                id = sid,
                profile = profile,
                sourceHint = if (destination.scheduled) "cron" else null,
            ) { target, entry ->
                taskAccess.retains(owner, sid) &&
                    target.botProfile == profile &&
                    !access.isSessionDenied(target) &&
                    !target.previewUnavailable &&
                    entry?.allKnownKeys()?.none { taskAccess.sessionHidden(profile, it) } != false
            }
        if (!opened) state.hint = "无法核对原任务。请在动态中刷新。"
    }
}

@Composable
internal fun RootStartupEntryEffects(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    groups: HostedGroups,
    activity: MainActivity,
    activeTarget: ActiveChatSessionTarget,
    homeNav: RootHomeNavigationOwner,
    initialPage: HomePage?,
    resultLock: AndroidPhoneLock,
) {
    val session = activeTarget.session
    val showVerifiedHistory = activeTarget.showVerifiedHistory
    val usageMode = identity.botPreferences.activeMode
    val phonePersistence =
        rememberPhoneEditorPersistence(
            activity = activity,
            api = identity.api,
            accountKey = identity.accountKey,
            prefs = identity.prefs,
            state = identity.state,
            session = session,
            showVerifiedHistory = showVerifiedHistory,
            groups = groups,
            sprint = workspace.sprint,
            access = workspace.access,
        )
    val startupModeState =
        remember(identity.state, identity.accountKey, identity.state.authGeneration) { RootStartupModeState() }
    MinimalStartupModeEffect(
        identity = identity,
        workspace = workspace,
        startupModeState = startupModeState,
        usageMode = usageMode,
        navigation = homeNav.navigation,
        initialPage = initialPage,
        inboxState = homeNav.inboxState,
        chooseRecentPrivate = homeNav::chooseRecentPrivate,
        savePhoneEditor = phonePersistence.savePhoneEditor,
    )
    PhoneStartupHandoffEffect(
        identity = identity,
        workspace = workspace,
        activity = activity,
        session = session,
        startupProfiles = phonePersistence.startupProfiles,
        resultLock = resultLock,
    )
    StartupTaskDestinationEffect(
        identity = identity,
        workspace = workspace,
        currentDashboardAccount = { activity.dashboard.account },
        startupModeChecked = startupModeState.checked,
        navigation = homeNav.navigation,
        scheduleNavigation = homeNav.scheduleNavigation,
        inboxState = homeNav.inboxState,
        sessionOpener = homeNav.sessionNavigation,
    )
}

@Stable
internal class RootStartupHost(
    private val identity: AccountIdentityHandle,
    private val workspace: WorkspaceSessionHandle,
    private val activity: MainActivity,
    private val activeTarget: ActiveChatSessionTarget,
    private val homeNav: RootHomeNavigationOwner,
    private val resultLock: AndroidPhoneLock,
) {
    @Composable
    fun rememberForegroundHandoff(
        feedController: RootMessageFeedController,
        mobileActions: MobileActionChat?,
        hasPendingReview: () -> Boolean,
    ): RootForegroundHandoffHost =
        rememberRootForegroundHandoffHost(
            identity = identity,
            workspace = workspace,
            activity = activity,
            activeTarget = activeTarget,
            homeNav = homeNav,
            feedController = feedController,
            resultLock = resultLock,
            mobileActions = mobileActions,
            hasPendingReview = hasPendingReview,
        )
}

@Composable
internal fun rememberRootStartupHost(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    groups: HostedGroups,
    activity: MainActivity,
    activeTarget: ActiveChatSessionTarget,
    homeNav: RootHomeNavigationOwner,
    initialPage: HomePage?,
    resultLock: AndroidPhoneLock,
): RootStartupHost {
    RootStartupEntryEffects(
        identity = identity,
        workspace = workspace,
        groups = groups,
        activity = activity,
        activeTarget = activeTarget,
        homeNav = homeNav,
        initialPage = initialPage,
        resultLock = resultLock,
    )
    return remember(identity, workspace, activity, activeTarget, homeNav, resultLock) {
        RootStartupHost(
            identity = identity,
            workspace = workspace,
            activity = activity,
            activeTarget = activeTarget,
            homeNav = homeNav,
            resultLock = resultLock,
        )
    }
}
