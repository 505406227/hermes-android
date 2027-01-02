package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.hermes.android.designsystem.HermesShimmerCard
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.HermesStateBanner
import app.hermes.android.designsystem.HermesStateTone
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

@Immutable
internal data class GatewayConnectionsUiState(
    val registry: GatewayConnectionsRegistry = GatewayConnectionsRegistry(),
    val activeConnectionId: String? = null,
    val probes: Map<String, GatewayProbeResult> = emptyMap(),
    val probingIds: Set<String> = emptySet(),
    val oauthStates: Map<String, GatewayOAuthState> = emptyMap(),
    val refreshingOAuthIds: Set<String> = emptySet(),
    val completingOAuthIds: Set<String> = emptySet(),
    val revokingOAuthIds: Set<String> = emptySet(),
    val pendingOAuthIds: Set<String> = emptySet(),
    val sshTunnelStatuses: Map<String, GatewaySshTunnelStatus> = emptyMap(),
    val refreshingSshIds: Set<String> = emptySet(),
    val disconnectingSshIds: Set<String> = emptySet(),
    val cloudMachines: CloudMachinesSnapshot = CloudMachinesSnapshot(),
    val cloudAgents: CloudAgentsSnapshot = CloudAgentsSnapshot(),
    val cloudLoading: Boolean = false,
    val cloudCanStop: Boolean = false,
    val cloudStopped: Boolean = false,
    val cloudSharedLoading: Boolean = false,
    val cloudOperations: Map<Pair<String?, String>, CloudOperation> = emptyMap(),
    val loading: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
)

internal interface GatewayConnectionActions {
    suspend fun refreshAll(): Result<Unit>

    suspend fun saveConnection(draft: GatewayConnectionDraft): Result<GatewaySaveResult>

    suspend fun deleteConnection(connectionId: String): Result<GatewayConnectionsRegistry>

    suspend fun setPrimary(connectionId: String): Result<GatewayConnectionsRegistry>

    suspend fun setLaunchMode(mode: GatewayLaunchMode): Result<GatewayConnectionsRegistry>

    suspend fun testConnection(connectionId: String): Result<GatewayProbeResult>

    fun beginSwitch(): Long = 0L

    fun canBeginCloudAction(
        agentId: String,
        accountId: String?,
    ): Boolean = true

    fun isSwitchCurrent(ticket: Long): Boolean = true

    suspend fun switchConnection(
        connection: SavedGatewayConnection,
        expectedSwitchSeq: Long? = null,
    ): Result<Unit>

    suspend fun startOAuth(connectionId: String): Result<GatewayOAuthStartResult>

    suspend fun refreshOAuthStatus(connectionId: String): Result<GatewayOAuthState> =
        Result.failure(UnsupportedOperationException("当前页面未启用 OAuth 状态刷新"))

    suspend fun completeOAuth(
        connectionId: String,
        redirectUrl: String,
    ): Result<GatewayOAuthState> = Result.failure(UnsupportedOperationException("当前页面未启用 OAuth 回调提交"))

    suspend fun revokeOAuth(connectionId: String): Result<GatewayOAuthState>

    suspend fun getSshTunnelStatus(connectionId: String): Result<GatewaySshTunnelStatus> =
        Result.failure(UnsupportedOperationException("当前页面未启用 SSH 隧道状态查询"))

    suspend fun disconnectSshTunnel(connectionId: String): Result<Boolean> =
        Result.failure(UnsupportedOperationException("当前页面未启用 SSH 隧道断开"))

    suspend fun saveSshConfig(
        connectionId: String,
        config: GatewaySshConfig,
    ): Result<GatewaySshConfig>

    suspend fun deleteSshConfig(connectionId: String): Result<Boolean>

    suspend fun refreshCloud(force: Boolean): Result<Unit>

    fun stopCloudRefresh() = Unit

    suspend fun wakeCloudAgent(
        agentId: String,
        accountId: String?,
    ): Result<CloudAgentActionResult>

