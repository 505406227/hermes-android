package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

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

/**
 * Tracks monotonic versions per connection so stale status refreshes never overwrite newer state.
 */
internal class ConnectionStateGuard {
    private var seq: Long = 0L
    private var registryEpoch: Long = 0L
    private val oauthVersions = mutableMapOf<String, Long>()
    private val sshVersions = mutableMapOf<String, Long>()

    @Synchronized
    fun nextRegistryEpoch(): Long = (++seq).also { registryEpoch = it }

    @Synchronized
    fun isRegistryCurrent(epoch: Long): Boolean = epoch == registryEpoch

    @Synchronized
    fun nextOAuthVersion(connectionId: String): Long = (++seq).also { oauthVersions[connectionId] = it }

    @Synchronized
    fun isOAuthCurrent(
        connectionId: String,
        version: Long,
    ): Boolean = version == oauthVersions[connectionId]

    @Synchronized
    fun nextSshVersion(connectionId: String): Long = (++seq).also { sshVersions[connectionId] = it }

    @Synchronized
    fun isSshCurrent(
        connectionId: String,
        version: Long,
    ): Boolean = version == sshVersions[connectionId]

    @Synchronized
    fun isAliveAndOAuthCurrent(
        connectionId: String,
        version: Long,
        validIds: Set<String>,
    ): Boolean = connectionId in validIds && isOAuthCurrent(connectionId, version)

    @Synchronized
    fun isAliveAndSshCurrent(
        connectionId: String,
        version: Long,
        validIds: Set<String>,
    ): Boolean = connectionId in validIds && isSshCurrent(connectionId, version)

    @Synchronized
    fun retainOnly(validIds: Set<String>) {
        oauthVersions.keys.retainAll(validIds)
        sshVersions.keys.retainAll(validIds)
    }
}

private class InFlightCounts {
    private val counts = mutableMapOf<String, Int>()

    @Synchronized
    fun enter(id: String): Set<String> {
        counts[id] = (counts[id] ?: 0) + 1
        return counts.keys.toSet()
    }

    @Synchronized
    fun exit(id: String): Set<String> {
        val next = (counts[id] ?: 0) - 1
        if (next <= 0) counts.remove(id) else counts[id] = next
        return counts.keys.toSet()
    }

    @Synchronized
    fun retainOnly(validIds: Set<String>): Set<String> {
        counts.keys.retainAll(validIds)
        return counts.keys.toSet()
    }
}

internal data class SshTunnelSwitchOutcome(
    val tunnel: GatewaySshTunnelStatus,
    val notice: String,
)

internal fun resolveSshTunnelSwitchNotice(
    label: String,
    tunnel: GatewaySshTunnelStatus,
): String {
    val hostNote =
        tunnel.host
            ?.takeIf { it.isNotBlank() }
            ?.let { " → $it" }
            .orEmpty()
    val portNote = tunnel.localPort?.let { "（宿主机本地端口 $it）" }.orEmpty()
    return "SSH 隧道「$label」$hostNote 已在当前 Gateway 主机上就绪$portNote。" +
        "由于后端未向本应用提供可直接切换的远端地址，当前对话仍连接原服务器。"
}

internal fun resolveSshTunnelSwitchOutcome(
    label: String,
    tunnel: GatewaySshTunnelStatus,
): Result<SshTunnelSwitchOutcome> {
    if (tunnel.surfaceUnsupported) {
        return Result.failure(GatewaySurfaceUnsupportedException())
    }
    if (!tunnel.connected) {
        return Result.failure(IllegalStateException("SSH 隧道「$label」未能建立连接，已保留当前服务器"))
    }
    return Result.success(
        SshTunnelSwitchOutcome(
            tunnel = tunnel,
            notice = resolveSshTunnelSwitchNotice(label, tunnel),
        ),
    )
}

internal fun resolveSshTunnelConnectAttempt(
    connectionId: String,
    label: String,
    result: Result<GatewaySshTunnelStatus>,
): Pair<GatewaySshTunnelStatus?, Result<SshTunnelSwitchOutcome>> {
    val tunnel =
        result.getOrElse { err ->
            val fallbackStatus =
                if (err is GatewaySurfaceUnsupportedException) {
                    GatewaySshTunnelStatus(connectionId = connectionId, connected = false, surfaceUnsupported = true)
                } else {
                    null
                }
            return fallbackStatus to Result.failure(err)
        }
    return tunnel to resolveSshTunnelSwitchOutcome(label, tunnel)
}

