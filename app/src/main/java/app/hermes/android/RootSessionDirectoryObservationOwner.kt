package app.hermes.android

import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshots.SnapshotStateMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.coroutines.coroutineContext

internal class DirectoryObservationDeps(
    val profiles: BotProfileStore,
    val sprint: SprintWorkspaceController,
    val taskAccess: TaskAccess,
    val wave2: Wave2WorkspaceController,
    val persistence: WorkspacePersistenceCoordinator,
    val localSearch: LocalSessionSearch,
    val capabilityReads: CapabilityReads,
    val chatContracts: MutableMap<String, NativeChatContract>,
)

internal class DirectoryObservationHandles(
    val activeProfiles: SnapshotStateMap<String?, Boolean>,
    val directoryRouter: DirectorySessionRouter,
    val artifactReconciler: SessionArtifactReconciler,
    val observationCoordinator: SessionObservationCoordinator,
    val historyLoader: SessionHistoryLoader,
    val referenceAccess: ReferenceAccess,
    val foregroundReplies: ForegroundVoiceReplies,
)

/**
 * Owns directory observation, routing, history loading, capability reads, title fetch, foreground
 * voice replies, visible-session window state, and retained subagent tracking.
 *
 * Dynamic sub-holders (`directoryPolling`, `visibleWindow`, and updated `handles`) are held via
 * stable references so changing `verifiedRoutes`, `includeExternalChannels`, or `visibleWindow`
 * never rebuilds this owner or interrupts in-flight capability reads, title fetches, or watchers.
 */
