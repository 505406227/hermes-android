package app.hermes.android

import android.view.WindowManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.gateway.PublicLinks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneMcpPage(
    manager: PhoneMcp,
    directory: PhoneMcpDirectory,
    adding: Boolean,
    initialServer: String? = null,
    close: () -> Unit,
) {
    SelfAppControlGuard.ProtectScreen()
    val scope = rememberCoroutineScope()
    val rows = directory.rows
    val busy = directory.changing
    var selected by remember(manager) { mutableStateOf<PhoneServer?>(null) }
    var failed by remember(manager, selected, adding) { mutableStateOf(false) }
    var targetChanged by remember(manager) { mutableStateOf(false) }
    var confirm by remember(manager) { mutableStateOf(false) }
    var tools by remember(manager) { mutableStateOf<List<String>?>(null) }

    var toolsFailed by remember(manager) { mutableStateOf(false) }
    var toolRevision by remember(manager) { mutableStateOf(0) }

    fun refresh() {
        scope.launch {
            directory.refresh(force = true)
            if (!directory.failed) {
                failed = false
                targetChanged = false
                if (selected?.let { it !in directory.rows.orEmpty() } == true) selected = null
            }
        }
    }

    fun change(
        project: (List<PhoneServer>) -> List<PhoneServer>,
        work: suspend () -> Unit,
    ) {
        if (directory.changing || directory.needsCheck) return
        failed = false
        scope.launch {
            if (directory.change(project, work)) {
                selected = null
                close()
            } else {
                failed = true
            }
        }
    }

    LaunchedEffect(rows, busy) {
        if (!busy && selected?.let { it !in rows.orEmpty() } == true) selected = null
    }
    LaunchedEffect(selected, toolRevision) {
        tools = null
        toolsFailed = false
        confirm = false
        val server = selected ?: return@LaunchedEffect
        if (server.enabled) {
            tools =
                try {
                    directory.serverTools(server) { manager.tools(server) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: PhoneMcpTargetChangedException) {
                    targetChanged = true
                    directory.refresh(force = true)
                    val latest = directory.rows?.firstOrNull { it.name == server.name }
                    val disabledSameEndpoint = latest?.takeIf { it.endpointFingerprint == server.endpointFingerprint && !it.enabled }
                    if (disabledSameEndpoint != null) targetChanged = false
                    selected = disabledSameEndpoint
                    null
                } catch (_: Exception) {
                    null
                }
            toolsFailed = tools == null
        }
    }
    var filter by remember(manager, initialServer) { mutableStateOf(initialServer) }
    val entries = rows.orEmpty()
    val visible = entries.filter { filter == null || it.name == filter }
    val writable = rows != null && !busy && !directory.needsCheck
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap)) {
        if (rows == null) {
            item {
                if (directory.loading || !directory.failed) {
                    HermesShimmerList(count = 3, lines = 2)
                } else {
                    Text("无法读取 MCP 服务", color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = ::refresh) { Text("重试") }
                }
            }
        }
        if (!adding && selected == null && directory.needsCheck) {
            item {
                TextButton(onClick = ::refresh, enabled = !directory.loading) { Text("核对上次更改") }
            }
        } else if (!adding && selected == null && targetChanged && rows != null) {
            item {
                Text("目标 MCP 服务已变化，请刷新核对", color = MaterialTheme.colorScheme.error)
            }
        } else if (!adding && selected == null && failed && rows != null) {
            item {
                Text("未能更改服务状态", color = MaterialTheme.colorScheme.error)
            }
        }
        if (entries.isEmpty() && rows != null) {
            item {
                Text("暂无 MCP 服务", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
            }
        }
        filter?.let { name ->
            item {
                TextButton(onClick = { filter = null }) { Text("$name · 查看全部 MCP 服务") }
                if (rows != null && visible.isEmpty()) Text("未找到这项 MCP 服务。请刷新。")
            }
        }
        itemsIndexed(visible, key = { _, server -> server.name }) { index, server ->
            HermesListRow(
                title = server.name,
                subtitle = server.host,
                modifier = Modifier.hermesSegmentedCard(index, visible.size),
                icon = AppIconName.Cloud,
                onClick = {
                    if (!busy) {
                        failed = false
                        targetChanged = false
                        selected = server
                    }
                },
                trailingContent = {
                    Switch(
                        checked = server.enabled,
                        enabled = writable,
                        onCheckedChange = { enabled ->
                            change({ list -> list.map { if (it == server) it.copy(enabled = enabled) else it } }) {
                                manager.toggle(server, enabled)
                            }
                        },
                        colors = hermesSwitchColors(LocalPalette.current),
                    )
                },
            )
        }
    }

    if (adding) {
        var url by remember { mutableStateOf("") }
        var name by remember { mutableStateOf("") }
        var secret by remember { mutableStateOf("") }
        val endpoint = PublicLinks.url(url)?.takeIf { it.query == null }
        val label =
            name.trim().ifEmpty {
                endpoint
                    ?.host
                    ?.replace('.', '-')
                    ?.take(64)
                    .orEmpty()
            }
        val scheme = MaterialTheme.shapes.large
        val colors = MaterialTheme.colorScheme
        AlertDialog(
            onDismissRequest = {
                if (!busy) {
                    failed = false
                    close()
                }
            },
            containerColor = colors.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = { Text("添加 MCP 服务", style = MaterialTheme.typography.titleMedium, color = colors.onSurface) },
            text = {
                val window =
                    (androidx.compose.ui.platform.LocalView.current.parent as? androidx.compose.ui.window.DialogWindowProvider)
                        ?.window
                DisposableEffect(window) {
                    val flag = WindowManager.LayoutParams.FLAG_SECURE
                    val changed = window?.attributes?.flags?.and(flag) == 0
                    if (changed) window.addFlags(flag)
                    onDispose { if (changed) window.clearFlags(flag) }
                }
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = url,
                        onValueChange = {
                            if (PublicLinks.url(it)?.host != endpoint?.host) secret = ""
                            url = it
                            failed = false
                        },
                        enabled = !busy,
                        singleLine = true,
                        shape = scheme,
                        label = { Text("服务地址") },
                        placeholder = { Text("https://…/mcp") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        isError = url.isNotBlank() && endpoint == null,
                        modifier = Modifier.fillMaxWidth().testTag("mcp-address"),
                    )
                    OutlinedTextField(
                        value = name,
                        onValueChange = {
                            name = it
                            failed = false
                        },
                        enabled = !busy,
                        singleLine = true,
                        shape = scheme,
                        label = { Text("名称") },
                        placeholder = { Text(label) },
                        isError = label.isNotEmpty() && (!nativeProfileName.matches(label) || entries.any { it.name == label }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = secret,
                        onValueChange = {
                            secret = sanitizeSingleLineSecretInput(it)
                            failed = false
                        },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        enabled = !busy,
                        shape = scheme,
                        label = { Text("访问密钥（可选）") },
                        modifier = Modifier.fillMaxWidth().semantics { password() }.blockSecretCopyCut(),
                    )
                    if (directory.needsCheck || rows == null && directory.failed) {
                        TextButton(onClick = ::refresh, enabled = !directory.loading) { Text("核对服务列表") }
                    } else if (failed) {
                        Text("未能添加，请核对服务地址", color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            dismissButton = {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Tonal,
                    enabled = !busy,
                    onClick = {
                        failed = false
                        close()
                    },
                )
            },
            confirmButton = {
                HermesButton(
                    text = "添加",
                    enabled = writable && endpoint != null && nativeProfileName.matches(label) && entries.none { it.name == label },
                    onClick = {
                        val target = endpoint ?: return@HermesButton
                        change({ list -> list + PhoneServer(label, target.host, true, phoneServerEndpointFingerprint(target)) }) {
                            manager.add(label, url, secret.trim())
                        }
                    },
                )
            },
        )
    }
    selected?.let { server ->
        fun back() {
            if (busy) return
            failed = false
            if (confirm) {
                confirm = false
            } else {
                targetChanged = false
                selected = null
            }
        }
        val colors = MaterialTheme.colorScheme
        AlertDialog(
            onDismissRequest = ::back,
            containerColor = colors.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = {
                Text(
                    if (confirm) "移除 ${server.name}？" else server.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.onSurface,
                )
            },
            text = {
                if (directory.needsCheck) {
                    TextButton(onClick = ::refresh, enabled = !directory.loading) { Text("核对服务列表") }
                } else if (failed) {
                    Text("未能移除服务", color = MaterialTheme.colorScheme.error)
                } else if (!confirm) {
                    Column(Modifier.fillMaxWidth().heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                        Text(server.host, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val current = tools
                        when {
                            !server.enabled -> Unit
                            toolsFailed -> {
                                Text("无法读取工具", color = MaterialTheme.colorScheme.error)
                                TextButton(onClick = { toolRevision++ }) { Text("重试") }
                            }
                            current == null -> HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(16.dp))
                            current.isEmpty() -> Text("暂无可用工具")
                            else -> current.forEach { Text(it, Modifier.padding(top = 8.dp)) }
                        }
                    }
                }
            },
            dismissButton = {
                HermesButton(
                    text = "移除",
                    style = HermesButtonStyle.Danger,
                    enabled = writable && server in entries,
                    onClick = {
                        if (confirm) change({ list -> list - server }) { manager.remove(server) } else confirm = true
                    },
                )
            },
            confirmButton = {
                HermesButton(
                    text = if (confirm) "取消" else "完成",
                    style = HermesButtonStyle.Tonal,
                    enabled = !busy,
                    onClick = ::back,
                )
            },
        )
    }
}
