package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** No cached title, message text or server id is shown by the retry entry. */
internal class HeldConversation(
    val target: SessionState,
    val profile: String,
) {
    private val access = target.accessRevision
    private val historyRevision = target.historyEpoch
    private val owner = target.sessionId
    private val history = target.historySessionId
    private val confirmed = target.confirmedRealSid
    private val destinations = listOfNotNull(owner, history).map { profileSessionKey(profile, it) }.toSet()
    val keys = target.knownSessionKeys()

    private fun sameConversation(state: ChatState): Boolean =
        state.sessions[target.key] === target &&
            target.botProfile == profile &&
            target.sessionId == owner &&
            target.historySessionId == history &&
            target.confirmedRealSid == confirmed &&
            !target.placeholderSid &&
            target.hostedRoomKey == null &&
            target.live?.finished != false &&
            !isExternalChannelSource(target.sourceChannel) &&
            !target.preparingPhonePrompt &&
            target.runJob?.isActive != true

    fun current(state: ChatState): Boolean =
        sameConversation(state) && target.accessRevision == access && target.historyEpoch == historyRevision

    // A visible button may predate a second denial. Capture once at the tap, never after a GET.
    fun atTap(state: ChatState): HeldConversation? =
        when {
            current(state) -> this
            target.previewUnavailable && sameConversation(state) -> HeldConversation(target, profile)
            else -> null
        }

    fun candidates(rows: List<DirectorySession>): List<DirectorySession> =
        rows.filter { row ->
            row.sessionId.sessionProfile() == profile && row.allKnownKeys().any(keys::contains)
        }

    fun matching(rows: List<DirectorySession>): DirectorySession? =
        candidates(rows).singleOrNull()?.takeIf { row ->
            isVerifiedDirectSource(row.source) &&
                row.allKnownKeys().all { it.sessionProfile() == profile } &&
                (row.sessionId in destinations || row.storedSessionId in destinations || row.lineageRootId in destinations)
        }

    val emptyCandidate: String? get() =
        history?.takeIf {
            keys.size == 1 && (target.hasComposerDraft || target.nativePending != null || target.pendingText.isNotBlank())
        }
}

internal fun heldConversations(
    state: ChatState,
    listed: (String) -> Boolean,
    denied: (String, String) -> Boolean,
): List<HeldConversation> {
    if (!state.logged) return emptyList()
    val forkChildKeys = state.knownForkLinks.mapNotNullTo(mutableSetOf()) { it.childSessionId.takeIf(String::isNotBlank) }
    val directory = state.directory.sessions().map { it.normalizedForForks(forkChildKeys) }
    val indirect =
        directory.flatMapTo(mutableSetOf()) { row ->
            val bot = row.sessionId.sessionProfile()
            if (bot != null && row.allKnownKeys().any { denied(bot, it) }) row.allKnownKeys() else emptySet()
        }
    return state.sessions.values.mapNotNull { target ->
        val profile = target.botProfile ?: return@mapNotNull null
        if (target.sessionId.isNullOrBlank() || !listed(profile) || isExternalChannelSource(target.sourceChannel)) {
            return@mapNotNull null
        }
        if (!target.previewUnavailable && target.knownSessionKeys().none { it in indirect || denied(profile, it) }) {
            return@mapNotNull null
        }
        val request = HeldConversation(target, profile)
        if (!request.current(state)) return@mapNotNull null
        val entry = request.matching(directory)
        if (entry == null &&
            !target.hasComposerDraft &&
            target.nativePending == null &&
            target.pendingText.isBlank() &&
            !target.desktopUnconfirmed
        ) {
            return@mapNotNull null
        }
        request
    }
}

