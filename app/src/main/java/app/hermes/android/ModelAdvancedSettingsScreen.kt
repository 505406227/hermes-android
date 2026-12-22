package app.hermes.android

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class ModelAdvancedTab(
    val label: String,
) {
    FALLBACK("回退与偏好"),
    AUXILIARY("辅助模型"),
    DELEGATION("子代理路由"),
    MOA("MoA 混合"),
}

@Composable
internal fun ModelAdvancedSettingsScreen(
    client: ModelAdvancedClient,
    preferencesStore: ModelPreferencesStore,
    profile: String? = null,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var activeTab by remember { mutableStateOf(ModelAdvancedTab.FALLBACK) }
    var loading by remember { mutableStateOf(false) }
    var errorNotice by remember { mutableStateOf<String?>(null) }
    var statusNotice by remember { mutableStateOf<String?>(null) }
    var refreshTick by remember { mutableIntStateOf(0) }

    var modelInfo by remember { mutableStateOf<ModelInfoSnapshot?>(null) }
    var fallbackConfig by remember { mutableStateOf(FallbackConfigSnapshot()) }
    var auxiliarySnapshot by remember { mutableStateOf<AuxiliaryModelsSnapshot?>(null) }
    var auxGlobalConfig by remember { mutableStateOf(AuxiliaryGlobalConfig()) }
    var delegationRouting by remember { mutableStateOf<DelegationRoutingSnapshot?>(null) }
    var moaConfig by remember { mutableStateOf<MoaConfigSnapshot?>(null) }
    var rememberedPrefs by remember { mutableStateOf(preferencesStore.listAll()) }

    var addingFallback by remember { mutableStateOf(false) }
    var editingAuxSlot by remember { mutableStateOf<AuxiliaryTaskSlot?>(null) }
    var pendingExpensiveConfirm by remember { mutableStateOf<Pair<AuxiliarySlotDraft, String>?>(null) }
    var confirmResetAllAux by remember { mutableStateOf(false) }
    var editingDelegationRoute by remember { mutableStateOf<DelegationModelRoute?>(null) }
    var creatingDelegationRoute by remember { mutableStateOf(false) }
    var editingMoaPreset by remember { mutableStateOf<Pair<String, MoaPresetConfig>?>(null) }

    fun triggerRefresh() {
        refreshTick++
        rememberedPrefs = preferencesStore.listAll()
    }

    LaunchedEffect(profile, refreshTick) {
        loading = true
        errorNotice = null
        val loadErrors = mutableListOf<String>()
        var authFailure: String? = null

        suspend fun <T> fetchSection(
            sectionName: String,
            block: suspend () -> T,
        ): T? {
            if (authFailure != null) return null
            return try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    authFailure = error.message?.takeIf { it.isNotBlank() } ?: "请重新登录"
                } else {
                    loadErrors += "$sectionName：${error.message?.takeIf { it.isNotBlank() } ?: "加载失败"}"
                }
                null
            } catch (error: Exception) {
                loadErrors += "$sectionName：${error.message?.takeIf { it.isNotBlank() } ?: "加载失败"}"
                null
            }
        }

        try {
            fetchSection("主模型信息") { client.getModelInfo(profile) }?.let { modelInfo = it }
            fetchSection("故障回退配置") { client.getFallbackConfig(profile) }?.let { fallbackConfig = it }
            fetchSection("辅助模型") { client.getAuxiliaryModels(profile) }?.let { auxiliarySnapshot = it }
            fetchSection("辅助全局选项") { client.getAuxiliaryGlobalConfig(profile) }?.let { auxGlobalConfig = it }
            fetchSection("子代理路由") { client.getDelegationRouting(profile) }?.let { delegationRouting = it }
            fetchSection("MoA 预设") { client.getMoaConfig(profile) }?.let { moaConfig = it }
            rememberedPrefs = preferencesStore.listAll()
            errorNotice = authFailure ?: loadErrors.takeIf { it.isNotEmpty() }?.joinToString("；")
        } finally {
            loading = false
        }
    }

    ProfileSettingsLayout(
        title = "模型高级配置",
        onBack = onBack,
        refreshing = loading,
        onRefresh = ::triggerRefresh,
        action = {
            HermesIconButton(
                icon = AppIconName.Refresh,
                contentDescription = "刷新模型高级配置",
                onClick = ::triggerRefresh,
                enabled = !loading,
            )
        },
    ) {
        HermesSegmentedControl(
            options = ModelAdvancedTab.entries.map { it.label },
            selectedIndex = ModelAdvancedTab.entries.indexOf(activeTab),
            onSelect = { activeTab = ModelAdvancedTab.entries[it] },
            modifier = Modifier.fillMaxWidth(),
        )

        errorNotice?.let { SettingsNoticeCard(text = it, tone = HermesBadgeTone.Danger) }
        statusNotice?.let { SettingsNoticeCard(text = it, tone = HermesBadgeTone.Success) }

        if (loading && modelInfo == null && auxiliarySnapshot == null) {
            SettingsProgress()
        }

        when (activeTab) {
            ModelAdvancedTab.FALLBACK -> {
                FallbackAndPreferencesTab(
                    modelInfo = modelInfo,
                    fallbackConfig = fallbackConfig,
                    rememberedPrefs = rememberedPrefs,
                    onUpdateRememberedEffort = { provider, model, effort ->
                        preferencesStore.rememberReasoningEffort(provider, model, effort)
                        rememberedPrefs = preferencesStore.listAll()
                        statusNotice = "已记住 $model 思考等级：${reasoningEffortLabel(effort)}"
                    },
                    onUpdateRememberedFast = { provider, model, mode ->
                        preferencesStore.rememberFastMode(provider, model, mode)
                        rememberedPrefs = preferencesStore.listAll()
                        statusNotice = "已记住 $model 加速模式：${fastModeLabel(mode)}"
                    },
                    onClearRemembered = { provider, model ->
                        preferencesStore.clearModel(provider, model)
                        rememberedPrefs = preferencesStore.listAll()
                    },
                    onAddFallback = { addingFallback = true },
                    onSaveFallback = { providers, minReset ->
                        scope.launch {
                            errorNotice = null
                            statusNotice = null
                            try {
                                client.saveFallbackConfig(providers, minReset, profile)
                                fallbackConfig = FallbackConfigSnapshot(providers, minReset)
                                statusNotice = "已保存故障回退链（${providers.size} 项，最短重置等待 ${minReset.toInt()}s）"
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                errorNotice = error.message ?: "保存故障回退配置失败"
                            }
                        }
                    },
                )
            }

            ModelAdvancedTab.AUXILIARY -> {
                AuxiliaryModelsTab(
                    snapshot = auxiliarySnapshot,
                    globalConfig = auxGlobalConfig,
                    onSelectSlot = { editingAuxSlot = it },
                    onResetAll = { confirmResetAllAux = true },
                    onSaveGlobal = { nextGlobal ->
                        scope.launch {
                            errorNotice = null
                            statusNotice = null
                            try {
                                client.saveAuxiliaryGlobalConfig(nextGlobal, profile)
                                auxGlobalConfig = nextGlobal
                                statusNotice = "已保存辅助模型全局策略"
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                errorNotice = error.message ?: "保存辅助模型全局策略失败"
                            }
                        }
                    },
                )
            }

            ModelAdvancedTab.DELEGATION -> {
                DelegationRoutingTab(
                    routing = delegationRouting,
                    onSelectBackend = { backend ->
                        scope.launch {
                            errorNotice = null
                            statusNotice = null
                            try {
                                client.selectDelegationBackend(backend, profile)
                                statusNotice = "已切换子代理路由后端为 $backend"
                                triggerRefresh()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                errorNotice = error.message ?: "切换子代理后端失败"
                            }
                        }
                    },
                    onAddModelRoute = { creatingDelegationRoute = true },
                    onEditModelRoute = { editingDelegationRoute = it },
                    onSaveModelMap = { routes, defaultRoute ->
                        scope.launch {
                            errorNotice = null
                            statusNotice = null
                            try {
                                val saved = client.saveDelegationModelMap(routes, defaultRoute, profile = profile)
                                delegationRouting = delegationRouting?.copy(modelMap = saved)
                                statusNotice = "已保存子代理模型路由（${saved.options.size} 条）"
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                errorNotice = error.message ?: "保存子代理模型路由失败"
                            }
                        }
                    },
                    onSaveProfileRoutes = { routes, defaultProfile ->
                        scope.launch {
                            errorNotice = null
                            statusNotice = null
                            try {
                                val saved = client.saveDelegationProfileRoutes(routes, defaultProfile, profile = profile)
                                delegationRouting = delegationRouting?.copy(profileRoutes = saved)
                                statusNotice = "已保存子代理 Profile 路由（${saved.profiles.size} 条）"
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                errorNotice = error.message ?: "保存 Profile 路由失败"
                            }
                        }
                    },
                )
            }

            ModelAdvancedTab.MOA -> {
                MoaTabContent(
                    moa = moaConfig,
                    onEditPreset = { name, preset -> editingMoaPreset = name to preset },
                    onSaveMoa = { next ->
                        scope.launch {
                            errorNotice = null
                            statusNotice = null
                            try {
                                moaConfig = client.saveMoaConfig(next, profile)
                                statusNotice = "已保存 MoA 预设配置"
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                errorNotice = error.message ?: "保存 MoA 配置失败"
                            }
                        }
                    },
                )
            }
        }
    }

    if (addingFallback) {
        AddFallbackEntryDialog(
            onDismiss = { addingFallback = false },
            onAdd = { entry ->
                addingFallback = false
                val next = fallbackConfig.fallbackProviders + entry
                scope.launch {
                    try {
                        client.saveFallbackConfig(next, fallbackConfig.minSwitchResetSeconds, profile)
                        fallbackConfig = fallbackConfig.copy(fallbackProviders = next)
                        statusNotice = "已添加回退模型 ${entry.provider}/${entry.model}"
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        errorNotice = error.message ?: "添加回退模型失败"
                    }
                }
            },
        )
    }

    editingAuxSlot?.let { slot ->
        AuxiliarySlotEditorDialog(
            slot = slot,
            onDismiss = { editingAuxSlot = null },
            onSubmit = { draft ->
                editingAuxSlot = null
                scope.launch {
                    errorNotice = null
                    statusNotice = null
                    try {
                        val outcome =
                            client.setAuxiliaryModel(
                                task = draft.task,
                                provider = draft.provider,
                                model = draft.model,
                                baseUrl = draft.baseUrl,
                                reasoningEffort = draft.reasoningEffort,
                                includeReasoningEffort = draft.includeReasoningEffort,
                                confirmExpensiveModel = false,
                                profile = profile,
                            )
                        when (outcome) {
                            is ModelSetOutcome.Applied -> {
                                statusNotice = "已更新辅助槽位 ${slot.displayTitle}"
                                triggerRefresh()
                            }

                            is ModelSetOutcome.ConfirmationRequired -> {
                                pendingExpensiveConfirm = draft to outcome.message
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        errorNotice = error.message ?: "更新辅助模型失败"
                    }
                }
            },
        )
    }

    pendingExpensiveConfirm?.let { (draft, warning) ->
        AlertDialog(
            onDismissRequest = { pendingExpensiveConfirm = null },
            title = { Text("确认高成本模型") },
            text = { Text(warning.ifBlank { "所选模型成本较高，确认分配给辅助槽位 ${draft.task} 吗？" }) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingExpensiveConfirm = null
                        scope.launch {
                            try {
                                client.setAuxiliaryModel(
                                    task = draft.task,
                                    provider = draft.provider,
                                    model = draft.model,
                                    baseUrl = draft.baseUrl,
                                    reasoningEffort = draft.reasoningEffort,
                                    includeReasoningEffort = draft.includeReasoningEffort,
                                    confirmExpensiveModel = true,
                                    profile = profile,
                                )
                                statusNotice = "已确认并更新辅助槽位 ${draft.task}"
                                triggerRefresh()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                errorNotice = error.message ?: "保存失败"
                            }
                        }
                    },
                ) { Text("确认使用") }
            },
            dismissButton = { TextButton(onClick = { pendingExpensiveConfirm = null }) { Text("取消") } },
        )
    }

    if (confirmResetAllAux) {
        AlertDialog(
            onDismissRequest = { confirmResetAllAux = false },
            title = { Text("重置全部辅助模型") },
            text = { Text("将全部 11 个内置及插件辅助任务槽位重置为 auto（自动选择）。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmResetAllAux = false
                        scope.launch {
                            try {
                                client.resetAllAuxiliaryModels(profile)
                                statusNotice = "已将全部辅助槽位重置为 auto"
                                triggerRefresh()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                errorNotice = error.message ?: "重置辅助槽位失败"
                            }
                        }
                    },
                ) { Text("重置") }
            },
            dismissButton = { TextButton(onClick = { confirmResetAllAux = false }) { Text("取消") } },
        )
    }

    if (creatingDelegationRoute || editingDelegationRoute != null) {
        val currentMap = delegationRouting?.modelMap ?: DelegationModelMap()
        DelegationRouteEditorDialog(
            initial = editingDelegationRoute,
            onDismiss = {
                creatingDelegationRoute = false
                editingDelegationRoute = null
            },
            onSave = { edited ->
                val wasEditing = editingDelegationRoute
                creatingDelegationRoute = false
                editingDelegationRoute = null
                val nextRoutes =
                    if (wasEditing == null) {
                        currentMap.options + edited
                    } else {
                        currentMap.options.map { if (it.name == wasEditing.name) edited else it }
                    }
                scope.launch {
                    try {
                        val saved = client.saveDelegationModelMap(nextRoutes, currentMap.defaultRoute, profile = profile)
                        delegationRouting = delegationRouting?.copy(modelMap = saved)
                        statusNotice = "已保存子代理模型路由「${edited.name}」"
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        errorNotice = error.message ?: "保存子代理路由失败"
                    }
                }
            },
        )
    }

    editingMoaPreset?.let { (presetName, preset) ->
        val currentMoa = moaConfig ?: MoaConfigSnapshot()
        MoaPresetEditorDialog(
            presetName = presetName,
            preset = preset,
            onDismiss = { editingMoaPreset = null },
            onSave = { updated ->
                editingMoaPreset = null
                val nextPresets = currentMoa.presets.toMutableMap().apply { put(presetName, updated) }
                scope.launch {
                    try {
                        moaConfig = client.saveMoaConfig(currentMoa.copy(presets = nextPresets), profile)
                        statusNotice = "已保存 MoA 预设「$presetName」"
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        errorNotice = error.message ?: "保存 MoA 预设失败"
                    }
                }
            },
        )
    }
}