    suspend fun connectCloudAgent(
        agentId: String,
        accountId: String?,
        expectedSwitchSeq: Long? = null,
    ): Result<CloudAgentConnectResult>
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GatewayConnectionScreen(
    state: GatewayConnectionsUiState,
    actions: GatewayConnectionActions,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenOAuthUrl: ((GatewayOAuthStartResult) -> Unit)? = null,
    isLocalPhone: Boolean? = null,
) {
    SelfAppControlGuard.ProtectScreen()
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val cloudResources = androidx.compose.ui.platform.LocalResources.current
    var editingDraft by remember { mutableStateOf<GatewayConnectionDraft?>(null) }
    var editingSshFor by remember { mutableStateOf<SavedGatewayConnection?>(null) }
    var pendingDelete by remember { mutableStateOf<SavedGatewayConnection?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var dialogSubmitting by remember { mutableStateOf(false) }
    var dialogError by remember { mutableStateOf<String?>(null) }
    var awaitingOAuthConnectionId by remember { mutableStateOf<String?>(null) }
    var localPendingOAuthIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var dismissedOAuthInputIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val resumeTarget = awaitingOAuthConnectionId
        if (resumeTarget != null) {
            awaitingOAuthConnectionId = null
            if (state.registry.connections.any { it.id == resumeTarget }) {
                scope.launch {
                    actions
                        .refreshOAuthStatus(resumeTarget)
                        .onSuccess { status ->
                            if (shouldClearPendingOAuth(status)) {
                                localPendingOAuthIds = localPendingOAuthIds - resumeTarget
                                dismissedOAuthInputIds = dismissedOAuthInputIds - resumeTarget
                            }
                        }.onFailure { err ->
                            if (err is UnsupportedOperationException) {
                                actions.refreshAll().onFailure { refreshErr ->
                                    actionError = refreshErr.message ?: "刷新失败"
                                }
                            } else {
                                actionError = err.message ?: "刷新 OAuth 状态失败"
                            }
                        }
                }
            }
        }
    }

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(scheme.surface)
                .statusBarsPadding()
                .displayCutoutPadding()
                .imePadding(),
    ) {
        HermesPageTopBar(
            title = "服务器与 Gateway",
            onBack = onBack,
            action = {
                HermesButton(
                    text = "新增",
                    onClick = {
                        dialogError = null
                        editingDraft =
                            GatewayConnectionDraft(
                                label = "",
                                kind = GatewayConnectionKind.URL,
                            )
                    },
                    style = HermesButtonStyle.Primary,
                    leadingIcon = AppIconName.Add,
                )
            },
        )
        RefreshableContent(
            refreshing = state.loading,
            onRefresh = {
                actionError = null
                scope.launch {
                    actions.refreshAll().onFailure { actionError = it.message ?: "刷新失败" }
                }
            },
            modifier = Modifier.fillMaxWidth().weight(1f),
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                (actionError ?: state.error)?.let { err ->
                    HermesStateBanner(title = err, tone = HermesStateTone.Error)
                }
                state.notice?.let { info ->
                    HermesStateBanner(title = info, tone = HermesStateTone.Ok)
                }

                LaunchPolicyCard(
                    registry = state.registry,
                    activeConnectionId = state.activeConnectionId,
                    enabled = !state.loading,
                    onSelect = { mode ->
                        actionError = null
                        scope.launch {
                            actions.setLaunchMode(mode).onFailure { actionError = it.message ?: "未能更新启动策略" }
                        }
                    },
                )

                SavedGatewaysSection(
                    registry = state.registry,
                    loading = state.loading,
                    activeConnectionId = state.activeConnectionId,
                    probes = state.probes,
                    probingIds = state.probingIds,
                    oauthStates = state.oauthStates,
                    refreshingOAuthIds = state.refreshingOAuthIds,
                    completingOAuthIds = state.completingOAuthIds,
                    revokingOAuthIds = state.revokingOAuthIds,
                    pendingOAuthIds = state.pendingOAuthIds + localPendingOAuthIds,
                    dismissedOAuthInputIds = dismissedOAuthInputIds,
                    sshTunnelStatuses = state.sshTunnelStatuses,
                    refreshingSshIds = state.refreshingSshIds,
                    disconnectingSshIds = state.disconnectingSshIds,
                    isLocalPhone = isLocalPhone,
                    onTest = { conn ->
                        actionError = null
                        scope.launch {
                            actions.testConnection(conn.id).onFailure { actionError = it.message ?: "连接检测失败" }
                        }
                    },
                    onSetPrimary = { conn ->
                        actionError = null
                        scope.launch {
                            actions.setPrimary(conn.id).onFailure { actionError = it.message ?: "未能设为主服务器" }
                        }
                    },
                    onSwitch = { conn ->
                        actionError = null
                        val ticket = actions.beginSwitch()
                        scope.launch {
                            actions.switchConnection(conn, ticket).onFailure {
                                if (actions.isSwitchCurrent(ticket)) actionError = it.message ?: "切换服务器失败"
                            }
                        }
                    },
                    onEdit = { conn ->
                        dialogError = null
                        val confirmedHttp =
                            conn.url?.takeIf { url ->
                                (enteredDashboardAddress(url, allowConfirmedPrivateHttp = true) as? DashboardServerInput.Valid)
                                    ?.server
                                    ?.isCleartextHttp == true
                            } != null
                        editingDraft =
                            GatewayConnectionDraft(
                                id = conn.id,
                                label = conn.label,
                                kind = conn.kind,
                                url = conn.url,
                                ssh = conn.ssh,
                                keepExistingToken = conn.hasToken,
                                allowConfirmedPrivateHttp = confirmedHttp,
                            )
                    },
                    onEditSsh = { conn ->
                        dialogError = null
                        editingSshFor = conn
                    },
                    onRefreshSshTunnel = { conn ->
                        actionError = null
                        scope.launch {
                            actions.getSshTunnelStatus(conn.id).onFailure { actionError = it.message ?: "查询 SSH 隧道状态失败" }
                        }
                    },
                    onDisconnectSshTunnel = { conn ->
                        actionError = null
                        scope.launch {
                            actions.disconnectSshTunnel(conn.id).onFailure { actionError = it.message ?: "断开 SSH 隧道失败" }
                        }
                    },
                    onStartOAuth = { conn ->
                        actionError = null
                        scope.launch {
                            actions
                                .startOAuth(conn.id)
                                .onSuccess { started ->
                                    awaitingOAuthConnectionId = conn.id
                                    localPendingOAuthIds = localPendingOAuthIds + conn.id
                                    dismissedOAuthInputIds = dismissedOAuthInputIds - conn.id
                                    onOpenOAuthUrl?.invoke(started)
                                }.onFailure { actionError = it.message ?: "无法发起 OAuth 授权" }
                        }
                    },
                    onRefreshOAuth = { conn ->
                        actionError = null
                        scope.launch {
                            actions
                                .refreshOAuthStatus(conn.id)
                                .onSuccess { status ->
                                    if (shouldClearPendingOAuth(status)) {
                                        localPendingOAuthIds = localPendingOAuthIds - conn.id
                                        dismissedOAuthInputIds = dismissedOAuthInputIds - conn.id
                                    }
                                }.onFailure { actionError = it.message ?: "刷新 OAuth 状态失败" }
                        }
                    },
                    onCompleteOAuth = { conn, redirectUrl, onSuccess, onError ->
                        actionError = null
                        scope.launch {
                            actions
                                .completeOAuth(conn.id, redirectUrl)
                                .onSuccess { status ->
                                    val cleared = shouldClearPendingOAuth(status)
                                    if (cleared) {
                                        localPendingOAuthIds = localPendingOAuthIds - conn.id
                                        dismissedOAuthInputIds = dismissedOAuthInputIds - conn.id
                                    }
                                    onSuccess(cleared)
                                }.onFailure { err ->
                                    onError(err.message ?: "完成 OAuth 授权失败")
                                }
                        }
                    },
                    onDismissOAuthCallback = { conn ->
                        localPendingOAuthIds = localPendingOAuthIds - conn.id
                        dismissedOAuthInputIds = dismissedOAuthInputIds + conn.id
                    },
                    onRevokeOAuth = { conn ->
                        actionError = null
                        scope.launch {
                            actions
                                .revokeOAuth(conn.id)
                                .onSuccess {
                                    localPendingOAuthIds = localPendingOAuthIds - conn.id
                                    dismissedOAuthInputIds = dismissedOAuthInputIds - conn.id
                                }.onFailure { actionError = it.message ?: "解除 OAuth 失败" }
                        }
                    },
                    onRequestDelete = { conn -> pendingDelete = conn },
                )

                HostedCloudSection(
                    machines = state.cloudMachines,
                    agents = state.cloudAgents,
                    loading = state.cloudLoading,
                    canStop = state.cloudCanStop,
                    stopped = state.cloudStopped,
                    sharedLoading = state.cloudSharedLoading,
                    onStop = actions::stopCloudRefresh,
                    operations = state.cloudOperations,
                    onRefresh = {
                        actionError = null
                        scope.launch {
                            actions.refreshCloud(force = true).onFailure { actionError = it.message ?: "刷新云主机失败" }
                        }
                    },
                    onWake = { id, accountId ->
                        if (actions.canBeginCloudAction(id, accountId)) {
                            actionError = null
                            val errResources = cloudResources
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                actions.wakeCloudAgent(id, accountId).onFailure {
                                    actionError = it.cloudActionProblem(errResources, CloudOperation.Wake)
                                }
                            }
                        }
                    },
                    onConnect = { id, accountId ->
                        if (actions.canBeginCloudAction(id, accountId)) {
                            val ticket = actions.beginSwitch()
                            actionError = null
                            val errResources = cloudResources
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                actions.connectCloudAgent(id, accountId, ticket).onFailure {
                                    if (actions.isSwitchCurrent(ticket)) {
                                        actionError = it.cloudActionProblem(errResources, CloudOperation.Connect)
                                    }
                                }
                            }
                        }
                    },
                )

                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    editingDraft?.let { draft ->
        GatewayConnectionEditorDialog(
            initial = draft,
            submitting = dialogSubmitting,
            submitError = dialogError,
            onClearSubmitError = { dialogError = null },
            onDismiss = {
                if (!dialogSubmitting) {
                    dialogError = null
                    editingDraft = null
                }
            },
            onSave = { updated ->
                if (dialogSubmitting) return@GatewayConnectionEditorDialog
                dialogSubmitting = true
                dialogError = null
                scope.launch {
                    actions
                        .saveConnection(updated)
                        .onSuccess {
                            dialogSubmitting = false
                            dialogError = null
                            editingDraft = null
                        }.onFailure {
                            dialogSubmitting = false
                            dialogError = it.message ?: "保存连接失败"
                        }
                }
            },
        )
    }

