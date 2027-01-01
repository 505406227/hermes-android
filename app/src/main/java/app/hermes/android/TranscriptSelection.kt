package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

internal fun quotedPassage(text: String): String = text.lineSequence().joinToString("\n") { "> $it" } + "\n\n"

/** The selection belongs to this container. No clipboard read or temporary clipboard write is needed. */
@Composable
internal fun TranscriptSelection(
    actionLabel: String,
    onSelected: ((String) -> Boolean)?,
    content: @Composable () -> Unit,
) {
    val state = rememberSelectionState()
    val applySelection by rememberUpdatedState(onSelected)
    SelectionContainer(
        state = state,
        modifier =
            Modifier.appendTextContextMenuComponents {
                if (applySelection != null && state.selectedTexts.any { it.text.isNotBlank() }) {
                    item(key = actionLabel, label = actionLabel) {
                        val selected = state.selectedTexts.joinToString("\n") { it.text }
                        if (selected.isNotBlank() && applySelection?.invoke(selected) == true) {
                            state.clear()
                            close()
                        }
                    }
                }
            },
        content = content,
    )
}

@Composable
internal fun TranscriptItemMenu(
    open: Boolean,
    keep: (() -> Unit)?,
    share: (() -> Unit)?,
    quote: (() -> Unit)? = null,
    regenerate: (() -> Unit)? = null,
    branches: (() -> Unit)? = null,
    reactionLabel: String? = null,
    onReaction: (() -> Unit)? = null,
    branch: (() -> Unit)? = null,
    forkBusy: Boolean = false,
    readAlone: (() -> Unit)? = null,
    fillReply: (() -> Unit)? = null,
    dismiss: () -> Unit,
) {
    DisableSelection {
        ContextActionMenu(expanded = open, onDismissRequest = dismiss) {
            if (quote != null) {
                ContextActionItem("引用这条消息", R.drawable.ic_edit) {
                    dismiss()
                    quote()
                }
            }
            if (reactionLabel != null && onReaction != null) {
                ContextActionItem(reactionLabel, R.drawable.ic_comment) {
                    dismiss()
                    onReaction()
                }
            }
            if (branch != null) {
                ContextActionItem(
                    label = if (forkBusy) "正在创建分支…" else "创建分支",
                    icon = R.drawable.ic_branch,
                    enabled = !forkBusy,
                ) {
                    dismiss()
                    branch()
                }
            }
            if (regenerate != null) {
                ContextActionItem("重新生成回答", R.drawable.ic_refresh) {
                    dismiss()
                    regenerate()
                }
            }
            if (branches != null) {
                ContextActionItem("查看会话分支", R.drawable.ic_branch) {
                    dismiss()
                    branches()
                }
            }
            if (readAlone != null) {
                ContextActionItem("单独阅读", simpleIcon(AppIconName.Fullscreen)) {
                    dismiss()
                    readAlone()
                }
            }
            if (fillReply != null) {
                ContextActionItem(stringResource(R.string.reply_fill_other_app), simpleIcon(AppIconName.FillApp)) {
                    dismiss()
                    fillReply()
                }
            }
            if (share != null) {
                ContextActionItem("选择消息分享", R.drawable.ic_share, onClick = {
                    dismiss()
                    share()
                })
            }
            if (keep != null) {
                ContextActionItem("保留到成果", simpleIcon(AppIconName.Star), onClick = {
                    dismiss()
                    keep()
                })
            }
        }
    }
}

@Composable
internal fun TranscriptItemActions(
    message: ChatMsg,
    keep: (() -> Unit)?,
    share: (() -> Unit)?,
    quote: (() -> Unit)?,
    regenerate: (() -> Unit)? = null,
    branches: (() -> Unit)? = null,
    myReaction: String? = null,
    onReact: ((String) -> Unit)? = null,
    branch: (() -> Unit)? = null,
    forkBusy: Boolean = false,
    readAlone: (() -> Unit)? = null,
    fillReply: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (share == null &&
        keep == null &&
        quote == null &&
        regenerate == null &&
        branches == null &&
        branch == null &&
        readAlone == null &&
        fillReply == null &&
        onReact == null
    ) {
        return
    }
    var opened by remember(message) { mutableStateOf(false) }
    var choosing by remember(message, myReaction, onReact != null) { mutableStateOf(false) }
    val label = if (myReaction == null) "添加回应" else "更换回应"
    if (choosing && onReact != null) {
        ReactionPicker(myReaction, onReact) { choosing = false }
    }
    DisableSelection {
        Box(modifier = modifier) {
            HermesIconButton(
                icon = AppIconName.More,
                contentDescription = "更多消息操作",
                compact = true,
                onClick = { opened = true },
            )
            TranscriptItemMenu(
                open = opened,
                keep = keep,
                share = share,
                quote = quote,
                regenerate = regenerate,
                branches = branches,
                reactionLabel = label.takeIf { onReact != null },
                onReaction = { choosing = true },
                branch = branch,
                forkBusy = forkBusy,
                readAlone = readAlone,
                fillReply = fillReply,
            ) { opened = false }
        }
    }
}
