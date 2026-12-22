package app.hermes.android

import androidx.compose.runtime.Immutable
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
import java.util.Locale
import java.util.concurrent.TimeUnit

internal const val MAX_YAML_CONFIG_BYTES: Int = 1024 * 1024
internal const val DEFAULT_WEBHOOK_COALESCE_WINDOW_SECONDS: Int = 30
internal const val DEFAULT_WEBHOOK_COALESCE_MAX_WAIT_SECONDS: Int = 300
private const val MAX_VAULT_CONFIG_HTTP_BYTES: Long = 4L * 1024L * 1024L

private val vaultJsonMediaType = "application/json; charset=utf-8".toMediaType()
private val envKeyRegex = Regex("""^[A-Za-z_][A-Za-z0-9_]{0,127}$""")
private val webhookRouteNameRegex = Regex("""^[a-z0-9][a-z0-9_-]{0,63}$""")
private val headerNameRegex = Regex("""^[A-Za-z0-9-]{1,64}$""")

// ---------------------------------------------------------------------------
// 1. Encrypted Local Vault models (`vault.*` JSON-RPC)
// ---------------------------------------------------------------------------

@Immutable
internal data class VaultSourceInfo(
    val id: String,
    val label: String,
    val available: Boolean = true,
    val active: Boolean = false,
    val locked: Boolean = false,
    val statusMessage: String = "",
)

@Immutable
internal data class VaultEntrySummary(
    val id: String,
    val name: String,
    val kind: String = "login",
    val username: String = "",
    val url: String = "",
    val source: String = "local",
    val tags: List<String> = emptyList(),
    val updatedAtMs: Long? = null,
    val hasSecret: Boolean = true,
)

internal data class VaultEntryWriteInput(
    val id: String? = null,
    val name: String,
    val kind: String = "login",
    val username: String = "",
    val secret: String = "",
    val url: String = "",
    val notes: String = "",
    val tags: List<String> = emptyList(),
    val source: String? = null,
) {
    override fun toString(): String =
        "VaultEntryWriteInput(id=$id, name=$name, kind=$kind, secret=redacted, notes=redacted)"
}

@Immutable
internal data class VaultLockStatus(
    val locked: Boolean,
    val unlockedUntilMs: Long? = null,
    val activeSource: String = "local",
    val message: String = "",
)

@Immutable
internal data class VaultListResult(
    val locked: Boolean,
    val activeSource: String = "local",
    val unlockedUntilMs: Long? = null,
    val items: List<VaultEntrySummary> = emptyList(),
    val sources: List<VaultSourceInfo> = emptyList(),
)

// ---------------------------------------------------------------------------
// 2. `.env` Editor models (`/api/env`)
// ---------------------------------------------------------------------------

@Immutable
internal data class EnvVarEntry(
    val key: String,
    val maskedValue: String = "••••••••",
    val isSet: Boolean = true,
    val isSecret: Boolean = true,
    val category: String = "",
    val source: String = ".env",
    val description: String = "",
    val provider: String = "",
)

internal data class EnvRevealResult(
    val key: String,
    val value: String,
) {
    override fun toString(): String = "EnvRevealResult(key=$key, value=redacted)"
}

// ---------------------------------------------------------------------------
// 3. Raw YAML Config models (`/api/config`, `/api/config/raw`)
// ---------------------------------------------------------------------------

@Immutable
internal data class StructuredConfigSnapshot(
    val profile: String?,
    val sections: List<String>,
    val rawJson: String,
)

@Immutable
internal data class RawYamlConfigDocument(
    val yaml: String,
    val hash: String? = null,
    val path: String? = null,
    val readOnly: Boolean = false,
    val profile: String? = null,
)

@Immutable
internal data class RawYamlSaveResult(
    val ok: Boolean,
    val newHash: String? = null,
    val restartRequired: Boolean = false,
    val warnings: List<String> = emptyList(),
    val errorMessage: String? = null,
)

@Immutable
internal data class YamlValidationResult(
    val valid: Boolean,
    val issues: List<String> = emptyList(),
)

// ---------------------------------------------------------------------------
// 4. Checkpoint Rollback models (`rollback.*` RPC + `/api/ops/checkpoints`)
// ---------------------------------------------------------------------------

@Immutable
internal data class RollbackCheckpoint(
    val id: String,
    val label: String,
    val timestampMs: Long = 0L,
    val sessionId: String? = null,
    val filesCount: Int = 0,
    val sizeBytes: Long? = null,
    val summary: String = "",
)

@Immutable
internal data class RollbackDiffResult(
    val checkpointId: String,
    val summary: String = "",
    val changedFiles: List<String> = emptyList(),
    val unifiedDiff: String = "",
)

@Immutable
internal data class RollbackRestoreResult(
    val ok: Boolean,
    val checkpointId: String,
    val restoredFiles: List<String> = emptyList(),
    val message: String = "",
)

@Immutable
internal data class OpsCheckpointsSnapshot(
    val checkpoints: List<RollbackCheckpoint> = emptyList(),
    val totalBytes: Long = 0L,
    val retentionCount: Int? = null,
)

@Immutable
internal data class OpsCheckpointPruneResult(
    val ok: Boolean,
    val prunedCount: Int,
    val freedBytes: Long,
)

// ---------------------------------------------------------------------------
// 5. Inbound Webhooks models (`/api/webhooks*`)
// ---------------------------------------------------------------------------

