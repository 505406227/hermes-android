package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesBannerAction
import app.hermes.android.designsystem.HermesEmptyState
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesShimmerList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

/** Foreground only. Keep scroll anchors while descending, without persisting file text. */
internal class ProjectBrowser(
    val record: ProjectRecord,
    val grant: Long,
    val authentication: Long,
) {
    var showing by mutableStateOf(false)
        private set
    var current by mutableStateOf(ProjectPath.root(record, requireNotNull(record.primary)))
        private set
    private val positions = mutableMapOf<String, LazyListState>()

    fun position() = positions.getOrPut(current.path) { LazyListState() }

    fun tab(files: Boolean) {
        showing = files
        if (!files && !current.directory) back()
    }

    fun back(): Boolean {
        if (!showing) return false
        val parent = current.parent ?: return false
        positions.remove(current.path)
        current = parent
        return true
    }

    fun select(folder: ProjectFolder) {
        positions.clear()
        current = ProjectPath.root(record, folder)
    }

    fun enter(child: ProjectPath) {
        if (child.parent === current && showing) current = child
    }
}

@Composable
internal fun ProjectFilePane(
    browser: ProjectBrowser,
    access: ProjectSessionAccess,
    onUnauthorized: () -> Unit,
    ownerLabel: String? = null,
) {
    val path = browser.current
    val scheme = MaterialTheme.colorScheme
    val position = remember(browser, path) { browser.position() }
    var open by remember(path) { mutableStateOf(false) }
    var revision by remember(path) { mutableIntStateOf(0) }
    var loading by remember(path) { mutableStateOf(true) }
    var error by remember(path) { mutableStateOf("") }
    var content by remember(path) { mutableStateOf<ProjectContent?>(null) }
    LaunchedEffect(path, revision) {
        loading = true
        error = ""
        val start = revision
        try {
            val next = access.files(path, browser.grant, browser.authentication)
            coroutineContext.ensureActive()
            if (browser.current === path && browser.showing && start == revision) content = next
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            if (browser.current !== path || !browser.showing || start != revision) return@LaunchedEffect
            val code = (e as? ApiException)?.httpCode
            val denied = code == 403 || e is NativeGatewayRpcException && e.code == 4003
            if (denied || code == 401 || code == 404 || code == 409 || e !is ApiException || !e.retryable) content = null
            error =
                when {
                    code == 401 -> {
                        onUnauthorized()
                        ""
                    }
                    denied -> "已无法读取此目录或文件"
                    code == 409 -> "项目目录或服务已变化，请返回项目核对"
                    code == 404 || code == 405 || code == 501 -> "文件不存在或此 Bot 未提供文件浏览"
                    code == 413 -> "文件过大，暂时无法预览"
                    e is ApiException -> "暂时无法打开，请重试"
                    else -> "暂时无法打开，请重试"
                }
        } finally {
            if (start == revision) loading = false
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "Bot · ${ownerLabel?.takeIf(String::isNotBlank) ?: path.project.profile}",
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.primary,
                )
                Text(path.path, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            }
            if (path.project.folders.size > 1) {
                Box {
                    IconButton(onClick = { open = true }) {
                        AppIcon(AppIconName.ChevronDown, contentDescription = "更换项目目录")
                    }
                    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                        for (folder in path.project.folders) {
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        val label = listOfNotNull(folder.label.takeIf { it.isNotEmpty() }, "主目录".takeIf { folder.primary })
                                        if (label.isNotEmpty()) Text(label.joinToString(" · "), color = scheme.primary)
                                        Text(folder.path)
                                    }
                                },
                                onClick = {
                                    open = false
                                    browser.select(folder)
                                },
                            )
                        }
                    }
                }
            }
        }
        if (content == null) {
            if (loading) {
                HermesShimmerList(count = 5, lines = 1, modifier = Modifier.padding(top = 8.dp))
            } else if (error.isNotEmpty()) {
                HermesEmptyState(
                    icon = HermesIcon.Folder,
                    title = "暂时无法打开",
                    description = error,
                    primaryAction = HermesBannerAction(label = "重试", onClick = { revision++ }),
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        }
        RefreshableContent(loading, { revision++ }, Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                when (val loaded = content) {
                    is ProjectContent.Listing -> {
                        if (path.parent != null) TextButton(onClick = { browser.back() }) { Text("上一级目录") }
                        if (loaded.items.isEmpty()) {
                            HermesEmptyState(
                                icon = HermesIcon.Folder,
                                title = "暂无文件",
                                description = "当前目录下没有可显示的文件",
                                modifier = Modifier.padding(top = 8.dp),
                            )
                        }
                        LazyColumn(
                            Modifier.fillMaxSize(),
                            state = position,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(loaded.items, key = { it.path }) { entry ->
                                val subtitle =
                                    when {
                                        entry.directory -> "目录"
                                        entry.instructions -> "目录指令"
                                        else -> ""
                                    }
                                ProfileSettingsRow(entry.name, subtitle) { browser.enter(entry) }
                            }
                        }
                    }
                    is ProjectContent.Text -> {
                        if (loaded.truncated) Text("仅显示文件开头 · 共 ${loaded.byteSize} 字节", style = MaterialTheme.typography.bodySmall)
                        if (loaded.body.isEmpty()) Text("空文件")
                        val sections = remember(loaded) { projectTextChunks(loaded.body) }
                        SelectionContainer {
                            LazyColumn(Modifier.fillMaxSize(), state = position) {
                                items(sections) { chunk ->
                                    Text(
                                        text = chunk,
                                        color = scheme.onSurface,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                            }
                        }
                    }
                    is ProjectContent.Binary -> {
                        Text(
                            text = "${loaded.name} · ${loaded.mimeType.ifBlank { "二进制文件" }} · ${formatArtifactSize(loaded.byteSize)}",
                            color = scheme.onSurface,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = "此文件为非纯文本，请在工作区文件浏览器中下载或打开。",
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    null -> Unit
                }
            }
        }
    }
}

/** Limit the layout cost of long previews. Break at a newline when possible, never inside a UTF-16 pair. */
internal fun projectTextChunks(body: String): List<String> =
    buildList {
        var offset = 0
        while (offset < body.length) {
            var end = minOf(offset + 4096, body.length)
            if (end < body.length) {
                val split = body.lastIndexOf('\n', end - 1)
                if (split >= offset + 2048) end = split + 1
                if (body[end - 1].isHighSurrogate()) end--
            }
            add(body.substring(offset, end))
            offset = end
        }
    }