@Stable
internal class SessionDirectoryObservationOwner internal constructor(
    private val state: ChatState,
    private val api: Api,
    private val scope: CoroutineScope,
    private val eviction: SessionEvictionCoordinator,
    private val depsState: State<DirectoryObservationDeps>,
    private val environmentState: State<RootDirectoryEnvironment>,
    private val onUnauthorizedState: State<(Int) -> Unit>,
    private val handlesState: State<DirectoryObservationHandles>,
    private val directoryPollingState: State<DirectoryPolling>,
    private val visibleWindow: VisibleSessionWindow,
) {
    private val profilesRefresh = ProfilesDirectoryRefreshState()

    val refreshingDirectory: Boolean
        get() = profilesRefresh.refreshing

    internal fun bindProfiles(profiles: BotProfileStore) {
        profilesRefresh.bind(profiles)
    }

    fun retryProfilesDirectory(): Boolean {
        val capturedProfiles = depsState.value.profiles
        val capturedAuth = state.authGeneration
        return profilesRefresh.launchIfIdle(
            scope = scope,
            capturedProfiles = capturedProfiles,
            capturedAuth = capturedAuth,
            isLogged = { state.logged },
            currentAuth = { state.authGeneration },
            currentProfiles = { depsState.value.profiles },
            isAllowed = {
                !capturedProfiles.directoryDenied &&
                    api.services.shouldCheck(api.services.rest("/api/profiles"), manual = true) &&
                    api.services.shouldCheck(api.services.rest("/api/profiles/active"), manual = true)
            },
            isAlreadyVerified = {
                capturedProfiles.directoryVerified && capturedProfiles.directoryError.isBlank()
            },
            isVerifiedAfter = { capturedProfiles.directoryVerified },
            onPullDirectory = { directoryPolling.pull() },
            refreshDirectory = { capturedProfiles.refreshDirectory() },
            onUnauthorized = ::handle401,
        )
    }

    val activeProfiles: SnapshotStateMap<String?, Boolean>
        get() = handlesState.value.activeProfiles

    val directoryRouter: DirectorySessionRouter
        get() = handlesState.value.directoryRouter

    fun entryMatchesCurrent(entry: DirectorySession): Boolean =
        directoryRouter
            .identityIndex()
            .findLocalSession(entry, state.sessions.values) === state.current

    val artifactReconciler: SessionArtifactReconciler
        get() = handlesState.value.artifactReconciler

    val observationCoordinator: SessionObservationCoordinator
        get() = handlesState.value.observationCoordinator

    val historyLoader: SessionHistoryLoader
        get() = handlesState.value.historyLoader

    val directoryPolling: DirectoryPolling
        get() = directoryPollingState.value

    val referenceAccess: ReferenceAccess
        get() = handlesState.value.referenceAccess

    val foregroundReplies: ForegroundVoiceReplies
        get() = handlesState.value.foregroundReplies

    val transcripts: SessionTranscriptCache
        get() = historyLoader.transcripts

    var visibleSessions: List<DirectorySession>
        get() = visibleWindow.items
        set(value) {
            visibleWindow.items = value
        }

    fun updateVisibleSessions(
        entries: List<DirectorySession>,
        expectedTranscripts: SessionTranscriptCache = transcripts,
    ): Boolean = visibleWindow.updateIfCurrent(expectedTranscripts, entries)

    private fun currentArchivedEntries(): Collection<DirectorySession> = archivedEntriesOf(depsState.value.sprint)

    private fun crossesForkBoundary(s: SessionState): Boolean = s.crossesForkBoundary(state, ::currentArchivedEntries)

    private fun canDisplayProfile(name: String?): Boolean {
        val profiles = depsState.value.profiles
        return canDisplayBotProfile(name, profiles.directory, profiles.directoryVerified, profiles.directoryDenied)
    }

    private fun canListSessions(name: String?): Boolean =
        canDisplayProfile(name) && !depsState.value.sprint.isDirectoryDenied(name)

    private fun canChat(profile: String?): Boolean = depsState.value.profiles.canStartChat(profile)

    fun isSessionDenied(s: SessionState): Boolean {
        val deps = depsState.value
        return isRootSessionDenied(
            session = s,
            awaitingDirectoryCheck = deps.profiles.awaitingDirectoryCheck,
            awaitingRecovery = eviction.currentStores.personalAccess::awaitingRecovery,
            isPhysicalHidden = deps.taskAccess::sessionHidden,
        )
    }

    fun markDirectoryDenied(profile: String) {
        val deps = depsState.value
        val stores = eviction.currentStores
        markDirectoryDeniedCore(
            profile = profile,
            setDirectoryDenied = deps.sprint::setDirectoryDenied,
            resetActivity = observationCoordinator::resetActivity,
            forgetArchives = stores.archives::forget,
            invalidateDeniedNotifications = stores.resultInbox::invalidateDeniedNotifications,
            removeArchivedEntries = deps.sprint.archivedEntries::remove,
        )
    }

    private fun handle401(genAtRequest: Int) {
        onUnauthorizedState.value(genAtRequest)
    }

    fun refreshCapabilities(
        targetProfile: String?,
        includeDetails: Boolean,
        manual: Boolean = false,
        skillsChanged: Boolean = false,
        includeMemory: Boolean = true,
    ) {
        val deps = depsState.value
        val profiles = deps.profiles
        val sprint = deps.sprint
        val profile = targetProfile ?: profiles.directory?.defaultProfile ?: return
        val auth = state.authGeneration
        val gatewayAuth = api.nativeGateway.authenticationGeneration
        val grant = profiles.avatarGrant(profile) ?: return
        val env = environmentState.value

        fun allowed() =
            state.logged &&
                state.authGeneration == auth &&
                !profiles.loginExpired &&
                api.nativeGateway.authenticationGeneration == gatewayAuth &&
                profiles.directoryVerified &&
                canDisplayProfile(profile) &&
                profiles.avatarGrant(profile) == grant
        if (!allowed()) return

        val connection = api.nativeGateway.activeChatConnections.value[profile]
        val changed =
            !skillsChanged &&
                deps.capabilityReads.changedRoute(
                    profile,
                    RuntimeRoute(grant, env.networkRevision, connection ?: 0L),
                )
        if (changed) sprint.invalidateModelSource(profile)
        if (changed || manual) eviction.currentStores.archives.reconnected(profile)
        if (changed && api.phone == null) {
            env.servers
                .firstOrNull { it.origin == api.origin }
                ?.let { deps.wave2.reconnectServer(it, auth) }
        }

        fun failure(
            part: CapabilityPart,
            previous: ProfileCapabilitySnapshot,
            error: Exception,
        ): ProfileCapabilitySnapshot {
            if ((error as? ApiException)?.httpCode == 401 || profiles.loginExpired) handle401(auth)
            val transient =
                retryableNativeFailure(error) ||
                    error is IOException ||
                    error is ApiException &&
                    (error.httpCode in 500..599 || error.httpCode in setOf(408, 429))
            val keep = transient && !error.isBotPermissionDenied()
            val message =
                when {
                    error.isBotPermissionDenied() -> "没有查看权限"
                    error is ApiException && error.httpCode in setOf(404, 405) -> "此服务器暂不支持"
                    error is NativeGatewayRpcException && error.code == -32601 -> "此服务器暂不支持"
                    else -> "暂时无法查看"
                }
            return when (part) {
                CapabilityPart.Runtime ->
                    previous.copy(
                        runtimeSummary = previous.runtimeSummary.takeIf { keep },
                        runtimeLoading = false,
                        runtimeError = message,
                        runtimeIssue = error.controlIssue(),
                    )
                CapabilityPart.Skills ->
                    previous.copy(
                        skills = previous.skills.takeIf { keep },
                        skillsLoading = false,
                        skillsError = message.takeUnless { keep && previous.skills != null },
                    )
                CapabilityPart.Mcp ->
                    previous.copy(
                        mcpServers = previous.mcpServers.takeIf { keep },
                        mcpLoading = false,
                        mcpError = message.takeUnless { keep && previous.mcpServers != null },
                    )
                CapabilityPart.Memory ->
                    previous.copy(
                        memorySummary = previous.memorySummary.takeIf { keep },
                        memoryLoading = false,
                        memoryError = message.takeUnless { keep && previous.memorySummary != null },
                    )
            }
        }

        if (!skillsChanged) {
            deps.capabilityReads.read(
                profile,
                CapabilityPart.Runtime,
                manual || changed,
                replaced = changed,
                allowed = { allowed() && api.nativeGateway.activeChatConnections.value[profile] == connection },
                start = { it.copy(runtimeLoading = true, runtimeError = null, runtimeIssue = ControlIssue.Checking) },
                request = { current ->
                    api.nativeGateway.forSession(profile).describeRuntime(gatewayAuth) { contract ->
                        if (current()) {
                            deps.chatContracts[profile] = contract
                            if (contract != NativeChatContract.SessionAuthority) {
                                sprint.clearPrivateAuthorityCachesForProfile(profile)
                            }
                        }
                    }
                },
                accept = { prev, summary ->
                    prev.copy(
                        runtimeSummary = summary.takeIf { it.hasContent },
                        runtimeLoading = false,
                        runtimeError = null,
                        runtimeIssue = null,
                    )
                },
                fail = { prev, error -> failure(CapabilityPart.Runtime, prev, error) },
            )
        }
        if (!includeDetails) return
        deps.capabilityReads.read(
            profile,
            CapabilityPart.Skills,
            manual,
            replaced = skillsChanged,
            allowed = ::allowed,
            start = { it.copy(skillsLoading = true, skillsError = null) },
            request = { api.capabilities.skills(profile) },
            accept = { prev, items -> prev.copy(skills = items, skillsLoading = false, skillsError = null) },
            fail = { prev, error -> failure(CapabilityPart.Skills, prev, error) },
        )
        if (skillsChanged) return
        if (api.phone == null || profile != "default") {
            deps.capabilityReads.read(
                profile,
                CapabilityPart.Mcp,
                manual,
                allowed = ::allowed,
                start = { it.copy(mcpLoading = true, mcpError = null) },
                request = {
                    val existing =
                        if (manual || profiles.errors[profile] != null) {
                            null
                        } else {
                            profiles.details[profile]?.readMcpServers()
                        }
                    existing ?: profiles.reload(profile).readMcpServers()
                },
                accept = { prev, items ->
                    prev.copy(
                        mcpServers = items,
                        mcpLoading = false,
                        mcpError = if (items == null) "此服务器暂不支持" else null,
                    )
                },
                fail = { prev, error -> failure(CapabilityPart.Mcp, prev, error) },
            )
        }
        if (!includeMemory) return
        deps.capabilityReads.read(
            profile,
            CapabilityPart.Memory,
            manual,
            allowed = ::allowed,
            start = { it.copy(memoryLoading = true, memoryError = null) },
            request = { api.capabilities.memorySummary(profile) },
            accept = { prev, summary ->
                prev.copy(memorySummary = summary, memoryLoading = false, memoryError = null)
            },
            fail = { prev, error -> failure(CapabilityPart.Memory, prev, error) },
        )
    }

    fun observedActivity(profile: String?): SessionObservationCoordinator.ObservationActivity? {
        val profiles = depsState.value.profiles
        if (profile == null || !state.logged || !profiles.directoryVerified || !canListSessions(profile)) return null
        val grant = profiles.avatarGrant(profile) ?: return null
        return observationCoordinator.activity(profile, grant, api.nativeGateway.authenticationGeneration)
    }

    fun canObserve(session: SessionState): Boolean =
        state.logged &&
            state.sessions[session.key] === session &&
            canDisplayProfile(session.botProfile) &&
            !isSessionDenied(session)

    fun reconcileObservedActivity(
        observed: SessionObservationCoordinator.ObservationActivity,
        fullDirectory: SessionObservationCoordinator.DirectoryCheck? = null,
    ) {
        val cleared = observed.reconcileActivitySnapshot(directoryRouter::identityIndex, ::canObserve, fullDirectory)
        if (cleared.isNotEmpty()) depsState.value.persistence.persist()
        for (session in cleared) historyLoader.requestSessionHistory(session)
    }

    fun confirmSessionAvailable(sid: String) = eviction.onSessionAvailable(sid)

    fun evictDeletedSessions(
        profile: String,
        deletedIds: Set<String>,
        onNewChat: () -> Unit,
    ) {
        val deps = depsState.value
        val stores = eviction.currentStores
        evictDeletedRootSessions(
            profile = profile,
            deletedIds = deletedIds,
            accountKey = eviction.accountKey,
            serverOrigin = api.origin.toString(),
            state = state,
            localSearch = deps.localSearch,
            historyLoader = historyLoader,
            sprint = deps.sprint,
            organization = stores.organization,
            resultInbox = stores.resultInbox,
            archives = stores.archives,
            readingPositions = stores.readingPositions,
            wave2 = deps.wave2,
            artifactTracker = stores.artifactTracker,
            directoryPolling = directoryPolling,
            persistence = deps.persistence,
            currentForkChildKeys = { forkChildKeysFor(state, depsState.value.sprint) },
            currentForkParentMap = { forkParentMapFor(state, depsState.value.sprint) },
            currentArchivedEntries = ::currentArchivedEntries,
            clearSearchMatchesForKeys = eviction::clearSearchMatches,
            onNewChat = onNewChat,
        )
    }

    fun evictUnavailablePhysicalSession(sid: String) {
        val deps = depsState.value
        val forkChildKeys = forkChildKeysFor(state, deps.sprint)
        val forkParents = forkParentMapFor(state, deps.sprint)
        val unavailableKeys =
            collectUnavailableSessionKeys(
                state.sessions.values,
                state.directory,
                sid,
                forkChildKeys,
                archivedEntriesOf(deps.sprint),
                forkParents,
            )
        historyLoader.invalidateSessionReads(unavailableKeys)
        if (unavailableKeys.isNotEmpty()) {
            deps.localSearch.updateIndex(state.appScope) {
                for (key in unavailableKeys) {
                    forget(key)
                }
            }
            for (key in unavailableKeys) {
                eviction.evictUnavailableSessionArtifacts(key)
            }
        }
    }

    suspend fun refreshSessionDirectory(request: DirectoryRead): Boolean =
        performSessionDirectoryRefresh(
            request = request,
            state = state,
            api = api,
            deps = depsState.value,
            stores = eviction.currentStores,
            environmentState = environmentState,
            observationCoordinator = observationCoordinator,
            directoryRouter = directoryRouter,
            observedActivity = ::observedActivity,
            reconcileObservedActivity = ::reconcileObservedActivity,
            canDisplayProfile = ::canDisplayProfile,
            markDirectoryDenied = ::markDirectoryDenied,
            evictUnavailablePhysicalSession = ::evictUnavailablePhysicalSession,
            onUnauthorized = ::handle401,
        )

    /** 服务器标题：拿到非空且不同才替换（§用户需求 2） */
    fun fetchTitle(s: SessionState) {
        val deps = depsState.value
        val profile = s.botProfile ?: return
        val sid = s.historySessionId ?: return
        val retained = api.captureTitleAccess(profile, deps.profiles)
        val titleRevision = s.confirmedTitleRevision
        val access = s.accessRevision
        val login = state.authGeneration
        scope.launch {
            if (!retained() || !canDisplayProfile(profile)) return@launch
            val fetched = withContext(Dispatchers.IO) { api.getSessionTitle(sid, profile) }
            if (shouldAcceptFetchedTitle(
                    logged = state.logged,
                    authGeneration = state.authGeneration,
                    expectedAuthGeneration = login,
                    retained = retained(),
                    canDisplayProfile = canDisplayProfile(profile),
                    sameSessionInstance = state.sessions[s.key] === s,
                    sameProfile = s.botProfile == profile,
                    sameAccessRevision = s.accessRevision == access,
                    sameTitleRevision = s.confirmedTitleRevision == titleRevision,
                    sameHistorySessionId = s.historySessionId == sid,
                    sessionDenied = isSessionDenied(s),
                    fetchedTitle = fetched,
                    currentTitle = s.title,
                )
            ) {
                val title = fetched ?: return@launch
                s.title = title
                s.searchEntry(state.directory)?.copy(title = title)?.let { entry ->
                    depsState.value.localSearch.updateIndex(state.appScope) { recordDirectory(listOf(entry)) }
                }
                depsState.value.persistence.persist()
            }
        }
    }

    fun captureSubagents(
        s: SessionState,
        turn: LiveTurn,
        completion: NativeCompletion? = null,
    ): NativeSubagentCursor? {
        val native = turn.native ?: return null
        val admission = native.admissionId.takeIf { it.isNotBlank() } ?: return null
        if (native.epoch.isBlank()) return null
        completion?.let { turn.seedDispatchedSubagents(it.delegated, completedReply = it.status == "completed") }
        val previous = s.retainedSubagents.find { it.admissionId == admission }
        val cursor =
            if (completion == null) {
                NativeSubagentCursor(native.epoch, native.sequence)
            } else {
                // Parent replay may have jumped to the attach watermark. Resume tracking from the last
                // child observation, so a still-replayable child completion can be recovered independently.
                previous?.cursor ?: s.nativePending?.takeIf { it.epoch.isNotBlank() }?.let {
                    NativeSubagentCursor(it.epoch, it.firstSequence)
                } ?: NativeSubagentCursor(native.epoch, native.sequence)
            }
        if (completion == null &&
            previous != null &&
            previous.cursor.epoch == cursor.epoch &&
            previous.cursor.sequence > cursor.sequence
        ) {
            return null
        }
        val cards =
            mergeSubagentCards(
                previous?.cards.orEmpty(),
                turn.parts.filterIsInstance<Part.Subagent>().filter { it.hasTrackingIdentity() },
            )
        if (cards.isEmpty()) return null
        val record =
            RetainedSubagentTurn(
                admission,
                native.generation ?: previous?.executionGeneration,
                previous?.startedAt ?: turn.startedAt,
                cursor,
                cards,
                parentFinished = completion != null,
                assistantRowId = completion?.assistantRowId,
                userRowId = completion?.userRowId,
            )
        s.retainedSubagents =
            if (previous == null) {
                s.retainedSubagents + record
            } else {
                s.retainedSubagents.map { if (it.admissionId == admission) record else it }
            }
        if (completion == null && needsSubagentSave(previous?.cards.orEmpty(), cards)) {
            depsState.value.persistence.persist(sync = true)
        }
        if (completion != null) turn.parts = overlaySubagentParts(turn.parts, cards)
        return cursor.takeIf { record.parentFinished && record.hasActiveCards() }
    }

    fun showSubagentUpdates(
        s: SessionState,
        records: List<RetainedSubagentTurn>,
    ) {
        s.retainedSubagents = records
        val live = s.live?.takeIf { it.finished } ?: return
        val record = records.find { it.admissionId == live.native?.admissionId } ?: return
        live.parts = overlaySubagentParts(live.parts, record.cards)
    }

    fun watchSubagents(
        s: SessionState,
        restart: Boolean = false,
    ) {
        val taskAccess = depsState.value.taskAccess
        if (s.placeholderSid || s.forkQuarantined || crossesForkBoundary(s)) return
        val sessionId = s.sessionId ?: return
        val target = s.botProfile ?: return
        if (!state.logged || !canChat(target) || isSessionDenied(s) || s.retainedSubagents.watchTargets().isEmpty()) {
            return
        }
        if (!restart && s.subagentWatchJob?.isActive == true) return
        val cursor =
            s.subagentCursor ?: s.retainedSubagents.first { it.parentFinished && it.hasActiveCards() }.cursor
        val auth = state.authGeneration
        val parent = taskAccess.locate(s) ?: return
        s.subagentWatchJob?.cancel()
        s.subagentWatchStatus = NativeSubagentWatchStatus.Connecting
        s.confirmedSubagentTargets = null
        val watch =
            state.appScope.launch(start = CoroutineStart.LAZY) {
                val job = coroutineContext[Job]

                fun ownsSession() =
                    s.subagentWatchJob === job &&
                        state.sessions[s.key] === s &&
                        s.sessionId == sessionId &&
                        s.botProfile == target &&
                        depsState.value.taskAccess.resolve(parent) === s &&
                        state.authGeneration == auth &&
                        !s.previewUnavailable &&
                        canDisplayProfile(s.botProfile) &&
                        !depsState.value.taskAccess.sessionHidden(s.botProfile, sessionId)
                try {
                    api.nativeGateway.withProfile(target).followSubagents(
                        sessionId,
                        cursor,
                        tracked = { if (ownsSession()) s.retainedSubagents.watchTargets() else emptySet() },
                        mayRead = { method ->
                            ownsSession() && depsState.value.taskAccess.canReachTarget(parent, method)
                        },
                        onEvent = { event ->
                            if (ownsSession() && event.sessionId == sessionId) {
                                val previous = s.retainedSubagents
                                val updated = previous.updateChildEvent(event)
                                if (updated != previous) {
                                    s.confirmedSubagentTargets =
                                        s.confirmedSubagentTargets.orEmpty() + event.payload.nativeSubagentTarget()
                                    showSubagentUpdates(s, updated)
                                    val savedChanged =
                                        needsSubagentSave(
                                            previous.flatMap { it.cards },
                                            updated.flatMap { it.cards },
                                        )
                                    if (savedChanged) {
                                        s.subagentCursor = NativeSubagentCursor(event.epoch, event.seq)
                                        depsState.value.persistence.persist(sync = true)
                                    }
                                }
                            }
                        },
                        onCursor = { if (ownsSession()) s.subagentCursor = it },
                        onStatus = { status ->
                            if (ownsSession()) {
                                s.subagentWatchStatus = status
                                if (status == NativeSubagentWatchStatus.Unauthorized) handle401(auth)
                            }
                        },
                        onSnapshot = { snapshot ->
                            if (ownsSession() && snapshot.sessionId == sessionId) {
                                s.confirmedSubagentTargets =
                                    snapshot.subagents.map { it.nativeSubagentTarget() }.toSet()
                                val updated =
                                    s.retainedSubagents.updateChildRoster(
                                        rows = snapshot.subagents,
                                        outcomes = snapshot.outcomes,
                                        delegations = snapshot.delegations,
                                    )
                                if (updated != s.retainedSubagents) {
                                    showSubagentUpdates(s, updated)
                                    depsState.value.persistence.persist()
                                }
                            }
                        },
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    if (ownsSession()) s.subagentWatchStatus = NativeSubagentWatchStatus.AwaitingConfirmation
                } finally {
                    if (s.subagentWatchJob === job) s.subagentWatchJob = null
                }
            }
        s.subagentWatchJob = watch
        watch.start()
    }
}
