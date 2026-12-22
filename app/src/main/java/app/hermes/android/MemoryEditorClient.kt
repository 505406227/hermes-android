package app.hermes.android

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CancellationException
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

internal const val DEFAULT_MEMORY_CHAR_LIMIT = 2200
internal const val DEFAULT_USER_CHAR_LIMIT = 1375
internal const val MEMORY_ENTRY_DELIMITER = "\n§\n"

private const val MAX_MEMORY_HTTP_BYTES = 2L * 1024L * 1024L
private val memoryProviderNameRegex = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$")

internal val LocalMemoryEditorClient = staticCompositionLocalOf<MemoryEditorClient?> { null }

internal enum class MemoryResetTarget(
    val wireValue: String,
    val label: String,
    val affectedFiles: String,
) {
    MEMORY("memory", "仅重置 MEMORY.md", "MEMORY.md"),
    USER("user", "仅重置 USER.md", "USER.md"),
    ALL("all", "重置全部内置记忆", "MEMORY.md 与 USER.md"),
}

@Immutable
internal data class MemoryProviderExternalDependency(
    val name: String,
    val installCommand: String = "",
    val checkCommand: String = "",
)

@Immutable
internal data class MemoryProviderSetupInfo(
    val pipDependencies: List<String> = emptyList(),
    val pythonDependenciesDeclared: Boolean = false,
    val externalDependencies: List<MemoryProviderExternalDependency> = emptyList(),
    val requiredEnv: List<String> = emptyList(),
    val dependenciesInstalled: Boolean = true,
)

@Immutable
internal data class MemoryProviderOption(
    val name: String,
    val description: String = "",
    val available: Boolean = false,
    val configured: Boolean = false,
    val status: String = "unavailable",
    val setup: MemoryProviderSetupInfo? = null,
)

@Immutable
internal data class MemoryBuiltinConfig(
    val memoryEnabled: Boolean = true,
    val userProfileEnabled: Boolean = true,
    val writeApproval: Boolean = false,
    val memoryCharLimit: Int = DEFAULT_MEMORY_CHAR_LIMIT,
    val userCharLimit: Int = DEFAULT_USER_CHAR_LIMIT,
    val nudgeInterval: Int = 10,
    val activeProvider: String = "",
)

@Immutable
internal data class MemoryStatusSnapshot(
    val activeProvider: String = "",
    val providers: List<MemoryProviderOption> = emptyList(),
    val memoryBytes: Long = 0L,
    val userBytes: Long = 0L,
    val config: MemoryBuiltinConfig = MemoryBuiltinConfig(),
) {
    val memoryLimit: Int get() = config.memoryCharLimit.coerceAtLeast(1)
    val userLimit: Int get() = config.userCharLimit.coerceAtLeast(1)
}

@Immutable
internal data class MemoryChunkEntry(
    val nodeId: String,
    val source: StarMapMemorySource,
    val index: Int,
    val fingerprint: String,
    val title: String,
    val body: String,
    val timestamp: Long? = null,
)

@Immutable
internal data class MemoryProviderFieldOption(
    val value: String,
    val label: String,
    val description: String = "",
)

@Immutable
internal data class MemoryProviderField(
    val key: String,
    val label: String,
    val kind: String,
    val description: String = "",
    val placeholder: String = "",
    val required: Boolean = false,
    val value: String = "",
    val isSet: Boolean = false,
    val options: List<MemoryProviderFieldOption> = emptyList(),
    val url: String = "",
    val minimum: Double? = null,
    val maximum: Double? = null,
    val step: Double? = null,
    val whenConditions: Map<String, String> = emptyMap(),
) {
    val isSecret: Boolean get() = kind == "secret"

    override fun toString(): String =
        "MemoryProviderField(key=$key, kind=$kind, isSet=$isSet, value=${if (isSecret) "<redacted>" else value})"
}

@Immutable
internal data class MemoryProviderConfigSchema(
    val name: String,
    val label: String,
    val docsUrl: String = "",
    val fields: List<MemoryProviderField> = emptyList(),
    val setup: MemoryProviderSetupInfo? = null,
)

@Immutable
internal data class MemoryProviderSetupStepResult(
    val kind: String,
    val name: String,
    val status: String,
    val command: String = "",
    val returnCode: Int? = null,
    val stdout: String = "",
    val stderr: String = "",
)

@Immutable
internal data class MemoryProviderSetupOutcome(
    val ok: Boolean,
    val provider: String,
    val results: List<MemoryProviderSetupStepResult> = emptyList(),
    val updatedStatus: MemoryProviderOption? = null,
)

