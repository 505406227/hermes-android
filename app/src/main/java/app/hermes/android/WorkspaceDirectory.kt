package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesEmptyState
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesIconTouchButton
import app.hermes.android.designsystem.HermesTopBar
import app.hermes.android.designsystem.HermesWallpaperArea
import app.hermes.android.designsystem.ensureMinimumContrast

@Composable
internal fun WorkspaceHeader(
    title: String,
    instance: String?,
    onBack: () -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    HermesTopBar(
        title = title,
        modifier = modifier,
        subtitle = instance,
        navigation = { HermesIconTouchButton(HermesIcon.Back, "返回", onBack) },
        trailingExtra = { HermesIconTouchButton(HermesIcon.Search, "搜索对话和功能", onSearch) },
    )
}

@Composable
internal fun DirectoryTitle(title: String, count: Int? = null) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 15.dp, bottom = 6.dp, start = 4.dp, end = 4.dp)
            .semantics(mergeDescendants = true) { heading() },
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, color = scheme.onSurface, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        if (count != null && count > 0) {
            Text(count.toString(), color = scheme.primary, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** Let secondary text reflow below its title. Trailing values must not squeeze the action off a narrow screen. */
@Composable
internal fun DirectoryRow(
    title: String,
    icon: HermesIcon,
    description: String? = null,
    tag: String? = null,
    emphasized: Boolean = false,
    problem: Boolean = false,
    expanded: Boolean? = null,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val background =
        when {
            problem -> colors.errorContainer
            emphasized -> colors.primaryContainer
            else -> colors.surfaceContainerLow
        }
    val ink =
        when {
            problem -> colors.onErrorContainer
            emphasized -> colors.onPrimaryContainer
            else -> colors.onSurface
        }
    val accent = ensureMinimumContrast(if (problem) colors.error else colors.primary, background)
    val line = ensureMinimumContrast(if (problem || emphasized) ink else colors.onSurfaceVariant, background)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(background)
            .then(if (tag == null) Modifier else Modifier.testTag(tag))
            .semantics {
                if (expanded != null) stateDescription = if (expanded) "已展开" else "已收起"
            }.clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        HermesIconGlyph(icon, null, size = 21.dp, tint = accent)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                title,
                color = ink,
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (!description.isNullOrBlank()) {
                Text(
                    description,
                    color = line,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        HermesIconGlyph(if (expanded == true) HermesIcon.ChevronDown else HermesIcon.ChevronRight, null, size = 16.dp, tint = line)
    }
}

internal fun activityReadProblem(
    denied: Boolean,
    verified: Boolean,
    configured: Boolean,
    profileError: Boolean,
    directory: SessionDirectory,
    issue: ServiceIssue?,
): String? =
    when {
        denied -> "当前账号无权查看伙伴。"
        profileError || !verified && issue != null -> guidanceReadProblem(issue) ?: "暂时无法读取伙伴列表。"
        !verified -> "正在核对可用的伙伴…"
        !configured -> "当前实例还没有可用的伙伴。"
        directory.error != null -> if (directory.hasResult) "刷新失败。仍可查看上次载入的动态。" else "暂时无法读取动态。"
        directory.failedProfiles.isNotEmpty() -> "部分伙伴的动态未更新。"
        !directory.hasResult -> "正在读取动态…"
        else -> null
    }

/** The left list on wide screens reuses exactly the same navigation actions as the inline directory on phones. */
@Composable
internal fun WorkspaceDirectory(
    tab: HomeTab,
    instance: String,
    services: ServiceAvailability,
    profiles: BotProfileStore,
    directory: SessionDirectory,
    inbox: List<InboxItem>,
    running: List<MessageFeedRow>,
    results: List<TaskResult>,
    deliveries: Int,
    artifacts: List<SafeLibraryArtifact>,
    bots: List<SidebarBotFilterOption>,
    onSearch: () -> Unit,
    onOpenModule: (ParityRoute) -> Unit,
    onOpenResult: (TaskResult) -> Unit,
    onOpenPrompt: (InboxTarget) -> Unit,
    onOpenRun: (MessageFeedRow) -> Unit,
    onOpenSchedule: (String) -> Unit,
    onOpenLibrary: (SafeLibraryArtifact?) -> Unit,
    onOpenProjects: () -> Unit,
    checkingProfiles: Boolean,
    onRetryDirectory: () -> Unit,
    onBack: () -> Unit,
) {
    val activity = tab == HomeTab.Activity
    val collection = remember(artifacts) { artifacts.sortedWith(compareByDescending<SafeLibraryArtifact> { it.kept }.thenByDescending { it.timestampMs }) }
    val roster = services.rest("/api/profiles")
    val active = services.rest("/api/profiles/active")
    val rosterState = rememberServiceState(services, roster)
    val activeState = rememberServiceState(services, active)
    val issue = rosterState.issue ?: activeState.issue
    val unavailable =
        activityReadProblem(
            profiles.directoryDenied,
            profiles.directoryVerified,
            bots.isNotEmpty(),
            profiles.directoryError.isNotBlank(),
            directory,
            issue,
        )
    val retry =
        !checkingProfiles &&
            !profiles.directoryDenied &&
            !directory.manualRefreshing &&
            !directory.loading &&
            (directory.error != null || directory.failedProfiles.isNotEmpty() || profiles.directoryError.isNotBlank()) &&
            services.shouldCheck(roster, manual = true) &&
            services.shouldCheck(active, manual = true)
    val resultsWithIssues = results.filter { it.failed || it.storageIssue != null }
    val completed = results.filterNot { it.failed || it.storageIssue != null }
    var selected by remember(tab) { mutableStateOf<InboxTarget?>(null) }
    var selectedRun by remember(tab) { mutableStateOf<String?>(null) }
    var pickingBot by remember(bots.map { it.profile }) { mutableStateOf(false) }
    var browser by remember { mutableStateOf(false) }
    val index = rememberLazyListState()
    val tools = rememberLazyListState()
    val actions: LazyListScope.() -> Unit = {
        if (activity) {
            item { DirectoryTitle("计划与投递") }
            item {
                DirectoryRow(
                    "定时任务",
                    HermesIcon.Calendar,
                    if (bots.isEmpty()) "先选择可用的伙伴" else null,
                    "activity-schedule",
                    expanded = if (bots.size == 1) null else pickingBot,
                ) {
                    val only = bots.singleOrNull()
                    if (only == null) pickingBot = !pickingBot else onOpenSchedule(only.profile)
                }
            }
            if (pickingBot) {
                if (bots.isEmpty()) {
                    item { DirectoryRow("管理连接", HermesIcon.Server) { onOpenModule(ParityRoute.GatewayConnections) } }
                } else {
                    items(bots) { bot -> DirectoryRow(bot.label, HermesIcon.Bot, bot.profile.takeIf { it != bot.label }) { onOpenSchedule(bot.profile) } }
                }
            }
            item {
                DirectoryRow(
                    "投递记录",
                    HermesIcon.Inbox,
                    if (deliveries > 0) "${deliveries} 条未读" else "定时运行的回复",
                    "activity-routines",
                ) { onOpenModule(ParityRoute.RoutinesInbox) }
            }
            item { DirectoryRow("任务模板", HermesIcon.Prompt) { onOpenModule(ParityRoute.TaskTemplates) } }
            item { DirectoryTitle("项目与协作") }
            item { DirectoryRow("项目", HermesIcon.Workgroup, onClick = onOpenProjects) }
            item { DirectoryRow("看板", HermesIcon.Columns) { onOpenModule(ParityRoute.Kanban) } }
            item { DirectoryRow("指挥中心", HermesIcon.PanelsVertical) { onOpenModule(ParityRoute.CommandCenter) } }
        } else {
            item { DirectoryTitle("文件与网页") }
            item { DirectoryRow("工作区文件", HermesIcon.Folder, tag = "resources-files") { onOpenModule(ParityRoute.WorkspaceFiles()) } }
            item { DirectoryRow("浏览网页", HermesIcon.Browser, tag = "resources-browser") { browser = true } }
            item { DirectoryRow("导入外部会话", HermesIcon.Download) { onOpenModule(ParityRoute.ForeignSessionImport) } }
            item { DirectoryTitle("开发") }
            item { DirectoryRow("Git 审查与工作树", HermesIcon.Branch) { onOpenModule(ParityRoute.GitReview) } }
            item { DirectoryRow("终端", HermesIcon.Terminal) { onOpenModule(ParityRoute.Terminal) } }
            item { DirectoryRow("Bot 桌面", HermesIcon.Fullscreen) { onOpenModule(ParityRoute.BotScreen) } }
        }
    }
    val body: LazyListScope.() -> Unit = {
        if (activity) {
            if (unavailable != null) {
                item {
                    DirectoryNotice(
                        unavailable,
                        retry = onRetryDirectory.takeIf { retry },
                    )
                }
            }
            if (inbox.isNotEmpty()) {
                item { DirectoryTitle("等我处理", inbox.size) }
                items(inbox) { pending ->
                    val open = pending.target == selected
                    DirectoryRow(
                        pending.label,
                        HermesIcon.Shield,
                        pending.source,
                        tag = "activity-request",
                        emphasized = true,
                        expanded = open,
                    ) {
                        selected = pending.target.takeUnless { open }
                        selectedRun = null
                    }
                    if (open) {
                        ActivityPreview(
                            pending.detail,
                            if (pending.target is InboxTarget.Prompt) "查看并处理" else "在对话中处理",
                        ) { onOpenPrompt(pending.target) }
                    }
                }
            }
            if (running.isNotEmpty()) {
                item { DirectoryTitle("执行中", running.size) }
                items(running) { row ->
                    val open = row.key == selectedRun
                    DirectoryRow(row.title, HermesIcon.Bolt, row.profile, "activity-running", expanded = open) {
                        selectedRun = row.key.takeUnless { open }
                        selected = null
                    }
                    if (open) ActivityPreview(
                        row.summary.preview,
                        if (row.room == null) "查看进度" else "进入工作组",
                    ) { onOpenRun(row) }
                }
            }
            if (resultsWithIssues.isNotEmpty()) {
                item { DirectoryTitle("需要查看", resultsWithIssues.size) }
                items(resultsWithIssues) { item ->
                    DirectoryRow(item.displayLabel, HermesIcon.Info, item.body, "activity-issue", problem = true) { onOpenResult(item) }
                }
            }
            if (unavailable == null && inbox.isEmpty() && running.isEmpty() && resultsWithIssues.isEmpty()) {
                item {
                    HermesEmptyState(
                        icon = HermesIcon.Check,
                        title = "目前没有待处理或运行中的任务",
                        description = "",
                        modifier = Modifier.testTag("activity-idle"),
                    )
                }
            }
        } else {
            item {
                DirectoryRow(
                    "全部成果",
                    HermesIcon.Folder,
                    "文档、图片、图表和链接",
                    "resources-library",
                    emphasized = true,
                ) { onOpenLibrary(null) }
            }
            if (artifacts.isNotEmpty()) {
                val featured = collection.first()
                item { DirectoryTitle(if (featured.kept) "已收藏" else "最近的成果") }
                item { ArtifactCover(featured) { onOpenLibrary(featured) } }
            } else if (!profiles.directoryVerified || bots.isEmpty() || profiles.directoryDenied) {
                item {
                    DirectoryNotice(
                        unavailable ?: "正在核对可查看的成果…",
                        onRetryDirectory.takeIf { retry },
                    )
                }
            } else {
                item { DirectoryNotice("这台手机还没有保存对话成果。") }
            }
        }
    }
    val archive: LazyListScope.() -> Unit = {
        if (activity && completed.isNotEmpty()) {
            item { DirectoryTitle("已完成", completed.size) }
            items(completed) { result ->
                DirectoryRow(result.displayLabel, HermesIcon.Check, result.body, emphasized = result.unread) { onOpenResult(result) }
            }
        }
        if (!activity && artifacts.size > 1) {
            item { DirectoryTitle("更多成果") }
            items(
                collection
                    .drop(1)
                    .sortedByDescending { it.timestampMs },
            ) { record ->
                DirectoryRow(record.title, record.kind.icon(), record.sessionTitle) { onOpenLibrary(record) }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().readingWallpaper(HermesWallpaperArea.Workbench)) {
        val split = canSplitDirectory(maxWidth.value, LocalDensity.current.fontScale)
        val inlineTitle = maxHeight < 340.dp || LocalDensity.current.fontScale > 1.6f
        val title: @Composable () -> Unit = { WorkspaceHeader(tab.label, instance, onBack, onSearch) }
        Column(Modifier.fillMaxSize()) {
            if (!inlineTitle) title()
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LazyColumn(
                    state = index,
                    modifier = Modifier.weight(1f).testTag("directory-${tab.name}"),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (inlineTitle) item { title() }
                    body()
                    if (!split) actions()
                    archive()
                }
                if (split) {
                    LazyColumn(
                        state = tools,
                        modifier = Modifier.weight(0.82f).widthIn(max = 480.dp).testTag("directory-tools"),
                        contentPadding = PaddingValues(start = 8.dp, end = 18.dp, bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                        content = actions,
                    )
                }
            }
        }
    }
    if (browser) BrowserDialog { browser = false }
}

@Composable
private fun ActivityPreview(
    description: String,
    label: String,
    onOpen: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)) {
        if (description.isNotBlank()) {
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        }
        TextButton(onClick = onOpen, modifier = Modifier.heightIn(min = 48.dp)) { Text(label) }
    }
}

@Composable
internal fun DirectoryNotice(text: String, retry: (() -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp)) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (retry != null) {
            TextButton(onClick = retry, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("重新读取")
            }
        }
    }
}

private fun LibraryArtifactKind.icon(): HermesIcon =
    when (this) {
        LibraryArtifactKind.LINK -> HermesIcon.Browser
        LibraryArtifactKind.DIAGRAM -> HermesIcon.Branch
        LibraryArtifactKind.TABLE -> HermesIcon.Columns
        LibraryArtifactKind.ATTACHMENT -> HermesIcon.File
        LibraryArtifactKind.CALENDAR_OR_PROPOSAL -> HermesIcon.Calendar
        LibraryArtifactKind.TEXT -> HermesIcon.Comment
    }

@Composable
private fun ArtifactCover(artifact: SafeLibraryArtifact, onOpen: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("resource-latest"),
        color = scheme.surfaceContainer,
        shape = RoundedCornerShape(22.dp),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClick = onOpen)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(36.dp).background(scheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                    HermesIconGlyph(artifact.kind.icon(), null, tint = scheme.onPrimaryContainer)
                }
                Text(artifact.kind.label, style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
            }
            Text(
                artifact.title,
                style = MaterialTheme.typography.titleLarge,
                color = scheme.onSurface,
                fontWeight = FontWeight.SemiBold,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                listOf(artifact.profile, artifact.sessionTitle).filter { it.isNotBlank() }.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