    editingSshFor?.let { conn ->
        GatewaySshConfigDialog(
            connection = conn,
            submitting = dialogSubmitting,
            submitError = dialogError,
            onClearSubmitError = { dialogError = null },
            onDismiss = {
                if (!dialogSubmitting) {
                    dialogError = null
                    editingSshFor = null
                }
            },
            onSave = { config ->
                if (dialogSubmitting) return@GatewaySshConfigDialog
                dialogSubmitting = true
                dialogError = null
                scope.launch {
                    actions
                        .saveSshConfig(conn.id, config)
                        .onSuccess {
                            dialogSubmitting = false
                            dialogError = null
                            editingSshFor = null
                        }.onFailure {
                            dialogSubmitting = false
                            dialogError = it.message ?: "保存 SSH 配置失败"
                        }
                }
            },
            onDelete =
                if (conn.ssh != null) {
                    {
                        if (!dialogSubmitting) {
                            dialogSubmitting = true
                            dialogError = null
                            scope.launch {
                                actions
                                    .deleteSshConfig(conn.id)
                                    .onSuccess {
                                        dialogSubmitting = false
                                        dialogError = null
                                        editingSshFor = null
                                    }.onFailure {
                                        dialogSubmitting = false
                                        dialogError = it.message ?: "移除 SSH 配置失败"
                                    }
                            }
                        }
                    }
                } else {
                    null
                },
        )
    }

    pendingDelete?.let { conn ->
        SettingsConfirmDialog(
            title = "移除连接？",
            impact = "将从已保存列表中移除「${conn.label}」，不会删除远端会话。",
            confirmLabel = "确认移除",
            destructive = true,
            onConfirm = {
                val target = conn
                pendingDelete = null
                scope.launch {
                    actions
                        .deleteConnection(target.id)
                        .onSuccess {
                            localPendingOAuthIds = localPendingOAuthIds - target.id
                            dismissedOAuthInputIds = dismissedOAuthInputIds - target.id
                            if (awaitingOAuthConnectionId == target.id) {
                                awaitingOAuthConnectionId = null
                            }
                        }.onFailure {
                            actionError = it.message ?: "移除连接失败"
                        }
                }
            },
            onDismiss = { pendingDelete = null },
        )
    }
}

private fun humanizeGatewayCapability(slug: String): String =
    when (slug.trim().lowercase()) {
        "chat", "messages" -> "对话"
        "files", "workspace" -> "文件"
        "mcp" -> "MCP 工具"
        "skills" -> "技能"
        "plugins" -> "插件"
        "cron", "schedules", "routines" -> "定时任务"
        "ssh", "ssh_tunnel" -> "SSH 隧道"
        "oauth" -> "OAuth 授权"
        "cloud", "hosted" -> "云端托管"
        "terminal", "shell" -> "终端"
        "browser", "web" -> "浏览器"
        "voice", "audio" -> "语音"
        "memory" -> "记忆"
        "multi_gateway", "gateway_connections" -> "多节点管理"
        "relay", "push" -> "远程提醒"
        else -> slug.trim()
    }

