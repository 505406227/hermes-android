package app.hermes.android

import android.net.Uri
import android.view.WindowManager
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import app.hermes.android.designsystem.HermesSegmentedControl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Unified Section M center for **Toolsets**, **Plugins**, and **Connectors**.
 * Strictly preserves each mechanism's real discovery, auth, and execution boundary:
 * - Toolsets: per-platform `config.yaml` + `.env` tool groupings (`/api/tools/toolsets`)
 * - Plugins: host-installed Python/Dashboard packages with hub/catalog/consent/auto-update (`/api/dashboard/plugins`, `/api/dashboard/agent-plugins`)
 * - Connectors: managed OAuth account connectors via Gateway `connectors.*` RPCs
 */
@Composable
internal fun PluginCenterScreen(
    profile: String,
    client: CapabilityManagementClient,
    embedded: Boolean = false,
    focus: RouteFocus? = null,
    onBack: (() -> Unit)? = null,
) {
    var subTab by remember(profile, focus) {
        mutableStateOf(if (focus is RouteFocus.Plugin || focus is RouteFocus.InstallPlugin || focus == RouteFocus.Plugins) 1 else 0)
    }
    var install by remember(profile, focus) { mutableStateOf((focus as? RouteFocus.InstallPlugin)?.value) }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!embedded && onBack != null) {
            HermesPageTopBar("工具与插件", onBack)
        }
        HermesSegmentedControl(
            options = listOf("工具集", "插件中心", "连接器"),
            selectedIndex = subTab,
            onSelect = { subTab = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = if (embedded) 0.dp else 16.dp),
        )
        val bodyModifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = if (embedded) 0.dp else 16.dp)
        Column(modifier = bodyModifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when (subTab) {
                0 -> ToolsetsPane(profile, client, focus as? RouteFocus.Tool)
                1 -> PluginsHubPane(profile, client, (focus as? RouteFocus.Plugin)?.id, install) { install = null }
                else -> ConnectorsPane(profile = profile, client = client)
            }
        }
    }
}

