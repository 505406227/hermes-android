package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min

/**
 * Persistence abstraction for Command Palette recent & frequently used rankings.
 * Always scoped per account/server key so switching accounts never mixes history.
 */
internal interface CommandPaletteUsageStore {
    fun load(scopeKey: String): Map<String, CommandPaletteUsageRecord>

    fun save(
        scopeKey: String,
        records: Map<String, CommandPaletteUsageRecord>,
    )

    fun clear(scopeKey: String)
}

internal class InMemoryCommandPaletteUsageStore : CommandPaletteUsageStore {
    private val byScope = mutableMapOf<String, Map<String, CommandPaletteUsageRecord>>()

    override fun load(scopeKey: String): Map<String, CommandPaletteUsageRecord> = byScope[scopeKey].orEmpty()

    override fun save(
        scopeKey: String,
        records: Map<String, CommandPaletteUsageRecord>,
    ) {
        byScope[scopeKey] = records.toMap()
    }

    override fun clear(scopeKey: String) {
        byScope.remove(scopeKey)
    }
}

internal class SharedPreferencesCommandPaletteUsageStore(
    private val prefs: SharedPreferences,
    private val keyPrefix: String = "command_palette_usage_v1:",
) : CommandPaletteUsageStore {
    override fun load(scopeKey: String): Map<String, CommandPaletteUsageRecord> {
        val raw = prefs.getString(keyPrefix + scopeKey, null) ?: return emptyMap()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyMap()
        return buildMap {
            for (index in 0 until array.length()) {
                val obj = array.optJSONObject(index) ?: continue
                val id = obj.optString("id").trim()
                val count = obj.optInt("count", 0)
                val lastUsedAt = obj.optLong("lastUsedAtMs", 0L)
                if (id.isNotEmpty() && count > 0 && lastUsedAt >= 0L) {
                    put(id, CommandPaletteUsageRecord(id, count, lastUsedAt))
                }
            }
        }
    }

    override fun save(
        scopeKey: String,
        records: Map<String, CommandPaletteUsageRecord>,
    ) {
        val array = JSONArray()
        records.values
            .sortedByDescending { it.lastUsedAtMs }
            .take(MAX_PERSISTED_USAGE_ITEMS)
            .forEach { record ->
                array.put(
                    JSONObject()
                        .put("id", record.itemId)
                        .put("count", record.count)
                        .put("lastUsedAtMs", record.lastUsedAtMs),
                )
            }
        prefs.edit().putString(keyPrefix + scopeKey, array.toString()).apply()
    }

    override fun clear(scopeKey: String) {
        prefs.edit().remove(keyPrefix + scopeKey).apply()
    }

    companion object {
        private const val MAX_PERSISTED_USAGE_ITEMS = 120
    }
}

internal class CommandPaletteUsageTracker(
    private val store: CommandPaletteUsageStore,
    private val nowProvider: () -> Long = System::currentTimeMillis,
) {
    fun recordUse(
        scopeKey: String,
        itemId: String,
        atMs: Long = nowProvider(),
    ): CommandPaletteUsageRecord {
        val current = store.load(scopeKey).toMutableMap()
        val prev = current[itemId]
        val updated =
            CommandPaletteUsageRecord(
                itemId = itemId,
                count = (prev?.count ?: 0) + 1,
                lastUsedAtMs = maxOf(prev?.lastUsedAtMs ?: 0L, atMs),
            )
        current[itemId] = updated
        store.save(scopeKey, current)
        return updated
    }

    fun snapshot(scopeKey: String): Map<String, CommandPaletteUsageRecord> = store.load(scopeKey)

    fun clear(scopeKey: String) = store.clear(scopeKey)
}

/**
 * Builds the unified Section G searchable catalog from a live [CommandPaletteDataSourceSnapshot],
 * covering all 17 categories plus bilingual built-in settings, model/quota/usage routes,
 * export/backup actions, slash commands, and active run actions.
 */
