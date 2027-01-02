package app.hermes.android

import android.content.res.Resources
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalResources
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

internal fun isChatKeyboardOwned(
    logged: Boolean,
    authGeneration: Int,
    uiAuth: Int,
    currentSession: SessionState,
    session: SessionState,
    navigation: MobileNavigation,
    commandPaletteVisible: Boolean,
    reviewActive: Boolean,
    stopRequestActive: Boolean,
    hasPendingReview: Boolean,
    errorRecoveryActive: Boolean,
    drawerIsOpen: Boolean,
    drawerTargetClosed: Boolean,
    multiSelectDeleteMode: Boolean,
    sidePanelOpen: Boolean,
    requestedPromptActive: Boolean,
): Boolean =
    logged &&
        authGeneration == uiAuth &&
        currentSession === session &&
        navigation.page == HomePage.Chat &&
        navigation.workspace == null &&
        navigation.overlay == null &&
        !commandPaletteVisible &&
        !reviewActive &&
        !stopRequestActive &&
        !hasPendingReview &&
        !errorRecoveryActive &&
        !drawerIsOpen &&
        drawerTargetClosed &&
        !multiSelectDeleteMode &&
        !sidePanelOpen &&
        !requestedPromptActive

internal fun canOpenAuthorizedSchedule(
    logged: Boolean,
    authGeneration: Int,
    uiAuth: Int,
    owner: String,
    verifiedRoutes: Collection<String>,
    canDisplayProfile: (String?) -> Boolean,
): Boolean =
    logged &&
        authGeneration == uiAuth &&
        owner in verifiedRoutes &&
        canDisplayProfile(owner)

internal fun canOpenAuthorizedLibrary(
    logged: Boolean,
    authGeneration: Int,
    uiAuth: Int,
    artifact: SafeLibraryArtifact?,
    canRead: (SafeLibraryArtifact) -> Boolean,
): Boolean =
    logged &&
        authGeneration == uiAuth &&
        (artifact == null || canRead(artifact))

internal fun applyModeTransition(
    mode: UsageMode,
    keepDestination: Boolean,
    state: ChatState,
    navigation: MobileNavigation,
    searchState: RootSearchNavigationState,
    botPreferences: BotProfilePreferences,
    canDisplayProfile: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    saveReadingPositionNow: (SessionState) -> Unit,
    chooseRecentPrivate: () -> Unit,
    switchTo: (String) -> Unit,
    closeSplit: () -> Unit,
    closeDrawer: () -> Unit,
): Boolean {
    if (botPreferences.activeMode == mode) return false
    navigation.clearPendingStandard()
    navigation.clearAdjacent()
    searchState.clearHistorySearchOrigin()
    navigation.viaHistory = false
    saveReadingPositionNow(state.current)
    if (mode == UsageMode.Minimal) {
        navigation.standardPage = navigation.page
        navigation.standardSession = state.currentKey
        navigation.page = HomePage.Chat
        chooseRecentPrivate()
        closeSplit()
    } else {
        if (!keepDestination) {
            val previous = navigation.standardSession?.let { state.sessions[it] }
            if (previous != null && canDisplayProfile(previous.botProfile) && !isSessionDenied(previous)) {
                switchTo(previous.key)
            }
            navigation.page = navigation.standardPage ?: HomePage.Messages
        } else {
            navigation.page = HomePage.Chat
            navigation.backTo = HomePage.Messages
        }
        navigation.standardSession = null
        navigation.standardPage = null
    }
    botPreferences.setUsageMode(mode)
    navigation.workspace = null
    closeDrawer()
    return true
}

