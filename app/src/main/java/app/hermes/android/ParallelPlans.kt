package app.hermes.android

import android.annotation.SuppressLint
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.WeakHashMap

internal sealed interface ParallelRoute {
    data object Library : ParallelRoute

    data class Context(
        val sessionId: String,
    ) : ParallelRoute
}

internal data class ForkSource(
    val session: SessionState,
    val message: ChatMsg,
)

internal data class ParallelAnchor(
    val sessionId: String,
    val rowId: Long,
    val role: String,
    val excerpt: String,
    val title: String,
)

internal fun ForkSource.anchor(): ParallelAnchor {
    val id = session.sessionId?.takeUnless { it.isBlank() || session.placeholderSid }
    val row = message.serverId?.takeIf { it > 0L }
    if (id == null || row == null) throw ParallelFailure("消息同步后即可创建方案")
    if (session.directoryViewOnly || session.directoryLegacy) throw ParallelFailure("这个会话仅能查看，无法创建并行方案。")
    if (session.previewUnavailable ||
        session.stale ||
        session.showingPreview ||
        session.hostedRoomKey != null ||
        session.messages.singleOrNull { it.serverId == row } != message
    ) {
        throw ParallelFailure("原消息已变化。请重新选择。")
    }
    val body =
        if (message.isTimelineQuestion()) {
            message.timelineDisplayBody()
        } else {
            message.replyBodyForActions() ?: throw ParallelFailure("请选择已同步的提问或完整回答。")
        }
    return ParallelAnchor(id, row, message.role, body.trimStart().take(240), session.displayTitle)
}

internal data class BranchFence(
    val sessionId: String,
    val revision: Long,
    val generation: Long,
    val copiedPrefixHash: String? = null,
)

internal data class ParallelLane(
    val id: String,
    val question: String,
    val fence: BranchFence? = null,
    val child: String? = null,
    val copied: Int? = null,
    val watermark: Long? = null,
    val submitted: Boolean = false,
    val direct: Boolean = false,
    val opened: Boolean = false,
    val fileReferences: Int = 0,
) {
    val submissionId: String get() = "parallel-$id"
}

internal data class ParallelPlan(
    val id: String,
    val anchor: ParallelAnchor,
    val lanes: List<ParallelLane>,
)

internal class ParallelFailure(
    message: String,
    val sessionIdentityChanged: Boolean = false,
) : Exception(message)

internal class ParallelStore private constructor(
    private val decoded: Decoded,
    private val read: () -> String?,
    private val write: (String) -> Boolean,
) {
    private class Decoded(
        var raw: String? = null,
        var plans: List<ParallelPlan> = emptyList(),
    )

    constructor(read: () -> String?, write: (String) -> Boolean) : this(Decoded(), read, write)

    @SuppressLint("ApplySharedPref")
    constructor(prefs: SharedPreferences) : this(
        synchronized(lock) { byPreferences.getOrPut(prefs) { Decoded() } },
        { prefs.getString("parallel_plans_v1", null) },
        { prefs.edit().putString("parallel_plans_v1", it).commit() },
    )

    fun list(): List<ParallelPlan> =
        synchronized(lock) {
            val raw = read()
            if (raw == decoded.raw) return@synchronized decoded.plans
            decoded.raw = null
            decoded.plans = emptyList()
            if (raw == null) return@synchronized emptyList()
            try {
                val all = JSONArray(raw)
                List(all.length()) { index -> decodePlan(all.getJSONObject(index)) }.also { plans ->
                    require(plans.distinctBy { it.id }.size == plans.size)
                    decoded.raw = raw
                    decoded.plans = plans
                }
            } catch (_: Exception) {
                throw ParallelFailure("本机的并行方案记录无法读取，已保留原记录。")
            }
        }

    fun get(id: String): ParallelPlan = list().firstOrNull { it.id == id } ?: throw ParallelFailure("找不到这组并行方案。")

    /** Only an explicit branch open or creation can confirm the copied prefix. Retain failed receipts. */
    fun confirmForkSnapshot(
        child: String,
        snapshot: JSONObject,
    ): Long? =
        synchronized(lock) {
            for (group in list()) {
                val lane = group.lanes.firstOrNull { it.child == child } ?: continue
                lane.watermark?.let { return@synchronized it }
                val watermark = snapshot.copiedWatermark(child, checkNotNull(lane.copied), lane.fence?.copiedPrefixHash)
                changeLane(group.id, lane.id) { it.copy(watermark = watermark) }
                return@synchronized watermark
            }
            null
        }

    fun openedChild(id: String) {
        synchronized(lock) {
            val plans = list()
            for (group in plans) {
                val lane = group.lanes.firstOrNull { it.direct && it.child == id && !it.opened } ?: continue
                changeLane(group.id, lane.id) { it.copy(opened = true) }
                return
            }
        }
    }

    /** An unfinished tap keeps its request id, even if the gateway already committed before a disconnect. */
    fun directFork(anchor: ParallelAnchor): Pair<ParallelPlan, ParallelLane> =
        synchronized(lock) {
            if (anchor.role !in setOf("assistant", "user") || anchor.excerpt.isBlank()) {
                throw ParallelFailure("请选择已同步的提问或完整回答。")
            }
            val plans = list()
            val groups =
                plans.filter {
                    it.anchor.role == anchor.role &&
                        it.anchor.excerpt == anchor.excerpt &&
                        it.anchor.rowId == anchor.rowId &&
                        (it.anchor.sessionId == anchor.sessionId || it.lanes.any { lane -> lane.fence?.sessionId == anchor.sessionId })
                }
            for (group in groups) {
                group.lanes.firstOrNull { it.direct && !it.opened }?.let { return@synchronized group to it }
            }
            val entry = ParallelLane(Api.newIdempotencyKey(), "", direct = true)
            val previous = groups.firstOrNull { it.lanes.size == 1 && it.lanes.first().child != null }
            val group =
                previous?.copy(lanes = previous.lanes + entry)
                    ?: ParallelPlan(Api.newIdempotencyKey(), anchor, listOf(entry))
            save(listOf(group) + plans.filterNot { it.id == group.id })
            group to entry
        }

    fun create(
        anchor: ParallelAnchor,
        questions: List<String>,
    ): ParallelPlan =
        synchronized(lock) {
            if (anchor.role != "assistant" || anchor.excerpt.isBlank()) throw ParallelFailure("请选择一条已经完成的助手回答。")
            require(questions.size in 1..2 && questions.none(String::isBlank))
            val plan =
                ParallelPlan(
                    Api.newIdempotencyKey(),
                    anchor,
                    questions.map { ParallelLane(Api.newIdempotencyKey(), it.trim()) },
                )
            save(listOf(plan) + list())
            plan
        }

    fun changeLane(
        planId: String,
        laneId: String,
        change: (ParallelLane) -> ParallelLane,
    ): ParallelLane =
        synchronized(lock) {
            val plans = list()
            val plan = plans.first { it.id == planId }
            val before = plan.lanes.first { it.id == laneId }
            val after = change(before)
            val updated = plan.copy(lanes = plan.lanes.map { if (it.id == laneId) after else it })
            save(plans.map { if (it.id == planId) updated else it })
            after
        }

    fun addQuestion(
        planId: String,
        question: String,
    ): ParallelPlan =
        synchronized(lock) {
            val plans = list()
            val plan = plans.first { it.id == planId }
            if (plan.lanes.size != 1 || question.isBlank()) throw ParallelFailure("这组方案已经有两条分支。")
            if (plan.anchor.role != "assistant") throw ParallelFailure("请从助手回答下的 Fork 创建新分支。")
            val updated = plan.copy(lanes = plan.lanes + ParallelLane(Api.newIdempotencyKey(), question.trim()))
            save(plans.map { if (it.id == planId) updated else it })
            updated
        }

    private fun save(plans: List<ParallelPlan>) {
        val json = JSONArray()
        plans.forEach { json.put(encodePlan(it)) }
        val raw = json.toString()
        if (!write(raw)) throw ParallelFailure("并行方案未能保存到手机，稍后重试。")
        decoded.raw = raw
        decoded.plans = plans.toList()
        changes.value++
    }

    companion object {
        private val lock = Any()
        private val byPreferences = WeakHashMap<SharedPreferences, Decoded>()
        val changes = MutableStateFlow(0L)
    }
}