internal object CommandPaletteIndexBuilder {
    fun buildItems(
        snapshot: CommandPaletteDataSourceSnapshot,
        context: Context,
    ): List<CommandPaletteItem> {
        val localized = context.forHermesLocale(snapshot.locale)
        val items = mutableListOf<CommandPaletteItem>()
        val scope = snapshot.scope
        val offlineReason = if (snapshot.connected) null else "当前未连接到服务器"

        fun remoteAvailability(): CommandPaletteAvailability =
            offlineReason?.let { CommandPaletteAvailability.Unavailable(it) }
                ?: CommandPaletteAvailability.Available

        // 1. Active Run Actions (only included when active or relevant pending items exist)
        val run = snapshot.activeRun
        if (run.isRunning) {
            items +=
                activeRunItem(
                    action = CommandPaletteActiveRunAction.STOP_CURRENT_TURN,
                    subtitle = run.statusSummary.ifBlank { "核对后停止这一轮" },
                    aliases = listOf("stop", "abort", "cancel", "停止", "中止", "打断", "当前回合"),
                    run = run,
                    scope = scope,
                    icon = AppIconName.Stop,
                )
            items +=
                activeRunItem(
                    action = CommandPaletteActiveRunAction.STOP_ENTIRE_TASK,
                    subtitle = "查看本轮、目标、子代理和后台进程",
                    aliases = listOf("stop all", "kill task", "停止全部", "停止任务", "子代理", "进程", "目标"),
                    run = run,
                    scope = scope,
                    icon = AppIconName.Stop,
                )
            items +=
                activeRunItem(
                    action = CommandPaletteActiveRunAction.STEER_ACTIVE_RUN,
                    subtitle = "输入补充内容，确认后发给本轮任务",
                    aliases = listOf("steer", "interject", "插话", "引导", "补充"),
                    run = run,
                    scope = scope,
                    icon = AppIconName.Send,
                )
        }
        if (run.queuedCount > 0) {
            items +=
                activeRunItem(
                    action = CommandPaletteActiveRunAction.OPEN_QUEUE,
                    subtitle = "当前排队 ${run.queuedCount} 条消息",
                    aliases = listOf("queue", "队列", "待发", "排队"),
                    run = run,
                    scope = scope,
                    badge = "${run.queuedCount}",
                    icon = AppIconName.More,
                )
        }
        if (run.activeSubagentCount > 0) {
            items +=
                activeRunItem(
                    action = CommandPaletteActiveRunAction.INSPECT_SUBAGENTS,
                    subtitle = "${run.activeSubagentCount} 个子代理正在执行",
                    aliases = listOf("subagent", "子代理", "并行任务", "agent"),
                    run = run,
                    scope = scope,
                    badge = "${run.activeSubagentCount}",
                    icon = AppIconName.Robot,
                )
        }
        if (run.pendingApprovalCount > 0) {
            items +=
                activeRunItem(
                    action = CommandPaletteActiveRunAction.REVIEW_PENDING_APPROVAL,
                    subtitle = run.approval?.breadcrumb ?: "${run.pendingApprovalCount} 项待审批操作",
                    aliases = listOf("approval", "approve", "审批", "授权", "确认"),
                    run = run,
                    scope = scope,
                    badge = "${run.pendingApprovalCount}",
                    icon = AppIconName.Shield,
                )
        }
        if (run.pendingClarificationCount > 0) {
            items +=
                activeRunItem(
                    action = CommandPaletteActiveRunAction.REVIEW_PENDING_CLARIFICATION,
                    subtitle = run.clarification?.breadcrumb ?: "${run.pendingClarificationCount} 项待澄清问题",
                    aliases = listOf("clarification", "question", "澄清", "追问"),
                    run = run,
                    scope = scope,
                    badge = "${run.pendingClarificationCount}",
                    icon = AppIconName.Help,
                )
        }
        if (run.hasActiveError) {
            items +=
                activeRunItem(
                    action = CommandPaletteActiveRunAction.INSPECT_ERROR_RECOVERY,
                    subtitle = "定位到原会话的错误和可用操作",
                    aliases = listOf("error", "retry", "recovery", "错误", "失败", "重试", "恢复"),
                    run = run,
                    scope = scope,
                    icon = AppIconName.Refresh,
                )
        }

        // 2. Built-in Model, Provider, Usage & Quota Settings + Parity Targets
        items +=
            settingItem(
                id = "setting:current_model",
                route = CommandPaletteSettingRoute.CURRENT_MODEL,
                category = CommandPaletteCategory.MODEL,
                subtitle =
                    snapshot.currentModelLabel?.let { "$it · 只影响${snapshot.modelScopeLabel}" }
                        ?: "选择本次对话使用的模型",
                aliases =
                    listOf(
                        "current model",
                        "switch model",
                        "model",
                        "模型",
                        "当前模型",
                        "切换模型",
                        "推理",
                        "reasoning",
                        "moxing",
                        "dqmx",
                    ),
                icon = AppIconName.Sparkle,
                scope = scope,
                priority = 95,
            ).copy(availability = snapshot.modelIssue?.let { CommandPaletteAvailability.Unavailable(it) } ?: remoteAvailability())
        items +=
            settingItem(
                id = "setting:default_model",
                route = CommandPaletteSettingRoute.DEFAULT_MODEL,
                category = CommandPaletteCategory.MODEL,
                subtitle =
                    snapshot.defaultModelLabel?.let { "Bot 默认模型 · $it" }
                        ?: "在 Bot 设置中选择默认模型",
                aliases =
                    listOf(
                        "default model",
                        "global model",
                        "model",
                        "模型",
                        "默认模型",
                        "全局模型",
                        "回退模型",
                        "fallback",
                        "mrmx",
                    ),
                icon = AppIconName.Sparkle,
                scope = scope,
                priority = 92,
            )
        items +=
            settingItem(
                id = "setting:providers",
                route = CommandPaletteSettingRoute.PROVIDERS,
                category = CommandPaletteCategory.PROVIDER,
                subtitle =
                    if (snapshot.providers.isNotEmpty()) {
                        "已配置 ${snapshot.providers.count { it.authenticated }} / ${snapshot.providers.size} 个模型提供商"
                    } else {
                        "管理 OpenAI、Anthropic、Gemini、Nous 及自定义模型提供商"
                    },
                aliases =
                    listOf(
                        "providers",
                        "model providers",
                        "provider",
                        "model",
                        "模型",
                        "提供商",
                        "供应商",
                        "模型提供商",
                        "api key",
                        "密钥",
                        "填密钥",
                        "deepseek",
                        "openai",
                        "claude",
                        "gemini",
                        "endpoint",
                        "tgs",
                    ),
                icon = AppIconName.Cloud,
                scope = scope,
                priority = 91,
            )
        items +=
            settingItem(
                id = "setting:subagent_models",
                route = CommandPaletteSettingRoute.SUBAGENT_MODELS,
                category = CommandPaletteCategory.MODEL,
                subtitle =
                    snapshot.subagentModelLabel?.let { "当前：$it · 配置子代理模型、推理与并发" }
                        ?: "配置子代理继承或独立使用的模型、提供商与并发",
                aliases =
                    listOf(
                        "subagent models",
                        "subagent model",
                        "subagent",
                        "model",
                        "模型",
                        "子代理",
                        "子代理模型",
                        "代理模型",
                        "zdlmx",
                    ),
                icon = AppIconName.Robot,
                scope = scope,
                priority = 90,
            )
        items +=
            settingItem(
                id = "setting:auxiliary_models",
                route = CommandPaletteSettingRoute.AUXILIARY_MODELS,
                category = CommandPaletteCategory.MODEL,
                subtitle =
                    snapshot.auxiliaryModelLabel?.let { "当前：$it · 标题/压缩/建议/视觉任务模型" }
                        ?: "配置标题生成、上下文压缩、输入建议与图像理解辅助模型",
                aliases =
                    listOf(
                        "auxiliary models",
                        "aux models",
                        "helper model",
                        "model",
                        "模型",
                        "辅助模型",
                        "标题模型",
                        "压缩模型",
                        "视觉模型",
                        "fzmx",
                    ),
                icon = AppIconName.Sparkle,
                scope = scope,
                priority = 89,
            )
        items +=
            settingItem(
                id = "setting:usage_and_stats",
                route = CommandPaletteSettingRoute.USAGE_AND_STATS,
                category = CommandPaletteCategory.SETTING,
                subtitle = snapshot.usageSummary ?: "查看模型 Token 用量、调用次数、缓存命中与费用统计",
                aliases =
                    listOf(
                        "usage",
                        "model usage",
                        "stats",
                        "cost",
                        "tokens",
                        "model",
                        "模型",
                        "用量",
                        "统计",
                        "费用",
                        "账单",
                        "花钱",
                        "花费",
                        "模型用量",
                        "yongliang",
                    ),
                icon = AppIconName.Analytics,
                scope = scope,
                priority = 88,
            )
        items +=
            settingItem(
                id = "setting:balance_and_quota",
                route = CommandPaletteSettingRoute.BALANCE_AND_QUOTA,
                category = CommandPaletteCategory.SETTING,
                subtitle = snapshot.quotaSummary ?: "查看账户余额、订阅额度、充值限额与重置时间",
                aliases =
                    listOf(
                        "balance",
                        "quota",
                        "credits",
                        "plan",
                        "billing",
                        "model quota",
                        "model",
                        "模型",
                        "余额",
                        "额度",
                        "套餐",
                        "配额",
                        "余额与额度",
                        "yue",
                        "edu",
                    ),
                icon = AppIconName.Analytics,
                scope = scope,
                priority = 88,
            )

        // 3. Built-in Export & Backup Actions (Parity: "导出" / "export")
        items +=
            systemActionItem(
                id = "action:export_session",
                action = CommandPaletteSystemAction.EXPORT_SESSION,
                subtitle = "查看当前对话，选择分享内容和格式。",
                aliases =
                    listOf(
                        "export session",
                        "export chat",
                        "export conversation",
                        "export",
                        "导出",
                        "导出会话",
                        "导出对话",
                        "导出聊天",
                        "daochu",
                    ),
                icon = AppIconName.Share,
                scope = scope,
                sessionId = snapshot.activeSessionId,
                priority = 92,
            )
        items +=
            systemActionItem(
                id = "action:export_agent",
                action = CommandPaletteSystemAction.EXPORT_AGENT,
                subtitle = "按官方分发格式导出 Agent（人格、技能、配置，剔除密钥）",
                aliases =
                    listOf(
                        "export agent",
                        "export bot",
                        "agent distribution",
                        "export",
                        "导出",
                        "导出 Agent",
                        "导出机器人",
                        "导出配置",
                        "daochu",
                    ),
                icon = AppIconName.Robot,
                scope = scope,
                profileId = snapshot.activeProfileId,
                priority = 91,
            )
        items +=
            systemActionItem(
                id = "action:export_memory",
                action = CommandPaletteSystemAction.EXPORT_MEMORY,
                subtitle = "在记忆星图选择分享布局，或核对后复制含原文的备份",
                aliases =
                    listOf(
                        "export memory",
                        "export starmap",
                        "export knowledge",
                        "export",
                        "导出",
                        "导出记忆",
                        "导出知识",
                        "导出星图",
                        "daochu",
                    ),
                icon = AppIconName.Download,
                scope = scope,
                profileId = snapshot.activeProfileId,
                priority = 90,
            )
        items +=
            systemActionItem(
                id = "action:export_theme",
                action = CommandPaletteSystemAction.EXPORT_THEME,
                subtitle = "导出配色与字号。可选择附带本机壁纸。",
                aliases =
                    listOf(
                        "export theme",
                        "theme pack",
                        "export appearance",
                        "export",
                        "导出",
                        "导出主题",
                        "导出外观",
                        "主题包",
                        "daochu",
                    ),
                icon = AppIconName.Download,
                scope = scope,
                priority = 89,
            )
        items +=
            systemActionItem(
                id = "action:create_backup",
                action = CommandPaletteSystemAction.CREATE_BACKUP,
                subtitle = "创建 Hermes 完整配置与数据备份（支持导出与迁移）",
                aliases =
                    listOf(
                        "backup",
                        "create backup",
                        "export backup",
                        "export",
                        "导出",
                        "备份",
                        "创建备份",
                        "数据备份",
                        "导出备份",
                        "beifen",
                        "daochu",
                    ),
                icon = AppIconName.Archive,
                scope = scope,
                priority = 88,
            )
        items +=
            systemActionItem(
                id = "action:restore_backup",
                action = CommandPaletteSystemAction.RESTORE_BACKUP,
                subtitle = "从已有备份文件核对并恢复 Hermes 配置",
                aliases = listOf("restore backup", "backup", "恢复备份", "备份", "导入备份"),
                icon = AppIconName.Refresh,
                scope = scope,
                priority = 74,
            )

        // 4. Additional Settings Subpages (Direct Deep Navigation)
        items +=
            settingItem(
                id = "setting:account_and_plan",
                route = CommandPaletteSettingRoute.ACCOUNT_AND_PLAN,
                subtitle = "Nous 账号、套餐等级、订阅管理与自动充值",
                aliases = listOf("account", "plan", "subscription", "nous", "账号", "套餐", "订阅", "账户"),
                icon = AppIconName.Settings,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:servers_and_connections",
                route = CommandPaletteSettingRoute.SERVERS_AND_CONNECTIONS,
                subtitle = "管理远程站点、本机网关、云主机与默认启动连接",
                aliases = listOf("server", "connection", "gateway", "ssh", "cloud", "服务器", "连接", "站点", "网关"),
                icon = AppIconName.Server,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:agent_management",
                route = CommandPaletteSettingRoute.AGENT_MANAGEMENT,
                subtitle = "创建、编辑、隐藏、排序及导入导出 Agent",
                aliases = listOf("agent", "bot", "persona", "代理", "角色", "机器人", "人格"),
                icon = AppIconName.Robot,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:memory_and_knowledge",
                route = CommandPaletteSettingRoute.MEMORY_AND_KNOWLEDGE,
                subtitle = "查看、修改 AI 记住的习惯、偏好与知识关系图",
                aliases = listOf("memory", "user.md", "memory.md", "star map", "starmap", "记忆", "画像", "星图", "忘记", "纠正", "习惯", "偏好"),
                icon = AppIconName.Sparkle,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:capabilities_skills",
                route = CommandPaletteSettingRoute.CAPABILITIES_SKILLS,
                subtitle = "浏览、安装与管理助手技能",
                aliases = listOf("skills", "skill curator", "技能", "能力中心", "安装技能"),
                icon = AppIconName.Star,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:capabilities_mcp",
                route = CommandPaletteSettingRoute.CAPABILITIES_MCP,
                subtitle = "连接与管理外部扩展服务和工具发现",
                aliases = listOf("mcp", "mcp servers", "能力中心", "工具服务", "扩展工具"),
                icon = AppIconName.Tool,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:capabilities_tools",
                route = CommandPaletteSettingRoute.CAPABILITIES_TOOLS,
                subtitle = "查看已开启的工具集合与执行授权",
                aliases = listOf("tools", "toolsets", "工具", "能力"),
                icon = AppIconName.Tool,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:capabilities_plugins",
                route = CommandPaletteSettingRoute.CAPABILITIES_PLUGINS,
                subtitle = "管理插件、扩展工具与外部账号连接",
                aliases = listOf("plugins", "connectors", "插件", "连接器", "扩展"),
                icon = AppIconName.Shield,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:messaging_channels",
                route = CommandPaletteSettingRoute.MESSAGING_CHANNELS,
                subtitle = "接入 Telegram、Discord、Slack、飞书等聊天软件",
                aliases = listOf("channels", "telegram", "discord", "slack", "feishu", "webhook", "渠道", "消息渠道", "聊天软件"),
                icon = AppIconName.Share,
                scope = scope,
            )
        for (section in SettingsSectionLink.entries) {
            items +=
                CommandPaletteItem(
                    id = "setting:section:" + section.page,
                    category = CommandPaletteCategory.SETTING,
                    title = localized.resources.getString(section.titleRes),
                    englishTitle = section.english,
                    subtitle = localized.resources.getString(section.summaryRes),
                    aliases = section.searchTitles(context),
                    icon = AppIconName.Settings,
                    target = CommandPaletteTarget.OpenSettingsSection(section),
                    scope = scope,
                )
        }
        items +=
            settingItem(
                id = "setting:interface_preset",
                route = CommandPaletteSettingRoute.INTERFACE_PRESET,
                title = localized.resources.getString(R.string.parity_preset_layout),
                subtitle = localized.resources.getString(R.string.parity_preset_summary),
                aliases = InterfaceSearchTerms.preset(context),
                keywords = InterfaceSearchTerms.presetKeywords(context),
                icon = AppIconName.Menu,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:usage_guide",
                route = CommandPaletteSettingRoute.USAGE_GUIDE,
                title = localized.resources.getString(R.string.parity_start_guide),
                subtitle = localized.resources.getString(R.string.parity_setup_guide_hint),
                aliases = InterfaceSearchTerms.guide(context),
                icon = AppIconName.Help,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:appearance_and_theme",
                route = CommandPaletteSettingRoute.APPEARANCE_AND_THEME,
                subtitle = "主题、深浅色、动态取色、字号、壁纸与主题导入导出",
                aliases = listOf("appearance", "theme", "dark mode", "font", "wallpaper", "外观", "主题", "深色", "黑夜", "调大字", "字号"),
                icon = AppIconName.Settings,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:voice_and_speech",
                route = CommandPaletteSettingRoute.VOICE_AND_SPEECH,
                subtitle = "语音输入、实时识别、朗读音色与语速",
                aliases = listOf("voice", "tts", "stt", "speech", "语音", "朗读", "听写", "没声音", "换声音", "声音"),
                icon = AppIconName.Mic,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:phone_and_connector",
                route = CommandPaletteSettingRoute.PHONE_AND_CONNECTOR,
                subtitle = "允许操控手机与日历、通讯录、定位、健康、文件夹范围",
                aliases = listOf("phone", "connector", "permissions", "calendar", "手机能力", "连接器", "授权", "权限", "文件夹", "读屏"),
                icon = AppIconName.Shield,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:notifications_and_relay",
                route = CommandPaletteSettingRoute.NOTIFICATIONS_AND_RELAY,
                subtitle = "离线推送、中继登记与跨设备已读同步",
                aliases = listOf("notifications", "relay", "push", "fcm", "通知", "提醒", "中继", "推送"),
                icon = AppIconName.Inbox,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:session_auto_archive",
                route = CommandPaletteSettingRoute.SESSION_MAINTENANCE_AND_AUTO_ARCHIVE,
                subtitle = "自动归档天数、置顶豁免与空会话清理",
                aliases = listOf("archive", "auto archive", "cleanup", "归档", "自动归档", "会话整理", "清理"),
                icon = AppIconName.Archive,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:storage_usage",
                route = CommandPaletteSettingRoute.STORAGE_USAGE,
                subtitle = "临时文件、离线缓存与空间统计",
                aliases =
                    listOf(
                        "storage",
                        "storage usage",
                        "cache",
                        "存储",
                        "存储空间",
                        "存储空间占用",
                        "空间占用",
                        "临时文件",
                        "离线缓存",
                        "清理空间",
                        "清空旧记录",
                        "清理旧记录",
                    ),
                icon = AppIconName.Archive,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:developer_git",
                route = CommandPaletteSettingRoute.DEVELOPER_GIT_WORKTREE,
                subtitle = "仓库状态、最近改动对比、分支与独立工作副本管理",
                aliases = listOf("git", "diff", "worktree", "commit", "代码审查", "工作树", "分支"),
                icon = AppIconName.Branch,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:developer_terminal",
                route = CommandPaletteSettingRoute.DEVELOPER_TERMINAL,
                subtitle = "打开多标签内置终端与远端工作目录",
                aliases = listOf("terminal", "pty", "console", "终端", "命令行"),
                icon = AppIconName.Terminal,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:developer_webhooks",
                route = CommandPaletteSettingRoute.DEVELOPER_WEBHOOKS,
                subtitle = "查看与管理事件 Webhook 投递",
                aliases = listOf("webhooks", "webhook", "回调", "钩子"),
                icon = AppIconName.Bolt,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:system_status",
                route = CommandPaletteSettingRoute.SYSTEM_STATUS,
                subtitle = "服务器连接、推理就绪、Hermes 版本与活跃会话",
                aliases = listOf("status", "system status", "health", "系统状态", "服务状态", "健康"),
                icon = AppIconName.Server,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:system_logs",
                route = CommandPaletteSettingRoute.SYSTEM_LOGS,
                subtitle = "筛选 Agent、Gateway、错误与本地日志并支持导出",
                aliases = listOf("logs", "error logs", "export logs", "日志", "错误日志", "运行日志"),
                icon = AppIconName.Source,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:system_doctor",
                route = CommandPaletteSettingRoute.SYSTEM_DOCTOR,
                subtitle = "检查安装、配置、提供商状态与服务异常",
                aliases = listOf("doctor", "diagnostics", "troubleshoot", "诊断", "健康检查", "排查"),
                icon = AppIconName.Help,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:system_security_audit",
                route = CommandPaletteSettingRoute.SYSTEM_SECURITY_AUDIT,
                subtitle = "执行官方 Security Audit 权限与配置安全检查",
                aliases = listOf("security", "audit", "security audit", "安全检查", "安全审计"),
                icon = AppIconName.Shield,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:system_backup_and_export",
                route = CommandPaletteSettingRoute.SYSTEM_BACKUP_AND_EXPORT,
                subtitle = "管理备份、恢复与数据导出设置",
                aliases = listOf("backup", "export", "restore", "备份", "恢复", "导出", "数据导出"),
                icon = AppIconName.Archive,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:system_debug_share",
                route = CommandPaletteSettingRoute.SYSTEM_DEBUG_SHARE,
                subtitle = "脱敏生成并共享诊断包（需知情同意）",
                aliases = listOf("debug share", "diagnostics", "调试分享", "反馈", "脱敏日志"),
                icon = AppIconName.Share,
                scope = scope,
            )
        items +=
            settingItem(
                id = "setting:about_and_updates",
                route = CommandPaletteSettingRoute.ABOUT_AND_UPDATES,
                subtitle = "版本号、许可声明与更新检查",
                aliases = listOf("about", "update", "version", "关于", "更新", "版本"),
                icon = AppIconName.Help,
                scope = scope,
            )

        // 5. Core System Actions
        items +=
            systemActionItem(
                id = "action:new_chat",
                action = CommandPaletteSystemAction.NEW_CHAT,
                subtitle = "开启一段新会话",
                aliases = listOf("new", "new chat", "new session", "新建", "新建对话", "新会话", "xjdh"),
                icon = AppIconName.NewChat,
                scope = scope,
                priority = 94,
            )
        items +=
            systemActionItem(
                id = "action:run_doctor",
                action = CommandPaletteSystemAction.RUN_DOCTOR,
                subtitle = "打开排障工具，选择运行 Doctor。",
                aliases = listOf("doctor", "run doctor", "diagnose", "诊断", "体检", "修复"),
                icon = AppIconName.Help,
                scope = scope,
                availability = remoteAvailability(),
            )
        items +=
            systemActionItem(
                id = "action:run_security_audit",
                action = CommandPaletteSystemAction.RUN_SECURITY_AUDIT,
                subtitle = "打开排障工具，核对后再运行安全检查。",
                aliases = listOf("security audit", "audit", "安全审计", "安全检查"),
                icon = AppIconName.Shield,
                scope = scope,
                availability = remoteAvailability(),
            )
        items +=
            systemActionItem(
                id = "action:open_logs",
                action = CommandPaletteSystemAction.OPEN_LOGS,
                subtitle = "查看实时与错误日志",
                aliases = listOf("logs", "open logs", "日志", "查看日志"),
                icon = AppIconName.Source,
                scope = scope,
            )
        items +=
            systemActionItem(
                id = "action:reconnect_server",
                action = CommandPaletteSystemAction.RECONNECT_SERVER,
                subtitle = "从当前实例刷新对话历史和会话目录。不会重发消息。",
                aliases = listOf("reconnect", "refresh", "重连", "刷新连接", "连接"),
                icon = AppIconName.Refresh,
                scope = scope,
            )
        items +=
            systemActionItem(
                id = "action:restart_hermes",
                action = CommandPaletteSystemAction.RESTART_HERMES,
                subtitle = "打开当前实例的服务控制，核对后再重启。",
                aliases = listOf("restart", "restart hermes", "重启", "重启服务"),
                icon = AppIconName.Refresh,
                scope = scope,
                availability = remoteAvailability(),
            )
        items +=
            systemActionItem(
                id = "action:switch_server",
                action = CommandPaletteSystemAction.SWITCH_SERVER,
                subtitle = "切换远程服务器、本机网关或托管实例",
                aliases = listOf("switch server", "servers", "切换服务器", "服务器", "站点"),
                icon = AppIconName.Server,
                scope = scope,
            )
        items +=
            systemActionItem(
                id = "action:open_inbox",
                action = CommandPaletteSystemAction.OPEN_INBOX,
                subtitle = "按 Bot 查看定时任务投递的结果。",
                aliases = listOf("inbox", "routines", "收件箱", "定时任务", "定时结果"),
                icon = AppIconName.Inbox,
                scope = scope,
            )
        items +=
            systemActionItem(
                id = "action:open_command_center",
                action = CommandPaletteSystemAction.OPEN_COMMAND_CENTER,
                subtitle = "查看执行进度、子代理、待审批和待澄清事项。",
                aliases = listOf("command center", "mission control", "approvals", "指挥中心", "任务中心", "待办", "审批", "澄清"),
                icon = AppIconName.Kanban,
                scope = scope,
            )
        items +=
            systemActionItem(
                id = "action:open_artifacts",
                action = CommandPaletteSystemAction.OPEN_ARTIFACTS_LIBRARY,
                subtitle = "查看对话中的文档、图片、图表与链接",
                aliases = listOf("artifacts", "library", "成果库", "产物", "报告"),
                icon = AppIconName.Doc,
                scope = scope,
            )
        items +=
            systemActionItem(
                id = "action:open_scheduled_tasks",
                action = CommandPaletteSystemAction.OPEN_SCHEDULED_TASKS,
                subtitle = "查看、创建与管理 Cron / Routines 定时任务",
                aliases = listOf("cron", "routines", "schedule", "定时任务", "自动化", "计划任务"),
                icon = AppIconName.Cron,
                scope = scope,
            )
        items +=
            systemActionItem(
                id = "action:import_agent",
                action = CommandPaletteSystemAction.IMPORT_AGENT,
                subtitle = "预览依赖与冲突并导入 Agent 分发包",
                aliases = listOf("import agent", "import bot", "导入 Agent", "导入机器人"),
                icon = AppIconName.Robot,
                scope = scope,
            )
        items +=
            systemActionItem(
                id = "action:import_theme",
                action = CommandPaletteSystemAction.IMPORT_THEME,
                subtitle = "先预览主题包或 .vsix，再决定是否应用。",
                aliases = listOf("import theme", "导入主题", "主题包"),
                icon = AppIconName.Add,
                scope = scope,
            )
        items +=
            systemActionItem(
                id = "action:check_updates",
                action = CommandPaletteSystemAction.CHECK_UPDATES,
                subtitle = "打开应用更新，查看版本和下载状态。",
                aliases = listOf("check updates", "update", "version", "更新", "检查更新", "版本"),
                icon = AppIconName.Refresh,
                scope = scope,
            )

        // 6. Quick Commands (Slash commands + upstream navigation commands)
        items += buildQuickCommandItems(snapshot)

        // 7. Dynamic Entities across all remaining categories
        snapshot.sessions.forEach { session ->
            val badge =
                when {
                    session.pinned -> "置顶"
                    session.archived -> "已归档"
                    else -> session.profileLabel
                }
            items +=
                CommandPaletteItem(
                    id = "session:" + if (session.proof == null) session.sessionId else taskKey(session.profileId, session.sessionId),
                    proof = session.proof,
                    category = CommandPaletteCategory.SESSION,
                    title = session.title.ifBlank { "未命名会话" },
                    subtitle = session.preview.ifBlank { session.profileLabel.orEmpty() },
                    aliases = listOfNotNull(session.sessionId, session.profileLabel, "session", "会话"),
                    badge = badge,
                    icon = if (session.archived) AppIconName.Archive else AppIconName.Comment,
                    target =
                        CommandPaletteTarget.OpenSession(
                            sessionId = session.sessionId,
                            profileId = session.profileId,
                            serverOrigin = scope.serverOrigin.ifBlank { null },
                        ),
                    safety = CommandPaletteExecutionSafety.NAVIGATE_ONLY,
                    scope = scope.copy(profileId = session.profileId, sessionId = session.sessionId),
                    updatedAtMs = session.updatedAtMs,
                    pinned = session.pinned,
                )
        }

        snapshot.messages.forEachIndexed { ordinal, msg ->
            items +=
                CommandPaletteItem(
                    // The order token only de-duplicates Compose keys for conflicting upstream rows.
                    // The source ChatMsg and its verified history are the sole navigation authority.
                    id =
                        "message:" +
                            taskKey(
                                msg.profileId,
                                msg.sessionId,
                                msg.messageId,
                                msg.proof
                                    ?.history
                                    ?.location
                                    ?.sessionKey,
                                ordinal.toString(),
                            ),
                    proof = msg.proof,
                    category = CommandPaletteCategory.MESSAGE,
                    title = msg.snippet.trim().ifBlank { msg.sessionTitle },
                    subtitle =
                        listOfNotNull(msg.profileId, msg.sessionTitle, if (msg.role == "user") "我的提问" else "助手回复")
                            .joinToString(" · "),
                    aliases =
                        listOfNotNull(
                            msg.sessionTitle,
                            msg.messageId.takeIf { msg.proof == null || msg.proof.row.serverId != null },
                            "message",
                            "消息",
                            "聊天记录",
                        ),
                    icon = AppIconName.Search,
                    target =
                        CommandPaletteTarget.JumpToMessage(
                            sessionId = msg.sessionId,
                            messageId = msg.messageId,
                            profileId = msg.profileId,
                            serverOrigin = scope.serverOrigin.ifBlank { null },
                        ),
                    safety = CommandPaletteExecutionSafety.NAVIGATE_ONLY,
                    scope = scope.copy(profileId = msg.profileId, sessionId = msg.sessionId),
                    updatedAtMs = msg.sentAtMs,
                )
        }

        snapshot.agents.forEach { agent ->
            items +=
                CommandPaletteItem(
                    id = "agent:${agent.profileId}",
                    category = CommandPaletteCategory.AGENT,
                    title = agent.displayName.ifBlank { agent.profileId },
                    subtitle =
                        listOfNotNull(
                            agent.description.takeIf(String::isNotBlank),
                            agent.currentModel?.takeIf(String::isNotBlank)?.let { "模型：$it" },
                        ).joinToString(" · "),
                    aliases =
                        listOfNotNull(
                            agent.profileId,
                            agent.currentModel,
                            "agent",
                            "bot",
                            "代理",
                            "机器人",
                        ),
                    badge = if (agent.isCurrent) "当前" else null,
                    icon = AppIconName.Robot,
                    target =
                        CommandPaletteTarget.SelectAgent(
                            profileId = agent.profileId,
                            serverOrigin = scope.serverOrigin.ifBlank { null },
                        ),
                    safety = CommandPaletteExecutionSafety.DIRECT_SAFE,
                    scope = scope.copy(profileId = agent.profileId),
                )
        }

        snapshot.workgroups.forEach { group ->
            items +=
                CommandPaletteItem(
                    id = "workgroup:" + taskKey(group.proof?.room?.profile, group.workgroupId),
                    proof = group.proof,
                    category = CommandPaletteCategory.WORKGROUP,
                    title = group.name,
                    subtitle = group.membersSummary.ifBlank { "多 Agent 协作工作组" },
                    aliases = listOf(group.workgroupId, "workgroup", "group", "工作组", "群聊"),
                    icon = AppIconName.Group,
                    target =
                        CommandPaletteTarget.OpenWorkgroup(
                            workgroupId = group.workgroupId,
                            serverOrigin = scope.serverOrigin.ifBlank { null },
                        ),
                    safety = CommandPaletteExecutionSafety.NAVIGATE_ONLY,
                    scope = scope.copy(profileId = group.proof?.room?.profile ?: scope.profileId),
                    updatedAtMs = group.updatedAtMs,
                )
        }

        snapshot.projects.forEach { project ->
            items +=
                CommandPaletteItem(
                    id =
                        "project:" +
                            taskKey(
                                project.proof
                                    ?.listing
                                    ?.project
                                    ?.profile,
                                project.projectId,
                            ),
                    proof = project.proof,
                    category = CommandPaletteCategory.PROJECT,
                    title = project.name,
                    subtitle =
                        listOfNotNull(
                            project.proof
                                ?.listing
                                ?.project
                                ?.profile,
                            project.pathOrSummary.takeIf(String::isNotBlank),
                            project.sharedBotCount.takeIf { it > 0 }?.let { "共享给 $it 个 Agent" },
                        ).joinToString(" · "),
                    aliases =
                        listOf(project.projectId, project.pathOrSummary, "project", "项目", "工作区") +
                            project.proof
                                ?.listing
                                ?.project
                                ?.directories
                                .orEmpty(),
                    icon = AppIconName.Kanban,
                    target =
                        CommandPaletteTarget.OpenProject(
                            projectId = project.projectId,
                            serverOrigin = scope.serverOrigin.ifBlank { null },
                        ),
                    safety = CommandPaletteExecutionSafety.NAVIGATE_ONLY,
                    scope =
                        scope.copy(
                            profileId =
                                project.proof
                                    ?.listing
                                    ?.project
                                    ?.profile ?: scope.profileId,
                        ),
                )
        }

        snapshot.artifacts.forEach { artifact ->
            items +=
                CommandPaletteItem(
                    id =
                        "artifact:" +
                            taskKey(
                                artifact.profileId,
                                artifact.artifactId,
                                (artifact.proof as? PaletteProof.Tracked)?.item?.sessionId,
                            ),
                    proof = artifact.proof,
                    category = CommandPaletteCategory.ARTIFACT,
                    title = artifact.title,
                    subtitle = listOfNotNull(artifact.profileId, artifact.kindLabel.ifBlank { "生成的文档或成果" }).joinToString(" · "),
                    aliases = listOf(artifact.artifactId, artifact.kindLabel, "artifact", "成果", "产物", "报告"),
                    icon = AppIconName.Doc,
                    target =
                        CommandPaletteTarget.OpenArtifact(
                            artifactId = artifact.artifactId,
                            profileId = artifact.profileId,
                            serverOrigin = scope.serverOrigin.ifBlank { null },
                        ),
                    safety = CommandPaletteExecutionSafety.NAVIGATE_ONLY,
                    scope = scope.copy(profileId = artifact.profileId),
                    updatedAtMs = artifact.updatedAtMs,
                )
        }

        snapshot.files.forEach { file ->
            items +=
                CommandPaletteItem(
                    id =
                        "file:" + (
                            file.proof?.item?.let { phoneTextDigest(it.key) }
                                ?: taskKey(file.profileId, file.sessionId, file.path)
                        ),
                    proof = file.proof,
                    category = CommandPaletteCategory.FILE,
                    title = file.displayName.ifBlank { file.path.substringAfterLast('/') },
                    subtitle = file.locationSummary.ifBlank { file.path },
                    aliases = listOf(file.path, "file", "文件"),
                    icon = AppIconName.Library,
                    target =
                        CommandPaletteTarget.OpenFile(
                            path = file.path,
                            projectId = file.projectId,
                            sessionId = file.sessionId,
                            profileId = file.profileId,
                            serverOrigin = scope.serverOrigin.ifBlank { null },
                        ),
                    safety = CommandPaletteExecutionSafety.NAVIGATE_ONLY,
                    scope = scope.copy(profileId = file.profileId, sessionId = file.sessionId),
                )
        }

        snapshot.skills.forEach { skill ->
            items +=
                CommandPaletteItem(
                    id = "skill:" + taskKey(skill.profileId, skill.skillId),
                    category = CommandPaletteCategory.SKILL,
                    title = skill.name,
                    subtitle = skill.description.ifBlank { if (skill.enabled) "已启用 Skill" else "已停用 Skill" },
                    aliases = listOf(skill.skillId, "skill", "skills", "技能"),
                    badge = if (skill.enabled) "已启用" else "已停用",
                    icon = AppIconName.Star,
                    target = CommandPaletteTarget.OpenSkill(skill.skillId, skill.profileId),
                    safety = CommandPaletteExecutionSafety.NAVIGATE_ONLY,
                    scope = scope.copy(profileId = skill.profileId),
                )
        }

        snapshot.tools.forEach { tool ->
            items +=
                CommandPaletteItem(
                    id = "tool:" + taskKey(tool.profileId, tool.toolsetOrServer, tool.toolName),
                    category = CommandPaletteCategory.TOOL,
                    title = tool.displayName.ifBlank { tool.toolName },
                    subtitle =
                        listOfNotNull(
                            tool.toolsetOrServer?.takeIf(String::isNotBlank),
                            tool.description.takeIf(String::isNotBlank),
                        ).joinToString(" · "),
                    aliases = listOfNotNull(tool.toolName, tool.toolsetOrServer, "tool", "mcp", "工具"),
                    icon = AppIconName.Tool,
                    target = CommandPaletteTarget.OpenTool(tool.toolName, tool.toolsetOrServer, tool.profileId),
                    safety = CommandPaletteExecutionSafety.NAVIGATE_ONLY,
                    scope = scope.copy(profileId = tool.profileId),
                )
        }

        snapshot.plugins.forEach { plugin ->
            items +=
                CommandPaletteItem(
                    id = "plugin:" + taskKey(plugin.profileId, plugin.pluginId),
                    category = CommandPaletteCategory.PLUGIN,
                    title = plugin.name,
                    subtitle = plugin.description.ifBlank { if (plugin.enabled) "已启用插件" else "未启用插件" },
                    aliases = listOf(plugin.pluginId, "plugin", "connector", "插件", "连接器"),
                    badge = if (plugin.enabled) "已启用" else "未启用",
                    icon = AppIconName.Shield,
                    target = CommandPaletteTarget.OpenPlugin(plugin.pluginId, plugin.profileId),
                    safety = CommandPaletteExecutionSafety.NAVIGATE_ONLY,
                    scope = scope.copy(profileId = plugin.profileId),
                )
        }

        snapshot.models.forEach { model ->
            val availability =
                when {
                    !snapshot.connected -> CommandPaletteAvailability.Unavailable("当前未连接到服务器")
                    !model.authenticated -> CommandPaletteAvailability.Unavailable("请先为 ${model.providerName} 配置凭据")
                    snapshot.modelIssue != null -> CommandPaletteAvailability.Unavailable(snapshot.modelIssue)
                    else -> CommandPaletteAvailability.Available
                }
            val badge =
                when {
                    model.isCurrent -> "当前"
                    model.isDefault -> "默认"
                    model.isFavorite -> "收藏"
                    else -> null
                }
            items +=
                CommandPaletteItem(
                    id = "model:${model.providerSlug.replace("%", "%25").replace(":", "%3A")}:${model.modelId}",
                    category = CommandPaletteCategory.MODEL,
                    title = model.displayName.ifBlank { shortModelDisplayName(model.modelId) },
                    englishTitle = model.modelId,
                    subtitle =
                        listOfNotNull(
                            model.providerName.takeIf(String::isNotBlank),
                            model.contextSummary.takeIf(String::isNotBlank),
                        ).joinToString(" · "),
                    aliases =
                        listOf(
                            model.modelId,
                            model.providerSlug,
                            model.providerName,
                            "model",
                            "模型",
                            "切换模型",
                        ),
                    badge = badge,
                    icon = AppIconName.Sparkle,
                    target =
                        CommandPaletteTarget.SelectModel(
                            modelId = model.modelId,
                            providerSlug = model.providerSlug,
                            scope = CommandPaletteModelScope.CURRENT_SESSION,
                        ),
                    safety = CommandPaletteExecutionSafety.CONFIRM_REQUIRED,
                    confirmationMessage =
                        "${snapshot.modelScopeLabel}\n${model.providerName} · ${model.providerSlug}\n${model.modelId}\n只切换这次对话。Bot 默认模型保持不变。",
                    availability = availability,
                    scope = scope,
                    pinned = model.isCurrent || model.isFavorite,
                )
        }

        snapshot.providers.forEach { provider ->
            items +=
                CommandPaletteItem(
                    id = "provider:${provider.slug}",
                    category = CommandPaletteCategory.PROVIDER,
                    title = provider.name,
                    englishTitle = provider.slug,
                    subtitle =
                        listOfNotNull(
                            when {
                                !provider.configurationKnown -> "服务商目录"
                                provider.authenticated -> "已存凭据"
                                else -> "未配置凭据"
                            },
                            provider.modelCount.takeIf { it > 0 }?.let { "$it 个模型" },
                            provider.quotaSummary.takeIf(String::isNotBlank),
                        ).joinToString(" · "),
                    aliases =
                        listOf(
                            provider.slug,
                            provider.name,
                            "provider",
                            "model",
                            "提供商",
                            "供应商",
                            "模型",
                            "额度",
                            "quota",
                        ) + provider.searchTerms,
                    badge =
                        when {
                            !provider.configurationKnown -> null
                            provider.authenticated -> "已配置"
                            else -> "未配置"
                        },
                    icon = AppIconName.Cloud,
                    target =
                        CommandPaletteTarget.OpenProvider(
                            providerSlug = provider.slug,
                            serverOrigin = scope.serverOrigin.ifBlank { null },
                        ),
                    safety = CommandPaletteExecutionSafety.NAVIGATE_ONLY,
                    scope = scope,
                )
        }

        snapshot.scheduledTasks.forEach { task ->
            items +=
                CommandPaletteItem(
                    id = "cron:" + taskKey(task.ownerProfileId, task.taskId),
                    proof = task.proof,
                    category = CommandPaletteCategory.SCHEDULED_TASK,
                    title = task.name,
                    subtitle = task.scheduleSummary.ifBlank { if (task.paused) "已暂停的定时任务" else "已启用的定时任务" },
                    aliases = listOf(task.taskId, "cron", "schedule", "routine", "定时", "定时任务", "自动化"),
                    badge = if (task.paused) "已暂停" else "运行中",
                    icon = AppIconName.Cron,
                    target =
                        CommandPaletteTarget.OpenScheduledTask(
                            taskId = task.taskId,
                            ownerProfileId = task.ownerProfileId,
                            serverOrigin = scope.serverOrigin.ifBlank { null },
                        ),
                    safety = CommandPaletteExecutionSafety.NAVIGATE_ONLY,
                    scope = scope.copy(profileId = task.ownerProfileId),
                )
        }

        return items.distinctBy { it.id }
    }

