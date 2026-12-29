package app.hermes.android

/**
 * Chapter 5 progressive-disclosure navigation groups for all Hermes v1.0.8 parity features.
 * Ordinary users stay in clean Chat / Inbox / Workbench / Settings; power users reach every
 * workspace, developer tool, and diagnostic view via Settings Hub, Workbench quick bar, or Cmd+K.
 */
internal enum class ParityRouteGroup(
    val title: String,
    val subtitle: String,
) {
    ACCOUNT_AND_CONNECTION("账号与连接", "Nous 账号套餐、多 Gateway / SSH / 云端实例"),
    MODELS_AND_PROVIDERS("模型与供应商", "模型供应商、辅助路由与本机 llama.cpp"),
    CAPABILITIES_AND_MEMORY("能力、记忆与渠道", "插件、技能、记忆编辑器、星图与消息渠道"),
    WORKSPACE_AND_INBOX("工作空间与收件箱", "看板、例行收件箱、指挥中心、用量、模板与导入"),
    EXPERIENCE_AND_PRIVACY("外观、语言与手机授权", "Hermes 主题、多语言 RTL、自动归档与手机能力授权"),
    DEVELOPER_TOOLS("高级 / 开发者工具", "工作区文件、实时语音、Git 审查、终端、Bot 桌面与密钥库"),
    SYSTEM_AND_DIAGNOSTICS("系统与诊断", "系统健康检查、Doctor、安全审计与运行日志"),
}

internal sealed interface ParityRoute {
    data object AccountPlan : ParityRoute

    data class BotDistribution(
        val importing: Boolean,
    ) : ParityRoute

    data object GatewayConnections : ParityRoute

    data object Providers : ParityRoute

    data object ModelAdvanced : ParityRoute

    data object LocalModels : ParityRoute

    data object CommandCenter : ParityRoute

    data object Kanban : ParityRoute

    data object RoutinesInbox : ParityRoute

    data object Analytics : ParityRoute

    data object Plugins : ParityRoute

    data object SkillCurator : ParityRoute

    data object MemoryEditor : ParityRoute

    data object StarMap : ParityRoute

    data object HostedConnectors : ParityRoute

    data object MessagingChannels : ParityRoute

    data object TelegramQuickSetup : ParityRoute

    data class WorkspaceFiles(
        val initialPath: String? = null,
    ) : ParityRoute

    data object LiveVoice : ParityRoute

    data object MobileGrants : ParityRoute

    data object ThemeGallery : ParityRoute

    data object LanguageSettings : ParityRoute

    data object AutoArchive : ParityRoute

    data object GitReview : ParityRoute

    data object Terminal : ParityRoute

    data object BotScreen : ParityRoute

    data class VaultAndConfig(
        val initialTab: VaultConfigTab = VaultConfigTab.VAULT,
    ) : ParityRoute

    data object SystemDiagnostics : ParityRoute

    data object LogsViewer : ParityRoute

    data object ForeignSessionImport : ParityRoute

    data object TaskTemplates : ParityRoute

    data object OnboardingReplay : ParityRoute
}

internal data class ParityRouteCatalogEntry(
    val route: ParityRoute,
    val group: ParityRouteGroup,
    val title: String,
    val subtitle: String,
    val keywords: List<String>,
)