internal fun performBackNavigation(
    enabled: Boolean,
    state: ChatState,
    navigation: MobileNavigation,
    searchState: RootSearchNavigationState,
    verifiedRoutes: Collection<String>,
    canDisplayProfile: (String?) -> Boolean,
    saveReadingPositionNow: (SessionState) -> Unit,
    leaveFork: () -> Unit,
    resumePaletteResults: () -> Unit,
) = searchState.backOrResumePalette(
    enabled = enabled,
    current = state.current,
    onResume = resumePaletteResults,
    onBack = {
        saveReadingPositionNow(state.current)
        leaveFork()
        val schedule = navigation.scheduleReturn
        val library = navigation.libraryReturn
        val bot = navigation.botReturn
        navigation.backFromChat()
        if (schedule != null && schedule in verifiedRoutes) {
            navigation.resumeDetail(HermesWorkspace.Schedule(sourceProfile = schedule))
        } else if (library != null && canDisplayProfile(library.profile)) {
            navigation.resumeDetail(library)
        } else if (bot != null && canDisplayProfile(bot.profile)) {
            navigation.workspace = bot
        }
    },
)

internal fun consumeAdjacentConversation(
    minimal: Boolean,
    state: ChatState,
    navigation: MobileNavigation,
    session: SessionState,
    currentFeed: List<MessageFeedRow>,
    ownsKeyboard: () -> Boolean,
    saveReadingPositionNow: (SessionState) -> Unit,
    openMessage: (MessageFeedRow) -> Unit,
): Boolean {
    val (origin, direction) = navigation.consumeAdjacent() ?: return false
    if (minimal || !ownsKeyboard() || !navigation.isCurrentOrigin(origin, state.current)) {
        return false
    }
    val target = currentFeed.adjacentConversation(session, direction)
    if (target == null) {
        state.hint = "没有相邻的对话，可在最近对话中选择"
        return false
    }
    saveReadingPositionNow(session)
    openMessage(target)
    return true
}

internal fun continuePendingStandardMode(
    target: StandardModeDestination,
    state: ChatState,
    navigation: MobileNavigation,
    switchToStandardKeepingDestination: () -> Unit,
) {
    navigation
        .takePendingStandard(target)
        ?.takeIf { state.logged && state.authGeneration == navigation.generation }
        ?.continueOnce(navigation, state.current, switchToStandardKeepingDestination)
}

