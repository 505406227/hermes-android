package app.hermes.android

import androidx.compose.runtime.Immutable
import app.hermes.android.gateway.Provider
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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

private const val MAX_PROVIDER_HTTP_BYTES: Long = 1024L * 1024L
private val providerSegmentPattern = Regex("[A-Za-z0-9][A-Za-z0-9._:@-]{0,127}")
private val envVarNamePattern = Regex("[A-Za-z_][A-Za-z0-9_]{0,127}")
private val envRefTemplatePattern = Regex("""^\$\{[^}]+\}$""")

internal fun isRedactedSecretPreview(value: String): Boolean {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return false
    return trimmed.startsWith("«redacted") ||
        Regex(""".{4}\.\.\..{4}""").matches(trimmed) ||
        trimmed == "***" ||
        trimmed == "••••••••" ||
        "••••" in trimmed ||
        trimmed.startsWith("...") ||
        trimmed.endsWith("...") ||
        envRefTemplatePattern.matches(trimmed)
}

@Immutable
internal data class CustomEndpointModelDetail(
    val id: String,
    val canonicalModel: String? = null,
    val reasoningEffort: String? = null,
)

@Immutable
internal data class CustomEndpointEntry(
    val id: String,
    val name: String,
    val baseUrl: String,
    val model: String,
    val models: List<String> = emptyList(),
    val apiMode: String = "",
    val contextLength: Int? = null,
    val discoverModels: Boolean = true,
    val hasApiKey: Boolean = false,
    val apiKeyPreview: String? = null,
    val isCurrent: Boolean = false,
    val source: String = "providers",
)

@Immutable
internal data class CustomEndpointsSnapshot(
    val endpoints: List<CustomEndpointEntry>,
    val currentProvider: String = "",
    val currentModel: String = "",
    val currentBaseUrl: String = "",
)

internal data class CustomEndpointDraft(
    val id: String = "",
    val name: String,
    val baseUrl: String,
    val model: String,
    /** Null = keep stored key unchanged; blank = clear stored key; non-blank = set new key. */
    val apiKey: String? = null,
    /** Null = leave unchanged; "" = auto-detect; or one of chat_completions|codex_responses|anthropic_messages. */
    val apiMode: String? = null,
    val contextLength: Int? = null,
    val includeContextLength: Boolean = false,
    val discoverModels: Boolean = true,
    val makeDefault: Boolean = false,
    val models: List<String>? = null,
    val modelDetails: List<CustomEndpointModelDetail>? = null,
) {
    override fun toString(): String =
        "CustomEndpointDraft(id=$id, name=$name, baseUrl=$baseUrl, model=$model, apiMode=$apiMode, hasApiKey=${!apiKey.isNullOrEmpty()})"
}

@Immutable
internal data class CustomEndpointMutationResult(
    val ok: Boolean,
    val id: String,
    val snapshot: CustomEndpointsSnapshot,
)

@Immutable
internal data class CustomEndpointActivationResult(
    val ok: Boolean,
    val provider: String,
    val model: String,
)

@Immutable
internal data class EndpointValidationResult(
    val ok: Boolean,
    val reachable: Boolean,
    val message: String,
    val models: List<String> = emptyList(),
    val modelDetails: List<CustomEndpointModelDetail> = emptyList(),
    val transportChecked: String = "",
    val resolvedBaseUrl: String = "",
)

/** Upstream custom-endpoint validation tries /models and an optional small POST.
 * Non-404 responses (including 401/429) and transport timeouts can still produce
 * ok=true. This evidence is never proof of a successful inference. */
internal fun EndpointValidationResult.discoverySummary(): String =
    when {
        !reachable -> "无法核对模型目录。检查地址和实例网络。"
        models.isEmpty() && !ok -> discoveryFailureText()
        models.isEmpty() -> "未读到模型。可手动输入模型 ID。"
        !ok -> "已读到 ${models.size} 个模型。协议未通过，请核对接口类型。"
        else -> "已读到 ${models.size} 个模型。尚未确认对话可用。"
    }

internal fun EndpointValidationResult.credentialSummary(): String =
    when {
        !reachable && ok -> "未提供在线校验。可先保存，再通过对话核对。"
        !reachable -> "实例无法核对密钥。请检查网络。"
        !ok -> discoveryFailureText()
        // Upstream returns the same success envelope for 2xx and 429.
        else -> "服务商已响应。密钥可能仍受限，尚未确认额度或对话可用。"
    }

internal fun checkedEndpointOrigin(raw: String): HttpUrl? =
    raw
        .trim()
        .takeIf { value ->
            (value.startsWith("https://", true) || value.startsWith("http://", true)) &&
                value.none { it == '\\' || it.isWhitespace() || it.isISOControl() }
        }?.toHttpUrlOrNull()
        ?.takeIf {
            it.username.isBlank() && it.password.isBlank() && it.query == null && it.fragment == null
        }?.resolve("/")

