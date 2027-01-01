package app.hermes.android

internal fun conversationBatchAccess(
    runtime: RootAccountRuntime,
    expectedAuth: Int,
    artifactTracker: ArtifactDiscoveryTracker,
    clearSearchMatchesForKeys: (Set<String>, Set<String>) -> Unit,
    onNewChat: () -> Unit,
): SessionBatchAccess {
    val api = runtime.api
    val state = runtime.state
    val profiles = runtime.profiles
    val sprint = runtime.sprint
    val tasks = runtime.taskAccess
    val organization = runtime.organization

    fun keys(
        target: BatchTarget,
        segments: Set<String>,
    ): Set<String> = target.keys + segments.map { profileSessionKey(target.profile, it) }

    fun idPath(target: BatchTarget) = "/api/sessions/${target.id}"

    fun retained(
        target: BatchTarget,
        segments: Set<String>,
    ): Boolean =
        target.accepts() &&
            tasks.retains(target.owner, target.id) &&
            keys(target, segments).all { tasks.retains(target.owner, it.rawSessionId()) }

    fun blocked(
        target: BatchTarget,
        segments: Set<String>,
        action: SessionBatchAction,
        protectPinned: Boolean,
    ): String? {
        val ids = keys(target, segments)
        if (!profiles.directoryVerified) return "请先刷新 Bot 列表。"
        if (action != SessionBatchAction.DELETE && action != SessionBatchAction.ARCHIVE) return null
        if (ids.any { id -> state.directory.activities[id]?.let { it != NativeSessionActivity.Idle } == true }) {
            return "请先完成当前任务。"
        }
        val known = state.directory.sessions().asSequence() + sprint.archivedEntries[target.profile].orEmpty().asSequence()
        for (row in known) {
            if (row.allKnownKeys().none(ids::contains)) continue
            if (row.running) return "请先完成当前任务。"
            if (action == SessionBatchAction.DELETE && protectPinned && row.pinned) return "已保留置顶对话。"
        }
        val sources = state.sessions.values + state.composer
        for (session in sources) {
            if (session.botProfile != target.profile ||
                session.knownSessionKeys().none(ids::contains) &&
                session.historySessionId?.let { profileSessionKey(target.profile, it) in ids } != true
            ) {
                continue
            }
            if (session.live?.hasOpenApproval == true) return "请先处理待批准操作。"
            if (session.live?.finished == false ||
                session.runJob?.isActive == true ||
                session.nativePending != null ||
                session.observedNative != null ||
                session.desktopUnconfirmed
            ) {
                return "请先核对运行中的任务。"
            }
            if (session.hasComposerDraft || session.pendingText.isNotBlank()) {
                return "请先处理尚未发送的草稿。"
            }
        }
        if (action == SessionBatchAction.DELETE &&
            protectPinned &&
            organization.entries.any { item ->
                item.shelf == SessionShelf.Pinned &&
                    (item.id in ids || item.entry?.allKnownKeys()?.any(ids::contains) == true)
            }
        ) {
            return "已保留本机置顶对话。"
        }
        return null
    }

    return SessionBatchAccess(
        controller = sprint.sessionControl,
        owner = tasks::owner,
        retains = ::retained,
        blocked = ::blocked,
        route = { api.services.epochFor(api.services.rest(idPath(it), profile = it.profile)) },
        permitted = { target, action, write ->
            val path = idPath(target)
            val method =
                if (!write) {
                    "GET"
                } else if (action == SessionBatchAction.DELETE) {
                    "DELETE"
                } else {
                    "PATCH"
                }
            api.services.mayRead(api.services.rest(path, method, target.profile), manual = true) &&
                (write || api.services.mayRead(api.services.rest("$path/mutation-snapshot", profile = target.profile), manual = true))
        },
        changed = { profile -> runtime.directoryPolling.changed(profile) },
        deleted = { profile, removed ->
            if (tasks.active && state.authGeneration == expectedAuth) {
                sprint.forgetDeletedSessions(profile, removed, expectedAuth, runtime.lifecycle::handle401)
                evictDeletedRootSessions(
                    profile = profile,
                    deletedIds = removed,
                    accountKey = runtime.accountKey,
                    serverOrigin = api.origin.toString(),
                    state = state,
                    localSearch = runtime.localSearch,
                    historyLoader = runtime.historyLoader,
                    sprint = sprint,
                    organization = organization,
                    resultInbox = runtime.resultInbox,
                    archives = runtime.archives,
                    readingPositions = runtime.readingPositions,
                    wave2 = runtime.wave2,
                    artifactTracker = artifactTracker,
                    directoryPolling = runtime.directoryPolling,
                    persistence = runtime.persistence,
                    currentForkChildKeys = { runtime.access.currentForkChildKeys() },
                    currentForkParentMap = { runtime.access.currentForkParentMap() },
                    currentArchivedEntries = runtime.access::currentArchivedEntries,
                    clearSearchMatchesForKeys = clearSearchMatchesForKeys,
                    onNewChat = onNewChat,
                )
            }
        },
        unauthorized = runtime.lifecycle::handle401,
        capture = { target, segments ->
            sprint.captureMutationScope(target.profile, keys(target, segments))
        },
        knownTarget = { owner, id ->
            val key = profileSessionKey(owner.profile, id)
            val rows = state.directory.sessions() + sprint.archivedEntries[owner.profile].orEmpty()
            rows.firstOrNull { it.storedSessionId == key }?.let { BatchTarget.from(it, owner) }
        },
        mayVerify = { other ->
            val endpoint = api.services.rest("${idPath(other)}/mutation-snapshot", profile = other.profile)
            api.services.mayRead(endpoint, manual = false)
        },
    )
}
