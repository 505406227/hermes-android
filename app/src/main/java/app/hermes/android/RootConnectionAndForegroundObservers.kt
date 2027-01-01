package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class RootNetworkRouteState(
    val instanceUsesRoute: Boolean,
    val networkOnline: Boolean,
    val networkRestricted: Boolean,
    val networkRevision: Int,
)

internal fun resolveRootNetworkRoute(
    services: ServiceAvailability,
    network: NetworkEnvironment,
    logged: Boolean,
): RootNetworkRouteState {
    val instanceUsesRoute = services.instancePath != ServicePath.LOOPBACK
    return RootNetworkRouteState(
        instanceUsesRoute = instanceUsesRoute,
        networkOnline = !instanceUsesRoute || !network.disconnected,
        networkRestricted = instanceUsesRoute && network.accessIssue == ServiceIssue.APP_RESTRICTED,
        networkRevision = if (logged) network.revision else 0,
    )
}

/** Holds Root-scoped account, server health, and scheduled-task cache revision state. */
@Stable
internal class RootConnectionStatusState(
    accountInfoState: MutableState<AuthAccountInfo?>,
    connectionStatusState: MutableState<ServerHealthState>,
    scheduleCacheRevisionState: MutableIntState,
) {
    var accountInfo: AuthAccountInfo? by accountInfoState
    var connectionStatus: ServerHealthState by connectionStatusState
    var scheduleCacheRevision: Int by scheduleCacheRevisionState
}

@Composable
internal fun rememberRootConnectionStatusState(
    api: Api,
    state: ChatState,
    workspaces: WorkspaceReadStores,
): RootConnectionStatusState {
    val accountInfoState =
        remember(api, state.logged, state.authGeneration) {
            mutableStateOf<AuthAccountInfo?>(null)
        }
    val connectionStatusState = remember(api) { mutableStateOf(ServerHealthState.CHECKING) }
    val scheduleCacheRevisionState = remember(workspaces) { mutableIntStateOf(0) }
    return remember(accountInfoState, connectionStatusState, scheduleCacheRevisionState) {
        RootConnectionStatusState(
            accountInfoState = accountInfoState,
            connectionStatusState = connectionStatusState,
            scheduleCacheRevisionState = scheduleCacheRevisionState,
        )
    }
}

/**
 * Fetches `/api/auth/me` with auth-generation, service-instance, and route-epoch guards so late
 * responses never overwrite newer account or health state. Rethrows [CancellationException].
 */
