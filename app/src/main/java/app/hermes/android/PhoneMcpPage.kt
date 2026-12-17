package app.hermes.android

import android.view.WindowManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.hermes.android.gateway.PublicLinks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneMcpPage(
    api: Api,
    adding: Boolean,
    close: () -> Unit,
    refresh: Boolean,
) {
    val context = LocalContext.current
    val manager = remember(api) { PhoneMcp(context, api) }
    val scope = rememberCoroutineScope()
    var rows by remember(manager) { mutableStateOf<List<PhoneServer>?>(null) }
    var busy by remember(manager) { mutableStateOf(false) }
    var failed by remember(manager) { mutableStateOf(false) }
    var selected by remember(manager) { mutableStateOf<PhoneServer?>(null) }
    var confirm by remember(manager) { mutableStateOf(false) }
    var tools by remember(manager) { mutableStateOf<List<String>?>(null) }

    suspend fun reload() {
        try {
            rows = manager.list()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (rows == null) rows = emptyList()
        }
    }

    fun change(work: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try {
                work()
                selected = null
                close()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                try {
                    reload()
                } finally {
                    busy = false
                }
            }
        }
    }

    LaunchedEffect(manager, refresh) { if (!busy) reload() }
    LaunchedEffect(selected) {
        tools = null
        confirm = false
        val server = selected ?: return@LaunchedEffect
        if (server.enabled) {
            tools = try {
                manager.tools(server)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
    val entries = rows.orEmpty()
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap)) {
        if (entries.isEmpty() && rows != null) item {
            Text("暂无 MCP 服务", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
        }
        itemsIndexed(entries, key = { _, server -> server.name }) { index, server ->
            HermesListRow(
                title = server.name,
                subtitle = server.host,
                modifier = Modifier.hermesSegmentedCard(index, entries.size),
                icon = AppIconName.Cloud,
                onClick = { selected = server },
                trailingContent = {
                    Switch(
                        checked = server.enabled, enabled = !busy,
                        onCheckedChange = { change { manager.toggle(server, it) } },
                        colors = hermesSwitchColors(LocalPalette.current),
                    )
                },
            )
        }
    }

    if (adding) {
        var url by remember { mutableStateOf("") }
        var name by remember { mutableStateOf("") }
        val secret = remember { TextFieldState() }
        val endpoint = PublicLinks.url(url)?.takeIf { it.query == null }
        val label = name.trim().ifEmpty { endpoint?.host?.replace('.', '-')?.take(64).orEmpty() }
        val scheme = MaterialTheme.shapes.large
        AlertDialog(
            onDismissRequest = { if (!busy) { failed = false; close() } },
            title = { Text("添加 MCP 服务") },
            text = {
                val window = (androidx.compose.ui.platform.LocalView.current.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
                DisposableEffect(window) {
                    val flag = WindowManager.LayoutParams.FLAG_SECURE
                    val changed = window?.attributes?.flags?.and(flag) == 0
                    if (changed) window.addFlags(flag)
                    onDispose { if (changed) window.clearFlags(flag) }
                }
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = url, onValueChange = {
                            if (PublicLinks.url(it)?.host != endpoint?.host) secret.edit { replace(0, length, "") }
                            url = it
                            failed = false
                        },
                        enabled = !busy, singleLine = true, shape = scheme, label = { Text("服务地址") },
                        placeholder = { Text("https://…/mcp") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        isError = url.isNotBlank() && endpoint == null,
                        modifier = Modifier.fillMaxWidth().testTag("mcp-address"),
                    )
                    OutlinedTextField(
                        value = name, onValueChange = { name = it; failed = false },
                        enabled = !busy, singleLine = true, shape = scheme, label = { Text("名称") },
                        placeholder = { Text(label) },
                        isError = label.isNotEmpty() && (!nativeProfileName.matches(label) || entries.any { it.name == label }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedSecureTextField(
                        state = secret, textObfuscationMode = TextObfuscationMode.Hidden,
                        enabled = !busy, shape = scheme, label = { Text("访问密钥（可选）") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (failed) Text("未能添加，请核对服务地址", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { failed = false; close() }) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && endpoint != null && nativeProfileName.matches(label) && entries.none { it.name == label },
                    onClick = { change { manager.add(label, url, secret.text.toString().trim()) } },
                ) { Text("添加") }
            },
        )
    }
    selected?.let { server ->
        AlertDialog(
            onDismissRequest = { if (!busy) selected = null },
            title = { Text(if (confirm) "移除 ${server.name}？" else server.name) },
            text = {
                if (!confirm) {
                    Column(Modifier.fillMaxWidth().heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                        Text(server.host, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val current = tools
                        when {
                            !server.enabled -> Unit
                            current == null -> SettingsProgress()
                            current.isEmpty() -> Text("暂无可用工具")
                            else -> current.forEach { Text(it, Modifier.padding(top = 8.dp)) }
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = {
                    if (confirm) change { manager.remove(server) } else confirm = true
                }) { Text("移除", color = MaterialTheme.colorScheme.error) }
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = { selected = null }) { Text(if (confirm) "取消" else "完成") }
            },
        )
    }
}
