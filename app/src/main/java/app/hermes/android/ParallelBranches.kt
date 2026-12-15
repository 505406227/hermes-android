package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64

internal interface ParallelBackend {
    suspend fun snapshot(sessionId: String): JSONObject

    suspend fun comparisonRows(
        snapshot: JSONObject,
        throughRow: Long,
    ): List<BranchRow>

    suspend fun atSource(
        sessionId: String,
        action: suspend (JSONObject, suspend (JSONObject) -> JSONObject) -> Unit,
    )
}

internal fun Api.parallelBackend(gateway: NativeGateway): NativeParallelBackend {
    val profile = gateway.routeProfile
    val route = nativeGateway.forSession(profile)
    val generation = route.authenticationGeneration
    val owner = userId

    fun checkOwner() {
        if (owner == null || userId != owner || route.authenticationGeneration != generation) throw CancellationException("登录已变化")
    }
    return NativeParallelBackend(route, generation) { id, offset ->
        val name = profile ?: throw ParallelFailure("此记录缺少可确认的 Bot 身份。")
        checkOwner()
        val result = getSessionMessagesOutcome(id, name, offset = offset)
        checkOwner()
        when (result) {
            is SessionMessagesOutcome.Success -> HistoryPage(result.messages, result.hasMore)
            SessionMessagesOutcome.Unauthorized -> throw ApiException(httpMessage(401), httpCode = 401)
            is SessionMessagesOutcome.Failure -> throw ApiException(result.message, result.httpCode, result.retryable)
        }
    }
}

internal class NativeParallelBackend(
    private val gateway: NativeGateway,
    private val auth: Long = gateway.authenticationGeneration,
    private val readPage: suspend (String, Int) -> HistoryPage,
) : ParallelBackend {
    private suspend fun attachment(
        connection: NativeGatewayConnection,
        id: String,
    ): NativeAttachment {
        val attached = attachNative(connection, id, "", allowResolvedSession = true)
        if (!attached.matches(id, emptySet())) throw ParallelFailure("方案会话身份已变化。", sessionIdentityChanged = true)
        return attached
    }

    override suspend fun snapshot(sessionId: String): JSONObject {
        val connection = gateway.open(auth, receivePrompts = false)
        try {
            return attachment(connection, sessionId).snapshot
        } finally {
            connection.close()
        }
    }

    override suspend fun comparisonRows(
        snapshot: JSONObject,
        throughRow: Long,
    ): List<BranchRow> {
        val id = snapshot.nativeText("stored_session_id").ifBlank { snapshot.nativeText("session_id") }
        if (id.isBlank()) throw ParallelFailure("无法确认会话记录的归属。", sessionIdentityChanged = true)
        val pages = ArrayDeque<List<BranchRow>>()
        val seen = HashSet<Long>()
        var offset = 0
        do {
            val page = readPage(id, offset)
            val rows = page.comparisonRows().filter { seen.add(it.id) }
            pages.addFirst(rows)
            if (!page.hasMore || rows.any { it.id == throughRow }) break
            if (rows.isEmpty() || offset > Int.MAX_VALUE - page.messages.size) {
                throw ParallelFailure("会话分页没有前进，请刷新后重试。")
            }
            offset += page.messages.size
        } while (true)
        return pages.flatten()
    }

    override suspend fun atSource(
        sessionId: String,
        action: suspend (JSONObject, suspend (JSONObject) -> JSONObject) -> Unit,
    ) {
        // A branch control never takes ownership of chat approvals or clarification requests.
        val connection = gateway.open(auth, receivePrompts = false, allowBranch = true)
        try {
            val source = attachment(connection, sessionId)
            action(source.snapshot) { params -> connection.call("session.mutate", params) }
        } finally {
            connection.close()
        }
    }
}

