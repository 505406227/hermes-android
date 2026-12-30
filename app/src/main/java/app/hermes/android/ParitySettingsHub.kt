package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWallpaperArea

private val BOT_DISTRIBUTION_FALLBACK_ENTRY =
    ParityRouteCatalogEntry(
        route = ParityRoute.BotDistribution(importing = false),
        group = ParityRouteGroup.MODELS_AND_PROVIDERS,
        title = "备份与分享助手",
        subtitle = "导出或导入助手配置包",
        keywords = listOf("bot", "agent", "import", "export", "distribution", "导入", "导出", "助手", "备份助手", "分享助手", "迁移"),
    )

internal data class LocalSettingsSearchEntry(
    val localPage: String,
    val titleKey: AppStringKey,
    val subtitleKey: AppStringKey,
    val groupLabelKey: AppStringKey,
    val icon: HermesIcon,
    val keywords: List<String>,
    val locale: HermesLocale = HermesLocale.ZH_CN,
) {
    val title: String get() = AppStrings.resolve(locale, titleKey)
    val subtitle: String get() = AppStrings.resolve(locale, subtitleKey)
    val groupLabel: String get() = AppStrings.resolve(locale, groupLabelKey)
}

internal val SettingsSectionLink.titleKey: AppStringKey
    get() = if (this == SettingsSectionLink.General) AppStringKey.SETUP_GENERAL else AppStringKey.SETUP_ADVANCED

internal val SettingsSectionLink.summaryKey: AppStringKey
    get() = if (this == SettingsSectionLink.General) AppStringKey.SETUP_GENERAL_HINT else AppStringKey.SETUP_ADVANCED_HINT

private val sectionSearchTitles by lazy {
    SettingsSectionLink.entries.associateWith { section ->
        val labels = HermesLocale.explicitLocales.map { AppStrings.resolve(it, section.titleKey) }
        (listOf(section.title, section.english) + labels).distinctBy { CommandPaletteSearchEngine.normalizeText(it) }
    }
}

internal val SettingsSectionLink.searchTitles: List<String>
    get() = sectionSearchTitles.getValue(this)

internal val LOCAL_SETTINGS_SEARCH_ENTRIES: List<LocalSettingsSearchEntry> =
    listOf(
        LocalSettingsSearchEntry(
            localPage = "servers",
            titleKey = AppStringKey.SETUP_ACCOUNTS,
            subtitleKey = AppStringKey.SETUP_ACCOUNTS_HINT,
            groupLabelKey = AppStringKey.SETUP_SERVERS,
            icon = HermesIcon.Server,
            keywords = listOf("服务器", "本机", "切回手机", "添加服务器", "远程", "server", "切换"),
        ),
        LocalSettingsSearchEntry(
            localPage = "assist",
            titleKey = AppStringKey.SETUP_SCREEN,
            subtitleKey = AppStringKey.SETUP_SCREEN_HINT,
            groupLabelKey = AppStringKey.SETUP_PHONE,
            icon = HermesIcon.Folder,
            keywords = listOf("读屏", "指定文件夹", "文件夹", "填入回复", "共享", "自动化", "允许操控手机", "无障碍", "代点屏幕"),
        ),
        LocalSettingsSearchEntry(
            localPage = "conversations",
            titleKey = AppStringKey.SETUP_CHATS,
            subtitleKey = AppStringKey.SETUP_CHATS_HINT,
            groupLabelKey = AppStringKey.SETUP_GENERAL,
            icon = HermesIcon.Chat,
            keywords = listOf("日常偏好", "聊天与提醒", "插话", "通知", "批量删除", "清空气泡", "会话", "消息", "提醒"),
        ),
        LocalSettingsSearchEntry(
            localPage = "voice",
            titleKey = AppStringKey.SETUP_READ,
            subtitleKey = AppStringKey.SETUP_READ_HINT,
            groupLabelKey = AppStringKey.SETUP_VOICE,
            icon = HermesIcon.Speaker,
            keywords = listOf("朗读声音", "没声音", "换声音", "tts", "语速", "音色", "语音", "声音"),
        ),
        LocalSettingsSearchEntry(
            localPage = "phone",
            titleKey = AppStringKey.SETUP_PROMPT,
            subtitleKey = AppStringKey.SETUP_PROMPT_HINT,
            groupLabelKey = AppStringKey.SETUP_ASSISTANTS,
            icon = HermesIcon.Prompt,
            keywords = listOf("系统提示词", "阅读说明", "提示词", "prompt"),
        ),
        LocalSettingsSearchEntry(
            localPage = "preset",
            titleKey = AppStringKey.PRESET_LAYOUT,
            subtitleKey = AppStringKey.PRESET_SUMMARY,
            groupLabelKey = AppStringKey.SETUP_GENERAL,
            icon = HermesIcon.Mode,
            keywords = InterfaceSearchTerms.preset + InterfaceSearchTerms.presetKeywords,
        ),
        LocalSettingsSearchEntry(
            localPage = "mode",
            titleKey = AppStringKey.SETUP_MODE,
            subtitleKey = AppStringKey.SETUP_MODES,
            groupLabelKey = AppStringKey.SETUP_GENERAL,
            icon = HermesIcon.Mode,
            keywords = listOf("界面精简模式", "极简", "标准", "使用模式", "精简"),
        ),
        LocalSettingsSearchEntry(
            localPage = "bot",
            titleKey = AppStringKey.SETUP_CURRENT_BOT,
            subtitleKey = AppStringKey.SETUP_CURRENT_BOT_HINT,
            groupLabelKey = AppStringKey.SETUP_ASSISTANTS,
            icon = HermesIcon.Account,
            keywords =
                listOf(
                    "ai 助手",
                    "当前助手",
                    "助手设置",
                    "人设",
                    "名字",
                    "bot",
                    "approval",
                    "approvals",
                    "审批",
                    "默认审批",
                    "操作审批",
                    "自动审批",
                    "人工审批",
                    "智能审批",
                    "manual",
                    "smart",
                ),
        ),
        LocalSettingsSearchEntry(
            localPage = "bots",
            titleKey = AppStringKey.SETUP_BOTS,
            subtitleKey = AppStringKey.SETUP_BOTS_HINT,
            groupLabelKey = AppStringKey.SETUP_ASSISTANTS,
            icon = HermesIcon.Bot,
            keywords =
                listOf(
                    "新建助手",
                    "多个助手",
                    "切换助手",
                    "助手管理",
                    "bot",
                    "approval",
                    "approvals",
                    "审批",
                    "默认审批",
                    "操作审批",
                    "自动审批",
                    "人工审批",
                    "智能审批",
                    "manual",
                    "smart",
                ),
        ),
        LocalSettingsSearchEntry(
            localPage = "capabilities",
            titleKey = AppStringKey.SETUP_CAPABILITIES,
            subtitleKey = AppStringKey.SETUP_CAPABILITIES_HINT,
            groupLabelKey = AppStringKey.SETUP_ASSISTANTS,
            icon = HermesIcon.Tool,
            keywords = listOf("助手能干什么", "能力", "工具", "权限"),
        ),
        LocalSettingsSearchEntry(
            localPage = "storage",
            titleKey = AppStringKey.SETUP_STORAGE,
            subtitleKey = AppStringKey.SETUP_STORAGE_HINT,
            groupLabelKey = AppStringKey.SETUP_SYSTEM,
            icon = HermesIcon.Storage,
            keywords = listOf("存储", "缓存", "清理空间", "数据导出", "storage"),
        ),
        LocalSettingsSearchEntry(
            localPage = "storage-usage",
            titleKey = AppStringKey.SETUP_STORAGE_USAGE,
            subtitleKey = AppStringKey.SETUP_STORAGE_USAGE_HINT,
            groupLabelKey = AppStringKey.SETUP_SYSTEM,
            icon = HermesIcon.Storage,
            keywords = listOf("存储空间占用", "存储占用", "空间占用", "占空间", "临时文件", "离线缓存", "storage usage"),
        ),
        LocalSettingsSearchEntry(
            localPage = "storage-legacy",
            titleKey = AppStringKey.SETUP_LEGACY_RECORDS,
            subtitleKey = AppStringKey.SETUP_LEGACY_RECORDS_HINT,
            groupLabelKey = AppStringKey.SETUP_SYSTEM,
            icon = HermesIcon.Storage,
            keywords = listOf("清理旧记录", "升级遗留旧记录", "遗留旧记录", "旧记录", "legacy records", "clean legacy"),
        ),
        LocalSettingsSearchEntry(
            localPage = "about",
            titleKey = AppStringKey.SETUP_ABOUT,
            subtitleKey = AppStringKey.SETUP_ABOUT_HINT,
            groupLabelKey = AppStringKey.SETUP_HELP_ABOUT,
            icon = HermesIcon.Info,
            keywords = listOf("费用、系统与关于", "关于", "版本", "许可", "缘起", "about", "开源"),
        ),
    ) +
        SettingsSectionLink.entries.map { section ->
            LocalSettingsSearchEntry(
                localPage = section.page,
                titleKey = section.titleKey,
                subtitleKey = section.summaryKey,
                groupLabelKey = AppStringKey.NAV_SETTINGS,
                icon = HermesIcon.Settings,
                keywords = section.searchTitles,
            )
        }

