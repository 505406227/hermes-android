package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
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
    val title: String,
    val subtitle: String,
    val groupLabel: String,
    val icon: HermesIcon,
    val keywords: List<String>,
)

internal val LOCAL_SETTINGS_SEARCH_ENTRIES: List<LocalSettingsSearchEntry> =
    listOf(
        LocalSettingsSearchEntry(
            localPage = "servers",
            title = "服务器与账号",
            subtitle = "切换本机或远程服务器与账号",
            groupLabel = "服务器与连接",
            icon = HermesIcon.Server,
            keywords = listOf("服务器", "本机", "切回手机", "添加服务器", "远程", "server", "切换"),
        ),
        LocalSettingsSearchEntry(
            localPage = "assist",
            title = "读屏与指定文件夹",
            subtitle = "手动读屏、填入回复、允许的文件夹",
            groupLabel = "手机控制与数据",
            icon = HermesIcon.Folder,
            keywords = listOf("读屏", "指定文件夹", "文件夹", "填入回复", "共享", "自动化", "允许操控手机", "无障碍", "代点屏幕"),
        ),
        LocalSettingsSearchEntry(
            localPage = "conversations",
            title = "聊天与提醒",
            subtitle = "发送行为、通知与批量清理",
            groupLabel = "常规设置",
            icon = HermesIcon.Chat,
            keywords = listOf("日常偏好", "聊天与提醒", "插话", "通知", "批量删除", "清空气泡", "会话", "消息", "提醒"),
        ),
        LocalSettingsSearchEntry(
            localPage = "voice",
            title = "朗读声音",
            subtitle = "音色、语速、停顿与试听",
            groupLabel = "声音与语言",
            icon = HermesIcon.Speaker,
            keywords = listOf("朗读声音", "没声音", "换声音", "tts", "语速", "音色", "语音", "声音"),
        ),
        LocalSettingsSearchEntry(
            localPage = "phone",
            title = "系统提示词",
            subtitle = "对话预设与手机阅读说明",
            groupLabel = "AI 助手",
            icon = HermesIcon.Prompt,
            keywords = listOf("系统提示词", "阅读说明", "提示词", "prompt"),
        ),
        LocalSettingsSearchEntry(
            localPage = "preset",
            title = "快捷设置",
            subtitle = "菜单布局 · 简洁、进阶、完整",
            groupLabel = "常规设置",
            icon = HermesIcon.Mode,
            keywords = InterfaceSearchTerms.preset + InterfaceSearchTerms.presetKeywords,
        ),
        LocalSettingsSearchEntry(
            localPage = "mode",
            title = "使用模式",
            subtitle = "在标准界面与极简私聊之间切换",
            groupLabel = "常规设置",
            icon = HermesIcon.Mode,
            keywords = listOf("界面精简模式", "极简", "标准", "使用模式", "精简"),
        ),
        LocalSettingsSearchEntry(
            localPage = "bot",
            title = "当前助手设置",
            subtitle = "名字、人设、默认模型",
            groupLabel = "AI 助手",
            icon = HermesIcon.Account,
            keywords = listOf("ai 助手", "当前助手", "助手设置", "人设", "名字", "bot"),
        ),
        LocalSettingsSearchEntry(
            localPage = "bots",
            title = "管理多个助手",
            subtitle = "新建、切换与查看全部助手",
            groupLabel = "AI 助手",
            icon = HermesIcon.Bot,
            keywords = listOf("新建助手", "多个助手", "切换助手", "助手管理", "bot"),
        ),
        LocalSettingsSearchEntry(
            localPage = "capabilities",
            title = "助手能干什么",
            subtitle = "查看已开启的能力",
            groupLabel = "AI 助手",
            icon = HermesIcon.Tool,
            keywords = listOf("助手能干什么", "能力", "工具", "权限"),
        ),
        LocalSettingsSearchEntry(
            localPage = "storage",
            title = "数据与存储",
            subtitle = "缓存、清理空间与数据导出",
            groupLabel = "系统与数据",
            icon = HermesIcon.Storage,
            keywords = listOf("存储", "缓存", "清理空间", "占空间", "数据导出", "storage"),
        ),
        LocalSettingsSearchEntry(
            localPage = "about",
            title = "关于 Hermes",
            subtitle = "版本信息、项目缘起与开源许可",
            groupLabel = "帮助与关于",
            icon = HermesIcon.Info,
            keywords = listOf("费用、系统与关于", "关于", "版本", "许可", "缘起", "about", "开源"),
        ),
    ) +
        SettingsSectionLink.entries.map { section ->
            LocalSettingsSearchEntry(
                localPage = section.page,
                title = section.title,
                subtitle = section.summary,
                groupLabel = "设置",
                icon = HermesIcon.Settings,
                keywords = listOf(section.english),
            )
        }

