package app.hermes.android

import android.content.res.Resources
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal enum class ModelAdvancedTab(
    val label: String,
    val icon: AppIconName,
) {
    PREFERENCES("对话偏好", AppIconName.Settings),
    FALLBACK("备用模型", AppIconName.Branch),
    AUXILIARY("辅助任务", AppIconName.Tool),
    DELEGATION("子代理", AppIconName.Robot),
    MOA("多模型协作", AppIconName.Group),
}

/** One owner per presentation. Section reads can be superseded, submissions cannot.
 * GET /api/model/info and recommended-default may reach providers or update their
 * inventory, so even a pull-to-refresh on the first tab only reads local defaults. */
internal class AdvancedModelWorkspace(
    val client: ModelAdvancedClient,
    val preferences: ModelPreferencesStore,
    val profile: String?,
    private val scope: CoroutineScope,
    initialCatalog: ModelCatalogSnapshot? = null,
    private val resources: (() -> Resources)? = null,
) {
    var modelCatalog by mutableStateOf(initialCatalog)
    var remembered by mutableStateOf(emptyList<ModelRememberedPrefs>())
    var info by mutableStateOf<ModelInfoSnapshot?>(null)
    var suggestion by mutableStateOf<RecommendedDefaultModel?>(null)
    var fallback by mutableStateOf<FallbackConfigSnapshot?>(null)
    var auxiliary by mutableStateOf<AuxiliaryModelsSnapshot?>(null)
    var routing by mutableStateOf<DelegationRoutingSnapshot?>(null)
    var moa by mutableStateOf<MoaConfigSnapshot?>(null)

    private var reading: Job? = null
    private var ticket = 0
    var loading by mutableStateOf(false)
    var writing by mutableStateOf(false)
    var needsReview by mutableStateOf(false)
    var issue by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)
    var editor by mutableStateOf<(@Composable () -> Unit)?>(null)
    var revoked by mutableStateOf(false)
        private set
    val writable get() = !revoked && !loading && !writing && !needsReview

    private fun revokeIfNeeded(error: Exception): Boolean {
        if ((error as? ApiException)?.httpCode !in setOf(401, 403)) return false
        revoked = true
        editor = null
        remembered = emptyList()
        info = null
        suggestion = null
        fallback = null
        auxiliary = null
        routing = null
        moa = null
        issue = "登录或访问权限已变化。请重新打开。"
        notice = null
        needsReview = false
        return true
    }

    fun open(content: @Composable () -> Unit) {
        if (revoked || writing || editor != null) return
        issue = null
        notice = null
        editor = content
    }

    fun close() {
        if (!writing) editor = null
    }

    fun load(tab: ModelAdvancedTab) {
        if (revoked || writing || editor != null) return
        read(local = tab == ModelAdvancedTab.PREFERENCES) {
            when (tab) {
                ModelAdvancedTab.PREFERENCES -> remembered = preferences.listAll()
                ModelAdvancedTab.FALLBACK -> fallback = client.getFallbackConfig(profile)
                ModelAdvancedTab.AUXILIARY -> auxiliary = client.getAuxiliaryModels(profile)
                ModelAdvancedTab.DELEGATION -> routing = client.getDelegationRouting(profile)
                ModelAdvancedTab.MOA -> moa = client.getMoaWorkspace(profile)
            }
        }
    }

    private fun verify(local: Boolean) {
        if (local) client.access?.verifyLocal() else client.access?.verify()
    }

    fun read(
        local: Boolean = false,
        action: suspend () -> Unit,
    ) {
        if (revoked || writing || editor != null) return
        val revision = ++ticket
        reading?.cancel()
        issue = null
        notice = null
        loading = true
        reading =
            scope.launch {
                try {
                    verify(local)
                    action()
                    client.access?.verifyLocal()
                    needsReview = false
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (ticket == revision && !revokeIfNeeded(error)) {
                        needsReview = true
                        issue = providerOperationProblem(error, "读取失败。请重试。", resources?.invoke())
                    }
                } finally {
                    if (ticket == revision) loading = false
                }
            }
    }

    /** Keep the draft when saving fails. The next attempt is always a user's
     * decision. A missing receipt requires re-reading the actual configuration. */
    fun submit(
        local: Boolean = false,
        action: suspend () -> String?,
    ) {
        if (!writable) return
        issue = null
        notice = null
        writing = true
        scope.launch {
            try {
                verify(local)
                val message = action() ?: return@launch
                client.access?.verifyLocal()
                notice = message
                editor = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!revokeIfNeeded(error)) {
                    needsReview = error is ApiException && (error.maybeAccepted || error.httpCode == 409)
                    issue = providerOperationProblem(error, "保存失败。请检查设置。", resources?.invoke())
                }
            } finally {
                writing = false
            }
        }
    }

    // Read-only reconciliation inside an editor. No automatic retry or draft reset.
    fun reconcile(action: suspend () -> String?) {
        if (writing || loading || !needsReview) return
        needsReview = false
        submit(action = action)
    }

    fun guard(condition: Boolean) {
        if (!condition) throw ApiException("配置已变化。请关闭编辑器，刷新后再修改。", 409)
    }

    suspend fun <T> readBack(action: suspend () -> T): T =
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if ((error as? ApiException)?.httpCode in setOf(401, 403)) throw error
            throw ApiException("未确认结果。请重新读取。", 502, maybeAccepted = true)
        }

    fun confirm(
        title: String,
        message: String,
        button: String,
        danger: Boolean = false,
        local: Boolean = false,
        action: suspend () -> String,
    ) {
        open {
            ModelEditorPane(title, ::close) {
                Text(message)
                ModelSettingActions(this@AdvancedModelWorkspace, button, danger = danger, local = local) {
                    submit(local, action)
                }
            }
        }
    }

    suspend fun replaceFallback(
        original: FallbackConfigSnapshot,
        next: FallbackConfigSnapshot,
    ): String {
        guard(client.getFallbackConfig(profile) == original)
        client.saveFallbackConfig(next.fallbackProviders, next.minSwitchResetSeconds, profile, baseline = original)
        fallback = readBack { client.getFallbackConfig(profile).also { check(it == next) } }
        return "已更新备用模型。"
    }

    suspend fun replaceRoutes(
        original: DelegationRoutingSnapshot,
        next: DelegationModelMap,
    ): String {
        guard(original.modelMap.canReplaceRoutes && client.getDelegationRouting(profile).modelMap == original.modelMap)
        val saved = client.saveDelegationModelMap(next.options, next.defaultRoute, profile = profile)
        val expected = next.copy(options = next.options.map { it.copy(originalName = it.name) })
        routing =
            readBack {
                check(saved == expected)
                client.getDelegationRouting(profile).also { check(it.modelMap == expected) }
            }
        return "已更新模型路由。"
    }

    suspend fun replaceBots(
        original: DelegationRoutingSnapshot,
        next: DelegationProfileRoutes,
    ): String {
        val latest = client.getDelegationRouting(profile)
        guard(latest.profileRoutes == original.profileRoutes && latest.availableProfiles == original.availableProfiles)
        val saved = client.saveDelegationProfileRoutes(next.profiles, next.defaultProfile, profile)
        routing =
            readBack {
                check(saved == next)
                client.getDelegationRouting(profile).also { check(it.profileRoutes == next) }
            }
        return "已更新可委派的 Bot。"
    }

    suspend fun replaceMix(
        original: MoaConfigSnapshot,
        next: MoaConfigSnapshot,
    ): String {
        guard(!original.readOnly && client.getMoaWorkspace(profile) == original)
        val saved = client.saveMoaConfig(next, profile)
        moa =
            readBack {
                check(saved == next)
                client.getMoaWorkspace(profile).also { check(it == next) }
            }
        return "已更新多模型协作。"
    }
}

