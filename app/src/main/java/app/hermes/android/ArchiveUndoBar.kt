package app.hermes.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** Only the successful archive expires on its own. Failed actions remain reviewable on
 * their original conversation and the list. Never move the reader to another chat. */
@Composable
internal fun BoxScope.ArchiveUndoBar(
    history: ArchiveChanges,
    actions: ShelfActions,
    session: SessionState,
    visible: Boolean,
    list: Boolean,
    botLabels: Map<String, String> = emptyMap(),
) {
    if (history.items.isEmpty()) return
    val invalid = history.items.filterNot(actions::retained)
    if (invalid.isNotEmpty()) SideEffect { invalid.forEach(history::remove) }
    if (!visible) return
    val notices = history.notices.filter { it !in invalid && (list || it.names(session)) }
    val latest = notices.firstOrNull() ?: return
    val latestIssue = if (latest.serverApplied) null else actions.issue(latest.row)
    var expanded by remember(history) { mutableStateOf(false) }
    val timeout =
        LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(
            originalTimeoutMillis = 8000,
            containsText = true,
            containsControls = true,
        ) ?: 8000L
    if (latest.undo && latestIssue == null && !expanded) {
        WhileReaderFocused(history, latest, timeout) {
            delay(timeout)
            history.remove(latest)
        }
    }
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier =
            Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .imePadding()
                .padding(start = 12.dp, end = 12.dp, bottom = if (list) 74.dp else 88.dp)
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .testTag("recent-archive"),
        color = colors.inverseSurface,
        contentColor = colors.inverseOnSurface,
        shape = MaterialTheme.shapes.medium,
        shadowElevation = 4.dp,
    ) {
        Row(
            Modifier.padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val prefix = if (notices.size == 1) "" else "${notices.size} 项 · "
            Text(
                prefix + latest.summary,
                modifier =
                    Modifier.weight(1f).clickable(onClickLabel = "查看最近整理") {
                        expanded = true
                    },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(onClick = {
                if (latest.undo &&
                    latestIssue == null
                ) {
                    actions.review(latest)
                } else {
                    expanded = true
                }
            }) {
                Text(
                    if (latest.undo &&
                        latestIssue == null
                    ) {
                        "撤销"
                    } else {
                        "查看"
                    },
                    color = colors.inversePrimary,
                )
            }
            if (notices.size > 1) {
                TextButton(onClick = {
                    expanded = true
                }) { Text("全部", color = colors.inverseOnSurface) }
            } else {
                TextButton(onClick = {
                    history.remove(latest)
                }) { Text("收起", color = colors.inverseOnSurface) }
            }
        }
    }
    if (expanded) {
        AlertDialog(
            onDismissRequest = { expanded = false },
            containerColor = colors.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = {
                Text(
                    "最近整理",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                )
            },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    for (change in notices) {
                        val botLabel = botLabels[change.target.profile]?.takeIf(String::isNotBlank)
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(change.summary, style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
                            if (botLabel != null) {
                                Text(
                                    botLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                            change.failure?.let { Text(it, color = colors.error) }
                            val restriction =
                                if (change.serverApplied) {
                                    null
                                } else {
                                    actions.issue(
                                        change.row,
                                    )
                                }
                            if (restriction != null) {
                                Text(
                                    restriction.reason,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                HermesButton(
                                    text = if (change.undo) "撤销归档" else "重试",
                                    enabled = restriction == null,
                                    style = HermesButtonStyle.Tonal,
                                    onClick = { actions.review(change) },
                                )
                                HermesButton(
                                    text = "关闭提示",
                                    style = HermesButtonStyle.Text,
                                    onClick = { history.remove(change) },
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                HermesButton(
                    text = "完成",
                    onClick = { expanded = false },
                    style = HermesButtonStyle.Primary,
                )
            },
        )
    }
}
