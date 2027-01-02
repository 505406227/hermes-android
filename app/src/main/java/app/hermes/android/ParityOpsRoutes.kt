package app.hermes.android

import android.content.Context
import android.content.res.Resources
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

internal const val MAX_BACKUP_IMPORT_BYTES: Long = 128L * 1024L * 1024L

internal fun resolveEnrolledMobileGrantSubject(
    context: Context,
    api: Api,
    dashboardAccount: DashboardAccount?,
    profile: String?,
): MobileGrantSubject? = resolveActiveMobileGrantSubject(context, api, dashboardAccount, profile)

internal suspend fun pollOpsActionUntilComplete(
    pollOnce: suspend () -> BackgroundActionStatus,
    maxAttempts: Int = 60,
    pollIntervalMs: Long = 1000L,
    onUpdate: (BackgroundActionStatus) -> Unit = {},
): BackgroundActionStatus {
    var latest = pollOnce()
    onUpdate(latest)
    var attempt = 1
    while (latest.running && attempt < maxAttempts.coerceAtLeast(1)) {
        if (pollIntervalMs > 0L) delay(pollIntervalMs)
        latest = pollOnce()
        onUpdate(latest)
        attempt++
    }
    return latest
}

@Composable
internal fun ParityTerminalRoute(
    api: Api,
    accountKey: String,
    serverLabel: String,
    profile: String,
    onCopyText: (String) -> Unit,
    onSendSelectionToAgent: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val client =
        remember(api, api.services, accountKey, serverLabel) {
            runCatching {
                api.terminalClient(
                    serverLabel = serverLabel,
                    store = SharedPrefsTerminalSessionStore(context.accountPreferences("terminal_sessions", accountKey)),
                )
            }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("内置多标签终端", onBack)
        return
    }
    LaunchedEffect(client) {
        val restored = client.restorePersistedSessions()
        if (restored.isEmpty()) {
            client.openTab(mode = TerminalChannelMode.HOST_TERMINAL, profile = profile, connectImmediately = false)
        }
    }
    DisposableEffect(client) {
        onDispose { client.closeAll() }
    }
    val tabs by client.tabs.collectAsState()
    val activeTabId by client.activeTabId.collectAsState()
    TerminalScreen(
        tabs = tabs,
        activeTabId = activeTabId,
        onSelectTab = { client.selectTab(it) },
        onNewTab = { mode -> client.openTab(mode = mode, profile = profile) },
        onCloseTab = { client.closeTab(it) },
        onTerminateRemoteTerminal = { client.terminateRemoteTerminal(it) },
        onReconnectTab = { client.connectTab(it) },
        onSendInput = { tabId, payload, record -> client.sendInput(tabId, payload, record) },
        onConfirmConsole = { tabId ->
            val tab = client.tabs.value.firstOrNull { it.tabId == tabId }
            val cmd = tab?.pendingConfirmCommand
            if (cmd != null) {
                client.confirmConsoleCommand(
                    tabId = tabId,
                    command = cmd,
                    expectedConfirmId = tab.pendingConfirmId,
                    expectedCommand = cmd,
                )
            }
        },
        onConfirmConsoleVerified = { tabId, expectedConfirmId, expectedCommand ->
            if (expectedCommand != null) {
                client.confirmConsoleCommand(
                    tabId = tabId,
                    command = expectedCommand,
                    expectedConfirmId = expectedConfirmId,
                    expectedCommand = expectedCommand,
                )
            }
        },
        onCancelConsole = { client.cancelConsoleCommand(it) },
        onClearBuffer = { client.clearBuffer(it) },
        onCopyText = onCopyText,
        onSendSelectionToAgent = onSendSelectionToAgent,
        onBack = onBack,
    )
}

internal data class VaultConfigRefreshResults(
    val vault: Result<VaultListResult>,
    val vaultSources: Result<List<VaultSourceInfo>>? = null,
    val env: Result<List<EnvVarEntry>>,
    val yaml: Result<RawYamlConfigDocument>,
    val checkpoints: Result<RollbackListResult>? = null,
    val opsCheckpoints: Result<OpsCheckpointsSnapshot>,
    val webhooks: Result<WebhooksSnapshot>,
    val webhookRuntime: Result<WebhookPlatformRuntime?>,
)

internal fun applyVaultConfigRefresh(
    current: VaultAndConfigUiState,
    requestSeq: Int,
    latestSeq: Int,
    results: VaultConfigRefreshResults,
): VaultAndConfigUiState {
    if (requestSeq != latestSeq) return current

    val vaultOk = results.vault.getOrNull()
    val vaultErr =
        if (results.vault.isFailure) {
            results.vault
                .exceptionOrNull()
                ?.message
                ?.takeIf(String::isNotBlank) ?: "读取保险箱失败"
        } else {
            null
        }
    val nextSources: List<VaultSourceInfo>
    val nextVaultSourcesError: String?
    when {
        vaultOk != null && vaultOk.sources.isNotEmpty() -> {
            nextSources = vaultOk.sources
            nextVaultSourcesError = null
        }
        results.vaultSources != null -> {
            val fetchedSources = results.vaultSources.getOrNull()
            if (fetchedSources != null) {
                nextSources = fetchedSources
                nextVaultSourcesError = null
            } else {
                nextSources = current.vault.sources
                nextVaultSourcesError =
                    results.vaultSources
                        .exceptionOrNull()
                        ?.message
                        ?.takeIf(String::isNotBlank)
                        ?: "读取保险箱来源失败"
            }
        }
        else -> {
            nextSources = current.vault.sources
            nextVaultSourcesError = current.vaultSourcesError
        }
    }
    val nextVault =
        if (vaultOk != null) {
            vaultOk.copy(sources = nextSources)
        } else {
            current.vault
        }

    val envOk = results.env.getOrNull()
    val envErr =
        if (results.env.isFailure) {
            results.env
                .exceptionOrNull()
                ?.message
                ?.takeIf(String::isNotBlank) ?: "读取环境变量失败"
        } else {
            null
        }

    val yamlOk = results.yaml.getOrNull()
    val yamlErr =
        if (results.yaml.isFailure) {
            results.yaml
                .exceptionOrNull()
                ?.message
                ?.takeIf(String::isNotBlank) ?: "读取 YAML 配置失败"
        } else {
            null
        }

    val cpRes = results.checkpoints
    val cpOk = cpRes?.getOrNull()
    val cpErr =
        if (cpRes != null && cpRes.isFailure) {
            cpRes.exceptionOrNull()?.message?.takeIf(String::isNotBlank) ?: "读取检查点失败"
        } else {
            null
        }

    val opsOk = results.opsCheckpoints.getOrNull()
    val opsErr =
        if (results.opsCheckpoints.isFailure) {
            results.opsCheckpoints
                .exceptionOrNull()
                ?.message
                ?.takeIf(String::isNotBlank) ?: "读取检查点存储失败"
        } else {
            null
        }

    val whOk = results.webhooks.getOrNull()
    val whErr =
        if (results.webhooks.isFailure) {
            results.webhooks
                .exceptionOrNull()
                ?.message
                ?.takeIf(String::isNotBlank) ?: "读取 Webhook 配置失败"
        } else {
            null
        }

    val whRuntimeRes = results.webhookRuntime
    val whRuntimeErr =
        if (whRuntimeRes.isFailure) {
            whRuntimeRes.exceptionOrNull()?.message?.takeIf(String::isNotBlank) ?: "读取 Webhook 运行状态失败"
        } else {
            null
        }

    return current.copy(
        vault = nextVault,
        vaultLoaded = current.vaultLoaded || vaultOk != null,
        vaultError = vaultErr,
        vaultSourcesError = nextVaultSourcesError,
        envVars = envOk ?: current.envVars,
        envLoaded = current.envLoaded || envOk != null,
        envError = envErr,
        rawYaml = yamlOk ?: current.rawYaml,
        yamlLoaded = current.yamlLoaded || yamlOk != null,
        yamlError = yamlErr,
        checkpoints = cpOk?.checkpoints ?: current.checkpoints,
        checkpointsEnabled = cpOk?.enabled ?: current.checkpointsEnabled,
        checkpointsLoaded = if (cpRes == null) current.checkpointsLoaded else (current.checkpointsLoaded || cpOk != null),
        checkpointsError = if (cpRes == null) null else cpErr,
        opsCheckpoints = opsOk?.checkpoints ?: current.opsCheckpoints,
        opsCheckpointsTotalBytes = opsOk?.totalBytes ?: current.opsCheckpointsTotalBytes,
        opsCheckpointsLoaded = current.opsCheckpointsLoaded || opsOk != null,
        opsCheckpointsError = opsErr,
        webhooks = whOk ?: current.webhooks,
        webhooksLoaded = current.webhooksLoaded || whOk != null,
        webhooksError = whErr,
        webhookRuntime = if (whRuntimeRes.isSuccess) whRuntimeRes.getOrNull() else current.webhookRuntime,
        webhookRuntimeError = whRuntimeErr,
        loading = false,
    )
}

