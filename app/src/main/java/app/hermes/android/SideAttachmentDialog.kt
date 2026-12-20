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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
internal fun SideAttachmentPanel(
    actions: NativeComposerActions,
    enabled: Boolean,
    choose: () -> Unit,
) {
    val owner = actions.owner
    val session = owner.session
    val receipt = rememberSideValue(owner, owner.sideReceiptKey)
    SideTaskHistoryPanel(actions)
    val message = session.sideImageOutcome
    val active = session.sideImageDispatch != null
    var confirm by remember(owner, receipt) { mutableStateOf(false) }
    when {
        active -> Text("正在核对任务…", style = MaterialTheme.typography.labelMedium)
        receipt != null -> {
            Text("上次操作的结果未确认。请检查会话和任务卡，避免重复提交。")
            TextButton(onClick = { confirm = true }) { Text("我已核对") }
        }
        message != null -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    message,
                    Modifier.weight(1f),
                    maxLines = 4,
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = { session.sideImageOutcome = null }) { Text("知道了") }
            }
        }
    }
    if (!active && receipt == null && session.draftAttachments.isNotEmpty()) {
        val supported = actions.supported.mediaInput
        TextButton(
            enabled =
                supported && enabled && !session.queue.hasSources && session.queue.steering == null,
            onClick = choose,
        ) {
            Text(if (supported) "选择附件用于后台、提问或审阅" else "快捷操作附件 · ${actions.supported.unavailable}")
        }
    }
    if (confirm && receipt != null) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("已核对上次操作？") },
            text = { Text("只清除本机提醒，不会再次提交。") },
            confirmButton = {
                TextButton(onClick = {
                    if (owner.allowed() &&
                        !active &&
                        owner.prefs.getString(owner.sideReceiptKey, null) == receipt
                    ) {
                        owner.prefs
                            .edit()
                            .remove(owner.sideReceiptKey)
                            .apply()
                        session.sideImageOutcome = null
                    }
                    confirm = false
                }) { Text("清除提醒") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("返回") } },
        )
    }
}

