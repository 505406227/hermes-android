package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesShimmerCard
import app.hermes.android.designsystem.HermesStateBanner
import app.hermes.android.designsystem.HermesStateTone
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import java.util.Locale

internal enum class DiagnosticSection {
    Overview,
    Gateway,
    Checks,
    Backups,
    Share,
    ;

    fun first(): List<DiagnosticSection> = listOf(this) + (entries - this)
}

@Immutable
internal data class SystemDiagnosticsUiState(
    val serverLabel: String = "当前服务器",
    val profileLabel: String = "default",
    val status: SystemStatusSnapshot? = null,
    val health: SystemHealthSnapshot? = null,
    val stats: SystemHostStats? = null,
    val identity: HostIdentitySnapshot? = null,
    val recoveryState: GatewayRecoveryState = GatewayRecoveryState.Idle,
    val doctorStatus: BackgroundActionStatus? = null,
    val doctorFindings: List<DiagnosticFinding> = emptyList(),
    val securityAuditStatus: BackgroundActionStatus? = null,
    val securityAuditFindings: List<DiagnosticFinding> = emptyList(),
    val lastBackupReceipt: SpawnedActionReceipt? = null,
    val lastImportReceipt: SpawnedActionReceipt? = null,
    val backupStatus: BackgroundActionStatus? = null,
    val importStatus: BackgroundActionStatus? = null,
    val debugShareOutcome: DebugShareOutcome? = null,
    val debugShareBusy: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SystemDiagnosticsScreen(
    state: SystemDiagnosticsUiState,
    isSplitPane: Boolean = false,
    firstSection: DiagnosticSection = DiagnosticSection.Overview,
    onRefresh: () -> Unit = {},
    onStartGateway: () -> Unit = {},
    onStopGateway: (interrupt: Boolean) -> Unit = {},
    onRestartGateway: () -> Unit = {},
    onRunDoctor: () -> Unit = {},
    onRunSecurityAudit: () -> Unit = {},
    onCreateBackup: (routinesPaused: Boolean) -> Unit = {},
    onDownloadBackup: (archive: String) -> Unit = {},
    importTarget: BackupImportTarget? = null,
    onPickImportBackup: () -> Unit = {},
    onPollBackupTask: (() -> Unit)? = null,
    onPollImportTask: (() -> Unit)? = null,
    onConfirmDebugShare: (DebugShareConsent) -> Unit = {},
    onCopyText: (String) -> Unit = {},
    onOpenLogsViewer: () -> Unit = {},
    onBack: () -> Unit = {},
) {
    SelfAppControlGuard.ProtectScreen()
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    BackHandler(enabled = !isSplitPane, onBack = onBack)

    var confirmAction by rememberSaveable { mutableStateOf<String?>(null) }
    var stopInterrupt by rememberSaveable { mutableStateOf(false) }
    var backupRoutinesPaused by rememberSaveable { mutableStateOf(false) }
    var showImportConfirm by remember(importTarget, state.serverLabel, state.profileLabel) { mutableStateOf(false) }
    var showDebugShareConsent by rememberSaveable { mutableStateOf(false) }

    val rootModifier =
        if (isSplitPane) {
            Modifier.fillMaxSize().background(scheme.surface)
        } else {
            Modifier
                .fillMaxSize()
                .background(scheme.surface)
                .statusBarsPadding()
                .navigationBarsPadding()
                .displayCutoutPadding()
        }

    Column(modifier = rootModifier) {
        if (!isSplitPane) {
            HermesPageTopBar(
                title = "系统管理与诊断",
                onBack = onBack,
                action = {
                    HermesIconButton(
                        icon = AppIconName.Refresh,
                        contentDescription = "刷新系统状态",
                        onClick = onRefresh,
                        enabled = !state.loading,
                    )
                },
            )
        }

        RefreshableContent(
            refreshing = state.loading,
            onRefresh = onRefresh,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (!state.error.isNullOrBlank()) {
                    item(key = "error") {
                        HermesStateBanner(title = state.error, tone = HermesStateTone.Error)
                    }
                }
                if (!state.notice.isNullOrBlank()) {
                    item(key = "notice") {
                        HermesStateBanner(title = state.notice, tone = HermesStateTone.Ok)
                    }
                }
                if (state.recoveryState !is GatewayRecoveryState.Idle) {
                    item(key = "recovery") {
                        GatewayRecoveryBanner(state.recoveryState)
                    }
                }

                for (section in firstSection.first()) {
                    when (section) {
                        DiagnosticSection.Overview -> {
                            item(key = "status_overview") { SystemStatusOverviewCard(state = state) }
                            if (state.stats != null) {
                                item(key = "host_stats") { SystemHostStatsCard(stats = state.stats) }
                            }
                        }
                        DiagnosticSection.Gateway ->
                            item(key = "service_controls") {
                                GatewayLifecycleCard(
                                    status = state.status,
                                    recovering =
                                        state.recoveryState is GatewayRecoveryState.Restarting ||
                                            state.recoveryState is GatewayRecoveryState.WaitingForHealth,
                                    onRequestStart = { confirmAction = "start" },
                                    onRequestStop = { confirmAction = "stop" },
                                    onRequestRestart = { confirmAction = "restart" },
                                )
                            }
                        DiagnosticSection.Checks ->
                            item(key = "troubleshooting") {
                                TroubleshootingCard(
                                    state = state,
                                    onRunDoctor = onRunDoctor,
                                    onRunSecurityAudit = onRunSecurityAudit,
                                    onOpenLogsViewer = onOpenLogsViewer,
                                )
                            }
                        DiagnosticSection.Backups ->
                            item(key = "backup_restore") {
                                BackupRestoreCard(
                                    state = state,
                                    routinesPaused = backupRoutinesPaused,
                                    onToggleRoutinesPaused = { backupRoutinesPaused = it },
                                    onCreateBackup = { onCreateBackup(backupRoutinesPaused) },
                                    onDownloadBackup = onDownloadBackup,
                                    importing = importTarget?.selection != null,
                                    onRequestImport = { showImportConfirm = true },
                                    onPollBackupTask = onPollBackupTask,
                                    onPollImportTask = onPollImportTask,
                                )
                            }
                        DiagnosticSection.Share ->
                            item(key = "debug_share") {
                                DebugShareCard(
                                    outcome = state.debugShareOutcome,
                                    busy = state.debugShareBusy,
                                    onOpenConsentDialog = { showDebugShareConsent = true },
                                    onCopyText = onCopyText,
                                )
                            }
                    }
                }

                item(key = "bottom_spacer") { Spacer(Modifier.height(16.dp)) }
            }
        }
    }

    // High-impact service control confirmations
    if (confirmAction != null) {
        val action = confirmAction!!
        val activeSessions = state.status?.activeSessions?.toString() ?: "未知"
        val activeAgents = state.status?.activeAgents?.toString() ?: "未知"
        val title =
            when (action) {
                "start" -> "确认启动 Hermes Gateway"
                "stop" -> "确认停止 Hermes Gateway"
                else -> "确认重启 Hermes Gateway"
            }
        val description =
            buildString {
                appendLine("目标服务器：${state.serverLabel}（Profile: ${state.profileLabel}）")
                appendLine("当前活跃会话：$activeSessions · 运行中任务：$activeAgents")
                if (state.status == null) {
                    appendLine("提示：未能获取实时状态，影响范围暂不可确认。")
                }
                appendLine()
                when (action) {
                    "start" -> append("将启动该 Profile 的 Hermes Gateway 服务。")
                    "stop" -> append("停止服务将中断当前连接与消息通道收发。")
                    else -> append("重启将短暂中断连接并自动轮询等待服务恢复就绪。")
                }
            }
        SettingsConfirmDialog(
            title = title,
            confirmLabel =
                when (action) {
                    "start" -> "启动"
                    "stop" -> "确认停止"
                    else -> "确认重启"
                },
            destructive = action != "start",
            onDismiss = { confirmAction = null },
            onConfirm = {
                val picked = action
                confirmAction = null
                when (picked) {
                    "start" -> onStartGateway()
                    "stop" -> onStopGateway(stopInterrupt)
                    else -> onRestartGateway()
                }
            },
            body = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(description, fontSize = 13.sp)
                    if (action == "stop") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = stopInterrupt, onCheckedChange = { stopInterrupt = it })
                            Text("强制中断活跃会话", fontSize = 12.sp)
                        }
                    }
                }
            },
        )
    }

    // High-impact Import Backup confirmation
    if (showImportConfirm) {
        SettingsConfirmDialog(
            title = stringResource(R.string.backup_import_title),
            confirmLabel = stringResource(R.string.backup_import_confirm),
            cancelLabel = stringResource(R.string.parity_action_cancel),
            confirmEnabled = importTarget?.selection == null && state.importStatus?.running != true,
            destructive = true,
            onDismiss = { showImportConfirm = false },
            onConfirm = {
                showImportConfirm = false
                onPickImportBackup()
            },
            body = {
                Text(
                    stringResource(
                        R.string.backup_import_scope,
                        "\u2068${importTarget?.instance ?: state.serverLabel}\u2069",
                        "\u2068${importTarget?.profile ?: state.profileLabel}\u2069",
                    ),
                    fontSize = 13.sp,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
        )
    }

    // Mandatory fail-closed Debug Share informed-consent dialog
    if (showDebugShareConsent) {
        DebugShareInformedConsentDialog(
            onDismiss = { showDebugShareConsent = false },
            onConfirm = { consent ->
                showDebugShareConsent = false
                onConfirmDebugShare(consent)
            },
        )
    }
}

@Composable
private fun SystemStatusOverviewCard(state: SystemDiagnosticsUiState) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val shape = RoundedCornerShape(16.dp)
    val status = state.status
    if (state.loading && status == null) {
        HermesShimmerCard(lines = 4)
        return
    }

    val (badgeText, badgeBg, badgeFg) =
        when {
            status == null -> Triple("未连接", semantic.dangerContainer, semantic.onDangerContainer)
            status.overall == "ok" && status.gatewayRunning -> Triple("运行正常", semantic.successContainer, semantic.onSuccessContainer)
            else -> Triple("降级 / 异常", semantic.warningContainer, semantic.onWarningContainer)
        }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${state.serverLabel} · ${state.profileLabel}",
                    color = scheme.onSurface,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text =
                        buildString {
                            append("Hermes ")
                            append(
                                status
                                    ?.version
                                    ?.ifBlank { state.health?.version.orEmpty() }
                                    .orEmpty()
                                    .ifBlank { "未知版本" },
                            )
                            val commit = state.health?.commit.orEmpty()
                            if (commit.isNotBlank()) append(" (${commit.take(8)})")
                        },
                    color = scheme.onSurfaceVariant,
                    fontSize = 12.sp,
                )
            }
            Box(
                modifier =
                    Modifier
                        .clip(CircleShape)
                        .background(badgeBg, CircleShape)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(badgeText, color = badgeFg, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        if (status != null) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusMetricChip(
                    "Gateway",
                    if (status.gatewayRunning) localizeGatewayState(status.gatewayState) else "已停止",
                    Modifier.weight(1f),
                )
                StatusMetricChip("活跃会话", status.activeSessions.toString(), Modifier.weight(1f))
                StatusMetricChip("运行任务", status.activeAgents.toString(), Modifier.weight(1f))
            }

            if (status.gatewayPlatforms.isNotEmpty()) {
                Text("消息渠道状态", color = scheme.onSurfaceVariant, fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    status.gatewayPlatforms.entries.forEach { (platform, platState) ->
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(platform, color = scheme.onSurface, fontSize = 12.sp)
                            Text(platState, color = scheme.onSurfaceVariant, fontSize = 12.sp)
                        }
                    }
                }
            }

            if (status.components.isNotEmpty()) {
                Text("核心组件健康度", color = scheme.onSurfaceVariant, fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    status.components.forEach { comp ->
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(comp.name, color = scheme.onSurface, fontSize = 12.sp)
                            Text(
                                text = if (comp.detail.isBlank()) comp.status else "${comp.status} · ${comp.detail}",
                                color = if (comp.status == "ok") semantic.success else semantic.warning,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusMetricChip(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier =
            modifier
                .clip(RoundedCornerShape(12.dp))
                .background(scheme.surface)
                .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(label, color = scheme.onSurfaceVariant, fontSize = 10.5.sp)
        Text(
            text = value,
            color = scheme.onSurface,
            style = MaterialTheme.typography.titleSmall.tabular(),
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SystemHostStatsCard(stats: SystemHostStats) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("宿主机资源与环境", color = scheme.onSurface, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
        Text(
            text = "${stats.system} ${stats.release} (${stats.arch}) · Python ${stats.pythonVersion}",
            color = scheme.onSurfaceVariant,
            fontSize = 12.sp,
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusMetricChip(
                label = "CPU",
                value = stats.cpuPercent?.let { String.format(Locale.US, "%.1f%%", it) } ?: "暂无",
                modifier = Modifier.weight(1f),
            )
            StatusMetricChip(
                label = "内存",
                value = stats.memory?.let { String.format(Locale.US, "%.0f%%", it.percent) } ?: "暂无",
                modifier = Modifier.weight(1f),
            )
            StatusMetricChip(
                label = "磁盘",
                value = stats.disk?.let { String.format(Locale.US, "%.0f%%", it.percent) } ?: "暂无",
                modifier = Modifier.weight(1f),
            )
        }
        if (stats.disk != null) {
            Text(
                text = "磁盘可用 ${formatByteSize(stats.disk.freeBytes)} / 共 ${formatByteSize(stats.disk.totalBytes)}",
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall.tabular(),
            )
        }
    }
}

@Composable
private fun GatewayLifecycleCard(
    status: SystemStatusSnapshot?,
    recovering: Boolean,
    onRequestStart: () -> Unit,
    onRequestStop: () -> Unit,
    onRequestRestart: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("服务控制", color = scheme.onSurface, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HermesButton(
                text = "重启 Hermes",
                style = HermesButtonStyle.Primary,
                enabled = !recovering,
                onClick = onRequestRestart,
                modifier = Modifier.weight(1f),
            )
            if (status?.gatewayRunning == true) {
                HermesButton(
                    text = "停止",
                    style = HermesButtonStyle.Danger,
                    enabled = !recovering,
                    onClick = onRequestStop,
                )
            } else {
                HermesButton(
                    text = "启动",
                    style = HermesButtonStyle.Tonal,
                    enabled = !recovering,
                    onClick = onRequestStart,
                )
            }
        }
    }
}

@Composable
private fun TroubleshootingCard(
    state: SystemDiagnosticsUiState,
    onRunDoctor: () -> Unit,
    onRunSecurityAudit: () -> Unit,
    onOpenLogsViewer: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("排障与安全检查", color = scheme.onSurface, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HermesButton(
                text = if (state.doctorStatus?.running == true) "Doctor 运行中…" else "运行 Doctor",
                style = HermesButtonStyle.Tonal,
                enabled = state.doctorStatus?.running != true,
                onClick = onRunDoctor,
                modifier = Modifier.weight(1f),
            )
            HermesButton(
                text = if (state.securityAuditStatus?.running == true) "审计中…" else "安全审计",
                style = HermesButtonStyle.Tonal,
                enabled = state.securityAuditStatus?.running != true,
                onClick = onRunSecurityAudit,
                modifier = Modifier.weight(1f),
            )
        }
        HermesButton(
            text = "打开实时日志查看器（8 服务端日志 + Android 本机）",
            style = HermesButtonStyle.Text,
            leadingIcon = AppIconName.Source,
            onClick = onOpenLogsViewer,
        )
        if (state.doctorFindings.isNotEmpty()) {
            FindingsListSection("Doctor 诊断结果", state.doctorFindings)
        }
        if (state.securityAuditFindings.isNotEmpty()) {
            FindingsListSection("安全审计结果", state.securityAuditFindings)
        }
    }
}

@Composable
private fun FindingsListSection(
    title: String,
    findings: List<DiagnosticFinding>,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, color = scheme.onSurfaceVariant, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        findings.forEach { finding ->
            val tint =
                when (finding.severity) {
                    DiagnosticSeverity.PASS -> semantic.success
                    DiagnosticSeverity.WARNING -> semantic.warning
                    DiagnosticSeverity.ERROR,
                    DiagnosticSeverity.CRITICAL,
                    -> semantic.danger
                    DiagnosticSeverity.INFO -> scheme.onSurfaceVariant
                }
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(scheme.surface)
                        .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text("[${finding.severity.label}] ${finding.title}", color = tint, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                if (!finding.fixHint.isNullOrBlank()) {
                    Text("建议：${finding.fixHint}", color = scheme.onSurfaceVariant, fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
private fun BackupRestoreCard(
    state: SystemDiagnosticsUiState,
    routinesPaused: Boolean,
    onToggleRoutinesPaused: (Boolean) -> Unit,
    onCreateBackup: () -> Unit,
    onDownloadBackup: (String) -> Unit,
    importing: Boolean,
    onRequestImport: () -> Unit,
    onPollBackupTask: (() -> Unit)? = null,
    onPollImportTask: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    val supported = state.status?.configFileTooling != false

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("备份与恢复", color = scheme.onSurface, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
        if (!supported) {
            Text("当前后端为无本地配置文件模式（Remote Config），不支持备份与导入。", color = scheme.onSurfaceVariant, fontSize = 12.sp)
        } else {
            Text(
                "导出 ZIP 覆盖当前实例范围（含其他 Bot 与私密配置）；导出时暂停定时任务仅作用于归档副本。" +
                    "导入恢复将覆盖当前所选实例/Bot 目录，配置与任务会随备份内容变化。",
                color = scheme.onSurfaceVariant,
                fontSize = 11.5.sp,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("导出副本中暂停定时任务", fontSize = 12.sp, color = scheme.onSurfaceVariant)
                Switch(
                    checked = routinesPaused,
                    onCheckedChange = onToggleRoutinesPaused,
                    colors = hermesSwitchColors(LocalPalette.current),
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HermesButton(
                    text = if (state.backupStatus?.running == true) "正在打包…" else "创建备份 (.zip)",
                    style = HermesButtonStyle.Tonal,
                    enabled = state.backupStatus?.running != true,
                    onClick = onCreateBackup,
                    modifier = Modifier.weight(1f),
                )
                HermesButton(
                    text = stringResource(R.string.backup_import_action),
                    style = HermesButtonStyle.Tonal,
                    enabled = !importing && state.importStatus?.running != true,
                    onClick = onRequestImport,
                )
            }
            val archive = state.lastBackupReceipt?.archive
            val backupReady =
                state.lastBackupReceipt?.let { receipt ->
                    state.backupStatus?.let { status -> status.isTerminalSuccess && status.matchesBackupReceipt(receipt) }
                } == true
            val importReady =
                state.lastImportReceipt?.let { receipt ->
                    state.importStatus?.let { status -> status.isTerminalSuccess && status.matchesImportReceipt(receipt) }
                } == true
            if (backupReady && !archive.isNullOrBlank()) {
                HermesButton(
                    text = "下载最近备份",
                    style = HermesButtonStyle.Text,
                    leadingIcon = AppIconName.Download,
                    enabled = !state.loading,
                    onClick = { onDownloadBackup(archive) },
                )
                Text(
                    "选择位置后，系统可能先创建空文件。保存中断时，请勿用该文件恢复。",
                    color = scheme.onSurfaceVariant,
                    fontSize = 11.5.sp,
                )
            }
            if (state.lastBackupReceipt != null && !backupReady && onPollBackupTask != null) {
                HermesButton(
                    text = "查询打包进度",
                    style = HermesButtonStyle.Text,
                    onClick = onPollBackupTask,
                )
            }
            if (state.lastImportReceipt != null && !importReady && onPollImportTask != null) {
                HermesButton(
                    text = stringResource(R.string.backup_import_status),
                    enabled = !importing,
                    style = HermesButtonStyle.Text,
                    onClick = onPollImportTask,
                )
            }
        }
    }
}

@Composable
private fun DebugShareCard(
    outcome: DebugShareOutcome?,
    busy: Boolean,
    onOpenConsentDialog: () -> Unit,
    onCopyText: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("外发诊断包", color = scheme.onSurface, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
        Text(
            text = "严格脱敏（失败即中止）、单文件上限 512 KB，上传前必须阅读并逐项确认接收方与保留期限。",
            color = scheme.onSurfaceVariant,
            fontSize = 12.sp,
        )
        HermesButton(
            text = if (busy) "正在脱敏并上传…" else "准备外发诊断包…",
            style = HermesButtonStyle.Primary,
            leadingIcon = AppIconName.Share,
            enabled = !busy,
            onClick = onOpenConsentDialog,
        )
        if (outcome != null) {
            val linkText =
                outcome.viewUrl ?: outcome.uploadId ?: outcome.pasteUrls.values
                    .firstOrNull()
                    .orEmpty()
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(scheme.surface)
                        .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    "目标：${outcome.destination}（已脱敏: ${if (outcome.redacted) "是" else "否"}）",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
                if (linkText.isNotBlank()) {
                    Text(linkText, fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, color = scheme.primary)
                    HermesButton(
                        text = "复制诊断链接 / ID",
                        style = HermesButtonStyle.Text,
                        leadingIcon = AppIconName.Copy,
                        onClick = { onCopyText(linkText) },
                    )
                }
                if (!outcome.expiresAt.isNullOrBlank()) {
                    Text("自动过期时间：${outcome.expiresAt}", fontSize = 11.sp, color = scheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun DebugShareInformedConsentDialog(
    onDismiss: () -> Unit,
    onConfirm: (DebugShareConsent) -> Unit,
) {
    var ackRedaction by rememberSaveable { mutableStateOf(false) }
    var ackLimit by rememberSaveable { mutableStateOf(false) }
    var ackRecipient by rememberSaveable { mutableStateOf(false) }
    var ackRetention by rememberSaveable { mutableStateOf(false) }
    val allChecked = ackRedaction && ackLimit && ackRecipient && ackRetention

    SettingsConfirmDialog(
        title = "外发诊断包 — 知情同意",
        confirmLabel = "我已知情并确认上传",
        confirmEnabled = allChecked,
        onDismiss = onDismiss,
        onConfirm = {
            onConfirm(
                DebugShareConsent(
                    recipient = DebugShareRecipient.NOUS_PRIVATE,
                    acknowledgedRedactionFailClosed = ackRedaction,
                    acknowledgedFileSizeLimit512Kb = ackLimit,
                    acknowledgedRecipient = ackRecipient,
                    acknowledgedRetentionPolicy = ackRetention,
                    confirmed = true,
                ),
            )
        },
        body = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "上传前请逐项核对以下披露条款（全部勾选后才允许发起请求）：",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
                ConsentCheckRow(
                    checked = ackRedaction,
                    onCheckedChange = { ackRedaction = it },
                    text = "严格脱敏（失败即中止）：上传前自动剔除密钥/令牌/凭据并附加脱敏横幅；若脱敏失败将直接中止，绝不降级发送原始日志。",
                )
                ConsentCheckRow(
                    checked = ackLimit,
                    onCheckedChange = { ackLimit = it },
                    text = "体积上限 512 KB / 文件：每个日志文件仅截取末尾不超过 512 KB 完整行，可能仍包含对话上下文或错误路径。",
                )
                ConsentCheckRow(
                    checked = ackRecipient,
                    onCheckedChange = { ackRecipient = it },
                    text =
                        "接收方明示：通过私密诊断接口发送至 Nous 内部诊断存储（仅 Nous 支持人员经 Google 登录查看）；" +
                            "公共路径使用 paste.rs（备选 dpaste.com）。",
                )
                ConsentCheckRow(
                    checked = ackRetention,
                    onCheckedChange = { ackRetention = it },
                    text = "自动删除期限：paste.rs 公共链接 6 小时（21,600 秒）后自动删除（回退 dpaste.com 为 1 天且不可手动删除）；Nous 内部私密诊断包 14 天后自动删除。",
                )
            }
        },
    )
}

@Composable
private fun ConsentCheckRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    text: String,
) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Text(text = text, fontSize = 12.sp, lineHeight = 17.sp)
    }
}

private fun localizeGatewayState(raw: String): String =
    when (raw.trim().lowercase()) {
        "", "running", "ok", "healthy", "online" -> "运行中"
        "stopped", "offline" -> "已停止"
        "starting" -> "启动中"
        "stopping" -> "停止中"
        "restarting" -> "重启中"
        "degraded" -> "服务受限"
        "error", "failed" -> "异常"
        else -> raw
    }

@Composable
private fun GatewayRecoveryBanner(state: GatewayRecoveryState) {
    when (state) {
        GatewayRecoveryState.Idle -> Unit
        GatewayRecoveryState.Restarting ->
            HermesStateBanner(title = "正在重启服务…", tone = HermesStateTone.Warn)
        is GatewayRecoveryState.WaitingForHealth ->
            HermesStateBanner(title = "正在等待服务恢复就绪（第 ${state.attempt} 次检查）…", tone = HermesStateTone.Warn)
        is GatewayRecoveryState.Recovered ->
            HermesStateBanner(title = "服务已恢复运行（v${state.status.version}）", tone = HermesStateTone.Ok)
        is GatewayRecoveryState.TimedOut ->
            HermesStateBanner(title = state.message, tone = HermesStateTone.Error)
        is GatewayRecoveryState.Failed ->
            HermesStateBanner(title = state.message, tone = HermesStateTone.Error)
    }
}
