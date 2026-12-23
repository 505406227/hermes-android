package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Kept only by this parent session. A superseded draft may be read but is never offered to another run. */
internal class SubagentEditors {
    private var location: TaskLocation? = null
    private val saved = mutableListOf<ReviewedSubagent>()
    private val previous = mutableListOf<ReviewedSubagent>()

    fun clear() {
        saved.clear()
        previous.clear()
        location = null
    }

    fun bind(parent: TaskLocation?): SubagentEditors {
        val original = location
        if (parent != original) {
            if (parent != null &&
                original != null &&
                original.owner == parent.owner &&
                original.sessionKey == parent.sessionKey &&
                original.sessionId == parent.sessionId &&
                original.sessionEpoch == parent.sessionEpoch &&
                original.accessRevision == parent.accessRevision
            ) {
                previous += saved.filter { it.retained() && it.draft.isNotBlank() }
                saved.clear()
            } else {
                clear()
            }
            location = parent
        }
        return this
    }

    fun select(
        row: SubagentRosterItem,
        retained: () -> Boolean,
    ): ReviewedSubagent {
        saved.removeAll { !it.retained() }
        val matched = saved.singleOrNull { it.row.sameInstance(row) }
        if (matched != null) {
            matched.update(row)
            return matched
        }
        return ReviewedSubagent(row, retained).also(saved::add)
    }

    fun prune(active: List<ReviewedSubagent>) {
        saved.removeAll { !it.retained() || it.discardable && it !in active }
        previous.removeAll { !it.retained() || it.draft.isBlank() }
    }

    fun inactive(active: List<ReviewedSubagent>): List<ReviewedSubagent> =
        (previous + saved).filter { it.retained() && it.draft.isNotBlank() && (it !in active || !it.row.controlEligible) }
}

internal class ReviewedSubagent(
    initial: SubagentRosterItem,
    val retained: () -> Boolean,
) {
    var row by mutableStateOf(initial)
        private set
    var draft by mutableStateOf("")
    var busy by mutableStateOf(false)
    var feedback by mutableStateOf<String?>(null)
    var tail by mutableStateOf<SubagentTailSnapshot?>(null)
    var tailIssue by mutableStateOf<String?>(null)
    var readingTail by mutableStateOf(false)
    var interruptRequested by mutableStateOf(false)
    val discardable get() = draft.isBlank() && !busy && !interruptRequested && feedback == null

    fun update(new: SubagentRosterItem) {
        require(row.sameInstance(new))
        row = new
    }
}

internal fun SubagentRosterItem.matchesTimeline(task: Part.Subagent): Boolean {
    val stamp = execution ?: return false
    val transcript = task.childSessionId?.takeIf(String::isNotBlank)
    val delegation = task.delegationId.takeIf(String::isNotBlank)
    if (transcript == null && delegation == null) return false
    return (transcript == null || stamp.transcript == transcript) &&
        (delegation == null || stamp.delegation == delegation) &&
        (task.parentSubagentId.isBlank() || task.parentSubagentId == stamp.parent) &&
        (task.goal.isBlank() || goal == task.goal.take(512)) &&
        (task.model.isNullOrBlank() || model == task.model)
}