internal suspend fun refreshForegroundAccountInfo(
    state: ChatState,
    auth: Int,
    readServices: ServiceAvailability,
    currentServices: () -> ServiceAvailability,
    fetchAccountInfo: suspend () -> AuthAccountInfo?,
    onAccountInfo: (AuthAccountInfo?) -> Unit,
    onConnectionStatus: (ServerHealthState) -> Unit,
    onUnauthorized: (Int) -> Unit,
) {
    try {
        val target = readServices.rest("/api/auth/me")
        if (!readServices.local) readServices.awaitRead(target)
        val epoch = readServices.epochFor(target)
        val info = fetchAccountInfo()
        if (state.logged &&
            state.authGeneration == auth &&
            readServices === currentServices() &&
            readServices.epochFor(target) == epoch
        ) {
            onAccountInfo(info)
            if (info != null) onConnectionStatus(ServerHealthState.HEALTHY)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: ApiException) {
        if (error.httpCode == 401) {
            if (state.logged && state.authGeneration == auth) onUnauthorized(auth)
        } else if (state.logged && state.authGeneration == auth) {
            onConnectionStatus(ServerHealthState.UNKNOWN)
        }
    } catch (_: Exception) {
        if (state.logged && state.authGeneration == auth) {
            onConnectionStatus(ServerHealthState.UNREACHABLE)
        }
    }
}

/**
 * Observes profile verification/denial cleanup, local directory preview hydration, revoked-profile
 * eviction, pending physical history recovery, and bounded cold-start restore retries.
 */
@Composable
private fun RootProfileAndRestoreObserversEffect(
    lifecycleOwner: LifecycleOwner,
    runtime: RootAccountRuntime,
    coldStartRestore: ColdStartRestoreCoordinator,
    inviteGroup: Boolean,
    selectedBotFilter: String?,
    onClearRevokedSearchMatches: () -> Unit,
    onClearSelectedBotFilter: () -> Unit,
) {
    val latestRuntime by rememberUpdatedState(runtime)
    val latestInviteGroup by rememberUpdatedState(inviteGroup)
    val currentSelectedBotFilter by rememberUpdatedState(selectedBotFilter)
    val clearRevokedSearchMatches by rememberUpdatedState(onClearRevokedSearchMatches)
    val clearSelectedBotFilter by rememberUpdatedState(onClearSelectedBotFilter)

    fun restoreDefaultBot() =
        with(latestRuntime) {
            restoreDefaultComposerIfVerified(
                state = state,
                prefs = prefs,
                accountKey = accountKey,
                profiles = profiles,
                groups = groups,
                inviteGroup = latestInviteGroup,
                nextRoute = access::nextRoute,
            )
        }

    with(runtime) {
        val verifiedRoutes = access.verifiedRoutes
        val networkRevision = networkRoute.networkRevision
        val botDirectory = profiles.directory

        LaunchedEffect(profiles, inviteGroup) { restoreDefaultBot() }
        LaunchedEffect(profiles, profiles.loginExpired, profiles.directoryDenied) {
            if (profiles.loginExpired) {
                latestRuntime.lifecycle.handle401(state.authGeneration)
            } else if (profiles.directoryDenied) {
                latestRuntime.botPreferences.clearActiveProfile()
                clearSelectedBotFilter()
                organization.retainProfiles(emptySet())
                readingPositions.retainProfiles(emptySet())
                capabilityReads.retain(emptySet())
                resultInbox.retainProfiles(emptySet())
                groups.retainProfiles(emptySet())
                sprint.clearRemoteState()
                workspaces.retain(setOf(null))
                state.directory =
                    state.directory.copy(
                        stored = state.directory.stored?.filter { it.sessionId.sessionProfile() == null },
                    )
                localSearch.retainProfiles(emptySet())
            }
        }
        LaunchedEffect(localSearch) {
            val preview = localSearch.directoryPreview()
            val current = state.directory
            val loaded =
                current.sessions().mapNotNull { it.sessionId.sessionProfile() }.toSet() +
                    sprint.archivedEntries.keys
            val cached =
                preview.filter {
                    val profile = it.sessionId.sessionProfile()
                    access.canListSessions(profile) &&
                        (
                            !current.hasResult ||
                                profile in current.failedProfiles &&
                                profile !in loaded ||
                                current.loading &&
                                profile !in loaded
                        )
                }
            if (state.logged && cached.isNotEmpty()) {
                val (archived, active) = cached.partition { it.archived }
                for ((owner, rows) in archived.groupBy { it.sessionId.sessionProfile() }) {
                    if (owner != null) sprint.archivedEntries[owner] = rows
                }
                state.directory =
                    current.copy(stored = (current.sessions() + active).sortedByDescending { it.lastActiveAt })
            }
        }
        LaunchedEffect(profiles, wave2, botDirectory, profiles.directoryVerified, profiles.directoryDenied) {
            clearRevokedProfileHistory(
                state.sessions.values,
                profiles.awaitingDirectoryCheck,
                state.turnExecution,
                access::canDisplayProfile,
            )
            historyLoader.evictRevokedProfiles()
            clearRevokedSearchMatches()
            if (state.logged) {
                state.sessions.values.toList().forEach { s ->
                    if (access.canChat(s.botProfile) &&
                        !s.previewUnavailable &&
                        !personalAccess.awaitingRecovery(s) &&
                        s.live == null &&
                        !state.turnExecution.hasActiveOwner(s) &&
                        !s.preparingPhonePrompt &&
                        (
                            s.nativePending != null ||
                                s.observedNative != null ||
                                coldStartRestore.hasDeferredDraft(s) ||
                                (s.lastCreateKey.isNotBlank() && !s.sessionId.isNullOrBlank() && !s.placeholderSid)
                        )
                    ) {
                        coldStartRestore.restorePending(s)
                    }
                }
                resumeAllowedSubagentWatches(
                    state.sessions.values,
                    access::canDisplayProfile,
                    directoryOwner::watchSubagents,
                )
            }
            val found = botDirectory ?: return@LaunchedEffect
            if (!profiles.directoryVerified) return@LaunchedEffect
            val allowed = found.profiles.toSet()
            resultInbox.retainProfiles(allowed)
            val nextProfile = latestRuntime.botPreferences.activeProfile
            if (nextProfile != null && nextProfile !in allowed) {
                latestRuntime.botPreferences.clearActiveProfile()
            }
            groups.retainProfiles(allowed)
            sprint.retainProfiles(allowed)
            // An unverified directory has no active routes yet. Only the verified roster can remove bookmarks.
            wave2.retainAuthorizedProfiles(allowed)
            if (currentSelectedBotFilter != null && currentSelectedBotFilter !in allowed) {
                clearSelectedBotFilter()
            }
            organization.retainProfiles(allowed)
            readingPositions.retainProfiles(allowed, found.defaultProfile)
            capabilityReads.retain(allowed)
            workspaces.retain(verifiedRoutes.toSet() + null)
            localSearch.retainProfiles(allowed)
            if (!state.logged) return@LaunchedEffect
            restoreDefaultBot()
        }
        LaunchedEffect(
            state.logged,
            state.directory.checkedThrough,
            state.directory.stored,
            personalAccess.pending.takeIf { personalAccess.recovering },
        ) {
            if (!state.logged) return@LaunchedEffect
            val released = personalAccess.takeReleased(state.sessions)
            state.sessions.values.forEach { s ->
                val observed = s in released && s.observedNative != null && s.nativePending == null
                if ((!s.directoryViewOnly || observed) &&
                    access.canChat(s.botProfile) &&
                    !s.previewUnavailable &&
                    !personalAccess.awaitingRecovery(s) &&
                    s.live == null &&
                    s.runJob?.isActive != true &&
                    !s.preparingPhonePrompt &&
                    (
                        observed ||
                            s.nativePending != null ||
                            coldStartRestore.hasDeferredDraft(s) ||
                            (s.lastCreateKey.isNotBlank() && !s.sessionId.isNullOrBlank() && !s.placeholderSid)
                    )
                ) {
                    coldStartRestore.restorePending(s)
                }
            }
            resumeAllowedSubagentWatches(released, access::canDisplayProfile, directoryOwner::watchSubagents)
        }

        val recoveryReady = !personalAccess.recovering || (state.queueRestoreReady && profiles.directoryVerified)
        LaunchedEffect(
            lifecycleOwner,
            historyLoader,
            profiles.directoryVerified,
            botDirectory?.profiles,
            profiles.grantRevision,
            networkRevision,
            personalAccess,
            recoveryReady,
        ) {
            if (!recoveryReady) return@LaunchedEffect
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                for (sid in personalAccess.pending) {
                    if (!personalAccess.recovering) {
                        if (access.canDisplayProfile(sid.sessionProfile())) historyLoader.loadHistoryPage(sid, 0)
                        continue
                    }
                    val profile = sid.sessionProfile() ?: continue
                    // Listing a directory and reading one known physical conversation are separate grants.
                    if (!access.canDisplayProfile(profile) || sprint.isPhysicalSessionDenied(profile, sid)) continue
                    val grant = profiles.avatarGrant(profile) ?: continue
                    val owner = historyLoader.sourceAt(profile)
                    val auth = state.authGeneration

                    fun current() =
                        state.logged &&
                            state.authGeneration == auth &&
                            state.queueRestoreReady &&
                            profiles.directoryVerified &&
                            profiles.avatarGrant(profile) == grant &&
                            historyLoader.sourceAt(profile) == owner &&
                            access.canDisplayProfile(profile) &&
                            !sprint.isPhysicalSessionDenied(profile, sid)
                    val result =
                        historyLoader.fetchExactHistoryPage(
                            sid,
                            0,
                            grant,
                            owner,
                            manual = false,
                            stillCurrent = ::current,
                        )
                    if (result is SessionMessagesOutcome.Success && current()) {
                        personalAccess.verifiedPhysical(sid, state.sessions.values)
                        evictionCoordinator.onSessionAvailable(sid)
                    }
                }
            }
        }

        LaunchedEffect(state.logged) {
            if (!state.logged) return@LaunchedEffect
            // 冷启动失败（网络/5xx）时 restored 不置位：最多再补两次，成功后立即停。
            // 每次都要等这次 restore 真正结束再重试（P0-1），不能 4s 后盲发下一次。
            runRestoreAttempts(
                maxTries = 3,
                retryDelayMs = 4_000L,
                isRestored = { state.restored },
                isRestoring = { state.restoring },
                attempt = { coldStartRestore.restoreOnce() },
            )
        }
    }
}