internal enum class WebhookSignatureAlgorithm(
    val wireValue: String,
    val label: String,
) {
    HMAC_SHA256("hmac-sha256", "HMAC-SHA256"),
    HMAC_SHA1("hmac-sha1", "HMAC-SHA1"),
    BEARER("bearer", "Bearer Token"),
    NONE("none", "无签名校验"),
    ;

    companion object {
        fun fromWire(raw: String?): WebhookSignatureAlgorithm =
            entries.firstOrNull { it.wireValue == raw?.trim()?.lowercase(Locale.ROOT) } ?: HMAC_SHA256
    }
}

@Immutable
internal data class WebhookCoalesceConfig(
    val enabled: Boolean = false,
    val key: String = "",
    val windowSeconds: Int = DEFAULT_WEBHOOK_COALESCE_WINDOW_SECONDS,
    val maxWaitSeconds: Int = DEFAULT_WEBHOOK_COALESCE_MAX_WAIT_SECONDS,
)

@Immutable
internal data class WebhookRouteConfig(
    val name: String,
    val enabled: Boolean = true,
    val profile: String? = null,
    val promptTemplate: String = "",
    val deliver: String = "inbox",
    val signatureAlgorithm: WebhookSignatureAlgorithm = WebhookSignatureAlgorithm.HMAC_SHA256,
    val signatureHeader: String = "X-Hermes-Signature-256",
    val secretEnv: String = "",
    val coalesce: WebhookCoalesceConfig = WebhookCoalesceConfig(),
    val batchEnabled: Boolean = true,
    val signatureScheme: String? = null,
    val secret: String? = null,
    val description: String = "",
    val events: List<String> = emptyList(),
    val secretSet: Boolean = false,
    val url: String = "",
) {
    fun inboundPath(profilePrefix: Boolean = false): String {
        val base = "/webhooks/$name"
        return if (profilePrefix && !profile.isNullOrBlank()) "/p/$profile$base" else base
    }

    /** Maps to live v1.0.8 `WebhookCreate.signature` (`generic | github | gitlab | linear`). */
    fun resolvedWireSignature(): String {
        val explicit = signatureScheme?.trim()?.lowercase(Locale.ROOT)
        if (explicit in LIVE_WEBHOOK_SIGNATURES) return explicit!!
        val headerLower = signatureHeader.trim().lowercase(Locale.ROOT)
        return when {
            "hub" in headerLower || "github" in headerLower -> "github"
            "gitlab" in headerLower -> "gitlab"
            "linear" in headerLower -> "linear"
            else -> "generic"
        }
    }

    override fun toString(): String =
        "WebhookRouteConfig(name=$name, enabled=$enabled, deliver=$deliver, secretSet=$secretSet, secret=redacted)"

    companion object {
        internal val LIVE_WEBHOOK_SIGNATURES: Set<String> = setOf("generic", "github", "gitlab", "linear")
    }
}

@Immutable
internal data class WebhooksSnapshot(
    val enabled: Boolean = false,
    val secretConfigured: Boolean = false,
    val routes: List<WebhookRouteConfig> = emptyList(),
    val baseUrl: String = "",
)

// ---------------------------------------------------------------------------
// Validators (pure JVM)
// ---------------------------------------------------------------------------

internal fun isValidEnvVarKey(key: String): Boolean = envKeyRegex.matches(key.trim())

internal fun isValidWebhookRouteName(name: String): Boolean = webhookRouteNameRegex.matches(name.trim())

internal fun validateWebhookRouteConfig(route: WebhookRouteConfig): List<String> {
    val errors = mutableListOf<String>()
    if (!isValidWebhookRouteName(route.name)) {
        errors.add("路由名仅支持小写字母、数字、连字符和下划线（1-64 字符）")
    }
    if (route.signatureAlgorithm != WebhookSignatureAlgorithm.NONE) {
        if (!headerNameRegex.matches(route.signatureHeader.trim())) {
            errors.add("签名请求头名称无效")
        }
        if (route.secretEnv.isNotBlank() && !isValidEnvVarKey(route.secretEnv)) {
            errors.add("签名密钥环境变量名无效")
        }
    }
    if (route.coalesce.enabled) {
        if (route.coalesce.windowSeconds !in 1..3600) {
            errors.add("聚合窗口时长须在 1 到 3600 秒之间")
        }
        if (route.coalesce.maxWaitSeconds !in 1..3600) {
            errors.add("最大等待时长须在 1 到 3600 秒之间")
        }
        if (route.coalesce.maxWaitSeconds < route.coalesce.windowSeconds) {
            errors.add("最大等待时长不能小于聚合窗口时长")
        }
    }
    return errors
}

/**
 * Lightweight client-side YAML pre-flight syntax validator catching common mobile editing mistakes
 * (NUL bytes, oversized payload, tab indentation, unclosed quotes) before pushing to `/api/config/raw`.
 */
internal fun validateYamlBasicSyntax(yaml: String): YamlValidationResult {
    val issues = mutableListOf<String>()
    if ('\u0000' in yaml) {
        issues.add("YAML 不能包含空字节 (NUL)")
    }
    if (yaml.encodeToByteArray().size > MAX_YAML_CONFIG_BYTES) {
        issues.add("YAML 配置文件不能超过 1 MiB")
    }
    val lines = yaml.lines()
    var inBlockScalar = false
    var blockIndent = 0
    for ((idx, line) in lines.withIndex()) {
        val lineNo = idx + 1
        if (line.isBlank()) continue
        val leadingSpaces = line.takeWhile { it == ' ' }.length
        if (inBlockScalar) {
            if (leadingSpaces > blockIndent) {
                continue
            } else {
                inBlockScalar = false
            }
        }
        val trimmedStart = line.trimStart()
        if (trimmedStart.startsWith('#')) continue
        val leadingWhitespace = line.takeWhile { it == ' ' || it == '\t' }
        if ('\t' in leadingWhitespace) {
            issues.add("第 $lineNo 行使用了 Tab 缩进，YAML 必须使用空格缩进")
        }
        val trimmed = trimmedStart.trimEnd()
        if (trimmed.endsWith(": |") || trimmed.endsWith(": >") || trimmed.endsWith(": |-") || trimmed.endsWith(": >-")) {
            inBlockScalar = true
            blockIndent = leadingSpaces
            continue
        }
        if (hasUnclosedYamlQuote(trimmed)) {
            issues.add("第 $lineNo 行存在未闭合的引号")
        }
    }
    return YamlValidationResult(valid = issues.isEmpty(), issues = issues)
}

