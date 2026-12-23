package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.Modifier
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
    overflow: @Composable (showSplitInMenu: Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    BoxWithConstraints(
        Modifier
            .zIndex(1f)
            .fillMaxWidth()
            .background(scheme.surface)
            .foldedHeader(visible = !minimal)
            .testTag("chat-header"),
    ) {
        val large = LocalDensity.current.fontScale > 1.45f
        val showSplit = shouldShowTopBarSplitButton(onToggleSplit != null, true, maxWidth.value)
        val showSidebar = onBackToMessages == null || maxWidth >= 430.dp
        val canShowAvatar = !compactHeight && maxWidth >= if (large) 500.dp else 370.dp
        val separateIdentity = !compactHeight && maxWidth < if (large) 480.dp else 354.dp
        var details by remember(title, instance, botLabel) { mutableStateOf(false) }
        Column {
            HermesTopBar(
                title = title,
                compactHeight = compactHeight,
                navigation = {
                    if (onBackToMessages != null) {
                        HermesIconButton(AppIconName.Back, "返回上一页", onBackToMessages)
                    }
                    if (showSidebar) {
                        HermesIconButton(
                            AppIconName.Menu,
                            if (minimal) "历史对话" else "最近对话和栏目",
                            onOpenSidebar,
                        )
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
        if (details) {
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
