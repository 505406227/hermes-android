package app.hermes.android

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal const val DIRECTORY_LIMIT = 40

internal val directDirectorySources = setOf("local", "desktop", "cli", "tui", "gui", "gateway", "codex")

internal enum class DirectoryArchivedMode(
    val wire: String,
) {
    EXCLUDE("exclude"),
    ONLY("only"),
    INCLUDE("include"),
}

internal data class DirectorySession(
    val sessionId: String,
    val aliases: Set<String>,
    val title: String,
    val startedAt: Long,
    val running: Boolean,
    val lastActiveAt: Long = startedAt,
    val storedSessionId: String = sessionId,
    val lineageRootId: String = sessionId,
    val messageCount: Int = 0,
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val source: String = "cli",
    val projectId: String? = null,
    val unread: Boolean? = null,
    val branchedFrom: String? = null,
    val resetFrom: String? = null,
    val forkAfterRowId: Long? = null,
    val firstBranchMessage: String? = null,
    // The listing can carry intermediate compression segments absent from a tip detail GET.
    // Keep them out of history routing: they are only part of the destructive review scope.
    val deletionLineage: Set<String> = emptySet(),
) {
    val isExternalChannel: Boolean
        get() = source.isNotBlank() && source.trim().lowercase() !in directDirectorySources

    val isUnknownSource: Boolean
        get() = source.isBlank()
}

internal fun DirectorySession.allKnownKeys(): Set<String> =
    buildSet {
        if (sessionId.isNotBlank()) add(sessionId)
        if (storedSessionId.isNotBlank()) add(storedSessionId)
        if (lineageRootId.isNotBlank()) add(lineageRootId)
        aliases.forEach { if (it.isNotBlank()) add(it) }
    }

internal fun DirectorySession.findLocal(
    sessions: Collection<SessionState>,
    forkLinks: Collection<SessionForkLink> = emptyList(),
): SessionState? =
    SessionIdentityIndex
        .from(SessionDirectory(stored = listOf(this)), forkLinks = forkLinks)
        .findLocalSession(this, sessions)

internal fun DirectorySession.activityIn(
    states: Map<String, NativeSessionActivity>,
    forkChildKeys: Set<String> = emptySet(),
): NativeSessionActivity? =
    if (isRealFork(forkChildKeys)) {
        states[sessionId] ?: states[storedSessionId]
    } else {
        states[sessionId]
            ?: states[storedSessionId]
            ?: aliases.filterNot { it in forkChildKeys }.mapNotNull(states::get).singleOrNull()
    }

/** Directory activity may warm authorized transcripts, never resume a session or create a local turn. */
internal fun SessionDirectory.previewCandidates(
    visible: List<DirectorySession>,
    forkChildKeys: Set<String> = emptySet(),
    permitted: (DirectorySession) -> Boolean,
): List<DirectorySession> {
    val ids = visible.mapTo(mutableSetOf()) { it.storedSessionId }
    val rows = sessions().filter(permitted)
    val first = if (ids.isEmpty()) rows.take(6) else rows.filter { it.storedSessionId in ids }
    val active =
        rows.filter { row ->
            !row.isExternalChannel &&
                !row.isUnknownSource &&
                row.activityIn(activities, forkChildKeys)?.let { it != NativeSessionActivity.Idle } == true
        }
    return (first + active).distinctBy { it.storedSessionId }
}

internal const val RUNNING_LABEL = "思考中"

internal fun NativeSessionActivity?.displayStatus(): SessionDisplayStatus =
    when (this) {
        NativeSessionActivity.Starting, NativeSessionActivity.Working -> SessionDisplayStatus.Thinking
        NativeSessionActivity.Waiting -> SessionDisplayStatus.NeedsConfirmation
        NativeSessionActivity.Idle, null -> SessionDisplayStatus.Idle
    }

internal fun NativeSessionActivity?.directoryStatus(): String? = displayStatus().label