internal fun formatVaultConfigMutationError(
    err: Throwable,
    fallback: String,
): String {
    val detail = err.message?.takeIf(String::isNotBlank) ?: fallback
    return if (err is ApiException && err.maybeAccepted && !detail.contains("尚未确认") && !detail.contains("请刷新核对")) {
        "$detail；结果尚未确认，请刷新核对"
    } else {
        detail
    }
}

internal fun verifyUnlockVaultResult(status: VaultLockStatus): String {
    val cleanMsg = status.message.takeIf(String::isNotBlank)?.let(::sanitizeFreeTextHostPaths)
    if (!status.locked) {
        return cleanMsg ?: "环境保险箱已解锁"
    }
    throw ApiException(
        cleanMsg ?: "解锁未成功，保险箱仍保持锁定",
        httpCode = 502,
        retryable = false,
        maybeAccepted = false,
    )
}

internal fun verifyLockVaultResult(status: VaultLockStatus): String {
    val cleanMsg = status.message.takeIf(String::isNotBlank)?.let(::sanitizeFreeTextHostPaths)
    if (status.locked) {
        return cleanMsg ?: "环境保险箱已锁定"
    }
    throw ApiException(
        cleanMsg ?: "锁定未确认，请刷新核对当前状态",
        httpCode = 502,
        retryable = false,
        maybeAccepted = true,
    )
}

internal fun verifyVaultSourceChange(
    ok: Boolean,
    targetSource: String,
    previousSource: String,
): String =
    if (ok) {
        "已切换来源至 $targetSource"
    } else {
        throw ApiException(
            "切换来源至 $targetSource 失败，当前仍为 $previousSource",
            httpCode = 502,
            retryable = false,
            maybeAccepted = false,
        )
    }

internal fun formatVaultEntrySaveFailure(
    entryName: String,
    err: Throwable,
): String {
    val reason = err.message?.takeIf(String::isNotBlank) ?: "服务端未确认保存"
    return if (err is ApiException && err.maybeAccepted) {
        "保存「$entryName」失败：$reason；结果尚未确认，请刷新核对（原条目未变更或待确认）"
    } else {
        "保存「$entryName」失败：$reason；原条目未变更（若网络中断请刷新核对）"
    }
}

internal fun verifyVaultEntryRemoved(
    ok: Boolean,
    entryName: String? = null,
): String =
    if (ok) {
        if (!entryName.isNullOrBlank()) "已删除「$entryName」" else "已删除密钥条目"
    } else {
        throw ApiException(
            "服务端未确认删除该凭据，原条目保留",
            httpCode = 502,
            retryable = false,
            maybeAccepted = false,
        )
    }

internal fun verifyEnvVarSaved(
    ok: Boolean,
    key: String,
    previousMaskedValue: String?,
): String =
    if (ok) {
        "已保存环境变量 $key"
    } else {
        throw ApiException(
            "保存 $key 失败，原值（${previousMaskedValue ?: "未设置"}）未变更",
            httpCode = 502,
            retryable = false,
            maybeAccepted = false,
        )
    }

internal fun formatEnvVarSaveFailure(
    key: String,
    previousMaskedValue: String?,
    err: Throwable,
): String {
    val reason = err.message?.takeIf(String::isNotBlank) ?: "服务端未确认保存"
    val prevText = previousMaskedValue ?: "未设置"
    return if (err is ApiException && err.maybeAccepted) {
        "保存 $key 失败：$reason（结果尚未确认，请刷新核对；原值为 $prevText）"
    } else if (reason.contains("原值")) {
        reason
    } else {
        "保存 $key 失败：$reason，原值（$prevText）未变更"
    }
}

internal fun verifyEnvVarDeleted(
    ok: Boolean,
    key: String,
): String =
    if (ok) {
        "已删除环境变量 $key"
    } else {
        throw ApiException(
            "删除 $key 未确认，原变量保留",
            httpCode = 502,
            retryable = false,
            maybeAccepted = false,
        )
    }

internal fun verifyRawYamlSaved(result: RawYamlSaveResult): String {
    if (!result.ok) {
        throw ApiException(
            result.errorMessage?.takeIf(String::isNotBlank) ?: "保存 YAML 失败，服务端原配置未变更",
            httpCode = 502,
            retryable = false,
            maybeAccepted = false,
        )
    }
    val restartText = if (result.restartRequired) "（需重启生效）" else ""
    val warningsText =
        if (result.warnings.isNotEmpty()) {
            "；告警：${result.warnings.joinToString("；")}"
        } else {
            ""
        }
    return "YAML 配置已保存$restartText$warningsText"
}

