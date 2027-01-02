package app.hermes.android

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineScope

@Composable
internal fun rememberSessionDirectoryObservationOwner(
    state: ChatState,
    api: Api,
    scope: CoroutineScope,
    profiles: BotProfileStore,
    accountKey: String,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    wave2: Wave2WorkspaceController,
    persistence: WorkspacePersistenceCoordinator,
    localSearch: LocalSessionSearch,
    capabilityReads: CapabilityReads,
    chatContracts: MutableMap<String, NativeChatContract>,
    eviction: SessionEvictionCoordinator,
    environment: RootDirectoryEnvironment,
    onUnauthorized: (Int) -> Unit,
): SessionDirectoryObservationOwner {
    val ctx: Context = LocalContext.current
    val depsState =
        rememberUpdatedState(
            DirectoryObservationDeps(
                profiles = profiles,
                sprint = sprint,
                taskAccess = taskAccess,
                wave2 = wave2,
                persistence = persistence,
                localSearch = localSearch,
                capabilityReads = capabilityReads,
                chatContracts = chatContracts,
            ),
        )
    val environmentState = rememberUpdatedState(environment)
    val onUnauthorizedState = rememberUpdatedState(onUnauthorized)

    fun canDisplayProfile(name: String?): Boolean {
        val currentProfiles = depsState.value.profiles
        return canDisplayBotProfile(
            name,
            currentProfiles.directory,
            currentProfiles.directoryVerified,
            currentProfiles.directoryDenied,
        )
    }

    fun canListSessions(name: String?): Boolean =
        canDisplayProfile(name) && !depsState.value.sprint.isDirectoryDenied(name)

    fun canChat(profile: String?): Boolean = depsState.value.profiles.canStartChat(profile)

    fun isSessionDenied(s: SessionState): Boolean {
        val deps = depsState.value
        return isRootSessionDenied(
            session = s,
            awaitingDirectoryCheck = deps.profiles.awaitingDirectoryCheck,
            awaitingRecovery = eviction.currentStores.personalAccess::awaitingRecovery,
            isPhysicalHidden = deps.taskAccess::sessionHidden,
        )
    }

    val activeProfileState =
        remember(api, profiles, state.authGeneration, wave2.libraryIndex) {
            ActiveProfileDirectoryState()
        }
    val directoryRouter =
        remember(state, sprint, activeProfileState, state.authGeneration) {
            DirectorySessionRouter(
                state = state,
                archivedEntries = { archivedEntriesOf(depsState.value.sprint) },
                forkLinks = { state.knownForkLinks },
                routinesSnapshots = { depsState.value.sprint.routinesSnapshots },
                isProfileActive = activeProfileState::isActive,
                canListSessions = ::canListSessions,
                isSessionDenied = ::isSessionDenied,
                isPhysicalDenied = { profile, id -> depsState.value.taskAccess.sessionHidden(profile, id) },
                onForkQuarantined = { depsState.value.persistence.persist(sync = true) },
            )
        }
    val archivedSnapshot = sprint.archivedEntries.values.toList()
    LaunchedEffect(directoryRouter, state.directory, environment.forkLinks, archivedSnapshot) {
        directoryRouter.syncDirectoryWritePolicies(state.directory.sessions())
    }
    val artifactReconciler =
        remember(wave2.libraryIndex, wave2.confirmedDeliveries) {
            SessionArtifactReconciler(wave2.libraryIndex, wave2.confirmedDeliveries)
        }
    val historyRef =
        remember(api, profiles, state.authGeneration, wave2.libraryIndex) {
            arrayOfNulls<SessionHistoryLoader>(1)
        }
    val observationCoordinator =
        remember(sprint, state.authGeneration) {
            SessionObservationCoordinator(
                readStoredReceipt = { profile, sid, admissionId, current ->
                    depsState.value.sprint.readStoredReceipt(profile, sid, admissionId, current, manual = false)
                },
                onClearedStaleObserved = { target, refresh ->
                    depsState.value.persistence.persist()
                    if (refresh) historyRef[0]?.requestSessionHistory(target, force = true)
                },
                onTerminalObserved = { target, record, _ ->
                    if (record != null && canDisplayProfile(target.botProfile) && !isSessionDenied(target)) {
                        eviction.currentStores.resultInbox.publish(record, completedTurn = false)
                    }
                },
                onUnauthorized = { gen -> onUnauthorizedState.value(gen) },
            )
        }

    fun observedActivity(profile: String?): SessionObservationCoordinator.ObservationActivity? {
        val currentProfiles = depsState.value.profiles
        if (profile == null || !state.logged || !currentProfiles.directoryVerified || !canListSessions(profile)) {
            return null
        }
        val grant = currentProfiles.avatarGrant(profile) ?: return null
        return observationCoordinator.activity(profile, grant, api.nativeGateway.authenticationGeneration)
    }

    fun canObserve(session: SessionState): Boolean =
        state.logged &&
            state.sessions[session.key] === session &&
            canDisplayProfile(session.botProfile) &&
            !isSessionDenied(session)

    val historySearch = remember(localSearch) { localSearch.asHistorySearch() }
    val historyLoader =
        remember(api, profiles, state.authGeneration, wave2.libraryIndex) {
            SessionHistoryLoader(
                api = api,
                state = state,
                scope = scope,
                authGeneration = state.authGeneration,
                localSearch = historySearch,
                canDisplayProfile = ::canDisplayProfile,
                onUnauthorized = { gen -> onUnauthorizedState.value(gen) },
                onSessionUnavailable = { sid -> eviction.evictUnavailableSessionArtifacts(sid) },
                onSessionAvailable = { sid -> eviction.onSessionAvailable(sid) },
                onSessionRechecked = { sid -> eviction.onSessionRechecked(sid) },
                awaitingDirectoryCheck = { depsState.value.profiles.awaitingDirectoryCheck },
                onVerifiedRows = { session, page ->
                    eviction.currentStores.resultInbox.reconcileHistory(session, page)
                },
                onAfterHistorySync = { synced ->
                    if (synced.observedNative != null &&
                        observationCoordinator.reconcileAfterHistorySync(
                            synced,
                            observedActivity(synced.botProfile),
                            directoryRouter::identityIndex,
                            ::canObserve,
                        )
                    ) {
                        depsState.value.persistence.persist()
                    }
                },
                readGrant = { profile -> depsState.value.profiles.avatarGrant(profile) },
                sourceOwner = { profile ->
                    depsState.value
                        .wave2
                        .libraryIndex
                        .sourceOwner(profile)
                },
                archivedEntries = { archivedEntriesOf(depsState.value.sprint) },
                onAuthoritativeEmptyHistory = { emptySession ->
                    val emptyKeys = emptySession.knownSessionKeys()
                    if (emptyKeys.isNotEmpty()) {
                        depsState.value.localSearch.updateIndex(state.appScope) {
                            for (storedId in emptyKeys) {
                                clearConfirmedMessages(storedId)
                            }
                        }
                    }
                    eviction.clearSearchMatches(emptyKeys, setOf(emptySession.key))
                },
            )
        }
    SideEffect {
        historyRef[0] = historyLoader
        profiles.bindHistoryRevocation { allowed -> invalidateRevokedHistory(state, historyLoader, allowed) }
    }
    historyLoader.update(historySearch, ::canDisplayProfile) { gen -> onUnauthorizedState.value(gen) }

    val ownerRef =
        remember(state, api, accountKey, state.authGeneration, eviction) {
            arrayOfNulls<SessionDirectoryObservationOwner>(1)
        }
    val latestDirectoryLoad =
        rememberUpdatedState<suspend (DirectoryRead) -> Boolean> { request ->
            ownerRef[0]?.refreshSessionDirectory(request) == true
        }
    val directoryPolling =
        remember(api, state.authGeneration, environment.verifiedRoutes, environment.includeExternalChannels) {
            val auth = state.authGeneration
            DirectoryPolling(SystemClock::elapsedRealtime, { latestDirectoryLoad.value(it) }) { manualRefresh ->
                if (auth == state.authGeneration) {
                    state.directory = state.directory.copy(manualRefreshing = manualRefresh)
                }
            }
        }
    val directoryPollingState = rememberUpdatedState(directoryPolling)

    val referenceAuth = state.authGeneration
    val referenceAccess =
        remember(api, profiles, state, referenceAuth, sprint, taskAccess) {
            ReferenceAccess(
                api,
                taskAccess,
                directory = { target ->
                    if (!state.logged ||
                        referenceAuth != state.authGeneration ||
                        !canChat(target.profile) ||
                        !canListSessions(target.profile)
                    ) {
                        emptyList()
                    } else {
                        state.directory.sessions().filter { row ->
                            row.storedSessionId.sessionProfile() == target.profile &&
                                row.allKnownKeys().none {
                                    depsState.value.taskAccess.sessionHidden(target.profile, it.rawSessionId())
                                }
                        }
                    }
                },
            )
        }
    val transcripts = historyLoader.transcripts
    DisposableEffect(transcripts) { onDispose { transcripts.clear() } }
    val visibleWindow =
        remember(state, api, accountKey, state.authGeneration, eviction) {
            VisibleSessionWindow(transcripts)
        }
    SideEffect { visibleWindow.bind(transcripts) }
    val foregroundReplies =
        remember(accountKey, state, state.authGeneration, scope, ctx) {
            ForegroundVoiceReplies(accountKey, scope) { generation, owner, item ->
                ListeningQueue.playBriefly(ctx, accountKey, generation, owner, item)
            }
        }
    val handles =
        remember(
            activeProfileState,
            directoryRouter,
            artifactReconciler,
            observationCoordinator,
            historyLoader,
            referenceAccess,
            foregroundReplies,
        ) {
            DirectoryObservationHandles(
                activeProfiles = activeProfileState.activeByProfile,
                directoryRouter = directoryRouter,
                artifactReconciler = artifactReconciler,
                observationCoordinator = observationCoordinator,
                historyLoader = historyLoader,
                referenceAccess = referenceAccess,
                foregroundReplies = foregroundReplies,
            )
        }
    val handlesState = rememberUpdatedState(handles)

    val owner =
        remember(state, api, accountKey, state.authGeneration, eviction) {
            SessionDirectoryObservationOwner(
                state = state,
                api = api,
                scope = scope,
                eviction = eviction,
                depsState = depsState,
                environmentState = environmentState,
                onUnauthorizedState = onUnauthorizedState,
                handlesState = handlesState,
                directoryPollingState = directoryPollingState,
                visibleWindow = visibleWindow,
            )
        }
    SideEffect { owner.bindProfiles(profiles) }
    ownerRef[0] = owner
    return owner
}

