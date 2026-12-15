package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun DelegationNoticeBlock(
    p: Palette,
    notice: Part.DelegationNotice,
    title: String? = null,
) {
    val choice = LocalTranscriptDisplay.current
    val holdReading = LocalHoldReadingPosition.current
    val armed = rememberMotionArmed()
    val semantic = LocalHermesSemanticColors.current
    val typography = MaterialTheme.typography
    var open by remember(notice.rawText, notice.delegationId, choice) { mutableStateOf(false) }
    val failed =
        notice.failedCount?.let { it > 0 } == true ||
            notice.rawText.startsWith("[ASYNC DELEGATION TASK FAILED", ignoreCase = true)
    val label =
        buildString {
            append(
                title ?: if (notice.rawText.startsWith("[ASYNC DELEGATION TASK FAILED", ignoreCase = true)) {
                    "子代理任务失败"
                } else {
                    "子代理委派完成"
                },
            )
            notice.taskCount?.let { append(" · ").append(it).append(" 项任务") }
            notice.failedCount?.takeIf { it > 0 }?.let { append(" · ").append(it).append(" 项失败") }
        }
    val containerShape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(containerShape)
            .background(p.surface, containerShape),
    ) {
        TranscriptToggleRow(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .semantics { stateDescription = if (open) "已展开" else "已收起" }
                .clickable(role = Role.Button, onClickLabel = if (open) "收起通知" else "展开通知") {
                    holdReading()
                    open = !open
                }.padding(horizontal = 12.dp),
        ) {
            Icon(
                painterResource(R.drawable.ic_notification),
                null,
                Modifier.size(16.dp),
                tint = if (failed) semantic.danger else p.accent,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                label,
                Modifier.weight(1f),
                color = if (failed) semantic.danger else p.ink2,
                style = typography.labelMedium.tabular(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(16.dp).hermesChevron(open), tint = p.ink2)
        }
        if (open) {
            val bodyShape = RoundedCornerShape(12.dp)
            Column(
                Modifier
                    .fillMaxWidth()
                    .hermesEnter(armed, HermesMotion.REVEAL_MS, HermesMotion.revealRise)
                    .padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
                    .clip(bodyShape)
                    .background(p.chip, bodyShape)
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(10.dp),
            ) {
                SelectionContainer {
                    Text(
                        notice.rawText.ifBlank { notice.displayText.orEmpty() },
                        color = p.ink,
                        style = typography.bodySmall,
                    )
                }
            }
        }
    }
}
