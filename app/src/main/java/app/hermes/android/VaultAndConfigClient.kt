package app.hermes.android

import androidx.compose.runtime.Immutable
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.time.Instant
import java.util.Locale
import java.util.concurrent.TimeUnit

internal const val MAX_YAML_CONFIG_BYTES: Int = 1024 * 1024
internal const val ROLLBACK_DIFF_MAX_CHARS: Int = 4000
private const val MAX_VAULT_CONFIG_HTTP_BYTES: Long = 4L * 1024L * 1024L

private val vaultJsonMediaType = "application/json; charset=utf-8".toMediaType()
private val envKeyRegex = Regex("""^[A-Za-z_][A-Za-z0-9_]{0,127}$""")
private val webhookRouteNameRegex = Regex("""^[a-z0-9][a-z0-9_-]{0,63}$""")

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
    override fun toString(): String = "VaultEntryWriteInput(id=$id, name=$name, kind=$kind, secret=redacted, notes=redacted)"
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
    val timestampIso: String = "",
    val timestampMs: Long = 0L,
    val sessionId: String? = null,
    val filesCount: Int = 0,
    val sizeBytes: Long? = null,
    val summary: String = "",
)

@Immutable
internal data class RollbackListResult(
    val enabled: Boolean,
    val checkpoints: List<RollbackCheckpoint> = emptyList(),
)

@Immutable
internal data class RollbackDiffResult(
    val checkpointId: String,
    val summary: String = "",
    val changedFiles: List<String> = emptyList(),
    val unifiedDiff: String = "",
    val rendered: String? = null,
)

@Immutable
internal data class RollbackRestoreResult(
    val ok: Boolean,
    val checkpointId: String,
    val restoredTo: String? = null,
    val reason: String? = null,
    val directory: String? = null,
    val file: String? = null,
    val restoredFiles: List<String> = emptyList(),
    val restoredFilesReported: Boolean = false,
    val skippedUserEdits: List<String> = emptyList(),
    val skippedOversize: List<String> = emptyList(),
    val failedDeletes: List<String> = emptyList(),
    val historyRemoved: Int = 0,
    val error: String? = null,
    val message: String = "",
)

@Immutable
internal data class RollbackRestoreNotice(
    val summary: String,
    val filesChanged: Boolean,
    val historyChanged: Boolean,
    val warning: Boolean,
)

internal fun formatRollbackRestoreOutcome(result: RollbackRestoreResult): RollbackRestoreNotice {
    val target = result.restoredTo?.takeIf(String::isNotBlank) ?: result.checkpointId
    val extras =
        buildList {
            if (result.skippedUserEdits.isNotEmpty()) add("保留手改 ${result.skippedUserEdits.size} 个")
            if (result.skippedOversize.isNotEmpty()) add("跳过超大文件 ${result.skippedOversize.size} 个")
            if (result.failedDeletes.isNotEmpty()) add("未能删除 ${result.failedDeletes.size} 个")
        }
    val extraSuffix = if (extras.isEmpty()) "" else "（${extras.joinToString("，")}）"
    val filesChanged: Boolean
    val fileWarning: Boolean
    val fileText =
        when {
            result.restoredFilesReported && result.restoredFiles.isEmpty() -> {
                filesChanged = false
                fileWarning = true
                val detail = extras.joinToString("，").ifBlank { "已跳过全部变更文件" }
                val reasonText =
                    result.reason
                        ?.trim()
                        ?.takeIf(String::isNotEmpty)
                        ?.let { "：$it" }
                        .orEmpty()
                "文件未改动（目标 $target：$detail$reasonText）"
            }
            !result.file.isNullOrBlank() -> {
                filesChanged = true
                fileWarning = false
                "文件已覆盖：${result.file}（目标 $target）"
            }
            result.restoredFilesReported -> {
                filesChanged = true
                fileWarning = result.skippedOversize.isNotEmpty() || result.failedDeletes.isNotEmpty()
                "文件已恢复：${result.restoredFiles.size} 个（目标 $target）$extraSuffix"
            }
            else -> {
                filesChanged = true
                fileWarning = result.skippedOversize.isNotEmpty() || result.failedDeletes.isNotEmpty()
                "文件已整树覆盖（目标 $target，服务端未返回逐文件清单）$extraSuffix"
            }
        }
    val historyChanged = result.historyRemoved > 0
    val sessionText =
        if (historyChanged) {
            "会话已撤回最新 ${result.historyRemoved} 条对话记录，请同步会话"
        } else {
            "会话未改动"
        }
    return RollbackRestoreNotice(
        summary = "$fileText；$sessionText",
        filesChanged = filesChanged,
        historyChanged = historyChanged,
        warning = fileWarning || (!filesChanged && historyChanged),
    )
}

