package app.hermes.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit

internal const val UNREAD_WRITE_GUARD_MS = 10_000L

internal enum class SessionBatchAction(
    val label: String,
    val reversible: Boolean,
    val requiresConfirmation: Boolean,
) {
    ARCHIVE("归档", reversible = true, requiresConfirmation = false),
    UNARCHIVE("取消归档", reversible = true, requiresConfirmation = false),
    PIN("置顶", reversible = true, requiresConfirmation = false),
    UNPIN("取消置顶", reversible = true, requiresConfirmation = false),
    MARK_READ("标为已读", reversible = true, requiresConfirmation = false),
    MARK_UNREAD("标为未读", reversible = true, requiresConfirmation = false),
    DELETE("删除", reversible = false, requiresConfirmation = true),
}

@Immutable
internal data class SessionFlagsSnapshot(
    val sessionId: String,
    val profile: String,
    val archived: Boolean = false,
    val pinned: Boolean = false,
    val unread: Boolean = false,
)

@Immutable
internal data class SessionSidebarPatch(
    val archived: Boolean? = null,
    val pinned: Boolean? = null,
    val unread: Boolean? = null,
    val title: String? = null,
) {
    val isEmpty: Boolean
        get() = archived == null && pinned == null && unread == null && title == null

    fun toJsonBody(
        profile: String?,
        requestId: String,
    ): JSONObject =
        JSONObject().apply {
            val cleanProfile = profile?.trim()?.takeIf(String::isNotEmpty)
            if (cleanProfile != null) put("profile", cleanProfile)
            if (requestId.isNotBlank()) put("request_id", requestId)
            archived?.let { put("archived", it) }
            pinned?.let { put("pinned", it) }
            unread?.let { put("unread", it) }
            title?.let { put("title", it) }
        }
}

internal sealed interface SessionDeleteOutcome {
    data object Deleted : SessionDeleteOutcome

    data object AlreadyAbsent : SessionDeleteOutcome

    data object PinnedProtected : SessionDeleteOutcome
}

internal interface SessionOrganizationGateway {
    suspend fun patchSession(
        sessionId: String,
        profile: String?,
        patch: SessionSidebarPatch,
        requestId: String,
    )

    suspend fun deleteSession(
        sessionId: String,
        profile: String?,
        keepPinned: Boolean,
        requestId: String,
    ): SessionDeleteOutcome
}

/**
 * Hardened HTTP client for upstream `PATCH /api/sessions/{session_id}` and
 * `DELETE /api/sessions/{session_id}` (`hermes_cli/web_routers/sessions.py:1242,1324`).
 * Enforces `OneShotRequestBody`, `NativeWriteGuard`, `retryOnConnectionFailure(false)`,
 * idempotent `request_id`, 404 already-absent delete handling, and 409 `session_pinned` detection.
 */
