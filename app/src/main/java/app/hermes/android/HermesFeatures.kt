package app.hermes.android

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit

/**
 * Typed feature keys resolved from upstream capability advertisements
 * (`runtime.describe.capabilities`, `GET /v1/capabilities`, or runtime RPC probes),
 * falling back to safe semver bounds ONLY when a legacy server omits capability metadata.
 */
internal enum class HermesCapabilityKey {
    STRUCTURED_REPLY,
    MEDIA_INPUT,
    TARGETED_REPLACEMENT,
    PROMPT_SUGGESTIONS,
    GOAL_EDIT,
    PROJECT_SHARING,
    PROVIDER_USAGE,
    DURABLE_ADMISSION,
    EVENT_REPLAY,
    SESSION_IDENTITY,
    SESSION_TRANSCRIPT,
    SLASH_EXEC_ATTACHMENTS,
    CLARIFY_BATCH,
    PROMPT_HISTORY,
    QUEUE_HOLD_RESUME,
    RUN_STEER,
    RUN_STOP,
    RUN_UNKNOWN_RESOLUTION,
    INLINE_EDIT_TRUNCATE,
    BATCH_SESSION_MUTATIONS,
    CLIENT_ACTIVITY,
}

/**
 * Machine-readable server capabilities parsed from Gateway WS `runtime.describe`
 * (`gateway/session_controls.py:726`) and/or HTTP `GET /v1/capabilities`
 * (`gateway/platforms/api_server.py:2300`).
 */