internal fun SessionState.displayStatus(
    activity: NativeSessionActivity? = null,
    hasPendingApproval: Boolean = false,
): SessionDisplayStatus {
    val turn = live
    val activeTurn = turn?.takeUnless { it.finished }
    val recovery = activeTurn?.native?.recoveryAction
    return when {
        hasPendingApproval || activity == NativeSessionActivity.Waiting || activeTurn?.isWaitingForDirectoryInput() == true ->
            SessionDisplayStatus.NeedsConfirmation
        recovery == NativeRecoveryAction.BeforeAdmission -> SessionDisplayStatus.Unsent
        recovery == NativeRecoveryAction.RetryMessage -> SessionDisplayStatus.Unconfirmed
        recovery == NativeRecoveryAction.Reconnect -> SessionDisplayStatus.Syncing
        activeTurn != null || activity == NativeSessionActivity.Starting || activity == NativeSessionActivity.Working ->
            SessionDisplayStatus.Thinking
        nativePending != null && !nativePending!!.hasSubmissionRisk -> SessionDisplayStatus.Unsent
        nativePending?.hasSubmissionRisk == true ||
            observedNative != null ||
            attachmentState == AttachmentState.Attaching -> SessionDisplayStatus.Syncing
        turn?.endedStatus == "failed" || lastDirectoryMessageFailed() -> SessionDisplayStatus.Failed
        historyError != null -> SessionDisplayStatus.Syncing
        writePolicy.isReadOnly -> SessionDisplayStatus.ReadOnly
        else -> SessionDisplayStatus.Idle
    }
}

internal fun SessionState.directoryStatus(activity: NativeSessionActivity? = null): String? = displayStatus(activity).label

private fun LiveTurn.isWaitingForDirectoryInput(): Boolean = waitingApproval || hasOpenApproval || hasOpenClarification

internal fun SessionState.lastDirectoryMessageFailed(): Boolean =
    messages.lastOrNull()?.let { message ->
        message.role == "assistant" &&
            (message.nativeFailure?.superseded == false || message.parts.any { it is Part.Error && !it.retryable })
    } == true

internal fun SessionState.canSubmitInDirectory(): Boolean =
    attachmentState != AttachmentState.Attaching &&
        attachmentState != AttachmentState.Unattachable &&
        writePolicy.canWrite &&
        !(observedNative != null && live != null && !live!!.finished)

internal fun SessionState.useDirectoryTranscript(id: String) {
    val previous = historySessionId
    if (previous != id) {
        if (!previous.isNullOrBlank()) {
            // 物理记录已切换。旧行号、工具和阅读位置只属于原记录，保留尚未确认的本地输入。
            messages =
                messages.filter { row ->
                    row.role == "user" &&
                        row.serverId == null &&
                        (row.localSubmissionId != null || row.localInterjectionOf != null) &&
                        row.sourceHistory == null &&
                        row.sourceOwner == null
                }
            forkPreview = emptyList()
            sentReferences.clear()
            readingPosition = null
            historyError = null
            historyEpoch++
        }
        cachedPreview = emptyList()
        previewUnavailable = false
        awaitingEarlierReply = false
        historyRequestToken++
        historyRequest = null
        historyRetrying = false
        appliedHistory = null
        resetHistoryPaginationState()
    }
    storedSessionId = id
}

internal fun SessionState.useNativeAttachmentIdentity(attached: NativeAttachment) {
    val previous = sessionId
    val previousStored = storedSessionId
    if (attached.contract == NativeChatContract.PlainDesktop &&
        previous != null &&
        previousStored != null &&
        previous != attached.resumeSessionId
    ) {
        // Promote to replacedDesktopRow only after bindDraft commits the draft move.
        pendingReplacedDesktopRow = localSessionSlot(botProfile, previous, placeholderSid) to previousStored
    }
    // Canonical session.resume may repeat the WS owner as stored_session_id after a reset.
    val repeatsOwner = attached.contract == NativeChatContract.SessionAuthority && attached.storedSessionId == attached.sessionId
    useDirectoryTranscript(if (repeatsOwner) storedSessionId ?: attached.storedSessionId else attached.storedSessionId)
    sessionId = attached.resumeSessionId
    attachmentState = AttachmentState.Attached
}