private fun encodePlan(plan: ParallelPlan): JSONObject {
    val anchor = plan.anchor
    val lanes = JSONArray()
    for (lane in plan.lanes) {
        val f = lane.fence
        lanes.put(
            JSONObject()
                .put("id", lane.id)
                .put("question", lane.question)
                .put("owner", f?.sessionId)
                .put("revision", f?.revision)
                .put("generation", f?.generation)
                .put("prefix_hash", f?.copiedPrefixHash)
                .put("child", lane.child)
                .put("copied", lane.copied)
                .put("watermark", lane.watermark)
                .put("submitted", lane.submitted)
                .put("direct", lane.direct)
                .put("opened", lane.opened),
        )
    }
    return JSONObject()
        .put("id", plan.id)
        .put("source", anchor.sessionId)
        .put("row", anchor.rowId)
        .put("role", anchor.role)
        .put("excerpt", anchor.excerpt)
        .put("title", anchor.title)
        .put("lanes", lanes)
}

private fun decodePlan(json: JSONObject): ParallelPlan {
    val id = json.getString("id")
    val anchor =
        ParallelAnchor(
            json.getString("source"),
            json.getLong("row"),
            json.getString("role"),
            json.getString("excerpt"),
            json.getString("title"),
        )
    require(id.isNotBlank() && anchor.sessionId.isNotBlank() && anchor.rowId > 0 && anchor.role in setOf("user", "assistant"))
    val rows = json.getJSONArray("lanes")
    require(rows.length() in 1..2)
    val lanes =
        List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val fence =
                if (row.has("owner") || row.has("revision") || row.has("generation")) {
                    BranchFence(
                        row.getString("owner"),
                        row.getLong("revision"),
                        row.getLong("generation"),
                        if (row.has("prefix_hash")) row.getString("prefix_hash") else null,
                    ).also {
                        require(it.sessionId.isNotBlank() && it.revision >= 0 && it.generation >= 0)
                    }
                } else {
                    null
                }
            ParallelLane(
                row.getString("id"),
                row.getString("question"),
                fence,
                row.nativeText("child").takeIf(String::isNotBlank),
                if (row.has("copied")) row.getInt("copied") else null,
                if (row.has("watermark")) row.getLong("watermark") else null,
                row.getBoolean("submitted"),
                row.optBoolean("direct"),
                row.optBoolean("opened"),
            ).also { lane ->
                require(lane.id.isNotBlank() && (lane.question.isNotBlank() || lane.direct))
                require(!lane.direct || (lane.question.isEmpty() && !lane.submitted))
                require(!lane.opened || (lane.direct && lane.child != null))
                require((lane.child == null) == (lane.copied == null))
                require(lane.child == null || (fence != null && lane.child != fence.sessionId && checkNotNull(lane.copied) > 0))
                require(lane.watermark == null || (lane.child != null && lane.watermark > 0))
                require(!lane.submitted || lane.watermark != null)
            }
        }
    require(lanes.distinctBy { it.id }.size == lanes.size)
    return ParallelPlan(id, anchor, lanes)
}