@Immutable
internal data class ServerCapabilitiesSnapshot(
    val runtimeCapabilities: Set<String> = emptySet(),
    val apiFeatures: Map<String, Boolean> = emptyMap(),
    val apiEndpoints: Set<String> = emptySet(),
    val sessionCreateParameters: Set<String> = emptySet(),
    val featureOverrides: Map<HermesCapabilityKey, Boolean> = emptyMap(),
    val reportedVersion: String? = null,
    val profileId: String? = null,
    val authorityEpoch: String? = null,
    val runtimeMode: String? = null,
) {
    val hasExplicitSignals: Boolean
        get() =
            runtimeCapabilities.isNotEmpty() ||
                apiFeatures.isNotEmpty() ||
                apiEndpoints.isNotEmpty() ||
                featureOverrides.isNotEmpty()

    /**
     * Resolves a capability from explicit server metadata, or returns `null` when
     * the server did not advertise any signal for [key] (allowing legacy version fallback).
     */
    fun explicitSupport(key: HermesCapabilityKey): Boolean? {
        featureOverrides[key]?.let { return it }
        return when (key) {
            HermesCapabilityKey.DURABLE_ADMISSION ->
                if ("durable-admission-v1" in runtimeCapabilities) true else apiFeatures["runs_idempotency"]
            HermesCapabilityKey.EVENT_REPLAY ->
                if ("event-replay-v1" in runtimeCapabilities) true else apiFeatures["run_events_sse"]
            HermesCapabilityKey.SESSION_IDENTITY ->
                if ("session-client-v1" in runtimeCapabilities) true else null
            HermesCapabilityKey.SESSION_TRANSCRIPT ->
                if ("session-transcript-v1" in runtimeCapabilities) true else null
            HermesCapabilityKey.SLASH_EXEC_ATTACHMENTS ->
                if ("slash-exec-attachments-v1" in runtimeCapabilities) true else null
            HermesCapabilityKey.CLARIFY_BATCH ->
                if ("clarify-batch-v1" in runtimeCapabilities) true else null
            HermesCapabilityKey.CLIENT_ACTIVITY ->
                if ("client-activity-v1" in runtimeCapabilities) true else null
            HermesCapabilityKey.RUN_STEER ->
                apiFeatures["run_steer"] ?: if ("durable-admission-v1" in runtimeCapabilities) true else null
            HermesCapabilityKey.RUN_STOP ->
                apiFeatures["run_stop"] ?: if ("durable-admission-v1" in runtimeCapabilities) true else null
            HermesCapabilityKey.RUN_UNKNOWN_RESOLUTION ->
                apiFeatures["run_unknown_resolution"] ?: if ("durable-admission-v1" in runtimeCapabilities) true else null
            HermesCapabilityKey.STRUCTURED_REPLY ->
                when {
                    "session-transcript-v1" in runtimeCapabilities || "session-client-v1" in runtimeCapabilities -> true
                    apiFeatures["chat_completions"] == false -> false
                    else -> null
                }
            HermesCapabilityKey.MEDIA_INPUT ->
                when {
                    "slash-exec-attachments-v1" in runtimeCapabilities || "session-transcript-v1" in runtimeCapabilities -> true
                    else -> null
                }
            HermesCapabilityKey.TARGETED_REPLACEMENT ->
                when {
                    "durable-admission-v1" in runtimeCapabilities -> true
                    apiFeatures["run_steer"] != null -> apiFeatures["run_steer"]
                    else -> null
                }
            HermesCapabilityKey.PROMPT_SUGGESTIONS ->
                when {
                    "session-list-picker-v1" in runtimeCapabilities || "session-client-v1" in runtimeCapabilities -> true
                    else -> null
                }
            HermesCapabilityKey.GOAL_EDIT ->
                when {
                    "session-client-v1" in runtimeCapabilities && "durable-admission-v1" in runtimeCapabilities -> true
                    else -> null
                }
            HermesCapabilityKey.PROJECT_SHARING ->
                when {
                    "session-list-cursor-v1" in runtimeCapabilities || "session-client-v1" in runtimeCapabilities -> true
                    else -> null
                }
            HermesCapabilityKey.PROVIDER_USAGE ->
                when {
                    "session-client-v1" in runtimeCapabilities || "models" in apiEndpoints -> true
                    else -> null
                }
            HermesCapabilityKey.PROMPT_HISTORY ->
                when {
                    "session-client-v1" in runtimeCapabilities || "session-transcript-v1" in runtimeCapabilities -> true
                    else -> null
                }
            HermesCapabilityKey.QUEUE_HOLD_RESUME ->
                when {
                    "durable-admission-v1" in runtimeCapabilities -> true
                    apiFeatures["run_unknown_resolution"] != null -> apiFeatures["run_unknown_resolution"]
                    else -> null
                }
            HermesCapabilityKey.INLINE_EDIT_TRUNCATE ->
                when {
                    "session-transcript-v1" in runtimeCapabilities || "durable-admission-v1" in runtimeCapabilities -> true
                    else -> null
                }
            HermesCapabilityKey.BATCH_SESSION_MUTATIONS ->
                when {
                    "session-client-v1" in runtimeCapabilities || "sessions" in apiEndpoints -> true
                    else -> null
                }
        }
    }

    fun merge(other: ServerCapabilitiesSnapshot?): ServerCapabilitiesSnapshot {
        if (other == null) return this
        return ServerCapabilitiesSnapshot(
            runtimeCapabilities = runtimeCapabilities + other.runtimeCapabilities,
            apiFeatures = apiFeatures + other.apiFeatures,
            apiEndpoints = apiEndpoints + other.apiEndpoints,
            sessionCreateParameters = sessionCreateParameters + other.sessionCreateParameters,
            featureOverrides = featureOverrides + other.featureOverrides,
            reportedVersion = other.reportedVersion ?: reportedVersion,
            profileId = other.profileId ?: profileId,
            authorityEpoch = other.authorityEpoch ?: authorityEpoch,
            runtimeMode = other.runtimeMode ?: runtimeMode,
        )
    }

    companion object {
        val embedded =
            ServerCapabilitiesSnapshot(
                runtimeCapabilities =
                    setOf(
                        "durable-admission-v1",
                        "event-replay-v1",
                        "local-cli-create-v1",
                        "acp-editor-policy-v1",
                        "acp-session-mcp-v1",
                        "clarify-batch-v1",
                        "plugin-rpc-v1",
                        "session-client-v1",
                        "session-transcript-v1",
                        "session-list-picker-v1",
                        "session-list-cursor-v1",
                        "client-identity-v1",
                        "client-activity-v1",
                        "slash-exec-attachments-v1",
                    ),
                apiFeatures =
                    mapOf(
                        "run_status" to true,
                        "run_events_sse" to true,
                        "run_stop" to true,
                        "run_steer" to true,
                        "run_approval_response" to true,
                        "run_unknown_resolution" to true,
                        "runs_idempotency" to true,
                        "tool_progress_events" to true,
                        "approval_events" to true,
                    ),
                reportedVersion = "1.1.1",
                runtimeMode = "embedded",
            )

        /** Parses Gateway WS `runtime.describe` JSON result (`gateway/session_controls.py:726`). */
        fun fromRuntimeDescribe(json: JSONObject): ServerCapabilitiesSnapshot {
            val caps = json.optJSONArray("capabilities").toCleanStringSet()
            val createParams = json.optJSONObject("session_create")?.optJSONArray("parameters").toCleanStringSet()
            val version = (json.opt("version") as? String)?.trim()?.takeIf(String::isNotEmpty)
            val profileId = (json.opt("profile_id") as? String)?.trim()?.takeIf(String::isNotEmpty)
            val authorityEpoch = (json.opt("authority_epoch") as? String)?.trim()?.takeIf(String::isNotEmpty)
            return ServerCapabilitiesSnapshot(
                runtimeCapabilities = caps,
                sessionCreateParameters = createParams,
                reportedVersion = version,
                profileId = profileId,
                authorityEpoch = authorityEpoch,
            )
        }

        /** Parses HTTP `GET /v1/capabilities` JSON payload (`gateway/platforms/api_server.py:2300`). */
        fun fromApiServerCapabilities(json: JSONObject): ServerCapabilitiesSnapshot {
            val featuresObj = json.optJSONObject("features")
            val features =
                buildMap {
                    if (featuresObj != null) {
                        val keys = featuresObj.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            when (val value = featuresObj.opt(key)) {
                                is Boolean -> put(key, value)
                                is JSONObject -> put(key, value.optBoolean("enabled", true))
                            }
                        }
                    }
                }
            val endpointsObj = json.optJSONObject("endpoints")
            val endpoints =
                buildSet {
                    if (endpointsObj != null) {
                        val keys = endpointsObj.keys()
                        while (keys.hasNext()) {
                            val key = keys.next().trim()
                            if (key.isNotEmpty()) add(key)
                        }
                    }
                }
            val runtimeCaps = json.optJSONArray("capabilities").toCleanStringSet()
            val runtimeMode = (json.optJSONObject("runtime")?.opt("mode") as? String)?.trim()?.takeIf(String::isNotEmpty)
            val version = (json.opt("version") as? String)?.trim()?.takeIf(String::isNotEmpty)
            return ServerCapabilitiesSnapshot(
                runtimeCapabilities = runtimeCaps,
                apiFeatures = features,
                apiEndpoints = endpoints,
                reportedVersion = version,
                runtimeMode = runtimeMode,
            )
        }
    }
}