internal class SessionBatchHttpClient(
    private val base: HttpUrl,
    client: OkHttpClient,
    private val identity: () -> NativeAccountIdentity?,
    private val generation: () -> Long = { 0L },
) : SessionOrganizationGateway {
    private val writeHttp =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

    override suspend fun patchSession(
        sessionId: String,
        profile: String?,
        patch: SessionSidebarPatch,
        requestId: String,
    ) {
        if (patch.isEmpty) return
        val owner = identity() ?: throw ApiException("请重新登录", 401)
        val gen = generation()
        val cleanSid = validateSessionSegment(sessionId)
        val cleanProfile = validateProfile(profile)
        val url =
            requireNotNull(base.resolve("/api/sessions"))
                .newBuilder()
                .addPathSegment(cleanSid)
                .build()
        val payloadBytes = patch.toJsonBody(cleanProfile, requestId).toString().toByteArray(Charsets.UTF_8)
        val guard =
            NativeWriteGuard {
                if (identity() != owner || generation() != gen) {
                    throw ApiException("登录状态已更改", 401)
                }
            }
        val request =
            Request
                .Builder()
                .url(url)
                .patch(OneShotRequestBody(payloadBytes, "application/json; charset=utf-8".toMediaType()))
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .tag(NativeWriteGuard::class.java, guard)
                .build()
        guard.verify()
        executeWrite(request, owner, gen) { response ->
            if (response.code !in setOf(200, 204)) {
                throw mapWriteError(response.code, "更新会话状态失败")
            }
            if (response.code == 200) {
                response.readCapabilityJson()
            }
            Unit
        }
    }

    override suspend fun deleteSession(
        sessionId: String,
        profile: String?,
        keepPinned: Boolean,
        requestId: String,
    ): SessionDeleteOutcome {
        val owner = identity() ?: throw ApiException("请重新登录", 401)
        val gen = generation()
        val cleanSid = validateSessionSegment(sessionId)
        val cleanProfile = validateProfile(profile)
        val urlBuilder =
            requireNotNull(base.resolve("/api/sessions"))
                .newBuilder()
                .addPathSegment(cleanSid)
        if (cleanProfile != null) urlBuilder.addQueryParameter("profile", cleanProfile)
        if (requestId.isNotBlank()) urlBuilder.addQueryParameter("request_id", requestId)
        if (keepPinned) urlBuilder.addQueryParameter("keep_pinned", "true")
        val guard =
            NativeWriteGuard {
                if (identity() != owner || generation() != gen) {
                    throw ApiException("登录状态已更改", 401)
                }
            }
        val request =
            Request
                .Builder()
                .url(urlBuilder.build())
                .delete()
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .tag(NativeWriteGuard::class.java, guard)
                .build()
        guard.verify()
        return executeWrite(request, owner, gen) { response ->
            when (response.code) {
                200 -> {
                    val json = response.readCapabilityJson() as? JSONObject
                    if (json?.opt("already_absent") == true) SessionDeleteOutcome.AlreadyAbsent else SessionDeleteOutcome.Deleted
                }
                204 -> SessionDeleteOutcome.Deleted
                404 -> SessionDeleteOutcome.AlreadyAbsent
                409 -> {
                    val detail = runCatching { response.peekBody(1024).string() }.getOrDefault("")
                    if ("session_pinned" in detail.lowercase()) {
                        SessionDeleteOutcome.PinnedProtected
                    } else {
                        throw ApiException("会话正在变更中，请稍后重试", 409)
                    }
                }
                else -> throw mapWriteError(response.code, "删除会话失败")
            }
        }
    }

    private fun validateSessionSegment(sessionId: String): String {
        val clean = sessionId.trim()
        require(clean.isNotEmpty() && '/' !in clean && '\\' !in clean && ".." !in clean) { "会话编号无效" }
        return clean
    }

    private fun validateProfile(profile: String?): String? =
        profile?.trim()?.takeIf(String::isNotEmpty)?.also {
            require(nativeProfileName.matches(it) && it != "current" && it != "all") { "Bot 名称格式无效" }
        }

    private fun mapWriteError(
        code: Int,
        fallback: String,
    ): ApiException =
        when (code) {
            401 -> ApiException("登录已过期，请重新登录", 401)
            403 -> ApiException("当前账号无权修改此会话", 403)
            404 -> ApiException("会话不存在或已删除", 404)
            409 -> ApiException("会话状态冲突，请刷新后重试", 409)
            else -> ApiException(fallback, code, retryable = true)
        }

    private suspend fun <T> executeWrite(
        request: Request,
        owner: NativeAccountIdentity,
        expectedGeneration: Long,
        parse: (Response) -> T,
    ): T =
        suspendCancellableCoroutine { continuation ->
            val call = writeHttp.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        if (e is NativeWriteGuardAbortedException) {
                            continuation.resumeWith(Result.failure(e.originalCause))
                            return
                        }
                        continuation.resumeWith(
                            Result.failure(
                                ApiException("网络异常，操作结果待核对", 503, retryable = true, maybeAccepted = true),
                            ),
                        )
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use {
                                    if (identity() != owner || generation() != expectedGeneration) {
                                        throw ApiException("登录状态已更改", 401)
                                    }
                                    parse(it)
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> throw error
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw ApiException("服务返回格式无效", 502)
                                    is IOException -> throw ApiException("网络异常，操作结果待核对", 503, retryable = true, maybeAccepted = true)
                                    else -> throw error
                                }
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
        }
}