@Immutable
internal data class MemoryResetOutcome(
    val ok: Boolean,
    val deletedFiles: List<String> = emptyList(),
)

/**
 * Section N client for Memory, User Profile, External Providers, and Star Map (`/api/learning/{path}`):
 * - `GET /api/memory`, `PUT /api/memory/provider`, `POST /api/memory/reset`
 * - `GET/PUT /api/memory/providers/{name}/config`, `POST /api/memory/providers/{name}/setup`
 * - `GET/PUT /api/config` (`memory.memory_enabled`, `user_profile_enabled`, `write_approval`, limits)
 * - `GET /api/learning/graph`, `GET/PUT/DELETE /api/learning/node`
 */
internal class MemoryEditorClient(
    private val origin: HttpUrl,
    client: OkHttpClient,
    private val identity: () -> NativeAccountIdentity?,
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val readHttp =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    private val writeHttp =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()

    // ── Pending write approval slash command helpers ──────────────────────────

    fun memoryPendingCommand(): String = "/memory pending"

    fun memoryApproveCommand(id: String? = null): String =
        if (id.isNullOrBlank()) "/memory approve" else "/memory approve ${id.trim()}"

    fun memoryRejectCommand(id: String? = null): String =
        if (id.isNullOrBlank()) "/memory reject" else "/memory reject ${id.trim()}"

    // ── Built-in Memory Status & Config ───────────────────────────────────────

    suspend fun getMemoryStatus(
        profile: String,
        includeConfig: Boolean = true,
    ): MemoryStatusSnapshot {
        validateCapabilityProfile(profile)
        val memJson = executeJson("GET", "/api/memory", profile = profile) as? JSONObject ?: throw invalidCapabilityPayload()
        val active = memJson.optStringTrim("active")
        val providers = memJson.optJSONArray("providers").mapObjects(::parseMemoryProviderOption)
        val builtin = memJson.optJSONObject("builtin_files") ?: memJson.optJSONObject("builtin_sizes")
        val memoryBytes = readNonNegBytes(builtin, "memory", "MEMORY.md")
        val userBytes = readNonNegBytes(builtin, "user", "USER.md")

        val config =
            if (includeConfig) {
                try {
                    getMemoryConfig(profile)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: ApiException) {
                    if (err.httpCode == 401 || err.httpCode == 403) throw err
                    MemoryBuiltinConfig(activeProvider = active)
                } catch (_: Exception) {
                    MemoryBuiltinConfig(activeProvider = active)
                }
            } else {
                MemoryBuiltinConfig(activeProvider = active)
            }
        return MemoryStatusSnapshot(
            activeProvider = active,
            providers = providers,
            memoryBytes = memoryBytes,
            userBytes = userBytes,
            config = config.copy(activeProvider = active),
        )
    }

    suspend fun getMemoryConfig(profile: String): MemoryBuiltinConfig {
        validateCapabilityProfile(profile)
        val root = executeJson("GET", "/api/config", profile = profile) as? JSONObject ?: throw invalidCapabilityPayload()
        val mem = root.optJSONObject("memory") ?: JSONObject()
        return MemoryBuiltinConfig(
            memoryEnabled = mem.opt("memory_enabled") as? Boolean ?: true,
            userProfileEnabled = mem.opt("user_profile_enabled") as? Boolean ?: true,
            writeApproval = mem.opt("write_approval") as? Boolean ?: false,
            memoryCharLimit = mem.optNonNegInt("memory_char_limit").takeIf { it > 0 } ?: DEFAULT_MEMORY_CHAR_LIMIT,
            userCharLimit = mem.optNonNegInt("user_char_limit").takeIf { it > 0 } ?: DEFAULT_USER_CHAR_LIMIT,
            nudgeInterval = mem.optNonNegInt("nudge_interval").takeIf { it > 0 } ?: 10,
            activeProvider = mem.optStringTrim("provider"),
        )
    }

    suspend fun updateMemoryConfig(
        profile: String,
        memoryEnabled: Boolean? = null,
        userProfileEnabled: Boolean? = null,
        writeApproval: Boolean? = null,
        memoryCharLimit: Int? = null,
        userCharLimit: Int? = null,
    ): MemoryBuiltinConfig {
        validateCapabilityProfile(profile)
        val patch = JSONObject()
        if (memoryEnabled != null) patch.put("memory_enabled", memoryEnabled)
        if (userProfileEnabled != null) patch.put("user_profile_enabled", userProfileEnabled)
        if (writeApproval != null) patch.put("write_approval", writeApproval)
        if (memoryCharLimit != null) {
            require(memoryCharLimit in 200..50_000) { "MEMORY.md 字符上限需在 200 至 50000 之间" }
            patch.put("memory_char_limit", memoryCharLimit)
        }
        if (userCharLimit != null) {
            require(userCharLimit in 200..50_000) { "USER.md 字符上限需在 200 至 50000 之间" }
            patch.put("user_char_limit", userCharLimit)
        }
        require(patch.length() > 0) { "没有需要保存的记忆配置更改" }
        val body =
            JSONObject()
                .put("config", JSONObject().put("memory", patch))
                .put("profile", profile)
        executeJson("PUT", "/api/config", profile = profile, body = body)
        return try {
            getMemoryConfig(profile)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: ApiException) {
            if (err.httpCode == 401 || err.httpCode == 403) throw err
            MemoryBuiltinConfig(
                memoryEnabled = memoryEnabled ?: true,
                userProfileEnabled = userProfileEnabled ?: true,
                writeApproval = writeApproval ?: false,
                memoryCharLimit = memoryCharLimit ?: DEFAULT_MEMORY_CHAR_LIMIT,
                userCharLimit = userCharLimit ?: DEFAULT_USER_CHAR_LIMIT,
            )
        } catch (_: Exception) {
            MemoryBuiltinConfig(
                memoryEnabled = memoryEnabled ?: true,
                userProfileEnabled = userProfileEnabled ?: true,
                writeApproval = writeApproval ?: false,
                memoryCharLimit = memoryCharLimit ?: DEFAULT_MEMORY_CHAR_LIMIT,
                userCharLimit = userCharLimit ?: DEFAULT_USER_CHAR_LIMIT,
            )
        }
    }

    // ── External Memory Provider Switching, Config & Setup ────────────────────

    suspend fun setMemoryProvider(
        profile: String,
        provider: String,
    ): String {
        validateCapabilityProfile(profile)
        val normalized = provider.trim()
        if (normalized.isNotEmpty() && normalized != "built-in") {
            validateMemoryProviderName(normalized)
        }
        val body = JSONObject().put("provider", normalized)
        val json =
            executeJson("PUT", "/api/memory/provider", profile = profile, body = body) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return json.optStringTrim("active")
    }

    suspend fun resetMemory(
        profile: String,
        target: MemoryResetTarget,
    ): MemoryResetOutcome {
        validateCapabilityProfile(profile)
        val body = JSONObject().put("target", target.wireValue)
        val json =
            executeJson("POST", "/api/memory/reset", profile = profile, body = body) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return MemoryResetOutcome(
            ok = json.opt("ok") as? Boolean ?: true,
            deletedFiles = json.optJSONArray("deleted").toTrimmedStringList(),
        )
    }

    suspend fun getMemoryProviderConfig(
        profile: String,
        providerName: String,
        surface: String? = null,
    ): MemoryProviderConfigSchema {
        validateCapabilityProfile(profile)
        val cleanName = validateMemoryProviderName(providerName)
        val query = surface?.trim()?.takeIf { it.isNotEmpty() }?.let { mapOf("surface" to it) } ?: emptyMap()
        val json =
            executeJson(
                method = "GET",
                path = "/api/memory/providers/$cleanName/config",
                profile = profile,
                query = query,
            ) as? JSONObject ?: throw invalidCapabilityPayload()
        val fields =
            json.optJSONArray("fields").mapObjects { row ->
                val kind = row.optStringTrim("kind").ifBlank { "text" }
                val rawValue =
                    if (kind == "secret") {
                        ""
                    } else {
                        when (val v = row.opt("value")) {
                            null, JSONObject.NULL -> ""
                            else -> v.toString()
                        }
                    }
                val options =
                    row.optJSONArray("options").mapObjects { opt ->
                        MemoryProviderFieldOption(
                            value = opt.optStringTrim("value"),
                            label = opt.optStringTrim("label").ifBlank { opt.optStringTrim("value") },
                            description = opt.optStringTrim("description"),
                        )
                    }
                val whenObj = row.optJSONObject("when")
                val whenMap =
                    buildMap {
                        if (whenObj != null) {
                            for (k in whenObj.keys()) {
                                val v = whenObj.opt(k)
                                if (v != null && v != JSONObject.NULL) put(k, v.toString())
                            }
                        }
                    }
                MemoryProviderField(
                    key = row.optStringTrim("key"),
                    label = row.optStringTrim("label").ifBlank { row.optStringTrim("key") },
                    kind = kind,
                    description = row.optStringTrim("description"),
                    placeholder = row.optStringTrim("placeholder"),
                    required = row.opt("required") as? Boolean ?: false,
                    value = rawValue,
                    isSet = row.opt("is_set") as? Boolean ?: false,
                    options = options,
                    url = row.optStringTrim("url"),
                    minimum = row.optNullableDouble("minimum"),
                    maximum = row.optNullableDouble("maximum"),
                    step = row.optNullableDouble("step"),
                    whenConditions = whenMap,
                )
            }.filter { it.key.isNotEmpty() }
        return MemoryProviderConfigSchema(
            name = json.optStringTrim("name").ifBlank { cleanName },
            label = json.optStringTrim("label").ifBlank { cleanName },
            docsUrl = json.optStringTrim("docs_url"),
            fields = fields,
            setup = json.optJSONObject("setup")?.let(::parseMemorySetupInfo),
        )
    }

    suspend fun updateMemoryProviderConfig(
        profile: String,
        providerName: String,
        values: Map<String, Any>,
        surface: String? = null,
    ): String {
        validateCapabilityProfile(profile)
        val cleanName = validateMemoryProviderName(providerName)
        val query = surface?.trim()?.takeIf { it.isNotEmpty() }?.let { mapOf("surface" to it) } ?: emptyMap()
        val valuesObj = JSONObject()
        values.forEach { (k, v) -> valuesObj.put(k, v) }
        val body = JSONObject().put("values", valuesObj)
        val json =
            executeJson(
                method = "PUT",
                path = "/api/memory/providers/$cleanName/config",
                profile = profile,
                query = query,
                body = body,
            ) as? JSONObject ?: throw invalidCapabilityPayload()
        return json.optStringTrim("active").ifBlank { cleanName }
    }

    suspend fun setupMemoryProvider(
        profile: String,
        providerName: String,
        values: Map<String, Any> = emptyMap(),
    ): MemoryProviderSetupOutcome {
        validateCapabilityProfile(profile)
        val cleanName = validateMemoryProviderName(providerName)
        val valuesObj = JSONObject()
        values.forEach { (k, v) -> valuesObj.put(k, v) }
        val body = JSONObject().put("values", valuesObj)
        val json =
            executeJson(
                method = "POST",
                path = "/api/memory/providers/$cleanName/setup",
                profile = profile,
                body = body,
            ) as? JSONObject ?: throw invalidCapabilityPayload()
        val steps =
            json.optJSONArray("results").mapObjects { row ->
                MemoryProviderSetupStepResult(
                    kind = row.optStringTrim("kind"),
                    name = row.optStringTrim("name"),
                    status = row.optStringTrim("status"),
                    command = row.optStringTrim("command"),
                    returnCode = row.optNullableInt("returncode"),
                    stdout = sanitizeFreeTextHostPaths(row.optStringTrim("stdout")),
                    stderr = sanitizeFreeTextHostPaths(row.optStringTrim("stderr")),
                )
            }
        return MemoryProviderSetupOutcome(
            ok = json.opt("ok") as? Boolean ?: false,
            provider = json.optStringTrim("provider").ifBlank { cleanName },
            results = steps,
            updatedStatus = json.optJSONObject("status")?.let(::parseMemoryProviderOption),
        )
    }

    // ── Learning Graph / Star Map & Built-In Memory Entry Editing ─────────────

    suspend fun getLearningGraph(profile: String): StarMapGraph {
        validateCapabilityProfile(profile)
        val json = executeJson("GET", "/api/learning/graph", profile = profile) as? JSONObject ?: throw invalidCapabilityPayload()
        return parseStarMapGraph(json)
    }

    suspend fun loadMemoryEntries(profile: String): Pair<List<MemoryChunkEntry>, List<MemoryChunkEntry>> {
        val graph = getLearningGraph(profile)
        return splitMemoryChunkEntries(graph)
    }

    suspend fun getLearningNode(
        profile: String,
        nodeId: String,
    ): StarMapNodeDetail {
        validateCapabilityProfile(profile)
        val cleanId = requireNonBlankField(nodeId, "节点标识")
        val json =
            executeJson(
                method = "GET",
                path = "/api/learning/node",
                profile = profile,
                query = mapOf("id" to cleanId),
            ) as? JSONObject ?: throw invalidCapabilityPayload()
        return StarMapNodeDetail(
            ok = json.opt("ok") as? Boolean ?: true,
            kind = StarMapNodeKind.fromWire(json.optNullableString("kind")),
            id = json.optStringTrim("id").ifBlank { cleanId },
            label = json.optStringTrim("label").ifBlank { cleanId },
            content = json.opt("content") as? String ?: "",
            linkedSessionId = json.optNullableString("session_id") ?: json.optNullableString("sessionId"),
        )
    }

    suspend fun updateLearningNode(
        profile: String,
        nodeId: String,
        content: String,
    ): StarMapNodeMutationResult {
        validateCapabilityProfile(profile)
        val cleanId = requireNonBlankField(nodeId, "节点标识")
        val body =
            JSONObject()
                .put("id", cleanId)
                .put("content", content)
                .put("profile", profile)
        val json =
            executeJson("PUT", "/api/learning/node", profile = profile, body = body) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return StarMapNodeMutationResult(
            ok = json.opt("ok") as? Boolean ?: true,
            message = sanitizeFreeTextHostPaths(json.optStringTrim("message")),
        )
    }

    suspend fun deleteLearningNode(
        profile: String,
        nodeId: String,
    ): StarMapNodeMutationResult {
        validateCapabilityProfile(profile)
        val cleanId = requireNonBlankField(nodeId, "节点标识")
        val body =
            JSONObject()
                .put("id", cleanId)
                .put("profile", profile)
        val json =
            executeJson("DELETE", "/api/learning/node", profile = profile, body = body) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return StarMapNodeMutationResult(
            ok = json.opt("ok") as? Boolean ?: true,
            message = sanitizeFreeTextHostPaths(json.optStringTrim("message")),
        )
    }

    // ── Shared Strict HTTP Execution ──────────────────────────────────────────

    private suspend fun executeJson(
        method: String,
        path: String,
        profile: String,
        query: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
    ): Any {
        val owner = identity() ?: throw ApiException(LOGIN_EXPIRED_MESSAGE, 401)
        val urlBuilder = buildOriginUrlBuilder(origin, path).addQueryParameter("profile", profile)
        query.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
        val isWrite = method != "GET"
        val requestBody =
            if (isWrite && body != null) {
                OneShotRequestBody(body.toString().encodeToByteArray(), jsonMedia)
            } else if (isWrite && method != "DELETE") {
                OneShotRequestBody("{}".encodeToByteArray(), jsonMedia)
            } else {
                null
            }
        val guard =
            NativeWriteGuard {
                if (identity() != owner) throw ApiException("登录状态已更改", 401)
            }
        val request =
            Request
                .Builder()
                .url(urlBuilder.build())
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .method(method, requestBody)
                .apply { if (isWrite) tag(NativeWriteGuard::class.java, guard) }
                .build()
        if (isWrite) guard.verify()
        val transport = if (isWrite) writeHttp else readHttp
        return suspendCancellableCoroutine { continuation ->
            val call = transport.newCall(request)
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
                            Result.failure(ApiException("网络或服务器暂不可用，请稍后重试", 503, retryable = true, maybeAccepted = isWrite)),
                        )
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use { res ->
                                    val rawBytes = readBoundedResponseBytes(res, MAX_MEMORY_HTTP_BYTES)
                                    val rawText =
                                        Charsets.UTF_8
                                            .newDecoder()
                                            .decode(ByteBuffer.wrap(rawBytes))
                                            .toString()
                                    if (!res.isSuccessful) {
                                        val detail = extractServerErrorDetail(rawText)
                                        throw capabilityManagementHttpError(res.code, detail)
                                    }
                                    if (identity() != owner) throw ApiException("登录状态已更改", 401)
                                    val parsed =
                                        if (rawText.isBlank()) {
                                            JSONObject().put("ok", true)
                                        } else {
                                            StrictJsonReader(rawText).read()
                                        }
                                    if (parsed is JSONObject && parsed.has("profile") &&
                                        !parsed.isNull("profile") && parsed.opt("profile") != profile
                                    ) {
                                        throw ApiException("返回的记忆数据与所选 Bot 不一致", 502)
                                    }
                                    parsed
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> throw error
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw invalidCapabilityPayload()
                                    is IOException ->
                                        throw ApiException("读取服务器响应失败，请稍后重试", 503, retryable = true, maybeAccepted = isWrite)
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

internal fun validateMemoryProviderName(raw: String): String {
    val clean = raw.trim()
    require(memoryProviderNameRegex.matches(clean)) { "无效的外部记忆提供方名称：$clean" }
    return clean
}

internal fun splitMemoryChunkEntries(graph: StarMapGraph): Pair<List<MemoryChunkEntry>, List<MemoryChunkEntry>> {
    val memoryNodesBySource =
        graph.nodes
            .filter { it.kind == StarMapNodeKind.MEMORY }
            .groupBy { it.memorySource }
    val usedNodeIds = HashSet<String>()
    val ordinalBySource = mutableMapOf<StarMapMemorySource, Int>()
    val memoryList = mutableListOf<MemoryChunkEntry>()
    val userList = mutableListOf<MemoryChunkEntry>()

    graph.memory.forEachIndexed { idx, card ->
        val candidates = memoryNodesBySource[card.source].orEmpty()
        val fp = card.fingerprint.trim()
        val sourceOrdinal = ordinalBySource[card.source] ?: 0
        ordinalBySource[card.source] = sourceOrdinal + 1

        val matchedNode =
            if (fp.isNotEmpty()) {
                candidates.firstOrNull { it.id !in usedNodeIds && it.id.endsWith(":$fp") }
            } else {
                null
            }
                ?: card.title.takeIf { it.isNotBlank() }?.let { title ->
                    candidates.firstOrNull { it.id !in usedNodeIds && it.label == title }
                }
                ?: candidates.getOrNull(sourceOrdinal)?.takeIf { it.id !in usedNodeIds }

        val matchingNodeId =
            if (matchedNode != null) {
                usedNodeIds.add(matchedNode.id)
                matchedNode.id
            } else if (fp.isNotEmpty()) {
                "memory:${card.source.wireValue}:$idx:$fp"
            } else {
                "memory:${card.source.wireValue}:$idx"
            }
        val entry =
            MemoryChunkEntry(
                nodeId = matchingNodeId,
                source = card.source,
                index = idx,
                fingerprint = fp,
                title = card.title.ifBlank { card.body.lineSequence().firstOrNull().orEmpty().take(80) },
                body = card.body,
                timestamp = card.timestamp,
            )
        if (card.source == StarMapMemorySource.PROFILE) userList.add(entry) else memoryList.add(entry)
    }
    return memoryList to userList
}

internal fun isMemoryFieldVisible(
    field: MemoryProviderField,
    currentValues: Map<String, String>,
): Boolean {
    if (field.whenConditions.isEmpty()) return true
    return field.whenConditions.all { (key, expected) ->
        currentValues[key]?.equals(expected, ignoreCase = true) == true
    }
}

private fun readNonNegBytes(
    obj: JSONObject?,
    vararg keys: String,
): Long {
    if (obj == null) return 0L
    for (key in keys) {
        if (!obj.has(key) || obj.isNull(key)) continue
        val value =
            when (val raw = obj.opt(key)) {
                is Long -> raw
                is Int -> raw.toLong()
                is Double -> if (raw.isFinite()) raw.toLong() else -1L
                else -> -1L
            }
        if (value >= 0L) return value
    }
    return 0L
}

private fun parseMemoryProviderOption(row: JSONObject): MemoryProviderOption =
    MemoryProviderOption(
        name = row.optStringTrim("name").ifBlank { row.optStringTrim("id") },
        description = row.optStringTrim("description"),
        available = row.opt("available") as? Boolean ?: false,
        configured = row.opt("configured") as? Boolean ?: false,
        status = row.optStringTrim("status").ifBlank { if (row.opt("available") == true) "ready" else "unavailable" },
        setup = row.optJSONObject("setup")?.let(::parseMemorySetupInfo),
    )

private fun parseMemorySetupInfo(obj: JSONObject): MemoryProviderSetupInfo =
    MemoryProviderSetupInfo(
        pipDependencies = obj.optJSONArray("pip_dependencies").toTrimmedStringList(),
        pythonDependenciesDeclared = obj.opt("python_dependencies_declared") as? Boolean ?: false,
        externalDependencies =
            obj.optJSONArray("external_dependencies").mapObjects { dep ->
                MemoryProviderExternalDependency(
                    name = dep.optStringTrim("name"),
                    installCommand = dep.optStringTrim("install"),
                    checkCommand = dep.optStringTrim("check"),
                )
            },
        requiredEnv = obj.optJSONArray("required_env").toTrimmedStringList(),
        dependenciesInstalled = obj.opt("dependencies_installed") as? Boolean ?: true,
    )