private data class AuxiliarySlotDraft(
    val task: String,
    val provider: String,
    val model: String,
    val baseUrl: String,
    val reasoningEffort: String?,
    val includeReasoningEffort: Boolean,
)

@Composable
private fun FallbackAndPreferencesTab(
    modelInfo: ModelInfoSnapshot?,
    fallbackConfig: FallbackConfigSnapshot,
    rememberedPrefs: List<ModelRememberedPrefs>,
    onUpdateRememberedEffort: (String, String, String?) -> Unit,
    onUpdateRememberedFast: (String, String, String?) -> Unit,
    onClearRemembered: (String, String) -> Unit,
    onAddFallback: () -> Unit,
    onSaveFallback: (List<FallbackProviderEntry>, Double) -> Unit,
) {
    var minResetInput by remember(fallbackConfig.minSwitchResetSeconds) {
        mutableStateOf(
            if (fallbackConfig.minSwitchResetSeconds == 0.0) {
                "0"
            } else {
                fallbackConfig.minSwitchResetSeconds.toLong().toString()
            },
        )
    }

    modelInfo?.let { info ->
        SettingsSectionHeader("当前主模型与记忆偏好")
        Column(
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(0, 1)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (info.model.isNotBlank()) "${info.provider} / ${info.model}" else "未选择主模型",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text =
                    ModelDisplayFormatters.formatContextOverrideSummary(
                        info.autoContextLength,
                        info.configContextLength,
                        info.effectiveContextLength,
                    ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (info.model.isNotBlank()) {
                val activePref =
                    rememberedPrefs.firstOrNull {
                        it.provider.equals(info.provider, ignoreCase = true) && it.model == info.model
                    }
                Text("记住的思考等级（切回该模型自动恢复）", style = MaterialTheme.typography.labelMedium)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    MODEL_PREF_REASONING_EFFORTS.forEach { level ->
                        HermesFilterChip(
                            label = reasoningEffortLabel(level),
                            selected = activePref?.reasoningEffort == level,
                            onClick = { onUpdateRememberedEffort(info.provider, info.model, level) },
                        )
                    }
                }
                Text("记住的加速模式 (Fast Mode)", style = MaterialTheme.typography.labelMedium)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    MODEL_PREF_FAST_MODES.forEach { mode ->
                        HermesFilterChip(
                            label = fastModeLabel(mode),
                            selected = activePref?.fastMode == mode,
                            onClick = { onUpdateRememberedFast(info.provider, info.model, mode) },
                        )
                    }
                }
            }
        }
    }

    SettingsSectionHeader("限流等待阈值 (min_switch_reset_seconds)")
    Column(
        Modifier
            .fillMaxWidth()
            .hermesSegmentedCard(0, 1)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "当主模型限流且预计重置时间短于此秒数时，继续等待主模型而不切换至回退模型（0 = 关闭）。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf(0, 30, 60, 120, 300).forEach { seconds ->
                HermesFilterChip(
                    label = if (seconds == 0) "关闭 (0s)" else "${seconds}s",
                    selected = minResetInput.toIntOrNull() == seconds,
                    onClick = { minResetInput = seconds.toString() },
                )
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = minResetInput,
                onValueChange = { minResetInput = it.filter(Char::isDigit) },
                label = { Text("等待秒数") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            HermesButton(
                text = "保存阈值",
                style = HermesButtonStyle.Tonal,
                onClick = {
                    val value = minResetInput.toDoubleOrNull() ?: 0.0
                    onSaveFallback(fallbackConfig.fallbackProviders, value)
                },
            )
        }
    }

    SettingsSectionHeader("故障回退链 (fallback_providers)")
    HermesButton(
        text = "添加回退模型",
        leadingIcon = AppIconName.Add,
        onClick = onAddFallback,
        modifier = Modifier.fillMaxWidth(),
    )

    if (fallbackConfig.fallbackProviders.isEmpty()) {
        SettingsNoticeCard(text = "尚未配置回退模型链。", tone = HermesBadgeTone.Neutral)
    } else {
        SettingsSegmentedGroup {
            val list = fallbackConfig.fallbackProviders
            list.forEachIndexed { index, entry ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .hermesSegmentedCard(index, list.size)
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                ) {
                    HermesListRow(
                        title = "${index + 1}. ${entry.model}",
                        subtitle =
                            listOfNotNull(
                                entry.provider,
                                entry.baseUrl.ifBlank { null },
                                entry.apiMode.ifBlank { null },
                            ).joinToString(" · "),
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (index > 0) {
                                    TextButton(
                                        onClick = {
                                            val reordered = list.toMutableList()
                                            val moved = reordered.removeAt(index)
                                            reordered.add(index - 1, moved)
                                            onSaveFallback(reordered, fallbackConfig.minSwitchResetSeconds)
                                        },
                                    ) { Text("上移") }
                                }
                                HermesIconButton(
                                    icon = AppIconName.Trash,
                                    contentDescription = "删除回退项 ${entry.model}",
                                    compact = true,
                                    onClick = {
                                        val remaining = list.filterIndexed { i, _ -> i != index }
                                        onSaveFallback(remaining, fallbackConfig.minSwitchResetSeconds)
                                    },
                                )
                            }
                        },
                    )
                }
            }
        }
    }

    if (rememberedPrefs.isNotEmpty()) {
        SettingsSectionHeader("已记住的模型偏好（${rememberedPrefs.size}）")
        SettingsSegmentedGroup {
            rememberedPrefs.forEachIndexed { idx, pref ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .hermesSegmentedCard(idx, rememberedPrefs.size)
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                ) {
                    HermesListRow(
                        title = pref.model,
                        subtitle =
                            listOfNotNull(
                                pref.provider.ifBlank { null },
                                pref.reasoningEffort?.let { "思考：${reasoningEffortLabel(it)}" },
                                pref.fastMode?.let { "模式：${fastModeLabel(it)}" },
                            ).joinToString(" · "),
                        trailingContent = {
                            HermesIconButton(
                                icon = AppIconName.Close,
                                contentDescription = "清除 ${pref.model} 偏好",
                                compact = true,
                                onClick = { onClearRemembered(pref.provider, pref.model) },
                            )
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun AuxiliaryModelsTab(
    snapshot: AuxiliaryModelsSnapshot?,
    globalConfig: AuxiliaryGlobalConfig,
    onSelectSlot: (AuxiliaryTaskSlot) -> Unit,
    onResetAll: () -> Unit,
    onSaveGlobal: (AuxiliaryGlobalConfig) -> Unit,
) {
    val tasks = snapshot?.tasks ?: BUILTIN_AUXILIARY_SLOTS.map { AuxiliaryTaskSlot(task = it.key) }
    val builtinTasks = tasks.filterNot { it.isPluginSlot }
    val pluginTasks = tasks.filter { it.isPluginSlot }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HermesButton(
            text = "全部重置为自动",
            style = HermesButtonStyle.Tonal,
            onClick = onResetAll,
            modifier = Modifier.weight(1f),
        )
    }

    SettingsSectionHeader("11 个内置辅助任务槽位")
    SettingsSegmentedGroup {
        builtinTasks.forEachIndexed { index, slot ->
            AuxiliarySlotRow(slot = slot, index = index, count = builtinTasks.size, onClick = { onSelectSlot(slot) })
        }
    }

    if (pluginTasks.isNotEmpty()) {
        SettingsSectionHeader("插件注册辅助槽位（${pluginTasks.size}）")
        SettingsSegmentedGroup {
            pluginTasks.forEachIndexed { index, slot ->
                AuxiliarySlotRow(slot = slot, index = index, count = pluginTasks.size, onClick = { onSelectSlot(slot) })
            }
        }
    }

    SettingsSectionHeader("全局辅助调用选项")
    var retriesText by remember(globalConfig.transientRetries) { mutableStateOf(globalConfig.transientRetries.toString()) }
    var freeOnly by remember(globalConfig.freeOnly) { mutableStateOf(globalConfig.freeOnly) }
    Column(
        Modifier
            .fillMaxWidth()
            .hermesSegmentedCard(0, 1)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("仅使用免费辅助模型 (free_only)")
            Switch(checked = freeOnly, onCheckedChange = { freeOnly = it })
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = retriesText,
                onValueChange = { retriesText = it.filter(Char::isDigit) },
                label = { Text("瞬态重试次数 (0-10)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            HermesButton(
                text = "保存",
                style = HermesButtonStyle.Tonal,
                onClick = {
                    val retries = (retriesText.toIntOrNull() ?: 2).coerceIn(0, 10)
                    onSaveGlobal(globalConfig.copy(transientRetries = retries, freeOnly = freeOnly))
                },
            )
        }
    }
}

@Composable
private fun AuxiliarySlotRow(
    slot: AuxiliaryTaskSlot,
    index: Int,
    count: Int,
    onClick: () -> Unit,
) {
    val summary =
        buildString {
            if (slot.provider == "auto" && slot.model.isBlank()) {
                append("自动 (auto)")
                slot.effective?.let { eff ->
                    if (eff.model.isNotBlank()) append(" → ${eff.provider}/${eff.model}")
                }
            } else {
                append(slot.provider)
                if (slot.model.isNotBlank()) append(" / ${slot.model}")
            }
            slot.reasoningEffort?.let { append(" · 思考 ${reasoningEffortLabel(it)}") }
            if (slot.plugin.isNotBlank()) append(" · 插件 ${slot.plugin}")
            if (slot.localEndpoint) append(" · 本地")
        }
    Column(
        Modifier
            .fillMaxWidth()
            .hermesSegmentedCard(index, count)
            .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        HermesListRow(
            title = slot.displayTitle,
            subtitle = "$summary\n${slot.displayHint}".trim(),
            trailingContent = {
                AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            onClick = onClick,
        )
    }
}

@Composable
private fun DelegationRoutingTab(
    routing: DelegationRoutingSnapshot?,
    onSelectBackend: (String) -> Unit,
    onAddModelRoute: () -> Unit,
    onEditModelRoute: (DelegationModelRoute) -> Unit,
    onSaveModelMap: (List<DelegationModelRoute>, String?) -> Unit,
    onSaveProfileRoutes: (List<DelegationProfileRoute>, String?) -> Unit,
) {
    if (routing == null) {
        SettingsNoticeCard(text = "尚未获取到子代理路由配置。", tone = HermesBadgeTone.Neutral)
        return
    }

    routing.blockedReason?.let {
        SettingsNoticeCard(text = "当前子代理路由已阻塞（核心 fail-closed）：$it", tone = HermesBadgeTone.Danger)
    }

    SettingsSectionHeader("子代理路由后端 (delegation.backend)")
    val backends = routing.backends.ifEmpty { listOf(DelegationBackendInfo("default", "默认继承主模型", true, true)) }
    SettingsSegmentedGroup {
        backends.forEachIndexed { idx, backend ->
            val selected = routing.configured.equals(backend.name, ignoreCase = true)
            Column(
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(idx, backends.size)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                HermesListRow(
                    title = backend.name,
                    subtitle =
                        listOfNotNull(
                            backend.description.ifBlank { null },
                            if (!backend.available) "不可用：${backend.reason.orEmpty()}" else null,
                        ).joinToString(" · "),
                    selected = selected,
                    enabled = backend.available,
                    trailingContent = {
                        if (selected) AppIcon(AppIconName.Check, size = 18.dp)
                    },
                    onClick = { onSelectBackend(backend.name) },
                )
            }
        }
    }

    SettingsSectionHeader("模型路由表 (model_map)")
    HermesButton(
        text = "新增子代理模型路由",
        leadingIcon = AppIconName.Add,
        onClick = onAddModelRoute,
        modifier = Modifier.fillMaxWidth(),
    )

    val routes = routing.modelMap.options
    if (routes.isEmpty()) {
        SettingsNoticeCard(text = "尚未配置 model_map 路由。", tone = HermesBadgeTone.Neutral)
    } else {
        SettingsSegmentedGroup {
            routes.forEachIndexed { idx, route ->
                val isDefault = routing.modelMap.defaultRoute == route.name
                Column(
                    Modifier
                        .fillMaxWidth()
                        .hermesSegmentedCard(idx, routes.size)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(route.name, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        if (isDefault) HermesTonalBadge("默认路由", tone = HermesBadgeTone.Primary)
                    }
                    Text(route.description, style = MaterialTheme.typography.bodySmall)
                    Text(
                        listOfNotNull(
                            "${route.provider.ifBlank { route.baseUrl }} / ${route.model}",
                            route.reasoningEffort?.let { "思考 ${reasoningEffortLabel(it)}" },
                            route.serviceTier?.let { "档位 ${fastModeLabel(it)}" },
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!isDefault) {
                            HermesButton(
                                text = "设为默认",
                                style = HermesButtonStyle.Tonal,
                                onClick = { onSaveModelMap(routes, route.name) },
                            )
                        }
                        HermesButton(
                            text = "编辑",
                            style = HermesButtonStyle.Text,
                            onClick = { onEditModelRoute(route) },
                        )
                        HermesButton(
                            text = "删除",
                            style = HermesButtonStyle.Text,
                            destructive = true,
                            onClick = {
                                val next = routes.filterNot { it.name == route.name }
                                val nextDefault = routing.modelMap.defaultRoute?.takeIf { it != route.name }
                                onSaveModelMap(next, nextDefault)
                            },
                        )
                    }
                }
            }
        }
    }

    SettingsSectionHeader("Profile 路由 (profile_routes)")
    val profileRoutes = routing.profileRoutes.profiles
    val configuredNames = profileRoutes.mapTo(mutableSetOf()) { it.name }
    if (routing.availableProfiles.isEmpty()) {
        SettingsNoticeCard(text = "暂无可分配的 Bot Profile。", tone = HermesBadgeTone.Neutral)
    } else {
        SettingsSegmentedGroup {
            routing.availableProfiles.forEachIndexed { idx, profName ->
                val enabled = profName in configuredNames
                val isDefault = routing.profileRoutes.defaultProfile == profName
                Column(
                    Modifier
                        .fillMaxWidth()
                        .hermesSegmentedCard(idx, routing.availableProfiles.size)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(profName, fontWeight = FontWeight.Medium)
                            if (isDefault) {
                                Text("默认子代理 Profile", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (enabled && !isDefault) {
                                TextButton(onClick = { onSaveProfileRoutes(profileRoutes, profName) }) { Text("设为默认") }
                            }
                            Checkbox(
                                checked = enabled,
                                onCheckedChange = { checked ->
                                    val next =
                                        if (checked) {
                                            profileRoutes + DelegationProfileRoute(profName)
                                        } else {
                                            profileRoutes.filterNot { it.name == profName }
                                        }
                                    val nextDefault = routing.profileRoutes.defaultProfile?.takeIf { def -> next.any { it.name == def } }
                                    onSaveProfileRoutes(next, nextDefault)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MoaTabContent(
    moa: MoaConfigSnapshot?,
    onEditPreset: (String, MoaPresetConfig) -> Unit,
    onSaveMoa: (MoaConfigSnapshot) -> Unit,
) {
    if (moa == null || moa.presets.isEmpty()) {
        SettingsNoticeCard(text = "当前 Profile 尚未加载 MoA 预设配置。", tone = HermesBadgeTone.Neutral)
        return
    }

    SettingsSectionHeader("MoA 全局选项")
    Column(
        Modifier
            .fillMaxWidth()
            .hermesSegmentedCard(0, 1)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("保存推理轨迹 (save_traces)")
            Switch(
                checked = moa.saveTraces,
                onCheckedChange = { checked -> onSaveMoa(moa.copy(saveTraces = checked)) },
            )
        }
        Text("隐私过滤模式 (privacy_filter)", style = MaterialTheme.typography.labelMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("" to "关闭", "display" to "展示脱敏", "full" to "完全脱敏").forEach { (value, label) ->
                HermesFilterChip(
                    label = label,
                    selected = moa.privacyFilter == value,
                    onClick = { onSaveMoa(moa.copy(privacyFilter = value)) },
                )
            }
        }
    }

    SettingsSectionHeader("MoA 混合专家预设（默认：${moa.defaultPreset}）")
    SettingsSegmentedGroup {
        val items = moa.presets.entries.toList()
        items.forEachIndexed { idx, (name, preset) ->
            val isDefault = moa.defaultPreset == name
            val isActive = moa.activePreset == name
            Column(
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(idx, items.size)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(name, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (isDefault) HermesTonalBadge("默认", tone = HermesBadgeTone.Primary)
                        if (isActive) HermesTonalBadge("激活", tone = HermesBadgeTone.Success)
                        if (!preset.enabled) HermesTonalBadge("已停用", tone = HermesBadgeTone.Neutral)
                    }
                }
                Text(
                    text = "聚合模型：${preset.aggregator.provider}/${preset.aggregator.model}",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text =
                        "参考模型（${preset.referenceModels.size}）：" +
                            preset.referenceModels.joinToString(", ") { "${it.provider}/${it.model}" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!isDefault) {
                        HermesButton(
                            text = "设为默认",
                            style = HermesButtonStyle.Tonal,
                            onClick = { onSaveMoa(moa.copy(defaultPreset = name)) },
                        )
                    }
                    HermesButton(
                        text = "编辑预设",
                        style = HermesButtonStyle.Text,
                        onClick = { onEditPreset(name, preset) },
                    )
                }
            }
        }
    }
}

@Composable
private fun AddFallbackEntryDialog(
    onDismiss: () -> Unit,
    onAdd: (FallbackProviderEntry) -> Unit,
) {
    var provider by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    var baseUrl by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加回退模型") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = provider,
                    onValueChange = { provider = it },
                    label = { Text("服务商 ID（如 openrouter / anthropic）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("模型 ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("自定义 Base URL（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = provider.isNotBlank() && model.isNotBlank(),
                onClick = { onAdd(FallbackProviderEntry(provider.trim(), model.trim(), baseUrl.trim())) },
            ) { Text("添加") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun AuxiliarySlotEditorDialog(
    slot: AuxiliaryTaskSlot,
    onDismiss: () -> Unit,
    onSubmit: (AuxiliarySlotDraft) -> Unit,
) {
    var provider by remember(slot) { mutableStateOf(slot.provider) }
    var model by remember(slot) { mutableStateOf(slot.model) }
    var baseUrl by remember(slot) { mutableStateOf(slot.baseUrl) }
    var effort by remember(slot) { mutableStateOf(slot.reasoningEffort) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("配置 ${slot.displayTitle}") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = provider,
                    onValueChange = { provider = it },
                    label = { Text("服务商（填 auto 自动选择）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("模型 ID（auto 时可留空）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("自定义 Base URL（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("思考等级覆盖", style = MaterialTheme.typography.labelMedium)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HermesFilterChip(label = "继承主模型", selected = effort == null, onClick = { effort = null })
                    MODEL_PREF_REASONING_EFFORTS.forEach { level ->
                        HermesFilterChip(
                            label = reasoningEffortLabel(level),
                            selected = effort == level,
                            onClick = { effort = level },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSubmit(
                        AuxiliarySlotDraft(
                            task = slot.task,
                            provider = provider.trim().ifEmpty { "auto" },
                            model = model.trim(),
                            baseUrl = baseUrl.trim(),
                            reasoningEffort = effort,
                            includeReasoningEffort = true,
                        ),
                    )
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun DelegationRouteEditorDialog(
    initial: DelegationModelRoute?,
    onDismiss: () -> Unit,
    onSave: (DelegationModelRoute) -> Unit,
) {
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var description by remember(initial) { mutableStateOf(initial?.description.orEmpty()) }
    var provider by remember(initial) { mutableStateOf(initial?.provider.orEmpty()) }
    var model by remember(initial) { mutableStateOf(initial?.model.orEmpty()) }
    var baseUrl by remember(initial) { mutableStateOf(initial?.baseUrl.orEmpty()) }
    var effort by remember(initial) { mutableStateOf(initial?.reasoningEffort) }
    var serviceTier by remember(initial) { mutableStateOf(initial?.serviceTier) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新增子代理模型路由" else "编辑子代理模型路由") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("路由名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("用途说明（供主代理选择子代理）") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = provider,
                    onValueChange = { provider = it },
                    label = { Text("服务商 ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("模型 ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("自定义 Base URL（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("思考等级", style = MaterialTheme.typography.labelMedium)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HermesFilterChip(label = "默认", selected = effort == null, onClick = { effort = null })
                    MODEL_PREF_REASONING_EFFORTS.forEach { level ->
                        HermesFilterChip(
                            label = reasoningEffortLabel(level),
                            selected = effort == level,
                            onClick = { effort = level },
                        )
                    }
                }
                Text("服务档位", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    HermesFilterChip(label = "默认", selected = serviceTier == null, onClick = { serviceTier = null })
                    DELEGATION_STATIC_SERVICE_TIERS.forEach { tier ->
                        HermesFilterChip(
                            label = fastModeLabel(tier),
                            selected = serviceTier == tier,
                            onClick = { serviceTier = tier },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank() && description.isNotBlank() && model.isNotBlank() && (provider.isNotBlank() || baseUrl.isNotBlank()),
                onClick = {
                    onSave(
                        DelegationModelRoute(
                            name = name.trim(),
                            description = description.trim(),
                            provider = provider.trim(),
                            model = model.trim(),
                            baseUrl = baseUrl.trim(),
                            apiMode = initial?.apiMode.orEmpty(),
                            reasoningEffort = effort,
                            serviceTier = serviceTier,
                            fallbackProviders = initial?.fallbackProviders.orEmpty(),
                            apiKeyPreview = initial?.apiKeyPreview,
                            originalName = initial?.originalName ?: initial?.name,
                        ),
                    )
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun MoaPresetEditorDialog(
    presetName: String,
    preset: MoaPresetConfig,
    onDismiss: () -> Unit,
    onSave: (MoaPresetConfig) -> Unit,
) {
    var referenceModels by remember(preset) { mutableStateOf(preset.referenceModels) }
    var newRefProvider by remember(preset) { mutableStateOf("") }
    var newRefModel by remember(preset) { mutableStateOf("") }
    var newRefEffort by remember(preset) { mutableStateOf<String?>(null) }
    var aggregatorProvider by remember(preset) { mutableStateOf(preset.aggregator.provider) }
    var aggregatorModel by remember(preset) { mutableStateOf(preset.aggregator.model) }
    var timeoutText by remember(preset) { mutableStateOf(preset.referenceTimeout?.toString().orEmpty()) }
    var degradedPolicy by remember(preset) { mutableStateOf(preset.degradedReferencePolicy) }
    var enabled by remember(preset) { mutableStateOf(preset.enabled) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑 MoA 预设：$presetName") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("启用该预设")
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                Text("参考模型列表（至少 1 个）", style = MaterialTheme.typography.labelMedium)
                referenceModels.forEachIndexed { idx, slot ->
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = slot.enabled,
                            onCheckedChange = { checked ->
                                referenceModels =
                                    referenceModels.mapIndexed { i, item ->
                                        if (i == idx) item.copy(enabled = checked) else item
                                    }
                            },
                        )
                        Column(Modifier.weight(1f)) {
                            Text("${slot.provider} / ${slot.model}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            slot.reasoningEffort?.let {
                                Text(
                                    "思考：${reasoningEffortLabel(it)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        HermesIconButton(
                            icon = AppIconName.Trash,
                            contentDescription = "删除参考模型 ${slot.model}",
                            compact = true,
                            onClick = {
                                referenceModels = referenceModels.filterIndexed { i, _ -> i != idx }
                            },
                        )
                    }
                }
                OutlinedTextField(
                    value = newRefProvider,
                    onValueChange = { newRefProvider = it },
                    label = { Text("新增参考服务商") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = newRefModel,
                    onValueChange = { newRefModel = it },
                    label = { Text("新增参考模型 ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HermesFilterChip(label = "默认思考", selected = newRefEffort == null, onClick = { newRefEffort = null })
                    MODEL_PREF_REASONING_EFFORTS.forEach { level ->
                        HermesFilterChip(
                            label = reasoningEffortLabel(level),
                            selected = newRefEffort == level,
                            onClick = { newRefEffort = level },
                        )
                    }
                }
                HermesButton(
                    text = "添加参考模型",
                    style = HermesButtonStyle.Tonal,
                    enabled = newRefProvider.isNotBlank() && newRefModel.isNotBlank(),
                    onClick = {
                        referenceModels =
                            referenceModels +
                            MoaModelSlotConfig(
                                provider = newRefProvider.trim(),
                                model = newRefModel.trim(),
                                reasoningEffort = newRefEffort,
                                enabled = true,
                            )
                        newRefProvider = ""
                        newRefModel = ""
                        newRefEffort = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = aggregatorProvider,
                    onValueChange = { aggregatorProvider = it },
                    label = { Text("聚合模型服务商") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = aggregatorModel,
                    onValueChange = { aggregatorModel = it },
                    label = { Text("聚合模型 ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = timeoutText,
                    onValueChange = { timeoutText = it },
                    label = { Text("参考模型超时秒数（留空默认 900s）") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                HermesSegmentedControl(
                    options = listOf("loud", "silent"),
                    selectedIndex = if (degradedPolicy == "silent") 1 else 0,
                    onSelect = { degradedPolicy = if (it == 1) "silent" else "loud" },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = referenceModels.isNotEmpty() && aggregatorProvider.isNotBlank() && aggregatorModel.isNotBlank(),
                onClick = {
                    onSave(
                        preset.copy(
                            referenceModels = referenceModels,
                            aggregator = preset.aggregator.copy(provider = aggregatorProvider.trim(), model = aggregatorModel.trim()),
                            referenceTimeout = timeoutText.trim().toDoubleOrNull()?.takeIf { it > 0.0 },
                            degradedReferencePolicy = degradedPolicy,
                            enabled = enabled,
                        ),
                    )
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
