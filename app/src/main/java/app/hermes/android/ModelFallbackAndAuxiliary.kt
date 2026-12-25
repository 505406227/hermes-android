package app.hermes.android

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import app.hermes.android.gateway.Provider

@Composable
internal fun FallbackChain(
    state: AdvancedModelWorkspace,
    current: FallbackConfigSnapshot,
) {
    val routes = current.fallbackProviders
    val editable = state.writable && current.canReplaceRoutes
    ModelSettingNote("主模型失败时，Hermes 按顺序尝试备用模型。对话内容可能交给其他服务商并产生费用。")
    SettingsControlSection("限流等待") {
        Text(if (current.minSwitchResetSeconds == 0.0) "未设置等待阈值" else "${current.minSwitchResetSeconds} 秒")
        TextButton(onClick = { state.editFallbackWait(current) }, enabled = state.writable) { Text("调整等待时间") }
    }
    if (!current.canReplaceRoutes) {
        ModelFeedback("列表含密钥或掩码，只能调整等待时间。请先在实例中改用环境变量引用。", true)
    }
    HermesButton(
        "添加备用模型",
        { state.editFallback(current, routes.size) },
        enabled = editable,
        leadingIcon = AppIconName.Attach,
        maxLines = 2,
    )
    if (routes.isEmpty()) ModelSettingNote("没有备用模型。")
    routes.forEachIndexed { index, item ->
        SettingsControlSection("${index + 1} · ${item.provider}") {
            Text(item.model, style = MaterialTheme.typography.titleMedium)
            if (item.apiMode.isNotBlank()) ModelSettingNote(providerModeLabel(item.apiMode))
            if (item.baseUrl.isNotBlank()) ModelSettingNote(checkedEndpointOrigin(item.baseUrl)?.host ?: "自定义地址")

            fun move(delta: Int) {
                val next = routes.toMutableList().apply { add(index + delta, removeAt(index)) }
                state.submit { state.replaceFallback(current, current.copy(fallbackProviders = next)) }
            }
            ModelActions {
                if (index > 0) TextButton({ move(-1) }, enabled = editable) { Text("上移") }
                if (index < routes.lastIndex) TextButton({ move(1) }, enabled = editable) { Text("下移") }
                TextButton({ state.editFallback(current, index) }, enabled = editable) { Text("编辑") }
                TextButton(
                    {
                        state.confirm("移除备用模型", "${item.provider} / ${item.model}", "移除", true) {
                            val next = routes.toMutableList().apply { removeAt(index) }
                            state.replaceFallback(current, current.copy(fallbackProviders = next))
                        }
                    },
                    enabled = editable,
                ) { Text("移除") }
            }
        }
    }
}

private fun AdvancedModelWorkspace.editFallbackWait(previous: FallbackConfigSnapshot) {
    open {
        var text by remember { mutableStateOf(previous.minSwitchResetSeconds.toString()) }
        val value = text.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
        ModelEditorPane("限流等待", ::close) {
            ModelSettingNote("主模型限流时，如果恢复所需时间短于这个值，先等待主模型。填 0 可关闭。")
            ModelSettingField("秒", text, writable, number = true) { text = it }
            ModelSettingChoices(
                "常用值",
                listOf("0", "30", "60", "120", "300"),
                value?.takeIf { it == it.toInt().toDouble() }?.toInt()?.toString(),
                writable,
                { if (it == "0") "关闭" else "$it 秒" },
            ) { text = it }
            if (value == null) ModelFeedback("请输入不小于 0 的秒数。", true)
            ModelSettingActions(this@editFallbackWait, valid = value != null && value != previous.minSwitchResetSeconds) {
                if (value != null) submit { replaceFallback(previous, previous.copy(minSwitchResetSeconds = value)) }
            }
        }
    }
}