// ============================================================================
// Manual Read / Unread Sync with 10s Stale-Page Write Guard (Desktop parity)
// ============================================================================

@Immutable
internal data class UnreadWriteGuardEntry(
    val ownerKey: String,
    val unread: Boolean,
    val updatedAtMs: Long,
    val pending: Boolean,
    val savedTick: Long = 0L,
)

/**
 * Optimistic + serialized per-session Read/Unread synchronization controller mirroring
 * Desktop `apps/desktop/src/store/session-unread-remote.ts`.
 * Outranks stale in-flight directory list pages for [UNREAD_WRITE_GUARD_MS] and rolls back
 * visibly to the last confirmed value on failure.
 */
internal class SessionUnreadSyncController(
    private val gateway: SessionOrganizationGateway,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val idFactory: () -> String = Api::newIdempotencyKey,
) {
    private val lock = Any()
    private val guards = linkedMapOf<String, UnreadWriteGuardEntry>()
    private val lastSettledGuards = linkedMapOf<String, UnreadWriteGuardEntry>()
    private val perSessionMutex = linkedMapOf<String, Mutex>()
    private var fenceTick: Long = 0L

    var revision by mutableStateOf(0L)
        private set

    private fun routeKey(
        ownerKey: String,
        sessionId: String,
    ): String = "$ownerKey\u0000$sessionId"

    fun effectiveUnread(
        ownerKey: String,
        sessionId: String,
        serverUnread: Boolean,
    ): Boolean {
        val key = routeKey(ownerKey, sessionId)
        val entry = synchronized(lock) { guards[key] } ?: return serverUnread
        return if (entry.pending || clockMs() - entry.updatedAtMs < UNREAD_WRITE_GUARD_MS) {
            entry.unread
        } else {
            serverUnread
        }
    }

    fun nextRefreshTick(): Long = synchronized(lock) { ++fenceTick }

    suspend fun setUnread(
        ownerKey: String,
        profile: String?,
        sessionId: String,
        unread: Boolean,
        currentServerUnread: Boolean,
    ): Boolean {
        val key = routeKey(ownerKey, sessionId)
        val mutex = synchronized(lock) { perSessionMutex.getOrPut(key) { Mutex() } }
        val entry =
            UnreadWriteGuardEntry(
                ownerKey = ownerKey,
                unread = unread,
                updatedAtMs = clockMs(),
                pending = true,
            )
        synchronized(lock) {
            guards[key] = entry
            revision++
        }

        fun restoreGuardOnFailure() {
            val now = clockMs()
            synchronized(lock) {
                if (guards[key] === entry) {
                    val settled = lastSettledGuards[key]?.takeIf { now - it.updatedAtMs < UNREAD_WRITE_GUARD_MS }
                    if (settled != null) {
                        guards[key] = settled
                    } else {
                        guards.remove(key)
                    }
                    revision++
                }
            }
        }

        return mutex.withLock {
            try {
                gateway.patchSession(
                    sessionId = sessionId,
                    profile = profile,
                    patch = SessionSidebarPatch(unread = unread),
                    requestId = idFactory(),
                )
                synchronized(lock) {
                    val settled =
                        entry.copy(
                            pending = false,
                            updatedAtMs = clockMs(),
                            savedTick = ++fenceTick,
                        )
                    lastSettledGuards[key] = settled
                    if (guards[key] === entry) {
                        guards[key] = settled
                        revision++
                    }
                }
                true
            } catch (cancel: CancellationException) {
                restoreGuardOnFailure()
                throw cancel
            } catch (_: Exception) {
                restoreGuardOnFailure()
                false
            }
        }
    }

    /** Only a list page whose [refreshStartedTick] began AFTER a save can retire its guard. */
    fun confirmFromListPage(
        ownerKey: String,
        rows: Map<String, Boolean>,
        refreshStartedTick: Long,
    ) {
        val now = clockMs()
        synchronized(lock) {
            var changed = false
            val iterator = guards.entries.iterator()
            while (iterator.hasNext()) {
                val (key, entry) = iterator.next()
                if (entry.ownerKey != ownerKey || entry.pending || refreshStartedTick <= entry.savedTick) continue
                val sid = key.substringAfter('\u0000')
                val serverValue = rows[sid]
                if (now - entry.updatedAtMs >= UNREAD_WRITE_GUARD_MS || serverValue == entry.unread) {
                    iterator.remove()
                    lastSettledGuards.remove(key)
                    changed = true
                }
            }
            if (changed) revision++
        }
    }

    fun clearScope(ownerKey: String) {
        synchronized(lock) {
            guards.entries.removeAll { it.value.ownerKey == ownerKey }
            lastSettledGuards.entries.removeAll { it.value.ownerKey == ownerKey }
            revision++
        }
    }
}

