package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Resources
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesShimmerList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.ZipFile

private const val UPSTREAM_HERMES = "https://github.com/NousResearch/hermes-agent"
private const val NOUS_HOMEPAGE = "https://nousresearch.com/"
private const val ML_KIT_TERMS = "https://developers.google.com/ml-kit/terms"
private const val FIREFOX_SOURCE = "https://archive.mozilla.org/pub/firefox/releases/162.0.2/source/"

internal const val SHARED_OFFLINE_LINKS_NOTICE = "手机已离线，外部网页可先复制链接。"

internal fun shouldShareOfflineLinkNotice(issue: ServiceIssue?): Boolean = issue == ServiceIssue.OFFLINE

internal data class ExternalAboutLink(
    val title: String,
    val copyLabel: String,
    val url: String,
)

internal fun aboutExternalLinks(
    repository: String,
    includeLatestRelease: Boolean = true,
): List<ExternalAboutLink> =
    buildList {
        add(ExternalAboutLink("查看 Hermes Agent 源码", "复制 Hermes Agent 源码链接", UPSTREAM_HERMES))
        add(ExternalAboutLink("Nous Research 官网", "复制 Nous Research 官网链接", NOUS_HOMEPAGE))
        add(ExternalAboutLink("Hermes Android 仓库", "复制 Hermes Android 仓库链接", repository))
        if (includeLatestRelease) {
            add(ExternalAboutLink("查看 Hermes Android 最新版本", "复制 Hermes Android 最新版本链接", "$repository/releases/latest"))
        }
        add(ExternalAboutLink("反馈问题", "复制反馈问题链接", "$repository/issues"))
        add(ExternalAboutLink("文字识别与隐私", "复制文字识别与隐私链接", ML_KIT_TERMS))
        add(ExternalAboutLink("浏览器源码", "复制浏览器源码链接", FIREFOX_SOURCE))
    }

internal const val DIAGNOSTIC_EXPORT_NOTICE =
    "文件包含诊断信息和应用更新记录。选择云端位置时，文件服务可能会同步这些内容。要保存在手机上，请选本机位置。"

// Only for a remote gateway. A LAN can work without public Internet validation.
internal fun remoteDiagnosticHint(
    route: NetworkEnvironment,
    originKey: String? = null,
): String? {
    if (!route.disconnected) return null
    // A configured loopback server uses the same /api/status check without a phone route.
    val server = originKey?.let { (parseDashboardServer(it) as? DashboardServerInput.Valid)?.server }
    if (server?.networkPath == ServicePath.LOOPBACK) return null
    return if (route.blocked) {
        "系统已限制应用联网。解除限制后再检查。"
    } else {
        "手机未连接网络。连接服务器所在的网络后再检查。"
    }
}

private fun diagnosticProblem(
    resources: Resources,
    issue: ServiceIssue,
): String = if (issue == ServiceIssue.OFFLINE) "上次检查时网络不可用。请检查联网设置。" else connectionProblem(resources, issue)

