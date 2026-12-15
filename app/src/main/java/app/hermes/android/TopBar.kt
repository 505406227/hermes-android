package app.hermes.android

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex

internal fun shouldShowTopBarSplitButton(
    hasToggleCallback: Boolean,
    splitAllowed: Boolean?,
    barWidthDp: Float,
): Boolean = hasToggleCallback && (splitAllowed ?: canShowSplitMode(barWidthDp))

/**
 * 常驻会话顶栏。
 *
 * - 采用左右等宽对称网格，确保会话标题严格对齐屏幕中线，兼顾顶部居中的屏幕挖孔
 * - 左侧为返回或打开侧栏
 * - 中部显示标题、当前 Bot 和进行中的任务状态
 * - 右区容纳新建会话或分屏，以及当前会话的操作菜单
 * - 所有旧版可选参数均保留以兼容既有调用方与测试，默认不渲染旧参数条/旧标题下拉/旧徽标
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TopBar(
    p: Palette,
    title: String,
    cutoutTopDp: Dp,
    onNewChat: () -> Unit,
    badge: String? = null,
    onOpenSidebar: (() -> Unit)? = null,
    onBackToMessages: (() -> Unit)? = null,
    displaySettings: TranscriptDisplaySettings? = null,
    onOpenBranches: (() -> Unit)? = null,
    onInviteGroup: (() -> Unit)? = null,
    onViewGroup: (() -> Unit)? = null,
    onPrepareMeeting: (() -> Unit)? = null,
    meetingLabel: String = "筹备工作群",
    onTranscriptTool: ((TranscriptTool) -> Unit)? = null,
    actions: List<Pair<String, () -> Unit>> = emptyList(),
    structuredActions: List<ConversationAction> = emptyList(),
    runtimeSummary: RuntimeSummary? = null,
    scrolled: Boolean = false,
    hasUnreadRoutinesInbox: Boolean = false,
    parameterState: SessionParameterState? = null,
    onOpenModelParameters: (() -> Unit)? = null,
    contextSummary: SessionContextSummary? = null,
    onOpenContextUsage: (() -> Unit)? = null,
    parameterStrip: (@Composable () -> Unit)? = null,
    splitOpen: Boolean = false,
    splitVertical: Boolean = false,
    onToggleSplit: (() -> Unit)? = null,
    compactHeight: Boolean = false,
    showLegacyTools: Boolean = false,
    splitAllowed: Boolean? = null,
    overflow: (@Composable () -> Unit)? = null,
    botLabel: String? = null,
    execution: String? = null,
    botIdentity: (@Composable () -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val containerColor by animateColorAsState(
        targetValue = if (scrolled) scheme.surfaceContainer else scheme.surface,
        animationSpec = HermesMotion.effectsFastSpec<Color>(),
        label = "顶栏底色",
    )
    val hasDetails = !botLabel.isNullOrBlank() || !execution.isNullOrBlank()
    val barHeight = if (compactHeight) 48.dp else 56.dp

    Column(
        Modifier
            .fillMaxWidth()
            .zIndex(1f)
            .background(containerColor),
    ) {
        Spacer(Modifier.height(cutoutTopDp.coerceAtLeast(0.dp)))

        BoxWithConstraints(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                    .padding(horizontal = 8.dp),
        ) {
            val showSplitButton =
                shouldShowTopBarSplitButton(
                    hasToggleCallback = onToggleSplit != null,
                    splitAllowed = splitAllowed,
                    barWidthDp = maxWidth.value,
                )
            val symmetricSideWidth = if (showSplitButton || overflow != null) 84.dp else 44.dp

            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = barHeight),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 左区：与右区严格等宽，保证中间标题对齐屏幕中线
                Box(
                    modifier = Modifier.width(symmetricSideWidth),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (onBackToMessages != null) {
                        HermesIconButton(
                            icon = AppIconName.Back,
                            contentDescription = "返回消息",
                            onClick = onBackToMessages,
                        )
                    } else if (onOpenSidebar != null) {
                        HermesIconButton(
                            icon = AppIconName.Menu,
                            contentDescription = "展开会话栏",
                            onClick = onOpenSidebar,
                            badgeDot = hasUnreadRoutinesInbox,
                            modifier =
                                Modifier.semantics {
                                    if (hasUnreadRoutinesInbox) {
                                        stateDescription = "有未读定时收件箱消息"
                                    }
                                },
                        )
                    }
                }

                // 中部保持居中，Bot 名称可以省略，状态保留完整。
                Box(
                    modifier = Modifier.weight(1f).padding(4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (showLegacyTools && displaySettings != null) {
                        TranscriptDisplayTitle(
                            palette = p,
                            title = title.ifBlank { "新会话" },
                            settings = displaySettings,
                            modifier = Modifier.fillMaxWidth(),
                            onOpenBranches = onOpenBranches,
                            onInviteGroup = onInviteGroup,
                            onViewGroup = onViewGroup,
                            onPrepareMeeting = onPrepareMeeting,
                            meetingLabel = meetingLabel,
                            onTranscriptTool = onTranscriptTool,
                            actions = actions,
                            structuredActions = structuredActions,
                            runtimeSummary = runtimeSummary,
                            parameterState = parameterState,
                            onOpenModelParameters = onOpenModelParameters,
                            contextSummary = contextSummary,
                            onOpenContextUsage = onOpenContextUsage,
                        )
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = title.ifBlank { "新会话" },
                                color = scheme.onSurface,
                                fontSize = 15.sp,
                                lineHeight = 20.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            if (hasDetails) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (!botLabel.isNullOrBlank()) {
                                        botIdentity?.invoke()
                                        Text(
                                            botLabel,
                                            modifier = Modifier.weight(1f, fill = false).testTag("chat-bot-label"),
                                            maxLines = 1,
                                            fontSize = 12.sp,
                                            lineHeight = 16.sp,
                                            color = scheme.onSurfaceVariant,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (!execution.isNullOrBlank()) {
                                        val waiting = execution == "待输入" || execution == "等待审批"
                                        val ink = if (waiting) LocalHermesSemanticColors.current.warning else scheme.primary
                                        if (waiting) Spacer(Modifier.size(6.dp).background(ink, CircleShape))
                                        Text(
                                            text = if (waiting) "等你处理" else execution,
                                            modifier = Modifier.testTag("chat-execution-state"),
                                            maxLines = 1,
                                            fontSize = 12.sp,
                                            lineHeight = 16.sp,
                                            color = ink,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 右区与左区等宽，菜单以最右侧按钮为锚点。
                Row(
                    modifier = Modifier.width(symmetricSideWidth),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showSplitButton && onToggleSplit != null) {
                        HermesIconButton(
                            icon = if (splitVertical) AppIconName.SplitV else AppIconName.SplitH,
                            contentDescription = if (splitOpen) "关闭分屏" else "打开分屏",
                            selected = splitOpen,
                            onClick = onToggleSplit,
                        )
                    }
                    if (!showSplitButton || overflow == null) {
                        HermesIconButton(
                            icon = AppIconName.NewChat,
                            contentDescription = "新建会话",
                            onClick = onNewChat,
                        )
                    }
                    overflow?.invoke()
                }
            }
        }

        if (showLegacyTools && !badge.isNullOrBlank()) {
            Box(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                HermesTonalBadge(text = badge, tone = HermesBadgeTone.Primary, tabular = false)
            }
        }

        if (showLegacyTools) {
            parameterStrip?.invoke()
        }

        if (scrolled) {
            HermesEdgeShadow(p)
        }
    }
}