// ============================================================================
// Multi-Select Batch Session Organization with Reversible Undo
// ============================================================================

@Immutable
internal data class SessionBatchUndoEntry(
    val action: SessionBatchAction,
    val profile: String?,
    val priorSnapshots: List<SessionFlagsSnapshot>,
)

@Immutable
internal data class SessionBatchOutcome(
    val action: SessionBatchAction,
    val succeededIds: List<String>,
    val skippedPinnedIds: List<String>,
    val failedById: Map<String, String>,
    val undoEntry: SessionBatchUndoEntry?,
) {
    val totalAttempted: Int get() = succeededIds.size + skippedPinnedIds.size + failedById.size
    val allSucceeded: Boolean get() = failedById.isEmpty() && skippedPinnedIds.isEmpty()
}

@Immutable
internal data class SessionBatchUiState(
    val scopeKey: String = "",
    val selectionMode: Boolean = false,
    val selectedIds: Set<String> = emptySet(),
    val running: Boolean = false,
    val lastUndo: SessionBatchUndoEntry? = null,
    val bannerMessage: String? = null,
    val error: String? = null,
)

internal class SessionBatchController(
    private val gateway: SessionOrganizationGateway,
    private val unreadSync: SessionUnreadSyncController? = null,
    private val idFactory: () -> String = Api::newIdempotencyKey,
) {
    var state by mutableStateOf(SessionBatchUiState())
        private set

    fun bindScope(scopeKey: String) {
        if (state.scopeKey != scopeKey) {
            state = SessionBatchUiState(scopeKey = scopeKey)
        }
    }

    fun enterSelection(initialSessionId: String? = null) {
        val initial = initialSessionId?.trim()?.takeIf(String::isNotEmpty)?.let { setOf(it) } ?: emptySet()
        state = state.copy(selectionMode = true, selectedIds = state.selectedIds + initial, error = null)
    }

    fun toggleSelection(sessionId: String) {
        val clean = sessionId.trim()
        if (clean.isEmpty()) return
        val next = if (clean in state.selectedIds) state.selectedIds - clean else state.selectedIds + clean
        state = state.copy(selectionMode = true, selectedIds = next, error = null)
    }

    fun selectAll(sessionIds: Collection<String>) {
        val clean = sessionIds.map(String::trim).filter(String::isNotEmpty).toSet()
        state = state.copy(selectionMode = true, selectedIds = clean, error = null)
    }

    fun exitSelection() {
        state = state.copy(selectionMode = false, selectedIds = emptySet(), error = null)
    }

    fun dismissBanner() {
        state = state.copy(bannerMessage = null, lastUndo = null, error = null)
    }

    suspend fun execute(
        action: SessionBatchAction,
        targets: List<SessionFlagsSnapshot>,
        profile: String?,
        ownerKey: String = state.scopeKey,
        keepPinnedOnDelete: Boolean = true,
    ): SessionBatchOutcome {
        if (state.running) {
            return SessionBatchOutcome(action, emptyList(), emptyList(), emptyMap(), null)
        }
        val selected = if (state.selectionMode) targets.filter { it.sessionId in state.selectedIds } else targets
        if (selected.isEmpty()) {
            return SessionBatchOutcome(action, emptyList(), emptyList(), emptyMap(), null)
        }
        val startedScope = state.scopeKey
        state = state.copy(running = true, error = null)
        val succeeded = mutableListOf<String>()
        val skippedPinned = mutableListOf<String>()
        val failed = linkedMapOf<String, String>()
        val changedPrior = mutableListOf<SessionFlagsSnapshot>()

        try {
            for (item in selected) {
                if (state.scopeKey != startedScope) break
                if (action == SessionBatchAction.DELETE) {
                    if (keepPinnedOnDelete && item.pinned) {
                        skippedPinned += item.sessionId
                        continue
                    }
                    try {
                        when (
                            gateway.deleteSession(
                                sessionId = item.sessionId,
                                profile = profile ?: item.profile,
                                keepPinned = keepPinnedOnDelete,
                                requestId = idFactory(),
                            )
                        ) {
                            SessionDeleteOutcome.Deleted,
                            SessionDeleteOutcome.AlreadyAbsent,
                            -> succeeded += item.sessionId
                            SessionDeleteOutcome.PinnedProtected -> skippedPinned += item.sessionId
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        failed[item.sessionId] = error.message ?: "删除失败"
                    }
                } else {
                    val patch = patchForAction(action)
                    val alreadyMatches = matchesAction(item, action)
                    if (alreadyMatches) {
                        succeeded += item.sessionId
                        continue
                    }
                    try {
                        if (unreadSync != null && (action == SessionBatchAction.MARK_READ || action == SessionBatchAction.MARK_UNREAD)) {
                            val ok =
                                unreadSync.setUnread(
                                    ownerKey = ownerKey,
                                    profile = profile ?: item.profile,
                                    sessionId = item.sessionId,
                                    unread = action == SessionBatchAction.MARK_UNREAD,
                                    currentServerUnread = item.unread,
                                )
                            if (ok) {
                                succeeded += item.sessionId
                                changedPrior += item
                            } else {
                                failed[item.sessionId] = "更新已读状态失败"
                            }
                        } else {
                            gateway.patchSession(
                                sessionId = item.sessionId,
                                profile = profile ?: item.profile,
                                patch = patch,
                                requestId = idFactory(),
                            )
                            succeeded += item.sessionId
                            changedPrior += item
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        failed[item.sessionId] = error.message ?: "${action.label}失败"
                    }
                }
            }

            val undoEntry =
                if (action.reversible && changedPrior.isNotEmpty() && state.scopeKey == startedScope) {
                    SessionBatchUndoEntry(action = action, profile = profile, priorSnapshots = changedPrior)
                } else {
                    null
                }
            if (state.scopeKey == startedScope) {
                val summary =
                    buildString {
                        append("已${action.label} ${succeeded.size} 个会话")
                        if (skippedPinned.isNotEmpty()) append(" · 跳过 ${skippedPinned.size} 个置顶会话")
                        if (failed.isNotEmpty()) append(" · ${failed.size} 个失败")
                    }
                state =
                    state.copy(
                        running = false,
                        selectionMode = failed.isNotEmpty(),
                        selectedIds = failed.keys.toSet(),
                        lastUndo = undoEntry,
                        bannerMessage = summary,
                        error = if (failed.isNotEmpty()) "${failed.size} 个会话未能完成${action.label}" else null,
                    )
            }
            return SessionBatchOutcome(action, succeeded, skippedPinned, failed, undoEntry)
        } finally {
            if (state.scopeKey == startedScope && state.running) {
                state = state.copy(running = false)
            }
        }
    }

    suspend fun undoLast(ownerKey: String = state.scopeKey): Boolean {
        if (state.running) return false
        val undo = state.lastUndo ?: return false
        if (!undo.action.reversible || undo.priorSnapshots.isEmpty()) return false
        val startedScope = state.scopeKey
        state = state.copy(running = true, error = null)
        val failedToRestore = mutableListOf<SessionFlagsSnapshot>()
        var abortedByScopeSwitch = false
        try {
            for (prior in undo.priorSnapshots) {
                if (state.scopeKey != startedScope) {
                    abortedByScopeSwitch = true
                    break
                }
                val restorePatch =
                    when (undo.action) {
                        SessionBatchAction.ARCHIVE, SessionBatchAction.UNARCHIVE -> SessionSidebarPatch(archived = prior.archived)
                        SessionBatchAction.PIN, SessionBatchAction.UNPIN -> SessionSidebarPatch(pinned = prior.pinned)
                        SessionBatchAction.MARK_READ, SessionBatchAction.MARK_UNREAD -> SessionSidebarPatch(unread = prior.unread)
                        SessionBatchAction.DELETE -> continue
                    }
                try {
                    if (unreadSync != null && restorePatch.unread != null) {
                        val ok =
                            unreadSync.setUnread(
                                ownerKey = ownerKey,
                                profile = undo.profile ?: prior.profile,
                                sessionId = prior.sessionId,
                                unread = restorePatch.unread,
                                currentServerUnread = !restorePatch.unread,
                            )
                        if (!ok) failedToRestore += prior
                    } else {
                        gateway.patchSession(
                            sessionId = prior.sessionId,
                            profile = undo.profile ?: prior.profile,
                            patch = restorePatch,
                            requestId = idFactory(),
                        )
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    failedToRestore += prior
                }
            }
            if (abortedByScopeSwitch || state.scopeKey != startedScope) {
                return false
            }
            val allRestored = failedToRestore.isEmpty()
            state =
                state.copy(
                    running = false,
                    lastUndo = if (allRestored) null else undo.copy(priorSnapshots = failedToRestore),
                    bannerMessage = if (allRestored) "已撤销「${undo.action.label}」" else null,
                    error = if (allRestored) null else "有 ${failedToRestore.size} 个会话撤销失败，可重试",
                )
            return allRestored
        } finally {
            if (state.scopeKey == startedScope && state.running) {
                state = state.copy(running = false)
            }
        }
    }

    private fun patchForAction(action: SessionBatchAction): SessionSidebarPatch =
        when (action) {
            SessionBatchAction.ARCHIVE -> SessionSidebarPatch(archived = true)
            SessionBatchAction.UNARCHIVE -> SessionSidebarPatch(archived = false)
            SessionBatchAction.PIN -> SessionSidebarPatch(pinned = true)
            SessionBatchAction.UNPIN -> SessionSidebarPatch(pinned = false)
            SessionBatchAction.MARK_READ -> SessionSidebarPatch(unread = false)
            SessionBatchAction.MARK_UNREAD -> SessionSidebarPatch(unread = true)
            SessionBatchAction.DELETE -> SessionSidebarPatch()
        }

    private fun matchesAction(
        item: SessionFlagsSnapshot,
        action: SessionBatchAction,
    ): Boolean =
        when (action) {
            SessionBatchAction.ARCHIVE -> item.archived
            SessionBatchAction.UNARCHIVE -> !item.archived
            SessionBatchAction.PIN -> item.pinned
            SessionBatchAction.UNPIN -> !item.pinned
            SessionBatchAction.MARK_READ -> !item.unread
            SessionBatchAction.MARK_UNREAD -> item.unread
            SessionBatchAction.DELETE -> false
        }
}

@Composable
internal fun SessionBatchActionBar(
    uiState: SessionBatchUiState,
    selectedSnapshots: List<SessionFlagsSnapshot>,
    totalVisibleCount: Int,
    onSelectAll: () -> Unit,
    onExitSelection: () -> Unit,
    onExecuteAction: (action: SessionBatchAction, keepPinnedOnDelete: Boolean) -> Unit,
    onUndo: () -> Unit,
    onDismissBanner: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    var deleteDialogOpen by remember { mutableStateOf(false) }
    var keepPinned by remember { mutableStateOf(true) }

    Column(
        modifier = modifier.fillMaxWidth().navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!uiState.bannerMessage.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = scheme.surfaceContainerHigh,
                border = BorderStroke(0.5.dp, scheme.outlineVariant.copy(alpha = 0.6f)),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = uiState.bannerMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    if (uiState.lastUndo != null) {
                        TextButton(enabled = !uiState.running, onClick = onUndo) {
                            Text("撤销")
                        }
                    }
                    HermesIconButton(
                        icon = AppIconName.Close,
                        contentDescription = "关闭提示",
                        compact = true,
                        glyphSize = 16.dp,
                        onClick = onDismissBanner,
                    )
                }
            }
        }

        if (uiState.selectionMode) {
            val count = uiState.selectedIds.size
            val allArchived = selectedSnapshots.isNotEmpty() && selectedSnapshots.all { it.archived }
            val allPinned = selectedSnapshots.isNotEmpty() && selectedSnapshots.all { it.pinned }
            val anyUnread = selectedSnapshots.any { it.unread }
            val enabled = count > 0 && !uiState.running

            Surface(
                shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                color = scheme.surfaceContainer,
                tonalElevation = 4.dp,
                border = BorderStroke(0.5.dp, scheme.outlineVariant.copy(alpha = 0.6f)),
                modifier = Modifier.fillMaxWidth().testTag("session-batch-action-bar"),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "已选 $count / $totalVisibleCount",
                            style = MaterialTheme.typography.titleSmall.tabular(),
                            fontWeight = FontWeight.SemiBold,
                            color = scheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(enabled = !uiState.running, onClick = onSelectAll) {
                            Text("全选")
                        }
                        TextButton(enabled = !uiState.running, onClick = onExitSelection) {
                            Text("完成")
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        HermesButton(
                            text = if (anyUnread) "标为已读" else "标为未读",
                            style = HermesButtonStyle.Tonal,
                            enabled = enabled,
                            onClick = {
                                onExecuteAction(
                                    if (anyUnread) SessionBatchAction.MARK_READ else SessionBatchAction.MARK_UNREAD,
                                    true,
                                )
                            },
                        )
                        HermesButton(
                            text = if (allPinned) "取消置顶" else "置顶",
                            style = HermesButtonStyle.Tonal,
                            leadingIcon = AppIconName.Pin,
                            enabled = enabled,
                            onClick = {
                                onExecuteAction(
                                    if (allPinned) SessionBatchAction.UNPIN else SessionBatchAction.PIN,
                                    true,
                                )
                            },
                        )
                        HermesButton(
                            text = if (allArchived) "取消归档" else "归档",
                            style = HermesButtonStyle.Tonal,
                            leadingIcon = AppIconName.Archive,
                            enabled = enabled,
                            onClick = {
                                onExecuteAction(
                                    if (allArchived) SessionBatchAction.UNARCHIVE else SessionBatchAction.ARCHIVE,
                                    true,
                                )
                            },
                        )
                        HermesButton(
                            text = "删除",
                            style = HermesButtonStyle.Danger,
                            leadingIcon = AppIconName.Trash,
                            enabled = enabled,
                            onClick = { deleteDialogOpen = true },
                        )
                    }
                }
            }
        }
    }

    if (deleteDialogOpen) {
        val pinnedCount = selectedSnapshots.count { it.pinned }
        AlertDialog(
            onDismissRequest = { deleteDialogOpen = false },
            shape = RoundedCornerShape(28.dp),
            containerColor = scheme.surfaceContainerHigh,
            title = {
                Text(
                    text = "永久删除 ${uiState.selectedIds.size} 个会话？",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "删除操作不可撤销；若只想暂时隐藏，建议使用「归档」。",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    if (pinnedCount > 0) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Checkbox(checked = keepPinned, onCheckedChange = { keepPinned = it })
                            Text(
                                text = "保留其中的 $pinnedCount 个置顶会话",
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurface,
                            )
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteDialogOpen = false }) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteDialogOpen = false
                        onExecuteAction(SessionBatchAction.DELETE, keepPinned)
                    },
                ) {
                    Text("确认删除", color = scheme.error)
                }
            },
        )
    }
}
