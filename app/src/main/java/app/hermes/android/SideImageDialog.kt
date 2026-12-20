package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
internal fun SideImagePanel(
    actions: NativeComposerActions,
    enabled: Boolean,
    choose: () -> Unit,
) {
    val owner = actions.owner
    val session = owner.session
    val receipt = owner.prefs.getString(owner.sideReceiptKey, null)
    val message = session.sideImageOutcome
    val active = session.sideImageDispatch != null
    var confirm by remember(owner, receipt) { mutableStateOf(false) }
    when {
        active -> Text("正在核对所选图片…", style = MaterialTheme.typography.labelMedium)
        receipt != null -> {
            Text("上次图片任务的结果未确认。请检查会话和任务卡，避免重复提交。")
            TextButton(onClick = { confirm = true }) { Text("我已核对") }
        }
        message != null -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(message, Modifier.weight(1f), maxLines = 4, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { session.sideImageOutcome = null }) { Text("知道了") }
            }
        }
    }
    if (!active && receipt == null && actions.supported.mediaInput && session.draftAttachments.any { it.isImage }) {
        TextButton(enabled = enabled && !session.queue.hasSources && session.queue.steering == null, onClick = choose) {
            Text(if (actions.reviewAvailable()) "选图用于后台任务、提问或审阅" else "选图用于后台任务或提问")
        }
    }
    if (confirm && receipt != null) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("已核对上次操作？") },
            text = { Text("只清除本机提醒，不会再次提交。") },
            confirmButton = { TextButton(onClick = {
                if (owner.allowed() && !active && owner.prefs.getString(owner.sideReceiptKey, null) == receipt) {
                    owner.prefs.edit().remove(owner.sideReceiptKey).apply()
                    session.sideImageOutcome = null
                }
                confirm = false
            }) { Text("清除提醒") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("返回") } },
        )
    }
}

@Composable
internal fun SideImageDialog(
    actions: NativeComposerActions,
    draft: SideImageDraft,
    dismiss: () -> Unit,
    onQuestion: () -> Unit,
) {
    val previous = remember(draft, actions.owner) {
        draft.restore(actions.owner.prefs.getString(actions.owner.key("side-note"), null))
    }
    var destination by remember(draft) { mutableStateOf(previous?.destination ?: draft.initial ?: ImageDestination.Background) }
    var text by remember(draft) { mutableStateOf(previous?.text ?: draft.prompt) }
    var selected by remember(draft) { mutableStateOf(previous?.chosen.orEmpty().map { it.id }.toSet()) }
    val files = draft.files.filter { it.id in selected }
    val choice = SelectedImages(destination, text.trim(), files)
    val blocked = when {
        !actions.supported.mediaInput -> "${actions.supported.unavailable}，图片与草稿已保留"
        !draft.matches(actions.session) -> "任务或草稿已有变化，请重新选择"
        actions.owner.prefs.contains(actions.owner.sideReceiptKey) -> "请先核对上一次图片任务"
        draft.files.none { it.isImage } -> "此操作只支持图片，文件仍留在输入框"
        destination.slash && !actions.reviewAvailable() -> "当前连接未提供图片审阅能力"
        destination.slash && (draft.turn != null || actions.session.queue.entries.isNotEmpty()) -> "等本会话空闲后再审阅"
        !choice.text.validSideText() -> "请输入 1 至 4000 字的任务说明"
        files.isEmpty() -> "请勾选本次使用的图片"
        else -> null
    }

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("本次使用这些图片") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (draft.initial == null) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (option in ImageDestination.entries) {
                            if (option.slash && !actions.reviewAvailable()) continue
                            HermesFilterChip(label = option.label, selected = destination == option,
                                enabled = true, onClick = { destination = option })
                        }
                    }
                }
                Text(destination.effect)
                OutlinedTextField(
                    value = text, onValueChange = { text = it }, label = { Text(destination.label) },
                    modifier = Modifier.fillMaxWidth(), maxLines = 6,
                )
                Text("仅交给当前 Bot。文字原稿和未取用的附件保留在输入框。", style = MaterialTheme.typography.bodySmall)
                for (file in draft.files) {
                    val checked = file.id in selected
                    Row(
                        Modifier.fillMaxWidth().toggleable(checked, enabled = file.isImage, role = Role.Checkbox) { use ->
                            selected = if (use) selected + file.id else selected - file.id
                        }.padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked, enabled = file.isImage, onCheckedChange = null)
                        if (file.isImage) {
                            ComposerPicture(actions.store.previewUri(file), 160, LocalPalette.current, Modifier.size(44.dp),
                                ContentScale.Crop, file.name)
                        }
                        Text(if (file.isImage) file.name else "${file.name} · 保留", modifier = Modifier.weight(1f))
                    }
                }
                if (blocked != null) Text(blocked, color = MaterialTheme.colorScheme.primary)
            }
        },
        confirmButton = {
            TextButton(
                enabled = blocked == null && actions.permits(draft, choice) && actions.session.sideImageDispatch == null,
                onClick = {
                    if (SideImageDelivery(actions, draft, choice).start()) {
                        if (destination == ImageDestination.Question) onQuestion()
                        dismiss()
                    }
                },
            ) { Text("确认${destination.label} · ${files.size} 张") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("返回") } },
    )
}
