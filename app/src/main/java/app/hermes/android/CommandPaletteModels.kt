package app.hermes.android

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable

/**
 * Unified categories for Section G (Global Search & Command Palette).
 * Covers all 17 entity and action domains required for desktop-to-mobile parity.
 */
internal enum class CommandPaletteCategory(
    val labelZh: String,
    val labelEn: String,
    val icon: AppIconName,
    val defaultPriority: Int,
) {
    ACTIVE_RUN("当前动作", "Active Run", AppIconName.Bolt, 100),
    QUICK_COMMAND("快捷命令", "Commands", AppIconName.Terminal, 92),
    SESSION("会话", "Sessions", AppIconName.Comment, 88),
    MESSAGE("消息", "Messages", AppIconName.Search, 82),
    MODEL("模型", "Models", AppIconName.Sparkle, 86),
    PROVIDER("提供商", "Providers", AppIconName.Cloud, 84),
    SETTING("设置", "Settings", AppIconName.Settings, 85),
    SYSTEM_ACTION("系统操作", "Actions", AppIconName.Play, 84),
    AGENT("Agent", "Agents", AppIconName.Robot, 80),
    WORKGROUP("工作组", "Workgroups", AppIconName.Group, 78),
    PROJECT("项目", "Projects", AppIconName.Kanban, 76),
    ARTIFACT("成果", "Artifacts", AppIconName.Doc, 75),
    FILE("文件", "Files", AppIconName.Library, 74),
    SKILL("Skills", "Skills", AppIconName.Star, 72),
    TOOL("工具", "Tools", AppIconName.Tool, 71),
    PLUGIN("插件", "Plugins", AppIconName.Shield, 70),
    SCHEDULED_TASK("定时任务", "Scheduled", AppIconName.Cron, 73),
}

/**
 * Controls whether tapping a palette item navigates, executes immediately, or requires explicit
 * user confirmation for state-mutating / high-impact operations.
 */
internal enum class CommandPaletteExecutionSafety {
    NAVIGATE_ONLY,
    DIRECT_SAFE,
    CONFIRM_REQUIRED,
}

internal enum class CommandPaletteModelScope(
    val labelZh: String,
    val labelEn: String,
) {
    CURRENT_SESSION("当前会话模型", "Current Session Model"),
    GLOBAL_DEFAULT("默认模型", "Default Model"),
    SUBAGENT("子代理模型", "Subagent Model"),
    AUXILIARY("辅助模型", "Auxiliary Model"),
}

/**
 * Concrete settings subpage routes for direct deep navigation from the command palette.
 */
