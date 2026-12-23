package app.hermes.android

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TaskTemplateDialog(
    initialText: String?,
    currentDraft: String,
    sourceProfile: String?,
    sourceRoom: String?,
    sourceSession: String?,
    store: TaskTemplateStore,
    profiles: BotProfileStore,
    attachments: ComposerAttachmentStore,
    canRead: (TaskTemplate) -> Boolean,
    routing: TemplateRouting,
    onDismiss: () -> Unit,
) {
    val entries = store.entries.filter(canRead)
    val counts = remember(entries) { entries.groupingBy { it.name }.eachCount() }
    var editing by remember { mutableStateOf(initialText != null) }
    var body by remember { mutableStateOf(initialText ?: currentDraft) }
    var name by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<TaskTemplate?>(null) }
    val read = remember(selected) { selected?.let(routing.source) }
    val template = selected?.takeIf { chosen -> entries.any { it === chosen } && read?.invoke() == true }
    val unavailable = selected != null && template == null
    var material by remember(template) { mutableStateOf("") }
    var focus by remember(template) { mutableStateOf("") }
    var files by remember(template) { mutableStateOf(emptyList<Uri>()) }
    var pickerOwner by remember { mutableStateOf<TaskTemplate?>(null) }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { result ->
            if (result.isNotEmpty() &&
                template != null &&
                pickerOwner === template &&
                store.current(template) &&
                canRead(template) &&
                read?.invoke() == true
            ) {
                files = result.distinct()
            }
            pickerOwner = null
        }
    val directory = profiles.directory
    val primary = directory?.defaultProfile
    var target by remember(template) {
        val initial = if (template == null || template.ownerRetired) null else template.profile ?: sourceProfile ?: primary
        mutableStateOf(initial?.let(routing.recipient))
    }
    val destination = target?.takeIf { it == routing.recipient(it.owner.profile) }

    fun label(profile: String): String {
        val name = profiles.summaries[profile]?.label?.takeIf { it.isNotBlank() && it != profile }
        return if (name == null) profile else "$name · $profile"
    }
    var chooseBot by remember(template) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember(template, editing) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val title = if (editing) "保存任务模板" else template?.name ?: "任务模板"
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = scheme.surfaceContainerHigh,
        title = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_template),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = scheme.primary,
                )
                Text(title, color = scheme.onSurface)
            }
        },
        text = {
            Column(
                Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (unavailable) {
                    SettingsNoticeCard(text = "模板或权限已变化。请重新选择。", tone = HermesBadgeTone.Neutral)
                    TextButton(onClick = { selected = null }, enabled = !busy) { Text("重新选择模板") }
                } else if (editing) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("模板名称") },
                        singleLine = true,
                        shape = MaterialTheme.shapes.medium,
                    )
                    OutlinedTextField(
                        value = body,
                        onValueChange = { body = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("可复用的任务说明") },
                        minLines = 3,
                        shape = MaterialTheme.shapes.medium,
                    )
                    SettingsNoticeCard(
                        text = "可将原文档名和评审要求分别改成 {{材料}}、{{重点}}。每次使用时选择本次文件。",
                        tone = HermesBadgeTone.Neutral,
                    )
                } else if (template == null) {
                    if (entries.isEmpty()) {
                        SettingsNoticeCard(
                            text = "保存一次任务说明，下次可更换文档、重点和目标 Bot。",
                            tone = HermesBadgeTone.Neutral,
                            iconRes = R.drawable.ic_template,
                        )
                    } else {
                        SettingsSegmentedGroup {
                            entries.forEachIndexed { index, row ->
                                Row(
                                    modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .hermesSegmentedCard(index = index, count = entries.size)
                                            .heightIn(min = 52.dp)
                                            .clickable { if (store.current(row) && canRead(row)) selected = row }
                                            .padding(horizontal = 14.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_template),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                        tint = scheme.primary,
                                    )
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = row.name,
                                            color = scheme.onSurface,
                                            style = MaterialTheme.typography.titleSmallEmphasized,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val source = if (row.ownerRetired) "本机 · 需选择 Bot" else row.profile?.let(::label) ?: "本机"
                                        Text(
                                            text = if (row.room != null) "$source · 工作组" else source,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = scheme.onSurfaceVariant,
                                        )
                                        if ((counts[row.name] ?: 0) > 1) {
                                            Text(
                                                row.body,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = scheme.onSurfaceVariant,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    Icon(
                                        painter = painterResource(R.drawable.ic_chevron_right),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = scheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                    FilledTonalButton(onClick = { editing = true }) { Text("新建模板") }
                } else {
                    if (material.isBlank() && focus.isBlank() && files.isEmpty()) {
                        TextButton(enabled = !busy, onClick = { selected = null }) { Text("换模板") }
                    }
                    Text(
                        text = template.body,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = 0, count = 1)
                                .padding(12.dp),
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = material,
                        enabled = !busy,
                        onValueChange = { material = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("本次材料或文档链接") },
                        shape = MaterialTheme.shapes.medium,
                    )
                    Column {
                        OutlinedButton(
                            onClick = {
                                pickerOwner = template
                                try {
                                    picker.launch(arrayOf("*/*"))
                                } catch (_: android.content.ActivityNotFoundException) {
                                    pickerOwner = null
                                    error = "无法选择文档。请使用本机文件应用，或填写文档链接。"
                                }
                            },
                            enabled = !busy,
                        ) {
                            Text(if (files.isEmpty()) "选择文档" else "更换文档（${files.size}）")
                        }
                        if (files.isNotEmpty()) {
                            TextButton(onClick = { files = emptyList() }, enabled = !busy) { Text("移除文档") }
                        }
                    }
                    OutlinedTextField(
                        value = focus,
                        enabled = !busy,
                        onValueChange = { focus = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("本次评审重点") },
                        shape = MaterialTheme.shapes.medium,
                    )
                    Column {
                        OutlinedButton(onClick = { chooseBot = true }, enabled = !busy) {
                            Text(destination?.let { "新对话草稿 · ${label(it.owner.profile)}" } ?: "选择目标 Bot")
                        }
                        if (destination == null) {
                            Text(
                                if (template.ownerRetired) {
                                    "原 Bot 已解绑。请选择接收草稿的 Bot。"
                                } else {
                                    "原目标不可用。请选择可用的 Bot。"
                                },
                            )
                        }
                        DropdownMenu(
                            expanded = chooseBot,
                            onDismissRequest = { chooseBot = false },
                            containerColor = scheme.surfaceContainerHigh,
                        ) {
                            directory?.profiles.orEmpty().forEach { profile ->
                                val address = routing.recipient(profile) ?: return@forEach
                                DropdownMenuItem(
                                    text = { Text(label(profile)) },
                                    onClick = {
                                        chooseBot = false
                                        target = address
                                        error = ""
                                    },
                                )
                            }
                        }
                    }
                }
                if (error.isNotBlank()) SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger)
            }
        },
        confirmButton = {
            if (editing) {
                TextButton(
                    enabled = name.isNotBlank() && body.isNotBlank(),
                    onClick = {
                        val next =
                            TaskTemplate(UUID.randomUUID().toString(), name.trim(), body.trim(), sourceProfile, sourceRoom, sourceSession)
                        if (canRead(next) && store.save(next)) {
                            editing = false
                            selected = next
                        } else {
                            error = "模板未能保存。请检查权限和手机存储后重试。"
                        }
                    },
                ) { Text("保存模板") }
            } else if (template != null) {
                TextButton(
                    enabled = !busy && destination != null,
                    onClick = place@{
                        if (busy || destination == null) return@place

                        fun stillAllowed() =
                            read?.invoke() == true &&
                                canRead(template) &&
                                store.current(template) &&
                                destination == routing.recipient(destination.owner.profile)
                        if (!stillAllowed()) {
                            error = "模板或目标已变化。请重新选择。"
                            return@place
                        }
                        val selectedFiles = files
                        val materialText = material
                        val focusText = focus
                        busy = true
                        error = ""
                        scope.launch {
                            val staged = mutableListOf<ComposerAttachment>()
                            var placed = false
                            try {
                                for (uri in selectedFiles) {
                                    if (!stillAllowed()) {
                                        error = "模板或目标已变化。请重新选择。"
                                        return@launch
                                    }
                                    withContext(Dispatchers.IO) { staged.add(attachments.importUri(uri, false)) }
                                }
                                val draft = template.draft(materialText, focusText, staged.map { it.name })
                                placed = draft.isNotBlank() && stillAllowed() && routing.place(destination, draft, staged.toList())
                                when {
                                    placed -> onDismiss()
                                    draft.isBlank() -> error = "请填写材料或重点。"
                                    !stillAllowed() -> error = "模板或目标已变化。请重新选择。"
                                    else -> error = "草稿未保存。请检查附件数量和手机存储后重试。"
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                error = "文档或目标草稿暂时不可用，请重新选择后重试"
                            } finally {
                                if (!placed) {
                                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                                        staged.forEach(attachments::discard)
                                    }
                                }
                                busy = false
                            }
                        }
                    },
                ) { Text(if (busy) "正在准备…" else "生成可编辑草稿") }
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text("关闭") }
        },
    )
}
