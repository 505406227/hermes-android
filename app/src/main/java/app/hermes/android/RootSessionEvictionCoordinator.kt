package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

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

internal fun archivedEntriesOf(sprint: SprintWorkspaceController): Collection<DirectorySession> =
    sprint.archivedEntries.values.flatten()

private fun sessionAliasesFor(
    state: ChatState,
    sprint: SprintWorkspaceController,
    profile: String,
    id: String?,
): Set<String> = sessionAliasesFrom(state.directory, archivedEntriesOf(sprint), state.knownForkLinks, profile, id)

/**
 * Owns session artifact eviction, availability confirmation, explicit recheck resolution, and
 * fork-safe eviction ID computation. Remembered strictly on `(state, api, accountKey, authGeneration)`
 * so store or callback updates never rebuild it.
 */
@Stable
internal class SessionEvictionCoordinator(
    private val state: ChatState,
    private val api: Api,
    internal val accountKey: String,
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