internal class ClientBuild(
    private val name: String,
    private val code: Long,
    private val debug: Boolean,
) {
    val displayVersion: String
        get() = if (debug || name.contains("-preview")) version else "$name（$code）"

    val version: String
        get() {
            val kind =
                when {
                    debug -> "Debug"
                    name.contains("-preview") -> "预览"
                    else -> "正式构建"
                }
            return "$name（$code） · $kind"
        }

    fun diagnostics(
        resources: Resources,
        android: String,
        signedIn: Boolean,
        server: SettingsServerEntry?,
        now: Long = System.nanoTime() / 1_000_000L,
    ): String =
        buildString {
            appendLine("Hermes Android  $version")
            appendLine("Android ${android.substringBefore('.').toIntOrNull() ?: "未知"}")
            if (!signedIn) {
                append("未登录")
                return@buildString
            }
            val selected = server?.takeIf { it.isCurrent }
            val health = selected?.health?.takeIf { it.originKey == selected.originKey }
            if (selected?.isLocal == true) {
                appendLine("本机运行　${if (health?.state == ServerHealthState.HEALTHY) "运行中" else "状态未知"}")
                append("本机运行无需服务器登录。")
                return@buildString
            }
            val check = selected?.healthCheck ?: ServerCheck()
            val checking = check.checking || health?.state == ServerHealthState.CHECKING
            val previous =
                (checking || check.issue != null) &&
                    health != null &&
                    (
                        health.checkedAt != null ||
                            health.state in
                            setOf(
                                ServerHealthState.HEALTHY,
                                ServerHealthState.DEGRADED,
                                ServerHealthState.GATEWAY_STOPPED,
                            )
                    )
            if (previous || (!checking && check.issue == null)) {
                append(if (previous) "上次站点检测　" else "站点检测　")
                appendLine(health?.state?.label ?: "未检测")
                health?.checkedAt?.let { time ->
                    val local = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())
                    appendLine("检测时间　${local.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))}")
                }
            }
            when {
                checking -> appendLine("正在检查连接")
                check.issue != null -> {
                    appendLine("本次检查　${diagnosticProblem(resources, check.issue)}")
                    serverRetryHint(resources, check.retryAtMs, now)?.let { appendLine("连接检查　$it") }
                }
            }

            // Only project known, public states. Never include raw server errors or provider names.
            val login = selected?.loginCheck ?: ServerCheck()
            val pending = selected?.discoveryPending == true || login.checking
            val failed = login.issue != null || selected?.discoveryError != null
            val knownProviders = !selected?.authProviders.isNullOrEmpty()
            if ((pending || failed) && knownProviders) appendLine("上次已获取登录方式")
            when {
                pending -> append("正在获取登录方式")
                failed -> {
                    append("登录方式获取失败")
                    login.issue?.let { append("　${diagnosticProblem(resources, it)}") }
                    serverRetryHint(resources, login.retryAtMs, now)?.let { append("\n登录方式　$it") }
                }
                knownProviders -> append("已获取登录方式")
                selected?.discoveryChecked == true -> append("未发现手机登录方式")
                else -> append("登录方式未检测")
            }
        }
}

internal fun Context.versionInfo(): ClientBuild {
    val info = packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
    val debug = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    return ClientBuild(info.versionName.orEmpty(), info.longVersionCode, debug)
}

internal fun Context.copyForUser(
    label: String,
    content: String,
) {
    val success =
        runCatching {
            val manager = checkNotNull(getSystemService(ClipboardManager::class.java))
            manager.setPrimaryClip(ClipData.newPlainText(label, content))
        }.isSuccess
    if (!success) Toast.makeText(this, "未能复制$label", Toast.LENGTH_SHORT).show()
}

private class Notice(
    val modules: String,
    val body: String,
)

private fun packagedNotices(context: Context): List<Notice> {
    val entries = linkedMapOf<String, MutableList<String>>()
    val app = context.applicationInfo
    for (path in listOf(app.sourceDir) + app.splitSourceDirs.orEmpty()) {
        ZipFile(path).use { apk ->
            for (file in apk.entries().asSequence()) {
                if (file.isDirectory) continue
                val name = file.name
                val label =
                    when {
                        (name.startsWith("assets/licenses/") || name.startsWith("assets/notices/")) && name.endsWith(".txt") ->
                            name.substringAfterLast('/').removeSuffix(".txt")
                        name.startsWith("META-INF/") &&
                            name.substringAfterLast('/') in setOf("LICENSE.txt", "NOTICE.txt", "LICENSE", "NOTICE") ->
                            name.substringAfter('/').substringBeforeLast('/').replace('/', ':')
                        else -> continue
                    }
                val content =
                    apk
                        .getInputStream(file)
                        .bufferedReader()
                        .use { it.readText() }
                        .trim()
                if (content.isNotEmpty()) entries.getOrPut(content) { mutableListOf() }.add(label)
            }
        }
    }
    return entries.map { (text, modules) -> Notice(modules.distinct().sorted().joinToString(" · "), text) }
}

@Composable
private fun rememberLinksOffline(links: ProjectLinks): Boolean {
    val target = remember { projectLinkTarget(UPSTREAM_HERMES) }
    return shouldShareOfflineLinkNotice(rememberServiceState(links.services, target).issue)
}

