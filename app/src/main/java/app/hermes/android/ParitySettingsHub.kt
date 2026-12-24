package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesWallpaperArea
import app.hermes.android.designsystem.hermesChevron

internal fun filterParityRouteCatalog(
    query: String,
    group: ParityRouteGroup? = null,
): List<ParityRouteCatalogEntry> {
    val clean = query.trim().lowercase()
    return PARITY_ROUTE_CATALOG.filter { entry ->
        (group == null || entry.group == group) &&
            (
                clean.isEmpty() ||
                    entry.title.lowercase().contains(clean) ||
                    entry.route
                        .placement()
                        .title
                        .lowercase()
                        .contains(clean) ||
                    entry.subtitle.lowercase().contains(clean) ||
                    entry.group.title
                        .lowercase()
                        .contains(clean) ||
                    entry.keywords.any { it.lowercase().contains(clean) }
            )
    }
}

internal enum class ManagementGroup(
    val label: String,
    val icon: HermesIcon,
    val primarySection: Boolean,
) {
    ModelsAndBots("模型与 Bot", HermesIcon.Bot, primarySection = true),
    AppearanceAndReading("外观与阅读", HermesIcon.Palette, primarySection = true),
    PhoneCapabilities("手机能力与权限", HermesIcon.Shield, primarySection = true),
    ServersAndConnections("服务器与连接", HermesIcon.Server, primarySection = true),
    AutomationAndChannels("自动化与定时", HermesIcon.Clock, primarySection = false),
    MemoryAndSkills("记忆与技能", HermesIcon.Skills, primarySection = false),
    DiagnosticsAndAbout("诊断与关于", HermesIcon.Info, primarySection = false),
}

internal data class ModulePlacement(
    val title: String,
    val icon: HermesIcon,
    val group: ManagementGroup? = null,
)

/** One placement for each real screen. A screen can also be opened from the object it acts on. */
internal fun ParityRoute.placement(): ModulePlacement =
    when (this) {
        ParityRoute.Providers -> ModulePlacement("模型服务与凭据", HermesIcon.Cloud, ManagementGroup.ModelsAndBots)
        ParityRoute.ModelAdvanced -> ModulePlacement("推理与模型分工", HermesIcon.Mode, ManagementGroup.ModelsAndBots)
        ParityRoute.LocalModels -> ModulePlacement("本机模型", HermesIcon.Phone, ManagementGroup.ModelsAndBots)
        is ParityRoute.BotDistribution -> ModulePlacement("导入与导出 Bot", HermesIcon.Account, ManagementGroup.ModelsAndBots)
        ParityRoute.ThemeGallery -> ModulePlacement("外观与主题", HermesIcon.Palette, ManagementGroup.AppearanceAndReading)
        ParityRoute.LanguageSettings -> ModulePlacement("语言与阅读方向", HermesIcon.Translate, ManagementGroup.AppearanceAndReading)
        ParityRoute.AutoArchive -> ModulePlacement("自动归档", HermesIcon.Archive, ManagementGroup.AppearanceAndReading)
        ParityRoute.MobileGrants -> ModulePlacement("手机授权", HermesIcon.Shield, ManagementGroup.PhoneCapabilities)
        ParityRoute.GatewayConnections -> ModulePlacement("网关与云端实例", HermesIcon.Cloud, ManagementGroup.ServersAndConnections)
        ParityRoute.AccountPlan -> ModulePlacement("Nous 账号与套餐", HermesIcon.Account, ManagementGroup.ServersAndConnections)
        ParityRoute.MessagingChannels -> ModulePlacement("管理消息渠道", HermesIcon.Send, ManagementGroup.AutomationAndChannels)
        ParityRoute.TelegramQuickSetup -> ModulePlacement("连接 Telegram", HermesIcon.Chat, ManagementGroup.AutomationAndChannels)
        ParityRoute.Analytics -> ModulePlacement("用量与费用", HermesIcon.Chart, ManagementGroup.AutomationAndChannels)
        ParityRoute.MemoryEditor -> ModulePlacement("记忆与用户画像", HermesIcon.Edit, ManagementGroup.MemoryAndSkills)
        ParityRoute.StarMap -> ModulePlacement("知识星图", HermesIcon.Spark, ManagementGroup.MemoryAndSkills)
        ParityRoute.SkillCurator -> ModulePlacement("管理技能", HermesIcon.Skills, ManagementGroup.MemoryAndSkills)
        ParityRoute.Plugins -> ModulePlacement("插件、工具与 MCP", HermesIcon.Tool, ManagementGroup.MemoryAndSkills)
        ParityRoute.HostedConnectors -> ModulePlacement("托管连接器", HermesIcon.Mcp, ManagementGroup.MemoryAndSkills)
        ParityRoute.SystemDiagnostics -> ModulePlacement("系统诊断", HermesIcon.Review, ManagementGroup.DiagnosticsAndAbout)
        ParityRoute.LogsViewer -> ModulePlacement("运行日志", HermesIcon.File, ManagementGroup.DiagnosticsAndAbout)
        is ParityRoute.VaultAndConfig -> ModulePlacement("密钥与配置", HermesIcon.Lock, ManagementGroup.DiagnosticsAndAbout)
        ParityRoute.CommandCenter -> ModulePlacement("指挥中心", HermesIcon.PanelsVertical)
        ParityRoute.Kanban -> ModulePlacement("看板", HermesIcon.Columns)
        ParityRoute.RoutinesInbox -> ModulePlacement("投递记录", HermesIcon.Inbox)
        is ParityRoute.WorkspaceFiles -> ModulePlacement("工作区文件", HermesIcon.Folder)
        ParityRoute.LiveVoice -> ModulePlacement("实时语音", HermesIcon.Mic)
        ParityRoute.GitReview -> ModulePlacement("Git 审查与工作树", HermesIcon.Branch)
        ParityRoute.Terminal -> ModulePlacement("终端", HermesIcon.Terminal)
        ParityRoute.BotScreen -> ModulePlacement("Bot 桌面", HermesIcon.Fullscreen)
        ParityRoute.ForeignSessionImport -> ModulePlacement("导入外部会话", HermesIcon.Download)
        ParityRoute.TaskTemplates -> ModulePlacement("任务模板", HermesIcon.Prompt)
        ParityRoute.OnboardingReplay -> ModulePlacement("使用指南", HermesIcon.Help)
    }

