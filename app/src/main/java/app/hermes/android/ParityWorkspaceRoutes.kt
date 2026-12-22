package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl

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
    EXPERIENCE_AND_PRIVACY("外观、语言与手机授权", "ThemePack v2、多语言 RTL、自动归档与手机能力授权"),
    DEVELOPER_TOOLS("高级 / 开发者工具", "工作区文件、实时语音、Git 审查、终端、Bot 桌面与密钥库"),
    SYSTEM_AND_DIAGNOSTICS("系统与诊断", "系统健康检查、Doctor、安全审计与运行日志"),
}

internal sealed interface ParityRoute {
    data object AccountPlan : ParityRoute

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
            route = ParityRoute.AccountPlan,
            group = ParityRouteGroup.ACCOUNT_AND_CONNECTION,
            title = "账号与套餐额度",
            subtitle = "Nous 订阅、余额充值、自动续费与免费额度",
            keywords = listOf("account", "plan", "billing", "nous", "quota", "账号", "套餐", "充值"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.GatewayConnections,
            group = ParityRouteGroup.ACCOUNT_AND_CONNECTION,
            title = "多 Gateway 与云端连接",
            subtitle = "URL / SSH 隧道、OAuth 与云端智能体实例",
            keywords = listOf("gateway", "ssh", "cloud", "server", "connection", "网关", "服务器"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.Providers,
            group = ParityRouteGroup.MODELS_AND_PROVIDERS,
            title = "模型供应商与凭据池",
            subtitle = "四层供应商目录、自定义端点、OAuth 与 Key 轮换",
            keywords = listOf("provider", "api", "key", "ollama", "lmstudio", "供应商"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.ModelAdvanced,
            group = ParityRouteGroup.MODELS_AND_PROVIDERS,
            title = "高级模型与辅助路由",
            subtitle = "9 级思考深度、快速模式、故障转移、MoA 与子代理路由",
            keywords = listOf("model", "reasoning", "auxiliary", "moa", "fallback", "模型", "推理"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.LocalModels,
            group = ParityRouteGroup.MODELS_AND_PROVIDERS,
            title = "本机 llama.cpp 模型",
            subtitle = "硬件适配检测、HuggingFace GGUF 下载与本机推理服务",
            keywords = listOf("local", "llama", "gguf", "huggingface", "本机模型"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.Plugins,
            group = ParityRouteGroup.CAPABILITIES_AND_MEMORY,
            title = "插件与远程能力中心",
            subtitle = "安装、启停与配置远程插件、MCP 与工具集",
            keywords = listOf("plugin", "mcp", "toolset", "插件", "工具"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.SkillCurator,
            group = ParityRouteGroup.CAPABILITIES_AND_MEMORY,
            title = "技能策展与编辑 (Skill Curator)",
            subtitle = "浏览 Skill Hub、审计、编辑与安装 Bot 技能",
            keywords = listOf("skill", "curator", "hub", "技能"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.MemoryEditor,
            group = ParityRouteGroup.CAPABILITIES_AND_MEMORY,
            title = "记忆与用户画像编辑器",
            subtitle = "管理长期记忆条目、画像字段与外部记忆提供方",
            keywords = listOf("memory", "profile", "honcho", "记忆", "画像"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.StarMap,
            group = ParityRouteGroup.CAPABILITIES_AND_MEMORY,
            title = "知识星图 (Star Map)",
            subtitle = "交互式知识图谱探索与脱敏 HML v3 布局分享",
            keywords = listOf("star", "map", "graph", "learning", "星图", "图谱"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.HostedConnectors,
            group = ParityRouteGroup.CAPABILITIES_AND_MEMORY,
            title = "托管 OAuth 连接器",
            subtitle = "连接 GitHub / Google / Notion 等外部账号与工具策略",
            keywords = listOf("connector", "oauth", "integration", "连接器"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.MessagingChannels,
            group = ParityRouteGroup.CAPABILITIES_AND_MEMORY,
            title = "消息渠道网关",
            subtitle = "配置 Telegram / WhatsApp / Slack / Discord 等多平台渠道",
            keywords = listOf("channel", "telegram", "whatsapp", "discord", "slack", "消息渠道"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.TelegramQuickSetup,
            group = ParityRouteGroup.CAPABILITIES_AND_MEMORY,
            title = "Telegram 快捷配对",
            subtitle = "二维码与一键授权快速绑定 Telegram 机器人",
            keywords = listOf("telegram", "qr", "pair", "配对"),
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
            keywords = listOf("analytics", "usage", "cost", "token", "用量", "统计"),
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
            title = "主题画廊 (ThemePack v2)",
            subtitle = "14 套精选预设、OKLCH 强调色重染与 VS Code 主题导入",
            keywords = listOf("theme", "gallery", "oklch", "vscode", "主题", "外观"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.LanguageSettings,
            group = ParityRouteGroup.EXPERIENCE_AND_PRIVACY,
            title = "应用语言与 RTL 方向",
            subtitle = "Android 14 原生应用级语言切换（简体中文 / English / العربية）",
            keywords = listOf("language", "locale", "i18n", "rtl", "arabic", "语言"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.AutoArchive,
            group = ParityRouteGroup.EXPERIENCE_AND_PRIVACY,
            title = "会话自动归档策略",
            subtitle = "配置静默会话自动归档天数并预览影响范围",
            keywords = listOf("archive", "cleanup", "归档"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.MobileGrants,
            group = ParityRouteGroup.EXPERIENCE_AND_PRIVACY,
            title = "手机能力自主授权与账本",
            subtitle = "细粒度日历、提醒、健康、通讯录、定位与后台执行授权",
            keywords = listOf("mobile", "grant", "permission", "health", "calendar", "手机授权"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.OnboardingReplay,
            group = ParityRouteGroup.EXPERIENCE_AND_PRIVACY,
            title = "重播首次引导",
            subtitle = "重新体验连接、命名、主题与核心能力入门引导",
            keywords = listOf("onboarding", "guide", "tutorial", "引导"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.WorkspaceFiles(),
            group = ParityRouteGroup.DEVELOPER_TOOLS,
            title = "工作区文件浏览器",
            subtitle = "浏览远端目录、文本编辑、上传下载与产物追踪",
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
            title = "密钥库、环境变量与配置",
            subtitle = "Vault 保管库、Env、YAML 编辑器、回滚快照与 Webhooks",
            keywords = listOf("vault", "env", "yaml", "config", "webhook", "密钥", "配置"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.SystemDiagnostics,
            group = ParityRouteGroup.SYSTEM_AND_DIAGNOSTICS,
            title = "系统状态、诊断与备份",
            subtitle = "Gateway 启停、Doctor、安全审计、备份恢复与脱敏反馈",
            keywords = listOf("diagnostics", "doctor", "audit", "backup", "status", "诊断", "备份"),
        ),
        ParityRouteCatalogEntry(
            route = ParityRoute.LogsViewer,
            group = ParityRouteGroup.SYSTEM_AND_DIAGNOSTICS,
            title = "运行日志查看器",
            subtitle = "实时追踪脱敏服务端日志、按级别筛选并交给 AI 分析",
            keywords = listOf("logs", "viewer", "debug", "日志"),
        ),
    )

internal fun countRoutinesInboxUnread(
    snapshots: Map<String, RoutinesInboxSnapshot>,
    allowedProfiles: Set<String>,
): Int =
    snapshots.entries
        .filter { (profile, _) -> profile in allowedProfiles }
        .sumOf { (_, snapshot) -> snapshot.items.count { it.unread } }

internal fun combineRoutinesInboxSnapshots(
    snapshots: Map<String, RoutinesInboxSnapshot>,
    allowedProfiles: Set<String>,
): RoutinesInboxSnapshot {
    val allowed = snapshots.filterKeys { it in allowedProfiles }
    if (allowed.isEmpty()) return RoutinesInboxSnapshot()
    val items = allowed.values.flatMap { it.items }.sortedByDescending { it.deliveredAtEpochSec }
    return RoutinesInboxSnapshot(
        supported = allowed.values.any { it.supported },
        items = items,
        loading = allowed.values.any { it.loading },
        error = allowed.values.firstNotNullOfOrNull { it.error },
    )
}

internal fun buildGatewayRpcCaller(
    api: Api,
    profile: String?,
): GatewayRpcCaller =
    GatewayRpcCaller { method, params, beforeSend ->
        val cleanProfile =
            profile?.trim()?.takeIf { nativeProfileName.matches(it) && it !in setOf("all", "current") }
                ?: api.nativeGateway.currentProfile
                ?: "default"
        api.nativeGateway.callParityTool(
            profile = cleanProfile,
            method = method,
            params = params,
            beforeSend = beforeSend,
        )
    }

internal fun resolveEnrolledMobileGrantSubject(
    context: Context,
    api: Api,
    dashboardAccount: DashboardAccount?,
    profile: String?,
): MobileGrantSubject? {
    val storage = dashboardAccount?.storage ?: return null
    val cleanProfile = profile?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val enrolledDeviceId =
        runCatching { MobileRegistration(context, storage, cleanProfile, previous = false).deviceId }
            .getOrNull()
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: return null
    return MobileGrantSubject(
        serverOrigin = api.origin.toString().trimEnd('/'),
        accountIdentity = storage.identity,
        deviceId = enrolledDeviceId,
        botProfile = cleanProfile,
    )
}

@Composable
internal fun ParityKanbanSplitPane(
    wave2: Wave2WorkspaceController,
    uiAuth: Int,
    authorizedBots: List<Pair<String, String>>,
    isSplitSecondary: Boolean,
    onBack: () -> Unit,
    onQuoteToChat: (String) -> Unit,
    onUnauthorized: (Int) -> Unit,
) {
    val authorizedSet = remember(authorizedBots) { authorizedBots.mapTo(mutableSetOf()) { it.first } }
    LaunchedEffect(uiAuth) {
        if (!wave2.kanbanAvailable && !wave2.kanbanSnapshot.loading) {
            wave2.probeAndLoadKanban(authGen = uiAuth, onUnauthorized = onUnauthorized)
        }
    }
    KanbanBoardScreen(
        snapshot = wave2.kanbanSnapshot,
        onBack = onBack,
        isSplitSecondary = isSplitSecondary,
        authorizedBots = authorizedBots,
        onSelectBoard = { slug -> wave2.selectKanbanBoard(slug, uiAuth, onUnauthorized) },
        onRefresh = {
            wave2.probeAndLoadKanban(
                authGen = uiAuth,
                preferredSlug = wave2.kanbanSnapshot.activeBoardSlug,
                onUnauthorized = onUnauthorized,
            )
        },
        onLoadTaskDetail = { taskId -> wave2.loadKanbanTaskDetail(taskId, uiAuth, onUnauthorized) },
        onCreateTask = { draft -> wave2.createKanbanTask(draft, authorizedSet, uiAuth, onUnauthorized) },
        onUpdateTask = { taskId, draft -> wave2.updateKanbanTask(taskId, draft, authorizedSet, uiAuth, onUnauthorized) },
        onMoveTask = { taskId, targetStatus -> wave2.moveKanbanTask(taskId, targetStatus, uiAuth, onUnauthorized) },
        onReassignTask = { taskId, targetProfile ->
            wave2.reassignKanbanTask(taskId, targetProfile, authorizedSet, uiAuth, onUnauthorized)
        },
        onAddComment = { taskId, body -> wave2.addKanbanComment(taskId, body, uiAuth, onUnauthorized) },
        onTerminateRun = { runId -> wave2.terminateKanbanRun(runId, uiAuth, onUnauthorized) },
        onQuoteToChat = onQuoteToChat,
    )
}

@Composable
internal fun ParityAnalyticsSplitPane(
    wave2: Wave2WorkspaceController,
    profile: String?,
    uiAuth: Int,
    online: Boolean,
    isSplitPane: Boolean,
    onBack: () -> Unit,
    onUnauthorized: (Int) -> Unit,
) {
    val owner = remember(wave2, profile, uiAuth) { wave2.analyticsOwner(profile, uiAuth) }
    if (owner == null) {
        ProfileSettingsLayout("模型用量与统计", onBack) {
            SettingsNoticeCard(text = "请先选择可访问的 Bot 查看用量统计。", tone = HermesBadgeTone.Neutral)
        }
        return
    }
    val days = wave2.usage.selectedDays(owner)
    LaunchedEffect(owner, online) {
        wave2.usage.prepare(owner, online = online, onUnauthorized = onUnauthorized)
    }
    AnalyticsScreen(
        snapshot = wave2.usage.forOwner(owner),
        isSplitPane = isSplitPane,
        onSelectPeriodDays = { wave2.usage.select(owner, it) },
        onRefresh = { wave2.usage.prepare(owner, online = online, forceDays = days, onUnauthorized = onUnauthorized) },
        onBack = onBack,
    )
}

@Composable
internal fun ParityRoutinesInboxSplitPane(
    sprint: SprintWorkspaceController,
    authorizedBots: List<Pair<String, String>>,
    avatars: Map<String, Bitmap>,
    uiAuth: Int,
    online: Boolean,
    isSplitSecondary: Boolean,
    onBack: () -> Unit,
    onContinueInChat: (profile: String, sessionId: String, reply: String) -> Unit,
    onUnauthorized: (Int) -> Unit,
) {
    val allowedProfiles = remember(authorizedBots) { authorizedBots.map { it.first } }
    val allowedSet = remember(allowedProfiles) { allowedProfiles.toSet() }
    val profileLabels = remember(authorizedBots) { authorizedBots.toMap() }
    val combined = combineRoutinesInboxSnapshots(sprint.routinesSnapshots, allowedSet)
    LaunchedEffect(allowedProfiles, uiAuth) {
        if (allowedProfiles.isNotEmpty() && combined.items.isEmpty() && !combined.loading) {
            sprint.refreshRoutinesInbox(allowedProfiles, uiAuth, onUnauthorized)
        }
    }
    RoutinesInboxScreen(
        snapshot = combined,
        onRefresh = { sprint.refreshRoutinesInbox(allowedProfiles, uiAuth, onUnauthorized) },
        onBack = onBack,
        online = online,
        showProfileBadge = allowedProfiles.size > 1,
        profileLabels = profileLabels,
        avatars = avatars,
        loadBodyResult = { item -> sprint.loadRoutineBodyResult(item, uiAuth, onUnauthorized) },
        onMarkRead = { item -> sprint.markRoutineRead(item, uiAuth, onUnauthorized) },
        onReplyAndContinue = { item, reply ->
            onContinueInChat(item.profile, item.sessionId, reply)
            sprint.saveRoutineReplyDraft(item.profile, item.sessionId, "")
            Result.success(Unit)
        },
        loadReplyDraft = { prof, sid -> sprint.loadRoutineReplyDraft(prof, sid) },
        saveReplyDraft = { prof, sid, text -> sprint.saveRoutineReplyDraft(prof, sid, text) },
        clearReplyDraft = { prof, sid -> sprint.saveRoutineReplyDraft(prof, sid, "") },
        deniedBodyKeys = sprint.effectiveDeniedRoutineBodyKeys(),
        onBodyDeniedChanged = { prof, sid, denied -> sprint.setRoutineBodyDenied(prof, sid, denied) },
        emptyBodyKeys = sprint.emptyRoutineBodies.keys.toSet(),
        onBodyEmptyChanged = { prof, sid, empty -> sprint.setRoutineBodyEmpty(prof, sid, empty) },
        isSplitSecondary = isSplitSecondary,
    )
}

@Composable
internal fun ParityRouteHost(
    route: ParityRoute,
    api: Api,
    accountKey: String,
    dashboardAccount: DashboardAccount?,
    activeProfile: String,
    activeProfileLabel: String,
    authorizedBots: List<Pair<String, String>>,
    avatars: Map<String, Bitmap>,
    session: SessionState,
    profiles: BotProfileStore,
    templates: TaskTemplateStore,
    attachments: ComposerAttachmentStore,
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    capabilityClient: CapabilityManagementClient,
    memoryClient: MemoryEditorClient,
    localeManager: AppLocaleManager,
    themeV2Store: ThemeV2Store,
    themePreferences: HermesThemePreferences,
    onboardingStore: OnboardingStore,
    mobileGrantStore: MobileGrantStore,
    mobileCoordinator: MobileExecutionCoordinator,
    commandCenterSnapshot: CommandCenterSnapshot,
    directorySessions: List<DirectorySession>,
    uiAuth: Int,
    online: Boolean,
    onDismiss: () -> Unit,
    onNavigateRoute: (ParityRoute) -> Unit,
    onInsertDraft: (String) -> Unit,
    onSendSlashCommand: (String) -> Unit,
    onOpenSession: (profile: String, sessionId: String) -> Unit,
    onRequestStop: () -> Unit,
    onContinueRoutineInChat: (profile: String, sessionId: String, reply: String) -> Unit,
    onSwitchServer: () -> Unit,
    onSignOut: () -> Unit,
    onUnauthorized: (Int) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val serverLabel = if (api.phone != null) "本机" else api.origin.host
    val openExternalUrl: (String) -> Unit = { raw ->
        runCatching {
            val uri = Uri.parse(raw)
            if (uri.scheme.equals("https", ignoreCase = true)) {
                context.startActivity(Intent(Intent.ACTION_VIEW, uri).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            }
        }
    }
    val copyText: (String) -> Unit = { text ->
        val clip = context.getSystemService(ClipboardManager::class.java)
        clip?.setPrimaryClip(ClipData.newPlainText("Hermes", text))
        Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
    }

    WorkspaceDialog(onClose = onDismiss) {
        when (route) {
            ParityRoute.AccountPlan ->
                ParityAccountPlanRoute(
                    api = api,
                    profile = activeProfile,
                    wave2 = wave2,
                    onBack = onDismiss,
                    onOpenBrowser = { url -> openExternalUrl(url.toString()) },
                    onSwitchServer = onSwitchServer,
                    onSignOut = onSignOut,
                )
            ParityRoute.GatewayConnections ->
                ParityGatewayConnectionsRoute(
                    api = api,
                    wave2 = wave2,
                    uiAuth = uiAuth,
                    onBack = onDismiss,
                    onOpenOAuthUrl = { start -> openExternalUrl(start.authorizeUrl.toString()) },
                    onSwitchServer = onSwitchServer,
                    onUnauthorized = onUnauthorized,
                )
            ParityRoute.Providers -> {
                val client =
                    remember(api, activeProfile) {
                        runCatching {
                            ProviderManagementClient(api.origin, api.authenticatedHttpClient) { activeProfile }
                        }.getOrNull()
                    }
                if (client != null) {
                    ProviderManagementScreen(
                        client = client,
                        profile = activeProfile,
                        onBack = onDismiss,
                        onOpenVerificationUrl = openExternalUrl,
                    )
                } else {
                    ParityOriginNoticeScreen("模型供应商管理", onDismiss)
                }
            }
            ParityRoute.ModelAdvanced -> {
                val client =
                    remember(api, activeProfile) {
                        runCatching {
                            ModelAdvancedClient(api.origin, api.authenticatedHttpClient) { activeProfile }
                        }.getOrNull()
                    }
                val prefsStore =
                    remember(accountKey) {
                        ModelPreferencesStore(
                            SharedPrefsModelBacking(context.accountPreferences("model_advanced_prefs", accountKey)),
                        )
                    }
                if (client != null) {
                    ModelAdvancedSettingsScreen(
                        client = client,
                        preferencesStore = prefsStore,
                        profile = activeProfile,
                        onBack = onDismiss,
                    )
                } else {
                    ParityOriginNoticeScreen("高级模型设置", onDismiss)
                }
            }
            ParityRoute.LocalModels -> {
                val client =
                    remember(api, activeProfile) {
                        runCatching {
                            LocalModelsClient(api.origin, api.authenticatedHttpClient, activeProfile)
                        }.getOrNull()
                    }
                if (client != null) {
                    LocalModelsScreen(client = client, onBack = onDismiss)
                } else {
                    ParityOriginNoticeScreen("本机模型管理", onDismiss)
                }
            }
            ParityRoute.CommandCenter ->
                CommandCenterScreen(
                    snapshot = commandCenterSnapshot,
                    onBack = onDismiss,
                    onAction = { action ->
                        val sid = action.item.source.sessionId
                        val targetProfile = action.item.source.profile.ifBlank { activeProfile }
                        when (action) {
                            is CommandCenterAction.JumpToSource,
                            is CommandCenterAction.ApproveOrRespond,
                            is CommandCenterAction.ContinueTask,
                            is CommandCenterAction.ModifyTask,
                            -> {
                                onDismiss()
                                if (!sid.isNullOrBlank()) onOpenSession(targetProfile, sid)
                            }
                            is CommandCenterAction.StopTask -> {
                                onDismiss()
                                onRequestStop()
                            }
                            is CommandCenterAction.OpenArtifacts -> {
                                onNavigateRoute(ParityRoute.WorkspaceFiles())
                            }
                            is CommandCenterAction.MarkRead -> {
                                onDismiss()
                            }
                        }
                    },
                )
            ParityRoute.Kanban ->
                ParityKanbanSplitPane(
                    wave2 = wave2,
                    uiAuth = uiAuth,
                    authorizedBots = authorizedBots,
                    isSplitSecondary = false,
                    onBack = onDismiss,
                    onQuoteToChat = { quote ->
                        onInsertDraft(quote)
                        onDismiss()
                    },
                    onUnauthorized = onUnauthorized,
                )
            ParityRoute.RoutinesInbox ->
                ParityRoutinesInboxSplitPane(
                    sprint = sprint,
                    authorizedBots = authorizedBots,
                    avatars = avatars,
                    uiAuth = uiAuth,
                    online = online,
                    isSplitSecondary = false,
                    onBack = onDismiss,
                    onContinueInChat = { prof, sid, reply ->
                        onContinueRoutineInChat(prof, sid, reply)
                        onDismiss()
                    },
                    onUnauthorized = onUnauthorized,
                )
            ParityRoute.Analytics ->
                ParityAnalyticsSplitPane(
                    wave2 = wave2,
                    profile = activeProfile,
                    uiAuth = uiAuth,
                    online = online,
                    isSplitPane = false,
                    onBack = onDismiss,
                    onUnauthorized = onUnauthorized,
                )
            ParityRoute.Plugins ->
                PluginCenterScreen(
                    profile = activeProfile,
                    client = capabilityClient,
                    embedded = false,
                    onBack = onDismiss,
                )
            ParityRoute.SkillCurator -> {
                var skills by remember(activeProfile) { mutableStateOf<List<ManagedSkillItem>>(emptyList()) }
                LaunchedEffect(activeProfile) {
                    runCatching { capabilityClient.listSkills(activeProfile) }.onSuccess { skills = it }
                }
                SkillCuratorSheet(
                    profile = activeProfile,
                    skills = skills,
                    client = capabilityClient,
                    memoryClient = memoryClient,
                    onSkillsChanged = {
                        scope.launch {
                            runCatching { capabilityClient.listSkills(activeProfile) }.onSuccess { skills = it }
                        }
                    },
                    onSendSlashCommand = { cmd ->
                        onSendSlashCommand(cmd)
                        onDismiss()
                    },
                    onDismiss = onDismiss,
                )
            }
            ParityRoute.MemoryEditor ->
                MemoryEditorScreen(
                    profile = activeProfile,
                    client = memoryClient,
                    embedded = false,
                    onOpenStarMap = { onNavigateRoute(ParityRoute.StarMap) },
                    onSendSlashCommand = { cmd ->
                        onSendSlashCommand(cmd)
                        onDismiss()
                    },
                    onBack = onDismiss,
                )
            ParityRoute.StarMap ->
                StarMapScreen(
                    profile = activeProfile,
                    label = activeProfileLabel,
                    client = memoryClient,
                    onOpenSession = { sid ->
                        onDismiss()
                        onOpenSession(activeProfile, sid)
                    },
                    onBack = onDismiss,
                )
            ParityRoute.HostedConnectors -> {
                val client =
                    remember(api, activeProfile) {
                        val rpc = buildGatewayRpcCaller(api, activeProfile)
                        HostedConnectorsClient(
                            rpc = HostedConnectorRpcCaller { method, params, beforeSend -> rpc.call(method, params, beforeSend) },
                            profile = activeProfile,
                        )
                    }
                HostedConnectorsScreen(
                    client = client,
                    onBack = onDismiss,
                    onOpenAuthUrl = { url ->
                        openExternalUrl(url.toString())
                        true
                    },
                )
            }
            ParityRoute.MessagingChannels -> {
                val client =
                    remember(api) {
                        runCatching { MessagingChannelsClient(api.origin, api.authenticatedHttpClient) }.getOrNull()
                    }
                if (client != null) {
                    MessagingChannelsScreen(client = client, profile = activeProfile, onBack = onDismiss)
                } else {
                    ParityOriginNoticeScreen("消息渠道管理", onDismiss)
                }
            }
            ParityRoute.TelegramQuickSetup -> {
                val client =
                    remember(api) {
                        runCatching { MessagingChannelsClient(api.origin, api.authenticatedHttpClient) }.getOrNull()
                    }
                if (client != null) {
                    TelegramQuickSetupSheet(
                        client = client,
                        profile = activeProfile,
                        onDismiss = onDismiss,
                        onCompleted = {
                            Toast.makeText(context, "Telegram 渠道已更新", Toast.LENGTH_SHORT).show()
                            onDismiss()
                        },
                    )
                } else {
                    ParityOriginNoticeScreen("Telegram 快捷配对", onDismiss)
                }
            }
            is ParityRoute.WorkspaceFiles ->
                ParityWorkspaceFilesRoute(
                    api = api,
                    accountKey = accountKey,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    sessionId = session.sessionId,
                    initialPath = route.initialPath,
                    onAttachToChat = { entry ->
                        onInsertDraft("@file:${entry.path}")
                        onDismiss()
                    },
                    onBack = onDismiss,
                )
            ParityRoute.LiveVoice ->
                ParityLiveVoiceRoute(
                    api = api,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    sessionId = session.sessionId,
                    onBack = onDismiss,
                )
            ParityRoute.MobileGrants -> {
                val subject =
                    remember(api.origin, dashboardAccount, activeProfile) {
                        resolveEnrolledMobileGrantSubject(context, api, dashboardAccount, activeProfile)
                    }
                ProfileSettingsLayout("手机能力授权与执行账本", onDismiss) {
                    if (subject != null) {
                        MobileGrantPolicyOverview(
                            subject = subject,
                            store = mobileGrantStore,
                            coordinator = mobileCoordinator,
                            activeSessionId = session.sessionId,
                        )
                    } else {
                        SettingsNoticeCard(
                            text = "当前 Bot（$activeProfileLabel）尚未完成手机配对，请先在「设置 -> 手机能力共享」中完成本机配对后再管理自主授权策略。",
                            tone = HermesBadgeTone.Neutral,
                        )
                    }
                }
            }
            ParityRoute.ThemeGallery -> {
                val activePack by themeV2Store.active.collectAsState()
                val installed by themeV2Store.installed.collectAsState()
                ThemeGalleryScreen(
                    activePack = activePack,
                    installedPacks = installed,
                    onApplyPack = { pack ->
                        themeV2Store.select(pack)
                        themePreferences.update(
                            colorSource = if (pack.useDynamicColor) HermesColorSource.DYNAMIC else HermesColorSource.INDIGO,
                            themeMode = pack.themeMode,
                            reduceMotion = pack.reduceMotion,
                        )
                    },
                    onInstallPack = { pack -> themeV2Store.installOrUpdate(pack) },
                    onRemoveInstalled = { id -> themeV2Store.removeInstalled(id) },
                    onBack = onDismiss,
                    onExportThemePack = { pack ->
                        copyText(pack.toManifestJson().toString(2))
                    },
                )
            }
            ParityRoute.LanguageSettings -> {
                val selected by localeManager.currentSelection.collectAsState()
                val effective by localeManager.effectiveLocale.collectAsState()
                LanguageSettingsSheet(
                    selectedLocale = selected,
                    effectiveLocale = effective,
                    systemLocales = localeManager.systemLocales(),
                    onSelectLocale = { locale -> localeManager.selectLocale(locale) },
                    onDismiss = onDismiss,
                    onOpenSystemAppLanguageSettings = { openAppLocaleSettings(context) },
                )
            }
            ParityRoute.AutoArchive -> {
                val controller =
                    remember(accountKey, activeProfile, api) {
                        val store =
                            AutoArchivePolicyStore(
                                SharedPrefsAutoArchiveStorage(context.accountPreferences("auto_archive", accountKey)),
                            )
                        val gateway =
                            runCatching {
                                AutoArchiveConfigClient(
                                    base = api.origin,
                                    client = api.authenticatedHttpClient,
                                    identity = { api.identity },
                                    generation = { api.nativeGateway.authenticationGeneration },
                                )
                            }.getOrNull()
                        AutoArchivePolicyController(store, gateway, activeProfile)
                    }
                LaunchedEffect(controller) { controller.refresh() }
                AutoArchiveSettingsSheet(
                    uiState = controller.state,
                    onUpdate = { enabled, days ->
                        scope.launch { controller.update(enabled, days) }
                    },
                    onDismiss = onDismiss,
                    previewSessions = directorySessions,
                    onRetryRefresh = { scope.launch { controller.refresh() } },
                )
            }
            ParityRoute.GitReview ->
                ParityGitReviewRoute(
                    api = api,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    onOpenUrl = openExternalUrl,
                    onBack = onDismiss,
                )
            ParityRoute.Terminal ->
                ParityTerminalRoute(
                    api = api,
                    accountKey = accountKey,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    onCopyText = copyText,
                    onSendSelectionToAgent = { draft ->
                        onInsertDraft(draft)
                        onDismiss()
                    },
                    onBack = onDismiss,
                )
            ParityRoute.BotScreen -> {
                val client =
                    remember(api, activeProfile) {
                        runCatching {
                            val rpc = buildGatewayRpcCaller(api, activeProfile)
                            BotScreenClient(
                                origin = api.origin,
                                authenticatedClient = api.authenticatedHttpClient,
                                rpc = BotScreenRpcCaller { method, params, beforeSend -> rpc.call(method, params, beforeSend) },
                                profile = activeProfile,
                            )
                        }.getOrNull()
                    }
                if (client != null) {
                    BotScreenView(client = client, onBack = onDismiss)
                } else {
                    ParityOriginNoticeScreen("Bot 虚拟桌面", onDismiss)
                }
            }
            is ParityRoute.VaultAndConfig ->
                ParityVaultAndConfigRoute(
                    api = api,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    initialTab = route.initialTab,
                    onBack = onDismiss,
                )
            ParityRoute.SystemDiagnostics ->
                ParitySystemDiagnosticsRoute(
                    api = api,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    onCopyText = copyText,
                    onOpenLogsViewer = { onNavigateRoute(ParityRoute.LogsViewer) },
                    onBack = onDismiss,
                )
            ParityRoute.LogsViewer ->
                ParityLogsViewerRoute(
                    api = api,
                    onCopyText = copyText,
                    onAnalyzeWithAi = { draft ->
                        onInsertDraft(draft)
                        onDismiss()
                    },
                    onBack = onDismiss,
                )
            ParityRoute.ForeignSessionImport ->
                ProfileSettingsLayout("外部会话导入", onDismiss) {
                    LaunchedEffect(activeProfile, uiAuth) {
                        wave2.loadForeignSessions(
                            profile = activeProfile,
                            source = null,
                            authGen = uiAuth,
                            onUnauthorized = onUnauthorized,
                        )
                    }
                    ForeignSessionImportInlinePanel(
                        items = wave2.foreignSessions,
                        loading = wave2.foreignSessionsLoading,
                        error = wave2.foreignSessionsError,
                        onLoad = { src ->
                            wave2.loadForeignSessions(
                                profile = activeProfile,
                                source = src,
                                authGen = uiAuth,
                                onUnauthorized = onUnauthorized,
                            )
                        },
                        onPreview = { id ->
                            wave2.previewForeignSession(
                                profile = activeProfile,
                                foreignId = id,
                                authGen = uiAuth,
                                onUnauthorized = onUnauthorized,
                            )
                        },
                        onImport = { id ->
                            wave2
                                .importForeignSession(
                                    profile = activeProfile,
                                    foreignId = id,
                                    authGen = uiAuth,
                                    onUnauthorized = onUnauthorized,
                                ).onSuccess { newSid ->
                                    onDismiss()
                                    onOpenSession(activeProfile, newSid)
                                }
                        },
                    )
                }
            ParityRoute.TaskTemplates ->
                TaskTemplateDialog(
                    initialText = null,
                    currentDraft = session.input,
                    sourceProfile = activeProfile,
                    sourceRoom = session.hostedRoomKey,
                    sourceSession = session.sessionId,
                    store = templates,
                    profiles = profiles,
                    attachments = attachments,
                    canRead = { true },
                    onPlace = { _, text, _ ->
                        onInsertDraft(text)
                        true
                    },
                    onDismiss = onDismiss,
                )
            ParityRoute.OnboardingReplay -> {
                val snap by onboardingStore.state.collectAsState()
                OnboardingFlowScreen(
                    snapshot = snap,
                    onSelectConnection = { onboardingStore.selectConnection(it) },
                    onOpenProviderSetup = { onNavigateRoute(ParityRoute.Providers) },
                    onUpdateAgentName = { onboardingStore.updateAgentName(it) },
                    onRequestPermission = { onNavigateRoute(ParityRoute.MobileGrants) },
                    onSelectTheme = { presetId, accent ->
                        onboardingStore.updateThemeChoice(presetId, accent)
                        val preset = ThemePresetCatalog.byId(presetId) ?: ThemePresetCatalog.windowLight
                        themeV2Store.select(
                            ThemePackV2(
                                id = preset.id,
                                name = preset.name,
                                presetId = preset.id,
                                accent = accent,
                            ),
                        )
                    },
                    onSelectStarterIdea = { idea ->
                        onInsertDraft(idea.prompt)
                        onboardingStore.completeOnboarding()
                        onDismiss()
                    },
                    onAdvance = { onboardingStore.advanceStep() },
                    onPrevious = { onboardingStore.previousStep() },
                    onSkip = {
                        onboardingStore.skipOnboarding()
                        onDismiss()
                    },
                    onComplete = {
                        onboardingStore.completeOnboarding()
                        onDismiss()
                    },
                )
            }
        }
    }
}

@Composable
private fun ParityOriginNoticeScreen(
    title: String,
    onBack: () -> Unit,
) {
    ProfileSettingsLayout(title, onBack) {
        SettingsNoticeCard(
            text = "此功能需要已连接的远端 HTTPS Hermes 服务器，当前连接模式暂不支持。",
            tone = HermesBadgeTone.Neutral,
        )
    }
}

@Composable
private fun ParityAccountPlanRoute(
    api: Api,
    profile: String,
    wave2: Wave2WorkspaceController,
    onBack: () -> Unit,
    onOpenBrowser: (HttpUrl) -> Unit,
    onSwitchServer: () -> Unit,
    onSignOut: () -> Unit,
) {
    val client =
        remember(api, profile) {
            runCatching {
                AccountBillingClient(api.origin, api.authenticatedHttpClient, buildGatewayRpcCaller(api, profile), profile)
            }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("账号与套餐额度", onBack)
        return
    }
    var uiState by remember(client) {
        mutableStateOf(
            AccountPlanUiState(
                overview =
                    AccountPlanOverview(
                        hostedCloudMachineCount = wave2.cloudSnapshot.machines.size,
                        hostedCloudRunningCount = wave2.cloudSnapshot.machines.count { it.status.equals("running", ignoreCase = true) },
                        isSelfHostedServer = api.phone == null,
                    ),
                accountDisplayName = api.userId,
                loading = true,
            ),
        )
    }
    suspend fun refreshOverview(): Result<Unit> {
        uiState = uiState.copy(loading = true, notice = null)
        return runCatching {
            val portal = runCatching { client.fetchPortalStatus() }.getOrDefault(PortalAccountStatus(supported = false))
            val usage = runCatching { client.fetchUsageBars() }.getOrDefault(BillingUsageModel())
            val billing = runCatching { client.fetchBillingState() }.getOrNull()
            val subscription = runCatching { client.fetchSubscriptionState() }.getOrNull()
            val freeTier = runCatching { client.fetchFreeTierStatus() }.getOrNull()
            uiState =
                uiState.copy(
                    overview =
                        AccountPlanOverview(
                            portal = portal,
                            usage = usage,
                            billing = billing,
                            subscription = subscription,
                            freeTier = freeTier,
                            hostedCloudMachineCount = wave2.cloudSnapshot.machines.size,
                            hostedCloudRunningCount = wave2.cloudSnapshot.machines.count { it.status.equals("running", ignoreCase = true) },
                            isSelfHostedServer = api.phone == null,
                        ),
                    loading = false,
                )
        }.onFailure { err ->
            uiState = uiState.copy(loading = false, notice = err.message)
        }
    }
    LaunchedEffect(client) { refreshOverview() }
    val actions =
        remember(client) {
            object : AccountPlanActions {
                override suspend fun refresh() = refreshOverview()

                override suspend fun openPortalInBrowser(url: HttpUrl): Result<Unit> = runCatching { onOpenBrowser(url) }

                override suspend fun signInNous(): Result<Unit> = runCatching { onSwitchServer() }

                override suspend fun signOutOrSwitchAccount(): Result<Unit> = runCatching { onSignOut() }

                override suspend fun reconnectServer(): Result<Unit> = refreshOverview()

                override suspend fun previewTierChange(tierId: String) = runCatching { client.previewSubscriptionChange(tierId) }

                override suspend fun confirmTierUpgrade(
                    tierId: String,
                    idempotencyKey: String,
                ) = runCatching { client.upgradeSubscription(tierId, idempotencyKey) }.also { refreshOverview() }

                override suspend fun scheduleTierChange(
                    tierId: String?,
                    cancel: Boolean,
                ) = runCatching { client.scheduleSubscriptionChange(tierId, cancel) }.also { refreshOverview() }

                override suspend fun resumeSubscription() = runCatching { client.resumeSubscription() }.also { refreshOverview() }

                override suspend fun startTopUp(
                    amountUsd: Double,
                    idempotencyKey: String,
                ) = runCatching { client.startTopUpCharge(amountUsd, idempotencyKey) }

                override suspend fun pollCharge(chargeId: String) =
                    runCatching { client.pollChargeStatus(chargeId) }.onSuccess {
                        uiState = uiState.copy(activeChargeStatus = it)
                    }

                override suspend fun updateAutoReload(
                    enabled: Boolean,
                    thresholdUsd: Double?,
                    topUpAmountUsd: Double?,
                ) = runCatching { client.updateAutoReload(enabled, thresholdUsd, topUpAmountUsd) }.also { refreshOverview() }

                override suspend fun updateKeepGoingOnCredits(enabled: Boolean) =
                    runCatching { client.updateKeepGoingOnCredits(enabled) }.also { refreshOverview() }

                override suspend fun requestStepUp() =
                    runCatching { client.requestBillingStepUp() }.onSuccess { uiState = uiState.copy(activeStepUp = it) }

                override suspend fun provisionOrClaimFreeTier() =
                    runCatching { client.provisionFreeTier() }.also { refreshOverview() }
            }
        }
    AccountPlanScreen(state = uiState, actions = actions, onBack = onBack)
}

@Composable
private fun ParityGatewayConnectionsRoute(
    api: Api,
    wave2: Wave2WorkspaceController,
    uiAuth: Int,
    onBack: () -> Unit,
    onOpenOAuthUrl: (GatewayOAuthStartResult) -> Unit,
    onSwitchServer: () -> Unit,
    onUnauthorized: (Int) -> Unit,
) {
    val client =
        remember(api) {
            runCatching { GatewayConnectionClient(api.origin, api.authenticatedHttpClient) }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("多 Gateway 与云端连接", onBack)
        return
    }
    var uiState by remember(client) {
        mutableStateOf(
            GatewayConnectionsUiState(
                cloudMachines = wave2.cloudSnapshot,
                loading = true,
            ),
        )
    }
    suspend fun loadAll(): Result<Unit> {
        uiState = uiState.copy(loading = true, error = null)
        return runCatching {
            val registry = client.listConnections()
            val agents = runCatching { wave2.cloudDiscovery.fetchCloudAgents() }.getOrDefault(CloudAgentsSnapshot())
            uiState =
                uiState.copy(
                    registry = registry,
                    cloudMachines = wave2.cloudSnapshot,
                    cloudAgents = agents,
                    loading = false,
                )
        }.onFailure { err ->
            uiState = uiState.copy(loading = false, error = err.message ?: "无法读取连接列表")
        }
    }
    LaunchedEffect(client) { loadAll() }
    val actions =
        remember(client, wave2, uiAuth) {
            object : GatewayConnectionActions {
                override suspend fun refreshAll() = loadAll()

                override suspend fun saveConnection(draft: GatewayConnectionDraft) =
                    runCatching { client.saveConnection(draft) }.onSuccess {
                        uiState = uiState.copy(registry = it.registry)
                    }

                override suspend fun deleteConnection(connectionId: String) =
                    runCatching { client.deleteConnection(connectionId) }.onSuccess {
                        uiState = uiState.copy(registry = it)
                    }

                override suspend fun setPrimary(connectionId: String) =
                    runCatching { client.setPrimary(connectionId) }.onSuccess {
                        uiState = uiState.copy(registry = it)
                    }

                override suspend fun setLaunchMode(mode: GatewayLaunchMode) =
                    runCatching { client.setLaunchMode(mode) }.onSuccess {
                        uiState = uiState.copy(registry = it)
                    }

                override suspend fun testConnection(connectionId: String): Result<GatewayProbeResult> {
                    uiState = uiState.copy(probingIds = uiState.probingIds + connectionId)
                    return runCatching { client.testConnection(connectionId) }
                        .onSuccess { res ->
                            uiState =
                                uiState.copy(
                                    probes = uiState.probes + (connectionId to res),
                                    probingIds = uiState.probingIds - connectionId,
                                )
                        }.onFailure {
                            uiState = uiState.copy(probingIds = uiState.probingIds - connectionId)
                        }
                }

                override suspend fun switchConnection(connection: SavedGatewayConnection): Result<Unit> =
                    runCatching { onSwitchServer() }

                override suspend fun startOAuth(connectionId: String) = runCatching { client.startOAuth(connectionId) }

                override suspend fun revokeOAuth(connectionId: String) = runCatching { client.revokeOAuth(connectionId) }

                override suspend fun saveSshConfig(
                    connectionId: String,
                    config: GatewaySshConfig,
                ) = runCatching { client.saveSshConfig(connectionId, config) }

                override suspend fun deleteSshConfig(connectionId: String) = runCatching { client.deleteSshConfig(connectionId) }

                override suspend fun refreshCloud(force: Boolean): Result<Unit> =
                    runCatching {
                        wave2.refreshCloudMachines(refresh = force, authGen = uiAuth, onUnauthorized = onUnauthorized)
                        val agents = runCatching { wave2.cloudDiscovery.fetchCloudAgents() }.getOrDefault(CloudAgentsSnapshot())
                        uiState = uiState.copy(cloudMachines = wave2.cloudSnapshot, cloudAgents = agents)
                    }

                override suspend fun wakeCloudAgent(
                    agentId: String,
                    accountId: String?,
                ) = runCatching { wave2.cloudDiscovery.startCloudAgent(agentId, accountId) }

                override suspend fun connectCloudAgent(
                    agentId: String,
                    accountId: String?,
                ) = runCatching { wave2.cloudDiscovery.connectCloudAgent(agentId, accountId) }
            }
        }
    GatewayConnectionScreen(
        state = uiState,
        actions = actions,
        onBack = onBack,
        onOpenOAuthUrl = onOpenOAuthUrl,
    )
}

@Composable
private fun ParityWorkspaceFilesRoute(
    api: Api,
    accountKey: String,
    serverLabel: String,
    profile: String,
    sessionId: String?,
    initialPath: String?,
    onAttachToChat: (WorkspaceFileEntry) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client =
        remember(api, serverLabel) {
            runCatching { WorkspaceFileClient(api.origin, api.authenticatedHttpClient, serverLabel) }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("工作区文件浏览器", onBack)
        return
    }
    val tracker = remember(accountKey) { ArtifactDiscoveryTracker(context, accountKey) }
    var uiState by remember(client, profile) {
        mutableStateOf(
            WorkspaceFileBrowserUiState(
                serverLabel = serverLabel,
                serverOrigin = api.origin.toString().trimEnd('/'),
                profile = profile,
                sessionId = sessionId,
                trackedArtifacts = sessionId?.let { tracker.artifactsForSession(it) }.orEmpty(),
                loading = true,
            ),
        )
    }
    fun loadDir(path: String?) {
        scope.launch {
            uiState = uiState.copy(loading = true, error = null)
            runCatching {
                val target = path ?: runCatching { client.getDefaultCwd(profile) }.getOrDefault("")
                client.listFiles(profile = profile, path = target)
            }.onSuccess { listing ->
                uiState = uiState.copy(listing = listing, loading = false)
            }.onFailure { err ->
                uiState = uiState.copy(loading = false, error = err.message ?: "无法读取目录")
            }
        }
    }
    LaunchedEffect(client, profile, initialPath) { loadDir(initialPath) }
    WorkspaceFileBrowserScreen(
        state = uiState,
        onRefresh = { loadDir(uiState.listing?.path) },
        onOpenDirectory = { dir -> loadDir(dir) },
        onNavigateUp = {
            val parent = uiState.listing?.path?.let { workspaceParentPath(it) }
            loadDir(parent)
        },
        onOpenFile = { entry ->
            scope.launch {
                uiState = uiState.copy(loading = true, error = null)
                runCatching { client.readText(profile, entry.path) }
                    .onSuccess { doc -> uiState = uiState.copy(openedTextFile = doc, loading = false) }
                    .onFailure { err -> uiState = uiState.copy(loading = false, error = err.message ?: "无法读取文件") }
            }
        },
        onCloseEditor = { uiState = uiState.copy(openedTextFile = null) },
        onSaveTextFile = { path, text ->
            scope.launch {
                uiState = uiState.copy(saving = true, error = null)
                runCatching { client.writeText(profile, path, text) }
                    .onSuccess { uiState = uiState.copy(saving = false, notice = "已保存") }
                    .onFailure { err -> uiState = uiState.copy(saving = false, error = err.message ?: "保存失败") }
            }
        },
        onCreateFolder = { parentPath, name ->
            scope.launch {
                runCatching { client.makeDirectory(profile, parentPath, name) }
                    .onSuccess { loadDir(parentPath) }
                    .onFailure { err -> uiState = uiState.copy(error = err.message ?: "新建目录失败") }
            }
        },
        onRenameEntry = { fromPath, newName ->
            scope.launch {
                val parent = workspaceParentPath(fromPath).orEmpty()
                runCatching { client.rename(profile, fromPath, workspaceJoinPath(parent, newName)) }
                    .onSuccess { loadDir(uiState.listing?.path) }
                    .onFailure { err -> uiState = uiState.copy(error = err.message ?: "重命名失败") }
            }
        },
        onDeleteEntries = { paths ->
            scope.launch {
                runCatching { client.deleteBatch(profile, paths) }
                    .onSuccess { loadDir(uiState.listing?.path) }
                    .onFailure { err -> uiState = uiState.copy(error = err.message ?: "删除失败") }
            }
        },
        onAttachToChat = onAttachToChat,
        onDismissArtifact = { sid, slug ->
            tracker.dismiss(sid, slug)
            uiState = uiState.copy(trackedArtifacts = tracker.artifactsForSession(sid))
        },
        onBack = onBack,
    )
}

@Composable
private fun ParityLiveVoiceRoute(
    api: Api,
    serverLabel: String,
    profile: String,
    sessionId: String?,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client =
        remember(api) {
            runCatching { LiveVoiceClient(api.origin, api.authenticatedHttpClient) }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("实时全双工语音通话", onBack)
        return
    }
    var uiState by remember(client, profile) {
        mutableStateOf(
            LiveVoiceCallUiState(
                serverLabel = serverLabel,
                profile = profile,
                loading = true,
            ),
        )
    }
    var activeLiveSessionId by remember(client, profile) { mutableStateOf<String?>(null) }
    var activeLiveEngine by remember(client, profile) { mutableStateOf(LiveVoiceChatMode.GPT_LIVE) }

    fun refresh() {
        scope.launch {
            uiState = uiState.copy(loading = true, error = null)
            runCatching {
                val config = client.getVoiceConfig(profile)
                val status = client.getLiveStatus(profile)
                val gemini = runCatching { client.listGeminiLiveModels(profile) }.getOrDefault(emptyList())
                val eleven = runCatching { client.listElevenLabsVoices(profile) }.getOrDefault(emptyList())
                uiState =
                    uiState.copy(
                        config = config,
                        status = status,
                        selectedMode = config.voiceChatMode,
                        selectedSttProvider = config.sttProvider,
                        selectedTtsProvider = config.ttsProvider,
                        selectedGeminiModel = config.geminiLiveModel,
                        selectedElevenLabsVoiceId = config.elevenLabsVoiceId,
                        geminiModels = gemini,
                        elevenLabsVoices = eleven,
                        loading = false,
                    )
            }.onFailure { err ->
                uiState = uiState.copy(loading = false, error = err.message ?: "无法读取语音配置")
            }
        }
    }
    LaunchedEffect(client, profile) { refresh() }
    DisposableEffect(client, profile) {
        onDispose {
            val sid = activeLiveSessionId
            val engine = activeLiveEngine
            activeLiveSessionId = null
            if (!sid.isNullOrBlank()) {
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    runCatching { client.releaseLiveSession(sid, profile, engine) }
                }
            }
        }
    }
    LiveVoiceCallScreen(
        state = uiState,
        onStartCall = {
            scope.launch {
                uiState = uiState.copy(phase = LiveVoiceCallPhase.CONNECTING, error = null)
                runCatching {
                    client.createLiveSession(
                        request =
                            LiveVoiceSessionRequest(
                                mode = uiState.selectedMode,
                                chatSessionId = sessionId,
                                model = uiState.selectedGeminiModel.ifBlank { null },
                                voice = uiState.selectedElevenLabsVoiceId.ifBlank { null },
                                sttProvider = uiState.selectedSttProvider,
                                ttsProvider = uiState.selectedTtsProvider,
                            ),
                        profile = profile,
                    )
                }.onSuccess { grant ->
                    activeLiveSessionId = grant.releaseId ?: grant.liveSessionId
                    activeLiveEngine = grant.resolvedEngine
                    uiState = uiState.copy(phase = LiveVoiceCallPhase.LISTENING)
                }.onFailure { err ->
                    uiState = uiState.copy(phase = LiveVoiceCallPhase.IDLE, error = err.message ?: "无法发起实时语音")
                }
            }
        },
        onEndCall = {
            val sid = activeLiveSessionId
            val engine = activeLiveEngine
            activeLiveSessionId = null
            uiState = uiState.copy(phase = LiveVoiceCallPhase.IDLE)
            if (!sid.isNullOrBlank()) {
                scope.launch { runCatching { client.releaseLiveSession(sid, profile, engine) } }
            }
        },
        onTriggerBargeIn = { uiState = uiState.copy(phase = LiveVoiceCallPhase.INTERRUPTED_BARGE_IN) },
        onToggleMute = { uiState = uiState.copy(muted = !uiState.muted) },
        onToggleSpeakerphone = { uiState = uiState.copy(speakerphone = !uiState.speakerphone) },
        onSelectMode = { mode -> uiState = uiState.copy(selectedMode = mode) },
        onSelectSttProvider = { p -> uiState = uiState.copy(selectedSttProvider = p) },
        onSelectTtsProvider = { p -> uiState = uiState.copy(selectedTtsProvider = p) },
        onSelectGeminiModel = { m -> uiState = uiState.copy(selectedGeminiModel = m) },
        onSelectElevenLabsVoice = { v -> uiState = uiState.copy(selectedElevenLabsVoiceId = v) },
        onRefreshConfig = ::refresh,
        onOpenSystemTtsSettings = { openSystemTtsSettings(context) },
        onBack = onBack,
    )
}

@Composable
private fun ParityGitReviewRoute(
    api: Api,
    serverLabel: String,
    profile: String,
    onOpenUrl: (String) -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val client =
        remember(api) {
            runCatching { GitClient(api.origin, api.authenticatedHttpClient) }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("Git 变更审查与 Worktree", onBack)
        return
    }
    var uiState by remember(client, profile) {
        mutableStateOf(GitReviewUiState(serverLabel = serverLabel, loading = true))
    }
    fun refresh(targetPath: String? = null) {
        scope.launch {
            uiState = uiState.copy(loading = true, error = null)
            runCatching {
                val repoPath =
                    targetPath?.takeIf(String::isNotBlank)
                        ?: uiState.repoPath.takeIf(String::isNotBlank)
                        ?: run {
                            val cwd = client.getDefaultWorkspace(profile).cwd
                            if (cwd.isNotBlank()) client.discoverGitRoot(cwd, profile) ?: cwd else ""
                        }
                if (repoPath.isBlank()) {
                    uiState = uiState.copy(loading = false, error = "未检测到 Git 仓库路径")
                    return@runCatching
                }
                val status = client.getStatus(repoPath)
                val files = runCatching { client.listReviewFiles(repoPath, uiState.scope).files }.getOrDefault(emptyList())
                val branches = runCatching { client.listBranches(repoPath) }.getOrDefault(emptyList())
                val worktrees = runCatching { client.listWorktrees(repoPath) }.getOrDefault(emptyList())
                val ship = runCatching { client.getShipInfo(repoPath) }.getOrNull()
                val gh = runCatching { client.getGhAuthStatus() }.getOrNull()
                uiState =
                    uiState.copy(
                        repoPath = repoPath,
                        repoLabel = repoPath.substringAfterLast('/').ifBlank { repoPath },
                        status = status,
                        reviewFiles = files,
                        branches = branches,
                        worktrees = worktrees,
                        shipInfo = ship,
                        ghAuth = gh,
                        loading = false,
                    )
            }.onFailure { err ->
                uiState = uiState.copy(loading = false, error = err.message ?: "无法读取 Git 状态")
            }
        }
    }
    LaunchedEffect(client, profile) { refresh() }
    GitReviewScreen(
        state = uiState,
        onSelectScope = { nextScope ->
            uiState = uiState.copy(scope = nextScope)
            refresh()
        },
        onRefresh = { refresh() },
        onLoadFileDiff = { file, staged ->
            val path = uiState.repoPath
            val scopeKey = uiState.scope.wireValue
            if (path.isNotBlank()) {
                scope.launch {
                    runCatching { client.getReviewDiff(path, file, uiState.scope, staged = staged) }
                        .onSuccess { diff ->
                            val cacheKey = "$scopeKey:$staged:$file"
                            uiState = uiState.copy(diffCache = uiState.diffCache + (cacheKey to diff))
                        }
                }
            }
        },
        onStageFile = { file ->
            val path = uiState.repoPath
            if (path.isNotBlank()) scope.launch { runCatching { client.stage(path, file) }.onSuccess { refresh() } }
        },
        onUnstageFile = { file ->
            val path = uiState.repoPath
            if (path.isNotBlank()) scope.launch { runCatching { client.unstage(path, file) }.onSuccess { refresh() } }
        },
        onRevertFile = { file ->
            val path = uiState.repoPath
            if (path.isNotBlank()) scope.launch { runCatching { client.revert(path, file) }.onSuccess { refresh() } }
        },
        onCommit = { message, push ->
            val path = uiState.repoPath
            if (path.isNotBlank()) {
                scope.launch {
                    runCatching { client.commit(path, message, push) }
                        .onSuccess { refresh() }
                        .onFailure { err -> uiState = uiState.copy(error = err.message) }
                }
            }
        },
        onPush = {
            val path = uiState.repoPath
            if (path.isNotBlank()) scope.launch { runCatching { client.push(path) }.onSuccess { refresh() } }
        },
        onCreatePr = {
            val path = uiState.repoPath
            if (path.isNotBlank()) {
                scope.launch {
                    runCatching { client.createPr(path) }.onSuccess { pr ->
                        if (pr.url.isNotBlank()) onOpenUrl(pr.url)
                        refresh()
                    }
                }
            }
        },
        onOpenPrUrl = onOpenUrl,
        onSwitchBranch = { branch ->
            val path = uiState.repoPath
            if (path.isNotBlank()) scope.launch { runCatching { client.switchBranch(path, branch) }.onSuccess { refresh() } }
        },
        onSelectWorktree = { wtPath -> refresh(wtPath) },
        onAddWorktree = { name, branch, base, existingBranch, ignoreDisk ->
            val path = uiState.repoPath
            if (path.isNotBlank()) {
                scope.launch {
                    runCatching { client.addWorktree(path, name, branch, base, existingBranch, ignoreDisk) }
                        .onSuccess { res ->
                            when (res) {
                                is GitWorktreeAddResult.LowDisk -> uiState = uiState.copy(lowDiskPrompt = res)
                                is GitWorktreeAddResult.Created -> refresh(res.path)
                            }
                        }
                }
            }
        },
        onRemoveWorktree = { wtPath, force ->
            val path = uiState.repoPath
            if (path.isNotBlank()) scope.launch { runCatching { client.removeWorktree(path, wtPath, force) }.onSuccess { refresh() } }
        },
        onSelectRepo = { repo -> refresh(repo) },
        onDismissLowDisk = { uiState = uiState.copy(lowDiskPrompt = null) },
        onBack = onBack,
    )
}

@Composable
private fun ParityTerminalRoute(
    api: Api,
    accountKey: String,
    serverLabel: String,
    profile: String,
    onCopyText: (String) -> Unit,
    onSendSelectionToAgent: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val client =
        remember(api, accountKey, serverLabel) {
            runCatching {
                TerminalClient(
                    origin = api.origin,
                    httpClient = api.authenticatedHttpClient,
                    serverLabel = serverLabel,
                    store = SharedPrefsTerminalSessionStore(context.accountPreferences("terminal_sessions", accountKey)),
                )
            }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("内置多标签终端", onBack)
        return
    }
    LaunchedEffect(client) {
        val restored = client.restorePersistedSessions()
        if (restored.isEmpty()) {
            client.openTab(mode = TerminalChannelMode.HOST_TERMINAL, profile = profile, connectImmediately = false)
        }
    }
    DisposableEffect(client) {
        onDispose { client.closeAll() }
    }
    val tabs by client.tabs.collectAsState()
    val activeTabId by client.activeTabId.collectAsState()
    TerminalScreen(
        tabs = tabs,
        activeTabId = activeTabId,
        onSelectTab = { client.selectTab(it) },
        onNewTab = { mode -> client.openTab(mode = mode, profile = profile) },
        onCloseTab = { client.closeTab(it) },
        onReconnectTab = { client.connectTab(it) },
        onSendInput = { tabId, payload, record -> client.sendInput(tabId, payload, record) },
        onConfirmConsole = { client.confirmConsoleCommand(it) },
        onCancelConsole = { client.cancelConsoleCommand(it) },
        onClearBuffer = { client.clearBuffer(it) },
        onCopyText = onCopyText,
        onSendSelectionToAgent = onSendSelectionToAgent,
        onBack = onBack,
    )
}

@Composable
private fun ParityVaultAndConfigRoute(
    api: Api,
    serverLabel: String,
    profile: String,
    initialTab: VaultConfigTab,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val client =
        remember(api, profile) {
            runCatching {
                VaultAndConfigClient(api.origin, api.authenticatedHttpClient, buildGatewayRpcCaller(api, profile), profile)
            }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("密钥库、环境变量与配置", onBack)
        return
    }
    var uiState by remember(client, initialTab) {
        mutableStateOf(
            VaultAndConfigUiState(
                serverLabel = serverLabel,
                profile = profile,
                activeTab = initialTab,
                loading = true,
            ),
        )
    }
    fun refresh() {
        scope.launch {
            uiState = uiState.copy(loading = true, error = null)
            runCatching {
                val vault = runCatching { client.listVault() }.getOrDefault(VaultListResult(locked = true))
                val env = runCatching { client.listEnvVars() }.getOrDefault(emptyList())
                val yaml = runCatching { client.getRawYamlConfig() }.getOrDefault(RawYamlConfigDocument(yaml = ""))
                val checkpoints = runCatching { client.listRollbackCheckpoints() }.getOrDefault(emptyList())
                val webhooks = runCatching { client.listWebhooks() }.getOrDefault(WebhooksSnapshot())
                uiState =
                    uiState.copy(
                        vault = vault,
                        envVars = env,
                        rawYaml = yaml,
                        checkpoints = checkpoints,
                        webhooks = webhooks,
                        loading = false,
                    )
            }.onFailure { err ->
                uiState = uiState.copy(loading = false, error = err.message ?: "读取配置失败")
            }
        }
    }
    LaunchedEffect(client) { refresh() }
    VaultAndConfigScreen(
        state = uiState,
        onSelectTab = { uiState = uiState.copy(activeTab = it) },
        onRefresh = ::refresh,
        onUnlockVault = { pass -> scope.launch { runCatching { client.unlockVault(pass) }.onSuccess { refresh() } } },
        onLockVault = { scope.launch { runCatching { client.lockVault() }.onSuccess { refresh() } } },
        onSelectVaultSource = { src -> scope.launch { runCatching { client.setVaultSource(src) }.onSuccess { refresh() } } },
        onAddVaultEntry = { input -> scope.launch { runCatching { client.addVaultEntry(input) }.onSuccess { refresh() } } },
        onUpdateVaultEntry = { input -> scope.launch { runCatching { client.updateVaultEntry(input) }.onSuccess { refresh() } } },
        onRemoveVaultEntry = { id -> scope.launch { runCatching { client.removeVaultEntry(id) }.onSuccess { refresh() } } },
        onRevealEnvVarConfirmed = { key ->
            scope.launch {
                runCatching { client.revealEnvVar(key, confirmedByUser = true) }.onSuccess { revealed ->
                    uiState = uiState.copy(revealedEnvValues = uiState.revealedEnvValues + (key to revealed.value))
                }
            }
        },
        onHideEnvVar = { key -> uiState = uiState.copy(revealedEnvValues = uiState.revealedEnvValues - key) },
        onSaveEnvVar = { key, value -> scope.launch { runCatching { client.setEnvVar(key, value) }.onSuccess { refresh() } } },
        onDeleteEnvVar = { key -> scope.launch { runCatching { client.deleteEnvVar(key) }.onSuccess { refresh() } } },
        onSaveRawYaml = { yaml, hash ->
            scope.launch {
                uiState = uiState.copy(saving = true)
                runCatching { client.saveRawYamlConfig(yaml, hash) }
                    .onSuccess {
                        uiState = uiState.copy(saving = false, notice = "YAML 配置已保存")
                        refresh()
                    }.onFailure { err -> uiState = uiState.copy(saving = false, error = err.message) }
            }
        },
        onInspectCheckpointDiff = { cid ->
            scope.launch {
                runCatching { client.diffRollbackCheckpoint(cid) }.onSuccess { diff ->
                    uiState = uiState.copy(activeDiff = diff)
                }
            }
        },
        onCloseCheckpointDiff = { uiState = uiState.copy(activeDiff = null) },
        onRestoreCheckpointConfirmed = { cid ->
            scope.launch {
                runCatching { client.restoreRollbackCheckpoint(checkpointId = cid, confirmedByUser = true) }.onSuccess { refresh() }
            }
        },
        onPruneCheckpoints = { keep -> scope.launch { runCatching { client.pruneOpsCheckpoints(keep) }.onSuccess { refresh() } } },
        onToggleWebhooksGlobal = { enabled -> scope.launch { runCatching { client.setWebhooksEnabled(enabled) }.onSuccess { refresh() } } },
        onUpsertWebhookRoute = { route -> scope.launch { runCatching { client.upsertWebhookRoute(route) }.onSuccess { refresh() } } },
        onToggleWebhookRoute = { name, enabled ->
            scope.launch { runCatching { client.setWebhookRouteEnabled(name, enabled) }.onSuccess { refresh() } }
        },
        onDeleteWebhookRoute = { name -> scope.launch { runCatching { client.deleteWebhookRoute(name) }.onSuccess { refresh() } } },
        onBack = onBack,
    )
}

@Composable
private fun ParitySystemDiagnosticsRoute(
    api: Api,
    serverLabel: String,
    profile: String,
    onCopyText: (String) -> Unit,
    onOpenLogsViewer: () -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val client =
        remember(api) {
            runCatching { SystemOpsClient(api.origin, api.authenticatedHttpClient) }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("系统状态与诊断", onBack)
        return
    }
    var uiState by remember(client, profile) {
        mutableStateOf(
            SystemDiagnosticsUiState(
                serverLabel = serverLabel,
                profileLabel = profile,
                loading = true,
            ),
        )
    }
    fun refresh() {
        scope.launch {
            uiState = uiState.copy(loading = true, error = null)
            runCatching {
                val status = runCatching { client.getStatus(profile) }.getOrNull()
                val health = runCatching { client.getHealth() }.getOrNull()
                val stats = runCatching { client.getSystemStats() }.getOrNull()
                val identity = runCatching { client.getHostIdentity() }.getOrNull()
                uiState =
                    uiState.copy(
                        status = status,
                        health = health,
                        stats = stats,
                        identity = identity,
                        loading = false,
                    )
            }.onFailure { err ->
                uiState = uiState.copy(loading = false, error = err.message ?: "无法读取系统状态")
            }
        }
    }
    LaunchedEffect(client, profile) { refresh() }
    SystemDiagnosticsScreen(
        state = uiState,
        onRefresh = ::refresh,
        onStartGateway = { scope.launch { runCatching { client.startGateway(profile) }.onSuccess { refresh() } } },
        onStopGateway = { interrupt ->
            scope.launch { runCatching { client.stopGateway(profile = profile, interrupt = interrupt) }.onSuccess { refresh() } }
        },
        onRestartGateway = { scope.launch { runCatching { client.restartGateway(profile) }.onSuccess { refresh() } } },
        onRunDoctor = {
            scope.launch {
                runCatching {
                    val receipt = client.runDoctor(profile)
                    val polled = client.pollActionStatus(name = receipt.name, actionId = receipt.actionId, profile = profile)
                    uiState = uiState.copy(doctorStatus = polled)
                }
            }
        },
        onRunSecurityAudit = {
            scope.launch {
                runCatching {
                    val receipt = client.runSecurityAudit(profile)
                    val polled = client.pollActionStatus(name = receipt.name, actionId = receipt.actionId, profile = profile)
                    uiState = uiState.copy(securityAuditStatus = polled)
                }
            }
        },
        onCreateBackup = { paused ->
            scope.launch {
                runCatching { client.createBackup(profile = profile, routinesPaused = paused) }.onSuccess { receipt ->
                    uiState = uiState.copy(lastBackupReceipt = receipt, notice = "备份任务已创建")
                }
            }
        },
        onConfirmDebugShare = { consent ->
            scope.launch {
                uiState = uiState.copy(debugShareBusy = true)
                runCatching { client.shareDebugReport(consent = consent, profile = profile) }
                    .onSuccess { outcome -> uiState = uiState.copy(debugShareBusy = false, debugShareOutcome = outcome) }
                    .onFailure { err -> uiState = uiState.copy(debugShareBusy = false, error = err.message) }
            }
        },
        onCopyText = onCopyText,
        onOpenLogsViewer = onOpenLogsViewer,
        onBack = onBack,
    )
}

@Composable
private fun ParityLogsViewerRoute(
    api: Api,
    onCopyText: (String) -> Unit,
    onAnalyzeWithAi: (String) -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val client =
        remember(api) {
            runCatching { SystemOpsClient(api.origin, api.authenticatedHttpClient) }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("运行日志查看器", onBack)
        return
    }
    var uiState by remember(client) { mutableStateOf(LogsViewerUiState(loading = true)) }
    fun refresh(file: ServerLogFile = uiState.selectedFile) {
        scope.launch {
            uiState = uiState.copy(loading = true, error = null)
            runCatching { client.fetchLogs(file = file, lines = 300) }
                .onSuccess { batch ->
                    uiState =
                        uiState.copy(
                            selectedFile = file,
                            entries = batch.entries,
                            availableComponents = batch.availableComponents,
                            loading = false,
                        )
                }.onFailure { err ->
                    uiState = uiState.copy(loading = false, error = err.message ?: "无法读取日志")
                }
        }
    }
    LaunchedEffect(client) { refresh() }
    LogsViewerScreen(
        state = uiState,
        onSelectFile = { refresh(it) },
        onSelectLevel = { uiState = uiState.copy(levelFilter = it) },
        onSelectComponent = { uiState = uiState.copy(componentFilter = it) },
        onSearchChange = { uiState = uiState.copy(searchQuery = it) },
        onToggleLiveFollow = { uiState = uiState.copy(liveFollow = it) },
        onRefresh = { refresh() },
        onCopyRedacted = onCopyText,
        onShareRedacted = onCopyText,
        onAnalyzeWithAi = onAnalyzeWithAi,
        onBack = onBack,
    )
}
