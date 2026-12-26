package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class SessionBatchAction(
    val label: String,
    val field: String?,
    val value: Boolean = false,
) {
    ARCHIVE("归档", "archived", true),
    UNARCHIVE("取消归档", "archived"),
    PIN("置顶", "pinned", true),
    UNPIN("取消置顶", "pinned"),
    MARK_READ("标为已读", "unread"),
    MARK_UNREAD("标为未读", "unread", true),
    DELETE("永久删除", null),
    ;

    val inverse: SessionBatchAction? get() = this.field?.let { key -> entries.single { it.field == key && it.value != value } }
}

/** Snapshot the known deletion scope, including compression segments that must never be used for history routing. */
internal fun SessionSidebarItem.deletionReviewKeys(): Set<String> =
    directoryEntry?.allKnownKeys().orEmpty() + directoryEntry?.deletionLineage.orEmpty() + sessionIds

/** Only a verified physical id is sent to Hermes. Every selection and receipt retains the qualified key. */
internal data class BatchTarget(
    val profile: String,
    val id: String,
    val owner: TaskOwner,
    val keys: Set<String>,
    val title: String,
    val source: String?,
    val pinned: Boolean,
    val archived: Boolean,
    val unread: Boolean?,
) {
    val key = profileSessionKey(profile, id)

    fun accepts() =
        owner.profile == profile &&
            profile != "all" &&
            nativeProfileName.matches(profile) &&
            validatePhysicalSessionIdForMutation(id) == null &&
            key in keys &&
            keys.all { it.sessionProfile() == profile && validatePhysicalSessionIdForMutation(it.rawSessionId()) == null } &&
            isVerifiedDirectSource(source)

    override fun toString() = "BatchTarget"

    companion object {
        fun from(
            row: DirectorySession,
            owner: TaskOwner,
        ): BatchTarget? {
            val profile = row.storedSessionId.sessionProfile() ?: return null
            return BatchTarget(
                profile,
                row.storedSessionId.rawSessionId(),
                owner,
                row.allKnownKeys() + row.deletionLineage,
                row.title,
                row.source,
                row.pinned,
                row.archived,
                row.unread,
            ).takeIf { it.accepts() }
        }

        fun from(
            item: SessionSidebarItem,
            owner: TaskOwner,
        ): BatchTarget? {
            val (profile, id) = resolveSidebarPhysicalSessionId(item) ?: return null
            val row = item.directoryEntry
            val keys = item.deletionReviewKeys()
            if (!assessBulkDeleteEligibility(item, null).selectable || row == null && keys.size != 1) return null
            return BatchTarget(
                profile,
                id,
                owner,
                keys,
                item.title,
                row?.source ?: item.sourceChannel,
                row?.pinned == true || item.cloudPinned,
                row?.archived == true || item.cloudArchived,
                row?.unread,
            ).takeIf { it.accepts() }
        }
    }
}

internal data class BatchSnapshot(
    val target: BatchTarget,
    val revision: Long,
    val generation: Long,
    val pinned: Boolean,
    val archived: Boolean,
    val unread: Boolean?,
    val segments: Set<String>,
    val title: String,
) {
    /** Qualified aliases belong to the chosen row. Server segments are physical ids. */
    fun deletionScope(): Set<String> = segments + target.keys.map { it.rawSessionId() }

    fun flag(action: SessionBatchAction): Boolean? =
        when (action.field) {
            "archived" -> archived
            "pinned" -> pinned
            "unread" -> unread
            else -> null
        }

    fun updated(receipt: SessionPatchResult) =
        copy(
            revision = requireNotNull(receipt.revision),
            generation = requireNotNull(receipt.generation),
            pinned = receipt.pinned ?: pinned,
            archived = receipt.archived ?: archived,
            unread = receipt.unread ?: unread,
        )

    override fun toString() = "BatchSnapshot"
}

