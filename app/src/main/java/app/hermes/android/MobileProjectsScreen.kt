package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesBannerAction
import app.hermes.android.designsystem.HermesEmptyState
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal enum class DirectedProjectOutcome {
    Accepted,
    Stale,
    BlockedInFlight,
    BlockedPending,
    Dismissed,
}

internal fun isDirectedProjectAllowed(
    directed: DirectedProject,
    visible: Collection<String>,
    grants: Map<String, Long?>,
    authGeneration: Long,
    entries: List<ProjectListing>,
): Boolean {
    val target = directed.listing.project
    return target.profile in visible &&
        directed.owner.profile == target.profile &&
        directed.owner.grant == grants[target.profile] &&
        directed.owner.authentication == authGeneration &&
        entries.singleOrNull { it.project.id == target.id && it.project.profile == target.profile } === directed.listing
}

internal class InboxProjects(
    val grants: Map<String, Long?>,
    val visible: List<String>,
) {
    var entries by mutableStateOf(emptyList<ProjectListing>())
    var failures by mutableIntStateOf(0)
    var loading by mutableStateOf(false)
    var revision by mutableIntStateOf(0)
        private set
    val requested get() = revision != 0

    fun refresh() {
        loading = true
        revision++
    }
}

@Composable
internal fun rememberInboxProjects(
    gateway: NativeGateway,
    profiles: BotProfileStore,
    verified: List<String>,
    access: ProjectSessionAccess,
    required: Boolean,
    onUnauthorized: () -> Unit,
): InboxProjects {
    val grants = verified.associateWith { runCatching { profiles.profileGrant(it) }.getOrNull() }
    val visible = verified.filter(access::canEdit)
    val catalog = remember(gateway, grants, visible) { InboxProjects(grants, visible) }
    LaunchedEffect(catalog, required) {
        if (required && !catalog.requested) catalog.refresh()
    }
    LaunchedEffect(catalog, catalog.revision) {
        if (!catalog.requested) return@LaunchedEffect
        val revision = catalog.revision
        catalog.loading = true
        catalog.failures = 0
        val permits = Semaphore(3)
        var signedOut = false
        coroutineScope {
            for ((profile, grant) in grants.filterKeys { it in visible }) {
                launch {
                    permits.withPermit {
                        if (signedOut) return@withPermit

                        fun publish(received: List<ProjectListing>) {
                            if (revision == catalog.revision &&
                                !signedOut &&
                                grant != null &&
                                runCatching { profiles.profileGrant(profile) }.getOrNull() == grant
                            ) {
                                catalog.entries = (catalog.entries.filterNot { it.project.profile == profile } + received).orderedProjects()
                            }
                        }
                        try {
                            if (grant == null || grant != profiles.profileGrant(profile)) throw ApiException("Bot 授权已变化")
                            val received =
                                gateway.readProjectCatalog(profile, { saved ->
                                    if (catalog.entries.none { it.project.profile == profile }) publish(saved)
                                }) {
                                    !signedOut && profile in visible && access.canEdit(profile)
                                }
                            coroutineContext.ensureActive()
                            if (received.incomplete) catalog.failures++
                            publish(received.entries)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            if (failure is ApiException && failure.httpCode == 401) {
                                if (!signedOut) onUnauthorized()
                                signedOut = true
                            } else {
                                if (failure is ApiException &&
                                    failure.httpCode == 403 ||
                                    failure is NativeGatewayRpcException &&
                                    failure.code == 4003
                                ) {
                                    publish(emptyList())
                                }
                                catalog.failures++
                            }
                        }
                    }
                }
            }
        }
        if (catalog.revision == revision) catalog.loading = false
    }
    return catalog
}