    private fun buildQuickCommandItems(snapshot: CommandPaletteDataSourceSnapshot): List<CommandPaletteItem> {
        val scope = snapshot.scope
        val caps = snapshot.slashCapabilities
        val list = mutableListOf<CommandPaletteItem>()

        // Use the same vocabulary and current authorization as the conversation input.
        for (spec in SLASH_CATALOG) {
            if (spec.id == SlashCommandId.Stop) continue
            val current = spec.checkedBy(caps)
            val issue = snapshot.commandIssue ?: current.issueText
            list +=
                CommandPaletteItem(
                    id = "cmd:${spec.command}",
                    category = CommandPaletteCategory.QUICK_COMMAND,
                    title = "${spec.command} · ${spec.description}",
                    englishTitle = spec.command,
                    subtitle = "只填入草稿。核对后再发送。",
                    aliases = spec.allCommandTokens + spec.keywords + listOf("command", "slash", "命令", "快捷命令"),
                    icon = AppIconName.Terminal,
                    target = CommandPaletteTarget.RunQuickCommand(spec.command, spec.id, insertOnly = true),
                    safety = CommandPaletteExecutionSafety.DIRECT_SAFE,
                    availability =
                        issue?.let { CommandPaletteAvailability.Unavailable(it) }
                            ?: CommandPaletteAvailability.Available,
                    scope = scope,
                )
        }

        val run = snapshot.activeRun
        list +=
            activeRunItem(
                action = CommandPaletteActiveRunAction.STOP_ENTIRE_TASK,
                subtitle = "查看可停止的任务，选择要停止的范围",
                aliases = listOf("/stop", "stop", "abort", "停止", "中止", "快捷命令"),
                run = run,
                scope = scope,
                icon = AppIconName.Stop,
            ).copy(
                id = "cmd:/stop",
                category = CommandPaletteCategory.QUICK_COMMAND,
                title = "/stop · 选择停止范围",
                englishTitle = "/stop",
                availability =
                    when {
                        !run.isRunning -> CommandPaletteAvailability.Unavailable("当前没有正在运行的任务")
                        run.location == null -> CommandPaletteAvailability.Unavailable("请先核对原任务。")
                        else -> CommandPaletteAvailability.Available
                    },
            )

        return list
    }

