package app.hermes.android

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/** Snapshot of dynamic Root-level values consumed by directory polling, capability refresh, and observation. */
internal data class RootDirectoryEnvironment(
    val servers: List<DashboardServer>,
    val networkRevision: Int,
    val includeExternalChannels: Boolean,
    val verifiedRoutes: List<String>,
    val forkLinks: List<SessionForkLink>,
)

/** Session-scoped stores cleared or reconciled when a physical session becomes unavailable or denied. */
internal data class RootSessionEvictionStores(
    val archives: ArchiveChanges,
    val personalAccess: PersonalSessionAccess,
    val organization: SessionOrganization,
    val templates: TaskTemplateStore,
    val workgroupStore: WorkgroupDraftStore,
    val workspaces: WorkspaceReadStores,
    val resultInbox: ResultInboxStore,
    val readingPositions: ChatReadingPositionStore,
    val artifactTracker: ArtifactDiscoveryTracker,
)

/**
 * Holds session-directory filter state scoped to a single auth generation so directory
 * observation can read [includeExternalChannels] without creating a composition cycle.
 */
@Stable
internal class SessionDirectoryFilterState(
    val authGeneration: Int = 0,
) {
    var selectedBotFilter by mutableStateOf<String?>(null)
        private set
    var includeExternalChannels by mutableStateOf(false)
        private set

    fun selectBotFilter(profile: String?) {
        selectedBotFilter = profile
    }

    fun clearBotFilter() {
        selectedBotFilter = null
    }

    fun updateIncludeExternalChannels(enabled: Boolean) {
        includeExternalChannels = enabled
    }

    fun retainAllowed(canDisplayProfile: (String) -> Boolean): Boolean {
        val current = selectedBotFilter ?: return false
        if (canDisplayProfile(current)) return false
        selectedBotFilter = null
        return true
    }
}

@Composable
internal fun rememberSessionDirectoryFilterState(authGeneration: Int): SessionDirectoryFilterState =
    remember(authGeneration) { SessionDirectoryFilterState(authGeneration) }

/**
 * Guards manual `/api/profiles` retry calls against overlapping launches and stale completions
 * after the active `BotProfileStore` instance or auth generation changes.
 */
@Stable
internal class ProfilesDirectoryRefreshState {
    private var boundProfiles: Any? = null
    private var boundAuth: Int? = null
    var refreshing by mutableStateOf(false)
        private set

    fun bind(
        profiles: Any?,
        authGeneration: Int? = boundAuth,
    ): Boolean {
        if (boundProfiles === profiles && boundAuth == authGeneration) return false
        boundProfiles = profiles
        boundAuth = authGeneration
        refreshing = false
        return true
    }

    fun launchIfIdle(
        scope: CoroutineScope,
        capturedProfiles: Any?,
        capturedAuth: Int,
        isLogged: () -> Boolean,
        currentAuth: () -> Int,
        currentProfiles: () -> Any?,
        isAllowed: () -> Boolean,
        isAlreadyVerified: () -> Boolean,
        isVerifiedAfter: () -> Boolean = isAlreadyVerified,
        onPullDirectory: () -> Unit,
        refreshDirectory: suspend () -> Unit,
        onUnauthorized: (Int) -> Unit,
    ): Boolean {
        bind(capturedProfiles, capturedAuth)
        if (!isLogged() || currentAuth() != capturedAuth || refreshing || !isAllowed()) {
            return false
        }
        if (isAlreadyVerified()) {
            onPullDirectory()
            return true
        }
        refreshing = true
        scope.launch {
            try {
                refreshDirectory()
                if (isLogged() &&
                    currentAuth() == capturedAuth &&
                    currentProfiles() === capturedProfiles &&
                    isVerifiedAfter()
                ) {
                    onPullDirectory()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is ApiException &&
                    failure.httpCode == 401 &&
                    currentAuth() == capturedAuth &&
                    currentProfiles() === capturedProfiles
                ) {
                    onUnauthorized(capturedAuth)
                }
            } finally {
                if (currentProfiles() === capturedProfiles && currentAuth() == capturedAuth) {
                    refreshing = false
                }
            }
        }
        return true
    }
}