/** The API may resolve only the typed endpoint's /v1 variant, never another host. */
internal fun resolvedDiscoveryBase(
    typed: String,
    suggested: String,
): String? {
    val base = typed.trim().trimEnd('/')
    val candidate = suggested.trim().trimEnd('/')
    val origin = checkedEndpointOrigin(base) ?: return null
    if (candidate.isEmpty() || checkedEndpointOrigin(candidate) != origin) return null
    val alternate = if (base.endsWith("/v1", true)) base.dropLast(3).trimEnd('/') else "$base/v1"
    return candidate.takeIf { it == base || it == alternate }
}

@Immutable
internal data class ProviderEnvVarStatus(
    val key: String,
    val isSet: Boolean,
    val redactedValue: String,
    val description: String = "",
    val provider: String = "",
    val providerLabel: String = "",
    val isPassword: Boolean = true,
    val advanced: Boolean = false,
    val custom: Boolean = false,
)

@Immutable
internal data class OAuthProviderStatus(
    val id: String,
    val name: String,
    val flow: String,
    val cliCommand: String = "",
    val docsUrl: String = "",
    val disconnectHint: String? = null,
    val disconnectCommand: String? = null,
    val disconnectable: Boolean = false,
    val loggedIn: Boolean = false,
    val source: String = "",
    val sourceLabel: String = "",
    val tokenPreview: String? = null,
    val expiresAt: String? = null,
    val hasRefreshToken: Boolean = false,
    val lastRefresh: String? = null,
    val inherited: Boolean = false,
    val freeTier: Boolean = false,
    val accountTier: String? = null,
    val authVerified: Boolean? = null,
    val error: String? = null,
    val cliLogin: Boolean = false,
    val multiAccount: Boolean = false,
)

@Immutable
internal data class OAuthStartSession(
    val sessionId: String,
    val flow: String,
    val userCode: String = "",
    val verificationUrl: String = "",
    val expiresInSeconds: Int = 0,
    val pollIntervalSeconds: Int = 5,
)

@Immutable
internal data class OAuthSubmitResult(
    val ok: Boolean,
    val status: String,
    val message: String = "",
)

@Immutable
internal data class OAuthPollResult(
    val sessionId: String,
    val status: String,
    val errorMessage: String? = null,
    val expiresAtEpochSec: Double? = null,
    val reason: String? = null,
    val accountEmail: String? = null,
    val model: String? = null,
    val handoff: String? = null,
    val retryable: Boolean = false,
    val retryAfterSeconds: Int? = null,
    val verificationUrl: String = "",
)

@Immutable
internal data class NousHandoffStatus(
    val status: String,
    val updatedAt: String? = null,
    val message: String = "",
    val moved: Boolean = false,
    val reconnectRequired: Boolean = false,
)

@Immutable
internal data class OAuthPooledAccount(
    val id: String,
    val label: String,
    val status: String = "",
    val email: String? = null,
    val isCurrent: Boolean = false,
    val canSignIn: Boolean = false,
)

@Immutable
internal data class CredentialPoolEntry(
    val index: Int,
    val id: String,
    val label: String,
    val authType: String,
    val source: String,
    val priority: Int = 0,
    val lastStatus: String = "",
    val requestCount: Long = 0L,
    val tokenPreview: String = "",
    val hasRefresh: Boolean = false,
)

@Immutable
internal data class CredentialPoolGroup(
    val provider: String,
    val entries: List<CredentialPoolEntry>,
)

@Immutable
internal data class CredentialPoolMutationResult(
    val ok: Boolean,
    val provider: String,
    val count: Int,
    val cleaned: List<String> = emptyList(),
    val hints: List<String> = emptyList(),
)

internal sealed interface OAuthPollAction {
    data class Continue(
        val delaySeconds: Int,
    ) : OAuthPollAction

    data object Approved : OAuthPollAction

    data class TerminalFailure(
        val message: String,
    ) : OAuthPollAction
}

/**
 * Evaluates a poll response for device-code/OAuth flows, honoring RFC 8628 `slow_down` backoff
 * and retryable transient states without aborting prematurely.
 */
internal fun nextOAuthPollAction(
    result: OAuthPollResult,
    currentIntervalSeconds: Int,
): OAuthPollAction {
    val safeInterval = currentIntervalSeconds.coerceIn(2, Int.MAX_VALUE - 5)
    val status = result.status.trim().lowercase()
    val reason =
        result.reason
            ?.trim()
            ?.lowercase()
            .orEmpty()
    return when {
        status == "approved" -> OAuthPollAction.Approved
        status == "slow_down" || reason == "slow_down" -> {
            val backedOff =
                maxOf(
                    safeInterval + 5,
                    result.retryAfterSeconds ?: (safeInterval + 5),
                ).coerceAtLeast(5)
            OAuthPollAction.Continue(backedOff)
        }
        status == "pending" -> {
            val nextDelay = maxOf(result.retryAfterSeconds ?: 0, safeInterval)
            OAuthPollAction.Continue(nextDelay)
        }
        result.retryable && status !in setOf("denied", "cancelled", "expired") -> {
            val nextDelay = maxOf(result.retryAfterSeconds ?: 0, safeInterval)
            OAuthPollAction.Continue(nextDelay)
        }
        else -> {
            OAuthPollAction.TerminalFailure(
                result.errorMessage?.takeIf { it.isNotBlank() } ?: "授权未完成（状态：${result.status}）",
            )
        }
    }
}

