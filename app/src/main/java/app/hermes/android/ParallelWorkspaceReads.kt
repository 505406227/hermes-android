package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

internal data class ParallelComparisonRead(
    val text: String?,
    val question: String?,
    val running: Boolean,
    val answerRow: Long? = null,
) {
    fun view(
        lane: ParallelLane?,
        idleReads: Int = 0,
    ) = ParallelAnswerView(
        text,
        when {
            lane == null -> "原对话在这个位置暂时没有可比较的回复。"
            lane.direct && question == null -> "等待在分支会话中提问"
            running -> "正在回答…"
            idleReads >= 9 -> "尚未读到这次回复的正文。可刷新，或进入方案查看任务状态。"
            else -> "等待这条方案的回复"
        },
        question,
        answerRow,
    )

    fun json(): String =
        JSONObject()
            .put("text", text)
            .put("question", question)
            .put("running", running)
            .put("answerRow", answerRow)
            .toString()
}

private fun comparison(raw: String) =
    JSONObject(raw).let {
        ParallelComparisonRead(
            it.text("text").ifEmpty { null },
            it.text("question").ifEmpty { null },
            it.getBoolean("running"),
            it.nativeInteger("answerRow"),
        )
    }

private fun comparisonScope(id: String) = "parallel/" + Base64.getUrlEncoder().withoutPadding().encodeToString(id.encodeToByteArray()) + "/"

private fun comparisonKey(
    id: String,
    anchor: ParallelAnchor,
    lane: ParallelLane?,
) = comparisonScope(id) + JSONArray(listOf(anchor.sessionId, anchor.rowId, lane?.id.orEmpty())).toString()

internal fun WorkspaceReadCache.cachedComparison(
    id: String,
    anchor: ParallelAnchor,
    lane: ParallelLane?,
): ParallelComparisonRead? = peek(comparisonKey(id, anchor, lane))?.let { raw -> runCatching { comparison(raw) }.getOrNull() }

internal fun WorkspaceReadCache.canUseLocalComparison(id: String) = !isBlocked(comparisonScope(id))

internal fun WorkspaceReadCache.blockComparison(id: String) = block(comparisonScope(id))

internal fun WorkspaceReadCache.removeReviewAnswer(
    id: String,
    review: IndependentReview,
    lane: ReviewLane,
) {
    val key = comparisonKey(id, ParallelAnchor(review.id, 0, "user", "", ""), lane.comparison(review))
    removeWhere { it == key }
}

internal fun WorkspaceReadCache.expireComparison(
    id: String,
    anchor: ParallelAnchor,
    lane: ParallelLane,
) = expireWhere { it == comparisonKey(id, anchor, lane) }

internal fun comparisonDenied(error: Exception): Boolean =
    (error is ApiException && error.httpCode in listOf(401, 403, 404)) ||
        (error is ParallelFailure && error.sessionIdentityChanged) ||
        (
            error is NativeGatewayRpcException &&
                (
                    error.code == 4003 ||
                        error.reason in setOf("unauthorized", "forbidden", "permission_denied", "profile_mismatch", "not_found")
                )
        )

private fun answerFromRows(
    anchor: ParallelAnchor,
    lane: ParallelLane?,
    rows: List<BranchRow>,
    running: Boolean,
): ParallelComparisonRead {
    val answer = lane?.let { parallelAnswer(it, rows) }
    return ParallelComparisonRead(
        if (lane == null) originalAnswer(anchor, rows) else answer?.text,
        lane?.takeIf { it.direct }?.let { directQuestion(it, rows) },
        running,
        answer?.id,
    )
}

internal fun HistoryPage.localComparison(
    anchor: ParallelAnchor,
    lane: ParallelLane?,
): ParallelComparisonRead? {
    if (lane != null) {
        val fence = lane.watermark ?: return null
        // A latest-page preview can skip the branch's first question; a later pair is a different answer.
        if (hasMore && messages.none { it.serverId?.let { row -> row <= fence } == true }) return null
    }
    return answerFromRows(anchor, lane, comparisonRows(), false).takeIf { it.text != null || it.question != null }
}

internal fun HistoryPage.comparisonRows(): List<BranchRow> =
    messages.mapNotNull { message ->
        val id = message.serverId ?: return@mapNotNull null
        BranchRow(
            id,
            message.role,
            message.structuredSearchText ?: message.content,
            false,
            message.role == "hidden" || message.isInternalNotification || message.delegationNotice != null,
        )
    }

internal suspend fun readParallelComparison(
    backend: ParallelBackend,
    id: String,
    anchor: ParallelAnchor,
    lane: ParallelLane?,
    cache: WorkspaceReadCache?,
    force: Boolean,
    confirmForkSnapshot: (String, JSONObject) -> Long?,
): ParallelComparisonRead {
    require(id.isNotBlank())

    suspend fun snapshot(): ParallelComparisonRead =
        withContext(Dispatchers.IO) {
            val data = backend.snapshot(id)
            if (lane != null && data.nativeText("session_id") != id) throw ParallelFailure("方案会话身份已变化。", sessionIdentityChanged = true)
            val ready =
                if (lane != null &&
                    lane.watermark == null
                ) {
                    lane.copy(watermark = checkNotNull(confirmForkSnapshot(id, data)))
                } else {
                    lane
                }
            val rows = backend.comparisonRows(data, ready?.watermark ?: anchor.rowId)
            answerFromRows(anchor, ready, rows, data.optBoolean("running"))
        }
    if (cache == null) return snapshot()
    val key = comparisonKey(id, anchor, lane)
    val access = comparisonScope(id)
    val raw =
        cache.read(key, force, { error ->
            if (!(error is ApiException && error.httpCode == 401) && comparisonDenied(error)) cache.block(access)
        }, { cache.unblock(access) }) { snapshot().json() }
    return comparison(raw)
}

/** Refresh only the most recent plan (at most two branches and one original), with read-only session attachments. */
internal suspend fun prewarmParallelComparisons(
    store: ParallelStore,
    backend: ParallelBackend,
    cache: WorkspaceReadCache,
) {
    val plan = withContext(Dispatchers.IO) { store.list().firstOrNull() } ?: return

    suspend fun warm(
        id: String,
        lane: ParallelLane?,
    ) {
        try {
            readParallelComparison(backend, id, plan.anchor, lane, cache, false, store::confirmForkSnapshot)
        } catch (failure: Exception) {
            if (failure is ApiException && failure.httpCode == 401) throw failure
            if (!comparisonDenied(failure) && failure !is ParallelFailure) throw failure
        }
    }
    for (lane in plan.lanes.take(2)) {
        val id = lane.child?.takeIf(String::isNotBlank) ?: continue
        if (lane.direct || lane.submitted) warm(id, lane)
    }
    warm(plan.anchor.sessionId, null)
}
