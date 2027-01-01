package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Logged-in lifecycle observers, directory/workspace retention, queue dispatching,
 * and gateway activity streams extracted out of `MainActivityKt.Root` (#1759).
 */
@Composable
internal fun RootLoggedEffects(
    activity: MainActivity,
    state: ChatState,
    api: Api,
    profiles: BotProfileStore,
    groups: HostedGroups,
    sprint: SprintWorkspaceController,
    workspaces: WorkspaceReadStores,
    localSearch: LocalSessionSearch,
    organization: SessionOrganization,
    readingPositions: ChatReadingPositionStore,
    capabilityReads: CapabilityReads,
    resultInbox: ResultInboxStore,
    wave2: Wave2WorkspaceController,
    botDirectory: NativeProfileDirectory?,
    botPreferences: BotProfilePreferences,
    coldStartRestore: ColdStartRestoreCoordinator,
    historyLoader: SessionHistoryLoader,
    personalAccess: PersonalSessionAccess,
    directoryRouter: DirectorySessionRouter,
    directoryPolling: DirectoryPolling,
    observationCoordinator: SessionObservationCoordinator,
    transcripts: SessionTranscriptCache,
    taskAccess: TaskAccess,
    network: NetworkEnvironment,
    networkRevision: Int,
    instanceUsesRoute: Boolean,
    verifiedRoutes: List<String>,
    activeProfiles: SnapshotStateMap<String?, Boolean>,
    primaryBot: String?,
    inviteGroup: Boolean,
    getVisibleSessions: () -> List<DirectorySession>,
    getDetachedSearchMatch: () -> DetachedSearchMatch?,
    clearDetachedSearchMatch: () -> Unit,
    getCachedLocation: () -> CachedSearchLocation?,
    clearCachedLocation: () -> Unit,
    getNextProfile: () -> String?,
    clearNextProfile: () -> Unit,
    getSelectedBotFilter: () -> String?,
    clearSelectedBotFilter: () -> Unit,
    onScheduleCacheUpdated: () -> Unit,
    onAccountInfo: (AuthAccountInfo?) -> Unit,
    onConnectionStatus: (ServerHealthState) -> Unit,
    latestOnSessionAvailable: (String) -> Unit,
    canDisplayProfile: (String?) -> Boolean,
    canChat: (String?) -> Boolean,
    canListSessions: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    canObserve: (SessionState) -> Boolean,
    handle401: (Int) -> Unit,
    watchSubagents: (SessionState) -> Unit,
    commitTurn: (SessionState, LiveTurn) -> Unit,
    startNative: suspend (
        SessionState,
        String,
        String,
        Boolean,
        List<ComposerAttachment>,
    ) -> Boolean,
    inspectInterrupted: (SessionState, LiveTurn, Boolean) -> Unit,
    restoreDefaultBot: () -> Unit,
    directorySession: (DirectorySession) -> SessionState,
    observedActivity: (String?) -> SessionObservationCoordinator.ObservationActivity?,
    reconcileObservedActivity: (SessionObservationCoordinator.ObservationActivity) -> Unit,
    currentForkChildKeys: () -> Set<String>,
    currentForkParentMap: () -> Map<String, Set<String>>,
    branchPrefs: (String?) -> SharedPreferences,
) {
    val curVisibleSessions by rememberUpdatedState(getVisibleSessions)
    val curDetachedSearchMatch by rememberUpdatedState(getDetachedSearchMatch)
    val curClearDetachedSearchMatch by rememberUpdatedState(clearDetachedSearchMatch)
    val curCachedLocation by rememberUpdatedState(getCachedLocation)
    val curClearCachedLocation by rememberUpdatedState(clearCachedLocation)
    val curNextProfile by rememberUpdatedState(getNextProfile)
    val curClearNextProfile by rememberUpdatedState(clearNextProfile)
    val curSelectedBotFilter by rememberUpdatedState(getSelectedBotFilter)
    val curClearSelectedBotFilter by rememberUpdatedState(clearSelectedBotFilter)
    val curScheduleCacheUpdated by rememberUpdatedState(onScheduleCacheUpdated)
    val curAccountInfo by rememberUpdatedState(onAccountInfo)
    val curConnectionStatus by rememberUpdatedState(onConnectionStatus)
    val curSessionAvailable by rememberUpdatedState(latestOnSessionAvailable)
    val curCanDisplayProfile by rememberUpdatedState(canDisplayProfile)
    val curCanChat by rememberUpdatedState(canChat)
    val curCanListSessions by rememberUpdatedState(canListSessions)
    val curIsSessionDenied by rememberUpdatedState(isSessionDenied)
    val curCanObserve by rememberUpdatedState(canObserve)
    val curHandle401 by rememberUpdatedState(handle401)
    val curWatchSubagents by rememberUpdatedState(watchSubagents)
    val curCommitTurn by rememberUpdatedState(commitTurn)
    val curStartNative by rememberUpdatedState(startNative)
    val curInspectInterrupted by rememberUpdatedState(inspectInterrupted)
    val curRestoreDefaultBot by rememberUpdatedState(restoreDefaultBot)
    val curDirectorySession by rememberUpdatedState(directorySession)
    val curObservedActivity by rememberUpdatedState(observedActivity)
    val curReconcileObservedActivity by rememberUpdatedState(reconcileObservedActivity)
    val curForkChildKeys by rememberUpdatedState(currentForkChildKeys)
    val curForkParentMap by rememberUpdatedState(currentForkParentMap)
    val curBranchPrefs by rememberUpdatedState(branchPrefs)
    val curPrimaryBot by rememberUpdatedState(primaryBot)
    LaunchedEffect(activity, api, state.authGeneration) {
        val generation = state.authGeneration
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!withContext(Dispatchers.IO) { api.hasSession() }) curHandle401(generation)
        }
    }
    LaunchedEffect(resultInbox) {
        resultInbox.start()
    }
    LaunchedEffect(profiles, inviteGroup) { curRestoreDefaultBot() }
    LaunchedEffect(profiles, profiles.loginExpired, profiles.directoryDenied) {
        if (profiles.loginExpired) {
            curHandle401(state.authGeneration)
        } else if (profiles.directoryDenied) {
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
        val loaded = current.sessions().mapNotNull { it.sessionId.sessionProfile() }.toSet() + sprint.archivedEntries.keys
        val cached =
            preview.filter {
                val profile = it.sessionId.sessionProfile()
                curCanListSessions(profile) &&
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
            state.directory = current.copy(stored = (current.sessions() + active).sortedByDescending { it.lastActiveAt })
        }
    }
    LaunchedEffect(profiles, wave2, botDirectory, profiles.directoryVerified, profiles.directoryDenied) {
        clearRevokedProfileHistory(
            state.sessions.values,
            profiles.awaitingDirectoryCheck,
            state.turnExecution,
            curCanDisplayProfile,
        )
        historyLoader.evictRevokedProfiles()
        if (curDetachedSearchMatch()?.let { !curCanDisplayProfile(it.botProfile) } == true) {
            curClearDetachedSearchMatch()
        }
        if (curCachedLocation() != null && !curCanDisplayProfile(state.current.botProfile)) {
            curClearCachedLocation()
        }
        if (state.logged) {
            state.sessions.values.toList().forEach { s ->
                if (curCanChat(s.botProfile) &&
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
            resumeAllowedSubagentWatches(state.sessions.values, curCanDisplayProfile, curWatchSubagents)
        }
        val found = botDirectory ?: return@LaunchedEffect
        if (!profiles.directoryVerified) return@LaunchedEffect
        val allowed = found.profiles.toSet()
        resultInbox.retainProfiles(allowed)
        val currentNext = curNextProfile()
        if (currentNext != null && currentNext !in allowed) {
            botPreferences.select(null)
            curClearNextProfile()
        }
        groups.retainProfiles(allowed)
        sprint.retainProfiles(allowed)
        // An unverified directory has no active routes yet. Only the verified roster can remove bookmarks.
        wave2.retainAuthorizedProfiles(allowed)
        val currentFilter = curSelectedBotFilter()
        if (currentFilter != null && currentFilter !in allowed) curClearSelectedBotFilter()
        organization.retainProfiles(allowed)
        readingPositions.retainProfiles(allowed, found.defaultProfile)
        capabilityReads.retain(allowed)
        workspaces.retain(verifiedRoutes.toSet() + null)
        localSearch.retainProfiles(allowed)
        if (!state.logged) return@LaunchedEffect
        curRestoreDefaultBot()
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
                curCanChat(s.botProfile) &&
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
        resumeAllowedSubagentWatches(released, curCanDisplayProfile, curWatchSubagents)
    }

    val preferredBot by rememberUpdatedState(curNextProfile())
    val recoveryReady = !personalAccess.recovering || (state.queueRestoreReady && profiles.directoryVerified)
    LaunchedEffect(
        activity,
        historyLoader,
        profiles.directoryVerified,
        botDirectory?.profiles,
        profiles.grantRevision,
        networkRevision,
        personalAccess,
        recoveryReady,
    ) {
        if (!recoveryReady) return@LaunchedEffect
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            for (sid in personalAccess.pending) {
                if (!personalAccess.recovering) {
                    if (curCanDisplayProfile(sid.sessionProfile())) historyLoader.loadHistoryPage(sid, 0)
                    continue
                }
                val profile = sid.sessionProfile() ?: continue
                // Listing a directory and reading one known physical conversation are separate grants.
                if (!curCanDisplayProfile(profile) || sprint.isPhysicalSessionDenied(profile, sid)) continue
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
                        curCanDisplayProfile(profile) &&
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
                    curSessionAvailable(sid)
                }
            }
        }
    }
    // Only the selected instance needs a version read before the user opens the server list.
    val selectedOrigin = activity.dashboard.servers.firstOrNull { it.origin == api.origin }
    val connected = !instanceUsesRoute || (network.kind != RouteKind.UNKNOWN && !network.disconnected)
    val lastObservedNetwork = remember(wave2, state.authGeneration) { mutableStateOf(networkRevision) }
    LaunchedEffect(activity, wave2, state.authGeneration, networkRevision, selectedOrigin, connected) {
        if (!connected) return@LaunchedEffect
        val selected = selectedOrigin ?: return@LaunchedEffect
        val auth = state.authGeneration
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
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
    LaunchedEffect(activity, workspaces, readServices, scheduleProfile, instanceRevision, connected) {
        val profile = scheduleProfile ?: return@LaunchedEffect
        if (!connected) return@LaunchedEffect
        val auth = state.authGeneration
        val jobs = readServices.rest("/api/cron/jobs", profile = profile)
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            pollWorkspaceReads(750, 60_000, { curHandle401(auth) }, readServices, { listOf(jobs) }) {
                prewarmScheduledTasks(
                    api.scheduledTasks(profile, automaticReads = true),
                    workspaces.forProfile(profile),
                )
                curScheduleCacheUpdated()
            }
        }
    }
    LaunchedEffect(activity, profiles, readServices, instanceRevision, connected) {
        if (!connected) return@LaunchedEffect
        val auth = state.authGeneration
        val directory = listOf(readServices.rest("/api/profiles"), readServices.rest("/api/profiles/active"))
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch {
                pollWorkspaceReads(0, 60_000, { curHandle401(auth) }, readServices, { directory }) {
                    profiles.refreshInForeground(preferredBot)
                }
            }
            launch {
                try {
                    val target = readServices.rest("/api/auth/me")
                    if (!readServices.local) readServices.awaitRead(target)
                    val epoch = readServices.epochFor(target)
                    val info = api.capabilities.accountInfo()
                    if (state.logged &&
                        state.authGeneration == auth &&
                        readServices === api.services &&
                        readServices.epochFor(target) == epoch
                    ) {
                        curAccountInfo(info)
                        if (info != null) curConnectionStatus(ServerHealthState.HEALTHY)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: ApiException) {
                    if (error.httpCode == 401) {
                        curHandle401(auth)
                    } else if (state.logged && state.authGeneration == auth) {
                        curConnectionStatus(ServerHealthState.UNKNOWN)
                    }
                } catch (_: Exception) {
                    if (state.logged && state.authGeneration == auth) {
                        curConnectionStatus(ServerHealthState.UNREACHABLE)
                    }
                }
            }
        }
    }
    LaunchedEffect(
        activity,
        groups,
        verifiedRoutes,
        profiles.directoryVerified,
        readServices,
        instanceRevision,
        connected,
    ) {
        if (!connected || !profiles.directoryVerified || verifiedRoutes.isEmpty()) return@LaunchedEffect
        val auth = state.authGeneration
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            for (host in verifiedRoutes) {
                val gateway = readServices.gatewayReads(host)
                launch {
                    val seats = gateway + readServices.rpc("groups.capabilities", host)
                    pollWorkspaceReads(150, 60_000, { curHandle401(auth) }, readServices, { seats }) {
                        groups.seats(host)
                    }
                }
                launch {
                    val rooms = gateway + readServices.rpc("groups.list", host)
                    pollWorkspaceReads(400, 45_000, { curHandle401(auth) }, readServices, { rooms }) {
                        groups.refreshRooms(host, manual = false)
                    }
                }
            }
        }
    }
    LaunchedEffect(activity, workspaces, verifiedRoutes, readServices, instanceRevision, connected) {
        if (!connected) return@LaunchedEffect
        val auth = state.authGeneration
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            for ((index, profile) in verifiedRoutes.withIndex()) {
                launch {
                    // A comparison uses REST history only. No ticket, socket, attach or session activation.
                    pollWorkspaceReads(
                        1_500 + index * 250L,
                        90_000,
                        { curHandle401(auth) },
                        readServices,
                        { emptyList() },
                    ) {
                        prewarmParallelComparisons(
                            ParallelStore(curBranchPrefs(profile)),
                            api.parallelBackend(api.nativeGateway.forSession(profile)),
                            workspaces.forProfile(profile),
                        )
                    }
                }
            }
        }
    }
    val queueRoute = remember(state, api, state.authGeneration) { QueueRouteGuard(taskAccess.routeEpoch) }
    DisposableEffect(activity, transcripts, directoryPolling, verifiedRoutes, networkRevision, network.epoch) {
        val auth = state.authGeneration
        val dispatchRoute = taskAccess.routeEpoch
        queueRoute.changed(dispatchRoute, state.sessions.values + state.composer)
        val lifecycle = activity.lifecycle
        var visible by mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        val observer =
            LifecycleEventObserver { owner, _ ->
                visible = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            }
        lifecycle.addObserver(observer)
        // One dispatcher for the composer and bubble. Directory polling still stops with the activity.
        val worker =
            state.appScope.launch {
                fun dispatchFor(s: SessionState): QueueDispatch? {
                    if (s.queue.entries.isEmpty() ||
                        !curCanChat(s.botProfile) ||
                        curIsSessionDenied(s) ||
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
                        s.live?.takeIf { it.finished }?.let { curCommitTurn(s, it) }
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
                            curStartNative(s, head.text, head.id, true, head.attachments)
                        }
                    }
                }
            }
        onDispose {
            worker.cancel()
            lifecycle.removeObserver(observer)
        }
    }
    LaunchedEffect(activity, transcripts, directoryPolling, verifiedRoutes, networkRevision) {
        val auth = state.authGeneration
        val gatewayAuth = api.nativeGateway.authenticationGeneration
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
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
                            .collectRoomRefreshes(profile, notify = { groups.handleGroupChangeHint(it) }) { rooms ->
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
                                    val forkChildKeys = curForkChildKeys()
                                    val forkParents = curForkParentMap()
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
                                    val observed = curObservedActivity(profile)
                                    if (reconnected && activeProfiles[profile] == false) {
                                        observed?.invalidateDirectory()
                                        directoryPolling.changed(profile)
                                    }
                                    activeProfiles[profile] = snapshot != null
                                    if (profile == curPrimaryBot) {
                                        directoryPolling.setChangeEventsAvailable(snapshot?.changeEvents == true)
                                    }
                                    if (snapshot == null) {
                                        observed?.receiveSnapshot(state.sessions.values, null, curCanObserve)
                                    } else {
                                        val before =
                                            state.directory.activities.filterKeys {
                                                it.sessionProfile() == profile
                                            }
                                        val updated = snapshot.states.mapKeys { profileSessionKey(profile, it.key) }
                                        if (before != updated) {
                                            val started =
                                                updated.any { (id, status) ->
                                                    status != NativeSessionActivity.Idle &&
                                                        (
                                                            before[id] == null ||
                                                                before[id] == NativeSessionActivity.Idle
                                                        )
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
                                            observed.receiveSnapshot(state.sessions.values, updated, curCanObserve)
                                            curReconcileObservedActivity(observed)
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
                                                curInspectInterrupted(s, turn, false)
                                            }
                                            if (status == null || status == NativeSessionActivity.Idle) {
                                                turn.native?.checkAfterSilence(turn)
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (error: ApiException) {
                            if (error.httpCode == 401) curHandle401(auth)
                        }
                    }

                    launch {
                        snapshotFlow {
                            // The revision tracks mutations of the grant map. Only this profile's value restarts its reader.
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
                        Triple(state.directory.checkedThrough, curVisibleSessions(), state.directory.activities)
                    }.collect { (checkedThrough, visible, _) ->
                        val rows = state.directory.sessions()
                        val selected = state.current
                        val previewIndex = directoryRouter.identityIndex()
                        val forkChildKeys = previewIndex.forkChildKeys
                        rows.firstOrNull {
                            previewIndex.findLocalSession(it, listOf(selected)) === selected
                        }?.let { entry ->
                            if (!curIsSessionDenied(selected) &&
                                (selected.live?.finished != false || selected.messages.isEmpty())
                            ) {
                                curDirectorySession(entry)
                                historyLoader.requestSessionHistory(selected)
                            }
                        }
                        val candidates =
                            state.directory.previewCandidates(visible, forkChildKeys) { row ->
                                val owner = row.sessionId.sessionProfile()
                                owner != null &&
                                    curCanListSessions(owner) &&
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