internal enum class CommandPaletteSettingRoute(
    val titleZh: String,
    val titleEn: String,
    val consolidatedSection: ConsolidatedSettingsSection? = null,
) {
    ACCOUNT_AND_PLAN("账号与套餐", "Account & Plan", ConsolidatedSettingsSection.SERVER_ACCOUNT),
    BALANCE_AND_QUOTA("余额与额度", "Balance & Quota", ConsolidatedSettingsSection.SERVER_ACCOUNT),
    USAGE_AND_STATS("用量与统计", "Usage & Stats", ConsolidatedSettingsSection.BOT_AND_CAPABILITIES),
    SERVERS_AND_CONNECTIONS("连接与服务器", "Servers & Connections", ConsolidatedSettingsSection.SERVER_ACCOUNT),
    AGENT_MANAGEMENT("Agent 管理", "Agent Management", ConsolidatedSettingsSection.MANAGED_PROFILE),
    CURRENT_MODEL("当前模型", "Current Model", ConsolidatedSettingsSection.BOT_AND_CAPABILITIES),
    DEFAULT_MODEL("默认模型", "Default Model", ConsolidatedSettingsSection.BOT_AND_CAPABILITIES),
    PROVIDERS("模型提供商", "Model Providers", ConsolidatedSettingsSection.BOT_AND_CAPABILITIES),
    SUBAGENT_MODELS("子代理模型", "Subagent Models", ConsolidatedSettingsSection.BOT_AND_CAPABILITIES),
    AUXILIARY_MODELS("辅助模型", "Auxiliary Models", ConsolidatedSettingsSection.BOT_AND_CAPABILITIES),
    MEMORY_AND_KNOWLEDGE("记忆与知识", "Memory & Knowledge", ConsolidatedSettingsSection.BOT_AND_CAPABILITIES),
    CAPABILITIES_SKILLS("Skills 技能管理", "Skills Management", ConsolidatedSettingsSection.BOT_AND_CAPABILITIES),
    CAPABILITIES_MCP("MCP 服务管理", "MCP Servers", ConsolidatedSettingsSection.BOT_AND_CAPABILITIES),
    CAPABILITIES_TOOLS("工具与权限", "Tools & Toolsets", ConsolidatedSettingsSection.BOT_AND_CAPABILITIES),
    CAPABILITIES_PLUGINS("插件与连接器", "Plugins & Connectors", ConsolidatedSettingsSection.BOT_AND_CAPABILITIES),
    MESSAGING_CHANNELS("消息渠道", "Messaging Channels", ConsolidatedSettingsSection.BOT_AND_CAPABILITIES),
    APPEARANCE_AND_THEME("外观与主题", "Appearance & Theme", ConsolidatedSettingsSection.APPEARANCE),
    VOICE_AND_SPEECH("语音与朗读", "Voice & Speech", ConsolidatedSettingsSection.VOICE_AND_LISTENING),
    PHONE_AND_CONNECTOR("手机能力与连接器", "Phone & Connector", ConsolidatedSettingsSection.PHONE_EXPERIENCE),
    NOTIFICATIONS_AND_RELAY("通知与中继", "Notifications & Relay", ConsolidatedSettingsSection.PHONE_EXPERIENCE),
    SESSION_MAINTENANCE_AND_AUTO_ARCHIVE(
        "会话整理与自动归档",
        "Session Maintenance & Auto-Archive",
        ConsolidatedSettingsSection.SESSION_MAINTENANCE,
    ),
    STORAGE_USAGE(
        "存储空间占用",
        "Storage Usage",
        ConsolidatedSettingsSection.SESSION_MAINTENANCE,
    ),
    DEVELOPER_GIT_WORKTREE("Git 与 Worktree", "Git & Worktree"),
    DEVELOPER_TERMINAL("内置终端", "Built-in Terminal"),
    DEVELOPER_WEBHOOKS("Webhooks", "Webhooks"),
    SYSTEM_STATUS("系统状态", "System Status"),
    SYSTEM_LOGS("运行日志", "Logs"),
    SYSTEM_DOCTOR("健康检查 Doctor", "Run Doctor"),
    SYSTEM_SECURITY_AUDIT("安全审计", "Security Audit"),
    SYSTEM_BACKUP_AND_EXPORT("备份与恢复", "Backup & Restore"),
    SYSTEM_DEBUG_SHARE("调试反馈共享", "Debug Share"),
    ABOUT_AND_UPDATES("关于与更新", "About & Updates"),
    USAGE_GUIDE("使用指南", "User Guide"),
    INTERFACE_PRESET("快捷设置", "Quick Settings", ConsolidatedSettingsSection.APPEARANCE),
}

/** The feature directory and command palette should resolve the same words to the same destinations. */
internal object InterfaceSearchTerms {
    val presetLabelResIds: List<Int> =
        listOf(
            R.string.parity_preset_quick,
            R.string.parity_preset_layout,
        )

    val presetKeywordResIds: List<Int> =
        listOf(
            R.string.parity_preset_simple,
            R.string.parity_preset_advanced,
            R.string.parity_preset_full,
        )