private fun AdvancedModelWorkspace.editFallback(
    previous: FallbackConfigSnapshot,
    index: Int,
) {
    val item = previous.fallbackProviders.getOrNull(index)
    open {
        var provider by remember { mutableStateOf(item?.provider.orEmpty()) }
        var model by remember { mutableStateOf(item?.model.orEmpty()) }
        var address by remember { mutableStateOf(item?.baseUrl.orEmpty()) }
        var mode by remember { mutableStateOf(item?.apiMode.orEmpty()) }
        var env by remember { mutableStateOf(item?.keyEnv.orEmpty()) }
        val origin = checkedEndpointOrigin(address)
        val addressAllowed = writable && item?.preserved == null
        val validEnv = env.isBlank() || Regex("[A-Za-z_][A-Za-z0-9_]*").matches(env.trim())
        ModelEditorPane(if (item == null) "添加备用模型" else "编辑备用模型", ::close) {
            if (item?.preserved != null) ModelSettingNote("此项保留了其他配置。要更换服务地址，请新建备用模型。")
            SubModelCatalogPickerButton(
                catalog = modelCatalog,
                provider = provider,
                model = model,
                enabled = addressAllowed,
                onSelect = { chosenProvider, chosenModel ->
                    provider = chosenProvider
                    model = chosenModel
                },
            )
            ModelSettingField("服务商 ID", provider, addressAllowed) { provider = it }
            ModelSettingField("模型 ID", model, writable) { model = it }
            ModelSettingField("接口地址，可留空", address, addressAllowed) { address = it }
            ModelSettingField("密钥的环境变量名，可留空", env, addressAllowed) { env = it }
            if (!validEnv) ModelFeedback("只填环境变量名。请勿输入密钥。", true)
            ModelSettingChoices("协议", listOf("") + Provider.VALID_API_MODES, mode, addressAllowed, ::providerModeLabel) { mode = it }
            val validOrigin = address.isBlank() || origin != null || item?.baseUrl == address
            if (!validOrigin) ModelFeedback("请检查接口地址，移除账号、密钥和查询参数。", true)
            if (origin?.isHttps == false) ModelSettingNote("此地址使用明文 HTTP。请确认网络可信。")
            ModelSettingNote("启用后，Hermes 可能向此服务商发送对话并产生费用。")
            val row = FallbackProviderEntry(provider.trim(), model.trim(), address.trim(), env.trim(), mode, item?.preserved)
            val changedRoute = item != null && (row.provider != item.provider || row.baseUrl != item.baseUrl)
            val inheritedKey = changedRoute && row.keyEnv.isNotEmpty() && row.keyEnv == item?.keyEnv
            if (inheritedKey) ModelFeedback("地址已更改。请移除旧变量名或使用新变量。", true)
            ModelSettingActions(
                this@editFallback,
                valid = row.provider.isNotEmpty() && row.model.isNotEmpty() && validOrigin && validEnv && !inheritedKey && row != item,
            ) {
                submit {
                    replaceFallback(
                        previous,
                        previous.copy(fallbackProviders = previous.fallbackProviders.replacingModelAt(index, row)),
                    )
                }
            }
        }
    }
}

private fun AuxiliaryTaskSlot.title() = if (isPluginSlot) displayTitle else displayTitle.substringBefore(" (")