@Composable
internal fun ManagementOverview(
    server: String,
    profile: String,
    mode: UsageMode,
    scroll: ScrollState,
    showCapabilities: Boolean,
    showUsage: Boolean,
    showStorage: Boolean,
    changeMode: Boolean,
    status: @Composable () -> Unit,
    onOpenLocal: (String) -> Unit,
    onBack: () -> Unit,
    onOpenArchive: (() -> Unit)?,
    onSearch: (() -> Unit)?,
    onOpenModule: ((ParityRoute) -> Unit)?,
    modelSummary: String = "",
    appearanceSummary: String = "",
    appVersion: String = BuildConfig.VERSION_NAME,
) {
    var selected by rememberSaveable { mutableStateOf<ManagementGroup?>(null) }
    var showUpdateSheet by rememberSaveable { mutableStateOf(false) }
    val standard = mode != UsageMode.Minimal
    val modules = remember { PARITY_ROUTE_CATALOG.groupBy { it.route.placement().group } }
    val currentAppearance = LocalHermesAppearance.current
    val resolvedAppearance =
        appearanceSummary.ifBlank { "${currentAppearance.displayName} · ${currentAppearance.themeMode.label}" }
    val resolvedModelBot =
        listOfNotNull(
            profile.takeIf(String::isNotBlank),
            modelSummary.takeIf(String::isNotBlank),
        ).joinToString(" · ")
    val updates = rememberAppUpdates()
    val updateState = updates?.state?.collectAsState()?.value

    fun groupSubtitle(group: ManagementGroup): String =
        when (group) {
            ManagementGroup.ModelsAndBots -> resolvedModelBot
            ManagementGroup.AppearanceAndReading -> resolvedAppearance
            ManagementGroup.PhoneCapabilities -> ""
            ManagementGroup.ServersAndConnections -> server
            ManagementGroup.AutomationAndChannels -> ""
            ManagementGroup.MemoryAndSkills -> ""
            ManagementGroup.DiagnosticsAndAbout -> "v$appVersion"
        }

    @Composable
    fun GroupChildren(group: ManagementGroup) {
        when (group) {
            ManagementGroup.ModelsAndBots -> {
                SettingsSubItem("Bot 资料", HermesIcon.Account, trailing = profile) { onOpenLocal("bot") }
                SettingsSubItem("Bot 管理", HermesIcon.Bot) { onOpenLocal("bots") }
                if (showCapabilities) {
                    SettingsSubItem("Bot 能力", HermesIcon.Tool) { onOpenLocal("capabilities") }
                }
            }
            ManagementGroup.AppearanceAndReading -> {
                if (onOpenModule == null) {
                    SettingsSubItem("外观与主题", HermesIcon.Palette) { onOpenLocal("appearance") }
                }
                SettingsSubItem("消息与会话", HermesIcon.Chat) { onOpenLocal("conversations") }
                SettingsSubItem("语音偏好", HermesIcon.Speaker) { onOpenLocal("voice") }
                SettingsSubItem("系统提示词", HermesIcon.Prompt) { onOpenLocal("phone") }
                if (onOpenArchive != null) {
                    SettingsSubItem("已归档", HermesIcon.Archive, onClick = onOpenArchive)
                }
                if (changeMode) {
                    SettingsSubItem("使用模式", HermesIcon.Mode, trailing = mode.label, tag = "manage-mode") {
                        onOpenLocal("mode")
                    }
                }
            }
            ManagementGroup.PhoneCapabilities -> {
                SettingsSubItem("自动化与共享", HermesIcon.Pointer) { onOpenLocal("assist") }
            }
            ManagementGroup.ServersAndConnections -> {
                SettingsSubItem("服务器与账号", HermesIcon.Server) { onOpenLocal("servers") }
            }
            ManagementGroup.AutomationAndChannels -> {
                if (showUsage) {
                    SettingsSubItem("当前 Bot 用量", HermesIcon.Chart, trailing = profile) { onOpenLocal("usage") }
                }
            }
            ManagementGroup.MemoryAndSkills -> Unit
            ManagementGroup.DiagnosticsAndAbout -> {
                if (standard && showStorage) {
                    SettingsSubItem("数据与存储", HermesIcon.Storage) { onOpenLocal("storage") }
                }
                if (onOpenModule != null) {
                    SettingsSubItem("使用指南", HermesIcon.Help) { onOpenModule(ParityRoute.OnboardingReplay) }
                }
                SettingsSubItem("关于 Hermes", HermesIcon.Info) { onOpenLocal("about") }
            }
        }
        if (onOpenModule != null) {
            for (entry in modules[group].orEmpty()) {
                val placement = entry.route.placement()
                SettingsSubItem(placement.title, placement.icon) { onOpenModule(entry.route) }
            }
        }
    }

    val primarySectionContent: @Composable () -> Unit = {
        if (standard) {
            val primaryGroups =
                ManagementGroup.entries.filter { group ->
                    group.primarySection &&
                        (onOpenModule != null || modules[group].orEmpty().isEmpty() || group != ManagementGroup.MemoryAndSkills)
                }
            SettingsSectionHeader("常用设置")
            SettingsSegmentedGroup {
                primaryGroups.forEachIndexed { index, group ->
                    val expanded = selected == group
                    SettingsExpandableGroupCard(
                        title = group.label,
                        icon = group.icon,
                        subtitle = groupSubtitle(group),
                        index = index,
                        count = primaryGroups.size,
                        expanded = expanded,
                        tag = "manage-${group.name}",
                        trailingStatus = if (group == ManagementGroup.ServersAndConnections) status else null,
                        onToggle = { selected = group.takeUnless { expanded } },
                    ) {
                        GroupChildren(group)
                    }
                }
            }
        } else {
            val minimalRows = 2 + (if (changeMode) 1 else 0) + (if (updates != null) 1 else 0)
            var rowIndex = 0
            SettingsSectionHeader("常用设置")
            SettingsSegmentedGroup {
                SettingsHomeRow(
                    title = server,
                    icon = HermesIcon.Server.drawableRes,
                    index = rowIndex++,
                    count = minimalRows,
                    status = status,
                ) { onOpenLocal("servers") }
                if (changeMode) {
                    SettingsHomeRow(
                        title = "使用模式",
                        icon = HermesIcon.Mode.drawableRes,
                        index = rowIndex++,
                        count = minimalRows,
                        value = mode.label,
                    ) { onOpenLocal("mode") }
                }
                if (updates != null) {
                    SettingsUpdateOverviewRow(
                        state = updateState,
                        appVersion = appVersion,
                        index = rowIndex++,
                        count = minimalRows,
                    ) { showUpdateSheet = true }
                }
                SettingsHomeRow(
                    title = "关于 Hermes",
                    icon = HermesIcon.Info.drawableRes,
                    index = rowIndex,
                    count = minimalRows,
                    value = "v$appVersion",
                ) { onOpenLocal("about") }
            }
        }
    }

    val advancedSectionContent: @Composable () -> Unit = {
        if (standard) {
            val secondaryGroups =
                ManagementGroup.entries.filter { group ->
                    if (group.primarySection) return@filter false
                    val hasNative =
                        group == ManagementGroup.DiagnosticsAndAbout ||
                            (group == ManagementGroup.AutomationAndChannels && showUsage)
                    hasNative || (onOpenModule != null && modules[group].orEmpty().isNotEmpty())
                }
            val totalRows = secondaryGroups.size + 1
            val updateRowIndex =
                secondaryGroups.indexOf(ManagementGroup.DiagnosticsAndAbout).let { idx ->
                    if (idx >= 0) idx else secondaryGroups.size
                }
            SettingsSectionHeader("高级与系统")
            SettingsSegmentedGroup {
                var slot = 0
                secondaryGroups.forEach { group ->
                    if (slot == updateRowIndex) {
                        SettingsUpdateOverviewRow(
                            state = updateState,
                            appVersion = appVersion,
                            index = slot++,
                            count = totalRows,
                        ) {
                            if (updates != null) showUpdateSheet = true else onOpenLocal("about")
                        }
                    }
                    val expanded = selected == group
                    SettingsExpandableGroupCard(
                        title = group.label,
                        icon = group.icon,
                        subtitle = groupSubtitle(group),
                        index = slot++,
                        count = totalRows,
                        expanded = expanded,
                        tag = "manage-${group.name}",
                        onToggle = { selected = group.takeUnless { expanded } },
                    ) {
                        GroupChildren(group)
                    }
                }
                if (slot == updateRowIndex) {
                    SettingsUpdateOverviewRow(
                        state = updateState,
                        appVersion = appVersion,
                        index = slot,
                        count = totalRows,
                    ) {
                        if (updates != null) showUpdateSheet = true else onOpenLocal("about")
                    }
                }
            }
        }
    }

    BackHandler(enabled = LocalPaneBackEnabled.current) {
        if (selected != null) selected = null else onBack()
    }
    val title: @Composable () -> Unit = {
        if (onSearch != null) {
            WorkspaceHeader("设置", null, { if (selected != null) selected = null else onBack() }, onSearch)
        } else {
            HermesPageTopBar("设置", onBack)
        }
    }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .readingWallpaper(HermesWallpaperArea.Settings),
    ) {
        val wide = canSplitDirectory(maxWidth.value, LocalDensity.current.fontScale) && standard
        val inlineTitle = maxHeight < 340.dp
        Column(Modifier.fillMaxSize()) {
            if (!inlineTitle) title()
            Row(Modifier.fillMaxSize()) {
                if (wide) {
                    Column(
                        Modifier
                            .weight(1f)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (inlineTitle) title()
                        primarySectionContent()
                    }
                    Column(
                        Modifier
                            .weight(1f)
                            .testTag("management-list")
                            .verticalScroll(scroll)
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        advancedSectionContent()
                    }
                } else {
                    Column(
                        Modifier
                            .weight(1f)
                            .testTag("management-list")
                            .verticalScroll(scroll)
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (inlineTitle) title()
                        primarySectionContent()
                        advancedSectionContent()
                    }
                }
            }
        }
    }
    if (showUpdateSheet && updates != null) {
        AppUpdateSheet(updates) { showUpdateSheet = false }
    }
}

