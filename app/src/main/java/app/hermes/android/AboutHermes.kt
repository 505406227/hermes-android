package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.ZipFile

private const val UPSTREAM_HERMES = "https://github.com/NousResearch/hermes-agent"
private const val NOUS_HOMEPAGE = "https://nousresearch.com/"

internal class ClientBuild(
    private val name: String,
    private val code: Long,
    private val debug: Boolean,
) {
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
        android: String,
        signedIn: Boolean,
        server: SettingsServerEntry?,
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
            append("站点检测　${health?.state?.label ?: "未检测"}")
            health?.checkedAt?.let { time ->
                val local = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())
                append("\n检测时间　${local.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))}")
            }
            append("\n")
            append(
                when {
                    selected == null -> "登录方式未检测"
                    selected.discoveryError != null -> "登录方式获取失败"
                    selected.discoveryPending -> "正在获取登录方式"
                    selected.authProviders.isEmpty() -> "未发现手机登录方式"
                    else -> "已获取登录方式"
                },
            )
        }
}

internal fun Context.versionInfo(): ClientBuild {
    val info = packageManager.getPackageInfo(packageName, 0)
    val debug = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    return ClientBuild(info.versionName.orEmpty(), PackageInfoCompat.getLongVersionCode(info), debug)
}

private fun Context.copyForUser(
    label: String,
    content: String,
) {
    val success =
        runCatching {
            val manager = checkNotNull(getSystemService(ClipboardManager::class.java))
            manager.setPrimaryClip(ClipData.newPlainText(label, content))
        }.isSuccess
    if (!success || Build.VERSION.SDK_INT < 33) {
        Toast.makeText(this, if (success) "已复制$label" else "未能复制$label", Toast.LENGTH_SHORT).show()
    }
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
                        name.startsWith("META-INF/") && name.substringAfterLast('/') in setOf("LICENSE.txt", "NOTICE.txt") ->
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
private fun LinkRow(
    title: String,
    url: String,
    index: Int = 0,
    count: Int = 1,
) {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    var failed by remember(url) { mutableStateOf(false) }
    ProfileSettingsRow("$title ↗", index = index, count = count, showChevron = false) {
        failed = runCatching { uriHandler.openUri(url) }.isFailure
    }
    if (failed) {
        ProfileSettingsRow("无法打开，点此复制链接", url) { context.copyForUser("链接", url) }
    }
}

@Composable
internal fun AboutHermes(
    onBack: () -> Unit,
    signedIn: Boolean = true,
    server: SettingsServerEntry? = null,
    check: (() -> Unit)? = null,
    onStorage: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val build = remember(ctx) { ctx.versionInfo() }
    val repository = stringResource(R.string.client_repository).takeIf { it.isNotBlank() }
    val diagnosticsTitle = if (repository == null) "诊断信息" else "诊断与反馈"
    val diagnosticActions = if (repository == null) 2 else 3
    var page by rememberSaveable { mutableStateOf("") }
    val back = { page = "" }
    when (page) {
        "diagnostics" -> {
            val summary = build.diagnostics(Build.VERSION.RELEASE, signedIn, server)
            val export = rememberDiagnosticExport(summary)
            ProfileSettingsLayout(diagnosticsTitle, back) {
                SettingsSectionHeader("诊断摘要")
                SelectionContainer { Text(summary) }
                if (signedIn && check != null) {
                    ProfileSettingsRow(
                        "重新检测",
                        "检查站点状态和登录方式，不发送聊天消息",
                        enabled = server?.health?.state != ServerHealthState.CHECKING,
                        onClick = check,
                    )
                }
                SettingsSegmentedGroup {
                    ProfileSettingsRow("复制诊断摘要", index = 0, count = diagnosticActions) {
                        ctx.copyForUser("诊断摘要", summary)
                    }
                    ProfileSettingsRow("导出诊断日志", index = 1, count = diagnosticActions, showChevron = false, onClick = export)
                    if (repository != null) LinkRow("反馈问题", "$repository/issues", 2, 3)
                }
                if (repository != null) {
                    Text(
                        "日志含诊断摘要和更新记录，不含聊天内容或密钥。只保存到你选择的位置。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        "privacy" ->
            ProfileSettingsLayout("隐私与数据", back) {
                SettingsSectionHeader("会发送什么")
                Text("远端会收到你发送的消息、附件、引用和已启用的提示词。登录信息交给所选站点或登录服务。")
                Text("本机会话保存在手机上，消息和上下文发给所选模型服务。密钥由 Android Keystore 保护。卸载应用会删除本机会话和模型配置。")
                Text("默认手动检查更新。打开自动更新后，应用会向 GitHub 检查版本，在不计费网络下载，安装前由你确认。")
                Text("生成的网页和 SVG 在本机预览。点播放才会运行网页脚本。打开网址后，浏览器会连接相应网站。")
                Text("启用设备信息、语音服务或自动化后，可能按你的设置发送设备信息、音频、朗读文字或授权的页面内容。")
                SettingsSectionHeader("本机留存")
                Text("本机会保存登录凭据和偏好，并保留消息预览、搜索记录、阅读位置、草稿、待发内容和部分附件。")
                Text("本机最多保留 32 条更新成功记录和 32 条失败记录。诊断日志由你选择是否导出。")
                Text("导出文件和主动保存的副本由你管理。个人配置文件含模板原文，请妥善保存。")
                SettingsSectionHeader("权限和清理")
                Text("可在系统设置撤销相机、照片、麦克风、定位等权限。在自动化中检查共享和设备协助，停止使用前先确认登记状态。")
                Text("清理本机缓存不会删除服务器记录。移除账号前请先检查草稿、队列和需要保留的内容。")
                if (onStorage != null) ProfileSettingsRow("数据与存储", onClick = onStorage)
            }
        "notices" -> NoticesScreen(back)
        else ->
            ProfileSettingsLayout("关于 Hermes", onBack) {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    LauncherArtwork(72.dp)
                    Text("Hermes Android", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "个人自用 · AI 辅助创作 · 非官方客户端",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                ProfileSettingsRow("应用版本", build.version, showChevron = false) {
                    ctx.copyForUser("版本", build.version)
                }
                SettingsSegmentedGroup {
                    if (repository == null) {
                        LinkRow("Nous Research 官网", NOUS_HOMEPAGE)
                    } else {
                        LinkRow("项目主页", repository, 0, 3)
                        LinkRow("Nous Research 官网", NOUS_HOMEPAGE, 1, 3)
                        val updates = rememberAppUpdates()
                        if (updates == null) LinkRow("查看更新", "$repository/releases/latest", 2, 3)
                        else AppUpdateEntry(updates, home = false)
                    }
                }
                SettingsSegmentedGroup {
                    ProfileSettingsRow(diagnosticsTitle, index = 0, count = 3) { page = "diagnostics" }
                    ProfileSettingsRow("隐私与数据", index = 1, count = 3) { page = "privacy" }
                    ProfileSettingsRow("开源许可与素材来源", index = 2, count = 3) { page = "notices" }
                }
            }
    }
}

@Composable
private fun NoticesScreen(onBack: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val notices by produceState<List<Notice>?>(null, app) {
        value = withContext(Dispatchers.IO) { runCatching { packagedNotices(app) }.getOrDefault(emptyList()) }
    }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var browserNotices by remember { mutableStateOf(false) }
    if (browserNotices) BrowserDialog(BROWSER_NOTICES) { browserNotices = false }
    ProfileSettingsLayout("开源许可与素材来源", onBack) {
        Text("本客户端是个人项目，与 Nous Research 及 Hermes Agent 项目无隶属关系，未获其背书。")
        LinkRow("Hermes Agent 上游项目", UPSTREAM_HERMES)
        ProfileSettingsRow("浏览器组件声明", "GeckoView") { browserNotices = true }
        LinkRow("浏览器源码", "https://archive.mozilla.org/pub/firefox/releases/162.0/source/")
        SettingsSectionHeader("随安装包提供的声明")
        val current = notices
        when {
            current == null -> Text("正在读取…")
            current.isEmpty() -> Text("未能读取安装包中的许可文件")
            else ->
                current.forEach { notice ->
                    val open = expanded == notice.modules
                    ProfileSettingsRow(
                        notice.modules,
                        if (open) "收起" else "查看声明",
                        showChevron = false,
                    ) { expanded = if (open) null else notice.modules }
                    if (open) SelectionContainer { Text(notice.body, style = MaterialTheme.typography.bodySmall) }
                }
        }
    }
}

/** The system picker is the only destination. The app never attaches logs to a feedback URL. */
@Composable
internal fun rememberDiagnosticExport(summary: String? = null, updates: AppUpdates? = rememberAppUpdates()): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val base = summary ?: remember(context) {
        "Hermes Android  ${context.versionInfo().version}\nAndroid ${Build.VERSION.RELEASE.substringBefore('.').toIntOrNull() ?: "未知"}"
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val status = try {
                withContext(Dispatchers.IO) {
                    val log = AndroidUpdates.journal(context).report()
                    val mode = updates?.automatic?.value?.let { if (it) "自动" else "手动" } ?: "不可用"
                    val content = "$base\nAPI ${Build.VERSION.SDK_INT}\n应用更新　$mode\n\n更新记录（UTC）\n$log\n"
                    context.contentResolver.writeSettingsDocument(uri, content)
                }
                "诊断日志已保存"
            } catch (stop: CancellationException) {
                throw stop
            } catch (_: Exception) {
                "未能保存，请重新选择位置"
            }
            Toast.makeText(context, status, Toast.LENGTH_SHORT).show()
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