private fun hasUnclosedYamlQuote(line: String): Boolean {
    var quote: Char? = null
    var escaped = false
    for (ch in line) {
        if (escaped) {
            escaped = false
            continue
        }
        when {
            quote == null && ch == '#' -> break
            quote == null && (ch == '"' || ch == '\'') -> quote = ch
            quote == '"' && ch == '\\' -> escaped = true
            quote != null && ch == quote -> quote = null
        }
    }
    return quote != null
}

/**
 * Combined client for:
 * - Encrypted Local Vault CRUD (`vault.{list,add,update,remove,sources,source.set,unlock,lock}`)
 * - `.env` Secret Editor (`/api/env` get/set/delete/reveal with mandatory user confirmation)
 * - Raw YAML Config Editor (`/api/config`, `/api/config/raw`)
 * - Checkpoint Rollback (`rollback.{list,diff,restore}` + `/api/ops/checkpoints[/prune]`)
 * - Inbound Webhooks CRUD (`/api/webhooks*` with coalesce window & signature config)
 */
internal class VaultAndConfigClient(
    private val origin: HttpUrl,
    authenticatedClient: OkHttpClient,
    private val rpc: GatewayRpcCaller,
    private val profile: String? = null,
) {
    init {
        require(isAllowedWorkspaceOrigin(origin)) { "配置服务地址无效" }
    }

    private val http =
        authenticatedClient
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()

    // =========================================================================
    // A. Encrypted Local Vault CRUD (`vault.*` RPC)
    // =========================================================================

    suspend fun listVault(beforeSend: () -> Unit = {}): VaultListResult {
        val obj = rpc.call("vault.list", profileParams(), beforeSend)
        val itemsArr = obj.optJSONArray("items") ?: obj.optJSONArray("entries")
        val items =
            buildList {
                if (itemsArr != null) {
                    for (i in 0 until itemsArr.length()) {
                        itemsArr.optJSONObject(i)?.let(::parseVaultEntry)?.let(::add)
                    }
                }
            }
        val sources = parseVaultSources(obj.optJSONArray("sources"))
        return VaultListResult(
            locked = obj.optBoolean("locked", false),
            activeSource = obj.vcString("active_source") ?: obj.vcString("source") ?: "local",
            unlockedUntilMs = obj.vcLong("unlocked_until") ?: obj.vcLong("unlockedUntilMs"),
            items = items,
            sources = sources,
        )
    }

    suspend fun addVaultEntry(
        input: VaultEntryWriteInput,
        beforeSend: () -> Unit = {},
    ): VaultEntrySummary {
        val cleanName = input.name.trim()
        require(cleanName.isNotEmpty() && cleanName.length <= 160 && cleanName.none(Char::isISOControl)) {
            "密钥条目名称无效"
        }
        val params =
            profileParams()
                .put("name", cleanName)
                .put("kind", input.kind.trim().ifEmpty { "login" })
                .apply {
                    if (input.username.isNotBlank()) put("username", input.username.trim())
                    if (input.secret.isNotEmpty()) put("secret", input.secret)
                    if (input.url.isNotBlank()) put("url", input.url.trim())
                    if (input.notes.isNotBlank()) put("notes", input.notes)
                    if (input.tags.isNotEmpty()) put("tags", JSONArray(input.tags.map(String::trim).filter(String::isNotEmpty)))
                    input.source?.trim()?.takeIf { it.isNotEmpty() }?.let { put("source", it) }
                }
        val obj = rpc.call("vault.add", params, beforeSend)
        return parseVaultEntry(obj.optJSONObject("item") ?: obj.optJSONObject("entry") ?: obj)
            ?: VaultEntrySummary(
                id = obj.vcString("id") ?: cleanName,
                name = cleanName,
                kind = input.kind,
                username = input.username,
                url = input.url,
                source = input.source ?: "local",
                tags = input.tags,
            )
    }

    suspend fun updateVaultEntry(
        input: VaultEntryWriteInput,
        beforeSend: () -> Unit = {},
    ): VaultEntrySummary {
        val cleanId = input.id?.trim().orEmpty()
        require(cleanId.isNotEmpty() && cleanId.none(Char::isISOControl)) { "缺少待更新的密钥 ID" }
        val cleanName = input.name.trim()
        require(cleanName.isNotEmpty() && cleanName.length <= 160 && cleanName.none(Char::isISOControl)) {
            "密钥条目名称无效"
        }
        val params =
            profileParams()
                .put("id", cleanId)
                .put("name", cleanName)
                .put("kind", input.kind.trim().ifEmpty { "login" })
                .put("username", input.username.trim())
                .put("url", input.url.trim())
                .put("tags", JSONArray(input.tags.map(String::trim).filter(String::isNotEmpty)))
                .apply {
                    if (input.secret.isNotEmpty()) put("secret", input.secret)
                    if (input.notes.isNotEmpty()) put("notes", input.notes)
                }
        val obj = rpc.call("vault.update", params, beforeSend)
        return parseVaultEntry(obj.optJSONObject("item") ?: obj.optJSONObject("entry") ?: obj)
            ?: VaultEntrySummary(
                id = cleanId,
                name = cleanName,
                kind = input.kind,
                username = input.username,
                url = input.url,
                tags = input.tags,
            )
    }

    suspend fun removeVaultEntry(
        id: String,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val cleanId = id.trim()
        require(cleanId.isNotEmpty() && cleanId.none(Char::isISOControl)) { "密钥 ID 无效" }
        val obj = rpc.call("vault.remove", profileParams().put("id", cleanId), beforeSend)
        return obj.optBoolean("removed", obj.optBoolean("ok", true))
    }

    suspend fun listVaultSources(beforeSend: () -> Unit = {}): List<VaultSourceInfo> {
        val obj = rpc.call("vault.sources", profileParams(), beforeSend)
        return parseVaultSources(obj.optJSONArray("sources"))
    }

    suspend fun setVaultSource(
        sourceId: String,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val clean = sourceId.trim()
        require(clean.isNotEmpty() && clean.length <= 64 && clean.none(Char::isISOControl)) { "密钥来源无效" }
        val obj = rpc.call("vault.source.set", profileParams().put("source", clean), beforeSend)
        return obj.optBoolean("ok", true)
    }

    suspend fun unlockVault(
        passphrase: String,
        beforeSend: () -> Unit = {},
    ): VaultLockStatus {
        require(passphrase.isNotEmpty()) { "请输入密钥库口令" }
        val obj = rpc.call("vault.unlock", profileParams().put("passphrase", passphrase), beforeSend)
        return VaultLockStatus(
            locked = obj.optBoolean("locked", !obj.optBoolean("unlocked", true)),
            unlockedUntilMs = obj.vcLong("unlocked_until") ?: obj.vcLong("unlockedUntilMs"),
            activeSource = obj.vcString("source") ?: obj.vcString("active_source") ?: "local",
            message = obj.vcString("message").orEmpty(),
        )
    }

    suspend fun lockVault(beforeSend: () -> Unit = {}): VaultLockStatus {
        val obj = rpc.call("vault.lock", profileParams(), beforeSend)
        return VaultLockStatus(
            locked = obj.optBoolean("locked", true),
            unlockedUntilMs = null,
            activeSource = obj.vcString("source") ?: obj.vcString("active_source") ?: "local",
            message = obj.vcString("message").orEmpty(),
        )
    }

    // =========================================================================
    // B. `.env` Editor (`/api/env`)
    // =========================================================================

    suspend fun listEnvVars(beforeSend: () -> Unit = {}): List<EnvVarEntry> {
        val url = withProfile("/api/env").build()
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        val varsArr = obj.optJSONArray("vars") ?: obj.optJSONArray("entries") ?: obj.optJSONArray("env")
        if (varsArr != null) {
            return buildList {
                for (i in 0 until varsArr.length()) {
                    val row = varsArr.optJSONObject(i) ?: continue
                    val key = row.vcString("key") ?: row.vcString("name") ?: continue
                    add(parseEnvVarRow(key, row))
                }
            }
        }
        val wrappedMap = obj.optJSONObject("values") ?: obj.optJSONObject("env")
        // Live v1.0.8 GET /api/env returns a root-level map `{KEY: {is_set, redacted_value, description, category, is_password, ...}}`.
        val mapObj =
            if (wrappedMap != null && !looksLikeEnvEntryMetadata(wrappedMap)) {
                wrappedMap
            } else {
                obj
            }
        return buildList {
            val keys = mapObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val raw = mapObj.opt(key)
                when (raw) {
                    is JSONObject -> add(parseEnvVarRow(key, raw))
                    is String -> add(EnvVarEntry(key = key, maskedValue = maskEnvPreview(raw), isSet = raw.isNotEmpty()))
                    else -> Unit
                }
            }
        }.sortedBy { it.key }
    }

    /**
     * Reveals a single `.env` secret value. Strictly fail-closed unless [confirmedByUser] is true.
     * Calls live v1.0.8 `POST /api/env/reveal` first (never short-circuiting on `GET /api/env` redacted map).
     */
    suspend fun revealEnvVar(
        key: String,
        confirmedByUser: Boolean,
        beforeSend: () -> Unit = {},
    ): EnvRevealResult {
        require(confirmedByUser) { "查看环境变量明文前必须经过用户明确确认" }
        val cleanKey = key.trim()
        require(isValidEnvVarKey(cleanKey)) { "环境变量名无效" }
        val revealUrl = withProfile("/api/env/reveal").build()
        val body =
            JSONObject()
                .put("key", cleanKey)
                .apply {
                    profile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("profile", it) }
                }
        val obj =
            try {
                executeJson(Request.Builder().url(revealUrl).post(oneShotJson(body)), beforeSend)
            } catch (err: ApiException) {
                if (err.httpCode in setOf(404, 405)) {
                    val fallbackUrl =
                        withProfile("/api/env")
                            .addQueryParameter("key", cleanKey)
                            .addQueryParameter("reveal", "true")
                            .build()
                    executeJson(Request.Builder().url(fallbackUrl).get(), beforeSend)
                } else {
                    throw err
                }
            }
        val value =
            (obj.opt("value") as? String)
                ?: obj.optJSONObject("values")?.opt(cleanKey) as? String
                ?: ""
        return EnvRevealResult(key = cleanKey, value = value)
    }

    suspend fun setEnvVar(
        key: String,
        value: String,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val cleanKey = key.trim()
        require(isValidEnvVarKey(cleanKey)) { "环境变量名无效（仅支持字母、数字与下划线）" }
        require('\u0000' !in value && '\n' !in value && '\r' !in value) { "环境变量值不能包含换行或空字节" }
        val url = withProfile("/api/env").build()
        val body =
            JSONObject()
                .put("key", cleanKey)
                .put("value", value)
                .apply {
                    profile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("profile", it) }
                }
        val obj = executeJson(Request.Builder().url(url).put(oneShotJson(body)), beforeSend)
        return obj.optBoolean("ok", true)
    }

    suspend fun deleteEnvVar(
        key: String,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val cleanKey = key.trim()
        require(isValidEnvVarKey(cleanKey)) { "环境变量名无效" }
        // Live v1.0.8 expects DELETE /api/env with JSON body EnvVarDelete {key, profile}.
        val url = withProfile("/api/env").build()
        val body =
            JSONObject()
                .put("key", cleanKey)
                .apply {
                    profile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("profile", it) }
                }
        val obj = executeJson(Request.Builder().url(url).delete(oneShotJson(body)), beforeSend)
        return obj.optBoolean("ok", obj.optBoolean("deleted", obj.optBoolean("found", true)))
    }

    // =========================================================================
    // C. Raw YAML Config Editor (`/api/config`, `/api/config/raw`)
    // =========================================================================

    suspend fun getStructuredConfig(beforeSend: () -> Unit = {}): StructuredConfigSnapshot {
        val url = withProfile("/api/config").build()
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        val sections = buildList { obj.keys().forEachRemaining { add(it) } }.sorted()
        return StructuredConfigSnapshot(
            profile = profile,
            sections = sections,
            rawJson = obj.toString(2),
        )
    }

    suspend fun updateStructuredConfig(
        patch: JSONObject,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val url = withProfile("/api/config").build()
        // Live v1.0.8 expects ConfigUpdate {config: {...}, profile?: ...}.
        val alreadyWrapped =
            patch.has("config") &&
                patch.opt("config") is JSONObject &&
                buildList { patch.keys().forEachRemaining { add(it) } }.all { it in setOf("config", "profile", "unset") }
        val payload =
            if (alreadyWrapped) {
                JSONObject(patch.toString()).apply {
                    if (!has("profile")) {
                        profile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("profile", it) }
                    }
                }
            } else {
                JSONObject()
                    .put("config", patch)
                    .apply {
                        profile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("profile", it) }
                    }
            }
        val obj = executeJson(Request.Builder().url(url).put(oneShotJson(payload)), beforeSend)
        return obj.optBoolean("ok", true)
    }

    suspend fun getRawYamlConfig(beforeSend: () -> Unit = {}): RawYamlConfigDocument {
        val url = withProfile("/api/config/raw").build()
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        val yaml =
            (obj.opt("yaml") as? String)
                ?: (obj.opt("yaml_text") as? String)
                ?: (obj.opt("content") as? String)
                ?: (obj.opt("raw") as? String)
                ?: ""
        return RawYamlConfigDocument(
            yaml = yaml,
            hash = obj.vcString("hash") ?: obj.vcString("etag") ?: obj.vcString("sha256"),
            path = obj.vcString("path"),
            readOnly = obj.optBoolean("read_only", obj.optBoolean("readOnly", false)),
            profile = obj.vcString("profile") ?: profile,
        )
    }

    suspend fun saveRawYamlConfig(
        yaml: String,
        expectedHash: String? = null,
        beforeSend: () -> Unit = {},
    ): RawYamlSaveResult {
        val check = validateYamlBasicSyntax(yaml)
        if (!check.valid) {
            return RawYamlSaveResult(ok = false, errorMessage = check.issues.first())
        }
        val url = withProfile("/api/config/raw").build()
        // Live v1.0.8 expects RawConfigUpdate {yaml_text: str, profile?: str}.
        val body =
            JSONObject()
                .put("yaml_text", yaml)
                .apply {
                    profile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("profile", it) }
                    expectedHash?.trim()?.takeIf { it.isNotEmpty() }?.let { put("expected_hash", it) }
                }
        val obj = executeJson(Request.Builder().url(url).put(oneShotJson(body)), beforeSend)
        val warnings = obj.optJSONArray("warnings")?.toVcStrings().orEmpty()
        return RawYamlSaveResult(
            ok = obj.optBoolean("ok", true),
            newHash = obj.vcString("hash") ?: obj.vcString("etag"),
            restartRequired = obj.optBoolean("restart_required", false),
            warnings = warnings,
            errorMessage = obj.vcString("error"),
        )
    }

    // =========================================================================
    // D. Checkpoint Rollback (`rollback.*` RPC + `/api/ops/checkpoints`)
    // =========================================================================

    suspend fun listRollbackCheckpoints(
        sessionId: String? = null,
        beforeSend: () -> Unit = {},
    ): List<RollbackCheckpoint> {
        val params =
            profileParams().apply {
                sessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("session_id", it) }
            }
        val obj = rpc.call("rollback.list", params, beforeSend)
        return parseCheckpointsArray(obj.optJSONArray("checkpoints") ?: obj.optJSONArray("items"))
    }

    suspend fun diffRollbackCheckpoint(
        checkpointId: String,
        sessionId: String? = null,
        beforeSend: () -> Unit = {},
    ): RollbackDiffResult {
        val cleanId = checkpointId.trim()
        require(cleanId.isNotEmpty() && cleanId.none(Char::isISOControl)) { "检查点 ID 无效" }
        val params =
            profileParams()
                .put("checkpoint_id", cleanId)
                .put("id", cleanId)
                .apply {
                    sessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("session_id", it) }
                }
        val obj = rpc.call("rollback.diff", params, beforeSend)
        val changedFiles = obj.optJSONArray("files")?.toVcStrings().orEmpty()
        return RollbackDiffResult(
            checkpointId = cleanId,
            summary = obj.vcString("summary").orEmpty(),
            changedFiles = changedFiles,
            unifiedDiff = (obj.opt("diff") as? String) ?: (obj.opt("unified_diff") as? String) ?: "",
        )
    }

    suspend fun restoreRollbackCheckpoint(
        checkpointId: String,
        sessionId: String? = null,
        confirmedByUser: Boolean,
        beforeSend: () -> Unit = {},
    ): RollbackRestoreResult {
        require(confirmedByUser) { "执行检查点回滚前必须经过用户明确确认" }
        val cleanId = checkpointId.trim()
        require(cleanId.isNotEmpty() && cleanId.none(Char::isISOControl)) { "检查点 ID 无效" }
        val params =
            profileParams()
                .put("checkpoint_id", cleanId)
                .put("id", cleanId)
                .put("confirm", true)
                .apply {
                    sessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("session_id", it) }
                }
        val obj = rpc.call("rollback.restore", params, beforeSend)
        return RollbackRestoreResult(
            ok = obj.optBoolean("ok", obj.optBoolean("restored", true)),
            checkpointId = cleanId,
            restoredFiles = obj.optJSONArray("restored_files")?.toVcStrings().orEmpty(),
            message = obj.vcString("message").orEmpty(),
        )
    }

    suspend fun listOpsCheckpoints(beforeSend: () -> Unit = {}): OpsCheckpointsSnapshot {
        val url = withProfile("/api/ops/checkpoints").build()
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        // Live v1.0.8 GET /api/ops/checkpoints returns {sessions: [{session, files, bytes}], total_bytes}.
        val arr = obj.optJSONArray("sessions") ?: obj.optJSONArray("checkpoints") ?: obj.optJSONArray("items")
        return OpsCheckpointsSnapshot(
            checkpoints = parseCheckpointsArray(arr),
            totalBytes = obj.vcLong("total_bytes") ?: obj.vcLong("size_bytes") ?: 0L,
            retentionCount = obj.vcLong("retention_count")?.toInt(),
        )
    }

    suspend fun pruneOpsCheckpoints(
        keepCount: Int,
        beforeSend: () -> Unit = {},
    ): OpsCheckpointPruneResult {
        require(keepCount in 0..500) { "保留数量须在 0 到 500 之间" }
        val url = withProfile("/api/ops/checkpoints/prune").build()
        val body = JSONObject().put("keep", keepCount)
        val obj = executeJson(Request.Builder().url(url).post(oneShotJson(body)), beforeSend)
        return OpsCheckpointPruneResult(
            ok = obj.optBoolean("ok", true),
            prunedCount = obj.vcLong("pruned")?.toInt() ?: obj.vcLong("removed")?.toInt() ?: 0,
            freedBytes = obj.vcLong("freed_bytes") ?: 0L,
        )
    }

    // =========================================================================
    // E. Inbound Webhooks CRUD (`/api/webhooks*`)
    // =========================================================================

    suspend fun listWebhooks(beforeSend: () -> Unit = {}): WebhooksSnapshot {
        val url = withProfile("/api/webhooks").build()
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        // Live v1.0.8 GET /api/webhooks returns {enabled, base_url, subscriptions: [...]}.
        val arr = obj.optJSONArray("subscriptions") ?: obj.optJSONArray("routes") ?: obj.optJSONArray("webhooks")
        val routes =
            buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let(::parseWebhookRoute)?.let(::add)
                    }
                }
            }
        return WebhooksSnapshot(
            enabled = obj.optBoolean("enabled", false),
            secretConfigured = obj.optBoolean("secret_configured", routes.any { it.secretSet }),
            routes = routes,
            baseUrl = obj.vcString("base_url").orEmpty(),
        )
    }

    suspend fun setWebhooksEnabled(
        enabled: Boolean,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val url = withProfile("/api/webhooks/enable").build()
        val body = JSONObject().put("enabled", enabled)
        val obj = executeJson(Request.Builder().url(url).post(oneShotJson(body)), beforeSend)
        return obj.optBoolean("enabled", enabled)
    }

    suspend fun upsertWebhookRoute(
        route: WebhookRouteConfig,
        beforeSend: () -> Unit = {},
    ): WebhookRouteConfig {
        val validationErrors = validateWebhookRouteConfig(route)
        require(validationErrors.isEmpty()) { validationErrors.first() }
        val url = withProfile("/api/webhooks").build()
        // Live v1.0.8 WebhookCreate expects {name, description, events, prompt, deliver, secret, signature (generic|github|gitlab|linear)}.
        val body =
            JSONObject()
                .put("name", route.name.trim())
                .put("enabled", route.enabled)
                .put("prompt", route.promptTemplate)
                .put("deliver", route.deliver.trim().ifEmpty { "log" })
                .put("signature", route.resolvedWireSignature())
                .put("batch_enabled", route.batchEnabled)
                .apply {
                    if (route.description.isNotBlank()) put("description", route.description.trim())
                    if (route.events.isNotEmpty()) put("events", JSONArray(route.events))
                    route.secret?.trim()?.takeIf { it.isNotEmpty() }?.let { put("secret", it) }
                    route.profile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("profile", it) }
                    if (route.signatureHeader.isNotBlank()) put("signature_header", route.signatureHeader.trim())
                    route.secretEnv.trim().takeIf { it.isNotEmpty() }?.let { put("secret_env", it) }
                    if (route.coalesce.enabled) {
                        put(
                            "coalesce",
                            JSONObject()
                                .put("key", route.coalesce.key.trim())
                                .put("window_seconds", route.coalesce.windowSeconds)
                                .put("max_wait_seconds", route.coalesce.maxWaitSeconds),
                        )
                    } else {
                        put("coalesce", JSONObject.NULL)
                    }
                }
        val obj = executeJson(Request.Builder().url(url).post(oneShotJson(body)), beforeSend)
        return parseWebhookRoute(obj.optJSONObject("route") ?: obj.optJSONObject("webhook") ?: obj) ?: route
    }

    suspend fun setWebhookRouteEnabled(
        routeName: String,
        enabled: Boolean,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val clean = routeName.trim()
        require(isValidWebhookRouteName(clean)) { "Webhook 路由名无效" }
        val url = withProfile("/api/webhooks/$clean/enabled").build()
        val body = JSONObject().put("enabled", enabled)
        val obj = executeJson(Request.Builder().url(url).put(oneShotJson(body)), beforeSend)
        return obj.optBoolean("enabled", enabled)
    }

    suspend fun deleteWebhookRoute(
        routeName: String,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val clean = routeName.trim()
        require(isValidWebhookRouteName(clean)) { "Webhook 路由名无效" }
        val url = withProfile("/api/webhooks/$clean").build()
        val obj = executeJson(Request.Builder().url(url).delete(), beforeSend)
        return obj.optBoolean("ok", obj.optBoolean("deleted", true))
    }

    // =========================================================================
    // Internals
    // =========================================================================

    private fun profileParams(): JSONObject =
        JSONObject().apply {
            profile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("profile", it) }
        }

    private fun withProfile(route: String): HttpUrl.Builder =
        requireNotNull(origin.resolve(route))
            .newBuilder()
            .apply {
                profile?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("profile", it) }
            }

    private fun oneShotJson(body: JSONObject) =
        OneShotRequestBody(body.toString().encodeToByteArray(), vaultJsonMediaType)

    private fun parseVaultEntry(obj: JSONObject): VaultEntrySummary? {
        val id = obj.vcString("id") ?: obj.vcString("entry_id") ?: return null
        val name = obj.vcString("name") ?: obj.vcString("label") ?: id
        return VaultEntrySummary(
            id = id,
            name = name,
            kind = obj.vcString("kind") ?: obj.vcString("type") ?: "login",
            username = obj.vcString("username").orEmpty(),
            url = obj.vcString("url").orEmpty(),
            source = obj.vcString("source") ?: "local",
            tags = obj.optJSONArray("tags")?.toVcStrings().orEmpty(),
            updatedAtMs = obj.vcLong("updated_at") ?: obj.vcLong("updatedAtMs"),
            hasSecret = obj.optBoolean("has_secret", true),
        )
    }

    private fun parseVaultSources(arr: JSONArray?): List<VaultSourceInfo> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val id = row.vcString("id") ?: row.vcString("name") ?: continue
                add(
                    VaultSourceInfo(
                        id = id,
                        label = row.vcString("label") ?: id,
                        available = row.optBoolean("available", true),
                        active = row.optBoolean("active", false),
                        locked = row.optBoolean("locked", false),
                        statusMessage = row.vcString("status") ?: row.vcString("message") ?: "",
                    ),
                )
            }
        }
    }

    private fun looksLikeEnvEntryMetadata(obj: JSONObject): Boolean =
        obj.has("is_set") || obj.has("redacted_value") || obj.has("is_password")

    private fun parseEnvVarRow(
        key: String,
        row: JSONObject,
    ): EnvVarEntry {
        val isSet = row.optBoolean("is_set", row.optBoolean("set", true))
        val rawMasked =
            row.vcString("redacted_value")
                ?: row.vcString("masked")
                ?: row.vcString("masked_value")
        val masked =
            when {
                !rawMasked.isNullOrEmpty() -> rawMasked
                !isSet -> "(未设置)"
                else -> "••••••••"
            }
        val isSecret =
            when {
                row.has("is_password") && !row.isNull("is_password") -> row.optBoolean("is_password", true)
                row.has("is_secret") && !row.isNull("is_secret") -> row.optBoolean("is_secret", true)
                else -> row.optBoolean("secret", true)
            }
        return EnvVarEntry(
            key = key,
            maskedValue = masked,
            isSet = isSet,
            isSecret = isSecret,
            category = row.vcString("category").orEmpty(),
            source = row.vcString("source") ?: ".env",
            description = row.vcString("description").orEmpty(),
            provider = row.vcString("provider").orEmpty(),
        )
    }

    private fun parseCheckpointsArray(arr: JSONArray?): List<RollbackCheckpoint> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val id = row.vcString("id") ?: row.vcString("checkpoint_id") ?: row.vcString("session") ?: continue
                val filesCount =
                    row.vcLong("files_count")?.toInt()
                        ?: row.vcLong("files")?.toInt()
                        ?: row.optJSONArray("files")?.length()
                        ?: 0
                add(
                    RollbackCheckpoint(
                        id = id,
                        label = row.vcString("label") ?: row.vcString("title") ?: row.vcString("session") ?: id,
                        timestampMs =
                            row.vcLong("timestamp_ms")
                                ?: row.vcLong("created_at")?.let { if (it < 10_000_000_000L) it * 1000L else it }
                                ?: 0L,
                        sessionId = row.vcString("session_id") ?: row.vcString("session"),
                        filesCount = filesCount,
                        sizeBytes = row.vcLong("size_bytes") ?: row.vcLong("bytes") ?: row.vcLong("size"),
                        summary = row.vcString("summary") ?: row.vcString("reason") ?: "",
                    ),
                )
            }
        }
    }

    private fun parseWebhookRoute(row: JSONObject): WebhookRouteConfig? {
        val name = row.vcString("name") ?: return null
        val coalesceObj = row.optJSONObject("coalesce")
        val coalesce =
            if (coalesceObj != null) {
                WebhookCoalesceConfig(
                    enabled = coalesceObj.optBoolean("enabled", true),
                    key = coalesceObj.vcString("key").orEmpty(),
                    windowSeconds =
                        coalesceObj.vcLong("window_seconds")?.toInt()
                            ?: DEFAULT_WEBHOOK_COALESCE_WINDOW_SECONDS,
                    maxWaitSeconds =
                        coalesceObj.vcLong("max_wait_seconds")?.toInt()
                            ?: DEFAULT_WEBHOOK_COALESCE_MAX_WAIT_SECONDS,
                )
            } else {
                WebhookCoalesceConfig(enabled = false)
            }
        val liveSignature = row.vcString("signature")?.lowercase(Locale.ROOT)
        val defaultHeaderForScheme =
            when (liveSignature) {
                "github" -> "X-Hub-Signature-256"
                "gitlab" -> "X-Gitlab-Token"
                "linear" -> "Linear-Signature"
                else -> "X-Hermes-Signature-256"
            }
        val sigAlgo =
            when {
                row.vcString("signature_algorithm") != null ->
                    WebhookSignatureAlgorithm.fromWire(row.vcString("signature_algorithm"))
                liveSignature == "gitlab" -> WebhookSignatureAlgorithm.BEARER
                else -> WebhookSignatureAlgorithm.HMAC_SHA256
            }
        return WebhookRouteConfig(
            name = name,
            enabled = row.optBoolean("enabled", true),
            profile = row.vcString("profile"),
            promptTemplate = (row.opt("prompt") as? String) ?: (row.opt("prompt_template") as? String) ?: "",
            deliver = row.vcString("deliver") ?: "log",
            signatureAlgorithm = sigAlgo,
            signatureHeader = row.vcString("signature_header") ?: defaultHeaderForScheme,
            secretEnv = row.vcString("secret_env").orEmpty(),
            coalesce = coalesce,
            batchEnabled = row.optBoolean("batch_enabled", true),
            signatureScheme = liveSignature,
            secret = row.vcString("secret"),
            description = row.vcString("description").orEmpty(),
            events = row.optJSONArray("events")?.toVcStrings().orEmpty(),
            secretSet = row.optBoolean("secret_set", row.vcString("secret") != null),
            url = row.vcString("url").orEmpty(),
        )
    }

    private suspend fun executeJson(
        builder: Request.Builder,
        beforeSend: () -> Unit,
    ): JSONObject {
        val request =
            builder
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeSend))
                .build()
        val isWrite = request.method in setOf("POST", "PUT", "DELETE", "PATCH")
        beforeSend()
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
                            Result.failure(
                                ApiException(
                                    message = if (isWrite) "配置或密钥变更结果尚未确认，请刷新核对" else "配置与密钥服务暂不可用",
                                    retryable = !isWrite,
                                    maybeAccepted = isWrite,
                                ),
                            ),
                        )
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use { resp ->
                                    if (!resp.isSuccessful) {
                                        val errText = runCatching { resp.peekBody(8192L).string() }.getOrDefault("")
                                        val detail =
                                            runCatching {
                                                val errObj = StrictJsonReader(errText).read() as? JSONObject
                                                errObj?.vcString("detail") ?: errObj?.vcString("error") ?: errObj?.vcString("message")
                                            }.getOrNull()
                                        throw ApiException(
                                            message =
                                                detail
                                                    ?.let(::sanitizeFreeTextHostPaths)
                                                    ?.takeIf { it.isNotBlank() }
                                                    ?.take(240)
                                                    ?: httpMessage(resp.code),
                                            httpCode = resp.code,
                                            retryable = resp.code == 429 || (resp.code in 500..599 && resp.code != 501),
                                        )
                                    }
                                    val source = resp.body.source()
                                    if (resp.body.contentLength() > MAX_VAULT_CONFIG_HTTP_BYTES ||
                                        source.request(MAX_VAULT_CONFIG_HTTP_BYTES + 1)
                                    ) {
                                        throw ApiException("配置响应超出 4 MiB 上限", 502)
                                    }
                                    val raw =
                                        Charsets.UTF_8
                                            .newDecoder()
                                            .decode(ByteBuffer.wrap(source.readByteArray()))
                                            .toString()
                                    if (raw.isBlank()) {
                                        JSONObject().put("ok", true)
                                    } else {
                                        StrictJsonReader(raw).read() as? JSONObject
                                            ?: throw ApiException("配置服务返回格式无效", 502)
                                    }
                                }
                            }.recoverCatching { err ->
                                when (err) {
                                    is ApiException -> throw err
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw ApiException("配置服务返回格式无效", 502)
                                    is IOException -> throw ApiException("读取配置服务响应失败", 503, retryable = true)
                                    else -> throw err
                                }
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
        }
    }
}

private fun maskEnvPreview(value: String): String =
    when {
        value.isEmpty() -> "(未设置)"
        value.length <= 6 -> "••••••"
        else -> "${value.take(2)}••••${value.takeLast(2)}"
    }

private fun JSONObject.vcString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
}

private fun JSONObject.vcLong(key: String): Long? {
    if (!has(key) || isNull(key)) return null
    val raw = opt(key)
    return when (raw) {
        is Long -> raw
        is Int -> raw.toLong()
        is Double -> if (raw.isFinite()) raw.toLong() else null
        is Number -> raw.toLong()
        else -> null
    }
}

private fun JSONArray.toVcStrings(): List<String> =
    buildList {
        for (i in 0 until length()) {
            (opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }
    }
