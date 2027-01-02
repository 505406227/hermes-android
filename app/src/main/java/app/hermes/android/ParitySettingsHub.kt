package app.hermes.android

import android.content.Context
import android.content.res.Resources
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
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
    @param:StringRes val titleRes: Int,
    @param:StringRes val subtitleRes: Int,
    @param:StringRes val groupLabelRes: Int,
    val icon: HermesIcon,
    val keywords: List<String>,
    val extraKeywordResIds: List<Int> = emptyList(),
)

@get:StringRes
internal val SettingsSectionLink.titleRes: Int
    get() = if (this == SettingsSectionLink.General) R.string.parity_setup_general else R.string.parity_setup_advanced

@get:StringRes
internal val SettingsSectionLink.summaryRes: Int
    get() =
        if (this == SettingsSectionLink.General) {
            R.string.parity_setup_general_hint
        } else {
            R.string.parity_setup_advanced_hint
        }

internal fun SettingsSectionLink.searchTitles(context: Context): List<String> {
    val labels = HermesLocale.explicitLocales.map { context.forHermesLocale(it).resources.getString(titleRes) }
    return (listOf(title, english) + labels).distinctBy { CommandPaletteSearchEngine.normalizeText(it) }
}

internal val LOCAL_SETTINGS_SEARCH_ENTRIES: List<LocalSettingsSearchEntry> =
    listOf(
        LocalSettingsSearchEntry(
            localPage = "servers",
            titleRes = R.string.parity_setup_accounts,
            subtitleRes = R.string.parity_setup_accounts_hint,
            groupLabelRes = R.string.parity_setup_servers,
            icon = HermesIcon.Server,
            keywords = listOf("服务器", "本机", "切回手机", "添加服务器", "远程", "server", "切换"),
        ),
        LocalSettingsSearchEntry(
            localPage = "assist",
            titleRes = R.string.parity_setup_screen,
            subtitleRes = R.string.parity_setup_screen_hint,
            groupLabelRes = R.string.parity_setup_phone,
            icon = HermesIcon.Folder,
            keywords = listOf("读屏", "指定文件夹", "文件夹", "填入回复", "共享", "自动化", "允许操控手机", "无障碍", "代点屏幕"),
        ),
        LocalSettingsSearchEntry(
            localPage = "conversations",
            titleRes = R.string.parity_setup_chats,
            subtitleRes = R.string.parity_setup_chats_hint,
            groupLabelRes = R.string.parity_setup_general,
            icon = HermesIcon.Chat,
            keywords =
                listOf(
                    "日常偏好",
                    "聊天与提醒",
                    "插话",
                    "通知",
                    "批量删除",
                    "清空气泡",
                    "会话",
                    "消息",
                    "提醒",
                    "保持唤醒",
                    "亮屏",
                    "防休眠",
                    "keep awake",
                    "screen on",
                ),
        ),
        LocalSettingsSearchEntry(
            localPage = "voice",
            titleRes = R.string.parity_setup_read,
            subtitleRes = R.string.parity_setup_read_hint,
            groupLabelRes = R.string.parity_setup_voice,
            icon = HermesIcon.Speaker,
            keywords = listOf("朗读声音", "没声音", "换声音", "tts", "语速", "音色", "语音", "声音"),
        ),
        LocalSettingsSearchEntry(
            localPage = "phone",
            titleRes = R.string.parity_setup_prompt,
            subtitleRes = R.string.parity_setup_prompt_hint,
            groupLabelRes = R.string.parity_setup_assistants,
            icon = HermesIcon.Prompt,
            keywords = listOf("系统提示词", "阅读说明", "提示词", "prompt"),
        ),
        LocalSettingsSearchEntry(
            localPage = "preset",
            titleRes = R.string.parity_preset_layout,
            subtitleRes = R.string.parity_preset_summary,
            groupLabelRes = R.string.parity_setup_general,
            icon = HermesIcon.Mode,
            keywords = InterfaceSearchTerms.preset + InterfaceSearchTerms.presetKeywords,
            extraKeywordResIds = InterfaceSearchTerms.presetLabelResIds + InterfaceSearchTerms.presetKeywordResIds,
        ),
        LocalSettingsSearchEntry(
            localPage = "mode",
            titleRes = R.string.parity_setup_mode,
            subtitleRes = R.string.parity_setup_modes,
            groupLabelRes = R.string.parity_setup_general,
            icon = HermesIcon.Mode,
            keywords = listOf("界面精简模式", "极简", "标准", "使用模式", "精简"),
        ),
        LocalSettingsSearchEntry(
            localPage = "bot",
            titleRes = R.string.parity_setup_current_bot,
            subtitleRes = R.string.parity_setup_current_bot_hint,
            groupLabelRes = R.string.parity_setup_assistants,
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
            titleRes = R.string.parity_setup_bots,
            subtitleRes = R.string.parity_setup_bots_hint,
            groupLabelRes = R.string.parity_setup_assistants,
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
            titleRes = R.string.parity_setup_capabilities,
            subtitleRes = R.string.parity_setup_capabilities_hint,
            groupLabelRes = R.string.parity_setup_assistants,
            icon = HermesIcon.Tool,
            keywords = listOf("助手能干什么", "能力", "工具", "权限"),
        ),
        LocalSettingsSearchEntry(
            localPage = "storage",
            titleRes = R.string.parity_setup_storage,
            subtitleRes = R.string.parity_setup_storage_hint,
            groupLabelRes = R.string.parity_setup_system,
            icon = HermesIcon.Storage,
            keywords = listOf("存储", "缓存", "清理空间", "数据导出", "storage"),
        ),
        LocalSettingsSearchEntry(
            localPage = "storage-usage",
            titleRes = R.string.parity_setup_storage_usage,
            subtitleRes = R.string.parity_setup_storage_usage_hint,
            groupLabelRes = R.string.parity_setup_system,
            icon = HermesIcon.Storage,
            keywords = listOf("存储空间占用", "存储占用", "空间占用", "占空间", "临时文件", "离线缓存", "storage usage"),
        ),
        LocalSettingsSearchEntry(
            localPage = "storage-legacy",
            titleRes = R.string.parity_setup_legacy_records,
            subtitleRes = R.string.parity_setup_legacy_records_hint,
            groupLabelRes = R.string.parity_setup_system,
            icon = HermesIcon.Storage,
            keywords = listOf("清理旧记录", "升级遗留旧记录", "遗留旧记录", "旧记录", "legacy records", "clean legacy"),
        ),
        LocalSettingsSearchEntry(
            localPage = "about",
            titleRes = R.string.parity_setup_about,
            subtitleRes = R.string.parity_setup_about_hint,
            groupLabelRes = R.string.parity_setup_help_about,
            icon = HermesIcon.Info,
            keywords = listOf("费用、系统与关于", "关于", "版本", "许可", "缘起", "about", "开源"),
        ),
    ) +
        SettingsSectionLink.entries.map { section ->
            LocalSettingsSearchEntry(
                localPage = section.page,
                titleRes = section.titleRes,
                subtitleRes = section.summaryRes,
                groupLabelRes = R.string.parity_nav_settings,
                icon = HermesIcon.Settings,
                keywords = listOf(section.title, section.english),
                extraKeywordResIds = listOf(section.titleRes),
            )
        }