internal fun formatLaunchTargetPreview(
    registry: GatewayConnectionsRegistry,
    localFallbackId: String? = null,
): String? {
    if (registry.surfaceUnsupported || registry.connections.isEmpty()) return null
    val resolved = GatewayLaunchResolver.resolveStartupTarget(registry, localFallbackId) ?: return null
    val byId = registry.connections.associateBy { it.id }
    val preferredPrimary = registry.primaryId?.let(byId::get) ?: registry.connections.firstOrNull { it.isPrimary }
    val preferredLastUsed = registry.lastUsedId?.let(byId::get)
    val suffix =
        when (registry.launchMode) {
            GatewayLaunchMode.PRIMARY ->
                if (preferredPrimary != null) {
                    ""
                } else {
                    val reason = if (registry.primaryId != null) "主服务器已移除" else "尚未设置主服务器"
                    val targetHint = if (preferredLastUsed?.id == resolved.id) "，已回退到上次使用" else "，已回退"
                    "（$reason$targetHint）"
                }
            GatewayLaunchMode.LAST_USED ->
                if (preferredLastUsed != null) {
                    ""
                } else {
                    val reason = if (registry.lastUsedId != null) "上次使用的服务器已移除" else "尚无上次使用记录"
                    val targetHint = if (preferredPrimary?.id == resolved.id) "，已回退到主服务器" else "，已回退"
                    "（$reason$targetHint）"
                }
        }
    return "下次启动默认连接：${resolved.label}$suffix"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LaunchPolicyCard(
    registry: GatewayConnectionsRegistry,
    activeConnectionId: String?,
    enabled: Boolean,
    onSelect: (GatewayLaunchMode) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val current = registry.launchMode
    val localFallbackId =
        activeConnectionId ?: registry.connections.firstOrNull { it.kind == GatewayConnectionKind.LOCAL }?.id
    val nextTargetPreview = formatLaunchTargetPreview(registry, localFallbackId)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.surfaceContainer)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "启动连接策略",
            style = MaterialTheme.typography.titleSmall,
            color = scheme.onSurface,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            GatewayLaunchMode.entries.forEach { mode ->
                HermesFilterChip(
                    label = mode.label,
                    selected = mode == current,
                    enabled = enabled,
                    onClick = { if (enabled && mode != current) onSelect(mode) },
                )
            }
        }
        Text(
            text = current.description,
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )
        nextTargetPreview?.let { preview ->
            Text(
                text = preview,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SavedGatewaysSection(
    registry: GatewayConnectionsRegistry,
    loading: Boolean,
    activeConnectionId: String?,
    probes: Map<String, GatewayProbeResult>,
    probingIds: Set<String>,
    oauthStates: Map<String, GatewayOAuthState>,
    refreshingOAuthIds: Set<String>,
    completingOAuthIds: Set<String>,
    revokingOAuthIds: Set<String>,
    pendingOAuthIds: Set<String>,
    dismissedOAuthInputIds: Set<String>,
    sshTunnelStatuses: Map<String, GatewaySshTunnelStatus>,
    refreshingSshIds: Set<String>,
    disconnectingSshIds: Set<String>,
    isLocalPhone: Boolean? = null,
    onTest: (SavedGatewayConnection) -> Unit,
    onSetPrimary: (SavedGatewayConnection) -> Unit,
    onSwitch: (SavedGatewayConnection) -> Unit,
    onEdit: (SavedGatewayConnection) -> Unit,
    onEditSsh: (SavedGatewayConnection) -> Unit,
    onRefreshSshTunnel: (SavedGatewayConnection) -> Unit,
    onDisconnectSshTunnel: (SavedGatewayConnection) -> Unit,
    onStartOAuth: (SavedGatewayConnection) -> Unit,
    onRefreshOAuth: (SavedGatewayConnection) -> Unit,
    onCompleteOAuth: (SavedGatewayConnection, String, (clearDraft: Boolean) -> Unit, (String) -> Unit) -> Unit,
    onDismissOAuthCallback: (SavedGatewayConnection) -> Unit,
    onRevokeOAuth: (SavedGatewayConnection) -> Unit,
    onRequestDelete: (SavedGatewayConnection) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = if (loading && registry.connections.isEmpty()) "已保存的 Gateway" else "已保存的 Gateway (${registry.connections.size})",
            style = MaterialTheme.typography.titleMedium,
            color = scheme.onBackground,
        )
        if (loading && registry.connections.isEmpty()) {
            HermesShimmerList(count = 2, lines = 3)
            return
        }
        if (registry.connections.isEmpty()) {
            Text(
                text = "尚未登记远端或 SSH Gateway，可点击右上角「新增」添加，或直接继续使用本机自托管运行时。",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(scheme.surfaceContainerLow)
                        .padding(14.dp),
            )
            return
        }
        registry.connections.forEach { conn ->
            key(conn.id) {
                val probe = probes[conn.id]
                val probing = conn.id in probingIds
                val oauth = effectiveOAuthState(conn, oauthStates)
                val refreshingOAuth = conn.id in refreshingOAuthIds
                val completingOAuth = conn.id in completingOAuthIds
                val revokingOAuth = conn.id in revokingOAuthIds
                val oauthBusy = refreshingOAuth || completingOAuth || revokingOAuth
                val showOAuthCallback =
                    conn.kind != GatewayConnectionKind.LOCAL &&
                        oauth?.surfaceUnsupported != true &&
                        shouldShowOAuthCallbackInput(conn.id, oauth, pendingOAuthIds, dismissedOAuthInputIds)
                val sshTunnel = sshTunnelStatuses[conn.id]
                val refreshingSsh = conn.id in refreshingSshIds
                val disconnectingSsh = conn.id in disconnectingSshIds
                val isActive = conn.id == activeConnectionId
                var oauthCallbackUrl by remember { mutableStateOf("") }
                var oauthCallbackError by remember { mutableStateOf<String?>(null) }

                ProtectSetupSecrets(active = showOAuthCallback || oauthCallbackUrl.isNotEmpty())
                LaunchedEffect(oauth?.connected, oauth?.pending, showOAuthCallback, pendingOAuthIds) {
                    if (!showOAuthCallback ||
                        (
                            oauth != null &&
                                (
                                    shouldClearPendingOAuth(oauth) ||
                                        (!oauth.connected && !oauth.pending && conn.id !in pendingOAuthIds)
                                )
                        )
                    ) {
                        oauthCallbackUrl = ""
                        oauthCallbackError = null
                    }
                }

                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(scheme.surfaceContainer)
                            .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = conn.label,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = scheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val localScopeLabel =
                                when (isLocalPhone) {
                                    true -> "手机本机运行时"
                                    false -> "远端主机本机网关"
                                    null -> "当前主机本机网关"
                                }
                            val subtitle =
                                when {
                                    conn.kind == GatewayConnectionKind.LOCAL ->
                                        if (!conn.url.isNullOrBlank()) "$localScopeLabel · ${conn.url}" else localScopeLabel
                                    conn.kind == GatewayConnectionKind.SSH && conn.ssh != null -> {
                                        val sshScope =
                                            when (isLocalPhone) {
                                                true -> "经手机建立 SSH 隧道"
                                                false -> "通过当前主机建立 SSH 隧道"
                                                null -> "SSH 隧道"
                                            }
                                        "$sshScope · ssh://${conn.ssh.displayTarget}"
                                    }
                                    !conn.url.isNullOrBlank() -> conn.url
                                    else -> conn.kind.label
                                }
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (isActive) {
                            HermesTonalBadge(text = "当前", tone = HermesBadgeTone.Primary, tabular = false)
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        HermesTonalBadge(
                            text =
                                if (conn.kind == GatewayConnectionKind.LOCAL) {
                                    when (isLocalPhone) {
                                        true -> "手机本机运行时"
                                        false -> "远端主机本机网关"
                                        null -> conn.kind.label
                                    }
                                } else {
                                    conn.kind.label
                                },
                            tone = HermesBadgeTone.Secondary,
                            tabular = false,
                        )
                        if (conn.isPrimary) {
                            HermesTonalBadge(text = "主服务器", tone = HermesBadgeTone.Primary, tabular = false)
                        }
                        if (conn.isCloudManaged) {
                            HermesTonalBadge(text = "托管镜像更新", tone = HermesBadgeTone.Tertiary, tabular = false)
                        }
                        if (conn.hasToken) {
                            HermesTonalBadge(
                                text = conn.tokenPreview?.let { "令牌 $it" } ?: "已配置令牌",
                                tone = HermesBadgeTone.Neutral,
                                tabular = false,
                            )
                        }
                        if (refreshingOAuth) {
                            HermesTonalBadge(text = "OAuth 检测中…", tone = HermesBadgeTone.Waiting, tabular = false)
                        } else if (oauth != null) {
                            val (oauthText, oauthTone) =
                                when {
                                    oauth.surfaceUnsupported -> "OAuth 接口未启用" to HermesBadgeTone.Neutral
                                    oauth.connected && oauth.pending -> "OAuth 已连接（待确认）" to HermesBadgeTone.Warning
                                    oauth.connected -> "OAuth 已连接" to HermesBadgeTone.Success
                                    oauth.pending -> "OAuth 等待回调" to HermesBadgeTone.Warning
                                    else -> "OAuth 未授权" to HermesBadgeTone.Warning
                                }
                            HermesTonalBadge(text = oauthText, tone = oauthTone, tabular = false)
                        }
                        if (conn.kind == GatewayConnectionKind.SSH) {
                            when {
                                disconnectingSsh ->
                                    HermesTonalBadge(text = "正在断开隧道…", tone = HermesBadgeTone.Waiting, tabular = false)
                                refreshingSsh ->
                                    HermesTonalBadge(text = "隧道检测中…", tone = HermesBadgeTone.Waiting, tabular = false)
                                sshTunnel?.surfaceUnsupported == true ->
                                    HermesTonalBadge(text = "SSH 隧道接口未启用", tone = HermesBadgeTone.Neutral, tabular = false)
                                sshTunnel?.connected == true -> {
                                    val tunnelText =
                                        buildString {
                                            append("隧道已连接")
                                            if (sshTunnel.localPort != null && sshTunnel.remotePort != null) {
                                                append(" · ${sshTunnel.localPort} → ${sshTunnel.remotePort}")
                                            } else if (sshTunnel.localPort != null) {
                                                append(" · 端口 ${sshTunnel.localPort}")
                                            }
                                        }
                                    HermesTonalBadge(text = tunnelText, tone = HermesBadgeTone.Success)
                                }
                                sshTunnel != null ->
                                    HermesTonalBadge(text = "隧道未连接", tone = HermesBadgeTone.Neutral, tabular = false)
                            }
                        }
                        if (probing) {
                            HermesTonalBadge(text = "检测中…", tone = HermesBadgeTone.Waiting, tabular = false)
                        } else if (probe != null) {
                            val tone = if (probe.ok && probe.reachable) HermesBadgeTone.Success else HermesBadgeTone.Danger
                            val text =
                                if (probe.ok && probe.reachable) {
                                    buildString {
                                        append("在线 · ${probe.latencyMs}ms")
                                        probe.version?.let { append(" · v$it") }
                                    }
                                } else {
                                    probe.error ?: "不可达"
                                }
                            HermesTonalBadge(text = text, tone = tone)
                        }
                    }

                    if (oauth != null && !oauth.surfaceUnsupported) {
                        val oauthDetails =
                            buildList {
                                oauth.provider?.takeIf { it.isNotBlank() }?.let { add("提供方：$it") }
                                oauth.accountLabel?.takeIf { it.isNotBlank() }?.let { add("账号：$it") }
                                formatOAuthExpiryDisplay(oauth)?.let { add("到期：$it") }
                            }
                        if (oauthDetails.isNotEmpty()) {
                            Text(
                                text = oauthDetails.joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (conn.kind == GatewayConnectionKind.SSH && sshTunnel != null && sshTunnel.connected) {
                        val sshDetails =
                            buildList {
                                add("运行于当前 Gateway 主机")
                                sshTunnel.localPort?.let { add("宿主机本地端口 $it") }
                                sshTunnel.remotePort?.let { add("远端端口 $it") }
                                sshTunnel.hermesVersion?.let { add("v$it") }
                                if (sshTunnel.reused) add("复用已有隧道")
                            }
                        Text(
                            text = sshDetails.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }

                    if (probe != null && probe.capabilities.isNotEmpty()) {
                        val readableCaps =
                            probe.capabilities
                                .map(::humanizeGatewayCapability)
                                .distinct()
                                .sorted()
                        Text(
                            text = "支持能力：${readableCaps.joinToString("、")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }

                    if (showOAuthCallback) {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(scheme.surfaceContainerLow)
                                    .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "完成浏览器授权后，如未自动回调，请粘贴完整回调地址（URL）以完成 OAuth 授权。",
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                            OutlinedTextField(
                                value = oauthCallbackUrl,
                                onValueChange = {
                                    oauthCallbackUrl = sanitizeSingleLineSecretInput(it)
                                    oauthCallbackError = null
                                },
                                enabled = !completingOAuth,
                                label = { Text("OAuth 回调地址") },
                                placeholder = { Text("http://127.0.0.1:8642/webapp/gateway-connections/oauth/callback?code=...") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .semantics { password() }
                                        .blockSecretCopyCut(),
                            )
                            oauthCallbackError?.let { err ->
                                Text(
                                    text = err,
                                    color = scheme.error,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                HermesButton(
                                    text = if (completingOAuth) "提交中…" else "完成授权",
                                    enabled = !completingOAuth,
                                    style = HermesButtonStyle.Primary,
                                    onClick = {
                                        val trimmed = oauthCallbackUrl.trim()
                                        if (trimmed.isEmpty()) {
                                            oauthCallbackError = "请先粘贴完整的 OAuth 回调地址"
                                            return@HermesButton
                                        }
                                        oauthCallbackError = null
                                        onCompleteOAuth(
                                            conn,
                                            trimmed,
                                            { clearDraft ->
                                                if (clearDraft) oauthCallbackUrl = ""
                                                oauthCallbackError = null
                                            },
                                            { msg -> oauthCallbackError = msg },
                                        )
                                    },
                                )
                                HermesButton(
                                    text = "收起",
                                    enabled = !completingOAuth,
                                    style = HermesButtonStyle.Text,
                                    onClick = {
                                        oauthCallbackUrl = ""
                                        oauthCallbackError = null
                                        onDismissOAuthCallback(conn)
                                    },
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (!isActive) {
                            HermesButton(
                                text = "切换使用",
                                onClick = { onSwitch(conn) },
                                style = HermesButtonStyle.Primary,
                            )
                        }
                        HermesButton(
                            text = "测试连接",
                            onClick = { onTest(conn) },
                            style = HermesButtonStyle.Tonal,
                            enabled = !probing,
                        )
                        if (!conn.isPrimary) {
                            HermesButton(
                                text = "设为主服务器",
                                onClick = { onSetPrimary(conn) },
                                style = HermesButtonStyle.Tonal,
                            )
                        }
                        HermesButton(
                            text = "编辑",
                            onClick = { onEdit(conn) },
                            style = HermesButtonStyle.Text,
                        )
                        if (conn.kind == GatewayConnectionKind.SSH) {
                            HermesButton(
                                text = "SSH 隧道",
                                onClick = { onEditSsh(conn) },
                                style = HermesButtonStyle.Text,
                            )
                            if (sshTunnel?.surfaceUnsupported != true) {
                                HermesButton(
                                    text = "刷新隧道",
                                    onClick = { onRefreshSshTunnel(conn) },
                                    style = HermesButtonStyle.Text,
                                    enabled = !refreshingSsh && !disconnectingSsh,
                                )
                            }
                            if (sshTunnel?.connected == true) {
                                HermesButton(
                                    text = "断开隧道",
                                    onClick = { onDisconnectSshTunnel(conn) },
                                    style = HermesButtonStyle.Text,
                                    destructive = true,
                                    enabled = !disconnectingSsh && !refreshingSsh,
                                )
                            }
                        }
                        if (conn.kind != GatewayConnectionKind.LOCAL) {
                            if (oauth?.surfaceUnsupported != true) {
                                HermesButton(
                                    text = "刷新 OAuth",
                                    onClick = { onRefreshOAuth(conn) },
                                    style = HermesButtonStyle.Text,
                                    enabled = !oauthBusy,
                                )
                            }
                            if (oauth?.connected == true) {
                                HermesButton(
                                    text = "解除 OAuth",
                                    onClick = { onRevokeOAuth(conn) },
                                    style = HermesButtonStyle.Text,
                                    destructive = true,
                                    enabled = !oauthBusy,
                                )
                            } else if (oauth?.surfaceUnsupported != true) {
                                HermesButton(
                                    text = "OAuth 授权",
                                    onClick = { onStartOAuth(conn) },
                                    style = HermesButtonStyle.Text,
                                    enabled = !oauthBusy,
                                )
                            }
                            HermesButton(
                                text = "移除",
                                onClick = { onRequestDelete(conn) },
                                style = HermesButtonStyle.Text,
                                destructive = true,
                            )
                        }
                    }
                }
            }
        }
    }
}

internal fun cloudRefreshMessage(
    loading: Boolean,
    sharedLoading: Boolean,
    stopped: Boolean,
    hasRows: Boolean,
    error: String?,
): String? =
    when {
        sharedLoading -> "其他页面正在刷新云端列表"
        stopped -> "已停止刷新"
        loading -> if (hasRows) "正在刷新，仍可查看上次的结果" else null
        else -> error
    }

@Composable
private fun HostedCloudSection(
    machines: CloudMachinesSnapshot,
    agents: CloudAgentsSnapshot,
    loading: Boolean,
    canStop: Boolean,
    stopped: Boolean,
    sharedLoading: Boolean,
    onStop: () -> Unit,
    operations: Map<Pair<String?, String>, CloudOperation>,
    onRefresh: () -> Unit,
    onWake: (agentId: String, accountId: String?) -> Unit,
    onConnect: (agentId: String, accountId: String?) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Hermes Cloud 托管实例",
                style = MaterialTheme.typography.titleMedium,
                color = scheme.onBackground,
            )
            HermesButton(
                text =
                    if (canStop) {
                        "停止刷新"
                    } else if (loading) {
                        "刷新中…"
                    } else {
                        "刷新云主机"
                    },
                onClick = if (canStop) onStop else onRefresh,
                style = HermesButtonStyle.Text,
                enabled = canStop || !loading,
                leadingIcon = if (canStop) AppIconName.Stop else AppIconName.Cloud,
            )
        }

        val items = hostedCloudItems(machines, agents)
        val hasRows = items.isNotEmpty()
        val message = cloudRefreshMessage(loading, sharedLoading, stopped, hasRows, agents.error ?: machines.error)
        if (message != null) {
            Text(message, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            if (!hasRows) return
        }
        if (loading && !hasRows) {
            HermesShimmerCard(lines = 2)
            return
        }

        if (!machines.supported && !agents.supported) {
            Text(
                text = "当前服务器未启用 Hermes Cloud 发现（自托管/本地模式可忽略，无需登录 Nous 账号）。",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(scheme.surfaceContainerLow)
                        .padding(14.dp),
            )
            return
        }

        if (items.isEmpty()) {
            Text(
                text = "暂无已关联的 Hermes Cloud 实例",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(scheme.surfaceContainerLow)
                        .padding(14.dp),
            )
            return
        }

        items.forEach { agent ->
            val operation = operations[agent.accountId to agent.id]
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(scheme.surfaceContainer)
                        .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = agent.name,
                            style = MaterialTheme.typography.titleSmall,
                            color = scheme.onSurface,
                        )
                        agent.dashboardUrl?.let { url ->
                            Text(
                                text = url,
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    val statusBadge =
                        when {
                            agent.isSelf -> "当前实例"
                            agent.asleep -> "休眠中"
                            agent.status.equals("running", ignoreCase = true) -> "运行中"
                            else -> agent.status
                        }
                    val tone =
                        when {
                            agent.isSelf -> HermesBadgeTone.Primary
                            agent.asleep -> HermesBadgeTone.Warning
                            agent.status.equals("running", ignoreCase = true) -> HermesBadgeTone.Success
                            else -> HermesBadgeTone.Neutral
                        }
                    HermesTonalBadge(text = statusBadge, tone = tone, tabular = false)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (agent.asleep || !agent.status.equals("running", ignoreCase = true)) {
                        HermesButton(
                            text = if (operation == CloudOperation.Wake) "唤醒中…" else "唤醒开机",
                            onClick = { onWake(agent.id, agent.accountId) },
                            style = HermesButtonStyle.Tonal,
                            enabled = operation == null,
                            leadingIcon = AppIconName.Play,
                        )
                    }
                    if (!agent.isSelf) {
                        HermesButton(
                            text = if (operation == CloudOperation.Connect) "连接中…" else "连接实例",
                            onClick = { onConnect(agent.id, agent.accountId) },
                            style = HermesButtonStyle.Primary,
                            enabled = operation == null,
                            leadingIcon = AppIconName.Cloud,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GatewayConnectionEditorDialog(
    initial: GatewayConnectionDraft,
    submitting: Boolean,
    submitError: String?,
    onClearSubmitError: () -> Unit,
    onDismiss: () -> Unit,
    onSave: (GatewayConnectionDraft) -> Unit,
) {
    var label by remember(initial) { mutableStateOf(initial.label) }
    var kind by remember(initial) { mutableStateOf(initial.kind) }
    var url by remember(initial) { mutableStateOf(initial.url.orEmpty()) }
    var token by remember(initial) { mutableStateOf("") }
    var keepExistingToken by remember(initial) { mutableStateOf(initial.keepExistingToken) }
    var sshHost by remember(initial) { mutableStateOf(initial.ssh?.host.orEmpty()) }
    var sshPort by remember(initial) { mutableStateOf((initial.ssh?.port ?: 22).toString()) }
    var sshUser by remember(initial) { mutableStateOf(initial.ssh?.username.orEmpty()) }
    var sshRemotePort by remember(initial) {
        mutableStateOf(
            initial.ssh
                ?.remotePort
                ?.toString()
                .orEmpty(),
        )
    }
    var sshIdentityFile by remember(initial) { mutableStateOf(initial.ssh?.identityFile.orEmpty()) }
    var sshProxyJump by remember(initial) { mutableStateOf(initial.ssh?.proxyJump.orEmpty()) }
    var confirmedPrivateHttpUrl by remember(initial) {
        mutableStateOf(
            initial.url?.takeIf { initial.allowConfirmedPrivateHttp },
        )
    }
    var validationError by remember { mutableStateOf<String?>(null) }
    val scheme = MaterialTheme.colorScheme
    val allowConfirmedPrivate =
        !confirmedPrivateHttpUrl.isNullOrBlank() &&
            confirmedPrivateHttpUrl.equals(url.trim(), ignoreCase = true)
    val liveUrlParsed =
        remember(url, allowConfirmedPrivate, kind) {
            if (kind == GatewayConnectionKind.URL || kind == GatewayConnectionKind.CLOUD) {
                enteredDashboardAddress(
                    input = url.trim(),
                    allowConfirmedPrivateHttp = allowConfirmedPrivate,
                )
            } else {
                null
            }
        }

    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = {
            Text(
                if (initial.id == null) "新增 Gateway 连接" else "编辑 Gateway 连接",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SecureDialogWindowEffect()
                if (initial.id == null) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(GatewayConnectionKind.URL, GatewayConnectionKind.SSH).forEach { option ->
                            HermesFilterChip(
                                label = option.label,
                                selected = kind == option,
                                enabled = !submitting,
                                onClick = {
                                    kind = option
                                    validationError = null
                                    onClearSubmitError()
                                },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = label,
                    onValueChange = {
                        label = it
                        validationError = null
                        onClearSubmitError()
                    },
                    enabled = !submitting,
                    label = { Text("连接名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (kind == GatewayConnectionKind.URL || kind == GatewayConnectionKind.CLOUD) {
                    OutlinedTextField(
                        value = url,
                        onValueChange = {
                            url = it
                            validationError = null
                            onClearSubmitError()
                        },
                        enabled = !submitting,
                        label = { Text("Gateway 地址（公网 HTTPS / 私有网络 HTTP）") },
                        placeholder = { Text("https://hermes.example.com") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (liveUrlParsed is DashboardServerInput.Valid && liveUrlParsed.server.isCleartextHttp) {
                        SettingsNoticeCard(
                            text = liveUrlParsed.server.transportSecurityNotice ?: "私有网络明文 HTTP 连接（未加密）",
                            tone = HermesBadgeTone.Warning,
                        )
                    } else if (liveUrlParsed is DashboardServerInput.Invalid &&
                        liveUrlParsed.requiresHttpConfirmation &&
                        liveUrlParsed.suggestion != null
                    ) {
                        SettingsNoticeCard(
                            text = liveUrlParsed.suggestion.transportSecurityNotice ?: liveUrlParsed.message,
                            tone = HermesBadgeTone.Warning,
                        )
                        TextButton(
                            enabled = !submitting,
                            onClick = {
                                confirmedPrivateHttpUrl = liveUrlParsed.suggestion.display
                                url = liveUrlParsed.suggestion.display
                                validationError = null
                                onClearSubmitError()
                            },
                        ) { Text("确认使用私有网络 HTTP：${liveUrlParsed.suggestion.display}") }
                    }
                }
                if (kind == GatewayConnectionKind.SSH) {
                    OutlinedTextField(
                        value = sshHost,
                        onValueChange = {
                            sshHost = it
                            validationError = null
                            onClearSubmitError()
                        },
                        enabled = !submitting,
                        label = { Text("SSH 主机 (Host)") },
                        placeholder = { Text("dev.example.com") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = sshUser,
                            onValueChange = { sshUser = it },
                            enabled = !submitting,
                            label = { Text("用户名") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = sshPort,
                            onValueChange = { sshPort = it.filter(Char::isDigit) },
                            enabled = !submitting,
                            label = { Text("SSH 端口") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(0.7f),
                        )
                    }
                    OutlinedTextField(
                        value = sshRemotePort,
                        onValueChange = { sshRemotePort = it.filter(Char::isDigit) },
                        enabled = !submitting,
                        label = { Text("远端 Gateway 端口（可选）") },
                        placeholder = { Text("8642") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = sshIdentityFile,
                        onValueChange = { sshIdentityFile = it },
                        enabled = !submitting,
                        label = { Text("宿主机密钥路径（可选，不上传私钥）") },
                        placeholder = { Text("~/.ssh/id_ed25519") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = sshProxyJump,
                        onValueChange = { sshProxyJump = it },
                        enabled = !submitting,
                        label = { Text("ProxyJump 跳板机（可选）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    enabled = !submitting,
                    label = { Text(if (initial.keepExistingToken) "替换会话令牌（留空则保留现有）" else "会话令牌（可选）") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .semantics { password() }
                            .blockSecretCopyCut(),
                )
                if (initial.id != null && initial.keepExistingToken && token.isBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("保留已保存的令牌", style = MaterialTheme.typography.bodySmall)
                        Switch(
                            checked = keepExistingToken,
                            onCheckedChange = { keepExistingToken = it },
                            enabled = !submitting,
                        )
                    }
                }
                (validationError ?: submitError)?.let { err ->
                    Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            val stackVertically = LocalDensity.current.fontScale >= 1.5f
            val saveAction: () -> Unit = save@{
                val trimmedLabel = label.trim()
                if (trimmedLabel.isEmpty()) {
                    validationError = "请输入连接名称"
                    return@save
                }
                val draft =
                    runCatching {
                        val normalizedUrl =
                            if (kind == GatewayConnectionKind.URL || kind == GatewayConnectionKind.CLOUD) {
                                when (
                                    val parsed =
                                        enteredDashboardAddress(
                                            input = url.trim(),
                                            allowConfirmedPrivateHttp = allowConfirmedPrivate,
                                        )
                                ) {
                                    is DashboardServerInput.Valid -> parsed.server.display
                                    is DashboardServerInput.Invalid -> throw IllegalArgumentException(parsed.message)
                                }
                            } else {
                                url.trim().ifEmpty { null }
                            }
                        val sshCfg =
                            if (kind == GatewayConnectionKind.SSH) {
                                validateGatewaySshConfig(
                                    GatewaySshConfig(
                                        host = sshHost,
                                        port = sshPort.toIntOrNull() ?: 22,
                                        username = sshUser.ifBlank { null },
                                        remotePort = sshRemotePort.toIntOrNull(),
                                        identityFile = sshIdentityFile.ifBlank { null },
                                        proxyJump = sshProxyJump.ifBlank { null },
                                    ),
                                )
                            } else {
                                null
                            }
                        GatewayConnectionDraft(
                            id = initial.id,
                            label = trimmedLabel,
                            kind = kind,
                            url = normalizedUrl,
                            token = token.trim().ifEmpty { null },
                            ssh = sshCfg,
                            keepExistingToken = keepExistingToken,
                            allowConfirmedPrivateHttp = allowConfirmedPrivate,
                        )
                    }.getOrElse {
                        validationError = it.message ?: "请检查输入内容"
                        return@save
                    }
                onSave(draft)
            }
            if (stackVertically) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = if (submitting) "保存中…" else "保存",
                        enabled = !submitting,
                        style = HermesButtonStyle.Primary,
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = Int.MAX_VALUE,
                        centerWrappedLabel = true,
                        onClick = saveAction,
                    )
                    HermesButton(
                        text = "取消",
                        onClick = onDismiss,
                        style = HermesButtonStyle.Tonal,
                        enabled = !submitting,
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
                        onClick = onDismiss,
                        style = HermesButtonStyle.Tonal,
                        enabled = !submitting,
                        modifier = Modifier.weight(1f),
                    )
                    HermesButton(
                        text = if (submitting) "保存中…" else "保存",
                        enabled = !submitting,
                        style = HermesButtonStyle.Primary,
                        modifier = Modifier.weight(1f),
                        onClick = saveAction,
                    )
                }
            }
        },
    )
}

@Composable
private fun GatewaySshConfigDialog(
    connection: SavedGatewayConnection,
    submitting: Boolean,
    submitError: String?,
    onClearSubmitError: () -> Unit,
    onDismiss: () -> Unit,
    onSave: (GatewaySshConfig) -> Unit,
    onDelete: (() -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    var host by remember(connection) { mutableStateOf(connection.ssh?.host.orEmpty()) }
    var port by remember(connection) { mutableStateOf((connection.ssh?.port ?: 22).toString()) }
    var user by remember(connection) { mutableStateOf(connection.ssh?.username.orEmpty()) }
    var remotePort by remember(connection) {
        mutableStateOf(
            connection.ssh
                ?.remotePort
                ?.toString()
                .orEmpty(),
        )
    }
    var identityFile by remember(connection) { mutableStateOf(connection.ssh?.identityFile.orEmpty()) }
    var proxyJump by remember(connection) { mutableStateOf(connection.ssh?.proxyJump.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = {
            Text(
                "SSH 隧道配置 · ${connection.label}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = host,
                    onValueChange = {
                        host = it
                        error = null
                        onClearSubmitError()
                    },
                    enabled = !submitting,
                    label = { Text("SSH 主机") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = user,
                        onValueChange = { user = it },
                        enabled = !submitting,
                        label = { Text("用户名") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = port,
                        onValueChange = { port = it.filter(Char::isDigit) },
                        enabled = !submitting,
                        label = { Text("端口") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(0.7f),
                    )
                }
                OutlinedTextField(
                    value = remotePort,
                    onValueChange = { remotePort = it.filter(Char::isDigit) },
                    enabled = !submitting,
                    label = { Text("远端 Gateway 端口") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = identityFile,
                    onValueChange = { identityFile = it },
                    enabled = !submitting,
                    label = { Text("密钥文件路径（仅路径）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = proxyJump,
                    onValueChange = { proxyJump = it },
                    enabled = !submitting,
                    label = { Text("ProxyJump（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                (error ?: submitError)?.let {
                    Text(it, color = scheme.error, style = MaterialTheme.typography.bodySmall)
                }
                if (onDelete != null) {
                    HermesButton(
                        text = "清除 SSH 配置",
                        onClick = onDelete,
                        style = HermesButtonStyle.Text,
                        destructive = true,
                        enabled = !submitting,
                    )
                }
            }
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesButton(
                    text = "取消",
                    onClick = onDismiss,
                    style = HermesButtonStyle.Tonal,
                    enabled = !submitting,
                    modifier = Modifier.weight(1f),
                )
                HermesButton(
                    text = if (submitting) "保存中…" else "保存",
                    enabled = !submitting,
                    style = HermesButtonStyle.Primary,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val validated =
                            runCatching {
                                validateGatewaySshConfig(
                                    GatewaySshConfig(
                                        host = host,
                                        port = port.toIntOrNull() ?: 22,
                                        username = user.ifBlank { null },
                                        remotePort = remotePort.toIntOrNull(),
                                        identityFile = identityFile.ifBlank { null },
                                        proxyJump = proxyJump.ifBlank { null },
                                    ),
                                )
                            }.getOrElse {
                                error = it.message ?: "SSH 参数无效"
                                return@HermesButton
                            }
                        onSave(validated)
                    },
                )
            }
        },
    )
}
