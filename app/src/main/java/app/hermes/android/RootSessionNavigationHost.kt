package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.CoroutineScope

/**
 * Builds [SessionNavigationCoordinator] with explicit access, persistence, group, reading,
 * sync, and destination adapters. Preserves caller-supplied [isPhysicalDenied] directly so
 * `taskAccess.sessionHidden(profile, sessionId)` stays decoupled from cold-start checks.
 */
internal fun buildSessionNavigationCoordinator(
    state: ChatState,
    scope: CoroutineScope,
    directoryRouter: DirectorySessionRouter,
    persistence: WorkspacePersistenceCoordinator,
    bindGroup: (String, HostedGroupRoom) -> Unit,
    roomForDraft: (String) -> HostedGroupRoom?,
    profiles: BotProfileStore,
    botPreferences: BotProfilePreferences,
    historyLoader: SessionHistoryLoader,
    observationCoordinator: SessionObservationCoordinator,
    navigation: MobileNavigation,
    nextRoute: () -> String?,
    canDisplayProfile: (String?) -> Boolean,
    canListSessions: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    isPhysicalDenied: (String?, String?) -> Boolean,
    crossesForkBoundary: (SessionState) -> Boolean,
    hydrateReadingPosition: (SessionState, Boolean) -> Unit,
    touchReadingPosition: (SessionState) -> Unit,
    saveReadingPosition: (SessionState) -> Unit,
    enteringRead: (ConversationReads.Entry) -> Unit,
    watchSubagents: (SessionState) -> Unit,
    observeDirectorySession: (SessionState) -> Unit,
    setNextProfile: (String?) -> Unit,
    setRequestedLocation: (TimelineLocation?) -> Unit,
    revealDestinationChat: () -> Unit,
): SessionNavigationCoordinator =
    SessionNavigationCoordinator(
        state = state,
        scope = scope,
        directoryRouter = directoryRouter,
        access =
            object : SessionNavigationAccess {
                override fun nextRoute(): String? = nextRoute()

                override fun canStartChat(profile: String?): Boolean = profiles.canStartChat(profile)

                override fun canDisplayProfile(profile: String?): Boolean = canDisplayProfile(profile)

                override fun canListSessions(profile: String?): Boolean = canListSessions(profile)

                override fun isSessionDenied(session: SessionState): Boolean = isSessionDenied(session)

                override fun isPhysicalDenied(
                    profile: String?,
                    sessionId: String?,
                ): Boolean = isPhysicalDenied(profile, sessionId)

                override fun crossesForkBoundary(session: SessionState): Boolean = crossesForkBoundary(session)
            },
        persistence =
            object : SessionNavigationPersistence {
                override fun persist(): Boolean = persistence.persist()

                override fun quarantineForkSession(session: SessionState) = persistence.quarantineForkSession(session)
            },
        groups =
            object : SessionNavigationGroups {
                override fun bind(
                    draftKey: String,
                    room: HostedGroupRoom,
                ) = bindGroup(draftKey, room)

                override fun roomForDraft(draftKey: String): HostedGroupRoom? = roomForDraft(draftKey)
            },
        reading =
            object : SessionNavigationReading {
                override fun hydrate(
                    session: SessionState,
                    touch: Boolean,
                ) = hydrateReadingPosition(session, touch)

                override fun touch(session: SessionState) = touchReadingPosition(session)

                override fun saveNow(session: SessionState) = saveReadingPosition(session)

                override fun enteringRead(entry: ConversationReads.Entry) = enteringRead(entry)
            },
        sync =
            object : SessionNavigationSync {
                override fun requestHistory(session: SessionState) = historyLoader.requestSessionHistory(session)

                override fun watchSubagents(session: SessionState) = watchSubagents(session)

                override fun observeDirectorySession(session: SessionState) = observeDirectorySession(session)

                override suspend fun reconcileObservedCheckpoint(
                    session: SessionState,
                    profile: String,
                    authGen: Int,
                    current: () -> Boolean,
                ): ObservationReconcileOutcome =
                    observationCoordinator.reconcileObservedCheckpoint(
                        session,
                        profile,
                        authGen,
                        current,
                    )
            },
        destination =
            object : SessionNavigationDestination {
                override fun selectBotProfile(profile: String) = botPreferences.select(profile)

                override fun setNextProfile(profile: String?) = setNextProfile(profile)

                override fun setRequestedLocation(location: TimelineLocation?) = setRequestedLocation(location)

                override fun setBotReturn(returnTo: HermesWorkspace.Settings?) {
                    navigation.botReturn = returnTo
                }

                override fun revealDestinationChat() = revealDestinationChat()
            },
    )

