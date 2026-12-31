package app.hermes.android

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesMotionTokens
import app.hermes.android.designsystem.hermesChevron

@Composable
internal fun TranscriptToggleRow(
    modifier: Modifier,
    horizontalArrangement: Arrangement.Horizontal = Arrangement.Start,
    content: @Composable RowScope.() -> Unit,
) {
    // Keep quick taps on a disclosure from selecting its label inside the transcript.
    DisableSelection {
        Row(modifier, horizontalArrangement = horizontalArrangement, verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

internal fun ProcessGroup.processSummaryText(locale: HermesLocale): String =
    when (locale) {
        HermesLocale.EN ->
            when {
                !failed -> if (steps == 1) "Process · 1 step" else "Process · $steps steps"
                failedSteps == null -> "Process · A step failed"
                steps == 1 -> "Process · 1 step failed"
                else -> "Process · $failedSteps of $steps steps failed"
            }
        HermesLocale.AR ->
            when {
                !failed -> "التنفيذ · الخطوات (\u2068%1\$d\u2069)".format(locale.toJavaLocale(), steps)
                failedSteps == null -> "التنفيذ · لم تنجح إحدى الخطوات"
                else ->
                    "التنفيذ · خطوات فشلت (\u2068%1\$d\u2069 من \u2068%2\$d\u2069)".format(locale.toJavaLocale(), failedSteps, steps)
            }
        else ->
            when {
                !failed -> "执行过程 · $steps 步"
                failedSteps == null -> "执行过程 · 有步骤未成功"
                else -> "执行过程 · $steps 步中有 $failedSteps 步失败"
            }
    }

@Composable
internal fun ProcessSummary(
    p: Palette,
    group: ProcessGroup,
    open: Boolean,
    toggle: () -> Unit,
) {
    val locale = LocalHermesLocale.current
    val action =
        when (locale) {
            HermesLocale.EN -> if (open) "Collapse process" else "Expand process"
            HermesLocale.AR -> if (open) "طي الخطوات" else "توسيع الخطوات"
            else -> if (open) "收起执行过程" else "展开执行过程"
        }
    val holdReading = LocalHoldReadingPosition.current
    TranscriptToggleRow(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .semantics {
                stateDescription =
                    when (locale) {
                        HermesLocale.EN -> if (open) "Expanded" else "Collapsed"
                        HermesLocale.AR -> if (open) "موسّع" else "مطوي"
                        else -> if (open) "已展开" else "已折叠"
                    }
            }.clickable(role = Role.Button, onClickLabel = action) {
                holdReading()
                toggle()
            },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(16.dp).hermesChevron(open), tint = p.ink2)
        val coverage = if (open) null else LocalToolLocations.current.summary(group.targets)
        ToolLabels(Modifier.weight(1f)) {
            Text(group.processSummaryText(locale), color = p.ink2, fontSize = 13.sp)
            if (coverage != null) DeviceBadge(p, coverage.device, coverage.mixed, locale = locale)
            val activity = group.activity?.let { localizeLiveProcessLabel(it, locale) }.takeUnless { open }
            if (activity != null) {
                val duration = if (rememberReducedMotion()) 0 else HermesMotionTokens.Durations.RevealMs
                Crossfade(activity, animationSpec = tween(duration), label = "当前动作") {
                    Text(it, color = p.accent, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
