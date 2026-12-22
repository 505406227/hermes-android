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

@Immutable
internal data class FallbackProviderEntry(
    val provider: String,
    val model: String,
    val baseUrl: String = "",
    val keyEnv: String = "",
    val apiMode: String = "",
)

@Immutable
internal data class FallbackConfigSnapshot(
    val fallbackProviders: List<FallbackProviderEntry> = emptyList(),
    val minSwitchResetSeconds: Double = 0.0,
)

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
)

@Immutable
internal data class DelegationModelMap(
    val options: List<DelegationModelRoute> = emptyList(),
    val defaultRoute: String? = null,
)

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
    val saveTraces: Boolean = false,
    val traceDir: String = "",
    val privacyFilter: String = "",
    val presets: Map<String, MoaPresetConfig> = emptyMap(),
)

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

    suspend fun getFallbackConfig(profile: String? = currentProfile()): FallbackConfigSnapshot {
        val url = buildUrl("/api/config", profile)
        val cfg = executeJsonObject(url, method = "GET")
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
        beforeSend: () -> Unit = {},
    ) {
        if (!minSwitchResetSeconds.isFinite() || minSwitchResetSeconds < 0.0) {
            throw ApiException("min_switch_reset_seconds 必须为非负数（0 表示关闭）", 400)
        }
        val rows = JSONArray()
        for ((index, entry) in fallbackProviders.withIndex()) {
            val provider = entry.provider.trim()
            val model = entry.model.trim()
            if (provider.isEmpty() || model.isEmpty()) {
                throw ApiException("第 ${index + 1} 条回退项必须同时填写服务商和模型", 400)
            }
            val obj =
                JSONObject()
                    .put("provider", provider)
                    .put("model", model)
                    .apply {
                        if (entry.baseUrl.isNotBlank()) put("base_url", entry.baseUrl.trim())
                        if (entry.keyEnv.isNotBlank()) put("key_env", entry.keyEnv.trim())
                        if (entry.apiMode.isNotBlank()) {
                            if (entry.apiMode !in Provider.VALID_API_MODES) {
                                throw ApiException("回退项协议无效：${entry.apiMode}", 400)
                            }
                            put("api_mode", entry.apiMode)
                        }
                    }
            rows.put(obj)
        }
        val configPatch =
            JSONObject()
                .put("fallback_providers", rows)
                .put("fallback", JSONObject().put("min_switch_reset_seconds", minSwitchResetSeconds))
        putConfigPatch(configPatch, profile, beforeSend)
    }

    suspend fun getAuxiliaryModels(profile: String? = currentProfile()): AuxiliaryModelsSnapshot {
        val url = buildUrl("/api/model/auxiliary", profile)
        val obj = executeJsonObject(url, method = "GET")
        val rawTasks = obj.optJSONArray("tasks") ?: JSONArray()
        val parsedByKey = linkedMapOf<String, AuxiliaryTaskSlot>()
        for (i in 0 until rawTasks.length()) {
            val row = rawTasks.optJSONObject(i) ?: continue
            val key = row.nativeText("task").trim()
            if (key.isEmpty()) continue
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
                    add(parsedByKey.remove(descriptor.key) ?: AuxiliaryTaskSlot(task = descriptor.key))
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
        if (obj.optBoolean("confirm_required", false)) {
            return ModelSetOutcome.ConfirmationRequired(
                scope = "auxiliary",
                provider = obj.nativeText("provider").ifBlank { cleanProvider },
                model = obj.nativeText("model").ifBlank { cleanModel },
                message = sanitizeFreeTextHostPaths(obj.nativeText("confirm_message")),
            )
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
        val url = buildUrl("/api/config", profile)
        val cfg = executeJsonObject(url, method = "GET")
        val aux = cfg.optJSONObject("auxiliary") ?: JSONObject()
        return AuxiliaryGlobalConfig(
            transientRetries = aux.nativeInteger("transient_retries")?.toInt()?.coerceIn(0, 10) ?: 2,
            freeOnly = aux.optBoolean("free_only", false),
            openrouterModel = aux.nativeText("openrouter_model"),
            streamOnlyBaseUrls = aux.stringList("stream_only_base_urls"),
        )
    }

    suspend fun saveAuxiliaryGlobalConfig(
        config: AuxiliaryGlobalConfig,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ) {
        if (config.transientRetries !in 0..10) {
            throw ApiException("瞬态重试次数应在 0 至 10 之间", 400)
        }
        val auxPatch =
            JSONObject()
                .put("transient_retries", config.transientRetries)
                .put("free_only", config.freeOnly)
                .put("openrouter_model", config.openrouterModel.trim())
                .put("stream_only_base_urls", JSONArray(config.streamOnlyBaseUrls.map(String::trim).filter(String::isNotEmpty)))
        putConfigPatch(JSONObject().put("auxiliary", auxPatch), profile, beforeSend)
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
                            description = sanitizeFreeTextHostPaths(row.nativeText("description")),
                            available = row.optBoolean("available", true),
                            builtin = row.optBoolean("builtin", name == "default"),
                            reason = row.nativeText("reason").ifBlank { null }?.let(::sanitizeFreeTextHostPaths),
                            routeKeys = row.stringList("route_keys"),
                        ),
                    )
                }
            }
        val modelMapObj = obj.optJSONObject("model_map") ?: JSONObject()
        val modelOptions = parseDelegationModelRoutes(modelMapObj.optJSONArray("options"))
        val profileRoutesObj = obj.optJSONObject("profile_routes") ?: JSONObject()
        val profileRows = parseDelegationProfileRoutes(profileRoutesObj.optJSONArray("profiles"))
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
        return obj.nativeText("backend").ifBlank { cleanBackend }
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
            val tier = route.serviceTier?.trim()?.lowercase().orEmpty()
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
                            put(
                                "fallback_providers",
                                JSONArray(
                                    route.fallbackProviders.map { fb ->
                                        JSONObject()
                                            .put("provider", fb.provider.trim())
                                            .put("model", fb.model.trim())
                                            .apply { if (fb.baseUrl.isNotBlank()) put("base_url", fb.baseUrl.trim()) }
                                    },
                                ),
                            )
                        }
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
        val returned = obj.optJSONObject("model_map") ?: JSONObject()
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
        val returned = obj.optJSONObject("profile_routes") ?: JSONObject()
        return DelegationProfileRoutes(
            profiles = parseDelegationProfileRoutes(returned.optJSONArray("profiles")),
            defaultProfile = returned.nativeText("default").ifBlank { null },
        )
    }

    suspend fun getMoaConfig(profile: String? = currentProfile()): MoaConfigSnapshot {
        val url = buildUrl("/api/model/moa", profile)
        val obj = executeJsonObject(url, method = "GET")
        return parseMoaSnapshot(obj)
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
                .put("save_traces", config.saveTraces)
                .put("trace_dir", config.traceDir.trim())
                .put("privacy_filter", config.privacyFilter.trim())
                .put("presets", presetsObj)
                .apply { validatedProfile(profile)?.let { put("profile", it) } }
        val url = buildUrl("/api/model/moa", profile)
        val obj = executeJsonObject(url, method = "PUT", body = body, beforeSend = beforeSend)
        return parseMoaSnapshot(obj)
    }

    private fun validateMoaSnapshot(config: MoaConfigSnapshot) {
        if (config.privacyFilter.trim() !in MOA_PRIVACY_FILTERS) {
            throw ApiException("隐私过滤模式无效（仅支持空、display 或 full）：${config.privacyFilter}", 400)
        }
        if (config.presets.isEmpty()) {
            throw ApiException("至少需要保留一个 MoA 预设", 400)
        }
        val names = config.presets.keys.map(String::trim).toSet()
        if ("" in names) throw ApiException("MoA 预设名称不能为空", 400)
        if (config.defaultPreset.trim() !in names) {
            throw ApiException("默认 MoA 预设「${config.defaultPreset}」不存在", 400)
        }
        if (config.activePreset.isNotBlank() && config.activePreset.trim() !in names) {
            throw ApiException("当前激活 MoA 预设「${config.activePreset}」不存在", 400)
        }
        for ((name, preset) in config.presets) {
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
                slot.reasoningEffort?.trim()?.takeIf { it.isNotEmpty() }?.let { put("reasoning_effort", it) }
            }

    private fun parseMoaSnapshot(obj: JSONObject): MoaConfigSnapshot {
        val rawPresets = obj.optJSONObject("presets")
        val presets = linkedMapOf<String, MoaPresetConfig>()
        if (rawPresets != null) {
            for (name in rawPresets.keys()) {
                val pObj = rawPresets.optJSONObject(name) ?: continue
                presets[name] = parseMoaPreset(pObj)
            }
        } else if (obj.has("reference_models") || obj.has("aggregator")) {
            val defaultName = obj.nativeText("default_preset").ifBlank { "default" }
            presets[defaultName] = parseMoaPreset(obj)
        }
        return MoaConfigSnapshot(
            defaultPreset = obj.nativeText("default_preset").ifBlank { presets.keys.firstOrNull().orEmpty().ifEmpty { "default" } },
            activePreset = obj.nativeText("active_preset"),
            saveTraces = obj.optBoolean("save_traces", false),
            traceDir = sanitizeFreeTextHostPaths(obj.nativeText("trace_dir")),
            privacyFilter = obj.nativeText("privacy_filter").takeIf { it in MOA_PRIVACY_FILTERS }.orEmpty(),
            presets = presets,
        )
    }

    private fun parseMoaPreset(obj: JSONObject): MoaPresetConfig {
        val refsArr = obj.optJSONArray("reference_models") ?: JSONArray()
        val refs =
            buildList {
                for (i in 0 until refsArr.length()) {
                    val slot = refsArr.optJSONObject(i) ?: continue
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
                val row = array.optJSONObject(i) ?: continue
                val provider = row.nativeText("provider").trim()
                val model = row.nativeText("model").trim()
                if (provider.isEmpty() && model.isEmpty()) continue
                add(
                    FallbackProviderEntry(
                        provider = provider,
                        model = model,
                        baseUrl = row.nativeText("base_url"),
                        keyEnv = row.nativeText("key_env").ifBlank { row.nativeText("api_key_env") },
                        apiMode = row.nativeText("api_mode"),
                    ),
                )
            }
        }
    }

    private fun parseDelegationModelRoutes(array: JSONArray?): List<DelegationModelRoute> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val row = array.optJSONObject(i) ?: continue
                val name = row.nativeText("name").trim()
                if (name.isEmpty()) continue
                add(
                    DelegationModelRoute(
                        name = name,
                        description = sanitizeFreeTextHostPaths(row.nativeText("description")),
                        provider = row.nativeText("provider"),
                        model = row.nativeText("model"),
                        baseUrl = row.nativeText("base_url"),
                        apiMode = row.nativeText("api_mode"),
                        reasoningEffort = row.nativeText("reasoning_effort").ifBlank { null },
                        serviceTier = row.nativeText("service_tier").ifBlank { null },
                        fallbackProviders = parseFallbackEntries(row.optJSONArray("fallback_providers")),
                        apiKeyPreview = row.nativeText("api_key").ifBlank { null },
                        originalName = name,
                    ),
                )
            }
        }
    }

    private fun parseDelegationProfileRoutes(array: JSONArray?): List<DelegationProfileRoute> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val row = array.optJSONObject(i) ?: continue
                val name = row.nativeText("name").trim()
                if (name.isEmpty()) continue
                add(
                    DelegationProfileRoute(
                        name = name,
                        description = sanitizeFreeTextHostPaths(row.nativeText("description")),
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
        executeJsonObject(url, method = "PUT", body = body, beforeSend = beforeSend)
    }

    private fun validatedProfile(profile: String?): String? {
        val clean = profile?.trim().orEmpty()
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
                .apply { if (write) tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeSend)) }
                .build()
        if (write) beforeSend()
        return suspendCancellableCoroutine { continuation ->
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
                                    if (raw.isBlank()) {
                                        JSONObject()
                                    } else {
                                        StrictJsonReader(raw).read() as? JSONObject
                                            ?: throw ApiException("模型配置响应格式无效", 502)
                                    }
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> throw error
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw ApiException("模型配置响应格式无效", 502)
                                    is IOException -> throw ApiException("读取模型配置响应失败", 503, retryable = true)
                                    else -> throw error
                                }
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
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
