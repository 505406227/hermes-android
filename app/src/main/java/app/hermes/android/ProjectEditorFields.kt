package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.graphics.toColorInt

@Composable
internal fun ProjectFieldsForm(
    fields: ProjectFields,
    enabled: Boolean,
    onChange: (ProjectFields) -> Unit,
) {
    val full = Modifier.fillMaxWidth()
    OutlinedTextField(
        value = fields.name,
        onValueChange = { onChange(fields.copy(name = it)) },
        label = { Text("项目名称") },
        singleLine = true,
        modifier = full.testTag("project-name"),
        enabled = enabled,
    )
    OutlinedTextField(
        value = fields.description,
        onValueChange = { onChange(fields.copy(description = it)) },
        label = { Text("简介") },
        maxLines = 4,
        supportingText = { Text("仅用于辨认项目，不会加入系统提示词。") },
        modifier = full.testTag("project-description"),
        enabled = enabled,
    )
    Row(full, horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = fields.icon,
            onValueChange = { if (it.length <= maxOf(fields.icon.length, 24)) onChange(fields.copy(icon = it)) },
            label = { Text("图标") },
            singleLine = true,
            modifier = Modifier.weight(.32f),
            enabled = enabled,
        )
        OutlinedTextField(
            value = fields.color,
            onValueChange = { onChange(fields.copy(color = it)) },
            label = { Text("颜色") },
            singleLine = true,
            modifier = Modifier.weight(.68f),
            enabled = enabled,
        )
    }
    val accents = listOf("默认" to "", "靛蓝" to "#4E60B5", "松绿" to "#32836C", "琥珀" to "#B8752B", "珊瑚" to "#C75655", "紫藤" to "#8458AC")
    Row(full, horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        for ((name, hex) in accents) {
            val active = hex.equals(fields.color, true)
            val ink = if (hex.isEmpty()) MaterialTheme.colorScheme.outline else Color(hex.toColorInt())
            Box(
                Modifier
                    .weight(1f)
                    .size(46.dp)
                    .clip(CircleShape)
                    .selectable(active, enabled, Role.RadioButton) { onChange(fields.copy(color = hex)) }
                    .semantics { contentDescription = "$name 项目色" },
                contentAlignment = Alignment.Center,
            ) {
                val border = if (active) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape) else Modifier
                Box(
                    Modifier
                        .size(34.dp)
                        .then(border)
                        .padding(5.dp)
                        .background(ink, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (hex.isEmpty()) AppIcon(AppIconName.Close, size = 16.dp, tint = MaterialTheme.colorScheme.surface)
                }
            }
        }
    }
}

@Composable
internal fun ProjectMark(fields: ProjectFields?) {
    if (fields == null) return
    val icon = fields.icon.takeIf { it.isNotBlank() && it.length <= 12 }
    val tint =
        fields.color
            .takeIf { Regex("#[0-9a-fA-F]{6}").matches(it) }
            ?.let { Color(it.toColorInt()) }
    if (icon == null && tint == null) return
    val accent = tint ?: MaterialTheme.colorScheme.primary
    Box(
        Modifier.size(36.dp).background(accent.copy(alpha = .14f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (icon != null) {
            Text(icon, maxLines = 1)
        } else {
            Box(Modifier.size(14.dp).background(accent, CircleShape))
        }
    }
}

@Composable
internal fun ProjectPathInput(
    value: String,
    enabled: Boolean,
    optional: Boolean,
    onChange: (String) -> Unit,
) {
    val invalid = value.isNotEmpty() && !projectDirectoryPath(value)
    OutlinedTextField(
        value = value,
        enabled = enabled,
        onValueChange = onChange,
        singleLine = true,
        isError = invalid,
        label = { Text(if (optional) "主目录（可选）" else "目录路径") },
        supportingText = {
            val hint =
                when {
                    invalid -> "请填写已有目录的完整路径，去掉末尾分隔符"
                    optional && value.isEmpty() -> "留空即可只做会话归类。"
                    else -> "仅登记路径，不会新建目录或上传文件。"
                }
            Text(hint)
        },
        modifier = Modifier.fillMaxWidth().testTag("project-path"),
    )
}

@Composable
internal fun ProjectFolderRow(
    folder: ProjectFolder,
    enabled: Boolean,
    action: (Boolean) -> Unit,
) {
    var expanded by remember(folder) { mutableStateOf(false) }
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                if (folder.primary) Text("主目录", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                if (folder.label.isNotEmpty()) Text(folder.label)
                Text(folder.path, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Box {
                IconButton(onClick = { expanded = true }, enabled = enabled) {
                    AppIcon(AppIconName.More, contentDescription = "管理目录 ${folder.path}")
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    if (!folder.primary) {
                        DropdownMenuItem(text = { Text("设为主目录") }, onClick = {
                            expanded = false
                            action(true)
                        })
                    }
                    DropdownMenuItem(text = { Text("解除关联") }, onClick = {
                        expanded = false
                        action(false)
                    })
                }
            }
        }
    }
}

@Composable
internal fun AddProjectDirectory(
    record: ProjectRecord,
    onDismiss: () -> Unit,
    onChange: (ProjectChange) -> Unit,
) {
    var path by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    val duplicate = record.folders.any { it.path == path }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("关联服务器目录") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${record.profile} · ${record.fields.name}")
                ProjectPathInput(path, enabled = true, optional = false) { path = it }
                if (duplicate) Text("这个目录已经关联", color = MaterialTheme.colorScheme.error)
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("目录别名（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("project-folder-label"),
                )
                if (record.folders.isEmpty()) Text("首个目录会成为主目录。")
            }
        },
        confirmButton = {
            TextButton(
                enabled = !duplicate && projectDirectoryPath(path) && label.none(Char::isISOControl),
                onClick = { onChange(ProjectChange.add(record, path, label)) },
            ) { Text("确认关联") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun ConfirmProjectChange(
    change: ProjectChange,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val project = requireNotNull(change.before)
    val (verb, effect) =
        when (change.method) {
            "projects.set_primary" -> "切换" to "把下方路径设为主目录。已有会话继续使用原来的工作目录。"
            "projects.remove_folder" -> {
                val next = if (project.primary?.path == change.path && project.folders.size > 1) "服务器会在其余目录中指定新的主目录。" else ""
                "解除" to "只解除下方目录与项目的关联，文件和会话保留。$next"
            }
            "projects.archive" ->
                if (project.archived) {
                    "恢复" to "将项目放回项目列表，保留会话各自的归档状态。"
                } else {
                    "归档" to "项目将移到已归档列表。会话不会一起归档，自动归类可能发生变化。"
                }
            else -> return
        }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(project.fields.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Bot · ${project.profile}")
                Text(effect)
                if (change.path.isNotEmpty()) Text(change.path, color = MaterialTheme.colorScheme.primary)
            }
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("确认$verb") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