internal class ParallelBranches(
    private val store: ParallelStore,
    private val backend: ParallelBackend,
) {
    suspend fun open(
        plan: ParallelPlan,
        laneId: String,
    ): ForkDestination {
        val (lane, sourceRowIds) = ensureChild(plan, laneId)
        return ForkDestination(checkNotNull(lane.child), plan.forkTitle(lane), lane.watermark, sourceRowIds)
    }

    suspend fun prepare(
        plan: ParallelPlan,
        laneId: String,
    ): ParallelLane {
        val lane = ensureChild(plan, laneId).first
        if (lane.watermark != null) return lane
        val child = checkNotNull(lane.child)
        return withContext(Dispatchers.IO) {
            store.confirmForkSnapshot(child, backend.snapshot(child))
            store.get(plan.id).lanes.first { it.id == laneId }
        }
    }

    private suspend fun ensureChild(
        plan: ParallelPlan,
        laneId: String,
    ): Pair<ParallelLane, List<Long>?> {
        // A recreated screen or a second client-side entry can recover the same persisted request.
        val gate =
            synchronized(preparing) {
                preparing.getOrPut(laneId) { Preparation() }.also { it.users++ }
            }
        try {
            return gate.mutex.withLock { createOrRecover(plan, laneId) }
        } finally {
            synchronized(preparing) {
                if (--gate.users == 0) preparing.remove(laneId)
            }
        }
    }

    private suspend fun createOrRecover(
        plan: ParallelPlan,
        laneId: String,
    ): Pair<ParallelLane, List<Long>?> =
        withContext(Dispatchers.IO) {
            val lane = store.get(plan.id).lanes.first { it.id == laneId }
            if (lane.child != null) return@withContext lane to null
            try {
                createBranch(plan, lane)
            } catch (error: NativeGatewayRpcException) {
                // Only an explicit fence refusal allows a fresh envelope for the same request id.
                if (error.reason !in setOf("revision_conflict", "stale_generation")) throw error
                val pending = store.changeLane(plan.id, laneId) { if (it.child == null) it.copy(fence = null) else it }
                if (pending.child == null) createBranch(plan, pending) else pending to null
            }
        }

    private suspend fun createBranch(
        plan: ParallelPlan,
        lane: ParallelLane,
    ): Pair<ParallelLane, List<Long>?> {
        val anchor = plan.anchor
        var receipt: Pair<ParallelLane, List<Long>?>? = null
        backend.atSource(lane.fence?.sessionId ?: anchor.sessionId) { snapshot, mutate ->
            // A replay can return an old receipt even when the parent has since been edited.
            val sourceRows = if (lane.fence == null) snapshot.branchRows() else null
            val copiedRows = sourceRows?.takeIf { lane.direct }?.copiedThrough(anchor.rowId)
            val fence =
                lane.fence ?: run {
                    val boundary = snapshot.branchFence(anchor, sourceRows)
                    val proof = copiedRows?.let { rows -> prefixHash(rows.asSequence().map { it.role to it.text }) }
                    val fresh = boundary.copy(copiedPrefixHash = proof)
                    checkNotNull(store.changeLane(plan.id, lane.id) { if (it.fence == null) it.copy(fence = fresh) else it }.fence)
                }
            if (snapshot.nativeText("session_id") != fence.sessionId) throw ParallelFailure("原会话已变化，请重新选择分叉消息。")
            val reply =
                mutate(
                    JSONObject()
                        .put("session_id", fence.sessionId)
                        .put("request_id", lane.id)
                        .put("expected_revision", fence.revision)
                        .put("expected_generation", fence.generation)
                        .put("operation", "branch")
                        .put("payload", JSONObject().put("through_message_id", anchor.rowId)),
                )
            val child = reply.nativeText("branched_session_id")
            val copied = reply.nativeInteger("copied_messages")
            if (reply.nativeText("operation") != "branch" ||
                reply.nativeText("session_id") != fence.sessionId ||
                child.isBlank() ||
                child == fence.sessionId ||
                copied == null ||
                copied !in 1..Int.MAX_VALUE.toLong()
            ) {
                throw ParallelFailure("分支创建回执不完整。重试将核对原请求。")
            }
            val saved = store.changeLane(plan.id, lane.id) { it.copy(child = child, copied = copied.toInt()) }
            val preview = copiedRows?.takeIf { it.size == copied.toInt() }?.filter { !it.internal && it.id <= anchor.rowId }?.map { it.id }
            receipt = saved to preview
        }
        return checkNotNull(receipt)
    }

    private class Preparation(
        val mutex: Mutex = Mutex(),
        var users: Int = 0,
    )

    private companion object {
        val preparing = mutableMapOf<String, Preparation>()
    }
}

