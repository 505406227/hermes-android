package app.hermes.android

import androidx.compose.runtime.Immutable
import app.hermes.android.gateway.Provider
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit

private const val MAX_MODEL_ADV_HTTP_BYTES: Long = 1024L * 1024L
internal const val AUX_RESET_ALL_TASK = "__reset__"

internal val DELEGATION_STATIC_SERVICE_TIERS: Set<String> = setOf("normal", "fast", "ultrafast")
internal val MOA_DEGRADED_POLICIES: Set<String> = setOf("loud", "silent")
internal val MOA_PRIVACY_FILTERS: Set<String> = setOf("", "display", "full")

internal fun normalizeAdvancedReasoningEffort(raw: String?): String? {
    val clean = raw?.trim()?.lowercase() ?: return null
    if (clean.isEmpty()) return null
    val normalized = if (clean == "off") "none" else clean
    return normalized.takeIf { it in sessionReasoningEfforts }
}

@Immutable
internal data class AuxiliarySlotDescriptor(
    val key: String,
    val title: String,
    val description: String,
)

/** Exact 11 canonical built-in auxiliary task slots from upstream `web_server_config.py::_AUX_TASK_SLOTS`. */
internal val BUILTIN_AUXILIARY_SLOTS: List<AuxiliarySlotDescriptor> =
    listOf(
        AuxiliarySlotDescriptor("vision", "视觉理解 (vision)", "图片与截图解析辅助模型"),
        AuxiliarySlotDescriptor("compression", "上下文压缩 (compression)", "长会话自动摘要与上下文压缩"),
        AuxiliarySlotDescriptor("approval", "智能审批 (approval)", "危险命令与工具调用风险评估"),
        AuxiliarySlotDescriptor("mcp", "MCP 工具辅助 (mcp)", "MCP 工具调用与大输出整理"),
        AuxiliarySlotDescriptor("title_generation", "会话标题生成 (title_generation)", "自动生成与更新会话标题"),
        AuxiliarySlotDescriptor("review", "独立审查 (review)", "代码变更与回复质量审查"),
        AuxiliarySlotDescriptor("voice_chat", "语音对话 (voice_chat)", "实时语音交互与低延迟对话"),
        AuxiliarySlotDescriptor("triage_specifier", "看板分诊规格 (triage_specifier)", "看板任务分诊与需求细化"),
        AuxiliarySlotDescriptor("kanban_decomposer", "看板任务拆解 (kanban_decomposer)", "复杂看板任务拆分为子步骤"),
        AuxiliarySlotDescriptor("profile_describer", "Bot 简介生成 (profile_describer)", "自动总结 Bot 角色说明"),
        AuxiliarySlotDescriptor("curator", "技能与记忆整理 (curator)", "自动归档、精炼技能与记忆"),
    )

private val builtinAuxByKey: Map<String, AuxiliarySlotDescriptor> =
    BUILTIN_AUXILIARY_SLOTS.associateBy { it.key }

@Immutable
internal data class ModelCapabilitiesInfo(
    val supportsTools: Boolean? = null,
    val supportsVision: Boolean? = null,
    val supportsReasoning: Boolean? = null,
    val contextWindow: Long? = null,
    val maxOutputTokens: Long? = null,
    val modelFamily: String = "",
)

@Immutable
internal data class ModelInfoSnapshot(
    val model: String,
    val provider: String,
    val autoContextLength: Long = 0L,
    val configContextLength: Long = 0L,
    val effectiveContextLength: Long = 0L,
    val capabilities: ModelCapabilitiesInfo = ModelCapabilitiesInfo(),
)

@Immutable
internal data class RecommendedDefaultModel(
    val provider: String,
    val model: String,
    val freeTier: Boolean? = null,
)

// GET /api/config interpolates variables by default. The server preserves
// unnamed rows by position, so reordering that expanded view could write a
// resolved secret back as a literal. Only raw, portable references may move.
private val routeVariable = Regex("""^\$\{[A-Za-z_][A-Za-z0-9_]*\}$""")
private val credentialField =
    Regex(
        """(?:^|_)(?:api_?key|key|password|authorization|secret|token|cookie|credential|credentials)$""",
        RegexOption.IGNORE_CASE,
    )

private fun containsPrivateRouteValue(
    value: Any?,
    field: String = "",
    depth: Int = 0,
): Boolean {
    if (depth > 24) return true
    if (value == null || value == JSONObject.NULL) return false
    if (value is String) {
        if (value.isBlank() || routeVariable.matches(value)) return false
        if (isRedactedSecretPreview(value)) return true
        if (field.equals("base_url", true) || field.equals("url", true)) {
            if (checkedEndpointOrigin(value) == null && !Regex("process://[A-Za-z0-9._-]+").matches(value)) return true
        }
    }
    if (credentialField.containsMatchIn(field.replace('-', '_'))) return true
    if (value is JSONObject) {
        for (name in value.keys()) {
            if (containsPrivateRouteValue(value.opt(name), name, depth + 1)) return true
        }
    }
    if (value is JSONArray) {
        for (index in 0 until value.length()) {
            if (containsPrivateRouteValue(value.opt(index), "", depth + 1)) return true
        }
    }
    return false
}

/** Upstream replaces route arrays, including backend-defined options and nested
 * fallback rows. Keep unedited entries private and tied to their original origin. */
internal class PreservedRouteFields private constructor(
    private val encoded: String,
    private val provider: String,
    private val baseUrl: String,
    private val apiMode: String,
    val readOnly: Boolean,
) {
    fun accepts(
        nextProvider: String,
        nextUrl: String,
        nextMode: String,
    ) = nextProvider.trim() == provider && nextUrl.trim() == baseUrl && nextMode.trim() == apiMode

    fun applyTo(row: JSONObject) {
        if (readOnly) protectedModelRoutes()
        if (!accepts(row.nativeText("provider"), row.nativeText("base_url"), row.nativeText("api_mode"))) {
            throw ApiException("此路由含已有凭据或扩展选项。请新建路由后再切换。", 400)
        }
        val extra = JSONObject(encoded)
        for (key in extra.keys()) row.put(key, extra.get(key))
    }

    override fun toString() = "PreservedRouteFields"

    override fun equals(other: Any?) =
        other is PreservedRouteFields &&
            other.encoded == encoded &&
            readOnly == other.readOnly &&
            other.accepts(provider, baseUrl, apiMode)

    override fun hashCode() = encoded.hashCode()

    companion object {
        fun from(
            row: JSONObject,
            handled: Set<String>,
            bind: Boolean = false,
        ): PreservedRouteFields? {
            val extra = JSONObject()
            for (key in row.keys().asSequence().sorted()) if (key !in handled) extra.put(key, row.get(key))
            if (!bind && extra.length() == 0) return null
            // A literal, ambiguous preview or nested secret in an extension
            // cannot round-trip safely through a whole-array replacement.
            val locked = containsPrivateRouteValue(extra)
            return PreservedRouteFields(
                if (locked) "{}" else extra.toString(),
                row.nativeText("provider").trim(),
                row.nativeText("base_url").trim(),
                row.nativeText("api_mode").trim(),
                locked,
            )
        }
    }
}

private fun protectedModelRoutes(): Nothing = throw ApiException("路由含密钥或掩码。请先在实例中改用环境变量引用。", 400)