@Composable
internal fun AuxiliaryTasks(
    state: AdvancedModelWorkspace,
    snapshot: AuxiliaryModelsSnapshot,
) {
    val slots = snapshot.tasks
    val main = listOf(snapshot.mainProvider, snapshot.mainModel).filter(String::isNotEmpty).joinToString(" / ")
    if (main.isNotBlank()) ModelSettingNote("主模型 · $main")
    ModelActions {
        TextButton(onClick = {
            state.read {
                val global = state.client.getAuxiliaryGlobalConfig(state.profile)
                state.editAuxiliaryOptions(global)
            }
        }, enabled = !state.loading && !state.writing) { Text("调用策略") }
        TextButton(onClick = {
            state.confirm(
                "重置全部辅助任务",
                "将此 Bot 的内置任务和插件恢复为自动选择，移除它们的接口地址、专用密钥和思考等级。全局调用策略不变。",
                "全部重置",
                true,
            ) {
                state.guard(state.client.getAuxiliaryModels(state.profile).tasks == slots)
                val receipt = state.client.resetAllAuxiliaryModels(state.profile)
                state.auxiliary =
                    state.readBack {
                        check(receipt is ModelSetOutcome.Applied)
                        val refreshed = state.client.getAuxiliaryModels(state.profile)
                        val reported = refreshed.tasks.filter { it.reported }
                        check(
                            reported.isNotEmpty() &&
                                reported.map { it.task }.toSet() == slots.filter { it.reported }.map { it.task }.toSet(),
                        )
                        check(reported.all { it.provider == "auto" && it.model.isEmpty() && it.baseUrl.isEmpty() })
                        refreshed
                    }
                "已重置辅助任务。"
            }
        }, enabled = state.writable && slots.any { it.reported }) { Text("全部重置") }
    }
    listOf(false, true).forEach { plugin ->
        val group = slots.filter { it.isPluginSlot == plugin }
        if (group.isNotEmpty()) SettingsSectionHeader(if (plugin) "插件任务 · ${group.size}" else "内置任务 · ${group.size}")
        group.forEach { slot ->
            SettingsControlSection(slot.title()) {
                if (!slot.reported) {
                    ModelSettingNote("实例未报告这项任务。请检查版本后刷新。")
                    return@SettingsControlSection
                }
                val provider = if (slot.provider == "auto") "自动" else slot.provider
                Text(listOf(provider, slot.model).filter(String::isNotBlank).joinToString(" / "))
                if (slot.plugin.isNotEmpty()) ModelSettingNote("插件 · ${slot.plugin}")
                if (slot.localEndpoint) ModelSettingNote("实例本地或局域网")
                slot.effective?.takeIf { it.model.isNotBlank() }?.let { ModelSettingNote("实际使用 ${it.provider} / ${it.model}") }
                slot.reasoningEffort?.let { ModelSettingNote("思考 ${reasoningEffortLabel(it)}") }
                TextButton(
                    { state.editTask(slot) },
                    enabled = state.writable,
                    modifier = Modifier.testTag("aux-${slot.task}"),
                ) { Text("设置模型") }
            }
        }
    }
}

private fun AdvancedModelWorkspace.editAuxiliaryOptions(previous: AuxiliaryGlobalConfig) {
    open {
        var retries by remember { mutableStateOf(previous.transientRetries.toString()) }
        var freeOnly by remember { mutableStateOf(previous.freeOnly) }
        var router by remember { mutableStateOf(previous.openrouterModel) }
        var addresses by remember { mutableStateOf(previous.streamOnlyBaseUrls.joinToString("\n")) }
        val count = retries.toIntOrNull()?.takeIf { it in 0..10 }
        val urls = addresses.lines().map(String::trim).filter(String::isNotBlank)
        val valid = urls.all { it in previous.streamOnlyBaseUrls || checkedEndpointOrigin(it) != null }
        ModelEditorPane("辅助任务调用策略", ::close) {
            ModelToggle("只使用免费辅助模型", freeOnly, writable) { freeOnly = it }
            ModelSettingField("临时错误重试次数", retries, writable, number = true) { retries = it }
            if (count == null) ModelFeedback("请输入 0 到 10 的整数。", true)
            ModelSettingField("OpenRouter 模型，可留空", router, writable) { router = it }
            ModelSettingField("只支持流式响应的地址", addresses, writable, multi = true) { addresses = it }
            ModelSettingNote("每行一个地址。不要填写账号或密钥。")
            if (!valid) ModelFeedback("请检查接口地址。", true)
            val next =
                previous.copy(
                    transientRetries = count ?: 0,
                    freeOnly = freeOnly,
                    openrouterModel = router.trim(),
                    streamOnlyBaseUrls = urls,
                )
            ModelSettingActions(this@editAuxiliaryOptions, valid = count != null && valid && next != previous) {
                submit {
                    guard(client.getAuxiliaryGlobalConfig(profile) == previous)
                    client.saveAuxiliaryGlobalConfig(next, profile, baseline = previous)
                    readBack { check(client.getAuxiliaryGlobalConfig(profile) == next) }
                    "已更新辅助任务调用策略。"
                }
            }
        }
    }
}

private data class TaskAssignment(
    val provider: String,
    val model: String,
    val baseUrl: String,
    val effort: String?,
)