internal fun resolveSshTunnelDisconnectUpdate(
    connectionId: String,
    disconnected: Boolean,
    previous: GatewaySshTunnelStatus?,
): Pair<GatewaySshTunnelStatus?, String> =
    if (disconnected) {
        GatewaySshTunnelStatus(
            connectionId = connectionId,
            connected = false,
            host = previous?.host,
            remotePort = previous?.remotePort,
        ) to "已断开 Gateway 主机上的 SSH 隧道"
    } else {
        previous to "后端未报告 SSH 隧道已断开，请刷新状态确认"
    }

internal fun shouldAutoRefreshOAuthStatus(
    connection: SavedGatewayConnection,
    pendingOAuthIds: Set<String>,
    oauthStates: Map<String, GatewayOAuthState>,
): Boolean {
    if (connection.kind == GatewayConnectionKind.LOCAL) return false
    if (oauthStates[connection.id]?.surfaceUnsupported == true) return false
    return connection.authMode.equals("oauth", ignoreCase = true) ||
        connection.oauth != null ||
        connection.id in pendingOAuthIds ||
        connection.id in oauthStates ||
        (connection.authMode == null && !connection.hasToken && connection.kind != GatewayConnectionKind.SSH)
}

internal fun effectiveOAuthState(
    connection: SavedGatewayConnection,
    liveStates: Map<String, GatewayOAuthState>,
): GatewayOAuthState? = liveStates[connection.id] ?: connection.oauth

internal fun shouldShowOAuthCallbackInput(
    connectionId: String,
    oauthState: GatewayOAuthState?,
    pendingOAuthIds: Set<String>,
    dismissedOAuthInputIds: Set<String> = emptySet(),
): Boolean =
    connectionId !in dismissedOAuthInputIds &&
        (connectionId in pendingOAuthIds || oauthState?.pending == true)

internal fun shouldClearPendingOAuth(state: GatewayOAuthState): Boolean = state.connected && !state.pending

internal fun resolveOAuthCompletionNotice(state: GatewayOAuthState): String =
    when {
        state.connected && state.pending -> "已提交 OAuth 回调，授权仍在等待确认"
        state.connected -> "OAuth 授权已完成"
        else -> "已提交 OAuth 回调，当前仍未完成授权，请检查回调地址或重试"
    }

private val oauthExpiryFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

