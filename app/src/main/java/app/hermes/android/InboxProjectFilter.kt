package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun InboxProjects.availableProjects(): List<ProjectListing> =
    entries.filter { !it.project.archived && it.project.profile in visible }

@Composable
internal fun InboxProjectMenu(
    expanded: Boolean,
    width: Dp,
    height: Dp,
    catalog: InboxProjects,
    selected: String?,
    dismiss: () -> Unit,
    select: (String?) -> Unit,
    manage: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val options = catalog.availableProjects()
    val labels = options.groupingBy { it.project.name }.eachCount()
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = dismiss,
        modifier =
            Modifier
                .width((width - 36.dp).coerceIn(144.dp, 344.dp))
                .heightIn(max = (height * 0.52f).coerceAtLeast(110.dp))
                .testTag("messages-project-menu"),
        shape = RoundedCornerShape(22.dp),
        containerColor = colors.surfaceContainerLow,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("按项目筛选", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
            TextButton(onClick = manage) { Text("管理项目") }
        }
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ProjectChoice("全部对话", selected == null) { select(null) }
            for ((item) in options) {
                val label = if (labels[item.name] == 1) item.name else "${item.name} · ${item.profile}"
                ProjectChoice(label, item.key == selected) { select(item.key) }
            }
        }
    }
}

@Composable
private fun ProjectChoice(
    title: String,
    active: Boolean,
    choose: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .clip(CircleShape)
            .background(if (active) colors.primary else colors.surfaceContainerHigh)
            .selectable(active, role = Role.RadioButton, onClick = choose)
            .heightIn(min = HandTarget)
            .padding(horizontal = 15.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            title,
            color = if (active) colors.onPrimary else colors.onSurface,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun MessageFeedRow.belongsToProject(
    project: MobileProject,
    members: Set<String>,
): Boolean {
    if (room != null || profile != project.profile || archived) return false
    val assigned = item.directoryEntry?.projectId
    if (project.kind == ProjectKind.Saved && assigned != null) return assigned == project.id
    return item.sessionIds.any(members::contains)
}

/**
 * Resolve the entire membership while letting both the inbox and project page
 * show the first usable page. A superseded request cannot publish another page.
 */
internal suspend fun readProjectMembership(
    isCurrent: () -> Boolean,
    next: suspend (String?) -> ProjectSessionPage,
    publish: (Set<String>, Boolean) -> Unit,
) {
    val found = linkedSetOf<String>()
    val seen = mutableSetOf<String>()
    var cursor: String? = null
    do {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return
        val result = next(cursor)
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return
        cursor = result.cursor
        if (cursor != null && !seen.add(cursor)) throw ApiException("项目会话已变化，请下拉刷新")
        found.addAll(result.ids)
        publish(found.toSet(), cursor == null)
    } while (cursor != null)
}

@Composable
internal fun projectFeed(
    gateway: NativeGateway,
    catalog: InboxProjects,
    filter: ProjectListing,
    rows: List<MessageFeedRow>,
    onUnauthorized: () -> Unit,
): Pair<List<MessageFeedRow>, String?> {
    val project = filter.project
    var ids by remember(catalog, project.key) { mutableStateOf(filter.previewIds) }
    var loading by remember(catalog, project.key) { mutableStateOf(true) }
    var failed by remember(catalog, project.key) { mutableStateOf(false) }
    var denied by remember(catalog, project.key) { mutableStateOf(false) }
    LaunchedEffect(catalog, filter, catalog.revision) {
        val revision = catalog.revision
        if (filter.count != null && filter.count == filter.previewIds.size) {
            ids = filter.previewIds
            loading = false
            failed = false
            denied = false
            return@LaunchedEffect
        }
        loading = true
        failed = false
        try {
            readProjectMembership(
                isCurrent = { catalog.revision == revision && project.profile in catalog.visible },
                next = { gateway.readProjectSessions(project, it) },
            ) { found, complete ->
                denied = false
                ids = if (complete) found else ids + found
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure is ApiException &&
                failure.httpCode in setOf(401, 403, 404) ||
                failure is NativeGatewayRpcException &&
                failure.code == 4003
            ) {
                denied = true
                ids = emptySet()
            }
            if (failure is ApiException && failure.httpCode == 401) onUnauthorized()
            failed = true
        } finally {
            if (catalog.revision == revision) loading = false
        }
    }
    val empty =
        when {
            denied -> "此项目已无法访问"
            failed -> "暂时无法查看会话，请下拉刷新"
            loading -> null
            else -> "这个项目还没有私聊"
        }
    val showing = if (denied) emptyList() else rows.filter { it.belongsToProject(project, ids) }
    return showing to empty
}
