package app.hermes.android

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import app.hermes.android.gateway.Provider

@Composable
internal fun DelegationRoutes(
    state: AdvancedModelWorkspace,
    current: DelegationRoutingSnapshot,
) {
    var section by rememberSaveable { mutableStateOf(0) }
    val backends = current.backends
    current.blockedReason?.let {
        ModelFeedback("当前委派不可用。请切换到可用方式。\n$it", true)
    }
    SettingsControlSection("委派方式 · ${backendName(current.configured)}") {
        ModelActions {
            listOf("方式", "模型路由", "可用 Bot").forEachIndexed { index, title ->
                ModelRouteChoice(title, section == index, { section = index }, !state.writing)
            }
        }
    }
    when (section) {
        0 -> {
            if (backends.isEmpty()) ModelSettingNote("实例未列出委派方式。请核对版本与权限。")
            backends.forEach { backend ->
                SettingsControlSection(backendName(backend.name)) {
                    if (backend.description.isNotBlank()) ModelSettingNote(sanitizeFreeTextHostPaths(backend.description))
                    val active = current.configured == backend.name
                    if (!backend.available) ModelFeedback(backend.reason ?: "实例未启用此方式。", true)
                    if (active) {
                        Text("当前方式", color = MaterialTheme.colorScheme.primary)
                    } else {
                        TextButton(
                            {
                                state.confirm(
                                    "更换委派方式",
                                    "后续子任务将按“${backendName(backend.name)}”分配，可能使用其他模型和凭据。",
                                    "确认切换",
                                ) {
                                    val latest = state.client.getDelegationRouting(state.profile)
                                    state.guard(latest.configured == current.configured && latest.backends.contains(backend))
                                    state.client.selectDelegationBackend(backend.name, state.profile)
                                    state.routing =
                                        state.readBack {
                                            state.client.getDelegationRouting(state.profile).also { check(it.configured == backend.name) }
                                        }
                                    "已切换委派方式。"
                                }
                            },
                            enabled = state.writable && backend.available,
                        ) { Text("使用此方式") }
                    }
                }
            }
        }
        1 -> NamedRoutes(state, current)
        else -> DelegatedBots(state, current)
    }
}

private fun backendName(name: String): String =
    when (name) {
        "default" -> "默认"
        "model_map" -> "按模型分配"
        "profile_routes" -> "按 Bot 分配"
        else -> name
    }

@Composable
private fun NamedRoutes(
    state: AdvancedModelWorkspace,
    current: DelegationRoutingSnapshot,
) {
    val map = current.modelMap
    val routes = map.options
    val editable = state.writable && map.canReplaceRoutes
    if (!map.canReplaceRoutes) {
        ModelFeedback("路由中的附加设置含密钥或掩码。请先在实例中改用环境变量引用。", true)
    }
    if (current.configured != "model_map") ModelSettingNote("保存路由后，仍需在“方式”中选择按模型分配。")
    HermesButton("添加模型路由", { state.editRoute(current, routes.size) }, enabled = editable, maxLines = 2)
    if (routes.isEmpty()) ModelSettingNote("为不同任务指定模型。用途说明会交给 Agent，帮助它选择路由。")
    val effortResources = androidx.compose.ui.platform.LocalResources.current
    val effortLocale = LocalHermesLocale.current
    routes.forEachIndexed { index, route ->
        val selected = route.name == map.defaultRoute
        SettingsControlSection(route.name + if (selected) " · 默认" else "") {
            Text(listOf(route.provider, route.model).filter(String::isNotEmpty).joinToString(" / "))
            ModelSettingNote(sanitizeFreeTextHostPaths(route.description))
            val details =
                listOfNotNull(
                    route.reasoningEffort?.let { reasoningEffortLabel(it, effortResources, effortLocale) },
                    route.serviceTier?.let(::fastModeLabel),
                    route.fallbackProviders.size
                        .takeIf { it > 0 }
                        ?.let { "$it 个备用模型" },
                )
            if (details.isNotEmpty()) ModelSettingNote(details.joinToString(" · "))
            ModelActions {
                TextButton(
                    {
                        val next = map.copy(defaultRoute = if (selected) null else route.name)
                        state.submit { state.replaceRoutes(current, next) }
                    },
                    enabled = editable,
                ) { Text(if (selected) "取消默认" else "设为默认") }
                TextButton({ state.editRoute(current, index) }, enabled = editable) { Text("编辑") }
                TextButton(
                    {
                        state.confirm(
                            "删除模型路由",
                            "将移除“${route.name}”和它的专用配置。后续任务不能再选它。",
                            "删除",
                            true,
                        ) {
                            val next =
                                map.copy(
                                    options = routes.filterIndexed { i, _ -> i != index },
                                    defaultRoute = map.defaultRoute?.takeUnless { selected },
                                )
                            state.replaceRoutes(current, next)
                        }
                    },
                    enabled = editable,
                ) { Text("删除") }
            }
        }
    }
}