@Stable
internal class RootHomeNavigationOwner(
    internal val state: ChatState,
    internal val navigation: MobileNavigation,
    internal val scheduleNavigation: ScheduleNavigation,
    internal val searchState: RootSearchNavigationState,
    internal val parity: ParityRootState,
    private val taskAccess: TaskAccess,
    private val accountLibrary: AccountLibrary,
    private val botPreferences: BotProfilePreferences,
    private val wave2: Wave2WorkspaceController,
    internal val sessionNavigation: SessionNavigationCoordinator,
    private val access: RootSessionAccessPolicy,
    internal val drawer: DrawerState,
    internal val inboxState: RootResultAndInboxState,
    private val scope: CoroutineScope,
    private val leaveFork: () -> Unit,
    private val switchTo: (String) -> Unit,
    private val revealDestinationChat: () -> Unit,
    private val notifyKanbanIssue: (Int) -> Unit,
    val motion: SlidingMotion =
        SlidingMotion(
            initial = navigation.tab.ordinal,
            scope = scope,
            reduced = mutableStateOf(true),
            external = mutableStateOf(null),
        ),
) {
    private val minimal: Boolean
        get() = botPreferences.activeMode == UsageMode.Minimal

    private var cachedLibraryMinimal: Boolean? = null
    private var cachedLibraryActions: LibraryActions? = null

    fun leaveFork() = leaveFork.invoke()

    fun revealDestinationChat() = revealDestinationChat.invoke()

    fun libraryActions(): LibraryActions {
        val currentMinimal = minimal
        val existing = cachedLibraryActions
        if (existing != null && cachedLibraryMinimal == currentMinimal) return existing
        return buildRootLibraryActions(
            accountLibrary = accountLibrary,
            parity = parity,
            taskAccess = taskAccess,
            minimal = currentMinimal,
            openGroup = sessionNavigation::openGroup,
            inboxState = inboxState,
            revealDestinationChat = ::revealDestinationChat,
            sessionNavigation = sessionNavigation,
        ).also {
            cachedLibraryMinimal = currentMinimal
            cachedLibraryActions = it
        }
    }

    fun isShellCovered(overlayOpen: Boolean): Boolean =
        navigation.settingsOrigin?.selecting == true ||
            overlayOpen ||
            parity.review != null ||
            inboxState.openResult != null ||
            wave2.splitState.activePane != null ||
            (minimal && navigation.workspace == null)

    fun allowsShellShortcuts(hasPendingReview: Boolean): Boolean =
        !hasPendingReview &&
            !parity.commandPaletteController.visible &&
            parity.review == null &&
            parity.stopRequest == null &&
            parity.errorRecoveryController.activeReport == null &&
            (navigation.page != HomePage.Chat || state.current.composerEditor.composition == null)

    private fun actionLabel(
        @StringRes resId: Int,
    ): (Resources) -> String = { it.getString(resId) }

    private fun closeDrawerImmediately() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            drawer.snapTo(DrawerValue.Closed)
        }
    }

    fun inStandardMode(
        label: (Resources) -> String,
        shortcutOrigin: NavigationOrigin? = null,
        ready: () -> Boolean = { true },
        open: () -> Unit,
    ) {
        if (!state.logged || state.authGeneration != navigation.generation) return
        if (minimal) {
            navigation.requestStandardMode(label, state.current, shortcutOrigin, ready, open)
        } else {
            open()
        }
    }

    fun openSearch() =
        inStandardMode(actionLabel(R.string.parity_setup_search)) {
            parity.commandPaletteController.open()
        }

    fun openDirectory() = inStandardMode(actionLabel(R.string.parity_menu_directory), open = parity::openDirectory)

    fun openShortcuts() = inStandardMode(actionLabel(R.string.parity_setup_shortcuts), open = parity::openKeyboardHelp)

    fun canChangeTab(): Boolean = scheduleNavigation.canLeaveWorkspace() && scheduleNavigation.canLeavePane()

    fun addKanbanQuote(
        origin: NavigationOverlay.Page?,
        target: SessionState,
        text: String,
        original: Boolean,
    ): Boolean =
        navigation.appendKanbanQuote(
            origin = origin,
            target = target,
            current = state.current,
            text = text,
            original = original,
            canEdit = access::canEditTarget,
            canLeave = ::canChangeTab,
            revealChat = revealDestinationChat,
            notify = notifyKanbanIssue,
        )

    fun navigateTab(tab: HomeTab) {
        if (!state.logged || state.authGeneration != navigation.generation || !canChangeTab()) return

        fun select() {
            if (navigation.page == HomePage.Chat) access.saveReadingPositionNow(state.current)
            leaveFork()
            wave2.closeSplit()
            closeDrawerImmediately()
            searchState.clearHistorySearchOrigin()
            navigation.selectTab(tab, access.nextRoute())
        }
        if (tab == HomeTab.Management) select() else inStandardMode(actionLabel(tab.titleRes), open = ::select)
    }

    fun chooseRecentPrivate() = sessionNavigation.chooseRecentPrivate()

    fun changeMode(
        mode: UsageMode,
        keepDestination: Boolean = false,
    ) {
        applyModeTransition(
            mode = mode,
            keepDestination = keepDestination,
            state = state,
            navigation = navigation,
            searchState = searchState,
            botPreferences = botPreferences,
            canDisplayProfile = access::canDisplayProfile,
            isSessionDenied = access::isSessionDenied,
            saveReadingPositionNow = access::saveReadingPositionNow,
            chooseRecentPrivate = ::chooseRecentPrivate,
            switchTo = switchTo,
            closeSplit = wave2::closeSplit,
            closeDrawer = ::closeDrawerImmediately,
        )
    }

    fun backToMessages() {
        performBackNavigation(
            enabled = !minimal && taskAccess.active,
            state = state,
            navigation = navigation,
            searchState = searchState,
            verifiedRoutes = access.verifiedRoutes,
            canDisplayProfile = access::canDisplayProfile,
            saveReadingPositionNow = access::saveReadingPositionNow,
            leaveFork = leaveFork,
            resumePaletteResults = parity.commandPaletteController::resumeResults,
        )
    }

    @Composable
    fun PendingStandardModeHost() {
        navigation.pendingStandard?.let { target ->
            StandardModeRequest(
                target.message(LocalResources.current),
                onCancel = { navigation.cancelPendingStandard(target) },
                onContinue = {
                    continuePendingStandardMode(
                        target = target,
                        state = state,
                        navigation = navigation,
                    ) {
                        changeMode(UsageMode.Standard, keepDestination = true)
                    }
                },
            )
        }
    }

    @Composable
    fun BackToMessagesHandler(groupWorkgroup: GroupAndWorkgroupState) {
        BackHandler(
            navigation.page == HomePage.Chat &&
                (
                    navigation.canReturnFromChat(minimal) ||
                        !minimal &&
                        searchState.paletteConversation === state.current
                ) &&
                navigation.settingsOrigin?.selecting != true &&
                navigation.workspace == null &&
                !drawer.isOpen &&
                !groupWorkgroup.hasBackBlockingSheet,
        ) { backToMessages() }
    }

    fun chatOwnsKeyboard(
        uiAuth: Int,
        session: SessionState,
        hasPendingReview: () -> Boolean,
    ): Boolean =
        isChatKeyboardOwned(
            logged = state.logged,
            authGeneration = state.authGeneration,
            uiAuth = uiAuth,
            currentSession = state.current,
            session = session,
            navigation = navigation,
            commandPaletteVisible = parity.commandPaletteController.visible,
            reviewActive = parity.review != null,
            stopRequestActive = parity.stopRequest != null,
            hasPendingReview = hasPendingReview(),
            errorRecoveryActive = parity.errorRecoveryController.activeReport != null,
            drawerIsOpen = drawer.isOpen,
            drawerTargetClosed = drawer.targetValue == DrawerValue.Closed,
            multiSelectDeleteMode = navigation.settingsOrigin?.selecting == true,
            sidePanelOpen = scheduleNavigation.sidePanelOpen,
            requestedPromptActive = inboxState.requestedPrompt != null,
        )

    @Composable
    fun KeyboardAdjacentNavigationEffect(
        target: ActiveChatSessionTarget,
        feedController: RootMessageFeedController,
        hasPendingReview: () -> Boolean,
    ) {
        val latestFeed by rememberUpdatedState(feedController.feed)
        val latestHasPendingReview by rememberUpdatedState(hasPendingReview)
        val latestSaveReadingPositionNow by rememberUpdatedState(access::saveReadingPositionNow)
        val latestOpenMessage by rememberUpdatedState(feedController.openMessage)
        LaunchedEffect(navigation, target.session) {
            navigation.clearAdjacent()
        }
        LaunchedEffect(navigation.adjacentRequest) {
            consumeAdjacentConversation(
                minimal = minimal,
                state = state,
                navigation = navigation,
                session = target.session,
                currentFeed = latestFeed,
                ownsKeyboard = { chatOwnsKeyboard(target.capturedAuth, target.session, latestHasPendingReview) },
                saveReadingPositionNow = latestSaveReadingPositionNow,
                openMessage = latestOpenMessage,
            )
        }
    }

    fun openAuthorizedSchedule(
        owner: String,
        uiAuth: Int,
    ) {
        if (canOpenAuthorizedSchedule(
                logged = state.logged,
                authGeneration = state.authGeneration,
                uiAuth = uiAuth,
                owner = owner,
                verifiedRoutes = access.verifiedRoutes,
                canDisplayProfile = access::canDisplayProfile,
            )
        ) {
            navigation.showDetail(HermesWorkspace.Schedule(sourceProfile = owner))
        }
    }

    fun openScheduleOrActivity(
        primaryBot: String?,
        uiAuth: Int,
    ) {
        if (!state.logged || state.authGeneration != uiAuth) return
        val scheduleOwner = primaryBot ?: access.verifiedRoutes.firstOrNull()
        if (scheduleOwner != null &&
            canOpenAuthorizedSchedule(
                logged = state.logged,
                authGeneration = state.authGeneration,
                uiAuth = uiAuth,
                owner = scheduleOwner,
                verifiedRoutes = access.verifiedRoutes,
                canDisplayProfile = access::canDisplayProfile,
            )
        ) {
            navigation.showDetail(HermesWorkspace.Schedule(sourceProfile = scheduleOwner))
        } else {
            navigateTab(HomeTab.Activity)
        }
    }

    fun openKanbanOrActivity(primaryBot: String?) {
        if (!state.logged || state.authGeneration != navigation.generation) return
        val kanbanOwner = primaryBot?.let(taskAccess::owner)
        if (kanbanOwner == null || !parity.openForBot(ParityRoute.Kanban, kanbanOwner)) {
            navigateTab(HomeTab.Activity)
        }
    }

    fun openBotsManagement() {
        navigateTab(HomeTab.Management)
        if (navigation.workspace is HermesWorkspace.Settings) {
            navigation.managementPage.value = "bots"
        }
    }

    fun leaveSelection() {
        leaveWorkspaceSelection(navigation, drawer, scope)
    }

    fun toggleSidebar(openSidebar: () -> Unit) {
        if (drawer.isOpen) scope.launch { drawer.close() } else openSidebar()
    }

    fun openAuthorizedLibrary(
        artifact: SafeLibraryArtifact?,
        uiAuth: Int,
    ) {
        if (canOpenAuthorizedLibrary(
                logged = state.logged,
                authGeneration = state.authGeneration,
                uiAuth = uiAuth,
                artifact = artifact,
                canRead = accountLibrary::canRead,
            )
        ) {
            navigation.showDetail(HermesWorkspace.Library(artifact?.profile, artifact?.id))
        }
    }
}

