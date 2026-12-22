package app.hermes.android

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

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
        val initialHistoryArtifactSlug: String? = null,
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
    val targetProfile = template.profile?.trim()?.takeIf(String::isNotEmpty) ?: return true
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
    return connections.firstOrNull { conn ->
        conn.url?.trimEnd('/').equals(currentDisplay, ignoreCase = true)
    }?.id
}

internal fun importThemePackFromBytes(
    fileName: String,
    bytes: ByteArray,
): List<ThemePackV2> {
    require(bytes.isNotEmpty() && bytes.size.toLong() <= VSIX_MAX_ARCHIVE_BYTES) {
        "主题文件为空或超过 40 MiB 上限"
    }
    val lower = fileName.trim().lowercase(Locale.ROOT)
    val isZipMagic = bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
    if (lower.endsWith(".vsix")) {
        return importVsixArchive(bytes).foldedPacks
    }
    if (isZipMagic || lower.endsWith(".zip") || lower.endsWith(".hermestheme")) {
        return runCatching { listOf(readThemePackV2Zip(bytes).pack) }
            .getOrElse { zipErr ->
                runCatching { importVsixArchive(bytes).foldedPacks }
                    .getOrElse { throw zipErr }
            }
    }
    val rawText = bytes.decodeToString(throwOnInvalidSequence = true)
    val fallbackName =
        fileName
            .substringAfterLast('/')
            .substringBeforeLast('.')
            .trim()
            .ifBlank { "导入主题" }
    return runCatching { listOf(decodeThemePackV2Json(rawText)) }
        .getOrElse { listOf(importRawVsCodeThemeJson(rawText, fallbackName = fallbackName)) }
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
            elevenLabsVoiceId = prefs.getString("${keyPrefix}elevenlabs_voice", null)?.takeIf(String::isNotBlank),
        )

    fun save(
        mode: LiveVoiceChatMode,
        sttProvider: String,
        ttsProvider: String,
        geminiModel: String,
        elevenLabsVoiceId: String,
    ) {
        prefs
            .edit()
            .putString("${keyPrefix}mode", mode.wireValue)
            .putString("${keyPrefix}stt", sttProvider.trim())
            .putString("${keyPrefix}tts", ttsProvider.trim())
            .putString("${keyPrefix}gemini_model", geminiModel.trim())
            .putString("${keyPrefix}elevenlabs_voice", elevenLabsVoiceId.trim())
            .apply()
    }
}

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
        "subagent.roster" -> callProfile(profile, "subagent.roster", JSONObject())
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

    data object StopPrimaryActiveTurn : CommandCenterActionRoute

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
    val isPrimary = src.serverId.isBlank() || src.serverId.trimEnd('/').equals(primaryServerId.trimEnd('/'), ignoreCase = true)
    val targetProfile = src.profile.ifBlank { activeProfile }
    val sid = src.sessionId?.trim()?.takeIf(String::isNotEmpty)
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
            val subId = src.subagentId?.trim()?.takeIf(String::isNotEmpty)
            val procId = src.processId?.trim()?.takeIf(String::isNotEmpty)
            when {
                isPrimary && subId != null && sid != null ->
                    CommandCenterActionRoute.StopPrimarySubagent(targetProfile, sid, subId)
                isPrimary && procId != null && sid != null ->
                    CommandCenterActionRoute.StopPrimaryProcess(targetProfile, sid, procId)
                isPrimary ->
                    CommandCenterActionRoute.StopPrimaryActiveTurn
                subId != null && sid != null ->
                    CommandCenterActionRoute.StopPeerSubagent(src.serverId, targetProfile, sid, subId)
                procId != null && sid != null ->
                    CommandCenterActionRoute.StopPeerProcess(src.serverId, targetProfile, sid, procId)
                else ->
                    CommandCenterActionRoute.SwitchPeerBeforeStop(src.serverId, label)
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

private fun readDocumentBytesBounded(
    context: Context,
    uri: Uri,
    maxBytes: Long,
): Pair<String, ByteArray> {
    val fileName =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.takeIf(String::isNotEmpty) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')?.trim()?.takeIf(String::isNotEmpty) ?: "document.bin"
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
    var agentBreakdown by remember(owner, days) { mutableStateOf<List<AgentUsageBreakdown>>(emptyList()) }
    var refreshNonce by remember(owner) { mutableIntStateOf(0) }
    val activeLabel =
        remember(authorizedBots, owner.profile) {
            authorizedBots.firstOrNull { it.first == owner.profile }?.second ?: owner.profile
        }

    LaunchedEffect(owner, days, online, refreshNonce) {
        wave2.usage.prepare(owner, online = online, onUnauthorized = onUnauthorized)
        if (!online) return@LaunchedEffect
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
                val others = authorizedBots.filter { it.first != owner.profile }.take(8)
                for ((otherProfile, otherLabel) in others) {
                    val otherRes =
                        runCatching {
                            wave2.analytics.fetchEnhancedAnalytics(
                                profile = otherProfile,
                                days = days,
                                agentLabel = otherLabel,
                            )
                        }.getOrNull()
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
    artifactTracker: ArtifactDiscoveryTracker? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val serverLabel = if (api.phone != null) "本机" else api.origin.host
    val authorizedProfileSet = remember(authorizedBots) { authorizedBots.mapTo(mutableSetOf()) { it.first } }
    val openExternalUrl: (String) -> Unit = { raw ->
        openExternalUrlWithCustomTabs(context, raw)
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
                ParityCommandCenterRoute(
                    api = api,
                    accountKey = accountKey,
                    serverLabel = serverLabel,
                    activeProfile = activeProfile,
                    authorizedBots = authorizedBots,
                    session = session,
                    sprint = sprint,
                    directorySessions = directorySessions,
                    baseSnapshot = commandCenterSnapshot,
                    uiAuth = uiAuth,
                    onOpenSession = { prof, sid ->
                        onDismiss()
                        onOpenSession(prof, sid)
                    },
                    onOpenArtifacts = { onNavigateRoute(ParityRoute.WorkspaceFiles()) },
                    onRequestStop = {
                        onDismiss()
                        onRequestStop()
                    },
                    onSwitchServer = onSwitchServer,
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
                    accountKey = accountKey,
                    authorizedBots = authorizedBots,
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
                    initialHistoryArtifactSlug = route.initialHistoryArtifactSlug,
                    sharedArtifactTracker = artifactTracker,
                    onOpenExternalUrl = openExternalUrl,
                    onAttachToChat = { entry ->
                        onInsertDraft("@file:${entry.path}")
                        onDismiss()
                    },
                    onBack = onDismiss,
                )
            ParityRoute.LiveVoice ->
                ParityLiveVoiceRoute(
                    api = api,
                    accountKey = accountKey,
                    serverLabel = serverLabel,
                    profile = activeProfile,
                    sessionId = session.sessionId,
                    onBack = onDismiss,
                )
            ParityRoute.MobileGrants ->
                ParityMobileGrantsRoute(
                    api = api,
                    dashboardAccount = dashboardAccount,
                    activeProfile = activeProfile,
                    activeProfileLabel = activeProfileLabel,
                    sessionId = session.sessionId,
                    mobileGrantStore = mobileGrantStore,
                    mobileCoordinator = mobileCoordinator,
                    onBack = onDismiss,
                )
            ParityRoute.ThemeGallery ->
                ParityThemeGalleryRoute(
                    themeV2Store = themeV2Store,
                    themePreferences = themePreferences,
                    onCopyText = copyText,
                    onBack = onDismiss,
                )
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
                    profile = activeProfile,
                    directorySessions = directorySessions,
                    onCopyText = copyText,
                    onAnalyzeWithAi = { draft ->
                        onInsertDraft(draft)
                        onDismiss()
                    },
                    onOpenSession = { prof, sid ->
                        onDismiss()
                        onOpenSession(prof, sid)
                    },
                    onOpenRoutinesInbox = { onNavigateRoute(ParityRoute.RoutinesInbox) },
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
                    canRead = { template -> canReadTaskTemplate(template, authorizedProfileSet) },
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
    suspend fun loadAll(): Result<Unit> {
        uiState = uiState.copy(loading = true, error = null)
        return runCatching {
            val registry = client.listConnections()
            val agents = runCatching { wave2.cloudDiscovery.fetchCloudAgents() }.getOrDefault(CloudAgentsSnapshot())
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
            uiState = uiState.copy(loading = false, error = err.message ?: "无法读取连接列表")
        }
    }
    LaunchedEffect(client) { loadAll() }
    val actions =
        remember(client, wave2, uiAuth, context, api) {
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
                    runCatching {
                        runCatching { client.recordLastUsed(connection.id) }.onSuccess { updated ->
                            uiState = uiState.copy(registry = updated)
                        }
                        val dashboard = DashboardSessions.get(context)
                        val alreadyConfirmedHttp =
                            dashboard.servers.any {
                                it.display.equals(connection.url?.trim()?.trimEnd('/'), ignoreCase = true)
                            }
                        when (val plan = resolveGatewaySwitchTarget(connection, allowConfirmedPrivateHttp = alreadyConfirmedHttp)) {
                            is GatewaySwitchPlan.SwitchLocalPhone -> {
                                if (api.phone != null) {
                                    uiState = uiState.copy(activeConnectionId = connection.id, notice = "当前已连接到本机运行时")
                                } else {
                                    dashboard.showPhone()
                                    onBack()
                                }
                            }
                            is GatewaySwitchPlan.SwitchRemoteServer -> {
                                if (plan.server.origin == api.origin) {
                                    uiState = uiState.copy(activeConnectionId = connection.id, notice = "当前已连接到「${plan.label}」")
                                    return@runCatching
                                }
                                if (plan.server !in dashboard.servers) {
                                    dashboard.addServer(plan.server)
                                    if (plan.label.isNotBlank()) dashboard.rename(plan.server, plan.label)
                                }
                                val switchError = dashboard.switchTo(plan.server)
                                when {
                                    switchError == null -> {
                                        uiState = uiState.copy(activeConnectionId = connection.id, notice = "已切换到「${plan.label}」")
                                        onBack()
                                    }
                                    "请先登录" in switchError || "登录已失效" in switchError -> {
                                        uiState = uiState.copy(notice = "请完成「${plan.label}」的登录后切换")
                                        onSwitchServer()
                                    }
                                    else -> throw IllegalStateException(switchError)
                                }
                            }
                            is GatewaySwitchPlan.SwitchViaSshTunnel -> {
                                val tunnel = client.connectSshTunnel(plan.connectionId)
                                if (!tunnel.connected) {
                                    throw IllegalStateException("SSH 隧道未能建立连接")
                                }
                                val portNote = tunnel.localPort?.let { "（本地端口 $it）" }.orEmpty()
                                uiState =
                                    uiState.copy(
                                        activeConnectionId = connection.id,
                                        notice = "SSH 隧道「${plan.label}」已就绪$portNote",
                                    )
                            }
                            is GatewaySwitchPlan.FallbackToPicker -> {
                                onSwitchServer()
                            }
                        }
                    }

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
    initialHistoryArtifactSlug: String?,
    sharedArtifactTracker: ArtifactDiscoveryTracker?,
    onOpenExternalUrl: (String) -> Unit,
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
    val tracker = sharedArtifactTracker ?: remember(accountKey) { ArtifactDiscoveryTracker(context, accountKey) }
    fun readTrackedArtifacts(): List<TrackedArtifact> =
        if (!sessionId.isNullOrBlank()) {
            tracker.artifactsForSession(sessionId)
        } else {
            tracker.allTrackedArtifacts()
        }
    var uiState by remember(client, profile, sessionId, tracker) {
        mutableStateOf(
            WorkspaceFileBrowserUiState(
                serverLabel = serverLabel,
                serverOrigin = api.origin.toString().trimEnd('/'),
                profile = profile,
                sessionId = sessionId,
                trackedArtifacts = readTrackedArtifacts(),
                loading = true,
            ),
        )
    }
    var pendingDownloadEntry by remember { mutableStateOf<WorkspaceFileEntry?>(null) }
    var pendingUploadDir by remember { mutableStateOf<String?>(null) }
    var inspectedHistoryArtifact by remember(initialHistoryArtifactSlug, sessionId, tracker) {
        mutableStateOf(
            initialHistoryArtifactSlug?.let { slug ->
                sessionId?.let { tracker.get(it, slug) }
                    ?: tracker.allTrackedArtifacts().firstOrNull { it.slug == slug }
            },
        )
    }

    fun loadDir(path: String?) {
        scope.launch {
            uiState = uiState.copy(loading = true, error = null)
            runCatching {
                val target = path ?: runCatching { client.getDefaultCwd(profile) }.getOrDefault("")
                client.listFiles(profile = profile, path = target, sessionId = sessionId)
            }.onSuccess { listing ->
                uiState = uiState.copy(listing = listing, loading = false, trackedArtifacts = readTrackedArtifacts())
            }.onFailure { err ->
                uiState = uiState.copy(loading = false, error = err.message ?: "无法读取目录")
            }
        }
    }

    val downloadLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
            val target = pendingDownloadEntry
            pendingDownloadEntry = null
            if (uri == null || target == null) return@rememberLauncherForActivityResult
            scope.launch {
                uiState = uiState.copy(loading = true, error = null)
                runCatching {
                    val download = client.downloadFile(profile = profile, path = target.path, sessionId = sessionId)
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(download.bytes)
                            out.flush()
                        } ?: throw IllegalStateException("无法写入目标文件")
                    }
                    download.bytes.size.toLong()
                }.onSuccess { savedBytes ->
                    uiState =
                        uiState.copy(
                            loading = false,
                            notice = "已下载 ${target.name}（${formatArtifactSize(savedBytes)}）",
                        )
                }.onFailure { err ->
                    uiState = uiState.copy(loading = false, error = err.message ?: "下载文件失败")
                }
            }
        }

    val uploadLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val targetDir = pendingUploadDir
            pendingUploadDir = null
            if (uri == null || targetDir == null) return@rememberLauncherForActivityResult
            scope.launch {
                uiState = uiState.copy(loading = true, error = null)
                runCatching {
                    val (rawName, bytes) =
                        withContext(Dispatchers.IO) {
                            readDocumentBytesBounded(context, uri, MAX_WORKSPACE_UPLOAD_BYTES)
                        }
                    val safeName =
                        rawName
                            .replace('/', '_')
                            .replace('\\', '_')
                            .trim()
                            .takeIf(::isSafeWorkspaceLeafName)
                            ?: "upload-${System.currentTimeMillis()}.bin"
                    val mime = context.contentResolver.getType(uri).orEmpty().ifBlank { "application/octet-stream" }
                    client.uploadFile(
                        profile = profile,
                        directoryPath = targetDir,
                        fileName = safeName,
                        bytes = bytes,
                        mimeType = mime,
                    )
                }.onSuccess { uploaded ->
                    uiState = uiState.copy(loading = false, notice = "已上传 ${uploaded.name}")
                    loadDir(targetDir)
                }.onFailure { err ->
                    uiState = uiState.copy(loading = false, error = err.message ?: "上传文件失败")
                }
            }
        }

    fun openTextPath(path: String) {
        scope.launch {
            uiState = uiState.copy(loading = true, error = null)
            runCatching { client.readText(profile, path) }
                .onSuccess { doc ->
                    if (doc.binary) {
                        uiState = uiState.copy(loading = false, notice = "该文件为二进制格式，已定位到所在目录供下载查看")
                        loadDir(workspaceParentPath(path))
                    } else {
                        uiState = uiState.copy(openedTextFile = doc, loading = false)
                    }
                }.onFailure { err ->
                    uiState = uiState.copy(loading = false, error = err.message ?: "无法读取文件")
                }
        }
    }

    fun openArtifact(artifact: TrackedArtifact) {
        when (val action = resolveArtifactOpenAction(artifact)) {
            is ArtifactOpenAction.OpenTextFile -> openTextPath(action.path)
            is ArtifactOpenAction.OpenDirectory -> {
                uiState = uiState.copy(openedTextFile = null, notice = "已定位至 ${artifact.title} 所在目录")
                loadDir(action.path)
            }
            is ArtifactOpenAction.OpenExternalUrl -> {
                if (!openExternalUrlWithCustomTabs(context, action.url)) {
                    onOpenExternalUrl(action.url)
                }
            }
            is ArtifactOpenAction.Unavailable -> {
                uiState = uiState.copy(error = action.reason)
            }
        }
    }

    LaunchedEffect(client, profile, initialPath) {
        loadDir(initialPath)
        val preflight = runCatching { client.preflightReportExport(profile) }.getOrNull()
        if (preflight != null) {
            uiState = uiState.copy(reportPreflight = preflight)
        }
    }
    WorkspaceFileBrowserScreen(
        state = uiState,
        onRefresh = { loadDir(uiState.listing?.path) },
        onOpenDirectory = { dir -> loadDir(dir) },
        onNavigateUp = {
            val parent = uiState.listing?.path?.let { workspaceParentPath(it) }
            loadDir(parent)
        },
        onOpenFile = { entry -> openTextPath(entry.path) },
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
        onDownloadEntry = { entry ->
            pendingDownloadEntry = entry
            safeLaunchActivityContract(
                onLaunch = { downloadLauncher.launch(entry.name.ifBlank { workspaceFileBasename(entry.path) }) },
                onUnavailable = {
                    pendingDownloadEntry = null
                    uiState = uiState.copy(error = "当前设备无法打开系统文件保存选择器")
                },
            )
        },
        onTriggerUpload = { dirPath ->
            pendingUploadDir = dirPath
            safeLaunchActivityContract(
                onLaunch = { uploadLauncher.launch(arrayOf("*/*")) },
                onUnavailable = {
                    pendingUploadDir = null
                    uiState = uiState.copy(error = "当前设备无法打开系统文件选择器")
                },
            )
        },
        onExportReport = { sourcePath, format ->
            val currentDoc = uiState.openedTextFile
            scope.launch {
                uiState = uiState.copy(saving = true, error = null)
                runCatching {
                    val content =
                        if (currentDoc != null && currentDoc.path == sourcePath) {
                            currentDoc.text
                        } else {
                            client.readText(profile, sourcePath).text
                        }
                    client.exportMarkdownReport(
                        profile = profile,
                        sessionId = sessionId.orEmpty().ifBlank { "workspace" },
                        sourcePath = sourcePath,
                        markdownContent = content,
                        format = format,
                    )
                }.onSuccess { result ->
                    val sid = sessionId
                    if (!sid.isNullOrBlank() && result.outputPath.isNotBlank()) {
                        val slug =
                            result.outputName
                                .lowercase(Locale.ROOT)
                                .replace(Regex("[^a-z0-9._-]+"), "-")
                                .trim('-')
                                .ifBlank { "report-$format" }
                        tracker.recordCandidates(
                            serverOrigin = api.origin.toString().trimEnd('/'),
                            serverLabel = serverLabel,
                            profile = profile,
                            sessionId = sid,
                            candidates =
                                listOf(
                                    DiscoveredArtifactCandidate(
                                        slug = slug,
                                        title = result.outputName.ifBlank { workspaceFileBasename(result.outputPath) },
                                        kind = ArtifactFilterKind.FILE,
                                        sourceKind = ArtifactSourceKind.TOOL_OUTPUT,
                                        path = result.outputPath,
                                        mimeType =
                                            when (format.lowercase(Locale.ROOT)) {
                                                "pdf" -> "application/pdf"
                                                "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                                                else -> "text/markdown"
                                            },
                                        contentHash =
                                            result.digest
                                                ?: phoneTextDigest("${result.outputPath}:${System.currentTimeMillis()}"),
                                        summary = "导出 ${format.uppercase(Locale.ROOT)} 报告",
                                    ),
                                ),
                        )
                    }
                    uiState =
                        uiState.copy(
                            saving = false,
                            notice = "已导出 ${result.outputName.ifBlank { format.uppercase(Locale.ROOT) }}",
                            trackedArtifacts = readTrackedArtifacts(),
                        )
                    loadDir(workspaceParentPath(result.outputPath) ?: uiState.listing?.path)
                }.onFailure { err ->
                    uiState = uiState.copy(saving = false, error = err.message ?: "导出报告失败")
                }
            }
        },
        onAttachToChat = onAttachToChat,
        onDismissArtifact = { sid, slug ->
            tracker.dismiss(sid, slug)
            uiState = uiState.copy(trackedArtifacts = readTrackedArtifacts())
        },
        onOpenArtifact = ::openArtifact,
        onBack = onBack,
    )

    inspectedHistoryArtifact?.let { artifact ->
        ParityArtifactVersionHistoryDialog(
            artifact = artifact,
            onOpen = {
                inspectedHistoryArtifact = null
                openArtifact(artifact)
            },
            onDismiss = { inspectedHistoryArtifact = null },
        )
    }
}

@Composable
private fun ParityArtifactVersionHistoryDialog(
    artifact: TrackedArtifact,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
) {
    val formatter = remember { DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${artifact.title} · 版本历史 (${artifact.versions.size}/$MAX_VERSIONS_PER_ARTIFACT)") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "来源: ${artifact.provenanceSummary}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                artifact.versions.asReversed().forEach { v ->
                    val time = formatter.format(Instant.ofEpochMilli(v.timestampMs))
                    val size = v.sizeBytes?.let { " · ${formatArtifactSize(it)}" }.orEmpty()
                    Text(
                        text = "v${v.versionNumber} · $time$size · ${v.summary.ifBlank { v.sourceKind.wireValue }}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onOpen) { Text("打开最新版本") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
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
    val scope = rememberCoroutineScope()
    val client =
        remember(api) {
            runCatching { LiveVoiceClient(api.origin, api.authenticatedHttpClient) }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("实时全双工语音通话", onBack)
        return
    }
    val prefsStore =
        remember(accountKey, profile) {
            LiveVoicePrefsStore(context.accountPreferences("live_voice_prefs", accountKey), profile)
        }
    var chainedSessionId by remember(client, profile, sessionId) { mutableStateOf(sessionId) }
    val mediaSession =
        remember(api, context, profile) {
            LiveVoiceMediaSession(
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
                selectedElevenLabsVoiceId = persisted.elevenLabsVoiceId.orEmpty(),
                loading = true,
            ),
        )
    }
    var activeLiveSessionId by remember(client, profile) { mutableStateOf<String?>(null) }
    var activeLiveEngine by remember(client, profile) { mutableStateOf(LiveVoiceChatMode.GPT_LIVE) }
    var creatingSession by remember(client, profile) { mutableStateOf(false) }

    fun persistVoiceSelection(next: LiveVoiceCallUiState) {
        prefsStore.save(
            mode = next.selectedMode,
            sttProvider = next.selectedSttProvider,
            ttsProvider = next.selectedTtsProvider,
            geminiModel = next.selectedGeminiModel,
            elevenLabsVoiceId = next.selectedElevenLabsVoiceId,
        )
        scope.launch {
            runCatching {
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

    fun startVoiceCallInternal() {
        if (creatingSession) return
        creatingSession = true
        scope.launch {
            try {
                uiState = uiState.copy(error = null)
                val chosenMode = uiState.selectedMode
                if (chosenMode == LiveVoiceChatMode.CHAINED) {
                    val chainedGrant = LiveVoiceSessionGrant.chained(bargeInEnabled = uiState.config.bargeInSupported)
                    activeLiveSessionId = null
                    activeLiveEngine = LiveVoiceChatMode.CHAINED
                    mediaSession.start(chainedGrant, profile = profile, chatSessionId = sessionId, scope = scope)
                    return@launch
                }
                runCatching {
                    client.createLiveSession(
                        request =
                            LiveVoiceSessionRequest(
                                mode = chosenMode,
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
                    mediaSession.start(grant, profile = profile, chatSessionId = sessionId, scope = scope)
                }.onFailure { err ->
                    val canFallbackChained =
                        chosenMode == LiveVoiceChatMode.AUTO &&
                            (err as? ApiException)?.httpCode in setOf(404, 501, 503)
                    if (canFallbackChained) {
                        val chainedGrant = LiveVoiceSessionGrant.chained(bargeInEnabled = uiState.config.bargeInSupported)
                        activeLiveSessionId = null
                        activeLiveEngine = LiveVoiceChatMode.CHAINED
                        mediaSession.start(chainedGrant, profile = profile, chatSessionId = sessionId, scope = scope)
                    } else {
                        uiState = uiState.copy(error = err.message ?: "无法发起实时语音")
                    }
                }
            } finally {
                creatingSession = false
            }
        }
    }

    val micPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startVoiceCallInternal()
            } else {
                uiState = uiState.copy(error = "需要麦克风权限才能发起实时语音通话")
            }
        }

    fun refresh() {
        scope.launch {
            uiState = uiState.copy(loading = true, error = null)
            runCatching {
                val config = client.getVoiceConfig(profile)
                val status = client.getLiveStatus(profile)
                val gemini = runCatching { client.listGeminiLiveModels(profile) }.getOrDefault(emptyList())
                val eleven = runCatching { client.listElevenLabsVoices(profile) }.getOrDefault(emptyList())
                val persisted = prefsStore.load()
                uiState =
                    uiState.copy(
                        config = config,
                        status = status,
                        selectedMode = persisted.mode ?: config.voiceChatMode,
                        selectedSttProvider = persisted.sttProvider ?: config.sttProvider,
                        selectedTtsProvider = persisted.ttsProvider ?: config.ttsProvider,
                        selectedGeminiModel = persisted.geminiModel ?: config.geminiLiveModel,
                        selectedElevenLabsVoiceId = persisted.elevenLabsVoiceId ?: config.elevenLabsVoiceId,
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
    DisposableEffect(mediaSession, client, profile) {
        onDispose {
            mediaSession.close()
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
        )
    LiveVoiceCallScreen(
        state = liveUiState,
        onStartCall = {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                startVoiceCallInternal()
            } else {
                safeLaunchActivityContract(
                    onLaunch = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                    onUnavailable = { uiState = uiState.copy(error = "无法拉起麦克风权限授权界面，请在系统设置中开启权限") },
                )
            }
        },
        onEndCall = {
            val sid = activeLiveSessionId
            val engine = activeLiveEngine
            activeLiveSessionId = null
            mediaSession.stop("通话已结束")
            uiState = uiState.copy(error = null)
            if (!sid.isNullOrBlank()) {
                scope.launch { runCatching { client.releaseLiveSession(sid, profile, engine) } }
            }
        },
        onTriggerBargeIn = { mediaSession.triggerBargeIn() },
        onResumeListening = { mediaSession.resumeListeningAfterBargeIn() },
        onToggleMute = { mediaSession.toggleMute() },
        onToggleSpeakerphone = { mediaSession.toggleSpeakerphone() },
        onSelectMode = { mode ->
            val next = uiState.copy(selectedMode = mode)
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
        onSelectElevenLabsVoice = { v ->
            val next = uiState.copy(selectedElevenLabsVoiceId = v)
            uiState = next
            persistVoiceSelection(next)
        },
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
private fun ParityCommandCenterRoute(
    api: Api,
    accountKey: String,
    serverLabel: String,
    activeProfile: String,
    authorizedBots: List<Pair<String, String>>,
    session: SessionState,
    sprint: SprintWorkspaceController,
    directorySessions: List<DirectorySession>,
    baseSnapshot: CommandCenterSnapshot,
    uiAuth: Int,
    onOpenSession: (profile: String, sessionId: String) -> Unit,
    onOpenArtifacts: () -> Unit,
    onRequestStop: () -> Unit,
    onSwitchServer: () -> Unit,
    onUnauthorized: (Int) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val readStateStore =
        remember(accountKey) {
            CommandCenterReadStateStore(context.accountPreferences("command_center_read_state", accountKey))
        }
    var markedReadIds by remember(readStateStore) { mutableStateOf(readStateStore.markedReadIds()) }
    var markedUnreadIds by remember(readStateStore) { mutableStateOf(readStateStore.markedUnreadIds()) }
    var lastSlices by remember(api.origin, accountKey) { mutableStateOf<List<CommandCenterServerSlice>>(emptyList()) }
    var snapshot by remember(baseSnapshot) { mutableStateOf(baseSnapshot) }
    var refreshing by remember { mutableStateOf(false) }

    val primaryServerId = remember(api.origin) { api.origin.toString().trimEnd('/') }
    val allowedProfiles = remember(authorizedBots, activeProfile) {
        authorizedBots.mapTo(mutableSetOf()) { it.first }.ifEmpty { setOf(activeProfile) }
    }
    val agentLabels = remember(authorizedBots) { authorizedBots.toMap() }

    fun buildLocalPrimaryTarget(): CommandCenterServerTarget {
        val localRuns =
            buildList {
                if (session.live != null && session.live?.finished == false) {
                    add(
                        CommandCenterRunInput(
                            runId = session.live?.startedAt?.toString() ?: session.key,
                            profile = session.botProfile ?: activeProfile,
                            agentLabel = agentLabels[session.botProfile ?: activeProfile].orEmpty(),
                            sessionId = session.sessionId ?: session.key,
                            sessionTitle = session.displayTitle.ifBlank { "当前会话" },
                            stage = CommandCenterStage.STREAMING,
                            title = session.displayTitle.ifBlank { "当前会话" },
                            updatedAtEpochMs = session.live?.startedAt ?: System.currentTimeMillis(),
                            canContinue = true,
                        ),
                    )
                }
                directorySessions
                    .filter { it.running && it.sessionId != session.sessionId }
                    .take(12)
                    .forEach { entry ->
                        val prof = entry.sessionId.sessionProfile() ?: activeProfile
                        add(
                            CommandCenterRunInput(
                                runId = "dir:${entry.sessionId}",
                                profile = prof,
                                agentLabel = agentLabels[prof].orEmpty(),
                                sessionId = entry.sessionId,
                                sessionTitle = entry.title.ifBlank { entry.sessionId },
                                stage = CommandCenterStage.STREAMING,
                                title = entry.title.ifBlank { entry.sessionId },
                                updatedAtEpochMs = entry.startedAt * 1000L,
                            ),
                        )
                    }
            }
        val activeSessionsByProfile =
            buildMap<String, List<String>> {
                allowedProfiles.forEach { prof ->
                    val sids =
                        buildList {
                            if (prof == (session.botProfile ?: activeProfile)) {
                                session.sessionId?.takeIf(String::isNotBlank)?.let(::add)
                            }
                            directorySessions
                                .filter { it.running && (it.sessionId.sessionProfile() ?: activeProfile) == prof }
                                .mapTo(this) { it.sessionId }
                        }.distinct().take(8)
                    if (sids.isNotEmpty()) put(prof, sids)
                }
            }
        val localScheduled =
            sprint.routinesSnapshots
                .filterKeys { it in allowedProfiles }
                .values
                .flatMap { it.items }
        return CommandCenterServerTarget(
            serverId = primaryServerId,
            serverLabel = serverLabel,
            allowedProfiles = allowedProfiles,
            activeSessionIdsByProfile = activeSessionsByProfile,
            agentLabels = agentLabels,
            localRuns = localRuns,
            localScheduledResults = localScheduled,
        )
    }

    fun refreshCommandCenter() {
        scope.launch {
            refreshing = true
            try {
                val primaryTarget = buildLocalPrimaryTarget()
                val primaryLoader =
                    CommandCenterGatewayLoader(
                        rpc = { _, prof, method, params ->
                            dispatchCommandCenterLoaderRpc(
                                profile = prof,
                                method = method,
                                params = params,
                                callProfile = { p, m, args -> api.nativeGateway.callProfile(p, m, args) },
                                callParityTool = { p, m, args -> api.nativeGateway.callParityTool(p, m, args) },
                            )
                        },
                        authGeneration = { api.nativeGateway.authenticationGeneration },
                    )
                val primaryRemote =
                    runCatching {
                        primaryLoader.loadServerSlice(
                            serverId = primaryTarget.serverId,
                            serverLabel = primaryTarget.serverLabel,
                            allowedProfiles = primaryTarget.allowedProfiles,
                            activeSessionIdsByProfile = primaryTarget.activeSessionIdsByProfile,
                            agentLabels = primaryTarget.agentLabels,
                        )
                    }.getOrElse { err ->
                        CommandCenterServerSlice(
                            serverId = primaryTarget.serverId,
                            serverLabel = primaryTarget.serverLabel,
                            allowedProfiles = primaryTarget.allowedProfiles,
                            agentLabels = primaryTarget.agentLabels,
                            serverError = err.message ?: "无法读取当前服务器状态",
                        )
                    }
                val mergedPrimary =
                    primaryRemote.copy(
                        runs = (primaryTarget.localRuns + primaryRemote.runs).distinctBy { "${it.profile}:${it.sessionId}:${it.runId}" },
                        scheduledResults =
                            (primaryRemote.scheduledResults + primaryTarget.localScheduledResults)
                                .distinctBy { "${it.profile}:${it.sessionId}" },
                    )

                val peerSlices = mutableListOf<CommandCenterServerSlice>()
                val dashboard = runCatching { DashboardSessions.get(context) }.getOrNull()
                if (dashboard != null) {
                    val peers =
                        dashboard.servers
                            .filter { it.origin != api.origin && dashboard.savedServerCredentialUserId(it) != null }
                            .take(4)
                    for (peer in peers) {
                        val peerLabel = dashboard.label(peer)?.takeIf(String::isNotBlank) ?: peer.origin.host
                        val peerSlice =
                            runCatching {
                                dashboard.withSavedPeerApi(peer.originKey) { peerApi ->
                                    val peerDirectory =
                                        runCatching { peerApi.nativeGateway.profileDirectory().profiles.toSet() }
                                            .getOrDefault(setOf("default"))
                                    val peerLoader =
                                        CommandCenterGatewayLoader(
                                            rpc = { _, prof, method, params ->
                                                dispatchCommandCenterLoaderRpc(
                                                    profile = prof,
                                                    method = method,
                                                    params = params,
                                                    callProfile = { p, m, args -> peerApi.nativeGateway.callProfile(p, m, args) },
                                                    callParityTool = { p, m, args -> peerApi.nativeGateway.callParityTool(p, m, args) },
                                                )
                                            },
                                            authGeneration = { peerApi.nativeGateway.authenticationGeneration },
                                        )
                                    peerLoader.loadServerSlice(
                                        serverId = peer.originKey,
                                        serverLabel = peerLabel,
                                        allowedProfiles = peerDirectory,
                                    )
                                }
                            }.getOrElse { err ->
                                CommandCenterServerSlice(
                                    serverId = peer.originKey,
                                    serverLabel = peerLabel,
                                    allowedProfiles = emptySet(),
                                    serverError = err.message ?: "远端服务器暂不可达",
                                )
                            }
                        peerSlices.add(peerSlice)
                    }
                }

                val allSlices = listOf(mergedPrimary) + peerSlices
                lastSlices = allSlices
                snapshot =
                    CommandCenterAggregator.aggregate(
                        slices = allSlices,
                        markedReadIds = markedReadIds,
                        markedUnreadIds = markedUnreadIds,
                    )
            } finally {
                refreshing = false
            }
        }
    }

    LaunchedEffect(api, activeProfile, authorizedBots) { refreshCommandCenter() }

    CommandCenterScreen(
        snapshot = snapshot,
        refreshing = refreshing,
        onRefresh = ::refreshCommandCenter,
        onBack = onBack,
        onAction = { action ->
            when (val target = resolveCommandCenterActionTarget(action, primaryServerId, activeProfile)) {
                is CommandCenterActionRoute.OpenPrimarySession -> {
                    onOpenSession(target.profile, target.sessionId)
                }
                is CommandCenterActionRoute.SwitchPeerServer -> {
                    scope.launch {
                        val dashboard = runCatching { DashboardSessions.get(context) }.getOrNull()
                        val peer =
                            dashboard?.servers?.firstOrNull {
                                it.originKey.equals(target.serverOriginKey, ignoreCase = true) ||
                                    it.display.equals(target.serverOriginKey.trimEnd('/'), ignoreCase = true)
                            }
                        if (dashboard == null || peer == null) {
                            Toast.makeText(context, "请先切换到目标服务器「${target.serverLabel}」", Toast.LENGTH_SHORT).show()
                            onSwitchServer()
                            return@launch
                        }
                        val err = dashboard.switchTo(peer)
                        when {
                            err == null -> {
                                Toast.makeText(context, "已切换到「${target.serverLabel}」", Toast.LENGTH_SHORT).show()
                                onBack()
                            }
                            "请先登录" in err || "登录已失效" in err -> {
                                Toast.makeText(context, "请完成「${target.serverLabel}」登录后查看", Toast.LENGTH_SHORT).show()
                                onSwitchServer()
                            }
                            else -> Toast.makeText(context, err, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                is CommandCenterActionRoute.StopPrimarySubagent -> {
                    val controlClient =
                        SubagentControlClient { prof, method, params ->
                            api.nativeGateway.callParityTool(profile = prof, method = method, params = params)
                        }
                    scope.launch {
                        runCatching { controlClient.interruptSubagent(target.profile, target.sessionId, target.subagentId) }
                            .onSuccess { refreshCommandCenter() }
                            .onFailure { Toast.makeText(context, it.message ?: "中断子代理失败", Toast.LENGTH_SHORT).show() }
                    }
                }
                is CommandCenterActionRoute.StopPrimaryProcess -> {
                    val controlClient =
                        SubagentControlClient { prof, method, params ->
                            api.nativeGateway.callParityTool(profile = prof, method = method, params = params)
                        }
                    scope.launch {
                        runCatching { controlClient.killProcess(target.profile, target.sessionId, target.processId) }
                            .onSuccess { refreshCommandCenter() }
                            .onFailure { Toast.makeText(context, it.message ?: "停止后台进程失败", Toast.LENGTH_SHORT).show() }
                    }
                }
                CommandCenterActionRoute.StopPrimaryActiveTurn -> onRequestStop()
                is CommandCenterActionRoute.StopPeerSubagent -> {
                    scope.launch {
                        val dashboard = runCatching { DashboardSessions.get(context) }.getOrNull()
                        if (dashboard == null) {
                            Toast.makeText(context, "无法连接远端服务器", Toast.LENGTH_SHORT).show()
                            return@launch
                        }
                        runCatching {
                            dashboard.withSavedPeerApi(target.serverOriginKey) { peerApi ->
                                val peerControl =
                                    SubagentControlClient { prof, method, params ->
                                        peerApi.nativeGateway.callParityTool(profile = prof, method = method, params = params)
                                    }
                                peerControl.interruptSubagent(target.profile, target.sessionId, target.subagentId)
                            }
                        }.onSuccess { refreshCommandCenter() }
                            .onFailure { Toast.makeText(context, it.message ?: "中断远端子代理失败", Toast.LENGTH_SHORT).show() }
                    }
                }
                is CommandCenterActionRoute.StopPeerProcess -> {
                    scope.launch {
                        val dashboard = runCatching { DashboardSessions.get(context) }.getOrNull()
                        if (dashboard == null) {
                            Toast.makeText(context, "无法连接远端服务器", Toast.LENGTH_SHORT).show()
                            return@launch
                        }
                        runCatching {
                            dashboard.withSavedPeerApi(target.serverOriginKey) { peerApi ->
                                val peerControl =
                                    SubagentControlClient { prof, method, params ->
                                        peerApi.nativeGateway.callParityTool(profile = prof, method = method, params = params)
                                    }
                                peerControl.killProcess(target.profile, target.sessionId, target.processId)
                            }
                        }.onSuccess { refreshCommandCenter() }
                            .onFailure { Toast.makeText(context, it.message ?: "停止远端进程失败", Toast.LENGTH_SHORT).show() }
                    }
                }
                is CommandCenterActionRoute.SwitchPeerBeforeStop -> {
                    Toast.makeText(context, "请先切换到「${target.serverLabel}」后再停止该会话任务", Toast.LENGTH_SHORT).show()
                }
                CommandCenterActionRoute.OpenArtifacts -> onOpenArtifacts()
                is CommandCenterActionRoute.MarkRead -> {
                    val (nextRead, nextUnread) = readStateStore.setRead(target.item.id, target.read)
                    markedReadIds = nextRead
                    markedUnreadIds = nextUnread
                    if (lastSlices.isNotEmpty()) {
                        snapshot =
                            CommandCenterAggregator.aggregate(
                                slices = lastSlices,
                                markedReadIds = nextRead,
                                markedUnreadIds = nextUnread,
                            )
                    } else {
                        snapshot =
                            snapshot.copy(
                                items =
                                    snapshot.items.map { existing ->
                                        if (existing.id == target.item.id) existing.copy(unread = !target.read) else existing
                                    },
                            )
                    }
                    val sid = target.item.source.sessionId?.trim()?.takeIf(String::isNotEmpty)
                    val targetProfile = target.item.source.profile.ifBlank { activeProfile }
                    if (target.item.category == CommandCenterCategory.SCHEDULED_RESULT && sid != null) {
                        scope.launch {
                            val matchingRoutine =
                                sprint.routinesSnapshots[targetProfile]?.items?.firstOrNull { it.sessionId == sid }
                            runCatching {
                                syncCommandCenterScheduledRead(
                                    isPrimaryServer = target.isPrimaryServer,
                                    read = target.read,
                                    hasLocalRoutine = matchingRoutine != null,
                                    markLocalRoutineRead = {
                                        if (matchingRoutine != null) {
                                            sprint.markRoutineRead(matchingRoutine, uiAuth, onUnauthorized)
                                        }
                                    },
                                    callPrimaryInboxRead = { isRead ->
                                        api.nativeGateway.callInboxRead(profile = targetProfile, sessionId = sid, read = isRead)
                                    },
                                    callPeerInboxRead = { isRead ->
                                        val dashboard = DashboardSessions.get(context)
                                        dashboard.withSavedPeerApi(target.item.source.serverId) { peerApi ->
                                            peerApi.nativeGateway.callInboxRead(profile = targetProfile, sessionId = sid, read = isRead)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
                CommandCenterActionRoute.NoOp -> Unit
            }
        },
    )
}

@Composable
private fun ParityMobileGrantsRoute(
    api: Api,
    dashboardAccount: DashboardAccount?,
    activeProfile: String,
    activeProfileLabel: String,
    sessionId: String?,
    mobileGrantStore: MobileGrantStore,
    mobileCoordinator: MobileExecutionCoordinator,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var enrollmentRefreshTick by remember { mutableIntStateOf(0) }
    var showPairingPanel by remember(activeProfile) { mutableStateOf(false) }
    val subject =
        remember(api.origin, dashboardAccount, activeProfile, enrollmentRefreshTick) {
            resolveEnrolledMobileGrantSubject(context, api, dashboardAccount, activeProfile)
        }
    ProfileSettingsLayout("手机能力授权与执行账本", onBack) {
        if (subject != null) {
            MobileGrantPolicyOverview(
                subject = subject,
                store = mobileGrantStore,
                coordinator = mobileCoordinator,
                activeSessionId = sessionId,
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
            SettingsNoticeCard(
                text = "当前 Bot（$activeProfileLabel）尚未完成手机配对。点击下方按钮完成本机配对后，即可在此管理日历、提醒、通讯录、健康、定位与后台自主授权策略。",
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
    themeV2Store: ThemeV2Store,
    themePreferences: HermesThemePreferences,
    onCopyText: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val activePack by themeV2Store.active.collectAsState()
    val installed by themeV2Store.installed.collectAsState()

    fun applyThemePack(pack: ThemePackV2) {
        themeV2Store.select(pack)
        themePreferences.update(
            colorSource = if (pack.useDynamicColor) HermesColorSource.DYNAMIC else HermesColorSource.INDIGO,
            themeMode = pack.themeMode,
            reduceMotion = pack.reduceMotion,
        )
    }

    val themeImportLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                runCatching {
                    val (fileName, bytes) =
                        withContext(Dispatchers.IO) {
                            readDocumentBytesBounded(context, uri, VSIX_MAX_ARCHIVE_BYTES)
                        }
                    importThemePackFromBytes(fileName, bytes)
                }.onSuccess { importedPacks ->
                    if (importedPacks.isEmpty()) {
                        Toast.makeText(context, "未在所选文件中找到可用主题", Toast.LENGTH_SHORT).show()
                    } else {
                        importedPacks.forEach { pack -> themeV2Store.installOrUpdate(pack) }
                        val first = importedPacks.first()
                        applyThemePack(first)
                        Toast.makeText(context, "已导入并应用主题：${first.name}", Toast.LENGTH_SHORT).show()
                    }
                }.onFailure { err ->
                    Toast.makeText(context, "主题导入失败：${err.message ?: "格式不受支持"}", Toast.LENGTH_LONG).show()
                }
            }
        }

    ThemeGalleryScreen(
        activePack = activePack,
        installedPacks = installed,
        onApplyPack = ::applyThemePack,
        onInstallPack = { pack -> themeV2Store.installOrUpdate(pack) },
        onRemoveInstalled = { id -> themeV2Store.removeInstalled(id) },
        onBack = onBack,
        onExportThemePack = { pack ->
            onCopyText(pack.toManifestJson().toString(2))
        },
        onImportThemePackFile = {
            safeLaunchActivityContract(
                onLaunch = { themeImportLauncher.launch(arrayOf("*/*")) },
                onUnavailable = { Toast.makeText(context, "当前设备无法打开系统文件选择器", Toast.LENGTH_SHORT).show() },
            )
        },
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
    val context = LocalContext.current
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
    var pendingDownloadArchive by remember { mutableStateOf<String?>(null) }
    var pendingImportKeepHost by remember { mutableStateOf(false) }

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

    val backupSaveLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            val archive = pendingDownloadArchive
            pendingDownloadArchive = null
            if (uri == null || archive.isNullOrBlank()) return@rememberLauncherForActivityResult
            scope.launch {
                uiState = uiState.copy(loading = true, error = null, notice = null)
                runCatching {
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
            val keepHost = pendingImportKeepHost
            scope.launch {
                uiState = uiState.copy(loading = true, error = null, notice = null)
                runCatching {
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
                            keepHost = keepHost,
                        )
                    pollOpsActionUntilComplete(
                        pollOnce = { client.pollActionStatus(name = receipt.name, actionId = receipt.actionId, profile = profile) },
                        onUpdate = { polled -> uiState = uiState.copy(importStatus = polled) },
                    )
                }.onSuccess { finalStatus ->
                    val ok = finalStatus.exitCode == null || finalStatus.exitCode == 0
                    uiState =
                        uiState.copy(
                            loading = false,
                            importStatus = finalStatus,
                            notice = if (ok) "备份已导入恢复" else null,
                            error = if (ok) null else "备份导入未成功（退出码 ${finalStatus.exitCode}）",
                        )
                    refresh()
                }.onFailure { err ->
                    uiState = uiState.copy(loading = false, error = err.message ?: "导入备份失败")
                }
            }
        }

    LaunchedEffect(client, profile) { refresh() }
    SystemDiagnosticsScreen(
        state = uiState,
        onRefresh = ::refresh,
        onStartGateway = {
            scope.launch {
                uiState = uiState.copy(error = null, notice = null)
                runCatching { client.startGateway(profile) }
                    .onSuccess {
                        uiState = uiState.copy(notice = "已发送启动指令")
                        refresh()
                    }.onFailure { err -> uiState = uiState.copy(error = err.message ?: "启动 Gateway 失败") }
            }
        },
        onStopGateway = { interrupt ->
            scope.launch {
                uiState = uiState.copy(error = null, notice = null)
                runCatching { client.stopGateway(profile = profile, interrupt = interrupt) }
                    .onSuccess {
                        uiState = uiState.copy(notice = "已发送停止指令")
                        refresh()
                    }.onFailure { err -> uiState = uiState.copy(error = err.message ?: "停止 Gateway 失败") }
            }
        },
        onRestartGateway = {
            scope.launch {
                uiState = uiState.copy(error = null, notice = null, recoveryState = GatewayRecoveryState.Restarting)
                runCatching {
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
                runCatching {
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
                runCatching {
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
                uiState = uiState.copy(error = null, notice = null)
                runCatching {
                    val receipt = client.createBackup(profile = profile, routinesPaused = paused)
                    uiState = uiState.copy(lastBackupReceipt = receipt, notice = "备份任务已创建，正在打包…")
                    pollOpsActionUntilComplete(
                        pollOnce = { client.pollActionStatus(name = receipt.name, actionId = receipt.actionId, profile = profile) },
                        onUpdate = { polled -> uiState = uiState.copy(backupStatus = polled) },
                    )
                }.onSuccess { finalStatus ->
                    uiState =
                        uiState.copy(
                            backupStatus = finalStatus,
                            notice =
                                when {
                                    finalStatus.running -> "备份仍在后台打包，请稍后刷新"
                                    finalStatus.exitCode == null || finalStatus.exitCode == 0 -> "备份已就绪，可点击下载"
                                    else -> null
                                },
                            error =
                                if (!finalStatus.running && finalStatus.exitCode != null && finalStatus.exitCode != 0) {
                                    "备份打包失败（退出码 ${finalStatus.exitCode}）"
                                } else {
                                    null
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
        onPickImportBackup = { keepHost ->
            pendingImportKeepHost = keepHost
            safeLaunchActivityContract(
                onLaunch = {
                    backupImportLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                },
                onUnavailable = { uiState = uiState.copy(error = "当前设备无法打开系统文件选择器") },
            )
        },
        onConfirmDebugShare = { consent ->
            scope.launch {
                uiState = uiState.copy(debugShareBusy = true, error = null)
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
            runCatching { SystemOpsClient(api.origin, api.authenticatedHttpClient) }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("运行日志查看器", onBack)
        return
    }
    var uiState by remember(client) { mutableStateOf(LogsViewerUiState(loading = true)) }
    var pendingExportLogContent by remember { mutableStateOf<String?>(null) }

    suspend fun fetchFilteredLogs(
        file: ServerLogFile = uiState.selectedFile,
        level: LogLevelFilter = uiState.levelFilter,
        component: String? = uiState.componentFilter,
        search: String = uiState.searchQuery,
        silent: Boolean = false,
    ) {
        if (!silent) uiState = uiState.copy(loading = true, error = null)
        runCatching {
            client.fetchLogs(
                file = file,
                lines = 300,
                level = level,
                component = component,
                search = search.takeIf(String::isNotBlank),
                profile = profile,
            )
        }.onSuccess { batch ->
            val filtered = filterLogEntriesLocally(batch.entries, level, component, search)
            val mergedComponents =
                if (component == null) {
                    batch.availableComponents
                } else {
                    (uiState.availableComponents + batch.availableComponents + component).distinct().sorted()
                }
            uiState =
                uiState.copy(
                    selectedFile = file,
                    entries = filtered,
                    availableComponents = mergedComponents,
                    loading = false,
                    error = null,
                )
        }.onFailure { err ->
            if (!silent) {
                uiState = uiState.copy(loading = false, error = err.message ?: "无法读取日志")
            }
        }
    }

    val exportLogLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            val content = pendingExportLogContent
            pendingExportLogContent = null
            if (uri == null || content == null) return@rememberLauncherForActivityResult
            scope.launch {
                runCatching {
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

    LaunchedEffect(client, uiState.selectedFile, uiState.levelFilter, uiState.componentFilter, uiState.searchQuery) {
        if (uiState.searchQuery.isNotBlank()) {
            delay(LOG_SEARCH_DEBOUNCE_MS)
        }
        fetchFilteredLogs(silent = false)
    }

    LaunchedEffect(client, uiState.liveFollow, uiState.selectedFile, uiState.levelFilter, uiState.componentFilter, uiState.searchQuery) {
        if (!uiState.liveFollow) return@LaunchedEffect
        while (isActive) {
            delay(LIVE_LOG_POLL_INTERVAL_MS)
            fetchFilteredLogs(silent = true)
        }
    }

    LogsViewerScreen(
        state = uiState,
        onSelectFile = { nextFile ->
            uiState = uiState.copy(selectedFile = nextFile, componentFilter = null)
        },
        onSelectLevel = { nextLevel ->
            uiState = uiState.copy(levelFilter = nextLevel)
        },
        onSelectComponent = { nextComp ->
            uiState = uiState.copy(componentFilter = nextComp)
        },
        onSearchChange = { nextQuery ->
            uiState = uiState.copy(searchQuery = nextQuery)
        },
        onToggleLiveFollow = { follow ->
            uiState = uiState.copy(liveFollow = follow)
        },
        onRefresh = { scope.launch { fetchFilteredLogs(silent = false) } },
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