// Keep the same destinations when the user changes language with a query still in the field.
// Only static screen labels and aliases are indexed. No account or conversation text belongs here.
private class DirectorySearchItem<T>(
    val item: T,
    titleKey: AppStringKey,
    aliases: List<String>,
    details: (HermesLocale) -> List<String>,
) {
    private val titles = HermesLocale.entries.associateWith { CommandPaletteSearchEngine.normalizeText(AppStrings.resolve(it, titleKey)) }
    private val terms =
        (titles.values + aliases + HermesLocale.entries.flatMap(details))
            .mapTo(linkedSetOf()) { CommandPaletteSearchEngine.normalizeText(it) }

    fun matches(query: String): Boolean = terms.any { query in it }

    fun priority(
        query: String,
        locale: HermesLocale,
    ): Int =
        when (query) {
            titles[locale] -> 2
            in titles.values -> 1
            else -> 0
        }
}

private val localDirectoryIndex by lazy {
    LOCAL_SETTINGS_SEARCH_ENTRIES.map { entry ->
        DirectorySearchItem(entry, entry.titleKey, entry.keywords) { language ->
            listOf(AppStrings.resolve(language, entry.subtitleKey), AppStrings.resolve(language, entry.groupLabelKey))
        }
    }
}

private val moduleDirectoryIndex by lazy {
    val entries =
        if (PARITY_ROUTE_CATALOG.any { it.route is ParityRoute.BotDistribution }) {
            PARITY_ROUTE_CATALOG
        } else {
            PARITY_ROUTE_CATALOG + BOT_DISTRIBUTION_FALLBACK_ENTRY
        }
    entries.map { entry ->
        val display = entry.route.placement()
        val aliases = entry.keywords + listOf(entry.title, entry.subtitle, entry.group.title)
        DirectorySearchItem(entry, display.titleKey, aliases) { language ->
            buildList {
                display.group?.let { add(it.localizedTitle(language)) }
                if (entry.route == ParityRoute.OnboardingReplay) add(AppStrings.resolve(language, AppStringKey.SETUP_GUIDE_HINT))
            }
        }
    }
}

internal fun filterLocalSettingsEntries(
    query: String,
    locale: HermesLocale = HermesLocale.ZH_CN,
): List<LocalSettingsSearchEntry> {
    val clean = CommandPaletteSearchEngine.normalizeText(query)
    if (clean.isEmpty()) return emptyList()
    return localDirectoryIndex
        .filter { it.matches(clean) }
        .sortedByDescending { it.priority(clean, locale) }
        .map { if (it.item.locale == locale) it.item else it.item.copy(locale = locale) }
}

internal fun filterParityRouteCatalog(
    query: String,
    group: ParityRouteGroup? = null,
    locale: HermesLocale = HermesLocale.ZH_CN,
): List<ParityRouteCatalogEntry> {
    val clean = CommandPaletteSearchEngine.normalizeText(query)
    return moduleDirectoryIndex
        .filter { (group == null || it.item.group == group) && (clean.isEmpty() || it.matches(clean)) }
        .sortedByDescending { it.priority(clean, locale) }
        .map { it.item }
}

internal enum class ManagementGroup(
    val label: String,
    val icon: HermesIcon,
    val isSubgroupPage: Boolean,
) {
    ServersAndConnections("服务器与连接", HermesIcon.Server, isSubgroupPage = false),
    PhoneCapabilities("手机数据权限", HermesIcon.Shield, isSubgroupPage = false),
    AppearanceAndReading("外观与主题", HermesIcon.Palette, isSubgroupPage = false),
    Usage("用量与费用", HermesIcon.Chart, isSubgroupPage = false),
    ConversationArchive("会话归档", HermesIcon.Archive, isSubgroupPage = true),
    VoiceAndLanguage("声音与语言", HermesIcon.Speaker, isSubgroupPage = true),
    Assistants("AI 助手", HermesIcon.Bot, isSubgroupPage = true),
    Models("模型与密钥", HermesIcon.Cloud, isSubgroupPage = true),
    MemoryAndSkills("记忆与技能", HermesIcon.Skills, isSubgroupPage = true),
    Channels("接入聊天软件", HermesIcon.Comment, isSubgroupPage = true),
    SystemAndData("系统与数据", HermesIcon.Settings, isSubgroupPage = true),
}

internal fun HermesThemePackSpec.settingsAppearance(locale: HermesLocale): String {
    val palette =
        when (themePack) {
            HermesThemePack.Window -> AppStringKey.SETUP_PACK_WINDOW
            HermesThemePack.Paper -> AppStringKey.SETUP_PACK_PAPER
            HermesThemePack.Forest -> AppStringKey.SETUP_PACK_FOREST
            HermesThemePack.Dynamic -> AppStringKey.SETUP_PACK_DYNAMIC
        }
    val mode =
        when (themeMode) {
            HermesThemeMode.System -> AppStringKey.SETUP_MODE_SYSTEM
            HermesThemeMode.Light -> AppStringKey.SETUP_MODE_LIGHT
            HermesThemeMode.Dark -> AppStringKey.SETUP_MODE_DARK
        }
    val visibleName = name?.let(locale::isolateTitle) ?: AppStrings.resolve(locale, palette)
    return "$visibleName · ${AppStrings.resolve(locale, mode)}"
}

