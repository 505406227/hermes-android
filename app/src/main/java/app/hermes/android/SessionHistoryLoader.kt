package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

internal const val REVOKED_BOT_HISTORY_ERROR = "此 Bot 已不可访问"

internal data class DetachedSearchMatch(
    val botProfile: String?,
    val message: ChatMsg,
    val qualifiedSessionKey: String = "",
    val invalidationEpoch: Long = 0L,
)

/**
 * 判断某个 Bot 档案当前是否允许展示正文与提交消息。
 * 一旦本地已持有目录名单（含离线缓存或上次成功刷新结果），即按该名单门控；
 * 后续若刷新目录遇到 503 等临时错误（directoryVerified=false），绝不放开已被名单移除的 Bot。
 */
internal fun canDisplayBotProfile(
    name: String?,
    directory: NativeProfileDirectory?,
    directoryVerified: Boolean,
    directoryDenied: Boolean,
): Boolean =
    name == null ||
        (
            !directoryDenied &&
                when {
                    directory != null -> name in directory.profiles
                    directoryVerified -> false
                    else -> true
                }
        )

/**
 * 当次级 Bot 权限被目录撤销（或暂时从名单缺席）时，立刻清空内存中已加载的正文、预览与分页游标；
 * 保留 [SessionState.retainedSubagents] 不删（界面层已由 allowHistory 隐藏，避免单 Bot 暂时不可用时
 * 下一次 persist 把原本持久化的子代理卡片与续读游标冲掉）。
 * 若后续恢复访问权限，仅清掉撤权错误并允许按全新分页状态重新拉取。
 */
internal fun clearRevokedProfileHistory(
    sessions: Collection<SessionState>,
    canDisplayProfile: (String?) -> Boolean,
) {
    sessions.forEach { s ->
        if (!canDisplayProfile(s.botProfile)) {
            s.holdForAccessLoss()
            s.historyEpoch++
            s.subagentWatchJob?.cancel()
            s.subagentWatchJob = null
            s.cachedPreview = emptyList()
            s.readingPosition = null
            s.messages = emptyList()
            s.forkPreview = emptyList()
            s.appliedHistory = null
            s.serverLoaded = 0
            s.noMore = false
            s.loadingMore = false
            s.previewUnavailable = true
            s.historyError = REVOKED_BOT_HISTORY_ERROR
        } else if (s.historyError == REVOKED_BOT_HISTORY_ERROR) {
            s.historyError = null
            s.previewUnavailable = false
        }
    }
}

internal fun SessionState.knownSessionKeys(): Set<String> =
    buildSet {
        if (placeholderSid) return@buildSet
        sessionId?.takeIf { it.isNotBlank() }?.let { add(profileSessionKey(botProfile, it)) }
        confirmedRealSid?.takeIf { it.isNotBlank() }?.let { add(profileSessionKey(botProfile, it)) }
        storedSessionId?.takeIf { it.isNotBlank() }?.let { add(profileSessionKey(botProfile, it)) }
    }

internal fun collectUnavailableSessionKeys(
    sessions: Collection<SessionState>,
    directory: SessionDirectory,
    sid: String,
): Set<String> {
    val targetProfile = sid.sessionProfile()
    val keys = linkedSetOf<String>()
    if (sid.isNotBlank()) keys.add(sid)
    var grew = true
    while (grew) {
        grew = false
        for (entry in directory.sessions()) {
            if (entry.sessionId.sessionProfile() != targetProfile) continue
            val entryKeys = entry.allKnownKeys()
            if (entryKeys.any { it in keys } && keys.addAll(entryKeys)) {
                grew = true
            }
        }
        for (session in sessions) {
            if (session.botProfile != targetProfile) continue
            val sessionKeys = session.knownSessionKeys()
            if (sessionKeys.any { it in keys } && keys.addAll(sessionKeys)) {
                grew = true
            }
        }
    }
    return keys
}

