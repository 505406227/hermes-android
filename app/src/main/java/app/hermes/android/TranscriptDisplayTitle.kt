package app.hermes.android

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TranscriptDisplayTitle(
    palette: Palette,
    title: String,
    settings: TranscriptDisplaySettings,
    modifier: Modifier,
    onOpenBranches: (() -> Unit)? = null,
    onInviteGroup: (() -> Unit)? = null,
    onViewGroup: (() -> Unit)? = null,
    onPrepareMeeting: (() -> Unit)? = null,
    meetingLabel: String = "筹备工作群",
    onTranscriptTool: ((TranscriptTool) -> Unit)? = null,
    actions: List<Pair<String, () -> Unit>> = emptyList(),
    structuredActions: List<ConversationAction> = emptyList(),
    runtimeSummary: RuntimeSummary? = null,
    parameterState: SessionParameterState? = null,
    onOpenModelParameters: (() -> Unit)? = null,
    contextSummary: SessionContextSummary? = null,
    onOpenContextUsage: (() -> Unit)? = null,
) {
    var sheetOpen by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val containerColor by animateColorAsState(
        targetValue = if (sheetOpen) scheme.secondaryContainer else scheme.surfaceContainerLow,
        animationSpec = HermesMotion.effectsFastSpec<Color>(),
        label = "标题胶囊底色",
    )
    val contentColor by animateColorAsState(
        targetValue = if (sheetOpen) scheme.onSecondaryContainer else scheme.onSurface,
        animationSpec = HermesMotion.effectsFastSpec<Color>(),
        label = "标题胶囊文字",
    )

    Box(modifier, contentAlignment = Alignment.Center) {
        Box(
            modifier =
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = "会话显示方式",
                        onClick = { sheetOpen = true },
                    ).semantics {
                        contentDescription = "会话显示方式"
                        stateDescription = settings.choice.mode.label
                    },
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = CircleShape,
                color = containerColor,
                contentColor = contentColor,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = title,
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.titleMediumEmphasized,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_right),
                        contentDescription = null,
                        modifier =
                            Modifier
                                .size(14.dp)
                                .hermesChevron(open = sheetOpen, closedDegrees = 90f, openDegrees = -90f),
                        tint = if (sheetOpen) contentColor else palette.ink2,
                    )
                }
            }
        }
    }

    if (sheetOpen) {
        val resolvedActions =
            if (structuredActions.isNotEmpty()) {
                structuredActions
            } else {
                synthesizeConversationActions(
                    onTranscriptTool = onTranscriptTool,
                    actions = actions,
                    onInviteGroup = onInviteGroup,
                    onViewGroup = onViewGroup,
                    onPrepareMeeting = onPrepareMeeting,
                    meetingLabel = meetingLabel,
                    onOpenBranches = onOpenBranches,
                )
            }
        SessionToolsSheet(
            title = title,
            settings = settings,
            actions = resolvedActions,
            onDismiss = { sheetOpen = false },
            runtimeSummary = runtimeSummary,
            parameterState = parameterState,
            onOpenModelParameters = onOpenModelParameters,
            contextSummary = contextSummary,
            onOpenContextUsage = onOpenContextUsage,
        )
    }
}