@Composable
internal fun SideAttachmentDialog(
    actions: NativeComposerActions,
    draft: SideAttachmentDraft,
    dismiss: () -> Unit,
) {
    val previous =
        remember(draft, actions.owner) {
            draft.restoreEditing(actions.owner.prefs.getString(actions.owner.key("side-note"), null))
        }
    var destination by remember(draft) {
        mutableStateOf(
            previous?.destination ?: draft.initial ?: SideDestination.Background,
        )
    }
    var text by remember(draft) { mutableStateOf(previous?.text ?: draft.prompt) }
    var selected by remember(draft) {
        mutableStateOf(
            previous
                ?.chosen
                .orEmpty()
                .map { it.id }
                .toSet(),
        )
    }

    fun saveNote() {
        if (!actions.owner.allowed() ||
            !draft.sameEditor(actions.session) ||
            actions.owner.prefs.contains(actions.owner.sideReceiptKey)
        ) {
            return
        }
        val note = SelectedSideFiles(destination, text, draft.files.filter { it.id in selected })
        actions.owner.prefs
            .edit()
            .putString(
                actions.owner.key("side-note"),
                draft.remember(note),
            ).apply()
    }
    val files = draft.files.filter { it.id in selected }
    val choice = SelectedSideFiles(destination, text.trim(), files)
    val checkRoute = !destination.slash && choice.includesMedia
    var routeAccepted by remember(destination, selected) { mutableStateOf(false) }
    val firstIssue = files.firstNotNullOfOrNull(destination::unavailableFor)
    val blocked =
        when {
            !actions.supported.mediaInput -> "${actions.supported.unavailable}，附件与草稿已保留"
            !draft.matches(actions.session) -> "任务或草稿已有变化，请重新选择"
            actions.owner.prefs.contains(actions.owner.sideReceiptKey) -> "请先核对上一次附件任务"
            destination.slash && !actions.reviewAvailable() -> "当前连接不支持命令附件"
            destination.slash &&
                (
                    draft.turn != null ||
                        actions.session.queue.entries
                            .isNotEmpty()
                ) ->
                "等本会话空闲后再审阅"
            firstIssue != null -> "$firstIssue，请取消勾选或更换操作"
            !choice.text.validSideText() -> "请输入 1 至 4000 字的任务说明"
            choice.text.hasSideContext() -> "请移除说明里的 @ 引用，只使用此处勾选的附件"
            files.isEmpty() -> "请勾选本次使用的附件"
            files.size > MAX_COMPOSER_IMAGES -> "本次最多选择 $MAX_COMPOSER_IMAGES 项"
            checkRoute && !routeAccepted -> "请确认媒体处理方式"
            else -> null
        }

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("本次使用哪些附件？") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (draft.initial == null) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (option in SideDestination.entries) {
                            val allowed = !option.slash || actions.reviewAvailable()
                            HermesFilterChip(
                                label = if (allowed) option.label else "${option.label} · 当前连接不支持",
                                selected = destination == option,
                                enabled = allowed,
                                onClick = {
                                    destination = option
                                    saveNote()
                                },
                            )
                        }
                    }
                }
                Text(destination.effect)
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        saveNote()
                    },
                    label = { Text(destination.label) },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 6,
                )
                Text(
                    "发给 " + actions.session.attachmentRecipient,
                    style = MaterialTheme.typography.titleSmall,
                )
                Text("仅上传勾选项，原文字和未取用的附件保留在输入框。", style = MaterialTheme.typography.bodySmall)
                for (file in draft.files) {
                    val checked = file.id in selected
                    val issue = destination.unavailableFor(file)
                    val enabled = checked || issue == null
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .toggleable(
                                checked,
                                enabled = enabled,
                                role = Role.Checkbox,
                            ) { use ->
                                selected = if (use) selected + file.id else selected - file.id
                                saveNote()
                            }.padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked, enabled = enabled, onCheckedChange = null)
                        if (file.isImage) {
                            ComposerPicture(
                                actions.store.previewUri(file),
                                160,
                                LocalPalette.current,
                                Modifier.size(44.dp),
                                ContentScale.Crop,
                                file.name,
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            Text(file.name)
                            if (file.processedCopy && file.isImage) {
                                Text(
                                    PROCESSED_PHOTO_NOTICE,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            val size =
                                android.text.format.Formatter.formatShortFileSize(
                                    LocalContext.current,
                                    file.size,
                                )
                            Text(
                                issue ?: "${file.sideKind()?.label} · $size",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
                if (choice.includesFiles) {
                    Text("文件以服务返回的引用交付，能否完整读取取决于上下文和工具。任务受理后保留附件。")
                    if (files.any { it.sideKind() == SideFileKind.Office }) {
                        Text("上传前会核对当前会话的读取工具。演示文稿仅限手机默认 Bot。")
                    }
                }
                if (checkRoute) {
                    Row(
                        Modifier.fillMaxWidth().toggleable(routeAccepted, role = Role.Checkbox) {
                            routeAccepted =
                                it
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(routeAccepted, onCheckedChange = null)
                        Text("我了解部分模型只能看到媒体路径，仍将所选附件交给服务，保留草稿。", Modifier.weight(1f))
                    }
                }
                if (blocked != null) Text(blocked, color = MaterialTheme.colorScheme.primary)
            }
        },
        confirmButton = {
            TextButton(
                enabled =
                    blocked == null &&
                        actions.permits(draft, choice) &&
                        actions.session.sideImageDispatch == null,
                onClick = {
                    if (SideAttachmentDelivery(actions, draft, choice).start()) {
                        dismiss()
                    }
                },
            ) { Text("确认${destination.label} · ${files.size} 项") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("返回") } },
    )
}
