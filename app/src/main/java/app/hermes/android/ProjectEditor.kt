package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal class ProjectEditorTarget(
    val owner: String,
    val grant: Long,
    val authentication: Long,
    val original: ProjectRecord? = null,
    val suggestedPath: String = "",
    val suggestedName: String = "",
)

@Composable
internal fun ProjectEditor(
    target: ProjectEditorTarget,
    ownerLabel: String,
    access: ProjectSessionAccess,
    onUnauthorized: () -> Unit,
    onClose: (refresh: Boolean) -> Unit,
    onOpen: (ProjectRecord) -> Unit,
    restore: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    var saved by remember(target) { mutableStateOf(target.original) }
    val record = saved
    val creating = record == null
    var fields by remember(target) { mutableStateOf(record?.fields ?: ProjectFields(target.suggestedName)) }
    var initialPath by remember(target) { mutableStateOf(target.suggestedPath) }
    var adding by remember(target) { mutableStateOf(false) }
    var confirmation by remember(target) {
        mutableStateOf(
            if (restore &&
                record?.archived == true
            ) {
                ProjectChange.archive(record)
            } else {
                null
            },
        )
    }
    var inFlight by remember(target) { mutableStateOf(false) }
    var pending by remember(target) { mutableStateOf<ProjectAttempt?>(null) }
    var existing by remember(target) { mutableStateOf<ProjectRecord?>(null) }
    var notice by remember(target) { mutableStateOf("") }
    var needsRefresh by remember(target) { mutableStateOf(false) }
    var changed by remember(target) { mutableStateOf(false) }
    var discard by remember(target) { mutableStateOf(false) }
    val editable = pending == null && !inFlight && !needsRefresh
    val unsaved =
        if (creating) {
            fields != ProjectFields(target.suggestedName) || initialPath != target.suggestedPath
        } else {
            fields !=
                record?.fields
        }

    fun leave() {
        if (inFlight) return
        if (unsaved && pending == null) {
            discard = true
        } else {
            onClose(changed || needsRefresh || pending != null)
        }
    }

    fun submit(attempt: ProjectAttempt) {
        if (inFlight || needsRefresh || pending?.let { it !== attempt } == true) return
        inFlight = true
        notice = ""
        existing = null
        scope.launch {
            try {
                val outcome = access.submit(target, attempt)
                coroutineContext.ensureActive()
                when (outcome) {
                    is ProjectOutcome.Saved -> {
                        pending = null
                        val fresh = outcome.record
                        when (attempt.change.method) {
                            "projects.add_folder", "projects.set_primary", "projects.remove_folder" -> {
                                saved = fresh
                                changed = true
                                notice =
                                    when (attempt.change.method) {
                                        "projects.add_folder" -> "已关联目录"
                                        "projects.set_primary" -> "已更新主目录"
                                        else -> "已解除目录关联"
                                    }
                            }
                            else -> onOpen(fresh)
                        }
                    }
                    is ProjectOutcome.Existing -> {
                        notice = "这个主目录已经属于「${outcome.record.fields.name}」"
                        existing = outcome.record
                    }
                    ProjectOutcome.Changed -> {
                        notice = "项目已变化或标识冲突，未提交。请回到项目列表重新核对。"
                        needsRefresh = true
                    }
                    ProjectOutcome.Unconfirmed -> {
                        pending = attempt
                        notice = "尚未核实结果，请回到项目列表核对。不会重复提交。"
                    }
                    ProjectOutcome.Unavailable -> {
                        needsRefresh = true
                        notice = "当前 Bot 不支持这项操作"
                    }
                    ProjectOutcome.Rejected -> {
                        needsRefresh = true
                        notice = "服务器未接受更改，请返回核对项目和权限"
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                when {
                    error is ApiException && error.httpCode == 401 -> onUnauthorized()
                    error is ApiException && error.httpCode == 403 || error is NativeGatewayRpcException && error.code == 4003 ->
                        onClose(
                            true,
                        )
                    attempt.dispatched -> {
                        pending = attempt
                        notice = "尚未核实结果，请回到项目列表核对。不会重复提交。"
                    }
                    else -> notice = "暂时无法核对项目，未提交更改"
                }
            } finally {
                inFlight = false
            }
        }
    }

    val formValid = fields.normalized().valid() && (initialPath.isEmpty() || projectDirectoryPath(initialPath))
    BackHandler { leave() }
    Column(Modifier.fillMaxSize()) {
        HermesPageTopBar(if (creating) "新建项目" else "项目资料", ::leave, backEnabled = !inFlight) {
            if (pending != null) {
                TextButton(enabled = !inFlight, onClick = { pending?.let(::submit) }) { Text("重新核对") }
            } else if (record?.archived != true) {
                TextButton(
                    enabled = editable && formValid && fields.normalized() != record?.fields,
                    onClick = {
                        val change =
                            if (record == null) {
                                ProjectChange.create(target.owner, fields, initialPath)
                            } else {
                                ProjectChange.update(record, fields)
                            }
                        submit(ProjectAttempt(change))
                    },
                ) { Text(if (creating) "创建" else "保存") }
            }
        }
        if (notice.isNotBlank() || inFlight) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(if (inFlight) "正在核对…" else notice, style = MaterialTheme.typography.bodyMedium)
                    existing?.let { known -> TextButton(onClick = { onOpen(known) }) { Text("打开已有项目") } }
                }
            }
        }
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val bot = if (ownerLabel == target.owner) ownerLabel else "$ownerLabel · ${target.owner}"
            Text("所属 Bot　$bot", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            if (record?.archived == true) {
                Text(record.fields.name, style = MaterialTheme.typography.titleLarge)
                Text("项目已归档，原会话仍保留各自的归档状态。")
                Button(enabled = editable, onClick = { confirmation = ProjectChange.archive(record) }) { Text("恢复项目") }
            } else {
                ProjectFieldsForm(fields, editable) {
                    fields = it
                    existing = null
                    notice = ""
                }
                SettingsSectionHeader("服务器目录")
                if (record == null) {
                    ProjectPathInput(initialPath, editable, optional = true) {
                        initialPath = it
                        existing = null
                        notice = ""
                    }
                } else {
                    if (record.folders.isEmpty()) Text("尚未关联目录", style = MaterialTheme.typography.bodyMedium)
                    record.folders.forEach { folder ->
                        ProjectFolderRow(folder, editable && !unsaved) { primary ->
                            confirmation =
                                if (primary) ProjectChange.makePrimary(record, folder.path) else ProjectChange.remove(record, folder.path)
                        }
                    }
                    if (unsaved) Text("先保存资料，再管理目录或归档。", style = MaterialTheme.typography.bodySmall)
                    ProfileSettingsRow("关联目录", enabled = editable && !unsaved) { adding = true }
                    ProfileSettingsRow("归档项目", enabled = editable && !unsaved, showChevron = false) {
                        confirmation = ProjectChange.archive(record)
                    }
                }
            }
        }
    }
    if (record != null && adding) {
        AddProjectDirectory(record, { adding = false }) {
            adding = false
            submit(ProjectAttempt(it))
        }
    }
    confirmation?.let { action ->
        ConfirmProjectChange(action, {
            confirmation = null
            if (restore) onClose(false)
        }) {
            confirmation = null
            submit(ProjectAttempt(action))
        }
    }
    if (discard) {
        AlertDialog(
            onDismissRequest = { discard = false },
            title = { Text("放弃未保存的项目资料？") },
            dismissButton = { TextButton(onClick = { discard = false }) { Text("继续编辑") } },
            confirmButton = { TextButton(onClick = { onClose(changed || needsRefresh) }) { Text("放弃更改") } },
        )
    }
}
