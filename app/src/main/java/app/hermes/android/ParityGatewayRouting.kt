package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import okhttp3.HttpUrl

internal sealed interface GatewaySwitchPlan {
    data class SwitchLocalPhone(
        val connectionId: String,
    ) : GatewaySwitchPlan

    data class SwitchRemoteServer(
        val connectionId: String,
        val server: DashboardServer,
        val label: String,
    ) : GatewaySwitchPlan

    data class SwitchViaSshTunnel(
        val connectionId: String,
        val label: String,
    ) : GatewaySwitchPlan

    data class FallbackToPicker(
        val connectionId: String,
        val reason: String,
    ) : GatewaySwitchPlan
}

internal fun resolveGatewaySwitchTarget(
    connection: SavedGatewayConnection,
    allowConfirmedPrivateHttp: Boolean = false,
): GatewaySwitchPlan =
    when (connection.kind) {
        GatewayConnectionKind.LOCAL -> GatewaySwitchPlan.SwitchLocalPhone(connection.id)
        GatewayConnectionKind.URL, GatewayConnectionKind.CLOUD -> {
            val raw = connection.url?.trim().orEmpty()
            val parsed = parseDashboardServer(raw, allowConfirmedPrivateHttp = allowConfirmedPrivateHttp)
            if (parsed is DashboardServerInput.Valid) {
                GatewaySwitchPlan.SwitchRemoteServer(
                    connectionId = connection.id,
                    server = parsed.server,
                    label = connection.label,
                )
            } else {
                GatewaySwitchPlan.FallbackToPicker(connection.id, "连接缺少有效地址或需先确认私有网络 HTTP")
            }
        }
        GatewayConnectionKind.SSH -> GatewaySwitchPlan.SwitchViaSshTunnel(connection.id, connection.label)
    }

internal fun resolveActiveGatewayConnectionId(
    connections: List<SavedGatewayConnection>,
    activeOrigin: HttpUrl,
    isLocalPhone: Boolean,
): String? {
    if (isLocalPhone) {
        return connections.firstOrNull { it.kind == GatewayConnectionKind.LOCAL }?.id
    }
    val currentDisplay = activeOrigin.toString().trimEnd('/')
    return connections
        .firstOrNull { conn ->
            conn.url?.trimEnd('/').equals(currentDisplay, ignoreCase = true)
        }?.id
}

internal fun resolveGatewaySwitchUnauthNotice(
    label: String,
    isCloudAgent: Boolean,
    switchError: String?,
): String? {
    val err = switchError ?: return null
    if ("请先登录" !in err && "登录已失效" !in err) return null
    return if (isCloudAgent) {
        "已添加云端实例，但尚未登录或登录已失效，已保留当前连接。请在服务器管理中完成登录。"
    } else {
        "「$label」尚未登录或登录已失效，已保留当前连接。请在服务器管理中完成登录。"
    }
}

internal fun resolveGatewayFallbackNotice(reason: String): String = "${reason.trim().ifEmpty { "连接需要重新核对" }}，已保留当前连接。请在服务器管理中核对后再切换。"

