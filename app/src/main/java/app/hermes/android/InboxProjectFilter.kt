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
            ProjectChoice("全部私聊", selected == null) { select(null) }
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

/** The tree is a preview. Automatically page the selected bucket, keeping the normal message list and actions. */
@Composable
internal fun projectFeed(
    gateway: NativeGateway,
    catalog: InboxProjects,
    filter: ProjectListing,
    rows: List<MessageFeedRow>,
    onUnauthorized: () -> Unit,
): Pair<List<MessageFeedRow>, String> {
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
            val found = linkedSetOf<String>()
            val seen = mutableSetOf<String>()
            var cursor: String? = null
            do {
                val result = gateway.readProjectSessions(project, cursor)
                coroutineContext.ensureActive()
                if (catalog.revision != revision || project.profile !in catalog.visible) return@LaunchedEffect
                found.addAll(result.ids)
                cursor = result.cursor
                if (cursor != null && !seen.add(cursor)) throw ApiException("项目分页已失效")
                denied = false
                ids = if (cursor == null) found.toSet() else ids + found
            } while (cursor != null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure is ApiException && failure.httpCode in setOf(401, 403, 404) ||
                failure is NativeGatewayRpcException && failure.code == 4003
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
            failed -> "暂时无法读取项目会话"
            loading -> "正在读取会话"
            else -> "这个项目还没有私聊"
        }
    val showing = if (denied) emptyList() else rows.filter { it.belongsToProject(project, ids) }
    return showing to empty
}