private fun AdvancedModelWorkspace.editRoute(
    current: DelegationRoutingSnapshot,
    index: Int,
) {
    val map = current.modelMap
    val original = map.options.getOrNull(index)
    val base = original ?: DelegationModelRoute("", "", "", "")
    open {
        var name by remember { mutableStateOf(base.name) }
        var purpose by remember { mutableStateOf(base.description) }
        var provider by remember { mutableStateOf(base.provider) }
        var model by remember { mutableStateOf(base.model) }
        var address by remember { mutableStateOf(base.baseUrl) }
        var mode by remember { mutableStateOf(base.apiMode) }
        var effort by remember { mutableStateOf(base.reasoningEffort) }
        var tier by remember { mutableStateOf(base.serviceTier) }
        val duplicate = map.options.withIndex().any { it.index != index && it.value.name == name.trim() }
        val canRetarget = writable && base.apiKeyPreview == null && base.preserved == null
        val origin = checkedEndpointOrigin(address)
        val validAddress = address.isBlank() || origin != null || base.baseUrl == address
        val next =
            base.copy(
                name = name.trim(),
                description = purpose.trim(),
                provider = provider.trim(),
                model = model.trim(),
                baseUrl = address.trim(),
                apiMode = mode,
                reasoningEffort = effort,
                serviceTier = tier,
            )
        ModelEditorPane(if (original == null) "添加模型路由" else "编辑模型路由", ::close) {
            ModelSettingField("路由名称", name, writable) { name = it }
            if (duplicate) ModelFeedback("名称已占用。请换一个名称。", true)
            ModelSettingField("适合哪些任务", purpose, writable, multi = true) { purpose = it }
            ModelSettingNote("Agent 会根据这段说明分配任务。")
            if (!canRetarget && !writing) ModelSettingNote("此路由含凭据或扩展选项。要更换服务，请新建路由。")
            SubModelCatalogPickerButton(
                catalog = modelCatalog,
                provider = provider,
                model = model,
                enabled = canRetarget,
                onSelect = { chosenProvider, chosenModel ->
                    provider = chosenProvider
                    model = chosenModel
                },
            )
            ModelSettingField("服务商 ID", provider, canRetarget) { provider = it }
            ModelSettingField("模型 ID", model, writable) { model = it }
            ModelSettingField("接口地址，可留空", address, canRetarget) { address = it }
            if (provider.isBlank() && address.isBlank()) ModelSettingNote("请填写服务商或接口地址。")
            if (!validAddress) ModelFeedback("请检查接口地址，移除账号、密钥和查询参数。", true)
            if (origin?.isHttps == false) ModelSettingNote("此地址使用明文 HTTP。请确认网络可信。")
            ModelSettingChoices("协议", listOf("") + Provider.VALID_API_MODES, mode, canRetarget, ::providerModeLabel) { mode = it }
            ModelEffortChoices(effort, writable) { effort = it }
            ModelSettingChoices("服务档位", listOf("") + DELEGATION_STATIC_SERVICE_TIERS, tier, writable, ::fastModeLabel) {
                tier = it.ifBlank { null }
            }
            if (base.fallbackProviders.isNotEmpty()) {
                SettingsSectionHeader("保留的备用模型")
                base.fallbackProviders.forEach { Text("${it.provider} / ${it.model}") }
            }
            ModelSettingNote("子任务内容将交给所选模型，服务商可能收费。")
            val valid =
                name.isNotBlank() &&
                    !duplicate &&
                    purpose.isNotBlank() &&
                    model.isNotBlank() &&
                    (provider.isNotBlank() || address.isNotBlank()) &&
                    validAddress
            ModelSettingActions(this@editRoute, valid = next != original && valid) {
                val default = if (original != null && original.name == map.defaultRoute) next.name else map.defaultRoute
                submit { replaceRoutes(current, map.copy(options = map.options.replacingModelAt(index, next), defaultRoute = default)) }
            }
        }
    }
}

@Composable
private fun DelegatedBots(
    state: AdvancedModelWorkspace,
    current: DelegationRoutingSnapshot,
) {
    val group = current.profileRoutes
    val names = (current.availableProfiles + group.profiles.map { it.name }).distinct()
    ModelSettingNote("委派会将任务内容交给目标 Bot，并使用它的权限和配置。")
    if (current.configured != "profile_routes") ModelSettingNote("保存后，请在“方式”中选择按 Bot 分配。")
    if (names.isEmpty()) ModelSettingNote("实例未返回可分配的 Bot。请先创建或检查权限。")
    names.forEach { name ->
        val entry = group.profiles.singleOrNull { it.name == name }
        val selected = name == group.defaultProfile
        val known = name in current.availableProfiles
        SettingsControlSection(name + if (selected) " · 默认" else "") {
            if (!known) ModelFeedback("此 Bot 已不在可用列表。", true)
            if (!entry?.description.isNullOrBlank()) ModelSettingNote(sanitizeFreeTextHostPaths(entry!!.description))
            ModelToggle("允许委派给 $name", entry != null, state.writable && (known || entry != null)) { allow ->
                val next = if (allow) group.profiles + DelegationProfileRoute(name) else group.profiles.filter { it.name != name }
                val updated = group.copy(profiles = next, defaultProfile = group.defaultProfile?.takeUnless { !allow && selected })
                state.confirm(
                    if (allow) "允许委派" else "移除委派",
                    if (allow) "Agent 可以将子任务交给 $name，并使用它的工具与权限。" else "后续子任务将不再分配给 $name。",
                    if (allow) "允许" else "移除",
                    !allow,
                ) { state.replaceBots(current, updated) }
            }
            if (entry != null && known) {
                ModelActions {
                    TextButton(
                        {
                            state.submit { state.replaceBots(current, group.copy(defaultProfile = if (selected) null else name)) }
                        },
                        enabled = state.writable,
                    ) { Text(if (selected) "取消默认" else "设为默认") }
                    TextButton(
                        {
                            state.open {
                                var text by remember { mutableStateOf(entry.description) }
                                ModelEditorPane("委派给 $name", state::close) {
                                    ModelSettingField("适合哪些任务", text, state.writable, multi = true) { text = it }
                                    ModelSettingActions(state, valid = text.trim() != entry.description) {
                                        val next = group.profiles.map { if (it.name == name) it.copy(description = text.trim()) else it }
                                        state.submit { state.replaceBots(current, group.copy(profiles = next)) }
                                    }
                                }
                            }
                        },
                        enabled = state.writable,
                    ) { Text("编辑用途") }
                }
            }
        }
    }
}
