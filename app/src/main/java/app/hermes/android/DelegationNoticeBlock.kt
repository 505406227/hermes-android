package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal val ReportCaption.status: SubState get() = if (failed) SubState.FAILED else SubState.DONE

internal fun ReportCaption.label(count: Int?): String =
    title ?: count?.let { "子代理 · $it 项任务" } ?: "子代理任务"

@Composable
internal fun DelegationNoticeBlock(
    p: Palette,
    notice: Part.DelegationNotice,
    title: String? = null,
) {
    val caption = remember(notice) { notice.caption() }
    AgentStatusLine(title ?: caption.label(notice.taskCount), caption.status, p)
}

@Composable
internal fun SubagentLines(p: Palette, state: SubagentBottomRoundState) {
    if (state.entries.isEmpty()) return
    Column(Modifier.fillMaxWidth().testTag("subagent-summary").semantics { stateDescription = formatSubagentBottomRoundLabel(state) }.padding(vertical = 3.dp)) {
        for (entry in state.entries) AgentStatusLine(entry.goal, subStateOf(entry.status), p)
    }
}

@Composable
internal fun AgentStatusLine(title: String, status: SubState, p: Palette = LocalPalette.current) {
    val colors = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val dot = when (status) {
        SubState.DONE -> semantic.success
        SubState.FAILED -> semantic.danger
        SubState.RUNNING -> colors.primary
        SubState.QUEUED -> semantic.warning
        else -> colors.outline
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Text(
            sanitizeFreeTextHostPaths(title).replace('\n', ' ').ifBlank { "子代理任务" },
            Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall,
            color = p.ink2,
        )
        Box(Modifier.size(7.dp).background(dot, CircleShape))
        Text(status.label, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1)
    }
}