internal fun SessionState.matchesSessionKey(sid: String): Boolean {
    if (placeholderSid) return false
    val targetProfile = sid.sessionProfile()
    if (botProfile != targetProfile) return false
    val raw = sid.rawSessionId()
    return raw.isNotEmpty() &&
        (sessionId == raw || confirmedRealSid == raw || storedSessionId == raw || historySessionId == raw)
}

/** A restore scan observes an existing denial. It must not invalidate a newer, explicit read. */
internal fun SessionState.holdPendingIfDenied(denied: Boolean): Boolean {
    if (previewUnavailable) return true
    if (!denied) return false
    clearUnavailableHistory()
    return true
}

internal fun SessionState.clearUnavailableHistory() {
    historyEpoch++
    holdForAccessLoss()
    directoryNeedsAttach = false
    subagentWatchJob?.cancel()
    subagentWatchJob = null
    retainedSubagents = emptyList()
    subagentCursor = null
    cachedPreview = emptyList()
    awaitingEarlierReply = false
    previewUnavailable = true
    readingPosition = null
    messages = emptyList()
    sentReferences.clear()
    referenceTarget = null
    forkPreview = emptyList()
    appliedHistory = null
    serverLoaded = 0
    noMore = false
    loadingMore = false
}

internal fun purgeUnavailableReadingPositions(
    store: ChatReadingPositionStore,
    sessions: Collection<SessionState>,
    sid: String,
    directory: SessionDirectory = SessionDirectory(),
) {
    val keys = collectUnavailableSessionKeys(sessions, directory, sid)
    for (key in keys) {
        store.remove(key.sessionProfile(), key.rawSessionId())
    }
    for (session in sessions) {
        if (keys.any(session::matchesSessionKey)) {
            session.readingPosition = null
        }
    }
}

/**
 * 复权时为仍停留在原页且仍有活跃子任务卡片的会话重新接上子代理监听（幂等）。
 */
internal fun resumeAllowedSubagentWatches(
    sessions: Collection<SessionState>,
    canDisplayProfile: (String?) -> Boolean,
    watch: (SessionState) -> Unit,
) {
    sessions.forEach { s ->
        if (canDisplayProfile(s.botProfile) && s.retainedSubagents.watchTargets().isNotEmpty()) {
            watch(s)
        }
    }
}

internal interface SessionHistorySearch {
    fun beginHistoryRead(
        storedId: String,
        offset: Int,
    ): TranscriptPreviewRead

    fun forgetSession(
        scope: CoroutineScope,
        storedId: String,
    )

    suspend fun restoreKnownNotices(
        storedId: String,
        messages: List<SessionMessage>,
    ): List<SessionMessage>

    suspend fun recordHistory(
        storedId: String,
        messages: List<SessionMessage>,
        latestPageHasMore: Boolean,
        read: TranscriptPreviewRead,
    )
}

internal fun LocalSessionSearch.asHistorySearch(): SessionHistorySearch =
    object : SessionHistorySearch {
        override fun beginHistoryRead(
            storedId: String,
            offset: Int,
        ): TranscriptPreviewRead = this@asHistorySearch.beginHistoryRead(storedId, offset)

        override fun forgetSession(
            scope: CoroutineScope,
            storedId: String,
        ) {
            this@asHistorySearch.updateIndex(scope) { forget(storedId) }
        }

        override suspend fun restoreKnownNotices(
            storedId: String,
            messages: List<SessionMessage>,
        ): List<SessionMessage> = this@asHistorySearch.restoreKnownNotices(storedId, messages)

        override suspend fun recordHistory(
            storedId: String,
            messages: List<SessionMessage>,
            latestPageHasMore: Boolean,
            read: TranscriptPreviewRead,
        ) {
            this@asHistorySearch.recordHistory(storedId, messages, latestPageHasMore = latestPageHasMore, read = read)
        }
    }

/**
 * 会话历史读取、缓存复用、结果落入与断流重同步。
 *
 * 每次读取保留登录代际、Bot 权限、会话身份与目录指纹检查，避免迟到响应盖掉新状态。
 * 动态依赖通过 [update] 在每次重组时直接刷新，避免 Kotlin 函数引用在 Compose 状态比对中沿用旧闭包。
 */