@Composable
internal fun ParityGatewayConnectionsRoute(
    api: Api,
    wave2: Wave2WorkspaceController,
    uiAuth: Int,
    onBack: () -> Unit,
    onOpenOAuthUrl: (GatewayOAuthStartResult) -> Unit,
    onUnauthorized: (Int) -> Unit,
) {
    val context = LocalContext.current
    val client =
        remember(api) {
            runCatching { GatewayConnectionClient(api.origin, api.authenticatedHttpClient) }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("多 Gateway 与云端连接", onBack)
        return
    }
    var uiState by remember(client) {
        mutableStateOf(
            GatewayConnectionsUiState(
                cloudMachines = wave2.cloudSnapshot,
                loading = true,
            ),
        )
    }

    suspend fun loadAll(preserveError: Boolean = false): Result<Unit> {
        uiState = uiState.copy(loading = true, error = if (preserveError) uiState.error else null)
        return cancellableRunCatching {
            val registry = client.listConnections()
            val agents = cancellableRunCatching { wave2.cloudDiscovery.fetchCloudAgents() }.getOrDefault(CloudAgentsSnapshot())
            val activeId = resolveActiveGatewayConnectionId(registry.connections, api.origin, api.phone != null)
            val surfaceNotice =
                if (registry.surfaceUnsupported) {
                    GATEWAY_SURFACE_UNSUPPORTED_MESSAGE
                } else {
                    uiState.notice
                }
            uiState =
                uiState.copy(
                    registry = registry,
                    activeConnectionId = activeId,
                    cloudMachines = wave2.cloudSnapshot,
                    cloudAgents = agents,
                    loading = false,
                    notice = surfaceNotice,
                )
        }.onFailure { err ->
            uiState = uiState.copy(loading = false, error = if (preserveError) uiState.error else (err.message ?: "无法读取连接列表"))
        }
    }
    LaunchedEffect(client) { loadAll() }
    val actions =
        remember(client, wave2, uiAuth, context, api) {
            object : GatewayConnectionActions {
                override suspend fun refreshAll() = loadAll()

                override suspend fun saveConnection(draft: GatewayConnectionDraft) =
                    cancellableRunCatching { client.saveConnection(draft) }.onSuccess {
                        uiState = uiState.copy(registry = it.registry)
                    }

                override suspend fun deleteConnection(connectionId: String) =
                    cancellableRunCatching { client.deleteConnection(connectionId) }.onSuccess {
                        uiState = uiState.copy(registry = it)
                    }

                override suspend fun setPrimary(connectionId: String) =
                    cancellableRunCatching { client.setPrimary(connectionId) }.onSuccess {
                        uiState = uiState.copy(registry = it)
                    }

                override suspend fun setLaunchMode(mode: GatewayLaunchMode) =
                    cancellableRunCatching { client.setLaunchMode(mode) }.onSuccess {
                        uiState = uiState.copy(registry = it)
                    }

                override suspend fun testConnection(connectionId: String): Result<GatewayProbeResult> {
                    uiState = uiState.copy(probingIds = uiState.probingIds + connectionId)
                    return cancellableRunCatching { client.testConnection(connectionId) }
                        .onSuccess { res ->
                            uiState =
                                uiState.copy(
                                    probes = uiState.probes + (connectionId to res),
                                    probingIds = uiState.probingIds - connectionId,
                                )
                        }.onFailure {
                            uiState = uiState.copy(probingIds = uiState.probingIds - connectionId)
                        }
                }

                override fun beginSwitch(): Long = DashboardSessions.get(context).beginSwitch()

                override fun isSwitchCurrent(ticket: Long): Boolean = DashboardSessions.get(context).isSwitchCurrent(ticket)

                override suspend fun switchConnection(
                    connection: SavedGatewayConnection,
                    expectedSwitchSeq: Long?,
                ): Result<Unit> =
                    cancellableRunCatching {
                        val dashboard = DashboardSessions.get(context)
                        val ticket = expectedSwitchSeq ?: dashboard.beginSwitch()
                        if (!dashboard.isSwitchCurrent(ticket)) return@cancellableRunCatching
                        val alreadyConfirmedHttp =
                            dashboard.servers.any {
                                it.display.equals(connection.url?.trim()?.trimEnd('/'), ignoreCase = true)
                            }
                        when (val plan = resolveGatewaySwitchTarget(connection, allowConfirmedPrivateHttp = alreadyConfirmedHttp)) {
                            is GatewaySwitchPlan.SwitchLocalPhone -> {
                                if (!dashboard.isSwitchCurrent(ticket)) return@cancellableRunCatching
                                if (api.phone != null) {
                                    uiState = uiState.copy(activeConnectionId = connection.id, notice = "当前已连接到本机运行时")
                                    cancellableRunCatching { client.recordLastUsed(connection.id) }.onSuccess { updated ->
                                        if (dashboard.isSwitchCurrent(ticket)) uiState = uiState.copy(registry = updated)
                                    }
                                } else {
                                    dashboard.showPhone()
                                    onBack()
                                }
                            }
                            is GatewaySwitchPlan.SwitchRemoteServer -> {
                                if (!dashboard.isSwitchCurrent(ticket)) return@cancellableRunCatching
                                if (plan.server.origin == api.origin) {
                                    uiState = uiState.copy(activeConnectionId = connection.id, notice = "当前已连接到「${plan.label}」")
                                    cancellableRunCatching { client.recordLastUsed(connection.id) }.onSuccess { updated ->
                                        if (dashboard.isSwitchCurrent(ticket)) uiState = uiState.copy(registry = updated)
                                    }
                                    return@cancellableRunCatching
                                }
                                if (!dashboard.isSwitchCurrent(ticket)) return@cancellableRunCatching
                                if (plan.server !in dashboard.servers) {
                                    dashboard.addServer(plan.server)
                                    if (plan.label.isNotBlank()) dashboard.rename(plan.server, plan.label)
                                }
                                if (!dashboard.isSwitchCurrent(ticket)) return@cancellableRunCatching
                                val switchError = dashboard.switchTo(plan.server, expectedSwitchSeq = ticket)
                                val unauthNotice = resolveGatewaySwitchUnauthNotice(plan.label, isCloudAgent = false, switchError)
                                when {
                                    switchError == DashboardSessions.SWITCH_CANCELLED -> Unit
                                    switchError == null -> {
                                        uiState = uiState.copy(activeConnectionId = connection.id, notice = "已切换到「${plan.label}」")
                                        onBack()
                                    }
                                    unauthNotice != null -> {
                                        if (dashboard.isSwitchCurrent(ticket)) {
                                            uiState = uiState.copy(notice = unauthNotice)
                                        }
                                    }
                                    else -> throw IllegalStateException(switchError)
                                }
                            }
                            is GatewaySwitchPlan.SwitchViaSshTunnel -> {
                                val tunnel = client.connectSshTunnel(plan.connectionId)
                                if (!dashboard.isSwitchCurrent(ticket)) return@cancellableRunCatching
                                if (!tunnel.connected) {
                                    throw IllegalStateException("SSH 隧道未能建立连接")
                                }
                                val portNote = tunnel.localPort?.let { "（本地端口 $it）" }.orEmpty()
                                uiState =
                                    uiState.copy(
                                        notice = "SSH 隧道「${plan.label}」已就绪$portNote，当前对话仍连接原服务器",
                                    )
                            }
                            is GatewaySwitchPlan.FallbackToPicker -> {
                                if (dashboard.isSwitchCurrent(ticket)) {
                                    uiState = uiState.copy(notice = resolveGatewayFallbackNotice(plan.reason))
                                }
                            }
                        }
                    }

                override suspend fun startOAuth(connectionId: String) = cancellableRunCatching { client.startOAuth(connectionId) }

                @Suppress("unused")
                suspend fun completeOAuthCallback(
                    connectionId: String,
                    redirectUrl: String,
                ): Result<GatewayOAuthState> =
                    cancellableRunCatching { client.completeOAuth(connectionId, redirectUrl) }.also {
                        if (it.isSuccess) loadAll()
                    }

                override suspend fun revokeOAuth(connectionId: String) =
                    cancellableRunCatching { client.revokeOAuth(connectionId) }.also {
                        if (it.isSuccess) loadAll()
                    }

                override suspend fun saveSshConfig(
                    connectionId: String,
                    config: GatewaySshConfig,
                ) = cancellableRunCatching { client.saveSshConfig(connectionId, config) }.also {
                    if (it.isSuccess) loadAll()
                }

                override suspend fun deleteSshConfig(connectionId: String) =
                    cancellableRunCatching { client.deleteSshConfig(connectionId) }.also {
                        if (it.isSuccess) loadAll()
                    }

                override suspend fun refreshCloud(force: Boolean): Result<Unit> =
                    cancellableRunCatching {
                        wave2.refreshCloudMachines(refresh = force, authGen = uiAuth, onUnauthorized = onUnauthorized)
                        val agents = cancellableRunCatching { wave2.cloudDiscovery.fetchCloudAgents() }.getOrDefault(CloudAgentsSnapshot())
                        uiState = uiState.copy(cloudMachines = wave2.cloudSnapshot, cloudAgents = agents)
                    }

                override suspend fun wakeCloudAgent(
                    agentId: String,
                    accountId: String?,
                ): Result<CloudAgentActionResult> {
                    uiState = uiState.copy(busyAgentIds = uiState.busyAgentIds + agentId)
                    return try {
                        cancellableRunCatching { wave2.cloudDiscovery.startCloudAgent(agentId, accountId) }.also {
                            loadAll()
                        }
                    } finally {
                        uiState = uiState.copy(busyAgentIds = uiState.busyAgentIds - agentId)
                    }
                }

                override suspend fun connectCloudAgent(
                    agentId: String,
                    accountId: String?,
                    expectedSwitchSeq: Long?,
                ): Result<CloudAgentConnectResult> {
                    val dashboard = DashboardSessions.get(context)
                    val ticket = expectedSwitchSeq ?: dashboard.beginSwitch()
                    uiState = uiState.copy(busyAgentIds = uiState.busyAgentIds + agentId)
                    return try {
                        cancellableRunCatching { wave2.cloudDiscovery.connectCloudAgent(agentId, accountId) }
                            .onSuccess { connected ->
                                if (!dashboard.isSwitchCurrent(ticket)) return@onSuccess
                                val rawUrl = connected.dashboardUrl?.trim().orEmpty()
                                val validServer =
                                    if (connected.ok && rawUrl.isNotEmpty()) {
                                        (parseDashboardServer(rawUrl) as? DashboardServerInput.Valid)?.server
                                    } else {
                                        null
                                    }
                                if (validServer != null) {
                                    if (validServer.origin == api.origin) {
                                        uiState = uiState.copy(notice = "当前已连接到该云端实例")
                                    } else {
                                        if (!dashboard.isSwitchCurrent(ticket)) return@onSuccess
                                        if (validServer !in dashboard.servers) {
                                            dashboard.addServer(validServer)
                                        }
                                        if (!dashboard.isSwitchCurrent(ticket)) return@onSuccess
                                        val switchError = dashboard.switchTo(validServer, expectedSwitchSeq = ticket)
                                        var switchFailed = false
                                        val unauthNotice = resolveGatewaySwitchUnauthNotice("", isCloudAgent = true, switchError)
                                        when {
                                            switchError == DashboardSessions.SWITCH_CANCELLED -> Unit
                                            switchError == null -> {
                                                uiState = uiState.copy(notice = "已切换到云端实例")
                                                onBack()
                                                return@onSuccess
                                            }
                                            unauthNotice != null -> {
                                                if (dashboard.isSwitchCurrent(ticket)) {
                                                    uiState = uiState.copy(notice = unauthNotice)
                                                }
                                            }
                                            else -> {
                                                switchFailed = true
                                                if (dashboard.isSwitchCurrent(ticket)) {
                                                    uiState = uiState.copy(error = switchError)
                                                }
                                            }
                                        }
                                        if (dashboard.isSwitchCurrent(ticket)) loadAll(preserveError = switchFailed)
                                        return@onSuccess
                                    }
                                }
                                if (dashboard.isSwitchCurrent(ticket)) loadAll()
                            }
                    } finally {
                        uiState = uiState.copy(busyAgentIds = uiState.busyAgentIds - agentId)
                    }
                }
            }
        }
    GatewayConnectionScreen(
        state = uiState,
        actions = actions,
        onBack = onBack,
        onOpenOAuthUrl = onOpenOAuthUrl,
    )
}
