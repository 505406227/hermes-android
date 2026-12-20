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

internal fun DirectorySession.findLocal(sessions: Collection<SessionState>): SessionState? =
    sessions.firstOrNull { !it.placeholderSid && it.botProfile == sessionId.sessionProfile() && it.sessionId == sessionId.rawSessionId() }
        ?: sessions.singleOrNull { session ->
            !session.placeholderSid &&
                session.botProfile == sessionId.sessionProfile() &&
                (
                    session.sessionId?.let { profileSessionKey(session.botProfile, it) in aliases } == true ||
                        session.storedSessionId?.let { profileSessionKey(session.botProfile, it) in aliases } == true
                )
        }

internal fun DirectorySession.activityIn(states: Map<String, NativeSessionActivity>): NativeSessionActivity? =
    states[sessionId] ?: states[storedSessionId] ?: aliases.mapNotNull(states::get).singleOrNull()

internal const val RUNNING_LABEL = "运行中"

internal fun NativeSessionActivity?.directoryStatus(): String? =
    when (this) {
        NativeSessionActivity.Starting, NativeSessionActivity.Working -> RUNNING_LABEL
        NativeSessionActivity.Waiting -> "待输入"
        NativeSessionActivity.Idle, null -> null
    }

internal fun SessionState.directoryStatus(activity: NativeSessionActivity? = null): String? {
    val turn = live
    val activeTurn = turn?.takeUnless { it.finished }
    return when {
        activity == NativeSessionActivity.Waiting || activeTurn?.isWaitingForDirectoryInput() == true -> "待输入"
        activeTurn?.native?.recoveryAction != null -> "待恢复"
        activeTurn != null || activity == NativeSessionActivity.Starting || activity == NativeSessionActivity.Working -> RUNNING_LABEL
        nativePending != null || observedNative != null -> "待恢复"
        turn?.endedStatus == "failed" || lastDirectoryMessageFailed() -> "失败"
        historyError != null -> "加载失败"
        directoryViewOnly -> "仅查看"
        else -> null
    }
}

private fun LiveTurn.isWaitingForDirectoryInput(): Boolean =
    waitingApproval ||
        parts.any { part ->
            when (part) {
                is Part.Approval -> part.resolved == null
                is Part.Clarify -> part.resolved == null
                else -> false
            }
        }

internal fun SessionState.lastDirectoryMessageFailed(): Boolean =
    messages.lastOrNull()?.let { message ->
        message.role == "assistant" &&
            (message.nativeFailure?.superseded == false || message.parts.any { it is Part.Error && !it.retryable })
    } == true

internal fun SessionState.canSubmitInDirectory(): Boolean =
    !directoryOpening && !directoryNeedsAttach && !directoryViewOnly && observedNative == null

internal fun SessionState.useDirectoryTranscript(id: String) {
    if (historySessionId != id) {
        cachedPreview = emptyList()
        previewUnavailable = false
        awaitingEarlierReply = false
        noMore = false
        serverLoaded = 0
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
        replacedDesktopRow = localSessionSlot(botProfile, previous, placeholderSid) to previousStored
    }
    // Canonical session.resume may repeat the WS owner as stored_session_id after a reset.
    val repeatsOwner = attached.contract == NativeChatContract.SessionAuthority && attached.storedSessionId == attached.sessionId
    useDirectoryTranscript(if (repeatsOwner) storedSessionId ?: attached.storedSessionId else attached.storedSessionId)
    sessionId = attached.resumeSessionId
}

/** Older local Desktop rows kept the previous runtime id in sid and the durable id in historySid. */
internal fun SessionState.resumeSessionId(contract: NativeChatContract): String? =
    if (contract == NativeChatContract.PlainDesktop) storedSessionId ?: sessionId else sessionId

internal fun SessionState.useDirectoryAttachment(attached: NativeAttachment) {
    useNativeAttachmentIdentity(attached)
    directoryNeedsAttach = false
    val knownDirect = !sourceChannel.isNullOrBlank() && !isExternalChannelSource(sourceChannel)
    if (knownDirect || routineContinuationUnlocked) {
        directoryViewOnly = false
    }
    directoryOpening = false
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
                    row.directorySession(profile, archivedMode, includeExternalSources)?.let(sessions::putRecent)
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

internal fun MutableMap<String, DirectorySession>.putRecent(session: DirectorySession) {
    this[session.lineageRootId] = this[session.lineageRootId]?.mergeDuplicate(session) ?: session
}

private fun DirectorySession.mergeDuplicate(other: DirectorySession): DirectorySession {
    val newest =
        when {
            storedSessionId != other.storedSessionId && storedSessionId in other.aliases && other.storedSessionId !in aliases -> other
            storedSessionId != other.storedSessionId && other.storedSessionId in aliases && storedSessionId !in other.aliases -> this
            mostRecentDirectorySession.compare(this, other) <= 0 -> this
            else -> other
        }
    return newest.copy(
        aliases =
            aliases +
                other.aliases +
                setOf(sessionId, storedSessionId, lineageRootId, other.sessionId, other.storedSessionId, other.lineageRootId),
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
    val compressionRoot = profileSessionKey(profile, nativeText("_lineage_root_id").ifBlank { rawId })
    val startedAt = directoryTime("started_at") ?: 0L
    val lastActiveAt = directoryTime("last_active") ?: startedAt.takeIf { it > 0L } ?: return null
    return DirectorySession(
        sessionId = id,
        aliases = setOf(id, compressionRoot),
        title = title,
        startedAt = startedAt,
        running = false,
        lastActiveAt = lastActiveAt,
        storedSessionId = id,
        lineageRootId = compressionRoot,
        messageCount = messageCount,
        pinned = isPinned,
        archived = isArchived,
        source = source,
        projectId = (opt("project_id") as? String)?.takeIf { it.isEmpty() || ProjectMembership.validId(it) },
    )
}

internal fun JSONObject.directoryFlag(key: String): Boolean = optBoolean(key) || optInt(key, 0) == 1

internal fun JSONObject.directoryTime(key: String): Long? =
    (opt(key) as? Number)
        ?.toDouble()
        ?.takeIf { it.isFinite() && it > 0 && it < Long.MAX_VALUE / 1000.0 }
        ?.let { (it * 1000).toLong() }

internal fun invalidDirectory() = ApiException("会话列表格式不对", retryable = true)