    private fun settingItem(
        id: String,
        route: CommandPaletteSettingRoute,
        subtitle: String,
        aliases: List<String>,
        icon: AppIconName,
        scope: CommandPaletteScope,
        keywords: List<String> = emptyList(),
        category: CommandPaletteCategory = CommandPaletteCategory.SETTING,
        priority: Int = category.defaultPriority,
        title: String = route.titleZh,
    ): CommandPaletteItem =
        CommandPaletteItem(
            id = id,
            category = category,
            title = title,
            englishTitle = route.titleEn,
            subtitle = subtitle,
            aliases = aliases + listOf(route.titleZh, route.titleEn, "settings", "设置"),
            keywords = keywords,
            icon = icon,
            target =
                CommandPaletteTarget.OpenSetting(
                    route = route,
                    profileId = scope.profileId,
                    serverOrigin = scope.serverOrigin.ifBlank { null },
                ),
            safety = CommandPaletteExecutionSafety.NAVIGATE_ONLY,
            scope = scope,
            basePriority = priority,
        )

    private fun systemActionItem(
        id: String,
        action: CommandPaletteSystemAction,
        subtitle: String,
        aliases: List<String>,
        icon: AppIconName,
        scope: CommandPaletteScope,
        profileId: String? = scope.profileId,
        sessionId: String? = scope.sessionId,
        availability: CommandPaletteAvailability = CommandPaletteAvailability.Available,
        priority: Int = CommandPaletteCategory.SYSTEM_ACTION.defaultPriority,
    ): CommandPaletteItem =
        CommandPaletteItem(
            id = id,
            category = CommandPaletteCategory.SYSTEM_ACTION,
            title = action.titleZh,
            englishTitle = action.titleEn,
            subtitle = subtitle,
            aliases = aliases + listOf(action.titleZh, action.titleEn),
            icon = icon,
            target =
                CommandPaletteTarget.RunSystemAction(
                    action = action,
                    profileId = profileId,
                    sessionId = sessionId,
                    serverOrigin = scope.serverOrigin.ifBlank { null },
                ),
            safety = action.safety,
            confirmationMessage = action.confirmationMessage,
            availability = availability,
            scope = scope,
            basePriority = priority,
        )