/**
 * Holds the currently visible directory session rows scoped to a single [SessionTranscriptCache]
 * instance so replacing `transcripts` clears stale rows and rejects writes from prior epochs.
 */
@Stable
internal class VisibleSessionWindow(
    initialTranscripts: Any? = null,
) {
    private var boundTranscripts: Any? = initialTranscripts
    private val itemsState = mutableStateOf<List<DirectorySession>>(emptyList())

    var items: List<DirectorySession>
        get() = itemsState.value
        set(value) {
            itemsState.value = value
        }

    fun bind(transcripts: Any?): Boolean {
        if (boundTranscripts === transcripts) return false
        boundTranscripts = transcripts
        itemsState.value = emptyList()
        return true
    }

    fun updateIfCurrent(
        transcripts: Any?,
        entries: List<DirectorySession>,
    ): Boolean {
        if (boundTranscripts !== transcripts) return false
        itemsState.value = entries
        return true
    }
}

/**
 * Shared teammate-target navigation helper (Astra #1806 part 2).
 * Reuses [canChangeTab] and original-auth-generation [openBotDraft], updating bot preference
 * through [onOpened] only after [openBotDraft] succeeds under the same auth generation.
 *
 * When wired to [SessionNavigationCoordinator.openBotDraft], leave [onOpened] as a no-op because
 * that coordinator already calls `selectBotProfile` only after all guards and draft creation pass.
 */
internal fun openTeammateTarget(
    wait: TeammateDeliveryWait,
    expectedAuth: Int,
    currentAuth: () -> Int,
    isLogged: () -> Boolean,
    canChangeTab: () -> Boolean,
    canDisplayProfile: (String) -> Boolean,
    openBotDraft: (target: String, expectedAuth: Int) -> Boolean,
    onOpened: (String) -> Unit = {},
): Boolean {
    val target = wait.targetProfile
    if (!wait.canNavigateToTarget || target.isBlank()) return false
    if (!isLogged() || currentAuth() != expectedAuth) return false
    if (!canChangeTab() || !canDisplayProfile(target)) return false
    val opened = openBotDraft(target, expectedAuth)
    if (!opened) return false
    if (!isLogged() || currentAuth() != expectedAuth) return false
    onOpened(target)
    return true
}

/** Resolves per-owner physical IDs to purge without crossing fork boundaries. */
internal fun resolveEvictionOwnerIds(
    sid: String,
    owner: String,
    matchedSessions: List<SessionState>,
    forkChildKeys: Set<String>,
    combinedEntries: Collection<DirectorySession>,
    forkParents: Map<String, Set<String>>,
    sessionAliases: (owner: String, rawId: String) -> Set<String>,
): Set<String> =
    buildSet {
        add(sid.rawSessionId())
        addAll(sessionAliases(owner, sid.rawSessionId()))
        matchedSessions
            .filter { it.botProfile == owner }
            .forEach { row ->
                if (!row.crossesForkBoundary(forkChildKeys, combinedEntries, forkParents)) {
                    row.sessionId?.let { add(it.rawSessionId()) }
                    row.storedSessionId?.let { add(it.rawSessionId()) }
                    row.confirmedRealSid?.let { add(it.rawSessionId()) }
                }
            }
    }

/** Single shared denial predicate used across directory observation, routing, and recheck UI. */
internal fun isRootSessionDenied(
    session: SessionState,
    awaitingDirectoryCheck: Boolean,
    awaitingRecovery: (SessionState) -> Boolean,
    isPhysicalHidden: (profile: String?, sessionId: String?) -> Boolean,
): Boolean =
    session.previewUnavailable ||
        awaitingDirectoryCheck ||
        awaitingRecovery(session) ||
        isPhysicalHidden(session.botProfile, session.sessionId) ||
        isPhysicalHidden(session.botProfile, session.storedSessionId) ||
        isPhysicalHidden(session.botProfile, session.confirmedRealSid)

