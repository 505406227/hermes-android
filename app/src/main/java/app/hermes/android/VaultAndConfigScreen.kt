package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.hermes.android.designsystem.HermesBannerAction
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.HermesStateBanner
import app.hermes.android.designsystem.HermesStateTone
import app.hermes.android.designsystem.LocalHermesSemanticColors
import kotlinx.coroutines.delay
import java.util.Locale

internal enum class VaultConfigTab(
    val label: String,
) {
    VAULT("保险箱"),
    ENV(".env"),
    YAML("YAML"),
    CHECKPOINTS("回滚"),
    WEBHOOKS("Webhooks"),
}

@Immutable
internal data class VaultAndConfigUiState(
    val serverLabel: String = "本机",
    val profile: String = "default",
    val activeSessionId: String? = null,
    val activeTab: VaultConfigTab = VaultConfigTab.VAULT,
    val vault: VaultListResult = VaultListResult(locked = true),
    val vaultLoaded: Boolean = false,
    val vaultError: String? = null,
    val vaultSourcesError: String? = null,
    val envVars: List<EnvVarEntry> = emptyList(),
    val envLoaded: Boolean = false,
    val envError: String? = null,
    val revealedEnvValues: Map<String, String> = emptyMap(),
    val rawYaml: RawYamlConfigDocument = RawYamlConfigDocument(yaml = ""),
    val yamlLoaded: Boolean = false,
    val yamlError: String? = null,
    val checkpoints: List<RollbackCheckpoint> = emptyList(),
    val checkpointsEnabled: Boolean = true,
    val checkpointsLoaded: Boolean = false,
    val checkpointsError: String? = null,
    val opsCheckpoints: List<RollbackCheckpoint> = emptyList(),
    val opsCheckpointsTotalBytes: Long = 0L,
    val opsCheckpointsLoaded: Boolean = false,
    val opsCheckpointsError: String? = null,
    val historyRewoundCount: Int = 0,
    val activeDiff: RollbackDiffResult? = null,
    val webhooks: WebhooksSnapshot = WebhooksSnapshot(),
    val webhooksLoaded: Boolean = false,
    val webhooksError: String? = null,
    val webhookRuntime: WebhookPlatformRuntime? = null,
    val webhookRuntimeError: String? = null,
    val oneTimeWebhookSecret: Pair<String, String>? = null,
    val loading: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
) {
    override fun toString(): String =
        "VaultAndConfigUiState(server=$serverLabel, profile=$profile, session=$activeSessionId, tab=$activeTab, " +
            "revealedEnvCount=${revealedEnvValues.size}, hasOneTimeSecret=${oneTimeWebhookSecret != null})"
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun VaultAndConfigScreen(
    state: VaultAndConfigUiState,
    targetKey: String = state.profile,
    onSelectTab: (VaultConfigTab) -> Unit = {},
    onRefresh: () -> Unit = {},
    onUnlockVault: (passphrase: String) -> Unit = {},
    onLockVault: () -> Unit = {},
    onSelectVaultSource: (sourceId: String) -> Unit = {},
    onAddVaultEntry: (VaultEntryWriteInput, (Result<Unit>) -> Unit) -> Unit = { _, _ -> },
    onUpdateVaultEntry: (VaultEntryWriteInput, (Result<Unit>) -> Unit) -> Unit = { _, _ -> },
    onRemoveVaultEntry: (id: String) -> Unit = {},
    onRevealEnvVarConfirmed: (key: String) -> Unit = {},
    onHideEnvVar: (key: String) -> Unit = {},
    onSaveEnvVar: (key: String, value: String, (Result<Unit>) -> Unit) -> Unit = { _, _, _ -> },
    onDeleteEnvVar: (key: String) -> Unit = {},
    onSaveRawYaml: (yaml: String, expectedHash: String?) -> Unit = { _, _ -> },
    onInspectCheckpointDiff: (hash: String) -> Unit = {},
    onCloseCheckpointDiff: () -> Unit = {},
    onRestoreCheckpointConfirmed: (hash: String, filePath: String?, revertAll: Boolean) -> Unit = { _, _, _ -> },
    onPruneCheckpoints: () -> Unit = {},
    onToggleWebhooksGlobal: (Boolean) -> Unit = {},
    onCreateWebhookRoute: ((WebhookRouteConfig) -> Unit)? = null,
    onUpsertWebhookRoute: (WebhookRouteConfig) -> Unit = {},
    onDismissOneTimeSecret: () -> Unit = {},
    onCopySecret: (String) -> Unit = {},
    onToggleWebhookRoute: (name: String, enabled: Boolean) -> Unit = { _, _ -> },
    onDeleteWebhookRoute: (name: String) -> Unit = {},
    onOpenBoundSession: (() -> Unit)? = null,
    onBack: () -> Unit = {},
) {
    SelfAppControlGuard.ProtectScreen()
    val hasVisibleEnvSecrets = state.activeTab == VaultConfigTab.ENV && state.revealedEnvValues.isNotEmpty()
    ProtectSetupSecrets(active = hasVisibleEnvSecrets)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestRevealedEnv by rememberUpdatedState(state.revealedEnvValues)
    val latestHideEnvVar by rememberUpdatedState(onHideEnvVar)
    var isBackgrounded by remember { mutableStateOf(false) }

    fun hideAllRevealedEnv() {
        latestRevealedEnv.keys.toList().forEach { key -> latestHideEnvVar(key) }
    }

    DisposableEffect(lifecycle) {
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_STOP -> {
                        isBackgrounded = true
                        hideAllRevealedEnv()
                    }
                    Lifecycle.Event.ON_START -> isBackgrounded = false
                    else -> Unit
                }
            }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            hideAllRevealedEnv()
        }
    }

    LaunchedEffect(state.activeTab, state.revealedEnvValues, isBackgrounded) {
        if ((isBackgrounded || state.activeTab != VaultConfigTab.ENV) && state.revealedEnvValues.isNotEmpty()) {
            state.revealedEnvValues.keys
                .toList()
                .forEach { key -> onHideEnvVar(key) }
        }
    }

    var localWebhookSavingLatch by remember(targetKey) { mutableStateOf(false) }
    var sawWebhookSaving by remember(targetKey) { mutableStateOf(state.saving) }
    LaunchedEffect(state.saving, state.webhooks, state.error, state.notice, state.webhooksError, localWebhookSavingLatch) {
        if (state.saving) {
            sawWebhookSaving = true
        } else if (sawWebhookSaving) {
            sawWebhookSaving = false
            localWebhookSavingLatch = false
        } else if (localWebhookSavingLatch) {
            delay(300L)
            localWebhookSavingLatch = false
        }
    }
    val effectiveWebhookSaving = state.saving || localWebhookSavingLatch

    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current

    var showUnlockDialog by rememberSaveable(targetKey) { mutableStateOf(false) }
    var editingVaultEntry by remember(targetKey) { mutableStateOf<VaultEntrySummary?>(null) }
    var showAddVaultDialog by rememberSaveable(targetKey) { mutableStateOf(false) }
    var deleteVaultConfirm by remember(targetKey) { mutableStateOf<VaultEntrySummary?>(null) }

    var revealEnvConfirmKey by rememberSaveable(targetKey) { mutableStateOf<String?>(null) }
    var showEditEnvDialog by rememberSaveable(targetKey) { mutableStateOf(false) }
    var editingEnvKey by rememberSaveable(targetKey) { mutableStateOf("") }
    var deleteEnvConfirmKey by rememberSaveable(targetKey) { mutableStateOf<String?>(null) }

    var lastSyncedYaml by remember(targetKey) { mutableStateOf(state.rawYaml.yaml) }
    var lastSyncedYamlHash by remember(targetKey) { mutableStateOf(state.rawYaml.hash) }
    var yamlDraft by remember(targetKey) { mutableStateOf(state.rawYaml.yaml) }
    val yamlDirty = state.yamlLoaded && yamlDraft != lastSyncedYaml
    val remoteYamlDiverged =
        state.yamlLoaded &&
            yamlDirty &&
            (state.rawYaml.yaml != lastSyncedYaml || state.rawYaml.hash != lastSyncedYamlHash)
    val expectedYamlHashForSave = if (remoteYamlDiverged) lastSyncedYamlHash else state.rawYaml.hash
    LaunchedEffect(targetKey, state.yamlLoaded, state.rawYaml.yaml, state.rawYaml.hash) {
        if (!state.yamlLoaded) return@LaunchedEffect
        if (yamlDraft == lastSyncedYaml || yamlDraft == state.rawYaml.yaml) {
            yamlDraft = state.rawYaml.yaml
            lastSyncedYaml = state.rawYaml.yaml
            lastSyncedYamlHash = state.rawYaml.hash
        }
    }
    var showYamlSaveConfirm by rememberSaveable(targetKey) { mutableStateOf(false) }

    var restoreCheckpointConfirm by remember(targetKey) {
        mutableStateOf<Pair<String, RollbackCheckpoint>?>(null)
    }
    var showPruneConfirm by rememberSaveable(targetKey) { mutableStateOf(false) }

    var editingWebhook by remember(targetKey) { mutableStateOf<WebhookRouteConfig?>(null) }
    var showAddWebhookDialog by rememberSaveable(targetKey) { mutableStateOf(false) }
    var deleteWebhookConfirm by rememberSaveable(targetKey) { mutableStateOf<String?>(null) }

    BackHandler(onBack = onBack)

    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .background(scheme.surface)
                .statusBarsPadding()
                .navigationBarsPadding()
                .displayCutoutPadding(),
    ) {
        HermesPageTopBar(
            title = "高级环境配置",
            onBack = onBack,
            action = {
                HermesIconButton(
                    icon = AppIconName.Refresh,
                    contentDescription = "刷新",
                    onClick = onRefresh,
                    enabled = !state.loading && !state.saving,
                )
            },
        )

        // Provenance banner
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .hermesTonalSurface(HermesSurfaceLevel.Low, RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${state.serverLabel} · Agent: ${state.profile}",
                style = MaterialTheme.typography.labelLarge,
                color = scheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }

        // Section selector chips
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            VaultConfigTab.entries.forEach { tab ->
                HermesFilterChip(
                    label = tab.label,
                    selected = state.activeTab == tab,
                    onClick = {
                        if (tab != VaultConfigTab.ENV) hideAllRevealedEnv()
                        onSelectTab(tab)
                    },
                )
            }
        }

        if (!state.error.isNullOrBlank()) {
            HermesStateBanner(
                title = state.error,
                tone = HermesStateTone.Error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        } else if (!state.notice.isNullOrBlank()) {
            HermesStateBanner(
                title = state.notice,
                tone = HermesStateTone.Ok,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        when (state.activeTab) {
            VaultConfigTab.VAULT -> {
                if (state.loading && !state.vaultLoaded && state.vaultError.isNullOrBlank()) {
                    HermesShimmerList(
                        count = 4,
                        lines = 2,
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                } else {
                    VaultTabContent(
                        vault = state.vault,
                        vaultLoaded = state.vaultLoaded,
                        vaultError = state.vaultError,
                        vaultSourcesError = state.vaultSourcesError,
                        loading = state.loading,
                        saving = state.saving,
                        onRetry = onRefresh,
                        onOpenUnlock = { if (!state.saving && state.vaultLoaded) showUnlockDialog = true },
                        onLock = { if (!state.saving && state.vaultLoaded) onLockVault() },
                        onSelectSource = { if (!state.saving && state.vaultLoaded) onSelectVaultSource(it) },
                        onOpenAdd = { if (!state.saving && state.vaultLoaded) showAddVaultDialog = true },
                        onEdit = { if (!state.saving && state.vaultLoaded) editingVaultEntry = it },
                        onDelete = { if (!state.saving && state.vaultLoaded) deleteVaultConfirm = it },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
            }
            VaultConfigTab.ENV -> {
                if (state.loading && !state.envLoaded && state.envError.isNullOrBlank()) {
                    HermesShimmerList(
                        count = 4,
                        lines = 2,
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                } else {
                    EnvTabContent(
                        envVars = state.envVars,
                        envLoaded = state.envLoaded,
                        envError = state.envError,
                        revealed = state.revealedEnvValues,
                        loading = state.loading,
                        saving = state.saving,
                        onRetry = onRefresh,
                        onAdd = {
                            if (!state.saving && state.envLoaded) {
                                editingEnvKey = ""
                                showEditEnvDialog = true
                            }
                        },
                        onEdit = { key ->
                            if (!state.saving && state.envLoaded) {
                                editingEnvKey = key
                                showEditEnvDialog = true
                            }
                        },
                        onRequestReveal = { key -> if (!state.saving && state.envLoaded) revealEnvConfirmKey = key },
                        onHide = { key -> if (!state.saving && state.envLoaded) onHideEnvVar(key) },
                        onRequestDelete = { key -> if (!state.saving && state.envLoaded) deleteEnvConfirmKey = key },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
            }
            VaultConfigTab.YAML -> {
                if (state.loading && !state.yamlLoaded && state.yamlError.isNullOrBlank()) {
                    HermesShimmerList(
                        count = 5,
                        lines = 2,
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                } else if (!state.yamlLoaded) {
                    Column(
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        HermesStateBanner(
                            title =
                                if (!state.yamlError.isNullOrBlank()) {
                                    "读取 YAML 配置失败：${state.yamlError}"
                                } else {
                                    "尚未读取 YAML 配置"
                                },
                            tone = if (!state.yamlError.isNullOrBlank()) HermesStateTone.Error else HermesStateTone.Neutral,
                            actions =
                                listOf(
                                    HermesBannerAction(
                                        label = "重试",
                                        emphasized = true,
                                        enabled = !state.loading && !state.saving,
                                        onClick = onRefresh,
                                    ),
                                ),
                        )
                    }
                } else {
                    val yamlCheck = remember(yamlDraft) { validateYamlBasicSyntax(yamlDraft) }
                    Column(
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!state.yamlError.isNullOrBlank()) {
                            HermesStateBanner(
                                title = "YAML 刷新失败，当前显示上次快照：${state.yamlError}",
                                tone = HermesStateTone.Warn,
                                actions =
                                    listOf(
                                        HermesBannerAction(
                                            label = "重试",
                                            emphasized = true,
                                            enabled = !state.loading && !state.saving,
                                            onClick = onRefresh,
                                        ),
                                    ),
                            )
                        }
                        if (remoteYamlDiverged) {
                            HermesStateBanner(
                                title = "远端 YAML 已变更，当前保留你的未保存草稿",
                                tone = HermesStateTone.Warn,
                                actions =
                                    listOf(
                                        HermesBannerAction(
                                            label = "放弃更改并载入最新",
                                            emphasized = true,
                                            destructive = true,
                                            enabled = !state.saving,
                                            onClick = {
                                                yamlDraft = state.rawYaml.yaml
                                                lastSyncedYaml = state.rawYaml.yaml
                                                lastSyncedYamlHash = state.rawYaml.hash
                                            },
                                        ),
                                    ),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = state.rawYaml.path ?: "config.yaml",
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            HermesButton(
                                text = "还原",
                                style = HermesButtonStyle.Tonal,
                                enabled = yamlDirty && !state.saving,
                                onClick = { yamlDraft = lastSyncedYaml },
                            )
                            HermesButton(
                                text = if (state.saving) "保存中…" else "保存 YAML",
                                enabled = !state.rawYaml.readOnly && yamlCheck.valid && yamlDirty && !state.saving,
                                onClick = { showYamlSaveConfirm = true },
                            )
                        }
                        if (!yamlCheck.valid) {
                            Text(
                                text = yamlCheck.issues.joinToString("\n"),
                                color = semantic.danger,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        OutlinedTextField(
                            value = yamlDraft,
                            onValueChange = { if (!state.rawYaml.readOnly && !state.saving) yamlDraft = it },
                            readOnly = state.rawYaml.readOnly || state.saving,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        )
                    }
                }
            }
            VaultConfigTab.CHECKPOINTS -> {
                if (
                    state.loading &&
                    !state.checkpointsLoaded &&
                    !state.opsCheckpointsLoaded &&
                    state.checkpointsError.isNullOrBlank() &&
                    state.opsCheckpointsError.isNullOrBlank()
                ) {
                    HermesShimmerList(
                        count = 3,
                        lines = 2,
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                } else {
                    CheckpointsTabContent(
                        activeSessionId = state.activeSessionId,
                        checkpoints = state.checkpoints,
                        checkpointsEnabled = state.checkpointsEnabled,
                        checkpointsLoaded = state.checkpointsLoaded,
                        checkpointsError = state.checkpointsError,
                        opsDirs = state.opsCheckpoints,
                        totalBytes = state.opsCheckpointsTotalBytes,
                        opsLoaded = state.opsCheckpointsLoaded,
                        opsError = state.opsCheckpointsError,
                        historyRewoundCount = state.historyRewoundCount,
                        loading = state.loading,
                        saving = state.saving,
                        onRetry = onRefresh,
                        onOpenBoundSession = onOpenBoundSession,
                        onInspectDiff = onInspectCheckpointDiff,
                        onRequestRestore = { cp ->
                            state.activeSessionId?.takeIf(String::isNotBlank)?.let { sid ->
                                restoreCheckpointConfirm = sid to cp
                            }
                        },
                        onRequestPrune = { showPruneConfirm = true },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
            }
            VaultConfigTab.WEBHOOKS -> {
                if (state.loading && !state.webhooksLoaded && state.webhooksError.isNullOrBlank()) {
                    HermesShimmerList(
                        count = 3,
                        lines = 2,
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                } else {
                    WebhooksTabContent(
                        snapshot = state.webhooks,
                        loaded = state.webhooksLoaded,
                        loadError = state.webhooksError,
                        runtime = state.webhookRuntime,
                        runtimeError = state.webhookRuntimeError,
                        loading = state.loading,
                        saving = effectiveWebhookSaving,
                        onRetry = onRefresh,
                        onToggleGlobal = { enabled ->
                            if (!effectiveWebhookSaving && state.webhooksLoaded && state.webhooksError.isNullOrBlank()) {
                                localWebhookSavingLatch = true
                                onToggleWebhooksGlobal(enabled)
                            }
                        },
                        onAdd = {
                            if (!effectiveWebhookSaving && state.webhooksLoaded && state.webhooksError.isNullOrBlank()) {
                                showAddWebhookDialog = true
                            }
                        },
                        onEdit = { route ->
                            if (!effectiveWebhookSaving && state.webhooksLoaded && state.webhooksError.isNullOrBlank()) {
                                editingWebhook = route
                            }
                        },
                        onToggleRoute = { name, enabled ->
                            if (!effectiveWebhookSaving && state.webhooksLoaded && state.webhooksError.isNullOrBlank()) {
                                localWebhookSavingLatch = true
                                onToggleWebhookRoute(name, enabled)
                            }
                        },
                        onRequestDelete = { name ->
                            if (!effectiveWebhookSaving && state.webhooksLoaded && state.webhooksError.isNullOrBlank()) {
                                deleteWebhookConfirm = name
                            }
                        },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
            }
        }
    }

    // --- Dialogs ---

    if (showUnlockDialog) {
        var passphrase by remember { mutableStateOf("") }
        SettingsConfirmDialog(
            title = "解锁本地加密密钥库",
            confirmLabel = "解锁",
            confirmEnabled = passphrase.isNotEmpty(),
            onDismiss = {
                passphrase = ""
                showUnlockDialog = false
            },
            onConfirm = {
                val submitted = passphrase
                passphrase = ""
                showUnlockDialog = false
                onUnlockVault(submitted)
            },
            body = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    SecureDialogWindowEffect()
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = { passphrase = it },
                        label = { Text("主口令") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        singleLine = true,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .semantics { password() }
                                .blockSecretCopyCut(),
                    )
                }
            },
        )
    }

    if (showAddVaultDialog || editingVaultEntry != null) {
        VaultEntryEditorDialog(
            existing = editingVaultEntry,
            saving = state.saving,
            onSave = { input, onResult ->
                val isUpdate = editingVaultEntry != null
                if (isUpdate) {
                    onUpdateVaultEntry(input, onResult)
                } else {
                    onAddVaultEntry(input, onResult)
                }
            },
            onDismiss = {
                showAddVaultDialog = false
                editingVaultEntry = null
            },
        )
    }

    deleteVaultConfirm?.let { entry ->
        SettingsConfirmDialog(
            title = "删除密钥条目",
            impact = "确定要从密钥库中永久移除「${entry.name}」吗？",
            confirmLabel = "删除",
            destructive = true,
            onDismiss = { deleteVaultConfirm = null },
            onConfirm = {
                deleteVaultConfirm = null
                onRemoveVaultEntry(entry.id)
            },
        )
    }

    revealEnvConfirmKey?.let { key ->
        SettingsConfirmDialog(
            title = "确认查看明文",
            impact = "即将向服务端请求并临时在屏幕上显示环境变量 $key 的明文内容，请确保周围无他人窥屏。",
            confirmLabel = "确认显示",
            onDismiss = { revealEnvConfirmKey = null },
            onConfirm = {
                revealEnvConfirmKey = null
                onRevealEnvVarConfirmed(key)
            },
        )
    }

    if (showEditEnvDialog) {
        EnvVarEditorDialog(
            initialKey = editingEnvKey,
            saving = state.saving,
            onSave = { key, value, onResult ->
                onSaveEnvVar(key, value, onResult)
            },
            onDismiss = { showEditEnvDialog = false },
        )
    }

    deleteEnvConfirmKey?.let { key ->
        SettingsConfirmDialog(
            title = "删除环境变量",
            impact = "确定要移除环境变量 $key 吗？依赖该变量的插件或服务可能受到影响。",
            confirmLabel = "删除",
            destructive = true,
            onDismiss = { deleteEnvConfirmKey = null },
            onConfirm = {
                onHideEnvVar(key)
                deleteEnvConfirmKey = null
                onDeleteEnvVar(key)
            },
        )
    }

    if (showYamlSaveConfirm) {
        SettingsConfirmDialog(
            title = "保存原始 YAML 配置",
            impact = "即将直接覆盖服务端 ${state.rawYaml.path ?: "config.yaml"}。格式或字段错误可能导致部分功能异常，是否继续？",
            confirmLabel = "确认保存",
            destructive = true,
            onDismiss = { showYamlSaveConfirm = false },
            onConfirm = {
                showYamlSaveConfirm = false
                onSaveRawYaml(yamlDraft, expectedYamlHashForSave)
            },
        )
    }

    state.activeDiff?.let { diff ->
        AlertDialog(
            onDismissRequest = onCloseCheckpointDiff,
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = { Text("检查点差异 · ${diff.checkpointId}", style = MaterialTheme.typography.titleMedium, color = scheme.onSurface) },
            text = {
                Column(
                    modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (diff.summary.isNotBlank()) Text(diff.summary, style = MaterialTheme.typography.bodySmall)
                    if (diff.changedFiles.isNotEmpty()) {
                        Text("变更文件: ${diff.changedFiles.joinToString(", ")}", style = MaterialTheme.typography.labelSmall)
                    }
                    if (diff.unifiedDiff.length >= ROLLBACK_DIFF_MAX_CHARS) {
                        Text(
                            text = "差异内容已在服务端截断（上限 $ROLLBACK_DIFF_MAX_CHARS 字符）",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    HorizontalDivider()
                    Text(
                        text = diff.unifiedDiff.ifBlank { "无文本差异" },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            },
            confirmButton = { HermesButton("关闭", style = HermesButtonStyle.Tonal, onClick = onCloseCheckpointDiff) },
        )
    }

    restoreCheckpointConfirm?.let { (expectedSessionId, cp) ->
        var revertAll by remember(expectedSessionId, cp.id) { mutableStateOf(false) }
        var singleFilePath by remember(expectedSessionId, cp.id) { mutableStateOf("") }
        val isWholeTree = singleFilePath.isBlank()
        SettingsConfirmDialog(
            title = "确认回滚到检查点",
            confirmLabel = if (isWholeTree) "确认整树回滚" else "确认覆盖单文件",
            destructive = true,
            onDismiss = { restoreCheckpointConfirm = null },
            onConfirm = {
                val targetFile = singleFilePath.trim().takeIf { it.isNotEmpty() }
                restoreCheckpointConfirm = null
                if (state.activeSessionId == expectedSessionId) {
                    onRestoreCheckpointConfirmed(cp.id, targetFile, revertAll && targetFile == null)
                }
            },
            body = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text =
                            "会话：$expectedSessionId\n" +
                                "检查点：${cp.label}（${cp.id}）",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text =
                            if (isWholeTree) {
                                "将执行工作区全量恢复（不能替代定向撤销）。服务端会自动保存回滚前安全快照；" +
                                    "默认安全模式仅在代理写入账本非空时跳过手动修改过的文件（账本为空时会退回整树恢复），" +
                                    "不支持同文件局部合并或保留 Git 暂存区差异；" +
                                    "若最新对话轮次包含或晚于此检查点，服务端可能撤回该最新对话记录。"
                            } else {
                                "将仅恢复指定文件「${singleFilePath.trim()}」。" +
                                    "服务端对单文件恢复固定使用 safe=False，会覆盖该文件全部内容（含同文件手动修改与暂存改动），" +
                                    "不会撤回对话历史。"
                            },
                        style = MaterialTheme.typography.bodySmall,
                        color = semantic.warning,
                    )
                    OutlinedTextField(
                        value = singleFilePath,
                        onValueChange = { singleFilePath = it },
                        label = { Text("仅恢复单个文件路径（留空恢复工作区）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (isWholeTree) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = "同时还原手动修改（--all）",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(
                                checked = revertAll,
                                onCheckedChange = { revertAll = it },
                                colors = hermesSwitchColors(LocalPalette.current),
                            )
                        }
                        Text(
                            text =
                                if (revertAll) {
                                    "已开启 --all：将直接覆盖工作区中所有文件（包括全部手动修改）。"
                                } else {
                                    "未开启 --all：仅在服务端存在代理写入账本时尝试跳过手动修改；" +
                                        "若账本为空，服务端仍会退回整树全量恢复并覆盖手改。" +
                                        "若必须保留手改，请勿执行整树回滚，先用差异预览核对再定向手动撤销。"
                                },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (revertAll) semantic.danger else semantic.warning,
                        )
                    }
                }
            },
        )
    }

    if (showPruneConfirm) {
        SettingsConfirmDialog(
            title = "启动检查点存储清理",
            impact =
                "即将触发服务端默认后台清理任务（hermes checkpoints prune：默认保留 7 天、上限 500 MiB、不含自定义保留个数参数）。" +
                    "接口仅返回启动回执，清理结果需稍后刷新核对；若存在孤儿项目且无交互确认，服务端 CLI 可能会自动中止。",
            confirmLabel = "启动清理",
            destructive = true,
            onDismiss = { showPruneConfirm = false },
            onConfirm = {
                showPruneConfirm = false
                onPruneCheckpoints()
            },
        )
    }

    if (showAddWebhookDialog || editingWebhook != null) {
        val existingRouteNames =
            remember(state.webhooks.routes) {
                state.webhooks.routes.mapTo(HashSet()) { it.name.trim().lowercase(Locale.ROOT) }
            }
        WebhookRouteEditorDialog(
            existing = editingWebhook,
            existingRouteNames = existingRouteNames,
            onSave = { route ->
                if (effectiveWebhookSaving || !state.webhooksLoaded || !state.webhooksError.isNullOrBlank()) return@WebhookRouteEditorDialog
                val isCreate = editingWebhook == null
                showAddWebhookDialog = false
                editingWebhook = null
                localWebhookSavingLatch = true
                if (isCreate) {
                    (onCreateWebhookRoute ?: onUpsertWebhookRoute)(route)
                } else {
                    onUpsertWebhookRoute(route)
                }
            },
            onDismiss = {
                showAddWebhookDialog = false
                editingWebhook = null
            },
        )
    }

    state.oneTimeWebhookSecret?.let { (routeName, secretValue) ->
        AlertDialog(
            onDismissRequest = onDismissOneTimeSecret,
            properties = DialogProperties(dismissOnClickOutside = false),
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = { Text("请立即保存一次性密钥", style = MaterialTheme.typography.titleMedium, color = scheme.onSurface) },
            text = {
                SecureDialogWindowEffect()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "路由 /webhooks/$routeName 的 HMAC 密钥仅在创建或重建后展示一次，关闭后无法再次读取。",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    Text(
                        text = secretValue,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = scheme.onSurface,
                    )
                }
            },
            dismissButton = {
                HermesButton("复制密钥", style = HermesButtonStyle.Tonal, onClick = { onCopySecret(secretValue) })
            },
            confirmButton = {
                HermesButton("我已保存", onClick = onDismissOneTimeSecret)
            },
        )
    }

    deleteWebhookConfirm?.let { name ->
        SettingsConfirmDialog(
            title = "删除 Webhook 路由",
            impact = "确定要删除入站路由 /webhooks/$name 吗？外部触发将立即失效。",
            confirmLabel = "删除",
            destructive = true,
            onDismiss = { deleteWebhookConfirm = null },
            onConfirm = {
                if (effectiveWebhookSaving || !state.webhooksLoaded || !state.webhooksError.isNullOrBlank()) return@SettingsConfirmDialog
                deleteWebhookConfirm = null
                localWebhookSavingLatch = true
                onDeleteWebhookRoute(name)
            },
        )
    }
}

@Composable
private fun VaultTabContent(
    vault: VaultListResult,
    vaultLoaded: Boolean,
    vaultError: String?,
    vaultSourcesError: String?,
    loading: Boolean,
    saving: Boolean,
    onRetry: () -> Unit,
    onOpenUnlock: () -> Unit,
    onLock: () -> Unit,
    onSelectSource: (String) -> Unit,
    onOpenAdd: () -> Unit,
    onEdit: (VaultEntrySummary) -> Unit,
    onDelete: (VaultEntrySummary) -> Unit,
    modifier: Modifier = Modifier,
) {
    val canMutate = !saving && vaultLoaded
    val retryAction =
        listOf(
            HermesBannerAction(
                label = "重试",
                emphasized = true,
                enabled = !loading && !saving,
                onClick = onRetry,
            ),
        )
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!vaultLoaded) {
            item(key = "vault_load_error") {
                HermesStateBanner(
                    title =
                        if (!vaultError.isNullOrBlank()) {
                            "读取保险箱失败：$vaultError"
                        } else {
                            "尚未读取保险箱状态"
                        },
                    tone = if (!vaultError.isNullOrBlank()) HermesStateTone.Error else HermesStateTone.Neutral,
                    actions = retryAction,
                )
            }
            return@LazyColumn
        }
        if (!vaultError.isNullOrBlank()) {
            item(key = "vault_stale_warning") {
                HermesStateBanner(
                    title = "保险箱刷新失败，当前显示上次快照：$vaultError",
                    tone = HermesStateTone.Warn,
                    actions = retryAction,
                )
            }
        }
        item(key = "vault_lock_card") {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesTonalSurface(HermesSurfaceLevel.Standard, RoundedCornerShape(16.dp))
                        .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (vault.locked) "环境保险箱已锁定" else "环境保险箱已解锁",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "当前来源: ${vault.activeSource} · 共 ${vault.items.size} 条",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (vault.locked) {
                    HermesButton(text = "解锁", enabled = canMutate, onClick = onOpenUnlock)
                } else {
                    HermesButton(text = "新增", style = HermesButtonStyle.Tonal, enabled = canMutate, onClick = onOpenAdd)
                    HermesButton(text = "锁定", style = HermesButtonStyle.Text, enabled = canMutate, onClick = onLock)
                }
            }
        }
        if (!vaultSourcesError.isNullOrBlank()) {
            item(key = "vault_sources_error") {
                HermesStateBanner(
                    title = "读取保险箱来源失败：$vaultSourcesError",
                    tone = HermesStateTone.Warn,
                    actions =
                        listOf(
                            HermesBannerAction(
                                label = "重试",
                                enabled = !loading && !saving,
                                onClick = onRetry,
                            ),
                        ),
                )
            }
        }
        if (vault.sources.isNotEmpty()) {
            item(key = "vault_sources") {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    vault.sources.forEach { src ->
                        HermesFilterChip(
                            label = src.label,
                            selected = src.active,
                            enabled = src.available && canMutate,
                            onClick = { onSelectSource(src.id) },
                        )
                    }
                }
            }
        }
        items(vault.items, key = { it.id }) { entry ->
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesTonalSurface(HermesSurfaceLevel.Low, RoundedCornerShape(14.dp))
                        .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(entry.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                val details =
                    listOfNotNull(
                        entry.kind.takeIf { it.isNotBlank() },
                        entry.username.takeIf { it.isNotBlank() },
                        entry.url.takeIf { it.isNotBlank() },
                    ).joinToString(" · ")
                if (details.isNotBlank()) {
                    Text(details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = canMutate, onClick = { onEdit(entry) }) { Text("编辑") }
                    TextButton(enabled = canMutate, onClick = { onDelete(entry) }) { Text("删除") }
                }
            }
        }
    }
}

@Composable
private fun EnvTabContent(
    envVars: List<EnvVarEntry>,
    envLoaded: Boolean,
    envError: String?,
    revealed: Map<String, String>,
    loading: Boolean,
    saving: Boolean,
    onRetry: () -> Unit,
    onAdd: () -> Unit,
    onEdit: (String) -> Unit,
    onRequestReveal: (String) -> Unit,
    onHide: (String) -> Unit,
    onRequestDelete: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (revealed.isNotEmpty()) SecureDialogWindowEffect()
    val retryAction =
        listOf(
            HermesBannerAction(
                label = "重试",
                emphasized = true,
                enabled = !loading && !saving,
                onClick = onRetry,
            ),
        )
    if (!envLoaded) {
        Column(modifier = modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            HermesStateBanner(
                title =
                    if (!envError.isNullOrBlank()) {
                        "读取环境变量失败：$envError"
                    } else {
                        "尚未读取环境变量"
                    },
                tone = if (!envError.isNullOrBlank()) HermesStateTone.Error else HermesStateTone.Neutral,
                actions = retryAction,
            )
        }
        return
    }
    val canMutate = !saving
    var filter by rememberSaveable { mutableStateOf("") }
    val filtered =
        remember(envVars, filter) {
            val q = filter.trim().lowercase()
            envVars.filter { q.isEmpty() || it.key.lowercase().contains(q) || it.category.lowercase().contains(q) }
        }
    Column(modifier = modifier) {
        if (!envError.isNullOrBlank()) {
            HermesStateBanner(
                title = "环境变量刷新失败，当前显示上次快照：$envError",
                tone = HermesStateTone.Warn,
                actions = retryAction,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val searchFocus = LocalFocusManager.current
            CatalogSearchBar(
                query = filter,
                onQueryChange = { filter = it },
                placeholder = "搜索环境变量名…",
                modifier = Modifier.weight(1f),
                inputModifier = Modifier.testTag("environment-search"),
                onSearch = { searchFocus.clearFocus() },
            )
            HermesButton(text = "新增", style = HermesButtonStyle.Tonal, enabled = canMutate, onClick = onAdd)
        }
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(filtered, key = { it.key }) { item ->
                val plain = revealed[item.key]
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .hermesTonalSurface(HermesSurfaceLevel.Low, RoundedCornerShape(14.dp))
                            .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(item.key, style = MaterialTheme.typography.titleSmall, fontFamily = FontFamily.Monospace)
                    Text(
                        text = plain ?: item.maskedValue,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (plain == null) {
                            TextButton(enabled = canMutate, onClick = { onRequestReveal(item.key) }) {
                                HermesIconGlyph(
                                    HermesIcon.Eye,
                                    contentDescription = null,
                                    tint =
                                        if (canMutate) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    modifier = Modifier.padding(end = 6.dp),
                                )
                                Text("查看明文")
                            }
                        } else {
                            TextButton(enabled = canMutate, onClick = { onHide(item.key) }) { Text("隐藏") }
                        }
                        TextButton(enabled = canMutate, onClick = { onEdit(item.key) }) { Text("修改") }
                        TextButton(enabled = canMutate, onClick = { onRequestDelete(item.key) }) { Text("删除") }
                    }
                }
            }
        }
    }
}

@Composable
private fun CheckpointsTabContent(
    activeSessionId: String?,
    checkpoints: List<RollbackCheckpoint>,
    checkpointsEnabled: Boolean,
    checkpointsLoaded: Boolean,
    checkpointsError: String?,
    opsDirs: List<RollbackCheckpoint>,
    totalBytes: Long,
    opsLoaded: Boolean,
    opsError: String?,
    historyRewoundCount: Int,
    loading: Boolean,
    saving: Boolean,
    onRetry: () -> Unit,
    onOpenBoundSession: (() -> Unit)?,
    onInspectDiff: (String) -> Unit,
    onRequestRestore: (RollbackCheckpoint) -> Unit,
    onRequestPrune: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val retryAction =
        listOf(
            HermesBannerAction(
                label = "重试",
                emphasized = true,
                enabled = !loading && !saving,
                onClick = onRetry,
            ),
        )
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "cp_header") {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesTonalSurface(HermesSurfaceLevel.Standard, RoundedCornerShape(14.dp))
                        .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = if (activeSessionId.isNullOrBlank()) "未绑定活动会话" else "绑定会话：$activeSessionId",
                    style = MaterialTheme.typography.titleSmall,
                )
                if (activeSessionId.isNullOrBlank()) {
                    Text(
                        text = "请先在聊天中打开目标会话后再查看或恢复文件检查点。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (!checkpointsError.isNullOrBlank()) {
                    HermesStateBanner(
                        title =
                            if (checkpointsLoaded) {
                                "检查点刷新失败，当前显示上次快照：$checkpointsError"
                            } else {
                                "读取检查点失败：$checkpointsError"
                            },
                        tone = if (checkpointsLoaded) HermesStateTone.Warn else HermesStateTone.Error,
                        actions = retryAction,
                    )
                } else if (checkpointsLoaded && !checkpointsEnabled) {
                    HermesStateBanner(title = "当前会话未启用文件系统检查点", tone = HermesStateTone.Neutral)
                } else if (checkpointsLoaded) {
                    Text(
                        text = "可用检查点 (${checkpoints.size})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (historyRewoundCount > 0 && onOpenBoundSession != null) {
                    HermesButton(
                        text = "打开并同步会话",
                        style = HermesButtonStyle.Tonal,
                        onClick = onOpenBoundSession,
                    )
                }
            }
        }
        items(checkpoints, key = { it.id }) { cp ->
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesTonalSurface(HermesSurfaceLevel.Low, RoundedCornerShape(14.dp))
                        .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(cp.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                val tsPart =
                    cp.timestampIso
                        .takeIf { it.isNotBlank() }
                        ?.let { " · $it" }
                        .orEmpty()
                Text(
                    text = "${cp.id}$tsPart",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = !saving && !activeSessionId.isNullOrBlank(), onClick = { onInspectDiff(cp.id) }) {
                        Text("查看差异")
                    }
                    TextButton(enabled = !saving && !activeSessionId.isNullOrBlank(), onClick = { onRequestRestore(cp) }) {
                        Text("回滚到此状态")
                    }
                }
            }
        }
        item(key = "cp_storage") {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesTonalSurface(HermesSurfaceLevel.Low, RoundedCornerShape(14.dp))
                        .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("检查点存储目录（只读统计）", style = MaterialTheme.typography.titleSmall)
                        Text(
                            text =
                                if (!opsLoaded) {
                                    "占用未知"
                                } else {
                                    "总占用：${formatArtifactSize(totalBytes)} · ${opsDirs.size} 个目录"
                                },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    HermesButton(
                        text = "清理存储",
                        style = HermesButtonStyle.Tonal,
                        enabled = !saving,
                        onClick = onRequestPrune,
                    )
                }
                if (!opsError.isNullOrBlank()) {
                    HermesStateBanner(
                        title =
                            if (opsLoaded) {
                                "存储统计刷新失败，当前显示上次快照：$opsError"
                            } else {
                                opsError
                            },
                        tone = if (opsLoaded) HermesStateTone.Warn else HermesStateTone.Error,
                        actions = retryAction,
                    )
                }
                if (opsLoaded) {
                    opsDirs.forEach { dir ->
                        Text(
                            text = "${dir.id} · ${dir.filesCount} 个文件 · ${formatArtifactSize(dir.sizeBytes ?: 0L)}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

internal fun webhookRuntimeLabel(
    runtime: WebhookPlatformRuntime?,
    runtimeError: String?,
): Pair<String, HermesBadgeTone>? {
    if (!runtimeError.isNullOrBlank()) return "运行状态读取失败" to HermesBadgeTone.Danger
    if (runtime == null) return null
    if (runtime.disabledByRelay) return "由团队网关托管" to HermesBadgeTone.Secondary
    if (runtime.state == "disabled" || !runtime.enabled) return null
    return when {
        runtime.state == "connected" -> "运行中" to HermesBadgeTone.Success
        runtime.state == "connecting" -> "连接中" to HermesBadgeTone.Waiting
        runtime.state == "retrying" -> "重试中" to HermesBadgeTone.Waiting
        runtime.state == "pending_restart" -> "待重启生效" to HermesBadgeTone.Warning
        runtime.state == "startup_failed" || runtime.state == "error" -> "启动失败" to HermesBadgeTone.Danger
        runtime.state == "gateway_stopped" -> "网关未运行" to HermesBadgeTone.Neutral
        runtime.state == "shared" -> "共享监听" to HermesBadgeTone.Secondary
        runtime.state == "unavailable" -> "暂不可用" to HermesBadgeTone.Warning
        runtime.state == "not_configured" -> "待配置" to HermesBadgeTone.Warning
        runtime.state.isNotBlank() -> runtime.state to HermesBadgeTone.Neutral
        else -> null
    }
}

@Composable
private fun WebhooksTabContent(
    snapshot: WebhooksSnapshot,
    loaded: Boolean,
    loadError: String?,
    runtime: WebhookPlatformRuntime?,
    runtimeError: String?,
    loading: Boolean,
    saving: Boolean,
    onRetry: () -> Unit,
    onToggleGlobal: (Boolean) -> Unit,
    onAdd: () -> Unit,
    onEdit: (WebhookRouteConfig) -> Unit,
    onToggleRoute: (String, Boolean) -> Unit,
    onRequestDelete: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val canMutate = !saving && loaded && loadError.isNullOrBlank()
    val retryAction =
        listOf(
            HermesBannerAction(
                label = "重试",
                emphasized = true,
                enabled = !loading && !saving,
                onClick = onRetry,
            ),
        )
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!loadError.isNullOrBlank()) {
            item(key = "wh_error") {
                HermesStateBanner(
                    title =
                        if (loaded) {
                            "Webhook 配置刷新失败，当前显示上次快照：$loadError"
                        } else {
                            "读取 Webhook 配置失败：$loadError"
                        },
                    tone = if (loaded) HermesStateTone.Warn else HermesStateTone.Error,
                    actions = retryAction,
                )
            }
        }
        item(key = "wh_global") {
            val runtimeBadge = webhookRuntimeLabel(runtime, runtimeError)
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesTonalSurface(HermesSurfaceLevel.Standard, RoundedCornerShape(16.dp))
                        .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("入站 Webhook 服务", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        val cfgText =
                            when {
                                !loaded -> "配置未知"
                                snapshot.enabled -> "配置已启用 · ${snapshot.routes.size} 条路由"
                                else -> "配置已关闭 · ${snapshot.routes.size} 条路由"
                            }
                        Text(
                            text = cfgText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = snapshot.enabled,
                        enabled = canMutate,
                        onCheckedChange = { if (canMutate) onToggleGlobal(it) },
                        colors = hermesSwitchColors(LocalPalette.current),
                    )
                    HermesButton(
                        text = "新建路由",
                        style = HermesButtonStyle.Tonal,
                        enabled = canMutate,
                        onClick = onAdd,
                    )
                }
                if (runtimeBadge != null || runtime?.ingressUrl != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        runtimeBadge?.let { (rtLabel, rtTone) ->
                            HermesTonalBadge(text = rtLabel, tone = rtTone, tabular = false)
                        }
                        runtime?.ingressUrl?.let { url ->
                            Text(
                                text = url,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                runtime?.errorMessage?.let { err ->
                    HermesStateBanner(title = "运行错误：$err", tone = HermesStateTone.Error)
                }
                if (!runtimeError.isNullOrBlank()) {
                    HermesStateBanner(title = runtimeError, tone = HermesStateTone.Warn)
                }
            }
        }
        items(snapshot.routes, key = { it.name }) { route ->
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesTonalSurface(HermesSurfaceLevel.Low, RoundedCornerShape(14.dp))
                        .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(route.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                        Text(
                            text = route.inboundPath(),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Switch(
                        checked = route.enabled,
                        enabled = canMutate,
                        colors = hermesSwitchColors(LocalPalette.current),
                        onCheckedChange = { if (canMutate) onToggleRoute(route.name, it) },
                    )
                }
                val secretStatus = if (route.secretSet) "已设密钥" else "未设密钥"
                val deliverStatus = if (route.deliverOnly) "仅投递→${route.deliver}" else "投递→${route.deliver}"
                Text(
                    text = "签名: ${route.signatureScheme.label} (${route.signatureScheme.headerHint}) · $secretStatus · $deliverStatus",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (route.description.isNotBlank()) {
                    Text(
                        text = route.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = canMutate, onClick = { onEdit(route) }) { Text("重建/替换路由") }
                    TextButton(enabled = canMutate, onClick = { onRequestDelete(route.name) }) { Text("删除") }
                }
            }
        }
    }
}

@Composable
private fun VaultEditorDialogFrame(
    title: String,
    confirmLabel: String,
    confirmEnabled: Boolean,
    saving: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    body: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val stackVertically = LocalDensity.current.fontScale >= 1.5f
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        properties = DialogProperties(dismissOnBackPress = !saving, dismissOnClickOutside = !saving),
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
            )
        },
        text = body,
        confirmButton = {
            if (stackVertically) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = confirmLabel,
                        onClick = { if (!saving && confirmEnabled) onConfirm() },
                        style = HermesButtonStyle.Primary,
                        enabled = confirmEnabled && !saving,
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = Int.MAX_VALUE,
                        centerWrappedLabel = true,
                    )
                    HermesButton(
                        text = "取消",
                        onClick = { if (!saving) onDismiss() },
                        style = HermesButtonStyle.Tonal,
                        enabled = !saving,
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
                        onClick = { if (!saving) onDismiss() },
                        style = HermesButtonStyle.Tonal,
                        enabled = !saving,
                        modifier = Modifier.weight(1f),
                    )
                    HermesButton(
                        text = confirmLabel,
                        onClick = { if (!saving && confirmEnabled) onConfirm() },
                        style = HermesButtonStyle.Primary,
                        enabled = confirmEnabled && !saving,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        },
    )
}

@Composable
private fun VaultEntryEditorDialog(
    existing: VaultEntrySummary?,
    saving: Boolean,
    onSave: (VaultEntryWriteInput, (Result<Unit>) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    val dialogKey = existing?.id ?: "__new__"
    var name by rememberSaveable(dialogKey) { mutableStateOf(existing?.name.orEmpty()) }
    var username by rememberSaveable(dialogKey) { mutableStateOf(existing?.username.orEmpty()) }
    var secret by remember(dialogKey) { mutableStateOf("") }
    var url by rememberSaveable(dialogKey) { mutableStateOf(existing?.url.orEmpty()) }
    var dialogError by remember(dialogKey) { mutableStateOf<String?>(null) }
    VaultEditorDialogFrame(
        title = if (existing == null) "新增密钥条目" else "编辑密钥条目",
        confirmLabel = if (saving) "保存中…" else "保存",
        confirmEnabled = name.isNotBlank() && (existing != null || secret.isNotEmpty()),
        saving = saving,
        onDismiss = {
            secret = ""
            dialogError = null
            onDismiss()
        },
        onConfirm = {
            dialogError = null
            val payload =
                VaultEntryWriteInput(
                    id = existing?.id,
                    name = name.trim(),
                    kind = existing?.kind ?: "login",
                    username = username.trim(),
                    secret = secret,
                    url = url.trim(),
                )
            onSave(payload) { result ->
                result
                    .onSuccess {
                        secret = ""
                        dialogError = null
                        onDismiss()
                    }.onFailure { err ->
                        dialogError = err.message?.takeIf(String::isNotBlank) ?: "保存「${payload.name}」失败；原条目未变更（若网络中断请刷新核对）"
                    }
            }
        },
        body = {
            SecureDialogWindowEffect()
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!dialogError.isNullOrBlank()) {
                    HermesStateBanner(
                        title = dialogError.orEmpty(),
                        tone = HermesStateTone.Error,
                    )
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    enabled = !saving,
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    enabled = !saving,
                    label = { Text("账号 / 用户名（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    enabled = !saving,
                    label = { Text(if (existing == null) "密钥 / 密码" else "新密钥（留空保持不变）") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    singleLine = true,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .semantics { password() }
                            .blockSecretCopyCut(),
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    enabled = !saving,
                    label = { Text("关联地址（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
    )
}

@Composable
private fun EnvVarEditorDialog(
    initialKey: String,
    saving: Boolean,
    onSave: (String, String, (Result<Unit>) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    var key by rememberSaveable(initialKey) { mutableStateOf(initialKey) }
    var value by remember(initialKey) { mutableStateOf("") }
    var dialogError by remember(initialKey) { mutableStateOf<String?>(null) }
    VaultEditorDialogFrame(
        title = if (initialKey.isEmpty()) "新增环境变量" else "修改 $initialKey",
        confirmLabel = if (saving) "保存中…" else "保存",
        confirmEnabled = isValidEnvVarKey(key),
        saving = saving,
        onDismiss = {
            value = ""
            dialogError = null
            onDismiss()
        },
        onConfirm = {
            dialogError = null
            val cleanKey = key.trim()
            onSave(cleanKey, value) { result ->
                result
                    .onSuccess {
                        value = ""
                        dialogError = null
                        onDismiss()
                    }.onFailure { err ->
                        dialogError = err.message?.takeIf(String::isNotBlank) ?: "保存 $cleanKey 失败，原值未变更"
                    }
            }
        },
        body = {
            SecureDialogWindowEffect()
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!dialogError.isNullOrBlank()) {
                    HermesStateBanner(
                        title = dialogError.orEmpty(),
                        tone = HermesStateTone.Error,
                    )
                }
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it.uppercase() },
                    enabled = initialKey.isEmpty() && !saving,
                    label = { Text("变量名 (如 OPENAI_API_KEY)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    enabled = !saving,
                    label = { Text("变量值") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    singleLine = true,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .semantics { password() }
                            .blockSecretCopyCut(),
                )
            }
        },
    )
}

@Composable
private fun WebhookRouteEditorDialog(
    existing: WebhookRouteConfig?,
    existingRouteNames: Set<String> = emptySet(),
    onSave: (WebhookRouteConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    val dialogKey = existing?.name ?: "__new__"
    var name by rememberSaveable(dialogKey) { mutableStateOf(existing?.name.orEmpty()) }
    var description by rememberSaveable(dialogKey) { mutableStateOf(existing?.description.orEmpty()) }
    var eventsStr by rememberSaveable(dialogKey) { mutableStateOf(existing?.events?.joinToString(", ").orEmpty()) }
    var deliver by rememberSaveable(dialogKey) { mutableStateOf(existing?.deliver ?: "log") }
    var deliverOnly by rememberSaveable(dialogKey) { mutableStateOf(existing?.deliverOnly ?: false) }
    var deliverChatId by rememberSaveable(dialogKey) { mutableStateOf(existing?.deliverChatId.orEmpty()) }
    var promptTemplate by rememberSaveable(dialogKey) { mutableStateOf(existing?.promptTemplate.orEmpty()) }
    var script by rememberSaveable(dialogKey) { mutableStateOf(existing?.script.orEmpty()) }
    var skillsStr by rememberSaveable(dialogKey) { mutableStateOf(existing?.skills?.joinToString(", ").orEmpty()) }
    var signature by rememberSaveable(dialogKey) { mutableStateOf(existing?.signatureScheme ?: WebhookSignatureScheme.GENERIC) }
    var newSecret by remember(dialogKey) { mutableStateOf("") }

    val candidate =
        WebhookRouteConfig(
            name = name.trim(),
            enabled = existing?.enabled ?: true,
            description = description.trim(),
            events = eventsStr.split(',').map(String::trim).filter(String::isNotEmpty),
            promptTemplate = promptTemplate,
            script = script,
            skills = skillsStr.split(',').map(String::trim).filter(String::isNotEmpty),
            deliver = deliver.trim().ifEmpty { "log" },
            deliverOnly = deliverOnly,
            deliverChatId = deliverChatId.trim().takeIf(String::isNotEmpty),
            signatureScheme = signature,
            secret = newSecret.trim().takeIf(String::isNotEmpty),
        )
    val errors =
        validateWebhookRouteConfig(
            route = candidate,
            existingNames = existingRouteNames,
            allowOverwrite = existing != null,
        )
    val semantic = LocalHermesSemanticColors.current

    SettingsConfirmDialog(
        title = if (existing == null) "新建入站 Webhook" else "重建/替换路由 · ${existing.name}",
        confirmLabel = if (existing == null) "创建" else "确认替换",
        destructive = existing != null,
        confirmEnabled = errors.isEmpty(),
        onDismiss = onDismiss,
        onConfirm = {
            if (existing == null && errors.isNotEmpty()) return@SettingsConfirmDialog
            newSecret = ""
            onSave(candidate)
        },
        body = {
            SecureDialogWindowEffect()
            Column(
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (existing != null) {
                    Text(
                        text =
                            "上游 v1.1.2 仅支持整条重建（无局部修改接口）。保存会覆盖原路由：" +
                                "若留空新密钥将自动轮换 HMAC 密钥；服务端未回传的字段" +
                                "（deliver_chat_id、cron_job、batch、coalesce、mirror_to_session、profile、toolsets）将被重置。" +
                                "仅需启停路由请直接使用列表开关。",
                        style = MaterialTheme.typography.bodySmall,
                        color = semantic.warning,
                    )
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.lowercase() },
                    enabled = existing == null,
                    label = { Text("路由名（如 github-pr）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("说明（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = eventsStr,
                    onValueChange = { eventsStr = it },
                    label = { Text("事件过滤（逗号分隔，可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = promptTemplate,
                    onValueChange = { promptTemplate = it },
                    label = { Text("触发提示词模板") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = script,
                    onValueChange = { script = it },
                    label = { Text("预处理脚本（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = skillsStr,
                    onValueChange = { skillsStr = it },
                    label = { Text("关联技能（逗号分隔，可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = deliver,
                    onValueChange = { deliver = it },
                    label = { Text("结果投递目标（如 log / telegram）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text("仅投递结果（不调用 Agent）", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Switch(
                        checked = deliverOnly,
                        onCheckedChange = { deliverOnly = it },
                        colors = hermesSwitchColors(LocalPalette.current),
                    )
                }
                OutlinedTextField(
                    value = deliverChatId,
                    onValueChange = { deliverChatId = it },
                    label = { Text("投递会话 ID（deliver_chat_id，可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    WebhookSignatureScheme.entries.forEach { option ->
                        HermesFilterChip(
                            label = option.label,
                            selected = signature == option,
                            onClick = { signature = option },
                        )
                    }
                }
                OutlinedTextField(
                    value = newSecret,
                    onValueChange = { newSecret = it },
                    label = { Text(if (existing == null) "HMAC 密钥（留空自动生成）" else "新密钥（留空将自动轮换）") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    singleLine = true,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .semantics { password() }
                            .blockSecretCopyCut(),
                )
                if (errors.isNotEmpty()) {
                    Text(
                        text = errors.first(),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
    )
}