    private fun activeRunItem(
        action: CommandPaletteActiveRunAction,
        subtitle: String,
        aliases: List<String>,
        run: CommandPaletteActiveRunSnapshot,
        scope: CommandPaletteScope,
        icon: AppIconName,
        badge: String? = null,
    ): CommandPaletteItem =
        CommandPaletteItem(
            id = "active_run:${action.name.lowercase(Locale.ROOT)}",
            category = CommandPaletteCategory.ACTIVE_RUN,
            title = action.titleZh,
            englishTitle = action.titleEn,
            subtitle = subtitle,
            aliases = aliases + listOf(action.titleZh, action.titleEn, "active", "run", "当前"),
            badge = badge,
            icon = icon,
            target =
                CommandPaletteTarget.RunActiveRunAction(
                    action,
                    run.runId,
                    run.sessionId,
                    run.location,
                    reviewed =
                        when (action) {
                            CommandPaletteActiveRunAction.INSPECT_SUBAGENTS -> run.childRun
                            CommandPaletteActiveRunAction.REVIEW_PENDING_APPROVAL -> run.approval
                            CommandPaletteActiveRunAction.REVIEW_PENDING_CLARIFICATION -> run.clarification
                            else -> null
                        },
                    recovery = run.recovery.takeIf { action == CommandPaletteActiveRunAction.INSPECT_ERROR_RECOVERY },
                ),
            safety = action.safety,
            availability =
                when (action) {
                    CommandPaletteActiveRunAction.STOP_CURRENT_TURN -> run.stopUnavailable
                    CommandPaletteActiveRunAction.STEER_ACTIVE_RUN -> run.steerUnavailable
                    else -> null
                }?.let { CommandPaletteAvailability.Unavailable(it) } ?: CommandPaletteAvailability.Available,
            confirmationMessage =
                action.confirmationMessage?.let { message ->
                    listOf(run.statusSummary, message, run.stopImpact).filter { it.isNotBlank() }.joinToString("\n")
                },
            scope = scope,
            basePriority = 110,
        )
}