/** Canonical directory-level 403/denied handling shared by automatic polling and manual recheck. */
internal fun markDirectoryDeniedCore(
    profile: String,
    setDirectoryDenied: (String, Boolean) -> Unit,
    resetActivity: (String) -> Unit,
    forgetArchives: (String) -> Unit,
    invalidateDeniedNotifications: () -> Unit,
    removeArchivedEntries: (String) -> Unit,
) {
    setDirectoryDenied(profile, true)
    resetActivity(profile)
    forgetArchives(profile)
    invalidateDeniedNotifications()
    removeArchivedEntries(profile)
}

/**
 * Commits fetched directory pages while skipping any profile whose revocation token changed after
 * the read began. Skipped stale profiles leave denial state, archives, and rows untouched and
 * keep `complete == false` so `checkedThrough` is not bumped.
 */
internal fun commitDirectoryRefreshResults(
    state: ChatState,
    rosterProfiles: List<String>,
    pages: Map<String, DirectoryResponse>,
    byProfile: Map<String?, List<DirectorySession>>,
    fullReads: MutableMap<String, SessionObservationCoordinator.DirectoryCheck>,
    deleted: Map<String, Set<String>>,
    archivedEntries: MutableMap<String, List<DirectorySession>>,
    requestedAt: Long,
    isFreshProfile: (String) -> Boolean,
    isPageCurrent: (String) -> Boolean,
    canDisplayProfile: (String) -> Boolean,
    isDirectoryDenied: (String) -> Boolean,
    setDirectoryDenied: (String, Boolean) -> Unit,
    markDirectoryDenied: (String) -> Unit,
    reconcileArchives: (profile: String, entries: List<DirectorySession>) -> Unit,
    evictUnavailable: (String) -> Unit,
    syncDirectoryWritePolicies: (List<DirectorySession>) -> Unit,
    reconcileObserved: (Map<String, SessionObservationCoordinator.DirectoryCheck>) -> Unit,
    recordDirectory: (snapshot: List<DirectorySession>, complete: Boolean) -> Unit,
): Boolean {
    val directory = state.directory
    val rows = mutableListOf<DirectorySession>()
    val failures = directory.failedProfiles.intersect(rosterProfiles.toSet()).toMutableSet()
    val staleProfiles = mutableSetOf<String>()
    var applied = false
    for (profile in rosterProfiles) {
        if (!isFreshProfile(profile)) {
            staleProfiles += profile
            fullReads.remove(profile)
            if (canDisplayProfile(profile) && !isDirectoryDenied(profile)) {
                rows += directory.sessions().filter { it.sessionId.sessionProfile() == profile }
            }
            continue
        }
        val page = pages[profile]?.takeIf { isPageCurrent(profile) }
        val error = page?.error()
        val absent =
            page?.missingStore == true &&
                (!byProfile[profile].isNullOrEmpty() || isDirectoryDenied(profile))
        if (page == null || error != null || absent) {
            fullReads.remove(profile)
            if (error != null || absent) failures += profile
            if (error is ApiException && error.httpCode == 403) {
                markDirectoryDenied(profile)
                applied = true
            } else {
                rows += directory.sessions().filter { it.sessionId.sessionProfile() == profile }
            }
            continue
        }
        applied = true
        failures -= profile
        setDirectoryDenied(profile, false)
        val (archived, active) = page.page.getOrThrow().partition { it.archived }
        reconcileArchives(profile, page.page.getOrThrow())
        archivedEntries[profile] = archived
        rows += active
        deleted[profile]?.forEach(evictUnavailable)
    }
    val complete = failures.isEmpty() && staleProfiles.isEmpty()
    if (!applied && staleProfiles.isNotEmpty()) return false
    if (!applied && complete) return true
    val entries = rows.sortedByDescending { it.lastActiveAt }
    val problem = if (!complete && entries.isEmpty()) "暂时无法读取历史会话" else null
    state.directory =
        directory.copy(
            stored = entries,
            error = problem,
            failedProfiles = failures,
            checkedThrough = if (complete) requestedAt else directory.checkedThrough,
        )
    val snapshot = entries + rosterProfiles.flatMap { archivedEntries[it].orEmpty() }
    syncDirectoryWritePolicies(snapshot)
    reconcileObserved(fullReads)
    if (applied) {
        recordDirectory(snapshot, complete)
    }
    return complete
}