/** Older local Desktop rows kept the previous runtime id in sid and the durable id in historySid. */
internal fun SessionState.resumeSessionId(contract: NativeChatContract): String? =
    if (contract == NativeChatContract.PlainDesktop) storedSessionId ?: sessionId else sessionId

internal fun SessionState.useDirectoryAttachment(attached: NativeAttachment) {
    useNativeAttachmentIdentity(attached)
    attachmentState = AttachmentState.Attached
    val knownDirect = !sourceChannel.isNullOrBlank() && !isExternalChannelSource(sourceChannel)
    if ((knownDirect || routineContinuationUnlocked) && writePolicy != SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)) {
        writePolicy = SessionWritePolicy.Writable
    }
    placeholderSid = false
    stale = false
}

internal data class SessionDirectory(
    val stored: List<DirectorySession>? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val manualRefreshing: Boolean = false,
    val checkedThrough: Long = 0L,
    val activities: Map<String, NativeSessionActivity> = emptyMap(),
    val failedProfiles: Set<String> = emptySet(),
) {
    val hasResult: Boolean
        get() = stored != null

    fun sessions(): List<DirectorySession> = stored.orEmpty()

    fun afterRefresh(
        result: DirectoryResponse,
        reportError: Boolean = true,
    ): SessionDirectory =
        copy(
            stored = result.page.getOrNull() ?: stored,
            error =
                when {
                    result.error() == null -> null
                    reportError -> "会话列表未能完整加载，可下拉重试"
                    else -> error
                },
        )
}

internal data class DirectoryResponse(
    val page: Result<List<DirectorySession>>,
    val missingStore: Boolean = false,
) {
    fun error(): Throwable? = page.exceptionOrNull()
}

internal val mostRecentDirectorySession =
    compareByDescending<DirectorySession> { it.lastActiveAt }
        .thenByDescending { it.startedAt }
        .thenByDescending { it.storedSessionId }

internal suspend fun loadRecentDirectory(
    profile: String,
    archivedMode: DirectoryArchivedMode = DirectoryArchivedMode.EXCLUDE,
    includeExternalSources: Boolean = false,
    preview: (List<DirectorySession>) -> Unit = {},
    forkChildKeys: Set<String> = emptySet(),
    requestPage: suspend (offset: Int) -> JSONObject,
): DirectoryResponse =
    try {
        val sessions = LinkedHashMap<String, DirectorySession>()
        var offset = 0
        var initialTotal: Int? = null
        var previousWindow = emptyList<String>()
        do {
            val page = requestPage(offset)
            val rows = page.optJSONArray("sessions") ?: throw invalidDirectory()
            val total = page.pageInt("total") ?: throw invalidDirectory()
            if (page.pageInt("offset") != offset || page.pageInt("limit") != DIRECTORY_LIMIT) throw invalidDirectory()
            if (page.optJSONObject("storage")?.nativeText(profile) == "corrupt") throw invalidDirectory()
            val end = minOf(initialTotal ?: total, total)
            initialTotal = end
            val count = minOf(rows.length(), DIRECTORY_LIMIT)
            val window = ArrayList<String>(count)
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: throw invalidDirectory()
                if ((profile == "current" || row.has("profile")) && row.nativeText("profile") != profile) throw invalidDirectory()
                val id = row.nativeText("id").takeIf(String::isNotBlank) ?: throw invalidDirectory()
                if (index < count) window.add(id)
                // Dashboard may append pinned sessions after the recency window.
                if (index < count || row.directoryFlag("pinned")) {
                    row.directorySession(profile, archivedMode, includeExternalSources)?.let { entry ->
                        sessions.putRecent(entry, forkChildKeys)
                    }
                }
            }
            if (offset.toLong() + count >= end) break
            if (window.isEmpty() || window == previousWindow) throw invalidDirectory()
            if (offset == 0) preview(sessions.values.sortedWith(mostRecentDirectorySession))
            previousWindow = window
            offset += count
        } while (true)
        DirectoryResponse(Result.success(sessions.values.sortedWith(mostRecentDirectorySession)))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        DirectoryResponse(Result.failure(failure))
    }