@Composable
internal fun ParityVaultAndConfigRoute(
    api: Api,
    serverLabel: String,
    profile: String,
    activeSessionId: String?,
    initialTab: VaultConfigTab,
    onCopySecret: (String) -> Unit,
    onOpenSession: (() -> Unit)?,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val client =
        remember(api, profile) {
            runCatching {
                VaultAndConfigClient(api.origin, api.authenticatedHttpClient, buildGatewayRpcCaller(api, profile), profile)
            }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("高级环境配置", onBack)
        return
    }
    val targetToken = remember(client, activeSessionId) { Any() }
    val activeTargetRef = remember { AtomicReference<Any?>(null) }
    val mutationGuard = remember(targetToken) { AtomicReference(false) }
    var uiState by remember(client, activeSessionId) {
        mutableStateOf(
            VaultAndConfigUiState(
                serverLabel = serverLabel,
                profile = profile,
                activeSessionId = activeSessionId,
                activeTab = initialTab,
                loading = true,
            ),
        )
    }
    var refreshJob by remember(targetToken) { mutableStateOf<Job?>(null) }
    var activeMutationJob by remember(targetToken) { mutableStateOf<Job?>(null) }
    var refreshSeq by remember(targetToken) { mutableIntStateOf(0) }
    SideEffect { activeTargetRef.set(targetToken) }
    DisposableEffect(targetToken) {
        activeTargetRef.set(targetToken)
        onDispose {
            refreshJob?.cancel()
            refreshJob = null
            activeMutationJob?.cancel()
            activeMutationJob = null
            mutationGuard.set(false)
            activeTargetRef.compareAndSet(targetToken, null)
        }
    }
    LaunchedEffect(initialTab, targetToken) {
        uiState = uiState.copy(activeTab = initialTab)
    }

    fun isCurrentTarget(): Boolean = activeTargetRef.get() === targetToken

    suspend fun <T> safeCall(block: suspend () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }

    fun refresh(clearTopBanner: Boolean = false) {
        if (!isCurrentTarget()) return
        refreshJob?.cancel()
        val seq = ++refreshSeq
        refreshJob =
            scope.launch {
                uiState =
                    if (clearTopBanner) {
                        uiState.copy(loading = true, error = null, notice = null)
                    } else {
                        uiState.copy(loading = true)
                    }
                val vaultRes = safeCall { client.listVault() }
                val vaultSourcesRes =
                    if (vaultRes.getOrNull()?.sources?.isEmpty() == true) {
                        safeCall { client.listVaultSources() }
                    } else {
                        null
                    }
                val envRes = safeCall { client.listEnvVars() }
                val yamlRes = safeCall { client.getRawYamlConfig() }
                val cpRes =
                    if (!activeSessionId.isNullOrBlank()) {
                        safeCall { client.listRollbackCheckpoints(activeSessionId) }
                    } else {
                        null
                    }
                val opsRes = safeCall { client.listOpsCheckpoints() }
                val whRes = safeCall { client.listWebhooks() }
                val whRuntimeRes = safeCall { client.getWebhookPlatformStatus() }
                if (!isCurrentTarget()) return@launch
                uiState =
                    applyVaultConfigRefresh(
                        current = uiState,
                        requestSeq = seq,
                        latestSeq = refreshSeq,
                        results =
                            VaultConfigRefreshResults(
                                vault = vaultRes,
                                vaultSources = vaultSourcesRes,
                                env = envRes,
                                yaml = yamlRes,
                                checkpoints = cpRes,
                                opsCheckpoints = opsRes,
                                webhooks = whRes,
                                webhookRuntime = whRuntimeRes,
                            ),
                    )
            }
    }

    fun launchGuardedMutation(block: suspend () -> Unit) {
        if (!isCurrentTarget() || uiState.saving || !mutationGuard.compareAndSet(false, true)) return
        uiState = uiState.copy(saving = true, error = null, notice = null)
        activeMutationJob =
            scope.launch {
                try {
                    block()
                } finally {
                    mutationGuard.set(false)
                    if (isCurrentTarget() && uiState.saving) {
                        uiState = uiState.copy(saving = false)
                    }
                }
            }
    }

    fun runVaultMutation(
        successNotice: String? = null,
        errorFormatter: (Throwable) -> String = { err -> formatVaultConfigMutationError(err, "操作失败") },
        onResult: ((Result<Unit>) -> Unit)? = null,
        onSuccessState: (VaultAndConfigUiState) -> VaultAndConfigUiState = { it },
        block: suspend () -> String?,
    ) {
        launchGuardedMutation {
            safeCall(block)
                .onSuccess { dynamicNotice ->
                    if (!isCurrentTarget()) return@onSuccess
                    uiState =
                        onSuccessState(uiState).copy(
                            saving = false,
                            notice = dynamicNotice ?: successNotice,
                        )
                    onResult?.invoke(Result.success(Unit))
                    refresh(clearTopBanner = false)
                }.onFailure { err ->
                    if (!isCurrentTarget()) return@onFailure
                    val message = errorFormatter(err)
                    uiState = uiState.copy(saving = false, error = message)
                    onResult?.invoke(Result.failure(IllegalStateException(message, err)))
                }
        }
    }
    LaunchedEffect(targetToken) { refresh(clearTopBanner = true) }
    VaultAndConfigScreen(
        state = uiState,
        targetKey = System.identityHashCode(targetToken).toString(),
        onSelectTab = { if (isCurrentTarget()) uiState = uiState.copy(activeTab = it) },
        onRefresh = { refresh(clearTopBanner = true) },
        onUnlockVault = { pass ->
            runVaultMutation {
                verifyUnlockVaultResult(client.unlockVault(pass))
            }
        },
        onLockVault = {
            runVaultMutation {
                verifyLockVaultResult(client.lockVault())
            }
        },
        onSelectVaultSource = { src ->
            val previousSource = uiState.vault.activeSource
            runVaultMutation {
                verifyVaultSourceChange(
                    ok = client.setVaultSource(src),
                    targetSource = src,
                    previousSource = previousSource,
                )
            }
        },
        onAddVaultEntry = { input, onResult ->
            runVaultMutation(
                errorFormatter = { err -> formatVaultEntrySaveFailure(input.name, err) },
                onResult = onResult,
            ) {
                val saved = client.addVaultEntry(input)
                "已添加「${saved.name}」"
            }
        },
        onUpdateVaultEntry = { input, onResult ->
            runVaultMutation(
                errorFormatter = { err -> formatVaultEntrySaveFailure(input.name, err) },
                onResult = onResult,
            ) {
                val saved = client.updateVaultEntry(input)
                "已更新「${saved.name}」"
            }
        },
        onRemoveVaultEntry = { id ->
            val entryName =
                uiState.vault.items
                    .firstOrNull { it.id == id }
                    ?.name
            runVaultMutation {
                verifyVaultEntryRemoved(client.removeVaultEntry(id), entryName)
            }
        },
        onRevealEnvVarConfirmed = { key ->
            launchGuardedMutation {
                safeCall { client.revealEnvVar(key, confirmedByUser = true) }
                    .onSuccess { revealed ->
                        if (!isCurrentTarget()) return@onSuccess
                        uiState =
                            uiState.copy(
                                saving = false,
                                revealedEnvValues = uiState.revealedEnvValues + (key to revealed.value),
                            )
                    }.onFailure { err ->
                        if (!isCurrentTarget()) return@onFailure
                        uiState =
                            uiState.copy(
                                saving = false,
                                error = formatVaultConfigMutationError(err, "查看环境变量明文失败"),
                            )
                    }
            }
        },
        onHideEnvVar = { key -> if (isCurrentTarget()) uiState = uiState.copy(revealedEnvValues = uiState.revealedEnvValues - key) },
        onSaveEnvVar = { key, value, onResult ->
            val prev = uiState.envVars.firstOrNull { it.key == key }
            runVaultMutation(
                errorFormatter = { err -> formatEnvVarSaveFailure(key, prev?.maskedValue, err) },
                onResult = onResult,
                onSuccessState = { state -> state.copy(revealedEnvValues = state.revealedEnvValues - key) },
            ) {
                verifyEnvVarSaved(
                    ok = client.setEnvVar(key, value),
                    key = key,
                    previousMaskedValue = prev?.maskedValue,
                )
            }
        },
        onDeleteEnvVar = { key ->
            runVaultMutation(
                onSuccessState = { state -> state.copy(revealedEnvValues = state.revealedEnvValues - key) },
            ) {
                verifyEnvVarDeleted(client.deleteEnvVar(key), key)
            }
        },
        onSaveRawYaml = { yaml, hash ->
            var savedResult: RawYamlSaveResult? = null
            runVaultMutation(
                onSuccessState = { state ->
                    val res = savedResult
                    if (res != null && res.ok) {
                        state.copy(
                            rawYaml =
                                state.rawYaml.copy(
                                    yaml = yaml,
                                    hash = res.newHash ?: hash,
                                ),
                            yamlLoaded = true,
                            yamlError = null,
                        )
                    } else {
                        state
                    }
                },
            ) {
                val res = client.saveRawYamlConfig(yaml, hash)
                savedResult = res
                verifyRawYamlSaved(res)
            }
        },
        onInspectCheckpointDiff = { hash ->
            val sid = activeSessionId ?: return@VaultAndConfigScreen
            launchGuardedMutation {
                safeCall { client.diffRollbackCheckpoint(hash = hash, sessionId = sid) }
                    .onSuccess { diff ->
                        if (!isCurrentTarget()) return@onSuccess
                        uiState = uiState.copy(saving = false, activeDiff = diff)
                    }.onFailure { err ->
                        if (!isCurrentTarget()) return@onFailure
                        uiState =
                            uiState.copy(
                                saving = false,
                                error = formatVaultConfigMutationError(err, "读取检查点差异失败"),
                            )
                    }
            }
        },
        onCloseCheckpointDiff = { if (isCurrentTarget()) uiState = uiState.copy(activeDiff = null) },
        onRestoreCheckpointConfirmed = { hash, filePath, revertAll ->
            val sid = activeSessionId ?: return@VaultAndConfigScreen
            launchGuardedMutation {
                safeCall {
                    client.restoreRollbackCheckpoint(
                        hash = hash,
                        sessionId = sid,
                        filePath = filePath,
                        revertAll = revertAll,
                        confirmedByUser = true,
                    )
                }.onSuccess { result ->
                    if (!isCurrentTarget()) return@onSuccess
                    if (!result.ok) {
                        uiState =
                            uiState.copy(
                                saving = false,
                                error = result.error ?: result.message.ifBlank { "回滚未成功，请检查当前会话状态" },
                            )
                    } else {
                        val outcome = formatRollbackRestoreOutcome(result)
                        uiState =
                            uiState.copy(
                                saving = false,
                                notice = outcome.summary,
                                historyRewoundCount = result.historyRemoved,
                            )
                        refresh(clearTopBanner = false)
                    }
                }.onFailure { err ->
                    if (!isCurrentTarget()) return@onFailure
                    uiState =
                        uiState.copy(
                            saving = false,
                            error = formatVaultConfigMutationError(err, "回滚失败"),
                        )
                }
            }
        },
        onPruneCheckpoints = {
            launchGuardedMutation {
                safeCall { client.pruneOpsCheckpoints() }
                    .onSuccess { res ->
                        if (!isCurrentTarget()) return@onSuccess
                        if (!res.started) {
                            uiState = uiState.copy(saving = false, error = "服务端未确认启动清理任务")
                        } else {
                            val pidText = res.pid?.let { "（PID $it）" }.orEmpty()
                            uiState =
                                uiState.copy(
                                    saving = false,
                                    notice =
                                        "已启动后台清理任务$pidText，清理结果尚未确认，" +
                                            "请稍后刷新查看占用变化（若存在孤儿项目且无交互确认，服务端 CLI 可能会自动中止）",
                                )
                            refresh(clearTopBanner = false)
                        }
                    }.onFailure { err ->
                        if (!isCurrentTarget()) return@onFailure
                        uiState =
                            uiState.copy(
                                saving = false,
                                error = formatVaultConfigMutationError(err, "启动清理任务失败"),
                            )
                    }
            }
        },
        onToggleWebhooksGlobal = { enabled ->
            runVaultMutation {
                val res = client.setWebhooksEnabled(enabled)
                if (!res.ok) throw ApiException("服务端未确认入站 Webhook 开关变更", 502)
                formatMessagingLiveOutcome(
                    label = "入站 Webhook",
                    hotServed = res.hotServed,
                    liveState = res.liveState,
                    liveDetail = res.liveDetail,
                )
            }
        },
        onCreateWebhookRoute = { route ->
            if (!isCurrentTarget() || uiState.saving || mutationGuard.get()) return@VaultAndConfigScreen
            if (!uiState.webhooksLoaded) {
                uiState = uiState.copy(error = "尚未完成路由列表加载，无法校验重名，未执行创建")
                return@VaultAndConfigScreen
            }
            val knownNames = uiState.webhooks.routes.mapTo(HashSet()) { it.name }
            launchGuardedMutation {
                safeCall { client.createWebhookRoute(route, existingRouteNames = knownNames) }
                    .onSuccess { res ->
                        if (!isCurrentTarget()) return@onSuccess
                        uiState =
                            uiState.copy(
                                saving = false,
                                notice = "已创建路由 /webhooks/${res.route.name}",
                                oneTimeWebhookSecret = res.oneTimeSecret?.let { res.route.name to it },
                            )
                        refresh(clearTopBanner = false)
                    }.onFailure { err ->
                        if (!isCurrentTarget()) return@onFailure
                        uiState =
                            uiState.copy(
                                saving = false,
                                error = formatVaultConfigMutationError(err, "创建 Webhook 路由失败"),
                            )
                    }
            }
        },
        onUpsertWebhookRoute = { route ->
            launchGuardedMutation {
                safeCall { client.upsertWebhookRoute(route) }
                    .onSuccess { res ->
                        if (!isCurrentTarget()) return@onSuccess
                        uiState =
                            uiState.copy(
                                saving = false,
                                notice = "已保存路由 /webhooks/${res.route.name}",
                                oneTimeWebhookSecret = res.oneTimeSecret?.let { res.route.name to it },
                            )
                        refresh(clearTopBanner = false)
                    }.onFailure { err ->
                        if (!isCurrentTarget()) return@onFailure
                        uiState =
                            uiState.copy(
                                saving = false,
                                error = formatVaultConfigMutationError(err, "保存 Webhook 路由失败"),
                            )
                    }
            }
        },
        onDismissOneTimeSecret = { if (isCurrentTarget()) uiState = uiState.copy(oneTimeWebhookSecret = null) },
        onCopySecret = onCopySecret,
        onToggleWebhookRoute = { name, enabled ->
            runVaultMutation {
                val updated = client.setWebhookRouteEnabled(name, enabled)
                if (updated) "路由 $name 已启用（热重载生效）" else "路由 $name 已停用（后续请求返回 403）"
            }
        },
        onDeleteWebhookRoute = { name ->
            runVaultMutation(successNotice = "已删除路由 /webhooks/$name") {
                client.deleteWebhookRoute(name)
                null
            }
        },
        onOpenBoundSession = onOpenSession,
        onBack = onBack,
    )
}