/** Validates whether a fetched server title may still replace the current session title. */
internal fun shouldAcceptFetchedTitle(
    logged: Boolean,
    authGeneration: Int,
    expectedAuthGeneration: Int,
    retained: Boolean,
    canDisplayProfile: Boolean,
    sameSessionInstance: Boolean,
    sameProfile: Boolean,
    sameAccessRevision: Boolean,
    sameTitleRevision: Boolean,
    sameHistorySessionId: Boolean,
    sessionDenied: Boolean,
    fetchedTitle: String?,
    currentTitle: String?,
): Boolean =
    logged &&
        authGeneration == expectedAuthGeneration &&
        retained &&
        canDisplayProfile &&
        sameSessionInstance &&
        sameProfile &&
        sameAccessRevision &&
        sameTitleRevision &&
        sameHistorySessionId &&
        !sessionDenied &&
        !fetchedTitle.isNullOrBlank() &&
        fetchedTitle != currentTitle

private fun archivedEntriesOf(sprint: SprintWorkspaceController): Collection<DirectorySession> = sprint.archivedEntries.values.flatten()

private fun forkChildKeysFor(
    state: ChatState,
    sprint: SprintWorkspaceController,
    links: Collection<SessionForkLink> = state.knownForkLinks,
): Set<String> =
    sessionForkChildKeys(
        state.directory.sessions().asSequence() + archivedEntriesOf(sprint).asSequence(),
        links,
    )

private fun forkParentMapFor(
    state: ChatState,
    sprint: SprintWorkspaceController,
    links: Collection<SessionForkLink> = state.knownForkLinks,
): Map<String, Set<String>> =
    sessionForkParentMap(
        state.directory.sessions().asSequence() + archivedEntriesOf(sprint).asSequence(),
        links,
    )

private fun sessionAliasesFor(
    state: ChatState,
    sprint: SprintWorkspaceController,
    profile: String,
    id: String?,
): Set<String> {
    val index = SessionIdentityIndex.from(state.directory, archivedEntriesOf(sprint), state.knownForkLinks)
    val entry = index.findDirectoryEntry(profile, id) ?: return emptySet()
    if (index.isFork(entry)) {
        return listOf(entry.sessionId, entry.storedSessionId)
            .filter(String::isNotBlank)
            .mapTo(mutableSetOf()) { it.rawSessionId() }
    }
    return (entry.aliases - index.forkChildKeys)
        .filter(String::isNotBlank)
        .mapTo(mutableSetOf()) { it.rawSessionId() }
}

/**
 * Owns session artifact eviction, availability confirmation, explicit recheck resolution, and
 * fork-safe eviction ID computation. Remembered strictly on `(state, api, accountKey, authGeneration)`
 * so store or callback updates never rebuild it.
 */