private fun ManagementGroup.localizedTitle(locale: HermesLocale): String =
    AppStrings.resolve(
        locale,
        when (this) {
            ManagementGroup.ServersAndConnections -> AppStringKey.SETUP_SERVERS
            ManagementGroup.PhoneCapabilities -> AppStringKey.SETUP_GRANTS
            ManagementGroup.AppearanceAndReading -> AppStringKey.SETUP_APPEARANCE
            ManagementGroup.Usage -> AppStringKey.SETUP_USAGE
            ManagementGroup.ConversationArchive -> AppStringKey.SETUP_ARCHIVE
            ManagementGroup.VoiceAndLanguage -> AppStringKey.SETUP_VOICE
            ManagementGroup.Assistants -> AppStringKey.SETUP_ASSISTANTS
            ManagementGroup.Models -> AppStringKey.SETUP_MODELS
            ManagementGroup.MemoryAndSkills -> AppStringKey.SETUP_MEMORY
            ManagementGroup.Channels -> AppStringKey.SETUP_CHANNELS
            ManagementGroup.SystemAndData -> AppStringKey.SETUP_SYSTEM
        },
    )

@Composable
internal fun UsageMode.localizedTitle(): String =
    hermesString(if (this == UsageMode.Minimal) AppStringKey.SETUP_MINIMAL else AppStringKey.SETUP_STANDARD)

internal data class ModulePlacement(
    val titleKey: AppStringKey,
    val icon: HermesIcon,
    val group: ManagementGroup? = null,
) {
    val title: String get() = localizedTitle(HermesLocale.ZH_CN)

    fun localizedTitle(locale: HermesLocale): String = AppStrings.resolve(locale, titleKey)
}

/** One placement for each real screen. A screen can also be opened from the object it acts on. */
internal fun ParityRoute.placement(): ModulePlacement =
    when (this) {
        ParityRoute.AccountPlan -> ModulePlacement(AppStringKey.SETUP_PLAN, HermesIcon.Account, ManagementGroup.ServersAndConnections)
        ParityRoute.GatewayConnections ->
            ModulePlacement(AppStringKey.SETUP_REMOTE, HermesIcon.Cloud, ManagementGroup.ServersAndConnections)
        ParityRoute.MobileGrants -> ModulePlacement(AppStringKey.SETUP_GRANTS, HermesIcon.Shield, ManagementGroup.PhoneCapabilities)
        ParityRoute.ThemeGallery -> ModulePlacement(AppStringKey.SETUP_APPEARANCE, HermesIcon.Palette, ManagementGroup.AppearanceAndReading)
        ParityRoute.Analytics -> ModulePlacement(AppStringKey.SETUP_USAGE, HermesIcon.Chart, ManagementGroup.Usage)
        ParityRoute.LanguageSettings -> ModulePlacement(AppStringKey.SETUP_LANGUAGE, HermesIcon.Translate, ManagementGroup.VoiceAndLanguage)
        ParityRoute.AutoArchive -> ModulePlacement(AppStringKey.SETUP_AUTO_ARCHIVE, HermesIcon.Clock, ManagementGroup.ConversationArchive)
        is ParityRoute.BotDistribution -> ModulePlacement(AppStringKey.SETUP_TRANSFER, HermesIcon.Share, ManagementGroup.Assistants)
        ParityRoute.Providers -> ModulePlacement(AppStringKey.SETUP_PROVIDERS, HermesIcon.Cloud, ManagementGroup.Models)
        ParityRoute.ModelAdvanced -> ModulePlacement(AppStringKey.SETUP_REASONING, HermesIcon.Spark, ManagementGroup.Models)
        ParityRoute.LocalModels -> ModulePlacement(AppStringKey.SETUP_LOCAL, HermesIcon.Phone, ManagementGroup.Models)
        ParityRoute.MemoryEditor -> ModulePlacement(AppStringKey.SETUP_SAVED, HermesIcon.Edit, ManagementGroup.MemoryAndSkills)
        ParityRoute.StarMap -> ModulePlacement(AppStringKey.SETUP_GRAPH, HermesIcon.Spark, ManagementGroup.MemoryAndSkills)
        ParityRoute.SkillCurator -> ModulePlacement(AppStringKey.SETUP_SKILLS, HermesIcon.Skills, ManagementGroup.MemoryAndSkills)
        ParityRoute.Plugins -> ModulePlacement(AppStringKey.SETUP_PLUGINS, HermesIcon.Tool, ManagementGroup.MemoryAndSkills)
        ParityRoute.HostedConnectors -> ModulePlacement(AppStringKey.SETUP_EXTERNAL, HermesIcon.Mcp, ManagementGroup.MemoryAndSkills)
        ParityRoute.TelegramQuickSetup -> ModulePlacement(AppStringKey.SETUP_TELEGRAM, HermesIcon.Chat, ManagementGroup.Channels)
        ParityRoute.MessagingChannels -> ModulePlacement(AppStringKey.SETUP_OTHER_CHANNELS, HermesIcon.Comment, ManagementGroup.Channels)
        ParityRoute.SystemDiagnostics -> ModulePlacement(AppStringKey.SETUP_DIAGNOSTICS, HermesIcon.Review, ManagementGroup.SystemAndData)
        ParityRoute.LogsViewer -> ModulePlacement(AppStringKey.SETUP_LOGS, HermesIcon.File, ManagementGroup.SystemAndData)
        is ParityRoute.VaultAndConfig -> ModulePlacement(AppStringKey.SETUP_ENVIRONMENT, HermesIcon.Lock, ManagementGroup.SystemAndData)
        ParityRoute.CommandCenter -> ModulePlacement(AppStringKey.NAV_COMMAND_CENTER, HermesIcon.PanelsVertical)
        ParityRoute.Kanban -> ModulePlacement(AppStringKey.SETUP_KANBAN, HermesIcon.Columns)
        ParityRoute.RoutinesInbox -> ModulePlacement(AppStringKey.SETUP_INBOX, HermesIcon.Inbox)
        is ParityRoute.WorkspaceFiles -> ModulePlacement(AppStringKey.SETUP_WORKSPACE, HermesIcon.Folder)
        ParityRoute.LiveVoice -> ModulePlacement(AppStringKey.MENU_VOICE, HermesIcon.Mic)
        ParityRoute.GitReview -> ModulePlacement(AppStringKey.SETUP_GIT, HermesIcon.Branch)
        ParityRoute.Terminal -> ModulePlacement(AppStringKey.SETUP_TERMINAL, HermesIcon.Terminal)
        ParityRoute.BotScreen -> ModulePlacement(AppStringKey.SETUP_DESKTOP, HermesIcon.Fullscreen)
        ParityRoute.ForeignSessionImport -> ModulePlacement(AppStringKey.SETUP_IMPORT, HermesIcon.Download)
        ParityRoute.TaskTemplates -> ModulePlacement(AppStringKey.MENU_TEMPLATES, HermesIcon.Prompt)
        ParityRoute.OnboardingReplay -> ModulePlacement(AppStringKey.START_GUIDE, HermesIcon.Help)
    }