internal class SessionBatchAccess(
    val controller: SessionControlClient,
    val owner: (String) -> TaskOwner?,
    val retains: (BatchTarget, Set<String>) -> Boolean,
    val blocked: (BatchTarget, Set<String>, SessionBatchAction, Boolean) -> String?,
    val route: (BatchTarget) -> Long,
    val permitted: (BatchTarget, SessionBatchAction, Boolean) -> Boolean,
    val changed: (String) -> Unit,
    val deleted: (String, Set<String>) -> Unit,
    val unauthorized: (Int) -> Unit,
    val capture: (BatchTarget, Set<String>) -> (() -> Boolean) = { _, _ -> { true } },
    val knownTarget: (TaskOwner, String) -> BatchTarget? = { _, _ -> null },
    val mayVerify: (BatchTarget) -> Boolean = { permitted(it, SessionBatchAction.DELETE, false) },
)

internal enum class BatchPhase { Ready, Reading, Reviewed, Writing, Unchanged, Skipped, Applied, Deleted, Rejected, Unconfirmed }

internal data class BatchRow(
    val target: BatchTarget,
    val snapshot: BatchSnapshot? = null,
    val phase: BatchPhase = BatchPhase.Ready,
    val status: String = "",
    val undo: SessionBatchAction? = null,
    val reviewRoute: Long? = null,
    val valid: () -> Boolean = { true },
) {
    val segments get() = snapshot?.segments.orEmpty()

    override fun toString() = "BatchRow($phase)"
}

internal class SessionDeletionReviewChanged : Exception()

/** The single dialog predates the GET. A batch has a separate confirmation after reviewing the new data. */
internal suspend fun SessionBatchAccess.deleteAfterSingleReview(
    target: BatchTarget,
    onHint: (String) -> Unit,
): Result<Unit> {
    val batch = SessionBatchController(this, listOf(target), setOf(target.key))
    batch.review(SessionBatchAction.DELETE)
    if (batch.prepared == listOf(target.key)) {
        val reviewed = batch.rows.getValue(target.key)
        val snapshot = reviewed.snapshot ?: return Result.failure(SessionDeletionReviewChanged())
        val remoteTitle = snapshot.title.trim().withoutUploadTitle()
        // An absent title is rendered from the original preview. Only compare a real server title.
        if (remoteTitle.isNotBlank() &&
            remoteTitle != target.title.trim() ||
            snapshot.segments.any { profileSessionKey(target.profile, it) !in target.keys }
        ) {
            if (batch.visible(reviewed)) changed(target.profile)
            return Result.failure(SessionDeletionReviewChanged())
        }
        batch.confirm()
    }
    val row = batch.rows.getValue(target.key)
    if (row.phase != BatchPhase.Deleted) {
        return Result.failure(ApiException(row.status.ifBlank { "请重新核对这条对话。" }))
    }
    if (row.status != "已删除") onHint(row.status)
    return Result.success(Unit)
}

private class BatchStopped : Exception()

/**
 * Immutable selection source. A directory refresh cannot reset a confirmed unread value, substitute a
 * newer revision or move the same bare sid to another Bot. Only explicit review fetches fresh state.
 */