@Stable
internal class SessionEvictionCoordinator(
    private val state: ChatState,
    private val api: Api,
    private val accountKey: String,
    private val profilesState: State<BotProfileStore>,
    private val sprintState: State<SprintWorkspaceController>,
    private val wave2State: State<Wave2WorkspaceController>,
    private val persistenceState: State<WorkspacePersistenceCoordinator>,
    private val storesState: State<RootSessionEvictionStores>,
    private val onClearSearchMatchesState: State<(Set<String>, Set<String>) -> Unit>,
) {
    internal val currentStores: RootSessionEvictionStores
        get() = storesState.value

    internal fun clearSearchMatches(
        qualifiedKeys: Set<String>,
        localSessionKeys: Set<String> = emptySet(),
    ) {
        onClearSearchMatchesState.value(qualifiedKeys, localSessionKeys)
    }

    fun resolveOwnerIds(
        sid: String,
        owner: String,
        matchedSessions: List<SessionState>,
        forkChildKeys: Set<String>,
        combinedEntries: Collection<DirectorySession>,
        forkParents: Map<String, Set<String>>,
    ): Set<String> {
        val sprint = sprintState.value
        return resolveEvictionOwnerIds(
            sid = sid,
            owner = owner,
            matchedSessions = matchedSessions,
            forkChildKeys = forkChildKeys,
            combinedEntries = combinedEntries,
            forkParents = forkParents,
            sessionAliases = { profile, rawId -> sessionAliasesFor(state, sprint, profile, rawId) },
        )
    }

    fun onSessionAvailable(sid: String) {
        val stores = storesState.value
        if (stores.personalAccess.recovering && sid in stores.personalAccess.pending) return
        stores.personalAccess.resolved(sid)
        ListeningQueue.confirmSession(accountKey, sid)
        stores.workgroupStore.confirmReviewSession(sid)
        sprintState.value.confirmPhysicalSessionAvailable(sid)
    }

    fun onSessionRechecked(sid: String) {
        // Explicit recheck verifies each physical ID by direct GET, including prior 403s.
        if (state.logged && state.queueRestoreReady && profilesState.value.directoryVerified) {
            storesState.value.personalAccess.verifiedPhysical(sid, state.sessions.values)
        }
        onSessionAvailable(sid)
    }

    fun evictUnavailableSessionArtifacts(sid: String) {
        val sprint = sprintState.value
        val stores = storesState.value
        val wave2 = wave2State.value
        val archived = archivedEntriesOf(sprint)
        val combinedEntries = state.directory.sessions() + archived
        val forkChildKeys = forkChildKeysFor(state, sprint)
        val forkParents = forkParentMapFor(state, sprint)
        sid.sessionProfile()?.let { stores.archives.forget(it, sid.rawSessionId()) }
        stores.personalAccess.resolved(sid)
        stores.organization.forget(sid, forkChildKeys)
        stores.templates.forget(sid)
        ListeningQueue.forgetSession(accountKey, sid)
        stores.workgroupStore.forgetReviewSession(sid, stores.workspaces)
        stores.resultInbox.forget { it.belongsToSession(sid) }
        purgeUnavailableReadingPositions(
            stores.readingPositions,
            state.sessions.values,
            sid,
            state.directory,
            forkChildKeys,
            archived,
        )
        val matchedSessions = state.sessions.values.filter { it.matchesSessionKey(sid) }
        val owners = listOfNotNull(sid.sessionProfile()) + matchedSessions.mapNotNull { it.botProfile }
        owners.distinct().forEach { owner ->
            val ids =
                resolveOwnerIds(
                    sid = sid,
                    owner = owner,
                    matchedSessions = matchedSessions,
                    forkChildKeys = forkChildKeys,
                    combinedEntries = combinedEntries,
                    forkParents = forkParents,
                )
            wave2.libraryIndex.removeSessions(owner, ids)
            stores.artifactTracker.removeSessions(api.origin.toString(), owner, ids)
        }
        wave2.refreshLibraryArtifacts()
        matchedSessions.forEach { matched ->
            if (matched.crossesForkBoundary(forkChildKeys, combinedEntries, forkParents)) {
                matched.applyQuarantinedWritePolicy()
            }
            matched.clearUnavailableHistory(state.turnExecution)
        }
        val matchedLocalKeys = matchedSessions.map { it.key }
        sprint.markPhysicalSessionDenied(sid)
        sprint.evictParentSession(sid, matchedLocalKeys)
        clearSearchMatches(setOf(sid), matchedLocalKeys.toSet())
        if (matchedSessions.isNotEmpty()) {
            persistenceState.value.persist(sync = true)
        }
    }
}