private fun JSONArray?.toCleanStringSet(): Set<String> {
    if (this == null) return emptySet()
    return buildSet(length()) {
        for (index in 0 until length()) {
            val item = (opt(index) as? String)?.trim()
            if (!item.isNullOrEmpty()) add(item)
        }
    }
}

/**
 * Capability-driven feature matrix (BLIND-08).
 * Explicit server capability advertisements (`runtime.describe.capabilities` and `/v1/capabilities`)
 * always take precedence over raw semver strings; semver bounds remain strictly as a safe fallback
 * for legacy servers that omit capability flags.
 */
internal data class HermesFeatures(
    private val patch: Int? = null,
    private val connectionIssue: String? = null,
    val capabilities: ServerCapabilitiesSnapshot? = null,
) {
    val structuredReply get() = supports(HermesCapabilityKey.STRUCTURED_REPLY, fallbackPatch = 8)
    val mediaInput get() = supports(HermesCapabilityKey.MEDIA_INPUT, fallbackPatch = 7)
    val targetedReplacement get() = supports(HermesCapabilityKey.TARGETED_REPLACEMENT, fallbackPatch = 7)
    val promptSuggestions get() = supports(HermesCapabilityKey.PROMPT_SUGGESTIONS, fallbackPatch = 7)
    val goalEdit get() = supports(HermesCapabilityKey.GOAL_EDIT, fallbackPatch = 8)
    val projectSharing get() = supports(HermesCapabilityKey.PROJECT_SHARING, fallbackPatch = 8)
    val providerUsage get() = supports(HermesCapabilityKey.PROVIDER_USAGE, fallbackPatch = 4)
    val promptHistory get() = supports(HermesCapabilityKey.PROMPT_HISTORY, fallbackPatch = 8)
    val queueHoldResume get() = supports(HermesCapabilityKey.QUEUE_HOLD_RESUME, fallbackPatch = 8)
    val runSteer get() = supports(HermesCapabilityKey.RUN_STEER, fallbackPatch = 7)
    val runStop get() = supports(HermesCapabilityKey.RUN_STOP, fallbackPatch = 4)
    val inlineEditTruncate get() = supports(HermesCapabilityKey.INLINE_EDIT_TRUNCATE, fallbackPatch = 7)
    val batchSessionMutations get() = supports(HermesCapabilityKey.BATCH_SESSION_MUTATIONS, fallbackPatch = 7)
    val clarifyBatch get() = supports(HermesCapabilityKey.CLARIFY_BATCH, fallbackPatch = 8)
    val slashExecAttachments get() = supports(HermesCapabilityKey.SLASH_EXEC_ATTACHMENTS, fallbackPatch = 8)
    val durableAdmission get() = supports(HermesCapabilityKey.DURABLE_ADMISSION, fallbackPatch = 8)

    val unavailable: String
        get() =
            connectionIssue
                ?: if (capabilities?.hasExplicitSignals == true) {
                    "当前服务未启用此能力"
                } else if (patch == null) {
                    "暂时无法核实服务版本"
                } else {
                    "当前服务版本不支持"
                }

    fun supports(
        key: HermesCapabilityKey,
        fallbackPatch: Int? = null,
    ): Boolean {
        if (connectionIssue != null) return false
        capabilities?.explicitSupport(key)?.let { return it }
        return fallbackPatch != null && allows(fallbackPatch)
    }

    fun withCapabilities(snapshot: ServerCapabilitiesSnapshot?): HermesFeatures {
        if (snapshot == null) return this
        val merged = capabilities?.merge(snapshot) ?: snapshot
        val resolvedPatch = patch ?: snapshot.reportedVersion?.let { parsePatch(it) }
        return copy(patch = resolvedPatch, capabilities = merged)
    }

    fun withProbeResult(
        key: HermesCapabilityKey,
        supported: Boolean,
    ): HermesFeatures {
        val current = capabilities ?: ServerCapabilitiesSnapshot()
        return copy(
            capabilities = current.copy(featureOverrides = current.featureOverrides + (key to supported)),
        )
    }

    fun sharingIssue(authenticated: Boolean): String? =
        when {
            !projectSharing -> unavailable
            !authenticated -> "尚未核实登录身份"
            else -> null
        }

    fun replacementIssue(
        permitted: Boolean,
        connected: Boolean,
        available: Boolean,
    ): String? =
        when {
            !permitted -> "当前无权替代此任务"
            !targetedReplacement -> unavailable
            !connected -> "尚未连接原任务"
            !available -> "当前任务不允许替代"
            else -> null
        }

    private fun allows(required: Int): Boolean = patch != null && patch >= required

    companion object {
        // The on-device runtime is pinned to Hermes v1.1.1 with full native capabilities.
        val embedded = HermesFeatures(patch = Int.MAX_VALUE, capabilities = ServerCapabilitiesSnapshot.embedded)

        fun fromHealth(
            health: ServerHealthSnapshot?,
            capabilities: ServerCapabilitiesSnapshot? = null,
        ): HermesFeatures =
            when (health?.state) {
                ServerHealthState.UNREACHABLE -> HermesFeatures(connectionIssue = "离线，无法连接服务", capabilities = capabilities)
                ServerHealthState.GATEWAY_STOPPED ->
                    HermesFeatures(
                        connectionIssue = ServerHealthState.GATEWAY_STOPPED.label,
                        capabilities = capabilities,
                    )
                ServerHealthState.CHECKING -> HermesFeatures(connectionIssue = "正在核实服务版本", capabilities = capabilities)
                else -> parse(health?.version ?: capabilities?.reportedVersion, capabilities)
            }

        fun fromCapabilities(
            capabilities: ServerCapabilitiesSnapshot,
            health: ServerHealthSnapshot? = null,
        ): HermesFeatures =
            if (health != null) {
                fromHealth(health, capabilities)
            } else {
                parse(capabilities.reportedVersion, capabilities)
            }

        private val release = Regex("""v?(\d{1,4})\.(\d{1,4})\.(\d{1,4})""")

        private fun parsePatch(version: String?): Int? {
            val values = release.matchEntire(version?.trim().orEmpty())?.groupValues ?: return null
            val major = values[1].toInt()
            val minor = values[2].toInt()
            return when {
                major < 1 -> -1
                major > 1 || minor > 0 -> Int.MAX_VALUE
                else -> values[3].toInt()
            }
        }

        fun parse(
            version: String?,
            capabilities: ServerCapabilitiesSnapshot? = null,
        ): HermesFeatures = HermesFeatures(patch = parsePatch(version), capabilities = capabilities)
    }
}

