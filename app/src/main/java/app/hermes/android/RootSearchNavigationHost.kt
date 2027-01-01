package app.hermes.android

import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Owns the search navigation state vars (`cachedLocation`, `detachedSearchMatch`,
 * `requestedHistorySearch`, `historySearchOrigin`, `projectCatalog`, `paletteConversation`)
 * and invalidation epochs for one Root owner.
 */
@Stable
internal class RootSearchNavigationState(
    private val state: ChatState,
    private val localSearch: LocalSessionSearch,
) {
    var requestedHistorySearch by mutableStateOf<HistorySearchRequest?>(null)
        private set

    var historySearchOrigin by mutableStateOf<NavigationOrigin?>(null)
        private set

    var projectCatalog by mutableStateOf<InboxProjects?>(null)
        private set

    var paletteConversation by mutableStateOf<SessionState?>(null)
        private set

    var cachedLocation by mutableStateOf<CachedSearchLocation?>(null)
        private set

    var detachedSearchMatch by mutableStateOf<DetachedSearchMatch?>(null)
        private set

    private val sessionSearchInvalidationEpochs = mutableStateMapOf<String, Long>()
    private var latestSearchRevision: Long = 0L
    private var cachedLocationCanStillList: (() -> Boolean)? = null

    fun syncSearchRevision(revision: Long) {
        latestSearchRevision = revision
        cachedLocation?.let { loc ->
            if (loc.qualifiedSessionKey.isNotBlank() &&
                loc.invalidationEpoch != currentSearchInvalidationEpoch(loc.qualifiedSessionKey)
            ) {
                clearCachedLocation()
            }
        }
        detachedSearchMatch?.let { detached ->
            if (detached.qualifiedSessionKey.isNotBlank() &&
                detached.invalidationEpoch != currentSearchInvalidationEpoch(detached.qualifiedSessionKey)
            ) {
                detachedSearchMatch = null
            }
        }
    }

    fun currentSearchInvalidationEpoch(qualifiedKey: String): Long {
        if (latestSearchRevision < 0L) return 0L
        return (sessionSearchInvalidationEpochs[qualifiedKey] ?: 0L) +
            localSearch.sessionInvalidationEpoch(qualifiedKey)
    }

    fun bumpSearchInvalidationEpochs(keys: Collection<String>) {
        for (k in keys) {
            if (k.isBlank()) continue
            sessionSearchInvalidationEpochs[k] = (sessionSearchInvalidationEpochs[k] ?: 0L) + 1L
        }
    }

    fun clearSearchMatchesForKeys(
        qualifiedKeys: Set<String>,
        localSessionKeys: Set<String> = emptySet(),
    ) {
        if (qualifiedKeys.isNotEmpty()) bumpSearchInvalidationEpochs(qualifiedKeys)
        cachedLocation?.let { loc ->
            val locQualified =
                loc.qualifiedSessionKey.ifBlank {
                    state.sessions[loc.sessionKey]?.let { profileSessionKey(it.botProfile, loc.storedId) }.orEmpty()
                }
            if ((locQualified.isNotEmpty() && locQualified in qualifiedKeys) || loc.sessionKey in localSessionKeys) {
                clearCachedLocation()
            }
        }
        detachedSearchMatch?.let { detached ->
            if (detached.qualifiedSessionKey.isNotEmpty() && detached.qualifiedSessionKey in qualifiedKeys) {
                detachedSearchMatch = null
            }
        }
    }

    fun clearCachedLocation() {
        cachedLocation = null
        cachedLocationCanStillList = null
    }

    fun updateCachedLocation(
        location: CachedSearchLocation?,
        canStillList: () -> Boolean = { true },
    ) {
        cachedLocation = location
        cachedLocationCanStillList = location?.let { canStillList }
    }

    fun updateDetachedSearchMatch(match: DetachedSearchMatch?) {
        detachedSearchMatch = match
    }

    fun clearCachedLocationIfOtherSession(sessionKey: String) {
        if (cachedLocation?.sessionKey != sessionKey) clearCachedLocation()
    }

    fun clearRevokedSearchMatches(
        canDisplayProfile: (String?) -> Boolean,
        canListSessions: (String?) -> Boolean = canDisplayProfile,
    ) {
        if (detachedSearchMatch?.let {
                !canDisplayProfile(it.botProfile) ||
                    !canListSessions(it.botProfile) ||
                    !it.canStillList()
            } == true
        ) {
            detachedSearchMatch = null
        }
        if (cachedLocation != null &&
            (
                !canDisplayProfile(state.current.botProfile) ||
                    !canListSessions(state.current.botProfile) ||
                    cachedLocationCanStillList?.invoke() == false
            )
        ) {
            clearCachedLocation()
        }
    }

    fun resolveCachedMatchForSession(
        session: SessionState,
        canListSessions: (String?) -> Boolean = { true },
    ): ChatMsg? {
        if (session.previewUnavailable) return null
        if (!canListSessions(session.botProfile)) return null
        if (cachedLocationCanStillList?.invoke() == false) return null
        return cachedLocation
            ?.takeIf { loc ->
                val expectedQualified =
                    session.historySessionId?.let {
                        profileSessionKey(session.botProfile, it)
                    }
                loc.sessionKey == session.key &&
                    loc.storedId == session.historySessionId &&
                    (
                        loc.qualifiedSessionKey.isBlank() ||
                            loc.qualifiedSessionKey == expectedQualified
                    ) &&
                    (
                        loc.qualifiedSessionKey.isBlank() ||
                            loc.invalidationEpoch ==
                            currentSearchInvalidationEpoch(loc.qualifiedSessionKey)
                    )
            }?.message
    }

    fun dismissDetachedIfCurrent(target: DetachedSearchMatch) {
        dismissDetachedSearchMatchIfCurrent(detachedSearchMatch, target) {
            detachedSearchMatch = null
        }
    }

    fun bindProjectCatalog(catalog: InboxProjects?) {
        projectCatalog = catalog
    }

    fun clearProjectCatalog(expected: InboxProjects?) {
        if (projectCatalog === expected) projectCatalog = null
    }

    fun markPaletteConversation(session: SessionState?) {
        paletteConversation = session
    }

    fun clearPaletteConversation() {
        paletteConversation = null
    }

    fun consumePaletteConversation(current: SessionState): Boolean {
        if (paletteConversation !== current) return false
        paletteConversation = null
        return true
    }

    fun backOrResumePalette(
        enabled: Boolean,
        current: SessionState,
        onResume: () -> Unit,
        onBack: () -> Unit,
    ) {
        if (enabled && consumePaletteConversation(current)) {
            onResume()
        } else {
            onBack()
        }
    }

    fun openHistorySearch(
        query: String,
        sessionQuery: SessionQueryScope?,
        navigation: MobileNavigation,
        current: SessionState,
        canLeave: Boolean,
        onOpened: () -> Unit = {},
    ): Boolean {
        if (!canLeave) return false
        val origin =
            if (navigation.page != HomePage.Search) {
                navigation.captureOrigin(current)
            } else {
                null
            }
        requestHistorySearch(HistorySearchRequest(query, sessionQuery), origin)
        navigation.workspace = null
        navigation.page = HomePage.Search
        onOpened()
        return true
    }

    fun openHistorySearchFromChrome(
        query: String,
        sessionQuery: SessionQueryScope?,
        navigation: MobileNavigation,
        current: SessionState,
        taskAccess: TaskAccess,
        minimal: Boolean,
        scheduleNavigation: ScheduleNavigation,
        scope: CoroutineScope,
        drawer: DrawerState,
    ): Boolean =
        openHistorySearch(
            query = query,
            sessionQuery = sessionQuery,
            navigation = navigation,
            current = current,
            canLeave =
                taskAccess.active &&
                    !minimal &&
                    scheduleNavigation.canLeaveWorkspace() &&
                    scheduleNavigation.canLeavePane(),
            onOpened = { scope.launch { drawer.snapTo(DrawerValue.Closed) } },
        )

    fun openOrdinarySearch(navigation: MobileNavigation) {
        clearHistorySearchOrigin()
        requestedHistorySearch = null
        clearPaletteConversation()
        navigation.page = HomePage.Search
    }

    fun clearHistorySearchOrigin() {
        historySearchOrigin = null
    }

    fun requestHistorySearch(
        request: HistorySearchRequest,
        origin: NavigationOrigin? = null,
    ) {
        if (origin != null) historySearchOrigin = origin
        requestedHistorySearch = request
    }

    fun consumeHistorySearch(expected: HistorySearchRequest) {
        if (requestedHistorySearch === expected) requestedHistorySearch = null
    }

    fun takeHistorySearchOrigin(navigation: MobileNavigation? = null): NavigationOrigin? {
        val prior = historySearchOrigin
        historySearchOrigin = null
        return prior?.takeIf {
            navigation == null || (it.host === navigation && it.generation == navigation.generation)
        }
    }
}