internal class SessionBatchController(
    private val access: SessionBatchAccess,
    targets: List<BatchTarget>,
    selected: Set<String> = emptySet(),
) {
    val rows = mutableStateMapOf<String, BatchRow>()
    val keys = targets.filter { it.accepts() }.map { it.key }.distinct()
    var selection by mutableStateOf(keys.filter { it in selected }.toSet())
        private set
    var busy by mutableStateOf(false)
        private set
    var stopping by mutableStateOf(false)
        private set
    var reviewing by mutableStateOf<SessionBatchAction?>(null)
        private set
    private var reviewedSelection by mutableStateOf(emptySet<String>())
    val visibleKeys get() = if (reviewing == null) keys else keys.filter { it in reviewedSelection }
    var lastChange by mutableStateOf(emptyList<String>())
        private set
    var keepPinned by mutableStateOf(true)
        private set

    init {
        targets.filter { it.accepts() }.forEach { rows[it.key] = BatchRow(it, valid = access.capture(it, emptySet())) }
    }

    val prepared get() = keys.filter { it in selection && rows[it]?.phase == BatchPhase.Reviewed }
    val completed get() = keys.filter { rows[it]?.phase in setOf(BatchPhase.Applied, BatchPhase.Deleted, BatchPhase.Unchanged) }

    fun visible(row: BatchRow) = row.valid() && access.retains(row.target, row.segments)

    fun toggle(key: String) {
        if (busy || reviewing != null) return
        val row = rows[key] ?: return
        selection =
            if (key in selection) {
                selection - key
            } else {
                if (!visible(row) || row.phase == BatchPhase.Deleted || selection.size >= MAX_BULK_DELETE_BATCH) return
                selection + key
            }
    }

    fun selectAll(clear: Boolean) {
        if (busy || reviewing != null) return
        selection =
            if (clear) {
                emptySet()
            } else {
                keys
                    .asSequence()
                    .filter { key ->
                        val row = rows.getValue(key)
                        row.phase != BatchPhase.Deleted && visible(row)
                    }.take(MAX_BULK_DELETE_BATCH)
                    .toSet()
            }
    }

    fun protectPinned(value: Boolean) {
        if (!busy && reviewing == null) keepPinned = value
    }

    fun backToSelection() {
        if (busy) return
        reviewing = null
        reviewedSelection = emptySet()
        prepared.forEach { key ->
            rows[key] = rows.getValue(key).copy(phase = BatchPhase.Ready, status = "", reviewRoute = null)
        }
    }

    fun stop() {
        if (busy) stopping = true
    }

    suspend fun review(action: SessionBatchAction) {
        if (busy || reviewing != null || selection.isEmpty() || selection.size > MAX_BULK_DELETE_BATCH) return
        // Keep the reviewed cohort stable as individual receipts finish or fail.
        reviewedSelection = selection.toSet()
        reviewing = action
        operate(reviewedSelection.toList(), action, write = false)
    }

    suspend fun confirm() {
        val action = reviewing ?: return
        if (busy || prepared.isEmpty()) return
        try {
            val confirmed = prepared
            selection = selection.filterNotTo(mutableSetOf()) { rows[it]?.phase == BatchPhase.Unchanged }
            operate(confirmed, action, write = true)
            lastChange = confirmed.filter { rows[it]?.undo != null }
        } finally {
            backToSelection()
        }
    }

    suspend fun undoLast() {
        if (busy || reviewing != null) return
        val remaining = lastChange.filter { rows[it]?.undo != null }
        val action = remaining.firstOrNull()?.let { rows[it]?.undo } ?: return
        if (remaining.any { rows[it]?.undo != action }) return
        selection = selection + remaining
        operate(remaining, action, write = true, undo = true)
        lastChange = emptyList()
    }

    suspend fun undo(key: String) {
        if (busy || reviewing != null) return
        val row = rows[key] ?: return
        val action = row.undo ?: return
        if (row.phase != BatchPhase.Applied || row.snapshot == null) return
        selection = selection + key
        operate(listOf(key), action, write = true, undo = true)
    }

    /**
     * An unreviewed id in a receipt cannot grant read access or local deletion rights. Limit
     * follow-up GETs to independent, already known directory rows. Even a verified absence
     * proves nothing about the row's former parent, so its local state remains untouched.
     */
    private suspend fun verifyOtherClaims(
        target: BatchTarget,
        others: Set<String>,
        guard: () -> Unit,
    ): String {
        if (others.isEmpty()) return "已删除"
        var absent = 0
        var present = false
        for (id in others.take(3)) {
            val item = rows[profileSessionKey(target.profile, id)]
            val other = item?.target ?: access.knownTarget(target.owner, id) ?: continue
            if (!other.accepts() ||
                other.id != id ||
                other.owner != target.owner ||
                other.pinned ||
                item?.snapshot?.pinned == true ||
                item?.phase == BatchPhase.Deleted
            ) {
                continue
            }
            val scope = item?.segments.orEmpty()
            val valid = item?.valid ?: access.capture(other, scope)
            val route = access.route(other)

            fun canRead() =
                valid() &&
                    access.retains(other, scope) &&
                    access.route(other) == route &&
                    access.mayVerify(other) &&
                    access.blocked(other, scope, SessionBatchAction.DELETE, true) == null
            guard()
            if (!canRead()) continue
            try {
                val snapshot =
                    access.controller.fetchMutationSnapshot(other.profile, id) {
                        guard()
                        if (!canRead()) throw BatchStopped()
                    }
                guard()
                if (!canRead()) continue
                if (snapshot.exists) {
                    present = true
                    break
                }
                absent++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error is ApiException && error.httpCode == 401) throw error
                // A rate limit or an ambiguous read is never a reason to repeat the DELETE.
                break
            }
        }
        return when {
            present -> "已删除所选对话。回执中的其他对话仍在服务器上，已保留本机记录。"
            absent == others.size -> "已删除所选对话。另有对话已不在服务器上，已保留本机记录。"
            else -> "已删除所选对话。另有记录未核实，已保留在本机。"
        }
    }

    private suspend fun operate(
        ids: List<String>,
        action: SessionBatchAction,
        write: Boolean,
        undo: Boolean = false,
    ) {
        val routes = ids.associateWith { access.route(rows.getValue(it).target) }
        busy = true
        stopping = false
        val notStarted = ids.toMutableSet()
        val disputed = mutableSetOf<String>()
        try {
            for (key in ids) {
                notStarted.remove(key)
                val row = rows.getValue(key)
                val target = row.target
                val route = routes.getValue(key)
                val profile = target.profile
                var sent = false
                var segments = row.segments

                fun current() = row.valid() && access.retains(target, segments)

                fun interrupted() =
                    stopping ||
                        !current() ||
                        access.route(target) != route ||
                        !access.permitted(target, action, write)

                fun block() = access.blocked(target, segments, action, keepPinned)

                fun guard() {
                    if (interrupted() || block() != null) throw BatchStopped()
                }

                fun fail(
                    message: String,
                    uncertain: Boolean = false,
                ) {
                    rows[key] =
                        row.copy(
                            phase = if (uncertain) BatchPhase.Unconfirmed else BatchPhase.Rejected,
                            status = message,
                            undo = null,
                            reviewRoute = null,
                        )
                    if (uncertain && current()) access.changed(profile)
                }
                if (!current()) {
                    fail("无权访问。请重新打开列表。")
                    continue
                }
                if (write &&
                    action == SessionBatchAction.DELETE &&
                    (target.keys.any(disputed::contains) || segments.any { profileSessionKey(profile, it) in disputed })
                ) {
                    fail("另一条删除回执提到了这条对话。请重新核对。")
                    continue
                }
                if (interrupted() || write && route != row.reviewRoute) {
                    fail(
                        when {
                            stopping -> "已停止。请重新核对。"
                            write && route != row.reviewRoute -> "连接已变化。请重新核对。"
                            else -> "暂时无法连接。请稍后核对。"
                        },
                    )
                    if (stopping || access.route(target) != route) break
                    continue
                }
                val reason = block()
                if (reason != null) {
                    fail(reason)
                    continue
                }
                try {
                    currentCoroutineContext().ensureActive()
                    if (!write) {
                        rows[key] = row.copy(phase = BatchPhase.Reading, status = "正在核对", undo = null)
                        val snapshot = access.controller.reviewSession(target, ::guard)
                        segments = snapshot.segments
                        guard()
                        val captured = access.capture(target, segments)
                        val reviewed =
                            row.copy(
                                snapshot = snapshot,
                                reviewRoute = route,
                                undo = null,
                                valid = { row.valid() && captured() },
                            )
                        rows[key] =
                            when {
                                action == SessionBatchAction.DELETE && keepPinned && snapshot.pinned ->
                                    reviewed.copy(phase = BatchPhase.Skipped, status = "已保留置顶对话")
                                action.field != null && snapshot.flag(action) == null ->
                                    reviewed.copy(phase = BatchPhase.Rejected, status = "未返回标记。请刷新列表。")
                                action.field != null && snapshot.flag(action) == action.value -> {
                                    reviewed.copy(phase = BatchPhase.Unchanged, status = "状态相同，无需修改")
                                }
                                else -> reviewed.copy(phase = BatchPhase.Reviewed, status = "待确认 · ${action.label}")
                            }
                        continue
                    }
                    val snapshot = row.snapshot ?: throw BatchStopped()
                    rows[key] = row.copy(phase = BatchPhase.Writing, status = "正在${action.label}", undo = null)
                    val receipt =
                        if (action == SessionBatchAction.DELETE) {
                            access.controller.deleteSession(
                                profile,
                                target.id,
                                knownPinned = snapshot.pinned,
                                pinnedDeleteConfirmed = !keepPinned,
                                reviewed = snapshot,
                                expectedRevision = snapshot.revision,
                                expectedGeneration = snapshot.generation,
                                keepPinned = keepPinned,
                                beforeSend = {
                                    guard()
                                    sent = true
                                },
                            )
                        } else {
                            access.controller.updateReviewedFlag(snapshot, action) {
                                guard()
                                sent = true
                            }
                        }
                    if (!current() || access.route(target) != route || block() != null) {
                        fail("结果待核实。请刷新对话。", uncertain = sent)
                        break
                    }
                    when (receipt) {
                        is SessionMutationOutcome.Applied ->
                            when (val value = receipt.value) {
                                is SessionDeleteResult -> {
                                    value.unreviewedIds.mapTo(disputed) { profileSessionKey(profile, it) }
                                    val summary = verifyOtherClaims(target, value.unreviewedIds, ::guard)
                                    val confirmed = value.deletedIds.intersect(snapshot.deletionScope())
                                    if (target.id !in confirmed ||
                                        !current() ||
                                        access.route(target) != route ||
                                        !access.retains(target, confirmed) ||
                                        block() != null ||
                                        access.blocked(target, confirmed, action, keepPinned) != null
                                    ) {
                                        fail("已删除。请先核对本机草稿和权限。", true)
                                        break
                                    }
                                    selection = selection - key
                                    rows[key] = row.copy(phase = BatchPhase.Deleted, status = summary, undo = null)
                                    access.deleted(profile, confirmed)
                                }
                                is SessionPatchResult -> {
                                    rows[key] =
                                        row.copy(
                                            snapshot = snapshot.updated(value),
                                            phase = BatchPhase.Applied,
                                            status = if (undo) "已撤销" else "已${action.label}",
                                            undo = if (undo) null else action.inverse,
                                        )
                                    selection = selection - key
                                    access.changed(profile)
                                }
                                else -> fail("结果待核实。请刷新对话。", true)
                            }
                        is SessionMutationOutcome.Conflict -> fail("状态已变化。请重新核对。")
                        is SessionMutationOutcome.UnknownOutcome -> fail("结果待核实。请刷新对话。", true)
                        is SessionMutationOutcome.Rejected -> fail(receipt.reason)
                        else -> fail("此服务暂不支持该操作。")
                    }
                } catch (cancelled: CancellationException) {
                    fail(if (sent) "结果待核实。请刷新对话。" else "已停止。请重新核对。", sent)
                    throw cancelled
                } catch (_: BatchStopped) {
                    fail(if (sent) "结果待核实。请刷新对话。" else "已停止。请重新核对。", sent)
                    break
                } catch (error: Exception) {
                    val status = (error as? ApiException)?.httpCode
                    fail(
                        when (status) {
                            401 -> "登录已失效。请重新登录。"
                            403 -> "无权修改这条对话。"
                            404 -> "找不到对话。请刷新列表。"
                            409 -> "状态已变化。请重新核对。"
                            429 -> "请求过多。请稍后核对。"
                            else -> if (sent) "结果待核实。请刷新对话。" else "无法核对。请检查连接。"
                        },
                        sent && status !in setOf(401, 403, 404, 409, 429),
                    )
                    if (status == 401 && current()) access.unauthorized(target.owner.login)
                    if (status == 401 || status == 429 || !current()) break
                }
                if (stopping) break
            }
        } finally {
            notStarted.forEach { key ->
                val row = rows.getValue(key)
                if (row.phase != BatchPhase.Unconfirmed) {
                    rows[key] =
                        row.copy(
                            phase = BatchPhase.Rejected,
                            status = "尚未处理。请重新核对。",
                            undo = null,
                            reviewRoute = null,
                        )
                }
            }
            busy = false
            stopping = false
        }
    }
}
