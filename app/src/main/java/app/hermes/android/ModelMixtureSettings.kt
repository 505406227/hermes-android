package app.hermes.android

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

@Composable
internal fun ModelMixtures(
    state: AdvancedModelWorkspace,
    current: MoaConfigSnapshot,
) {
    ModelSettingNote("多模型协作（MoA）会将任务发给多个参考模型，再由一个模型汇总。每次调用都可能收费。")
    val editable = state.writable && !current.readOnly
    if (current.readOnly) {
        ModelFeedback("预设含受管理的设置、变量或扩展字段。请在实例中核对。", true)
    }
    ModelActions {
        TextButton(onClick = {
            state.read { state.editMoaPrivacy(state.client.getMoaPrivacy(state.profile)) }
        }, enabled = !state.writing && !state.loading) { Text("记录与隐私") }
        TextButton(onClick = { state.editPreset(current, null) }, enabled = editable) { Text("新建预设") }
    }
    if (current.presets.isEmpty()) {
        ModelSettingNote("尚未保存预设。第一个预设将成为默认。")
    } else {
        ModelSettingNote("在对话中选择预设后生效。/moa 使用默认预设。标记预设不会切换当前对话。")
    }
    current.presets.forEach { (name, preset) ->
        val active = current.activePreset == name
        val default = current.defaultPreset == name
        val flags =
            listOfNotNull(
                "默认".takeIf { default },
                "已标记".takeIf { active },
                "已停用".takeIf { !preset.enabled },
            )
        SettingsControlSection((listOf(name) + flags).joinToString(" · ")) {
            Text("汇总 · ${preset.aggregator.provider} / ${preset.aggregator.model}")
            preset.referenceModels.forEachIndexed { i, ref ->
                ModelSettingNote("${i + 1} · ${ref.provider} / ${ref.model}" + if (ref.enabled) "" else " · 停用")
            }
            ModelActions {
                TextButton({ state.editPreset(current, name) }, enabled = editable) { Text("编辑") }
                if (!default) {
                    TextButton(
                        { state.submit { state.replaceMix(current, current.copy(defaultPreset = name)) } },
                        enabled = editable && preset.enabled,
                    ) { Text("设为默认") }
                }
                TextButton(
                    {
                        state.confirm(
                            if (active) "取消标记预设" else "标记协作预设",
                            if (active) "取消“$name”的标记。当前对话不变。" else "在实例中标记“$name”。当前对话不变。",
                            if (active) "取消标记" else "标记",
                        ) { state.replaceMix(current, current.copy(activePreset = if (active) "" else name)) }
                    },
                    enabled = editable && (preset.enabled || active),
                ) { Text(if (active) "取消标记" else "标记") }
                if (!active && !default) {
                    TextButton(
                        {
                            state.confirm("删除预设", "将删除“$name”和它的协作设置。", "删除", true) {
                                state.replaceMix(current, current.copy(presets = current.presets - name))
                            }
                        },
                        enabled = editable,
                    ) { Text("删除") }
                }
            }
        }
    }
}

private fun AdvancedModelWorkspace.editMoaPrivacy(initial: MoaPrivacySettings) {
    open {
        var original by remember { mutableStateOf(initial) }
        var traces by remember { mutableStateOf(initial.saveTraces) }
        var filter by remember { mutableStateOf(initial.privacyFilter) }
        var status by remember { mutableStateOf<String?>(null) }
        val desired = original.copy(saveTraces = traces, privacyFilter = filter)
        ModelEditorPane("记录与隐私", ::close) {
            ModelToggle("在实例保存协作记录", traces, writable) { traces = it }
            ModelSettingNote("记录可能包含请求和模型回复。关闭后，已有记录仍保留。")
            if (original.traceDir.isNotBlank()) ModelSettingNote("实例使用自定义目录。保存不会更换目录。")
            ModelSettingChoices("参考回复中的敏感信息", listOf("", "display", "full"), filter, writable, {
                when (it) {
                    "display" -> "隐藏显示和记录中的信息"
                    "full" -> "也从汇总模型的输入中隐藏"
                    else -> "不额外隐藏"
                }
            }) { filter = it }
            ModelSettingNote("只过滤可识别的内容。原始请求仍会传给参考模型。")
            status?.let { ModelFeedback(it) }
            if (needsReview) {
                TextButton(onClick = {
                    reconcile {
                        val actual = readBack { client.getMoaPrivacy(profile) }
                        if (actual == desired) {
                            "已核对记录与隐私设置。"
                        } else {
                            val previous = original
                            original = actual
                            // Rebase only the fields the user did not change.
                            if (traces == previous.saveTraces) traces = actual.saveTraces
                            if (filter == previous.privacyFilter) filter = actual.privacyFilter
                            status = "实例设置与草稿不同。已保留改动，请核对后再保存。"
                            null
                        }
                    }
                }, enabled = !writing) { Text("核对实例设置") }
            }
            ModelSettingActions(this@editMoaPrivacy, valid = original != desired, canRecheck = true) {
                submit {
                    client.saveMoaPrivacy(original, desired, profile)
                    "已核对记录与隐私设置。"
                }
            }
        }
    }
}