@Composable
internal fun rememberRootSearchNavigationState(
    state: ChatState,
    navigation: MobileNavigation,
    localSearch: LocalSessionSearch,
): RootSearchNavigationState {
    val searchState =
        remember(state, state.authGeneration, navigation, localSearch) {
            RootSearchNavigationState(state = state, localSearch = localSearch)
        }
    DisposableEffect(searchState, navigation) {
        val detach = navigation.bindSearchOriginClearer(searchState::clearHistorySearchOrigin)
        onDispose { detach() }
    }
    val searchRevision by localSearch.revision.collectAsState()
    LaunchedEffect(searchState, localSearch, searchRevision) {
        searchState.syncSearchRevision(searchRevision)
    }
    LaunchedEffect(searchState, state.currentKey) {
        searchState.clearCachedLocationIfOtherSession(state.currentKey)
    }
    return searchState
}

@Stable
internal class RootSearchNavigationHost(
    val sessionQuery: SessionQueryScope,
    val earlierSearchController: EarlierMessageSearchController,
    val earlierFetcher: EarlierHistoryPageFetcher,
    val earlierMessageSearchHost: EarlierMessageSearchHost,
    private val openRemoteAction: (RemoteSessionSearchHit) -> Unit,
    private val openLocalAction: (LocalSessionSearchHit) -> Unit,
) {
    fun openRemoteSearchResult(hit: RemoteSessionSearchHit) = openRemoteAction(hit)

    fun openSearchResult(hit: LocalSessionSearchHit) = openLocalAction(hit)
}

