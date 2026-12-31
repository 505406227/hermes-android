package app.hermes.android

import androidx.compose.runtime.Immutable

internal enum class ServerHealthState(
    val label: String,
) {
    CHECKING("检查中"),
    UNKNOWN("状态未知"),
    HEALTHY("在线正常"),
    GATEWAY_STOPPED("网关服务已停止"),
    DEGRADED("服务受限"),
    UNREACHABLE("无法连接"),
}

/** Only an observation for this authenticated owner. retryAtMs uses the elapsed clock, never storage. */
@Immutable
internal data class ServerCheck(
    val checking: Boolean = false,
    val issue: ServiceIssue? = null,
    val retryAtMs: Long? = null,
)

@Immutable
internal data class ServerHealthSnapshot(
    val originKey: String,
    val state: ServerHealthState,
    val version: String? = null,
    val latencyMs: Long? = null,
    val checkedAt: Long? = null,
    val webappConnected: Boolean = false,
)

@Immutable
internal data class DashboardAuthProviderOption(
    val name: String,
    val displayName: String,
    val supportsPassword: Boolean,
)

@Immutable
internal data class CloudAccountSummary(
    val id: String,
    val label: String,
    val canConnect: Boolean,
    val notice: String?,
)

@Immutable
internal data class CloudMachineItem(
    val id: String,
    val name: String,
    val status: String,
    val asleep: Boolean,
    val dashboardUrl: String?,
    val isSelf: Boolean,
    val account: CloudAccountSummary? = null,
    val missing: Boolean = false,
    val disconnected: Boolean = false,
)

@Immutable
internal data class CloudMachinesSnapshot(
    val supported: Boolean = false,
    val machines: List<CloudMachineItem> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val accounts: List<CloudAccountSummary> = emptyList(),
)

@Immutable
internal data class GroupPeerLinkStatus(
    val enabled: Boolean = false,
    val profile: String? = null,
    val reason: String? = null,
    val peerRoutes: List<Pair<String, String>> = emptyList(),
)