@Composable
internal fun ModelAdvancedSettingsScreen(
    client: ModelAdvancedClient,
    preferencesStore: ModelPreferencesStore,
    profile: String? = null,
    onBack: () -> Unit,
    initialTab: ModelAdvancedTab = ModelAdvancedTab.PREFERENCES,
    modelCatalog: ModelCatalogSnapshot? = null,
) {
    SelfAppControlGuard.ProtectScreen()
    val page = modelPageGate(client.access, "模型与路由", onBack) ?: return
    key(client, preferencesStore, profile) {
        val scope = rememberCoroutineScope()
        val appContext = LocalContext.current.applicationContext
        var active by rememberSaveable(profile, initialTab) { mutableStateOf(initialTab) }
        val state =
            remember {
                AdvancedModelWorkspace(
                    client,
                    preferencesStore,
                    profile,
                    scope,
                    modelCatalog,
                ) { appContext.currentHermesResources() }
            }
        LaunchedEffect(modelCatalog) { state.modelCatalog = modelCatalog }
        val scroll = rememberScrollState()
        LaunchedEffect(active) { state.load(active) }
        val reload = { state.load(active) }
        val canRefresh =
            (page.remote || active == ModelAdvancedTab.PREFERENCES) &&
                !state.writing &&
                !state.revoked &&
                !state.loading
        ProfileSettingsLayout(
            title = "模型与路由",
            onBack = onBack,
            scrollState = scroll,
            refreshing = state.loading,
            onRefresh = if (canRefresh) reload else null,
            action = {
                HermesIconButton(AppIconName.Refresh, "刷新当前设置", reload, enabled = canRefresh)
            },
        ) {
            ModelWorkspaceSections(
                client.access,
                ModelAdvancedTab.entries.map { it.icon to it.label },
                active.ordinal,
                !state.writing && !state.revoked,
            ) { next ->
                if (active.ordinal != next && !state.writing) {
                    active = ModelAdvancedTab.entries[next]
                    state.needsReview = true
                    state.issue = null
                    state.notice = null
                    scope.launch { scroll.scrollTo(0) }
                }
            }
            ModelAccessNotice(client.access, page)
            val missingTabData =
                when (active) {
                    ModelAdvancedTab.PREFERENCES -> false
                    ModelAdvancedTab.FALLBACK -> state.fallback == null
                    ModelAdvancedTab.AUXILIARY -> state.auxiliary == null
                    ModelAdvancedTab.DELEGATION -> state.routing == null
                    ModelAdvancedTab.MOA -> state.moa == null
                }
            if (state.loading && missingTabData) {
                HermesShimmerList(count = 3, lines = 2)
            } else if (state.loading || state.writing) {
                HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))
            }
            state.issue?.let {
                ModelFeedback(it, true)
                if (state.needsReview) {
                    TextButton(onClick = reload, enabled = canRefresh) { Text("重新读取") }
                }
            }
            state.notice?.let { ModelFeedback(it) }
            if (!state.revoked) {
                when (active) {
                    ModelAdvancedTab.PREFERENCES -> ModelDefaults(state, page.remote)
                    ModelAdvancedTab.FALLBACK -> state.fallback?.let { FallbackChain(state, it) }
                    ModelAdvancedTab.AUXILIARY -> state.auxiliary?.let { AuxiliaryTasks(state, it) }
                    ModelAdvancedTab.DELEGATION -> state.routing?.let { DelegationRoutes(state, it) }
                    ModelAdvancedTab.MOA -> state.moa?.let { ModelMixtures(state, it) }
                }
            }
        }
        state.editor?.invoke()
    }
}