    val guideLabelResIds: List<Int> =
        listOf(
            R.string.parity_start_guide,
            R.string.parity_start_review_tips,
            R.string.parity_start_intro,
        )

    fun resolveLabels(
        context: Context,
        @StringRes resIds: List<Int>,
    ): List<String> =
        HermesLocale.explicitLocales
            .flatMap { locale ->
                val localized = context.forHermesLocale(locale).resources
                resIds.map(localized::getString)
            }.distinct()

    fun preset(context: Context): List<String> = preset + resolveLabels(context, presetLabelResIds)

    fun presetKeywords(context: Context): List<String> = presetKeywords + resolveLabels(context, presetKeywordResIds)

    fun guide(context: Context): List<String> = guide + resolveLabels(context, guideLabelResIds)

    val preset =
        listOf(
            "菜单布局",
            "会话菜单",
            "界面预设",
            "会话右上角菜单",
            "会话内的右上角菜单",
            "会话内右上角菜单",
            "右上角菜单",
            "聊天菜单",
            "新手模式",
            "简洁模式",
            "进阶模式",
            "完整模式",
            "新手设置",
            "入门设置",
            "进阶设置",
            "完整设置",
            "完整功能设置",
            "新手布局",
            "简洁布局",
            "进阶布局",
            "完整布局",
            "完整菜单",
            "beginner settings",
            "simple layout",
            "advanced layout",
            "full layout",
            "full menu",
            "إعدادات المبتدئين",
            "تخطيط مبسط",
            "تخطيط متقدم",
            "القائمة الكاملة",
            "quick settings",
            "menu layout",
            "interface preset",
            "preset",
            "kjsz",
        )
    val presetKeywords =
        listOf(
            "新手",
            "入门",
            "简洁",
            "进阶",
            "完整",
            "完整功能",
            "常规设置",
            "高级设置",
            "beginner",
            "advanced",
            "full",
        )
    val guide =
        listOf(
            "新手教程",
            "首次进入教程",
            "首进入教程",
            "首次使用教程",
            "新手引导",
            "首次使用",
            "入门指南",
            "第一次使用",
            "新手指南",
            "重看操作提示",
            "引导",
            "手势",
            "版本说明",
            "重看",
            "教程",
            "使用指南",
            "使用帮助",
            "onboarding",
            "guide",
            "tips",
            "help",
            "getting started",
            "tutorial",
            "user guide",
        )
}

