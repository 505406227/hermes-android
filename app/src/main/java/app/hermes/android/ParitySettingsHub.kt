package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesWallpaperArea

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
    val description: String,
    val icon: HermesIcon,
) {
    Models("模型", "模型服务、思考深度、本机模型", HermesIcon.Spark),
    Memory("记忆", "长期记忆、用户画像、知识星图", HermesIcon.Brain),
    Extensions("能力扩展", "技能、插件、工具与连接器", HermesIcon.Tool),
    Phone("这台手机", "授权、自动化与共享", HermesIcon.Phone),
    Channels("消息渠道", "接收消息和投递回复", HermesIcon.Send),
    Accounts("实例与账号", "服务器、连接、Nous 套餐", HermesIcon.Server),
    Usage("用量", "使用记录与费用", HermesIcon.Chart),
    Preferences("偏好", "外观、语言、语音与对话", HermesIcon.Palette),
    Diagnostics("系统与诊断", "运行状态、日志、密钥与配置", HermesIcon.Shield),
}

internal data class ModulePlacement(
    val title: String,
    val icon: HermesIcon,
    val group: ManagementGroup? = null,
)

/** One placement for each real screen. A screen can also be opened from the object it acts on. */
internal fun ParityRoute.placement(): ModulePlacement =
    when (this) {
        ParityRoute.Providers -> ModulePlacement("模型服务与凭据", HermesIcon.Cloud, ManagementGroup.Models)
        ParityRoute.ModelAdvanced -> ModulePlacement("推理与模型分工", HermesIcon.Mode, ManagementGroup.Models)
        ParityRoute.LocalModels -> ModulePlacement("本机模型", HermesIcon.Phone, ManagementGroup.Models)
        ParityRoute.MemoryEditor -> ModulePlacement("记忆与用户画像", HermesIcon.Edit, ManagementGroup.Memory)
        ParityRoute.StarMap -> ModulePlacement("知识星图", HermesIcon.Spark, ManagementGroup.Memory)
        ParityRoute.Plugins -> ModulePlacement("插件、工具与 MCP", HermesIcon.Tool, ManagementGroup.Extensions)
        ParityRoute.SkillCurator -> ModulePlacement("管理技能", HermesIcon.Skills, ManagementGroup.Extensions)
        ParityRoute.HostedConnectors -> ModulePlacement("托管连接器", HermesIcon.Mcp, ManagementGroup.Extensions)
        ParityRoute.MobileGrants -> ModulePlacement("手机授权", HermesIcon.Shield, ManagementGroup.Phone)
        ParityRoute.MessagingChannels -> ModulePlacement("管理消息渠道", HermesIcon.Send, ManagementGroup.Channels)
        ParityRoute.TelegramQuickSetup -> ModulePlacement("连接 Telegram", HermesIcon.Chat, ManagementGroup.Channels)
        is ParityRoute.BotDistribution -> ModulePlacement("导入与导出 Bot", HermesIcon.Account, ManagementGroup.Accounts)
        ParityRoute.AccountPlan -> ModulePlacement("Nous 账号与套餐", HermesIcon.Account, ManagementGroup.Accounts)
        ParityRoute.GatewayConnections -> ModulePlacement("网关与云端实例", HermesIcon.Cloud, ManagementGroup.Accounts)
        ParityRoute.Analytics -> ModulePlacement("用量与费用", HermesIcon.Chart, ManagementGroup.Usage)
        ParityRoute.ThemeGallery -> ModulePlacement("外观与主题", HermesIcon.Palette, ManagementGroup.Preferences)
        ParityRoute.LanguageSettings -> ModulePlacement("语言与阅读方向", HermesIcon.Translate, ManagementGroup.Preferences)
        ParityRoute.AutoArchive -> ModulePlacement("自动归档", HermesIcon.Archive, ManagementGroup.Preferences)
        ParityRoute.SystemDiagnostics -> ModulePlacement("系统诊断", HermesIcon.Review, ManagementGroup.Diagnostics)
        ParityRoute.LogsViewer -> ModulePlacement("运行日志", HermesIcon.File, ManagementGroup.Diagnostics)
        is ParityRoute.VaultAndConfig -> ModulePlacement("密钥与配置", HermesIcon.Lock, ManagementGroup.Diagnostics)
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
) {
    var selected by rememberSaveable { mutableStateOf<ManagementGroup?>(null) }
    val standard = mode != UsageMode.Minimal
    val modules = remember { PARITY_ROUTE_CATALOG.groupBy { it.route.placement().group } }
    val account: @Composable () -> Unit = {
        SettingsHomeRow(title = server, icon = HermesIcon.Server.drawableRes, status = status) { onOpenLocal("servers") }
        rememberAppUpdates()?.let { AppUpdateEntry(it, home = true) }
        if (standard) {
            DirectoryTitle("伙伴")
            SettingsSegmentedGroup {
                val count = if (showCapabilities) 3 else 2
                SettingsHomeRow("Bot 管理", HermesIcon.Bot.drawableRes, 0, count) { onOpenLocal("bots") }
                SettingsHomeRow("Bot 资料", HermesIcon.Account.drawableRes, 1, count, value = profile) { onOpenLocal("bot") }
                if (showCapabilities) {
                    SettingsHomeRow("Bot 能力", HermesIcon.Tool.drawableRes, 2, count) { onOpenLocal("capabilities") }
                }
            }
        }
        if (changeMode) DirectoryRow("使用模式", HermesIcon.Mode, mode.label, "manage-mode") { onOpenLocal("mode") }
    }
    val categories: @Composable () -> Unit = {
        if (standard) {
            for (group in ManagementGroup.entries) {
                val native =
                    when (group) {
                        ManagementGroup.Preferences, ManagementGroup.Phone, ManagementGroup.Accounts -> true
                        ManagementGroup.Usage -> showUsage
                        else -> false
                    }
                val groupModules = modules[group].orEmpty()
                if (!native && (onOpenModule == null || groupModules.isEmpty())) continue
                val expanded = selected == group
                DirectoryRow(group.label, group.icon, group.description, "manage-${group.name}", expanded = expanded) {
                    selected = group.takeUnless { expanded }
                }
                if (expanded) {
                    Column(
                        Modifier.fillMaxWidth().padding(start = 14.dp, bottom = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        when (group) {
                            ManagementGroup.Accounts -> DirectoryRow("服务器与账号", HermesIcon.Server) { onOpenLocal("servers") }
                            ManagementGroup.Phone -> DirectoryRow("自动化与共享", HermesIcon.Pointer) { onOpenLocal("assist") }
                            ManagementGroup.Usage ->
                                if (showUsage) DirectoryRow("当前 Bot 用量", HermesIcon.Bot, profile) { onOpenLocal("usage") }
                            ManagementGroup.Preferences -> {
                                if (onOpenModule == null) {
                                    DirectoryRow("外观与主题", HermesIcon.Palette) { onOpenLocal("appearance") }
                                }
                                DirectoryRow("消息与会话", HermesIcon.Chat) { onOpenLocal("conversations") }
                                DirectoryRow("语音偏好", HermesIcon.Speaker) { onOpenLocal("voice") }
                                DirectoryRow("系统提示词", HermesIcon.Prompt) { onOpenLocal("phone") }
                                if (onOpenArchive != null) DirectoryRow("已归档", HermesIcon.Archive, onClick = onOpenArchive)
                            }
                            else -> Unit
                        }
                        if (onOpenModule != null) {
                            for (entry in groupModules) {
                                val placement = entry.route.placement()
                                DirectoryRow(placement.title, placement.icon) { onOpenModule(entry.route) }
                            }
                        }
                    }
                }
            }
        }
        DirectoryTitle("应用")
        if (standard && showStorage) DirectoryRow("数据与存储", HermesIcon.Storage) { onOpenLocal("storage") }
        if (onOpenModule != null) DirectoryRow("使用指南", HermesIcon.Help) { onOpenModule(ParityRoute.OnboardingReplay) }
        DirectoryRow("关于 Hermes", HermesIcon.Info) { onOpenLocal("about") }
    }
    BackHandler(enabled = LocalPaneBackEnabled.current) {
        if (selected != null) selected = null else onBack()
    }
    val title: @Composable () -> Unit = {
        if (onSearch != null) {
            WorkspaceHeader("管理", null, { if (selected != null) selected = null else onBack() }, onSearch)
        } else {
            HermesPageTopBar("管理", onBack)
        }
    }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .readingWallpaper(HermesWallpaperArea.Settings),
    ) {
        val wide = canSplitDirectory(maxWidth.value, LocalDensity.current.fontScale)
        val inlineTitle = maxHeight < 340.dp
        Column(Modifier.fillMaxSize()) {
            if (!inlineTitle) title()
            Row(Modifier.fillMaxSize()) {
                if (wide) {
                    Column(
                        Modifier.weight(0.85f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (inlineTitle) title()
                        account()
                    }
                }
                Column(
                    Modifier
                        .weight(1f)
                        .testTag("management-list")
                        .verticalScroll(scroll)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!wide) {
                        if (inlineTitle) title()
                        account()
                    }
                    categories()
                }
            }
        }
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
                Text("没有找到相关功能。")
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
    Text("在对话中使用。发送前先点入输入框；按 Esc 可以退出浮层。", style = MaterialTheme.typography.bodyMedium)
    for (binding in ExternalKeyboardShortcutRegistry.bindings) {
        Text("${binding.chord.displayLabel()}    ${binding.label}", style = MaterialTheme.typography.bodyMedium)
    }
}
