package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesEmptyState
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesShimmerList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ProjectOrganizer(
    project: MobileProject,
    projects: List<MobileProject>,
    rows: List<MessageFeedRow>,
    access: ProjectSessionAccess,
    onUnauthorized: () -> Unit,
    onBack: () -> Unit,
    onSuccess: () -> Unit,
    ownerLabel: String? = null,
    scheduleNavigation: ScheduleNavigation? = null,
    onBusyChange: (Boolean) -> Unit = {},
) {
    val owner = project.profile
    val ownerDisplay = ownerLabel?.takeIf(String::isNotBlank) ?: owner
    var sessionId by remember(project) { mutableStateOf<String?>(null) }
    var busy by remember(project) { mutableStateOf(false) }
    var search by rememberSaveable(project.profile, project.id) { mutableStateOf("") }
    val candidates = rows.filter { it.projectSessionId(owner) != null && access.canEdit(owner) }
    SideEffect { onBusyChange(busy) }

    fun back() {
        if (!busy) {
            if (sessionId != null) sessionId = null else onBack()
        }
    }
    val paneBackEnabled = LocalPaneBackEnabled.current
    if (scheduleNavigation != null && paneBackEnabled) {
        scheduleNavigation.Bind(
            inPane = true,
            canLeave = { !busy },
            back = {
                back()
                true
            },
        )
    }
    BackHandler(enabled = paneBackEnabled) { back() }
    Column(Modifier.fillMaxSize()) {
        HermesPageTopBar(if (sessionId == null) "整理会话" else "选择归类", ::back, backEnabled = !busy)
        val selected = sessionId
        if (selected != null) {
            val row = candidates.singleOrNull { it.projectSessionId(owner) == selected }
            ProjectPlacementChoices(project, projects, selected, row, access, { busy = it }, onUnauthorized, onSuccess, ownerDisplay)
            return@Column
        }
        val visible = candidates.filter { it.title.contains(search.trim(), true) || it.summary.preview.contains(search.trim(), true) }
        val repeated = candidates.groupingBy { it.title }.eachCount()
        LazyColumn(
            Modifier.fillMaxSize().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Text("$ownerDisplay · ${project.name}", color = MaterialTheme.colorScheme.primary)
                CatalogSearchBar(
                    query = search,
                    onQueryChange = { search = it },
                    placeholder = "选择同一 Bot 的私聊",
                    modifier = Modifier.padding(vertical = 8.dp),
                )
                if (visible.isEmpty()) {
                    HermesEmptyState(
                        icon = if (search.isEmpty()) HermesIcon.Inbox else HermesIcon.Search,
                        title = if (search.isEmpty()) "暂无可整理的空闲私聊" else "未找到匹配的会话",
                        description = if (search.isEmpty()) "只有当前 Bot 的空闲私聊可在此调整归类" else "试试更换搜索关键词",
                    )
                }
            }
            itemsIndexed(visible, key = { _, row -> row.key }) { index, row ->
                val id = row.projectSessionId(owner) ?: return@itemsIndexed
                val label =
                    if (repeated[row.title] == 1) {
                        row.title
                    } else {
                        val whenLabel = messageTimeLabel(row.summary.time)
                        if (whenLabel.isNotBlank()) "${row.title} · $whenLabel" else "${row.title} · 第 ${index + 1} 条"
                    }
                ProfileSettingsRow(label, row.summary.preview) { sessionId = id }
            }
        }
    }
}

@Composable
private fun ProjectPlacementChoices(
    project: MobileProject,
    projects: List<MobileProject>,
    sessionId: String,
    row: MessageFeedRow?,
    access: ProjectSessionAccess,
    setBusy: (Boolean) -> Unit,
    onUnauthorized: () -> Unit,
    onSuccess: () -> Unit,
    ownerDisplay: String,
) {
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(row)
    var revision by remember { mutableIntStateOf(0) }
    var review by remember { mutableStateOf<ProjectSessionReview?>(null) }
    var note by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }

    fun failure(error: Exception) {
        if (error is CancellationException) throw error
        if (error is ApiException && error.httpCode == 401) onUnauthorized()
        note =
            when {
                error is ApiException && error.httpCode == 403 -> "此会话暂时不可整理"
                saving -> "归类结果尚未确认，请重新核对"
                else -> "未能核对当前归类"
            }
    }

    LaunchedEffect(project, sessionId, revision) {
        review = null
        note = ""
        try {
            review = access.review(project, sessionId) { latest }
        } catch (e: Exception) {
            failure(e)
        }
    }

    fun submit(choice: ProjectMembership) {
        if (saving || latest == null) return
        val checked = review ?: return
        saving = true
        setBusy(true)
        review = null
        scope.launch {
            try {
                val result = checked.apply(choice)
                access.changed(project.profile)
                when (result) {
                    is SessionMutationOutcome.Applied -> onSuccess()
                    is SessionMutationOutcome.Conflict -> note = "另一端已经修改过会话，请重新核对"
                    is SessionMutationOutcome.Rejected -> note = "无法归类，请检查项目权限"
                    SessionMutationOutcome.Unavailable -> note = "当前服务器暂不支持整理会话"
                    else -> note = "归类结果尚未确认，请重新核对"
                }
            } catch (e: Exception) {
                failure(e)
            } finally {
                saving = false
                setBusy(false)
            }
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (row == null) {
            Text("会话状态已变化，请返回重新选择")
            return@Column
        }
        Text(row.title, style = MaterialTheme.typography.titleLarge)
        Text("$ownerDisplay · ${project.name}", color = MaterialTheme.colorScheme.primary)
        val current = review?.membership
        if (current == null) {
            if (note.isBlank()) HermesShimmerList(count = 3, lines = 1) else Text(note)
            if (!saving && note.isNotEmpty()) TextButton(onClick = { revision++ }) { Text("重新核对") }
            return@Column
        }
        val mode =
            when (current) {
                ProjectMembership.Auto -> "自动归类"
                ProjectMembership.Detached -> "未归属"
                is ProjectMembership.Assigned ->
                    projects.singleOrNull { it.profile == project.profile && it.id == current.projectId }?.name ?: "其他项目"
            }
        Text("当前归类 · $mode", color = MaterialTheme.colorScheme.onSurfaceVariant)
        val destination = ProjectMembership.Assigned(project.id)
        if (current != destination) {
            ProfileSettingsRow("归入此项目", showChevron = false) { submit(destination) }
        }
        if (current != ProjectMembership.Detached) {
            ProfileSettingsRow("移至未归属", showChevron = false) { submit(ProjectMembership.Detached) }
        }
        if (current != ProjectMembership.Auto) {
            ProfileSettingsRow("按目录自动归类", showChevron = false) { submit(ProjectMembership.Auto) }
        }
    }
}