@Composable
private fun OfflineLinksNotice(modifier: Modifier = Modifier) {
    Text(
        SHARED_OFFLINE_LINKS_NOTICE,
        modifier = modifier.fillMaxWidth().testTag("offline-links-notice"),
        color = HermesDesign.colors.onSurfaceVariant,
        style = HermesDesign.typography.bodyMedium,
    )
}

@Composable
private fun LinkRow(
    title: String,
    copyLabel: String,
    url: String,
    links: ProjectLinks,
) {
    val ctx = LocalContext.current
    val target = remember(url) { projectLinkTarget(url) }
    val state = rememberServiceState(links.services, target)
    if (shouldShareOfflineLinkNotice(state.issue)) {
        ProjectAction(
            copyLabel,
            HermesIcon.Copy,
            actionLabel = copyLabel,
        ) { ctx.copyForUser(title, url) }
    } else {
        PublicPageLink(title, url, links, state)
    }
}

@Composable
private fun FeedbackLink(
    repository: String,
    links: ProjectLinks,
    showOfflineNotice: Boolean = true,
) {
    if (showOfflineNotice && rememberLinksOffline(links)) {
        OfflineLinksNotice()
    }
    Text(
        "GitHub 上的问题公开可见。请先移除密钥、账号信息和私人内容。",
        color = HermesDesign.colors.onSurfaceVariant,
        style = HermesDesign.typography.bodyMedium,
    )
    LinkRow("反馈问题", "复制反馈问题链接", "$repository/issues", links)
}