/**
 * Coordinates foreground server health checks, scheduled-task prewarming, profile refresh,
 * `/api/auth/me` account info reads, group seats/rooms prewarming, and parallel comparison prewarming.
 */
@Composable
private fun RootForegroundReadObserversEffect(
    lifecycleOwner: LifecycleOwner,
    runtime: RootAccountRuntime,
    selectedOrigin: DashboardServer?,
) {
    val latestRuntime by rememberUpdatedState(runtime)
    with(runtime) {
        val route = networkRoute
        val instanceUsesRoute = route.instanceUsesRoute
        val networkRevision = route.networkRevision
        val verifiedRoutes = access.verifiedRoutes
        val connected = !instanceUsesRoute || (network.kind != RouteKind.UNKNOWN && !network.disconnected)
        // Only the selected instance needs a version read before the user opens the server list.
        val lastObservedNetwork = remember(wave2, state.authGeneration) { mutableStateOf(networkRevision) }
        LaunchedEffect(lifecycleOwner, wave2, state.authGeneration, networkRevision, selectedOrigin, connected) {
            if (!connected) return@LaunchedEffect
            val selected = selectedOrigin ?: return@LaunchedEffect
            val auth = state.authGeneration
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                val changed = lastObservedNetwork.value != networkRevision
                lastObservedNetwork.value = networkRevision
                wave2.refreshServerHealth(listOf(selected), auth, force = changed)
            }
        }
        val instanceRevision = if (instanceUsesRoute) networkRevision else 0
        val readServices = api.services
        val scheduleProfile =
            (state.current.botProfile ?: profiles.directory?.defaultProfile)
                ?.takeIf { profiles.directoryVerified && it in profiles.directory?.profiles.orEmpty() }
        LaunchedEffect(lifecycleOwner, workspaces, readServices, scheduleProfile, instanceRevision, connected) {
            val profile = scheduleProfile ?: return@LaunchedEffect
            if (!connected) return@LaunchedEffect
            val auth = state.authGeneration
            val jobs = readServices.rest("/api/cron/jobs", profile = profile)
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                pollWorkspaceReads(750, 60_000, { latestRuntime.lifecycle.handle401(auth) }, readServices, { listOf(jobs) }) {
                    prewarmScheduledTasks(
                        api.scheduledTasks(profile, automaticReads = true),
                        workspaces.forProfile(profile),
                    )
                    connectionState.scheduleCacheRevision++
                }
            }
        }
        LaunchedEffect(lifecycleOwner, profiles, readServices, instanceRevision, connected) {
            if (!connected) return@LaunchedEffect
            val auth = state.authGeneration
            val directory = listOf(readServices.rest("/api/profiles"), readServices.rest("/api/profiles/active"))
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    pollWorkspaceReads(0, 60_000, { latestRuntime.lifecycle.handle401(auth) }, readServices, { directory }) {
                        profiles.refreshInForeground(latestRuntime.botPreferences.activeProfile)
                    }
                }
                launch {
                    refreshForegroundAccountInfo(
                        state = state,
                        auth = auth,
                        readServices = readServices,
                        currentServices = { api.services },
                        fetchAccountInfo = { api.capabilities.accountInfo() },
                        onAccountInfo = { connectionState.accountInfo = it },
                        onConnectionStatus = { connectionState.connectionStatus = it },
                        onUnauthorized = { latestRuntime.lifecycle.handle401(it) },
                    )
                }
            }
        }
        LaunchedEffect(
            lifecycleOwner,
            groups,
            verifiedRoutes,
            profiles.directoryVerified,
            readServices,
            instanceRevision,
            connected,
        ) {
            if (!connected || !profiles.directoryVerified || verifiedRoutes.isEmpty()) return@LaunchedEffect
            val auth = state.authGeneration
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                for (host in verifiedRoutes) {
                    val gateway = readServices.gatewayReads(host)
                    launch {
                        val seats = gateway + readServices.rpc("groups.capabilities", host)
                        pollWorkspaceReads(150, 60_000, { latestRuntime.lifecycle.handle401(auth) }, readServices, { seats }) {
                            groups.seats(host)
                        }
                    }
                    launch {
                        val rooms = gateway + readServices.rpc("groups.list", host)
                        pollWorkspaceReads(400, 45_000, { latestRuntime.lifecycle.handle401(auth) }, readServices, { rooms }) {
                            groups.refreshRooms(host, manual = false)
                        }
                    }
                }
            }
        }
        LaunchedEffect(lifecycleOwner, workspaces, verifiedRoutes, readServices, instanceRevision, connected) {
            if (!connected) return@LaunchedEffect
            val auth = state.authGeneration
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                for ((index, profile) in verifiedRoutes.withIndex()) {
                    launch {
                        // A comparison uses REST history only. No ticket, socket, attach or session activation.
                        pollWorkspaceReads(
                            1_500 + index * 250L,
                            90_000,
                            { latestRuntime.lifecycle.handle401(auth) },
                            readServices,
                            { emptyList() },
                        ) {
                            prewarmParallelComparisons(
                                ParallelStore(branchPrefs(profile)),
                                api.parallelBackend(api.nativeGateway.forSession(profile)),
                                workspaces.forProfile(profile),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Single FIFO queue dispatcher shared by composer and bubble entries.
 * Dispatches queued prompts with `consumeDraft = !head.separateDraft` to preserve separate drafts.
 */
@Composable
private fun RootQueueDispatchEffect(
    lifecycleOwner: LifecycleOwner,
    runtime: RootAccountRuntime,
    turnCommands: RootTurnCommands,
) {
    val latestRuntime by rememberUpdatedState(runtime)
    val latestTurnCommands by rememberUpdatedState(turnCommands)
    with(runtime) {
        val verifiedRoutes = access.verifiedRoutes
        val networkRevision = networkRoute.networkRevision
        val networkEpoch = network.epoch
        val queueRoute = remember(state, api, state.authGeneration) { QueueRouteGuard(taskAccess.routeEpoch) }

        DisposableEffect(lifecycleOwner, transcripts, directoryPolling, verifiedRoutes, networkRevision, networkEpoch) {
            val auth = state.authGeneration
            val dispatchRoute = taskAccess.routeEpoch
            queueRoute.changed(dispatchRoute, state.sessions.values + state.composer)
            val ownerLifecycle = lifecycleOwner.lifecycle
            var visible by mutableStateOf(ownerLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            val observer =
                LifecycleEventObserver { owner, _ ->
                    visible = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                }
            ownerLifecycle.addObserver(observer)
            // One dispatcher for the composer and bubble. Directory polling still stops with the activity.
            val worker =
                state.appScope.launch {
                    fun dispatchFor(s: SessionState): QueueDispatch? {
                        if (s.queue.entries.isEmpty() ||
                            !latestRuntime.access.canChat(s.botProfile) ||
                            directoryOwner.isSessionDenied(s) ||
                            taskAccess.routeEpoch != dispatchRoute ||
                            sprint.serverQueueHeld[s.key] == true ||
                            sprint.serverQueueResuming[s.key] == true
                        ) {
                            return null
                        }
                        // Keep FIFO through the last explicit bubble reply, even if its window has since closed.
                        if (!visible && s.queue.entries.none { it.fromBubble }) return null
                        val states = state.directory.activities
                        val verified = activeProfiles[s.botProfile]
                        if (verified == null &&
                            !s.queueIdleConfirmed &&
                            s.attachmentState != AttachmentState.Detached
                        ) {
                            return null
                        }
                        val known = verified == true
                        val index = directoryRouter.identityIndex()
                        if (index.crossesForkBoundary(s)) return null
                        val status = index.sessionActivity(s, states)
                        if (status != null) return s.queueDispatch(known, status)
                        val row = index.findDirectoryEntry(s)
                        return s.queueDispatch(known, row?.activityIn(states, index.forkChildKeys))
                    }
                    snapshotFlow {
                        if (!state.queueRestoreReady) return@snapshotFlow emptyList()
                        state.sessions.values.mapNotNull(::dispatchFor)
                    }.collect { candidates ->
                        for (candidate in candidates) {
                            val (s, head, verifyIdle) = candidate
                            if (!state.logged || state.authGeneration != auth || state.sessions[s.key] !== s) continue
                            if (dispatchFor(s) != candidate) continue
                            s.live?.takeIf { it.finished }?.let { latestTurnCommands.commitTurn(s, it) }
                            if (verifyIdle) {
                                // session.resume opens a conversation and may clear notifications.
                                // Wait for the already running activity stream. If the server
                                // cannot verify the target, leave the original queue for review.
                                if (s.attachmentState == AttachmentState.Detached ||
                                    activeProfiles[s.botProfile] == false
                                ) {
                                    s.pausePendingQueue("请打开原会话，核对队列后继续发送。")
                                }
                            } else {
                                latestTurnCommands.startNative(
                                    s,
                                    head.text,
                                    head.id,
                                    fromQueue = true,
                                    attachments = head.attachments,
                                    consumeDraft = !head.separateDraft,
                                )
                            }
                        }
                    }
                }
            onDispose {
                worker.cancel()
                ownerLifecycle.removeObserver(observer)
            }
        }
    }
}

/**
 * Observes gateway directory/group/btw/background/moa/reaction streams, per-profile session
 * activity, transcript prefetching, and visible directory polling with full `finally` cleanup.
 */
@Composable
private fun RootGatewayEventObserversEffect(
    lifecycleOwner: LifecycleOwner,
    runtime: RootAccountRuntime,
    turnCommands: RootTurnCommands,
    onDirectorySession: (DirectorySession) -> SessionState,
) {
    val latestRuntime by rememberUpdatedState(runtime)
    val latestTurnCommands by rememberUpdatedState(turnCommands)
    val openDirectorySession by rememberUpdatedState(onDirectorySession)
    with(runtime) {
        val verifiedRoutes = access.verifiedRoutes
        val networkRevision = networkRoute.networkRevision
        val readServices = api.services

        LaunchedEffect(lifecycleOwner, transcripts, directoryPolling, verifiedRoutes, networkRevision) {
            val auth = state.authGeneration
            val gatewayAuth = api.nativeGateway.authenticationGeneration
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    for (profile in verifiedRoutes) {
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .directoryChanges
                                .collect { change ->
                                    if (change.profile == profile && state.logged && state.authGeneration == auth) {
                                        directoryPolling.hinted(change)
                                    }
                                }
                        }
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .groupChanges
                                .collectRoomRefreshes(
                                    profile,
                                    notify = { groups.handleGroupChangeHint(it) },
                                ) { rooms ->
                                    if (!state.logged ||
                                        state.authGeneration != auth ||
                                        readServices !== api.services ||
                                        gatewayAuth != api.nativeGateway.authenticationGeneration
                                    ) {
                                        return@collectRoomRefreshes
                                    }
                                    try {
                                        groups.refreshRooms(profile, rooms, manual = false)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        // Best-effort room refresh.
                                    }
                                }
                        }
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .btwEvents
                                .collect { signal -> sprint.onBtwNotification(signal) }
                        }
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .backgroundEvents
                                .collect { signal -> wave2.onBackgroundEvent(signal) }
                        }
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .moaEvents
                                .collect { signal -> wave2.onMoaEvent(signal) }
                        }
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .reactionEvents
                                .collect { signal -> wave2.onReactionEvent(signal) }
                        }
                    }
                    for (profile in verifiedRoutes) {
                        suspend fun watchActivity(activityGrant: Long) {
                            try {
                                api.nativeGateway.forSession(profile).watchSessionActivity(
                                    gatewayAuth,
                                    isRelevant = { id ->
                                        val qualified = profileSessionKey(profile, id)
                                        val combined =
                                            state.directory.sessions().asSequence() +
                                                sprint.archivedEntries.values
                                                    .flatten()
                                                    .asSequence()
                                        val forkChildKeys = sessionForkChildKeys(combined, state.knownForkLinks)
                                        val forkParents = sessionForkParentMap(combined, state.knownForkLinks)
                                        state.directory.sessions().any {
                                            val row = it.normalizedForForks(forkChildKeys, forkParents)
                                            qualified in row.aliases ||
                                                qualified == row.storedSessionId ||
                                                qualified == row.sessionId
                                        } ||
                                            state.sessions.values.any {
                                                it.botProfile == profile &&
                                                    it.sessionId == id &&
                                                    it.live?.native != null
                                            }
                                    },
                                ) { snapshot ->
                                    if (state.authGeneration == auth &&
                                        state.logged &&
                                        gatewayAuth == api.nativeGateway.authenticationGeneration &&
                                        profiles.directoryVerified &&
                                        profiles.avatarGrant(profile) == activityGrant
                                    ) {
                                        val reconnected = activeProfiles[profile] != true && snapshot != null
                                        val observed = directoryOwner.observedActivity(profile)
                                        if (reconnected && activeProfiles[profile] == false) {
                                            observed?.invalidateDirectory()
                                            directoryPolling.changed(profile)
                                        }
                                        activeProfiles[profile] = snapshot != null
                                        if (profile == latestRuntime.primaryBot) {
                                            directoryPolling.setChangeEventsAvailable(snapshot?.changeEvents == true)
                                        }
                                        if (snapshot == null) {
                                            observed?.receiveSnapshot(
                                                state.sessions.values,
                                                null,
                                                directoryOwner::canObserve,
                                            )
                                        } else {
                                            val before =
                                                state.directory.activities.filterKeys {
                                                    it.sessionProfile() == profile
                                                }
                                            val updated =
                                                snapshot.states.mapKeys { profileSessionKey(profile, it.key) }
                                            if (before != updated) {
                                                val started =
                                                    updated.any { (id, status) ->
                                                        status != NativeSessionActivity.Idle &&
                                                            (before[id] == null || before[id] == NativeSessionActivity.Idle)
                                                    }
                                                if (started) observed?.invalidateDirectory()
                                                directoryPolling.changed(profile)
                                            }
                                            val otherProfiles =
                                                state.directory.activities.filterKeys {
                                                    it.sessionProfile() != profile
                                                }
                                            state.directory =
                                                state.directory.copy(activities = otherProfiles + updated)
                                            if (observed != null) {
                                                observed.receiveSnapshot(
                                                    state.sessions.values,
                                                    updated,
                                                    directoryOwner::canObserve,
                                                )
                                                directoryOwner.reconcileObservedActivity(observed)
                                            }
                                            for (s in state.sessions.values) {
                                                if (s.botProfile != profile) continue
                                                val id = s.sessionId ?: continue
                                                val turn = s.live ?: continue
                                                val status = snapshot.states[id]
                                                if ((reconnected || before[profileSessionKey(profile, id)] != status) &&
                                                    turn.native?.recoveryAction == NativeRecoveryAction.Reconnect &&
                                                    s.runJob?.isActive != true &&
                                                    s.nativePending?.hasSubmissionRisk == true
                                                ) {
                                                    latestTurnCommands.inspectInterrupted(s, turn, manual = false)
                                                }
                                                if (status == null || status == NativeSessionActivity.Idle) {
                                                    turn.native?.checkAfterSilence(turn)
                                                }
                                            }
                                        }
                                    }
                                }
                            } catch (error: ApiException) {
                                if (error.httpCode == 401) latestRuntime.lifecycle.handle401(auth)
                            }
                        }

                        launch {
                            snapshotFlow {
                                // The revision tracks mutations of the grant map.
                                // Only this profile's value restarts its reader.
                                profiles.grantRevision
                                profiles.avatarGrant(profile)
                            }.collectLatest { grant ->
                                if (activeProfiles.remove(profile) != null) {
                                    observationCoordinator.resetActivity(profile)
                                    directoryPolling.changed(profile)
                                }
                                if (grant != null) watchActivity(grant)
                            }
                        }
                    }
                    launch {
                        var lastDirectoryCheck = 0L
                        snapshotFlow {
                            Triple(
                                state.directory.checkedThrough,
                                directoryOwner.visibleSessions,
                                state.directory.activities,
                            )
                        }.collect { (checkedThrough, visible, _) ->
                            val rows = state.directory.sessions()
                            val selected = state.current
                            val previewIndex = directoryRouter.identityIndex()
                            val forkChildKeys = previewIndex.forkChildKeys
                            rows
                                .firstOrNull { previewIndex.findLocalSession(it, listOf(selected)) === selected }
                                ?.let { entry ->
                                    if (!directoryOwner.isSessionDenied(selected) &&
                                        (selected.live?.finished != false || selected.messages.isEmpty())
                                    ) {
                                        openDirectorySession(entry).let { }
                                        historyLoader.requestSessionHistory(selected)
                                    }
                                }
                            val candidates =
                                state.directory.previewCandidates(visible, forkChildKeys) { row ->
                                    val owner = row.sessionId.sessionProfile()
                                    owner != null &&
                                        latestRuntime.access.canListSessions(owner) &&
                                        profiles.avatarGrant(owner) != null &&
                                        row.allKnownKeys().all { key ->
                                            key.sessionProfile() == owner &&
                                                !taskAccess.sessionHidden(owner, key.rawSessionId())
                                        }
                                }
                            transcripts.prefetch(
                                candidates.mapNotNull { entry ->
                                    val s = previewIndex.findLocalSession(entry, state.sessions.values)
                                    val version = entry.transcriptFingerprint()
                                    version.takeUnless {
                                        s?.appliedHistory == it ||
                                            (s?.live?.finished == false && s.messages.isNotEmpty())
                                    }
                                },
                                retryFailed = checkedThrough > lastDirectoryCheck,
                            )
                            lastDirectoryCheck = checkedThrough
                        }
                    }
                    // Waiting for the verified Bot list is not a failed directory request.
                    if (verifiedRoutes.isNotEmpty()) directoryPolling.whileVisible()
                } finally {
                    activeProfiles.clear()
                    observationCoordinator.resetActivity()
                    state.sessions.values.forEach {
                        it.queueIdleConfirmed = false
                        if (it.live == null &&
                            it.runJob?.isActive != true &&
                            it.attachmentState == AttachmentState.Attached
                        ) {
                            it.attachmentState = AttachmentState.Detached
                        }
                    }
                    directoryPolling.setChangeEventsAvailable(false)
                    transcripts.pausePrefetch()
                }
            }
        }
    }
}

