package app.hermes.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import org.json.JSONArray
import org.json.JSONObject

internal enum class SessionIssue {
    Access,
    Receipt,
    Sending,
    DraftStore,
    FirstTurn,
    Sources,
    Attachments,
    Rewrite,
    Interjection,
    Group,
    Stop,
    StopOutcome,
    Organization
}

/** A new instance is a new acknowledgement target, even if two attempts have identical text. */
internal class SessionNotice(
    val text: String,
    val issue: SessionIssue? = null,
    val operation: String = ""
) {
    val key get() = issue to operation
}

internal fun List<SessionNotice>.encodeNotices(): String = JSONArray().also { array ->
    for (item in this) {
        val issue = item.issue ?: continue
        array.put(
            JSONObject().put(
                "issue",
                issue.name
            ).put("operation", item.operation).put("text", item.text)
        )
    }
}.toString()

internal fun decodeSessionNotices(raw: String?): List<SessionNotice> {
    val array = raw?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return emptyList()
    return (0 until array.length()).mapNotNull { index ->
        val row = array.optJSONObject(index) ?: return@mapNotNull null
        val issue =
            SessionIssue.entries.firstOrNull { it.name == row.optString("issue") }
                ?: return@mapNotNull null
        val text =
            (row.opt("text") as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        SessionNotice(text, issue, row.optString("operation"))
    }.distinctBy { it.key }
}

internal class SessionFeedback(private val save: (List<SessionNotice>) -> Unit) {
    private var issues by mutableStateOf(emptyList<SessionNotice>())
    private var brief by mutableStateOf<SessionNotice?>(null)
    val current get() = issues.firstOrNull() ?: brief
    val count get() = issues.size
    fun pendingReviewIds() = issues.filter {
        it.issue == SessionIssue.Interjection
    }.map { it.operation }
    fun pendingStop() = issues.firstOrNull { it.issue == SessionIssue.Stop }

    fun draftSubmitted(queued: List<QueuedPrompt>) {
        update(
            issues.filterNot { item ->
                item.issue == SessionIssue.Sending && queued.none { it.id == item.operation }
            }
        )
    }

    fun bind(stored: List<SessionNotice>) {
        brief = null
        issues = stored
    }

    fun transient(message: String?) {
        brief = message?.takeIf { it.isNotBlank() }?.let(::SessionNotice)
    }

    fun report(issue: SessionIssue, message: String, operation: String = "") {
        if (message.isBlank()) return
        val next = SessionNotice(message, issue, operation)
        brief = null
        update(listOf(next) + issues.filterNot { it.key == next.key })
    }

    fun resolve(issue: SessionIssue, operation: String? = null) {
        update(
            issues.filterNot {
                it.issue == issue &&
                    (operation == null || operation == it.operation)
            }
        )
    }

    fun acknowledge(shown: SessionNotice) {
        if (shown === brief) {
            brief = null
        } else {
            update(issues.filterNot { it === shown })
        }
    }

    private fun update(next: List<SessionNotice>) {
        if (issues == next) return
        issues = next
        save(issues)
    }
}

/** Keep a single compact row above the keyboard. Reading the full text never acknowledges other issues. */
@Composable
internal fun SessionIssueRow(
    feedback: SessionFeedback,
    notice: SessionNotice,
    action: String? = null,
    onReview: () -> Unit = {}
) {
    var expanded by remember(notice) { mutableStateOf(false) }
    val count = feedback.count
    val label = if (count > 1) "下一条 · $count" else "知道了"
    Row(
        Modifier.fillMaxWidth().testTag("session-issue"),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            notice.text,
            Modifier.weight(1f).clickable(onClickLabel = "查看完整提示") { expanded = true },
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        if (action != null) TextButton(onClick = onReview) { Text(action) }
        TextButton(onClick = { feedback.acknowledge(notice) }) { Text(label) }
    }
    if (expanded) {
        AlertDialog(
            onDismissRequest = { expanded = false },
            text = { Text(notice.text, Modifier.verticalScroll(rememberScrollState())) },
            dismissButton = { TextButton(onClick = { expanded = false }) { Text("返回") } },
            confirmButton = {
                TextButton(onClick = { feedback.acknowledge(notice) }) { Text(label) }
            }
        )
    }
}