/**
 * Remembers one [SessionNavigationCoordinator] bound to the exact root navigation keys,
 * owning all `rememberUpdatedState` adapters internally and checking
 * `taskAccess.sessionHidden(profile, sessionId)` for physical session denial.
 */
@Composable
internal fun rememberRootSessionNavigation(
    state: ChatState,
    scope: CoroutineScope,
    access: RootSessionAccessPolicy,
    directoryOwner: SessionDirectoryObservationOwner,
    taskAccess: TaskAccess,
    persistence: WorkspacePersistenceCoordinator,
    groups: HostedGroups,
    profiles: BotProfileStore,
    botPreferences: BotProfilePreferences,
    sprint: SprintWorkspaceController,
    navigation: MobileNavigation,
    conversationReads: ConversationReads,
    watchSubagents: (SessionState) -> Unit,
    observeDirectorySession: (SessionState) -> Unit,
    setRequestedLocation: (TimelineLocation?) -> Unit,
    revealDestinationChat: () -> Unit,
): SessionNavigationCoordinator {
    val latestAccess by rememberUpdatedState(access)
    val latestTaskAccess by rememberUpdatedState(taskAccess)
    val latestConversationReads by rememberUpdatedState(conversationReads)
    val latestWatchSubagents by rememberUpdatedState(watchSubagents)
    val latestObserveDirectorySession by rememberUpdatedState(observeDirectorySession)
    val latestRevealDestinationChat by rememberUpdatedState(revealDestinationChat)
    val latestSetNextProfile by rememberUpdatedState<(String?) -> Unit> { profile ->
        botPreferences.selectOrClear(profile)
    }
    val latestSetRequestedLocation by rememberUpdatedState(setRequestedLocation)

    return remember(
        state,
        state.authGeneration,
        scope,
        directoryOwner.directoryRouter,
        persistence,
        groups,
        profiles,
        botPreferences,
        directoryOwner.historyLoader,
        directoryOwner.observationCoordinator,
        sprint,
        navigation,
    ) {
        buildSessionNavigationCoordinator(
            state = state,
            scope = scope,
            directoryRouter = directoryOwner.directoryRouter,
            persistence = persistence,
            bindGroup = groups::bind,
            roomForDraft = groups::roomForDraft,
            profiles = profiles,
            botPreferences = botPreferences,
            historyLoader = directoryOwner.historyLoader,
            observationCoordinator = directoryOwner.observationCoordinator,
            navigation = navigation,
            nextRoute = { latestAccess.nextRoute() },
            canDisplayProfile = { latestAccess.canDisplayProfile(it) },
            canListSessions = { latestAccess.canListSessions(it) },
            isSessionDenied = { latestAccess.isSessionDenied(it) },
            isPhysicalDenied = { profile, sessionId -> latestTaskAccess.sessionHidden(profile, sessionId) },
            crossesForkBoundary = { latestAccess.crossesForkBoundary(it) },
            hydrateReadingPosition = { s, touch -> latestAccess.hydrateReadingPosition(s, touch) },
            touchReadingPosition = { latestAccess.touchReadingPosition(it) },
            saveReadingPosition = { latestAccess.saveReadingPositionNow(it) },
            enteringRead = { latestConversationReads.entering(it) },
            watchSubagents = { latestWatchSubagents(it) },
            observeDirectorySession = { latestObserveDirectorySession(it) },
            setNextProfile = { latestSetNextProfile(it) },
            setRequestedLocation = { latestSetRequestedLocation(it) },
            revealDestinationChat = { latestRevealDestinationChat() },
        )
    }
}
