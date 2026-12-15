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
    onPlace: suspend (String?, String, List<ComposerAttachment>) -> Boolean,
    onDismiss: () -> Unit,
) {
    val entries = store.entries.filter(canRead)
    var editing by remember { mutableStateOf(initialText != null) }
    var body by remember { mutableStateOf(initialText ?: currentDraft) }
    var name by remember { mutableStateOf("") }
    var selectedId by remember { mutableStateOf<String?>(null) }
    val template = entries.firstOrNull { it.id == selectedId }
    var material by remember(template) { mutableStateOf("") }
    var focus by remember(template) { mutableStateOf("") }
    var files by remember(template) { mutableStateOf(emptyList<Uri>()) }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { result ->
            if (result.isNotEmpty()) files = result.distinct()
        }
    val directory = profiles.directory
    val primary = directory?.defaultProfile
    var target by remember(template) { mutableStateOf(template?.profile ?: sourceProfile) }
    var chooseBot by remember { mutableStateOf(false) }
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
                if (editing) {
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
                                            .clickable { selectedId = row.id }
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
                                    Text(
                                        text = row.name,
                                        modifier = Modifier.weight(1f),
                                        color = scheme.onSurface,
                                        style = MaterialTheme.typography.titleSmallEmphasized,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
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
                        onValueChange = { material = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("本次材料或文档链接") },
                        shape = MaterialTheme.shapes.medium,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy) {
                            Text(if (files.isEmpty()) "选择文档" else "更换文档（${files.size}）")
                        }
                        if (files.isNotEmpty()) {
                            TextButton(onClick = { files = emptyList() }, enabled = !busy) { Text("移除文档") }
                        }
                    }
                    OutlinedTextField(
                        value = focus,
                        onValueChange = { focus = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("本次评审重点") },
                        shape = MaterialTheme.shapes.medium,
                    )
                    Column {
                        val label = target ?: primary
                        OutlinedButton(onClick = { chooseBot = true }, enabled = !busy) {
                            Text("目标 Bot · " + (label?.let { profiles.summaries[it]?.label ?: it } ?: "默认 Bot"))
                        }
                        DropdownMenu(
                            expanded = chooseBot,
                            onDismissRequest = { chooseBot = false },
                            containerColor = scheme.surfaceContainerHigh,
                        ) {
                            (listOf<String?>(null) + directory?.profiles.orEmpty().filter { it != primary }).forEach { profile ->
                                DropdownMenuItem(
                                    text = { Text(profile?.let { profiles.summaries[it]?.label ?: it } ?: "默认 Bot") },
                                    onClick = {
                                        chooseBot = false
                                        target = profile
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
                            selectedId = next.id
                        } else {
                            error = "模板未能保存"
                        }
                    },
                ) { Text("保存模板") }
            } else if (template != null) {
                TextButton(
                    enabled = !busy && (target == null || target in directory?.profiles.orEmpty()),
                    onClick = {
                        val selectedFiles = files
                        val destination = target
                        val materialText = material
                        val focusText = focus
                        busy = true
                        error = ""
                        scope.launch {
                            val staged = mutableListOf<ComposerAttachment>()
                            var placed = false
                            try {
                                withContext(Dispatchers.IO) { selectedFiles.forEach { staged.add(attachments.importUri(it, false)) } }
                                val draft = template.draft(materialText, focusText, staged.map { it.name })
                                placed = canRead(template) && draft.isNotBlank() && onPlace(destination, draft, staged.toList())
                                if (placed) onDismiss() else error = "未能保存到目标草稿，请核对材料和 Bot 后重试"
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                error = "文档或目标草稿暂时不可用，请重新选择后重试"
                            } finally {
                                if (!placed) staged.forEach(attachments::discard)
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