internal fun DirectorySession.normalizedForForks(forkChildKeys: Set<String>): DirectorySession =
    if (isRealFork(forkChildKeys)) {
        copy(
            aliases = setOf(sessionId, storedSessionId).filterTo(linkedSetOf()) { it.isNotBlank() },
            lineageRootId = storedSessionId,
        )
    } else if (forkChildKeys.isNotEmpty() && aliases.any { it in forkChildKeys }) {
        copy(aliases = aliases.filterNotTo(linkedSetOf()) { it in forkChildKeys })
    } else {
        this
    }

internal fun MutableMap<String, DirectorySession>.putRecent(
    session: DirectorySession,
    forkChildKeys: Set<String> = emptySet(),
) {
    val normalized = session.normalizedForForks(forkChildKeys)
    val bucketKey =
        if (normalized.isRealFork(forkChildKeys)) {
            "fork:${normalized.storedSessionId}"
        } else {
            "lineage:${normalized.lineageRootId}"
        }
    this[bucketKey] = this[bucketKey]?.mergeDuplicate(normalized, forkChildKeys) ?: normalized
}

private fun DirectorySession.mergeDuplicate(
    other: DirectorySession,
    forkChildKeys: Set<String> = emptySet(),
): DirectorySession {
    val newest =
        when {
            storedSessionId != other.storedSessionId && storedSessionId in other.aliases && other.storedSessionId !in aliases -> other
            storedSessionId != other.storedSessionId && other.storedSessionId in aliases && storedSessionId !in other.aliases -> this
            mostRecentDirectorySession.compare(this, other) <= 0 -> this
            else -> other
        }
    val mergedAliases =
        if (newest.isRealFork(forkChildKeys)) {
            setOf(newest.sessionId, newest.storedSessionId)
        } else {
            aliases +
                other.aliases +
                setOf(sessionId, storedSessionId, lineageRootId, other.sessionId, other.storedSessionId, other.lineageRootId)
        }
    return newest.copy(
        aliases = mergedAliases,
        deletionLineage = deletionLineage + other.deletionLineage,
        lastActiveAt = maxOf(lastActiveAt, other.lastActiveAt),
        pinned = pinned || other.pinned,
    )
}

/** Return null when one physical row cannot account for a projected directory entry. */
internal fun JSONObject.changedDirectoryEntry(
    profile: String,
    prior: DirectorySession,
    includeExternalSources: Boolean,
): DirectorySession? {
    if (opt("profile") != profile || opt("id") != prior.storedSessionId.rawSessionId()) return null
    if (prior.storedSessionId != prior.lineageRootId || prior.allKnownKeys().size != 1) return null
    if (nativeText("parent_session_id").isNotBlank() || nativeText("_lineage_root_id").isNotBlank()) return null
    if ((optJSONArray("_lineage_ids")?.length() ?: 0) > 1 || nativeText("source") != prior.source) return null
    if (listOf("archived", "hidden", "pinned").any { key -> opt(key) !in listOf(true, false, 0, 1) }) return null
    if (!has("project_id") && prior.projectId != null) return null
    if (has("project_id") && ProjectMembership.stored(this) == null) return null
    if (nativeText("title").isBlank() && !has("preview")) return null
    val entry = directorySession(profile, DirectoryArchivedMode.INCLUDE, includeExternalSources) ?: return null
    return entry.takeIf { it.storedSessionId == prior.storedSessionId && it.startedAt > 0L }
}

