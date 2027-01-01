package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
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

internal data class ProjectEditorLeaveState(
    val inFlight: Boolean = false,
    val unsaved: Boolean = false,
    val pending: Boolean = false,
    val needsRefresh: Boolean = false,
)

@Composable
internal fun ProjectEditor(
    target: ProjectEditorTarget,
    ownerLabel: String,
    access: ProjectSessionAccess,
    onUnauthorized: () -> Unit,
    onClose: (refresh: Boolean) -> Unit,
    onOpen: (ProjectRecord) -> Unit,
    onShared: (ProjectSharing, ProjectRecord) -> Unit,
    restore: Boolean = false,
    botLabels: Map<String, String> = emptyMap(),
    scheduleNavigation: ScheduleNavigation? = null,
    externalLeaveRequest: Int = 0,
    hasExternalLeavePending: Boolean = false,
    onLeaveStateChanged: (ProjectEditorLeaveState) -> Unit = {},
    onExternalLeaveConfirm: ((refresh: Boolean) -> Unit)? = null,
    onExternalLeaveDismissed: () -> Unit = {},
    onExternalLeaveBlocked: (DirectedProjectOutcome) -> Unit = {},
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
    var externalDiscard by remember(target) { mutableStateOf(false) }
    val editable = pending == null && !inFlight && !needsRefresh
    val unsaved =
        if (creating) {
            fields != ProjectFields(target.suggestedName) || initialPath != target.suggestedPath
        } else {
            fields != record.fields
        }
    val leaveState =
        ProjectEditorLeaveState(
            inFlight = inFlight,
            unsaved = unsaved,
            pending = pending != null,
            needsRefresh = changed || needsRefresh,
        )
    SideEffect { onLeaveStateChanged(leaveState) }

    fun leave() {
        if (inFlight) return
        if (unsaved && pending == null) {
            externalDiscard = false
            discard = true
        } else {
            onClose(changed || needsRefresh || pending != null)
        }
    }

    LaunchedEffect(hasExternalLeavePending) {
        if (!hasExternalLeavePending && externalDiscard) {
            externalDiscard = false
            discard = false
        }
    }

    LaunchedEffect(externalLeaveRequest) {
        if (externalLeaveRequest == 0) return@LaunchedEffect
        when {
            inFlight -> onExternalLeaveBlocked(DirectedProjectOutcome.BlockedInFlight)
            pending != null -> onExternalLeaveBlocked(DirectedProjectOutcome.BlockedPending)
            unsaved -> {
                externalDiscard = true
                discard = true
            }
            else -> onExternalLeaveConfirm?.invoke(changed || needsRefresh) ?: onClose(changed || needsRefresh)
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
                            "projects.set_agents" -> onShared(requireNotNull(attempt.change.sharing), fresh)
                            "projects.add_folder", "projects.set_primary", "projects.remove_folder" -> {
                                saved = fresh
                                changed = true
                            }
                            else -> onOpen(fresh)
                        }
                    }
                    is ProjectOutcome.Existing -> {
                        notice = "这个主目录已经属于「${outcome.record.fields.name}」"
                        existing = outcome.record
                    }
                    ProjectOutcome.Changed -> {
                        notice = "项目已变化，请返回列表重新选择。"
                        needsRefresh = true
                    }
                    ProjectOutcome.Unconfirmed -> {
                        pending = attempt
                        notice = "无法确认是否保存，请返回项目列表查看。"
                    }
                    ProjectOutcome.Unavailable -> {
                        needsRefresh = true
                        notice = "当前 Bot 不支持这项操作"
                    }
                    ProjectOutcome.Rejected -> {
                        needsRefresh = true
                        notice = "无法保存，请检查项目权限。"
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
                        notice = "无法确认是否保存，请返回项目列表查看。"
                    }
                    else -> notice = "暂时无法保存，请稍后重试。"
                }
            } finally {
                inFlight = false
            }
        }
    }

    val formValid = fields.normalized().valid() && (initialPath.isEmpty() || projectDirectoryPath(initialPath))
    val paneBackEnabled = LocalPaneBackEnabled.current
    if (scheduleNavigation != null && paneBackEnabled) {
        scheduleNavigation.Bind(
            inPane = true,
            canLeave = { !inFlight && !unsaved && pending == null },
            back = {
                leave()
                true
            },
        )
    }
    BackHandler(enabled = paneBackEnabled) { leave() }
    Column(Modifier.fillMaxSize()) {
        HermesPageTopBar(if (creating) "新建项目" else "项目资料", ::leave, backEnabled = !inFlight) {
            if (inFlight) {
                SettingsProgress(Modifier.padding(horizontal = 16.dp))
            } else if (pending != null) {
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
        if (notice.isNotBlank() && !inFlight) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(notice, style = MaterialTheme.typography.bodyMedium)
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
            Text("所属 Bot　$ownerLabel", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            if (record?.archived == true) {
                Text(record.fields.name, style = MaterialTheme.typography.titleLarge)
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
                    record.folders.forEach { folder ->
                        ProjectFolderRow(folder, editable && !unsaved) { primary ->
                            confirmation =
                                if (primary) ProjectChange.makePrimary(record, folder.path) else ProjectChange.remove(record, folder.path)
                        }
                    }
                    if (unsaved) Text("先保存资料，再管理目录、共享或归档。", style = MaterialTheme.typography.bodySmall)
                    ProfileSettingsRow("关联目录", enabled = editable && !unsaved) { adding = true }
                    ProjectSharingSection(
                        record = record,
                        access = access,
                        enabled = editable && !unsaved,
                        botLabels = botLabels + (target.owner to ownerLabel),
                    ) { confirmation = it }
                    ProfileSettingsRow("归档项目", enabled = editable && !unsaved, showChevron = false) {
                        confirmation = ProjectChange.archive(record)
                    }
                }
            }
        }
    }
    if (record != null && adding) {
        AddProjectDirectory(record, { adding = false }, ownerLabel = ownerLabel) {
            adding = false
            submit(ProjectAttempt(it))
        }
    }
    confirmation?.let { action ->
        ConfirmProjectChange(
            change = action,
            onDismiss = {
                confirmation = null
                if (restore) onClose(false)
            },
            ownerLabel = ownerLabel,
        ) {
            confirmation = null
            submit(ProjectAttempt(action))
        }
    }
    if (discard) {
        HermesConfirmDialog(
            title = "放弃未保存的项目资料？",
            confirmLabel = "放弃更改",
            cancelLabel = "继续编辑",
            destructive = true,
            onDismiss = {
                discard = false
                if (externalDiscard) {
                    externalDiscard = false
                    onExternalLeaveDismissed()
                }
            },
            onConfirm = {
                if (inFlight) return@HermesConfirmDialog
                discard = false
                val fromExternal = externalDiscard
                externalDiscard = false
                if (fromExternal && onExternalLeaveConfirm != null) {
                    onExternalLeaveConfirm(changed || needsRefresh)
                } else {
                    onClose(changed || needsRefresh)
                }
            },
        )
    }
}