internal data class BranchRow(
    val id: Long,
    val role: String,
    val text: String,
    val archived: Boolean,
    val internal: Boolean,
)

private fun List<BranchRow>.copiedThrough(through: Long): List<BranchRow>? {
    val live = filterNot { it.archived }
    val at = live.indexOfFirst { it.id == through }
    if (at < 0) return null
    // Hermes also copies any tool results immediately following the selected assistant row.
    var end = at + 1
    while (end < live.size && live[end].role == "tool") end++
    return live.take(end)
}

/** On a new physical child the gateway inserts the copied prefix in row-id order before publishing it. */
internal fun JSONObject.copiedWatermark(
    child: String,
    count: Int,
    expectedHash: String?,
): Long {
    if (nativeText("session_id") != child || nativeText("stored_session_id").ifBlank { child } != child) {
        throw ParallelFailure("方案会话身份已变化，请重新打开方案。")
    }
    val rows = optJSONArray("messages") ?: throw ParallelFailure("网关没有返回可核对的会话历史。")
    var last = 0L
    for (index in 0 until count) {
        val row = rows.optJSONObject(index)
        val id = row?.nativeInteger("row_id")
        if (row == null || row.optBoolean("archived") || row.optBoolean("archived_truncated") || id == null || id <= last) {
            throw ParallelFailure("方案已创建，但起始记录已变化。请进入方案查看现有内容。")
        }
        last = id
    }
    if (expectedHash != null) {
        val prefix = (0 until count).asSequence().map { rows.getJSONObject(it) }.map { it.nativeText("role") to it.branchBody() }
        if (prefixHash(prefix) != expectedHash) throw ParallelFailure("方案已创建，但复制的消息已变化。请进入方案查看现有内容。")
    }
    return last
}

// Clone IDs differ. A rewind and a later normal turn both advance execution_generation, so the count and
// generation alone cannot identify the original prefix after a delayed first read. Store just one digest.
private fun prefixHash(rows: Sequence<Pair<String, String>>): String {
    val hash = MessageDigest.getInstance("SHA-256")

    fun add(value: String) {
        val bytes = value.encodeToByteArray()
        hash.update(bytes.size.toString().encodeToByteArray())
        hash.update(0.toByte())
        hash.update(bytes)
    }
    for ((role, body) in rows) {
        add(role)
        add(body)
    }
    return Base64.getEncoder().encodeToString(hash.digest())
}

internal fun JSONObject.branchRows(forDisplay: Boolean = false): List<BranchRow> {
    val messages = optJSONArray("messages") ?: throw ParallelFailure("网关没有返回可核对的会话历史。")
    return buildList {
        for (i in 0 until messages.length()) {
            val row = messages.optJSONObject(i) ?: continue
            val historyId = if (forDisplay) row.nativeInteger("id") ?: row.nativeInteger("message_id") else null
            val id = (row.nativeInteger("row_id") ?: historyId)?.takeIf { it > 0 } ?: continue
            add(
                BranchRow(
                    id,
                    row.nativeText("role"),
                    row.branchBody(),
                    row.optBoolean("archived"),
                    row.optJSONObject("display_metadata")?.optBoolean("model_only") == true ||
                        row.isDelegationNoticeRow(),
                ),
            )
        }
    }
}

private fun JSONObject.branchBody(): String = if (isNull("content")) nativeText("text") else branchText(opt("content"))

private fun branchText(content: Any?): String =
    when (content) {
        is String -> content
        is JSONArray ->
            (0 until content.length())
                .mapNotNull {
                    val part = content.optJSONObject(it)
                    part?.nativeText("text")?.takeIf { text ->
                        part.nativeText("type") in setOf("text", "output_text", "input_text") &&
                            text.isNotBlank()
                    }
                }.joinToString("\n\n")
        else -> ""
    }