/**
 * Overload of [rememberRootSearchNavigationHost] that computes `searchNetwork` from
 * [instanceUsesRoute] and [networkEpoch] (`0L` when route tracking is disabled).
 */
@Composable
internal fun rememberRootSearchNavigationHost(
    searchState: RootSearchNavigationState,
    api: Api,
    accountKey: String,
    state: ChatState,
    scope: CoroutineScope,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    historyLoader: SessionHistoryLoader,
    localSearch: LocalSessionSearch,
    directoryRouter: DirectorySessionRouter,
    routes: List<String>,
    verifiedRoutes: List<String>,
    networkOnline: Boolean,
    networkRestricted: Boolean,
    instanceUsesRoute: Boolean,
    networkEpoch: Long,
    canListSessions: (String?) -> Boolean,
    selectDirectorySession: (DirectorySession, Boolean) -> Unit,
    sessionOpener: WorkspaceSessionOpener,
    revealDestinationChat: () -> Unit,
    requestLocation: (TimelineLocation?) -> Unit,
    handle401: (Int) -> Unit,
): RootSearchNavigationHost =
    rememberRootSearchNavigationHost(
        searchState = searchState,
        api = api,
        accountKey = accountKey,
        state = state,
        scope = scope,
        profiles = profiles,
        sprint = sprint,
        taskAccess = taskAccess,
        historyLoader = historyLoader,
        localSearch = localSearch,
        directoryRouter = directoryRouter,
        routes = routes,
        verifiedRoutes = verifiedRoutes,
        networkOnline = networkOnline,
        networkRestricted = networkRestricted,
        searchNetwork = if (instanceUsesRoute) networkEpoch else 0L,
        canListSessions = canListSessions,
        selectDirectorySession = selectDirectorySession,
        sessionOpener = sessionOpener,
        revealDestinationChat = revealDestinationChat,
        requestLocation = requestLocation,
        handle401 = handle401,
    )

