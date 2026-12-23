package app.hermes.android

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

internal val SettingsServerEntry.nickname: String?
    get() = name.takeIf { it.isNotBlank() && it != address && it != address.removePrefix("https://") }

@Composable
internal fun Modifier.serverOptions(
    entry: SettingsServerEntry,
    onManage: () -> Unit,
): Modifier {
    val latest by rememberUpdatedState(onManage)
    return pointerInput(entry.originKey) {
        detectTapGestures(onLongPress = { latest() })
    }.semantics {
        onLongClick("管理此服务器") {
            latest()
            true
        }
    }
}

@Composable
internal fun ServerNoteDialog(
    server: SettingsServerEntry,
    rename: (String, String) -> Boolean,
    close: () -> Unit,
) {
    var name by remember(server.originKey) { mutableStateOf(server.nickname.orEmpty()) }
    var failed by remember(server.originKey) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("本机备注") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(server.address)
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        failed = false
                    },
                    label = { Text("备注名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    isError = failed || name.length > 64,
                )
                if (failed) Text("未能保存备注，请检查内容和服务器。", color = MaterialTheme.colorScheme.error)
                Text("最多 64 个字符，留空恢复显示地址。", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (rename(server.originKey, name)) close() else failed = true
                },
                enabled = name.length <= 64,
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
    )
}

@Composable
internal fun ServerSignOutDialog(
    server: SettingsServerEntry,
    confirm: () -> Unit,
    close: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text("退出此服务器？") },
        text = {
            Text(
                "清除本机对 ${server.address} 的登录。地址、草稿、阅读位置和队列会保留。退出不会撤销远端设备登记，" +
                    "如需撤权，请先在原站的「自动化」中关闭共享。",
            )
        },
        confirmButton = {
            TextButton(onClick = confirm) { Text("确认退出", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
    )
}

@Composable
internal fun AddHttpsServerDialog(
    onAdd: suspend (DashboardServer) -> Result<Unit>,
    onDismiss: () -> Unit,
    onUse: (DashboardServer) -> Unit,
    initialAddress: String = "",
) {
    val scope = rememberCoroutineScope()
    var raw by remember(initialAddress) { mutableStateOf(initialAddress) }
    var confirmedPrivateHttpRaw by remember { mutableStateOf<String?>(null) }
    var submitting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val parsed =
        remember(raw, confirmedPrivateHttpRaw) {
            enteredDashboardAddress(
                input = raw,
                allowConfirmedPrivateHttp =
                    !confirmedPrivateHttpRaw.isNullOrBlank() &&
                        confirmedPrivateHttpRaw.equals(raw.trim(), ignoreCase = true),
            )
        }
    val valid = (parsed as? DashboardServerInput.Valid)?.server
    val enabled = valid != null && !submitting

    fun add(use: Boolean) {
        if (valid == null || submitting || (use && valid.isCleartextHttp)) return
        submitting = true
        error = null
        scope.launch {
            val result = onAdd(valid)
            submitting = false
            result
                .onSuccess {
                    onDismiss()
                    if (use) onUse(valid)
                }.onFailure {
                    error = it.message?.takeIf(String::isNotBlank) ?: "暂时无法保存此服务器。"
                }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = { Text("添加服务器") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = raw,
                    onValueChange = {
                        raw = it
                        error = null
                    },
                    enabled = !submitting,
                    singleLine = true,
                    label = { Text("服务器地址") },
                    placeholder = { Text("https://hermes.example.com") },
                    modifier = Modifier.fillMaxWidth().testTag("server-new-address"),
                )
                if (valid != null) {
                    Text(valid.display)
                    if (valid.isCleartextHttp) {
                        Text(HTTPS_LOGIN_REQUIRED, style = MaterialTheme.typography.bodyMedium)
                        TextButton(
                            onClick = {
                                raw = valid.display.replaceFirst("http://", "https://")
                                confirmedPrivateHttpRaw = null
                            },
                        ) { Text("改用 HTTPS") }
                        SettingsNoticeCard(
                            text = valid.transportSecurityNotice ?: "私有网络明文 HTTP 连接（未加密）",
                            tone = HermesBadgeTone.Warning,
                        )
                    }
                }
                if (parsed is DashboardServerInput.Invalid && raw.isNotEmpty()) {
                    Text(parsed.message, color = MaterialTheme.colorScheme.error)
                    parsed.suggestion?.let { site ->
                        if (parsed.requiresHttpConfirmation) {
                            TextButton(
                                onClick = {
                                    confirmedPrivateHttpRaw = site.display
                                    raw = site.display
                                    error = null
                                },
                            ) { Text("确认使用私有网络 HTTP：${site.display}") }
                        } else {
                            TextButton(onClick = { raw = site.display }) { Text("采用 ${site.display}") }
                        }
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = { add(false) }, enabled = enabled) { Text("仅保存地址") }
            }
        },
        confirmButton = {
            TextButton(onClick = { add(true) }, enabled = enabled && valid?.isCleartextHttp == false) { Text("登录并使用") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !submitting) { Text("取消") }
        },
    )
}
