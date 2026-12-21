package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.time.Instant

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
    Text(if (closing) "本机已停用，联网后重试远端解绑。" else "有一项登记暂时无法核对，可在本机解绑。")
    SelectionContainer { Text("设备编号 · " + entry.device, style = MaterialTheme.typography.bodySmall) }
    TextButton(onClick = { PushRelayCoordinator.retire(context, entry) }) {
        Text(if (closing) "重试解绑" else "停用并解绑本机")
    }
}

internal fun relayProbeFailure(error: Exception): String =
    when {
        error is MobileSetupProblem -> error.explanation
        error is ApiException &&
            error.httpCode in setOf(401, 403) ||
            error is IllegalStateException -> "登录或 Bot 权限未能核实，请先检查账号及访问范围。"
        error is java.io.IOException || error is ApiException && (error.httpCode == 0 || error.httpCode >= 500) ->
            "暂时无法连接服务器，请检查网络后重新核对。"
        else -> "未找到可用的 HTTPS 中继，请核对连接器与中继配置。"
    }

@Composable
private fun RelaySettingsActions(
    account: DashboardAccount,
    profile: String,
    entry: RelayRegistration?,
) {
    val context = LocalContext.current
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
        Text("需要已配置自托管中继的连接器。先打开上方需要的提醒，再为这台手机单独登记。")
        OutlinedButton(
            enabled = !busy,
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
        ) { Text("核对中继并登记") }
        pending?.let { offer ->
            RelayEnrollmentDialog(offer.profile, offer.target, offer.scope, { pending = null }) { code ->
                pending = null
                runAction("未确认登记。请核对注册码是否有效以及中继连接状态。") {
                    PushRelayCoordinator.enroll(context, offer, code)
                    "登记成功，正在核对新事件。"
                }
            }
        }
    } else {
        Text("已登记 · " + entry.target.url.host, style = MaterialTheme.typography.titleSmall)
        val channel =
            when {
                !entry.flags.any -> "已暂停，打开通知后恢复。"
                entry.firebase == null -> "由系统定期补收。通常间隔至少 15 分钟，可能错过短时请求。"
                entry.fid == null || entry.synced < entry.revision -> "尚未核实 Firebase 唤醒登记，仍可定期补收。"
                else -> "已登记 Firebase 唤醒并保留定期补收。系统节电或断网可能延迟提醒。"
            }
        Text(channel)
        if (entry.lastCheck > 0) Text("上次核对 · " + taskTimestamp(Instant.ofEpochMilli(entry.lastCheck).toString()))
        if (entry.lastPost > 0) Text("上次提交系统通知 · " + taskTimestamp(Instant.ofEpochMilli(entry.lastPost).toString()))
        SelectionContainer { Text("设备编号 · " + entry.device, style = MaterialTheme.typography.bodySmall) }
        TextButton(enabled = !busy, onClick = {
            runAction("未能完成核对，已保留现有登记。联网后可重试。") {
                check(PushRelayCoordinator.sync(context))
                check(PushRelayStore(context).enabled(account, profile)?.device == entry.device)
                "已核对当前登记和新事件。"
            }
        }) { Text("立即核对") }
        if (entry.firebase == null) {
            TextButton(enabled = !busy && entry.flags.any, onClick = {
                runAction("中继未提供本应用可用的 Firebase 项目。仍可定期补收。") {
                    check(!RelayFirebaseClient.cleanupPending(context))
                    project = PushRelayCoordinator.firebaseOptions(context, account, entry)
                    ""
                }
            }) { Text("检查可选的 Firebase 唤醒") }
        } else {
            Text("Firebase 项目 · " + entry.firebase.project)
            if (entry.fid == null) {
                TextButton(enabled = !busy, onClick = {
                    runAction("唤醒登记失败，请核对 Google Play 服务和网络。仍可定期补收。") {
                        RelayFirebaseClient.register(context, entry)
                        "正在核对唤醒登记。"
                    }
                }) { Text("重试唤醒登记") }
            }
            TextButton(enabled = !busy, onClick = {
                runAction("未能更新唤醒设置，请重试。") {
                    PushRelayCoordinator.disableFirebase(context, entry)
                    "已在本机关闭唤醒，联网后更新登记。"
                }
            }) { Text("仅保留定期补收") }
        }
        project?.let { config ->
            RelayConsent(
                title = "启用 Firebase 唤醒？",
                message =
                    "仅使用你信任的项目「" + config.project +
                        "」。Google 将接收本应用和设备的注册信息，中继将收到安装标识。唤醒只带同步信号，通知内容由本机核对。需要 Google Play 服务。",
                accept = "启用唤醒",
                cancel = { project = null },
            ) {
                project = null
                runAction("未确认唤醒登记。请核对项目和 Google Play 服务，仍可定期补收。") {
                    PushRelayCoordinator.enableFirebase(context, account, entry, config)
                    "正在核对唤醒登记。"
                }
            }
        }
        Text("中继不可用时仍可查看消息。解绑后恢复本机在线提醒。", style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { closing = true }) { Text("停用并解绑本机") }
        if (closing) {
            RelayConsent(
                "解绑这台手机？",
                "立即停止这个 Bot 的远程提醒。离线时稍后重试远端撤销，其他设备和服务器配对不受影响。",
                "确认解绑",
                { closing = false },
            ) {
                closing = false
                feedback = ""
                PushRelayCoordinator.retire(context, entry)
            }
        }
    }
    if (busy) SettingsProgress()
    if (feedback.isNotBlank()) Text(feedback, style = MaterialTheme.typography.bodySmall)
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
    val code = remember(target, scope) { TextFieldState() }
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = cancel,
        title = { Text("登记远程提醒") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Bot · $profile")
                Text("中继 · " + target.url)
                Text("仅使用你信任的自托管中继。请管理者核对两个摘要，并单独为本机生成一次性登记码。")
                SelectionContainer {
                    Column {
                        Text("安装摘要", style = MaterialTheme.typography.labelMedium)
                        Text(target.install, style = MaterialTheme.typography.bodySmall)
                        Text("范围摘要", style = MaterialTheme.typography.labelMedium)
                        Text(scope, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Text("手机会在后台读取此 Bot 已获授权的消息页、群聊新增记录和待审批列表，核对消息与请求编号。提醒库不保存正文或审批命令。")
                Text("中继会收到匿名范围、设备标识、编号摘要和已读回执，多台手机共用投递记录。中继离线时可查看本机消息，切换账号或退出会解绑。")
                OutlinedSecureTextField(
                    state = code,
                    textObfuscationMode = TextObfuscationMode.Hidden,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("一次性登记码") },
                )
            }
        },
        dismissButton = { TextButton(onClick = cancel) { Text("取消") } },
        confirmButton = {
            TextButton(
                enabled = relayCode.matches(code.text.trim()),
                onClick = {
                    val current = code.text.toString().trim()
                    if (relayCode.matches(current)) {
                        code.edit { replace(0, length, "") }
                        enroll(current)
                    }
                },
            ) { Text("确认登记") }
        },
    )
}

@Composable
private fun RelayConsent(
    title: String,
    message: String,
    accept: String,
    cancel: () -> Unit,
    proceed: () -> Unit,
) {
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = cancel,
        title = { Text(title) },
        text = { Text(message, Modifier.verticalScroll(rememberScrollState())) },
        dismissButton = { TextButton(onClick = cancel) { Text("取消") } },
        confirmButton = { TextButton(onClick = proceed) { Text(accept) } },
    )
}
