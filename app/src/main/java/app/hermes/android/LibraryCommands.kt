package app.hermes.android

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Match LibraryDraft.place: a downloaded file stays an attachment even when its preview is text. */
internal enum class LibraryDraftAction(
    val label: String,
    val icon: AppIconName,
    val destination: String,
) {
    Attach("添加附件", AppIconName.Paperclip, "将附件加入草稿"),
    Insert("加入草稿", AppIconName.Add, "将文字加入草稿"),
}

internal val LibraryTransferContent.draftAction: LibraryDraftAction
    get() = if (text == null) LibraryDraftAction.Attach else LibraryDraftAction.Insert

/** The cover, long press and selected gallery page all act on the same result.
 * Keep the original read grant until the chooser is dismissed or the draft is placed. */
internal class LibraryCommands(
    private val context: Context,
    private val scope: CoroutineScope,
    private val item: SafeLibraryArtifact,
    private val current: () -> LibraryActions,
    private val remove: (SafeLibraryArtifact) -> Unit,
    private val closeForDraft: () -> Unit,
) {
    private val grant = current().captureItem(item)
    private val content by lazy { item.transferContent() }
    var sharing by mutableStateOf(false)
        private set

    val title get() = if (item.kept) "取消保留" else "保留"
    val star get() = if (item.kept) AppIconName.StarOff else AppIconName.Star
    val available get() = grant() && current().canRead(item)
    val link get() = if (available) current().editor(item) else null
    val canTransfer get() = available && link?.edited != true && content?.let { it.text != null || current().downloadable(item) } == true
    private val canForward get() = current().forward != null && canTransfer
    val forwardAction get() = if (canForward) content?.draftAction else null

    private fun changed() {
        Toast.makeText(context, FILE_SOURCE_CHANGED, Toast.LENGTH_SHORT).show()
    }

    fun keep() {
        if (!available) return changed()
        if (item.manual) {
            remove(item)
        } else if (!current().setKept(item, !item.kept)) {
            changed()
        }
    }

    fun discard() {
        if (!available) return changed()
        remove(item)
    }

    fun source() {
        if (!available) return changed()
        current().jump(item)
    }

    fun edit(file: LibraryFileLink) {
        if (available && file.open()) closeForDraft() else changed()
    }

    fun forward() {
        val actions = current()
        val proceed = actions.forward ?: return
        val data = content ?: return
        if (!canForward) return changed()
        val transfer = LibraryDraft(item, data, actions)
        if (!transfer.available(actions)) return changed()
        proceed(transfer)
        closeForDraft()
    }

    fun share() {
        if (sharing) return
        val data = content ?: return
        val actions = current()
        val original = actions.captureItem(item, transfer = true)
        if (!canTransfer || !original()) return changed()
        sharing = true
        scope.launch {
            try {
                shareLibraryEntry(context, item, data, actions, original)
            } finally {
                sharing = false
            }
        }
    }
}

@Composable
internal fun rememberLibraryCommands(
    item: SafeLibraryArtifact,
    actions: LibraryActions,
    onDismiss: (SafeLibraryArtifact) -> Unit,
    closeForDraft: () -> Unit = {},
): LibraryCommands {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(actions)
    val remove by rememberUpdatedState(onDismiss)
    val close by rememberUpdatedState(closeForDraft)
    return remember(item, actions.accessId, context, scope) {
        LibraryCommands(context, scope, item, { latest }, { remove(it) }, { close() })
    }
}

@Composable
internal fun LibraryMenu(
    item: SafeLibraryArtifact,
    commands: LibraryCommands,
    preview: Boolean = false,
    close: () -> Unit,
) {
    fun run(action: () -> Unit) {
        close()
        action()
    }
    ContextActionItem(commands.title, simpleIcon(commands.star)) { run(commands::keep) }
    if (!preview) ContextActionItem(item.originLabel(), simpleIcon(AppIconName.Comment)) { run(commands::source) }
    if (!preview) {
        commands.forwardAction?.let { action ->
            ContextActionItem(action.label, simpleIcon(action.icon)) { run(commands::forward) }
        }
    }
    if (commands.canTransfer) {
        ContextActionItem("分享", simpleIcon(AppIconName.Share), enabled = !commands.sharing) { run(commands::share) }
    }
    if (!preview && !item.manual) {
        ContextActionItem("从成果移除", simpleIcon(AppIconName.Trash), destructive = true) { run(commands::discard) }
    }
}

@Composable
internal fun LibraryMore(
    item: SafeLibraryArtifact,
    actions: LibraryActions,
    onDismiss: (SafeLibraryArtifact) -> Unit,
) {
    var menu by remember(item) { mutableStateOf(false) }
    val commands = rememberLibraryCommands(item, actions, onDismiss)
    Box {
        HermesIconButton(AppIconName.More, "更多操作，${item.title}", onClick = { menu = true }, compact = true)
        if (menu) {
            ContextActionMenu(true, { menu = false }) {
                LibraryMenu(item, commands) { menu = false }
            }
        }
    }
}

@Composable
internal fun LibraryPreviewToolbar(
    item: SafeLibraryArtifact,
    commands: LibraryCommands,
    onSource: () -> Unit,
    onDismiss: () -> Unit,
) {
    var menu by remember(item) { mutableStateOf(false) }
    val label = if (item.previewOnly) "查看原消息" else item.originLabel()
    val forward = commands.forwardAction
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("library-preview-actions")) {
        // Keep the verb visible. The other actions retain their touch targets on a narrow pane.
        val stacked = forward != null && maxWidth < 256.dp
        val compact = maxWidth < (if (forward != null && !stacked) 312.dp else 232.dp) * fontScale
        Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                if (compact) {
                    HermesIconButton(AppIconName.Comment, label, onSource)
                } else {
                    TextButton(onClick = onSource) { Text(label) }
                }
                if (forward != null && !stacked) {
                    DraftButton(forward, Modifier.weight(1f, fill = false), commands::forward)
                }
                Box {
                    HermesIconButton(AppIconName.More, "更多操作", { menu = true })
                    if (menu) {
                        ContextActionMenu(true, { menu = false }) {
                            LibraryMenu(item, commands, preview = true) { menu = false }
                        }
                    }
                }
                HermesIconButton(AppIconName.Close, "关闭预览", onDismiss)
            }
            if (forward != null && stacked) {
                DraftButton(forward, Modifier.fillMaxWidth(), commands::forward)
            }
        }
    }
}

@Composable
private fun DraftButton(
    action: LibraryDraftAction,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    HermesButton(
        action.label,
        onClick,
        modifier = modifier,
        style = HermesButtonStyle.Text,
        leadingIcon = action.icon,
        maxLines = Int.MAX_VALUE,
        centerWrappedLabel = true,
    )
}