/**
 * Hosts all Root-scoped store close, session check/inbox start, profile/restore, foreground read,
 * queue dispatch, gateway event, and hint auto-dismiss effects over [RootAccountRuntime] and
 * [RootTurnRuntime].
 */
@Composable
internal fun RootAccountObserversHost(
    lifecycleOwner: LifecycleOwner,
    runtime: RootAccountRuntime,
    turnRuntime: RootTurnRuntime,
    selectedOrigin: DashboardServer?,
    inviteGroup: Boolean,
    selectedBotFilter: String?,
    onClearSelectedBotFilter: () -> Unit,
    onClearRevokedSearchMatches: () -> Unit,
    onDirectorySession: (DirectorySession) -> SessionState,
) {
    val latestRuntime by rememberUpdatedState(runtime)
    DisposableEffect(runtime.groups, runtime.profiles) {
        onDispose {
            runtime.groups.close()
            runtime.profiles.close()
        }
    }
    LaunchedEffect(lifecycleOwner, runtime.api, runtime.state.authGeneration) {
        val generation = runtime.state.authGeneration
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!withContext(Dispatchers.IO) { runtime.api.hasSession() }) latestRuntime.lifecycle.handle401(generation)
        }
    }
    LaunchedEffect(runtime.resultInbox) {
        runtime.resultInbox.start()
    }
    RootProfileAndRestoreObserversEffect(
        lifecycleOwner = lifecycleOwner,
        runtime = runtime,
        coldStartRestore = turnRuntime.coldStartRestore,
        inviteGroup = inviteGroup,
        selectedBotFilter = selectedBotFilter,
        onClearRevokedSearchMatches = onClearRevokedSearchMatches,
        onClearSelectedBotFilter = onClearSelectedBotFilter,
    )
    RootForegroundReadObserversEffect(
        lifecycleOwner = lifecycleOwner,
        runtime = runtime,
        selectedOrigin = selectedOrigin,
    )
    RootQueueDispatchEffect(
        lifecycleOwner = lifecycleOwner,
        runtime = runtime,
        turnCommands = turnRuntime.commands,
    )
    RootGatewayEventObserversEffect(
        lifecycleOwner = lifecycleOwner,
        runtime = runtime,
        turnCommands = turnRuntime.commands,
        onDirectorySession = onDirectorySession,
    )
    LaunchedEffect(runtime.state.hint) {
        if (runtime.state.hint != null) {
            delay(2_500L)
            runtime.state.hint = null
        }
    }
}