@Composable
internal fun SubModelCatalogPickerButton(
    catalog: ModelCatalogSnapshot?,
    provider: String,
    model: String,
    enabled: Boolean,
    label: String = "从模型目录选择",
    onSelect: (providerSlug: String, model: String) -> Unit,
) {
    val hasModels = remember(catalog) { catalog?.providers?.any { it.models.isNotEmpty() } == true }
    if (!hasModels || catalog == null) return
    var pickerOpen by remember { mutableStateOf(false) }
    HermesButton(
        text = label,
        onClick = { pickerOpen = true },
        style = HermesButtonStyle.Tonal,
        enabled = enabled,
        leadingIcon = AppIconName.Search,
        modifier = Modifier.fillMaxWidth(),
    )
    if (pickerOpen) {
        ModelCatalogPickerSheet(
            title = "选择模型",
            catalog = catalog,
            selectedProvider = provider,
            selectedModel = model,
            onSelect = { chosenProvider, chosenModel ->
                onSelect(chosenProvider, chosenModel)
                pickerOpen = false
            },
            onSwitchToManual = { pickerOpen = false },
            onDismiss = { pickerOpen = false },
        )
    }
}

@Composable
internal fun ModelSettingNote(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun ModelSettingActions(
    state: AdvancedModelWorkspace,
    button: String = "保存",
    valid: Boolean = true,
    danger: Boolean = false,
    canRecheck: Boolean = false,
    local: Boolean = false,
    action: () -> Unit,
) {
    val page = modelPageState(state.client.access)
    if (!local) ModelAccessNotice(state.client.access, page)
    if (state.writing) HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))
    state.issue?.let { ModelFeedback(it, true) }
    if (state.needsReview && !canRecheck) ModelSettingNote("请关闭编辑器，刷新后核对。")
    ModelActions {
        HermesButton(
            button,
            action,
            enabled = state.writable && valid && (if (local) page.permission.local else page.remote),
            maxLines = 3,
            style = if (danger) HermesButtonStyle.Danger else HermesButtonStyle.Primary,
        )
        TextButton(onClick = state::close, enabled = !state.writing) { Text("取消") }
    }
}

