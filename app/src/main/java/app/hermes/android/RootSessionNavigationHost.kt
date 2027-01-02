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
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    groups: HostedGroups,
    navigation: MobileNavigation,
    turnCommands: RootTurnCommands,
    inboxState: RootResultAndInboxState,
    revealDestinationChat: () -> Unit,
): SessionNavigationCoordinator {
    val state = identity.state
    val scope = identity.scope
    val access = workspace.access
    val directoryOwner = directory.directoryOwner
    val taskAccess = workspace.taskAccess
    val persistence = workspace.persistence
    val profiles = workspace.profiles
    val botPreferences = identity.botPreferences
    val sprint = workspace.sprint
    val conversationReads = directory.conversationReads.reads
    val latestTurnCommands by rememberUpdatedState(turnCommands)
    val latestInboxState by rememberUpdatedState(inboxState)
    val latestRevealDestinationChat by rememberUpdatedState(revealDestinationChat)
    val capturedAuth = state.authGeneration

    return remember(
        state,
        capturedAuth,
        scope,
        access,
        taskAccess,
        conversationReads,
        directoryOwner,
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
            nextRoute = access::nextRoute,
            canDisplayProfile = access::canDisplayProfile,
            canListSessions = access::canListSessions,
            isSessionDenied = access::isSessionDenied,
            isPhysicalDenied = taskAccess::sessionHidden,
            crossesForkBoundary = access::crossesForkBoundary,
            hydrateReadingPosition = access::hydrateReadingPosition,
            touchReadingPosition = access::touchReadingPosition,
            saveReadingPosition = access::saveReadingPositionNow,
            enteringRead = conversationReads::entering,
            watchSubagents = directoryOwner::watchSubagents,
            observeDirectorySession = {
                if (state.authGeneration == capturedAuth) latestTurnCommands.observeDirectorySession(it)
            },
            setNextProfile = botPreferences::selectOrClear,
            setRequestedLocation = {
                if (state.authGeneration == capturedAuth) latestInboxState.requestLocation(it)
            },
            revealDestinationChat = {
                if (state.authGeneration == capturedAuth) latestRevealDestinationChat()
            },
        )
    }
}