internal fun JSONObject.branchFence(
    anchor: ParallelAnchor,
    history: List<BranchRow>? = null,
): BranchFence {
    if (opt("running") == true || (optJSONArray("pending")?.length() ?: 0) != 0) {
        throw ParallelFailure("原会话正在运行，结束后可以从这条消息创建方案。")
    }
    if (anchor.role != "assistant") throw ParallelFailure("请从助手回答下的 Fork 创建新分支。")
    val rows = (history ?: branchRows()).filter { !it.archived && !it.internal && it.role in setOf("user", "assistant", "tool") }
    val index = rows.indexOfFirst { it.id == anchor.rowId && it.role == "assistant" }
    if (index < 0) throw ParallelFailure("这条消息已压缩或离开当前记录，请选择较新的消息。")
    if (rows[index].text.isBlank() || rows.getOrNull(index + 1)?.role?.let { it != "user" } == true) {
        throw ParallelFailure("请选择下一次提问前的完整回答，或最近一次已完成的回答。")
    }
    val id = nativeText("session_id")
    val revision = nativeInteger("revision")
    val generation = nativeInteger("execution_generation")
    if (id.isBlank() || revision == null || generation == null || revision < 0 || generation < 0) {
        throw ParallelFailure("当前网关未提供创建并行方案需要的会话版本。")
    }
    return BranchFence(id, revision, generation)
}

internal fun parallelError(error: Throwable): String =
    when (error) {
        is ParallelFailure -> error.message.orEmpty()
        is NativeGatewayRpcException ->
            when {
                error.code == -32601 || error.reason == "unknown_method" -> "当前网关版本不支持并行方案。"
                error.reason in setOf("permission_denied", "profile_mismatch", "runtime_coordination_required") ->
                    "当前身份无法为这个会话创建或读取方案。"
                error.reason in setOf("session_busy", "unknown_execution") -> "原会话正在运行或等待恢复，结束后可以重试。"
                error.reason == "not_found" -> "网关找不到这个会话，它可能已被删除。"
                error.reason == "invalid_params" -> "原消息已不可用于分叉，请从当前会话重新选择。"
                error.reason in setOf("revision_conflict", "stale_generation") -> "会话刚刚发生变化，请重试。"
                error.reason == "admission_conflict" -> "网关检测到分支请求冲突，请重新打开原方案确认。"
                else -> "网关暂时无法处理这个方案，请重试。"
            }
        is ApiException -> if (error.httpCode == 401) "登录已过期，请重新验证。" else error.message.orEmpty()
        else -> "未能读取方案，请重试。"
    }

internal fun originalAnswer(
    anchor: ParallelAnchor,
    rows: List<BranchRow>,
): String? {
    val at = rows.indexOfFirst { it.id == anchor.rowId && it.role == anchor.role }
    if (at < 0) return null
    if (anchor.role == "assistant") return rows[at].text.takeIf(String::isNotBlank)
    return followingAnswer(rows.drop(at + 1))?.text
}

internal fun parallelAnswer(
    lane: ParallelLane,
    rows: List<BranchRow>,
): BranchRow? {
    val after = lane.watermark ?: return null
    val fresh = rows.filter { it.id > after && !it.internal }
    val user =
        fresh.indexOfFirst {
            if (it.role != "user") return@indexOfFirst false
            val text = it.text.trim()
            lane.direct ||
                text == lane.question ||
                (
                    lane.fileReferences > 0 &&
                        text.endsWith("\n\n${lane.question}") &&
                        text.removeSuffix("\n\n${lane.question}").lines().let { refs ->
                            refs.size == lane.fileReferences &&
                                refs.all { ref -> ref.startsWith("@file:") }
                        }
                )
        }
    return if (user < 0) null else followingAnswer(fresh.drop(user + 1))
}

internal fun directQuestion(
    lane: ParallelLane,
    rows: List<BranchRow>,
): String? {
    val after = lane.watermark ?: return null
    return rows.firstOrNull { it.id > after && !it.internal && it.role == "user" }?.text?.ifBlank { "附件消息" }
}

private fun followingAnswer(rows: List<BranchRow>): BranchRow? =
    rows
        .asSequence()
        .filterNot { it.internal }
        .takeWhile { it.role != "user" }
        .filter { it.role == "assistant" && it.text.isNotBlank() }
        .lastOrNull()