internal enum class CommandPaletteSystemAction(
    val titleZh: String,
    val titleEn: String,
    val safety: CommandPaletteExecutionSafety,
    val confirmationMessage: String? = null,
) {
    NEW_CHAT("新建对话", "New Chat", CommandPaletteExecutionSafety.DIRECT_SAFE),
    EXPORT_SESSION("导出会话", "Export Session", CommandPaletteExecutionSafety.DIRECT_SAFE),
    EXPORT_AGENT("导出 Agent", "Export Agent", CommandPaletteExecutionSafety.DIRECT_SAFE),
    EXPORT_MEMORY("导出记忆", "Export Memory", CommandPaletteExecutionSafety.DIRECT_SAFE),
    EXPORT_THEME("导出主题", "Export Theme", CommandPaletteExecutionSafety.DIRECT_SAFE),
    CREATE_BACKUP(
        "创建系统备份",
        "Create Backup",
        CommandPaletteExecutionSafety.CONFIRM_REQUIRED,
        "备份可能包含个人数据。请在备份页核对选项后再创建。",
    ),
    RESTORE_BACKUP(
        "从备份恢复",
        "Restore Backup",
        CommandPaletteExecutionSafety.CONFIRM_REQUIRED,
        "从备份恢复会覆盖对应配置，确认打开恢复流程吗？",
    ),
    IMPORT_AGENT("导入 Agent", "Import Agent", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    IMPORT_THEME("导入主题", "Import Theme", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    RUN_DOCTOR("运行诊断 Doctor", "Run Doctor", CommandPaletteExecutionSafety.DIRECT_SAFE),
    RUN_SECURITY_AUDIT("运行安全检查", "Run Security Audit", CommandPaletteExecutionSafety.DIRECT_SAFE),
    OPEN_LOGS("打开运行日志", "Open Logs", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    OPEN_DEBUG_SHARE("打开调试分享", "Open Debug Share", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    RESTART_HERMES(
        "重启 Hermes 服务",
        "Restart Hermes",
        CommandPaletteExecutionSafety.CONFIRM_REQUIRED,
        "重启可能中断正在运行的任务。请在服务控制中核对后再重启。",
    ),
    RECONNECT_SERVER("重新连接服务器", "Reconnect Server", CommandPaletteExecutionSafety.DIRECT_SAFE),
    SWITCH_SERVER("切换服务器", "Switch Server", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    OPEN_MODEL_PICKER("切换当前模型", "Switch Current Model", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    OPEN_PLAN_AND_QUOTA("查看余额与套餐额度", "Open Plan & Quota", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    OPEN_USAGE_STATS("查看模型用量与费用", "Open Usage & Cost", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    OPEN_INBOX("打开定时收件箱", "Open Routines Inbox", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    OPEN_COMMAND_CENTER("打开多代理指挥中心", "Open Command Center", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    OPEN_ARTIFACTS_LIBRARY("打开成果库", "Open Artifacts Library", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    OPEN_SCHEDULED_TASKS("打开定时任务", "Open Scheduled Tasks", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    CHECK_UPDATES("检查应用更新", "Check Updates", CommandPaletteExecutionSafety.DIRECT_SAFE),
}

internal enum class CommandPaletteActiveRunAction(
    val titleZh: String,
    val titleEn: String,
    val safety: CommandPaletteExecutionSafety,
    val confirmationMessage: String? = null,
) {
    STOP_CURRENT_TURN(
        "停止本轮回复",
        "Stop Current Turn",
        CommandPaletteExecutionSafety.CONFIRM_REQUIRED,
        "手机将暂停后续发送。已执行的操作不会撤销。",
    ),
    STOP_ENTIRE_TASK(
        "选择停止范围",
        "Choose What to Stop",
        CommandPaletteExecutionSafety.NAVIGATE_ONLY,
    ),
    OPEN_QUEUE("管理发送队列", "Open Send Queue", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    STEER_ACTIVE_RUN("向本轮插话", "Steer Active Run", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    INSPECT_SUBAGENTS("查看运行中子代理", "Inspect Subagents", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    REVIEW_PENDING_APPROVAL("处理待审批请求", "Review Pending Approval", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    REVIEW_PENDING_CLARIFICATION("回答待澄清问题", "Answer Clarification", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
    INSPECT_ERROR_RECOVERY("查看当前错误与恢复", "Inspect Error Recovery", CommandPaletteExecutionSafety.NAVIGATE_ONLY),
}

internal enum class SettingsSectionLink(
    val page: String,
    val title: String,
    val english: String,
    val summary: String,
) {
    General("general", "常规设置", "General Settings", "外观、聊天与提醒、会话归档、声音与语言"),
    Advanced("advanced", "高级设置", "Advanced Settings", "接入聊天软件、系统与数据等"),
}

/**
 * Exhaustive typed dispatch targets so wiring layers can route every palette hit directly without
 * string parsing.
 */
@Immutable
internal sealed interface CommandPaletteTarget {
    data class OpenSession(
        val sessionId: String,
        val profileId: String? = null,
        val serverOrigin: String? = null,
    ) : CommandPaletteTarget

    data class JumpToMessage(
        val sessionId: String,
        val messageId: String,
        val profileId: String? = null,
        val serverOrigin: String? = null,
    ) : CommandPaletteTarget

    data class SelectAgent(
        val profileId: String,
        val serverOrigin: String? = null,
    ) : CommandPaletteTarget

    data class OpenWorkgroup(
        val workgroupId: String,
        val serverOrigin: String? = null,
    ) : CommandPaletteTarget

    data class OpenProject(
        val projectId: String,
        val serverOrigin: String? = null,
    ) : CommandPaletteTarget

    data class OpenArtifact(
        val artifactId: String,
        val profileId: String? = null,
        val serverOrigin: String? = null,
    ) : CommandPaletteTarget

    data class OpenFile(
        val path: String,
        val projectId: String? = null,
        val sessionId: String? = null,
        val profileId: String? = null,
        val serverOrigin: String? = null,
    ) : CommandPaletteTarget

    data class OpenSkill(
        val skillId: String,
        val profileId: String? = null,
    ) : CommandPaletteTarget

    data class OpenTool(
        val toolName: String,
        val toolsetOrServer: String? = null,
        val profileId: String? = null,
    ) : CommandPaletteTarget

    data class OpenPlugin(
        val pluginId: String,
        val profileId: String? = null,
    ) : CommandPaletteTarget

    data class OpenSettingsSection(
        val section: SettingsSectionLink,
    ) : CommandPaletteTarget

    data class OpenSetting(
        val route: CommandPaletteSettingRoute,
        val profileId: String? = null,
        val serverOrigin: String? = null,
    ) : CommandPaletteTarget

    data class SelectModel(
        val modelId: String,
        val providerSlug: String? = null,
        val scope: CommandPaletteModelScope = CommandPaletteModelScope.CURRENT_SESSION,
    ) : CommandPaletteTarget

    data class OpenProvider(
        val providerSlug: String,
        val serverOrigin: String? = null,
    ) : CommandPaletteTarget

    data class RunSystemAction(
        val action: CommandPaletteSystemAction,
        val profileId: String? = null,
        val sessionId: String? = null,
        val serverOrigin: String? = null,
    ) : CommandPaletteTarget

    data class RunQuickCommand(
        val command: String,
        val slashId: SlashCommandId? = null,
        val insertOnly: Boolean = false,
    ) : CommandPaletteTarget

    data class OpenScheduledTask(
        val taskId: String,
        val ownerProfileId: String? = null,
        val serverOrigin: String? = null,
    ) : CommandPaletteTarget

    data class RunActiveRunAction(
        val action: CommandPaletteActiveRunAction,
        val runId: String? = null,
        val sessionId: String? = null,
        val location: TaskLocation? = null,
        val reviewed: CommandCenterSource? = null,
        val recovery: RecoveryTicket? = null,
    ) : CommandPaletteTarget
}

@Immutable
internal data class CommandPaletteScope(
    val serverOrigin: String = "",
    val accountId: String = "",
    val profileId: String? = null,
    val sessionId: String? = null,
    val modelOwner: SessionModelOwner? = null,
    val audience: PaletteAudience? = null,
) {
    val normalizedServerOrigin: String
        get() = serverOrigin.trim().trimEnd('/')

    val storageKey: String
        get() = listOf(normalizedServerOrigin, accountId.trim()).joinToString("|")

    fun matchesAccount(other: CommandPaletteScope): Boolean {
        if (normalizedServerOrigin.isNotBlank() &&
            other.normalizedServerOrigin.isNotBlank() &&
            normalizedServerOrigin != other.normalizedServerOrigin
        ) {
            return false
        }
        if (accountId.isNotBlank() && other.accountId.isNotBlank() && accountId != other.accountId) {
            return false
        }
        return true
    }
}

@Immutable
internal sealed interface CommandPaletteAvailability {
    data object Available : CommandPaletteAvailability

    data class Unavailable(
        val reason: String,
    ) : CommandPaletteAvailability
}

@Immutable
internal data class CommandPaletteItem(
    val id: String,
    val category: CommandPaletteCategory,
    val title: String,
    val subtitle: String = "",
    val englishTitle: String = "",
    val aliases: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
    val badge: String? = null,
    val icon: AppIconName = category.icon,
    val target: CommandPaletteTarget,
    val safety: CommandPaletteExecutionSafety = CommandPaletteExecutionSafety.NAVIGATE_ONLY,
    val confirmationMessage: String? = null,
    val availability: CommandPaletteAvailability = CommandPaletteAvailability.Available,
    val scope: CommandPaletteScope = CommandPaletteScope(),
    val updatedAtMs: Long = 0L,
    val basePriority: Int = category.defaultPriority,
    val pinned: Boolean = false,
    val proof: PaletteProof? = null,
) {
    val isAvailable: Boolean
        get() = availability is CommandPaletteAvailability.Available

    val unavailableReason: String?
        get() = (availability as? CommandPaletteAvailability.Unavailable)?.reason
}

@Immutable
internal data class CommandPaletteMatchSpan(
    val start: Int,
    val endExclusive: Int,
)

@Immutable
internal data class CommandPaletteSearchHit(
    val item: CommandPaletteItem,
    val score: Double,
    val titleHighlights: List<CommandPaletteMatchSpan> = emptyList(),
    val matchedBy: String = "",
    val usageCount: Int = 0,
    val lastUsedAtMs: Long = 0L,
)

@Immutable
internal data class CommandPaletteUsageRecord(
    val itemId: String,
    val count: Int,
    val lastUsedAtMs: Long,
)

@Immutable
internal data class CommandPaletteSessionEntry(
    val sessionId: String,
    val title: String,
    val preview: String = "",
    val profileId: String? = null,
    val profileLabel: String? = null,
    val updatedAtMs: Long = 0L,
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val proof: PaletteProof.Session? = null,
)

@Immutable
internal data class CommandPaletteMessageEntry(
    val messageId: String,
    val sessionId: String,
    val sessionTitle: String,
    val snippet: String,
    val role: String = "assistant",
    val profileId: String? = null,
    val sentAtMs: Long = 0L,
    val proof: PaletteProof.Message? = null,
)

@Immutable
internal data class CommandPaletteAgentEntry(
    val profileId: String,
    val displayName: String,
    val description: String = "",
    val currentModel: String? = null,
    val isCurrent: Boolean = false,
)

@Immutable
internal data class CommandPaletteWorkgroupEntry(
    val workgroupId: String,
    val name: String,
    val membersSummary: String = "",
    val updatedAtMs: Long = 0L,
    val proof: PaletteProof.Group? = null,
)

@Immutable
internal data class CommandPaletteProjectEntry(
    val projectId: String,
    val name: String,
    val pathOrSummary: String = "",
    val sharedBotCount: Int = 0,
    val proof: PaletteProof.Project? = null,
)

@Immutable
internal data class CommandPaletteArtifactEntry(
    val artifactId: String,
    val title: String,
    val kindLabel: String = "",
    val profileId: String? = null,
    val updatedAtMs: Long = 0L,
    val proof: PaletteProof? = null,
)

@Immutable
internal data class CommandPaletteFileEntry(
    val path: String,
    val displayName: String,
    val locationSummary: String = "",
    val projectId: String? = null,
    val sessionId: String? = null,
    val profileId: String? = null,
    val proof: PaletteProof.Tracked? = null,
)

@Immutable
internal data class CommandPaletteSkillEntry(
    val skillId: String,
    val name: String,
    val description: String = "",
    val enabled: Boolean = true,
    val profileId: String? = null,
)

@Immutable
internal data class CommandPaletteToolEntry(
    val toolName: String,
    val displayName: String,
    val description: String = "",
    val toolsetOrServer: String? = null,
    val profileId: String? = null,
)

@Immutable
internal data class CommandPalettePluginEntry(
    val pluginId: String,
    val name: String,
    val description: String = "",
    val enabled: Boolean = true,
    val profileId: String? = null,
)

@Immutable
internal data class CommandPaletteModelEntry(
    val modelId: String,
    val displayName: String,
    val providerSlug: String,
    val providerName: String,
    val contextSummary: String = "",
    val isFavorite: Boolean = false,
    val isCurrent: Boolean = false,
    val isDefault: Boolean = false,
    val authenticated: Boolean = true,
)

@Immutable
internal data class CommandPaletteProviderEntry(
    val slug: String,
    val name: String,
    val authenticated: Boolean = false,
    val quotaSummary: String = "",
    val modelCount: Int = 0,
    val configurationKnown: Boolean = true,
    val searchTerms: List<String> = emptyList(),
)

@Immutable
internal data class CommandPaletteScheduledTaskEntry(
    val taskId: String,
    val name: String,
    val scheduleSummary: String = "",
    val ownerProfileId: String? = null,
    val paused: Boolean = false,
    val proof: PaletteProof.Schedule? = null,
)

@Immutable
internal data class CommandPaletteActiveRunSnapshot(
    val isRunning: Boolean = false,
    val location: TaskLocation? = null,
    val runId: String? = null,
    val sessionId: String? = null,
    val queuedCount: Int = 0,
    val activeSubagentCount: Int = 0,
    val pendingApprovalCount: Int = 0,
    val pendingClarificationCount: Int = 0,
    val hasActiveError: Boolean = false,
    val statusSummary: String = "",
    val stopUnavailable: String? = null,
    val stopImpact: String = "",
    val steerUnavailable: String? = null,
    val childRun: CommandCenterSource? = null,
    val approval: CommandCenterSource? = null,
    val clarification: CommandCenterSource? = null,
    val recovery: RecoveryTicket? = null,
)

/**
 * Single snapshot aggregating live workspace data for the unified Command Palette index.
 * Wiring code populates whichever entities are loaded; built-in settings, model/quota routes,
 * export/backup actions, and quick commands are always indexed with real availability states.
 */
@Immutable
internal data class CommandPaletteDataSourceSnapshot(
    val scope: CommandPaletteScope = CommandPaletteScope(),
    val connected: Boolean = true,
    val currentModelLabel: String? = null,
    val modelIssue: String? = null,
    val modelScopeLabel: String = "当前对话",
    val defaultModelLabel: String? = null,
    val subagentModelLabel: String? = null,
    val auxiliaryModelLabel: String? = null,
    val quotaSummary: String? = null,
    val usageSummary: String? = null,
    val activeSessionId: String? = null,
    val activeProfileId: String? = null,
    val sessions: List<CommandPaletteSessionEntry> = emptyList(),
    val messages: List<CommandPaletteMessageEntry> = emptyList(),
    val agents: List<CommandPaletteAgentEntry> = emptyList(),
    val workgroups: List<CommandPaletteWorkgroupEntry> = emptyList(),
    val projects: List<CommandPaletteProjectEntry> = emptyList(),
    val artifacts: List<CommandPaletteArtifactEntry> = emptyList(),
    val files: List<CommandPaletteFileEntry> = emptyList(),
    val skills: List<CommandPaletteSkillEntry> = emptyList(),
    val tools: List<CommandPaletteToolEntry> = emptyList(),
    val plugins: List<CommandPalettePluginEntry> = emptyList(),
    val models: List<CommandPaletteModelEntry> = emptyList(),
    val providers: List<CommandPaletteProviderEntry> = emptyList(),
    val scheduledTasks: List<CommandPaletteScheduledTaskEntry> = emptyList(),
    val activeRun: CommandPaletteActiveRunSnapshot = CommandPaletteActiveRunSnapshot(),
    val slashCapabilities: SlashCommandCapabilities = SlashCommandCapabilities(sessionAuthority = true),
    val commandIssue: String? = null,
    val locale: HermesLocale = HermesLocale.ZH_CN,
)