@Composable
internal fun ParityMobileGrantsRoute(
    api: Api,
    dashboardAccount: DashboardAccount?,
    activeProfile: String,
    activeProfileLabel: String,
    sessionId: String?,
    activeTaskId: String? = null,
    mobileGrantStore: MobileGrantStore,
    mobileCoordinator: MobileExecutionCoordinator,
    onBack: () -> Unit,
) {
    // Anti-self-escalation guard covers unpaired & paired #27 route states alike.
    SelfAppControlGuard.ProtectScreen()

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val resume = rememberProfileResumeRevision()
    val phoneLock = remember(context) { AndroidPhoneLock(context) }
    val calSource = remember(context) { LocalCalendarSource(context) }
    val registrationRevision by MobileRegistration.revision.collectAsState()
    var enrollmentRefreshTick by remember { mutableIntStateOf(0) }
    var showPairingPanel by remember(activeProfile) { mutableStateOf(false) }
    val subject =
        remember(api.origin, dashboardAccount, activeProfile, enrollmentRefreshTick, registrationRevision) {
            resolveEnrolledMobileGrantSubject(context, api, dashboardAccount, activeProfile)
        }
    val localCalendarSubject =
        remember(api.origin, api.phone, dashboardAccount, activeProfile, subject) {
            if (subject == null && api.phone != null && dashboardAccount != null) {
                localCalendarFallbackSubject(
                    owner = dashboardAccount.storage.identity,
                    profile = activeProfile,
                    serverOrigin =
                        api.origin
                            .toString()
                            .trimEnd('/'),
                )
            } else {
                null
            }
        }
    var availableCalendars by remember(activeProfile) { mutableStateOf<List<DeviceCalendar>>(emptyList()) }
    var availableFolderRoots by remember(dashboardAccount, activeProfile) { mutableStateOf<List<String>>(emptyList()) }
    var calendarMigrationError by remember(subject, activeProfile) { mutableStateOf(false) }
    var policySyncJob by remember(subject, localCalendarSubject) { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    suspend fun refreshLocalTargets() {
        availableCalendars =
            withContext(Dispatchers.IO) {
                if (calSource.permitted()) cancellableRunCatching { calSource.calendars() }.getOrDefault(emptyList()) else emptyList()
            }
        availableFolderRoots =
            withContext(Dispatchers.IO) {
                val owner = dashboardAccount?.storage?.identity
                if (owner != null) {
                    val multi =
                        cancellableRunCatching {
                            MultiFolderStorageManager(AndroidStorageGrantBackend(context))
                                .reconcile(owner, activeProfile)
                                .activeFolders
                                .map { it.treeUri }
                        }.getOrDefault(emptyList())
                    val single =
                        cancellableRunCatching {
                            val folders = PhoneFolders(context)
                            folders
                                .folder(owner, activeProfile)
                                ?.takeIf { folders.current(it) }
                                ?.uri
                                ?.toString()
                        }.getOrNull()
                    (multi + listOfNotNull(single)).distinct()
                } else {
                    emptyList()
                }
            }
    }

    LaunchedEffect(subject, dashboardAccount, activeProfile, enrollmentRefreshTick, showPairingPanel, resume) {
        if (subject != null && api.phone != null) {
            val migration =
                withContext(Dispatchers.IO) {
                    cancellableRunCatching {
                        consolidateLocalCalendarGrantsIntoEnrolled(mobileGrantStore, mobileCoordinator, subject)
                    }
                }
            val migrationErr = migration.exceptionOrNull()
            if (migrationErr != null) {
                calendarMigrationError = true
            } else {
                calendarMigrationError = false
                if ((migration.getOrNull() ?: 0) > 0) {
                    cancellableRunCatching { api.nativeGateway.updatePhoneAccess(activeProfile) }
                }
            }
        } else {
            calendarMigrationError = false
        }
        refreshLocalTargets()
    }

    val locale = LocalHermesLocale.current
    val configuration = LocalConfiguration.current
    val grantLabels =
        remember(context, locale, configuration) {
            locale.mobileGrantLabels(context)
        }
    ProfileSettingsLayout(grantLabels.screenTitle, onBack) {
        if (subject != null) {
            if (calendarMigrationError) {
                SettingsNoticeCard(
                    text = grantLabels.calendarMigrationError,
                    tone = HermesBadgeTone.Warning,
                )
            }
            MobileGrantPolicyOverview(
                subject = subject,
                store = mobileGrantStore,
                coordinator = mobileCoordinator,
                availableCalendars = availableCalendars,
                availableFolderRoots = availableFolderRoots,
                activeTaskId = activeTaskId,
                activeSessionId = sessionId,
                botDisplayName = activeProfileLabel,
                localCalendarHandlerEnabled = api.phone != null,
                onPolicyChanged = {
                    val account = dashboardAccount ?: return@MobileGrantPolicyOverview
                    policySyncJob?.cancel()
                    policySyncJob =
                        scope.launch {
                            refreshLocalTargets()
                            cancellableRunCatching {
                                api.nativeGateway.updatePhoneAccess(activeProfile)
                            }
                            cancellableRunCatching {
                                MobileSharingSession(
                                    context = context,
                                    account = account,
                                    profile = activeProfile,
                                    calendar = null,
                                    source = calSource,
                                    phone = phoneLock,
                                    grantStore = mobileGrantStore,
                                    grantCoordinator = mobileCoordinator,
                                ).syncPolicyAndBackground(subject)
                            }
                        }
                },
            )
            HermesButton(
                text = if (showPairingPanel) grantLabels.hidePairingPanel else grantLabels.managePairingPanel,
                style = HermesButtonStyle.Text,
                onClick = { showPairingPanel = !showPairingPanel },
            )
            if (showPairingPanel) {
                MobileSharingPanel(profile = activeProfile)
            }
        } else {
            InlinePhoneControlSwitchRow(
                profile = activeProfile,
                profileLabel = activeProfileLabel,
                store = mobileGrantStore,
                coordinator = mobileCoordinator,
            )
            if (localCalendarSubject != null) {
                LocalCalendarOnlyGrantsSection(
                    subject = localCalendarSubject,
                    store = mobileGrantStore,
                    coordinator = mobileCoordinator,
                    availableCalendars = availableCalendars,
                    activeTaskId = activeTaskId,
                    activeSessionId = sessionId,
                    onPolicyChanged = {
                        policySyncJob?.cancel()
                        policySyncJob =
                            scope.launch {
                                refreshLocalTargets()
                                cancellableRunCatching {
                                    api.nativeGateway.updatePhoneAccess(activeProfile)
                                }
                            }
                    },
                )
            }
            SettingsNoticeCard(
                text =
                    if (localCalendarSubject != null) {
                        grantLabels.unpairedWithLocalCalendarNotice(activeProfileLabel)
                    } else {
                        grantLabels.unpairedNotice(activeProfileLabel)
                    },
                tone = if (localCalendarSubject != null) HermesBadgeTone.Neutral else HermesBadgeTone.Warning,
            )
            HermesButton(
                text = if (showPairingPanel) grantLabels.refreshPairingStatus else grantLabels.pairThisPhoneNow,
                style = HermesButtonStyle.Primary,
                onClick = {
                    if (showPairingPanel) {
                        enrollmentRefreshTick++
                    } else {
                        showPairingPanel = true
                    }
                },
            )
            if (showPairingPanel) {
                MobileSharingPanel(profile = activeProfile)
                HermesButton(
                    text = grantLabels.pairingDoneManageGrants,
                    style = HermesButtonStyle.Tonal,
                    onClick = { enrollmentRefreshTick++ },
                )
            }
        }
    }
}

@Composable
internal fun ParityThemeGalleryRoute(
    transfer: RouteFocus.ThemeTransfer?,
    themeLibrary: ThemeLibrary,
    themePreferences: HermesThemePreferences,
    onCopyText: (String) -> Unit,
    onOpenStorageUsage: (() -> Unit)? = null,
    onBack: () -> Unit,
) {
    ProfileSettingsAppearance(
        onBack = onBack,
        preferences = themePreferences,
        themeLibrary = themeLibrary,
        transfer = transfer,
        onCopyText = onCopyText,
        onOpenStorageUsage = onOpenStorageUsage,
    )
}

@Composable
internal fun ParitySystemDiagnosticsRoute(
    firstSection: DiagnosticSection,
    api: Api,
    serverLabel: String,
    profile: String,
    onCopyText: (String) -> Unit,
    onOpenLogsViewer: () -> Unit,
    importRetained: () -> Boolean,
    importAllowed: () -> Boolean,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val localizedContext = LocalLocalizedContext.current ?: context.forHermesLocale(LocalHermesLocale.current)
    val scope = rememberCoroutineScope()
    val services = api.services
    val profileAccess = api.nativeGateway.phoneProfileAccess(profile)
    val client =
        remember(api, services, profileAccess) {
            runCatching {
                SystemOpsClient(
                    origin = api.origin,
                    client = api.authenticatedHttpClient,
                    services = services,
                    termuxEndpoint = api.termuxEndpoint,
                )
            }.getOrNull()
        }
    if (client == null) {
        ParityOriginNoticeScreen("系统状态与诊断", onBack)
        return
    }
    var uiState by remember(client, profile) {
        mutableStateOf(
            SystemDiagnosticsUiState(
                serverLabel = serverLabel,
                profileLabel = profile,
                loading = true,
            ),
        )
    }
    var pendingDownload by remember(client, profile) { mutableStateOf<PendingBackupDownload?>(null) }
    var downloadJob by remember(client, profile) { mutableStateOf<Job?>(null) }
    DisposableEffect(client, profile) {
        onDispose { downloadJob?.cancel() }
    }
    var refreshJob by remember(client, profile) { mutableStateOf<Job?>(null) }
    var refreshSeq by remember(client, profile) { mutableIntStateOf(0) }

    fun refresh(preserveError: Boolean = false) {
        refreshJob?.cancel()
        val seq = ++refreshSeq
        refreshJob =
            scope.launch {
                uiState = uiState.copy(loading = true, error = if (preserveError) uiState.error else null)
                cancellableRunCatching {
                    val failures = mutableListOf<String>()
                    val status =
                        cancellableRunCatching { client.getStatus(profile) }
                            .onFailure { failures += "状态" }
                            .getOrNull()
                    val health =
                        cancellableRunCatching { client.getHealth() }
                            .onFailure { failures += "健康检查" }
                            .getOrNull()
                    val stats =
                        cancellableRunCatching { client.getSystemStats() }
                            .onFailure { failures += "主机资源" }
                            .getOrNull()
                    val identity =
                        cancellableRunCatching { client.getHostIdentity() }
                            .onFailure { failures += "主机标识" }
                            .getOrNull()
                    if (seq != refreshSeq) return@launch
                    val nextError =
                        when {
                            preserveError && !uiState.error.isNullOrBlank() -> uiState.error
                            failures.isEmpty() -> null
                            else -> "未能获取${failures.joinToString("、")}，当前显示可能不完整"
                        }
                    uiState =
                        uiState.copy(
                            status = status,
                            health = health,
                            stats = stats,
                            identity = identity,
                            loading = false,
                            error = nextError,
                        )
                }.onFailure { err ->
                    if (seq != refreshSeq) return@launch
                    uiState = uiState.copy(loading = false, error = err.message ?: "无法读取系统状态")
                }
            }
    }

    val backupSaveLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            val selection = pendingDownload
            pendingDownload = null
            if (uri == null) return@rememberLauncherForActivityResult
            if (selection == null) {
                uiState = uiState.copy(error = "备份选择已失效，请重新下载。$BACKUP_UNWRITTEN", notice = null)
                return@rememberLauncherForActivityResult
            }
            downloadJob =
                scope.launch {
                    uiState = uiState.copy(loading = true, error = null, notice = null)

                    fun verify() {
                        coroutineContext.ensureActive()
                        val state = uiState
                        selection.verify(api, profile, state.lastBackupReceipt, state.backupStatus)
                    }
                    val document = BackupDocument(::verify) { context.contentResolver.openOutputStream(uri) }
                    try {
                        val bytes =
                            withContext(Dispatchers.IO) {
                                document.use { client.downloadBackup(selection.archive, it, profile, ::verify) }
                            }
                        verify()
                        uiState = uiState.copy(loading = false, notice = "备份已保存（${formatByteSize(bytes)}）")
                    } catch (failure: Exception) {
                        uiState = uiState.copy(loading = false, error = document.failureMessage(failure), notice = null)
                        if (failure is CancellationException) throw failure
                    }
                }
        }

    val resourcesRef = remember(client, profile) { AtomicReference<Resources>(localizedContext.resources) }
    SideEffect { resourcesRef.set(localizedContext.resources) }
    val importDestination = remember(client, profile) { services.rest("/api/ops/import-upload", "POST", profile) }
    // Only synchronized, immutable or independently revocable signals may be read on the sending thread.
    val retained = { importRetained() && profileAccess.current && services.isCurrent(importDestination) }
    val importTarget =
        remember(client, profile) {
            BackupImportTarget(
                instanceProvider = {
                    if (api.phone == null) {
                        api.origin.toString().trimEnd('/')
                    } else {
                        resourcesRef.get().getString(R.string.parity_top_this_phone)
                    }
                },
                profile = profile,
                expiredProvider = { resourcesRef.get().getString(R.string.backup_import_expired) },
            ) {
                importAllowed() &&
                    api.services === services &&
                    retained() &&
                    uiState.status?.configFileTooling != false
            }
        }
    var importQuery by remember(importTarget) { mutableIntStateOf(0) }
    DisposableEffect(importTarget) {
        onDispose { importTarget.close() }
    }

    suspend fun pollImport(receipt: SpawnedActionReceipt): BackgroundActionStatus {
        fun verify() {
            if (!importTarget.current || uiState.lastImportReceipt !== receipt) throw CancellationException()
        }
        verify()
        val polled = client.pollActionStatus(name = receipt.name, actionId = receipt.actionId, profile = profile)
        verify()
        if (!polled.matchesImportReceipt(receipt)) {
            throw ApiException(resourcesRef.get().getString(R.string.backup_import_unconfirmed))
        }
        return polled
    }

    fun showImport(status: BackgroundActionStatus) {
        uiState =
            uiState.copy(
                importStatus = status,
                notice =
                    when {
                        status.isTerminalSuccess -> resourcesRef.get().getString(R.string.backup_import_done)
                        status.running -> resourcesRef.get().getString(R.string.backup_import_running)
                        else -> null
                    },
                error =
                    when {
                        status.isTerminalSuccess || status.running -> null
                        status.exitCode != null && status.exitCode != 0 ->
                            resourcesRef.get().getString(R.string.backup_import_failed, status.exitCode)
                        else -> resourcesRef.get().getString(R.string.backup_import_incomplete)
                    },
            )
    }

    importTarget.selection?.let { ticket ->
        // One registry entry and scope per confirmation. A late result cannot consume a newer selection.
        key(ticket) {
            val importScope = rememberCoroutineScope()
            val picker =
                rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (importTarget.selection !== ticket || ticket.claimed) return@rememberLauncherForActivityResult
                    if (uri == null) {
                        importTarget.finish(ticket)
                        return@rememberLauncherForActivityResult
                    }
                    importScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            if (!importTarget.current) return@launch
                            uiState = uiState.copy(lastImportReceipt = null, importStatus = null, error = null, notice = null)
                            val receipt =
                                importTarget.restore(
                                    ticket,
                                    read = {
                                        withContext(Dispatchers.IO) {
                                            readDocumentBytesBounded(context, uri, MAX_BACKUP_IMPORT_BYTES)
                                        }
                                    },
                                    upload = { name, bytes, guard ->
                                        SystemOpsClient(
                                            origin = api.origin,
                                            client = api.authenticatedHttpClient,
                                            writeGuard = guard,
                                            services = services,
                                            termuxEndpoint = api.termuxEndpoint,
                                        ).importBackupUpload(
                                            name,
                                            bytes,
                                            importTarget.profile,
                                            force = true,
                                            keepHost = false,
                                        )
                                    },
                                )
                            if (!receipt.ok) {
                                uiState = uiState.copy(error = resourcesRef.get().getString(R.string.backup_import_refused))
                                return@launch
                            }
                            if (receipt.name != "import" || (receipt.actionId.isNullOrBlank() && receipt.pid == null)) {
                                throw ApiException(resourcesRef.get().getString(R.string.backup_import_unconfirmed))
                            }
                            uiState = uiState.copy(lastImportReceipt = receipt, importStatus = null)
                            val result =
                                pollOpsActionUntilComplete(
                                    pollOnce = { pollImport(receipt) },
                                    onUpdate = { uiState = uiState.copy(importStatus = it) },
                                )
                            showImport(result)
                            refresh(preserveError = !result.isTerminalSuccess)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            if (importTarget.selection === ticket && importTarget.current) {
                                val message =
                                    when {
                                        error is BackupImportReadFailure && error.sizeOrMemory -> R.string.backup_import_memory
                                        error is BackupImportReadFailure -> R.string.backup_import_unreadable
                                        uiState.lastImportReceipt == null &&
                                            error is ApiException &&
                                            !error.maybeAccepted &&
                                            error.httpCode in 400..499 &&
                                            error.httpCode != 408 -> R.string.backup_import_refused
                                        else -> R.string.backup_import_unconfirmed
                                    }
                                uiState = uiState.copy(error = resourcesRef.get().getString(message), notice = null)
                            }
                        } finally {
                            importTarget.finish(ticket)
                        }
                    }
                }
            LaunchedEffect(ticket) {
                if (!importTarget.current) {
                    importTarget.finish(ticket)
                } else {
                    try {
                        picker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                    } catch (error: RuntimeException) {
                        importTarget.finish(ticket)
                        if (error is CancellationException) throw error
                        uiState =
                            uiState.copy(
                                error = resourcesRef.get().getString(R.string.backup_import_picker_unavailable),
                                notice = null,
                            )
                    }
                }
            }
        }
    }

    LaunchedEffect(client, profile) { refresh() }
    SystemDiagnosticsScreen(
        firstSection = firstSection,
        state = uiState.copy(loading = uiState.loading || importTarget.selection != null),
        importTarget = importTarget,
        onRefresh = ::refresh,
        onStartGateway = {
            scope.launch {
                uiState = uiState.copy(error = null, notice = null)
                cancellableRunCatching { client.startGateway(profile) }
                    .onSuccess {
                        uiState = uiState.copy(notice = "已发送启动指令")
                        refresh()
                    }.onFailure { err -> uiState = uiState.copy(error = err.message ?: "启动 Gateway 失败") }
            }
        },
        onStopGateway = { interrupt ->
            scope.launch {
                uiState = uiState.copy(error = null, notice = null)
                cancellableRunCatching { client.stopGateway(profile = profile, interrupt = interrupt) }
                    .onSuccess {
                        uiState = uiState.copy(notice = "已发送停止指令")
                        refresh()
                    }.onFailure { err -> uiState = uiState.copy(error = err.message ?: "停止 Gateway 失败") }
            }
        },
        onRestartGateway = {
            scope.launch {
                uiState = uiState.copy(error = null, notice = null, recoveryState = GatewayRecoveryState.Restarting)
                cancellableRunCatching {
                    client.restartGateway(profile)
                    client.awaitGatewayRecovery(profile = profile) { recovery ->
                        uiState = uiState.copy(recoveryState = recovery)
                    }
                }.onSuccess { recovery ->
                    when (recovery) {
                        is GatewayRecoveryState.Recovered -> {
                            uiState =
                                uiState.copy(
                                    status = recovery.status,
                                    recoveryState = recovery,
                                    notice = "Hermes Gateway 已重启并恢复运行",
                                )
                            refresh()
                        }
                        is GatewayRecoveryState.TimedOut -> {
                            uiState = uiState.copy(recoveryState = recovery, error = recovery.message)
                        }
                        is GatewayRecoveryState.Failed -> {
                            uiState = uiState.copy(recoveryState = recovery, error = recovery.message)
                        }
                        else -> Unit
                    }
                }.onFailure { err ->
                    uiState =
                        uiState.copy(
                            recoveryState = GatewayRecoveryState.Failed(err.message ?: "重启失败"),
                            error = err.message ?: "重启 Gateway 失败",
                        )
                }
            }
        },
        onRunDoctor = {
            scope.launch {
                uiState = uiState.copy(error = null, notice = null)
                cancellableRunCatching {
                    val receipt = client.runDoctor(profile)
                    pollOpsActionUntilComplete(
                        pollOnce = { client.pollActionStatus(name = receipt.name, actionId = receipt.actionId, profile = profile) },
                        onUpdate = { polled ->
                            uiState =
                                uiState.copy(
                                    doctorStatus = polled,
                                    doctorFindings = parseDiagnosticFindings(polled.lines),
                                )
                        },
                    )
                }.onSuccess { finalStatus ->
                    uiState =
                        uiState.copy(
                            doctorStatus = finalStatus,
                            doctorFindings = parseDiagnosticFindings(finalStatus.lines),
                            notice = if (finalStatus.running) "Doctor 仍在后台运行，请稍后刷新" else "Doctor 检查已完成",
                        )
                }.onFailure { err ->
                    uiState = uiState.copy(error = err.message ?: "运行 Doctor 失败")
                }
            }
        },
        onRunSecurityAudit = {
            scope.launch {
                uiState = uiState.copy(error = null, notice = null)
                cancellableRunCatching {
                    val receipt = client.runSecurityAudit(profile)
                    pollOpsActionUntilComplete(
                        pollOnce = { client.pollActionStatus(name = receipt.name, actionId = receipt.actionId, profile = profile) },
                        onUpdate = { polled ->
                            uiState =
                                uiState.copy(
                                    securityAuditStatus = polled,
                                    securityAuditFindings = parseDiagnosticFindings(polled.lines),
                                )
                        },
                    )
                }.onSuccess { finalStatus ->
                    uiState =
                        uiState.copy(
                            securityAuditStatus = finalStatus,
                            securityAuditFindings = parseDiagnosticFindings(finalStatus.lines),
                            notice = if (finalStatus.running) "安全审计仍在后台运行，请稍后刷新" else "安全审计已完成",
                        )
                }.onFailure { err ->
                    uiState = uiState.copy(error = err.message ?: "运行安全审计失败")
                }
            }
        },
        onCreateBackup = { paused ->
            scope.launch {
                uiState = uiState.copy(lastBackupReceipt = null, backupStatus = null, error = null, notice = null)
                var launchedReceipt: SpawnedActionReceipt? = null
                cancellableRunCatching {
                    val receipt = client.createBackup(profile = profile, routinesPaused = paused)
                    launchedReceipt = receipt
                    uiState = uiState.copy(lastBackupReceipt = receipt, notice = "备份任务已创建，正在打包…")
                    pollOpsActionUntilComplete(
                        pollOnce = { client.pollActionStatus(name = receipt.name, actionId = receipt.actionId, profile = profile) },
                        onUpdate = { polled ->
                            if (polled.matchesBackupReceipt(receipt)) {
                                uiState = uiState.copy(backupStatus = polled)
                            }
                        },
                    )
                }.onSuccess { finalStatus ->
                    val receipt = launchedReceipt ?: uiState.lastBackupReceipt
                    val matched = receipt != null && finalStatus.matchesBackupReceipt(receipt)
                    val ok = matched && finalStatus.isTerminalSuccess
                    uiState =
                        uiState.copy(
                            backupStatus = if (matched) finalStatus else null,
                            notice =
                                when {
                                    matched && finalStatus.running -> "备份仍在后台打包，请稍后刷新"
                                    ok -> "备份已就绪，可点击下载"
                                    else -> null
                                },
                            error =
                                when {
                                    !matched -> "查询结果与当前任务回执不匹配，请重新核对"
                                    finalStatus.running || ok -> null
                                    finalStatus.exitCode != null && finalStatus.exitCode != 0 ->
                                        "备份打包失败（退出码 ${finalStatus.exitCode}）"
                                    else -> "备份打包未完成或被中断，请刷新核对"
                                },
                        )
                }.onFailure { err ->
                    uiState = uiState.copy(error = err.message ?: "创建备份失败")
                }
            }
        },
        onDownloadBackup = { archive ->
            if (pendingDownload != null || downloadJob?.isActive == true) return@SystemDiagnosticsScreen
            val receipt = uiState.lastBackupReceipt
            if (receipt?.archive != archive) return@SystemDiagnosticsScreen
            val selection = PendingBackupDownload(api, profile, receipt)
            try {
                selection.verify(api, profile, receipt, uiState.backupStatus)
                client.requireBackupDownload(profile)
            } catch (failure: Exception) {
                uiState = uiState.copy(error = failure.message ?: "暂时无法下载备份", notice = null)
                return@SystemDiagnosticsScreen
            }
            pendingDownload = selection
            val defaultName = archive.substringAfterLast('/').ifBlank { "hermes-backup.zip" }
            safeLaunchActivityContract(
                onLaunch = { backupSaveLauncher.launch(defaultName) },
                onUnavailable = {
                    pendingDownload = null
                    uiState = uiState.copy(error = "当前设备无法打开系统文件保存选择器")
                },
            )
        },
        onPickImportBackup = {
            if (uiState.importStatus?.running == true || importTarget.selection != null) return@SystemDiagnosticsScreen
            if (importTarget.begin(retained) == null) {
                uiState = uiState.copy(error = resourcesRef.get().getString(R.string.backup_import_expired), notice = null)
            } else {
                importQuery++
            }
        },
        onPollBackupTask = {
            val receipt = uiState.lastBackupReceipt ?: return@SystemDiagnosticsScreen
            scope.launch {
                cancellableRunCatching {
                    client.pollActionStatus(name = receipt.name, actionId = receipt.actionId, profile = profile)
                }.onSuccess { polled ->
                    val matched = polled.matchesBackupReceipt(receipt)
                    val ok = matched && polled.isTerminalSuccess
                    uiState =
                        uiState.copy(
                            backupStatus = if (matched) polled else null,
                            notice =
                                when {
                                    matched && polled.running -> "备份仍在后台打包，请稍后再次查询"
                                    ok -> "备份已就绪，可点击下载"
                                    else -> null
                                },
                            error =
                                when {
                                    !matched -> "查询结果与当前任务回执不匹配，请重新核对"
                                    polled.running || ok -> null
                                    polled.exitCode != null && polled.exitCode != 0 -> "备份打包失败（退出码 ${polled.exitCode}）"
                                    else -> "备份打包未完成或被中断，请刷新核对"
                                },
                        )
                }.onFailure { err ->
                    uiState = uiState.copy(error = err.message ?: "查询打包进度失败")
                }
            }
        },
        onPollImportTask = {
            val receipt = uiState.lastImportReceipt ?: return@SystemDiagnosticsScreen
            if (importTarget.selection != null) return@SystemDiagnosticsScreen
            val query = ++importQuery
            scope.launch {
                val result =
                    try {
                        Result.success(pollImport(receipt))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Result.failure(failure)
                    }
                if (query != importQuery ||
                    !importTarget.current ||
                    importTarget.selection != null ||
                    uiState.lastImportReceipt !== receipt
                ) {
                    return@launch
                }
                result.onSuccess(::showImport).onFailure {
                    uiState = uiState.copy(error = resourcesRef.get().getString(R.string.backup_import_unconfirmed), notice = null)
                }
            }
        },
        onConfirmDebugShare = { consent ->
            scope.launch {
                uiState = uiState.copy(debugShareBusy = true, error = null)
                cancellableRunCatching { client.shareDebugReport(consent = consent, profile = profile) }
                    .onSuccess { outcome -> uiState = uiState.copy(debugShareBusy = false, debugShareOutcome = outcome) }
                    .onFailure { err -> uiState = uiState.copy(debugShareBusy = false, error = err.message) }
            }
        },
        onCopyText = onCopyText,
        onOpenLogsViewer = onOpenLogsViewer,
        onBack = onBack,
    )
}