private fun AdvancedModelWorkspace.editPreset(
    current: MoaConfigSnapshot,
    id: String?,
) {
    val initial =
        id?.let { current.presets[it] } ?: MoaPresetConfig(
            listOf(MoaModelSlotConfig("", "")),
            MoaModelSlotConfig("", ""),
            fanout = "user_turn",
        )
    open {
        var name by remember { mutableStateOf(id.orEmpty()) }
        var enabled by remember { mutableStateOf(initial.enabled) }
        var refs by remember { mutableStateOf(initial.referenceModels) }
        var aggregator by remember { mutableStateOf(initial.aggregator) }
        var timeout by remember { mutableStateOf(initial.referenceTimeout?.toString().orEmpty()) }
        var refTemp by remember { mutableStateOf(initial.referenceTemperature?.toString().orEmpty()) }
        var aggTemp by remember { mutableStateOf(initial.aggregatorTemperature?.toString().orEmpty()) }
        var policy by remember { mutableStateOf(initial.degradedReferencePolicy) }
        var cadence by remember {
            mutableStateOf(
                initial.fanout
                    .orEmpty()
                    .substringBefore(':')
                    .ifEmpty { "user_turn" },
            )
        }
        var step by remember { mutableStateOf(initial.fanout.orEmpty().substringAfter(':', "2")) }
        var advanced by remember { mutableStateOf(false) }
        val editing = writable
        ModelEditorPane(if (id == null) "新建协作预设" else "编辑 $id", ::close) {
            if (id == null) ModelSettingField("预设名称", name, editing) { name = it }
            val duplicate = id == null && name.trim() in current.presets
            if (duplicate) ModelFeedback("名称已占用。请换一个名称。", true)
            ModelToggle("启用此预设", enabled, editing) { enabled = it }
            refs.forEachIndexed { index, item ->
                SettingsSectionHeader("参考模型 ${index + 1}")
                ModelToggle("参与协作", item.enabled, editing) {
                    refs = refs.replacingModelAt(index, item.copy(enabled = it))
                }
                ModelSlotEditor(item, modelCatalog, editing) { refs = refs.replacingModelAt(index, it) }
                if (refs.size > 1) {
                    TextButton({ refs = refs.filterIndexed { i, _ -> i != index } }, enabled = editing) {
                        Text("移除参考模型 ${index + 1}")
                    }
                }
            }
            TextButton({ refs = refs + MoaModelSlotConfig("", "") }, enabled = editing) { Text("添加参考模型") }
            SettingsSectionHeader("汇总模型")
            ModelSlotEditor(aggregator, modelCatalog, editing) { aggregator = it }
            TextButton({ advanced = !advanced }) { Text(if (advanced) "收起调用选项" else "调用选项") }

            fun validNumber(text: String) = text.isBlank() || text.toDoubleOrNull()?.isFinite() == true
            val validNumbers =
                validNumber(refTemp) &&
                    validNumber(aggTemp) &&
                    validNumber(timeout) &&
                    (timeout.isBlank() || (timeout.toDoubleOrNull() ?: 0.0) > 0)
            val validCadence = cadence != "every_n" || (step.toIntOrNull() ?: 0) >= 2
            if (advanced) {
                ModelSettingField("参考模型温度", refTemp, editing, number = true) { refTemp = it }
                ModelSettingField("汇总模型温度", aggTemp, editing, number = true) { aggTemp = it }
                ModelSettingField("等待参考回复的秒数", timeout, editing, number = true) { timeout = it }
                ModelSettingNote("留空使用默认值。")
                ModelSettingChoices(
                    "参考回复不完整时",
                    listOf("loud", "silent"),
                    policy,
                    editing,
                    { if (it == "loud") "提示缺失" else "静默继续" },
                ) { policy = it }
                ModelSettingChoices(
                    "向参考模型提问",
                    listOf("user_turn", "per_iteration", "every_n"),
                    cadence,
                    editing,
                    {
                        when (it) {
                            "user_turn" -> "每条消息一次"
                            "per_iteration" -> "每步一次"
                            else -> "间隔多步"
                        }
                    },
                ) { cadence = it }
                if (cadence == "every_n") ModelSettingField("间隔步数", step, editing, number = true) { step = it }
                if (cadence != "user_turn") ModelSettingNote("一次任务可能多次调用所有参考模型，增加费用。")
            }
            if (!validNumbers) ModelFeedback("请检查温度和超时设置。等待秒数须大于 0。", true)
            if (!validCadence) ModelFeedback("间隔步数须为 2 或以上的整数。", true)
            val complete = refs.isNotEmpty() && (refs + aggregator).all { it.provider.isNotBlank() && it.model.isNotBlank() }
            val recursive = (refs + aggregator).any { it.provider.trim().equals("moa", true) }
            if (!complete) ModelSettingNote("请为每个模型填写服务商和模型 ID。")
            if (recursive) ModelFeedback("预设中的模型不能再使用多模型协作。", true)

            fun clean(row: MoaModelSlotConfig) = row.copy(provider = row.provider.trim(), model = row.model.trim())
            val next =
                initial.copy(
                    referenceModels = refs.map(::clean),
                    aggregator = clean(aggregator),
                    referenceTemperature = refTemp.toDoubleOrNull(),
                    aggregatorTemperature = aggTemp.toDoubleOrNull(),
                    referenceTimeout = timeout.toDoubleOrNull(),
                    degradedReferencePolicy = policy,
                    enabled = enabled,
                    fanout = if (cadence == "every_n") "every_n:${step.toIntOrNull()}" else cadence,
                )
            ModelSettingActions(
                this@editPreset,
                valid =
                    name.isNotBlank() &&
                        complete &&
                        !recursive &&
                        !duplicate &&
                        validNumbers &&
                        validCadence &&
                        (id == null || initial != next),
            ) {
                val updated =
                    current.copy(
                        presets = current.presets + (name.trim() to next),
                        defaultPreset = if (current.presets.isEmpty()) name.trim() else current.defaultPreset,
                    )
                submit { replaceMix(current, updated) }
            }
        }
    }
}

@Composable
private fun ModelSlotEditor(
    slot: MoaModelSlotConfig,
    catalog: ModelCatalogSnapshot?,
    enabled: Boolean,
    change: (MoaModelSlotConfig) -> Unit,
) {
    var showEffort by remember(slot.provider, slot.model) { mutableStateOf(false) }
    SubModelCatalogPickerButton(
        catalog = catalog,
        provider = slot.provider,
        model = slot.model,
        enabled = enabled,
        onSelect = { chosenProvider, chosenModel ->
            change(slot.copy(provider = chosenProvider, model = chosenModel))
        },
    )
    ModelSettingField("服务商 ID", slot.provider, enabled) { change(slot.copy(provider = it)) }
    ModelSettingField("模型 ID", slot.model, enabled) { change(slot.copy(model = it)) }
    val effortLabel = slot.reasoningEffort?.let { reasoningEffortLabel(it) } ?: "默认"
    TextButton({ showEffort = !showEffort }) {
        Text("思考等级 · $effortLabel")
    }
    if (showEffort) ModelEffortChoices(slot.reasoningEffort, enabled) { change(slot.copy(reasoningEffort = it)) }
}