/**
 * Full v1.0.8 Provider Management REST client covering:
 * - `/api/providers/custom-endpoints` (GET, POST, `/activate`, DELETE, `/validate`)
 * - `/api/providers/validate` & `/api/env`
 * - `/api/providers/oauth` (list, `/start`, `/submit`, `/poll/{sid}`, `/sessions/{sid}`, `/nous/handoff`, `/accounts`, disconnect)
 * - `/api/credentials/pool` (list, add, remove by 1-based index)
 */
internal class ProviderManagementClient(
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
            .callTimeout(30, TimeUnit.SECONDS)
            .build()

    suspend fun listCustomEndpoints(profile: String? = currentProfile()): CustomEndpointsSnapshot {
        val url = buildUrl("/api/providers/custom-endpoints", profile)
        val obj = executeJsonObject(url, method = "GET")
        return parseCustomEndpointsSnapshot(obj)
    }

    suspend fun upsertCustomEndpoint(
        draft: CustomEndpointDraft,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): CustomEndpointMutationResult {
        val cleanName = draft.name.trim()
        val cleanBase = draft.baseUrl.trim().trimEnd('/')
        val cleanModel = draft.model.trim()
        if (cleanName.isEmpty()) throw ApiException("请填写自定义端点名称", 400)
        if (checkedEndpointOrigin(cleanBase) == null) {
            throw ApiException("请填写包含 http:// 或 https:// 的有效接口地址", 400)
        }
        if (cleanModel.isEmpty()) throw ApiException("请填写默认模型 ID", 400)
        if (draft.apiKey != null && isRedactedSecretPreview(draft.apiKey)) {
            throw ApiException("不能将脱敏预览值作为真实密钥保存", 400)
        }
        if (draft.apiMode != null && draft.apiMode.isNotEmpty() && draft.apiMode !in Provider.VALID_API_MODES) {
            throw ApiException("不支持的接口协议：${draft.apiMode}", 400)
        }

        val body =
            JSONObject()
                .put("id", draft.id.trim())
                .put("name", cleanName)
                .put("base_url", cleanBase)
                .put("model", cleanModel)
                .put("discover_models", draft.discoverModels)
                .put("make_default", draft.makeDefault)
                .apply {
                    if (draft.apiKey != null) put("api_key", draft.apiKey.trim())
                    if (draft.apiMode != null) put("api_mode", draft.apiMode)
                    if (draft.includeContextLength) {
                        put("context_length", draft.contextLength ?: JSONObject.NULL)
                    }
                    if (draft.models != null) {
                        put("models", JSONArray(draft.models.map(String::trim).filter(String::isNotEmpty)))
                    }
                    if (draft.modelDetails != null) {
                        put(
                            "model_details",
                            JSONArray(
                                draft.modelDetails.map { detail ->
                                    JSONObject()
                                        .put("id", detail.id.trim())
                                        .apply {
                                            detail.canonicalModel
                                                ?.trim()
                                                ?.takeIf { it.isNotEmpty() }
                                                ?.let { put("canonical_model", it) }
                                            detail.reasoningEffort
                                                ?.trim()
                                                ?.takeIf { it.isNotEmpty() }
                                                ?.let { put("reasoning_effort", it) }
                                        }
                                },
                            ),
                        )
                    }
                }
        val url = buildUrl("/api/providers/custom-endpoints", profile)
        val obj = executeJsonObject(url, method = "POST", body = body, beforeSend = beforeSend)
        return CustomEndpointMutationResult(
            ok = obj.opt("ok") == true,
            id = obj.nativeText("id"),
            snapshot = parseCustomEndpointsSnapshot(obj),
        )
    }

    suspend fun activateCustomEndpoint(
        endpointId: String,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): CustomEndpointActivationResult {
        val safeId = requireSegment(endpointId, "端点标识")
        val url =
            buildUrlBuilder("/api/providers/custom-endpoints", profile)
                .addPathSegment(safeId)
                .addPathSegment("activate")
                .build()
        val obj = executeJsonObject(url, method = "POST", body = JSONObject(), beforeSend = beforeSend)
        return CustomEndpointActivationResult(
            ok = obj.opt("ok") == true,
            provider = obj.nativeText("provider"),
            model = obj.nativeText("model"),
        )
    }

    suspend fun deleteCustomEndpoint(
        endpointId: String,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): CustomEndpointsSnapshot {
        val safeId = requireSegment(endpointId, "端点标识")
        val url =
            buildUrlBuilder("/api/providers/custom-endpoints", profile)
                .addPathSegment(safeId)
                .build()
        val obj = executeJsonObject(url, method = "DELETE", beforeSend = beforeSend)
        if (obj.opt("ok") != true || obj.optJSONArray("endpoints") == null) {
            throw ApiException("未确认删除结果。请刷新接口列表。", 409)
        }
        return parseCustomEndpointsSnapshot(obj)
    }

    suspend fun validateCustomEndpoint(
        baseUrl: String,
        model: String = "",
        apiKey: String? = null,
        apiMode: String? = null,
        name: String = "validate",
    ): EndpointValidationResult {
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (checkedEndpointOrigin(cleanBase) == null) throw ApiException("请填写接口地址，不要包含账号、密钥或查询参数。", 400)
        if (apiKey != null && isRedactedSecretPreview(apiKey)) {
            throw ApiException("不能使用脱敏预览值进行连通性校验", 400)
        }
        val body =
            JSONObject()
                .put("name", name.trim().ifEmpty { "validate" })
                .put("base_url", cleanBase)
                .put("model", model.trim())
                .apply {
                    if (!apiKey.isNullOrBlank()) put("api_key", apiKey.trim())
                    if (apiMode != null) put("api_mode", apiMode)
                }
        val url = requireNotNull(origin.resolve("/api/providers/custom-endpoints/validate"))
        val observation =
            access?.let { owner ->
                owner.verify()
                val route =
                    owner.services.downstream(
                        ServiceId.MODEL_DISCOVERY,
                        ServiceAction.DISCOVER,
                        ServiceScope.of(cleanBase, apiMode),
                        owner.profile,
                    )
                owner.services.requireRead(route, manual = true)
                owner.services.begin(route)
            }
        val result = parseValidationResult(executeJsonObject(url, method = "POST", body = body))
        if (result.resolvedBaseUrl.isNotBlank() && resolvedDiscoveryBase(cleanBase, result.resolvedBaseUrl) == null) {
            observation?.failure(ServiceIssue.INVALID_RESPONSE)
            throw ApiException("返回地址与测试接口不符。未采用返回的目录。请核对接口和用量。", 409)
        }
        val failure = result.discoveryIssue()
        when {
            result.reachable && result.models.isNotEmpty() -> observation?.success()
            failure != null -> observation?.failure(failure)
            else -> observation?.unknown()
        }
        return result
    }

    suspend fun validateProviderCredential(
        envKey: String,
        value: String,
        apiKey: String = "",
        profile: String? = currentProfile(),
    ): EndpointValidationResult {
        val cleanKey = requireEnvVarName(envKey)
        val cleanValue = value.trim()
        if (cleanValue.isEmpty()) throw ApiException("请先输入密钥或地址", 400)
        if (isRedactedSecretPreview(cleanValue)) {
            throw ApiException("不能校验脱敏预览值，请输入真实密钥", 400)
        }
        val body =
            JSONObject()
                .put("key", cleanKey)
                .put("value", cleanValue)
                .apply {
                    if (apiKey.isNotBlank()) put("api_key", apiKey.trim())
                    validatedProfile(profile)?.let { put("profile", it) }
                }
        val url = requireNotNull(origin.resolve("/api/providers/validate"))
        val observation =
            access?.let { owner ->
                owner.verify()
                val route =
                    owner.services.downstream(
                        ServiceId.MODEL_DISCOVERY,
                        ServiceAction.CHECK,
                        ServiceScope.of(cleanKey),
                        owner.profile,
                    )
                owner.services.requireRead(route, manual = true)
                owner.services.begin(route)
            }
        val result = parseValidationResult(executeJsonObject(url, method = "POST", body = body))
        val failure = result.discoveryIssue()
        when {
            failure != null -> observation?.failure(failure)
            // A positive envelope also covers rate limits. Preserve uncertainty.
            else -> observation?.unknown()
        }
        return result
    }

    suspend fun listProviderEnvStatus(profile: String? = currentProfile()): Map<String, ProviderEnvVarStatus> {
        val url = buildUrl("/api/env", profile)
        val obj = executeJsonObject(url, method = "GET")
        return buildMap {
            for (key in obj.keys()) {
                val row = obj.optJSONObject(key) ?: continue
                put(
                    key,
                    ProviderEnvVarStatus(
                        key = key,
                        isSet = row.optBoolean("is_set", false),
                        redactedValue = row.nativeText("redacted_value"),
                        description = sanitizeFreeTextHostPaths(row.nativeText("description")),
                        provider = row.nativeText("provider"),
                        providerLabel = row.nativeText("provider_label"),
                        isPassword = row.optBoolean("is_password", true),
                        advanced = row.optBoolean("advanced", false),
                        custom = row.optBoolean("custom", false),
                    ),
                )
            }
        }
    }

    suspend fun saveProviderEnvVar(
        envKey: String,
        value: String,
        providerSetup: Boolean = true,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ) {
        val cleanKey = requireEnvVarName(envKey)
        val cleanValue = value.trim()
        if (cleanValue.isEmpty()) throw ApiException("环境变量值不能为空", 400)
        if (isRedactedSecretPreview(cleanValue)) {
            throw ApiException("不能将脱敏预览值写入密钥存储", 400)
        }
        val body =
            JSONObject()
                .put("key", cleanKey)
                .put("value", cleanValue)
                .put("provider_setup", providerSetup)
                .apply { validatedProfile(profile)?.let { put("profile", it) } }
        val url = buildUrl("/api/env", profile)
        val result = executeJsonObject(url, method = "PUT", body = body, beforeSend = beforeSend)
        if (result.opt("ok") != true) throw ApiException("未确认保存结果。请刷新后核对。", 409)
    }

    /** Persists structured provider config fields (e.g. `vertex`, `bedrock`, `providers.<id>`) via `PUT /api/config`. */
    suspend fun saveProviderConfigPatch(
        configPatch: JSONObject,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ) {
        if (configPatch.length() == 0) throw ApiException("配置更新内容不能为空", 400)
        val body =
            JSONObject()
                .put("config", configPatch)
                .apply { validatedProfile(profile)?.let { put("profile", it) } }
        val url = buildUrl("/api/config", profile)
        val result = executeJsonObject(url, method = "PUT", body = body, beforeSend = beforeSend)
        if (result.opt("ok") != true) throw ApiException("未确认保存结果。请刷新后核对。", 409)
    }

    suspend fun listOAuthProviders(profile: String? = currentProfile()): List<OAuthProviderStatus> {
        val url = buildUrl("/api/providers/oauth", profile)
        val obj = executeJsonObject(url, method = "GET")
        val rows = obj.optJSONArray("providers") ?: throw ApiException("未取得服务商列表。请刷新。", 409)
        return buildList {
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val id = row.nativeText("id").trim()
                if (id.isEmpty()) continue
                val status = row.optJSONObject("status") ?: JSONObject()
                add(
                    OAuthProviderStatus(
                        id = id,
                        name = row.nativeText("name").ifBlank { id },
                        flow = row.nativeText("flow").ifBlank { "external" },
                        cliCommand = row.nativeText("cli_command"),
                        docsUrl = row.nativeText("docs_url"),
                        disconnectHint = row.nativeText("disconnect_hint").ifBlank { null },
                        disconnectCommand = row.nativeText("disconnect_command").ifBlank { null },
                        disconnectable = row.optBoolean("disconnectable", false),
                        loggedIn = status.optBoolean("logged_in", false),
                        source = status.nativeText("source"),
                        sourceLabel = sanitizeFreeTextHostPaths(status.nativeText("source_label")),
                        tokenPreview = status.nativeText("token_preview").ifBlank { null },
                        expiresAt = status.nativeText("expires_at").ifBlank { null },
                        hasRefreshToken = status.optBoolean("has_refresh_token", false),
                        lastRefresh = status.nativeText("last_refresh").ifBlank { null },
                        inherited = status.optBoolean("inherited", false),
                        freeTier = status.optBoolean("free_tier", false),
                        accountTier = status.nativeText("account_tier").ifBlank { null },
                        authVerified = status.opt("auth_verified") as? Boolean,
                        cliLogin = row.optJSONObject("cli_login") != null,
                        multiAccount = row.optJSONObject("cli_login")?.opt("accounts") == true,
                        error = status.nativeText("error").ifBlank { null },
                    ),
                )
            }
        }
    }

    suspend fun startOAuthLogin(
        providerId: String,
        account: String? = null,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): OAuthStartSession {
        val safeId = requireSegment(providerId, "OAuth 服务商")
        val url =
            buildUrlBuilder("/api/providers/oauth", profile)
                .addPathSegment(safeId)
                .addPathSegment("start")
                .build()
        val body =
            if (!account.isNullOrBlank()) {
                JSONObject().put("account", account.trim())
            } else {
                JSONObject()
            }
        val obj = executeJsonObject(url, method = "POST", body = body, beforeSend = beforeSend)
        val sessionId = requireSegment(obj.nativeText("session_id"), "授权会话")
        if (obj.has("provider") && obj.opt("provider") != safeId || obj.opt("ok") == false) {
            throw ApiException("授权服务商已变化。请刷新后重试。", 409)
        }
        return OAuthStartSession(
            sessionId = sessionId,
            flow = obj.nativeText("flow").ifBlank { "device_code" },
            userCode = obj.nativeText("user_code"),
            verificationUrl = obj.nativeText("verification_url").ifBlank { obj.nativeText("auth_url") },
            expiresInSeconds = obj.nativeInteger("expires_in")?.toInt()?.coerceAtLeast(0) ?: 0,
            pollIntervalSeconds = obj.nativeInteger("poll_interval")?.toInt()?.coerceAtLeast(1) ?: 5,
        )
    }

    suspend fun submitOAuthCode(
        providerId: String,
        sessionId: String,
        code: String,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): OAuthSubmitResult {
        val safeProvider = requireSegment(providerId, "OAuth 服务商")
        val safeSession = requireSegment(sessionId, "OAuth 会话")
        val cleanCode = code.trim()
        if (cleanCode.isEmpty() || cleanCode.any { it.isISOControl() }) {
            throw ApiException("请填写一行授权码或回调链接。", 400)
        }
        val url =
            buildUrlBuilder("/api/providers/oauth", profile)
                .addPathSegment(safeProvider)
                .addPathSegment("submit")
                .build()
        val body = JSONObject().put("session_id", safeSession).put("code", cleanCode)
        val obj = executeJsonObject(url, method = "POST", body = body, beforeSend = beforeSend)
        if (obj.has("session_id") &&
            obj.opt("session_id") != safeSession ||
            obj.has("provider") &&
            obj.opt("provider") != safeProvider
        ) {
            throw ApiException("授权对象已变化。请重新核对。", 409)
        }
        return OAuthSubmitResult(
            ok = obj.opt("ok") == true,
            status = obj.nativeText("status"),
            message = sanitizeFreeTextHostPaths(obj.nativeText("message").ifBlank { obj.nativeText("error_message") }),
        )
    }

    suspend fun pollOAuthSession(
        providerId: String,
        sessionId: String,
        waitSeconds: Double = 0.0,
        profile: String? = currentProfile(),
    ): OAuthPollResult {
        val safeProvider = requireSegment(providerId, "OAuth 服务商")
        val safeSession = requireSegment(sessionId, "OAuth 会话")
        val builder =
            buildUrlBuilder("/api/providers/oauth", profile)
                .addPathSegment(safeProvider)
                .addPathSegment("poll")
                .addPathSegment(safeSession)
        if (waitSeconds > 0.0) {
            builder.addQueryParameter("wait", waitSeconds.coerceAtMost(25.0).toString())
        }
        val obj = executeJsonObject(builder.build(), method = "GET")
        if (obj.opt("session_id") != safeSession ||
            obj.has("provider") &&
            obj.opt("provider") != safeProvider ||
            obj.nativeText("status").isBlank()
        ) {
            throw ApiException("授权会话已变化。请返回服务商重新核对。", 409)
        }
        return OAuthPollResult(
            sessionId = obj.nativeText("session_id").ifBlank { safeSession },
            status = obj.nativeText("status").ifBlank { "pending" },
            errorMessage = obj.nativeText("error_message").ifBlank { null }?.let(::sanitizeFreeTextHostPaths),
            expiresAtEpochSec = (obj.opt("expires_at") as? Number)?.toDouble(),
            reason = obj.nativeText("reason").ifBlank { null },
            accountEmail = obj.nativeText("account_email").ifBlank { null },
            model = obj.nativeText("model").ifBlank { null },
            handoff = obj.nativeText("handoff").ifBlank { null },
            retryable = obj.optBoolean("retryable", false),
            retryAfterSeconds = obj.nativeInteger("retry_after")?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt(),
            verificationUrl = obj.nativeText("auth_url"),
        )
    }

    suspend fun cancelOAuthSession(
        sessionId: String,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): Boolean {
        val safeSession = requireSegment(sessionId, "OAuth 会话")
        val url =
            buildUrlBuilder("/api/providers/oauth/sessions", profile)
                .addPathSegment(safeSession)
                .build()
        val obj = executeJsonObject(url, method = "DELETE", beforeSend = beforeSend)
        return obj.opt("ok") == true && (!obj.has("session_id") || obj.opt("session_id") == safeSession)
    }

    suspend fun getNousHandoffStatus(
        since: String? = null,
        waitSeconds: Double = 0.0,
        profile: String? = currentProfile(),
    ): NousHandoffStatus {
        val builder = buildUrlBuilder("/api/providers/oauth/nous/handoff", profile)
        if (!since.isNullOrBlank()) builder.addQueryParameter("since", since.trim())
        if (waitSeconds > 0.0) builder.addQueryParameter("wait", waitSeconds.coerceAtMost(25.0).toString())
        val obj = executeJsonObject(builder.build(), method = "GET")
        val state = obj.nativeText("state").ifBlank { obj.nativeText("status") }
        if (state.isBlank()) throw ApiException("没有取得转接状态。请稍后核对。", 409)
        return NousHandoffStatus(
            status = state,
            updatedAt = obj.nativeText("updated_at").ifBlank { null },
            message = sanitizeFreeTextHostPaths(obj.nativeText("message")),
            moved =
                obj.optBoolean("moved", false) ||
                    (obj.nativeText("connectors_kind") in setOf("moved", "swapped") && obj.stringList("moved_toolkits").isNotEmpty()),
            reconnectRequired =
                obj.optBoolean("reconnect", false) ||
                    obj.optBoolean("reconnect_required", false) ||
                    obj.stringList("dropped_toolkits").isNotEmpty() ||
                    obj.nativeText("connectors_kind") == "conflict",
        )
    }

    suspend fun listOAuthAccounts(
        providerId: String,
        profile: String? = currentProfile(),
    ): List<OAuthPooledAccount> {
        val safeProvider = requireSegment(providerId, "OAuth 服务商")
        val url =
            buildUrlBuilder("/api/providers/oauth", profile)
                .addPathSegment(safeProvider)
                .addPathSegment("accounts")
                .build()
        val obj = executeJsonObject(url, method = "GET")
        if (obj.has("provider") && obj.opt("provider") != safeProvider) throw ApiException("服务商已变化。请重新打开。", 409)
        val rows = obj.optJSONArray("accounts") ?: throw ApiException("未取得账号列表。请刷新。", 409)
        return buildList {
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val id = row.nativeText("id").trim()
                if (id.isEmpty()) continue
                add(
                    OAuthPooledAccount(
                        id = id,
                        label = row.nativeText("label").ifBlank { id },
                        status = row.nativeText("status").ifBlank { row.nativeText("state") },
                        canSignIn = row.opt("can_sign_in") == true,
                        email = row.nativeText("email").ifBlank { null },
                        isCurrent = row.optBoolean("is_current", false) || row.optBoolean("current", false),
                    ),
                )
            }
        }
    }

    suspend fun removeOAuthAccount(
        providerId: String,
        entryId: String,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): Boolean {
        val safeProvider = requireSegment(providerId, "OAuth 服务商")
        val safeEntry = requireSegment(entryId, "账号标识")
        val url =
            buildUrlBuilder("/api/providers/oauth", profile)
                .addPathSegment(safeProvider)
                .addPathSegment("accounts")
                .addPathSegment(safeEntry)
                .build()
        val obj = executeJsonObject(url, method = "DELETE", beforeSend = beforeSend)
        return obj.opt("ok") == true && (!obj.has("provider") || obj.opt("provider") == safeProvider)
    }

    suspend fun disconnectOAuthProvider(
        providerId: String,
        mode: String? = null,
        sub: String? = null,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): Boolean {
        val safeProvider = requireSegment(providerId, "OAuth 服务商")
        val builder =
            buildUrlBuilder("/api/providers/oauth", profile)
                .addPathSegment(safeProvider)
        if (!mode.isNullOrBlank()) builder.addQueryParameter("mode", mode.trim())
        if (!sub.isNullOrBlank()) builder.addQueryParameter("sub", sub.trim())
        val obj = executeJsonObject(builder.build(), method = "DELETE", beforeSend = beforeSend)
        return obj.opt("ok") == true && (!obj.has("provider") || obj.opt("provider") == safeProvider)
    }

    suspend fun listCredentialPool(profile: String? = currentProfile()): List<CredentialPoolGroup> {
        val url = buildUrl("/api/credentials/pool", profile)
        val obj = executeJsonObject(url, method = "GET")
        val rows = obj.optJSONArray("providers") ?: throw ApiException("未取得服务商列表。请刷新。", 409)
        return buildList {
            for (i in 0 until rows.length()) {
                val group = rows.optJSONObject(i) ?: continue
                val provider = group.nativeText("provider").trim()
                if (provider.isEmpty()) continue
                val rawEntries = group.optJSONArray("entries") ?: JSONArray()
                val entries =
                    buildList {
                        for (j in 0 until rawEntries.length()) {
                            val item = rawEntries.optJSONObject(j) ?: continue
                            val index = item.nativeInteger("index")?.toInt() ?: (j + 1)
                            if (index < 1) continue
                            add(
                                CredentialPoolEntry(
                                    index = index,
                                    id = item.nativeText("id"),
                                    label = item.nativeText("label").ifBlank { "key #$index" },
                                    authType = item.nativeText("auth_type").ifBlank { "api_key" },
                                    source = item.nativeText("source"),
                                    priority = item.nativeInteger("priority")?.toInt() ?: 0,
                                    lastStatus = item.nativeText("last_status"),
                                    requestCount = item.nativeInteger("request_count") ?: 0L,
                                    tokenPreview = item.nativeText("token_preview"),
                                    hasRefresh = item.optBoolean("has_refresh", false),
                                ),
                            )
                        }
                    }
                add(CredentialPoolGroup(provider = provider, entries = entries))
            }
        }
    }

    suspend fun addCredentialPoolEntry(
        provider: String,
        apiKey: String,
        label: String? = null,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): CredentialPoolMutationResult {
        val safeProvider = requireSegment(provider.lowercase(), "服务商标识")
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) throw ApiException("请输入要加入密钥池的 API 密钥", 400)
        if (isRedactedSecretPreview(cleanKey)) {
            throw ApiException("不能将脱敏预览值加入密钥池", 400)
        }
        val body =
            JSONObject()
                .put("provider", safeProvider)
                .put("api_key", cleanKey)
                .apply { label?.trim()?.takeIf { it.isNotEmpty() }?.let { put("label", it) } }
        val url = buildUrl("/api/credentials/pool", profile)
        val obj = executeJsonObject(url, method = "POST", body = body, beforeSend = beforeSend)
        return CredentialPoolMutationResult(
            ok = obj.opt("ok") == true && obj.opt("provider") == safeProvider && obj.nativeInteger("count") != null,
            provider = obj.nativeText("provider").ifBlank { safeProvider },
            count = obj.nativeInteger("count")?.toInt() ?: 0,
        )
    }

    suspend fun removeCredentialPoolEntry(
        provider: String,
        index: Int,
        profile: String? = currentProfile(),
        beforeSend: () -> Unit = {},
    ): CredentialPoolMutationResult {
        val safeProvider = requireSegment(provider.lowercase(), "服务商标识")
        if (index < 1) throw ApiException("密钥池序号必须从 1 开始", 400)
        val url =
            buildUrlBuilder("/api/credentials/pool", profile)
                .addPathSegment(safeProvider)
                .addPathSegment(index.toString())
                .build()
        val obj = executeJsonObject(url, method = "DELETE", beforeSend = beforeSend)
        return CredentialPoolMutationResult(
            ok = obj.opt("ok") == true && obj.opt("provider") == safeProvider && obj.nativeInteger("count") != null,
            provider = obj.nativeText("provider").ifBlank { safeProvider },
            count = obj.nativeInteger("count")?.toInt() ?: 0,
            cleaned = obj.stringList("cleaned"),
            hints = obj.stringList("hints").map(::sanitizeFreeTextHostPaths),
        )
    }

    private fun parseCustomEndpointsSnapshot(obj: JSONObject): CustomEndpointsSnapshot {
        val rows = obj.optJSONArray("endpoints") ?: throw ApiException("未取得接口列表。请刷新。", 409)
        val endpoints =
            buildList {
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    val id = row.nativeText("id").trim()
                    val baseUrl = row.nativeText("base_url").trim()
                    if (id.isEmpty() || baseUrl.isEmpty()) continue
                    add(
                        CustomEndpointEntry(
                            id = id,
                            name = row.nativeText("name").ifBlank { id },
                            baseUrl = baseUrl,
                            model = row.nativeText("model"),
                            models = row.stringList("models"),
                            apiMode = row.nativeText("api_mode"),
                            contextLength = row.nativeInteger("context_length")?.toInt()?.takeIf { it > 0 },
                            discoverModels = row.optBoolean("discover_models", true),
                            hasApiKey = row.optBoolean("has_api_key", false),
                            apiKeyPreview = row.nativeText("api_key_preview").ifBlank { null },
                            isCurrent = row.optBoolean("is_current", false),
                            source = row.nativeText("source").ifBlank { "providers" },
                        ),
                    )
                }
            }
        val current = obj.optJSONObject("current")
        return CustomEndpointsSnapshot(
            endpoints = endpoints,
            currentProvider = current?.nativeText("provider").orEmpty(),
            currentModel = current?.nativeText("model").orEmpty(),
            currentBaseUrl = current?.nativeText("base_url").orEmpty(),
        )
    }

    private fun parseValidationResult(obj: JSONObject): EndpointValidationResult {
        val rawDetails = obj.optJSONArray("model_details") ?: JSONArray()
        val details =
            buildList {
                for (i in 0 until rawDetails.length()) {
                    val row = rawDetails.optJSONObject(i) ?: continue
                    val id = row.nativeText("id").trim()
                    if (id.isEmpty()) continue
                    add(
                        CustomEndpointModelDetail(
                            id = id,
                            canonicalModel = row.nativeText("canonical_model").ifBlank { null },
                            reasoningEffort = row.nativeText("reasoning_effort").ifBlank { null },
                        ),
                    )
                }
            }
        return EndpointValidationResult(
            ok = obj.opt("ok") == true,
            reachable = obj.opt("reachable") == true,
            message = sanitizeFreeTextHostPaths(obj.nativeText("message")),
            models = obj.stringList("models").filter(String::isNotBlank).distinct(),
            modelDetails = details,
            transportChecked = obj.nativeText("transport_checked"),
            resolvedBaseUrl = obj.nativeText("resolved_base_url"),
        )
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

    private fun requireSegment(
        value: String,
        label: String,
    ): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || ".." in trimmed || "/" in trimmed || !providerSegmentPattern.matches(trimmed)) {
            throw ApiException("无效的$label", 400)
        }
        return trimmed
    }

    private fun requireEnvVarName(value: String): String {
        val trimmed = value.trim()
        if (!envVarNamePattern.matches(trimmed)) {
            throw ApiException("无效的环境变量名：$trimmed", 400)
        }
        return trimmed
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
            } else if (method == "POST" || method == "PUT" || method == "PATCH") {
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
                .apply {
                    if (url.encodedPath == "/api/providers/custom-endpoints/validate") {
                        forServiceObject(access?.profile, body?.nativeText("base_url"), body?.nativeText("api_mode"))
                    } else if (url.encodedPath == "/api/providers/validate") {
                        forServiceObject(access?.profile, body?.nativeText("key"))
                    }
                }.tag(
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
                                Result.failure(ApiException("服务商接口暂不可用", retryable = true, maybeAccepted = write)),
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
                                        if (it.body.contentLength() > MAX_PROVIDER_HTTP_BYTES ||
                                            source.request(MAX_PROVIDER_HTTP_BYTES + 1)
                                        ) {
                                            throw ApiException("服务商响应超过 1 MiB 上限", 503, retryable = true)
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
                                                ?: throw ApiException("服务商响应格式无效", 502)
                                        }
                                    }
                                }.recoverCatching { error ->
                                    when (error) {
                                        is ApiException -> throw error
                                        is JSONException,
                                        is IllegalArgumentException,
                                        is CharacterCodingException,
                                        -> throw ApiException("服务商响应格式无效", 502)
                                        is IOException -> throw ApiException("读取服务商响应失败", 503, retryable = true)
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

internal fun JSONObject.stringList(key: String): List<String> {
    val array = optJSONArray(key) ?: return emptyList()
    return buildList {
        for (i in 0 until array.length()) {
            val item = array.opt(i) as? String ?: continue
            val trimmed = item.trim()
            if (trimmed.isNotEmpty()) add(trimmed)
        }
    }
}
