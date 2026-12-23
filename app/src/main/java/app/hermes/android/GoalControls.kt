package app.hermes.android

import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

internal data class SessionObjective(
    val title: String,
    val status: String,
    val used: Int,
    val max: Int,
    val reason: String,
    val wait: String,
    val criteria: List<String>,
    val details: List<String>,
) {
    val next: String get() =
        when {
            status == "done" || status == "completed" -> "目标已完成"
            status == "paused" -> "已暂停，等你确认继续"
            wait.isNotBlank() -> wait
            status == "active" -> "由 Hermes 继续执行"
            else -> "当前状态为 $status"
        }
}

internal data class SessionGoalSnapshot(
    val epoch: String,
    val revision: String,
    val goal: SessionObjective?,
    val loop: String?,
    val heartbeat: String?,
    val updated: String?,
) {
    fun accepts(
        change: GoalChange,
        features: HermesFeatures,
    ): Boolean {
        if (goal == null ||
            revision.isBlank() ||
            epoch.isBlank() ||
            this != change.before
        ) {
            return false
        }
        return when (change.action) {
            GoalAction.Edit ->
                features.goalEdit &&
                    goal.status in setOf("active", "paused") &&
                    change.text.isNotBlank() &&
                    change.text.trim() != goal.title
            GoalAction.Pause -> goal.status == "active"
            GoalAction.Resume -> goal.status == "paused"
        }
    }

    fun accepts(next: GoalContinuation): Boolean =
        goal != null &&
            goal.status == "active" &&
            goal.title == next.title &&
            epoch == next.epoch &&
            epoch.isNotBlank() &&
            revision == next.revision &&
            revision.isNotBlank()
}

private fun JSONObject.goalTime(key: String): String? {
    val seconds = optDouble(key).takeIf { it.isFinite() && it > 0 } ?: return null
    val formatter = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    return formatter.format(Date((seconds * 1000).toLong()))
}

private fun JSONObject.goalWait(): String {
    val hint =
        when (opt("type") as? String) {
            "until" -> goalTime("until_at")?.let { "等到 $it" } ?: "等待指定时间"
            "session" -> "等待会话 ${nativeText("target")}"
            "pid" -> "等待进程 ${opt("target")}"
            else -> "正在等待"
        }
    return listOf(hint, nativeText("reason")).filter { it.isNotBlank() }.joinToString(" · ")
}

private fun JSONObject.goalSchedule(): String =
    buildList {
        add(nativeText("prompt"))
        add(
            when {
                opt("status") == "paused" -> "已暂停"
                opt("awaiting_response") == true -> "等候回复"
                opt("deferred_by_goal") == true -> "等待当前目标"
                opt("status") == "active" -> "执行中"
                else -> nativeText("status")
            },
        )
        add(nativeText("paused_reason"))
        optDouble("interval_seconds")
            .takeIf {
                it.isFinite() && it > 0
            }?.let { add("间隔 ${it.toLong()} 秒") }
        goalTime("next_due_at")?.let { add("下次 $it") }
    }.filter { it.isNotBlank() }.joinToString(" · ")

internal fun JSONObject.checkedGoal(
    profile: String,
    id: String,
    epoch: String,
): SessionGoalSnapshot? {
    if (listOfNotNull(this, optJSONObject("control"), optJSONObject("dispatch")).any { row ->
            !row.matchesActionOwner(profile, id) ||
                !row.actionSignalsAgree() ||
                listOfNotNull(row, row.optJSONObject("ref")).any {
                    it.has("replay_epoch") &&
                        it.opt("replay_epoch") != epoch ||
                        it.has("profile_name") &&
                        it.opt("profile_name") != profile ||
                        it.has("bot_profile") &&
                        it.opt("bot_profile") != profile
                }
        }
    ) {
        throw NativeTurnUnconfirmed()
    }
    return sessionGoal(epoch)
}

internal fun JSONObject.sessionGoal(epoch: String): SessionGoalSnapshot? {
    if (hasReceiptError()) return null
    val control = optJSONObject("control") ?: return null
    if (control.hasReceiptError()) return null
    val revision = control.opt("revision") as? String ?: return null
    if (epoch.isBlank() ||
        listOf("goal", "loop", "heartbeat").any {
            !control.has(it) ||
                !control.isNull(it) &&
                control.optJSONObject(it) == null
        }
    ) {
        return null
    }
    val goal =
        control.optJSONObject("goal")?.run {
            val title = nativeText("title").takeIf(String::isNotBlank) ?: return null
            val status = nativeText("status").takeIf(String::isNotBlank) ?: return null
            val subgoals = optJSONArray("subgoals")
            val contract = optJSONObject("contract")
            SessionObjective(
                title,
                status,
                optInt("turns_used"),
                optInt("max_turns"),
                nativeText("paused_reason").ifBlank { nativeText("last_reason") },
                optJSONObject("wait_barrier")?.goalWait().orEmpty(),
                List(subgoals?.length() ?: 0) {
                    subgoals?.opt(it) as? String ?: ""
                }.filter { it.isNotBlank() },
                listOf(
                    "outcome" to "预期结果",
                    "verification" to "核验",
                    "constraints" to "约束",
                    "boundaries" to "边界",
                    "stop_when" to "停止条件",
                ).mapNotNull { (field, label) ->
                    contract?.nativeText(field)?.takeIf(String::isNotBlank)?.let { "$label · $it" }
                },
            )
        }
    return SessionGoalSnapshot(
        epoch,
        revision,
        goal,
        control.optJSONObject("loop")?.goalSchedule(),
        control.optJSONObject("heartbeat")?.goalSchedule(),
        control.goalTime("updated_at"),
    )
}