@Immutable
internal data class OpsCheckpointsSnapshot(
    val checkpoints: List<RollbackCheckpoint> = emptyList(),
    val totalBytes: Long = 0L,
)

@Immutable
internal data class OpsCheckpointPruneResult(
    val started: Boolean,
    val pid: Long? = null,
    val jobName: String = "",
)

// ---------------------------------------------------------------------------
// 5. Inbound Webhooks models (`/api/webhooks*` + `/api/messaging/platforms/webhook`)
// ---------------------------------------------------------------------------

internal enum class WebhookSignatureScheme(
    val wireValue: String,
    val label: String,
    val headerHint: String,
) {
    GENERIC("generic", "Generic HMAC", "X-Hermes-Signature-256"),
    GITHUB("github", "GitHub", "X-Hub-Signature-256"),
    GITLAB("gitlab", "GitLab Token", "X-Gitlab-Token"),
    LINEAR("linear", "Linear", "Linear-Signature"),
    ;

    companion object {
        fun fromWire(raw: String?): WebhookSignatureScheme =
            entries.firstOrNull { it.wireValue == raw?.trim()?.lowercase(Locale.ROOT) } ?: GENERIC
    }
}

@Immutable
internal data class WebhookPlatformRuntime(
    val enabled: Boolean,
    val configured: Boolean,
    val gatewayRunning: Boolean,
    val state: String,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val ingressUrl: String? = null,
    val disabledByRelay: Boolean = false,
    val relayFronted: Boolean = false,
    val relayExclusive: Boolean = false,
)

@Immutable
internal data class WebhookToggleResult(
    val ok: Boolean,
    val enabled: Boolean,
    val hotServed: Boolean,
    val liveState: String? = null,
    val liveDetail: String? = null,
)

@Immutable
internal data class WebhookRouteConfig(
    val name: String,
    val enabled: Boolean = true,
    val description: String = "",
    val events: List<String> = emptyList(),
    val promptTemplate: String = "",
    val script: String = "",
    val skills: List<String> = emptyList(),
    val deliver: String = "log",
    val deliverOnly: Boolean = false,
    val deliverChatId: String? = null,
    val signatureScheme: WebhookSignatureScheme = WebhookSignatureScheme.GENERIC,
    val secret: String? = null,
    val secretSet: Boolean = false,
    val url: String = "",
    val createdAt: String = "",
) {
    fun inboundPath(): String = url.ifBlank { "/webhooks/$name" }

    override fun toString(): String =
        "WebhookRouteConfig(name=$name, enabled=$enabled, deliver=$deliver, signature=${signatureScheme.wireValue}, " +
            "secretSet=$secretSet, secret=redacted)"
}