/**
 * Bilingual Chinese + English + alias + fuzzy matching & recency/frequency ranking engine.
 */
internal class CommandPaletteSearchEngine(
    private val usageTracker: CommandPaletteUsageTracker? = null,
    private val nowProvider: () -> Long = System::currentTimeMillis,
) {
    fun search(
        items: List<CommandPaletteItem>,
        query: String,
        scopeKey: String = "",
        categoryFilter: CommandPaletteCategory? = null,
        includeUnavailable: Boolean = true,
        limit: Int = DEFAULT_LIMIT,
        nowMs: Long = nowProvider(),
        checkActive: () -> Unit = {},
    ): List<CommandPaletteSearchHit> {
        val usageMap = usageTracker?.snapshot(scopeKey).orEmpty()
        val scoped =
            items.filter { item ->
                (categoryFilter == null || item.category == categoryFilter) &&
                    (includeUnavailable || item.isAvailable)
            }

        val normalizedQuery = normalizeText(query)
        if (normalizedQuery.isEmpty()) {
            return rankEmptyQuery(scoped, usageMap, nowMs, limit)
        }

        val queryTokens = tokenize(normalizedQuery)
        if (queryTokens.isEmpty()) {
            return rankEmptyQuery(scoped, usageMap, nowMs, limit)
        }

        val hits = ArrayList<CommandPaletteSearchHit>(scoped.size)
        for (item in scoped) {
            checkActive()
            val match = evaluateItem(item, normalizedQuery, queryTokens) ?: continue
            val usage = usageMap[item.id]
            val usageBoost = computeUsageBoost(usage, nowMs)
            val availabilityAdjust = if (item.isAvailable) 0.0 else -18.0
            val priorityBoost = item.basePriority * 0.15 + if (item.pinned) 6.0 else 0.0
            val finalScore = match.score + usageBoost + priorityBoost + availabilityAdjust
            hits +=
                CommandPaletteSearchHit(
                    item = item,
                    score = finalScore,
                    titleHighlights = match.titleHighlights,
                    matchedBy = match.matchedBy,
                    usageCount = usage?.count ?: 0,
                    lastUsedAtMs = usage?.lastUsedAtMs ?: 0L,
                )
        }

        // A section name is also a discovery keyword for menu preferences. Respect the full name even after frequent use.
        val exactSection =
            scoped
                .firstOrNull { item ->
                    item.isAvailable &&
                        item.target is CommandPaletteTarget.OpenSettingsSection &&
                        (
                            normalizeText(item.title) == normalizedQuery ||
                                normalizeText(item.englishTitle) == normalizedQuery ||
                                item.aliases.any { normalizeText(it) == normalizedQuery }
                        )
                }?.target
        return hits
            .sortedWith(
                compareByDescending<CommandPaletteSearchHit> { it.item.isAvailable && it.item.target == exactSection }
                    .thenByDescending { it.score }
                    .thenByDescending { it.item.isAvailable }
                    .thenByDescending { it.usageCount }
                    .thenByDescending { it.lastUsedAtMs }
                    .thenByDescending { it.item.basePriority }
                    .thenBy { it.item.title },
            ).take(limit)
    }

    private fun rankEmptyQuery(
        items: List<CommandPaletteItem>,
        usageMap: Map<String, CommandPaletteUsageRecord>,
        nowMs: Long,
        limit: Int,
    ): List<CommandPaletteSearchHit> =
        items
            .map { item ->
                val usage = usageMap[item.id]
                val usageBoost = computeUsageBoost(usage, nowMs) * 2.4
                val activeBoost = if (item.category == CommandPaletteCategory.ACTIVE_RUN) 90.0 else 0.0
                val recencyBoost =
                    if (item.updatedAtMs > 0L) {
                        val ageHours = ((nowMs - item.updatedAtMs).coerceAtLeast(0L)) / 3_600_000.0
                        12.0 * exp(-ageHours / 72.0)
                    } else {
                        0.0
                    }
                val availabilityAdjust = if (item.isAvailable) 0.0 else -40.0
                val score =
                    activeBoost + usageBoost + recencyBoost + item.basePriority * 0.6 +
                        (if (item.pinned) 14.0 else 0.0) + availabilityAdjust
                CommandPaletteSearchHit(
                    item = item,
                    score = score,
                    matchedBy =
                        when {
                            item.category == CommandPaletteCategory.ACTIVE_RUN -> "active"
                            usage != null -> "recent"
                            else -> "suggested"
                        },
                    usageCount = usage?.count ?: 0,
                    lastUsedAtMs = usage?.lastUsedAtMs ?: 0L,
                )
            }.sortedWith(
                compareByDescending<CommandPaletteSearchHit> { it.score }
                    .thenByDescending { it.lastUsedAtMs }
                    .thenByDescending { it.usageCount }
                    .thenBy { it.item.title },
            ).take(limit)

    private data class ItemEvaluation(
        val score: Double,
        val titleHighlights: List<CommandPaletteMatchSpan>,
        val matchedBy: String,
    )

    private fun evaluateItem(
        item: CommandPaletteItem,
        normalizedQuery: String,
        queryTokens: List<String>,
    ): ItemEvaluation? {
        val titleNorm = normalizeText(item.title)
        val englishNorm = normalizeText(item.englishTitle)
        val subtitleNorm = normalizeText(item.subtitle)
        val categoryNorm = normalizeText("${item.category.labelZh} ${item.category.labelEn}")
        val aliasNorms =
            buildList {
                if (englishNorm.isNotEmpty()) add(englishNorm)
                item.aliases.forEach { alias ->
                    val norm = normalizeText(alias)
                    if (norm.isNotEmpty()) add(norm)
                }
                item.keywords.forEach { kw ->
                    val norm = normalizeText(kw)
                    if (norm.isNotEmpty()) add(norm)
                }
            }.distinct()

        // Fast exact full-query bonus
        var fullQueryBonus = 0.0
        var primaryMatchKind = ""
        val highlights = mutableListOf<CommandPaletteMatchSpan>()

        when {
            titleNorm == normalizedQuery -> {
                fullQueryBonus = 135.0
                primaryMatchKind = "exact_title"
                highlights += CommandPaletteMatchSpan(0, item.title.length)
            }
            englishNorm == normalizedQuery -> {
                fullQueryBonus = 128.0
                primaryMatchKind = "exact_english"
            }
            aliasNorms.any { it == normalizedQuery } -> {
                fullQueryBonus = 118.0
                primaryMatchKind = "exact_alias"
            }
            titleNorm.startsWith(normalizedQuery) -> {
                fullQueryBonus = 104.0
                primaryMatchKind = "prefix_title"
                findRawHighlight(item.title, normalizedQuery)?.let { highlights += it }
            }
            englishNorm.startsWith(normalizedQuery) -> {
                fullQueryBonus = 96.0
                primaryMatchKind = "prefix_english"
            }
        }

        // Every token in the query must match at least one field (directly, via bilingual
        // synonym expansion, subsequence, or bounded typo distance).
        var tokenScoreTotal = 0.0
        val allWordTokens =
            if (item.category == CommandPaletteCategory.MESSAGE) {
                emptyList()
            } else {
                (tokenize(titleNorm) + tokenize(englishNorm) + aliasNorms.flatMap(::tokenize) + tokenize(subtitleNorm))
                    .distinct()
            }

        for (token in queryTokens) {
            val expanded = expandBilingualTerms(token)
            var bestTokenScore = 0.0
            var tokenKind = ""

            for ((termIndex, term) in expanded.withIndex()) {
                val isOriginal = termIndex == 0
                val penalty = if (isOriginal) 1.0 else 0.86

                val candidate =
                    scoreSingleTerm(
                        rawTitle = item.title,
                        titleNorm = titleNorm,
                        englishNorm = englishNorm,
                        aliasNorms = aliasNorms,
                        subtitleNorm = subtitleNorm,
                        categoryNorm = categoryNorm,
                        allWordTokens = allWordTokens,
                        term = term,
                        allowFuzzy = isOriginal && item.category != CommandPaletteCategory.MESSAGE,
                        collectHighlights = isOriginal,
                        highlightsOut = highlights,
                    )
                if (candidate != null) {
                    val weighted = candidate.first * penalty
                    if (weighted > bestTokenScore) {
                        bestTokenScore = weighted
                        tokenKind = if (isOriginal) candidate.second else "bilingual_alias"
                    }
                }
            }

            if (bestTokenScore <= 0.0) return null
            tokenScoreTotal += bestTokenScore
            if (primaryMatchKind.isEmpty()) primaryMatchKind = tokenKind
        }

        val averagedTokenScore = tokenScoreTotal / queryTokens.size
        val multiTokenBonus = if (queryTokens.size > 1) min(18.0, (queryTokens.size - 1) * 6.0) else 0.0
        val totalScore = fullQueryBonus + averagedTokenScore + multiTokenBonus
        return ItemEvaluation(
            score = totalScore,
            titleHighlights = mergeSpans(highlights),
            matchedBy = primaryMatchKind.ifEmpty { "match" },
        )
    }

    private fun scoreSingleTerm(
        rawTitle: String,
        titleNorm: String,
        englishNorm: String,
        aliasNorms: List<String>,
        subtitleNorm: String,
        categoryNorm: String,
        allWordTokens: List<String>,
        term: String,
        allowFuzzy: Boolean,
        collectHighlights: Boolean,
        highlightsOut: MutableList<CommandPaletteMatchSpan>,
    ): Pair<Double, String>? {
        val bare = term.removePrefix("/")
        if (bare.isEmpty()) return null

        // 1. Direct title match
        if (titleNorm == term || titleNorm == bare) {
            if (collectHighlights) highlightsOut += CommandPaletteMatchSpan(0, rawTitle.length)
            return 100.0 to "exact_title"
        }
        if (titleNorm.startsWith(term) || titleNorm.startsWith(bare)) {
            if (collectHighlights) findRawHighlight(rawTitle, bare)?.let { highlightsOut += it }
            return 88.0 to "prefix_title"
        }
        val titleWordHit = tokenize(titleNorm).any { it.startsWith(bare) }
        if (titleWordHit) {
            if (collectHighlights) findRawHighlight(rawTitle, bare)?.let { highlightsOut += it }
            return 82.0 to "word_prefix_title"
        }
        if (titleNorm.contains(bare)) {
            if (collectHighlights) findRawHighlight(rawTitle, bare)?.let { highlightsOut += it }
            return 74.0 to "substring_title"
        }

        // 2. English title & explicit aliases
        if (englishNorm == term || englishNorm == bare) return 94.0 to "exact_english"
        if (englishNorm.startsWith(term) || englishNorm.startsWith(bare)) return 84.0 to "prefix_english"
        if (englishNorm.contains(bare)) return 72.0 to "substring_english"

        for (alias in aliasNorms) {
            if (alias == term || alias == bare) return 86.0 to "exact_alias"
            if (alias.startsWith(term) || alias.startsWith(bare)) return 76.0 to "prefix_alias"
            if (alias.contains(bare)) return 66.0 to "substring_alias"
        }

        // 3. Subtitle & category
        if (subtitleNorm.contains(bare)) return 58.0 to "subtitle"
        if (categoryNorm.contains(bare)) return 52.0 to "category"

        if (!allowFuzzy) return null

        // 4. Fuzzy subsequence (for initials/abbreviations like "exag", "sbmd", "moxg")
        if (bare.length >= 2 && bare.all { it.isLetterOrDigit() }) {
            val targets = listOf(titleNorm, englishNorm) + aliasNorms
            var bestSubseq = 0.0
            for (candidate in targets) {
                val subseq = subsequenceScore(bare, candidate)
                if (subseq > bestSubseq) bestSubseq = subseq
            }
            if (bestSubseq > 0.0) return bestSubseq to "fuzzy_subsequence"
        }

        // 5. Bounded Damerau-Levenshtein typo tolerance (e.g., "modle" -> "model", "exprot" -> "export")
        if (bare.length >= 4 && bare.all { it.code < 128 && it.isLetterOrDigit() }) {
            val maxDist = if (bare.length >= 7) 2 else 1
            var bestDist = Int.MAX_VALUE
            for (word in allWordTokens) {
                if (word.length < 3 || word.any { it.code >= 128 }) continue
                if (kotlin.math.abs(word.length - bare.length) > maxDist) continue
                val d = damerauLevenshtein(bare, word, maxDist)
                if (d < bestDist) bestDist = d
            }
            if (bestDist <= maxDist) {
                val typoScore = if (bestDist == 1) 50.0 else 38.0
                return typoScore to "fuzzy_typo"
            }
        }

        return null
    }

    private fun computeUsageBoost(
        usage: CommandPaletteUsageRecord?,
        nowMs: Long,
    ): Double {
        if (usage == null || usage.count <= 0) return 0.0
        val ageHours = ((nowMs - usage.lastUsedAtMs).coerceAtLeast(0L)) / 3_600_000.0
        val recencyDecay = exp(-ageHours / HALF_LIFE_HOURS)
        val frequencyTerm = ln(1.0 + usage.count.toDouble()) * 14.0
        val recencyTerm = recencyDecay * 18.0
        return (frequencyTerm * (0.45 + 0.55 * recencyDecay)) + recencyTerm
    }

    private fun expandBilingualTerms(token: String): List<String> {
        val bare = token.removePrefix("/")
        val extras = BILINGUAL_SYNONYMS[bare].orEmpty()
        return if (extras.isEmpty()) listOf(token) else listOf(token) + extras
    }

    private fun subsequenceScore(
        needle: String,
        haystack: String,
    ): Double {
        if (needle.isEmpty() || haystack.length < needle.length) return 0.0
        var nIdx = 0
        var consecutive = 0
        var boundaryHits = 0
        var firstHit = -1
        var lastHit = -1
        for (hIdx in haystack.indices) {
            if (haystack[hIdx] == needle[nIdx]) {
                if (firstHit < 0) firstHit = hIdx
                if (lastHit >= 0 && hIdx == lastHit + 1) consecutive++
                if (hIdx == 0 || !haystack[hIdx - 1].isLetterOrDigit()) boundaryHits++
                lastHit = hIdx
                nIdx++
                if (nIdx == needle.length) break
            }
        }
        if (nIdx < needle.length) return 0.0
        val span = (lastHit - firstHit + 1).coerceAtLeast(needle.length)
        val density = needle.length.toDouble() / span.toDouble()
        // Reject overly sparse accidental matches across long sentences
        if (density < 0.25 && boundaryHits < needle.length) return 0.0
        return 34.0 + density * 16.0 + boundaryHits * 3.0 + consecutive * 1.5
    }

    private fun damerauLevenshtein(
        a: String,
        b: String,
        limit: Int,
    ): Int {
        val m = a.length
        val n = b.length
        val outside = limit + 1
        if (kotlin.math.abs(m - n) > limit) return outside

        // An accepted match stays within |j - i| <= limit. Keep one guard on either side
        // and a second previous row for adjacent transpositions, even for long pasted titles.
        val center = limit + 1
        val width = 2 * limit + 3
        var older = IntArray(width) { outside }
        var previous = IntArray(width) { outside }
        var current = IntArray(width)
        for (j in 0..min(n, limit)) previous[center + j] = j
        for (i in 1..m) {
            current.fill(outside)
            if (i <= limit) current[center - i] = i
            var rowMin = min(i, outside)
            for (j in maxOf(1, i - limit)..min(n, i + limit)) {
                val slot = center + (j - i)
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                var best = minOf(previous[slot + 1] + 1, current[slot - 1] + 1, previous[slot] + cost)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                    best = min(best, older[slot] + 1)
                }
                current[slot] = best
                rowMin = min(rowMin, best)
            }
            if (rowMin > limit) return outside
            val reusable = older
            older = previous
            previous = current
            current = reusable
        }
        return min(previous[center + (n - m)], outside)
    }

    private fun findRawHighlight(
        raw: String,
        needleNorm: String,
    ): CommandPaletteMatchSpan? {
        if (needleNorm.isEmpty()) return null
        val lowerRaw = raw.lowercase(Locale.ROOT)
        val start = lowerRaw.indexOf(needleNorm)
        if (start < 0) return null
        val end = (start + needleNorm.length).coerceAtMost(raw.length)
        return CommandPaletteMatchSpan(start, end)
    }

    private fun mergeSpans(spans: List<CommandPaletteMatchSpan>): List<CommandPaletteMatchSpan> {
        if (spans.size <= 1) return spans
        val sorted = spans.sortedBy { it.start }
        val merged = mutableListOf(sorted.first())
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            val prev = merged.last()
            if (next.start <= prev.endExclusive) {
                merged[merged.lastIndex] =
                    CommandPaletteMatchSpan(prev.start, maxOf(prev.endExclusive, next.endExclusive))
            } else {
                merged += next
            }
        }
        return merged
    }

    companion object {
        private const val DEFAULT_LIMIT = 80
        private const val HALF_LIFE_HOURS = 168.0 // 7 days

        private val TOKEN_SPLIT = Regex("[\\s\\p{Z}_\\-·:：,，/|]+")

        internal fun normalizeText(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT)

        internal fun tokenize(normalized: String): List<String> = normalized.split(TOKEN_SPLIT).filter { it.isNotEmpty() }.distinct()

        private val BILINGUAL_SYNONYMS: Map<String, List<String>> =
            mapOf(
                "模型" to listOf("model", "models", "llm"),
                "model" to listOf("模型", "models", "llm"),
                "models" to listOf("model", "模型", "llm"),
                "moxing" to listOf("模型", "model"),
                "导出" to listOf("export", "backup", "备份"),
                "export" to listOf("导出", "backup", "备份"),
                "daochu" to listOf("导出", "export", "backup"),
                "备份" to listOf("backup", "export", "导出", "restore"),
                "backup" to listOf("备份", "export", "导出", "restore"),
                "提供商" to listOf("provider", "providers", "供应商", "model"),
                "供应商" to listOf("provider", "providers", "提供商", "model"),
                "provider" to listOf("提供商", "供应商", "providers"),
                "子代理" to listOf("subagent", "subagents", "agent"),
                "subagent" to listOf("子代理", "agent"),
                "辅助" to listOf("auxiliary", "aux", "helper"),
                "辅助模型" to listOf("auxiliary models", "auxiliary", "model"),
                "auxiliary" to listOf("辅助", "辅助模型"),
                "用量" to listOf("usage", "stats", "tokens", "cost", "统计", "费用", "账单", "花钱"),
                "账单" to listOf("usage", "billing", "cost", "plan", "费用", "花钱", "用量"),
                "usage" to listOf("用量", "统计", "费用", "账单", "stats", "tokens"),
                "余额" to listOf("balance", "quota", "credits", "plan", "额度", "套餐"),
                "额度" to listOf("quota", "balance", "credits", "plan", "余额", "套餐"),
                "balance" to listOf("余额", "额度", "quota", "credits"),
                "quota" to listOf("额度", "余额", "balance", "plan"),
                "设置" to listOf("settings", "config", "preferences"),
                "settings" to listOf("设置", "config"),
                "主题" to listOf("theme", "appearance", "外观", "themepack", "黑夜", "调大字"),
                "黑夜" to listOf("dark", "dark mode", "theme", "深色", "夜间", "外观"),
                "调大字" to listOf("font", "size", "字号", "外观", "大字"),
                "theme" to listOf("主题", "外观", "appearance"),
                "记忆" to listOf("memory", "starmap", "星图", "忘记", "纠正", "习惯"),
                "忘记" to listOf("memory", "记忆", "删除记忆", "纠正"),
                "纠正" to listOf("memory", "记忆", "忘记", "习惯"),
                "习惯" to listOf("memory", "记忆", "偏好"),
                "memory" to listOf("记忆", "星图", "starmap"),
                "没声音" to listOf("voice", "tts", "朗读", "声音", "音色"),
                "换声音" to listOf("voice", "tts", "朗读", "声音", "音色"),
                "文件夹" to listOf("files", "folder", "共享文件夹", "指定文件夹", "权限"),
                "deepseek" to listOf("provider", "model", "供应商", "密钥"),
                "openai" to listOf("provider", "model", "供应商", "密钥"),
                "会话" to listOf("session", "chat", "conversation", "对话"),
                "session" to listOf("会话", "对话", "chat"),
                "消息" to listOf("message", "messages", "chat", "聊天记录"),
                "message" to listOf("消息", "聊天记录"),
                "工作组" to listOf("workgroup", "group", "team", "群"),
                "workgroup" to listOf("工作组", "group"),
                "项目" to listOf("project", "workspace", "工作区"),
                "project" to listOf("项目", "工作区"),
                "成果" to listOf("artifact", "artifacts", "report", "产物", "报告"),
                "artifact" to listOf("成果", "产物", "报告"),
                "文件" to listOf("file", "files", "document"),
                "file" to listOf("文件"),
                "技能" to listOf("skill", "skills"),
                "skill" to listOf("技能", "skills"),
                "工具" to listOf("tool", "tools", "mcp"),
                "tool" to listOf("工具", "tools", "mcp"),
                "插件" to listOf("plugin", "plugins", "connector", "连接器"),
                "plugin" to listOf("插件", "连接器", "connector"),
                "定时" to listOf("cron", "schedule", "routine", "定时任务"),
                "cron" to listOf("定时", "定时任务", "schedule", "routine"),
                "日志" to listOf("logs", "log", "diagnostics"),
                "logs" to listOf("日志"),
                "诊断" to listOf("doctor", "diagnostics", "troubleshoot", "健康检查"),
                "doctor" to listOf("诊断", "健康检查"),
                "停止" to listOf("stop", "abort", "cancel", "中止"),
                "stop" to listOf("停止", "中止"),
                "重试" to listOf("retry", "recover", "恢复"),
                "retry" to listOf("重试", "恢复"),
                "终端" to listOf("terminal", "pty", "console"),
                "terminal" to listOf("终端"),
            )
    }
}