@Composable
private fun ToolsetsPane(
    profile: String,
    client: CapabilityManagementClient,
    initial: RouteFocus.Tool?,
) {
    val scope = rememberCoroutineScope()
    var toolsets by remember(profile) { mutableStateOf<List<ToolsetItem>>(emptyList()) }
    var terminalBackends by remember(profile) { mutableStateOf<TerminalBackendsSnapshot?>(null) }
    var loading by remember(profile) { mutableStateOf(true) }
    var busyName by remember(profile) { mutableStateOf<String?>(null) }
    var error by remember(profile) { mutableStateOf<String?>(null) }
    var notice by remember(profile) { mutableStateOf<String?>(null) }
    var inspecting by remember(profile) { mutableStateOf<ToolsetItem?>(null) }
    var filter by remember(profile, initial) { mutableStateOf(initial) }
    val shown =
        toolsets.filter { row ->
            filter?.let { row.name == it.name && row.platformLabel.ifBlank { row.platform } == it.server } != false
        }

    fun load() {
        scope.launch {
            loading = true
            error = null
            try {
                toolsets = client.listToolsets(profile)
                terminalBackends =
                    try {
                        client.getTerminalBackends(profile)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                error = err.message ?: "无法读取工具集列表"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(profile, client) { load() }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
    ) {
        item {
            SettingsNoticeCard(
                text = "工具集直接写入当前 Bot 的 config.yaml 与 .env，按平台启停内置与插件注册的工具能力。",
                tone = HermesBadgeTone.Neutral,
            )
        }
        notice?.let { msg -> item { SettingsNoticeCard(msg, tone = HermesBadgeTone.Success) } }
        error?.let { msg ->
            item {
                SettingsNoticeCard(msg, tone = HermesBadgeTone.Danger)
                HermesButton("重试", style = HermesButtonStyle.Text, onClick = ::load)
            }
        }
        filter?.let { target ->
            item {
                TextButton(onClick = { filter = null }) { Text("${target.name} · 查看全部工具集") }
                shown
                    .singleOrNull()
                    ?.tools
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { Text(it.joinToString(" · ")) }
            }
        }
        if (loading && toolsets.isEmpty()) {
            item { SettingsProgress() }
        } else if (shown.isEmpty()) {
            item { SettingsNoticeCard(if (filter == null) "暂无可配置的工具集" else "未找到这个工具集。请刷新。") }
        } else {
            itemsIndexed(shown, key = { _, item -> taskKey(item.platform, item.name) }) { index, item ->
                HermesListRow(
                    title = item.label,
                    subtitle = "${item.description.ifBlank { item.name }} · ${item.tools.size} 个工具 · ${item.platformLabel}",
                    modifier = Modifier.hermesSegmentedCard(index, shown.size),
                    icon = AppIconName.Tool,
                    onClick = { inspecting = item },
                    trailingContent = {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            HermesTonalBadge(
                                text = if (item.configured) "已就绪" else "待配置",
                                tone = if (item.configured) HermesBadgeTone.Success else HermesBadgeTone.Warning,
                                tabular = false,
                            )
                            Switch(
                                checked = item.enabled,
                                enabled = busyName == null,
                                onCheckedChange = { enabled ->
                                    scope.launch {
                                        busyName = item.name
                                        error = null
                                        notice = null
                                        try {
                                            val result = client.toggleToolset(profile, item.name, enabled)
                                            toolsets = toolsets.map { if (it.name == item.name) it.copy(enabled = result.enabled) else it }
                                            if (!result.postSetupStarted.isNullOrBlank()) {
                                                notice = "已启用 ${item.label}，并自动开始安装依赖：${result.postSetupStarted}"
                                            }
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (err: Exception) {
                                            error = err.message ?: "切换工具集状态失败"
                                        } finally {
                                            busyName = null
                                        }
                                    }
                                },
                                colors = hermesSwitchColors(LocalPalette.current),
                            )
                        }
                    },
                )
            }
        }

        terminalBackends?.let { tb ->
            if (tb.backends.isNotEmpty()) {
                item { SettingsSectionHeader("终端执行后端") }
                itemsIndexed(tb.backends, key = { _, b -> "term:${b.name}" }) { index, backend ->
                    HermesListRow(
                        title = backend.label,
                        subtitle = backend.detail.ifBlank { backend.description },
                        modifier = Modifier.hermesSegmentedCard(index, tb.backends.size),
                        icon = AppIconName.Terminal,
                        selected = backend.active,
                        onClick = {
                            if (backend.active || busyName != null) return@HermesListRow
                            scope.launch {
                                busyName = "term:${backend.name}"
                                error = null
                                try {
                                    val chosen = client.selectTerminalBackend(profile, backend.name)
                                    terminalBackends =
                                        tb.copy(
                                            active = chosen,
                                            backends = tb.backends.map { it.copy(active = it.name == chosen) },
                                        )
                                    notice = "已切换终端后端为 ${backend.label}"
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (err: Exception) {
                                    error = err.message ?: "切换终端后端失败"
                                } finally {
                                    busyName = null
                                }
                            }
                        },
                        trailingContent = {
                            HermesTonalBadge(
                                text =
                                    when (backend.status) {
                                        "ready" -> "就绪"
                                        "needs_setup" -> "需配置"
                                        else -> "不可用"
                                    },
                                tone =
                                    when (backend.status) {
                                        "ready" -> HermesBadgeTone.Success
                                        "needs_setup" -> HermesBadgeTone.Warning
                                        else -> HermesBadgeTone.Neutral
                                    },
                                tabular = false,
                            )
                        },
                    )
                }
            }
        }
    }

    inspecting?.let { current ->
        ToolsetConfigSheet(
            profile = profile,
            toolset = current,
            client = client,
            onUpdated = ::load,
            onDismiss = { inspecting = null },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolsetConfigSheet(
    profile: String,
    toolset: ToolsetItem,
    client: CapabilityManagementClient,
    onUpdated: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var config by remember(toolset.name) { mutableStateOf<ToolsetConfigSnapshot?>(null) }
    var models by remember(toolset.name) { mutableStateOf<ToolsetModelsSnapshot?>(null) }
    var loading by remember(toolset.name) { mutableStateOf(true) }
    var busy by remember(toolset.name) { mutableStateOf(false) }
    var error by remember(toolset.name) { mutableStateOf<String?>(null) }
    var notice by remember(toolset.name) { mutableStateOf<String?>(null) }
    val envDrafts = remember(toolset.name) { mutableStateMapOf<String, String>() }

    fun loadDetail() {
        scope.launch {
            loading = true
            error = null
            try {
                config = client.getToolsetConfig(profile, toolset.name)
                models =
                    try {
                        client.getToolsetModels(profile, toolset.name)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                error = err.message ?: "无法读取工具集配置"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(profile, toolset.name) { loadDetail() }

    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        sheetState = sheetState,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        SecureDialogWindowEffect()
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = toolset.label,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            if (toolset.tools.isNotEmpty()) {
                Text(
                    text = "包含工具：${toolset.tools.joinToString("、")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            notice?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) }
            error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }

            if (loading) {
                SettingsProgress()
            } else {
                val cfg = config
                if (cfg != null && cfg.providers.isNotEmpty()) {
                    SettingsSectionHeader("提供方与凭证")
                    cfg.providers.forEachIndexed { idx, prov ->
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .hermesSegmentedCard(idx, cfg.providers.size)
                                    .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = prov.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                if (prov.badge.isNotBlank()) {
                                    HermesTonalBadge(prov.badge, tone = HermesBadgeTone.Tertiary, tabular = false)
                                }
                                HermesTonalBadge(
                                    text = if (prov.isActive) "当前使用" else prov.status.ifBlank { "可选" },
                                    tone = if (prov.isActive) HermesBadgeTone.Success else HermesBadgeTone.Neutral,
                                    tabular = false,
                                )
                            }

                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (toolset.name == "web" && prov.capabilities.isNotEmpty()) {
                                    prov.capabilities.forEach { cap ->
                                        HermesButton(
                                            text = if (cap == "search") "用于搜索" else "用于抓取",
                                            style = HermesButtonStyle.Tonal,
                                            enabled = !busy,
                                            onClick = {
                                                scope.launch {
                                                    busy = true
                                                    error = null
                                                    try {
                                                        val res =
                                                            client.selectToolsetProvider(
                                                                profile,
                                                                toolset.name,
                                                                prov.name,
                                                                capability = cap,
                                                            )
                                                        notice =
                                                            if (res.needsNousAuth) {
                                                                "已选择 ${prov.name}（$cap），但当前账号需要 Nous 订阅权限"
                                                            } else {
                                                                "已将 web.$cap 切换为 ${prov.name}"
                                                            }
                                                        loadDetail()
                                                        onUpdated()
                                                    } catch (cancelled: CancellationException) {
                                                        throw cancelled
                                                    } catch (err: Exception) {
                                                        error = err.message ?: "切换失败"
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                        )
                                    }
                                } else {
                                    HermesButton(
                                        text = if (prov.isActive) "已选中" else "设为提供方",
                                        style = if (prov.isActive) HermesButtonStyle.Tonal else HermesButtonStyle.Primary,
                                        enabled = !busy && !prov.isActive,
                                        onClick = {
                                            scope.launch {
                                                busy = true
                                                error = null
                                                try {
                                                    val res = client.selectToolsetProvider(profile, toolset.name, prov.name)
                                                    notice =
                                                        if (res.needsNousAuth) {
                                                            "已写入 ${prov.name}，但需要完成 Nous 授权后才会生效"
                                                        } else {
                                                            "已切换提供方为 ${prov.name}"
                                                        }
                                                    loadDetail()
                                                    onUpdated()
                                                } catch (cancelled: CancellationException) {
                                                    throw cancelled
                                                } catch (err: Exception) {
                                                    error = err.message ?: "切换提供方失败"
                                                } finally {
                                                    busy = false
                                                }
                                            }
                                        },
                                    )
                                }
                                if (!prov.postSetup.isNullOrBlank()) {
                                    HermesButton(
                                        text = "运行安装后配置",
                                        style = HermesButtonStyle.Text,
                                        enabled = !busy,
                                        onClick = {
                                            scope.launch {
                                                busy = true
                                                error = null
                                                try {
                                                    val receipt = client.runToolsetPostSetup(profile, toolset.name, prov.postSetup)
                                                    notice = "已触发 post-setup：${receipt.key ?: prov.postSetup}"
                                                } catch (cancelled: CancellationException) {
                                                    throw cancelled
                                                } catch (err: Exception) {
                                                    error = err.message ?: "post-setup 执行失败"
                                                } finally {
                                                    busy = false
                                                }
                                            }
                                        },
                                    )
                                }
                            }

                            if (prov.envVars.isNotEmpty()) {
                                prov.envVars.forEach { envVar ->
                                    OutlinedTextField(
                                        value = envDrafts[envVar.key].orEmpty(),
                                        onValueChange = { envDrafts[envVar.key] = it },
                                        label = {
                                            Text("${envVar.key}${if (envVar.isSet) "（已配置，留空保持不变）" else ""}")
                                        },
                                        placeholder = { Text(envVar.prompt) },
                                        visualTransformation = PasswordVisualTransformation(),
                                        singleLine = true,
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                    }

                    val allEnvKeys =
                        cfg.providers
                            .flatMap { it.envVars }
                            .map { it.key }
                            .distinct()
                    if (allEnvKeys.isNotEmpty()) {
                        HermesButton(
                            text = if (busy) "保存中…" else "保存密钥到 .env",
                            enabled = !busy && envDrafts.values.any { it.isNotBlank() },
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                scope.launch {
                                    busy = true
                                    error = null
                                    try {
                                        val payload =
                                            allEnvKeys
                                                .mapNotNull { key -> envDrafts[key]?.takeIf { it.isNotBlank() }?.let { key to it } }
                                                .toMap()
                                        val saved = client.saveToolsetEnv(profile, toolset.name, payload)
                                        envDrafts.clear()
                                        notice = "已保存 ${saved.saved.size} 项环境变量"
                                        loadDetail()
                                        onUpdated()
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (err: Exception) {
                                        error = err.message ?: "保存环境变量失败"
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        )
                    }
                }

                val modelSnapshot = models
                if (modelSnapshot != null && modelSnapshot.hasModels && modelSnapshot.models.isNotEmpty()) {
                    SettingsSectionHeader("后端模型选择")
                    modelSnapshot.models.forEachIndexed { idx, opt ->
                        HermesListRow(
                            title = opt.display,
                            subtitle = listOf(opt.speed, opt.price, opt.strengths).filter { it.isNotBlank() }.joinToString(" · "),
                            selected = opt.id == modelSnapshot.current,
                            modifier = Modifier.hermesSegmentedCard(idx, modelSnapshot.models.size),
                            onClick = {
                                if (busy || opt.id == modelSnapshot.current) return@HermesListRow
                                scope.launch {
                                    busy = true
                                    error = null
                                    try {
                                        client.selectToolsetModel(profile, toolset.name, opt.id, modelSnapshot.provider)
                                        notice = "已选择模型：${opt.display}"
                                        loadDetail()
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (err: Exception) {
                                        error = err.message ?: "切换模型失败"
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

private sealed interface PendingPluginConsent {
    val displayName: String
    val outcome: PluginMutationOutcome

    data class Install(
        override val displayName: String,
        val identifier: String,
        val catalogName: String?,
        val ref: String?,
        override val outcome: PluginMutationOutcome,
    ) : PendingPluginConsent

    data class Update(
        override val displayName: String,
        override val outcome: PluginMutationOutcome,
    ) : PendingPluginConsent
}

@Composable
private fun PluginsHubPane(
    profile: String,
    client: CapabilityManagementClient,
    initial: String?,
    install: HermesDeepLink.PluginInstall?,
    consumeInstall: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var hub by remember(profile) { mutableStateOf<PluginsHubSnapshot?>(null) }
    var catalog by remember(profile) { mutableStateOf<PluginCatalogSnapshot?>(null) }
    var autoUpdate by remember(profile) { mutableStateOf<PluginAutoUpdateConfig?>(null) }
    var loading by remember(profile) { mutableStateOf(true) }
    var busy by remember(profile) { mutableStateOf(false) }
    var error by remember(profile) { mutableStateOf<String?>(null) }
    var notice by remember(profile) { mutableStateOf<String?>(null) }
    var showCatalog by remember(profile) { mutableStateOf(false) }
    var filter by remember(profile, initial) { mutableStateOf(initial) }
    var showInstallDialog by remember(profile) { mutableStateOf(install != null) }
    var requestedInstall by remember(profile) { mutableStateOf(install) }
    LaunchedEffect(install) { if (install != null) consumeInstall() }
    var confirmRemove by remember(profile) { mutableStateOf<HubAgentPlugin?>(null) }
    var pendingConsent by remember(profile) { mutableStateOf<PendingPluginConsent?>(null) }

    fun loadAll() {
        scope.launch {
            loading = true
            error = null
            try {
                hub = client.getPluginsHub(profile)
                autoUpdate =
                    try {
                        client.getPluginAutoUpdate()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                if (showCatalog) {
                    catalog =
                        try {
                            client.getPluginsCatalog()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                error = err.message ?: "无法读取插件中心"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(profile, client, showCatalog) { loadAll() }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HermesFilterChip(label = "已安装", selected = !showCatalog, onClick = { showCatalog = false })
                HermesFilterChip(label = "官方目录", selected = showCatalog, onClick = { showCatalog = true })
                Spacer(Modifier.weight(1f))
                HermesButton(
                    text = "安装插件",
                    leadingIcon = AppIconName.Add,
                    style = HermesButtonStyle.Tonal,
                    enabled = !busy,
                    onClick = { showInstallDialog = true },
                )
            }
        }
        autoUpdate?.takeIf { filter == null || showCatalog }?.let { cfg ->
            item {
                SettingsSegmentedGroup {
                    ProfileSettingsRow(
                        title = "插件自动更新",
                        value = cfg.checkHours?.let { "每 ${it.toInt()} 小时检查" }.orEmpty(),
                        index = 0,
                        count = 2,
                        showChevron = false,
                        trailing = {
                            Switch(
                                checked = cfg.autoApply,
                                enabled = !busy,
                                onCheckedChange = { enabled ->
                                    scope.launch {
                                        busy = true
                                        error = null
                                        try {
                                            autoUpdate = client.setPluginAutoUpdate(enabled)
                                            notice = if (enabled) "已开启插件自动更新" else "已关闭插件自动更新"
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (err: Exception) {
                                            error = err.message ?: "更新自动更新配置失败"
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                                colors = hermesSwitchColors(LocalPalette.current),
                            )
                        },
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().hermesSegmentedCard(1, 2).padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HermesButton(
                            text = "全部更新",
                            style = HermesButtonStyle.Tonal,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                scope.launch {
                                    busy = true
                                    error = null
                                    try {
                                        val rows = client.updateAllAgentPlugins()
                                        val updated = rows.count { it.status == "updated" }
                                        val review = rows.count { it.status == "needs_review" }
                                        notice = "批量更新完成：已更新 $updated 个，需逐个审查 $review 个"
                                        loadAll()
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (err: Exception) {
                                        error = err.message ?: "批量更新失败"
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        )
                        HermesButton(
                            text = "重新扫描",
                            style = HermesButtonStyle.Text,
                            enabled = !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    error = null
                                    try {
                                        val count = client.rescanDashboardPlugins(profile)
                                        notice = "已扫描到 $count 个控制台插件"
                                        loadAll()
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (err: Exception) {
                                        error = err.message ?: "扫描失败"
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }

        notice?.let { item { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) } }
        error?.let { item { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) } }

        if (loading && hub == null && catalog == null) {
            item { SettingsProgress() }
        } else if (!showCatalog) {
            val plugins = hub?.plugins.orEmpty().filter { filter == null || it.name == filter }
            filter?.let { target ->
                item { TextButton(onClick = { filter = null }) { Text("$target · 查看全部插件") } }
            }
            if (plugins.isEmpty()) {
                item { SettingsNoticeCard(if (filter == null) "当前 Bot 尚未安装 Agent 插件" else "未找到这个插件。请刷新。") }
            } else {
                itemsIndexed(plugins, key = { _, p -> p.name }) { index, plugin ->
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index, plugins.size)
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = "${plugin.name}${if (plugin.version.isNotBlank()) " v${plugin.version}" else ""}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (plugin.description.isNotBlank()) {
                                    Text(
                                        text = plugin.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Switch(
                                checked = plugin.runtimeStatus == "enabled",
                                enabled = !busy,
                                onCheckedChange = { enable ->
                                    scope.launch {
                                        busy = true
                                        error = null
                                        try {
                                            val outcome =
                                                if (enable) {
                                                    client.enableAgentPlugin(
                                                        plugin.name,
                                                    )
                                                } else {
                                                    client.disableAgentPlugin(plugin.name)
                                                }
                                            notice =
                                                if (outcome.restartRequired) {
                                                    "已${if (enable) "启用" else "停用"} ${plugin.name}（重启 Gateway 后生效）"
                                                } else {
                                                    "已${if (enable) "启用" else "停用"} ${plugin.name}"
                                                }
                                            loadAll()
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (err: Exception) {
                                            error = err.message ?: "切换插件状态失败"
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                                colors = hermesSwitchColors(LocalPalette.current),
                            )
                        }
                        if (!plugin.removedReason.isNullOrBlank()) {
                            SettingsNoticeCard("目录移除提醒：${plugin.removedReason}", tone = HermesBadgeTone.Warning)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            HermesTonalBadge(
                                text = plugin.source.ifBlank { "plugin" },
                                tone = HermesBadgeTone.Neutral,
                                tabular = false,
                            )
                            if (plugin.hasDashboardManifest) {
                                HermesButton(
                                    text = if (plugin.userHidden) "显示入口" else "隐藏入口",
                                    style = HermesButtonStyle.Text,
                                    enabled = !busy,
                                    onClick = {
                                        scope.launch {
                                            busy = true
                                            error = null
                                            try {
                                                client.setPluginVisibility(profile, plugin.name, !plugin.userHidden)
                                                loadAll()
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (err: Exception) {
                                                error = err.message ?: "更新可见性失败"
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    },
                                )
                            }
                            if (plugin.canUpdateGit) {
                                HermesButton(
                                    text = "更新",
                                    style = HermesButtonStyle.Text,
                                    enabled = !busy,
                                    onClick = {
                                        scope.launch {
                                            busy = true
                                            error = null
                                            try {
                                                val res = client.updateAgentPlugin(plugin.name)
                                                if (res.consentRequired || res.scanBlocked) {
                                                    pendingConsent = PendingPluginConsent.Update(plugin.name, res)
                                                } else {
                                                    notice = "已更新 ${plugin.name}"
                                                    loadAll()
                                                }
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (err: Exception) {
                                                error = err.message ?: "更新失败"
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    },
                                )
                            }
                            Spacer(Modifier.weight(1f))
                            if (plugin.canRemove) {
                                HermesButton(
                                    text = "卸载",
                                    style = HermesButtonStyle.Text,
                                    destructive = true,
                                    enabled = !busy,
                                    onClick = { confirmRemove = plugin },
                                )
                            }
                        }
                    }
                }
            }
        } else {
            val entries = catalog?.entries.orEmpty()
            if (entries.isEmpty()) {
                item { SettingsNoticeCard("暂无可用插件目录条目") }
            } else {
                itemsIndexed(entries, key = { _, e -> e.name }) { index, entry ->
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index, entries.size)
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(entry.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                if (entry.description.isNotBlank()) {
                                    Text(
                                        entry.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (entry.shaShort.isNotBlank()) {
                                HermesTonalBadge(entry.shaShort, tone = HermesBadgeTone.Neutral)
                            }
                        }
                        if (entry.capabilitySummary.isNotBlank()) {
                            Text(
                                text = "权限与能力：${entry.capabilitySummary}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Spacer(Modifier.weight(1f))
                            HermesButton(
                                text =
                                    when {
                                        entry.installed && entry.updateAvailable -> "更新插件"
                                        entry.installed -> "已安装"
                                        else -> "安装"
                                    },
                                style =
                                    if (entry.installed &&
                                        !entry.updateAvailable
                                    ) {
                                        HermesButtonStyle.Tonal
                                    } else {
                                        HermesButtonStyle.Primary
                                    },
                                enabled = !busy && (!entry.installed || entry.updateAvailable),
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        error = null
                                        try {
                                            val outcome =
                                                if (entry.installed) {
                                                    client.updateAgentPlugin(entry.name)
                                                } else {
                                                    client.installAgentPlugin(catalogName = entry.name)
                                                }
                                            if (outcome.consentRequired || outcome.scanBlocked) {
                                                pendingConsent =
                                                    if (entry.installed) {
                                                        PendingPluginConsent.Update(entry.name, outcome)
                                                    } else {
                                                        PendingPluginConsent.Install(
                                                            displayName = entry.name,
                                                            identifier = "",
                                                            catalogName = entry.name,
                                                            ref = null,
                                                            outcome = outcome,
                                                        )
                                                    }
                                            } else {
                                                notice = "插件 ${entry.name} 操作成功"
                                                loadAll()
                                            }
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (err: Exception) {
                                            error = err.message ?: "插件操作失败"
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showInstallDialog) {
        var identifier by remember { mutableStateOf(requestedInstall?.let { it.repo ?: it.name }.orEmpty()) }
        var ref by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = {
                if (!busy) {
                    showInstallDialog = false
                    requestedInstall = null
                }
            },
            title = { Text("安装 Agent 插件") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    requestedInstall?.let { request ->
                        Text("来自外部链接 · " + listOfNotNull(request.name, request.source).joinToString(" · "))
                        Text("请核对仓库。安装后，插件代码将在实例上运行。")
                    }
                    OutlinedTextField(
                        value = identifier,
                        onValueChange = { identifier = it },
                        label = { Text("插件目录名或 Git 仓库标识") },
                        placeholder = { Text("例如：NousResearch/hermes-plugin-...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = ref,
                        onValueChange = { ref = it },
                        label = { Text("锁定 Commit SHA（可选，40位十六进制）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = {
                    showInstallDialog = false
                    requestedInstall = null
                }) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && identifier.isNotBlank(),
                    onClick = {
                        scope.launch {
                            busy = true
                            error = null
                            try {
                                val cleanId = identifier.trim()
                                val cleanRef = ref.trim().ifEmpty { null }
                                val res = client.installAgentPlugin(identifier = cleanId, ref = cleanRef)
                                showInstallDialog = false
                                requestedInstall = null
                                if (res.consentRequired || res.scanBlocked) {
                                    pendingConsent =
                                        PendingPluginConsent.Install(
                                            displayName = cleanId,
                                            identifier = cleanId,
                                            catalogName = null,
                                            ref = cleanRef,
                                            outcome = res,
                                        )
                                } else {
                                    notice = "已安装插件：${res.pluginName}"
                                    loadAll()
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Exception) {
                                error = err.message ?: "安装插件失败"
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text("安装") }
            },
        )
    }

    confirmRemove?.let { plugin ->
        AlertDialog(
            onDismissRequest = { if (!busy) confirmRemove = null },
            title = { Text("卸载插件 ${plugin.name}？") },
            text = { Text("卸载后将从当前主机移除该插件文件并停用其扩展能力。") },
            dismissButton = { TextButton(enabled = !busy, onClick = { confirmRemove = null }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            busy = true
                            error = null
                            try {
                                client.removeAgentPlugin(plugin.name)
                                confirmRemove = null
                                notice = "已卸载插件 ${plugin.name}"
                                loadAll()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Exception) {
                                error = err.message ?: "卸载失败"
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text("确认卸载", color = MaterialTheme.colorScheme.error) }
            },
        )
    }

    pendingConsent?.let { pending ->
        val outcome = pending.outcome
        val isInstall = pending is PendingPluginConsent.Install
        val verb = if (isInstall) "安装" else "更新"
        AlertDialog(
            onDismissRequest = { if (!busy) pendingConsent = null },
            title = { Text(if (outcome.scanBlocked) "安全扫描警告：${pending.displayName}" else "权限变更确认：${pending.displayName}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text =
                            if (outcome.scanBlocked) {
                                "该插件${verb}触发了安全扫描告警，请确认信任来源后再强制应用。"
                            } else {
                                "该插件请求扩展新权限或变更固定版本签名，确认后继续$verb。"
                            },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    outcome.warnings.forEach { w ->
                        Text("• $w", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { pendingConsent = null }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            busy = true
                            error = null
                            try {
                                when (pending) {
                                    is PendingPluginConsent.Install -> {
                                        client.installAgentPlugin(
                                            identifier = pending.identifier,
                                            catalogName = pending.catalogName,
                                            force = outcome.scanBlocked,
                                            ref = pending.ref,
                                            inspectedSha = outcome.consentSha,
                                            consentSha = if (outcome.consentRequired) outcome.consentSha else null,
                                            consentHash = if (outcome.consentRequired) outcome.consentHash else null,
                                        )
                                    }
                                    is PendingPluginConsent.Update -> {
                                        client.updateAgentPlugin(
                                            name = pending.displayName,
                                            acceptCapabilities = outcome.consentRequired,
                                            force = outcome.scanBlocked,
                                        )
                                    }
                                }
                                pendingConsent = null
                                notice = "已确认并$verb ${pending.displayName}"
                                loadAll()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Exception) {
                                error = err.message ?: "${verb}失败"
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text("确认继续") }
            },
        )
    }
}

@Composable
private fun ConnectorsPane(
    profile: String,
    client: CapabilityManagementClient,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var connectors by remember(profile) { mutableStateOf<List<ConnectorSummary>>(emptyList()) }
    var catalog by remember(profile) { mutableStateOf<List<ConnectorSummary>>(emptyList()) }
    var showCatalog by remember(profile) { mutableStateOf(false) }
    var loading by remember(profile) { mutableStateOf(false) }
    var error by remember(profile) { mutableStateOf<String?>(null) }
    var notice by remember(profile) { mutableStateOf<String?>(null) }
    var selected by remember(profile) { mutableStateOf<ConnectorSummary?>(null) }

    fun load() {
        if (!client.supportsConnectorsRpc) return
        scope.launch {
            loading = true
            error = null
            try {
                connectors = client.listConnectors(profile)
                if (showCatalog) {
                    catalog =
                        try {
                            client.listConnectorCatalog(profile)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            emptyList()
                        }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                error = err.message ?: "无法读取托管连接器"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(profile, client, showCatalog) { load() }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
    ) {
        item {
            SettingsNoticeCard(
                text = "托管连接器通过 Gateway 的 connectors.* RPC 管理第三方账号 OAuth 授权与访问策略，与 MCP 服务及 Python 插件相互独立。",
                tone = HermesBadgeTone.Neutral,
            )
        }
        if (!client.supportsConnectorsRpc) {
            item {
                SettingsNoticeCard(
                    text = "当前页面未绑定实时 Gateway RPC 会话，托管连接器发现与授权需在已连接 Gateway 通道下使用。",
                    tone = HermesBadgeTone.Warning,
                )
            }
        } else {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HermesFilterChip(label = "已配置", selected = !showCatalog, onClick = { showCatalog = false })
                    HermesFilterChip(label = "连接器目录", selected = showCatalog, onClick = { showCatalog = true })
                    Spacer(Modifier.weight(1f))
                    HermesIconButton(
                        icon = AppIconName.Refresh,
                        contentDescription = "刷新连接器",
                        compact = true,
                        enabled = !loading,
                        onClick = ::load,
                    )
                }
            }
            notice?.let { item { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) } }
            error?.let { item { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) } }
            val activeRows = if (showCatalog) catalog else connectors
            if (loading && activeRows.isEmpty()) {
                item { SettingsProgress() }
            } else if (activeRows.isEmpty()) {
                item { SettingsNoticeCard(if (showCatalog) "连接器目录暂无条目" else "当前 Bot 暂无已配置的托管连接器") }
            } else {
                itemsIndexed(activeRows, key = { _, c -> "$showCatalog:${c.id}" }) { index, connector ->
                    HermesListRow(
                        title = connector.name,
                        subtitle = "${connector.description.ifBlank { connector.authKind }} · ${connector.accounts.size} 个账号",
                        modifier = Modifier.hermesSegmentedCard(index, activeRows.size),
                        icon = AppIconName.Cloud,
                        onClick = { selected = connector },
                        trailingContent = {
                            HermesTonalBadge(
                                text = connector.status.ifBlank { "可用" },
                                tone = if (connector.accounts.isNotEmpty()) HermesBadgeTone.Success else HermesBadgeTone.Neutral,
                                tabular = false,
                            )
                        },
                    )
                }
            }
        }
    }

    selected?.let { connector ->
        ConnectorDetailDialog(
            profile = profile,
            connector = connector,
            client = client,
            onOpenAuthUrl = { rawUrl ->
                val uri = runCatching { Uri.parse(rawUrl) }.getOrNull()
                if (uri != null && uri.scheme.equals("https", true)) {
                    runCatching {
                        CustomTabsIntent
                            .Builder()
                            .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
                            .build()
                            .launchUrl(context, uri)
                    }
                }
            },
            onChanged = { msg ->
                notice = msg
                load()
            },
            onDismiss = { selected = null },
        )
    }
}

@Composable
private fun ConnectorDetailDialog(
    profile: String,
    connector: ConnectorSummary,
    client: CapabilityManagementClient,
    onOpenAuthUrl: (String) -> Unit,
    onChanged: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var accounts by remember(connector.id) { mutableStateOf(connector.accounts) }
    var tools by remember(connector.id) { mutableStateOf(connector.tools) }
    var loading by remember(connector.id) { mutableStateOf(true) }
    var busy by remember(connector.id) { mutableStateOf(false) }
    var error by remember(connector.id) { mutableStateOf<String?>(null) }
    var info by remember(connector.id) { mutableStateOf<String?>(null) }
    var confirmRemoveAccount by remember(connector.id) { mutableStateOf<ConnectorAccountSummary?>(null) }

    fun loadDetails() {
        scope.launch {
            loading = true
            error = null
            try {
                accounts = client.listConnectorAccounts(profile, connector.id)
                tools =
                    try {
                        client.listConnectorTools(profile, connector.id)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        connector.tools
                    }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                error = err.message ?: "无法加载连接器详情"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(profile, connector.id) { loadDetails() }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(connector.name) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (connector.description.isNotBlank()) {
                    Text(
                        connector.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                info?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) }
                error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }

                HermesButton(
                    text = if (busy) "处理中…" else "连接账号 (OAuth)",
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        scope.launch {
                            busy = true
                            error = null
                            info = null
                            try {
                                val res = client.connectConnector(profile, connector.id)
                                val authUrl =
                                    res.optNullableString("authorization_url")
                                        ?: res.optNullableString("authorize_url")
                                        ?: res.optNullableString("url")
                                if (authUrl != null) {
                                    onOpenAuthUrl(authUrl)
                                    info = "已打开授权页面，完成后请刷新连接器账号列表"
                                } else {
                                    info = "已发起连接：${res.optStringTrim("status").ifBlank { "pending" }}"
                                }
                                onChanged("已更新 ${connector.name} 连接状态")
                                loadDetails()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Exception) {
                                error = err.message ?: "发起连接器授权失败"
                            } finally {
                                busy = false
                            }
                        }
                    },
                )

                if (loading) {
                    SettingsProgress()
                } else {
                    Text("已授权账号（${accounts.size}）", style = MaterialTheme.typography.labelMedium)
                    if (accounts.isEmpty()) {
                        Text("暂未绑定账号", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        accounts.forEach { acc ->
                            HermesListRow(
                                title = acc.label.ifBlank { acc.id },
                                subtitle = acc.status.ifBlank { acc.id },
                                trailingContent = {
                                    HermesButton(
                                        text = "移除",
                                        style = HermesButtonStyle.Text,
                                        destructive = true,
                                        enabled = !busy,
                                        onClick = { confirmRemoveAccount = acc },
                                    )
                                },
                            )
                        }
                    }

                    if (tools.isNotEmpty()) {
                        Text("可用工具（${tools.size}）", style = MaterialTheme.typography.labelMedium)
                        Text(
                            tools.joinToString("、"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("完成") } },
    )

    confirmRemoveAccount?.let { acc ->
        AlertDialog(
            onDismissRequest = { if (!busy) confirmRemoveAccount = null },
            title = { Text("移除账号 ${acc.label.ifBlank { acc.id }}？") },
            text = { Text("移除后该 Bot 将不再使用此账号访问 ${connector.name}。") },
            dismissButton = { TextButton(enabled = !busy, onClick = { confirmRemoveAccount = null }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            busy = true
                            error = null
                            try {
                                client.removeConnectorAccount(profile, connector.id, acc.id)
                                confirmRemoveAccount = null
                                info = "已移除账号 ${acc.label.ifBlank { acc.id }}"
                                onChanged("已移除 ${connector.name} 账号")
                                loadDetails()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Exception) {
                                error = err.message ?: "移除账号失败"
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text("确认移除", color = MaterialTheme.colorScheme.error) }
            },
        )
    }
}

@Composable
internal fun SecureDialogWindowEffect() {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    DisposableEffect(window) {
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val changed = window != null && (window.attributes.flags and flag) == 0
        if (changed) window.addFlags(flag)
        onDispose { if (changed) window?.clearFlags(flag) }
    }
}