@Composable
internal fun ModelSettingField(
    label: String,
    value: String,
    editable: Boolean,
    number: Boolean = false,
    multi: Boolean = false,
    change: (String) -> Unit,
) {
    // Avoid clipping a floating label when the field is narrower than its
    // translated name. Announce it once, as part of the field.
    Text(label, Modifier.clearAndSetSemantics { }, style = MaterialTheme.typography.labelLarge)
    OutlinedTextField(
        value = value,
        onValueChange = change,
        enabled = editable,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
        singleLine = !multi,
        minLines = if (multi) 2 else 1,
        keyboardOptions = KeyboardOptions(keyboardType = if (number) KeyboardType.Decimal else KeyboardType.Text),
    )
}

@Composable
internal fun ModelSettingChoices(
    title: String,
    options: List<String>,
    value: String?,
    enabled: Boolean,
    describe: (String) -> String,
    change: (String) -> Unit,
) {
    SettingsSectionHeader(title)
    ModelActions {
        options.forEach { item ->
            ModelRouteChoice(describe(item), value.orEmpty() == item, { change(item) }, enabled)
        }
    }
}

@Composable
internal fun ModelEffortChoices(
    value: String?,
    enabled: Boolean,
    change: (String?) -> Unit,
) {
    val resources = LocalResources.current
    val locale = LocalHermesLocale.current
    ModelSettingChoices(
        "思考等级",
        listOf("") + MODEL_PREF_REASONING_EFFORTS,
        value,
        enabled,
        { if (it.isEmpty()) "跟随默认" else reasoningEffortLabel(it, resources, locale) },
    ) { change(it.ifBlank { null }) }
}

internal fun <T> List<T>.replacingModelAt(
    index: Int,
    value: T,
): List<T> = if (index == size) this + value else toMutableList().apply { this[index] = value }