internal fun filterLocalSettingsEntries(query: String): List<LocalSettingsSearchEntry> {
    val clean = query.trim().lowercase()
    if (clean.isEmpty()) return emptyList()
    val matches =
        LOCAL_SETTINGS_SEARCH_ENTRIES.filter { entry ->
            entry.title.lowercase().contains(clean) ||
                entry.subtitle.lowercase().contains(clean) ||
                entry.groupLabel.lowercase().contains(clean) ||
                entry.keywords.any { it.lowercase().contains(clean) }
        }
    return matches.sortedByDescending { it.title.equals(clean, ignoreCase = true) }
}

internal fun filterParityRouteCatalog(
    query: String,
    group: ParityRouteGroup? = null,
): List<ParityRouteCatalogEntry> {
    val clean = query.trim().lowercase()
    val entries =
        if (PARITY_ROUTE_CATALOG.any { it.route is ParityRoute.BotDistribution }) {
            PARITY_ROUTE_CATALOG
        } else {
            PARITY_ROUTE_CATALOG + BOT_DISTRIBUTION_FALLBACK_ENTRY
        }
    return entries.filter { entry ->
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

internal data class ModulePlacement(
    val title: String,
    val icon: HermesIcon,
    val group: ManagementGroup? = null,
)

/** One placement for each real screen. A screen can also be opened from the object it acts on. */
internal fun ParityRoute.placement(): ModulePlacement =
    when (this) {
        ParityRoute.AccountPlan -> ModulePlacement("Nous 账号与套餐", HermesIcon.Account, ManagementGroup.ServersAndConnections)
        ParityRoute.GatewayConnections -> ModulePlacement("远程连接与 SSH", HermesIcon.Cloud, ManagementGroup.ServersAndConnections)
        ParityRoute.MobileGrants -> ModulePlacement("手机数据权限", HermesIcon.Shield, ManagementGroup.PhoneCapabilities)
        ParityRoute.ThemeGallery -> ModulePlacement("外观与主题", HermesIcon.Palette, ManagementGroup.AppearanceAndReading)
        ParityRoute.Analytics -> ModulePlacement("用量与费用", HermesIcon.Chart, ManagementGroup.Usage)
        ParityRoute.LanguageSettings -> ModulePlacement("界面语言与排版", HermesIcon.Translate, ManagementGroup.VoiceAndLanguage)
        ParityRoute.AutoArchive -> ModulePlacement("自动归档", HermesIcon.Clock, ManagementGroup.ConversationArchive)
        is ParityRoute.BotDistribution -> ModulePlacement("备份与分享助手", HermesIcon.Share, ManagementGroup.Assistants)
        ParityRoute.Providers -> ModulePlacement("AI 服务商与密钥", HermesIcon.Cloud, ManagementGroup.Models)
        ParityRoute.ModelAdvanced -> ModulePlacement("思考深度与备用模型", HermesIcon.Spark, ManagementGroup.Models)
        ParityRoute.LocalModels -> ModulePlacement("本机运行模型 (llama.cpp)", HermesIcon.Phone, ManagementGroup.Models)
        ParityRoute.MemoryEditor -> ModulePlacement("AI 记住关于我的事", HermesIcon.Edit, ManagementGroup.MemoryAndSkills)
        ParityRoute.StarMap -> ModulePlacement("记忆关系图", HermesIcon.Spark, ManagementGroup.MemoryAndSkills)
        ParityRoute.SkillCurator -> ModulePlacement("安装和管理技能", HermesIcon.Skills, ManagementGroup.MemoryAndSkills)
        ParityRoute.Plugins -> ModulePlacement("扩展工具与插件", HermesIcon.Tool, ManagementGroup.MemoryAndSkills)
        ParityRoute.HostedConnectors -> ModulePlacement("授权第三方账号", HermesIcon.Mcp, ManagementGroup.MemoryAndSkills)
        ParityRoute.TelegramQuickSetup -> ModulePlacement("绑定 Telegram", HermesIcon.Chat, ManagementGroup.Channels)
        ParityRoute.MessagingChannels -> ModulePlacement("管理其他聊天软件", HermesIcon.Comment, ManagementGroup.Channels)
        ParityRoute.SystemDiagnostics -> ModulePlacement("系统健康诊断", HermesIcon.Review, ManagementGroup.SystemAndData)
        ParityRoute.LogsViewer -> ModulePlacement("运行日志", HermesIcon.File, ManagementGroup.SystemAndData)
        is ParityRoute.VaultAndConfig -> ModulePlacement("高级环境配置", HermesIcon.Lock, ManagementGroup.SystemAndData)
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
    val currentAppearance = LocalHermesAppearance.current
    val baseAppearance =
        appearanceSummary.ifBlank { "${currentAppearance.displayName} · ${currentAppearance.themeMode.label}" }
    val resolvedAppearance =
        if (baseAppearance.contains("字号")) baseAppearance else "$baseAppearance · 字号"
    val resolvedConversationSubtitle =
        if (conversationSummary.isNotBlank()) {
            "$conversationSummary · 通知与批量清理"
        } else {
            "通知与批量清理"
        }
    val updates = rememberAppUpdates()
    val updateState = updates?.state?.collectAsState()?.value

    fun subgroupRows(group: ManagementGroup): List<SettingsSubgroupRow> =
        when (group) {
            ManagementGroup.VoiceAndLanguage ->
                buildList {
                    add(
                        SettingsSubgroupRow(
                            title = "朗读声音",
                            subtitle = "音色、语速、停顿与试听",
                            icon = HermesIcon.Speaker,
                            onClick = { onOpenLocal("voice") },
                        ),
                    )
                    if (onOpenModule != null) {
                        add(
                            SettingsSubgroupRow(
                                title = "界面语言与排版",
                                subtitle = "简体中文、English、文字方向",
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
                                title = "自动归档",
                                subtitle = "按会话闲置天数自动整理",
                                icon = HermesIcon.Clock,
                                onClick = { onOpenModule(ParityRoute.AutoArchive) },
                            ),
                        )
                    }
                    if (onOpenArchive != null) {
                        add(
                            SettingsSubgroupRow(
                                title = "已归档",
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
                            title = "当前助手设置",
                            subtitle = "名字、人设、默认模型",
                            icon = HermesIcon.Account,
                            trailing = profile,
                            onClick = { onOpenLocal("bot") },
                        ),
                    )
                    add(
                        SettingsSubgroupRow(
                            title = "管理多个助手",
                            subtitle = "新建、切换与查看全部助手",
                            icon = HermesIcon.Bot,
                            onClick = { onOpenLocal("bots") },
                        ),
                    )
                    add(
                        SettingsSubgroupRow(
                            title = "系统提示词",
                            subtitle = "对话预设与手机阅读说明",
                            icon = HermesIcon.Prompt,
                            onClick = { onOpenLocal("phone") },
                        ),
                    )
                    if (showCapabilities) {
                        add(
                            SettingsSubgroupRow(
                                title = "助手能干什么",
                                subtitle = "查看已开启的能力",
                                icon = HermesIcon.Tool,
                                onClick = { onOpenLocal("capabilities") },
                            ),
                        )
                    }
                    if (onOpenModule != null) {
                        add(
                            SettingsSubgroupRow(
                                title = "备份与分享助手",
                                subtitle = "导出或导入助手配置包",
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
                            title = "AI 服务商与密钥",
                            subtitle = "DeepSeek、OpenAI、自定义接口与密钥",
                            icon = HermesIcon.Cloud,
                            onClick = { onOpenModule(ParityRoute.Providers) },
                        ),
                        SettingsSubgroupRow(
                            title = "思考深度与备用模型",
                            subtitle = "深度思考、快速模式与自动切换",
                            icon = HermesIcon.Spark,
                            onClick = { onOpenModule(ParityRoute.ModelAdvanced) },
                        ),
                        SettingsSubgroupRow(
                            title = "本机运行模型 (llama.cpp)",
                            subtitle = "硬件检测与离线模型下载",
                            icon = HermesIcon.Phone,
                            onClick = { onOpenModule(ParityRoute.LocalModels) },
                        ),
                    )
                }
            ManagementGroup.MemoryAndSkills ->
                buildList {
                    add(
                        SettingsSubgroupRow(
                            title = "AI 记住关于我的事",
                            subtitle = "查看、修改或删除记住的习惯",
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
                            title = "记忆关系图",
                            subtitle = "可视化浏览学到的知识点",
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
                                title = "安装和管理技能",
                                subtitle = "浏览、安装、审计与编辑技能",
                                icon = HermesIcon.Skills,
                                onClick = { onOpenModule(ParityRoute.SkillCurator) },
                            ),
                        )
                        add(
                            SettingsSubgroupRow(
                                title = "扩展工具与插件",
                                subtitle = "安装与启停工具集和扩展服务",
                                icon = HermesIcon.Tool,
                                onClick = { onOpenModule(ParityRoute.Plugins) },
                            ),
                        )
                        add(
                            SettingsSubgroupRow(
                                title = "授权第三方账号",
                                subtitle = "连接 GitHub、Google、Notion 等",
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
                            title = "绑定 Telegram",
                            subtitle = "扫码快速连接 Telegram",
                            icon = HermesIcon.Chat,
                            onClick = { onOpenModule(ParityRoute.TelegramQuickSetup) },
                        ),
                        SettingsSubgroupRow(
                            title = "管理其他聊天软件",
                            subtitle = "WhatsApp、Slack、Discord 等",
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
                                title = "数据与存储",
                                subtitle = "缓存、清理空间与数据导出",
                                icon = HermesIcon.Storage,
                                onClick = { onOpenLocal("storage") },
                            ),
                        )
                    }
                    if (onOpenModule != null) {
                        add(
                            SettingsSubgroupRow(
                                title = "系统健康诊断",
                                subtitle = "服务启停、健康检查与备份恢复",
                                icon = HermesIcon.Review,
                                onClick = { onOpenModule(ParityRoute.SystemDiagnostics) },
                            ),
                        )
                        add(
                            SettingsSubgroupRow(
                                title = "运行日志",
                                subtitle = "实时脱敏日志与问题排查",
                                icon = HermesIcon.File,
                                onClick = { onOpenModule(ParityRoute.LogsViewer) },
                            ),
                        )
                        add(
                            SettingsSubgroupRow(
                                title = "高级环境配置",
                                subtitle = "环境变量、配置文件与外部通知",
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
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(0.dp),
                    ) {
                        status()
                        Text(
                            text = " · 切换本机或远程",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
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
                title = "外观与主题",
                value = resolvedAppearance,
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
                title = "聊天与提醒",
                value = resolvedConversationSubtitle,
                iconRes = HermesIcon.Chat.drawableRes,
                index = 1,
                count = regularCount,
                onClick = { onOpenLocal("conversations") },
            )
            if (archive) {
                ProfileSettingsRow(
                    title = "会话归档",
                    value = subgroupRows(ManagementGroup.ConversationArchive).joinToString("、") { it.title },
                    iconRes = HermesIcon.Archive.drawableRes,
                    index = 2,
                    count = regularCount,
                    modifier = Modifier.testTag("manage-ConversationArchive"),
                    onClick = { selectGroup(ManagementGroup.ConversationArchive) },
                )
            }
            ProfileSettingsRow(
                title = "声音与语言",
                value = "朗读声音、界面语言与排版",
                iconRes = HermesIcon.Speaker.drawableRes,
                index = if (archive) 3 else 2,
                count = regularCount,
                modifier = Modifier.testTag("manage-VoiceAndLanguage"),
                onClick = { selectGroup(ManagementGroup.VoiceAndLanguage) },
            )
            if (changeMode) {
                ProfileSettingsRow(
                    title = "使用模式",
                    value = "标准界面或极简私聊",
                    iconRes = HermesIcon.PanelsVertical.drawableRes,
                    index = regularCount - 1,
                    count = regularCount,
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
            SettingsSectionHeader("手机控制与数据")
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
                        title = "手机数据权限",
                        value = "日历、提醒、通讯录、定位、健康",
                        iconRes = HermesIcon.Shield.drawableRes,
                        index = 1,
                        count = group1Count,
                        modifier = Modifier.testTag("manage-PhoneCapabilities"),
                        onClick = { onOpenModule(ParityRoute.MobileGrants) },
                    )
                }
                ProfileSettingsRow(
                    title = "读屏与指定文件夹",
                    value = "手动读屏、填入回复、允许的文件夹",
                    iconRes = HermesIcon.Folder.drawableRes,
                    index = group1Count - 1,
                    count = group1Count,
                    onClick = { onOpenLocal("assist") },
                )
            }

            SettingsSectionHeader("常规设置")
            regularRows()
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

    val bottomGroupsContent: @Composable (Boolean) -> Unit = { showTrailingMeta ->
        if (standard) {
            val assistantEntries =
                buildList {
                    add(
                        SettingsSubgroupRow(
                            title = "AI 助手",
                            subtitle = "当前助手、系统提示词、能力与备份",
                            icon = HermesIcon.Bot,
                            trailing = if (showTrailingMeta) profile else "",
                            tag = "manage-Assistants",
                            onClick = { selectGroup(ManagementGroup.Assistants) },
                        ),
                    )
                    if (onOpenModule != null) {
                        add(
                            SettingsSubgroupRow(
                                title = "模型与密钥",
                                subtitle = "DeepSeek、OpenAI、填密钥、思考深度",
                                icon = HermesIcon.Cloud,
                                trailing = if (showTrailingMeta) modelSummary else "",
                                tag = "manage-Models",
                                onClick = { selectGroup(ManagementGroup.Models) },
                            ),
                        )
                    }
                    add(
                        SettingsSubgroupRow(
                            title = "记忆与技能",
                            subtitle = "记住的习惯、技能、插件、外部账号",
                            icon = HermesIcon.Skills,
                            tag = "manage-MemoryAndSkills",
                            onClick = { selectGroup(ManagementGroup.MemoryAndSkills) },
                        ),
                    )
                    if (onOpenModule != null) {
                        add(
                            SettingsSubgroupRow(
                                title = "接入聊天软件",
                                subtitle = "Telegram、WhatsApp、Slack 等",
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
            SettingsSectionHeader("助手与模型")
            SettingsRows(regular)
            if (preset == InterfaceMode.Full && (showStorage || onOpenModule != null)) {
                ProfileSettingsRow(
                    title = "系统与数据",
                    value = subgroupRows(ManagementGroup.SystemAndData).joinToString("、") { it.title },
                    iconRes = HermesIcon.Settings.drawableRes,
                    modifier = Modifier.testTag("manage-SystemAndData"),
                    onClick = { selectGroup(ManagementGroup.SystemAndData) },
                )
            } else if (advancedGroups.isNotEmpty()) {
                ProfileSettingsRow(
                    title = "高级设置",
                    value = advancedGroups.joinToString("、") { it.label },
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
            SettingsSectionHeader(if (showUsageRow) "用量与帮助" else "帮助与关于")
            SettingsSegmentedGroup {
                if (showUsageRow) {
                    ProfileSettingsRow(
                        title = "用量与费用",
                        value = "花销、额度消耗、会话统计",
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
                ) {
                    if (updates != null) showUpdateSheet = true else onOpenLocal("about")
                }
                if (onOpenModule != null) {
                    ProfileSettingsRow(
                        title = "使用指南",
                        iconRes = HermesIcon.Help.drawableRes,
                        index = footerIdx++,
                        count = footerRows.size,
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = { onOpenModule(ParityRoute.OnboardingReplay) },
                    )
                }
                ProfileSettingsRow(
                    title = "关于 Hermes",
                    iconRes = HermesIcon.Info.drawableRes,
                    index = footerIdx,
                    count = footerRows.size,
                    supportingContent = { SettingsDetailText("v$appVersion") },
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
                WorkspaceHeader("设置", null, onBack, onSearch)
            } else {
                HermesPageTopBar("设置", onBack)
            }
        }

        val detail: @Composable () -> Unit = {
            if (showingAdvanced) {
                ProfileSettingsLayout("高级设置", ::closeDetail, scrollState = position.sectionScroll) {
                    advancedDetails.forEach { group ->
                        SettingsSectionHeader(group.label)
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
                ProfileSettingsLayout("常规设置", ::closeDetail, scrollState = position.sectionScroll) {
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
        title = group.label,
        onBack = onBack,
        scrollState = scroll,
    ) {
        SettingsRows(rows)
    }
}

@Composable
private fun SettingsDetailText(text: String) {
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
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
                supportingContent = {
                    if (row.subtitle.isNotBlank()) SettingsDetailText(row.subtitle)
                    if (row.trailing.isNotBlank()) SettingsDetailText(row.trailing)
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
            text = "搜索设置、密钥、声音、账单、日志…",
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
        iconRes = HermesIcon.Download.drawableRes,
        index = index,
        count = count,
        supportingContent = {
            SettingsDetailText("v$appVersion")
            if (badge != null) HermesTonalBadge(text = badge, tone = HermesBadgeTone.Primary)
        },
        modifier = Modifier.heightIn(min = 48.dp).testTag("manage-updates"),
        onClick = onClick,
    )
}

@Composable
internal fun WorkspaceIndex(
    keyboardHelp: Boolean,
    onOpenRoute: (ParityRoute) -> Unit,
    onOpenCommandPalette: () -> Unit,
    onBack: () -> Unit,
    onNavigate: (HomeTab) -> Unit,
    onOpenLocal: ((String) -> Unit)? = null,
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
        val focus = LocalFocusManager.current
        CatalogSearchBar(
            query = search,
            onQueryChange = { search = it },
            placeholder = "查找功能",
            inputModifier = Modifier.testTag("directory-search"),
            onSearch = { focus.clearFocus() },
        )
        if (search.isBlank()) {
            for (tab in HomeTab.entries) {
                DirectoryRow(tab.label, tab.icon, tag = "index-${tab.name}") { onNavigate(tab) }
            }
            DirectoryRow("键盘快捷键", HermesIcon.Keyboard, expanded = showKeys) { showKeys = !showKeys }
            if (showKeys) KeyboardHelp()
        } else {
            val matches = filterParityRouteCatalog(search)
            val localMatches = filterLocalSettingsEntries(search)
            if (matches.isEmpty() && localMatches.isEmpty()) {
                Text("没有找到相关功能。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { search = "" }, modifier = Modifier.heightIn(min = 48.dp)) { Text("清除搜索") }
            } else {
                for (match in matches) {
                    val display = match.route.placement()
                    DirectoryRow(display.title, display.icon, display.group?.label) { onOpenRoute(match.route) }
                }
                for (local in localMatches) {
                    DirectoryRow(local.title, local.icon, local.groupLabel) {
                        if (onOpenLocal != null) onOpenLocal(local.localPage) else onOpenCommandPalette()
                    }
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