@Composable
internal fun AboutHermes(
    onBack: () -> Unit,
    signedIn: Boolean = true,
    server: SettingsServerEntry? = null,
    check: (() -> Unit)? = null,
    onStorage: (() -> Unit)? = null,
    links: ProjectLinks = rememberProjectLinks(),
) {
    val ctx = LocalContext.current
    val resources = LocalResources.current
    val build = remember(ctx) { ctx.versionInfo() }
    val repository = stringResource(R.string.client_repository)
    val scroll = rememberScrollState()
    var page by rememberSaveable { mutableStateOf("") }
    val back = { page = "" }
    BackHandler(onBack = if (page.isEmpty()) onBack else back)
    when (page) {
        "diagnostics" -> {
            val current = server?.takeIf { signedIn && it.isCurrent }
            val remote = current?.takeUnless { it.isLocal }
            val healthWait = rememberServerRetryHint(remote?.healthCheck?.retryAtMs)
            val loginWait = rememberServerRetryHint(remote?.loginCheck?.retryAtMs)
            val summary =
                remember(build, resources, signedIn, current, healthWait, loginWait) {
                    build.diagnostics(resources, Build.VERSION.RELEASE, signedIn, current)
                }
            val export = rememberDiagnosticExport(summary)
            ProfileSettingsLayout("诊断信息", back) {
                val diagShape = RoundedCornerShape(16.dp)
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(diagShape)
                        .background(HermesDesign.colors.surfaceContainerLow, diagShape)
                        .padding(14.dp),
                ) {
                    SelectionContainer {
                        Text(summary, style = HermesDesign.typography.bodyMedium)
                    }
                }
                if (remote != null && check != null) {
                    val hint = remoteDiagnosticHint(rememberDeviceNetwork(), remote.originKey)
                    val busy = remote.healthCheck.checking || remote.health?.state == ServerHealthState.CHECKING
                    ProfileSettingsRow(
                        "重新检查连接",
                        showChevron = false,
                        enabled = hint == null && !busy && healthWait == null,
                        onClick = check,
                    )
                    if (hint != null) {
                        SettingsNoticeCard(hint, tone = HermesBadgeTone.Warning)
                    }
                }
                SettingsSegmentedGroup {
                    ProfileSettingsRow("复制诊断信息", index = 0, count = 2, showChevron = false) {
                        ctx.copyForUser("诊断信息", summary)
                    }
                    ProfileSettingsRow("导出诊断信息", index = 1, count = 2, showChevron = false, onClick = export)
                }
                Text(
                    DIAGNOSTIC_EXPORT_NOTICE,
                    style = HermesDesign.typography.bodySmall,
                    color = HermesDesign.colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                FeedbackLink(repository, links)
            }
        }
        "privacy" ->
            ProfileSettingsLayout("隐私与数据", back) {
                SettingsSectionHeader("会发送什么")
                Text("使用远端时，消息、附件、引用和提示词会发给所选服务器。登录信息交给所选站点或登录服务。")
                Text("使用本机时，会话保存在手机上，消息和上下文发给所选模型服务。密钥由系统加密保护。卸载会删除本机会话和模型配置。")
                Text("显示官方应用链接时，手机可能向 Google Play 检查页面是否可用。检查不附带账号、设备标识或聊天内容。")
                Text(UPDATE_DOWNLOAD_POLICY)
                Text("生成的网页和 SVG 在手机上预览。播放网页时会运行脚本，打开网址会连接相应网站。")
                Text("设备信息、录音和朗读内容按你的设置与授权发送。")
                Text("悬浮气泡里的消息发回原会话。允许操作手机后，所选 Bot 可按需获取授权应用的前台文字和画面。")
                Text("机内文字识别在手机上完成。Google ML Kit 会收集使用和性能数据。")
                SettingsSectionHeader("本机留存")
                Text("本机会保存登录凭据和偏好，并保留消息预览、搜索记录、阅读位置、草稿、待发内容和部分附件。")
                Text("本机最多保留 32 条更新成功记录和 32 条失败记录。诊断日志由你选择是否导出。")
                Text("导出文件和主动保存的副本由你管理。个人配置文件含模板原文，请妥善保存。")
                SettingsSectionHeader("权限和清理")
                Text("相机、照片、麦克风和位置权限可在系统设置撤销。停用前，请先在「自动化」撤销共享。")
                Text("清理本机缓存不会删除服务器记录。移除账号前请先检查草稿、队列和需要保留的内容。")
                if (onStorage != null) ProfileSettingsRow("数据与存储", onClick = onStorage)
            }
        "notices" -> NoticesScreen(back, links)
        else ->
            ProfileSettingsLayout("关于 Hermes", onBack, scrollState = scroll) {
                val space = HermesDesign.dimens.spacing
                val colors = HermesDesign.colors
                val styles = HermesDesign.typography
                val updates = rememberAppUpdates()
                val linksOffline = rememberLinksOffline(links)
                val cardShape = RoundedCornerShape(16.dp)
                Column(
                    Modifier
                        .align(Alignment.CenterHorizontally)
                        .widthIn(max = 560.dp)
                        .fillMaxWidth()
                        .padding(vertical = space.sm),
                    verticalArrangement = Arrangement.spacedBy(space.lg),
                ) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(cardShape)
                            .background(colors.surfaceContainerLow, cardShape)
                            .padding(space.lg),
                        verticalArrangement = Arrangement.spacedBy(space.sm),
                    ) {
                        ProjectIdentity()
                        Text("独立开发 · AI 辅助创作", color = colors.onSurfaceVariant, style = styles.bodyMedium)
                        ProjectAction(
                            "版本 ${build.displayVersion}",
                            HermesIcon.Copy,
                            Modifier.testTag("copy-app-version"),
                            actionLabel = "复制版本",
                        ) { ctx.copyForUser("版本", build.displayVersion) }
                        Text(
                            "Hermes Android 是基于 Hermes Agent 独立开发的非官方 Android 客户端。它并非基于官方移动客户端修改或二次开发。",
                            color = colors.onSurfaceVariant,
                            style = styles.bodyMedium,
                        )
                        Text(
                            "本项目与 Nous Research 无隶属关系，未获其背书。两个客户端各自独立发展。",
                            color = colors.onSurfaceVariant,
                            style = styles.bodyMedium,
                        )
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(cardShape)
                            .background(colors.surfaceContainerLow, cardShape)
                            .padding(space.lg),
                    ) {
                        ProjectStory()
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .testTag("about-official-mobile")
                            .clip(cardShape)
                            .background(colors.surfaceContainerLow, cardShape)
                            .padding(space.lg),
                        verticalArrangement = Arrangement.spacedBy(space.sm),
                    ) {
                        ProjectHeading("官方移动客户端")
                        Text(
                            "${OfficialHermesPlay.TITLE} 是 ${OfficialHermesPlay.DEVELOPER} 发布的官方移动应用。",
                            style = styles.bodyLarge,
                        )
                        OfficialMobileLink(links)
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(cardShape)
                            .background(colors.surfaceContainerLow, cardShape)
                            .padding(space.lg),
                        verticalArrangement = Arrangement.spacedBy(space.sm),
                    ) {
                        if (linksOffline) {
                            OfflineLinksNotice(Modifier.padding(bottom = space.xs))
                        }
                        ProjectHeading("上游项目")
                        Text("Hermes Agent 由 Nous Research 和项目贡献者共同开发。", style = styles.bodyLarge)
                        Text(
                            "Hermes Agent · MIT 许可\nCopyright (c) 2025 Nous Research",
                            color = colors.onSurfaceVariant,
                            style = styles.bodyMedium,
                        )
                        LinkRow("查看 Hermes Agent 源码", "复制 Hermes Agent 源码链接", UPSTREAM_HERMES, links)
                        LinkRow("Nous Research 官网", "复制 Nous Research 官网链接", NOUS_HOMEPAGE, links)
                        ProjectAction("许可、版权与第三方声明", HermesIcon.ChevronRight) { page = "notices" }
                        HorizontalDivider(
                            color = colors.outlineVariant.copy(alpha = 0.45f),
                            modifier = Modifier.padding(vertical = space.xs),
                        )
                        ProjectHeading("当前项目")
                        Text("从连接网关开始，Hermes Android 逐渐支持了本机运行、远程连接和手机操作。", style = styles.bodyLarge)
                        LinkRow("Hermes Android 仓库", "复制 Hermes Android 仓库链接", repository, links)
                        if (updates == null) {
                            LinkRow("查看 Hermes Android 最新版本", "复制 Hermes Android 最新版本链接", "$repository/releases/latest", links)
                        }
                        FeedbackLink(repository, links, showOfflineNotice = false)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(space.sm)) {
                        SettingsSectionHeader("隐私与维护")
                        val count = if (updates == null) 2 else 3
                        SettingsSegmentedGroup {
                            ProfileSettingsRow("隐私与数据", index = 0, count = count) { page = "privacy" }
                            ProfileSettingsRow("诊断信息", index = 1, count = count) { page = "diagnostics" }
                            if (updates != null) AppUpdateEntry(updates, home = false)
                        }
                    }
                }
            }
    }
}