@Composable
internal fun rememberRootHomeNavigationOwner(
    activity: MainActivity,
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    accountLibrary: AccountLibrary,
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    searchState: RootSearchNavigationState,
    parity: ParityRootState,
    sessionNavigation: SessionNavigationCoordinator,
    drawer: DrawerState,
    inboxState: RootResultAndInboxState,
    leaveFork: () -> Unit,
    revealDestinationChat: () -> Unit,
): RootHomeNavigationOwner {
    val state = identity.state
    val botPreferences = identity.botPreferences
    val scope = identity.scope
    val taskAccess = workspace.taskAccess
    val wave2 = workspace.wave2
    val access = workspace.access
    BindMultiSelectDrawerEffect(navigation.settingsOrigin?.selecting == true, drawer)
    val motion = rememberSlidingMotion(navigation.tab.ordinal)
    val latestLeaveFork by rememberUpdatedState(leaveFork)
    val latestRevealDestinationChat by rememberUpdatedState(revealDestinationChat)
    return remember(
        activity,
        state,
        navigation,
        scheduleNavigation,
        searchState,
        parity,
        taskAccess,
        accountLibrary,
        botPreferences,
        wave2,
        sessionNavigation,
        access,
        drawer,
        inboxState,
        scope,
        motion,
    ) {
        RootHomeNavigationOwner(
            state = state,
            navigation = navigation,
            scheduleNavigation = scheduleNavigation,
            searchState = searchState,
            parity = parity,
            taskAccess = taskAccess,
            accountLibrary = accountLibrary,
            botPreferences = botPreferences,
            wave2 = wave2,
            sessionNavigation = sessionNavigation,
            access = access,
            drawer = drawer,
            inboxState = inboxState,
            scope = scope,
            leaveFork = { latestLeaveFork() },
            switchTo = sessionNavigation::switchTo,
            revealDestinationChat = { latestRevealDestinationChat() },
            notifyKanbanIssue = { reason ->
                val localized = activity.forHermesLocale(activity.localeManager.effectiveLocale.value).resources
                Toast.makeText(activity, localized.getString(reason), Toast.LENGTH_SHORT).show()
            },
            motion = motion,
        )
    }
}
