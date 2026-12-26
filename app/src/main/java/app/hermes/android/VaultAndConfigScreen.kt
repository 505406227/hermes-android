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
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.HermesStateBanner
import app.hermes.android.designsystem.HermesStateTone
import app.hermes.android.designsystem.LocalHermesSemanticColors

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
    val activeTab: VaultConfigTab = VaultConfigTab.VAULT,
    val vault: VaultListResult = VaultListResult(locked = true),
    val envVars: List<EnvVarEntry> = emptyList(),
    val revealedEnvValues: Map<String, String> = emptyMap(),
    val rawYaml: RawYamlConfigDocument = RawYamlConfigDocument(yaml = ""),
    val checkpoints: List<RollbackCheckpoint> = emptyList(),
    val opsCheckpointsTotalBytes: Long = 0L,
    val activeDiff: RollbackDiffResult? = null,
    val webhooks: WebhooksSnapshot = WebhooksSnapshot(),
    val loading: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun VaultAndConfigScreen(
    state: VaultAndConfigUiState,
    onSelectTab: (VaultConfigTab) -> Unit = {},
    onRefresh: () -> Unit = {},
    onUnlockVault: (passphrase: String) -> Unit = {},
    onLockVault: () -> Unit = {},
    onSelectVaultSource: (sourceId: String) -> Unit = {},
    onAddVaultEntry: (VaultEntryWriteInput) -> Unit = {},
    onUpdateVaultEntry: (VaultEntryWriteInput) -> Unit = {},
    onRemoveVaultEntry: (id: String) -> Unit = {},
    onRevealEnvVarConfirmed: (key: String) -> Unit = {},
    onHideEnvVar: (key: String) -> Unit = {},
    onSaveEnvVar: (key: String, value: String) -> Unit = { _, _ -> },
    onDeleteEnvVar: (key: String) -> Unit = {},
    onSaveRawYaml: (yaml: String, expectedHash: String?) -> Unit = { _, _ -> },
    onInspectCheckpointDiff: (checkpointId: String) -> Unit = {},
    onCloseCheckpointDiff: () -> Unit = {},
    onRestoreCheckpointConfirmed: (checkpointId: String) -> Unit = {},
    onPruneCheckpoints: (keepCount: Int) -> Unit = {},
    onToggleWebhooksGlobal: (Boolean) -> Unit = {},
    onUpsertWebhookRoute: (WebhookRouteConfig) -> Unit = {},
    onToggleWebhookRoute: (name: String, enabled: Boolean) -> Unit = { _, _ -> },
    onDeleteWebhookRoute: (name: String) -> Unit = {},
    onBack: () -> Unit = {},
) {
    SelfAppControlGuard.ProtectScreen()
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current

    var showUnlockDialog by rememberSaveable { mutableStateOf(false) }
    var editingVaultEntry by remember { mutableStateOf<VaultEntrySummary?>(null) }
    var showAddVaultDialog by rememberSaveable { mutableStateOf(false) }
    var deleteVaultConfirm by remember { mutableStateOf<VaultEntrySummary?>(null) }

    var revealEnvConfirmKey by rememberSaveable { mutableStateOf<String?>(null) }
    var showEditEnvDialog by rememberSaveable { mutableStateOf(false) }
    var editingEnvKey by rememberSaveable { mutableStateOf("") }
    var deleteEnvConfirmKey by rememberSaveable { mutableStateOf<String?>(null) }

    var yamlDraft by remember(state.rawYaml.yaml, state.rawYaml.hash) { mutableStateOf(state.rawYaml.yaml) }
    var showYamlSaveConfirm by rememberSaveable { mutableStateOf(false) }

    var restoreCheckpointConfirm by remember { mutableStateOf<RollbackCheckpoint?>(null) }

    var editingWebhook by remember { mutableStateOf<WebhookRouteConfig?>(null) }
    var showAddWebhookDialog by rememberSaveable { mutableStateOf(false) }
    var deleteWebhookConfirm by rememberSaveable { mutableStateOf<String?>(null) }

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
                    enabled = !state.loading,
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
                    onClick = { onSelectTab(tab) },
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
                if (state.loading && state.vault.items.isEmpty() && state.vault.sources.isEmpty()) {
                    HermesShimmerList(
                        count = 4,
                        lines = 2,
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                } else {
                    VaultTabContent(
                        vault = state.vault,
                        onOpenUnlock = { showUnlockDialog = true },
                        onLock = onLockVault,
                        onSelectSource = onSelectVaultSource,
                        onOpenAdd = { showAddVaultDialog = true },
                        onEdit = { editingVaultEntry = it },
                        onDelete = { deleteVaultConfirm = it },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
            }
            VaultConfigTab.ENV -> {
                if (state.loading && state.envVars.isEmpty()) {
                    HermesShimmerList(
                        count = 4,
                        lines = 2,
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                } else {
                    EnvTabContent(
                        envVars = state.envVars,
                        revealed = state.revealedEnvValues,
                        onAdd = {
                            editingEnvKey = ""
                            showEditEnvDialog = true
                        },
                        onEdit = { key ->
                            editingEnvKey = key
                            showEditEnvDialog = true
                        },
                        onRequestReveal = { key -> revealEnvConfirmKey = key },
                        onHide = onHideEnvVar,
                        onRequestDelete = { key -> deleteEnvConfirmKey = key },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
            }
            VaultConfigTab.YAML -> {
                if (state.loading && state.rawYaml.yaml.isEmpty()) {
                    HermesShimmerList(
                        count = 5,
                        lines = 2,
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                } else {
                    val yamlCheck = remember(yamlDraft) { validateYamlBasicSyntax(yamlDraft) }
                    Column(
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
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
                                enabled = yamlDraft != state.rawYaml.yaml && !state.saving,
                                onClick = { yamlDraft = state.rawYaml.yaml },
                            )
                            HermesButton(
                                text = if (state.saving) "保存中…" else "保存 YAML",
                                enabled = !state.rawYaml.readOnly && yamlCheck.valid && yamlDraft != state.rawYaml.yaml && !state.saving,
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
                            onValueChange = { if (!state.rawYaml.readOnly) yamlDraft = it },
                            readOnly = state.rawYaml.readOnly,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        )
                    }
                }
            }
            VaultConfigTab.CHECKPOINTS -> {
                if (state.loading && state.checkpoints.isEmpty()) {
                    HermesShimmerList(
                        count = 3,
                        lines = 2,
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                } else {
                    CheckpointsTabContent(
                        checkpoints = state.checkpoints,
                        totalBytes = state.opsCheckpointsTotalBytes,
                        onInspectDiff = onInspectCheckpointDiff,
                        onRequestRestore = { restoreCheckpointConfirm = it },
                        onPruneKeep5 = { onPruneCheckpoints(5) },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
            }
            VaultConfigTab.WEBHOOKS -> {
                if (state.loading && state.webhooks.routes.isEmpty()) {
                    HermesShimmerList(
                        count = 3,
                        lines = 2,
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                } else {
                    WebhooksTabContent(
                        snapshot = state.webhooks,
                        onToggleGlobal = onToggleWebhooksGlobal,
                        onAdd = { showAddWebhookDialog = true },
                        onEdit = { editingWebhook = it },
                        onToggleRoute = onToggleWebhookRoute,
                        onRequestDelete = { deleteWebhookConfirm = it },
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
                SecureDialogWindowEffect()
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = { Text("主口令") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
        )
    }

    if (showAddVaultDialog || editingVaultEntry != null) {
        VaultEntryEditorDialog(
            existing = editingVaultEntry,
            onSave = { input ->
                val isUpdate = editingVaultEntry != null
                showAddVaultDialog = false
                editingVaultEntry = null
                if (isUpdate) onUpdateVaultEntry(input) else onAddVaultEntry(input)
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
            onSave = { key, value ->
                showEditEnvDialog = false
                onSaveEnvVar(key, value)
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
                onSaveRawYaml(yamlDraft, state.rawYaml.hash)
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

    restoreCheckpointConfirm?.let { cp ->
        SettingsConfirmDialog(
            title = "确认回滚到检查点",
            impact = "即将把工作区恢复到检查点「${cp.label}」(${cp.id})，未保存的较新改动将被覆盖。确定继续吗？",
            confirmLabel = "确认回滚",
            destructive = true,
            onDismiss = { restoreCheckpointConfirm = null },
            onConfirm = {
                restoreCheckpointConfirm = null
                onRestoreCheckpointConfirmed(cp.id)
            },
        )
    }

    if (showAddWebhookDialog || editingWebhook != null) {
        WebhookRouteEditorDialog(
            existing = editingWebhook,
            defaultProfile = state.profile,
            onSave = { route ->
                showAddWebhookDialog = false
                editingWebhook = null
                onUpsertWebhookRoute(route)
            },
            onDismiss = {
                showAddWebhookDialog = false
                editingWebhook = null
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
                deleteWebhookConfirm = null
                onDeleteWebhookRoute(name)
            },
        )
    }
}

@Composable
private fun VaultTabContent(
    vault: VaultListResult,
    onOpenUnlock: () -> Unit,
    onLock: () -> Unit,
    onSelectSource: (String) -> Unit,
    onOpenAdd: () -> Unit,
    onEdit: (VaultEntrySummary) -> Unit,
    onDelete: (VaultEntrySummary) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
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
                    HermesButton(text = "解锁", onClick = onOpenUnlock)
                } else {
                    HermesButton(text = "新增", style = HermesButtonStyle.Tonal, onClick = onOpenAdd)
                    HermesButton(text = "锁定", style = HermesButtonStyle.Text, onClick = onLock)
                }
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
                            enabled = src.available,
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
                    TextButton(onClick = { onEdit(entry) }) { Text("编辑") }
                    TextButton(onClick = { onDelete(entry) }) { Text("删除") }
                }
            }
        }
    }
}

@Composable
private fun EnvTabContent(
    envVars: List<EnvVarEntry>,
    revealed: Map<String, String>,
    onAdd: () -> Unit,
    onEdit: (String) -> Unit,
    onRequestReveal: (String) -> Unit,
    onHide: (String) -> Unit,
    onRequestDelete: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var filter by rememberSaveable { mutableStateOf("") }
    val filtered =
        remember(envVars, filter) {
            val q = filter.trim().lowercase()
            envVars.filter { q.isEmpty() || it.key.lowercase().contains(q) || it.category.lowercase().contains(q) }
        }
    Column(modifier = modifier) {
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
            HermesButton(text = "新增", style = HermesButtonStyle.Tonal, onClick = onAdd)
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
                            TextButton(onClick = { onRequestReveal(item.key) }) {
                                HermesIconGlyph(
                                    HermesIcon.Eye,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(end = 6.dp),
                                )
                                Text("查看明文")
                            }
                        } else {
                            TextButton(onClick = { onHide(item.key) }) { Text("隐藏") }
                        }
                        TextButton(onClick = { onEdit(item.key) }) { Text("修改") }
                        TextButton(onClick = { onRequestDelete(item.key) }) { Text("删除") }
                    }
                }
            }
        }
    }
}

@Composable
private fun CheckpointsTabContent(
    checkpoints: List<RollbackCheckpoint>,
    totalBytes: Long,
    onInspectDiff: (String) -> Unit,
    onRequestRestore: (RollbackCheckpoint) -> Unit,
    onPruneKeep5: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "cp_header") {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesTonalSurface(HermesSurfaceLevel.Standard, RoundedCornerShape(14.dp))
                        .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("可用检查点 (${checkpoints.size})", style = MaterialTheme.typography.titleSmall)
                    if (totalBytes > 0L) {
                        Text(
                            text = "占用空间: ${formatArtifactSize(totalBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (checkpoints.size > 5) {
                    HermesButton(text = "清理旧快照", style = HermesButtonStyle.Tonal, onClick = onPruneKeep5)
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
                Text(
                    text = "${cp.id} · ${cp.filesCount} 个文件${if (cp.summary.isNotBlank()) " · ${cp.summary}" else ""}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { onInspectDiff(cp.id) }) { Text("查看差异") }
                    TextButton(onClick = { onRequestRestore(cp) }) { Text("回滚到此状态") }
                }
            }
        }
    }
}

@Composable
private fun WebhooksTabContent(
    snapshot: WebhooksSnapshot,
    onToggleGlobal: (Boolean) -> Unit,
    onAdd: () -> Unit,
    onEdit: (WebhookRouteConfig) -> Unit,
    onToggleRoute: (String, Boolean) -> Unit,
    onRequestDelete: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "wh_global") {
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
                    Text("入站 Webhook 服务", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = if (snapshot.enabled) "已启用 · ${snapshot.routes.size} 条路由" else "已关闭",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = snapshot.enabled,
                    onCheckedChange = onToggleGlobal,
                    colors = hermesSwitchColors(LocalPalette.current),
                )
                HermesButton(text = "新建路由", style = HermesButtonStyle.Tonal, onClick = onAdd)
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
                            text = route.inboundPath(profilePrefix = !route.profile.isNullOrBlank()),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Switch(
                        checked = route.enabled,
                        colors = hermesSwitchColors(LocalPalette.current),
                        onCheckedChange = { onToggleRoute(route.name, it) },
                    )
                }
                val coalesceText =
                    if (route.coalesce.enabled) {
                        "聚合 ${route.coalesce.windowSeconds}s / 最长 ${route.coalesce.maxWaitSeconds}s"
                    } else {
                        "实时触发"
                    }
                Text(
                    text = "签名: ${route.signatureAlgorithm.label} (${route.signatureHeader}) · $coalesceText",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { onEdit(route) }) { Text("配置") }
                    TextButton(onClick = { onRequestDelete(route.name) }) { Text("删除") }
                }
            }
        }
    }
}