@Composable
private fun ProjectStory() {
    val space = HermesDesign.dimens.spacing
    val text = HermesDesign.textStyles.messageBody
    val emphasis = text.copy(fontWeight = FontWeight.Medium)
    val colors = HermesDesign.colors
    Column(
        Modifier.fillMaxWidth().testTag("project-story"),
        verticalArrangement = Arrangement.spacedBy(space.md),
    ) {
        ProjectMark()
        ProjectHeading("项目缘起")
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(space.messageGap)) {
                Text("最初，我只是想在手机上使用自己的 Hermes Agent。", style = emphasis)
                Text("那时，Hermes 还没有官方移动客户端。于是，我开始为自己开发一个能够连接 Hermes 网关的 Android 应用。", style = text)
                Text("在这个应用的开发过程中，Hermes 也迎来了官方移动客户端。", style = text)
                Text("而这个最初只是为了满足个人需求的小项目，也逐渐有了自己的样子。", style = text)
                Text("感谢 Nous Research，以及每一位为 Hermes Agent 付出努力的开发者。", style = text)
                Text("也感谢你愿意尝试这个应用。", style = emphasis, color = colors.primary)
            }
        }
    }
}

@Composable
private fun NoticesScreen(
    onBack: () -> Unit,
    links: ProjectLinks,
) {
    val app = LocalContext.current.applicationContext
    var attempt by remember { mutableIntStateOf(0) }
    val notices by produceState<List<Notice>?>(null, app, attempt) {
        value = null
        value =
            withContext(Dispatchers.IO) {
                try {
                    packagedNotices(app)
                } catch (stop: CancellationException) {
                    throw stop
                } catch (_: Exception) {
                    emptyList()
                }
            }
    }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var browserNotices by remember { mutableStateOf(false) }
    if (browserNotices) BrowserDialog(BROWSER_NOTICES) { browserNotices = false }
    ProfileSettingsLayout("许可、版权与第三方声明", onBack) {
        Text("本机运行环境和应用图标使用 Hermes Agent 项目的代码或图稿。各项许可只适用于对应组件。")
        Text("Hermes Agent · MIT 许可\nCopyright (c) 2025 Nous Research")
        if (rememberLinksOffline(links)) {
            OfflineLinksNotice()
        }
        LinkRow("查看 Hermes Agent 源码", "复制 Hermes Agent 源码链接", UPSTREAM_HERMES, links)
        ProfileSettingsRow("浏览器组件声明", "GeckoView") { browserNotices = true }
        LinkRow("文字识别与隐私", "复制文字识别与隐私链接", ML_KIT_TERMS, links)
        LinkRow("浏览器源码", "复制浏览器源码链接", FIREFOX_SOURCE, links)
        SettingsSectionHeader("随安装包提供的声明")
        val current = notices
        when {
            current == null -> HermesShimmerList(count = 5, lines = 2)
            current.isEmpty() -> {
                Text("许可文件未能加载。")
                ProjectAction("重新读取", HermesIcon.Refresh) { attempt++ }
            }
            else ->
                SettingsSegmentedGroup {
                    current.forEachIndexed { index, notice ->
                        val open = expanded == notice.modules
                        val displayTitle = formatNoticeDisplayTitle(notice.modules)
                        ProfileSettingsRow(
                            title = displayTitle,
                            value = if (displayTitle != notice.modules) notice.modules else "",
                            index = index,
                            count = current.size,
                            showChevron = !open,
                        ) { expanded = if (open) null else notice.modules }
                        if (open) {
                            val bodyShape = RoundedCornerShape(14.dp)
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(bodyShape)
                                    .background(HermesDesign.colors.surfaceContainerLow, bodyShape)
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                SelectionContainer {
                                    Text(notice.body, style = HermesDesign.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
        }
    }
}

internal fun formatNoticeDisplayTitle(rawModules: String): String {
    val parts = rawModules.split(" · ").map(String::trim).filter(String::isNotEmpty)
    if (parts.isEmpty()) return rawModules
    val mapped =
        parts.map { part ->
            when {
                part == "hermes-android" -> "Hermes Android"
                part == "hermes-agent" || part == "Hermes" -> "Hermes Agent"
                part.startsWith("google-mobile-") -> "Google 移动组件声明"
                part == "public-suffix-list-mpl-2.0" -> "Public Suffix List (MPL-2.0)"
                part == "commonmark-source" -> "CommonMark 源码许可"
                part.startsWith("androidx.") -> part.removePrefix("androidx.")
                else -> part
            }
        }
    val distinct = mapped.distinct()
    return if (distinct.size == 1 && parts.size > 1) {
        "${distinct.first()}（${parts.size} 项）"
    } else {
        distinct.joinToString(" · ")
    }
}

/** The system picker is the only destination. The app never attaches logs to a feedback URL. */
@Composable
internal fun rememberDiagnosticExport(
    summary: String? = null,
    updates: AppUpdates? = rememberAppUpdates(),
): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val base =
        summary ?: remember(context) {
            "Hermes Android  ${context.versionInfo().version}\nAndroid ${Build.VERSION.RELEASE
                .substringBefore('.')
                .toIntOrNull() ?: "未知"}"
        }
    val save =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val log = AndroidUpdates.journal(context).report()
                        val mode = updates?.automatic?.value?.let { if (it) "自动" else "手动" } ?: "不可用"
                        val content = "$base\nAPI ${Build.VERSION.SDK_INT}\n应用更新　$mode\n\n更新记录（UTC）\n$log\n"
                        context.contentResolver.writeSettingsDocument(uri, content)
                    }
                } catch (stop: CancellationException) {
                    throw stop
                } catch (_: Exception) {
                    Toast.makeText(context, "未能保存，请重新选择位置", Toast.LENGTH_SHORT).show()
                }
            }
        }
    return {
        try {
            save.launch("Hermes-${BuildConfig.VERSION_CODE}-${System.currentTimeMillis()}.txt")
        } catch (_: RuntimeException) {
            Toast.makeText(context, "无法打开文件选择器", Toast.LENGTH_SHORT).show()
        }
    }
}