/**
 * Lightweight read-only client for upstream `GET /v1/capabilities`.
 * Returns `null` fail-soft on 404/405/501 so legacy servers seamlessly fall back to semver checks.
 */
internal class ServerCapabilitiesClient(
    private val base: HttpUrl,
    client: OkHttpClient,
    private val identity: () -> NativeAccountIdentity?,
) {
    private val readHttp =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()

    suspend fun fetchApiCapabilities(): ServerCapabilitiesSnapshot? {
        val owner = identity() ?: throw ApiException("请重新登录", 401)
        val url = requireNotNull(base.resolve("/v1/capabilities"))
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .build()
        return suspendCancellableCoroutine { continuation ->
            val call = readHttp.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) = continuation.resumeWith(Result.failure(ApiException("暂时无法读取服务端能力声明", 503, retryable = true)))

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use {
                                    when (it.code) {
                                        200 -> {
                                            val parsed = it.readCapabilityJson() as? JSONObject ?: throw ApiException("能力声明格式无效", 502)
                                            if (identity() != owner) throw ApiException("登录状态已更改", 401)
                                            ServerCapabilitiesSnapshot.fromApiServerCapabilities(parsed)
                                        }
                                        404, 405, 501 -> null
                                        401 -> throw ApiException("登录已过期，请重新登录", 401)
                                        403 -> throw ApiException("当前账号无权读取服务能力", 403)
                                        else -> throw ApiException("读取服务端能力失败", it.code, retryable = true)
                                    }
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> throw error
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw ApiException("能力声明格式无效", 502)
                                    is IOException -> throw ApiException("暂时无法读取服务端能力声明", 503, retryable = true)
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

internal fun Wave2WorkspaceController.hermesFeatures(
    api: Api,
    capabilities: ServerCapabilitiesSnapshot? = null,
): HermesFeatures {
    if (api.phone != null) return HermesFeatures.embedded.withCapabilities(capabilities)
    val health = serverHealthByOrigin[api.origin.toString()]
    return HermesFeatures.fromHealth(health, capabilities)
}
