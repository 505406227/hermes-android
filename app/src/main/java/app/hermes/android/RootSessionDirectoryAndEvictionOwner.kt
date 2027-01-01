package app.hermes.android

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import kotlin.coroutines.coroutineContext

/** Snapshot of dynamic Root-level values consumed by directory polling, capability refresh, and eviction. */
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

/**
 * Owns Root session directory polling, history loading, observation reconciliation, capability
 * reads, physical/artifact eviction, visible-session window state, title fetch, foreground voice
 * replies, and retained subagent tracking.
 */
@Stable
internal class RootSessionDirectoryAndEvictionOwner(
    private val state: ChatState,
    private val api: Api,
    private val profiles: BotProfileStore,
    private val scope: CoroutineScope,
    private val accountKey: String,
    private val sprint: SprintWorkspaceController,
    private val taskAccess: TaskAccess,
    private val wave2: Wave2WorkspaceController,
    private val persistence: WorkspacePersistenceCoordinator,
    private val localSearch: LocalSessionSearch,
    private val capabilityReads: CapabilityReads,
    private val chatContracts: MutableMap<String, NativeChatContract>,
    private val stores: RootSessionEvictionStores,
    private val environmentState: State<RootDirectoryEnvironment>,
    private val onUnauthorizedState: State<(Int) -> Unit>,
    private val onClearSearchMatchesState: State<(Set<String>, Set<String>) -> Unit>,
    private val onSessionAvailableState: State<(String) -> Unit>,
    val activeProfiles: SnapshotStateMap<String?, Boolean>,
    val directoryRouter: DirectorySessionRouter,
    val artifactReconciler: SessionArtifactReconciler,
    val observationCoordinator: SessionObservationCoordinator,
    val historyLoader: SessionHistoryLoader,
    val directoryPolling: DirectoryPolling,
    val referenceAccess: ReferenceAccess,
    val foregroundReplies: ForegroundVoiceReplies,
    private val visibleWindow: VisibleSessionWindow,
) {
    val transcripts: SessionTranscriptCache
        get() = historyLoader.transcripts

    var visibleSessions: List<DirectorySession>
        get() = visibleWindow.items
        set(value) {
            visibleWindow.items = value
        }

    val onSessionAvailable: (String) -> Unit
        get() = onSessionAvailableState.value

    fun updateVisibleSessions(
        entries: List<DirectorySession>,
        expectedTranscripts: SessionTranscriptCache = transcripts,
    ): Boolean = visibleWindow.updateIfCurrent(expectedTranscripts, entries)

    private fun currentArchivedEntries(): Collection<DirectorySession> = sprint.archivedEntries.values.flatten()

    private fun currentForkChildKeys(links: Collection<SessionForkLink> = state.knownForkLinks): Set<String> =
        sessionForkChildKeys(
            state.directory.sessions().asSequence() + currentArchivedEntries().asSequence(),
            links,
        )

    private fun currentForkParentMap(
        links: Collection<SessionForkLink> = state.knownForkLinks,
    ): Map<String, Set<String>> =
        sessionForkParentMap(
            state.directory.sessions().asSequence() + currentArchivedEntries().asSequence(),
            links,
        )

    private fun crossesForkBoundary(s: SessionState): Boolean = s.crossesForkBoundary(state, ::currentArchivedEntries)

    private fun sessionAliases(
        profile: String,
        id: String?,
    ): Set<String> {
        val index = SessionIdentityIndex.from(state.directory, currentArchivedEntries(), state.knownForkLinks)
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

    private fun canDisplayProfile(name: String?): Boolean =
        canDisplayBotProfile(name, profiles.directory, profiles.directoryVerified, profiles.directoryDenied)

    private fun canListSessions(name: String?): Boolean = canDisplayProfile(name) && !sprint.isDirectoryDenied(name)

    private fun canChat(profile: String?): Boolean = profiles.canStartChat(profile)

    private fun isSessionDenied(s: SessionState): Boolean =
        s.previewUnavailable ||
            profiles.awaitingDirectoryCheck ||
            stores.personalAccess.awaitingRecovery(s) ||
            taskAccess.sessionHidden(s.botProfile, s.sessionId) ||
            taskAccess.sessionHidden(s.botProfile, s.storedSessionId) ||
            taskAccess.sessionHidden(s.botProfile, s.confirmedRealSid)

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
                capabilityReads.changedRoute(
                    profile,
                    RuntimeRoute(grant, env.networkRevision, connection ?: 0L),
                )
        if (changed) sprint.invalidateModelSource(profile)
        if (changed || manual) stores.archives.reconnected(profile)
        if (changed && api.phone == null) {
            env.servers
                .firstOrNull { it.origin == api.origin }
                ?.let { wave2.reconnectServer(it, auth) }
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
            capabilityReads.read(
                profile,
                CapabilityPart.Runtime,
                manual || changed,
                replaced = changed,
                allowed = { allowed() && api.nativeGateway.activeChatConnections.value[profile] == connection },
                start = { it.copy(runtimeLoading = true, runtimeError = null, runtimeIssue = ControlIssue.Checking) },
                request = { current ->
                    api.nativeGateway.forSession(profile).describeRuntime(gatewayAuth) { contract ->
                        if (current()) {
                            chatContracts[profile] = contract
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
        capabilityReads.read(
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
            capabilityReads.read(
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
        capabilityReads.read(
            profile,
            CapabilityPart.Memory,
            manual,
            allowed = ::allowed,
            start = { it.copy(memoryLoading = true, memoryError = null) },
            request = { api.capabilities.memorySummary(profile) },
            accept = { prev, summary -> prev.copy(memorySummary = summary, memoryLoading = false, memoryError = null) },
            fail = { prev, error -> failure(CapabilityPart.Memory, prev, error) },
        )
    }

    fun evictUnavailableSessionArtifacts(sid: String) {
        evictUnavailableSessionArtifactsInternal(
            sid = sid,
            state = state,
            api = api,
            accountKey = accountKey,
            sprint = sprint,
            wave2 = wave2,
            persistence = persistence,
            stores = stores,
            currentArchivedEntries = ::currentArchivedEntries,
            currentForkChildKeys = { currentForkChildKeys() },
            currentForkParentMap = { currentForkParentMap() },
            sessionAliases = ::sessionAliases,
            clearSearchMatchesForKeys = onClearSearchMatchesState.value,
        )
    }

    fun observedActivity(profile: String?): SessionObservationCoordinator.ObservationActivity? {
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
        if (cleared.isNotEmpty()) persistence.persist()
        for (session in cleared) historyLoader.requestSessionHistory(session)
    }

    fun evictUnavailablePhysicalSession(sid: String) {
        val forkChildKeys = currentForkChildKeys()
        val forkParents = currentForkParentMap()
        val unavailableKeys =
            collectUnavailableSessionKeys(
                state.sessions.values,
                state.directory,
                sid,
                forkChildKeys,
                currentArchivedEntries(),
                forkParents,
            )
        historyLoader.invalidateSessionReads(unavailableKeys)
        if (unavailableKeys.isNotEmpty()) {
            localSearch.updateIndex(state.appScope) {
                for (key in unavailableKeys) {
                    forget(key)
                }
            }
            for (key in unavailableKeys) {
                evictUnavailableSessionArtifacts(key)
            }
        }
    }

    suspend fun refreshSessionDirectory(request: DirectoryRead): Boolean {
        val auth = state.authGeneration
        val archiveSnapshot = stores.archives.notices
        if (!state.logged) return false
        val roster = profiles.directory?.takeIf { profiles.directoryVerified } ?: return false
        val includeExternal = environmentState.value.includeExternalChannels
        val forkLinks = environmentState.value.forkLinks
        val forkChildKeys = currentForkChildKeys(forkLinks)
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
                    if (!request.current(profile)) break
                    val verification = api.getSession(id, profile)
                    val denied = verification.exceptionOrNull()
                    if (denied is ApiException && denied.httpCode == 401) throw denied
                    if (verification.isSuccess && verification.getOrNull() == null) {
                        deleted.getOrPut(profile) { mutableSetOf() } += key
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (!validRead()) return false
            val directory = state.directory
            val rows = mutableListOf<DirectorySession>()
            val failures = directory.failedProfiles.intersect(roster.profiles.toSet()).toMutableSet()
            var applied = false
            for (profile in roster.profiles) {
                val page =
                    pages[profile]?.takeIf {
                        request.current(profile) &&
                            profiles.directoryVerified &&
                            profiles.avatarGrant(profile) == grants[profile]
                    }
                val error = page?.error()
                val absent =
                    page?.missingStore == true &&
                        (!byProfile[profile].isNullOrEmpty() || sprint.isDirectoryDenied(profile))
                if (page == null || error != null || absent) {
                    fullReads.remove(profile)
                    if (error != null || absent) failures += profile
                    if (error is ApiException && error.httpCode == 403) {
                        sprint.setDirectoryDenied(profile, true)
                        observationCoordinator.resetActivity(profile)
                        stores.archives.forget(profile)
                        stores.resultInbox.invalidateDeniedNotifications()
                        sprint.archivedEntries.remove(profile)
                        applied = true
                    } else {
                        rows += directory.sessions().filter { it.sessionId.sessionProfile() == profile }
                    }
                    continue
                }
                applied = true
                failures -= profile
                sprint.setDirectoryDenied(profile, false)
                val (archived, active) = page.page.getOrThrow().partition { it.archived }
                request.forProfile(profile)?.let { read ->
                    stores.archives.reconcile(
                        profile,
                        archiveSnapshot,
                        page.page.getOrThrow().filter {
                            read.full || it.storedSessionId.rawSessionId() in read.changed
                        },
                    )
                }
                sprint.archivedEntries[profile] = archived
                rows += active
                deleted[profile]?.forEach(::evictUnavailablePhysicalSession)
            }
            val complete = failures.isEmpty()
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
            val snapshot = entries + roster.profiles.flatMap { sprint.archivedEntries[it].orEmpty() }
            directoryRouter.syncDirectoryWritePolicies(snapshot)
            if (gateway == api.nativeGateway.authenticationGeneration) {
                for ((profile, check) in fullReads) {
                    observedActivity(profile)?.let { reconcileObservedActivity(it, check) }
                }
            }
            if (applied) {
                localSearch.updateIndex(state.appScope) { recordDirectory(snapshot, snapshot = complete) }
            }
            return complete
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
        val profile = s.botProfile ?: return
        val sid = s.historySessionId ?: return
        val retained = api.captureTitleAccess(profile, profiles)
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
                    localSearch.updateIndex(state.appScope) { recordDirectory(listOf(entry)) }
                }
                persistence.persist()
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
        if (completion == null && needsSubagentSave(previous?.cards.orEmpty(), cards)) persistence.persist(sync = true)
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
                        taskAccess.resolve(parent) === s &&
                        state.authGeneration == auth &&
                        !s.previewUnavailable &&
                        canDisplayProfile(s.botProfile) &&
                        !taskAccess.sessionHidden(s.botProfile, sessionId)
                try {
                    api.nativeGateway.withProfile(target).followSubagents(
                        sessionId,
                        cursor,
                        tracked = { if (ownsSession()) s.retainedSubagents.watchTargets() else emptySet() },
                        mayRead = { method -> ownsSession() && taskAccess.canReachTarget(parent, method) },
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
                                        persistence.persist(sync = true)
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
                                    persistence.persist()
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

private fun evictUnavailableSessionArtifactsInternal(
    sid: String,
    state: ChatState,
    api: Api,
    accountKey: String,
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    persistence: WorkspacePersistenceCoordinator,
    stores: RootSessionEvictionStores,
    currentArchivedEntries: () -> Collection<DirectorySession>,
    currentForkChildKeys: () -> Set<String>,
    currentForkParentMap: () -> Map<String, Set<String>>,
    sessionAliases: (String, String?) -> Set<String>,
    clearSearchMatchesForKeys: (Set<String>, Set<String>) -> Unit,
) {
    val archived = currentArchivedEntries()
    val combinedEntries = state.directory.sessions() + archived
    val forkChildKeys = currentForkChildKeys()
    val forkParents = currentForkParentMap()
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
            resolveEvictionOwnerIds(
                sid = sid,
                owner = owner,
                matchedSessions = matchedSessions,
                forkChildKeys = forkChildKeys,
                combinedEntries = combinedEntries,
                forkParents = forkParents,
                sessionAliases = sessionAliases,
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
    clearSearchMatchesForKeys(setOf(sid), matchedLocalKeys.toSet())
    if (matchedSessions.isNotEmpty()) {
        persistence.persist(sync = true)
    }
}

@Composable
internal fun rememberRootSessionDirectoryAndEvictionOwner(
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
    stores: RootSessionEvictionStores,
    revokedHistoryRef: Array<SessionHistoryLoader?>,
    environment: RootDirectoryEnvironment,
    onUnauthorized: (Int) -> Unit,
    onClearSearchMatches: (Set<String>, Set<String>) -> Unit,
): RootSessionDirectoryAndEvictionOwner {
    val ctx: Context = LocalContext.current
    val scope = rememberCoroutineScope()
    val environmentState = rememberUpdatedState(environment)
    val onUnauthorizedState = rememberUpdatedState(onUnauthorized)
    val onClearSearchMatchesState = rememberUpdatedState(onClearSearchMatches)

    fun currentArchivedEntries(): Collection<DirectorySession> = sprint.archivedEntries.values.flatten()

    fun currentForkChildKeys(): Set<String> =
        sessionForkChildKeys(
            state.directory.sessions().asSequence() + currentArchivedEntries().asSequence(),
            state.knownForkLinks,
        )

    fun currentForkParentMap(): Map<String, Set<String>> =
        sessionForkParentMap(
            state.directory.sessions().asSequence() + currentArchivedEntries().asSequence(),
            state.knownForkLinks,
        )

    fun sessionAliases(
        profile: String,
        id: String?,
    ): Set<String> {
        val index = SessionIdentityIndex.from(state.directory, currentArchivedEntries(), state.knownForkLinks)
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

    fun canDisplayProfile(name: String?): Boolean =
        canDisplayBotProfile(name, profiles.directory, profiles.directoryVerified, profiles.directoryDenied)

    fun canListSessions(name: String?): Boolean = canDisplayProfile(name) && !sprint.isDirectoryDenied(name)

    fun canChat(profile: String?): Boolean = profiles.canStartChat(profile)

    fun isSessionDenied(s: SessionState): Boolean =
        s.previewUnavailable ||
            profiles.awaitingDirectoryCheck ||
            stores.personalAccess.awaitingRecovery(s) ||
            taskAccess.sessionHidden(s.botProfile, s.sessionId) ||
            taskAccess.sessionHidden(s.botProfile, s.storedSessionId) ||
            taskAccess.sessionHidden(s.botProfile, s.confirmedRealSid)

    val latestOnSessionUnavailable =
        rememberUpdatedState<(String) -> Unit> { sid ->
            evictUnavailableSessionArtifactsInternal(
                sid = sid,
                state = state,
                api = api,
                accountKey = accountKey,
                sprint = sprint,
                wave2 = wave2,
                persistence = persistence,
                stores = stores,
                currentArchivedEntries = ::currentArchivedEntries,
                currentForkChildKeys = ::currentForkChildKeys,
                currentForkParentMap = ::currentForkParentMap,
                sessionAliases = ::sessionAliases,
                clearSearchMatchesForKeys = onClearSearchMatchesState.value,
            )
        }
    val latestOnSessionAvailable =
        rememberUpdatedState<(String) -> Unit> { sid ->
            if (stores.personalAccess.recovering && sid in stores.personalAccess.pending) {
                return@rememberUpdatedState
            }
            stores.personalAccess.resolved(sid)
            ListeningQueue.confirmSession(accountKey, sid)
            stores.workgroupStore.confirmReviewSession(sid)
            sprint.confirmPhysicalSessionAvailable(sid)
        }
    val activeProfiles =
        remember(api, profiles, state.authGeneration, wave2.libraryIndex) {
            mutableStateMapOf<String?, Boolean>()
        }
    val directoryRouter =
        remember(state, sprint, activeProfiles, state.authGeneration) {
            DirectorySessionRouter(
                state = state,
                archivedEntries = { sprint.archivedEntries.values.flatten() },
                forkLinks = { state.knownForkLinks },
                routinesSnapshots = { sprint.routinesSnapshots },
                isProfileActive = { activeProfiles[it] == true },
                canListSessions = ::canListSessions,
                isSessionDenied = ::isSessionDenied,
                isPhysicalDenied = { profile, id -> taskAccess.sessionHidden(profile, id) },
                onForkQuarantined = { persistence.persist(sync = true) },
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
                    sprint.readStoredReceipt(profile, sid, admissionId, current, manual = false)
                },
                onClearedStaleObserved = { target, refresh ->
                    persistence.persist()
                    if (refresh) historyRef[0]?.requestSessionHistory(target, force = true)
                },
                onTerminalObserved = { target, record, _ ->
                    if (record != null && canDisplayProfile(target.botProfile) && !isSessionDenied(target)) {
                        stores.resultInbox.publish(record, completedTurn = false)
                    }
                },
                onUnauthorized = { gen -> onUnauthorizedState.value(gen) },
            )
        }

    fun observedActivity(profile: String?): SessionObservationCoordinator.ObservationActivity? {
        if (profile == null || !state.logged || !profiles.directoryVerified || !canListSessions(profile)) return null
        val grant = profiles.avatarGrant(profile) ?: return null
        return observationCoordinator.activity(profile, grant, api.nativeGateway.authenticationGeneration)
    }

    fun canObserve(session: SessionState): Boolean =
        state.logged &&
            state.sessions[session.key] === session &&
            canDisplayProfile(session.botProfile) &&
            !isSessionDenied(session)

    val historySearch = remember(localSearch) { localSearch.asHistorySearch() }

    fun buildHistoryLoader(): SessionHistoryLoader =
        SessionHistoryLoader(
            api = api,
            state = state,
            scope = scope,
            authGeneration = state.authGeneration,
            localSearch = historySearch,
            canDisplayProfile = ::canDisplayProfile,
            onUnauthorized = { gen -> onUnauthorizedState.value(gen) },
            onSessionUnavailable = { sid -> latestOnSessionUnavailable.value(sid) },
            onSessionAvailable = { sid -> latestOnSessionAvailable.value(sid) },
            onSessionRechecked = { sid ->
                // Explicit recheck verifies each physical ID by direct GET, including prior 403s.
                if (state.logged && state.queueRestoreReady && profiles.directoryVerified) {
                    stores.personalAccess.verifiedPhysical(sid, state.sessions.values)
                }
                latestOnSessionAvailable.value(sid)
            },
            awaitingDirectoryCheck = { profiles.awaitingDirectoryCheck },
            onVerifiedRows = stores.resultInbox::reconcileHistory,
            onAfterHistorySync = { synced ->
                if (synced.observedNative != null &&
                    observationCoordinator.reconcileAfterHistorySync(
                        synced,
                        observedActivity(synced.botProfile),
                        directoryRouter::identityIndex,
                        ::canObserve,
                    )
                ) {
                    persistence.persist()
                }
            },
            readGrant = profiles::avatarGrant,
            sourceOwner = wave2.libraryIndex::sourceOwner,
            archivedEntries = ::currentArchivedEntries,
            onAuthoritativeEmptyHistory = { emptySession ->
                val emptyKeys = emptySession.knownSessionKeys()
                if (emptyKeys.isNotEmpty()) {
                    localSearch.updateIndex(state.appScope) {
                        for (storedId in emptyKeys) {
                            clearConfirmedMessages(storedId)
                        }
                    }
                }
                onClearSearchMatchesState.value(emptyKeys, setOf(emptySession.key))
            },
        )

    val historyLoader = remember(api, profiles, state.authGeneration, wave2.libraryIndex) { buildHistoryLoader() }
    historyRef[0] = historyLoader
    revokedHistoryRef[0] = historyLoader
    historyLoader.update(historySearch, ::canDisplayProfile) { gen -> onUnauthorizedState.value(gen) }

    val ownerRef =
        remember(api, profiles, state.authGeneration, wave2.libraryIndex) {
            arrayOfNulls<RootSessionDirectoryAndEvictionOwner>(1)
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
                                    taskAccess.sessionHidden(target.profile, it.rawSessionId())
                                }
                        }
                    }
                },
            )
        }
    val transcripts = historyLoader.transcripts
    DisposableEffect(transcripts) { onDispose { transcripts.clear() } }
    val visibleWindow = remember(transcripts) { VisibleSessionWindow(transcripts) }
    val foregroundReplies =
        remember(accountKey, state, state.authGeneration, scope, ctx) {
            ForegroundVoiceReplies(accountKey, scope) { generation, owner, item ->
                ListeningQueue.playBriefly(ctx, accountKey, generation, owner, item)
            }
        }

    val owner =
        remember(
            state,
            api,
            profiles,
            scope,
            accountKey,
            sprint,
            taskAccess,
            wave2,
            persistence,
            localSearch,
            capabilityReads,
            chatContracts,
            stores,
            activeProfiles,
            directoryRouter,
            artifactReconciler,
            observationCoordinator,
            historyLoader,
            directoryPolling,
            referenceAccess,
            foregroundReplies,
            visibleWindow,
        ) {
            RootSessionDirectoryAndEvictionOwner(
                state = state,
                api = api,
                profiles = profiles,
                scope = scope,
                accountKey = accountKey,
                sprint = sprint,
                taskAccess = taskAccess,
                wave2 = wave2,
                persistence = persistence,
                localSearch = localSearch,
                capabilityReads = capabilityReads,
                chatContracts = chatContracts,
                stores = stores,
                environmentState = environmentState,
                onUnauthorizedState = onUnauthorizedState,
                onClearSearchMatchesState = onClearSearchMatchesState,
                onSessionAvailableState = latestOnSessionAvailable,
                activeProfiles = activeProfiles,
                directoryRouter = directoryRouter,
                artifactReconciler = artifactReconciler,
                observationCoordinator = observationCoordinator,
                historyLoader = historyLoader,
                directoryPolling = directoryPolling,
                referenceAccess = referenceAccess,
                foregroundReplies = foregroundReplies,
                visibleWindow = visibleWindow,
            )
        }
    ownerRef[0] = owner
    return owner
}
