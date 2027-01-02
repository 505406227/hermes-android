package app.hermes.android

import androidx.compose.runtime.State
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Executes a session-directory refresh cycle across the verified bot roster, applying preview
 * windows, deletion verification, revocation guards, and final directory commit atomically.
 */
internal suspend fun performSessionDirectoryRefresh(
    request: DirectoryRead,
    state: ChatState,
    api: Api,
    deps: DirectoryObservationDeps,
    stores: RootSessionEvictionStores,
    environmentState: State<RootDirectoryEnvironment>,
    observationCoordinator: SessionObservationCoordinator,
    directoryRouter: DirectorySessionRouter,
    observedActivity: (String?) -> SessionObservationCoordinator.ObservationActivity?,
    reconcileObservedActivity: (
        SessionObservationCoordinator.ObservationActivity,
        SessionObservationCoordinator.DirectoryCheck?,
    ) -> Unit,
    canDisplayProfile: (String?) -> Boolean,
    markDirectoryDenied: (String) -> Unit,
    evictUnavailablePhysicalSession: (String) -> Unit,
    onUnauthorized: (Int) -> Unit,
): Boolean {
    val profiles = deps.profiles
    val sprint = deps.sprint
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
            canDisplayProfile = canDisplayProfile,
            isDirectoryDenied = sprint::isDirectoryDenied,
            setDirectoryDenied = sprint::setDirectoryDenied,
            markDirectoryDenied = markDirectoryDenied,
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
            evictUnavailable = evictUnavailablePhysicalSession,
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
            onUnauthorized(auth)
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