internal val PARITY_ROUTE_CATALOG: List<ParityRouteCatalogEntry> =
    listOf(
        ParityRouteCatalogEntry(
            route = ParityRoute.BotDistribution(importing = false),
            group = ParityRouteGroup.MODELS_AND_PROVIDERS,
            title = "导入与导出 Bot",
            subtitle = "导出当前 Bot 配置包或从文件导入 Bot",
            keywords = listOf("bot", "agent", "import", "export", "distribution", "导入", "导出", "助手", "备份助手", "分享助手", "迁移"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.AccountPlan,
            group = ParityRouteGroup.ACCOUNT_AND_CONNECTION,
            title = "账号与套餐额度",
            subtitle = "Nous 订阅、余额充值、自动续费与免费额度",
            keywords = listOf("account", "plan", "billing", "nous", "quota", "账号", "套餐", "充值", "订阅", "续费", "会员", "余额"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.GatewayConnections,
            group = ParityRouteGroup.ACCOUNT_AND_CONNECTION,
            title = "多 Gateway 与云端连接",
            subtitle = "URL / SSH 隧道、OAuth 与云端智能体实例",
            keywords = listOf("gateway", "ssh", "cloud", "server", "connection", "网关", "服务器", "远程电脑", "连电脑", "切换服务器", "家里电脑"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.Providers,
            group = ParityRouteGroup.MODELS_AND_PROVIDERS,
            title = "模型供应商与凭据池",
            subtitle = "四层供应商目录、自定义端点、OAuth 与 Key 轮换",
            keywords =
                listOf(
                    "provider",
                    "api",
                    "key",
                    "ollama",
                    "lmstudio",
                    "供应商",
                    "模型",
                    "密钥",
                    "填密钥",
                    "换模型",
                    "deepseek",
                    "openai",
                    "claude",
                    "gemini",
                    "api key",
                    "服务商",
                ),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.ModelAdvanced,
            group = ParityRouteGroup.MODELS_AND_PROVIDERS,
            title = "高级模型与辅助路由",
            subtitle = "9 级思考深度、快速模式、故障转移、MoA 与子代理路由",
            keywords = listOf("model", "reasoning", "auxiliary", "moa", "fallback", "模型", "推理", "思考", "思考深度", "备用模型", "故障转移", "快速模式"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.LocalModels,
            group = ParityRouteGroup.MODELS_AND_PROVIDERS,
            title = "本机 llama.cpp 模型",
            subtitle = "硬件适配检测、HuggingFace GGUF 下载与本机推理服务",
            keywords = listOf("local", "llama", "gguf", "huggingface", "本机模型", "离线模型", "本地模型", "手机模型", "下载模型"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.Plugins,
            group = ParityRouteGroup.CAPABILITIES_AND_MEMORY,
            title = "插件与远程能力中心",
            subtitle = "安装、启停与配置远程插件、MCP 与工具集",
            keywords = listOf("plugin", "mcp", "toolset", "插件", "工具", "扩展", "插件中心", "扩展工具"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.SkillCurator,
            group = ParityRouteGroup.CAPABILITIES_AND_MEMORY,
            title = "技能策展与编辑 (Skill Curator)",
            subtitle = "浏览 Skill Hub、审计、编辑与安装 Bot 技能",
            keywords = listOf("skill", "curator", "hub", "技能", "安装技能", "技能商店", "管理技能", "新技能"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.MemoryEditor,
            group = ParityRouteGroup.CAPABILITIES_AND_MEMORY,
            title = "记忆与用户画像编辑器",
            subtitle = "管理长期记忆条目、画像字段与外部记忆提供方",
            keywords = listOf("memory", "profile", "honcho", "记忆", "画像", "忘记", "删除记忆", "纠正", "习惯", "偏好", "记住", "关于我"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.StarMap,
            group = ParityRouteGroup.CAPABILITIES_AND_MEMORY,
            title = "知识星图 (Star Map)",
            subtitle = "交互式知识图谱探索与脱敏 HML v3 布局分享",
            keywords = listOf("star", "map", "graph", "learning", "星图", "图谱", "记忆关系", "关系图", "知识点"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.HostedConnectors,
            group = ParityRouteGroup.CAPABILITIES_AND_MEMORY,
            title = "托管 OAuth 连接器",
            subtitle = "连接 GitHub / Google / Notion 等外部账号与工具策略",
            keywords = listOf("connector", "oauth", "integration", "连接器", "第三方账号", "授权账号", "github", "google", "notion"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.MessagingChannels,
            group = ParityRouteGroup.CAPABILITIES_AND_MEMORY,
            title = "消息渠道网关",
            subtitle = "配置 Telegram / WhatsApp / Slack / Discord 等多平台渠道",
            keywords = listOf("channel", "telegram", "whatsapp", "discord", "slack", "消息渠道", "聊天软件", "绑定", "飞书", "feishu", "接入"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.TelegramQuickSetup,
            group = ParityRouteGroup.CAPABILITIES_AND_MEMORY,
            title = "Telegram 快捷配对",
            subtitle = "二维码与一键授权快速绑定 Telegram 机器人",
            keywords = listOf("telegram", "qr", "pair", "配对", "tg", "绑定telegram", "扫码", "聊天软件"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.CommandCenter,
            group = ParityRouteGroup.WORKSPACE_AND_INBOX,
            title = "多智能体指挥中心",
            subtitle = "聚合运行中任务、审批、澄清与多服务器队列",
            keywords = listOf("command", "center", "runs", "agents", "指挥中心"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.Kanban,
            group = ParityRouteGroup.WORKSPACE_AND_INBOX,
            title = "任务看板 (Kanban)",
            subtitle = "创建、移动、指派与追踪跨 Bot 协作任务",
            keywords = listOf("kanban", "board", "task", "看板"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.RoutinesInbox,
            group = ParityRouteGroup.WORKSPACE_AND_INBOX,
            title = "例行收件箱 (Routines Inbox)",
            subtitle = "查阅定时任务报告、标为已读并直接回复续做",
            keywords = listOf("inbox", "routines", "cron", "收件箱"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.Analytics,
            group = ParityRouteGroup.WORKSPACE_AND_INBOX,
            title = "模型用量与费用分析",
            subtitle = "Token 消耗趋势、模型占比与实时会话指标",
            keywords = listOf("analytics", "usage", "cost", "token", "用量", "统计", "账单", "花钱", "花费", "费用", "额度", "多少钱"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.TaskTemplates,
            group = ParityRouteGroup.WORKSPACE_AND_INBOX,
            title = "任务模板库",
            subtitle = "复用常用提示词模板与附件预设",
            keywords = listOf("template", "prompt", "模板"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.ForeignSessionImport,
            group = ParityRouteGroup.WORKSPACE_AND_INBOX,
            title = "外部会话导入",
            subtitle = "预览并导入其他客户端或 CLI 的历史会话",
            keywords = listOf("import", "foreign", "session", "导入"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.ThemeGallery,
            group = ParityRouteGroup.EXPERIENCE_AND_PRIVACY,
            title = "外观与主题",
            subtitle = "实时预览、明暗底色、皮肤与壁纸，或导入主题包",
            keywords =
                listOf(
                    "theme",
                    "gallery",
                    "主题",
                    "主题库",
                    "外观",
                    "配色",
                    "深色",
                    "黑夜",
                    "暗色",
                    "夜间",
                    "亮色",
                    "调大字",
                    "字体大小",
                    "护眼",
                    "壁纸",
                    "字号",
                    "阅读",
                ),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.LanguageSettings,
            group = ParityRouteGroup.EXPERIENCE_AND_PRIVACY,
            title = "应用语言与 RTL 方向",
            subtitle = "Android 14 原生应用级语言切换（简体中文 / English / العربية）",
            keywords = listOf("language", "locale", "i18n", "rtl", "arabic", "语言", "英文", "中文", "文字方向", "排版"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.AutoArchive,
            group = ParityRouteGroup.EXPERIENCE_AND_PRIVACY,
            title = "会话自动归档策略",
            subtitle = "配置静默会话自动归档天数并预览影响范围",
            keywords = listOf("archive", "cleanup", "归档", "自动清理", "旧对话"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.MobileGrants,
            group = ParityRouteGroup.EXPERIENCE_AND_PRIVACY,
            title = "手机能力自主授权与账本",
            subtitle = "细粒度日历、提醒、健康、通讯录、定位与后台执行授权",
            keywords = listOf("mobile", "grant", "permission", "health", "calendar", "手机授权", "日历", "提醒", "通讯录", "定位", "后台", "手机数据权限"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.OnboardingReplay,
            group = ParityRouteGroup.EXPERIENCE_AND_PRIVACY,
            title = "使用指南",
            subtitle = "试用对话示例，重看或关闭操作提示",
            keywords = InterfaceSearchTerms.guide,
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.WorkspaceFiles(),
            group = ParityRouteGroup.DEVELOPER_TOOLS,
            title = "工作区文件浏览器",
            subtitle = "查看对话成果、编辑文件、上传或下载",
            keywords = listOf("files", "workspace", "browser", "editor", "文件"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.LiveVoice,
            group = ParityRouteGroup.DEVELOPER_TOOLS,
            title = "实时全双工语音通话",
            subtitle = "Gemini Live / ElevenLabs 实时语音会话与系统 TTS 设置",
            keywords = listOf("voice", "call", "live", "tts", "stt", "语音通话"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.GitReview,
            group = ParityRouteGroup.DEVELOPER_TOOLS,
            title = "Git 变更审查与 Worktree",
            subtitle = "Diff 审查、暂存、提交推送、PR 与多 Worktree 管理",
            keywords = listOf("git", "diff", "pr", "worktree", "branch", "审查"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.Terminal,
            group = ParityRouteGroup.DEVELOPER_TOOLS,
            title = "内置多标签终端",
            subtitle = "宿主机 PTY / Profile 终端与指令安全确认",
            keywords = listOf("terminal", "pty", "shell", "console", "终端"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.BotScreen,
            group = ParityRouteGroup.DEVELOPER_TOOLS,
            title = "Bot 虚拟桌面 (Bot Screen)",
            subtitle = "实时查看与接管 Bot 沙箱虚拟桌面（RFB 3.8）",
            keywords = listOf("desktop", "screen", "vnc", "rfb", "桌面"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.VaultAndConfig(),
            group = ParityRouteGroup.DEVELOPER_TOOLS,
            title = "高级环境配置",
            subtitle = "Vault 保管库、Env、YAML 编辑器、回滚快照与 Webhooks",
            keywords = listOf("vault", "env", "yaml", "config", "webhook", "密钥", "配置", "环境变量", "配置文件", "高级环境配置", "外部通知"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.SystemDiagnostics,
            group = ParityRouteGroup.SYSTEM_AND_DIAGNOSTICS,
            title = "系统状态、诊断与备份",
            subtitle = "Gateway 启停、Doctor、安全审计、备份恢复与脱敏反馈",
            keywords = listOf("diagnostics", "doctor", "audit", "backup", "status", "诊断", "备份", "健康检查", "重启", "服务状态", "恢复"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.LogsViewer,
            group = ParityRouteGroup.SYSTEM_AND_DIAGNOSTICS,
            title = "运行日志查看器",
            subtitle = "实时追踪脱敏服务端日志、按级别筛选并交给 AI 分析",
            keywords = listOf("logs", "viewer", "debug", "日志", "报错", "错误日志", "闪退", "排查"),
        ),
    )
