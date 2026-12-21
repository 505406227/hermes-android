package app.hermes.android

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** The only information retained from GET /pair. It proves nothing about this phone. */
internal enum class ServerPushConfiguration(
    val description: String,
) {
    Missing("未配置推送中继"),
    Incomplete("推送设置不完整"),
    Managed("已由服务器配置中继"),
    Environment("已由运行环境配置中继"),
    Plugin("连接器已有服务器配对"),
}

internal fun parseServerPushConfiguration(info: JSONObject): ServerPushConfiguration {
    val fields = setOf("paired", "notifications_ready", "source", "install_id", "relay_url")
    require(info.keys().asSequence().toSet() == fields)
    val paired = info.get("paired") as Boolean
    require(info.get("notifications_ready") == paired)
    val source = if (info.isNull("source")) null else info.get("source") as String
    val relay = if (info.isNull("relay_url")) null else info.get("relay_url") as String
    val id = if (info.isNull("install_id")) null else info.get("install_id") as String
    require(id == null || id.matches(Regex("[a-f0-9]{64}")))
    require(source == null || source in setOf("config", "environment", "plugin"))
    if (relay != null) {
        val parsed = requireNotNull(relay.toHttpUrlOrNull())
        require(parsed.isHttps || parsed.host in setOf("localhost", "127.0.0.1", "::1"))
        require(parsed.username.isEmpty() && parsed.password.isEmpty())
        require(parsed.query == null && parsed.fragment == null)
        require(relay.none { it.isWhitespace() || it.isISOControl() })
    }
    if (!paired) {
        require(relay == null || id == null)
        return if (source == null && relay == null && id == null) {
            ServerPushConfiguration.Missing
        } else {
            ServerPushConfiguration.Incomplete
        }
    }
    require(relay != null && id != null)
    return when (source) {
        "config" -> ServerPushConfiguration.Managed
        "environment" -> ServerPushConfiguration.Environment
        "plugin" -> ServerPushConfiguration.Plugin
        else -> error("unknown source")
    }
}

@Composable
internal fun MobilePushCheck(
    account: DashboardAccount,
    profile: String,
    enabled: Boolean,
    read: suspend () -> ServerPushConfiguration,
) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var server by remember(account, profile, enabled) { mutableStateOf<String?>(null) }
    var checking by remember(account, profile, enabled) { mutableStateOf<Job?>(null) }
    DisposableEffect(account, profile, lifecycle, enabled) {
        fun clear() {
            checking?.cancel()
            checking = null
            server = null
        }
        val detach = account.attachView(::clear)
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) clear()
            }
        lifecycle.addObserver(observer)
        onDispose {
            clear()
            detach()
            lifecycle.removeObserver(observer)
        }
    }
    val registered = rememberRelayRegistrations(account).any { it.profile == profile && it.stage == RelayStage.Active }
    MobilePushStatus(enabled, checking != null, server, registered) {
        if (checking != null || !enabled || lifecycle.currentState != Lifecycle.State.RESUMED) {
            return@MobilePushStatus
        }
        server = null
        checking =
            scope.launch(start = CoroutineStart.LAZY) {
                val result =
                    try {
                        read().description
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        when (val reason = sharingAvailabilityFailure(error)) {
                            SharingAvailability.Denied -> "当前账号无权查看推送设置"
                            SharingAvailability.NotSupported -> "服务器不支持此检查"
                            else -> reason.problem ?: "未能核对，请稍后重试"
                        }
                    }
                ensureActive()
                if (account.api.reminderOwner(account.storage.key) == account.reminderOwner) {
                    server = result
                }
                checking = null
            }
        checking?.start()
    }
}

@Composable
internal fun MobilePushStatus(
    enabled: Boolean,
    checking: Boolean,
    server: String?,
    registered: Boolean = false,
    read: () -> Unit,
) {
    SettingsSectionHeader("远程推送")
    val info =
        when {
            checking -> "正在核对"
            !enabled -> "尚未核对"
            else -> server ?: "尚未核对"
        }
    Text("服务器 · $info")
    OutlinedButton(enabled = enabled && !checking, onClick = read) { Text("只读核对服务器推送设置") }
    Text(
        if (registered) {
            "这台手机 · 已有本机登记，请到「消息与会话」核对投递和解绑。"
        } else {
            "这台手机 · 尚未登记这个 Bot 的远程提醒。可到「消息与会话」单独登记。"
        },
        style = MaterialTheme.typography.bodySmall,
    )
    Text(
        "本地通知 · 应用仍在运行并收到消息时，可按通知设置提醒。仅有服务器配对不会开启本机推送。",
        style = MaterialTheme.typography.bodySmall,
    )
}