/**
 * Top search dropdown wiring merged timeline nodes, history search from chrome, scope copy,
 * and bookmark / question-only reading actions.
 */
@Composable
internal fun RootTopSearchDropdownHost(
    controller: CommandPaletteController,
    searchState: RootSearchNavigationState,
    searchHost: RootSearchNavigationHost,
    navigation: MobileNavigation,
    state: ChatState,
    session: SessionState,
    profiles: BotProfileStore,
    taskAccess: TaskAccess,
    minimal: Boolean,
    scheduleNavigation: ScheduleNavigation,
    scope: CoroutineScope,
    drawer: DrawerState,
    timelineReading: TimelineReading,
    revealQuestion: (TimelineLocation?) -> Unit,
) {
    val dropdownTimelineNodes = rememberMergedTimelineNodes(timelineReading, session)
    TopSearchDropdownPanel(
        controller = controller,
        onSearchHistory = { query ->
            searchState.openHistorySearchFromChrome(
                query = query,
                sessionQuery = searchHost.sessionQuery,
                navigation = navigation,
                current = state.current,
                taskAccess = taskAccess,
                minimal = minimal,
                scheduleNavigation = scheduleNavigation,
                scope = scope,
                drawer = drawer,
            )
        },
        scopeLabel =
            if (profiles.directoryVerified) {
                "搜索本机已加载的对话、提问和功能"
            } else {
                "离线 · 仅搜本机已加载内容"
            },
        timelineNodes = dropdownTimelineNodes,
        questionsOnlyReadingMode = timelineReading.navigator.questionsOnlyReadingMode,
        onToggleQuestionsOnly = { enabled ->
            if (timelineReading.current()) timelineReading.navigator.questionsOnlyReadingMode = enabled
        },
        onJumpToTimelineNode = { node ->
            controller.close()
            revealQuestion(timelineReading.locate(node))
        },
        onToggleTimelineBookmark = timelineReading::toggle,
    )
}