@Composable
private fun SettingsUpdateOverviewRow(
    state: AppUpdateState?,
    appVersion: String,
    index: Int,
    count: Int,
    onClick: () -> Unit,
) {
    val target = state?.release
    val badge =
        when {
            state?.stage == UpdateStage.Ready -> "待安装"
            state?.stage == UpdateStage.Downloading -> if (state.progress >= 100) "校验中" else "${state.progress}%"
            target != null -> "v${target.version}"
            else -> null
        }
    ProfileSettingsRow(
        title = "应用更新",
        value = "v$appVersion",
        iconRes = HermesIcon.Download.drawableRes,
        index = index,
        count = count,
        trailing =
            if (badge != null) {
                { HermesTonalBadge(text = badge, tone = HermesBadgeTone.Primary) }
            } else {
                null
            },
        modifier = Modifier.testTag("manage-updates"),
        onClick = onClick,
    )
}

@Composable
private fun SettingsExpandableGroupCard(
    title: String,
    icon: HermesIcon,
    subtitle: String,
    index: Int,
    count: Int,
    expanded: Boolean,
    tag: String,
    trailingStatus: (@Composable () -> Unit)? = null,
    onToggle: () -> Unit,
    children: @Composable ColumnScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val enter = if (reducedMotion) EnterTransition.None else fadeIn(tween(150)) + expandVertically(tween(170))
    val exit = if (reducedMotion) ExitTransition.None else fadeOut(tween(120)) + shrinkVertically(tween(150))
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = index, count = count),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 58.dp)
                    .testTag(tag)
                    .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                    .clickable(role = Role.Button, onClick = onToggle)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                HermesIconGlyph(icon, contentDescription = null, size = 21.dp, tint = scheme.primary)
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            trailingStatus?.invoke()
            HermesIconGlyph(
                icon = HermesIcon.ChevronRight,
                contentDescription = null,
                size = 16.dp,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.hermesChevron(open = expanded, closedDegrees = 0f, openDegrees = 90f),
            )
        }
        AnimatedVisibility(visible = expanded, enter = enter, exit = exit) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                HorizontalDivider(
                    color = scheme.outlineVariant.copy(alpha = 0.4f),
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                )
                children()
            }
        }
    }
}