internal class CheckedConversation(
    val request: HeldConversation,
    val entry: DirectorySession,
    val verified: Set<String>,
    val page: HistoryPage,
) {
    fun restore(
        state: ChatState,
        available: (String) -> Unit,
        apply: (SessionState, TranscriptFingerprint, HistoryPage) -> Unit,
    ): HeldConversation? {
        if (!request.current(state)) return null
        val local = request.target
        local.pauseLocalDispatch()
        verified.forEach(available)
        local.useDirectoryTranscript(entry.storedSessionId.rawSessionId())
        local.sourceChannel = entry.source
        local.title = entry.title
        local.writePolicy =
            resolveSessionWritePolicy(
                local,
                SessionIdentityIndex.from(SessionDirectory(stored = listOf(entry)), forkLinks = state.knownForkLinks),
                emptyMap(),
            )
        local.historyEpoch++
        local.historyRequestToken++
        local.historyRequest = null
        local.historyRetrying = false
        apply(local, entry.transcriptFingerprint(), page)
        return HeldConversation(local, request.profile)
    }
}

/** Direct GETs bypass both the transcript cache and its live-to-stored redirect. An alias never
 * grants another id. Do not publish even the first page until every necessary response agrees. */
internal suspend fun checkConversationRows(
    request: HeldConversation,
    entry: DirectorySession,
    denied: (String) -> Boolean,
    current: () -> Boolean,
    read: suspend (String, Int) -> SessionMessagesOutcome,
): CheckedConversation? {
    if (request.matching(listOf(entry)) == null || !current()) return null
    val ids = request.keys + entry.allKnownKeys().filter(denied) + entry.sessionId + entry.storedSessionId
    val verified = linkedSetOf<String>()
    var page: HistoryPage? = null
    for (key in (ids - entry.storedSessionId) + entry.storedSessionId) {
        if (key.sessionProfile() != request.profile || !current()) return null
        val latest = key == entry.storedSessionId
        val result = read(key.rawSessionId(), if (latest) PAGE_SIZE else 1)
        currentCoroutineContext().ensureActive()
        if (!current()) return null
        when (result) {
            SessionMessagesOutcome.Unauthorized -> throw ApiException("请重新登录", 401)
            is SessionMessagesOutcome.Failure -> return null
            is SessionMessagesOutcome.Success -> {
                verified += key
                if (latest) page = HistoryPage(result.messages, result.hasMore)
            }
        }
    }
    return CheckedConversation(request, entry, verified, page ?: return null)
}