@Immutable
internal data class WebhookUpsertResult(
    val route: WebhookRouteConfig,
    val oneTimeSecret: String? = null,
) {
    override fun toString(): String = "WebhookUpsertResult(route=${route.name}, hasOneTimeSecret=${!oneTimeSecret.isNullOrBlank()})"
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

internal fun isValidEnvVarKey(key: String): Boolean = envKeyRegex.matches(key)

internal fun isValidWebhookRouteName(name: String): Boolean = webhookRouteNameRegex.matches(name.trim())

internal fun validateWebhookRouteConfig(
    route: WebhookRouteConfig,
    existingNames: Set<String> = emptySet(),
    allowOverwrite: Boolean = true,
): List<String> {
    val errors = mutableListOf<String>()
    val cleanName = route.name.trim()
    if (!isValidWebhookRouteName(cleanName)) {
        errors.add("路由名仅支持小写字母、数字、连字符和下划线（1-64 字符）")
    } else if (!allowOverwrite) {
        val normalized = cleanName.lowercase(Locale.ROOT)
        if (existingNames.any { it.trim().lowercase(Locale.ROOT) == normalized }) {
            errors.add("路由名「$cleanName」已存在，新建不会覆盖原路由；如需重建替换请在列表中编辑该路由。")
        }
    }
    val cleanDeliver = route.deliver.trim().ifEmpty { "log" }
    if (route.deliverOnly && cleanDeliver == "log") {
        errors.add("仅投递模式不能选择 log，请指定实际投递目标")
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
                    input.source
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { put("source", it) }
                }
        val obj = rpc.call("vault.add", params, beforeSend)
        obj.rejectExplicitFailure("新增密钥条目失败", maybeAccepted = false)
        val entryObj = obj.optJSONObject("item") ?: obj.optJSONObject("entry")
        return parseVaultEntry(entryObj ?: obj)
            ?: throw ApiException(
                "服务端未返回有效的密钥条目回执",
                502,
                retryable = false,
                maybeAccepted = true,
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
        obj.rejectExplicitFailure("更新密钥条目失败", maybeAccepted = false)
        val entryObj = obj.optJSONObject("item") ?: obj.optJSONObject("entry")
        return parseVaultEntry(entryObj ?: obj)
            ?: throw ApiException(
                "服务端未返回有效的密钥条目回执",
                502,
                retryable = false,
                maybeAccepted = true,
            )
    }

    suspend fun removeVaultEntry(
        id: String,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val cleanId = id.trim()
        require(cleanId.isNotEmpty() && cleanId.none(Char::isISOControl)) { "密钥 ID 无效" }
        val obj = rpc.call("vault.remove", profileParams().put("id", cleanId), beforeSend)
        obj.throwIfOkFalseWithDetail()
        if (obj.opt("ok") == false) return false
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
        obj.throwIfOkFalseWithDetail()
        return obj.optBoolean("ok", true)
    }

    suspend fun unlockVault(
        passphrase: String,
        beforeSend: () -> Unit = {},
    ): VaultLockStatus {
        require(passphrase.isNotEmpty()) { "请输入密钥库口令" }
        val obj = rpc.call("vault.unlock", profileParams().put("passphrase", passphrase), beforeSend)
        obj.throwIfOkFalseWithDetail()
        val locked =
            if (obj.opt("ok") == false) {
                true
            } else {
                obj.optBoolean("locked", !obj.optBoolean("unlocked", true))
            }
        return VaultLockStatus(
            locked = locked,
            unlockedUntilMs = if (locked) null else (obj.vcLong("unlocked_until") ?: obj.vcLong("unlockedUntilMs")),
            activeSource = obj.vcString("source") ?: obj.vcString("active_source") ?: "local",
            message = obj.vcString("message").orEmpty(),
        )
    }

    suspend fun lockVault(beforeSend: () -> Unit = {}): VaultLockStatus {
        val obj = rpc.call("vault.lock", profileParams(), beforeSend)
        obj.throwIfOkFalseWithDetail()
        val locked = if (obj.opt("ok") == false) false else obj.optBoolean("locked", true)
        return VaultLockStatus(
            locked = locked,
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
                    if (!isValidEnvVarKey(key)) continue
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
                if (!isValidEnvVarKey(key)) continue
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
        require(!isRedactedSecretPreview(value) && !isLikelyRedactedCredentialPreview(value)) {
            "检测到脱敏占位符，未提交环境变量 $cleanKey；如需修改请输入真实值"
        }
        val url = withProfile("/api/env").build()
        val body =
            JSONObject()
                .put("key", cleanKey)
                .put("value", value)
                .apply {
                    profile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("profile", it) }
                }
        val obj = executeJson(Request.Builder().url(url).put(oneShotJson(body)), beforeSend)
        obj.throwIfOkFalseWithDetail()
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
        obj.throwIfOkFalseWithDetail()
        if (obj.opt("ok") == false || obj.opt("deleted") == false || obj.opt("found") == false) return false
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
                ?: throw ApiException("服务端未返回有效 YAML 内容", 502, retryable = true)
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
        val rawErr = obj.vcString("error") ?: if (obj.opt("ok") == false) obj.vcString("detail") else null
        val ok = obj.opt("ok") != false && rawErr == null
        val warnings =
            obj
                .optJSONArray("warnings")
                ?.toVcStrings()
                .orEmpty()
                .map(::sanitizeFreeTextHostPaths)
        return RawYamlSaveResult(
            ok = ok,
            newHash = obj.vcString("hash") ?: obj.vcString("etag"),
            restartRequired = obj.optBoolean("restart_required", false),
            warnings = warnings,
            errorMessage = rawErr?.let(::sanitizeFreeTextHostPaths),
        )
    }

    // =========================================================================
    // D. Checkpoint Rollback (`rollback.*` RPC + `/api/ops/checkpoints`)
    // =========================================================================

    suspend fun listRollbackCheckpoints(
        sessionId: String,
        beforeSend: () -> Unit = {},
    ): RollbackListResult {
        val cleanSession = sessionId.trim()
        require(cleanSession.isNotEmpty() && cleanSession.none(Char::isISOControl)) { "请先打开一个有效会话再查看检查点" }
        val params = profileParams().put("session_id", cleanSession)
        val obj = rpc.call("rollback.list", params, beforeSend)
        val enabled = obj.optBoolean("enabled", true)
        return RollbackListResult(
            enabled = enabled,
            checkpoints = parseCheckpointsArray(obj.optJSONArray("checkpoints")),
        )
    }

    suspend fun diffRollbackCheckpoint(
        hash: String,
        sessionId: String,
        beforeSend: () -> Unit = {},
    ): RollbackDiffResult {
        val cleanSession = sessionId.trim()
        require(cleanSession.isNotEmpty() && cleanSession.none(Char::isISOControl)) { "会话 ID 无效" }
        val cleanHash = hash.trim()
        require(cleanHash.isNotEmpty() && cleanHash.none(Char::isISOControl)) { "检查点 hash 无效" }
        val params =
            profileParams()
                .put("session_id", cleanSession)
                .put("hash", cleanHash)
        val obj = rpc.call("rollback.diff", params, beforeSend)
        return RollbackDiffResult(
            checkpointId = cleanHash,
            summary = obj.vcString("stat").orEmpty(),
            changedFiles = obj.optJSONArray("files")?.toVcStrings().orEmpty(),
            unifiedDiff = (obj.opt("diff") as? String) ?: "",
            rendered = obj.opt("rendered") as? String,
        )
    }

    suspend fun restoreRollbackCheckpoint(
        hash: String,
        sessionId: String,
        filePath: String? = null,
        revertAll: Boolean = false,
        confirmedByUser: Boolean,
        beforeSend: () -> Unit = {},
    ): RollbackRestoreResult {
        require(confirmedByUser) { "执行检查点回滚前必须经过用户明确确认" }
        val cleanSession = sessionId.trim()
        require(cleanSession.isNotEmpty() && cleanSession.none(Char::isISOControl)) { "会话 ID 无效" }
        val cleanHash = hash.trim()
        require(cleanHash.isNotEmpty() && cleanHash.none(Char::isISOControl)) { "检查点 hash 无效" }
        val cleanFile = filePath?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanFile != null) {
            require(cleanFile.none(Char::isISOControl)) { "文件路径无效" }
            require(!revertAll) { "单文件恢复固定覆盖整文件，不能与 --all 同时使用" }
        }
        val params =
            profileParams()
                .put("session_id", cleanSession)
                .put("hash", cleanHash)
                .apply {
                    if (cleanFile != null) put("file_path", cleanFile)
                    if (revertAll) put("all", true)
                }
        val obj = rpc.call("rollback.restore", params, beforeSend)
        // Upstream rollback.restore returns RPC OK even on failure; fail closed unless success == true.
        val ok = obj.opt("success") == true
        val error = obj.vcString("error")
        return RollbackRestoreResult(
            ok = ok,
            checkpointId = cleanHash,
            restoredTo = obj.vcString("restored_to"),
            reason = obj.vcString("reason"),
            directory = obj.vcString("directory"),
            file = obj.vcString("file"),
            restoredFiles = obj.optJSONArray("restored_files")?.toVcStrings().orEmpty(),
            restoredFilesReported = obj.has("restored_files") && obj.optJSONArray("restored_files") != null,
            skippedUserEdits = obj.optJSONArray("skipped_user_edits")?.toVcStrings().orEmpty(),
            skippedOversize = obj.optJSONArray("skipped_oversize")?.toVcStrings().orEmpty(),
            failedDeletes = obj.optJSONArray("failed_deletes")?.toVcStrings().orEmpty(),
            historyRemoved = obj.vcLong("history_removed")?.toInt()?.coerceAtLeast(0) ?: 0,
            error = error,
            message = if (ok) obj.vcString("reason").orEmpty() else error ?: "服务端未确认回滚成功",
        )
    }

    suspend fun listOpsCheckpoints(beforeSend: () -> Unit = {}): OpsCheckpointsSnapshot {
        val url = withProfile("/api/ops/checkpoints").build()
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        val arr = obj.optJSONArray("sessions") ?: obj.optJSONArray("checkpoints")
        return OpsCheckpointsSnapshot(
            checkpoints = parseOpsCheckpointDirs(arr),
            totalBytes = obj.vcLong("total_bytes") ?: obj.vcLong("size_bytes") ?: 0L,
        )
    }

    suspend fun pruneOpsCheckpoints(beforeSend: () -> Unit = {}): OpsCheckpointPruneResult {
        // Upstream v1.1.2 POST /api/ops/checkpoints/prune accepts no body (ignores keep) and only starts a detached CLI job.
        val url = withProfile("/api/ops/checkpoints/prune").build()
        val obj = executeJson(Request.Builder().url(url).post(oneShotJson(JSONObject())), beforeSend)
        return OpsCheckpointPruneResult(
            started = obj.opt("ok") == true,
            pid = obj.vcLong("pid"),
            jobName = obj.vcString("name").orEmpty(),
        )
    }

    // =========================================================================
    // E. Inbound Webhooks CRUD (`/api/webhooks*` + `/api/messaging/platforms/webhook`)
    // =========================================================================

    suspend fun listWebhooks(beforeSend: () -> Unit = {}): WebhooksSnapshot = fetchWebhooks(beforeSend, requireSubscriptionsArray = false)

    private suspend fun fetchWebhooks(
        beforeSend: () -> Unit,
        requireSubscriptionsArray: Boolean,
    ): WebhooksSnapshot {
        val url = withProfile("/api/webhooks").build()
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        val arr = obj.optJSONArray("subscriptions")
        if (requireSubscriptionsArray && arr == null) {
            throw ApiException("服务端未返回有效路由列表，已阻止创建以防误覆盖原配置", 502)
        }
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

    suspend fun getWebhookPlatformStatus(beforeSend: () -> Unit = {}): WebhookPlatformRuntime? {
        val url = withProfile("/api/messaging/platforms").build()
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        val platforms = obj.optJSONArray("platforms") ?: return null
        for (i in 0 until platforms.length()) {
            val row = platforms.optJSONObject(i) ?: continue
            if (row.vcString("id") != "webhook") continue
            return WebhookPlatformRuntime(
                enabled = row.optBoolean("enabled", false),
                configured = row.optBoolean("configured", false),
                gatewayRunning = row.optBoolean("gateway_running", false),
                state = row.vcString("state").orEmpty(),
                errorCode = row.vcString("error_code"),
                errorMessage = row.vcString("error_message")?.let(::sanitizeFreeTextHostPaths),
                ingressUrl = row.vcString("ingress_url"),
                disabledByRelay = row.optBoolean("disabled_by_relay", false),
                relayFronted = row.optBoolean("relay_fronted", false),
                relayExclusive = row.optBoolean("relay_exclusive", false),
            )
        }
        return null
    }

    suspend fun setWebhooksEnabled(
        enabled: Boolean,
        beforeSend: () -> Unit = {},
    ): WebhookToggleResult {
        // Native v1.1.2 toggle: PUT /api/messaging/platforms/webhook changes only `enabled` without restarting or touching other fields.
        val url = withProfile("/api/messaging/platforms/webhook").build()
        val body =
            JSONObject()
                .put("enabled", enabled)
                .put("env", JSONObject())
                .put("clear_env", JSONArray())
                .apply { profile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("profile", it) } }
        val obj = executeJson(Request.Builder().url(url).put(oneShotJson(body)), beforeSend)
        if (obj.opt("ok") != true) {
            throw ApiException(
                obj.vcString("detail") ?: obj.vcString("error") ?: "服务端未确认 Webhook 启停变更，请刷新核对。",
                502,
                retryable = false,
                maybeAccepted = true,
            )
        }
        if (obj.vcString("platform") != "webhook") {
            throw ApiException(
                "服务端返回了不匹配的平台回执，请刷新核对 Webhook 状态。",
                502,
                retryable = false,
                maybeAccepted = true,
            )
        }
        val live = obj.optJSONObject("live")
        return WebhookToggleResult(
            ok = true,
            enabled = enabled,
            hotServed = obj.optBoolean("hot_served", false),
            liveState = live?.vcString("state"),
            liveDetail = live?.vcString("detail")?.let(::sanitizeFreeTextHostPaths),
        )
    }

    suspend fun createWebhookRoute(
        route: WebhookRouteConfig,
        existingRouteNames: Set<String> = emptySet(),
        beforeSend: () -> Unit = {},
    ): WebhookUpsertResult {
        val validationErrors =
            validateWebhookRouteConfig(
                route = route,
                existingNames = existingRouteNames,
                allowOverwrite = false,
            )
        require(validationErrors.isEmpty()) { validationErrors.first() }
        val cleanName = route.name.trim()
        val normalizedName = cleanName.lowercase(Locale.ROOT)
        val live = fetchWebhooks(beforeSend, requireSubscriptionsArray = true)
        if (live.routes.any { it.name.trim().lowercase(Locale.ROOT) == normalizedName }) {
            throw ApiException("路由「$cleanName」已存在，已阻止覆盖原配置；如需替换请从列表进入重建编辑。", 409)
        }
        return upsertWebhookRoute(route, beforeSend)
    }

    suspend fun upsertWebhookRoute(
        route: WebhookRouteConfig,
        beforeSend: () -> Unit = {},
    ): WebhookUpsertResult {
        val validationErrors = validateWebhookRouteConfig(route)
        require(validationErrors.isEmpty()) { validationErrors.first() }
        val url = withProfile("/api/webhooks").build()
        val cleanDeliver = route.deliver.trim().ifEmpty { "log" }
        val body =
            JSONObject()
                .put("name", route.name.trim())
                .put("prompt", route.promptTemplate)
                .put("deliver", cleanDeliver)
                .put("deliver_only", route.deliverOnly)
                .put("signature", route.signatureScheme.wireValue)
                .apply {
                    if (route.description.isNotBlank()) put("description", route.description.trim())
                    if (route.events.isNotEmpty()) put("events", JSONArray(route.events))
                    if (route.script.isNotBlank()) put("script", route.script)
                    if (route.skills.isNotEmpty()) put("skills", JSONArray(route.skills))
                    route.deliverChatId
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { put("deliver_chat_id", it) }
                    route.secret
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { put("secret", it) }
                }
        val obj = executeJson(Request.Builder().url(url).post(oneShotJson(body)), beforeSend)
        val parsed = parseWebhookRoute(obj) ?: route
        val secret = obj.vcString("secret")
        return WebhookUpsertResult(route = parsed.copy(secret = null), oneTimeSecret = secret)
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
        if (obj.opt("ok") != true) {
            throw ApiException(
                obj.vcString("detail") ?: obj.vcString("error") ?: "服务端未确认路由启停变更",
                502,
                retryable = false,
                maybeAccepted = true,
            )
        }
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
        if (obj.opt("ok") != true) {
            throw ApiException(
                obj.vcString("detail") ?: obj.vcString("error") ?: "服务端未确认删除路由",
                502,
                retryable = false,
                maybeAccepted = true,
            )
        }
        return true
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

    private fun oneShotJson(body: JSONObject) = OneShotRequestBody(body.toString().encodeToByteArray(), vaultJsonMediaType)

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
                val hash = row.vcString("hash") ?: continue
                val iso = row.vcString("timestamp").orEmpty()
                val parsedMs =
                    if (iso.isNotEmpty()) {
                        runCatching { Instant.parse(iso).toEpochMilli() }.getOrDefault(0L)
                    } else {
                        0L
                    }
                val message = row.vcString("message").orEmpty()
                add(
                    RollbackCheckpoint(
                        id = hash,
                        label = message.ifEmpty { hash },
                        timestampIso = iso,
                        timestampMs = parsedMs,
                        summary = message,
                    ),
                )
            }
        }
    }

    private fun parseOpsCheckpointDirs(arr: JSONArray?): List<RollbackCheckpoint> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val name = row.vcString("session") ?: continue
                add(
                    RollbackCheckpoint(
                        id = name,
                        label = name,
                        sessionId = name,
                        filesCount = row.vcLong("files")?.toInt() ?: 0,
                        sizeBytes = row.vcLong("bytes"),
                    ),
                )
            }
        }
    }

    private fun parseWebhookRoute(row: JSONObject): WebhookRouteConfig? {
        val name = row.vcString("name") ?: return null
        return WebhookRouteConfig(
            name = name,
            enabled = row.optBoolean("enabled", true),
            description = row.vcString("description").orEmpty(),
            events = row.optJSONArray("events")?.toVcStrings().orEmpty(),
            promptTemplate = (row.opt("prompt") as? String).orEmpty(),
            script = (row.opt("script") as? String).orEmpty(),
            skills = row.optJSONArray("skills")?.toVcStrings().orEmpty(),
            deliver = row.vcString("deliver") ?: "log",
            deliverOnly = row.optBoolean("deliver_only", false),
            deliverChatId = row.vcString("deliver_chat_id"),
            signatureScheme = WebhookSignatureScheme.fromWire(row.vcString("signature")),
            secret = null,
            secretSet = row.optBoolean("secret_set", false),
            url = row.vcString("url").orEmpty(),
            createdAt = row.vcString("created_at").orEmpty(),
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
        return http.newCall(request).awaitResponse(
            onFailure = { error ->
                if (error is AuthRefreshBackoffException) {
                    AuthRefreshBackoffApiException(error)
                } else {
                    ApiException(
                        message = if (isWrite) "配置或密钥变更结果尚未确认，请刷新核对" else "配置与密钥服务暂不可用",
                        retryable = !isWrite,
                        maybeAccepted = isWrite,
                    )
                }
            },
        ) { resp ->
            try {
                if (!resp.isSuccessful) {
                    val errText = runCatching { resp.peekBody(8192L).string() }.getOrDefault("")
                    val detail =
                        runCatching {
                            val errObj = StrictJsonReader(errText).read() as? JSONObject
                            errObj?.vcString("detail") ?: errObj?.vcString("error") ?: errObj?.vcString("message")
                        }.getOrNull()
                    val uncertainWrite = isWrite && (resp.code == 408 || (resp.code in 500..599 && resp.code != 501))
                    throw ApiException(
                        message =
                            detail
                                ?.let(::sanitizeFreeTextHostPaths)
                                ?.takeIf { it.isNotBlank() }
                                ?.take(240)
                                ?: httpMessage(resp.code),
                        httpCode = resp.code,
                        retryable = !uncertainWrite && (resp.code == 429 || (resp.code in 500..599 && resp.code != 501)),
                        maybeAccepted = uncertainWrite,
                    )
                }
                val source = resp.body.source()
                if (resp.body.contentLength() > MAX_VAULT_CONFIG_HTTP_BYTES ||
                    source.request(MAX_VAULT_CONFIG_HTTP_BYTES + 1)
                ) {
                    throw ApiException(
                        "配置响应超出 4 MiB 上限",
                        502,
                        retryable = !isWrite,
                        maybeAccepted = isWrite,
                    )
                }
                val raw =
                    Charsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(source.readByteArray()))
                        .toString()
                if (raw.isBlank()) {
                    if (isWrite) {
                        throw ApiException(
                            "服务端已返回成功状态但回执为空，请刷新核对。",
                            502,
                            retryable = false,
                            maybeAccepted = true,
                        )
                    }
                    throw ApiException("配置服务返回空响应", 502, retryable = true)
                } else {
                    StrictJsonReader(raw).read() as? JSONObject
                        ?: throw ApiException(
                            "配置服务返回格式无效",
                            502,
                            retryable = !isWrite,
                            maybeAccepted = isWrite,
                        )
                }
            } catch (err: Exception) {
                when (err) {
                    is ApiException -> throw err
                    is JSONException,
                    is IllegalArgumentException,
                    is NumberFormatException,
                    is CharacterCodingException,
                    ->
                        throw ApiException(
                            "配置服务返回格式无效",
                            502,
                            retryable = !isWrite,
                            maybeAccepted = isWrite,
                        )
                    is IOException ->
                        throw ApiException(
                            if (isWrite) "配置或密钥变更结果尚未确认，请刷新核对" else "读取配置服务响应失败",
                            503,
                            retryable = !isWrite,
                            maybeAccepted = isWrite,
                        )
                    else -> throw err
                }
            }
        }
    }
}

private fun maskEnvPreview(value: String): String =
    when {
        value.isEmpty() -> "(未设置)"
        value.length <= 6 -> "••••••"
        else -> "${value.take(2)}••••${value.takeLast(2)}"
    }

private fun JSONObject.rejectExplicitFailure(
    defaultMessage: String,
    maybeAccepted: Boolean = false,
) {
    val errMsg = vcString("error") ?: if (opt("ok") == false) vcString("detail") else null
    if (opt("ok") == false || errMsg != null) {
        throw ApiException(
            message = sanitizeFreeTextHostPaths(errMsg ?: defaultMessage).take(240),
            httpCode = 502,
            retryable = false,
            maybeAccepted = maybeAccepted,
        )
    }
}

private fun JSONObject.throwIfOkFalseWithDetail() {
    val errMsg = vcString("error") ?: if (opt("ok") == false) vcString("detail") else null
    if (errMsg != null) {
        throw ApiException(
            message = sanitizeFreeTextHostPaths(errMsg).take(240),
            httpCode = 502,
            retryable = false,
            maybeAccepted = false,
        )
    }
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