private class SettingsSubgroupRow(
    val title: String,
    val subtitle: String = "",
    val icon: HermesIcon,
    val trailing: String = "",
    val tag: String? = null,
    val onClick: () -> Unit,
)

/** Only navigation and positions survive a local child page. Dialogs and pending actions stay in their screen. */
internal class SettingsOverviewPosition(
    val preset: InterfaceMode,
    val group: MutableState<ManagementGroup?>,
    private val general: MutableState<Boolean>,
    private val advanced: MutableState<Boolean>,
    val top: ScrollState,
    val bottom: ScrollState,
    val sectionScroll: ScrollState,
    val groupScroll: ScrollState,
) {
    var section: SettingsSectionLink?
        get() =
            when {
                general.value -> SettingsSectionLink.General
                advanced.value -> SettingsSectionLink.Advanced
                else -> null
            }
        set(value) {
            general.value = value == SettingsSectionLink.General
            advanced.value = value == SettingsSectionLink.Advanced
        }
}

@Composable
internal fun rememberSettingsOverviewPosition(
    mode: UsageMode,
    login: BotProfileStore? = null,
): SettingsOverviewPosition {
    val preset = rememberInterfaceMode()
    return key(mode) {
        // The general section and left pane have the same rows in every standard layout.
        // The right pane and the contents of Advanced depend on the selected preset.
        val general = rememberSaveable(login) { mutableStateOf(false) }
        val advanced = key(preset) { rememberSaveable(login) { mutableStateOf(false) } }
        val layout = if (general.value) null else preset
        val group = key(layout) { rememberSaveable(login) { mutableStateOf<ManagementGroup?>(null) } }
        SettingsOverviewPosition(
            preset,
            group,
            general,
            advanced,
            rememberScrollState(),
            key(preset) { rememberScrollState() },
            key(layout, general.value, advanced.value) { rememberScrollState() },
            key(layout, group.value) { rememberScrollState() },
        )
    }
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
    phoneControlProfile: String? = null,
    phoneControlSlot: (@Composable (index: Int, count: Int) -> Unit)? = null,
    conversationSummary: String = "",
    position: SettingsOverviewPosition = rememberSettingsOverviewPosition(mode),
) {
    var selected by position.group
    val section = position.section
    var showUpdateSheet by rememberSaveable { mutableStateOf(false) }
    val standard = mode != UsageMode.Minimal
    val preset = position.preset
    val wideTopScroll = position.top
    val wideBottomScroll = position.bottom
    val moveTop = remember { movableContentOf<@Composable () -> Unit> { it() } }
    val moveBottom =
        remember {
            movableContentOf<@Composable (Boolean) -> Unit, Boolean> { content, wide -> content(wide) }
        }
    val moveDetail = remember { movableContentOf<@Composable () -> Unit> { it() } }
    val locale = LocalHermesLocale.current
    val separator = locale.listSeparator()

    fun text(key: AppStringKey) = AppStrings.resolve(locale, key)

    val currentAppearance = LocalHermesAppearance.current
    val resolvedAppearance = appearanceSummary.ifBlank { currentAppearance.settingsAppearance(locale) }
    val resolvedConversationSubtitle = conversationSummary
    val updates = rememberAppUpdates()
    val updateState = updates?.state?.collectAsState()?.value

    fun subgroupRows(group: ManagementGroup): List<SettingsSubgroupRow> =
        when (group) {
            ManagementGroup.VoiceAndLanguage ->
                buildList {
                    add(
                        SettingsSubgroupRow(
                            title = text(AppStringKey.SETUP_READ),
                            subtitle = "",
                            icon = HermesIcon.Speaker,
                            onClick = { onOpenLocal("voice") },
                        ),
                    )
                    if (onOpenModule != null) {
                        add(
                            SettingsSubgroupRow(
                                title = text(AppStringKey.SETUP_LANGUAGE),
                                subtitle = "",
                                icon = HermesIcon.Translate,
                                onClick = { onOpenModule(ParityRoute.LanguageSettings) },
                            ),
                        )
                    }
                }
            ManagementGroup.ConversationArchive ->
                buildList {
                    if (onOpenModule != null) {
                        add(
                            SettingsSubgroupRow(
                                title = text(AppStringKey.SETUP_AUTO_ARCHIVE),
                                subtitle = "",
                                icon = HermesIcon.Clock,
                                onClick = { onOpenModule(ParityRoute.AutoArchive) },
                            ),
                        )
                    }
                    if (onOpenArchive != null) {
                        add(
                            SettingsSubgroupRow(
                                title = text(AppStringKey.SETUP_ARCHIVED),
                                icon = HermesIcon.Archive,
                                onClick = onOpenArchive,
                            ),
                        )
                    }
                }
            ManagementGroup.Assistants ->
                buildList {
                    add(
                        SettingsSubgroupRow(
                            title = text(AppStringKey.SETUP_CURRENT_BOT),
                            subtitle = "",
                            icon = HermesIcon.Account,
                            trailing = profile,
                            onClick = { onOpenLocal("bot") },
                        ),
                    )
                    add(
                        SettingsSubgroupRow(
                            title = text(AppStringKey.SETUP_BOTS),
                            subtitle = "",
                            icon = HermesIcon.Bot,
                            onClick = { onOpenLocal("bots") },
                        ),
                    )
                    add(
                        SettingsSubgroupRow(
                            title = text(AppStringKey.SETUP_PROMPT),
                            subtitle = "",
                            icon = HermesIcon.Prompt,
                            onClick = { onOpenLocal("phone") },
                        ),
                    )
                    if (showCapabilities) {
                        add(
                            SettingsSubgroupRow(
                                title = text(AppStringKey.SETUP_CAPABILITIES),
                                subtitle = "",
                                icon = HermesIcon.Tool,
                                onClick = { onOpenLocal("capabilities") },
                            ),
                        )
                    }
                    if (onOpenModule != null) {
                        add(
                            SettingsSubgroupRow(
                                title = text(AppStringKey.SETUP_TRANSFER),
                                subtitle = "",
                                icon = HermesIcon.Share,
                                onClick = { onOpenModule(ParityRoute.BotDistribution(importing = false)) },
                            ),
                        )
                    }
                }
            ManagementGroup.Models ->
                if (onOpenModule == null) {
                    emptyList()
                } else {
                    listOf(
                        SettingsSubgroupRow(
                            title = text(AppStringKey.SETUP_PROVIDERS),
                            subtitle = "",
                            icon = HermesIcon.Cloud,
                            onClick = { onOpenModule(ParityRoute.Providers) },
                        ),
                        SettingsSubgroupRow(
                            title = text(AppStringKey.SETUP_REASONING),
                            subtitle = "",
                            icon = HermesIcon.Spark,
                            onClick = { onOpenModule(ParityRoute.ModelAdvanced) },
                        ),
                        SettingsSubgroupRow(
                            title = text(AppStringKey.SETUP_LOCAL),
                            subtitle = "",
                            icon = HermesIcon.Phone,
                            onClick = { onOpenModule(ParityRoute.LocalModels) },
                        ),
                    )
                }
            ManagementGroup.MemoryAndSkills ->
                buildList {
                    add(
                        SettingsSubgroupRow(
                            title = text(AppStringKey.SETUP_SAVED),
                            subtitle = "",
                            icon = HermesIcon.Edit,
                            onClick = {
                                if (onOpenModule != null) {
                                    onOpenModule(ParityRoute.MemoryEditor)
                                } else {
                                    onOpenLocal("memory")
                                }
                            },
                        ),
                    )
                    add(
                        SettingsSubgroupRow(
                            title = text(AppStringKey.SETUP_GRAPH),
                            subtitle = "",
                            icon = HermesIcon.Spark,
                            onClick = {
                                if (onOpenModule != null) {
                                    onOpenModule(ParityRoute.StarMap)
                                } else {
                                    onOpenLocal("starmap")
                                }
                            },
                        ),
                    )
                    if (onOpenModule != null) {
                        add(
                            SettingsSubgroupRow(
                                title = text(AppStringKey.SETUP_SKILLS),
                                subtitle = "",
                                icon = HermesIcon.Skills,
                                onClick = { onOpenModule(ParityRoute.SkillCurator) },
                            ),
                        )
                        add(
                            SettingsSubgroupRow(
                                title = text(AppStringKey.SETUP_PLUGINS),
                                subtitle = "",
                                icon = HermesIcon.Tool,
                                onClick = { onOpenModule(ParityRoute.Plugins) },
                            ),
                        )
                        add(
                            SettingsSubgroupRow(
                                title = text(AppStringKey.SETUP_EXTERNAL),
                                subtitle = "",
                                icon = HermesIcon.Mcp,
                                onClick = { onOpenModule(ParityRoute.HostedConnectors) },
                            ),
                        )
                    }
                }
            ManagementGroup.Channels ->
                if (onOpenModule == null) {
                    emptyList()
                } else {
                    listOf(
                        SettingsSubgroupRow(
                            title = text(AppStringKey.SETUP_TELEGRAM),
                            subtitle = "",
                            icon = HermesIcon.Chat,
                            onClick = { onOpenModule(ParityRoute.TelegramQuickSetup) },
                        ),
                        SettingsSubgroupRow(
                            title = text(AppStringKey.SETUP_OTHER_CHANNELS),
                            subtitle = "",
                            icon = HermesIcon.Comment,
                            onClick = { onOpenModule(ParityRoute.MessagingChannels) },
                        ),
                    )
                }
            ManagementGroup.SystemAndData ->
                buildList {
                    if (showStorage) {
                        add(
                            SettingsSubgroupRow(
                                title = text(AppStringKey.SETUP_STORAGE),
                                subtitle = "",
                                icon = HermesIcon.Storage,
                                onClick = { onOpenLocal("storage") },
                            ),
                        )
                    }
                    if (onOpenModule != null) {
                        add(
                            SettingsSubgroupRow(
                                title = text(AppStringKey.SETUP_DIAGNOSTICS),
                                subtitle = "",
                                icon = HermesIcon.Review,
                                onClick = { onOpenModule(ParityRoute.SystemDiagnostics) },
                            ),
                        )
                        add(
                            SettingsSubgroupRow(
                                title = text(AppStringKey.SETUP_LOGS),
                                subtitle = "",
                                icon = HermesIcon.File,
                                onClick = { onOpenModule(ParityRoute.LogsViewer) },
                            ),
                        )
                        add(
                            SettingsSubgroupRow(
                                title = text(AppStringKey.SETUP_ENVIRONMENT),
                                subtitle = "",
                                icon = HermesIcon.Lock,
                                onClick = { onOpenModule(ParityRoute.VaultAndConfig()) },
                            ),
                        )
                    }
                }
            ManagementGroup.ServersAndConnections,
            ManagementGroup.PhoneCapabilities,
            ManagementGroup.AppearanceAndReading,
            ManagementGroup.Usage,
            -> emptyList()
        }

    val advancedGroups =
        buildList {
            if (preset == InterfaceMode.Simple) add(ManagementGroup.MemoryAndSkills)
            if (preset != InterfaceMode.Full) {
                if (onOpenModule != null) add(ManagementGroup.Channels)
                if (showStorage || onOpenModule != null) add(ManagementGroup.SystemAndData)
            }
        }
    val advancedDetails =
        if (section == SettingsSectionLink.Advanced) {
            listOf(ManagementGroup.MemoryAndSkills, ManagementGroup.Channels, ManagementGroup.SystemAndData)
                .filter { subgroupRows(it).isNotEmpty() && (preset == InterfaceMode.Full || it in advancedGroups) }
        } else {
            emptyList()
        }
    val showingAdvanced = standard && advancedDetails.isNotEmpty()
    val showingGeneral = standard && section == SettingsSectionLink.General

    fun selectGroup(group: ManagementGroup) {
        if (!showingGeneral) position.section = null
        selected = group
    }

    fun closeDetail() {
        if (selected != null) selected = null else position.section = null
    }

    val serverHeroCard: @Composable () -> Unit = {
        if (standard) {
            val scheme = MaterialTheme.colorScheme
            val cardShape = RoundedCornerShape(20.dp)
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 68.dp)
                        .clip(cardShape)
                        .background(scheme.surfaceContainerLow, cardShape)
                        .clickable(role = Role.Button, onClick = { onOpenLocal("servers") })
                        .testTag("manage-ServersAndConnections")
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier.size(28.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    HermesIconGlyph(
                        icon = HermesIcon.Server,
                        contentDescription = null,
                        size = 22.dp,
                        tint = scheme.primary,
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = server,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                    )
                    status()
                }
                HermesIconGlyph(
                    icon = HermesIcon.ChevronRight,
                    contentDescription = null,
                    size = 18.dp,
                    tint = scheme.onSurfaceVariant,
                )
            }
        }
    }

    val regularRows: @Composable () -> Unit = {
        val archive = onOpenModule != null || onOpenArchive != null
        val regularCount = 3 + (if (archive) 1 else 0) + (if (changeMode) 1 else 0)
        InterfacePresetRow()
        SettingsSegmentedGroup {
            ProfileSettingsRow(
                title = text(AppStringKey.SETUP_APPEARANCE),
                supportingContent = { SettingsDetailText(resolvedAppearance) },
                iconRes = HermesIcon.Palette.drawableRes,
                index = 0,
                count = regularCount,
                modifier = Modifier.testTag("manage-AppearanceAndReading"),
                onClick = {
                    if (onOpenModule != null) {
                        onOpenModule(ParityRoute.ThemeGallery)
                    } else {
                        onOpenLocal("appearance")
                    }
                },
            )
            ProfileSettingsRow(
                title = text(AppStringKey.SETUP_CHATS),
                supportingContent =
                    if (resolvedConversationSubtitle.isNotBlank()) {
                        { SettingsDetailText(resolvedConversationSubtitle) }
                    } else {
                        null
                    },
                iconRes = HermesIcon.Chat.drawableRes,
                index = 1,
                count = regularCount,
                onClick = { onOpenLocal("conversations") },
            )
            if (archive) {
                ProfileSettingsRow(
                    title = text(AppStringKey.SETUP_ARCHIVE),
                    iconRes = HermesIcon.Archive.drawableRes,
                    index = 2,
                    count = regularCount,
                    modifier = Modifier.testTag("manage-ConversationArchive"),
                    onClick = { selectGroup(ManagementGroup.ConversationArchive) },
                )
            }
            ProfileSettingsRow(
                title = text(AppStringKey.SETUP_VOICE),
                iconRes = HermesIcon.Speaker.drawableRes,
                index = if (archive) 3 else 2,
                count = regularCount,
                modifier = Modifier.testTag("manage-VoiceAndLanguage"),
                onClick = { selectGroup(ManagementGroup.VoiceAndLanguage) },
            )
            if (changeMode) {
                SettingsHomeRow(
                    title = text(AppStringKey.SETUP_MODE),
                    icon = HermesIcon.PanelsVertical.drawableRes,
                    index = regularCount - 1,
                    count = regularCount,
                    value = mode.localizedTitle(),
                    modifier = Modifier.testTag("manage-mode"),
                    onClick = { onOpenLocal("mode") },
                )
            }
        }
    }

    val topGroupsContent: @Composable () -> Unit = {
        if (standard) {
            val scheme = MaterialTheme.colorScheme
            val group1Count = if (onOpenModule != null) 3 else 2
            SettingsSectionHeader(hermesString(AppStringKey.SETUP_PHONE))
            SettingsSegmentedGroup {
                if (phoneControlSlot != null) {
                    phoneControlSlot(0, group1Count)
                } else {
                    InlinePhoneControlSwitchRow(
                        profile = phoneControlProfile,
                        profileLabel = profile,
                        index = 0,
                        count = group1Count,
                        wrappedInCard = true,
                        containerColor = scheme.surfaceContainerLow,
                        leadingIcon = HermesIcon.Pointer,
                    )
                }
                if (onOpenModule != null) {
                    ProfileSettingsRow(
                        title = text(AppStringKey.SETUP_GRANTS),
                        iconRes = HermesIcon.Shield.drawableRes,
                        index = 1,
                        count = group1Count,
                        modifier = Modifier.testTag("manage-PhoneCapabilities"),
                        onClick = { onOpenModule(ParityRoute.MobileGrants) },
                    )
                }
                ProfileSettingsRow(
                    title = text(AppStringKey.SETUP_SCREEN),
                    iconRes = HermesIcon.Folder.drawableRes,
                    index = group1Count - 1,
                    count = group1Count,
                    onClick = { onOpenLocal("assist") },
                )
            }

            SettingsSectionHeader(hermesString(AppStringKey.SETUP_GENERAL))
            regularRows()
        } else {
            val minimalRows = 2 + (if (changeMode) 1 else 0) + (if (updates != null) 1 else 0)
            var rowIndex = 0
            SettingsSectionHeader(hermesString(AppStringKey.SETUP_COMMON))
            SettingsSegmentedGroup {
                ProfileSettingsRow(
                    title = server,
                    iconRes = HermesIcon.Server.drawableRes,
                    index = rowIndex++,
                    count = minimalRows,
                    supportingContent = status,
                ) { onOpenLocal("servers") }
                if (changeMode) {
                    SettingsHomeRow(
                        title = text(AppStringKey.SETUP_MODE),
                        icon = HermesIcon.Mode.drawableRes,
                        index = rowIndex++,
                        count = minimalRows,
                        value = mode.localizedTitle(),
                    ) { onOpenLocal("mode") }
                }
                if (updates != null) {
                    SettingsUpdateOverviewRow(
                        state = updateState,
                        appVersion = appVersion,
                        index = rowIndex++,
                        count = minimalRows,
                        currentVersionCode = updates.installedVersionCode,
                    ) { showUpdateSheet = true }
                }
                SettingsHomeRow(
                    title = text(AppStringKey.SETUP_ABOUT),
                    icon = HermesIcon.Info.drawableRes,
                    index = rowIndex,
                    count = minimalRows,
                    value = "v$appVersion",
                    valueLtr = true,
                ) { onOpenLocal("about") }
            }
        }
    }

    val bottomGroupsContent: @Composable (Boolean) -> Unit = { showTrailingMeta ->
        if (standard) {
            val assistantEntries =
                buildList {
                    add(
                        SettingsSubgroupRow(
                            title = text(AppStringKey.SETUP_ASSISTANTS),
                            subtitle = "",
                            icon = HermesIcon.Bot,
                            trailing = if (showTrailingMeta) profile else "",
                            tag = "manage-Assistants",
                            onClick = { selectGroup(ManagementGroup.Assistants) },
                        ),
                    )
                    if (onOpenModule != null) {
                        add(
                            SettingsSubgroupRow(
                                title = text(AppStringKey.SETUP_MODELS),
                                subtitle = "",
                                icon = HermesIcon.Cloud,
                                trailing = if (showTrailingMeta) modelSummary else "",
                                tag = "manage-Models",
                                onClick = { selectGroup(ManagementGroup.Models) },
                            ),
                        )
                    }
                    add(
                        SettingsSubgroupRow(
                            title = text(AppStringKey.SETUP_MEMORY),
                            subtitle = "",
                            icon = HermesIcon.Skills,
                            tag = "manage-MemoryAndSkills",
                            onClick = { selectGroup(ManagementGroup.MemoryAndSkills) },
                        ),
                    )
                    if (onOpenModule != null) {
                        add(
                            SettingsSubgroupRow(
                                title = text(AppStringKey.SETUP_CHANNELS),
                                subtitle = "",
                                icon = HermesIcon.Comment,
                                tag = "manage-Channels",
                                onClick = { selectGroup(ManagementGroup.Channels) },
                            ),
                        )
                    }
                }
            val regular =
                assistantEntries.filter { row ->
                    when (row.tag) {
                        "manage-MemoryAndSkills" -> ManagementGroup.MemoryAndSkills !in advancedGroups
                        "manage-Channels" -> ManagementGroup.Channels !in advancedGroups
                        else -> true
                    }
                }
            SettingsSectionHeader(hermesString(AppStringKey.SETUP_SERVICES))
            SettingsRows(regular)
            if (preset == InterfaceMode.Full && (showStorage || onOpenModule != null)) {
                ProfileSettingsRow(
                    title = text(AppStringKey.SETUP_SYSTEM),
                    iconRes = HermesIcon.Settings.drawableRes,
                    modifier = Modifier.testTag("manage-SystemAndData"),
                    onClick = { selectGroup(ManagementGroup.SystemAndData) },
                )
            } else if (advancedGroups.isNotEmpty()) {
                ProfileSettingsRow(
                    title = hermesString(AppStringKey.SETUP_ADVANCED),
                    supportingContent = {
                        SettingsDetailText(
                            text = advancedGroups.joinToString(separator) { it.localizedTitle(locale) },
                            style = MaterialTheme.typography.bodySmall.copy(lineBreak = LineBreak.Heading),
                        )
                    },
                    iconRes = HermesIcon.Settings.drawableRes,
                    modifier = Modifier.testTag("advanced-settings"),
                    onClick = {
                        selected = null
                        position.section = SettingsSectionLink.Advanced
                    },
                )
            }
            val showUsageRow = onOpenModule != null || showUsage
            val footerRows =
                buildList {
                    if (showUsageRow) add("usage")
                    add("updates")
                    if (onOpenModule != null) add("guide")
                    add("about")
                }
            var footerIdx = 0
            SettingsSectionHeader(hermesString(if (showUsageRow) AppStringKey.SETUP_HELP_USAGE else AppStringKey.SETUP_HELP_ABOUT))
            SettingsSegmentedGroup {
                if (showUsageRow) {
                    ProfileSettingsRow(
                        title = text(AppStringKey.SETUP_USAGE),
                        iconRes = HermesIcon.Chart.drawableRes,
                        index = footerIdx++,
                        count = footerRows.size,
                        modifier = Modifier.testTag("manage-Usage"),
                        onClick = {
                            if (onOpenModule != null) {
                                onOpenModule(ParityRoute.Analytics)
                            } else {
                                onOpenLocal("usage")
                            }
                        },
                    )
                }
                SettingsUpdateOverviewRow(
                    state = updateState,
                    appVersion = appVersion,
                    index = footerIdx++,
                    count = footerRows.size,
                    currentVersionCode = updates?.installedVersionCode ?: BuildConfig.VERSION_CODE.toLong(),
                ) {
                    if (updates != null) showUpdateSheet = true else onOpenLocal("about")
                }
                if (onOpenModule != null) {
                    ProfileSettingsRow(
                        title = hermesString(AppStringKey.START_GUIDE),
                        iconRes = HermesIcon.Help.drawableRes,
                        index = footerIdx++,
                        count = footerRows.size,
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = { onOpenModule(ParityRoute.OnboardingReplay) },
                    )
                }
                SettingsHomeRow(
                    title = text(AppStringKey.SETUP_ABOUT),
                    icon = HermesIcon.Info.drawableRes,
                    index = footerIdx,
                    count = footerRows.size,
                    value = "v$appVersion",
                    valueLtr = true,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { onOpenLocal("about") },
                )
            }
        }
    }

    BackHandler(enabled = LocalPaneBackEnabled.current) {
        if (selected != null || section != null) closeDetail() else onBack()
    }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .readingWallpaper(HermesWallpaperArea.Settings),
    ) {
        val wide = canSplitDirectory(maxWidth.value, LocalDensity.current.fontScale) && standard
        val inlineTitle = maxHeight < 340.dp
        val activeSubgroup = selected?.takeIf { standard && it.isSubgroupPage && subgroupRows(it).isNotEmpty() }
        val hasDetail = showingGeneral || showingAdvanced || activeSubgroup != null
        if (selected != null && activeSubgroup == null || !hasDetail && section != null) {
            LaunchedEffect(selected, section) { closeDetail() }
        }
        val protectSwitchScreen = standard && !showingGeneral && (wide || !hasDetail)
        if (protectSwitchScreen) {
            SelfAppControlGuard.ProtectScreen()
        }

        val homeTopBar: @Composable () -> Unit = {
            if (standard && inlineTitle && onSearch != null) {
                WorkspaceHeader(hermesString(AppStringKey.NAV_SETTINGS), null, onBack, onSearch)
            } else {
                HermesPageTopBar(hermesString(AppStringKey.NAV_SETTINGS), onBack)
            }
        }

        val detail: @Composable () -> Unit = {
            if (showingAdvanced) {
                ProfileSettingsLayout(hermesString(AppStringKey.SETUP_ADVANCED), ::closeDetail, scrollState = position.sectionScroll) {
                    advancedDetails.forEach { group ->
                        SettingsSectionHeader(group.localizedTitle(locale))
                        SettingsRows(subgroupRows(group))
                    }
                }
            } else if (activeSubgroup != null) {
                androidx.compose.runtime.key(activeSubgroup) {
                    SettingsSubgroupPage(
                        group = activeSubgroup,
                        rows = subgroupRows(activeSubgroup),
                        scroll = position.groupScroll,
                        onBack = ::closeDetail,
                    )
                }
            } else if (showingGeneral) {
                ProfileSettingsLayout(hermesString(AppStringKey.SETUP_GENERAL), ::closeDetail, scrollState = position.sectionScroll) {
                    regularRows()
                }
            }
        }
        if (showingGeneral || hasDetail && !wide) {
            moveDetail(detail)
        } else {
            Column(Modifier.fillMaxSize()) {
                if (!inlineTitle) homeTopBar()
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    if (wide) {
                        Column(
                            Modifier
                                .weight(1f)
                                .verticalScroll(wideTopScroll)
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (inlineTitle) homeTopBar()
                            if (!inlineTitle && onSearch != null) {
                                SettingsSearchCapsule(onClick = onSearch)
                            }
                            serverHeroCard()
                            moveTop(topGroupsContent)
                        }
                        if (hasDetail) {
                            Box(Modifier.weight(1f)) {
                                moveDetail(detail)
                            }
                        } else {
                            Column(
                                Modifier
                                    .weight(1f)
                                    .testTag("management-list")
                                    .verticalScroll(wideBottomScroll)
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                moveBottom(bottomGroupsContent, true)
                            }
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
                            if (inlineTitle) homeTopBar()
                            serverHeroCard()
                            moveTop(topGroupsContent)
                            moveBottom(bottomGroupsContent, false)
                        }
                    }
                }
                if (standard && !wide && !inlineTitle && onSearch != null) {
                    val scheme = MaterialTheme.colorScheme
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .background(scheme.surface),
                    ) {
                        HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.35f))
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .height(64.dp)
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            SettingsSearchCapsule(onClick = onSearch)
                        }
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
private fun SettingsSubgroupPage(
    group: ManagementGroup,
    rows: List<SettingsSubgroupRow>,
    scroll: ScrollState,
    onBack: () -> Unit,
) {
    ProfileSettingsLayout(
        title = group.localizedTitle(LocalHermesLocale.current),
        onBack = onBack,
        scrollState = scroll,
    ) {
        SettingsRows(rows)
    }
}

