package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import java.time.Instant

internal fun relayEndpointDisplay(url: HttpUrl): String {
    val host = if (':' in url.host) "[${url.host}]" else url.host
    val port = if (url.port != HttpUrl.defaultPort(url.scheme)) ":${url.port}" else ""
    val path = url.encodedPath.takeIf { it.isNotEmpty() && it != "/" }.orEmpty()
    return "$host$port$path"
}

@Composable
internal fun rememberRelayRegistrations(account: DashboardAccount): List<RelayRegistration> {
    val context = LocalContext.current
    val store = remember(context) { PushRelayStore(context) }

    fun entries() = store.all().filter { it.belongsTo(account) }
    var devices by remember(account) { mutableStateOf(entries()) }
    DisposableEffect(account, store) {
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
                if (changed == null || changed.startsWith("device:")) devices = entries()
            }
        store.prefs.registerOnSharedPreferenceChangeListener(listener)
        devices = entries()
        onDispose { store.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return devices
}

@Composable
internal fun RelaySettings(
    account: DashboardAccount,
    initial: String?,
    profiles: List<String>,
) {
    if (account.api.phone != null) return
    SelfAppControlGuard.ProtectScreen()
    val registrations = rememberRelayRegistrations(account)
    var chosen by remember(account, initial) { mutableStateOf(initial) }
    val profile = chosen?.takeIf { it in profiles } ?: profiles.firstOrNull()
    SettingsControlSection("离开应用后的提醒") {
        if (profiles.size > 1) {
            var selecting by remember { mutableStateOf(false) }
            Box {
                TextButton(onClick = { selecting = true }) { Text("选择 Bot · $profile") }
                DropdownMenu(expanded = selecting, onDismissRequest = { selecting = false }) {
                    for (name in profiles) {
                        DropdownMenuItem(text = { Text(name) }, onClick = {
                            selecting = false
                            chosen = name
                        })
                    }
                }
            }
        } else {
            Text(if (profile != null) "当前 Bot · $profile" else "请先联网确认可用的 Bot")
        }
        if (profile != null) {
            key(account, profile) {
                val active = registrations.singleOrNull { it.profile == profile && it.stage == RelayStage.Active }
                RelaySettingsActions(account, profile, active)
            }
        }
        for (entry in registrations) {
            if (entry.stage == RelayStage.Retiring || entry.profile !in profiles) {
                key(entry.device) {
                    PendingRelayRemoval(entry)
                }
            }
        }
    }
}

@Composable
private fun PendingRelayRemoval(entry: RelayRegistration) {
    val context = LocalContext.current
    val closing = entry.stage == RelayStage.Retiring
    Text(
        if (closing) "本机已停用，联网后重试解绑。" else "有一项旧登记已失效，可在此解绑。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    SelectionContainer {
        Text(
            "手机标识 · " + entry.device,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    HermesButton(
        text = if (closing) "重试解绑" else "解绑这台手机",
        onClick = { PushRelayCoordinator.retire(context, entry) },
        style = HermesButtonStyle.Danger,
    )
}

internal fun relayProbeFailure(error: Exception): String =
    when {
        error is MobileSetupProblem -> error.explanation
        error is ApiException &&
            error.httpCode in setOf(401, 403) ||
            error is IllegalStateException -> "登录或 Bot 权限不足，请检查账号设置。"
        error is java.io.IOException || error is ApiException && (error.httpCode == 0 || error.httpCode >= 500) ->
            "暂时无法连接服务器，请检查网络后重试。"
        else -> "未找到可用的 HTTPS 中继服务，请检查服务器配置。"
    }

@Composable
private fun RelaySettingsActions(
    account: DashboardAccount,
    profile: String,
    entry: RelayRegistration?,
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<RelayOffer?>(null) }
    var project by remember { mutableStateOf<RelayFirebase?>(null) }
    var closing by remember { mutableStateOf(false) }

    fun runAction(
        failure: String? = null,
        action: suspend () -> String,
    ) {
        if (busy || DashboardSessions.get(context).account !== account || !account.signedInForReminders()) return
        busy = true
        feedback = ""
        scope.launch {
            try {
                val result = action()
                ensureActive()
                if (DashboardSessions.get(context).account === account) feedback = result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (DashboardSessions.get(context).account === account) feedback = failure ?: relayProbeFailure(error)
            } finally {
                busy = false
            }
        }
    }

    if (entry == null) {
        Text(
            "需要先打开上方提醒开关，再在已配置中继的服务器上启用。",
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )
        HermesButton(
            text = if (busy) "正在检查中继…" else "启用远程提醒",
            enabled = !busy,
            style = HermesButtonStyle.Tonal,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                if (!relayFlags(context, account).any) {
                    feedback = "请先打开至少一项提醒，并允许系统通知。"
                } else {
                    runAction {
                        pending = PushRelayCoordinator.probe(context, account, profile)
                        ""
                    }
                }
            },
        )
        pending?.let { offer ->
            RelayEnrollmentDialog(offer.profile, offer.target, offer.scope, { pending = null }) { code ->
                pending = null
                runAction("未能完成登记，请检查登记码是否有效。") {
                    PushRelayCoordinator.enroll(context, offer, code)
                    "已启用，正在检查新消息。"
                }
            }
        }
    } else {
        Text(
            "已启用 · ${relayEndpointDisplay(entry.target.url)}",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        val channel =
            when {
                !entry.flags.any -> "已暂停，打开通知后恢复。"
                entry.firebase == null -> "会定期检查新消息（通常间隔 15 分钟以上）。"
                entry.fid == null || entry.synced < entry.revision -> "唤醒通道待确认，目前会定期检查新消息。"
                else -> "已开启即时唤醒，并保留定期检查。"
            }
        Text(channel, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        if (entry.lastCheck > 0) {
            Text(
                "上次检查 · " + taskDeviceTime(Instant.ofEpochMilli(entry.lastCheck).toString()),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }
        if (entry.lastPost > 0) {
            Text(
                "上次提醒 · " + taskDeviceTime(Instant.ofEpochMilli(entry.lastPost).toString()),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }
        SelectionContainer {
            Text(
                "手机标识 · " + entry.device,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }
        HermesButton(
            text = if (busy) "正在检查…" else "立即检查",
            enabled = !busy,
            style = HermesButtonStyle.Tonal,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                runAction("检查失败，联网后可重试。") {
                    check(PushRelayCoordinator.sync(context))
                    check(PushRelayStore(context).enabled(account, profile)?.device == entry.device)
                    "已完成检查。"
                }
            },
        )
        if (entry.firebase == null) {
            HermesButton(
                text = "开启即时唤醒",
                enabled = !busy && entry.flags.any,
                style = HermesButtonStyle.Text,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    runAction("当前中继未提供即时唤醒服务，仍会定期检查。") {
                        check(!RelayFirebaseClient.cleanupPending(context))
                        project = PushRelayCoordinator.firebaseOptions(context, account, entry)
                        ""
                    }
                },
            )
        } else {
            Text("唤醒服务 · " + entry.firebase.project, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            if (entry.fid == null) {
                HermesButton(
                    text = "重试开启即时唤醒",
                    enabled = !busy,
                    style = HermesButtonStyle.Text,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        runAction("开启失败，请检查 Google Play 服务与网络。") {
                            RelayFirebaseClient.register(context, entry)
                            "正在开启即时唤醒。"
                        }
                    },
                )
            }
            HermesButton(
                text = "关闭即时唤醒",
                enabled = !busy,
                style = HermesButtonStyle.Text,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    runAction("更新失败，请重试。") {
                        PushRelayCoordinator.disableFirebase(context, entry)
                        "已关闭即时唤醒，联网后生效。"
                    }
                },
            )
        }
        project?.let { config ->
            SettingsConfirmDialog(
                title = "开启即时唤醒？",
                impact = "仅使用你信任的项目「${config.project}」。唤醒信号不含消息正文，需要 Google Play 服务。",
                confirmLabel = "开启",
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                onConfirm = {
                    project = null
                    runAction("未能开启即时唤醒，仍会定期检查。") {
                        PushRelayCoordinator.enableFirebase(context, account, entry, config)
                        "正在开启即时唤醒。"
                    }
                },
                onDismiss = { project = null },
            )
        }
        Text("解绑后恢复为仅在本机打开时提醒。", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        HermesButton(
            text = "解绑这台手机",
            enabled = !busy,
            style = HermesButtonStyle.Danger,
            modifier = Modifier.fillMaxWidth(),
            onClick = { closing = true },
        )
        if (closing) {
            SettingsConfirmDialog(
                title = "解绑这台手机？",
                impact = "立即停止这个 Bot 的远程提醒，不影响其他设备和服务器。",
                confirmLabel = "确认解绑",
                destructive = true,
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                onConfirm = {
                    closing = false
                    feedback = ""
                    PushRelayCoordinator.retire(context, entry)
                },
                onDismiss = { closing = false },
            )
        }
    }
    if (feedback.isNotBlank()) Text(feedback, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RelayEnrollmentDialog(
    profile: String,
    target: RelayTarget,
    scope: String,
    cancel: () -> Unit,
    enroll: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var code by remember(target, scope) { mutableStateOf("") }
    var showDetails by remember { mutableStateOf(false) }
    val trimmedCode = code.trim()
    val validCode = relayCode.matches(trimmedCode)
    val stackVertically = LocalDensity.current.fontScale >= 1.5f
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        onDismissRequest = cancel,
        title = {
            Text(
                "启用远程提醒",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "将为 Bot「$profile」连接中继 ${relayEndpointDisplay(target.url)}。中继只接收匿名范围、编号摘要和回执，不保存消息正文。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = sanitizeSingleLineSecretInput(it) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    isError = trimmedCode.isNotEmpty() && !validCode,
                    supportingText = {
                        Text(
                            if (trimmedCode.isNotEmpty() && !validCode) {
                                "需要 43 位一次性登记码（字母、数字、- 或 _）"
                            } else {
                                "向服务器管理员获取一次性登记码"
                            },
                        )
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().semantics { password() }.blockSecretCopyCut(),
                    label = { Text("一次性登记码") },
                )
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = HandTarget)
                            .clip(RoundedCornerShape(12.dp))
                            .semantics { stateDescription = if (showDetails) "已展开" else "已收起" }
                            .clickable(role = Role.Button) { showDetails = !showDetails }
                            .padding(horizontal = 4.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (showDetails) "收起校验摘要" else "查看校验摘要",
                        style = MaterialTheme.typography.labelLarge,
                        color = scheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    AppIcon(
                        if (showDetails) AppIconName.ChevronDown else AppIconName.ChevronRight,
                        size = 16.dp,
                        tint = scheme.primary,
                    )
                }
                if (showDetails) {
                    SelectionContainer {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(scheme.surfaceContainer, RoundedCornerShape(12.dp))
                                    .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text("中继地址", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                            Text(target.url.toString(), style = MaterialTheme.typography.bodySmall)
                            Text("安装摘要", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                            Text(target.install, style = MaterialTheme.typography.bodySmall)
                            Text("范围摘要", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                            Text(scope, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = {
            val confirmAction: () -> Unit = {
                val current = code.trim()
                if (relayCode.matches(current)) {
                    code = ""
                    enroll(current)
                }
            }
            if (stackVertically) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = "确认登记",
                        enabled = validCode,
                        style = HermesButtonStyle.Primary,
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = Int.MAX_VALUE,
                        centerWrappedLabel = true,
                        onClick = confirmAction,
                    )
                    HermesButton(
                        text = "取消",
                        onClick = cancel,
                        style = HermesButtonStyle.Tonal,
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = Int.MAX_VALUE,
                        centerWrappedLabel = true,
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = "取消",
                        onClick = cancel,
                        style = HermesButtonStyle.Tonal,
                        modifier = Modifier.weight(1f),
                    )
                    HermesButton(
                        text = "确认登记",
                        enabled = validCode,
                        style = HermesButtonStyle.Primary,
                        modifier = Modifier.weight(1f),
                        onClick = confirmAction,
                    )
                }
            }
        },
    )
}