/** Only the explicit tap can run this. No mutation, attach, prompt or queue RPCs. */
internal suspend fun recheckConversations(
    held: List<HeldConversation>,
    state: ChatState,
    api: Api,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    history: SessionHistoryLoader,
    unavailable: (String) -> Unit,
    deniedDirectory: (String) -> Unit,
    unauthorized: (Int) -> Unit,
): List<HeldConversation> {
    val auth = state.authGeneration
    val gateway = api.nativeGateway
    val login = gateway.authenticationGeneration

    val directory = api.services
    val service = directory.rest("/api/sessions")
    val route = directory.epochFor(service)

    fun signedIn() =
        state.logged &&
            auth == state.authGeneration &&
            login == gateway.authenticationGeneration &&
            api.services === directory &&
            directory.epochFor(service) == route
    if (!signedIn()) return emptyList()
    val requested = held.mapNotNull { it.atTap(state) }
    if (requested.isEmpty()) return emptyList()
    val groups = requested.groupBy { it.profile }
    val grants = groups.keys.associateWith(profiles::avatarGrant)
    val owners = groups.keys.associateWith(history::sourceAt)
    val revisions = requested.associateWith { sprint.captureSessionRecheck(it.profile, it.keys) }
    val recovered = mutableListOf<HeldConversation>()
    try {
        profiles.freshDirectory()
        for ((bot, requests) in groups) {
            val grant = grants[bot] ?: continue
            val listed = sprint.captureSessionRecheck(bot, emptySet())
            val capturedOwner = owners[bot]

            fun authorized() =
                signedIn() &&
                    profiles.directoryVerified &&
                    profiles.avatarGrant(bot) == grant &&
                    history.sourceAt(bot) == capturedOwner &&
                    !sprint.isDirectoryDenied(bot) &&
                    listed()
            if (!authorized()) continue
            val forkChildKeys = state.knownForkLinks.mapNotNullTo(mutableSetOf()) { it.childSessionId.takeIf(String::isNotBlank) }
            val cachedRows = state.directory.sessions().map { it.normalizedForForks(forkChildKeys) }
            val snapshots = requests.associateWith { it.candidates(cachedRows) }
            val response =
                api.loadHistoryDirectory(bot, DirectoryArchivedMode.INCLUDE, forkChildKeys = forkChildKeys) {
                    if (!authorized()) throw ApiException("授权已变化。请重新核对。", 412)
                    directory.requireRead(directory.rest("/api/sessions", profile = bot), manual = true)
                }
            if (!authorized()) continue
            val rows =
                response.page.getOrElse { error ->
                    if (error is ApiException && error.httpCode == 401) throw error
                    if (error is ApiException && error.httpCode == 403) deniedDirectory(bot)
                    return@getOrElse emptyList()
                }
            if (response.page.isFailure || response.missingStore) continue
            for (request in requests) {
                val stillOwned = revisions.getValue(request)
                if (!authorized() || !stillOwned() || !request.current(state)) continue
                val entry =
                    request.matching(rows) ?: request.emptyCandidate
                        ?.takeIf {
                            rows.none { row -> row.allKnownKeys().any(request.keys::contains) }
                        }?.let { id ->
                            try {
                                api.emptySessionForRecheck(bot, id) {
                                    if (!authorized() || !stillOwned() || !request.current(state)) {
                                        throw ApiException("会话已变化。请重新核对。", 412)
                                    }
                                    directory.requireRead(directory.rest("/api/sessions/$id", profile = bot), manual = true)
                                }
                            } catch (failure: ApiException) {
                                if (failure.httpCode == 401) throw failure
                                if (authorized() && stillOwned() && request.current(state) && failure.httpCode in setOf(403, 404)) {
                                    unavailable(profileSessionKey(bot, id))
                                }
                                null
                            }
                        } ?: continue
                val fence = sprint.captureSessionRecheck(bot, request.keys + entry.allKnownKeys())

                fun valid(): Boolean {
                    if (!authorized() || !stillOwned() || !fence() || !request.current(state)) return false
                    val latest = request.candidates(state.directory.sessions().map { it.normalizedForForks(forkChildKeys) })
                    return latest == snapshots[request] || latest.singleOrNull() == entry
                }
                val checked =
                    checkConversationRows(
                        request,
                        entry,
                        { sprint.isPhysicalSessionDenied(bot, it) },
                        ::valid,
                    ) { id, limit ->
                        val result =
                            api.getSessionMessagesOutcome(id, bot, limit) {
                                if (!valid()) throw ApiException("会话已变化。请重新核对。", 412)
                                directory.requireRead(directory.rest("/api/sessions/$id/messages", profile = bot), manual = true)
                            }
                        if (valid() && result is SessionMessagesOutcome.Failure && result.httpCode in setOf(403, 404)) {
                            unavailable(profileSessionKey(bot, id))
                        }
                        if (result is SessionMessagesOutcome.Success && valid()) {
                            result.copy(messages = result.messages.verifiedTranscript(capturedOwner, profileSessionKey(bot, id)))
                        } else {
                            result
                        }
                    } ?: continue
                if (!valid()) continue
                history.restoreChecked(checked)?.let(recovered::add)
            }
        }
    } catch (cancel: CancellationException) {
        currentCoroutineContext().ensureActive()
    } catch (error: Exception) {
        if (signedIn() && error is ApiException && error.httpCode == 401) unauthorized(auth)
    }
    return recovered.takeIf { signedIn() }.orEmpty()
}