@Composable
internal fun rememberSessionEvictionCoordinator(
    state: ChatState,
    api: Api,
    profiles: BotProfileStore,
    accountKey: String,
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    persistence: WorkspacePersistenceCoordinator,
    stores: RootSessionEvictionStores,
    onClearSearchMatches: (Set<String>, Set<String>) -> Unit,
): SessionEvictionCoordinator {
    val profilesState = rememberUpdatedState(profiles)
    val sprintState = rememberUpdatedState(sprint)
    val wave2State = rememberUpdatedState(wave2)
    val persistenceState = rememberUpdatedState(persistence)
    val storesState = rememberUpdatedState(stores)
    val onClearSearchMatchesState = rememberUpdatedState(onClearSearchMatches)
    return remember(state, api, accountKey, state.authGeneration) {
        SessionEvictionCoordinator(
            state = state,
            api = api,
            accountKey = accountKey,
            profilesState = profilesState,
            sprintState = sprintState,
            wave2State = wave2State,
            persistenceState = persistenceState,
            storesState = storesState,
            onClearSearchMatchesState = onClearSearchMatchesState,
        )
    }
}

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
    private val handlesRef: AtomicReference<DirectoryObservationHandles>,
    private val directoryPollingRef: AtomicReference<DirectoryPolling>,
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
        get() = handlesRef.get().activeProfiles

    val directoryRouter: DirectorySessionRouter
        get() = handlesRef.get().directoryRouter

    val artifactReconciler: SessionArtifactReconciler
        get() = handlesRef.get().artifactReconciler

    val observationCoordinator: SessionObservationCoordinator
        get() = handlesRef.get().observationCoordinator

    val historyLoader: SessionHistoryLoader
        get() = handlesRef.get().historyLoader

    val directoryPolling: DirectoryPolling
        get() = directoryPollingRef.get()

    val referenceAccess: ReferenceAccess
        get() = handlesRef.get().referenceAccess

    val foregroundReplies: ForegroundVoiceReplies
        get() = handlesRef.get().foregroundReplies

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

    private fun canListSessions(name: String?): Boolean = canDisplayProfile(name) && !depsState.value.sprint.isDirectoryDenied(name)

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

    suspend fun refreshSessionDirectory(request: DirectoryRead): Boolean {
        val deps = depsState.value
        val profiles = deps.profiles
        val sprint = deps.sprint
        val stores = eviction.currentStores
        val auth = state.authGeneration
        val archiveSnapshot = stores.archives.notices
        if (!state.logged) return false
        val roster = profiles.directory?.takeIf { profiles.directoryVerified } ?: return false
        val includeExternal = environmentState.value.includeExternalChannels
        val forkLinks = environmentState.value.forkLinks
        val forkChildKeys = forkChildKeysFor(state, sprint, forkLinks)
        val requestedAt = System.currentTimeMillis()
        state.directory = state.directory.copy(loading = true)
        try {
            val previous = state.directory.sessions() + sprint.archivedEntries.values.flatten()
            val byProfile = previous.groupBy { it.sessionId.sessionProfile() }
            val pages = mutableMapOf<String, DirectoryResponse>()
            val gateway = api.nativeGateway.authenticationGeneration
            val fullReads = mutableMapOf<String, SessionObservationCoordinator.DirectoryCheck>()
            val deleted = mutableMapOf<String, MutableSet<String>>()
            val grants =
                buildMap(roster.profiles.size) {
                    for (profile in roster.profiles) {
                        val grant = profiles.avatarGrant(profile) ?: return false
                        put(profile, grant)
                    }
                }
            val recheckGuards =
                roster.profiles.associateWith { sprint.captureSessionRecheck(it, emptySet()) }

            fun isFreshProfile(profile: String): Boolean = recheckGuards[profile]?.invoke() == true

            fun beginFullRead(profile: String) {
                fullReads[profile] =
                    observationCoordinator
                        .activity(profile, grants.getValue(profile), gateway)
                        .beginDirectoryRead()
            }

            fun validRead() =
                auth == state.authGeneration &&
                    state.logged &&
                    profiles.directoryVerified &&
                    !profiles.directoryDenied &&
                    !profiles.loginExpired &&
                    profiles.directory?.profiles == roster.profiles &&
                    environmentState.value.includeExternalChannels == includeExternal

            fun preview(
                owner: String,
                window: List<DirectorySession>,
            ) {
                if (window.isEmpty() ||
                    !validRead() ||
                    !isFreshProfile(owner) ||
                    !request.current(owner) ||
                    !profiles.directoryVerified ||
                    profiles.avatarGrant(owner) != grants[owner] ||
                    sprint.isDirectoryDenied(owner)
                ) {
                    return
                }
                val current = state.directory
                val (same, others) = current.sessions().partition { it.sessionId.sessionProfile() == owner }
                val previewForkKeys =
                    forkChildKeys +
                        sessionForkChildKeys(
                            (same + sprint.archivedEntries[owner].orEmpty() + window).asSequence(),
                            forkLinks,
                        )
                val merged =
                    mergeHistoryPreview(
                        same + sprint.archivedEntries[owner].orEmpty(),
                        window,
                        previewForkKeys,
                    )
                val (archived, active) = merged.partition { it.archived }
                sprint.archivedEntries[owner] = archived
                state.directory =
                    current.copy(
                        stored = (others + active).sortedWith(mostRecentDirectorySession),
                        error = null,
                    )
                directoryRouter.syncDirectoryWritePolicies(state.directory.sessions())
            }

            if (request.all) roster.profiles.forEach(::beginFullRead)
            val aggregate =
                if (request.all) {
                    api.profileHistory(grants.keys, includeExternal, ::preview, forkChildKeys)
                } else {
                    null
                }
            currentCoroutineContext().ensureActive()
            if (!validRead()) return false
            for (profile in roster.profiles) {
                val change = request.forProfile(profile) ?: continue
                val needsHistory = sprint.isDirectoryDenied(profile) || profile in state.directory.failedProfiles
                val read = if (needsHistory) change.copy(full = true) else change
                if (!request.current(profile)) continue
                if (!isFreshProfile(profile)) {
                    fullReads.remove(profile)
                    continue
                }
                if (profiles.avatarGrant(profile) != grants[profile] ||
                    gateway != api.nativeGateway.authenticationGeneration
                ) {
                    return false
                }
                if (!request.all && read.full) beginFullRead(profile)
                val prior = byProfile[profile].orEmpty()
                val page =
                    aggregate?.get(profile)
                        ?: api.refreshHistoryDirectory(
                            profile,
                            read,
                            prior,
                            includeExternal,
                            { preview(profile, it) },
                            forkChildKeys,
                        )
                currentCoroutineContext().ensureActive()
                if (!validRead() || !profiles.directoryVerified || profiles.avatarGrant(profile) != grants[profile]) {
                    return false
                }
                if (!isFreshProfile(profile)) {
                    fullReads.remove(profile)
                    continue
                }
                if (aggregate == null && page.error() == null) preview(profile, page.page.getOrThrow())
                val error = page.error()
                if (error is ApiException && error.httpCode == 401) throw error
                pages[profile] = page
                if (error != null || page.missingStore) {
                    fullReads.remove(profile)
                    observedActivity(profile)?.invalidateDirectory()
                    continue
                }
                for (id in read.deleted) {
                    val key = profileSessionKey(profile, id)
                    if (prior.none { it.storedSessionId == key } ||
                        page.page.getOrThrow().any { key in it.allKnownKeys() }
                    ) {
                        continue
                    }
                    if (!request.current(profile) || !isFreshProfile(profile)) break
                    val verification = api.getSession(id, profile)
                    val denied = verification.exceptionOrNull()
                    if (denied is ApiException && denied.httpCode == 401) throw denied
                    if (!isFreshProfile(profile)) break
                    if (verification.isSuccess && verification.getOrNull() == null) {
                        deleted.getOrPut(profile) { mutableSetOf() } += key
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (!validRead()) return false
            return commitDirectoryRefreshResults(
                state = state,
                rosterProfiles = roster.profiles,
                pages = pages,
                byProfile = byProfile,
                fullReads = fullReads,
                deleted = deleted,
                archivedEntries = sprint.archivedEntries,
                requestedAt = requestedAt,
                isFreshProfile = ::isFreshProfile,
                isPageCurrent = { profile ->
                    request.current(profile) &&
                        profiles.directoryVerified &&
                        profiles.avatarGrant(profile) == grants[profile]
                },
                canDisplayProfile = ::canDisplayProfile,
                isDirectoryDenied = sprint::isDirectoryDenied,
                setDirectoryDenied = sprint::setDirectoryDenied,
                markDirectoryDenied = ::markDirectoryDenied,
                reconcileArchives = { profile, pageEntries ->
                    request.forProfile(profile)?.let { read ->
                        stores.archives.reconcile(
                            profile,
                            archiveSnapshot,
                            pageEntries.filter {
                                read.full || it.storedSessionId.rawSessionId() in read.changed
                            },
                        )
                    }
                },
                evictUnavailable = ::evictUnavailablePhysicalSession,
                syncDirectoryWritePolicies = directoryRouter::syncDirectoryWritePolicies,
                reconcileObserved = { checks ->
                    if (gateway == api.nativeGateway.authenticationGeneration) {
                        for ((profile, check) in checks) {
                            observedActivity(profile)?.let { reconcileObservedActivity(it, check) }
                        }
                    }
                },
                recordDirectory = { snapshot, complete ->
                    deps.localSearch.updateIndex(state.appScope) {
                        recordDirectory(snapshot, snapshot = complete)
                    }
                },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (auth != state.authGeneration) return false
            if (error is ApiException && error.httpCode == 401) {
                handle401(auth)
            } else if (state.directory.manualRefreshing || !state.directory.hasResult) {
                if (state.directory.sessions().isEmpty()) {
                    state.directory = state.directory.copy(error = "暂时无法读取历史会话")
                }
            }
            return false
        } finally {
            if (auth == state.authGeneration) state.directory = state.directory.copy(loading = false)
        }
    }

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

internal class SessionDirectoryObservationBinding(
    val owner: SessionDirectoryObservationOwner,
    val directoryPolling: DirectoryPolling,
    val handles: DirectoryObservationHandles,
)

@Composable
internal fun rememberSessionDirectoryObservationOwner(
    state: ChatState,
    api: Api,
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
    revokedHistoryRef: Array<SessionHistoryLoader?>,
    environment: RootDirectoryEnvironment,
    onUnauthorized: (Int) -> Unit,
): SessionDirectoryObservationBinding {
    val ctx: Context = LocalContext.current
    val scope = rememberCoroutineScope()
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

    fun canListSessions(name: String?): Boolean = canDisplayProfile(name) && !depsState.value.sprint.isDirectoryDenied(name)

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

    val activeProfiles =
        remember(api, profiles, state.authGeneration, wave2.libraryIndex) {
            mutableStateMapOf<String?, Boolean>()
        }
    val directoryRouter =
        remember(state, sprint, activeProfiles, state.authGeneration) {
            DirectorySessionRouter(
                state = state,
                archivedEntries = { archivedEntriesOf(depsState.value.sprint) },
                forkLinks = { state.knownForkLinks },
                routinesSnapshots = { depsState.value.sprint.routinesSnapshots },
                isProfileActive = { activeProfiles[it] == true },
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
        revokedHistoryRef[0] = historyLoader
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
    val directoryPollingRef =
        remember(state, api, accountKey, state.authGeneration, eviction) {
            AtomicReference(directoryPolling)
        }
    SideEffect { directoryPollingRef.set(directoryPolling) }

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
            activeProfiles,
            directoryRouter,
            artifactReconciler,
            observationCoordinator,
            historyLoader,
            referenceAccess,
            foregroundReplies,
        ) {
            DirectoryObservationHandles(
                activeProfiles = activeProfiles,
                directoryRouter = directoryRouter,
                artifactReconciler = artifactReconciler,
                observationCoordinator = observationCoordinator,
                historyLoader = historyLoader,
                referenceAccess = referenceAccess,
                foregroundReplies = foregroundReplies,
            )
        }
    val handlesRef =
        remember(state, api, accountKey, state.authGeneration, eviction) {
            AtomicReference(handles)
        }
    SideEffect { handlesRef.set(handles) }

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
                handlesRef = handlesRef,
                directoryPollingRef = directoryPollingRef,
                visibleWindow = visibleWindow,
            )
        }
    SideEffect { owner.bindProfiles(profiles) }
    ownerRef[0] = owner
    return SessionDirectoryObservationBinding(
        owner = owner,
        directoryPolling = directoryPolling,
        handles = handles,
    )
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