@Composable
internal fun rememberRootSearchNavigationHost(
    searchState: RootSearchNavigationState,
    api: Api,
    accountKey: String,
    state: ChatState,
    scope: CoroutineScope,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    historyLoader: SessionHistoryLoader,
    localSearch: LocalSessionSearch,
    directoryRouter: DirectorySessionRouter,
    routes: List<String>,
    verifiedRoutes: List<String>,
    networkOnline: Boolean,
    networkRestricted: Boolean,
    searchNetwork: Long,
    canListSessions: (String?) -> Boolean,
    selectDirectorySession: (DirectorySession, Boolean) -> Unit,
    sessionOpener: WorkspaceSessionOpener,
    revealDestinationChat: () -> Unit,
    requestLocation: (TimelineLocation?) -> Unit,
    handle401: (Int) -> Unit,
): RootSearchNavigationHost {
    val searchReaders = routes.mapNotNull { taskAccess.owner(it) }
    val searchTargets =
        if (!networkOnline || networkRestricted) emptyList() else verifiedRoutes.filter(canListSessions)
    val sessionQuery =
        remember(taskAccess, sprint, searchReaders, searchTargets, searchNetwork, directoryRouter) {
            SessionQueryScope(
                taskAccess,
                sprint,
                searchReaders,
                searchTargets,
                handle401,
                directoryRouter::identityIndex,
            )
        }
    val earlierSearchController =
        remember(accountKey, state.authGeneration) {
            EarlierMessageSearchController()
        }
    val earlierDirectoryEntries = state.directory.sessions() + sprint.archivedEntries.values.flatten()
    val earlierBotLabels =
        routes.associateWith { profile ->
            profiles.summaries[profile]?.label?.ifBlank { profile } ?: profile
        }
    val earlierOwnerSnapshot =
        routes.associateWith { "${profiles.avatarGrant(it)}:${historyLoader.sourceAt(it)}" }
    val earlierScopeKey =
        remember(
            accountKey,
            state.authGeneration,
            api.nativeGateway.authenticationGeneration,
            searchNetwork,
            profiles.directoryDenied,
            profiles.directoryVerified,
            verifiedRoutes,
            earlierOwnerSnapshot,
        ) {
            listOf(
                accountKey,
                state.authGeneration,
                api.nativeGateway.authenticationGeneration,
                searchNetwork,
                profiles.directoryDenied,
                profiles.directoryVerified,
                verifiedRoutes.sorted(),
                earlierOwnerSnapshot.toSortedMap().entries.joinToString("|") { "${it.key}=${it.value}" },
            )
        }
    val earlierFetcher =
        remember(historyLoader, localSearch, state, profiles, sprint) {
            val uiAuth = state.authGeneration
            object : EarlierHistoryPageFetcher {
                override suspend fun resolveInitialOffset(target: EarlierMessageTarget): Int {
                    val localSession =
                        state.sessions.values.firstOrNull {
                            !it.placeholderSid &&
                                it.botProfile == target.profile &&
                                it.historySessionId == target.storedSessionId.rawSessionId() &&
                                !it.previewUnavailable
                        }
                    if (localSession != null && localSession.serverLoaded > 0 && !localSession.noMore) {
                        return localSession.serverLoaded
                    }
                    val preview = localSearch.historyPreview(target.storedSessionId)
                    if (preview != null && preview.messages.isNotEmpty() && preview.hasMore) {
                        return preview.messages.size
                    }
                    return 0
                }

                override suspend fun loadPage(
                    target: EarlierMessageTarget,
                    offset: Int,
                    stillCurrent: () -> Boolean,
                ): SessionMessagesOutcome {
                    val grant =
                        profiles.avatarGrant(target.profile)
                            ?: return SessionMessagesOutcome.Failure("请先确认此 Bot 的访问权限。", false)
                    val owner = historyLoader.sourceAt(target.profile)
                    return historyLoader.fetchExactHistoryPage(
                        storedId = target.storedSessionId,
                        offset = offset,
                        expectedGrant = grant,
                        expectedOwner = owner,
                        manual = true,
                        stillCurrent = {
                            stillCurrent() &&
                                state.logged &&
                                state.authGeneration == uiAuth &&
                                canListSessions(target.profile) &&
                                !taskAccess.sessionHidden(
                                    target.profile,
                                    target.storedSessionId.rawSessionId(),
                                )
                        },
                    )
                }
            }
        }
    val earlierMessageSearchHost =
        EarlierMessageSearchHost(
            controller = earlierSearchController,
            scopeKey = earlierScopeKey,
            directoryEntries = earlierDirectoryEntries,
            botLabels = earlierBotLabels,
            online = networkOnline,
            restricted = networkRestricted,
            directoryDenied = profiles.directoryDenied,
            directoryVerified = profiles.directoryVerified,
            canListSessions = canListSessions,
            isDenied = taskAccess::sessionHidden,
            fetcher = earlierFetcher,
        )

    fun openRemoteSearchResult(hit: RemoteSessionSearchHit) {
        if (!sessionQuery.canRead(hit) || !canListSessions(hit.profile)) return
        sessionOpener.openSession(
            id = hit.sessionId,
            profile = hit.profile,
            sourceHint = hit.source,
            archived = hit.archived,
        ) { target, entry ->
            sessionQuery.canRead(hit) &&
                target.botProfile == hit.profile &&
                (entry == null || entry.allKnownKeys().all { !taskAccess.sessionHidden(hit.profile, it) })
        }
    }

    fun openSearchResult(hit: LocalSessionSearchHit) {
        val hitProfile = hit.entry.sessionId.sessionProfile() ?: return
        val hitOwner = taskAccess.owner(hitProfile) ?: return
        val index = sessionQuery.searchIndex
        val hitIds = hit.physicalBranchAccessKeys(index) ?: return
        val canStillList = taskAccess.captureDirectoryPermission(hitOwner, hitIds)
        if (!canListSessions(hitProfile) || !sessionQuery.canRead(hit) || !canStillList()) return
        searchState.clearCachedLocation()
        val destination = index.normalizedForRouting(hit.entry)
        selectDirectorySession(destination, destination.archived)
        val target = state.current
        if (target.botProfile != hitProfile || !sessionQuery.canRead(hit) || !canStillList()) return
        val request = TimelineLocation(target.key, hit.messageId).boundTo(target)
        revealDestinationChat()
        val generation = state.authGeneration
        val qualifiedStoredKey = hit.entry.storedSessionId
        val startEpoch = searchState.currentSearchInvalidationEpoch(qualifiedStoredKey)
        scope.launch {
            val match = localSearch.cachedMessage(hit)
            if (!state.logged ||
                state.authGeneration != generation ||
                state.current !== target ||
                !canListSessions(hitProfile) ||
                !sessionQuery.canRead(hit) ||
                !canStillList() ||
                !request.belongsTo(target) ||
                target.previewUnavailable ||
                searchState.currentSearchInvalidationEpoch(qualifiedStoredKey) != startEpoch
            ) {
                return@launch
            }
            val msgId = hit.messageId
            if (msgId != null && target.historySessionId == hit.entry.storedSessionId.rawSessionId()) {
                searchState.updateCachedLocation(
                    match?.let {
                        CachedSearchLocation(
                            sessionKey = target.key,
                            storedId = hit.entry.storedSessionId.rawSessionId(),
                            message = it,
                            qualifiedSessionKey = qualifiedStoredKey,
                            invalidationEpoch = startEpoch,
                        )
                    },
                    canStillList = canStillList,
                )
                requestLocation(target.locateHistoryRow(msgId))
            } else if (match != null) {
                val resolved =
                    state.sessions.values.firstNotNullOfOrNull { candidate ->
                        if (candidate.botProfile == hitProfile &&
                            candidate.historySessionId == hit.entry.storedSessionId.rawSessionId() &&
                            msgId != null
                        ) {
                            candidate.messages.firstOrNull {
                                it.serverId == msgId && it.role == DELEGATION_NOTICE_ROLE
                            }
                        } else {
                            null
                        }
                    } ?: match
                searchState.updateDetachedSearchMatch(
                    DetachedSearchMatch(
                        botProfile = hitProfile,
                        message = resolved,
                        qualifiedSessionKey = qualifiedStoredKey,
                        invalidationEpoch = startEpoch,
                        canStillList = canStillList,
                    ),
                )
            }
        }
    }

    return RootSearchNavigationHost(
        sessionQuery = sessionQuery,
        earlierSearchController = earlierSearchController,
        earlierFetcher = earlierFetcher,
        earlierMessageSearchHost = earlierMessageSearchHost,
        openRemoteAction = ::openRemoteSearchResult,
        openLocalAction = ::openSearchResult,
    )
}