internal fun formatOAuthExpiryDisplay(
    state: GatewayOAuthState,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String? =
    state.expiresAtEpochSeconds?.let { epoch ->
        Instant.ofEpochSecond(epoch).atZone(zoneId).format(oauthExpiryFormatter)
    } ?: state.expiresAt?.takeIf { it.isNotBlank() }

internal fun GatewayConnectionsRegistry.toStartupPolicySnapshot(
    activeOrigin: HttpUrl,
    isLocalPhone: Boolean,
): GatewayStartupPolicySnapshot? {
    if (surfaceUnsupported) return null
    val byId = connections.associateBy { it.id }

    fun originOf(conn: SavedGatewayConnection?): String? {
        if (conn == null) return null
        val candidate =
            when (conn.kind) {
                GatewayConnectionKind.URL,
                GatewayConnectionKind.CLOUD,
                -> conn.url
                GatewayConnectionKind.LOCAL -> activeOrigin.toString().takeUnless { isLocalPhone }
                GatewayConnectionKind.SSH -> null
            }
        return normalizeGatewayStartupOriginKey(candidate)
    }

    val primary = primaryId?.let(byId::get) ?: connections.firstOrNull { it.isPrimary }
    val lastUsed = lastUsedId?.let(byId::get)
    return GatewayStartupPolicySnapshot(
        mode = launchMode,
        primaryOrigin = originOf(primary),
        lastUsedOrigin = originOf(lastUsed),
    )
}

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
            runCatching {
                GatewayConnectionClient(
                    origin = api.origin,
                    authenticatedClient = api.authenticatedHttpClient,
                    termuxEndpoint = api.termuxEndpoint,
                )
            }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("多 Gateway 与云端连接", onBack)
        return
    }
    val cloud =
        remember(api, wave2, uiAuth, api.services, api.nativeGateway.authenticationGeneration) {
            wave2.cloudPage(uiAuth, onUnauthorized)
        }
    DisposableEffect(cloud) { onDispose { cloud.close() } }
    val routeScope = rememberCoroutineScope()
    var uiState by remember(client, cloud) { mutableStateOf(GatewayConnectionsUiState(loading = true)) }
    val statusGuard = remember(client, cloud) { ConnectionStateGuard() }
    val refreshingOAuthCounts = remember(client, cloud) { InFlightCounts() }
    val completingOAuthCounts = remember(client, cloud) { InFlightCounts() }
    val revokingOAuthCounts = remember(client, cloud) { InFlightCounts() }
    val refreshingSshCounts = remember(client, cloud) { InFlightCounts() }
    val disconnectingSshCounts = remember(client, cloud) { InFlightCounts() }

    fun currentValidIds(): Set<String> = uiState.registry.connections.mapTo(mutableSetOf()) { it.id }

    fun applyOAuthStatus(
        connectionId: String,
        version: Long,
        status: GatewayOAuthState,
    ) {
        if (!statusGuard.isAliveAndOAuthCurrent(connectionId, version, currentValidIds())) return
        val nextPending =
            when {
                shouldClearPendingOAuth(status) -> uiState.pendingOAuthIds - connectionId
                status.pending -> uiState.pendingOAuthIds + connectionId
                else -> uiState.pendingOAuthIds
            }
        uiState =
            uiState.copy(
                oauthStates = uiState.oauthStates + (connectionId to status),
                pendingOAuthIds = nextPending,
            )
    }

    fun applySshStatus(
        connectionId: String,
        version: Long,
        status: GatewaySshTunnelStatus,
    ) {
        if (!statusGuard.isAliveAndSshCurrent(connectionId, version, currentValidIds())) return
        uiState = uiState.copy(sshTunnelStatuses = uiState.sshTunnelStatuses + (connectionId to status))
    }

    fun pruneRemovedConnections(validIds: Set<String>) {
        statusGuard.retainOnly(validIds)
        uiState =
            uiState.copy(
                oauthStates = uiState.oauthStates.filterKeys { it in validIds },
                pendingOAuthIds = uiState.pendingOAuthIds.filter { it in validIds }.toSet(),
                refreshingOAuthIds = refreshingOAuthCounts.retainOnly(validIds),
                completingOAuthIds = completingOAuthCounts.retainOnly(validIds),
                revokingOAuthIds = revokingOAuthCounts.retainOnly(validIds),
                sshTunnelStatuses = uiState.sshTunnelStatuses.filterKeys { it in validIds },
                refreshingSshIds = refreshingSshCounts.retainOnly(validIds),
                disconnectingSshIds = disconnectingSshCounts.retainOnly(validIds),
            )
    }

    fun mirrorLaunchPolicy(registry: GatewayConnectionsRegistry) {
        val dashboard = DashboardSessions.get(context)
        val stillActive =
            if (api.phone != null) dashboard.selected == null else dashboard.selected?.origin == api.origin
        if (!stillActive) return
        val snapshot = registry.toStartupPolicySnapshot(api.origin, api.phone != null) ?: return
        dashboard.saveGatewayLaunchPolicy(snapshot)
    }

    suspend fun loadAll(
        preserveError: Boolean = false,
        afterCloudAction: Boolean = false,
    ): Result<Unit> {
        cloud.refresh(includeMachines = false, afterAction = afterCloudAction)
        val epoch = statusGuard.nextRegistryEpoch()
        uiState = uiState.copy(loading = true, error = if (preserveError) uiState.error else null)
        return cancellableRunCatching {
            val registry = client.listConnections()
            if (!statusGuard.isRegistryCurrent(epoch)) return@cancellableRunCatching
            mirrorLaunchPolicy(registry)
            val validIds = registry.connections.mapTo(mutableSetOf()) { it.id }
            val activeId = resolveActiveGatewayConnectionId(registry.connections, api.origin, api.phone != null)
            val surfaceNotice =
                if (registry.surfaceUnsupported && !afterCloudAction) {
                    GATEWAY_SURFACE_UNSUPPORTED_MESSAGE
                } else {
                    uiState.notice
                }
            statusGuard.retainOnly(validIds)
            uiState =
                uiState.copy(
                    registry = registry,
                    activeConnectionId = activeId,
                    oauthStates = uiState.oauthStates.filterKeys { it in validIds },
                    pendingOAuthIds = uiState.pendingOAuthIds.filter { it in validIds }.toSet(),
                    refreshingOAuthIds = refreshingOAuthCounts.retainOnly(validIds),
                    completingOAuthIds = completingOAuthCounts.retainOnly(validIds),
                    revokingOAuthIds = revokingOAuthCounts.retainOnly(validIds),
                    sshTunnelStatuses = uiState.sshTunnelStatuses.filterKeys { it in validIds },
                    refreshingSshIds = refreshingSshCounts.retainOnly(validIds),
                    disconnectingSshIds = disconnectingSshCounts.retainOnly(validIds),
                    loading = false,
                    notice = surfaceNotice,
                )
            if (!registry.surfaceUnsupported) {
                val oauthTargets =
                    registry.connections.filter {
                        shouldAutoRefreshOAuthStatus(it, uiState.pendingOAuthIds, uiState.oauthStates)
                    }
                val sshTargets = registry.connections.filter { it.kind == GatewayConnectionKind.SSH }
                coroutineScope {
                    oauthTargets.forEach { conn ->
                        val version = statusGuard.nextOAuthVersion(conn.id)
                        launch {
                            cancellableRunCatching { client.getOAuthStatus(conn.id) }
                                .onSuccess { status -> applyOAuthStatus(conn.id, version, status) }
                        }
                    }
                    sshTargets.forEach { conn ->
                        val version = statusGuard.nextSshVersion(conn.id)
                        launch {
                            cancellableRunCatching { client.getSshTunnelStatus(conn.id) }
                                .onSuccess { status -> applySshStatus(conn.id, version, status) }
                        }
                    }
                }
            }
        }.onFailure { err ->
            if (statusGuard.isRegistryCurrent(epoch)) {
                uiState = uiState.copy(loading = false, error = if (preserveError) uiState.error else (err.message ?: "无法读取连接列表"))
            }
        }.also {
            if (afterCloudAction) cloud.awaitRefresh()
        }
    }
    LaunchedEffect(client, cloud) { loadAll() }
    val actions =
        remember(client, cloud, context, api, statusGuard) {
            object : GatewayConnectionActions {
                override suspend fun refreshAll() = loadAll()

                override suspend fun saveConnection(draft: GatewayConnectionDraft): Result<GatewaySaveResult> {
                    val epoch = statusGuard.nextRegistryEpoch()
                    return cancellableRunCatching { client.saveConnection(draft) }
                        .onSuccess {
                            if (statusGuard.isRegistryCurrent(epoch)) {
                                uiState = uiState.copy(registry = it.registry, loading = false)
                                mirrorLaunchPolicy(it.registry)
                            }
                        }.onFailure {
                            if (statusGuard.isRegistryCurrent(epoch) && uiState.loading) {
                                uiState = uiState.copy(loading = false)
                            }
                        }
                }

                override suspend fun deleteConnection(connectionId: String): Result<GatewayConnectionsRegistry> {
                    val epoch = statusGuard.nextRegistryEpoch()
                    return cancellableRunCatching { client.deleteConnection(connectionId) }
                        .onSuccess {
                            if (statusGuard.isRegistryCurrent(epoch)) {
                                uiState = uiState.copy(registry = it, loading = false)
                                pruneRemovedConnections(it.connections.mapTo(mutableSetOf()) { conn -> conn.id })
                                mirrorLaunchPolicy(it)
                            }
                        }.onFailure {
                            if (statusGuard.isRegistryCurrent(epoch) && uiState.loading) {
                                uiState = uiState.copy(loading = false)
                            }
                        }
                }

                override suspend fun setPrimary(connectionId: String): Result<GatewayConnectionsRegistry> {
                    val epoch = statusGuard.nextRegistryEpoch()
                    return cancellableRunCatching { client.setPrimary(connectionId) }
                        .onSuccess {
                            if (statusGuard.isRegistryCurrent(epoch)) {
                                uiState = uiState.copy(registry = it, loading = false)
                                mirrorLaunchPolicy(it)
                            }
                        }.onFailure {
                            if (statusGuard.isRegistryCurrent(epoch) && uiState.loading) {
                                uiState = uiState.copy(loading = false)
                            }
                        }
                }

                override suspend fun setLaunchMode(mode: GatewayLaunchMode): Result<GatewayConnectionsRegistry> {
                    val epoch = statusGuard.nextRegistryEpoch()
                    return cancellableRunCatching { client.setLaunchMode(mode) }
                        .onSuccess {
                            if (statusGuard.isRegistryCurrent(epoch)) {
                                uiState = uiState.copy(registry = it, loading = false)
                                mirrorLaunchPolicy(it)
                            }
                        }.onFailure {
                            if (statusGuard.isRegistryCurrent(epoch) && uiState.loading) {
                                uiState = uiState.copy(loading = false)
                            }
                        }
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

                override fun canBeginCloudAction(
                    agentId: String,
                    accountId: String?,
                ): Boolean = (accountId to agentId) !in uiState.cloudOperations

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
                                        if (dashboard.isSwitchCurrent(ticket)) {
                                            statusGuard.nextRegistryEpoch()
                                            uiState = uiState.copy(registry = updated, loading = false)
                                            mirrorLaunchPolicy(updated)
                                        }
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
                                        if (dashboard.isSwitchCurrent(ticket)) {
                                            statusGuard.nextRegistryEpoch()
                                            uiState = uiState.copy(registry = updated, loading = false)
                                            mirrorLaunchPolicy(updated)
                                        }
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
                                        if (dashboard.selected?.origin == plan.server.origin && uiState.registry.connections.isNotEmpty()) {
                                            uiState.registry
                                                .toStartupPolicySnapshot(api.origin, api.phone != null)
                                                ?.copy(lastUsedOrigin = normalizeGatewayStartupOriginKey(plan.server.originKey))
                                                ?.let(dashboard::saveGatewayLaunchPolicy)
                                        }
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
                                val sshVersion = statusGuard.nextSshVersion(plan.connectionId)
                                val rawResult = cancellableRunCatching { client.connectSshTunnel(plan.connectionId) }
                                val (statusToApply, outcomeResult) =
                                    resolveSshTunnelConnectAttempt(plan.connectionId, plan.label, rawResult)
                                if (statusToApply != null) {
                                    applySshStatus(plan.connectionId, sshVersion, statusToApply)
                                }
                                val outcome = outcomeResult.getOrThrow()
                                if (!dashboard.isSwitchCurrent(ticket)) return@cancellableRunCatching
                                uiState = uiState.copy(notice = outcome.notice)
                            }
                            is GatewaySwitchPlan.FallbackToPicker -> {
                                if (dashboard.isSwitchCurrent(ticket)) {
                                    uiState = uiState.copy(notice = resolveGatewayFallbackNotice(plan.reason))
                                }
                            }
                        }
                    }

                override suspend fun startOAuth(connectionId: String): Result<GatewayOAuthStartResult> {
                    val version = statusGuard.nextOAuthVersion(connectionId)
                    return cancellableRunCatching { client.startOAuth(connectionId) }
                        .onSuccess { started ->
                            if (statusGuard.isAliveAndOAuthCurrent(connectionId, version, currentValidIds())) {
                                val previous = uiState.oauthStates[connectionId]
                                val pendingState =
                                    previous?.copy(pending = true, provider = previous.provider ?: started.provider)
                                        ?: GatewayOAuthState(connected = false, provider = started.provider, pending = true)
                                uiState =
                                    uiState.copy(
                                        oauthStates = uiState.oauthStates + (connectionId to pendingState),
                                        pendingOAuthIds = uiState.pendingOAuthIds + connectionId,
                                    )
                            }
                        }
                }

                override suspend fun refreshOAuthStatus(connectionId: String): Result<GatewayOAuthState> {
                    val version = statusGuard.nextOAuthVersion(connectionId)
                    uiState = uiState.copy(refreshingOAuthIds = refreshingOAuthCounts.enter(connectionId))
                    return try {
                        cancellableRunCatching { client.getOAuthStatus(connectionId) }
                            .onSuccess { status -> applyOAuthStatus(connectionId, version, status) }
                    } finally {
                        uiState = uiState.copy(refreshingOAuthIds = refreshingOAuthCounts.exit(connectionId))
                    }
                }

                override suspend fun completeOAuth(
                    connectionId: String,
                    redirectUrl: String,
                ): Result<GatewayOAuthState> {
                    val version = statusGuard.nextOAuthVersion(connectionId)
                    uiState = uiState.copy(completingOAuthIds = completingOAuthCounts.enter(connectionId))
                    val result =
                        try {
                            cancellableRunCatching { client.completeOAuth(connectionId, redirectUrl) }
                                .onSuccess { status ->
                                    if (statusGuard.isAliveAndOAuthCurrent(connectionId, version, currentValidIds())) {
                                        val nextPending =
                                            if (shouldClearPendingOAuth(status)) {
                                                uiState.pendingOAuthIds - connectionId
                                            } else {
                                                uiState.pendingOAuthIds + connectionId
                                            }
                                        uiState =
                                            uiState.copy(
                                                oauthStates = uiState.oauthStates + (connectionId to status),
                                                pendingOAuthIds = nextPending,
                                                notice = resolveOAuthCompletionNotice(status),
                                            )
                                    }
                                }
                        } finally {
                            uiState = uiState.copy(completingOAuthIds = completingOAuthCounts.exit(connectionId))
                        }
                    if (result.isSuccess) {
                        routeScope.launch { loadAll() }
                    }
                    return result
                }

                override suspend fun revokeOAuth(connectionId: String): Result<GatewayOAuthState> {
                    val version = statusGuard.nextOAuthVersion(connectionId)
                    uiState = uiState.copy(revokingOAuthIds = revokingOAuthCounts.enter(connectionId))
                    val result =
                        try {
                            cancellableRunCatching { client.revokeOAuth(connectionId) }
                                .onSuccess { status ->
                                    if (statusGuard.isAliveAndOAuthCurrent(connectionId, version, currentValidIds())) {
                                        uiState =
                                            uiState.copy(
                                                oauthStates = uiState.oauthStates + (connectionId to status),
                                                pendingOAuthIds = uiState.pendingOAuthIds - connectionId,
                                            )
                                    }
                                }
                        } finally {
                            uiState = uiState.copy(revokingOAuthIds = revokingOAuthCounts.exit(connectionId))
                        }
                    if (result.isSuccess) loadAll()
                    return result
                }

                override suspend fun getSshTunnelStatus(connectionId: String): Result<GatewaySshTunnelStatus> {
                    val version = statusGuard.nextSshVersion(connectionId)
                    uiState = uiState.copy(refreshingSshIds = refreshingSshCounts.enter(connectionId))
                    return try {
                        cancellableRunCatching { client.getSshTunnelStatus(connectionId) }
                            .onSuccess { status -> applySshStatus(connectionId, version, status) }
                    } finally {
                        uiState = uiState.copy(refreshingSshIds = refreshingSshCounts.exit(connectionId))
                    }
                }

                override suspend fun disconnectSshTunnel(connectionId: String): Result<Boolean> {
                    val version = statusGuard.nextSshVersion(connectionId)
                    val previous = uiState.sshTunnelStatuses[connectionId]
                    uiState = uiState.copy(disconnectingSshIds = disconnectingSshCounts.enter(connectionId))
                    return try {
                        cancellableRunCatching { client.disconnectSshTunnel(connectionId) }
                            .onSuccess { disconnected ->
                                if (statusGuard.isAliveAndSshCurrent(connectionId, version, currentValidIds())) {
                                    val (updated, notice) = resolveSshTunnelDisconnectUpdate(connectionId, disconnected, previous)
                                    uiState =
                                        uiState.copy(
                                            sshTunnelStatuses =
                                                if (updated != null) {
                                                    uiState.sshTunnelStatuses + (connectionId to updated)
                                                } else {
                                                    uiState.sshTunnelStatuses
                                                },
                                            notice = notice,
                                        )
                                }
                            }
                    } finally {
                        uiState = uiState.copy(disconnectingSshIds = disconnectingSshCounts.exit(connectionId))
                    }
                }

                override suspend fun saveSshConfig(
                    connectionId: String,
                    config: GatewaySshConfig,
                ) = cancellableRunCatching { client.saveSshConfig(connectionId, config) }.also {
                    if (it.isSuccess) loadAll()
                }

                override suspend fun deleteSshConfig(connectionId: String): Result<Boolean> {
                    val version = statusGuard.nextSshVersion(connectionId)
                    val previous = uiState.sshTunnelStatuses[connectionId]
                    val result =
                        cancellableRunCatching { client.deleteSshConfig(connectionId) }
                            .onSuccess { disconnected ->
                                if (statusGuard.isAliveAndSshCurrent(connectionId, version, currentValidIds())) {
                                    val (updated, notice) = resolveSshTunnelDisconnectUpdate(connectionId, disconnected, previous)
                                    uiState =
                                        uiState.copy(
                                            sshTunnelStatuses =
                                                if (updated != null) {
                                                    uiState.sshTunnelStatuses + (connectionId to updated)
                                                } else {
                                                    uiState.sshTunnelStatuses
                                                },
                                            notice = notice,
                                        )
                                }
                            }
                    if (result.isSuccess) loadAll()
                    return result
                }

                override suspend fun refreshCloud(force: Boolean): Result<Unit> =
                    cancellableRunCatching { cloud.refresh(includeMachines = force) }

                override fun stopCloudRefresh() = cloud.stop()

                override suspend fun wakeCloudAgent(
                    agentId: String,
                    accountId: String?,
                ): Result<CloudAgentActionResult> {
                    val target = accountId to agentId
                    if (target in uiState.cloudOperations) return Result.failure(ApiException("该实例的操作仍在进行"))
                    uiState = uiState.copy(cloudOperations = uiState.cloudOperations + (target to CloudOperation.Wake), notice = null)
                    return try {
                        cloud
                            .perform(CloudOperation.Wake, agentId, accountId, CloudAgentActionResult::ok) { guard ->
                                wave2.cloudDiscovery.startCloudAgent(agentId, accountId, guard)
                            }.onSuccess {
                                uiState = uiState.copy(notice = "已提交唤醒请求，请查看实例状态")
                                loadAll(afterCloudAction = true)
                            }
                    } finally {
                        uiState = uiState.copy(cloudOperations = uiState.cloudOperations - target)
                    }
                }

                override suspend fun connectCloudAgent(
                    agentId: String,
                    accountId: String?,
                    expectedSwitchSeq: Long?,
                ): Result<CloudAgentConnectResult> {
                    val dashboard = DashboardSessions.get(context)
                    val target = accountId to agentId
                    if (target in uiState.cloudOperations) return Result.failure(ApiException("该实例的操作仍在进行"))
                    val ticket = expectedSwitchSeq ?: dashboard.beginSwitch()
                    uiState = uiState.copy(cloudOperations = uiState.cloudOperations + (target to CloudOperation.Connect), notice = null)
                    return try {
                        cloud
                            .perform(
                                CloudOperation.Connect,
                                agentId,
                                accountId,
                                CloudAgentConnectResult::ok,
                                selected = { dashboard.isSwitchCurrent(ticket) },
                            ) { guard ->
                                wave2.cloudDiscovery.connectCloudAgent(agentId, accountId, guard)
                            }.onSuccess { connected ->
                                if (!dashboard.isSwitchCurrent(ticket)) return@onSuccess
                                if (!cloud.stillListed(agentId, accountId)) {
                                    uiState = uiState.copy(notice = "云端已接受连接请求，实例列表已变化，已保留当前连接")
                                    cloud.refresh(includeMachines = false, afterAction = true)
                                    cloud.awaitRefresh()
                                    return@onSuccess
                                }
                                val rawUrl = connected.dashboardUrl?.trim().orEmpty()
                                val validServer =
                                    if (connected.ok && rawUrl.isNotEmpty()) {
                                        (parseDashboardServer(rawUrl) as? DashboardServerInput.Valid)?.server
                                    } else {
                                        null
                                    }
                                if (validServer == null) {
                                    return Result.failure(ApiException("云端未返回可用的实例地址，已保留当前连接", maybeAccepted = true))
                                } else {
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
                                        if (dashboard.isSwitchCurrent(ticket)) {
                                            loadAll(preserveError = switchFailed, afterCloudAction = true)
                                        }
                                        return@onSuccess
                                    }
                                }
                                if (dashboard.isSwitchCurrent(ticket)) loadAll(afterCloudAction = true)
                            }
                    } finally {
                        uiState = uiState.copy(cloudOperations = uiState.cloudOperations - target)
                    }
                }
            }
        }
    key(cloud) {
        GatewayConnectionScreen(
            state =
                uiState.copy(
                    cloudMachines = cloud.machines,
                    cloudAgents = cloud.instances,
                    cloudLoading = cloud.loading,
                    cloudCanStop = cloud.canStop,
                    cloudStopped = cloud.stopped,
                    cloudSharedLoading = cloud.sharedLoading,
                ),
            actions = actions,
            onBack = onBack,
            onOpenOAuthUrl = onOpenOAuthUrl,
        )
    }
}