@Composable
private fun SettingsSubItem(
    title: String,
    icon: HermesIcon,
    trailing: String = "",
    tag: String? = null,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = HandTarget)
                .clip(shape)
                .background(scheme.surfaceContainer, shape)
                .then(if (tag != null) Modifier.testTag(tag) else Modifier)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HermesIconGlyph(icon, contentDescription = null, size = 18.dp, tint = scheme.onSurfaceVariant)
        Text(
            text = title,
            color = scheme.onSurface,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (trailing.isNotBlank()) {
            Text(
                text = trailing,
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        HermesIconGlyph(HermesIcon.ChevronRight, contentDescription = null, size = 14.dp, tint = scheme.onSurfaceVariant)
    }
}

@Composable
internal fun WorkspaceIndex(
    keyboardHelp: Boolean,
    onOpenRoute: (ParityRoute) -> Unit,
    onOpenCommandPalette: () -> Unit,
    onBack: () -> Unit,
    onNavigate: (HomeTab) -> Unit,
) {
    var search by remember { mutableStateOf("") }
    var showKeys by remember { mutableStateOf(false) }
    ProfileSettingsLayout(
        title = if (keyboardHelp) "键盘快捷键" else "目录",
        onBack = onBack,
        action = {
            HermesIconButton(AppIconName.Search, "搜索对话和功能", onOpenCommandPalette)
        },
    ) {
        if (keyboardHelp) {
            KeyboardHelp()
            return@ProfileSettingsLayout
        }
        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            singleLine = true,
            label = { Text("查找功能") },
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().testTag("directory-search"),
        )
        if (search.isBlank()) {
            for (tab in HomeTab.entries) {
                DirectoryRow(tab.label, tab.icon, tag = "index-${tab.name}") { onNavigate(tab) }
            }
            DirectoryRow("键盘快捷键", HermesIcon.Keyboard, expanded = showKeys) { showKeys = !showKeys }
            if (showKeys) KeyboardHelp()
        } else {
            val matches = filterParityRouteCatalog(search)
            if (matches.isEmpty()) {
                Text("没有找到相关功能。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { search = "" }, modifier = Modifier.heightIn(min = 48.dp)) { Text("清除搜索") }
            } else {
                for (match in matches) {
                    val display = match.route.placement()
                    DirectoryRow(display.title, display.icon, display.group?.label) { onOpenRoute(match.route) }
                }
            }
        }
    }
}

@Composable
private fun KeyboardHelp() {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = 0, count = 1)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (binding in ExternalKeyboardShortcutRegistry.bindings) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(binding.label, style = MaterialTheme.typography.bodyMedium)
                HermesTonalBadge(text = binding.chord.displayLabel(), tone = HermesBadgeTone.Neutral, tabular = false)
            }
        }
    }
}