// Keep the same destinations when the user changes language with a query still in the field.
// Only static screen labels and aliases are indexed. No account or conversation text belongs here.
private class DirectorySearchItem<T>(
    val item: T,
    @StringRes titleRes: Int,
    aliases: List<String>,
    resourcesByLocale: Map<HermesLocale, Resources>,
    details: (HermesLocale, Resources) -> List<String>,
) {
    private val titles =
        resourcesByLocale.mapValues { (_, res) -> CommandPaletteSearchEngine.normalizeText(res.getString(titleRes)) }
    private val terms =
        (titles.values + aliases + resourcesByLocale.flatMap { (lang, res) -> details(lang, res) })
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

private fun resourcesByHermesLocale(context: Context): Map<HermesLocale, Resources> =
    HermesLocale.entries.associateWith { context.forHermesLocale(it).resources }

internal fun filterLocalSettingsEntries(
    query: String,
    context: Context,
    locale: HermesLocale = HermesLocale.ZH_CN,
): List<LocalSettingsSearchEntry> {
    val clean = CommandPaletteSearchEngine.normalizeText(query)
    if (clean.isEmpty()) return emptyList()
    val byLocale = resourcesByHermesLocale(context)
    return LOCAL_SETTINGS_SEARCH_ENTRIES
        .map { entry ->
            DirectorySearchItem(entry, entry.titleRes, entry.keywords, byLocale) { _, res ->
                listOf(res.getString(entry.subtitleRes), res.getString(entry.groupLabelRes)) +
                    entry.extraKeywordResIds.map(res::getString)
            }
        }.filter { it.matches(clean) }
        .sortedByDescending { it.priority(clean, locale) }
        .map { it.item }
}

internal fun filterParityRouteCatalog(
    query: String,
    context: Context,
    group: ParityRouteGroup? = null,
    locale: HermesLocale = HermesLocale.ZH_CN,
): List<ParityRouteCatalogEntry> {
    val entries =
        if (PARITY_ROUTE_CATALOG.any { it.route is ParityRoute.BotDistribution }) {
            PARITY_ROUTE_CATALOG
        } else {
            PARITY_ROUTE_CATALOG + BOT_DISTRIBUTION_FALLBACK_ENTRY
        }
    val clean = CommandPaletteSearchEngine.normalizeText(query)
    if (clean.isEmpty()) return entries.filter { group == null || it.group == group }
    val byLocale = resourcesByHermesLocale(context)
    return entries
        .asSequence()
        .filter { group == null || it.group == group }
        .map { entry ->
            val display = entry.route.placement()
            val aliases = entry.keywords + listOf(entry.title, entry.subtitle, entry.group.title)
            DirectorySearchItem(entry, display.titleRes, aliases, byLocale) { _, res ->
                buildList {
                    display.group?.let { add(res.getString(it.titleRes)) }
                    if (entry.route == ParityRoute.OnboardingReplay) {
                        add(res.getString(R.string.parity_setup_guide_hint))
                        InterfaceSearchTerms.guideLabelResIds.forEach { add(res.getString(it)) }
                    }
                }
            }
        }.filter { it.matches(clean) }
        .sortedByDescending { it.priority(clean, locale) }
        .map { it.item }
        .toList()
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

internal fun HermesThemePackSpec.settingsAppearance(
    resources: Resources,
    locale: HermesLocale,
): String {
    val palette =
        when (themePack) {
            HermesThemePack.Window -> R.string.parity_setup_pack_window
            HermesThemePack.Paper -> R.string.parity_setup_pack_paper
            HermesThemePack.Forest -> R.string.parity_setup_pack_forest
            HermesThemePack.Dynamic -> R.string.parity_setup_pack_dynamic
        }
    val mode =
        when (themeMode) {
            HermesThemeMode.System -> R.string.parity_setup_mode_system
            HermesThemeMode.Light -> R.string.parity_setup_mode_light
            HermesThemeMode.Dark -> R.string.parity_setup_mode_dark
        }
    val visibleName = name?.let(locale::isolateTitle) ?: resources.getString(palette)
    return "$visibleName · ${resources.getString(mode)}"
}

@get:StringRes
private val ManagementGroup.titleRes: Int
    get() =
        when (this) {
            ManagementGroup.ServersAndConnections -> R.string.parity_setup_servers
            ManagementGroup.PhoneCapabilities -> R.string.parity_setup_grants
            ManagementGroup.AppearanceAndReading -> R.string.parity_setup_appearance
            ManagementGroup.Usage -> R.string.parity_setup_usage
            ManagementGroup.ConversationArchive -> R.string.parity_setup_archive
            ManagementGroup.VoiceAndLanguage -> R.string.parity_setup_voice
            ManagementGroup.Assistants -> R.string.parity_setup_assistants
            ManagementGroup.Models -> R.string.parity_setup_models
            ManagementGroup.MemoryAndSkills -> R.string.parity_setup_memory
            ManagementGroup.Channels -> R.string.parity_setup_channels
            ManagementGroup.SystemAndData -> R.string.parity_setup_system
        }

@Composable
internal fun UsageMode.localizedTitle(): String =
    stringResource(if (this == UsageMode.Minimal) R.string.parity_setup_minimal else R.string.parity_setup_standard)

internal data class ModulePlacement(
    @param:StringRes val titleRes: Int,
    val icon: HermesIcon,
    val group: ManagementGroup? = null,
)

/** One placement for each real screen. A screen can also be opened from the object it acts on. */
internal fun ParityRoute.placement(): ModulePlacement =
    when (this) {
        ParityRoute.AccountPlan ->
            ModulePlacement(R.string.parity_setup_plan, HermesIcon.Account, ManagementGroup.ServersAndConnections)
        ParityRoute.GatewayConnections ->
            ModulePlacement(R.string.parity_setup_remote, HermesIcon.Cloud, ManagementGroup.ServersAndConnections)
        ParityRoute.MobileGrants ->
            ModulePlacement(R.string.parity_setup_grants, HermesIcon.Shield, ManagementGroup.PhoneCapabilities)
        ParityRoute.ThemeGallery ->
            ModulePlacement(R.string.parity_setup_appearance, HermesIcon.Palette, ManagementGroup.AppearanceAndReading)
        ParityRoute.Analytics ->
            ModulePlacement(R.string.parity_setup_usage, HermesIcon.Chart, ManagementGroup.Usage)
        ParityRoute.LanguageSettings ->
            ModulePlacement(R.string.parity_setup_language, HermesIcon.Translate, ManagementGroup.VoiceAndLanguage)
        ParityRoute.AutoArchive ->
            ModulePlacement(R.string.parity_setup_auto_archive, HermesIcon.Clock, ManagementGroup.ConversationArchive)
        is ParityRoute.BotDistribution ->
            ModulePlacement(R.string.parity_setup_transfer, HermesIcon.Share, ManagementGroup.Assistants)
        ParityRoute.Providers ->
            ModulePlacement(R.string.parity_setup_providers, HermesIcon.Cloud, ManagementGroup.Models)
        ParityRoute.ModelAdvanced ->
            ModulePlacement(R.string.parity_setup_reasoning, HermesIcon.Spark, ManagementGroup.Models)
        ParityRoute.LocalModels ->
            ModulePlacement(R.string.parity_setup_local, HermesIcon.Phone, ManagementGroup.Models)
        ParityRoute.MemoryEditor ->
            ModulePlacement(R.string.parity_setup_saved, HermesIcon.Edit, ManagementGroup.MemoryAndSkills)
        ParityRoute.StarMap ->
            ModulePlacement(R.string.parity_setup_graph, HermesIcon.Spark, ManagementGroup.MemoryAndSkills)
        ParityRoute.SkillCurator ->
            ModulePlacement(R.string.parity_setup_skills, HermesIcon.Skills, ManagementGroup.MemoryAndSkills)
        ParityRoute.Plugins ->
            ModulePlacement(R.string.parity_setup_plugins, HermesIcon.Tool, ManagementGroup.MemoryAndSkills)
        ParityRoute.HostedConnectors ->
            ModulePlacement(R.string.parity_setup_external, HermesIcon.Mcp, ManagementGroup.MemoryAndSkills)
        ParityRoute.TelegramQuickSetup ->
            ModulePlacement(R.string.parity_setup_telegram, HermesIcon.Chat, ManagementGroup.Channels)
        ParityRoute.MessagingChannels ->
            ModulePlacement(R.string.parity_setup_other_channels, HermesIcon.Comment, ManagementGroup.Channels)
        ParityRoute.SystemDiagnostics ->
            ModulePlacement(R.string.parity_setup_diagnostics, HermesIcon.Review, ManagementGroup.SystemAndData)
        ParityRoute.LogsViewer ->
            ModulePlacement(R.string.parity_setup_logs, HermesIcon.File, ManagementGroup.SystemAndData)
        is ParityRoute.VaultAndConfig ->
            ModulePlacement(R.string.parity_setup_environment, HermesIcon.Lock, ManagementGroup.SystemAndData)
        ParityRoute.CommandCenter -> ModulePlacement(R.string.parity_nav_command_center, HermesIcon.PanelsVertical)
        ParityRoute.Kanban -> ModulePlacement(R.string.parity_setup_kanban, HermesIcon.Columns)
        ParityRoute.RoutinesInbox -> ModulePlacement(R.string.parity_setup_inbox, HermesIcon.Inbox)
        is ParityRoute.WorkspaceFiles -> ModulePlacement(R.string.parity_setup_workspace, HermesIcon.Folder)
        ParityRoute.LiveVoice -> ModulePlacement(R.string.parity_menu_voice, HermesIcon.Mic)
        ParityRoute.GitReview -> ModulePlacement(R.string.parity_setup_git, HermesIcon.Branch)
        ParityRoute.Terminal -> ModulePlacement(R.string.parity_setup_terminal, HermesIcon.Terminal)
        ParityRoute.BotScreen -> ModulePlacement(R.string.parity_setup_desktop, HermesIcon.Fullscreen)
        ParityRoute.ForeignSessionImport -> ModulePlacement(R.string.parity_setup_import, HermesIcon.Download)
        ParityRoute.TaskTemplates -> ModulePlacement(R.string.parity_menu_templates, HermesIcon.Prompt)
        ParityRoute.OnboardingReplay -> ModulePlacement(R.string.parity_start_guide, HermesIcon.Help)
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
    val resources = LocalResources.current
    val separator = locale.listSeparator()

    fun text(
        @StringRes resId: Int,
    ) = resources.getString(resId)

    val currentAppearance = LocalHermesAppearance.current
    val resolvedAppearance = appearanceSummary.ifBlank { currentAppearance.settingsAppearance(resources, locale) }
    val resolvedConversationSubtitle = conversationSummary
    val updates = rememberAppUpdates()
    val updateState = updates?.state?.collectAsState()?.value

    fun subgroupRows(group: ManagementGroup): List<SettingsSubgroupRow> =
        when (group) {
            ManagementGroup.VoiceAndLanguage ->
                buildList {
                    add(
                        SettingsSubgroupRow(
                            title = text(R.string.parity_setup_read),
                            subtitle = "",
                            icon = HermesIcon.Speaker,
                            onClick = { onOpenLocal("voice") },
                        ),
                    )
                    if (onOpenModule != null) {
                        add(
                            SettingsSubgroupRow(
                                title = text(R.string.parity_setup_language),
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
                                title = text(R.string.parity_setup_auto_archive),
                                subtitle = "",
                                icon = HermesIcon.Clock,
                                onClick = { onOpenModule(ParityRoute.AutoArchive) },
                            ),
                        )
                    }
                    if (onOpenArchive != null) {
                        add(
                            SettingsSubgroupRow(
                                title = text(R.string.parity_setup_archived),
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
                            title = text(R.string.parity_setup_current_bot),
                            subtitle = "",
                            icon = HermesIcon.Account,
                            trailing = profile,
                            onClick = { onOpenLocal("bot") },
                        ),
                    )
                    add(
                        SettingsSubgroupRow(
                            title = text(R.string.parity_setup_bots),
                            subtitle = "",
                            icon = HermesIcon.Bot,
                            onClick = { onOpenLocal("bots") },
                        ),
                    )
                    add(
                        SettingsSubgroupRow(
                            title = text(R.string.parity_setup_prompt),
                            subtitle = "",
                            icon = HermesIcon.Prompt,
                            onClick = { onOpenLocal("phone") },
                        ),
                    )
                    if (showCapabilities) {
                        add(
                            SettingsSubgroupRow(
                                title = text(R.string.parity_setup_capabilities),
                                subtitle = "",
                                icon = HermesIcon.Tool,
                                onClick = { onOpenLocal("capabilities") },
                            ),
                        )
                    }
                    if (onOpenModule != null) {
                        add(
                            SettingsSubgroupRow(
                                title = text(R.string.parity_setup_transfer),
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
                            title = text(R.string.parity_setup_providers),
                            subtitle = "",
                            icon = HermesIcon.Cloud,
                            onClick = { onOpenModule(ParityRoute.Providers) },
                        ),
                        SettingsSubgroupRow(
                            title = text(R.string.parity_setup_reasoning),
                            subtitle = "",
                            icon = HermesIcon.Spark,
                            onClick = { onOpenModule(ParityRoute.ModelAdvanced) },
                        ),
                        SettingsSubgroupRow(
                            title = text(R.string.parity_setup_local),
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
                            title = text(R.string.parity_setup_saved),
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
                            title = text(R.string.parity_setup_graph),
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
                                title = text(R.string.parity_setup_skills),
                                subtitle = "",
                                icon = HermesIcon.Skills,
                                onClick = { onOpenModule(ParityRoute.SkillCurator) },
                            ),
                        )
                        add(
                            SettingsSubgroupRow(
                                title = text(R.string.parity_setup_plugins),
                                subtitle = "",
                                icon = HermesIcon.Tool,
                                onClick = { onOpenModule(ParityRoute.Plugins) },
                            ),
                        )
                        add(
                            SettingsSubgroupRow(
                                title = text(R.string.parity_setup_external),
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
                            title = text(R.string.parity_setup_telegram),
                            subtitle = "",
                            icon = HermesIcon.Chat,
                            onClick = { onOpenModule(ParityRoute.TelegramQuickSetup) },
                        ),
                        SettingsSubgroupRow(
                            title = text(R.string.parity_setup_other_channels),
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
                                title = text(R.string.parity_setup_storage),
                                subtitle = "",
                                icon = HermesIcon.Storage,
                                onClick = { onOpenLocal("storage") },
                            ),
                        )
                    }
                    if (onOpenModule != null) {
                        add(
                            SettingsSubgroupRow(
                                title = text(R.string.parity_setup_diagnostics),
                                subtitle = "",
                                icon = HermesIcon.Review,
                                onClick = { onOpenModule(ParityRoute.SystemDiagnostics) },
                            ),
                        )
                        add(
                            SettingsSubgroupRow(
                                title = text(R.string.parity_setup_logs),
                                subtitle = "",
                                icon = HermesIcon.File,
                                onClick = { onOpenModule(ParityRoute.LogsViewer) },
                            ),
                        )
                        add(
                            SettingsSubgroupRow(
                                title = text(R.string.parity_setup_environment),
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
                title = text(R.string.parity_setup_appearance),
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
                title = text(R.string.parity_setup_chats),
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
                    title = text(R.string.parity_setup_archive),
                    iconRes = HermesIcon.Archive.drawableRes,
                    index = 2,
                    count = regularCount,
                    modifier = Modifier.testTag("manage-ConversationArchive"),
                    onClick = { selectGroup(ManagementGroup.ConversationArchive) },
                )
            }
            ProfileSettingsRow(
                title = text(R.string.parity_setup_voice),
                iconRes = HermesIcon.Speaker.drawableRes,
                index = if (archive) 3 else 2,
                count = regularCount,
                modifier = Modifier.testTag("manage-VoiceAndLanguage"),
                onClick = { selectGroup(ManagementGroup.VoiceAndLanguage) },
            )
            if (changeMode) {
                SettingsHomeRow(
                    title = text(R.string.parity_setup_mode),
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
            SettingsSectionHeader(stringResource(R.string.parity_setup_phone))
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
                        title = text(R.string.parity_setup_grants),
                        iconRes = HermesIcon.Shield.drawableRes,
                        index = 1,
                        count = group1Count,
                        modifier = Modifier.testTag("manage-PhoneCapabilities"),
                        onClick = { onOpenModule(ParityRoute.MobileGrants) },
                    )
                }
                ProfileSettingsRow(
                    title = text(R.string.parity_setup_screen),
                    iconRes = HermesIcon.Folder.drawableRes,
                    index = group1Count - 1,
                    count = group1Count,
                    onClick = { onOpenLocal("assist") },
                )
            }

            SettingsSectionHeader(stringResource(R.string.parity_setup_general))
            regularRows()
        } else {
            val minimalRows = 2 + (if (changeMode) 1 else 0) + (if (updates != null) 1 else 0)
            var rowIndex = 0
            SettingsSectionHeader(stringResource(R.string.parity_setup_common))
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
                        title = text(R.string.parity_setup_mode),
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
                    title = text(R.string.parity_setup_about),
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
                            title = text(R.string.parity_setup_assistants),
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
                                title = text(R.string.parity_setup_models),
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
                            title = text(R.string.parity_setup_memory),
                            subtitle = "",
                            icon = HermesIcon.Skills,
                            tag = "manage-MemoryAndSkills",
                            onClick = { selectGroup(ManagementGroup.MemoryAndSkills) },
                        ),
                    )
                    if (onOpenModule != null) {
                        add(
                            SettingsSubgroupRow(
                                title = text(R.string.parity_setup_channels),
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
            SettingsSectionHeader(stringResource(R.string.parity_setup_services))
            SettingsRows(regular)
            if (preset == InterfaceMode.Full && (showStorage || onOpenModule != null)) {
                ProfileSettingsRow(
                    title = text(R.string.parity_setup_system),
                    iconRes = HermesIcon.Settings.drawableRes,
                    modifier = Modifier.testTag("manage-SystemAndData"),
                    onClick = { selectGroup(ManagementGroup.SystemAndData) },
                )
            } else if (advancedGroups.isNotEmpty()) {
                ProfileSettingsRow(
                    title = stringResource(R.string.parity_setup_advanced),
                    supportingContent = {
                        SettingsDetailText(
                            text = advancedGroups.joinToString(separator) { resources.getString(it.titleRes) },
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
            SettingsSectionHeader(
                stringResource(
                    if (showUsageRow) R.string.parity_setup_help_usage else R.string.parity_setup_help_about,
                ),
            )
            SettingsSegmentedGroup {
                if (showUsageRow) {
                    ProfileSettingsRow(
                        title = text(R.string.parity_setup_usage),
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
                        title = stringResource(R.string.parity_start_guide),
                        iconRes = HermesIcon.Help.drawableRes,
                        index = footerIdx++,
                        count = footerRows.size,
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = { onOpenModule(ParityRoute.OnboardingReplay) },
                    )
                }
                SettingsHomeRow(
                    title = text(R.string.parity_setup_about),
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
                WorkspaceHeader(stringResource(R.string.parity_nav_settings), null, onBack, onSearch)
            } else {
                HermesPageTopBar(stringResource(R.string.parity_nav_settings), onBack)
            }
        }

        val detail: @Composable () -> Unit = {
            if (showingAdvanced) {
                ProfileSettingsLayout(
                    stringResource(R.string.parity_setup_advanced),
                    ::closeDetail,
                    scrollState = position.sectionScroll,
                ) {
                    advancedDetails.forEach { group ->
                        SettingsSectionHeader(stringResource(group.titleRes))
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
                ProfileSettingsLayout(
                    stringResource(R.string.parity_setup_general),
                    ::closeDetail,
                    scrollState = position.sectionScroll,
                ) {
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
        title = stringResource(group.titleRes),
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
            text = stringResource(R.string.parity_setup_search_hint),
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
    val resources = LocalResources.current
    val versionLabels =
        remember(target?.version, target?.code, appVersion, currentVersionCode, resources) {
            target?.let {
                resolveUpdateVersionLabels(
                    currentVersionName = appVersion,
                    currentVersionCode = currentVersionCode,
                    latestVersionName = it.version,
                    latestVersionCode = it.code,
                    resources = resources,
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

internal fun directoryTabs(
    query: String,
    context: Context,
): List<HomeTab> {
    val clean = CommandPaletteSearchEngine.normalizeText(query)
    val byLocale = resourcesByHermesLocale(context)
    return HomeTab.entries
        .map { tab -> DirectorySearchItem(tab, tab.titleRes, emptyList(), byLocale) { _, _ -> emptyList() } }
        .filter { it.matches(clean) }
        .map { it.item }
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
        title = stringResource(if (keyboardHelp) R.string.parity_setup_shortcuts else R.string.parity_setup_directory),
        onBack = onBack,
        action = {
            HermesIconButton(AppIconName.Search, stringResource(R.string.parity_setup_search), onOpenCommandPalette)
        },
    ) {
        val focus = LocalFocusManager.current
        CatalogSearchBar(
            query = search,
            onQueryChange = { search = it },
            placeholder = stringResource(R.string.parity_setup_find),
            inputModifier = Modifier.testTag("directory-search"),
            onSearch = { focus.clearFocus() },
        )
        val context = LocalContext.current
        val locale = LocalHermesLocale.current
        val tabs =
            remember(search, keyboardHelp, context) {
                if (keyboardHelp) emptyList() else directoryTabs(search, context)
            }
        val shortcuts = remember(search, context) { keyboardHelpBindings(search, context) }
        val matches =
            remember(search, locale, keyboardHelp, context) {
                if (keyboardHelp || search.isBlank()) {
                    emptyList()
                } else {
                    filterParityRouteCatalog(search, context, locale = locale)
                }
            }
        val localMatches =
            remember(search, locale, keyboardHelp, context) {
                if (keyboardHelp) emptyList() else filterLocalSettingsEntries(search, context, locale)
            }
        if (tabs.isEmpty() && matches.isEmpty() && localMatches.isEmpty() && shortcuts.isEmpty()) {
            Text(stringResource(R.string.parity_setup_not_found), color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { search = "" }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.parity_setup_clear_search))
            }
        }
        if (!canChangeTab && (tabs.isNotEmpty() || localMatches.isNotEmpty())) {
            Text(
                stringResource(R.string.parity_setup_schedule_busy),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        for (tab in tabs) {
            DirectoryRow(tab.localizedTitle(), tab.icon, tag = "index-${tab.name}", enabled = canChangeTab) { onNavigate(tab) }
        }
        for (match in matches) {
            val display = match.route.placement()
            val detail =
                if (match.route == ParityRoute.OnboardingReplay) {
                    stringResource(R.string.parity_setup_guide_hint)
                } else {
                    display.group?.let { stringResource(it.titleRes) }
                }
            DirectoryRow(stringResource(display.titleRes), display.icon, detail) { onOpenRoute(match.route) }
        }
        for (local in localMatches) {
            DirectoryRow(
                stringResource(local.titleRes),
                local.icon,
                stringResource(local.groupLabelRes),
                enabled = canChangeTab,
            ) {
                if (onOpenLocal != null) onOpenLocal(local.localPage) else onOpenCommandPalette()
            }
        }
        if (shortcuts.isNotEmpty()) {
            if (keyboardHelp || shortcuts.singleOrNull()?.chord?.matchesDisplayQuery(search) == true) {
                KeyboardHelp(shortcuts)
            } else {
                DirectoryRow(
                    stringResource(R.string.parity_setup_shortcuts),
                    HermesIcon.Keyboard,
                    expanded = showKeys,
                ) {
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
    val resources = LocalResources.current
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
                    binding.action.shortcutTitle(resources),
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