@Composable
internal fun SettingsDetailText(
    text: String,
    style: TextStyle = MaterialTheme.typography.bodySmall,
) {
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = style,
    )
}

@Composable
private fun SettingsRows(entries: List<SettingsSubgroupRow>) {
    SettingsSegmentedGroup {
        entries.forEachIndexed { idx, row ->
            ProfileSettingsRow(
                title = row.title,
                iconRes = row.icon.drawableRes,
                index = idx,
                count = entries.size,
                supportingContent =
                    if (row.subtitle.isNotBlank() || row.trailing.isNotBlank()) {
                        {
                            if (row.subtitle.isNotBlank()) SettingsDetailText(row.subtitle)
                            if (row.trailing.isNotBlank()) SettingsDetailText(row.trailing)
                        }
                    } else {
                        null
                    },
                modifier = row.tag?.let { Modifier.testTag(it) } ?: Modifier,
                onClick = row.onClick,
            )
        }
    }
}

@Composable
private fun SettingsSearchCapsule(onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(24.dp)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(shape)
                .background(scheme.surfaceContainerHigh, shape)
                .clickable(role = Role.Button, onClick = onClick)
                .testTag("manage-search-bar")
                .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        HermesIconGlyph(
            icon = HermesIcon.Search,
            contentDescription = null,
            size = 18.dp,
            tint = scheme.onSurfaceVariant,
        )
        Text(
            text = hermesString(AppStringKey.SETUP_SEARCH_HINT),
            color = scheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SettingsUpdateOverviewRow(
    state: AppUpdateState?,
    appVersion: String,
    index: Int,
    count: Int,
    currentVersionCode: Long = BuildConfig.VERSION_CODE.toLong(),
    onClick: () -> Unit,
) {
    val target = state?.release
    val locale = LocalHermesLocale.current
    val versionLabels =
        remember(target?.version, target?.code, appVersion, currentVersionCode, locale) {
            target?.let {
                resolveUpdateVersionLabels(
                    currentVersionName = appVersion,
                    currentVersionCode = currentVersionCode,
                    latestVersionName = it.version,
                    latestVersionCode = it.code,
                    locale = locale,
                )
            }
        }
    val badge =
        when {
            state?.stage == UpdateStage.Ready -> "待安装"
            state?.stage == UpdateStage.Downloading -> if (state.progress >= 100) "校验中" else "${state.progress}%"
            versionLabels != null -> versionLabels.overviewBadge
            else -> null
        }
    ProfileSettingsRow(
        title = "应用更新",
        iconRes = HermesIcon.Download.drawableRes,
        index = index,
        count = count,
        supportingContent = {
            SettingsDetailText(
                if (versionLabels?.isSameUpstreamRevision == true) {
                    "v$appVersion ($currentVersionCode)"
                } else {
                    "v$appVersion"
                },
            )
            if (badge != null) HermesTonalBadge(text = badge, tone = HermesBadgeTone.Primary)
        },
        modifier = Modifier.heightIn(min = 48.dp).testTag("manage-updates"),
        onClick = onClick,
    )
}

private val tabDirectoryIndex by lazy {
    HomeTab.entries.map { tab -> DirectorySearchItem(tab, tab.titleKey, emptyList()) { emptyList() } }
}

internal fun directoryTabs(query: String): List<HomeTab> {
    val clean = CommandPaletteSearchEngine.normalizeText(query)
    return tabDirectoryIndex.filter { it.matches(clean) }.map { it.item }
}

@Composable
internal fun WorkspaceIndex(
    keyboardHelp: Boolean,
    onOpenRoute: (ParityRoute) -> Unit,
    onOpenCommandPalette: () -> Unit,
    onBack: () -> Unit,
    onNavigate: (HomeTab) -> Unit,
    onOpenLocal: ((String) -> Unit)? = null,
    canChangeTab: Boolean = true,
) {
    var search by remember(keyboardHelp) { mutableStateOf("") }
    var showKeys by remember(keyboardHelp) { mutableStateOf(false) }
    ProfileSettingsLayout(
        title = hermesString(if (keyboardHelp) AppStringKey.SETUP_SHORTCUTS else AppStringKey.SETUP_DIRECTORY),
        onBack = onBack,
        action = {
            HermesIconButton(AppIconName.Search, hermesString(AppStringKey.SETUP_SEARCH), onOpenCommandPalette)
        },
    ) {
        val focus = LocalFocusManager.current
        CatalogSearchBar(
            query = search,
            onQueryChange = { search = it },
            placeholder = hermesString(AppStringKey.SETUP_FIND),
            inputModifier = Modifier.testTag("directory-search"),
            onSearch = { focus.clearFocus() },
        )
        val locale = LocalHermesLocale.current
        val tabs = remember(search, keyboardHelp) { if (keyboardHelp) emptyList() else directoryTabs(search) }
        val shortcuts = remember(search) { keyboardHelpBindings(search) }
        val matches =
            remember(search, locale, keyboardHelp) {
                if (keyboardHelp || search.isBlank()) emptyList() else filterParityRouteCatalog(search, locale = locale)
            }
        val localMatches =
            remember(search, locale, keyboardHelp) {
                if (keyboardHelp) emptyList() else filterLocalSettingsEntries(search, locale)
            }
        if (tabs.isEmpty() && matches.isEmpty() && localMatches.isEmpty() && shortcuts.isEmpty()) {
            Text(hermesString(AppStringKey.SETUP_NOT_FOUND), color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { search = "" }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(hermesString(AppStringKey.SETUP_CLEAR_SEARCH))
            }
        }
        if (!canChangeTab && (tabs.isNotEmpty() || localMatches.isNotEmpty())) {
            Text(hermesString(AppStringKey.SETUP_SCHEDULE_BUSY), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        for (tab in tabs) {
            DirectoryRow(tab.localizedTitle(), tab.icon, tag = "index-${tab.name}", enabled = canChangeTab) { onNavigate(tab) }
        }
        for (match in matches) {
            val display = match.route.placement()
            val detail =
                if (match.route == ParityRoute.OnboardingReplay) {
                    hermesString(AppStringKey.SETUP_GUIDE_HINT)
                } else {
                    display.group?.localizedTitle(locale)
                }
            DirectoryRow(display.localizedTitle(locale), display.icon, detail) { onOpenRoute(match.route) }
        }
        for (local in localMatches) {
            DirectoryRow(local.title, local.icon, local.groupLabel, enabled = canChangeTab) {
                if (onOpenLocal != null) onOpenLocal(local.localPage) else onOpenCommandPalette()
            }
        }
        if (shortcuts.isNotEmpty()) {
            if (keyboardHelp || shortcuts.singleOrNull()?.chord?.matchesDisplayQuery(search) == true) {
                KeyboardHelp(shortcuts)
            } else {
                DirectoryRow(hermesString(AppStringKey.SETUP_SHORTCUTS), HermesIcon.Keyboard, expanded = showKeys) {
                    showKeys = !showKeys
                }
                if (showKeys) KeyboardHelp(shortcuts)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun KeyboardHelp(bindings: List<ExternalShortcutBinding> = ExternalKeyboardShortcutRegistry.bindings) {
    val locale = LocalHermesLocale.current
    val colors = MaterialTheme.colorScheme
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = 0, count = 1)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (binding in bindings) {
            FlowRow(
                modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    binding.action.shortcutTitle(locale),
                    modifier = Modifier.align(Alignment.CenterVertically).padding(end = 8.dp).width(IntrinsicSize.Max),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    binding.chord.displayLabel(),
                    modifier =
                        Modifier
                            .align(Alignment.CenterVertically)
                            .background(colors.secondaryContainer, RoundedCornerShape(10.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                            .width(IntrinsicSize.Max),
                    color = colors.onSecondaryContainer,
                    style = MaterialTheme.typography.labelMedium.copy(textDirection = TextDirection.Ltr),
                )
            }
        }
    }
}