@Composable
private fun VaultEntryEditorDialog(
    existing: VaultEntrySummary?,
    onSave: (VaultEntryWriteInput) -> Unit,
    onDismiss: () -> Unit,
) {
    val dialogKey = existing?.id ?: "__new__"
    var name by rememberSaveable(dialogKey) { mutableStateOf(existing?.name.orEmpty()) }
    var username by rememberSaveable(dialogKey) { mutableStateOf(existing?.username.orEmpty()) }
    var secret by remember(dialogKey) { mutableStateOf("") }
    var url by rememberSaveable(dialogKey) { mutableStateOf(existing?.url.orEmpty()) }
    SettingsConfirmDialog(
        title = if (existing == null) "新增密钥条目" else "编辑密钥条目",
        confirmLabel = "保存",
        confirmEnabled = name.isNotBlank() && (existing != null || secret.isNotEmpty()),
        onDismiss = onDismiss,
        onConfirm = {
            val payload =
                VaultEntryWriteInput(
                    id = existing?.id,
                    name = name.trim(),
                    kind = existing?.kind ?: "login",
                    username = username.trim(),
                    secret = secret,
                    url = url.trim(),
                )
            secret = ""
            onSave(payload)
        },
        body = {
            SecureDialogWindowEffect()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("账号 / 用户名（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    label = { Text(if (existing == null) "密钥 / 密码" else "新密钥（留空保持不变）") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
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
    onSave: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var key by rememberSaveable(initialKey) { mutableStateOf(initialKey) }
    var value by remember(initialKey) { mutableStateOf("") }
    SettingsConfirmDialog(
        title = if (initialKey.isEmpty()) "新增环境变量" else "修改 $initialKey",
        confirmLabel = "保存",
        confirmEnabled = isValidEnvVarKey(key),
        onDismiss = onDismiss,
        onConfirm = {
            val v = value
            value = ""
            onSave(key.trim(), v)
        },
        body = {
            SecureDialogWindowEffect()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it.uppercase() },
                    enabled = initialKey.isEmpty(),
                    label = { Text("变量名 (如 OPENAI_API_KEY)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text("变量值") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
    )
}

@Composable
private fun WebhookRouteEditorDialog(
    existing: WebhookRouteConfig?,
    defaultProfile: String,
    onSave: (WebhookRouteConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    val dialogKey = existing?.name ?: "__new__"
    var name by rememberSaveable(dialogKey) { mutableStateOf(existing?.name.orEmpty()) }
    var deliver by rememberSaveable(dialogKey) { mutableStateOf(existing?.deliver ?: "inbox") }
    var promptTemplate by rememberSaveable(dialogKey) { mutableStateOf(existing?.promptTemplate.orEmpty()) }
    var algo by rememberSaveable(dialogKey) { mutableStateOf(existing?.signatureAlgorithm ?: WebhookSignatureAlgorithm.HMAC_SHA256) }
    var sigHeader by rememberSaveable(dialogKey) { mutableStateOf(existing?.signatureHeader ?: "X-Hermes-Signature-256") }
    var secretEnv by rememberSaveable(dialogKey) { mutableStateOf(existing?.secretEnv.orEmpty()) }
    var coalesceEnabled by rememberSaveable(dialogKey) { mutableStateOf(existing?.coalesce?.enabled ?: false) }
    var coalesceKey by rememberSaveable(dialogKey) { mutableStateOf(existing?.coalesce?.key.orEmpty()) }
    var windowStr by rememberSaveable(dialogKey) {
        mutableStateOf((existing?.coalesce?.windowSeconds ?: DEFAULT_WEBHOOK_COALESCE_WINDOW_SECONDS).toString())
    }
    var maxWaitStr by rememberSaveable(dialogKey) {
        mutableStateOf((existing?.coalesce?.maxWaitSeconds ?: DEFAULT_WEBHOOK_COALESCE_MAX_WAIT_SECONDS).toString())
    }

    val candidate =
        WebhookRouteConfig(
            name = name.trim(),
            enabled = existing?.enabled ?: true,
            profile = existing?.profile ?: defaultProfile,
            promptTemplate = promptTemplate,
            deliver = deliver.trim(),
            signatureAlgorithm = algo,
            signatureHeader = sigHeader.trim(),
            secretEnv = secretEnv.trim(),
            coalesce =
                WebhookCoalesceConfig(
                    enabled = coalesceEnabled,
                    key = coalesceKey.trim(),
                    windowSeconds = windowStr.toIntOrNull() ?: 0,
                    maxWaitSeconds = maxWaitStr.toIntOrNull() ?: 0,
                ),
        )
    val errors = validateWebhookRouteConfig(candidate)

    SettingsConfirmDialog(
        title = if (existing == null) "新建入站 Webhook" else "配置 Webhook · ${existing.name}",
        confirmLabel = "保存",
        confirmEnabled = errors.isEmpty(),
        onDismiss = onDismiss,
        onConfirm = { onSave(candidate) },
        body = {
            Column(
                modifier = Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.lowercase() },
                    enabled = existing == null,
                    label = { Text("路由名（如 github-pr）") },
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
                    value = deliver,
                    onValueChange = { deliver = it },
                    label = { Text("结果投递目标（如 inbox）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    WebhookSignatureAlgorithm.entries.forEach { option ->
                        HermesFilterChip(
                            label = option.label,
                            selected = algo == option,
                            onClick = { algo = option },
                        )
                    }
                }
                if (algo != WebhookSignatureAlgorithm.NONE) {
                    OutlinedTextField(
                        value = sigHeader,
                        onValueChange = { sigHeader = it },
                        label = { Text("签名请求头") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = secretEnv,
                        onValueChange = { secretEnv = it.uppercase() },
                        label = { Text("密钥环境变量名（可选）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text("开启事件聚合窗口", modifier = Modifier.weight(1f))
                    Switch(
                        checked = coalesceEnabled,
                        onCheckedChange = { coalesceEnabled = it },
                        colors = hermesSwitchColors(LocalPalette.current),
                    )
                }
                if (coalesceEnabled) {
                    OutlinedTextField(
                        value = coalesceKey,
                        onValueChange = { coalesceKey = it },
                        label = { Text("聚合键路径（如 repo.full_name）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = windowStr,
                            onValueChange = { windowStr = it.filter(Char::isDigit) },
                            label = { Text("窗口(秒)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = maxWaitStr,
                            onValueChange = { maxWaitStr = it.filter(Char::isDigit) },
                            label = { Text("最大等待(秒)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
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
