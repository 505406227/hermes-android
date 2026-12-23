package app.hermes.android

import androidx.compose.runtime.staticCompositionLocalOf

/** A compact transcript row may ask to read a child. It never conveys authority to act. */
internal class SubagentReadingRequest private constructor(
    private val entry: SubagentBottomRoundEntry?,
    private val notice: Part.DelegationNotice?,
) {
    constructor(row: SubagentBottomRoundEntry) : this(row, null)
    constructor(report: Part.DelegationNotice) : this(null, report)

    fun find(rows: List<AgentActivity>): AgentActivity? =
        rows.singleOrNull { row ->
            when {
                entry != null -> {
                    val task = row.task
                    task != null &&
                        task.subagentId == entry.subagentId &&
                        row.child == entry.childSessionId &&
                        task.delegationId == entry.delegationId &&
                        task.taskIndex == entry.taskIndex &&
                        (task.goal.isBlank() || task.goal == entry.goal)
                }
                notice != null -> {
                    val body = notice.rawText.ifBlank { notice.displayText.orEmpty() }
                    val id = notice.delegationId
                    body.isNotBlank() &&
                        row.report == body &&
                        (id.isNullOrBlank() || row.id == "report:$id" || row.task?.delegationId == id)
                }
                else -> false
            }
        }
}

internal val LocalSubagentReader = staticCompositionLocalOf<((SubagentReadingRequest) -> Unit)?> { null }

internal data class SubagentFocus(
    val id: String,
    val child: String?,
    val delegation: String?,
    val index: Int?,
    val execution: SubagentExecution?,
) {
    fun matches(row: AgentActivity): Boolean =
        id == row.id &&
            child == row.child &&
            delegation == row.task?.delegationId &&
            index == row.task?.taskIndex &&
            (execution == row.roster?.execution || execution == null && !child.isNullOrBlank())
}

internal fun AgentActivity.focus() =
    SubagentFocus(
        id,
        child,
        task?.delegationId,
        task?.taskIndex,
        roster?.execution,
    )
