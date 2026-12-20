package app.hermes.android

import org.json.JSONObject

/** A slash command may change server state before returning its prompt. The two writes are independent. */
internal data class WorkflowReview(
    val name: String,
    val input: String,
    val epoch: String,
    val id: String,
    val prompt: String = "",
    val display: String = "",
    val attempted: Boolean = false,
    val copyOnly: Boolean = false,
    val goalRevision: String = "",
) {
    val argument get() = input.trim().drop(1 + name.length).trim()
    val resume get() =
        name == "goal" &&
            argument.takeWhile { !it.isWhitespace() }.lowercase() in
            setOf("resume", "continue", "unpause")

    fun unavailable(): String? =
        when {
            !isSafeWorkflowDispatchName(name) ||
                input.trim().takeWhile { !it.isWhitespace() }.lowercase() != "/$name" ->
                "无法确认这条指令，原稿已保留"
            argument.codePointCount(0, argument.length) > 2000 -> "指令参数不能超过 2000 字，原稿已保留"
            else -> null
        }

    fun sameEditor(session: SessionState) =
        session.input == input &&
            session.draftAttachments.isEmpty() &&
            !session.queue.hasSources

    fun acceptsGenerated(
        currentEpoch: String,
        currentGoal: SessionGoalSnapshot?,
    ): Boolean =
        !attempted &&
            !copyOnly &&
            !resume &&
            prompt.isNotBlank() &&
            epoch.isNotBlank() &&
            epoch == currentEpoch &&
            (
                name != "goal" ||
                    currentGoal?.goal?.status == "active" &&
                    currentGoal.epoch == epoch &&
                    goalRevision.isNotBlank() &&
                    currentGoal.revision == goalRevision
            )

    fun continuation(
        reply: SafeWorkflowDispatchResult.SendTurn,
        current: SessionGoalSnapshot?,
    ): GoalContinuation? {
        if (name != "goal" ||
            (!resume && reply.goalResume == null) ||
            current == null ||
            current.epoch != epoch ||
            current.goal?.status != "active" ||
            current.revision.isBlank()
        ) {
            return null
        }
        return GoalContinuation(
            epoch,
            current.revision,
            current.goal.title,
            reply.apiText,
            reply.goalResume.orEmpty(),
            id,
        )
    }

    fun generated(
        reply: SafeWorkflowDispatchResult.SendTurn,
        current: SessionGoalSnapshot?,
    ) = copy(
        prompt = reply.apiText,
        display = reply.displayText,
        attempted = false,
        copyOnly =
            resume ||
                reply.goalResume != null ||
                name == "goal" &&
                current?.goal?.status != "active",
        goalRevision = current?.revision.orEmpty(),
    )

    fun encode() =
        JSONObject()
            .put("name", name)
            .put("input", input)
            .put("epoch", epoch)
            .put("id", id)
            .put("prompt", prompt)
            .put("display", display)
            .put("attempted", attempted)
            .put("copyOnly", copyOnly)
            .put("revision", goalRevision)
            .toString()

    companion object {
        fun decode(raw: String?): WorkflowReview? =
            runCatching {
                val o = JSONObject(raw ?: return null)
                WorkflowReview(
                    o.getString("name"),
                    o.getString("input"),
                    o.getString("epoch"),
                    o.getString("id"),
                    o.getString("prompt"),
                    o.getString("display"),
                    o.getBoolean("attempted"),
                    o.getBoolean("copyOnly"),
                    o.getString("revision"),
                ).takeIf { it.id.isNotBlank() && it.epoch.isNotBlank() && it.unavailable() == null }
            }.getOrNull()
    }
}