private fun AdvancedModelWorkspace.editTask(slot: AuxiliaryTaskSlot) {
    open {
        var provider by remember { mutableStateOf(slot.provider) }
        var model by remember { mutableStateOf(slot.model) }
        var address by remember { mutableStateOf(slot.baseUrl) }
        var effort by remember { mutableStateOf(slot.reasoningEffort) }
        var warning by remember { mutableStateOf<Pair<TaskAssignment, String>?>(null) }
        val previous = TaskAssignment(slot.provider, slot.model, slot.baseUrl, slot.reasoningEffort)
        val next = TaskAssignment(provider.trim(), model.trim(), address.trim(), effort)

        fun save(
            draft: TaskAssignment,
            confirm: Boolean,
        ) {
            submit {
                guard(client.getAuxiliaryModels(profile).tasks.singleOrNull { it.task == slot.task } == slot)
                val result =
                    client.setAuxiliaryModel(
                        slot.task,
                        draft.provider,
                        draft.model,
                        draft.baseUrl,
                        reasoningEffort = draft.effort,
                        includeReasoningEffort = true,
                        confirmExpensiveModel = confirm,
                        profile = profile,
                    )
                if (result is ModelSetOutcome.ConfirmationRequired) {
                    if (confirm) throw ApiException("实例未确认保存。请重新读取。", 409)
                    warning = draft to result.message
                    return@submit null
                }
                auxiliary =
                    readBack {
                        val refreshed = client.getAuxiliaryModels(profile)
                        val target = refreshed.tasks.single { it.reported && it.task == slot.task }
                        check(TaskAssignment(target.provider, target.model, target.baseUrl, target.reasoningEffort) == draft)
                        refreshed
                    }
                "已更新${slot.title()}。"
            }
        }
        val confirm = warning
        ModelEditorPane(slot.title(), {
            if (confirm == null) {
                close()
            } else if (!writing) {
                warning = null
            }
        }) {
            if (confirm != null) {
                Text("${confirm.first.provider} / ${confirm.first.model}", style = MaterialTheme.typography.titleMedium)
                ModelFeedback("请核对数据使用规则和费用。辅助任务可能多次调用此模型。")
                if (confirm.second.isNotBlank()) ModelSettingNote(confirm.second)
                ModelSettingActions(this@editTask, "确认使用") { save(confirm.first, true) }
                TextButton({ warning = null }, enabled = !writing) { Text("返回编辑") }
            } else {
                if (slot.displayHint.isNotBlank()) ModelSettingNote(slot.displayHint)
                slot.inheritFrom?.let { ModelSettingNote("自动选择时跟随 $it。") }
                TextButton({
                    provider = "auto"
                    model = ""
                    address = ""
                    effort = null
                }, enabled = writable) { Text("恢复自动选择") }
                SubModelCatalogPickerButton(
                    catalog = modelCatalog,
                    provider = provider,
                    model = model,
                    enabled = writable,
                    onSelect = { chosenProvider, chosenModel ->
                        provider = chosenProvider
                        model = chosenModel
                    },
                )
                ModelSettingField("服务商 ID", provider, writable) { provider = it }
                ModelSettingField("模型 ID", model, writable) { model = it }
                ModelSettingField("接口地址，可留空", address, writable) { address = it }
                val origin = checkedEndpointOrigin(address)
                val retained =
                    slot.baseUrl.isNotBlank() &&
                        address.isBlank() &&
                        (provider.trim().equals(slot.provider, true) || provider.trim().equals("custom", true))
                if (retained) ModelFeedback("服务商未变时，留空仍会沿用原地址。请核对原地址或改用其他服务商。", true)
                val valid = address.isBlank() || origin != null || slot.baseUrl == address
                if (!valid) ModelFeedback("请检查接口地址，移除账号、密钥和查询参数。", true)
                if (origin?.isHttps == false) ModelSettingNote("此地址使用明文 HTTP。请确认网络可信。")
                ModelEffortChoices(effort, writable) { effort = it }
                if (model.isNotBlank()) ModelSettingNote("保存时，实例可能向服务商或模型目录查询价格。")
                if (next.provider != previous.provider || next.baseUrl != previous.baseUrl) {
                    ModelSettingNote("切换服务地址可能清除旧凭据。后续任务将发送到新服务商，可能产生费用。")
                }
                ModelSettingActions(this@editTask, valid = provider.isNotBlank() && valid && !retained && next != previous) {
                    save(next, false)
                }
            }
        }
    }
}