internal fun JSONObject.directorySession(
    profile: String,
    archivedMode: DirectoryArchivedMode = DirectoryArchivedMode.EXCLUDE,
    includeExternalSources: Boolean = false,
    allowEmpty: Boolean = false,
): DirectorySession? {
    // The dashboard preview is the first eligible user message, not the latest reply.
    val title = nativeText("title").trim().withoutUploadTitle().ifBlank { nativeOpeningTitle(nativeText("preview")).ifBlank { "新会话" } }
    val messageCount = optInt("message_count")
    val source = nativeText("source")
    val isArchived = directoryFlag("archived")
    val isPinned = directoryFlag("pinned")
    val sourceAllowed = if (includeExternalSources) source.isNotBlank() else source.trim().lowercase() in directDirectorySources
    val archivedAllowed =
        when (archivedMode) {
            DirectoryArchivedMode.EXCLUDE -> !isArchived
            DirectoryArchivedMode.ONLY -> isArchived
            DirectoryArchivedMode.INCLUDE -> true
        }
    if (!sourceAllowed ||
        !archivedAllowed ||
        (messageCount <= 0 && !(allowEmpty && pageInt("message_count") == 0)) ||
        directoryFlag("hidden") ||
        directoryFlag("is_internal_child")
    ) {
        return null
    }
    val rawId = nativeText("id")
    val id = profileSessionKey(profile, rawId)
    val branchedFrom = nativeText("_branched_from").takeIf { validatePhysicalSessionIdForMutation(it) == null }
    val forkAfterRowId = nativeInteger("_fork_after_row_id")?.takeIf { it > 0L }
    val isFork = branchedFrom != null || forkAfterRowId != null
    val deletionLineage = directoryDeletionLineage(profile, rawId)
    val rawRoot = nativeText("_lineage_root_id").ifBlank { rawId }
    val compressionRoot = profileSessionKey(profile, if (isFork) rawId else rawRoot)
    val aliases = if (isFork) setOf(id) else setOf(id, compressionRoot)
    val startedAt = directoryTime("started_at") ?: 0L
    val lastActiveAt = directoryTime("last_active") ?: startedAt.takeIf { it > 0L } ?: return null
    return DirectorySession(
        sessionId = id,
        aliases = aliases,
        deletionLineage = deletionLineage,
        title = title,
        startedAt = startedAt,
        running = false,
        lastActiveAt = lastActiveAt,
        storedSessionId = id,
        lineageRootId = compressionRoot,
        messageCount = messageCount,
        pinned = isPinned,
        archived = isArchived,
        unread = sessionFlag("unread"),
        branchedFrom = branchedFrom,
        resetFrom = nativeText("_reset_from").takeIf(String::isNotBlank),
        forkAfterRowId = forkAfterRowId,
        firstBranchMessage = (opt("first_branch_message") as? String)?.let(::imageCaption)?.take(120),
        source = source,
        projectId = (opt("project_id") as? String)?.takeIf { it.isEmpty() || ProjectMembership.validId(it) },
    )
}

private fun JSONObject.directoryDeletionLineage(
    profile: String,
    representative: String,
): Set<String> {
    val entries = optJSONArray("_lineage_ids") ?: return emptySet()
    if (opt("profile") != profile || opt("id") != representative) return emptySet()
    val ids = mutableSetOf<String>()
    for (index in 0 until entries.length()) {
        val id = entries.opt(index) as? String ?: return emptySet()
        if (validatePhysicalSessionIdForMutation(id) != null || !ids.add(id)) return emptySet()
    }
    if (representative !in ids) return emptySet()
    if (!isNull("_lineage_root_id") && (opt("_lineage_root_id") as? String) !in ids) return emptySet()
    return ids.mapTo(mutableSetOf()) { profileSessionKey(profile, it) }
}

internal fun JSONObject.sessionFlag(key: String): Boolean? =
    when (val value = opt(key)) {
        is Boolean -> value
        1, 1L -> true
        0, 0L -> false
        else -> null
    }

internal fun JSONObject.directoryFlag(key: String): Boolean = optBoolean(key) || optInt(key, 0) == 1

internal fun JSONObject.directoryTime(key: String): Long? =
    (opt(key) as? Number)
        ?.toDouble()
        ?.takeIf { it.isFinite() && it > 0 && it < Long.MAX_VALUE / 1000.0 }
        ?.let { (it * 1000).toLong() }

internal fun invalidDirectory() = ApiException("会话列表格式不对", retryable = true)