@Composable
internal fun MobileProjectsScreen(
    gateway: NativeGateway,
    profiles: BotProfileStore,
    catalog: InboxProjects,
    rows: List<MessageFeedRow>,
    access: ProjectSessionAccess,
    onStart: (ProjectOpening) -> Unit,
    onOpen: (MessageFeedRow, MobileProject) -> Unit,
    directed: DirectedProject? = null,
    onDirected: (DirectedProject, DirectedProjectOutcome) -> Unit = { _, _ -> },
    scheduleNavigation: ScheduleNavigation = remember { ScheduleNavigation() },
    onUnauthorized: () -> Unit,
    onBack: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedBot by rememberSaveable { mutableStateOf<String?>(null) }
    var archived by rememberSaveable { mutableStateOf(false) }
    val grants = catalog.grants
    val visible = catalog.visible
    val entries = catalog.entries
    val projects = entries.map { it.project }
    val owners = visible.filter { grants[it] != null }
    val listing = entries.singleOrNull { it.project.id == selectedId && it.project.profile == selectedBot }
    val project = listing?.project
    val record = project?.record
    val grant = grants[project?.profile]
    val editable = project != null && project.kind == ProjectKind.Saved && !project.archived && access.canEdit(project.profile)
    var editor by remember(gateway) { mutableStateOf<ProjectEditorTarget?>(null) }
    var editorLeave by remember(editor) { mutableStateOf(ProjectEditorLeaveState()) }
    var externalLeaveRequest by remember(editor) { mutableIntStateOf(0) }
    var pendingDirected by remember(editor) { mutableStateOf<DirectedProject?>(null) }
    var choosingOwner by remember(gateway) { mutableStateOf(false) }
    var organizing by remember(project) { mutableStateOf(false) }
    var organizingBusy by remember(project, organizing) { mutableStateOf(false) }
    val currentEditor = editor
    val editorInvalid =
        currentEditor != null &&
            (
                currentEditor.owner !in owners ||
                    grants[currentEditor.owner] != currentEditor.grant ||
                    gateway.authenticationGeneration != currentEditor.authentication
            )
    LaunchedEffect(organizing, editable) {
        if (!organizing || !editable) organizingBusy = false
    }
    LaunchedEffect(editorInvalid, pendingDirected) {
        if (!editorInvalid) return@LaunchedEffect
        val pending = pendingDirected ?: return@LaunchedEffect
        pendingDirected = null
        val stillAllowed =
            isDirectedProjectAllowed(
                directed = pending,
                visible = catalog.visible,
                grants = catalog.grants,
                authGeneration = gateway.authenticationGeneration,
                entries = catalog.entries,
            )
        onDirected(pending, if (stillAllowed) DirectedProjectOutcome.Dismissed else DirectedProjectOutcome.Stale)
    }

    fun closeEditor(
        closing: ProjectEditorTarget,
        refresh: Boolean,
    ) {
        editor = null
        if (refresh) {
            catalog.entries =
                catalog.entries.filterNot {
                    it.project.profile == closing.owner || it.project.id == closing.original?.id
                }
            catalog.refresh()
        }
    }

    LaunchedEffect(directed) {
        val prev = pendingDirected
        if (prev != null && prev !== directed) {
            pendingDirected = null
            onDirected(prev, DirectedProjectOutcome.Dismissed)
        }
        if (directed == null) return@LaunchedEffect
        val allowed =
            isDirectedProjectAllowed(
                directed = directed,
                visible = catalog.visible,
                grants = catalog.grants,
                authGeneration = gateway.authenticationGeneration,
                entries = catalog.entries,
            )
        if (!allowed) {
            onDirected(directed, DirectedProjectOutcome.Stale)
            return@LaunchedEffect
        }
        val activeEditor = editor != null && !editorInvalid
        val organizingActive = organizing && project != null && editable && editor == null && !choosingOwner
        when {
            activeEditor && editorLeave.inFlight -> onDirected(directed, DirectedProjectOutcome.BlockedInFlight)
            activeEditor && editorLeave.pending -> onDirected(directed, DirectedProjectOutcome.BlockedPending)
            activeEditor && editorLeave.unsaved -> {
                pendingDirected = directed
                externalLeaveRequest++
            }
            organizingActive && organizingBusy -> onDirected(directed, DirectedProjectOutcome.BlockedInFlight)
            else -> {
                val target = directed.listing.project
                val closingEditor = editor
                if (activeEditor && closingEditor != null && editorLeave.needsRefresh) {
                    closeEditor(closingEditor, refresh = true)
                } else {
                    editor = null
                }
                choosingOwner = false
                organizing = false
                pendingDirected = null
                selectedId = target.id
                selectedBot = target.profile
                archived = target.archived
                onDirected(directed, DirectedProjectOutcome.Accepted)
            }
        }
    }
    val browser =
        remember(record, grant, gateway) {
            if (record != null && !record.archived && grant != null && record.primary != null && record.profile in visible) {
                ProjectBrowser(record, grant, gateway.authenticationGeneration)
            } else {
                null
            }
        }
    val sessionState =
        androidx.compose.runtime.saveable
            .rememberSaveableStateHolder()

    fun back() {
        if (browser?.back() == true) return
        when {
            selectedId != null -> {
                selectedId = null
                selectedBot = null
            }
            archived -> archived = false
            else -> onBack()
        }
    }

    fun openEditor(
        owner: String,
        source: MobileProject? = null,
    ) {
        val grant = grants[owner] ?: return
        if (owner !in owners || source != null && source.profile != owner) return
        if (source != null && source.record == null && source.kind != ProjectKind.Repository) return
        val repository = source?.takeIf { it.kind == ProjectKind.Repository }
        editor =
            ProjectEditorTarget(
                owner,
                grant,
                gateway.authenticationGeneration,
                source?.record,
                repository?.id?.takeIf(::projectDirectoryPath).orEmpty(),
                repository?.name.orEmpty(),
            )
    }
    val target = editor
    if (target != null) {
        if (editorInvalid) {
            ProfileSettingsLayout("项目资料", { editor = null }) { Text("项目所属 Bot 或登录已变化，请返回重新选择") }
            return
        }
        ProjectEditor(
            target,
            profiles.summaries[target.owner]?.label ?: target.owner,
            access,
            onUnauthorized,
            onClose = { refresh -> closeEditor(target, refresh) },
            onShared = { sharing, fresh ->
                editor = null
                val remaining = catalog.entries.filterNot { it.project.id == fresh.id && it.project.profile in sharing.grants }
                catalog.entries =
                    if (target.owner in sharing.members) {
                        (remaining + ProjectListing(fresh.mobileProject())).orderedProjects()
                    } else {
                        selectedId = null
                        selectedBot = null
                        remaining
                    }
                sharing.grants.keys.forEach(access.changed)
                catalog.refresh()
            },
            onOpen = { verifiedRecord ->
                editor = null
                val fresh = verifiedRecord.mobileProject()
                catalog.entries = (entries.filterNot { it.project.key == fresh.key } + ProjectListing(fresh)).orderedProjects()
                archived = false
                selectedId = fresh.id.takeUnless { fresh.archived }
                selectedBot = fresh.profile.takeUnless { fresh.archived }
                access.changed(fresh.profile)
                catalog.refresh()
            },
            restore = target.original?.archived == true,
            botLabels = profiles.summaries.mapValues { it.value.label },
            scheduleNavigation = scheduleNavigation,
            externalLeaveRequest = externalLeaveRequest,
            hasExternalLeavePending = pendingDirected != null,
            onLeaveStateChanged = { if (editorLeave != it) editorLeave = it },
            onExternalLeaveConfirm = { refresh ->
                val pending = pendingDirected
                pendingDirected = null
                val stillAllowed =
                    pending != null &&
                        pending === directed &&
                        isDirectedProjectAllowed(
                            directed = pending,
                            visible = catalog.visible,
                            grants = catalog.grants,
                            authGeneration = gateway.authenticationGeneration,
                            entries = catalog.entries,
                        )
                if (!stillAllowed) {
                    // Never close the editor or drop draft A when the directed request was stale or replaced.
                    if (pending != null) onDirected(pending, DirectedProjectOutcome.Stale)
                } else {
                    closeEditor(target, refresh)
                    val next = pending.listing.project
                    choosingOwner = false
                    organizing = false
                    selectedId = next.id
                    selectedBot = next.profile
                    archived = next.archived
                    onDirected(pending, DirectedProjectOutcome.Accepted)
                }
            },
            onExternalLeaveDismissed = {
                val pending = pendingDirected
                pendingDirected = null
                if (pending != null) onDirected(pending, DirectedProjectOutcome.Dismissed)
            },
            onExternalLeaveBlocked = { outcome ->
                val pending = pendingDirected
                pendingDirected = null
                if (pending != null) onDirected(pending, outcome)
            },
        )
        return
    }
    if (choosingOwner) {
        ProfileSettingsLayout("选择项目所属 Bot", { choosingOwner = false }) {
            if (owners.isEmpty()) Text("暂时没有可用的 Bot")
            for (owner in owners) {
                val label = profiles.summaries[owner]?.label ?: owner
                ProfileSettingsRow(label, owner.takeIf { it != label }.orEmpty()) {
                    choosingOwner = false
                    openEditor(owner)
                }
            }
        }
        return
    }
    if (organizing && project != null && editable) {
        ProjectOrganizer(
            project = project,
            projects = projects,
            rows = rows,
            access = access,
            onUnauthorized = onUnauthorized,
            onBack = { organizing = false },
            onSuccess = { organizing = false },
            ownerLabel = profiles.summaries[project.profile]?.label ?: project.profile,
            scheduleNavigation = scheduleNavigation,
            onBusyChange = { organizingBusy = it },
        )
        return
    }
    BackHandler(enabled = LocalPaneBackEnabled.current) { back() }
    Column(Modifier.fillMaxSize()) {
        HermesPageTopBar(project?.name ?: if (archived) "已归档项目" else "项目", ::back) {
            if (editable && browser?.showing != true) {
                TextButton(onClick = { organizing = true }) { Text("整理会话") }
                if (record != null && grant != null) {
                    ProjectNewChat(record) { folder ->
                        onStart(ProjectOpening(record, folder, grant, gateway.authenticationGeneration))
                    }
                }
            }
            when {
                project == null && !archived && owners.isNotEmpty() ->
                    IconButton(onClick = {
                        val only = owners.singleOrNull()
                        if (only == null) choosingOwner = true else openEditor(only)
                    }) { AppIcon(AppIconName.Add, contentDescription = "新建项目") }
                editable && project.record != null ->
                    IconButton(onClick = { openEditor(project.profile, project) }) {
                        AppIcon(AppIconName.More, contentDescription = "项目资料与目录")
                    }
                project?.kind == ProjectKind.Repository && project.profile in owners ->
                    TextButton(onClick = { openEditor(project.profile, project) }) { Text("建为项目") }
            }
        }
        if (project != null) {
            when {
                project.archived ->
                    Column(Modifier.padding(16.dp)) {
                        Text("已归档")
                        if (project.record != null && project.profile in owners) {
                            TextButton(onClick = { openEditor(project.profile, project) }) { Text("恢复项目") }
                        }
                    }
                project.profile !in visible -> Text("当前无法查看此 Bot 的会话", Modifier.padding(16.dp))
                else -> {
                    if (browser != null) {
                        HermesSegmentedControl(
                            options = listOf("会话", "文件"),
                            selectedIndex = if (browser.showing) 1 else 0,
                            onSelect = { browser.tab(it == 1) },
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 5.dp).fillMaxWidth(),
                            large = true,
                        )
                    }
                    if (browser?.showing == true) {
                        ProjectFilePane(
                            browser = browser,
                            access = access,
                            onUnauthorized = onUnauthorized,
                            ownerLabel = profiles.summaries[project.profile]?.label ?: project.profile,
                        )
                    } else {
                        sessionState.SaveableStateProvider(project.key) {
                            ProjectDetails(
                                gateway = gateway,
                                catalog = catalog,
                                listing = listing,
                                rows = rows,
                                onOpen = { onOpen(it, project) },
                                onUnauthorized = onUnauthorized,
                                botLabel = profiles.summaries[project.profile]?.label ?: project.profile,
                                botLabels = profiles.summaries.mapValues { it.value.label },
                            )
                        }
                    }
                }
            }
        } else {
            CatalogSearchBar(
                query = query,
                onQueryChange = { query = it },
                placeholder = "搜索项目或 Bot",
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
            val latestById =
                buildMap {
                    rows.filter { it.room == null && !it.archived }.forEach { row -> row.item.sessionIds.forEach { put(it, row) } }
                }
            val matching =
                entries.filter { card ->
                    val item = card.project
                    item.archived == archived &&
                        listOf(item.name, item.profile, item.description, profiles.summaries[item.profile]?.label.orEmpty())
                            .any { it.contains(query.trim(), true) }
                }
            RefreshableContent(catalog.loading, catalog::refresh, Modifier.fillMaxSize()) {
                LazyColumn(
                    Modifier.fillMaxSize().padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (matching.isEmpty()) {
                        item {
                            when {
                                catalog.loading ->
                                    HermesShimmerList(
                                        count = 4,
                                        lines = 2,
                                        showLeadingCircle = true,
                                    )
                                grants.isEmpty() ->
                                    HermesEmptyState(
                                        icon = HermesIcon.Bot,
                                        title = "暂无可用 Bot",
                                        description = "先连接或授权 Bot 后即可查看项目",
                                    )
                                catalog.failures > 0 ->
                                    HermesEmptyState(
                                        icon = HermesIcon.Folder,
                                        title = "项目列表加载失败",
                                        description = "请检查连接后重试",
                                        primaryAction = HermesBannerAction(label = "重试", onClick = { catalog.refresh() }),
                                    )
                                else ->
                                    HermesEmptyState(
                                        icon = if (query.isBlank()) HermesIcon.Folder else HermesIcon.Search,
                                        title = if (query.isBlank()) "暂无项目" else "未找到匹配的项目",
                                        description = if (query.isBlank()) "点击右上角新建项目或下拉刷新" else "试试更换搜索关键词",
                                    )
                            }
                        }
                    }
                    items(matching, key = { it.project.key }) { card ->
                        val item = card.project
                        val profile = profiles.summaries[item.profile]?.label ?: item.profile
                        val kind =
                            when (item.kind) {
                                ProjectKind.Repository -> "自动发现"
                                ProjectKind.Saved, ProjectKind.Unassigned -> ""
                            }
                        val preview = card.previewIds.mapNotNull(latestById::get).distinctBy { it.key }
                        val count = card.count?.takeIf { it == preview.size && it > 0 }
                        val latest = preview.maxByOrNull { it.summary.time }
                        val caption =
                            listOfNotNull(
                                profile,
                                kind,
                                count?.let { "$it 条" },
                                latest?.let { messageTimeLabel(it.summary.time) },
                                latest?.title,
                            ).filter(String::isNotBlank).joinToString(" · ")
                        ProfileSettingsRow(item.name, caption, trailing = { ProjectMark(item.record?.fields) }) {
                            selectedId = item.id
                            selectedBot = item.profile
                        }
                    }
                    if (!archived && projects.any { it.archived }) {
                        item { ProfileSettingsRow("已归档项目") { archived = true } }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProjectNewChat(
    record: ProjectRecord,
    onStart: (ProjectFolder?) -> Unit,
) {
    var expanded by remember(record) { mutableStateOf(false) }
    Box {
        IconButton(onClick = {
            if (record.folders.size < 2) onStart(record.primary) else expanded = true
        }) {
            AppIcon(AppIconName.Add, contentDescription = "新建项目私聊")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            Text(
                "选择工作目录",
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            for (folder in record.folders.sortedByDescending { it.primary }) {
                DropdownMenuItem(
                    text = {
                        Column(Modifier.padding(vertical = 6.dp)) {
                            val caption =
                                listOfNotNull(
                                    folder.label.takeIf(String::isNotBlank),
                                    "主目录".takeIf { folder.primary },
                                ).joinToString(" · ")
                            if (caption.isNotEmpty()) {
                                Text(caption, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            }
                            Text(folder.path)
                        }
                    },
                    onClick = {
                        expanded = false
                        onStart(folder)
                    },
                )
            }
        }
    }
}

@Composable
private fun ProjectDetails(
    gateway: NativeGateway,
    catalog: InboxProjects,
    listing: ProjectListing,
    rows: List<MessageFeedRow>,
    onOpen: (MessageFeedRow) -> Unit,
    onUnauthorized: () -> Unit,
    botLabel: String = listing.project.profile,
    botLabels: Map<String, String> = emptyMap(),
) {
    val project = listing.project
    var search by rememberSaveable(project.id, project.profile) { mutableStateOf("") }
    val (available, empty) = projectFeed(gateway, catalog, listing, rows, onUnauthorized)
    val matches =
        available.filter { row ->
            row.item.title.contains(search.trim(), true) || row.summary.preview.contains(search.trim(), true)
        }
    RefreshableContent(catalog.loading || empty == null, catalog::refresh, Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Text(botLabel, color = MaterialTheme.colorScheme.primary)
                if (project.description.isNotBlank()) Text(project.description)
                project.record?.let { record ->
                    val permitted = catalog.visible.filter { catalog.grants[it] != null }.toSet()
                    Text("共享成员 · ${record.sharingSummary(permitted, botLabels)}", style = MaterialTheme.typography.bodySmall)
                }
                val primary = project.record?.primary
                if (primary != null) {
                    val count = project.directories.size
                    val folder = if (count > 1) "$count 个目录 · 主目录 ${primary.path}" else primary.path
                    Text(folder, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                } else if (project.directories.isNotEmpty()) {
                    Text(project.directories.distinct().joinToString(" · "))
                }
                CatalogSearchBar(
                    query = search,
                    onQueryChange = { search = it },
                    placeholder = "搜索项目会话",
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            items(matches, key = { it.key }) { row -> ProfileSettingsRow(row.item.title, row.summary.preview) { onOpen(row) } }
            if (matches.isEmpty()) {
                item {
                    when {
                        empty == null -> HermesShimmerList(count = 3, lines = 2)
                        available.isEmpty() ->
                            HermesEmptyState(
                                icon = HermesIcon.Inbox,
                                title = empty,
                                description = "下拉刷新或新建项目会话",
                            )
                        else ->
                            HermesEmptyState(
                                icon = HermesIcon.Search,
                                title = "没有匹配的会话",
                                description = "试试更换搜索关键词",
                            )
                    }
                }
            }
        }
    }
}