/**
 * Shared manual conversation-recheck host (Astra #1835).
 * Routes directory 403 denials through [SessionDirectoryObservationOwner.markDirectoryDenied] so
 * manual rechecks reset observation activity identically to automatic directory polling.
 */
@Composable
internal fun RootConversationRecheckHost(
    current: SessionState? = null,
    state: ChatState,
    api: Api,
    profiles: BotProfileStore,
    accountKey: String,
    sprint: SprintWorkspaceController,
    personalAccess: PersonalSessionAccess,
    persistence: WorkspacePersistenceCoordinator,
    directoryOwner: SessionDirectoryObservationOwner,
    canListSessions: (String?) -> Boolean,
    onUnauthorized: (Int) -> Unit,
    onOpenTarget: (SessionState) -> Unit,
) {
    val generation = state.authGeneration

    fun canReview(bot: String) =
        (!personalAccess.recovering || state.queueRestoreReady) &&
            profiles.directoryVerified &&
            !profiles.directoryDenied &&
            canListSessions(bot)
    val held =
        if (current == null) {
            heldConversations(state, ::canReview, sprint::isPhysicalSessionDenied)
        } else {
            listOfNotNull(current.botProfile?.takeIf(::canReview)?.let { HeldConversation(current, it) })
        }
    key(accountKey, generation, current) {
        ConversationRecheckAction(
            requests = held,
            check = { requests ->
                if (!state.logged || generation != state.authGeneration) {
                    return@ConversationRecheckAction emptyList()
                }
                val found =
                    recheckConversations(
                        requests,
                        state,
                        api,
                        profiles,
                        sprint,
                        directoryOwner.historyLoader,
                        unavailable = directoryOwner::evictUnavailablePhysicalSession,
                        deniedDirectory = directoryOwner::markDirectoryDenied,
                        unauthorized = onUnauthorized,
                    )
                if (found.isNotEmpty() && state.logged && generation == state.authGeneration) {
                    persistence.persist(sync = true)
                    directoryOwner.directoryPolling.pull()
                }
                found
            },
            visible = { item ->
                state.logged &&
                    generation == state.authGeneration &&
                    item.current(state) &&
                    canReview(item.profile) &&
                    !directoryOwner.isSessionDenied(item.target)
            },
            open = onOpenTarget,
            currentOnly = current != null,
        )
    }
}