@Composable
private fun ModelDefaults(
    state: AdvancedModelWorkspace,
    remote: Boolean,
) {
    ModelSettingNote("偏好只保存在本机，按账号和 Bot 分开。切回模型时只应用它支持的选项。当前对话的选择优先。")
    val busy = state.writing || state.loading
    SettingsControlSection("新对话的主模型") {
        state.info?.let { info ->
            if (info.model.isBlank() || info.provider.isBlank()) {
                Text("实例未返回完整的主模型信息。")
            } else {
                Text("${info.provider} / ${info.model}", style = MaterialTheme.typography.titleMedium)
                if (info.effectiveContextLength > 0) Text("上下文上限 ${info.effectiveContextLength} Token")
                val extras =
                    buildList {
                        if (info.capabilities.supportsTools == true) add("工具")
                        if (info.capabilities.supportsVision == true) add("图像")
                        if (info.capabilities.supportsReasoning == true) add("思考")
                    }
                if (extras.isNotEmpty()) ModelSettingNote(extras.joinToString(" · "))
                state.suggestion?.let { suggested ->
                    if (suggested.provider == info.provider.lowercase()) {
                        Text(suggested.model.ifBlank { "服务商未提供推荐模型。" })
                    }
                }
                ModelActions {
                    TextButton(
                        onClick = { state.editPreferences(info.provider, info.model) },
                        enabled = !busy,
                    ) { Text("设置偏好") }
                    TextButton(onClick = {
                        state.read { state.suggestion = state.client.getRecommendedDefault(info.provider, state.profile) }
                    }, enabled = remote && !busy) { Text("查询服务商推荐") }
                }
            }
        }
        ModelSettingNote("查看详情可能连接服务商。查询推荐时，实例可能更新模型目录。")
        HermesButton(
            if (state.info == null) "查看主模型" else "更新详情",
            {
                state.read {
                    state.info = state.client.getModelInfo(state.profile)
                    state.suggestion = null
                }
            },
            enabled = remote && !busy,
            leadingIcon = if (state.info == null) AppIconName.Search else AppIconName.Refresh,
            maxLines = 2,
        )
    }
    SettingsSectionHeader("本机偏好 · ${state.remembered.size}")
    if (state.remembered.isEmpty()) ModelSettingNote("尚未设置偏好。查看主模型后可记住思考等级和速度。")
    state.remembered.forEach { row ->
        SettingsControlSection(row.provider.ifBlank { "未指定服务商" }) {
            Text(row.model, style = MaterialTheme.typography.titleMedium)
            ModelSettingNote(
                listOfNotNull(row.reasoningEffort?.let { "思考 ${reasoningEffortLabel(it)}" }, row.fastMode?.let(::fastModeLabel))
                    .joinToString(" · "),
            )
            ModelActions {
                TextButton(
                    { state.editPreferences(row.provider, row.model) },
                    enabled = !busy && row.provider.isNotBlank(),
                ) { Text("编辑") }
                TextButton(
                    {
                        state.needsReview = false
                        state.confirm("清除偏好", "${row.provider} / ${row.model}\n当前对话的临时选择不变。", "确认清除", true, local = true) {
                            state.guard(state.preferences.get(row.provider, row.model) == row)
                            state.preferences.clearModel(row.provider, row.model)
                            state.remembered = state.preferences.listAll()
                            "已清除本机偏好。"
                        }
                    },
                    enabled = !busy,
                ) { Text("清除") }
            }
        }
    }
}

private fun AdvancedModelWorkspace.editPreferences(
    provider: String,
    model: String,
) {
    if (client.access?.permission?.local == false) return
    needsReview = false
    val initial = preferences.get(provider, model)
    open {
        var effort by remember { mutableStateOf(initial?.reasoningEffort) }
        var tier by remember { mutableStateOf(initial?.fastMode) }
        ModelEditorPane("设置偏好", ::close) {
            Text("$provider / $model")
            ModelSettingNote("切回模型后生效。速度和思考等级可能影响费用。")
            ModelEffortChoices(effort, writable) { effort = it }
            ModelSettingChoices("服务档位", listOf("") + MODEL_PREF_FAST_MODES, tier, writable, ::fastModeLabel) {
                tier = it.ifBlank { null }
            }
            ModelSettingActions(
                this@editPreferences,
                local = true,
                valid = effort != initial?.reasoningEffort || tier != initial?.fastMode,
            ) {
                submit(local = true) {
                    guard(preferences.get(provider, model) == initial)
                    preferences.rememberBoth(provider, model, effort, tier)
                    remembered = preferences.listAll()
                    "已保存本机偏好。"
                }
            }
        }
    }
}