private fun malformedModelSettings(): Nothing = throw ApiException("模型配置不完整。请检查实例版本后重新读取。", 422)

private fun unconfirmedModelWrite(): Nothing = throw ApiException("未确认保存结果。请刷新后核对。", 502, maybeAccepted = true)

private fun JSONObject.requireApplied(): JSONObject {
    if (opt("ok") != true) unconfirmedModelWrite()
    return this
}

@Immutable
internal data class FallbackProviderEntry(
    val provider: String,
    val model: String,
    val baseUrl: String = "",
    val keyEnv: String = "",
    val apiMode: String = "",
    val preserved: PreservedRouteFields? = null,
)

@Immutable
internal data class FallbackConfigSnapshot(
    val fallbackProviders: List<FallbackProviderEntry> = emptyList(),
    val minSwitchResetSeconds: Double = 0.0,
) {
    val canReplaceRoutes: Boolean get() = fallbackProviders.none { it.preserved?.readOnly == true }
}

@Immutable
internal data class AuxiliaryEffectiveRoute(
    val provider: String,
    val model: String,
    val baseUrl: String = "",
)

@Immutable
internal data class AuxiliaryTaskSlot(
    val task: String,
    val provider: String = "auto",
    val model: String = "",
    val baseUrl: String = "",
    val reasoningEffort: String? = null,
    val localEndpoint: Boolean = false,
    val isPluginSlot: Boolean = false,
    val reported: Boolean = true,
    val label: String = "",
    val hint: String = "",
    val plugin: String = "",
    val inheritFrom: String? = null,
    val effective: AuxiliaryEffectiveRoute? = null,
) {
    val displayTitle: String
        get() = label.ifBlank { builtinAuxByKey[task]?.title ?: task }

    val displayHint: String
        get() = hint.ifBlank { builtinAuxByKey[task]?.description.orEmpty() }
}

@Immutable
internal data class AuxiliaryModelsSnapshot(
    val tasks: List<AuxiliaryTaskSlot>,
    val mainProvider: String = "",
    val mainModel: String = "",
)

@Immutable
internal data class AuxiliaryGlobalConfig(
    val transientRetries: Int = 2,
    val freeOnly: Boolean = false,
    val openrouterModel: String = "",
    val streamOnlyBaseUrls: List<String> = emptyList(),
)

internal sealed interface ModelSetOutcome {
    data class Applied(
        val scope: String,
        val provider: String,
        val model: String,
        val task: String = "",
    ) : ModelSetOutcome

    data class ConfirmationRequired(
        val scope: String,
        val provider: String,
        val model: String,
        val message: String,
    ) : ModelSetOutcome
}

@Immutable
internal data class DelegationBackendInfo(
    val name: String,
    val description: String = "",
    val available: Boolean = true,
    val builtin: Boolean = false,
    val reason: String? = null,
    val routeKeys: List<String> = emptyList(),
)

@Immutable
internal data class DelegationModelRoute(
    val name: String,
    val description: String,
    val provider: String,
    val model: String,
    val baseUrl: String = "",
    val apiMode: String = "",
    val reasoningEffort: String? = null,
    val serviceTier: String? = null,
    val fallbackProviders: List<FallbackProviderEntry> = emptyList(),
    val apiKeyPreview: String? = null,
    val originalName: String? = null,
    val preserved: PreservedRouteFields? = null,
)

@Immutable
internal data class DelegationModelMap(
    val options: List<DelegationModelRoute> = emptyList(),
    val defaultRoute: String? = null,
) {
    val canReplaceRoutes: Boolean get() =
        options.none { route ->
            route.preserved?.readOnly == true || route.fallbackProviders.any { it.preserved?.readOnly == true }
        }
}

@Immutable
internal data class DelegationProfileRoute(
    val name: String,
    val description: String = "",
)

@Immutable
internal data class DelegationProfileRoutes(
    val profiles: List<DelegationProfileRoute> = emptyList(),
    val defaultProfile: String? = null,
)

@Immutable
internal data class DelegationRoutingSnapshot(
    val configured: String = "default",
    val blockedReason: String? = null,
    val backends: List<DelegationBackendInfo> = emptyList(),
    val modelMap: DelegationModelMap = DelegationModelMap(),
    val profileRoutes: DelegationProfileRoutes = DelegationProfileRoutes(),
    val availableProfiles: List<String> = emptyList(),
)

@Immutable
internal data class MoaModelSlotConfig(
    val provider: String,
    val model: String,
    val reasoningEffort: String? = null,
    val enabled: Boolean = true,
)

@Immutable
internal data class MoaPresetConfig(
    val referenceModels: List<MoaModelSlotConfig>,
    val aggregator: MoaModelSlotConfig,
    val referenceTemperature: Double? = null,
    val aggregatorTemperature: Double? = null,
    val referenceTimeout: Double? = null,
    val degradedReferencePolicy: String = "loud",
    val fanout: String? = null,
    val enabled: Boolean = true,
)

@Immutable
internal data class MoaConfigSnapshot(
    val defaultPreset: String = "default",
    val activePreset: String = "",
    val presets: Map<String, MoaPresetConfig> = emptyMap(),
    val readOnly: Boolean = false,
)

@Immutable
internal data class MoaPrivacySettings(
    val saveTraces: Boolean,
    val traceDir: String,
    val privacyFilter: String,
) {
    override fun toString() = "MoaPrivacySettings"
}

/**
 * Section D Advanced Model REST client implementing upstream v1.0.8 endpoints:
 * - `GET /api/model/info`, `GET /api/model/recommended-default`, `POST /api/model/set`
 * - `GET/PUT /api/config` (`fallback_providers[]`, `fallback.min_switch_reset_seconds`, `auxiliary` global knobs)
 * - `GET /api/model/auxiliary` (all 11 canonical built-in slots + plugin-registered slots)
 * - `GET /api/delegation/routing`, `PUT /api/delegation/backend`, `PUT /api/delegation/backends/model_map`,
 *   `PUT /api/delegation/backends/profile_routes`
 * - `GET/PUT /api/model/moa`
 */
