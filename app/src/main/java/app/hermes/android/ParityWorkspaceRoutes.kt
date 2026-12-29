package app.hermes.android

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.PersistableBundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipInputStream

private inline fun <T> cancellableRunCatching(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (err: Throwable) {
        Result.failure(err)
    }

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

private const val MAX_BACKUP_IMPORT_BYTES: Long = 128L * 1024L * 1024L
private const val LIVE_LOG_POLL_INTERVAL_MS: Long = 3_000L
private const val LOG_SEARCH_DEBOUNCE_MS: Long = 250L

internal inline fun safeLaunchActivityContract(
    onLaunch: () -> Unit,
    onUnavailable: (Throwable) -> Unit,
): Boolean =
    try {
        onLaunch()
        true
    } catch (err: ActivityNotFoundException) {
        onUnavailable(err)
        false
    } catch (err: SecurityException) {
        onUnavailable(err)
        false
    }

internal fun isAllowedExternalBrowserUrl(rawUrl: String?): Boolean {
    val clean = rawUrl?.trim()?.takeIf { it.isNotEmpty() && it.none(Char::isISOControl) } ?: return false
    val parsed = clean.toHttpUrlOrNull() ?: return false
    return parsed.isHttps && parsed.username.isEmpty() && parsed.password.isEmpty()
}

internal fun launchExternalBrowserUrl(
    rawUrl: String,
    launchCustomTab: (String) -> Unit,
    launchActionView: (String) -> Unit,
): Boolean {
    val clean = rawUrl.trim()
    if (!isAllowedExternalBrowserUrl(clean)) return false
    return try {
        launchCustomTab(clean)
        true
    } catch (_: Exception) {
        try {
            launchActionView(clean)
            true
        } catch (_: Exception) {
            false
        }
    }
}

internal fun openExternalUrlWithCustomTabs(
    context: Context,
    rawUrl: String,
): Boolean =
    launchExternalBrowserUrl(
        rawUrl = rawUrl,
        launchCustomTab = { clean ->
            val uri = Uri.parse(clean)
            val customTabs =
                CustomTabsIntent
                    .Builder()
                    .setShareState(CustomTabsIntent.SHARE_STATE_ON)
                    .build()
            if (context !is Activity) {
                customTabs.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            customTabs.launchUrl(context, uri)
        },
        launchActionView = { clean ->
            val uri = Uri.parse(clean)
            context.startActivity(
                Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        },
    )

internal fun buildRedactedLogShareIntent(
    redactedText: String,
    subject: String = "Hermes 脱敏运行日志",
): Intent =
    Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, subject)
        putExtra(Intent.EXTRA_TEXT, redactedText)
    }

internal fun shareRedactedLogText(
    context: Context,
    redactedText: String,
    fallbackCopy: (String) -> Unit,
): Boolean {
    val safeText = LocalLogRedactor.redactFailClosed(redactedText, includeBanner = false)
    val shareIntent = buildRedactedLogShareIntent(safeText)
    val chooser =
        Intent.createChooser(shareIntent, "分享脱敏日志").apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    return try {
        context.startActivity(chooser)
        true
    } catch (_: Exception) {
        fallbackCopy(safeText)
        false
    }
}

internal suspend fun pollOpsActionUntilComplete(
    pollOnce: suspend () -> BackgroundActionStatus,
    maxAttempts: Int = 60,
    pollIntervalMs: Long = 1000L,
    onUpdate: (BackgroundActionStatus) -> Unit = {},
): BackgroundActionStatus {
    var latest = pollOnce()
    onUpdate(latest)
    var attempt = 1
    while (latest.running && attempt < maxAttempts.coerceAtLeast(1)) {
        if (pollIntervalMs > 0L) delay(pollIntervalMs)
        latest = pollOnce()
        onUpdate(latest)
        attempt++
    }
    return latest
}

internal fun filterLogEntriesLocally(
    entries: List<ParsedLogEntry>,
    level: LogLevelFilter,
    component: String?,
    search: String,
): List<ParsedLogEntry> {
    val cleanComp = component?.trim()?.takeIf { it.isNotEmpty() && !it.equals("all", ignoreCase = true) }
    val needle = search.trim()
    return entries.filter { entry ->
        val matchesLevel = level == LogLevelFilter.ALL || entry.level == level
        val matchesComponent = cleanComp == null || entry.component.equals(cleanComp, ignoreCase = true)
        val matchesSearch =
            needle.isEmpty() ||
                entry.rawLine.contains(needle, ignoreCase = true) ||
                entry.message.contains(needle, ignoreCase = true)
        matchesLevel && matchesComponent && matchesSearch
    }
}

internal sealed interface LogTaskRefTarget {
    data class OpenSession(
        val profile: String,
        val sessionId: String,
    ) : LogTaskRefTarget

    data object OpenRoutinesInbox : LogTaskRefTarget

    data class AnalyzeWithAi(
        val prompt: String,
    ) : LogTaskRefTarget
}

internal fun resolveLogTaskReference(
    taskRef: String,
    directorySessions: List<DirectorySession>,
    activeProfile: String,
): LogTaskRefTarget {
    val clean = taskRef.trim()
    if (clean.isEmpty()) {
        return LogTaskRefTarget.AnalyzeWithAi("请协助分析当前运行日志中的失败原因与排查建议。")
    }
    val matched = directorySessions.firstOrNull { it.sessionId == clean }
    if (matched != null) {
        val targetProfile = matched.sessionId.sessionProfile() ?: activeProfile
        return LogTaskRefTarget.OpenSession(profile = targetProfile, sessionId = matched.sessionId)
    }
    val lower = clean.lowercase(Locale.ROOT)
    if (lower.startsWith("cron") || lower.startsWith("job") || lower.startsWith("routine")) {
        return LogTaskRefTarget.OpenRoutinesInbox
    }
    val strippedSession =
        when {
            lower.startsWith("session:") -> clean.substringAfter(':').trim()
            lower.startsWith("sid:") -> clean.substringAfter(':').trim()
            else -> clean
        }
    if (strippedSession.length in 6..128 &&
        Regex("^[A-Za-z0-9._:-]+$").matches(strippedSession) &&
        (lower.startsWith("sess") || lower.startsWith("session:") || lower.startsWith("sid:") || ':' in strippedSession)
    ) {
        val targetProfile = strippedSession.sessionProfile() ?: activeProfile
        return LogTaskRefTarget.OpenSession(profile = targetProfile, sessionId = strippedSession)
    }
    return LogTaskRefTarget.AnalyzeWithAi("请排查日志中关联任务 `$clean` 的失败原因并给出修复步骤。")
}

internal fun canReadTaskTemplate(
    template: TaskTemplate,
    authorizedProfiles: Set<String>,
): Boolean {
    if (template.sourceUnavailable) return false
    val targetProfile = template.profile?.trim()?.takeIf(String::isNotEmpty) ?: return !template.hasSource
    return targetProfile in authorizedProfiles
}

internal sealed interface GatewaySwitchPlan {
    data class SwitchLocalPhone(
        val connectionId: String,
    ) : GatewaySwitchPlan

    data class SwitchRemoteServer(
        val connectionId: String,
        val server: DashboardServer,
        val label: String,
    ) : GatewaySwitchPlan

    data class SwitchViaSshTunnel(
        val connectionId: String,
        val label: String,
    ) : GatewaySwitchPlan

    data class FallbackToPicker(
        val connectionId: String,
        val reason: String,
    ) : GatewaySwitchPlan
}

internal fun resolveGatewaySwitchTarget(
    connection: SavedGatewayConnection,
    allowConfirmedPrivateHttp: Boolean = false,
): GatewaySwitchPlan =
    when (connection.kind) {
        GatewayConnectionKind.LOCAL -> GatewaySwitchPlan.SwitchLocalPhone(connection.id)
        GatewayConnectionKind.URL, GatewayConnectionKind.CLOUD -> {
            val raw = connection.url?.trim().orEmpty()
            val parsed = parseDashboardServer(raw, allowConfirmedPrivateHttp = allowConfirmedPrivateHttp)
            if (parsed is DashboardServerInput.Valid) {
                GatewaySwitchPlan.SwitchRemoteServer(
                    connectionId = connection.id,
                    server = parsed.server,
                    label = connection.label,
                )
            } else {
                GatewaySwitchPlan.FallbackToPicker(connection.id, "连接缺少有效地址或需先确认私有网络 HTTP")
            }
        }
        GatewayConnectionKind.SSH -> GatewaySwitchPlan.SwitchViaSshTunnel(connection.id, connection.label)
    }

internal fun resolveActiveGatewayConnectionId(
    connections: List<SavedGatewayConnection>,
    activeOrigin: HttpUrl,
    isLocalPhone: Boolean,
): String? {
    if (isLocalPhone) {
        return connections.firstOrNull { it.kind == GatewayConnectionKind.LOCAL }?.id
    }
    val currentDisplay = activeOrigin.toString().trimEnd('/')
    return connections
        .firstOrNull { conn ->
            conn.url?.trimEnd('/').equals(currentDisplay, ignoreCase = true)
        }?.id
}

internal fun importThemePackFromBytes(
    fileName: String,
    bytes: ByteArray,
    active: HermesThemePackSpec = HermesThemePackSpec(),
): List<ThemeArchive> {
    require(bytes.isNotEmpty() && bytes.size.toLong() <= VSIX_MAX_ARCHIVE_BYTES) {
        "主题文件为空或超过 40 MiB 上限"
    }
    val lower = fileName.trim().lowercase(Locale.ROOT)
    val zip = bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
    if (zip || lower.endsWith(".zip") || lower.endsWith(".hermestheme") || lower.endsWith(".vsix")) {
        // Choose the format once. A rejected Hermes archive must never be retried as an extension.
        val firstEntry = ZipInputStream(bytes.inputStream()).use { it.nextEntry?.name.orEmpty() }
        val extension =
            lower.endsWith(".vsix") ||
                firstEntry.startsWith("extension/") ||
                firstEntry in setOf("extension.vsixmanifest", "[Content_Types].xml", "_rels/.rels")
        if (!extension || lower.endsWith(".hermestheme")) return listOf(readThemePack(bytes))
        return importVsixArchive(bytes).foldedPacks.map { ThemeArchive(it.colorsOn(active), null, false) }
    }

    val raw = bytes.decodeToString(throwOnInvalidSequence = true)
    val pack =
        if (lower.endsWith(".yaml") || lower.endsWith(".yml")) {
            require(!raw.trimStart().startsWith("{") && !Regex("(?m)^\\s*(format|specVersion)\\s*:").containsMatchIn(raw)) {
                HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE
            }
            CanonicalSkinDocument.parseYaml(raw).toThemeSpec()
        } else {
            val fallbackName =
                fileName
                    .substringAfterLast('/')
                    .substringBeforeLast('.')
                    .trim()
                    .ifBlank { "导入主题" }
            val json = parseColorThemeJson(raw)
            if (json.has("format") || json.has("specVersion")) {
                // Parse the original bytes strictly. Only VS Code themes permit JSONC syntax.
                return listOf(readThemeText(raw))
            }
            importVsCodeThemeObject(json, fallbackName)
        }
    return listOf(ThemeArchive(pack.colorsOn(active), null, false))
}

internal sealed interface ArtifactOpenAction {
    data class OpenTextFile(
        val path: String,
    ) : ArtifactOpenAction

    data class OpenDirectory(
        val path: String,
    ) : ArtifactOpenAction

    data class OpenExternalUrl(
        val url: String,
    ) : ArtifactOpenAction

    data class Unavailable(
        val reason: String,
    ) : ArtifactOpenAction
}

internal fun resolveArtifactOpenAction(artifact: TrackedArtifact): ArtifactOpenAction {
    val cleanPath = artifact.path?.trim()?.takeIf(String::isNotEmpty)
    if (cleanPath != null && isValidWorkspaceRemotePath(cleanPath)) {
        val lower = cleanPath.lowercase(Locale.ROOT)
        val binaryExt =
            listOf(".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".pdf", ".docx", ".xlsx", ".zip", ".tar", ".gz", ".mp3", ".mp4")
        return if (artifact.kind == ArtifactFilterKind.IMAGE || binaryExt.any(lower::endsWith)) {
            ArtifactOpenAction.OpenDirectory(workspaceParentPath(cleanPath).orEmpty())
        } else {
            ArtifactOpenAction.OpenTextFile(cleanPath)
        }
    }
    val cleanUrl = artifact.url?.trim()?.takeIf(String::isNotEmpty)
    if (cleanUrl != null && isAllowedExternalBrowserUrl(cleanUrl)) {
        return ArtifactOpenAction.OpenExternalUrl(cleanUrl)
    }
    return ArtifactOpenAction.Unavailable("该成果缺少可打开的工作区路径或安全 HTTPS 链接")
}

internal fun deriveSessionLiveMetrics(
    activeProfile: String?,
    enhanced: EnhancedAnalyticsSnapshot?,
    overrideMetrics: SessionLiveMetrics? = null,
): SessionLiveMetrics =
    SessionLiveMetrics(
        model = overrideMetrics?.model ?: enhanced?.models?.firstOrNull()?.model,
        activeProfile = overrideMetrics?.activeProfile ?: activeProfile?.takeIf(String::isNotBlank),
        reasoningEffort = overrideMetrics?.reasoningEffort,
        inputTokens = overrideMetrics?.inputTokens ?: enhanced?.inputTokens,
        outputTokens = overrideMetrics?.outputTokens ?: enhanced?.outputTokens,
        cacheReadTokens = overrideMetrics?.cacheReadTokens ?: enhanced?.cacheReadTokens,
        reasoningTokens = overrideMetrics?.reasoningTokens ?: enhanced?.reasoningTokens,
        cacheHitRate = overrideMetrics?.cacheHitRate ?: enhanced?.cacheHitRate,
        estimatedCostUsd = overrideMetrics?.estimatedCostUsd ?: enhanced?.estimatedCostUsd,
        actualCostUsd = overrideMetrics?.actualCostUsd ?: enhanced?.actualCostUsd,
        contextUsedTokens = overrideMetrics?.contextUsedTokens ?: enhanced?.contextUsedTokens,
        contextWindowTokens = overrideMetrics?.contextWindowTokens ?: enhanced?.contextWindowTokens,
        tokensPerSecond = overrideMetrics?.tokensPerSecond ?: enhanced?.avgTokensPerSecond,
    )

internal fun buildVoiceConfigPatch(
    mode: LiveVoiceChatMode,
    sttProvider: String,
    ttsProvider: String,
    geminiModel: String,
    elevenLabsVoiceId: String,
): JSONObject =
    JSONObject().apply {
        val voice =
            JSONObject().apply {
                put("voice_chat_mode", mode.wireValue)
                if (geminiModel.isNotBlank()) {
                    put("gemini_live", JSONObject().put("model", geminiModel.trim()))
                }
            }
        put("voice", voice)
        if (sttProvider.isNotBlank()) {
            put("stt", JSONObject().put("provider", sttProvider.trim()))
        }
        val tts =
            JSONObject().apply {
                if (ttsProvider.isNotBlank()) put("provider", ttsProvider.trim())
                if (elevenLabsVoiceId.isNotBlank()) {
                    put("elevenlabs", JSONObject().put("voice_id", elevenLabsVoiceId.trim()))
                }
            }
        if (tts.length() > 0) put("tts", tts)
    }

internal data class PersistedLiveVoicePrefs(
    val mode: LiveVoiceChatMode? = null,
    val sttProvider: String? = null,
    val ttsProvider: String? = null,
    val geminiModel: String? = null,
    val geminiVoice: String? = null,
    val elevenLabsVoiceId: String? = null,
)

internal class LiveVoicePrefsStore(
    private val prefs: SharedPreferences,
    private val profile: String,
) {
    private val keyPrefix = "live_voice.${profile.trim()}."

    fun load(): PersistedLiveVoicePrefs =
        PersistedLiveVoicePrefs(
            mode = prefs.getString("${keyPrefix}mode", null)?.let(LiveVoiceChatMode::fromWire),
            sttProvider = prefs.getString("${keyPrefix}stt", null)?.takeIf(String::isNotBlank),
            ttsProvider = prefs.getString("${keyPrefix}tts", null)?.takeIf(String::isNotBlank),
            geminiModel = prefs.getString("${keyPrefix}gemini_model", null)?.takeIf(String::isNotBlank),
            geminiVoice = prefs.getString("${keyPrefix}gemini_voice", null)?.takeIf(String::isNotBlank),
            elevenLabsVoiceId = prefs.getString("${keyPrefix}elevenlabs_voice", null)?.takeIf(String::isNotBlank),
        )

    fun save(
        mode: LiveVoiceChatMode,
        sttProvider: String,
        ttsProvider: String,
        geminiModel: String,
        elevenLabsVoiceId: String,
        geminiVoice: String = "",
    ) {
        prefs
            .edit()
            .putString("${keyPrefix}mode", mode.wireValue)
            .putString("${keyPrefix}stt", sttProvider.trim())
            .putString("${keyPrefix}tts", ttsProvider.trim())
            .putString("${keyPrefix}gemini_model", geminiModel.trim())
            .putString("${keyPrefix}gemini_voice", geminiVoice.trim())
            .putString("${keyPrefix}elevenlabs_voice", elevenLabsVoiceId.trim())
            .apply()
    }
}

internal fun createClipboardClip(
    label: String,
    text: String,
    sensitive: Boolean,
): ClipData =
    ClipData.newPlainText(label, text).apply {
        if (sensitive) {
            description.extras =
                PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
        }
    }

internal fun verifyMessagingChannelsWrite(
    hasIdentity: Boolean,
    authMatches: Boolean,
    ownerPresent: Boolean,
    ownerRetained: Boolean,
    requireCurrentPage: Boolean = false,
    isCurrentPage: Boolean = true,
) {
    if (!hasIdentity || !authMatches || !ownerPresent || !ownerRetained) {
        throw ApiException("当前账号或 Bot 授权已变化，已取消操作", 403)
    }
    if (requireCurrentPage && !isCurrentPage) {
        throw ApiException("页面已切换，已取消操作", 409)
    }
}

internal fun resolveGatewaySwitchUnauthNotice(
    label: String,
    isCloudAgent: Boolean,
    switchError: String?,
): String? {
    val err = switchError ?: return null
    if ("请先登录" !in err && "登录已失效" !in err) return null
    return if (isCloudAgent) {
        "已添加云端实例，但尚未登录或登录已失效，已保留当前连接。请在服务器管理中完成登录。"
    } else {
        "「$label」尚未登录或登录已失效，已保留当前连接。请在服务器管理中完成登录。"
    }
}

internal fun resolveGatewayFallbackNotice(reason: String): String = "${reason.trim().ifEmpty { "连接需要重新核对" }}，已保留当前连接。请在服务器管理中核对后再切换。"

internal class CommandCenterReadStateStore(
    private val prefs: SharedPreferences,
) {
    fun markedReadIds(): Set<String> = readSet(KEY_READ)

    fun markedUnreadIds(): Set<String> = readSet(KEY_UNREAD)

    fun setRead(
        itemId: String,
        read: Boolean,
    ): Pair<Set<String>, Set<String>> {
        val clean = itemId.trim()
        if (clean.isEmpty()) return markedReadIds() to markedUnreadIds()
        val nextRead = markedReadIds().toMutableSet()
        val nextUnread = markedUnreadIds().toMutableSet()
        if (read) {
            nextRead.add(clean)
            nextUnread.remove(clean)
        } else {
            nextRead.remove(clean)
            nextUnread.add(clean)
        }
        val cappedRead = nextRead.toList().takeLast(200).toSet()
        val cappedUnread = nextUnread.toList().takeLast(200).toSet()
        prefs
            .edit()
            .putString(KEY_READ, JSONArray(cappedRead.toList()).toString())
            .putString(KEY_UNREAD, JSONArray(cappedUnread.toList()).toString())
            .apply()
        return cappedRead to cappedUnread
    }

    private fun readSet(key: String): Set<String> {
        val raw = prefs.getString(key, null) ?: return emptySet()
        return runCatching {
            val arr = JSONArray(raw)
            buildSet {
                for (i in 0 until arr.length()) {
                    (arr.opt(i) as? String)?.trim()?.takeIf(String::isNotEmpty)?.let(::add)
                }
            }
        }.getOrDefault(emptySet())
    }

    companion object {
        private const val KEY_READ = "command_center.marked_read.v1"
        private const val KEY_UNREAD = "command_center.marked_unread.v1"
    }
}

internal data class CommandCenterServerTarget(
    val serverId: String,
    val serverLabel: String,
    val allowedProfiles: Set<String>,
    val activeSessionIdsByProfile: Map<String, List<String>> = emptyMap(),
    val agentLabels: Map<String, String> = emptyMap(),
    val localRuns: List<CommandCenterRunInput> = emptyList(),
    val localApprovals: List<CommandCenterApprovalInput> = emptyList(),
    val localClarifications: List<CommandCenterClarifyInput> = emptyList(),
    val localScheduledResults: List<RoutinesInboxItem> = emptyList(),
    val localDeliveryErrors: List<CommandCenterDeliveryErrorInput> = emptyList(),
)

internal suspend fun dispatchCommandCenterLoaderRpc(
    profile: String,
    method: String,
    params: JSONObject,
    callProfile: suspend (profile: String, method: String, params: JSONObject) -> JSONObject,
    callParityTool: suspend (profile: String, method: String, params: JSONObject) -> JSONObject,
): JSONObject =
    when (method) {
        "inbox.list" -> callProfile(profile, "inbox.list", params)
        "subagent.roster", "session.active_list" -> callProfile(profile, method, JSONObject())
        else -> callParityTool(profile, method, params)
    }

internal suspend fun syncCommandCenterScheduledRead(
    isPrimaryServer: Boolean,
    read: Boolean,
    hasLocalRoutine: Boolean,
    markLocalRoutineRead: suspend () -> Unit,
    callPrimaryInboxRead: suspend (Boolean) -> Unit,
    callPeerInboxRead: suspend (Boolean) -> Unit,
) {
    when {
        isPrimaryServer && read && hasLocalRoutine -> markLocalRoutineRead()
        isPrimaryServer -> callPrimaryInboxRead(read)
        else -> callPeerInboxRead(read)
    }
}

internal sealed interface CommandCenterActionRoute {
    data class OpenPrimarySession(
        val profile: String,
        val sessionId: String,
    ) : CommandCenterActionRoute

    data class SwitchPeerServer(
        val serverOriginKey: String,
        val serverLabel: String,
        val profile: String,
        val sessionId: String?,
    ) : CommandCenterActionRoute

    data class StopPrimarySubagent(
        val profile: String,
        val sessionId: String,
        val subagentId: String,
    ) : CommandCenterActionRoute

    data class StopPrimaryProcess(
        val profile: String,
        val sessionId: String,
        val processId: String,
    ) : CommandCenterActionRoute

    data class StopPrimaryTurn(
        val item: CommandCenterItem,
    ) : CommandCenterActionRoute

    data class StopPeerSubagent(
        val serverOriginKey: String,
        val profile: String,
        val sessionId: String,
        val subagentId: String,
    ) : CommandCenterActionRoute

    data class StopPeerProcess(
        val serverOriginKey: String,
        val profile: String,
        val sessionId: String,
        val processId: String,
    ) : CommandCenterActionRoute

    data class SwitchPeerBeforeStop(
        val serverOriginKey: String,
        val serverLabel: String,
    ) : CommandCenterActionRoute

    data object OpenArtifacts : CommandCenterActionRoute

    data class MarkRead(
        val item: CommandCenterItem,
        val read: Boolean,
        val isPrimaryServer: Boolean,
    ) : CommandCenterActionRoute

    data object NoOp : CommandCenterActionRoute
}

internal fun resolveCommandCenterActionTarget(
    action: CommandCenterAction,
    primaryServerId: String,
    activeProfile: String,
): CommandCenterActionRoute {
    val src = action.item.source
    if (src.serverId.isBlank() ||
        !nativeProfileName.matches(src.profile) ||
        src.profile in setOf("current", "all") ||
        action.item.expired
    ) {
        return CommandCenterActionRoute.NoOp
    }
    val isPrimary = src.serverId.trimEnd('/') == primaryServerId.trimEnd('/')
    val targetProfile = src.profile
    val sid = src.sessionId?.takeIf { it.isNotBlank() && it == it.trim() && !it.any(Char::isISOControl) }
    val label = src.serverLabel.ifBlank { src.serverId }
    return when (action) {
        is CommandCenterAction.JumpToSource,
        is CommandCenterAction.ApproveOrRespond,
        is CommandCenterAction.ContinueTask,
        is CommandCenterAction.ModifyTask,
        -> {
            if (!isPrimary) {
                CommandCenterActionRoute.SwitchPeerServer(
                    serverOriginKey = src.serverId,
                    serverLabel = label,
                    profile = targetProfile,
                    sessionId = sid,
                )
            } else if (sid != null) {
                CommandCenterActionRoute.OpenPrimarySession(profile = targetProfile, sessionId = sid)
            } else {
                CommandCenterActionRoute.NoOp
            }
        }
        is CommandCenterAction.StopTask -> {
            if (sid == null || !action.item.isActive || src.jobId != null) return CommandCenterActionRoute.NoOp
            val subId = src.subagentId?.takeIf { it.isNotBlank() && it == it.trim() }
            val procId = src.processId?.takeIf { it.isNotBlank() && it == it.trim() }
            when {
                action.item.category == CommandCenterCategory.SUBAGENT && subId != null && src.processId == null ->
                    if (isPrimary) {
                        CommandCenterActionRoute.StopPrimarySubagent(targetProfile, sid, subId)
                    } else {
                        CommandCenterActionRoute.StopPeerSubagent(src.serverId, targetProfile, sid, subId)
                    }
                action.item.category == CommandCenterCategory.BACKGROUND_PROCESS && procId != null && src.subagentId == null ->
                    if (isPrimary) {
                        CommandCenterActionRoute.StopPrimaryProcess(targetProfile, sid, procId)
                    } else {
                        CommandCenterActionRoute.StopPeerProcess(src.serverId, targetProfile, sid, procId)
                    }
                action.item.category == CommandCenterCategory.ACTIVE_RUN && src.subagentId == null && src.processId == null ->
                    if (isPrimary) {
                        CommandCenterActionRoute.StopPrimaryTurn(action.item)
                    } else {
                        CommandCenterActionRoute.SwitchPeerBeforeStop(src.serverId, label)
                    }
                else -> CommandCenterActionRoute.NoOp
            }
        }
        is CommandCenterAction.OpenArtifacts -> CommandCenterActionRoute.OpenArtifacts
        is CommandCenterAction.MarkRead -> CommandCenterActionRoute.MarkRead(action.item, action.read, isPrimary)
    }
}

internal suspend fun collectChainedVoiceReplyFromEvents(
    events: ReceiveChannel<JSONObject>,
    targetSessionId: String,
    targetAdmissionId: String? = null,
    timeoutMs: Long = 90_000L,
): String? =
    withTimeoutOrNull(timeoutMs) {
        val deltas = StringBuilder()
        for (raw in events) {
            val ev = NativeEvent.read(raw)
            if (ev.sessionId.isNotBlank() && ev.sessionId != targetSessionId) continue
            if (!targetAdmissionId.isNullOrBlank() && ev.admissionId.isNotBlank() && ev.admissionId != targetAdmissionId) {
                continue
            }
            when (ev.type) {
                "message.delta" -> {
                    val chunk = if (ev.payload.isNull("text")) "" else ev.payload.optString("text", "")
                    if (chunk.isNotEmpty()) deltas.append(chunk)
                }
                "message.complete" -> {
                    val wireText = ev.payload.nativeText("text").ifEmpty { ev.payload.nativeText("content") }
                    val finalReply = wireText.ifBlank { deltas.toString() }.trim()
                    return@withTimeoutOrNull finalReply.ifEmpty { null }
                }
                "error" -> {
                    val partial = deltas.toString().trim()
                    return@withTimeoutOrNull partial.ifEmpty { null }
                }
            }
        }
        deltas.toString().trim().ifEmpty { null }
    }

internal suspend fun executeChainedVoiceTurn(
    gateway: NativeGateway,
    profile: String,
    sessionId: String?,
    transcript: String,
    timeoutMs: Long = 90_000L,
    onSessionResolved: (String) -> Unit = {},
): String? {
    val cleanTranscript = transcript.trim()
    if (cleanTranscript.isEmpty()) return null
    val handle = gateway.withProfile(profile).open(receivePrompts = false)
    return try {
        val attachment =
            attachNative(
                connection = handle,
                sessionId = sessionId,
                requestId = Api.newIdempotencyKey(),
            )
        onSessionResolved(attachment.sessionId)
        val submitParams =
            if (handle.contract == NativeChatContract.SessionAuthority) {
                JSONObject()
                    .put("session_id", attachment.sessionId)
                    .put("submission_id", Api.newIdempotencyKey())
                    .put("text", cleanTranscript)
            } else {
                desktopSubmitParams(attachment.sessionId, cleanTranscript)
            }
        val submitReply = handle.call("prompt.submit", submitParams)
        val admissionId = submitReply.clean("admission_id").takeIf(String::isNotBlank)
        collectChainedVoiceReplyFromEvents(
            events = handle.events,
            targetSessionId = attachment.sessionId,
            targetAdmissionId = admissionId,
            timeoutMs = timeoutMs,
        )
    } finally {
        handle.close()
    }
}

internal suspend fun loadAndAggregateCommandCenter(
    loader: CommandCenterGatewayLoader,
    targets: List<CommandCenterServerTarget>,
    markedReadIds: Set<String> = emptySet(),
    markedUnreadIds: Set<String> = emptySet(),
    nowEpochMs: Long = System.currentTimeMillis(),
): CommandCenterSnapshot {
    val slices =
        targets.map { target ->
            val remote =
                try {
                    loader.loadServerSlice(
                        serverId = target.serverId,
                        serverLabel = target.serverLabel,
                        allowedProfiles = target.allowedProfiles,
                        activeSessionIdsByProfile = target.activeSessionIdsByProfile,
                        agentLabels = target.agentLabels,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Exception) {
                    CommandCenterServerSlice(
                        serverId = target.serverId,
                        serverLabel = target.serverLabel,
                        allowedProfiles = target.allowedProfiles,
                        agentLabels = target.agentLabels,
                        serverError = err.message ?: "无法读取服务器状态",
                    )
                }
            remote.copy(
                runs = (target.localRuns + remote.runs).distinctBy { "${it.profile}:${it.sessionId}:${it.runId}" },
                approvals = (target.localApprovals + remote.approvals).distinctBy { "${it.profile}:${it.requestId}" },
                clarifications = (target.localClarifications + remote.clarifications).distinctBy { "${it.profile}:${it.requestId}" },
                scheduledResults = (remote.scheduledResults + target.localScheduledResults).distinctBy { "${it.profile}:${it.sessionId}" },
                deliveryErrors = (target.localDeliveryErrors + remote.deliveryErrors).distinctBy { "${it.profile}:${it.deliveryId}" },
            )
        }
    return CommandCenterAggregator.aggregate(
        slices = slices,
        nowEpochMs = nowEpochMs,
        markedReadIds = markedReadIds,
        markedUnreadIds = markedUnreadIds,
    )
}

internal fun readDocumentBytesBounded(
    context: Context,
    uri: Uri,
    maxBytes: Long,
): Pair<String, ByteArray> {
    val fileName =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.takeIf(String::isNotEmpty) else null
            }
        }.getOrNull() ?: uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.trim()
            ?.takeIf(String::isNotEmpty) ?: "document.bin"
    val bytes =
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                require(total <= maxBytes) { "文件超过允许的最大读取上限" }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: throw IllegalStateException("无法读取所选文件")
    return fileName to bytes
}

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

internal fun buildBillingStepUpCaller(
    api: Api,
    profile: String?,
): BillingStepUpCaller =
    BillingStepUpCaller { _, onVerification, beforeSend ->
        val cleanProfile =
            profile?.trim()?.takeIf { nativeProfileName.matches(it) && it !in setOf("all", "current") }
                ?: api.nativeGateway.currentProfile
                ?: "default"
        api.nativeGateway.callBillingStepUp(
            profile = cleanProfile,
            onVerification = onVerification,
            beforeSend = beforeSend,
        )
    }

internal fun resolveEnrolledMobileGrantSubject(
    context: Context,
    api: Api,
    dashboardAccount: DashboardAccount?,
    profile: String?,
): MobileGrantSubject? = resolveActiveMobileGrantSubject(context, api, dashboardAccount, profile)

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
        if (!wave2.kanbanSnapshot.loading) {
            wave2.probeAndLoadKanban(
                authGen = uiAuth,
                preferredSlug = wave2.kanbanSnapshot.activeBoardSlug,
                onUnauthorized = onUnauthorized,
            )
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
        onCreateTaskForBoard = { expectedBoardSlug, draft ->
            wave2.createKanbanTask(
                draft = draft,
                authorizedProfiles = authorizedSet,
                authGen = uiAuth,
                onUnauthorized = onUnauthorized,
                expectedBoardSlug = expectedBoardSlug,
            )
        },
        onUpdateTaskForBoard = { expectedBoardSlug, taskId, draft, existingDetail ->
            wave2.updateKanbanTask(
                taskId = taskId,
                draft = draft,
                authorizedProfiles = authorizedSet,
                authGen = uiAuth,
                onUnauthorized = onUnauthorized,
                expectedBoardSlug = expectedBoardSlug,
                existingDetail = existingDetail,
            )
        },
        onCreateDraftChanged = { boardSlug, draft -> wave2.saveKanbanCreateDraft(boardSlug, draft) },
        onDismissPendingCreate = { boardSlug, idempotencyKey ->
            wave2.dismissKanbanPendingCreate(boardSlug, idempotencyKey)
        },
        accountKey = wave2.accountKey,
        onMoveTask = { taskId, targetStatus -> wave2.moveKanbanTask(taskId, targetStatus, uiAuth, onUnauthorized) },
        onReassignTask = { taskId, targetProfile ->
            wave2.reassignKanbanTask(taskId, targetProfile, authorizedSet, uiAuth, onUnauthorized)
        },
        onReassignTaskPinned = { target ->
            wave2.reassignKanbanTaskPinned(target, authorizedSet, uiAuth, onUnauthorized)
        },
        onAddComment = { taskId, body -> wave2.addKanbanComment(taskId, body, uiAuth, onUnauthorized) },
        onTerminateRun = { runId -> wave2.terminateKanbanRun(runId, uiAuth, onUnauthorized) },
        onTerminateTaskRun = { boardSlug, taskId, runId ->
            wave2.terminateKanbanRun(
                runId = runId,
                authGen = uiAuth,
                onUnauthorized = onUnauthorized,
                expectedBoardSlug = boardSlug,
                expectedTaskId = taskId,
            )
        },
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
    accountKey: String = wave2.accountKey,
    authorizedBots: List<Pair<String, String>> = emptyList(),
    liveMetrics: SessionLiveMetrics? = null,
) {
    val context = LocalContext.current
    val owner = remember(wave2, profile, uiAuth) { wave2.analyticsOwner(profile, uiAuth) }
    if (owner == null) {
        ProfileSettingsLayout("模型用量与统计", onBack) {
            SettingsNoticeCard(text = "请先选择可访问的 Bot 查看用量统计。", tone = HermesBadgeTone.Neutral)
        }
        return
    }
    val days = wave2.usage.selectedDays(owner)
    val statusBarStore =
        remember(accountKey) {
            ChatStatusBarConfigStore(context.accountPreferences("chat_status_bar", accountKey), scopeKey = accountKey)
        }
    var statusBarConfig by remember(statusBarStore) { mutableStateOf(statusBarStore.load()) }
    var enhanced by remember(owner, days) { mutableStateOf<EnhancedAnalyticsSnapshot?>(null) }
    var enhancedLoading by remember(owner, days) { mutableStateOf(false) }
    var agentBreakdown by remember(owner, days) { mutableStateOf<List<AgentUsageBreakdown>>(emptyList()) }
    var refreshNonce by remember(owner) { mutableIntStateOf(0) }
    val activeLabel =
        remember(authorizedBots, owner.profile) {
            authorizedBots.firstOrNull { it.first == owner.profile }?.second ?: owner.profile
        }

    LaunchedEffect(owner, days, online, refreshNonce) {
        wave2.usage.prepare(owner, online = online, onUnauthorized = onUnauthorized)
        if (!online) {
            enhancedLoading = false
            return@LaunchedEffect
        }
        enhancedLoading = true
        try {
            val primaryResult =
                wave2.analytics.fetchEnhancedAnalytics(
                    profile = owner.profile,
                    days = days,
                    agentLabel = activeLabel,
                    onUsage = { partial ->
                        enhanced = partial
                        if (agentBreakdown.isEmpty()) agentBreakdown = partial.agents
                    },
                )
            when (primaryResult) {
                is CachedProbeResult.Available -> {
                    enhanced = primaryResult.value
                    val collected = primaryResult.value.agents.toMutableList()
                    val others = authorizedBots.filter { it.first != owner.profile }
                    val gate = Semaphore(4)
                    val extraResults =
                        coroutineScope {
                            others
                                .map { (otherProfile, otherLabel) ->
                                    async {
                                        gate.withPermit {
                                            cancellableRunCatching {
                                                wave2.analytics.fetchEnhancedAnalytics(
                                                    profile = otherProfile,
                                                    days = days,
                                                    agentLabel = otherLabel,
                                                )
                                            }.getOrNull()
                                        }
                                    }
                                }.awaitAll()
                        }
                    for (otherRes in extraResults) {
                        if (otherRes is CachedProbeResult.Available) {
                            collected.addAll(otherRes.value.agents)
                        }
                    }
                    agentBreakdown = collected.distinctBy { it.profile }
                }
                is CachedProbeResult.TransientFailure -> {
                    if ((primaryResult.error as? ApiException)?.httpCode == 401) {
                        onUnauthorized(uiAuth)
                    }
                }
                else -> Unit
            }
        } finally {
            enhancedLoading = false
        }
    }

    val resolvedLiveMetrics =
        remember(owner.profile, enhanced, liveMetrics) {
            deriveSessionLiveMetrics(
                activeProfile = owner.profile,
                enhanced = enhanced,
                overrideMetrics = liveMetrics,
            )
        }
    AnalyticsScreen(
        snapshot = wave2.usage.forOwner(owner),
        isSplitPane = isSplitPane,
        onSelectPeriodDays = { wave2.usage.select(owner, it) },
        onRefresh = {
            wave2.usage.prepare(owner, online = online, forceDays = days, onUnauthorized = onUnauthorized)
            refreshNonce++
        },
        onBack = onBack,
        enhanced = enhanced,
        enhancedLoading = enhancedLoading,
        liveMetrics = resolvedLiveMetrics,
        agentBreakdown = agentBreakdown,
        statusBarConfig = statusBarConfig,
        onUpdateStatusBarConfig = { updated ->
            statusBarConfig = updated
            statusBarStore.save(updated)
        },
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
        if (allowedProfiles.isNotEmpty() && !combined.loading) {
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
    routeFocus: RouteFocus?,
    isCurrentPage: () -> Boolean,
    capabilitySnapshot: ProfileCapabilitySnapshot,
    reloadCapabilities: () -> Unit,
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
    templateRouting: TemplateRouting,
    attachments: ComposerAttachmentStore,
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    capabilityClient: CapabilityManagementClient,
    memoryClient: MemoryEditorClient,
    localeManager: AppLocaleManager,
    themeLibrary: ThemeLibrary,
    themePreferences: HermesThemePreferences,
    onboardingStore: OnboardingStore,
    helpState: androidx.compose.runtime.saveable.SaveableStateHolder,
    guideDestination: ExampleDestination?,
    onUseExample: (ExampleDestination, String) -> AppStringKey?,
    onManageBot: (String) -> String?,
    mobileGrantStore: MobileGrantStore,
    mobileCoordinator: MobileExecutionCoordinator,
    commandCenterSnapshot: CommandCenterSnapshot,
    directorySessions: List<DirectorySession>,
    uiAuth: Int,
    online: Boolean,
    onDismiss: () -> Unit,
    onNavigateRoute: (ParityRoute, RouteFocus?) -> Unit,
    onSelectBot: (String) -> Unit,
    onInsertDraft: (String) -> Boolean,
    onSendSlashCommand: (String) -> Boolean,
    onOpenSession: (profile: String, sessionId: String) -> Unit,
    onRequestStop: (CommandCenterItem) -> Unit,
    taskAccess: TaskAccess,
    onReview: (CommandCenterAction) -> Unit,
    onContinueRoutineInChat: (profile: String, sessionId: String, reply: String) -> Unit,
    onSwitchServer: () -> Unit,
    onSignOut: () -> Unit,
    onUnauthorized: (Int) -> Unit,
    onOpenStorageUsage: (() -> Unit)? = null,
    artifactTracker: ArtifactDiscoveryTracker? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val serverLabel = if (api.phone != null) "本机" else api.origin.host
    val authorizedProfileSet = remember(authorizedBots) { authorizedBots.mapTo(mutableSetOf()) { it.first } }
    val openExternalUrlChecked: (String) -> Boolean = { raw ->
        openExternalUrlWithCustomTabs(context, raw)
    }
    val openExternalUrl: (String) -> Unit = { raw ->
        openExternalUrlChecked(raw)
    }
    val copyText: (String) -> Unit = { text ->
        val clip = context.getSystemService(ClipboardManager::class.java)
        clip?.setPrimaryClip(createClipboardClip("Hermes", text, sensitive = false))
    }
    val copySensitiveText: (String) -> Unit = { text ->
        val clip = context.getSystemService(ClipboardManager::class.java)
        clip?.setPrimaryClip(createClipboardClip("Hermes", text, sensitive = true))
    }

    val fileBack = remember(route, routeFocus) { WorkspaceFileBack() }
    WorkspaceDialog(onClose = { fileBack.dispatch?.invoke() ?: onDismiss() }) {
        when (route) {
            is ParityRoute.BotDistribution -> {
                val owner = remember(route, activeProfile) { taskAccess.owner(activeProfile) }
                val client =
                    remember(api, owner) {
                        if (owner == null) {
                            null
                        } else {
                            runCatching {
                                api.nativeGateway.agentDistributionClient().guarded {
                                    taskAccess.retains(owner) && profiles.canStartChat(owner.profile)
                                }
                            }.getOrNull()
                        }
                    }
                if (client == null || owner == null || !taskAccess.retains(owner)) {
                    ParityOriginNoticeScreen("导入与导出 Bot", onDismiss)
                } else {
                    AgentDistributionScreen(
                        client = client,
                        existingProfiles = authorizedProfileSet,
                        initialExportProfile = owner.profile,
                        initialImport = route.importing,
                        authorized = { taskAccess.retains(owner) && profiles.canStartChat(owner.profile) },
                        onBack = onDismiss,
                        onImported = { name ->
                            scope.launch {
                                try {
                                    if (taskAccess.retains(owner)) profiles.refresh(name)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    Toast.makeText(context, "已导入。请手动刷新 Bot 列表。", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                    )
                }
            }
            ParityRoute.AccountPlan ->
                ParityAccountPlanRoute(
                    api = api,
                    profile = activeProfile,
                    sprint = sprint,
                    wave2 = wave2,
                    uiAuth = uiAuth,
                    onBack = onDismiss,
                    onOpenBrowser = { url -> openExternalUrlChecked(url.toString()) },
                    onOpenNousAuth = { onNavigateRoute(ParityRoute.Providers, RouteFocus.Provider("nous")) },
                    onSignOut = onSignOut,
                    onUnauthorized = onUnauthorized,
                )
            ParityRoute.GatewayConnections ->
                ParityGatewayConnectionsRoute(
                    api = api,
                    wave2 = wave2,
                    uiAuth = uiAuth,
                    onBack = onDismiss,
                    onOpenOAuthUrl = { start -> openExternalUrl(start.authorizeUrl.toString()) },
                    onUnauthorized = onUnauthorized,
                )
            ParityRoute.Providers, ParityRoute.ModelAdvanced, ParityRoute.LocalModels -> {
                val grant = profiles.avatarGrant(activeProfile)
                androidx.compose.runtime.key(route, accountKey, uiAuth, api, activeProfile, grant) {
                    val access = rememberModelWorkspaceAccess(sprint, profiles, activeProfile, uiAuth, onUnauthorized)
                    when (route) {
                        ParityRoute.Providers -> {
                            val client =
                                remember(access) {
                                    runCatching {
                                        ProviderManagementClient(api.origin, api.authenticatedHttpClient, access) { activeProfile }
                                    }.getOrNull()
                                }
                            if (client != null) {
                                ProviderManagementScreen(
                                    client = client,
                                    profile = activeProfile,
                                    initialProvider = (routeFocus as? RouteFocus.Provider)?.slug,
                                    onBack = onDismiss,
                                    onOpenVerificationUrl = { openExternalUrlWithCustomTabs(context, it) },
                                )
                            } else {
                                ParityOriginNoticeScreen("模型服务商", onDismiss)
                            }
                        }
                        ParityRoute.ModelAdvanced -> {
                            val client =
                                remember(access) {
                                    runCatching {
                                        ModelAdvancedClient(api.origin, api.authenticatedHttpClient, access) { activeProfile }
                                    }.getOrNull()
                                }
                            if (client != null) {
                                ModelAdvancedSettingsScreen(
                                    client = client,
                                    preferencesStore = sprint.modelDefaults(activeProfile),
                                    initialTab = (routeFocus as? RouteFocus.ModelTab)?.tab ?: ModelAdvancedTab.PREFERENCES,
                                    profile = activeProfile,
                                    modelCatalog = sprint.modelCatalogFor(activeProfile, uiAuth),
                                    onBack = onDismiss,
                                )
                            } else {
                                ParityOriginNoticeScreen("模型与路由", onDismiss)
                            }
                        }
                        else -> {
                            val client =
                                remember(access) {
                                    runCatching {
                                        LocalModelsClient(api.origin, api.authenticatedHttpClient, activeProfile, access)
                                    }.getOrNull()
                                }
                            if (client != null) {
                                LocalModelsScreen(client = client, onBack = onDismiss)
                            } else {
                                ParityOriginNoticeScreen("实例上的模型", onDismiss)
                            }
                        }
                    }
                }
            }
            ParityRoute.CommandCenter ->
                ParityCommandCenterRoute(
                    api = api,
                    accountKey = accountKey,
                    activeProfile = activeProfile,
                    onlyOwner = (routeFocus as? RouteFocus.BotTasks)?.owner,
                    authorizedBots = authorizedBots,
                    sprint = sprint,
                    baseSnapshot = commandCenterSnapshot,
                    uiAuth = uiAuth,
                    access = taskAccess,
                    onRequestStop = onRequestStop,
                    onReview = onReview,
                    onUnauthorized = onUnauthorized,
                    onBack = onDismiss,
                )
            ParityRoute.Kanban ->
                ParityKanbanSplitPane(
                    wave2 = wave2,
                    uiAuth = uiAuth,
                    authorizedBots = authorizedBots,
                    isSplitSecondary = false,
                    onBack = onDismiss,
                    onQuoteToChat = { quote ->
                        if (onInsertDraft(quote)) onDismiss()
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
                    accountKey = accountKey,
                    authorizedBots = authorizedBots,
                )
            ParityRoute.Plugins -> {
                val mcp = (routeFocus as? RouteFocus.Tool)?.takeIf { it.server == "MCP" && it.name.startsWith("mcp:") }
                when {
                    routeFocus is RouteFocus.InstallSkill -> {
                        val installOwner = remember(route, routeFocus, activeProfile) { taskAccess.owner(activeProfile) }
                        SkillHubBrowseSheet(
                            profile = activeProfile,
                            client = capabilityClient,
                            initial = routeFocus.value,
                            isCurrentTarget = { isCurrentPage() && installOwner != null && taskAccess.retains(installOwner) },
                            onInstalled = reloadCapabilities,
                            onDismiss = onDismiss,
                        )
                    }
                    routeFocus is RouteFocus.Skill || routeFocus == RouteFocus.Skills || routeFocus == RouteFocus.Mcp || mcp != null ->
                        BotProfileCapabilities(
                            profile = activeProfile,
                            label = activeProfileLabel,
                            snapshot = capabilitySnapshot,
                            store = profiles,
                            onRefresh = reloadCapabilities,
                            onSkillsChanged = reloadCapabilities,
                            onBack = onDismiss,
                            capabilityClient = capabilityClient,
                            memoryClient = memoryClient,
                            initialSkill = (routeFocus as? RouteFocus.Skill)?.id,
                            initialMcp = mcp?.name?.removePrefix("mcp:"),
                            startOnMcp = mcp != null || routeFocus == RouteFocus.Mcp,
                            isCurrentPage = isCurrentPage,
                        )
                    else ->
                        PluginCenterScreen(
                            profile = activeProfile,
                            client = capabilityClient,
                            embedded = false,
                            focus = routeFocus,
                            onBack = onDismiss,
                        )
                }
            }
            ParityRoute.SkillCurator -> {
                var skills by remember(activeProfile) { mutableStateOf<List<ManagedSkillItem>>(emptyList()) }
                LaunchedEffect(activeProfile) {
                    cancellableRunCatching { capabilityClient.listSkills(activeProfile) }.onSuccess { skills = it }
                }
                SkillCuratorSheet(
                    profile = activeProfile,
                    skills = skills,
                    client = capabilityClient,
                    memoryClient = memoryClient,
                    onSkillsChanged = {
                        scope.launch {
                            cancellableRunCatching { capabilityClient.listSkills(activeProfile) }.onSuccess { skills = it }
                        }
                    },
                    onSendSlashCommand = { cmd ->
                        if (onSendSlashCommand(cmd)) onDismiss()
                    },
                    onDismiss = onDismiss,
                )
            }
            ParityRoute.MemoryEditor ->
                MemoryEditorScreen(
                    profile = activeProfile,
                    client = memoryClient,
                    embedded = false,
                    onOpenStarMap = { onNavigateRoute(ParityRoute.StarMap, null) },
                    onSendSlashCommand = { cmd ->
                        if (onSendSlashCommand(cmd)) onDismiss()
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
                SelfAppControlGuard.ProtectScreen()
                ProtectSetupSecrets(active = true)
                val owner = remember(route, activeProfile, uiAuth, taskAccess) { taskAccess.owner(activeProfile) }
                val capturedAuthGen = remember(route, api, activeProfile, uiAuth) { api.nativeGateway.authenticationGeneration }
                val currentIsPage by androidx.compose.runtime.rememberUpdatedState(isCurrentPage)
                val ownerWriteGuard: () -> Unit = {
                    verifyMessagingChannelsWrite(
                        hasIdentity = api.identity != null,
                        authMatches = api.nativeGateway.authenticationGeneration == capturedAuthGen,
                        ownerPresent = owner != null,
                        ownerRetained = owner != null && taskAccess.retains(owner),
                    )
                }
                val pageWriteGuard: () -> Unit = {
                    verifyMessagingChannelsWrite(
                        hasIdentity = api.identity != null,
                        authMatches = api.nativeGateway.authenticationGeneration == capturedAuthGen,
                        ownerPresent = owner != null,
                        ownerRetained = owner != null && taskAccess.retains(owner),
                        requireCurrentPage = true,
                        isCurrentPage = currentIsPage(),
                    )
                }
                val client =
                    remember(api, owner, capturedAuthGen, taskAccess) {
                        if (owner == null || !taskAccess.retains(owner)) {
                            null
                        } else {
                            runCatching { MessagingChannelsClient(api.origin, api.authenticatedHttpClient, ownerWriteGuard) }.getOrNull()
                        }
                    }
                if (client != null) {
                    MessagingChannelsScreen(
                        client = client,
                        profile = activeProfile,
                        onBack = onDismiss,
                        beforeWrite = pageWriteGuard,
                    )
                } else {
                    ParityOriginNoticeScreen("消息渠道管理", onDismiss)
                }
            }
            ParityRoute.TelegramQuickSetup -> {
                SelfAppControlGuard.ProtectScreen()
                ProtectSetupSecrets(active = true)
                val owner = remember(route, activeProfile, uiAuth, taskAccess) { taskAccess.owner(activeProfile) }
                val capturedAuthGen = remember(route, api, activeProfile, uiAuth) { api.nativeGateway.authenticationGeneration }
                val currentIsPage by androidx.compose.runtime.rememberUpdatedState(isCurrentPage)
                val ownerWriteGuard: () -> Unit = {
                    verifyMessagingChannelsWrite(
                        hasIdentity = api.identity != null,
                        authMatches = api.nativeGateway.authenticationGeneration == capturedAuthGen,
                        ownerPresent = owner != null,
                        ownerRetained = owner != null && taskAccess.retains(owner),
                    )
                }
                val pageWriteGuard: () -> Unit = {
                    verifyMessagingChannelsWrite(
                        hasIdentity = api.identity != null,
                        authMatches = api.nativeGateway.authenticationGeneration == capturedAuthGen,
                        ownerPresent = owner != null,
                        ownerRetained = owner != null && taskAccess.retains(owner),
                        requireCurrentPage = true,
                        isCurrentPage = currentIsPage(),
                    )
                }
                val client =
                    remember(api, owner, capturedAuthGen, taskAccess) {
                        if (owner == null || !taskAccess.retains(owner)) {
                            null
                        } else {
                            runCatching { MessagingChannelsClient(api.origin, api.authenticatedHttpClient, ownerWriteGuard) }.getOrNull()
                        }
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
                        beforeWrite = pageWriteGuard,
                    )
                } else {
                    ParityOriginNoticeScreen("Telegram 快捷配对", onDismiss)
                }
            }
            is ParityRoute.WorkspaceFiles ->
                WorkspaceFilesRoute(
                    api = api,
                    owner = remember { taskAccess.owner(activeProfile) },
                    session = session,
                    access = taskAccess,
                    sprint = sprint,
                    tracker = artifactTracker,
                    profileLabel = activeProfileLabel,
                    serverLabel = serverLabel,
                    initialPath = route.initialPath,
                    focus = routeFocus as? RouteFocus.File,
                    back = fileBack,
                    onInsertDraft = onInsertDraft,
                    onBack = onDismiss,
                )
            ParityRoute.LiveVoice ->
                ParityLiveVoiceRoute(
                    api = api,
                    accountKey = accountKey,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    sessionId =
                        session.sessionId?.takeIf {
                            session.botProfile == activeProfile && taskAccess.locate(session) != null
                        },
                    onBack = onDismiss,
                )
            ParityRoute.MobileGrants -> {
                val locatedSession = taskAccess.locate(session)?.takeIf { session.botProfile == activeProfile }
                val activeSessionId = session.sessionId?.takeIf { locatedSession != null }
                val activeTaskId =
                    if (locatedSession != null && session.live?.finished == false) {
                        locatedSession.startedAt?.toString() ?: activeSessionId
                    } else {
                        commandCenterSnapshot.items
                            .firstOrNull { item ->
                                item.isActive &&
                                    !item.expired &&
                                    item.source.profile == activeProfile &&
                                    item.source.serverId.trimEnd('/') == api.origin.toString().trimEnd('/')
                            }?.source
                            ?.let { src -> src.location?.startedAt?.toString() ?: src.sessionId }
                    }
                ParityMobileGrantsRoute(
                    api = api,
                    dashboardAccount = dashboardAccount,
                    activeProfile = activeProfile,
                    activeProfileLabel = activeProfileLabel,
                    sessionId = activeSessionId,
                    activeTaskId = activeTaskId,
                    mobileGrantStore = mobileGrantStore,
                    mobileCoordinator = mobileCoordinator,
                    onBack = onDismiss,
                )
            }
            ParityRoute.ThemeGallery ->
                ParityThemeGalleryRoute(
                    transfer = routeFocus as? RouteFocus.ThemeTransfer,
                    themeLibrary = themeLibrary,
                    themePreferences = themePreferences,
                    onCopyText = copyText,
                    onOpenStorageUsage = onOpenStorageUsage,
                    onBack = onDismiss,
                )
            ParityRoute.LanguageSettings -> {
                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(lifecycleOwner, localeManager) {
                    val observer =
                        LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_RESUME) {
                                localeManager.syncFromSystem()
                            }
                        }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }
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
                val original = remember { taskAccess.owner(activeProfile) }
                if (original == null || original.profile != activeProfile || !taskAccess.retains(original)) {
                    ProfileSettingsLayout("自动归档", onDismiss) {
                        Text("Bot 或访问权限已变化。请重新打开自动归档。")
                    }
                } else {
                    val editing = rememberCoroutineScope()

                    fun current() = editing.isActive && taskAccess.retains(original)
                    val controller =
                        remember(original, api) {
                            val store =
                                AutoArchivePolicyStore(
                                    SharedPrefsAutoArchiveStorage(context.accountPreferences("auto_archive", accountKey)),
                                )
                            val service = api.services.rest("/api/config", profile = original.profile)
                            val writeService = api.services.rest("/api/config", "PUT", profile = original.profile)
                            val gateway =
                                AutoArchiveConfigClient(
                                    base = api.origin,
                                    client = api.authenticatedHttpClient,
                                    identity = { api.identity },
                                    generation = { api.nativeGateway.authenticationGeneration },
                                    authorize = { profile, writing ->
                                        if (original.profile != profile || !current()) throw CancellationException("访问权限已变化")
                                        api.services.requireRead(if (writing) writeService else service, manual = true)
                                    },
                                    epoch = { api.services.epochFor(service) },
                                )
                            AutoArchivePolicyController(
                                store,
                                gateway,
                                original.profile,
                                current = ::current,
                                epoch = { api.services.epochFor(service) },
                                unauthorized = { onUnauthorized(original.login) },
                            )
                        }
                    LaunchedEffect(controller) { controller.refresh() }
                    AutoArchiveSettingsSheet(
                        uiState = controller.state,
                        targetLabel = "$serverLabel · ${original.profile}",
                        onUpdate = { enabled, days -> editing.launch { controller.update(enabled, days) } },
                        onDismiss = onDismiss,
                        previewSessions = directorySessions.autoArchiveFor(original.profile) { taskAccess.retains(original, it) },
                        onRetryRefresh = { editing.launch { controller.refresh() } },
                    )
                }
            }
            ParityRoute.GitReview ->
                ParityGitReviewRoute(
                    api = api,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    profileLabel = activeProfileLabel,
                    session = session,
                    sprint = sprint,
                    artifactTracker = artifactTracker,
                    taskAccess = taskAccess,
                    uiAuth = uiAuth,
                    onUnauthorized = onUnauthorized,
                    onOpenUrl = openExternalUrl,
                    onBack = onDismiss,
                )
            ParityRoute.Terminal ->
                ParityTerminalRoute(
                    api = api,
                    accountKey = accountKey,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    onCopyText = copySensitiveText,
                    onSendSelectionToAgent = { draft ->
                        if (onInsertDraft(draft)) onDismiss()
                    },
                    onBack = onDismiss,
                )
            ParityRoute.BotScreen -> {
                val client =
                    remember(api, api.services, activeProfile) {
                        runCatching { api.botScreenClient(activeProfile) }.getOrNull()
                    }
                if (client != null) {
                    BotScreenView(client = client, onBack = onDismiss)
                } else {
                    ParityOriginNoticeScreen("Bot 虚拟桌面", onDismiss)
                }
            }
            is ParityRoute.VaultAndConfig -> {
                val activeSessionId =
                    session.sessionId?.takeIf {
                        session.botProfile == activeProfile && taskAccess.locate(session) != null
                    }
                ParityVaultAndConfigRoute(
                    api = api,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    activeSessionId = activeSessionId,
                    initialTab = route.initialTab,
                    onCopySecret = copySensitiveText,
                    onOpenSession =
                        activeSessionId?.let { sid ->
                            { onOpenSession(activeProfile, sid) }
                        },
                    onBack = onDismiss,
                )
            }
            ParityRoute.SystemDiagnostics ->
                ParitySystemDiagnosticsRoute(
                    firstSection = (routeFocus as? RouteFocus.Diagnostics)?.section ?: DiagnosticSection.Overview,
                    api = api,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    onCopyText = copySensitiveText,
                    onOpenLogsViewer = { onNavigateRoute(ParityRoute.LogsViewer, null) },
                    onBack = onDismiss,
                )
            ParityRoute.LogsViewer ->
                ParityLogsViewerRoute(
                    api = api,
                    profile = activeProfile,
                    directorySessions = directorySessions,
                    onCopyText = copySensitiveText,
                    onAnalyzeWithAi = { draft ->
                        if (onInsertDraft(draft)) onDismiss()
                    },
                    onOpenSession = { prof, sid ->
                        onDismiss()
                        onOpenSession(prof, sid)
                    },
                    onOpenRoutinesInbox = { onNavigateRoute(ParityRoute.RoutinesInbox, null) },
                    onBack = onDismiss,
                )
            ParityRoute.ForeignSessionImport ->
                ProfileSettingsLayout("导入外部对话", onDismiss) {
                    val owner = remember { taskAccess.owner(activeProfile) }
                    if (owner == null || owner.profile != activeProfile || !taskAccess.retains(owner)) {
                        Text("Bot 或访问权限已变化。请重新打开导入页面。")
                    } else {
                        val reading = rememberCoroutineScope()
                        val reader =
                            remember(owner) {
                                ForeignSessionReader(api, sprint.sessionControl, taskAccess, owner, reading, onUnauthorized)
                            }
                        ForeignSessionImportInlinePanel(reader, "$serverLabel · ${owner.profile}") { sid ->
                            if (reader.current && taskAccess.retains(owner, sid)) {
                                onDismiss()
                                onOpenSession(owner.profile, sid)
                            }
                        }
                    }
                }
            ParityRoute.TaskTemplates ->
                androidx.compose.runtime.key(templates, taskAccess) {
                    val source = remember { taskAccess.locate(session) }
                    val original = source?.takeIf { it.owner.profile == activeProfile && taskAccess.resolve(it) === session }
                    if (original == null) {
                        ProfileSettingsLayout("任务模板", onDismiss) {
                            SettingsNoticeCard(text = CHANGED_ROUTE_OWNER, tone = HermesBadgeTone.Neutral)
                        }
                    } else {
                        TaskTemplateDialog(
                            initialText = null,
                            currentDraft = session.input,
                            sourceProfile = activeProfile,
                            sourceRoom = session.hostedRoomKey,
                            sourceSession = original.historySessionId?.let { profileSessionKey(activeProfile, it) },
                            store = templates,
                            profiles = profiles,
                            attachments = attachments,
                            routing = templateRouting,
                            canRead = { template ->
                                taskAccess.resolve(original) === session &&
                                    canReadTaskTemplate(
                                        template,
                                        profiles.directory
                                            ?.profiles
                                            .orEmpty()
                                            .toSet(),
                                    ) &&
                                    templateRouting.source(template)?.invoke() == true
                            },
                            onDismiss = onDismiss,
                        )
                    }
                }
            ParityRoute.OnboardingReplay ->
                helpState.SaveableStateProvider("usage-help") {
                    // A Bot without an available chat model can still have editable provider settings.
                    val grant =
                        if (profiles.directoryVerified && activeProfile in authorizedProfileSet) {
                            profiles.avatarGrant(activeProfile)
                        } else {
                            null
                        }
                    val allowed = grant != null

                    fun stillAuthorized() =
                        isCurrentPage() && grant != null && profiles.directoryVerified && profiles.avatarGrant(activeProfile) == grant
                    val destination = requireNotNull(guideDestination)
                    val bots = authorizedBots.filter { profiles.canStartChat(it.first) }
                    val botGrants = bots.mapNotNull { (id, _) -> profiles.avatarGrant(id)?.let { id to it } }.toMap()
                    val readProgress: (suspend () -> AppStringKey)? =
                        if (activeProfile == "default" && allowed) {
                            {
                                val caller = buildGatewayRpcCaller(api, activeProfile)
                                val client =
                                    OnboardingRpcClient { method, params ->
                                        caller.call(method, params) { check(stillAuthorized()) }
                                    }
                                // A sessionless read retires the upstream's active first-chat sessions.
                                val progress =
                                    try {
                                        client.fetchState()
                                    } catch (error: ApiException) {
                                        if (error.httpCode == 401) onUnauthorized(uiAuth)
                                        throw error
                                    }
                                check(stillAuthorized())
                                when {
                                    progress.skipped -> AppStringKey.GUIDE_DESKTOP_SKIPPED
                                    progress.activeRunId != null -> AppStringKey.GUIDE_DESKTOP_RUNNING
                                    progress.completed -> AppStringKey.GUIDE_DESKTOP_DONE
                                    else -> AppStringKey.GUIDE_DESKTOP_OPEN
                                }
                            }
                        } else {
                            null
                        }
                    OnboardingFlowScreen(
                        store = onboardingStore,
                        services = api.services,
                        activeBot = guideAssistantName(activeProfile, activeProfileLabel, bots).takeIf { allowed },
                        availableBots = bots,
                        exampleDestination = destination,
                        exampleIssue = destination.rejection(session, uiAuth, activeProfile, grant, profiles.canStartChat(activeProfile)),
                        onUseExample = use@{ prompt ->
                            if (!isCurrentPage()) return@use AppStringKey.GUIDE_REOPEN
                            val issue = onUseExample(destination, prompt)
                            if (issue == null) onDismiss()
                            issue
                        },
                        onSelectBot = { profile ->
                            val expected = botGrants[profile]
                            val usable =
                                isCurrentPage() &&
                                    expected != null &&
                                    profiles.canStartChat(profile) &&
                                    profiles.canReceiveChat(profile, expected)
                            if (usable) {
                                onDismiss()
                                onSelectBot(profile)
                            }
                            usable
                        },
                        onManageBot = {
                            if (stillAuthorized()) onManageBot(activeProfile) else CHANGED_ROUTE_OWNER
                        },
                        onOpen = { target ->
                            if (target == ParityRoute.ThemeGallery || stillAuthorized()) {
                                onNavigateRoute(target, null)
                            }
                        },
                        onSwitchServer = {
                            if (isCurrentPage()) {
                                onDismiss()
                                onSwitchServer()
                            }
                        },
                        onRefreshBots = {
                            try {
                                profiles.refreshDirectory()
                            } catch (error: ApiException) {
                                if (error.httpCode == 401) onUnauthorized(uiAuth)
                                throw error
                            }
                        },
                        onReadProgress = readProgress,
                        onClose = onDismiss,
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
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    uiAuth: Int,
    onBack: () -> Unit,
    onOpenBrowser: (HttpUrl) -> Boolean,
    onOpenNousAuth: () -> Unit,
    onSignOut: () -> Unit,
    onUnauthorized: (Int) -> Unit,
) {
    val client =
        remember(api, profile) {
            runCatching {
                AccountBillingClient(
                    api.origin,
                    api.authenticatedHttpClient,
                    buildGatewayRpcCaller(api, profile),
                    profile,
                    stepUpCaller = buildBillingStepUpCaller(api, profile),
                )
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
                accountDisplayName = null,
                serverUserId = api.userId,
                serverLabel = if (api.phone != null) "本机" else api.origin.toString().removeSuffix("/"),
                botKey = profile,
                loading = true,
                initialized = false,
            ),
        )
    }

    fun Throwable.asBillingError(): BillingEnvelopeError {
        if (this is ApiException && httpCode == 401) {
            return BillingEnvelopeError(
                code = "server_unauthorized",
                message = "当前 Hermes 服务器登录已失效，请重新登录服务器",
            )
        }
        val code =
            when {
                this is ApiException && httpCode == 429 -> KnownBillingRefusalCode.RATE_LIMITED.wireCode
                this is ApiException && httpCode == 403 -> KnownBillingRefusalCode.ROLE_REQUIRED.wireCode
                else -> KnownBillingRefusalCode.TEMPORARILY_UNAVAILABLE.wireCode
            }
        return BillingEnvelopeError(
            code = code,
            message = message?.takeIf(String::isNotBlank) ?: defaultBillingErrorMessage(code),
        )
    }

    suspend fun collectProviderQuotas(): Map<String, ProviderQuota> {
        val catalog = sprint.modelCatalogFor(profile, uiAuth) ?: return uiState.overview.providerQuotas
        val providers = catalog.uniqueRoutes().filter { it.authenticated && it.quota != null }
        if (providers.isEmpty()) return emptyMap()
        val collected = linkedMapOf<String, ProviderQuota>()
        providers.forEach { route ->
            val inline = route.quota
            if (inline != null && !inline.onDemand) {
                collected[route.slug] = inline
            }
        }
        val onDemandSlugs = providers.filter { it.quota?.onDemand == true }.map { it.slug }.toSet()
        if (onDemandSlugs.isNotEmpty()) {
            val watch = sprint.modelCatalogWatch(profile, uiAuth, wave2.hermesFeatures(api), onUnauthorized)
            val fetched = cancellableRunCatching { watch?.quota?.read(onDemandSlugs) }.getOrNull()
            fetched?.providers?.forEach { (slug, quota) ->
                if (quota != null) collected[slug] = quota
            }
        }
        return collected
    }

    suspend fun refreshOverview(): Result<Unit> {
        uiState = uiState.copy(loading = true, notice = null, lastError = null)
        var refreshedError: BillingEnvelopeError? = null
        val outcome =
            cancellableRunCatching {
                var firstError: BillingEnvelopeError? = null

                fun recordError(err: Throwable) {
                    if (err is CancellationException) throw err
                    if (err is ApiException && err.httpCode == 401) {
                        onUnauthorized(uiAuth)
                    }
                    if (firstError == null) {
                        firstError = err.asBillingError()
                    }
                }

                val portal =
                    try {
                        client.fetchPortalStatus()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: ApiException) {
                        if (err.httpCode == 404) {
                            PortalAccountStatus(supported = false)
                        } else {
                            recordError(err)
                            uiState.overview.portal
                        }
                    } catch (err: Exception) {
                        recordError(err)
                        uiState.overview.portal
                    }
                val usage =
                    try {
                        client.fetchUsageBars()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: ApiException) {
                        if (err.httpCode == 404) {
                            BillingUsageModel()
                        } else {
                            recordError(err)
                            uiState.overview.usage
                        }
                    } catch (err: Exception) {
                        recordError(err)
                        uiState.overview.usage
                    }
                var billingFailed = false
                val billing =
                    try {
                        client.fetchBillingState().also { fetched ->
                            if (!fetched.ok || fetched.error != null) billingFailed = true
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: ApiException) {
                        if (err.httpCode == 404) {
                            null
                        } else {
                            billingFailed = true
                            recordError(err)
                            uiState.overview.billing
                        }
                    } catch (err: Exception) {
                        billingFailed = true
                        recordError(err)
                        uiState.overview.billing
                    }
                var subscriptionFailed = false
                val subscription =
                    try {
                        client.fetchSubscriptionState().also { fetched ->
                            if (!fetched.ok || fetched.error != null) subscriptionFailed = true
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: ApiException) {
                        if (err.httpCode == 404) {
                            null
                        } else {
                            subscriptionFailed = true
                            recordError(err)
                            uiState.overview.subscription
                        }
                    } catch (err: Exception) {
                        subscriptionFailed = true
                        recordError(err)
                        uiState.overview.subscription
                    }
                val freeTier =
                    try {
                        client.fetchFreeTierStatus()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: ApiException) {
                        if (err.httpCode == 404) {
                            null
                        } else {
                            recordError(err)
                            uiState.overview.freeTier
                        }
                    } catch (err: Exception) {
                        recordError(err)
                        uiState.overview.freeTier
                    }
                val providerQuotas = collectProviderQuotas()
                val effectiveError = firstError ?: billing?.error ?: subscription?.error ?: freeTier?.error
                val nextDisplayName =
                    when {
                        !billingFailed && billing?.orgName != null -> billing.orgName
                        !subscriptionFailed && subscription?.orgName != null -> subscription.orgName
                        billingFailed || subscriptionFailed -> uiState.accountDisplayName
                        else -> billing?.orgName ?: subscription?.orgName
                    }
                refreshedError = effectiveError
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
                                hostedCloudRunningCount =
                                    wave2.cloudSnapshot.machines.count {
                                        it.status.equals("running", ignoreCase = true)
                                    },
                                providerQuotas = providerQuotas,
                                isSelfHostedServer = api.phone == null,
                            ),
                        accountDisplayName = nextDisplayName,
                        loading = false,
                        initialized = true,
                        lastError = effectiveError,
                        subscriptionRefreshFailed = subscriptionFailed,
                        billingRefreshFailed = billingFailed,
                    )
            }.onFailure { err ->
                if (err is CancellationException) throw err
                uiState =
                    uiState.copy(
                        loading = false,
                        initialized = true,
                        lastError = err.asBillingError(),
                        notice = err.message,
                        subscriptionRefreshFailed = true,
                        billingRefreshFailed = true,
                    )
            }
        val err = refreshedError
        return if (outcome.isSuccess && err != null) {
            Result.failure(ApiException(err.message))
        } else {
            outcome
        }
    }
    LaunchedEffect(client) { refreshOverview() }
    val actions =
        remember(client) {
            object : AccountPlanActions {
                override suspend fun refresh() = refreshOverview()

                override suspend fun openPortalInBrowser(url: HttpUrl): Result<Unit> =
                    cancellableRunCatching {
                        if (!onOpenBrowser(url)) {
                            throw ApiException("无法打开外部浏览器，请检查系统浏览器设置后重试")
                        }
                    }

                override suspend fun signInNous(): Result<Unit> = cancellableRunCatching { onOpenNousAuth() }

                override suspend fun signOutCurrentServer(): Result<Unit> = cancellableRunCatching { onSignOut() }

                override suspend fun reconnectNous(): Result<Unit> = cancellableRunCatching { onOpenNousAuth() }

                override suspend fun previewTierChange(tierId: String) = cancellableRunCatching { client.previewSubscriptionChange(tierId) }

                override suspend fun confirmTierUpgrade(
                    tierId: String,
                    idempotencyKey: String,
                ) = cancellableRunCatching { client.upgradeSubscription(tierId, idempotencyKey) }

                override suspend fun scheduleTierChange(
                    tierId: String?,
                    cancel: Boolean,
                ) = cancellableRunCatching { client.scheduleSubscriptionChange(tierId, cancel) }

                override suspend fun resumeSubscription() =
                    cancellableRunCatching {
                        client.resumeSubscription()
                    }

                override suspend fun startTopUp(
                    amountUsd: Double,
                    idempotencyKey: String,
                ) = cancellableRunCatching { client.startTopUpCharge(amountUsd, idempotencyKey) }

                override suspend fun pollCharge(chargeId: String) = cancellableRunCatching { client.pollChargeStatus(chargeId) }

                override suspend fun updateAutoReload(
                    enabled: Boolean,
                    thresholdUsd: Double?,
                    topUpAmountUsd: Double?,
                ) = cancellableRunCatching { client.updateAutoReload(enabled, thresholdUsd, topUpAmountUsd) }

                override suspend fun updateKeepGoingOnCredits(enabled: Boolean) =
                    cancellableRunCatching { client.updateKeepGoingOnCredits(enabled) }

                override suspend fun requestStepUp(onVerification: (BillingStepUpVerification) -> Unit) =
                    cancellableRunCatching { client.requestBillingStepUp(onVerification = onVerification) }

                override suspend fun provisionOrClaimFreeTier() =
                    cancellableRunCatching {
                        client.provisionFreeTier()
                    }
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
    onUnauthorized: (Int) -> Unit,
) {
    val context = LocalContext.current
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

    suspend fun loadAll(preserveError: Boolean = false): Result<Unit> {
        uiState = uiState.copy(loading = true, error = if (preserveError) uiState.error else null)
        return cancellableRunCatching {
            val registry = client.listConnections()
            val agents = cancellableRunCatching { wave2.cloudDiscovery.fetchCloudAgents() }.getOrDefault(CloudAgentsSnapshot())
            val activeId = resolveActiveGatewayConnectionId(registry.connections, api.origin, api.phone != null)
            val surfaceNotice =
                if (registry.surfaceUnsupported) {
                    GATEWAY_SURFACE_UNSUPPORTED_MESSAGE
                } else {
                    uiState.notice
                }
            uiState =
                uiState.copy(
                    registry = registry,
                    activeConnectionId = activeId,
                    cloudMachines = wave2.cloudSnapshot,
                    cloudAgents = agents,
                    loading = false,
                    notice = surfaceNotice,
                )
        }.onFailure { err ->
            uiState = uiState.copy(loading = false, error = if (preserveError) uiState.error else (err.message ?: "无法读取连接列表"))
        }
    }
    LaunchedEffect(client) { loadAll() }
    val actions =
        remember(client, wave2, uiAuth, context, api) {
            object : GatewayConnectionActions {
                override suspend fun refreshAll() = loadAll()

                override suspend fun saveConnection(draft: GatewayConnectionDraft) =
                    cancellableRunCatching { client.saveConnection(draft) }.onSuccess {
                        uiState = uiState.copy(registry = it.registry)
                    }

                override suspend fun deleteConnection(connectionId: String) =
                    cancellableRunCatching { client.deleteConnection(connectionId) }.onSuccess {
                        uiState = uiState.copy(registry = it)
                    }

                override suspend fun setPrimary(connectionId: String) =
                    cancellableRunCatching { client.setPrimary(connectionId) }.onSuccess {
                        uiState = uiState.copy(registry = it)
                    }

                override suspend fun setLaunchMode(mode: GatewayLaunchMode) =
                    cancellableRunCatching { client.setLaunchMode(mode) }.onSuccess {
                        uiState = uiState.copy(registry = it)
                    }

                override suspend fun testConnection(connectionId: String): Result<GatewayProbeResult> {
                    uiState = uiState.copy(probingIds = uiState.probingIds + connectionId)
                    return cancellableRunCatching { client.testConnection(connectionId) }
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

                override fun beginSwitch(): Long = DashboardSessions.get(context).beginSwitch()

                override fun isSwitchCurrent(ticket: Long): Boolean = DashboardSessions.get(context).isSwitchCurrent(ticket)

                override suspend fun switchConnection(
                    connection: SavedGatewayConnection,
                    expectedSwitchSeq: Long?,
                ): Result<Unit> =
                    cancellableRunCatching {
                        val dashboard = DashboardSessions.get(context)
                        val ticket = expectedSwitchSeq ?: dashboard.beginSwitch()
                        if (!dashboard.isSwitchCurrent(ticket)) return@cancellableRunCatching
                        val alreadyConfirmedHttp =
                            dashboard.servers.any {
                                it.display.equals(connection.url?.trim()?.trimEnd('/'), ignoreCase = true)
                            }
                        when (val plan = resolveGatewaySwitchTarget(connection, allowConfirmedPrivateHttp = alreadyConfirmedHttp)) {
                            is GatewaySwitchPlan.SwitchLocalPhone -> {
                                if (!dashboard.isSwitchCurrent(ticket)) return@cancellableRunCatching
                                if (api.phone != null) {
                                    uiState = uiState.copy(activeConnectionId = connection.id, notice = "当前已连接到本机运行时")
                                    cancellableRunCatching { client.recordLastUsed(connection.id) }.onSuccess { updated ->
                                        if (dashboard.isSwitchCurrent(ticket)) uiState = uiState.copy(registry = updated)
                                    }
                                } else {
                                    dashboard.showPhone()
                                    onBack()
                                }
                            }
                            is GatewaySwitchPlan.SwitchRemoteServer -> {
                                if (!dashboard.isSwitchCurrent(ticket)) return@cancellableRunCatching
                                if (plan.server.origin == api.origin) {
                                    uiState = uiState.copy(activeConnectionId = connection.id, notice = "当前已连接到「${plan.label}」")
                                    cancellableRunCatching { client.recordLastUsed(connection.id) }.onSuccess { updated ->
                                        if (dashboard.isSwitchCurrent(ticket)) uiState = uiState.copy(registry = updated)
                                    }
                                    return@cancellableRunCatching
                                }
                                if (!dashboard.isSwitchCurrent(ticket)) return@cancellableRunCatching
                                if (plan.server !in dashboard.servers) {
                                    dashboard.addServer(plan.server)
                                    if (plan.label.isNotBlank()) dashboard.rename(plan.server, plan.label)
                                }
                                if (!dashboard.isSwitchCurrent(ticket)) return@cancellableRunCatching
                                val switchError = dashboard.switchTo(plan.server, expectedSwitchSeq = ticket)
                                val unauthNotice = resolveGatewaySwitchUnauthNotice(plan.label, isCloudAgent = false, switchError)
                                when {
                                    switchError == DashboardSessions.SWITCH_CANCELLED -> Unit
                                    switchError == null -> {
                                        uiState = uiState.copy(activeConnectionId = connection.id, notice = "已切换到「${plan.label}」")
                                        onBack()
                                    }
                                    unauthNotice != null -> {
                                        if (dashboard.isSwitchCurrent(ticket)) {
                                            uiState = uiState.copy(notice = unauthNotice)
                                        }
                                    }
                                    else -> throw IllegalStateException(switchError)
                                }
                            }
                            is GatewaySwitchPlan.SwitchViaSshTunnel -> {
                                val tunnel = client.connectSshTunnel(plan.connectionId)
                                if (!dashboard.isSwitchCurrent(ticket)) return@cancellableRunCatching
                                if (!tunnel.connected) {
                                    throw IllegalStateException("SSH 隧道未能建立连接")
                                }
                                val portNote = tunnel.localPort?.let { "（本地端口 $it）" }.orEmpty()
                                uiState =
                                    uiState.copy(
                                        notice = "SSH 隧道「${plan.label}」已就绪$portNote，当前对话仍连接原服务器",
                                    )
                            }
                            is GatewaySwitchPlan.FallbackToPicker -> {
                                if (dashboard.isSwitchCurrent(ticket)) {
                                    uiState = uiState.copy(notice = resolveGatewayFallbackNotice(plan.reason))
                                }
                            }
                        }
                    }

                override suspend fun startOAuth(connectionId: String) = cancellableRunCatching { client.startOAuth(connectionId) }

                @Suppress("unused")
                suspend fun completeOAuthCallback(
                    connectionId: String,
                    redirectUrl: String,
                ): Result<GatewayOAuthState> =
                    cancellableRunCatching { client.completeOAuth(connectionId, redirectUrl) }.also {
                        if (it.isSuccess) loadAll()
                    }

                override suspend fun revokeOAuth(connectionId: String) =
                    cancellableRunCatching { client.revokeOAuth(connectionId) }.also {
                        if (it.isSuccess) loadAll()
                    }

                override suspend fun saveSshConfig(
                    connectionId: String,
                    config: GatewaySshConfig,
                ) = cancellableRunCatching { client.saveSshConfig(connectionId, config) }.also {
                    if (it.isSuccess) loadAll()
                }

                override suspend fun deleteSshConfig(connectionId: String) =
                    cancellableRunCatching { client.deleteSshConfig(connectionId) }.also {
                        if (it.isSuccess) loadAll()
                    }

                override suspend fun refreshCloud(force: Boolean): Result<Unit> =
                    cancellableRunCatching {
                        wave2.refreshCloudMachines(refresh = force, authGen = uiAuth, onUnauthorized = onUnauthorized)
                        val agents = cancellableRunCatching { wave2.cloudDiscovery.fetchCloudAgents() }.getOrDefault(CloudAgentsSnapshot())
                        uiState = uiState.copy(cloudMachines = wave2.cloudSnapshot, cloudAgents = agents)
                    }

                override suspend fun wakeCloudAgent(
                    agentId: String,
                    accountId: String?,
                ): Result<CloudAgentActionResult> {
                    uiState = uiState.copy(busyAgentIds = uiState.busyAgentIds + agentId)
                    return try {
                        cancellableRunCatching { wave2.cloudDiscovery.startCloudAgent(agentId, accountId) }.also {
                            loadAll()
                        }
                    } finally {
                        uiState = uiState.copy(busyAgentIds = uiState.busyAgentIds - agentId)
                    }
                }

                override suspend fun connectCloudAgent(
                    agentId: String,
                    accountId: String?,
                    expectedSwitchSeq: Long?,
                ): Result<CloudAgentConnectResult> {
                    val dashboard = DashboardSessions.get(context)
                    val ticket = expectedSwitchSeq ?: dashboard.beginSwitch()
                    uiState = uiState.copy(busyAgentIds = uiState.busyAgentIds + agentId)
                    return try {
                        cancellableRunCatching { wave2.cloudDiscovery.connectCloudAgent(agentId, accountId) }
                            .onSuccess { connected ->
                                if (!dashboard.isSwitchCurrent(ticket)) return@onSuccess
                                val rawUrl = connected.dashboardUrl?.trim().orEmpty()
                                val validServer =
                                    if (connected.ok && rawUrl.isNotEmpty()) {
                                        (parseDashboardServer(rawUrl) as? DashboardServerInput.Valid)?.server
                                    } else {
                                        null
                                    }
                                if (validServer != null) {
                                    if (validServer.origin == api.origin) {
                                        uiState = uiState.copy(notice = "当前已连接到该云端实例")
                                    } else {
                                        if (!dashboard.isSwitchCurrent(ticket)) return@onSuccess
                                        if (validServer !in dashboard.servers) {
                                            dashboard.addServer(validServer)
                                        }
                                        if (!dashboard.isSwitchCurrent(ticket)) return@onSuccess
                                        val switchError = dashboard.switchTo(validServer, expectedSwitchSeq = ticket)
                                        var switchFailed = false
                                        val unauthNotice = resolveGatewaySwitchUnauthNotice("", isCloudAgent = true, switchError)
                                        when {
                                            switchError == DashboardSessions.SWITCH_CANCELLED -> Unit
                                            switchError == null -> {
                                                uiState = uiState.copy(notice = "已切换到云端实例")
                                                onBack()
                                                return@onSuccess
                                            }
                                            unauthNotice != null -> {
                                                if (dashboard.isSwitchCurrent(ticket)) {
                                                    uiState = uiState.copy(notice = unauthNotice)
                                                }
                                            }
                                            else -> {
                                                switchFailed = true
                                                if (dashboard.isSwitchCurrent(ticket)) {
                                                    uiState = uiState.copy(error = switchError)
                                                }
                                            }
                                        }
                                        if (dashboard.isSwitchCurrent(ticket)) loadAll(preserveError = switchFailed)
                                        return@onSuccess
                                    }
                                }
                                if (dashboard.isSwitchCurrent(ticket)) loadAll()
                            }
                    } finally {
                        uiState = uiState.copy(busyAgentIds = uiState.busyAgentIds - agentId)
                    }
                }
            }
        }
    GatewayConnectionScreen(
        state = uiState,
        actions = actions,
        onBack = onBack,
        onOpenOAuthUrl = onOpenOAuthUrl,
    )
}

internal fun checkLiveVoicePreSendNetwork(
    services: ServiceAvailability,
    profile: String,
    targetEngine: LiveVoiceChatMode,
): String? {
    val isLoopback = services.instancePath == ServicePath.LOOPBACK
    val route = services.network
    val externalVendor = targetEngine != LiveVoiceChatMode.CHAINED
    if (route.blocked && (!isLoopback || externalVendor)) {
        return "系统限制了应用网络访问，无法发起实时语音"
    }
    if (!isLoopback && route.disconnected) {
        return "当前网络已断开，无法发起实时语音；联网后不会自动重拨"
    }
    if (externalVendor && route.disconnected) {
        return "当前设备离线，无法直连外部实时语音服务；联网后不会自动重拨"
    }
    val target = services.rest("/api/audio/voice-live/session", "POST", profile)
    val state = services.state(target)
    if (state.issue == ServiceIssue.RATE_LIMITED && state.retryAtMs != null) {
        return serverRetryHint(state.retryAtMs)?.let { "语音服务限流中。$it。" } ?: "语音服务请求过于频繁，请稍后再试"
    }
    return null
}

internal fun shouldTearDownLiveVoiceOnStop(
    creatingSession: Boolean,
    phase: LiveVoiceCallPhase,
): Boolean = creatingSession || phase !in setOf(LiveVoiceCallPhase.IDLE, LiveVoiceCallPhase.ENDED, LiveVoiceCallPhase.ERROR)

private tailrec fun Context.findActivityOrNull(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext?.findActivityOrNull()
        else -> null
    }

@Composable
private fun ParityLiveVoiceRoute(
    api: Api,
    accountKey: String,
    serverLabel: String,
    profile: String,
    sessionId: String?,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val client =
        remember(api) {
            runCatching { LiveVoiceClient(api.origin, api.authenticatedHttpClient, services = { api.services }) }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("实时全双工语音通话", onBack)
        return
    }
    val handshake = remember(client) { LiveVoiceHandshake(client) }
    val prefsStore =
        remember(accountKey, profile) {
            LiveVoicePrefsStore(context.accountPreferences("live_voice_prefs", accountKey), profile)
        }
    val capturedAuthGen = remember(api, accountKey, profile) { api.nativeGateway.authenticationGeneration }
    val expectedOwner =
        remember(api, accountKey, profile, capturedAuthGen) {
            LiveVoiceOwnerScope(
                serverOrigin = api.origin.toString(),
                accountKey = accountKey,
                authGeneration = capturedAuthGen,
                profile = profile,
            )
        }

    fun currentOwnerScope(): LiveVoiceOwnerScope? {
        if (api.identity == null) return null
        val known = api.nativeGateway.knownDirectory
        if (known != null && profile !in known.profiles) return null
        return LiveVoiceOwnerScope(
            serverOrigin = api.origin.toString(),
            accountKey = accountKey,
            authGeneration = api.nativeGateway.authenticationGeneration,
            profile = profile,
        )
    }

    var chainedSessionId by remember(client, profile, sessionId) { mutableStateOf(sessionId) }
    val mediaSession =
        remember(api, api.services, context, profile) {
            LiveVoiceMediaSession(
                services = api.services,
                context = context.applicationContext,
                origin = api.origin,
                authenticatedClient = api.authenticatedHttpClient,
                nativeGateway = api.nativeGateway,
                onChainedUserTurn = { turnProfile, sid, transcript ->
                    executeChainedVoiceTurn(
                        gateway = api.nativeGateway,
                        profile = turnProfile,
                        sessionId = chainedSessionId ?: sid,
                        transcript = transcript,
                        onSessionResolved = { resolved -> chainedSessionId = resolved },
                    )
                },
            )
        }
    val mediaSnapshot by mediaSession.state.collectAsState()
    var capabilitySnapshot by remember(client, profile) { mutableStateOf<LiveVoiceCapabilitySnapshot?>(null) }
    var uiState by remember(client, profile) {
        val persisted = prefsStore.load()
        mutableStateOf(
            LiveVoiceCallUiState(
                serverLabel = serverLabel,
                profile = profile,
                selectedMode = persisted.mode ?: LiveVoiceChatMode.AUTO,
                selectedSttProvider = persisted.sttProvider ?: VoiceSttProvider.LOCAL.wireValue,
                selectedTtsProvider = persisted.ttsProvider ?: VoiceTtsProvider.EDGE.wireValue,
                selectedGeminiModel = persisted.geminiModel.orEmpty(),
                selectedGeminiVoice = persisted.geminiVoice.orEmpty(),
                selectedElevenLabsVoiceId = persisted.elevenLabsVoiceId.orEmpty(),
                loading = true,
            ),
        )
    }
    val activeReleaseRef = remember(client, profile) { LiveVoiceActiveReleaseRef() }
    val dialGeneration = remember(client, profile) { AtomicLong(0L) }
    val startJobRef = remember(client, profile) { AtomicReference<Job?>(null) }
    val cancelledDuringStart = remember(client, profile) { AtomicBoolean(false) }
    val refreshGeneration = remember(client, profile) { AtomicLong(0L) }
    var creatingSession by remember(client, profile) { mutableStateOf(false) }
    var pendingConfirmedPlan by remember(client, profile) { mutableStateOf<LiveVoiceStartPlan.Ready?>(null) }
    var micRequestedOnce by remember(client, profile) { mutableStateOf(false) }
    var micGranted by remember(context) {
        mutableStateOf(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }
    var micPermanentlyDenied by remember(context, profile) { mutableStateOf(false) }

    fun releaseHandleAsync(handle: LiveVoiceReleaseHandle?) {
        if (handle == null || !handle.applicable) return
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            cancellableRunCatching { handle.releaseOnce(currentOwner = ::currentOwnerScope) }
        }
    }

    fun releaseActiveHandleAsync(
        expected: LiveVoiceReleaseHandle? = null,
        generation: Long? = null,
    ) {
        val handle =
            when {
                expected != null -> activeReleaseRef.takeIfSame(expected)
                generation != null -> activeReleaseRef.takeForGeneration(generation)
                else -> activeReleaseRef.current()?.let { activeReleaseRef.takeForGeneration(it.generation) }
            }
        releaseHandleAsync(handle)
    }

    fun endOrCancelActiveCall(reason: String) {
        dialGeneration.incrementAndGet()
        cancelledDuringStart.set(true)
        startJobRef.getAndSet(null)?.cancel()
        creatingSession = false
        mediaSession.stop(reason)
        releaseActiveHandleAsync()
    }

    fun checkPreSendNetworkAllowed(targetEngine: LiveVoiceChatMode): String? =
        checkLiveVoicePreSendNetwork(
            services = api.services,
            profile = profile,
            targetEngine = targetEngine,
        )

    fun persistVoiceSelection(next: LiveVoiceCallUiState) {
        prefsStore.save(
            mode = next.selectedMode,
            sttProvider = next.selectedSttProvider,
            ttsProvider = next.selectedTtsProvider,
            geminiModel = next.selectedGeminiModel,
            elevenLabsVoiceId = next.selectedElevenLabsVoiceId,
            geminiVoice = next.selectedGeminiVoice,
        )
        val isLoopback = api.services.instancePath == ServicePath.LOOPBACK
        val route = api.services.network
        if (!expectedOwner.matches(currentOwnerScope()) || (!isLoopback && (route.blocked || route.disconnected))) {
            return
        }
        scope.launch {
            if (!expectedOwner.matches(currentOwnerScope())) return@launch
            cancellableRunCatching {
                client.updateVoiceConfig(
                    mode = next.selectedMode,
                    sttProvider = next.selectedSttProvider,
                    ttsProvider = next.selectedTtsProvider,
                    geminiModel = next.selectedGeminiModel.ifBlank { null },
                    elevenLabsVoiceId = next.selectedElevenLabsVoiceId.ifBlank { null },
                    profile = profile,
                )
            }
        }
    }

    fun launchConfirmedPlan(plan: LiveVoiceStartPlan.Ready) {
        if (creatingSession) return
        if (!expectedOwner.matches(currentOwnerScope())) {
            uiState = uiState.copy(error = "当前账号或连接已切换，请重新发起通话")
            return
        }
        val netProblem = checkPreSendNetworkAllowed(plan.targetEngine)
        if (netProblem != null) {
            uiState = uiState.copy(error = netProblem)
            return
        }
        val myDialGen = dialGeneration.incrementAndGet()
        cancelledDuringStart.set(false)
        creatingSession = true
        uiState = uiState.copy(error = null, pendingStartConfirmation = null)
        val job =
            scope.launch {
                var callReleaseHandle: LiveVoiceReleaseHandle? = null
                try {
                    when (plan.targetEngine) {
                        LiveVoiceChatMode.GPT_LIVE -> {
                            mediaSession.openAndStartGptLive(
                                owner = expectedOwner,
                                currentOwner = ::currentOwnerScope,
                                handshake = handshake,
                                plan = plan,
                                userConfirmedStart = true,
                                scope = scope,
                                isCancelledBeforeReturn = { cancelledDuringStart.get() || dialGeneration.get() != myDialGen },
                                onReleaseHandleReady = { handle ->
                                    callReleaseHandle = handle
                                    val installed = activeReleaseRef.install(myDialGen, handle) { dialGeneration.get() }
                                    if (!installed) {
                                        releaseHandleAsync(handle)
                                    }
                                },
                                onEnded = {
                                    val target = callReleaseHandle
                                    if (target != null) {
                                        releaseActiveHandleAsync(expected = target)
                                    } else {
                                        releaseActiveHandleAsync(generation = myDialGen)
                                    }
                                },
                            )
                        }
                        else -> {
                            val outcome =
                                handshake.openSession(
                                    owner = expectedOwner,
                                    currentOwner = ::currentOwnerScope,
                                    plan = plan,
                                    userConfirmedStart = true,
                                    geminiModel = uiState.selectedGeminiModel.ifBlank { null },
                                    geminiVoice = uiState.selectedGeminiVoice.ifBlank { null },
                                    isCancelledBeforeReturn = { cancelledDuringStart.get() || dialGeneration.get() != myDialGen },
                                )
                            callReleaseHandle = outcome.releaseHandle
                            val installed = activeReleaseRef.install(myDialGen, outcome.releaseHandle) { dialGeneration.get() }
                            if (!installed ||
                                outcome.releasedOnLateCancel != null ||
                                cancelledDuringStart.get() ||
                                dialGeneration.get() != myDialGen ||
                                !expectedOwner.matches(currentOwnerScope())
                            ) {
                                if (installed) {
                                    releaseActiveHandleAsync(expected = outcome.releaseHandle)
                                } else {
                                    releaseHandleAsync(outcome.releaseHandle)
                                }
                                return@launch
                            }
                            mediaSession.start(
                                grant = outcome.grant,
                                profile = profile,
                                chatSessionId = sessionId,
                                scope = scope,
                                onEnded = { releaseActiveHandleAsync(expected = outcome.releaseHandle) },
                            )
                        }
                    }
                } catch (cancelled: CancellationException) {
                    val target = callReleaseHandle
                    if (target != null) {
                        releaseActiveHandleAsync(expected = target)
                    } else {
                        releaseActiveHandleAsync(generation = myDialGen)
                    }
                    throw cancelled
                } catch (err: Exception) {
                    val target = callReleaseHandle
                    if (target != null) {
                        releaseActiveHandleAsync(expected = target)
                    } else {
                        releaseActiveHandleAsync(generation = myDialGen)
                    }
                    val msg = err.message?.let(::sanitizeLiveVoiceErrorMessage)?.takeIf { it.isNotBlank() } ?: "无法发起实时语音"
                    uiState = uiState.copy(error = msg)
                } finally {
                    if (dialGeneration.get() == myDialGen) {
                        creatingSession = false
                    }
                }
            }
        startJobRef.set(job)
    }

    val hasActivityResultRegistry = LocalActivityResultRegistryOwner.current != null
    val micPermissionLauncher =
        if (hasActivityResultRegistry) {
            rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                micRequestedOnce = true
                micGranted = granted
                if (granted) {
                    micPermanentlyDenied = false
                    uiState = uiState.copy(error = null)
                    val queued = pendingConfirmedPlan
                    pendingConfirmedPlan = null
                    if (queued != null) {
                        launchConfirmedPlan(queued)
                    }
                } else {
                    pendingConfirmedPlan = null
                    val activity = context.findActivityOrNull()
                    val showRationale = activity?.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) == true
                    micPermanentlyDenied =
                        classifyRuntimePermissionState(
                            granted = false,
                            shouldShowRationale = showRationale,
                            previouslyRequested = micRequestedOnce,
                        ) == RuntimePermissionState.PERMANENTLY_DENIED
                    uiState =
                        uiState.copy(
                            error =
                                if (micPermanentlyDenied) {
                                    "麦克风权限已被拒绝且不再弹窗，请前往系统设置开启后返回"
                                } else {
                                    "需要麦克风权限才能发起实时语音通话"
                                },
                        )
                }
            }
        } else {
            null
        }

    fun requestMicAndLaunch(plan: LiveVoiceStartPlan.Ready) {
        val grantedNow = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        micGranted = grantedNow
        if (grantedNow) {
            micPermanentlyDenied = false
            launchConfirmedPlan(plan)
            return
        }
        if (micPermanentlyDenied) {
            uiState = uiState.copy(error = "麦克风权限已被拒绝且不再弹窗，请前往系统设置开启后返回")
            return
        }
        val launcher = micPermissionLauncher
        if (launcher == null) {
            pendingConfirmedPlan = null
            micPermanentlyDenied = true
            uiState = uiState.copy(error = "无法拉起麦克风权限授权界面，请前往系统设置开启权限")
            return
        }
        pendingConfirmedPlan = plan
        safeLaunchActivityContract(
            onLaunch = { launcher.launch(Manifest.permission.RECORD_AUDIO) },
            onUnavailable = {
                pendingConfirmedPlan = null
                micPermanentlyDenied = true
                uiState = uiState.copy(error = "无法拉起麦克风权限授权界面，请前往系统设置开启权限")
            },
        )
    }

    fun refresh() {
        if (!expectedOwner.matches(currentOwnerScope())) return
        val isLoopback = api.services.instancePath == ServicePath.LOOPBACK
        val route = api.services.network
        if (!isLoopback && (route.blocked || route.disconnected)) {
            refreshGeneration.incrementAndGet()
            uiState =
                uiState.copy(
                    loading = false,
                    error = if (route.blocked) "系统已限制应用联网，无法读取语音服务状态" else "网络未连接，无法读取语音服务状态",
                )
            return
        }
        val seq = refreshGeneration.incrementAndGet()
        scope.launch {
            uiState = uiState.copy(loading = true, error = null)
            cancellableRunCatching {
                val snap = handshake.inspectCapabilities(expectedOwner, ::currentOwnerScope)
                val gemini = cancellableRunCatching { client.listGeminiLiveModels(profile) }.getOrDefault(emptyList())
                val eleven = cancellableRunCatching { client.listElevenLabsVoices(profile) }.getOrDefault(emptyList())
                val persisted = prefsStore.load()
                if (seq != refreshGeneration.get() || !expectedOwner.matches(currentOwnerScope())) return@launch
                capabilitySnapshot = snap
                uiState =
                    uiState.copy(
                        config =
                            uiState.config.copy(
                                voiceChatMode = snap.status.configuredMode,
                                bargeInSupported = snap.status.bargeInSupported,
                            ),
                        status = snap.status,
                        selectedMode = persisted.mode ?: snap.status.configuredMode,
                        selectedSttProvider = persisted.sttProvider ?: uiState.selectedSttProvider,
                        selectedTtsProvider = persisted.ttsProvider ?: uiState.selectedTtsProvider,
                        selectedGeminiModel = persisted.geminiModel ?: snap.status.activeModel.orEmpty(),
                        selectedGeminiVoice =
                            persisted.geminiVoice
                                ?: snap.status.activeVoice
                                    .takeIf { snap.status.resolvedEngine == LiveVoiceChatMode.GEMINI_LIVE }
                                    .orEmpty(),
                        selectedElevenLabsVoiceId =
                            persisted.elevenLabsVoiceId
                                ?: snap.status.activeVoice
                                    .takeIf { snap.status.resolvedEngine == LiveVoiceChatMode.ELEVENLABS_LIVE }
                                    .orEmpty(),
                        geminiModels = gemini,
                        elevenLabsVoices = eleven,
                        loading = false,
                    )
            }.onFailure { err ->
                if (seq != refreshGeneration.get() || !expectedOwner.matches(currentOwnerScope())) return@onFailure
                uiState = uiState.copy(loading = false, error = err.message ?: "无法读取语音服务状态")
            }
        }
    }
    LaunchedEffect(client, profile) { refresh() }
    DisposableEffect(lifecycleOwner, context) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    val grantedNow =
                        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    micGranted = grantedNow
                    if (grantedNow) {
                        micPermanentlyDenied = false
                        if (uiState.error?.contains("麦克风") == true) {
                            uiState = uiState.copy(error = null)
                        }
                    }
                } else if (event == Lifecycle.Event.ON_STOP &&
                    shouldTearDownLiveVoiceOnStop(creatingSession, mediaSession.state.value.phase)
                ) {
                    endOrCancelActiveCall("应用已切到后台，已结束实时语音")
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(mediaSession, client, profile) {
        onDispose {
            cancelledDuringStart.set(true)
            startJobRef.getAndSet(null)?.cancel()
            mediaSession.close()
            releaseActiveHandleAsync()
        }
    }

    val currentStartPlan =
        remember(capabilitySnapshot, uiState.selectedMode) {
            capabilitySnapshot?.let { snap ->
                handshake.resolveStartPlan(
                    requestedMode = uiState.selectedMode,
                    snapshot = snap,
                    webRtcSupported = true,
                )
            }
        }
    val resolvedDisclosure =
        when (val plan = currentStartPlan) {
            is LiveVoiceStartPlan.Ready -> plan.disclosure
            is LiveVoiceStartPlan.Blocked -> plan.targetEngine?.let { capabilitySnapshot?.disclosures?.get(it) }
            null -> null
        }
    val resolvedBlockedReason = (currentStartPlan as? LiveVoiceStartPlan.Blocked)?.reason

    val resolvedPhase =
        if (creatingSession && mediaSnapshot.phase in setOf(LiveVoiceCallPhase.IDLE, LiveVoiceCallPhase.ENDED)) {
            LiveVoiceCallPhase.CONNECTING
        } else {
            mediaSnapshot.phase
        }
    val liveUiState =
        uiState.copy(
            phase = resolvedPhase,
            captions = mediaSnapshot.captions,
            muted = mediaSnapshot.muted,
            speakerphone = mediaSnapshot.speakerphone,
            error = uiState.error ?: mediaSnapshot.lastError,
            activeDisclosure = resolvedDisclosure,
            blockedReason = resolvedBlockedReason,
            micPermissionPermanentlyDenied = !micGranted && micPermanentlyDenied,
        )
    LiveVoiceCallScreen(
        state = liveUiState,
        onStartCall = {
            when (val plan = currentStartPlan) {
                null -> {
                    uiState = uiState.copy(error = "正在获取实时语音服务状态，请稍候重试")
                }
                is LiveVoiceStartPlan.Blocked -> {
                    uiState = uiState.copy(error = plan.reason)
                }
                is LiveVoiceStartPlan.Ready -> {
                    if (plan.disclosure.requiresExplicitStartConfirmation) {
                        uiState = uiState.copy(pendingStartConfirmation = plan, error = null)
                    } else {
                        requestMicAndLaunch(plan)
                    }
                }
            }
        },
        onConfirmStartCall = {
            val plan = uiState.pendingStartConfirmation ?: return@LiveVoiceCallScreen
            uiState = uiState.copy(pendingStartConfirmation = null)
            requestMicAndLaunch(plan)
        },
        onDismissStartConfirmation = {
            uiState = uiState.copy(pendingStartConfirmation = null)
        },
        onOpenMicSettings = {
            val plan =
                SystemPermissionRouter.planIntents(
                    context.packageName,
                    SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS),
                )
            val result = AndroidSystemPermissionLauncher(context).launch(plan)
            if (result !is SystemPermissionLaunchResult.Launched) {
                uiState = uiState.copy(error = "无法直接打开应用设置，请手动前往 系统设置 → 应用 → Hermes → 权限 开启麦克风")
            }
        },
        onEndCall = {
            endOrCancelActiveCall("通话已结束")
            uiState = uiState.copy(error = null)
        },
        onTriggerBargeIn = { mediaSession.triggerBargeIn() },
        onResumeListening = { mediaSession.resumeListeningAfterBargeIn() },
        onToggleMute = { mediaSession.toggleMute() },
        onToggleSpeakerphone = { mediaSession.toggleSpeakerphone() },
        onSelectMode = { mode ->
            val next = uiState.copy(selectedMode = mode, pendingStartConfirmation = null, error = null)
            uiState = next
            persistVoiceSelection(next)
        },
        onSelectSttProvider = { p ->
            val next = uiState.copy(selectedSttProvider = p)
            uiState = next
            persistVoiceSelection(next)
        },
        onSelectTtsProvider = { p ->
            val next = uiState.copy(selectedTtsProvider = p)
            uiState = next
            persistVoiceSelection(next)
        },
        onSelectGeminiModel = { m ->
            val next = uiState.copy(selectedGeminiModel = m)
            uiState = next
            persistVoiceSelection(next)
        },
        onSelectGeminiVoice = { v ->
            val next = uiState.copy(selectedGeminiVoice = v)
            uiState = next
            persistVoiceSelection(next)
        },
        onSelectElevenLabsVoice = { v ->
            val next = uiState.copy(selectedElevenLabsVoiceId = v)
            uiState = next
            persistVoiceSelection(next)
        },
        onRefreshConfig = ::refresh,
        onOpenSystemTtsSettings = { openSystemTtsSettings(context) },
        onBack = {
            endOrCancelActiveCall("通话已结束")
            onBack()
        },
    )
}

internal data class GitReviewInitialWorkspace(
    val preferredPath: String? = null,
    val initialRepos: List<GitDiscoveredRepo> = emptyList(),
)

internal fun resolveAuthorizedProjectFolders(
    record: ProjectRecord?,
    ownerProfile: String,
    authenticationMatches: Boolean,
    grantMatches: Boolean,
): Pair<String?, List<Pair<String, String>>> {
    if (record == null || !authenticationMatches || !grantMatches) return null to emptyList()
    if (record.profile != ownerProfile || record.archived) return null to emptyList()
    val validFolders = record.folders.filter { projectDirectoryPath(it.path) }
    if (validFolders.isEmpty()) return null to emptyList()
    val primary = record.primary?.takeIf { projectDirectoryPath(it.path) }
    val ordered =
        if (primary != null) {
            listOf(primary) + validFolders.filterNot { it.path == primary.path }
        } else {
            validFolders
        }
    val entries =
        ordered.map { folder ->
            val label = folder.label.trim().ifEmpty { record.fields.name.trim() }
            folder.path to label
        }
    return primary?.path to entries
}

internal fun resolveGitReviewInitialWorkspace(
    projectDirectories: List<Pair<String, String>> = emptyList(),
    artifactPaths: List<Triple<String, String, Long>> = emptyList(),
    worktreePaths: List<String> = emptyList(),
    preferFirstProjectDirectory: Boolean = true,
    explicitPreferredPath: String? = null,
): GitReviewInitialWorkspace {
    fun cleanAbsoluteDir(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any(Char::isISOControl)) return null
        val normalized = normalizeGitRepoPath(trimmed)
        if (normalized.split('/').any { it == ".." }) return null
        val isUnixAbs = normalized.startsWith("/") && normalized.length > 1
        val isWindowsAbs =
            normalized.length >= 4 &&
                normalized[0].isLetter() &&
                normalized[1] == ':' &&
                normalized[2] == '/'
        return normalized.takeIf { isUnixAbs || isWindowsAbs }
    }

    val byNorm = LinkedHashMap<String, GitDiscoveredRepo>()
    var preferred: String? = explicitPreferredPath?.let(::cleanAbsoluteDir)

    fun record(
        rawPath: String,
        preferredLabel: String? = null,
        asPreferred: Boolean = false,
    ) {
        val normalized = cleanAbsoluteDir(rawPath) ?: return
        if (asPreferred && preferred == null) preferred = normalized
        if (normalized !in byNorm) {
            val label = preferredLabel?.trim()?.takeIf(String::isNotEmpty) ?: gitRepoDisplayLabel(normalized)
            byNorm[normalized] = GitDiscoveredRepo(root = normalized, label = label)
        }
    }

    worktreePaths.forEach { record(it, asPreferred = true) }
    projectDirectories.forEach { (dir, projectName) ->
        record(dir, preferredLabel = projectName, asPreferred = preferFirstProjectDirectory)
    }

    val artifactSessions = LinkedHashMap<String, MutableSet<String>>()
    val artifactLatestSec = LinkedHashMap<String, Double>()
    artifactPaths.forEach { (rawFilePath, sessionId, updatedAtMs) ->
        val cleanFile = rawFilePath.trim()
        if (cleanFile.isEmpty() || cleanFile.any(Char::isISOControl)) return@forEach
        val normFile = normalizeGitRepoPath(cleanFile)
        val parentDir = normFile.substringBeforeLast('/', missingDelimiterValue = "")
        val normalizedDir = cleanAbsoluteDir(parentDir) ?: return@forEach
        artifactSessions.getOrPut(normalizedDir) { LinkedHashSet() }.add(sessionId)
        val sec = (updatedAtMs / 1000.0).coerceAtLeast(0.0)
        if (sec > (artifactLatestSec[normalizedDir] ?: 0.0)) artifactLatestSec[normalizedDir] = sec
    }
    artifactSessions.entries
        .sortedByDescending { artifactLatestSec[it.key] ?: 0.0 }
        .forEach { (dir, sessionIds) ->
            val sec = artifactLatestSec[dir] ?: 0.0
            val existing = byNorm[dir]
            byNorm[dir] =
                if (existing == null) {
                    GitDiscoveredRepo(
                        root = dir,
                        label = gitRepoDisplayLabel(dir),
                        sessions = sessionIds.size,
                        lastActiveSeconds = sec,
                    )
                } else {
                    existing.copy(
                        sessions = maxOf(existing.sessions, sessionIds.size),
                        lastActiveSeconds = maxOf(existing.lastActiveSeconds, sec),
                    )
                }
        }

    return GitReviewInitialWorkspace(
        preferredPath = preferred,
        initialRepos = byNorm.values.take(16),
    )
}

@Composable
private fun ParityGitReviewRoute(
    api: Api,
    serverLabel: String,
    profile: String,
    profileLabel: String,
    session: SessionState,
    sprint: SprintWorkspaceController,
    artifactTracker: ArtifactDiscoveryTracker?,
    taskAccess: TaskAccess,
    uiAuth: Int,
    onUnauthorized: (Int) -> Unit,
    onOpenUrl: (String) -> Unit,
    onBack: () -> Unit,
    baselineProvider: (repoPath: String) -> GitTurnBaselineInput? = { null },
) {
    val owner = remember { taskAccess.owner(profile) }
    val retained = owner != null && owner.profile == profile && taskAccess.retains(owner)
    val worktreeCount = sprint.worktrees[session.key]?.size ?: 0
    if (owner == null) {
        ProfileSettingsLayout("Git 审查与工作树", onBack) {
            SettingsNoticeCard(text = GIT_REVOKED_MESSAGE, tone = HermesBadgeTone.Warning)
        }
        return
    }
    val scope = rememberCoroutineScope()
    val currentOnUnauthorized = androidx.compose.runtime.rememberUpdatedState(onUnauthorized)
    val currentOnOpenUrl = androidx.compose.runtime.rememberUpdatedState(onOpenUrl)
    val currentBaselineProvider = androidx.compose.runtime.rememberUpdatedState(baselineProvider)
    val routeRetainedFlag =
        remember(owner) {
            java.util.concurrent.atomic
                .AtomicBoolean(retained)
        }
    androidx.compose.runtime.SideEffect { routeRetainedFlag.set(retained) }
    val access =
        remember(api, owner, taskAccess, serverLabel, profileLabel) {
            TaskAccessGitReviewAccess(
                api = api,
                owner = owner,
                taskAccess = taskAccess,
                serverLabel = serverLabel,
                profileLabel = profileLabel,
                notifyUnauthorized = { auth -> currentOnUnauthorized.value(auth) },
            )
        }
    val initialWorkspace =
        remember(api, owner) {
            if (!retained) {
                GitReviewInitialWorkspace()
            } else {
                val locatedSession = taskAccess.locate(session)?.takeIf { it.owner == owner }
                val opening = session.projectStart?.takeIf { locatedSession != null }
                val (primaryProjectPath, projectDirs) =
                    resolveAuthorizedProjectFolders(
                        record = opening?.project,
                        ownerProfile = owner.profile,
                        authenticationMatches = opening?.authentication == owner.authentication,
                        grantMatches = opening?.grant == owner.grant,
                    )
                val artifactPaths =
                    artifactTracker
                        ?.allTrackedArtifacts(
                            allowed = { source ->
                                source.profile == owner.profile &&
                                    source.ownedBy(owner) &&
                                    taskAccess.retains(owner, source.sessionId)
                            },
                        ).orEmpty()
                        .mapNotNull { tracked ->
                            val path = tracked.path?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                            Triple(path, tracked.sessionId, tracked.updatedAtMs)
                        }
                resolveGitReviewInitialWorkspace(
                    projectDirectories = projectDirs,
                    artifactPaths = artifactPaths,
                    preferFirstProjectDirectory = false,
                    explicitPreferredPath = primaryProjectPath,
                )
            }
        }
    val controller =
        remember(api, owner, access, scope) {
            var ref: GitReviewController? = null
            val writeGuard =
                NativeWriteGuard {
                    if (!routeRetainedFlag.get() || !access.isAuthorized()) throw ApiException(GIT_REVOKED_MESSAGE, 401)
                    if (ref?.verifyInFlightWriteAllowed() != true) {
                        throw ApiException("目标工作区或状态已变化，已取消操作。", 409)
                    }
                }
            val readGuard =
                NativeWriteGuard {
                    if (!routeRetainedFlag.get() || !access.isAuthorized()) throw ApiException(GIT_REVOKED_MESSAGE, 401)
                }
            val client =
                runCatching {
                    GitClient(
                        origin = api.origin,
                        client = api.authenticatedHttpClient,
                        writeGuard = writeGuard,
                        readGuard = readGuard,
                        services = api.services,
                    )
                }.getOrNull() ?: return@remember null
            GitReviewController(
                gateway = GitClientReviewGateway(client),
                access = access,
                scope = scope,
                baselineProvider = { repoPath -> currentBaselineProvider.value(repoPath) },
                initialRepos = initialWorkspace.initialRepos,
                onOpenPrUrl = { url -> currentOnOpenUrl.value(url) },
            ).also { ref = it }
        }
    if (controller == null) {
        ParityOriginNoticeScreen("Git 审查与工作树", onBack)
        return
    }
    LaunchedEffect(controller) { controller.initialLoad(initialWorkspace.preferredPath) }
    LaunchedEffect(
        controller,
        retained,
        worktreeCount,
        uiAuth,
        profile,
        taskAccess.active,
        api.nativeGateway.authenticationGeneration,
    ) {
        if (!retained) controller.dispose()
        controller.recheckAuthorization()
    }
    DisposableEffect(controller) {
        onDispose { controller.dispose() }
    }
    val visibleState =
        if (retained) {
            controller.state
        } else {
            GitReviewUiState(
                serverLabel = serverLabel,
                profileLabel = profileLabel,
                ownerKey = access.ownerKey,
                authorizationRevoked = true,
                receipt = TaskReceipt.Refused(GIT_REVOKED_MESSAGE),
                error = GIT_REVOKED_MESSAGE,
            )
        }
    GitReviewScreen(
        state = visibleState,
        onSelectScope = controller::selectScope,
        onRefresh = { controller.refresh(manual = true) },
        onToggleFileExpanded = controller::toggleFileExpanded,
        onSwitchFileDiffStage = controller::switchFileDiffStage,
        onRetryFileDiff = controller::retryFileDiff,
        onStageFile = controller::stageFile,
        onUnstageFile = controller::unstageFile,
        onRequestRevertFile = controller::requestRevertFile,
        onRequestRevertAll = controller::requestRevertAll,
        onOpenCommitDialog = { controller.beginCommitDialog() },
        onDismissCommitDialog = controller::dismissCommitDialog,
        onDraftCommitMessageChange = controller::updateDraftCommitMessage,
        onGenerateCommitMessage = controller::generateCommitMessage,
        onSubmitCommit = controller::submitCommit,
        onPush = controller::requestPush,
        onCreatePr = controller::requestCreatePr,
        onOpenPrUrl = controller::openPrUrl,
        onRequestSwitchBranch = controller::requestSwitchBranch,
        onOpenBranches = { controller.ensureBranchesLoaded() },
        onSelectWorktree = controller::selectWorktree,
        onOpenAddWorktree = { controller.ensureBaseBranchesLoaded() },
        onAddWorktree = { name, branch, base, existingBranch, _ ->
            controller.requestAddWorktree(name, branch, base, existingBranch)
        },
        onRequestRemoveWorktree = controller::requestRemoveWorktree,
        onSelectRepo = controller::selectRepo,
        onConfirmPendingAction = controller::confirmPendingAction,
        onUpdatePendingRemoveForce = controller::updatePendingRemoveWorktreeForce,
        onDismissPendingAction = controller::dismissPendingAction,
        onDismissLowDisk = controller::dismissPendingAction,
        onDismissReceipt = controller::dismissReceipt,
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
        remember(api, api.services, accountKey, serverLabel) {
            runCatching {
                api.terminalClient(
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
        onTerminateRemoteTerminal = { client.terminateRemoteTerminal(it) },
        onReconnectTab = { client.connectTab(it) },
        onSendInput = { tabId, payload, record -> client.sendInput(tabId, payload, record) },
        onConfirmConsole = { tabId ->
            val tab = client.tabs.value.firstOrNull { it.tabId == tabId }
            val cmd = tab?.pendingConfirmCommand
            if (cmd != null) {
                client.confirmConsoleCommand(
                    tabId = tabId,
                    command = cmd,
                    expectedConfirmId = tab.pendingConfirmId,
                    expectedCommand = cmd,
                )
            }
        },
        onConfirmConsoleVerified = { tabId, expectedConfirmId, expectedCommand ->
            if (expectedCommand != null) {
                client.confirmConsoleCommand(
                    tabId = tabId,
                    command = expectedCommand,
                    expectedConfirmId = expectedConfirmId,
                    expectedCommand = expectedCommand,
                )
            }
        },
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
    activeSessionId: String?,
    initialTab: VaultConfigTab,
    onCopySecret: (String) -> Unit,
    onOpenSession: (() -> Unit)?,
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
        ParityOriginNoticeScreen("高级环境配置", onBack)
        return
    }
    var uiState by remember(client, initialTab, activeSessionId) {
        mutableStateOf(
            VaultAndConfigUiState(
                serverLabel = serverLabel,
                profile = profile,
                activeSessionId = activeSessionId,
                activeTab = initialTab,
                loading = true,
            ),
        )
    }

    suspend fun <T> safeCall(block: suspend () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }

    fun refresh() {
        scope.launch {
            uiState =
                uiState.copy(
                    loading = true,
                    error = null,
                    checkpointsError = null,
                    opsCheckpointsError = null,
                    webhooksError = null,
                    webhookRuntimeError = null,
                )
            val vaultRes = safeCall { client.listVault() }
            val envRes = safeCall { client.listEnvVars() }
            val yamlRes = safeCall { client.getRawYamlConfig() }
            val cpRes =
                if (!activeSessionId.isNullOrBlank()) {
                    safeCall { client.listRollbackCheckpoints(activeSessionId) }
                } else {
                    null
                }
            val opsRes = safeCall { client.listOpsCheckpoints() }
            val whRes = safeCall { client.listWebhooks() }
            val whRuntimeRes = safeCall { client.getWebhookPlatformStatus() }
            val sectionErrors =
                listOfNotNull(
                    vaultRes.exceptionOrNull()?.message?.let { "保险箱：$it" },
                    envRes.exceptionOrNull()?.message?.let { "环境变量：$it" },
                    yamlRes.exceptionOrNull()?.message?.let { "YAML：$it" },
                )
            uiState =
                uiState.copy(
                    vault = vaultRes.getOrDefault(uiState.vault),
                    envVars = envRes.getOrDefault(uiState.envVars),
                    rawYaml = yamlRes.getOrDefault(uiState.rawYaml),
                    checkpoints = cpRes?.getOrNull()?.checkpoints.orEmpty(),
                    checkpointsEnabled = cpRes?.getOrNull()?.enabled ?: true,
                    checkpointsLoaded = cpRes?.isSuccess == true,
                    checkpointsError = cpRes?.exceptionOrNull()?.message ?: cpRes?.takeIf { it.isFailure }?.let { "读取检查点失败" },
                    opsCheckpoints = opsRes.getOrNull()?.checkpoints.orEmpty(),
                    opsCheckpointsTotalBytes = opsRes.getOrNull()?.totalBytes ?: 0L,
                    opsCheckpointsError = opsRes.exceptionOrNull()?.message ?: opsRes.takeIf { it.isFailure }?.let { "读取检查点存储失败" },
                    webhooks = whRes.getOrNull() ?: uiState.webhooks,
                    webhooksLoaded = whRes.isSuccess,
                    webhooksError = whRes.exceptionOrNull()?.message ?: whRes.takeIf { it.isFailure }?.let { "读取 Webhook 配置失败" },
                    webhookRuntime = whRuntimeRes.getOrNull(),
                    webhookRuntimeError =
                        whRuntimeRes.exceptionOrNull()?.message
                            ?: whRuntimeRes.takeIf { it.isFailure }?.let { "读取 Webhook 运行状态失败" },
                    loading = false,
                    error = sectionErrors.takeIf { it.isNotEmpty() }?.joinToString("；"),
                )
        }
    }

    fun runVaultMutation(
        successNotice: String? = null,
        block: suspend () -> String?,
    ) {
        scope.launch {
            uiState = uiState.copy(saving = true, error = null)
            safeCall(block)
                .onSuccess { dynamicNotice ->
                    uiState = uiState.copy(saving = false, notice = dynamicNotice ?: successNotice)
                    refresh()
                }.onFailure { err ->
                    uiState = uiState.copy(saving = false, error = err.message ?: "操作失败")
                }
        }
    }
    LaunchedEffect(client, activeSessionId) { refresh() }
    VaultAndConfigScreen(
        state = uiState,
        onSelectTab = { uiState = uiState.copy(activeTab = it) },
        onRefresh = ::refresh,
        onUnlockVault = { pass ->
            runVaultMutation {
                client.unlockVault(pass)
                null
            }
        },
        onLockVault = {
            runVaultMutation {
                client.lockVault()
                null
            }
        },
        onSelectVaultSource = { src ->
            runVaultMutation {
                client.setVaultSource(src)
                null
            }
        },
        onAddVaultEntry = { input ->
            runVaultMutation {
                client.addVaultEntry(input)
                null
            }
        },
        onUpdateVaultEntry = { input ->
            runVaultMutation {
                client.updateVaultEntry(input)
                null
            }
        },
        onRemoveVaultEntry = { id ->
            runVaultMutation {
                client.removeVaultEntry(id)
                null
            }
        },
        onRevealEnvVarConfirmed = { key ->
            scope.launch {
                uiState = uiState.copy(saving = true, error = null)
                safeCall { client.revealEnvVar(key, confirmedByUser = true) }
                    .onSuccess { revealed ->
                        uiState =
                            uiState.copy(
                                saving = false,
                                revealedEnvValues = uiState.revealedEnvValues + (key to revealed.value),
                            )
                    }.onFailure { err ->
                        uiState = uiState.copy(saving = false, error = err.message ?: "操作失败")
                    }
            }
        },
        onHideEnvVar = { key -> uiState = uiState.copy(revealedEnvValues = uiState.revealedEnvValues - key) },
        onSaveEnvVar = { key, value ->
            runVaultMutation {
                client.setEnvVar(key, value)
                null
            }
        },
        onDeleteEnvVar = { key ->
            runVaultMutation {
                client.deleteEnvVar(key)
                null
            }
        },
        onSaveRawYaml = { yaml, hash ->
            runVaultMutation(successNotice = "YAML 配置已保存") {
                client.saveRawYamlConfig(yaml, hash)
                null
            }
        },
        onInspectCheckpointDiff = { hash ->
            val sid = activeSessionId ?: return@VaultAndConfigScreen
            scope.launch {
                uiState = uiState.copy(saving = true, error = null)
                safeCall { client.diffRollbackCheckpoint(hash = hash, sessionId = sid) }
                    .onSuccess { diff ->
                        uiState = uiState.copy(saving = false, activeDiff = diff)
                    }.onFailure { err ->
                        uiState = uiState.copy(saving = false, error = err.message ?: "读取检查点差异失败")
                    }
            }
        },
        onCloseCheckpointDiff = { uiState = uiState.copy(activeDiff = null) },
        onRestoreCheckpointConfirmed = { hash, filePath, revertAll ->
            val sid = activeSessionId ?: return@VaultAndConfigScreen
            scope.launch {
                uiState = uiState.copy(saving = true, error = null, notice = null)
                safeCall {
                    client.restoreRollbackCheckpoint(
                        hash = hash,
                        sessionId = sid,
                        filePath = filePath,
                        revertAll = revertAll,
                        confirmedByUser = true,
                    )
                }.onSuccess { result ->
                    if (!result.ok) {
                        uiState =
                            uiState.copy(
                                saving = false,
                                error = result.error ?: result.message.ifBlank { "回滚未成功，请检查当前会话状态" },
                            )
                    } else {
                        val outcome = formatRollbackRestoreOutcome(result)
                        uiState =
                            uiState.copy(
                                saving = false,
                                notice = outcome.summary,
                                historyRewoundCount = result.historyRemoved,
                            )
                        refresh()
                    }
                }.onFailure { err ->
                    uiState = uiState.copy(saving = false, error = err.message ?: "回滚失败")
                }
            }
        },
        onPruneCheckpoints = {
            scope.launch {
                uiState = uiState.copy(saving = true, error = null, notice = null)
                safeCall { client.pruneOpsCheckpoints() }
                    .onSuccess { res ->
                        if (!res.started) {
                            uiState = uiState.copy(saving = false, error = "服务端未确认启动清理任务")
                        } else {
                            val pidText = res.pid?.let { "（PID $it）" }.orEmpty()
                            uiState =
                                uiState.copy(
                                    saving = false,
                                    notice =
                                        "已启动后台清理任务$pidText，清理结果尚未确认，" +
                                            "请稍后刷新查看占用变化（若存在孤儿项目且无交互确认，服务端 CLI 可能会自动中止）",
                                )
                            refresh()
                        }
                    }.onFailure { err ->
                        uiState = uiState.copy(saving = false, error = err.message ?: "启动清理任务失败")
                    }
            }
        },
        onToggleWebhooksGlobal = { enabled ->
            runVaultMutation {
                val res = client.setWebhooksEnabled(enabled)
                if (!res.ok) throw ApiException("服务端未确认入站 Webhook 开关变更", 502)
                formatMessagingLiveOutcome(
                    label = "入站 Webhook",
                    hotServed = res.hotServed,
                    liveState = res.liveState,
                    liveDetail = res.liveDetail,
                )
            }
        },
        onCreateWebhookRoute = { route ->
            if (!uiState.webhooksLoaded) {
                uiState = uiState.copy(error = "尚未完成路由列表加载，无法校验重名，未执行创建")
                return@VaultAndConfigScreen
            }
            val knownNames = uiState.webhooks.routes.mapTo(HashSet()) { it.name }
            scope.launch {
                uiState = uiState.copy(saving = true, error = null, notice = null)
                safeCall { client.createWebhookRoute(route, existingRouteNames = knownNames) }
                    .onSuccess { res ->
                        uiState =
                            uiState.copy(
                                saving = false,
                                notice = "已创建路由 /webhooks/${res.route.name}",
                                oneTimeWebhookSecret = res.oneTimeSecret?.let { res.route.name to it },
                            )
                        refresh()
                    }.onFailure { err ->
                        uiState = uiState.copy(saving = false, error = err.message ?: "创建 Webhook 路由失败")
                    }
            }
        },
        onUpsertWebhookRoute = { route ->
            scope.launch {
                uiState = uiState.copy(saving = true, error = null, notice = null)
                safeCall { client.upsertWebhookRoute(route) }
                    .onSuccess { res ->
                        uiState =
                            uiState.copy(
                                saving = false,
                                notice = "已保存路由 /webhooks/${res.route.name}",
                                oneTimeWebhookSecret = res.oneTimeSecret?.let { res.route.name to it },
                            )
                        refresh()
                    }.onFailure { err ->
                        uiState = uiState.copy(saving = false, error = err.message ?: "保存 Webhook 路由失败")
                    }
            }
        },
        onDismissOneTimeSecret = { uiState = uiState.copy(oneTimeWebhookSecret = null) },
        onCopySecret = onCopySecret,
        onToggleWebhookRoute = { name, enabled ->
            runVaultMutation {
                val updated = client.setWebhookRouteEnabled(name, enabled)
                if (updated) "路由 $name 已启用（热重载生效）" else "路由 $name 已停用（后续请求返回 403）"
            }
        },
        onDeleteWebhookRoute = { name ->
            runVaultMutation(successNotice = "已删除路由 /webhooks/$name") {
                client.deleteWebhookRoute(name)
                null
            }
        },
        onOpenBoundSession = onOpenSession,
        onBack = onBack,
    )
}

@Composable
private fun ParityMobileGrantsRoute(
    api: Api,
    dashboardAccount: DashboardAccount?,
    activeProfile: String,
    activeProfileLabel: String,
    sessionId: String?,
    activeTaskId: String? = null,
    mobileGrantStore: MobileGrantStore,
    mobileCoordinator: MobileExecutionCoordinator,
    onBack: () -> Unit,
) {
    // Anti-self-escalation guard covers unpaired & paired #27 route states alike.
    SelfAppControlGuard.ProtectScreen()

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val resume = rememberProfileResumeRevision()
    val phoneLock = remember(context) { AndroidPhoneLock(context) }
    val calSource = remember(context) { LocalCalendarSource(context) }
    val registrationRevision by MobileRegistration.revision.collectAsState()
    var enrollmentRefreshTick by remember { mutableIntStateOf(0) }
    var showPairingPanel by remember(activeProfile) { mutableStateOf(false) }
    val subject =
        remember(api.origin, dashboardAccount, activeProfile, enrollmentRefreshTick, registrationRevision) {
            resolveEnrolledMobileGrantSubject(context, api, dashboardAccount, activeProfile)
        }
    val localCalendarSubject =
        remember(api.origin, api.phone, dashboardAccount, activeProfile, subject) {
            if (subject == null && api.phone != null && dashboardAccount != null) {
                localCalendarFallbackSubject(
                    owner = dashboardAccount.storage.identity,
                    profile = activeProfile,
                    serverOrigin =
                        api.origin
                            .toString()
                            .trimEnd('/'),
                )
            } else {
                null
            }
        }
    var availableCalendars by remember(activeProfile) { mutableStateOf<List<DeviceCalendar>>(emptyList()) }
    var availableFolderRoots by remember(dashboardAccount, activeProfile) { mutableStateOf<List<String>>(emptyList()) }
    var calendarMigrationError by remember(subject, activeProfile) { mutableStateOf<String?>(null) }
    var policySyncJob by remember(subject, localCalendarSubject) { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    suspend fun refreshLocalTargets() {
        availableCalendars =
            withContext(Dispatchers.IO) {
                if (calSource.permitted()) cancellableRunCatching { calSource.calendars() }.getOrDefault(emptyList()) else emptyList()
            }
        availableFolderRoots =
            withContext(Dispatchers.IO) {
                val owner = dashboardAccount?.storage?.identity
                if (owner != null) {
                    val multi =
                        cancellableRunCatching {
                            MultiFolderStorageManager(AndroidStorageGrantBackend(context))
                                .reconcile(owner, activeProfile)
                                .activeFolders
                                .map { it.treeUri }
                        }.getOrDefault(emptyList())
                    val single =
                        cancellableRunCatching {
                            val folders = PhoneFolders(context)
                            folders
                                .folder(owner, activeProfile)
                                ?.takeIf { folders.current(it) }
                                ?.uri
                                ?.toString()
                        }.getOrNull()
                    (multi + listOfNotNull(single)).distinct()
                } else {
                    emptyList()
                }
            }
    }

    LaunchedEffect(subject, dashboardAccount, activeProfile, enrollmentRefreshTick, showPairingPanel, resume) {
        if (subject != null && api.phone != null) {
            val migration =
                withContext(Dispatchers.IO) {
                    cancellableRunCatching {
                        consolidateLocalCalendarGrantsIntoEnrolled(mobileGrantStore, mobileCoordinator, subject)
                    }
                }
            val migrationErr = migration.exceptionOrNull()
            if (migrationErr != null) {
                calendarMigrationError = "旧的本机日历授权未能自动合并，请检查授权记录后再试。"
            } else {
                calendarMigrationError = null
                if ((migration.getOrNull() ?: 0) > 0) {
                    cancellableRunCatching { api.nativeGateway.updatePhoneAccess(activeProfile) }
                }
            }
        } else {
            calendarMigrationError = null
        }
        refreshLocalTargets()
    }

    ProfileSettingsLayout("手机能力授权与执行账本", onBack) {
        if (subject != null) {
            calendarMigrationError?.let { msg ->
                SettingsNoticeCard(
                    text = msg,
                    tone = HermesBadgeTone.Warning,
                )
            }
            MobileGrantPolicyOverview(
                subject = subject,
                store = mobileGrantStore,
                coordinator = mobileCoordinator,
                availableCalendars = availableCalendars,
                availableFolderRoots = availableFolderRoots,
                activeTaskId = activeTaskId,
                activeSessionId = sessionId,
                botDisplayName = activeProfileLabel,
                localCalendarHandlerEnabled = api.phone != null,
                onPolicyChanged = {
                    val account = dashboardAccount ?: return@MobileGrantPolicyOverview
                    policySyncJob?.cancel()
                    policySyncJob =
                        scope.launch {
                            refreshLocalTargets()
                            cancellableRunCatching {
                                api.nativeGateway.updatePhoneAccess(activeProfile)
                            }
                            cancellableRunCatching {
                                MobileSharingSession(
                                    context = context,
                                    account = account,
                                    profile = activeProfile,
                                    calendar = null,
                                    source = calSource,
                                    phone = phoneLock,
                                    grantStore = mobileGrantStore,
                                    grantCoordinator = mobileCoordinator,
                                ).syncPolicyAndBackground(subject)
                            }
                        }
                },
            )
            HermesButton(
                text = if (showPairingPanel) "收起本机配对与共享配置" else "管理本机配对与手机共享",
                style = HermesButtonStyle.Text,
                onClick = { showPairingPanel = !showPairingPanel },
            )
            if (showPairingPanel) {
                MobileSharingPanel(profile = activeProfile)
            }
        } else {
            InlinePhoneControlSwitchRow(
                profile = activeProfile,
                profileLabel = activeProfileLabel,
                store = mobileGrantStore,
                coordinator = mobileCoordinator,
            )
            if (localCalendarSubject != null) {
                LocalCalendarOnlyGrantsSection(
                    subject = localCalendarSubject,
                    store = mobileGrantStore,
                    coordinator = mobileCoordinator,
                    availableCalendars = availableCalendars,
                    activeTaskId = activeTaskId,
                    activeSessionId = sessionId,
                    onPolicyChanged = {
                        policySyncJob?.cancel()
                        policySyncJob =
                            scope.launch {
                                refreshLocalTargets()
                                cancellableRunCatching {
                                    api.nativeGateway.updatePhoneAccess(activeProfile)
                                }
                            }
                    },
                )
            }
            SettingsNoticeCard(
                text = "当前 Bot（$activeProfileLabel）尚未完成手机配对。完成本机配对后，还可管理日历、提醒、通讯录、健康、定位等自主授权策略。",
                tone = HermesBadgeTone.Warning,
            )
            HermesButton(
                text = if (showPairingPanel) "刷新配对状态" else "立即配对本机手机",
                style = HermesButtonStyle.Primary,
                onClick = {
                    if (showPairingPanel) {
                        enrollmentRefreshTick++
                    } else {
                        showPairingPanel = true
                    }
                },
            )
            if (showPairingPanel) {
                MobileSharingPanel(profile = activeProfile)
                HermesButton(
                    text = "已完成配对，进入自主授权管理",
                    style = HermesButtonStyle.Tonal,
                    onClick = { enrollmentRefreshTick++ },
                )
            }
        }
    }
}

@Composable
private fun ParityThemeGalleryRoute(
    transfer: RouteFocus.ThemeTransfer?,
    themeLibrary: ThemeLibrary,
    themePreferences: HermesThemePreferences,
    onCopyText: (String) -> Unit,
    onOpenStorageUsage: (() -> Unit)? = null,
    onBack: () -> Unit,
) {
    ProfileSettingsAppearance(
        onBack = onBack,
        preferences = themePreferences,
        themeLibrary = themeLibrary,
        transfer = transfer,
        onCopyText = onCopyText,
        onOpenStorageUsage = onOpenStorageUsage,
    )
}

@Composable
private fun ParitySystemDiagnosticsRoute(
    firstSection: DiagnosticSection,
    api: Api,
    serverLabel: String,
    profile: String,
    onCopyText: (String) -> Unit,
    onOpenLogsViewer: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client =
        remember(api) {
            runCatching { SystemOpsClient(api.origin, api.authenticatedHttpClient, services = api.services) }.getOrNull()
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
    var pendingDownloadArchive by remember { mutableStateOf<String?>(null) }
    var refreshJob by remember(client, profile) { mutableStateOf<Job?>(null) }
    var refreshSeq by remember(client, profile) { mutableIntStateOf(0) }

    fun refresh(preserveError: Boolean = false) {
        refreshJob?.cancel()
        val seq = ++refreshSeq
        refreshJob =
            scope.launch {
                uiState = uiState.copy(loading = true, error = if (preserveError) uiState.error else null)
                cancellableRunCatching {
                    val failures = mutableListOf<String>()
                    val status =
                        cancellableRunCatching { client.getStatus(profile) }
                            .onFailure { failures += "状态" }
                            .getOrNull()
                    val health =
                        cancellableRunCatching { client.getHealth() }
                            .onFailure { failures += "健康检查" }
                            .getOrNull()
                    val stats =
                        cancellableRunCatching { client.getSystemStats() }
                            .onFailure { failures += "主机资源" }
                            .getOrNull()
                    val identity =
                        cancellableRunCatching { client.getHostIdentity() }
                            .onFailure { failures += "主机标识" }
                            .getOrNull()
                    if (seq != refreshSeq) return@launch
                    val nextError =
                        when {
                            preserveError && !uiState.error.isNullOrBlank() -> uiState.error
                            failures.isEmpty() -> null
                            else -> "未能获取${failures.joinToString("、")}，当前显示可能不完整"
                        }
                    uiState =
                        uiState.copy(
                            status = status,
                            health = health,
                            stats = stats,
                            identity = identity,
                            loading = false,
                            error = nextError,
                        )
                }.onFailure { err ->
                    if (seq != refreshSeq) return@launch
                    uiState = uiState.copy(loading = false, error = err.message ?: "无法读取系统状态")
                }
            }
    }

    val backupSaveLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            val archive = pendingDownloadArchive
            pendingDownloadArchive = null
            if (uri == null || archive.isNullOrBlank()) return@rememberLauncherForActivityResult
            scope.launch {
                uiState = uiState.copy(loading = true, error = null, notice = null)
                cancellableRunCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            client.downloadBackup(archive = archive, destination = out, profile = profile)
                        } ?: throw IllegalStateException("无法打开保存路径")
                    }
                }.onSuccess { bytes ->
                    uiState = uiState.copy(loading = false, notice = "备份已保存（${formatByteSize(bytes)}）")
                }.onFailure { err ->
                    uiState = uiState.copy(loading = false, error = err.message ?: "下载备份失败")
                }
            }
        }

    val backupImportLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                uiState =
                    uiState.copy(
                        loading = true,
                        lastImportReceipt = null,
                        importStatus = null,
                        error = null,
                        notice = null,
                    )
                var launchedReceipt: SpawnedActionReceipt? = null
                cancellableRunCatching {
                    val (fileName, zipBytes) =
                        withContext(Dispatchers.IO) {
                            readDocumentBytesBounded(context, uri, MAX_BACKUP_IMPORT_BYTES)
                        }
                    val receipt =
                        client.importBackupUpload(
                            filename = fileName,
                            zipBytes = zipBytes,
                            profile = profile,
                            force = true,
                            keepHost = false,
                        )
                    launchedReceipt = receipt
                    uiState = uiState.copy(lastImportReceipt = receipt)
                    pollOpsActionUntilComplete(
                        pollOnce = { client.pollActionStatus(name = receipt.name, actionId = receipt.actionId, profile = profile) },
                        onUpdate = { polled ->
                            if (polled.matchesReceipt(receipt)) {
                                uiState = uiState.copy(importStatus = polled)
                            }
                        },
                    )
                }.onSuccess { finalStatus ->
                    val receipt = launchedReceipt ?: uiState.lastImportReceipt
                    val matched = receipt != null && finalStatus.matchesReceipt(receipt)
                    val ok = matched && finalStatus.isTerminalSuccess
                    uiState =
                        uiState.copy(
                            loading = false,
                            importStatus = if (matched) finalStatus else null,
                            notice =
                                when {
                                    ok -> "备份已导入恢复"
                                    matched && finalStatus.running -> "备份导入仍在后台执行，请查询原任务进度"
                                    else -> null
                                },
                            error =
                                when {
                                    !matched -> "查询结果与当前任务回执不匹配，请重新核对"
                                    ok || finalStatus.running -> null
                                    finalStatus.exitCode != null && finalStatus.exitCode != 0 ->
                                        "备份导入未成功（退出码 ${finalStatus.exitCode}）"
                                    else -> "备份导入未完成或被中断，请刷新核对"
                                },
                        )
                    refresh(preserveError = !ok)
                }.onFailure { err ->
                    uiState = uiState.copy(loading = false, error = err.message ?: "导入备份失败")
                }
            }
        }

    LaunchedEffect(client, profile) { refresh() }
    SystemDiagnosticsScreen(
        firstSection = firstSection,
        state = uiState,
        onRefresh = ::refresh,
        onStartGateway = {
            scope.launch {
                uiState = uiState.copy(error = null, notice = null)
                cancellableRunCatching { client.startGateway(profile) }
                    .onSuccess {
                        uiState = uiState.copy(notice = "已发送启动指令")
                        refresh()
                    }.onFailure { err -> uiState = uiState.copy(error = err.message ?: "启动 Gateway 失败") }
            }
        },
        onStopGateway = { interrupt ->
            scope.launch {
                uiState = uiState.copy(error = null, notice = null)
                cancellableRunCatching { client.stopGateway(profile = profile, interrupt = interrupt) }
                    .onSuccess {
                        uiState = uiState.copy(notice = "已发送停止指令")
                        refresh()
                    }.onFailure { err -> uiState = uiState.copy(error = err.message ?: "停止 Gateway 失败") }
            }
        },
        onRestartGateway = {
            scope.launch {
                uiState = uiState.copy(error = null, notice = null, recoveryState = GatewayRecoveryState.Restarting)
                cancellableRunCatching {
                    client.restartGateway(profile)
                    client.awaitGatewayRecovery(profile = profile) { recovery ->
                        uiState = uiState.copy(recoveryState = recovery)
                    }
                }.onSuccess { recovery ->
                    when (recovery) {
                        is GatewayRecoveryState.Recovered -> {
                            uiState =
                                uiState.copy(
                                    status = recovery.status,
                                    recoveryState = recovery,
                                    notice = "Hermes Gateway 已重启并恢复运行",
                                )
                            refresh()
                        }
                        is GatewayRecoveryState.TimedOut -> {
                            uiState = uiState.copy(recoveryState = recovery, error = recovery.message)
                        }
                        is GatewayRecoveryState.Failed -> {
                            uiState = uiState.copy(recoveryState = recovery, error = recovery.message)
                        }
                        else -> Unit
                    }
                }.onFailure { err ->
                    uiState =
                        uiState.copy(
                            recoveryState = GatewayRecoveryState.Failed(err.message ?: "重启失败"),
                            error = err.message ?: "重启 Gateway 失败",
                        )
                }
            }
        },
        onRunDoctor = {
            scope.launch {
                uiState = uiState.copy(error = null, notice = null)
                cancellableRunCatching {
                    val receipt = client.runDoctor(profile)
                    pollOpsActionUntilComplete(
                        pollOnce = { client.pollActionStatus(name = receipt.name, actionId = receipt.actionId, profile = profile) },
                        onUpdate = { polled ->
                            uiState =
                                uiState.copy(
                                    doctorStatus = polled,
                                    doctorFindings = parseDiagnosticFindings(polled.lines),
                                )
                        },
                    )
                }.onSuccess { finalStatus ->
                    uiState =
                        uiState.copy(
                            doctorStatus = finalStatus,
                            doctorFindings = parseDiagnosticFindings(finalStatus.lines),
                            notice = if (finalStatus.running) "Doctor 仍在后台运行，请稍后刷新" else "Doctor 检查已完成",
                        )
                }.onFailure { err ->
                    uiState = uiState.copy(error = err.message ?: "运行 Doctor 失败")
                }
            }
        },
        onRunSecurityAudit = {
            scope.launch {
                uiState = uiState.copy(error = null, notice = null)
                cancellableRunCatching {
                    val receipt = client.runSecurityAudit(profile)
                    pollOpsActionUntilComplete(
                        pollOnce = { client.pollActionStatus(name = receipt.name, actionId = receipt.actionId, profile = profile) },
                        onUpdate = { polled ->
                            uiState =
                                uiState.copy(
                                    securityAuditStatus = polled,
                                    securityAuditFindings = parseDiagnosticFindings(polled.lines),
                                )
                        },
                    )
                }.onSuccess { finalStatus ->
                    uiState =
                        uiState.copy(
                            securityAuditStatus = finalStatus,
                            securityAuditFindings = parseDiagnosticFindings(finalStatus.lines),
                            notice = if (finalStatus.running) "安全审计仍在后台运行，请稍后刷新" else "安全审计已完成",
                        )
                }.onFailure { err ->
                    uiState = uiState.copy(error = err.message ?: "运行安全审计失败")
                }
            }
        },
        onCreateBackup = { paused ->
            scope.launch {
                uiState = uiState.copy(lastBackupReceipt = null, backupStatus = null, error = null, notice = null)
                var launchedReceipt: SpawnedActionReceipt? = null
                cancellableRunCatching {
                    val receipt = client.createBackup(profile = profile, routinesPaused = paused)
                    launchedReceipt = receipt
                    uiState = uiState.copy(lastBackupReceipt = receipt, notice = "备份任务已创建，正在打包…")
                    pollOpsActionUntilComplete(
                        pollOnce = { client.pollActionStatus(name = receipt.name, actionId = receipt.actionId, profile = profile) },
                        onUpdate = { polled ->
                            if (polled.matchesReceipt(receipt)) {
                                uiState = uiState.copy(backupStatus = polled)
                            }
                        },
                    )
                }.onSuccess { finalStatus ->
                    val receipt = launchedReceipt ?: uiState.lastBackupReceipt
                    val matched = receipt != null && finalStatus.matchesReceipt(receipt)
                    val ok = matched && finalStatus.isTerminalSuccess
                    uiState =
                        uiState.copy(
                            backupStatus = if (matched) finalStatus else null,
                            notice =
                                when {
                                    matched && finalStatus.running -> "备份仍在后台打包，请稍后刷新"
                                    ok -> "备份已就绪，可点击下载"
                                    else -> null
                                },
                            error =
                                when {
                                    !matched -> "查询结果与当前任务回执不匹配，请重新核对"
                                    finalStatus.running || ok -> null
                                    finalStatus.exitCode != null && finalStatus.exitCode != 0 ->
                                        "备份打包失败（退出码 ${finalStatus.exitCode}）"
                                    else -> "备份打包未完成或被中断，请刷新核对"
                                },
                        )
                }.onFailure { err ->
                    uiState = uiState.copy(error = err.message ?: "创建备份失败")
                }
            }
        },
        onDownloadBackup = { archive ->
            pendingDownloadArchive = archive
            val defaultName = archive.substringAfterLast('/').ifBlank { "hermes-backup.zip" }
            safeLaunchActivityContract(
                onLaunch = { backupSaveLauncher.launch(defaultName) },
                onUnavailable = {
                    pendingDownloadArchive = null
                    uiState = uiState.copy(error = "当前设备无法打开系统文件保存选择器")
                },
            )
        },
        onPickImportBackup = {
            safeLaunchActivityContract(
                onLaunch = {
                    backupImportLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                },
                onUnavailable = { uiState = uiState.copy(error = "当前设备无法打开系统文件选择器") },
            )
        },
        onPollBackupTask = {
            val receipt = uiState.lastBackupReceipt ?: return@SystemDiagnosticsScreen
            scope.launch {
                cancellableRunCatching {
                    client.pollActionStatus(name = receipt.name, actionId = receipt.actionId, profile = profile)
                }.onSuccess { polled ->
                    val matched = polled.matchesReceipt(receipt)
                    val ok = matched && polled.isTerminalSuccess
                    uiState =
                        uiState.copy(
                            backupStatus = if (matched) polled else null,
                            notice =
                                when {
                                    matched && polled.running -> "备份仍在后台打包，请稍后再次查询"
                                    ok -> "备份已就绪，可点击下载"
                                    else -> null
                                },
                            error =
                                when {
                                    !matched -> "查询结果与当前任务回执不匹配，请重新核对"
                                    polled.running || ok -> null
                                    polled.exitCode != null && polled.exitCode != 0 -> "备份打包失败（退出码 ${polled.exitCode}）"
                                    else -> "备份打包未完成或被中断，请刷新核对"
                                },
                        )
                }.onFailure { err ->
                    uiState = uiState.copy(error = err.message ?: "查询打包进度失败")
                }
            }
        },
        onPollImportTask = {
            val receipt = uiState.lastImportReceipt ?: return@SystemDiagnosticsScreen
            scope.launch {
                cancellableRunCatching {
                    client.pollActionStatus(name = receipt.name, actionId = receipt.actionId, profile = profile)
                }.onSuccess { polled ->
                    val matched = polled.matchesReceipt(receipt)
                    val ok = matched && polled.isTerminalSuccess
                    uiState =
                        uiState.copy(
                            importStatus = if (matched) polled else null,
                            notice =
                                when {
                                    ok -> "备份已导入恢复"
                                    matched && polled.running -> "备份导入仍在后台执行，请稍后再次查询"
                                    else -> null
                                },
                            error =
                                when {
                                    !matched -> "查询结果与当前任务回执不匹配，请重新核对"
                                    ok || polled.running -> null
                                    polled.exitCode != null && polled.exitCode != 0 -> "备份导入未成功（退出码 ${polled.exitCode}）"
                                    else -> "备份导入未完成或被中断，请刷新核对"
                                },
                        )
                }.onFailure { err ->
                    uiState = uiState.copy(error = err.message ?: "查询恢复进度失败")
                }
            }
        },
        onConfirmDebugShare = { consent ->
            scope.launch {
                uiState = uiState.copy(debugShareBusy = true, error = null)
                cancellableRunCatching { client.shareDebugReport(consent = consent, profile = profile) }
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
    profile: String,
    directorySessions: List<DirectorySession>,
    onCopyText: (String) -> Unit,
    onAnalyzeWithAi: (String) -> Unit,
    onOpenSession: (profile: String, sessionId: String) -> Unit,
    onOpenRoutinesInbox: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client =
        remember(api) {
            runCatching { SystemOpsClient(api.origin, api.authenticatedHttpClient, services = api.services) }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("运行日志查看器", onBack)
        return
    }
    var uiState by remember(client, profile) { mutableStateOf(LogsViewerUiState(loading = true)) }
    var pendingExportLogContent by remember(client, profile) { mutableStateOf<String?>(null) }

    suspend fun fetchFilteredLogs(
        query: LogsViewerUiState,
        silent: Boolean,
    ) {
        if (uiState.queryRevision != query.queryRevision || (silent && (!uiState.liveFollow || uiState.loading))) return
        val result =
            try {
                if (!query.selectedFile.isLocal) {
                    val cleanProfile = profile.trim().takeIf(String::isNotEmpty)
                    api.services.requireRead(api.services.rest("/api/logs", "GET", cleanProfile), manual = !silent)
                }
                Result.success(
                    client.fetchLogs(
                        file = query.selectedFile,
                        lines = 300,
                        level = query.levelFilter,
                        component = query.componentFilter,
                        search = query.searchQuery.takeIf(String::isNotBlank),
                        profile = profile,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        currentCoroutineContext().ensureActive()
        if (result.deniedLogAccess()) pendingExportLogContent = null
        uiState = uiState.acceptLogResult(query, result, silent)
    }

    val exportLogLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            val content = pendingExportLogContent
            pendingExportLogContent = null
            if (uri == null || content == null) return@rememberLauncherForActivityResult
            scope.launch {
                cancellableRunCatching {
                    val safeText = LocalLogRedactor.redactFailClosed(content, includeBanner = false)
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(safeText.encodeToByteArray())
                            out.flush()
                        } ?: throw IllegalStateException("无法写入日志文件")
                    }
                }.onSuccess {
                    Toast.makeText(context, "脱敏日志已导出保存", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    uiState = uiState.copy(error = err.message ?: "导出日志失败")
                }
            }
        }

    val query = uiState
    LaunchedEffect(client, profile, query.queryRevision) {
        if (query.searchQuery.isNotBlank()) delay(LOG_SEARCH_DEBOUNCE_MS)
        fetchFilteredLogs(query, silent = false)
    }

    LaunchedEffect(client, profile, query.liveFollow, query.queryRevision) {
        if (!query.liveFollow) return@LaunchedEffect
        while (isActive) {
            delay(LIVE_LOG_POLL_INTERVAL_MS)
            fetchFilteredLogs(query, silent = true)
        }
    }

    LogsViewerScreen(
        state = uiState,
        onSelectFile = {
            if (uiState.selectedFile != it) pendingExportLogContent = null
            uiState = uiState.changeLogFilter(file = it)
        },
        onSelectLevel = { uiState = uiState.changeLogFilter(level = it) },
        onSelectComponent = { uiState = uiState.changeLogFilter(component = it) },
        onSearchChange = { uiState = uiState.changeLogFilter(search = it) },
        onToggleLiveFollow = { follow -> uiState = uiState.copy(liveFollow = follow) },
        onRefresh = { uiState = uiState.changeLogFilter(refresh = true) },
        onCopyRedacted = onCopyText,
        onShareRedacted = { redacted ->
            shareRedactedLogText(context, redacted, fallbackCopy = onCopyText)
        },
        onExportRedacted = { filename, content ->
            pendingExportLogContent = content
            safeLaunchActivityContract(
                onLaunch = { exportLogLauncher.launch(filename.ifBlank { "hermes-redacted.log" }) },
                onUnavailable = {
                    pendingExportLogContent = null
                    uiState = uiState.copy(error = "当前设备无法打开系统文件保存选择器")
                },
            )
        },
        onAnalyzeWithAi = onAnalyzeWithAi,
        onOpenFailedTask = { taskRef ->
            when (val target = resolveLogTaskReference(taskRef, directorySessions, profile)) {
                is LogTaskRefTarget.OpenSession -> onOpenSession(target.profile, target.sessionId)
                LogTaskRefTarget.OpenRoutinesInbox -> onOpenRoutinesInbox()
                is LogTaskRefTarget.AnalyzeWithAi -> onAnalyzeWithAi(target.prompt)
            }
        },
        onBack = onBack,
    )
}
