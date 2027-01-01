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
    private val state: ChatState,
    private val navigation: MobileNavigation,
    private val scheduleNavigation: ScheduleNavigation,
    private val searchState: RootSearchNavigationState,
    private val parity: ParityRootState,
    private val taskAccess: TaskAccess,
    private val accountLibrary: AccountLibrary,
    private val botPreferences: BotProfilePreferences,
    private val wave2: Wave2WorkspaceController,
    private val sessionNavigation: SessionNavigationCoordinator,
    private val access: RootSessionAccessPolicy,
    private val drawer: DrawerState,
    private val inboxState: RootResultAndInboxState,
    private val scope: CoroutineScope,
    private val leaveFork: () -> Unit,
    private val switchTo: (String) -> Unit,
    private val revealDestinationChat: () -> Unit,
    private val notifyKanbanIssue: (Int) -> Unit,
) {
    private val minimal: Boolean
        get() = botPreferences.activeMode == UsageMode.Minimal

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
    fun BackToMessagesHandler(
        multiSelectDeleteMode: Boolean,
        workspace: HermesWorkspace?,
        drawer: DrawerState,
        groupWorkgroup: GroupAndWorkgroupState,
    ) {
        BackHandler(
            navigation.page == HomePage.Chat &&
                (
                    navigation.canReturnFromChat(minimal) ||
                        !minimal &&
                        searchState.paletteConversation === state.current
                ) &&
                !multiSelectDeleteMode &&
                workspace == null &&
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
        uiAuth: Int,
        session: SessionState,
        currentFeedProvider: () -> List<MessageFeedRow>,
        hasPendingReview: () -> Boolean,
        saveReadingPositionNow: (SessionState) -> Unit,
        openMessage: (MessageFeedRow) -> Unit,
    ) {
        val latestFeed by rememberUpdatedState(currentFeedProvider)
        val latestHasPendingReview by rememberUpdatedState(hasPendingReview)
        val latestSaveReadingPositionNow by rememberUpdatedState(saveReadingPositionNow)
        val latestOpenMessage by rememberUpdatedState(openMessage)
        LaunchedEffect(navigation, session) {
            navigation.clearAdjacent()
        }
        LaunchedEffect(navigation.adjacentRequest) {
            consumeAdjacentConversation(
                minimal = minimal,
                state = state,
                navigation = navigation,
                session = session,
                currentFeed = latestFeed(),
                ownsKeyboard = { chatOwnsKeyboard(uiAuth, session, latestHasPendingReview) },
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

    fun openModule(route: ParityRoute) {
        parity.openRoute(route)
    }

    fun openResultsHistory(): Boolean = inboxState.openResultsHistory()

    fun resumePaletteResults() {
        parity.commandPaletteController.resumeResults()
    }

    fun openProjects() {
        navigation.openProjects()
    }

    fun closeWorkspace() {
        navigation.closeWorkspace()
    }

    fun leaveSelection() {
        leaveWorkspaceSelection(navigation, drawer, scope)
    }

    fun leaveCurrentFork() {
        leaveFork()
    }

    fun revealDestination() {
        revealDestinationChat()
    }

    fun newChat() {
        sessionNavigation.newChat()
    }

    fun openBotDraft(
        target: String,
        expectedAuth: Int,
    ) {
        sessionNavigation.openBotDraft(target, expectedAuth)
    }

    fun openGroup(room: HostedGroupRoom): Boolean = sessionNavigation.openGroup(room)

    fun openLocalEntry(entry: ConversationReads.Entry): Boolean = sessionNavigation.openLocalEntry(entry)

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
    state: ChatState,
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    searchState: RootSearchNavigationState,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    accountLibrary: AccountLibrary,
    botPreferences: BotProfilePreferences,
    wave2: Wave2WorkspaceController,
    sessionNavigation: SessionNavigationCoordinator,
    access: RootSessionAccessPolicy,
    drawer: DrawerState,
    inboxState: RootResultAndInboxState,
    scope: CoroutineScope,
    leaveFork: () -> Unit,
    switchTo: (String) -> Unit,
    revealDestinationChat: () -> Unit,
): RootHomeNavigationOwner {
    val latestLeaveFork by rememberUpdatedState(leaveFork)
    val latestSwitchTo by rememberUpdatedState(switchTo)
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
            switchTo = { latestSwitchTo(it) },
            revealDestinationChat = { latestRevealDestinationChat() },
            notifyKanbanIssue = { reason ->
                val localized = activity.forHermesLocale(activity.localeManager.effectiveLocale.value).resources
                Toast.makeText(activity, localized.getString(reason), Toast.LENGTH_SHORT).show()
            },
        )
    }
}
