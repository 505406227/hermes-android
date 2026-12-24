package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.hermes.android.designsystem.HermesTopBar

internal fun shouldShowTopBarSplitButton(
    hasToggleCallback: Boolean,
    splitAllowed: Boolean?,
    barWidthDp: Float,
): Boolean = hasToggleCallback && splitAllowed != false && barWidthDp >= SPLIT_COMPACT_BREAKPOINT_DP

/** Size against the actual pane. The host has already consumed the status bar and cutout insets. */
@Composable
internal fun TopBar(
    title: String,
    instance: String,
    onOpenSidebar: () -> Unit,
    onSearch: () -> Unit,
    onBackToMessages: (() -> Unit)?,
    minimal: Boolean,
    splitOpen: Boolean,
    onToggleSplit: (() -> Unit)?,
    compactHeight: Boolean,
    botLabel: String?,
    execution: String?,
    botIdentity: (@Composable () -> Unit)?,
    otherSessionsAttention: Boolean = false,
    searchController: CommandPaletteController? = null,
    onSearchSubmit: (() -> Unit)? = null,
    overflow: @Composable (showSplitInMenu: Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val searchExpanded = searchController?.visible == true

    if (searchExpanded && searchController != null) {
        BackHandler { searchController.close() }
    }

    BoxWithConstraints(
        Modifier
            .zIndex(1f)
            .fillMaxWidth()
            .background(scheme.surface)
            .testTag("chat-header"),
    ) {
        val large = LocalDensity.current.fontScale > 1.45f
        val showSplit = shouldShowTopBarSplitButton(onToggleSplit != null, true, maxWidth.value)
        val showSidebar = onBackToMessages == null || maxWidth >= 430.dp
        val canShowAvatar = !compactHeight && maxWidth >= if (large) 500.dp else 370.dp
        val separateIdentity = !compactHeight && maxWidth < if (large) 480.dp else 354.dp
        var details by remember(title, instance, botLabel) { mutableStateOf(false) }

        AnimatedContent(
            targetState = searchExpanded,
            transitionSpec = {
                if (reducedMotion) {
                    fadeIn(snap()) togetherWith fadeOut(snap())
                } else {
                    fadeIn(tween(180)) togetherWith fadeOut(tween(140))
                }
            },
            label = "topBarSearchMorph",
        ) { expanded ->
            if (expanded && searchController != null) {
                val focusRequester = remember { FocusRequester() }
                TopBarInlineSearchBar(
                    query = searchController.query,
                    onQueryChange = searchController::onQueryChange,
                    onClose = searchController::close,
                    onSubmitFirst = {
                        if (onSearchSubmit != null) {
                            onSearchSubmit()
                        } else {
                            searchController.submitFirstAvailable()
                        }
                    },
                    compactHeight = compactHeight,
                    resultCount = searchController.visibleResultCount,
                    focusRequester = focusRequester,
                    autoFocus = true,
                    modifier = Modifier.testTag("topbar-inline-search"),
                )
            } else {
                Column {
                    HermesTopBar(
                        title = title,
                        compactHeight = compactHeight,
                        navigation = {
                            val attentionSuffix = if (otherSessionsAttention) "，有其他对话待处理" else ""
                            if (onBackToMessages != null) {
                                Box {
                                    HermesIconButton(
                                        AppIconName.Back,
                                        "返回上一页" + if (!showSidebar) attentionSuffix else "",
                                        onBackToMessages,
                                    )
                                    if (!showSidebar && otherSessionsAttention) {
                                        Box(
                                            Modifier
                                                .align(Alignment.TopEnd)
                                                .padding(top = 9.dp, end = 9.dp)
                                                .size(7.dp)
                                                .background(scheme.error, CircleShape),
                                        )
                                    }
                                }
                            }
                            if (showSidebar) {
                                Box {
                                    HermesIconButton(
                                        AppIconName.Menu,
                                        (if (minimal) "历史对话" else "最近对话和栏目") + attentionSuffix,
                                        onOpenSidebar,
                                    )
                                    if (otherSessionsAttention) {
                                        Box(
                                            Modifier
                                                .align(Alignment.TopEnd)
                                                .padding(top = 9.dp, end = 9.dp)
                                                .size(7.dp)
                                                .background(scheme.error, CircleShape),
                                        )
                                    }
                                }
                            }
                            if (canShowAvatar) botIdentity?.invoke()
                        },
                        titleContent = {
                            TranscriptDisplayTitle(
                                title = title,
                                instance = instance,
                                botLabel = botLabel,
                                showIdentity = !separateIdentity,
                                execution = execution,
                                compactHeight = compactHeight,
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable(role = Role.Button, onClickLabel = "查看完整名称和收件人") { details = true },
                            )
                        },
                        trailingExtra = {
                            if (showSplit && onToggleSplit != null) {
                                HermesIconButton(
                                    icon = AppIconName.SplitV,
                                    contentDescription = if (splitOpen) "关闭分屏" else "打开分屏",
                                    selected = splitOpen,
                                    onClick = onToggleSplit,
                                )
                            }
                            HermesIconButton(
                                AppIconName.Search,
                                "搜索对话和功能",
                                onSearch,
                                modifier = Modifier.testTag("chat-search"),
                            )
                            overflow(!showSplit)
                        },
                    )
                    if (separateIdentity) {
                        ConversationRecipient(instance, botLabel, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp))
                    }
                }
            }
        }
        if (details && !searchExpanded) {
            AlertDialog(
                onDismissRequest = { details = false },
                title = { Text("当前对话") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(title.ifBlank { "新对话" }, style = MaterialTheme.typography.titleMedium)
                        if (!botLabel.isNullOrBlank()) Text("伙伴　$botLabel")
                        Text("实例　$instance")
                    }
                },
                confirmButton = { TextButton(onClick = { details = false }) { Text("关闭") } },
            )
        }
    }
}