internal enum class GoalAction(
    val wire: String,
    val label: String,
) {
    Edit("goal.edit", "修改目标"),
    Pause("goal.pause", "暂停目标"),
    Resume("goal.resume", "继续目标"),
}

internal data class GoalChange(
    val before: SessionGoalSnapshot,
    val action: GoalAction,
    val text: String = "",
) {
    fun params(sessionId: String) =
        JSONObject().put("session_id", sessionId).put("action", action.wire).apply {
            if (action == GoalAction.Edit) {
                put(
                    "args",
                    JSONObject()
                        .put(
                            "expected_title",
                            requireNotNull(before.goal).title,
                        ).put("text", text.trim()),
                )
            }
        }

    fun acknowledged(result: SessionGoalSnapshot?): Boolean {
        val goal = result?.goal ?: return false
        if (before.goal == null ||
            before.epoch != result.epoch ||
            result.revision.isBlank() ||
            result.revision == before.revision
        ) {
            return false
        }
        return when (action) {
            GoalAction.Edit -> goal.title == text.trim() && goal.status == before.goal.status
            GoalAction.Pause -> goal.title == before.goal.title && goal.status == "paused"
            GoalAction.Resume -> goal.title == before.goal.title && goal.status == "active"
        }
    }
}

internal data class GoalDraft(
    val original: String,
    val text: String,
) {
    fun encode() = JSONObject().put("original", original).put("text", text).toString()

    companion object {
        fun decode(raw: String?): GoalDraft? =
            runCatching {
                val json = JSONObject(raw ?: return null)
                GoalDraft(json.getString("original"), json.getString("text"))
            }.getOrNull()
    }
}

/** The owner deliberately separates activating a goal from submitting its generated next turn.
 * Retain the exact prompt; an edited string would silently bypass the server's round check. */
internal data class GoalContinuation(
    val epoch: String,
    val revision: String,
    val title: String,
    val message: String,
    val token: String,
    val id: String,
    val attempted: Boolean = false,
    val receipt: PromptActionReceipt? = null,
) {
    fun params(sessionId: String): JSONObject =
        JSONObject()
            .put("session_id", sessionId)
            .put("submission_id", id)
            .put("text", message)
            .put("goal_resume", token)
            .put("display_kind", "hidden")

    fun encode() =
        JSONObject()
            .put("epoch", epoch)
            .put("revision", revision)
            .put("title", title)
            .put("message", message)
            .put("token", token)
            .put("id", id)
            .put("attempted", attempted)
            .put("receipt", receipt?.json())
            .toString()

    companion object {
        fun decode(raw: String?): GoalContinuation? =
            runCatching {
                val json = JSONObject(raw ?: return null)
                GoalContinuation(
                    json.getString("epoch"),
                    json.getString("revision"),
                    json.getString("title"),
                    json.getString("message"),
                    json.getString("token"),
                    json.getString("id"),
                    json.getBoolean("attempted") || json.has("receipt"),
                    PromptActionReceipt.decode(json.optJSONObject("receipt"))?.takeIf {
                        it.submission == json.opt("id") &&
                            it.epoch == json.opt("epoch") &&
                            it.original.isEmpty()
                    },
                ).takeIf { it.message.isNotBlank() && it.id.isNotBlank() }
            }.getOrNull()

        fun from(
            reply: JSONObject,
            current: SessionGoalSnapshot,
        ): GoalContinuation? {
            val dispatch = reply.optJSONObject("dispatch") ?: return null
            val goal = current.goal ?: return null
            val message = dispatch.nativeText("message")
            if (goal.status != "active" ||
                dispatch.opt("type") != "send" ||
                message.isBlank()
            ) {
                return null
            }
            return GoalContinuation(
                current.epoch,
                current.revision,
                goal.title,
                message,
                reply.nativeText("goal_resume"),
                Api.newIdempotencyKey(),
            )
        }
    }
}

private val goalResumeToken = Regex("""\d+(?:\.\d+)?:\d+(?:\.\d+)?:([1-9]\d{0,8}):([a-f0-9]{64})""")

internal fun JSONObject.validGoalContinuation(): Boolean {
    val text = nativeText("text")
    val token = nativeText("goal_resume")
    if (length() != 5 ||
        text.isBlank() ||
        nativeText("session_id").isBlank() ||
        nativeText("submission_id").isBlank() ||
        opt("display_kind") != "hidden" ||
        token.length !in 1..128
    ) {
        return false
    }
    val match = goalResumeToken.matchEntire(token)?.groupValues ?: return false
    return text.codePointCount(0, text.length) == match[1].toIntOrNull() &&
        phoneTextDigest(text) == match[2]
}

internal fun JSONObject.validGoalChange(): Boolean =
    nativeText("session_id").isNotBlank() &&
        when (opt("action") as? String) {
            "goal.pause", "goal.resume" -> length() == 2
            "goal.edit" ->
                length() == 3 &&
                    optJSONObject("args")?.run {
                        length() == 2 &&
                            nativeText("expected_title").isNotBlank() &&
                            nativeText("text").isNotBlank()
                    } == true
            else -> false
        }