internal class SessionHistoryLoader(
    private val api: Api,
    private val state: ChatState,
    private val scope: CoroutineScope,
    private val authGeneration: Int,
    localSearch: SessionHistorySearch,
    canDisplayProfile: (String?) -> Boolean,
    onUnauthorized: (Int) -> Unit,
    private val onSessionUnavailable: (String) -> Unit = {},
    private val onSessionAvailable: (String) -> Unit = {},
    private val onAuthoritativeEmptyHistory: (SessionState) -> Unit = {},
    private val onVerifiedRows: (SessionState, HistoryPage) -> Unit = { _, _ -> },
    private val readGrant: (String) -> Long? = { 0L },
    private val sourceOwner: ((String) -> String?)? = null,
) {
    @Volatile
    private var localSearch: SessionHistorySearch = localSearch

    @Volatile
    private var canDisplayProfile: (String?) -> Boolean = canDisplayProfile

    @Volatile
    private var onUnauthorized: (Int) -> Unit = onUnauthorized

    private val unavailableVersions = mutableMapOf<String, Long>()

    private fun unavailableVersion(key: String): Long = synchronized(unavailableVersions) { unavailableVersions[key] ?: 0L }

    private fun bumpUnavailableVersions(keys: Set<String>) {
        synchronized(unavailableVersions) {
            for (key in keys) {
                unavailableVersions[key] = (unavailableVersions[key] ?: 0L) + 1L
            }
        }
    }

    fun update(
        localSearch: SessionHistorySearch,
        canDisplayProfile: (String?) -> Boolean,
        onUnauthorized: (Int) -> Unit,
    ) {
        this.localSearch = localSearch
        this.canDisplayProfile = canDisplayProfile
        this.onUnauthorized = onUnauthorized
    }

    fun sourceAt(profile: String?): String? = profile?.let { sourceOwner?.invoke(it) }

    private fun matchesCurrentOwner(
        profile: String?,
        key: String,
        page: HistoryPage,
    ): Boolean {
        // A pending identity review pauses file actions only. Leave chat and reading positions intact.
        val active = sourceAt(profile) ?: return true
        return page.messages.all { it.role == "hidden" || it.matchesArtifactSource(key, active) }
    }

    fun isProfileAllowed(profile: String?): Boolean = canDisplayProfile(profile)

    fun evictRevokedProfiles() {
        transcripts.evictWhere { !canDisplayProfile(it.sessionProfile()) }
    }

    fun evictSessions(keys: Set<String>) {
        if (keys.isEmpty()) return
        transcripts.evictWhere { it in keys }
    }

    fun invalidateSessionReads(keys: Set<String>) {
        if (keys.isEmpty()) return
        bumpUnavailableVersions(keys)
        transcripts.evictWhere { it in keys }
    }

    fun restoreChecked(checked: CheckedConversation): HeldConversation? =
        checked.restore(state, onSessionAvailable) { local, version, page ->
            // Discard older reads, including cache hits and delayed denials from outside the page cache.
            invalidateSessionReads(checked.verified)
            applyHistory(local, version, page, replaceExisting = true)
        }

    val transcripts =
        SessionTranscriptCache(
            state.appScope,
            fetch = { id, manual ->
                if (!state.logged || authGeneration != state.authGeneration) throw CancellationException("登录已变化")
                fetchHistory(id, 0, manual)
            },
        )

    private fun historyEntry(id: String): DirectorySession? =
        state.directory
            .sessions()
            .singleOrNull { it.storedSessionId.sessionProfile() == id.sessionProfile() && id in it.allKnownKeys() }

    fun fingerprint(id: String): TranscriptFingerprint =
        historyEntry(id)?.transcriptFingerprint()
            ?: TranscriptFingerprint(id, 0L, 0)

    fun applyHistory(
        s: SessionState,
        version: TranscriptFingerprint,
        page: HistoryPage,
        replaceExisting: Boolean = false,
        clearConfirmedOnEmpty: Boolean = false,
    ) {
        if (s.placeholderSid || s.botProfile == null) return
        if (!matchesCurrentOwner(s.botProfile, version.transcriptId, page)) return
        s.applyLatestPage(page, replaceExisting = replaceExisting, clearConfirmedOnEmpty = clearConfirmedOnEmpty)
        onVerifiedRows(s, page)
        if (clearConfirmedOnEmpty && page.messages.isEmpty() && !page.hasMore) {
            onAuthoritativeEmptyHistory(s)
        }
        s.appliedHistory = version
        s.stale = false
        s.sessionId?.takeIf { it.isNotBlank() }?.let { sid ->
            if (s.confirmedRealSid == null) s.confirmedRealSid = sid
        }
    }

    /** 登录或正文归属变化时忽略迟到回包，只有当前归属的 403/404 可以清理本地正文。 */
    suspend fun fetchHistory(
        sid: String,
        offset: Int,
        manual: Boolean = false,
    ): SessionMessagesOutcome =
        fetchHistoryInternal(
            sid = sid,
            offset = offset,
            manual = manual,
            exactPhysical = false,
            expectedGrant = null,
            expectedOwner = null,
            checkExpectedOwner = false,
            stillCurrent = { true },
        )

    /** 手动读取单条指定物理会话的更早一页，不重定向到其他分支，并严格校验最新权限与归属证据。 */
    internal suspend fun fetchExactHistoryPage(
        storedId: String,
        offset: Int,
        expectedGrant: Long,
        expectedOwner: String?,
        manual: Boolean = true,
        stillCurrent: () -> Boolean = { true },
    ): SessionMessagesOutcome {
        if (storedId.isBlank() || offset < 0) {
            return SessionMessagesOutcome.Failure("无法确定读取位置", retryable = false)
        }
        return fetchHistoryInternal(
            sid = storedId,
            offset = offset,
            manual = manual,
            exactPhysical = true,
            expectedGrant = expectedGrant,
            expectedOwner = expectedOwner,
            checkExpectedOwner = true,
            stillCurrent = stillCurrent,
        )
    }

    private suspend fun fetchHistoryInternal(
        sid: String,
        offset: Int,
        manual: Boolean,
        exactPhysical: Boolean,
        expectedGrant: Long?,
        expectedOwner: String?,
        checkExpectedOwner: Boolean,
        stillCurrent: () -> Boolean,
    ): SessionMessagesOutcome {
        // 请求发起时的登录代际：401 回来时若已经重新登录，这个 401 属于旧代际，必须忽略（P1-6）
        val gen = state.authGeneration
        if (!state.logged || authGeneration != gen) throw CancellationException("登录已变化")
        val callerJob = coroutineContext[Job]
        val startUnavailable = unavailableVersion(sid)
        val profile = sid.sessionProfile() ?: return SessionMessagesOutcome.Failure("本地旧记录缺少 Bot 身份", retryable = false)
        if (!canDisplayProfile(profile)) return SessionMessagesOutcome.Failure(REVOKED_BOT_HISTORY_ERROR, false, 403)
        val search = localSearch
        val resolved = if (exactPhysical) sid else (historyEntry(sid)?.storedSessionId ?: sid)
        val read = search.beginHistoryRead(resolved, offset)
        val resolvedVersion = unavailableVersion(resolved)

        fun sameTranscript() =
            if (exactPhysical) {
                resolved == sid && resolved.sessionProfile() == profile
            } else {
                (historyEntry(sid)?.storedSessionId ?: sid) == resolved
            }

        fun changedTranscript() = SessionMessagesOutcome.Failure("会话已压缩续接，请刷新后重试", retryable = true)
        val grant =
            readGrant(profile)
                ?: return SessionMessagesOutcome.Failure("请先确认此 Bot 的访问权限。", false)
        if (expectedGrant != null && grant != expectedGrant) {
            return SessionMessagesOutcome.Failure("此 Bot 的访问权限已变化，请重新选择。", false, 403)
        }
        val capturedOwner = sourceAt(profile)
        if (checkExpectedOwner && capturedOwner != expectedOwner) {
            return SessionMessagesOutcome.Failure("会话归属已变化，请重新选择。", false, 403)
        }
        val authenticated = api.nativeGateway.authenticationGeneration
        val endpoint = api.services.rest("/api/sessions/${resolved.rawSessionId()}/messages", profile = profile)
        val route = api.services.epochFor(endpoint)

        fun currentRead() =
            state.logged &&
                state.authGeneration == gen &&
                authenticated == api.nativeGateway.authenticationGeneration &&
                api.services.epochFor(endpoint) == route &&
                canDisplayProfile(profile) &&
                readGrant(profile) == grant &&
                sourceAt(profile) == capturedOwner &&
                resolved.sessionProfile() == profile &&
                sameTranscript() &&
                unavailableVersion(sid) == startUnavailable &&
                unavailableVersion(resolved) == resolvedVersion &&
                stillCurrent()
        val out =
            api.getSessionMessagesOutcome(resolved.rawSessionId(), profile, PAGE_SIZE, offset) {
                if (!currentRead()) throw ApiException("读取目标已变化。请重新选择。")
                api.services.requireRead(endpoint, manual)
            }
        if (!currentRead()) return changedTranscript()
        if (!state.logged || state.authGeneration != gen) throw CancellationException("登录已变化")
        if (out !is SessionMessagesOutcome.Unauthorized && !sameTranscript()) {
            return changedTranscript()
        }
        when (out) {
            is SessionMessagesOutcome.Unauthorized -> withContext(Dispatchers.Main) { if (currentRead()) onUnauthorized(gen) }
            is SessionMessagesOutcome.Failure -> {
                if (out.httpCode in setOf(403, 404)) {
                    val current =
                        withContext(Dispatchers.Main) {
                            if (gen != state.authGeneration) throw CancellationException("登录已变化")
                            if (!currentRead() ||
                                unavailableVersion(sid) != startUnavailable ||
                                unavailableVersion(resolved) != resolvedVersion
                            ) {
                                return@withContext false
                            }
                            val unavailableKeys = collectUnavailableSessionKeys(state.sessions.values, state.directory, sid)
                            bumpUnavailableVersions(unavailableKeys)
                            transcripts.evictWhere(keepRequest = callerJob) { it in unavailableKeys }
                            for (key in unavailableKeys) {
                                localSearch.forgetSession(state.appScope, key)
                                onSessionUnavailable(key)
                            }
                            for (session in state.sessions.values) {
                                if (unavailableKeys.any(session::matchesSessionKey)) {
                                    session.clearUnavailableHistory()
                                }
                            }
                            true
                        }
                    if (!current) return changedTranscript()
                }
            }
            is SessionMessagesOutcome.Success -> {
                if (state.logged && gen == state.authGeneration) {
                    if (unavailableVersion(sid) != startUnavailable) {
                        return SessionMessagesOutcome.Failure("此会话已不可访问", false, 404)
                    }
                    val activeSearch = localSearch
                    val wire = out.messages.verifiedTranscript(capturedOwner, resolved)
                    val rows = activeSearch.restoreKnownNotices(resolved, wire)
                    if (!canDisplayProfile(profile)) return SessionMessagesOutcome.Failure("此 Bot 已不可访问", false, 403)
                    if (!sameTranscript()) return changedTranscript()
                    if (unavailableVersion(sid) != startUnavailable) {
                        return SessionMessagesOutcome.Failure("此会话已不可访问", false, 404)
                    }
                    if (state.logged && gen == state.authGeneration) {
                        val stillAvailable =
                            withContext(Dispatchers.Main.immediate) {
                                if (state.logged &&
                                    gen == state.authGeneration &&
                                    unavailableVersion(sid) == startUnavailable &&
                                    unavailableVersion(resolved) == resolvedVersion &&
                                    currentRead()
                                ) {
                                    // The GET verified the physical row, not every alias in its lineage.
                                    onSessionAvailable(resolved)
                                    true
                                } else {
                                    false
                                }
                            }
                        if (!stillAvailable) {
                            if (!sameTranscript()) return changedTranscript()
                            return SessionMessagesOutcome.Failure("此会话已不可访问", false, 404)
                        }
                        if (!currentRead()) return changedTranscript()
                        activeSearch.recordHistory(resolved, rows, latestPageHasMore = out.hasMore, read = read)
                        if (!currentRead()) return changedTranscript()
                        return out.copy(messages = rows)
                    }
                }
                throw CancellationException("登录已变化")
            }
        }
        return out
    }

    /** 保留上一页与阅读位置，失败的上翻请求可在同一偏移处重试。 */
    suspend fun loadHistoryPage(
        sid: String,
        offset: Int,
    ): HistoryPage? =
        when (val out = fetchHistory(sid, offset)) {
            is SessionMessagesOutcome.Success -> HistoryPage(out.messages, out.hasMore)
            else -> null
        }

    suspend fun loadHistory(
        sid: String,
        offset: Int,
    ): List<SessionMessage>? = loadHistoryPage(sid, offset)?.messages

    fun requestSessionHistory(
        s: SessionState,
        force: Boolean = false,
        interjection: String? = null,
        manual: Boolean = false,
    ) {
        if (s.botProfile == null || s.placeholderSid) return
        if (!canDisplayProfile(s.botProfile)) {
            clearRevokedProfileHistory(listOf(s), canDisplayProfile)
            return
        }
        val sid = s.historySessionId?.takeIf(String::isNotBlank) ?: return
        val historyKey = profileSessionKey(s.botProfile, sid)
        val version = fingerprint(historyKey)
        val confirming = interjection != null
        if (confirming && (s.replaceHistoryOnNextFetch || s.historyRequest != null || s.live != null)) return
        val checkedMessages = if (confirming) s.messages else null
        val cached = transcripts.peek(version)
        val capturedOwner = sourceAt(s.botProfile)
        val staleCachedOwner = cached != null && !matchesCurrentOwner(s.botProfile, version.transcriptId, cached)
        val staleVisibleOwner =
            s.appliedHistory == version &&
                capturedOwner != null &&
                s.messages.lastOrNull { it.serverId != null }?.matchesArtifactSource(version.transcriptId, capturedOwner) == false
        val effectiveForce = force || s.replaceHistoryOnNextFetch || confirming || staleCachedOwner || staleVisibleOwner
        if (!effectiveForce && s.appliedHistory == version) return
        if (!effectiveForce) {
            cached?.let {
                s.historyRequest = null
                s.historyRetrying = false
                applyHistory(s, version, it)
                return
            }
        }
        if (staleCachedOwner) evictSessions(setOf(version.transcriptId))
        if (!effectiveForce && s.messages.isEmpty() && !s.previewUnavailable) {
            transcripts.peek(historyKey)?.let { stalePage ->
                val previewRows = mapHistory(stalePage.messages)
                if (previewRows.isNotEmpty()) {
                    s.cachedPreview = previewRows
                }
            }
        }
        if (!effectiveForce && s.historyRequest == version) return
        val auth = state.authGeneration
        val epoch = s.historyEpoch
        val token = ++s.historyRequestToken
        val replaceExisting = s.replaceHistoryOnNextFetch
        s.historyRequest = version
        s.historyRetrying = s.messages.isEmpty() || (effectiveForce && !confirming)
        scope.launch {
            try {
                val outcome = transcripts.load(version, effectiveForce, manual)
                val selfClearedUnavailable =
                    outcome is SessionMessagesOutcome.Failure && outcome.httpCode in setOf(403, 404)
                if (auth != state.authGeneration ||
                    state.sessions[s.key] !== s ||
                    s.historyRequestToken != token ||
                    (!selfClearedUnavailable && s.historyEpoch != epoch) ||
                    s.historySessionId != sid ||
                    s.historyRequest != version ||
                    sourceAt(s.botProfile) != capturedOwner ||
                    fingerprint(historyKey) != version
                ) {
                    return@launch
                }
                when (outcome) {
                    is SessionMessagesOutcome.Success -> {
                        if (checkedMessages != null) {
                            if (s.messages !== checkedMessages || s.live != null || s.replaceHistoryOnNextFetch) return@launch
                            val checked = checkedMessages.matchNativeTurns(mapHistory(outcome.messages)).local
                            if (checked === checkedMessages || checked.any { it.localInterjectionOf == interjection }) return@launch
                        }
                        val shouldReplace = replaceExisting || s.replaceHistoryOnNextFetch
                        s.replaceHistoryOnNextFetch = false
                        applyHistory(
                            s,
                            version,
                            HistoryPage(outcome.messages, outcome.hasMore),
                            replaceExisting = shouldReplace,
                            clearConfirmedOnEmpty = effectiveForce && !confirming,
                        )
                    }
                    is SessionMessagesOutcome.Failure ->
                        if (!canDisplayProfile(s.botProfile)) {
                            clearRevokedProfileHistory(listOf(s), canDisplayProfile)
                        } else if (outcome.httpCode in setOf(403, 404)) {
                            s.clearUnavailableHistory()
                            s.historyError = historyErrorMessage(outcome.httpCode, outcome.message)
                        } else if (s.messages.isEmpty() || force) {
                            s.historyError = historyErrorMessage(outcome.httpCode, outcome.message)
                        }
                    is SessionMessagesOutcome.Unauthorized -> Unit
                }
            } finally {
                if (s.historyRequestToken == token) {
                    s.historyRetrying = false
                    s.historyRequest = null
                }
            }
        }
    }

    /**
     * replay.truncated 兜底：拉落库消息。
     * 已有列表是服务器列表的前缀时只补尾部，保留已有 Part 结构（工具块/审批卡）不动；
     * 前缀对不上才整体替换，并按服务端原始记录数与 hasMore 同步恢复分页状态，避免上翻跳过整页或误判到底。
     */
    fun resyncFromServer(s: SessionState) {
        if (s.botProfile == null || s.placeholderSid) return
        val sid = s.historySessionId ?: return
        val gen = state.authGeneration
        val epoch = s.historyEpoch
        val historyKey = profileSessionKey(s.botProfile, sid)
        val startVersion = unavailableVersion(historyKey)
        scope.launch {
            val page = loadHistoryPage(historyKey, 0) ?: return@launch
            if (page.messages.isEmpty()) return@launch
            withContext(Dispatchers.Main) {
                if (gen != state.authGeneration ||
                    state.sessions[s.key] !== s ||
                    s.historyEpoch != epoch ||
                    !canDisplayProfile(s.botProfile) ||
                    s.historySessionId != sid ||
                    s.previewUnavailable ||
                    unavailableVersion(historyKey) != startVersion ||
                    !matchesCurrentOwner(s.botProfile, historyKey, page)
                ) {
                    return@withContext
                }
                val fetched = mapHistory(page.messages)
                val cur = s.messages
                val prefixSame =
                    cur.size <= fetched.size &&
                        cur.indices.all { i ->
                            cur[i].sourceOwner == fetched[i].sourceOwner &&
                                cur[i].sourceHistory == fetched[i].sourceHistory &&
                                sameMessageForStitch(cur[i], fetched[i])
                        }
                s.messages =
                    when {
                        prefixSame -> cur.retainToolOrigins(fetched) + fetched.drop(cur.size)
                        page.hasMore -> fetched.retainToolOrigins(cur)
                        else -> fetched
                    }
                val kept = fetched.mapNotNull { it.serverId }.toSet()
                s.reconcileLiveInput(page.messages.mapNotNull { it.serverId }.toSet() - kept)
                s.forkPreview = emptyList()
                val pageCount = maxOf(page.messages.size, knownServerCount(fetched))
                if (prefixSame) {
                    if (s.serverLoaded < pageCount) s.serverLoaded = pageCount
                } else {
                    s.serverLoaded = pageCount
                }
                s.noMore = !page.hasMore
            }
        }
    }
}