internal class ModelAdvancedClient(
    private val origin: HttpUrl,
    client: OkHttpClient,
    internal val access: ModelWorkspaceAccess? = null,
    private val currentProfile: () -> String? = { null },
) {
    init {
        require(origin.isHttps && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val http =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()

    suspend fun getModelInfo(profile: String? = currentProfile()): ModelInfoSnapshot {
        val url = buildUrl("/api/model/info", profile)
        val obj = executeJsonObject(url, method = "GET")
        val capsObj = obj.optJSONObject("capabilities") ?: JSONObject()
        return ModelInfoSnapshot(
            model = obj.nativeText("model"),
            provider = obj.nativeText("provider"),
            autoContextLength = obj.nativeInteger("auto_context_length") ?: 0L,
            configContextLength = obj.nativeInteger("config_context_length") ?: 0L,
            effectiveContextLength = obj.nativeInteger("effective_context_length") ?: 0L,
            capabilities =
                ModelCapabilitiesInfo(
                    supportsTools = capsObj.nullableBoolean("supports_tools"),
                    supportsVision = capsObj.nullableBoolean("supports_vision"),
                    supportsReasoning = capsObj.nullableBoolean("supports_reasoning"),
                    contextWindow = capsObj.nativeInteger("context_window"),
                    maxOutputTokens = capsObj.nativeInteger("max_output_tokens"),
                    modelFamily = capsObj.nativeText("model_family"),
                ),
        )
    }

    suspend fun getRecommendedDefault(
        provider: String,
        profile: String? = currentProfile(),
    ): RecommendedDefaultModel {
        val url =
            buildUrlBuilder("/api/model/recommended-default", profile)
                .addQueryParameter("provider", provider.trim().lowercase())
                .build()
        val obj = executeJsonObject(url, method = "GET")
        return RecommendedDefaultModel(
            provider = obj.nativeText("provider").ifBlank { provider.trim().lowercase() },
            model = obj.nativeText("model"),
            freeTier = obj.nullableBoolean("free_tier"),
        )
    }

    private suspend fun rawSettings(profile: String?): JSONObject {
        val url = buildUrlBuilder("/api/config", profile).addQueryParameter("include_defaults", "false").build()
        return executeJsonObject(url, method = "GET")
    }

    suspend fun getFallbackConfig(profile: String? = currentProfile()): FallbackConfigSnapshot {
        val cfg = rawSettings(profile)
        if (!cfg.has("fallback_providers") && !cfg.has("fallback") && !cfg.has("model_context_length")) malformedModelSettings()
        if (!cfg.isNull("fallback_providers") && cfg.optJSONArray("fallback_providers") == null) malformedModelSettings()
        if (!cfg.isNull("fallback") && cfg.optJSONObject("fallback") == null) malformedModelSettings()
        val providers = parseFallbackEntries(cfg.optJSONArray("fallback_providers"))
        val fallbackBlock = cfg.optJSONObject("fallback")
        val minReset =
            (fallbackBlock?.opt("min_switch_reset_seconds") as? Number)
                ?.toDouble()
                ?.takeIf { it.isFinite() && it >= 0.0 }
                ?: 0.0
        return FallbackConfigSnapshot(
            fallbackProviders = providers,
            minSwitchResetSeconds = minReset,
        )
    }

    suspend fun saveFallbackConfig(
        fallbackProviders: List<FallbackProviderEntry>,
        minSwitchResetSeconds: Double,
        profile: String? = currentProfile(),
        baseline: FallbackConfigSnapshot? = null,
        beforeSend: () -> Unit = {},
    ) {
        if (!minSwitchResetSeconds.isFinite() || minSwitchResetSeconds < 0.0) {
            throw ApiException("min_switch_reset_seconds 必须为非负数（0 表示关闭）", 400)
        }
        val configPatch = JSONObject()
        if (baseline?.fallbackProviders != fallbackProviders) {
            if (baseline?.canReplaceRoutes == false) protectedModelRoutes()
            configPatch.put("fallback_providers", JSONArray(fallbackProviders.mapIndexed(::fallbackRow)))
        }
        if (baseline?.minSwitchResetSeconds != minSwitchResetSeconds) {
            configPatch.put("fallback", JSONObject().put("min_switch_reset_seconds", minSwitchResetSeconds))
        }
        if (configPatch.length() > 0) putConfigPatch(configPatch, profile, beforeSend)
    }

    private fun fallbackRow(
        index: Int,
        entry: FallbackProviderEntry,
    ): JSONObject {
        if (entry.provider.isBlank() || entry.model.isBlank()) {
            throw ApiException("请填写第 ${index + 1} 项的服务商和模型。", 400)
        }
        if (entry.apiMode.isNotBlank() && entry.apiMode !in Provider.VALID_API_MODES) {
            throw ApiException("请检查第 ${index + 1} 项的协议。", 400)
        }
        return JSONObject().put("provider", entry.provider.trim()).put("model", entry.model.trim()).apply {
            if (entry.baseUrl.isNotBlank()) put("base_url", entry.baseUrl.trim())
            if (entry.keyEnv.isNotBlank()) put("key_env", entry.keyEnv.trim())
            if (entry.apiMode.isNotBlank()) put("api_mode", entry.apiMode)
            entry.preserved?.applyTo(this)
        }
    }

    suspend fun getAuxiliaryModels(profile: String? = currentProfile()): AuxiliaryModelsSnapshot {
        val url = buildUrl("/api/model/auxiliary", profile)
        val obj = executeJsonObject(url, method = "GET")
        val rawTasks = obj.optJSONArray("tasks") ?: malformedModelSettings()
        val parsedByKey = linkedMapOf<String, AuxiliaryTaskSlot>()
        for (i in 0 until rawTasks.length()) {
            val row = rawTasks.optJSONObject(i) ?: malformedModelSettings()
            val key = row.nativeText("task").trim()
            if (key.isEmpty() || key.lowercase() == AUX_RESET_ALL_TASK || parsedByKey.keys.any { it.equals(key, true) }) {
                malformedModelSettings()
            }
            if (containsPrivateRouteValue(row.opt("base_url"), "base_url")) malformedModelSettings()
            val isPlugin = key !in builtinAuxByKey || row.nativeText("plugin").isNotBlank()
            val effObj = row.optJSONObject("effective")
            val effective =
                effObj?.let {
                    AuxiliaryEffectiveRoute(
                        provider = it.nativeText("provider"),
                        model = it.nativeText("model"),
                        baseUrl = it.nativeText("base_url"),
                    )
                }
            parsedByKey[key] =
                AuxiliaryTaskSlot(
                    task = key,
                    provider = row.nativeText("provider").ifBlank { "auto" },
                    model = row.nativeText("model"),
                    baseUrl = row.nativeText("base_url"),
                    reasoningEffort = row.nativeText("reasoning_effort").ifBlank { null },
                    localEndpoint = row.optBoolean("local_endpoint", false),
                    isPluginSlot = isPlugin,
                    label = row.nativeText("label"),
                    hint = sanitizeFreeTextHostPaths(row.nativeText("hint")),
                    plugin = row.nativeText("plugin"),
                    inheritFrom = row.nativeText("inherit_from").ifBlank { null },
                    effective = effective,
                )
        }
        // Guarantee canonical ordering for all 11 built-in slots, followed by plugin-registered slots.
        val ordered =
            buildList {
                for (descriptor in BUILTIN_AUXILIARY_SLOTS) {
                    add(parsedByKey.remove(descriptor.key) ?: AuxiliaryTaskSlot(task = descriptor.key, reported = false))
                }
                addAll(parsedByKey.values)
            }
        val main = obj.optJSONObject("main")
        return AuxiliaryModelsSnapshot(
            tasks = ordered,
            mainProvider = main?.nativeText("provider").orEmpty(),
            mainModel = main?.nativeText("model").orEmpty(),
        )
    }

    suspend fun setAuxiliaryModel(
        task: String,
        provider: String,
        model: String,
        baseUrl: String = "",
        apiKey: String = "",
        reasoningEffort: String? = null,
        includeReasoningEffort: Boolean = false,
        confirmExpensiveModel: Boolean = false,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): ModelSetOutcome {
        val cleanTask = task.trim().lowercase()
        // The native empty selector means every task, including plugins.
        if (cleanTask.isEmpty()) throw ApiException("请选择一项辅助任务。", 400)
        val cleanProvider = provider.trim()
        val cleanModel = model.trim()
        if (cleanProvider.isEmpty() && cleanTask != AUX_RESET_ALL_TASK) {
            throw ApiException("请选择服务商或 auto", 400)
        }
        if (apiKey.isNotBlank() && isRedactedSecretPreview(apiKey)) {
            throw ApiException("不能将脱敏预览值作为辅助模型密钥发送", 400)
        }
        val normalizedEffort =
            if (includeReasoningEffort && reasoningEffort != null) {
                normalizeAdvancedReasoningEffort(reasoningEffort)
                    ?: throw ApiException("无效的辅助模型思考等级：$reasoningEffort", 400)
            } else {
                null
            }
        val body =
            JSONObject()
                .put("scope", "auxiliary")
                .put("task", cleanTask)
                .put("provider", cleanProvider.ifEmpty { "auto" })
                .put("model", cleanModel)
                .put("base_url", baseUrl.trim())
                .put("api_key", apiKey.trim())
                .put("confirm_expensive_model", confirmExpensiveModel)
                .apply {
                    if (includeReasoningEffort) {
                        put("reasoning_effort", normalizedEffort ?: JSONObject.NULL)
                    }
                    validatedProfile(profile)?.let { put("profile", it) }
                }
        val url = buildUrl("/api/model/set", profile)
        val obj = executeJsonObject(url, method = "POST", body = body, beforeSend = beforeSend)
        if (obj.opt("confirm_required") == true) {
            if (obj.opt("scope") != "auxiliary" || obj.opt("provider") != cleanProvider || obj.opt("model") != cleanModel) {
                unconfirmedModelWrite()
            }
            return ModelSetOutcome.ConfirmationRequired(
                scope = "auxiliary",
                provider = obj.nativeText("provider").ifBlank { cleanProvider },
                model = obj.nativeText("model").ifBlank { cleanModel },
                message = sanitizeFreeTextHostPaths(obj.nativeText("confirm_message")),
            )
        }
        obj.requireApplied()
        if (obj.opt("scope") != "auxiliary") unconfirmedModelWrite()
        if (cleanTask == AUX_RESET_ALL_TASK) {
            if (obj.opt("reset") != true) unconfirmedModelWrite()
        } else {
            if (obj.opt("reset") == true || obj.opt("provider") != cleanProvider || obj.opt("model") != cleanModel) {
                unconfirmedModelWrite()
            }
            if (obj.has("tasks") && obj.stringList("tasks") != listOf(cleanTask)) unconfirmedModelWrite()
            if (includeReasoningEffort &&
                obj.has("reasoning_effort") &&
                obj.nativeText("reasoning_effort").ifBlank { null } != normalizedEffort
            ) {
                unconfirmedModelWrite()
            }
        }
        return ModelSetOutcome.Applied(
            scope = "auxiliary",
            provider = obj.nativeText("provider").ifBlank { cleanProvider },
            model = obj.nativeText("model").ifBlank { cleanModel },
            task = cleanTask,
        )
    }

    suspend fun resetAllAuxiliaryModels(
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): ModelSetOutcome =
        setAuxiliaryModel(
            task = AUX_RESET_ALL_TASK,
            provider = "auto",
            model = "",
            profile = profile,
            beforeSend = beforeSend,
        )

    suspend fun getAuxiliaryGlobalConfig(profile: String? = currentProfile()): AuxiliaryGlobalConfig {
        val cfg = rawSettings(profile)
        val aux =
            cfg.optJSONObject("auxiliary") ?: if (cfg.has("model_context_length") && !cfg.has("auxiliary")) {
                JSONObject()
            } else {
                malformedModelSettings()
            }
        if (aux.has("stream_only_base_urls") && aux.optJSONArray("stream_only_base_urls") == null) malformedModelSettings()
        val addresses = aux.stringList("stream_only_base_urls")
        if (addresses.any { containsPrivateRouteValue(it, "base_url") }) malformedModelSettings()
        return AuxiliaryGlobalConfig(
            transientRetries = aux.nativeInteger("transient_retries")?.toInt()?.coerceIn(0, 10) ?: 2,
            freeOnly = aux.optBoolean("free_only", false),
            openrouterModel = aux.nativeText("openrouter_model"),
            streamOnlyBaseUrls = addresses,
        )
    }

    suspend fun saveAuxiliaryGlobalConfig(
        config: AuxiliaryGlobalConfig,
        profile: String? = currentProfile(),
        baseline: AuxiliaryGlobalConfig? = null,
        beforeSend: () -> Unit = {},
    ) {
        if (config.transientRetries !in 0..10) {
            throw ApiException("瞬态重试次数应在 0 至 10 之间", 400)
        }
        val auxPatch =
            JSONObject().apply {
                if (baseline?.transientRetries != config.transientRetries) put("transient_retries", config.transientRetries)
                if (baseline?.freeOnly != config.freeOnly) put("free_only", config.freeOnly)
                if (baseline?.openrouterModel != config.openrouterModel) put("openrouter_model", config.openrouterModel.trim())
                if (baseline?.streamOnlyBaseUrls != config.streamOnlyBaseUrls) {
                    if (config.streamOnlyBaseUrls.any {
                            it.isNotBlank() &&
                                checkedEndpointOrigin(it) == null &&
                                !(routeVariable.matches(it) && baseline?.streamOnlyBaseUrls?.contains(it) == true)
                        }
                    ) {
                        throw ApiException("请检查流式响应地址。请勿填写账号、密钥或查询参数。", 400)
                    }
                    put("stream_only_base_urls", JSONArray(config.streamOnlyBaseUrls.map(String::trim).filter(String::isNotEmpty)))
                }
            }
        if (auxPatch.length() > 0) putConfigPatch(JSONObject().put("auxiliary", auxPatch), profile, beforeSend)
    }

    suspend fun getDelegationRouting(profile: String? = currentProfile()): DelegationRoutingSnapshot {
        val url = buildUrl("/api/delegation/routing", profile)
        val obj = executeJsonObject(url, method = "GET")
        val backends =
            buildList {
                val arr = obj.optJSONArray("backends") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val row = arr.optJSONObject(i) ?: continue
                    val name = row.nativeText("name").trim()
                    if (name.isEmpty()) continue
                    add(
                        DelegationBackendInfo(
                            name = name,
                            description = row.nativeText("description"),
                            available = row.optBoolean("available", true),
                            builtin = row.optBoolean("builtin", name == "default"),
                            reason = row.nativeText("reason").ifBlank { null }?.let(::sanitizeFreeTextHostPaths),
                            routeKeys = row.stringList("route_keys"),
                        ),
                    )
                }
            }
        val modelMapObj = obj.optJSONObject("model_map") ?: malformedModelSettings()
        val modelOptions = parseDelegationModelRoutes(modelMapObj.optJSONArray("options") ?: malformedModelSettings())
        val profileRoutesObj = obj.optJSONObject("profile_routes") ?: malformedModelSettings()
        val profileRows = parseDelegationProfileRoutes(profileRoutesObj.optJSONArray("profiles") ?: malformedModelSettings())
        if (modelOptions.distinctBy { it.name }.size != modelOptions.size ||
            profileRows.distinctBy { it.name }.size != profileRows.size
        ) {
            malformedModelSettings()
        }
        return DelegationRoutingSnapshot(
            configured = obj.nativeText("configured").ifBlank { "default" },
            blockedReason = obj.nativeText("blocked_reason").ifBlank { null }?.let(::sanitizeFreeTextHostPaths),
            backends = backends,
            modelMap =
                DelegationModelMap(
                    options = modelOptions,
                    defaultRoute = modelMapObj.nativeText("default").ifBlank { null },
                ),
            profileRoutes =
                DelegationProfileRoutes(
                    profiles = profileRows,
                    defaultProfile = profileRoutesObj.nativeText("default").ifBlank { null },
                ),
            availableProfiles = obj.stringList("profiles"),
        )
    }

    suspend fun selectDelegationBackend(
        backend: String,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): String {
        val cleanBackend = backend.trim().lowercase().ifEmpty { "default" }
        val body =
            JSONObject()
                .put("backend", cleanBackend)
                .apply { validatedProfile(profile)?.let { put("profile", it) } }
        val url = buildUrl("/api/delegation/backend", profile)
        val obj = executeJsonObject(url, method = "PUT", body = body, beforeSend = beforeSend)
        if (obj.requireApplied().opt("backend") != cleanBackend) unconfirmedModelWrite()
        return cleanBackend
    }

    suspend fun saveDelegationModelMap(
        options: List<DelegationModelRoute>,
        defaultRoute: String?,
        newApiKeysByRouteName: Map<String, String> = emptyMap(),
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): DelegationModelMap {
        val seenNames = mutableSetOf<String>()
        val serialized = JSONArray()
        for ((index, route) in options.withIndex()) {
            val name = route.name.trim()
            if (name.isEmpty()) throw ApiException("第 ${index + 1} 条模型路由缺少名称", 400)
            if (!seenNames.add(name)) throw ApiException("模型路由名称重复：$name", 400)
            val desc = route.description.trim()
            if (desc.isEmpty()) throw ApiException("路由「$name」必须填写用途说明（供主代理决策选择）", 400)
            val model = route.model.trim()
            if (model.isEmpty()) throw ApiException("路由「$name」必须填写模型 ID", 400)
            val provider = route.provider.trim()
            val baseUrl = route.baseUrl.trim()
            if (provider.isEmpty() && baseUrl.isEmpty()) {
                throw ApiException("路由「$name」必须指定服务商或自定义地址", 400)
            }
            val apiMode = route.apiMode.trim()
            if (apiMode.isNotEmpty() && apiMode !in Provider.VALID_API_MODES) {
                throw ApiException("路由「$name」协议无效：$apiMode", 400)
            }
            val rawEffort = route.reasoningEffort?.trim().orEmpty()
            val normalizedEffort =
                if (rawEffort.isNotEmpty()) {
                    normalizeAdvancedReasoningEffort(rawEffort)
                        ?: throw ApiException("路由「$name」思考等级无效：$rawEffort", 400)
                } else {
                    ""
                }
            val tier =
                route.serviceTier
                    ?.trim()
                    ?.lowercase()
                    .orEmpty()
            if (tier.isNotEmpty() && tier !in DELEGATION_STATIC_SERVICE_TIERS) {
                throw ApiException("路由「$name」服务档位无效（仅支持 normal / fast / ultrafast）：$tier", 400)
            }
            val row =
                JSONObject()
                    .put("name", name)
                    .put("description", desc)
                    .put("model", model)
                    .apply {
                        if (provider.isNotEmpty()) put("provider", provider)
                        if (baseUrl.isNotEmpty()) put("base_url", baseUrl)
                        if (apiMode.isNotEmpty()) put("api_mode", apiMode)
                        if (normalizedEffort.isNotEmpty()) put("reasoning_effort", normalizedEffort)
                        if (tier.isNotEmpty()) put("service_tier", tier)
                        route.originalName?.trim()?.takeIf { it.isNotEmpty() && it != name }?.let {
                            put("original_name", it)
                        }
                        if (route.fallbackProviders.isNotEmpty()) {
                            put("fallback_providers", JSONArray(route.fallbackProviders.mapIndexed(::fallbackRow)))
                        }
                        route.preserved?.applyTo(this)
                        val explicitKey = newApiKeysByRouteName[name]?.trim()
                        if (!explicitKey.isNullOrEmpty()) {
                            if (isRedactedSecretPreview(explicitKey)) {
                                throw ApiException("路由「$name」不能提交脱敏预览值作为新密钥", 400)
                            }
                            put("api_key", explicitKey)
                        } else if (!route.apiKeyPreview.isNullOrBlank()) {
                            // Upstream preserves the stored secret when the unchanged preview is echoed back.
                            put("api_key", route.apiKeyPreview)
                        }
                    }
            serialized.put(row)
        }
        val cleanDefault = defaultRoute?.trim().orEmpty()
        if (cleanDefault.isNotEmpty() && cleanDefault !in seenNames) {
            throw ApiException("默认路由「$cleanDefault」不在路由列表中", 400)
        }
        val body =
            JSONObject()
                .put("options", serialized)
                .put("default", cleanDefault.ifEmpty { JSONObject.NULL })
                .apply { validatedProfile(profile)?.let { put("profile", it) } }
        val url = buildUrl("/api/delegation/backends/model_map", profile)
        val obj = executeJsonObject(url, method = "PUT", body = body, beforeSend = beforeSend)
        val returned = obj.requireApplied().optJSONObject("model_map") ?: unconfirmedModelWrite()
        if (returned.optJSONArray("options") == null) unconfirmedModelWrite()
        return DelegationModelMap(
            options = parseDelegationModelRoutes(returned.optJSONArray("options")),
            defaultRoute = returned.nativeText("default").ifBlank { null },
        )
    }

    suspend fun saveDelegationProfileRoutes(
        profiles: List<DelegationProfileRoute>,
        defaultProfile: String?,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): DelegationProfileRoutes {
        val seen = mutableSetOf<String>()
        val rows = JSONArray()
        for (entry in profiles) {
            val name = entry.name.trim()
            if (name.isEmpty()) throw ApiException("Profile 路由缺少名称", 400)
            if (!seen.add(name)) throw ApiException("Profile 路由重复：$name", 400)
            rows.put(
                JSONObject()
                    .put("name", name)
                    .apply { if (entry.description.isNotBlank()) put("description", entry.description.trim()) },
            )
        }
        val cleanDefault = defaultProfile?.trim().orEmpty()
        if (cleanDefault.isNotEmpty() && cleanDefault !in seen) {
            throw ApiException("默认子代理 Profile「$cleanDefault」不在列表中", 400)
        }
        val body =
            JSONObject()
                .put("profiles", rows)
                .put("default", cleanDefault.ifEmpty { JSONObject.NULL })
                .apply { validatedProfile(profile)?.let { put("profile", it) } }
        val url = buildUrl("/api/delegation/backends/profile_routes", profile)
        val obj = executeJsonObject(url, method = "PUT", body = body, beforeSend = beforeSend)
        val returned = obj.requireApplied().optJSONObject("profile_routes") ?: unconfirmedModelWrite()
        if (returned.optJSONArray("profiles") == null) unconfirmedModelWrite()
        return DelegationProfileRoutes(
            profiles = parseDelegationProfileRoutes(returned.optJSONArray("profiles")),
            defaultProfile = returned.nativeText("default").ifBlank { null },
        )
    }

    // Native MoaConfigPayload only accepts presets and their selection. Its
    // normalizer omits save_traces and trace_dir, and ignores privacy changes.
    // /api/config deep-merges only the supplied fields into the raw profile.
    suspend fun getMoaPrivacy(profile: String? = currentProfile()): MoaPrivacySettings {
        val root = executeJsonObject(buildUrl("/api/config", profile), method = "GET")
        val config =
            root.optJSONObject("moa") ?: if (root.has("model_context_length") && !root.has("moa")) {
                JSONObject()
            } else {
                malformedModelSettings()
            }
        if (config.has("save_traces") && config.opt("save_traces") !is Boolean) malformedModelSettings()
        val filter =
            when (
                config
                    .opt("privacy_filter")
                    ?.toString()
                    ?.lowercase()
                    ?.trim()
            ) {
                "true", "1", "on", "yes", "full" -> "full"
                "display" -> "display"
                null, "", "false", "0", "off", "no", "null" -> ""
                else -> malformedModelSettings()
            }
        return MoaPrivacySettings(config.opt("save_traces") == true, config.nativeText("trace_dir"), filter)
    }

    suspend fun saveMoaPrivacy(
        original: MoaPrivacySettings,
        next: MoaPrivacySettings,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): MoaPrivacySettings {
        if (next.privacyFilter !in MOA_PRIVACY_FILTERS || original.traceDir != next.traceDir) {
            throw ApiException("请检查隐私选项。保存时不会更换记录目录。", 400)
        }
        val changed =
            JSONObject().apply {
                if (next.saveTraces != original.saveTraces) put("save_traces", next.saveTraces)
                if (next.privacyFilter != original.privacyFilter) put("privacy_filter", next.privacyFilter)
            }
        if (getMoaPrivacy(profile) != original) throw ApiException("隐私设置已变化。请重新核对。", 409)
        if (changed.length() == 0) return original
        putConfigPatch(JSONObject().put("moa", changed), profile, beforeSend)
        val saved =
            try {
                getMoaPrivacy(profile)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if ((error as? ApiException)?.httpCode in setOf(401, 403)) throw error
                unconfirmedModelWrite()
            }
        if (saved != next) unconfirmedModelWrite()
        return saved
    }

    suspend fun getMoaConfig(profile: String? = currentProfile()): MoaConfigSnapshot {
        val url = buildUrl("/api/model/moa", profile)
        val obj = executeJsonObject(url, method = "GET")
        return parseMoaSnapshot(obj)
    }

    /** The normalized endpoint synthesizes an enabled example even for a new
     * profile. As in upstream inventory._raw_config_has_enabled_moa_preset,
     * only explicit raw choices can enter the editable named map. */
    suspend fun getMoaWorkspace(profile: String? = currentProfile()): MoaConfigSnapshot {
        val effective = getMoaConfig(profile)
        val root = rawSettings(profile)
        val raw = root.optJSONObject("moa")
        if (raw == null) {
            if (!root.has("model_context_length") || root.has("moa")) malformedModelSettings()
            return MoaConfigSnapshot(defaultPreset = "")
        }
        val supplied = raw.optJSONObject("presets")
        if (raw.has("presets") && supplied == null) malformedModelSettings()
        val named =
            supplied ?: run {
                val explicit =
                    listOf(
                        "reference_models",
                        "aggregator",
                        "reference_temperature",
                        "aggregator_temperature",
                        "max_tokens",
                        "reference_max_tokens",
                        "fanout",
                    ).any(raw::has)
                if (!explicit) return MoaConfigSnapshot(defaultPreset = "")
                val id = effective.presets.keys.singleOrNull() ?: malformedModelSettings()
                val preset = JSONObject()
                for (key in raw.keys()) {
                    if (key !in setOf("save_traces", "trace_dir", "privacy_filter", "default_preset", "active_preset")) {
                        preset.put(key, raw.get(key))
                    }
                }
                JSONObject().put(id, preset)
            }
        if (named.length() == 0) return MoaConfigSnapshot(defaultPreset = "")
        val ids = named.keys().asSequence().toList()
        if (ids.any { name ->
                name.isBlank() ||
                    name != name.trim() ||
                    named.optJSONObject(name) == null ||
                    name !in effective.presets
            }
        ) {
            malformedModelSettings()
        }
        val current = effective.presets.filterKeys { it in ids }

        // Managed settings, template references and future provider extensions
        // must not be flattened into today's editable fields on a full PUT.
        fun slotSupported(
            slot: JSONObject?,
            resolved: MoaModelSlotConfig,
        ): Boolean {
            if (slot == null ||
                slot.opt("provider") != resolved.provider ||
                slot.opt("model") != resolved.model ||
                resolved.provider.isBlank() ||
                resolved.model.isBlank()
            ) {
                return false
            }
            return slot.keys().asSequence().all { it in setOf("provider", "model", "enabled", "reasoning_effort") } &&
                parseMoaSlot(slot) == resolved
        }
        val locked =
            effective.presets.keys != current.keys ||
                (!raw.isNull("default_preset") && raw.opt("default_preset") != effective.defaultPreset) ||
                (!raw.isNull("active_preset") && raw.opt("active_preset") != effective.activePreset) ||
                ids.any { name ->
                    val preset = named.getJSONObject(name)
                    val refs = preset.optJSONArray("reference_models")
                    val resolved = current.getValue(name)
                    refs == null ||
                        refs.length() != resolved.referenceModels.size ||
                        (0 until refs.length()).any { !slotSupported(refs.optJSONObject(it), resolved.referenceModels[it]) } ||
                        !slotSupported(preset.optJSONObject("aggregator"), resolved.aggregator) ||
                        preset.keys().asSequence().any {
                            it !in
                                setOf(
                                    "reference_models",
                                    "aggregator",
                                    "reference_temperature",
                                    "aggregator_temperature",
                                    "reference_timeout",
                                    "degraded_reference_policy",
                                    "fanout",
                                    "enabled",
                                )
                        } ||
                        containsPrivateRouteValue(preset) ||
                        preset.toString().contains("$" + "{")
                }
        return effective.copy(
            defaultPreset = effective.defaultPreset.takeIf { it in current } ?: ids.first(),
            activePreset = effective.activePreset.takeIf { it in current }.orEmpty(),
            presets = current,
            readOnly = locked,
        )
    }

    suspend fun saveMoaConfig(
        config: MoaConfigSnapshot,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): MoaConfigSnapshot {
        validateMoaSnapshot(config)
        val presetsObj = JSONObject()
        for ((presetName, preset) in config.presets) {
            val refs =
                JSONArray(
                    preset.referenceModels.map { slot -> serializeMoaSlot(slot) },
                )
            val presetJson =
                JSONObject()
                    .put("reference_models", refs)
                    .put("aggregator", serializeMoaSlot(preset.aggregator))
                    .put("degraded_reference_policy", preset.degradedReferencePolicy)
                    .put("enabled", preset.enabled)
                    .apply {
                        preset.referenceTemperature?.let { put("reference_temperature", it) }
                        preset.aggregatorTemperature?.let { put("aggregator_temperature", it) }
                        preset.referenceTimeout?.let { put("reference_timeout", it) }
                        preset.fanout?.takeIf { it.isNotBlank() }?.let { put("fanout", it) }
                    }
            presetsObj.put(presetName.trim(), presetJson)
        }
        val body =
            JSONObject()
                .put("default_preset", config.defaultPreset.trim())
                .put("active_preset", config.activePreset.trim())
                .put("presets", presetsObj)
                .apply { validatedProfile(profile)?.let { put("profile", it) } }
        val url = buildUrl("/api/model/moa", profile)
        val obj = executeJsonObject(url, method = "PUT", body = body, beforeSend = beforeSend)
        return parseMoaSnapshot(obj.requireApplied())
    }

    private fun validateMoaSnapshot(config: MoaConfigSnapshot) {
        if (config.readOnly) throw ApiException("此预设含受管理的设置。请先在实例中核对。", 409)
        if (config.presets.isEmpty()) {
            throw ApiException("至少需要保留一个 MoA 预设", 400)
        }
        val names =
            config.presets.keys
                .map(String::trim)
                .toSet()
        if (names.size != config.presets.size) throw ApiException("预设名称重复。请换一个名称。", 400)
        if ("" in names) throw ApiException("MoA 预设名称不能为空", 400)
        if (config.defaultPreset.trim() !in names) {
            throw ApiException("默认 MoA 预设「${config.defaultPreset}」不存在", 400)
        }
        if (config.activePreset.isNotBlank() && config.activePreset.trim() !in names) {
            throw ApiException("当前激活 MoA 预设「${config.activePreset}」不存在", 400)
        }
        for ((name, preset) in config.presets) {
            for (slot in preset.referenceModels + preset.aggregator) {
                if (slot.provider.trim().equals("moa", true)) {
                    throw ApiException("预设中的模型不能再使用多模型协作。", 400)
                }
                if (slot.reasoningEffort != null && normalizeAdvancedReasoningEffort(slot.reasoningEffort) == null) {
                    throw ApiException("请重新选择思考等级。", 400)
                }
            }
            if (preset.referenceModels.isEmpty()) {
                throw ApiException("预设「$name」至少需要一个参考模型", 400)
            }
            for ((idx, ref) in preset.referenceModels.withIndex()) {
                if (ref.provider.isBlank() || ref.model.isBlank()) {
                    throw ApiException("预设「$name」第 ${idx + 1} 个参考模型缺少服务商或模型 ID", 400)
                }
            }
            if (preset.aggregator.provider.isBlank() || preset.aggregator.model.isBlank()) {
                throw ApiException("预设「$name」缺少聚合模型（aggregator）的服务商或模型 ID", 400)
            }
            if (preset.referenceTemperature?.isFinite() == false || preset.aggregatorTemperature?.isFinite() == false) {
                throw ApiException("请检查温度值。", 400)
            }
            val timeout = preset.referenceTimeout
            if (timeout != null && (!timeout.isFinite() || timeout <= 0.0)) {
                throw ApiException("预设「$name」的超时时间必须为正数", 400)
            }
            if (preset.degradedReferencePolicy !in MOA_DEGRADED_POLICIES) {
                throw ApiException("预设「$name」降级策略仅支持 loud 或 silent", 400)
            }
        }
    }

    private fun serializeMoaSlot(slot: MoaModelSlotConfig): JSONObject =
        JSONObject()
            .put("provider", slot.provider.trim())
            .put("model", slot.model.trim())
            .put("enabled", slot.enabled)
            .apply {
                slot.reasoningEffort
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { put("reasoning_effort", it) }
            }

    private fun parseMoaSnapshot(obj: JSONObject): MoaConfigSnapshot {
        val rawPresets = obj.optJSONObject("presets")
        val presets = linkedMapOf<String, MoaPresetConfig>()
        if (rawPresets != null) {
            for (name in rawPresets.keys()) {
                val pObj = rawPresets.optJSONObject(name) ?: malformedModelSettings()
                presets[name] = parseMoaPreset(pObj)
            }
        } else if (obj.has("reference_models") || obj.has("aggregator")) {
            val defaultName = obj.nativeText("default_preset").ifBlank { "default" }
            presets[defaultName] = parseMoaPreset(obj)
        }
        if (presets.isEmpty()) malformedModelSettings()
        return MoaConfigSnapshot(
            defaultPreset =
                obj.nativeText("default_preset").ifBlank {
                    presets.keys
                        .firstOrNull()
                        .orEmpty()
                        .ifEmpty { "default" }
                },
            activePreset = obj.nativeText("active_preset"),
            presets = presets,
        )
    }

    private fun parseMoaPreset(obj: JSONObject): MoaPresetConfig {
        val refsArr = obj.optJSONArray("reference_models") ?: JSONArray()
        val refs =
            buildList {
                for (i in 0 until refsArr.length()) {
                    val slot = refsArr.optJSONObject(i) ?: malformedModelSettings()
                    add(parseMoaSlot(slot))
                }
            }
        val aggregator = obj.optJSONObject("aggregator")?.let(::parseMoaSlot) ?: MoaModelSlotConfig("", "")
        return MoaPresetConfig(
            referenceModels = refs,
            aggregator = aggregator,
            referenceTemperature = obj.nullableFiniteDouble("reference_temperature"),
            aggregatorTemperature = obj.nullableFiniteDouble("aggregator_temperature"),
            referenceTimeout = obj.nullableFiniteDouble("reference_timeout")?.takeIf { it > 0.0 },
            degradedReferencePolicy =
                obj
                    .nativeText("degraded_reference_policy")
                    .takeIf { it in MOA_DEGRADED_POLICIES }
                    ?: "loud",
            fanout = obj.nativeText("fanout").ifBlank { null },
            enabled = obj.optBoolean("enabled", true),
        )
    }

    private fun parseMoaSlot(obj: JSONObject): MoaModelSlotConfig =
        MoaModelSlotConfig(
            provider = obj.nativeText("provider"),
            model = obj.nativeText("model"),
            reasoningEffort = obj.nativeText("reasoning_effort").ifBlank { null },
            enabled = obj.optBoolean("enabled", true),
        )

    private fun parseFallbackEntries(array: JSONArray?): List<FallbackProviderEntry> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val row = array.optJSONObject(i) ?: malformedModelSettings()
                val provider = row.nativeText("provider").trim()
                val model = row.nativeText("model").trim()
                if (provider.isEmpty() || model.isEmpty()) malformedModelSettings()
                if (containsPrivateRouteValue(row.opt("base_url"), "base_url")) malformedModelSettings()
                val env = row.nativeText("key_env")
                if (env.isNotBlank() && !Regex("[A-Za-z_][A-Za-z0-9_]*").matches(env)) malformedModelSettings()
                add(
                    FallbackProviderEntry(
                        provider = provider,
                        model = model,
                        baseUrl = row.nativeText("base_url"),
                        keyEnv = row.nativeText("key_env"),
                        apiMode = row.nativeText("api_mode"),
                        preserved = PreservedRouteFields.from(row, setOf("provider", "model", "base_url", "key_env", "api_mode")),
                    ),
                )
            }
        }
    }

    private fun parseDelegationModelRoutes(array: JSONArray?): List<DelegationModelRoute> {
        if (array == null) return emptyList()
        return buildList<DelegationModelRoute> {
            for (i in 0 until array.length()) {
                val row = array.optJSONObject(i) ?: malformedModelSettings()
                val name = row.nativeText("name").trim()
                if (name.isEmpty() || any { it.name == name }) malformedModelSettings()
                val key = row.nativeText("api_key")
                if (containsPrivateRouteValue(row.opt("base_url"), "base_url")) malformedModelSettings()
                if (key.isNotEmpty() &&
                    !key.startsWith("«redacted") &&
                    key != "***" &&
                    !Regex(""".{4}\.\.\..{4}""").matches(key)
                ) {
                    malformedModelSettings()
                }
                if (!row.isNull("fallback_providers") && row.optJSONArray("fallback_providers") == null) malformedModelSettings()
                add(
                    DelegationModelRoute(
                        name = name,
                        description = row.nativeText("description"),
                        provider = row.nativeText("provider"),
                        model = row.nativeText("model"),
                        baseUrl = row.nativeText("base_url"),
                        apiMode = row.nativeText("api_mode"),
                        reasoningEffort = row.nativeText("reasoning_effort").ifBlank { null },
                        serviceTier = row.nativeText("service_tier").ifBlank { null },
                        fallbackProviders = parseFallbackEntries(row.optJSONArray("fallback_providers")),
                        apiKeyPreview = row.nativeText("api_key").ifBlank { null },
                        originalName = name,
                        preserved =
                            PreservedRouteFields.from(
                                row,
                                setOf(
                                    "name",
                                    "description",
                                    "provider",
                                    "model",
                                    "base_url",
                                    "api_mode",
                                    "reasoning_effort",
                                    "service_tier",
                                    "fallback_providers",
                                    "api_key",
                                ),
                                bind = row.nativeText("api_key").isNotBlank(),
                            ),
                    ),
                )
            }
        }
    }

    private fun parseDelegationProfileRoutes(array: JSONArray?): List<DelegationProfileRoute> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val row = array.optJSONObject(i) ?: malformedModelSettings()
                val name = row.nativeText("name").trim()
                if (name.isEmpty()) malformedModelSettings()
                add(
                    DelegationProfileRoute(
                        name = name,
                        description = row.nativeText("description"),
                    ),
                )
            }
        }
    }

    private suspend fun putConfigPatch(
        configPatch: JSONObject,
        profile: String?,
        beforeSend: () -> Unit,
    ) {
        val body =
            JSONObject()
                .put("config", configPatch)
                .apply { validatedProfile(profile)?.let { put("profile", it) } }
        val url = buildUrl("/api/config", profile)
        executeJsonObject(url, method = "PUT", body = body, beforeSend = beforeSend).requireApplied()
    }

    private fun validatedProfile(profile: String?): String? {
        val clean = profile?.trim().orEmpty()
        if (access != null && clean != access.profile) throw ApiException("Bot 已变化。请重新打开。", 403)
        if (clean.isEmpty()) return null
        if (!nativeProfileName.matches(clean)) throw ApiException("无效的 Bot Profile：$clean", 400)
        return clean
    }

    private fun buildUrl(
        path: String,
        profile: String?,
    ): HttpUrl = buildUrlBuilder(path, profile).build()

    private fun buildUrlBuilder(
        path: String,
        profile: String?,
    ): HttpUrl.Builder {
        val resolved = requireNotNull(origin.resolve(path))
        val builder = resolved.newBuilder()
        validatedProfile(profile)?.let { builder.addQueryParameter("profile", it) }
        return builder
    }

    private suspend fun executeJsonObject(
        url: HttpUrl,
        method: String,
        body: JSONObject? = null,
        beforeSend: () -> Unit = {},
    ): JSONObject {
        val write = method != "GET"
        val requestBody =
            if (body != null) {
                OneShotRequestBody(body.toString().encodeToByteArray(), "application/json".toMediaType())
            } else if (write) {
                OneShotRequestBody("{}".encodeToByteArray(), "application/json".toMediaType())
            } else {
                null
            }
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .method(method, requestBody)
                .tag(
                    NativeWriteGuard::class.java,
                    NativeWriteGuard {
                        access?.verify()
                        beforeSend()
                    },
                ).build()
        access?.beforeRequest(request)
        beforeSend()
        return access.withAccess {
            suspendCancellableCoroutine { continuation ->
                val call = http.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(
                    object : Callback {
                        override fun onFailure(
                            call: Call,
                            e: IOException,
                        ) {
                            if (e is NativeWriteGuardAbortedException) {
                                continuation.resumeWith(Result.failure(e.originalCause))
                                return
                            }
                            continuation.resumeWith(
                                Result.failure(ApiException("模型配置接口暂不可用", retryable = true, maybeAccepted = write)),
                            )
                        }

                        override fun onResponse(
                            call: Call,
                            response: Response,
                        ) {
                            val result =
                                runCatching {
                                    response.use {
                                        if (!it.isSuccessful) {
                                            val detail = extractErrorDetail(it)
                                            throw ApiException(
                                                detail ?: httpMessage(it.code),
                                                httpCode = it.code,
                                                retryable = it.code == 429 || (it.code in 500..599 && it.code != 501),
                                                maybeAccepted = write && (it.code == 408 || (it.code in 500..599 && it.code != 501)),
                                            )
                                        }
                                        val source = it.body.source()
                                        if (it.body.contentLength() > MAX_MODEL_ADV_HTTP_BYTES ||
                                            source.request(MAX_MODEL_ADV_HTTP_BYTES + 1)
                                        ) {
                                            throw ApiException("模型配置响应超过 1 MiB 上限", 503, retryable = true)
                                        }
                                        val raw =
                                            Charsets.UTF_8
                                                .newDecoder()
                                                .decode(ByteBuffer.wrap(source.readByteArray()))
                                                .toString()
                                        StrictJsonReader(raw).read() as? JSONObject
                                            ?: throw ApiException("模型配置响应格式无效", 502, maybeAccepted = write)
                                    }
                                }.recoverCatching { error ->
                                    when (error) {
                                        is ApiException -> if (write && error.httpCode >= 500) unconfirmedModelWrite() else throw error
                                        is JSONException,
                                        is IllegalArgumentException,
                                        is CharacterCodingException,
                                        -> throw ApiException("模型配置响应格式无效", 502, maybeAccepted = write)
                                        is IOException -> throw ApiException("读取模型配置响应失败", 503, retryable = true, maybeAccepted = write)
                                        else -> throw error
                                    }
                                }
                            continuation.resumeWith(result)
                        }
                    },
                )
            }
        }
    }

    private fun extractErrorDetail(response: Response): String? {
        val snippet = runCatching { response.peekBody(4096).string() }.getOrNull() ?: return null
        val json = runCatching { StrictJsonReader(snippet).read() as? JSONObject }.getOrNull() ?: return null
        val raw =
            (json.opt("detail") as? String)
                ?: (json.opt("error") as? String)
                ?: (json.opt("message") as? String)
                ?: return null
        return sanitizeFreeTextHostPaths(raw).take(300).takeIf { it.isNotEmpty() }
    }
}

private fun JSONObject.nullableBoolean(key: String): Boolean? = opt(key) as? Boolean

private fun JSONObject.nullableFiniteDouble(key: String): Double? {
    val raw = opt(key)
    if (raw is Boolean || raw !is Number) return null
    return raw.toDouble().takeIf { it.isFinite() }
}
