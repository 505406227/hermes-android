package app.hermes.android

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
import java.util.Locale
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
    val pendingCount: Int = 0,
    val config: MemoryBuiltinConfig = MemoryBuiltinConfig(),
) {
    val memoryLimit: Int get() = config.memoryCharLimit.coerceAtLeast(1)
    val userLimit: Int get() = config.userCharLimit.coerceAtLeast(1)
}

@Immutable
internal data class PendingMemoryOperation(
    val action: String,
    val target: String,
    val before: String?,
    val after: String?,
    val oldText: String?,
    val newText: String?,
    val pinned: Boolean,
    val stale: Boolean,
)

@Immutable
internal data class PendingMemoryItem(
    val id: String,
    val origin: String,
    val target: String,
    val action: String,
    val createdAtSeconds: Double?,
    val summary: String,
    val stale: Boolean,
    val unpinned: Boolean,
    val operations: List<PendingMemoryOperation>,
) {
    val canApprove: Boolean get() = !stale && !unpinned && operations.isNotEmpty() && operations.none { it.stale }
    val isMixedBatch: Boolean get() = operations.size > 1
}

@Immutable
internal data class PendingMemoryQueue(
    val writeApproval: Boolean,
    val items: List<PendingMemoryItem>,
)

@Immutable
internal data class PendingMemoryFailure(
    val id: String,
    val error: String,
)

@Immutable
internal data class PendingMemoryApproveOutcome(
    val ok: Boolean,
    val applied: Int,
    val failed: List<PendingMemoryFailure>,
    val warnings: List<String>,
    val remaining: Int,
)

@Immutable
internal data class PendingMemoryDiscardOutcome(
    val ok: Boolean,
    val discarded: Int,
    val failed: List<PendingMemoryFailure>,
    val remaining: Int,
)

private val pendingMemoryIdRegex = Regex("^[0-9a-f]{8}$")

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

    fun memoryApproveCommand(id: String? = null): String = if (id.isNullOrBlank()) "/memory approve" else "/memory approve ${id.trim()}"

    fun memoryRejectCommand(id: String? = null): String = if (id.isNullOrBlank()) "/memory reject" else "/memory reject ${id.trim()}"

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
        val pendingCount = memJson.optNonNegInt("pending_count")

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
            pendingCount = pendingCount,
            config = config.copy(activeProvider = active),
        )
    }

    // ── Pending Memory Write Approval (`/api/memory/pending*`, v1.1.2+) ───────

    suspend fun getPendingMemoryWrites(profile: String): PendingMemoryQueue {
        validateCapabilityProfile(profile)
        val root = executeJson("GET", "/api/memory/pending", profile = profile) as? JSONObject ?: throw invalidCapabilityPayload()
        val arr = root.optJSONArray("items") ?: throw invalidCapabilityPayload()
        val items =
            buildList {
                for (i in 0 until arr.length()) {
                    val row = arr.optJSONObject(i) ?: continue
                    val id = row.optStringTrim("id")
                    if (!pendingMemoryIdRegex.matches(id)) continue
                    val ops =
                        row.optJSONArray("operations").mapObjects { op ->
                            PendingMemoryOperation(
                                action = op.optStringTrim("action"),
                                target = op.optStringTrim("target"),
                                before = op.optRawNullableString("before"),
                                after = op.optRawNullableString("after"),
                                oldText = op.optRawNullableString("old_text"),
                                newText = op.optRawNullableString("new_text"),
                                pinned = op.opt("pinned") == true,
                                stale = op.opt("stale") == true,
                            )
                        }
                    add(
                        PendingMemoryItem(
                            id = id,
                            origin = row.optStringTrim("origin"),
                            target = row.optStringTrim("target"),
                            action = row.optStringTrim("action"),
                            createdAtSeconds = row.optNullableDouble("created_at"),
                            summary = row.optStringTrim("summary"),
                            stale = row.opt("stale") == true,
                            unpinned = row.opt("unpinned") == true,
                            operations = ops,
                        ),
                    )
                }
            }
        return PendingMemoryQueue(
            writeApproval = root.opt("write_approval") == true,
            items = items,
        )
    }

    suspend fun approvePendingMemory(
        profile: String,
        pendingId: String,
        ids: List<String>? = null,
    ): PendingMemoryApproveOutcome {
        val (target, body) = buildPendingMemoryActionRequest(profile, pendingId, ids)
        val root =
            executeJson(
                method = "POST",
                path = "/api/memory/pending/$target/approve",
                profile = profile,
                body = body,
            ) as? JSONObject ?: throw uncertainPendingMemoryMutation()
        val ok = root.opt("ok") as? Boolean ?: throw uncertainPendingMemoryMutation()
        val applied = root.optStrictNonNegInt("applied") ?: throw uncertainPendingMemoryMutation()
        val remaining = root.optStrictNonNegInt("remaining") ?: throw uncertainPendingMemoryMutation()
        val failed = parsePendingMemoryFailures(root.optJSONArray("failed"))
        val warnings =
            root
                .optJSONArray("warnings")
                ?.let { arr ->
                    buildList {
                        for (i in 0 until arr.length()) {
                            (arr.opt(i) as? String)?.trim()?.takeIf(String::isNotEmpty)?.let(::add)
                        }
                    }
                }.orEmpty()
        return PendingMemoryApproveOutcome(
            ok = ok,
            applied = applied,
            failed = failed,
            warnings = warnings,
            remaining = remaining,
        )
    }

    suspend fun discardPendingMemory(
        profile: String,
        pendingId: String,
        ids: List<String>? = null,
    ): PendingMemoryDiscardOutcome {
        val (target, body) = buildPendingMemoryActionRequest(profile, pendingId, ids)
        val root =
            executeJson(
                method = "POST",
                path = "/api/memory/pending/$target/discard",
                profile = profile,
                body = body,
            ) as? JSONObject ?: throw uncertainPendingMemoryMutation()
        val ok = root.opt("ok") as? Boolean ?: throw uncertainPendingMemoryMutation()
        val discarded = root.optStrictNonNegInt("discarded") ?: throw uncertainPendingMemoryMutation()
        val remaining = root.optStrictNonNegInt("remaining") ?: throw uncertainPendingMemoryMutation()
        return PendingMemoryDiscardOutcome(
            ok = ok,
            discarded = discarded,
            failed = parsePendingMemoryFailures(root.optJSONArray("failed")),
            remaining = remaining,
        )
    }

    private fun buildPendingMemoryActionRequest(
        profile: String,
        pendingId: String,
        ids: List<String>?,
    ): Pair<String, JSONObject?> {
        validateCapabilityProfile(profile)
        if (ids != null) {
            require(pendingId == "all") { "批量待审记忆操作必须使用目标 all" }
            val deduped = ids.distinct()
            require(deduped.isNotEmpty()) { "请至少选择一条待审记忆记录" }
            require(deduped.all { pendingMemoryIdRegex.matches(it) }) { "待审记忆 ID 格式无效" }
            return "all" to JSONObject().put("ids", JSONArray(deduped))
        }
        require(pendingMemoryIdRegex.matches(pendingId)) { "待审记忆 ID 格式无效（禁止无范围全量批准）" }
        return pendingId to null
    }

    private fun parsePendingMemoryFailures(arr: JSONArray?): List<PendingMemoryFailure> =
        arr.mapObjects { row ->
            PendingMemoryFailure(
                id = row.optStringTrim("id"),
                error = row.optStringTrim("error").ifBlank { "处理失败" },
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
                ?: throw uncertainMemoryReset()
        val ok = json.opt("ok") as? Boolean ?: throw uncertainMemoryReset()
        val deletedArray = json.opt("deleted") as? JSONArray ?: throw uncertainMemoryReset()
        val deletedFiles =
            buildList {
                for (index in 0 until deletedArray.length()) {
                    val entry = deletedArray.opt(index) as? String ?: throw uncertainMemoryReset()
                    val clean = entry.trim()
                    if (clean.isNotEmpty()) add(clean)
                }
            }
        return MemoryResetOutcome(ok = ok, deletedFiles = deletedFiles)
    }

    private fun uncertainMemoryReset(): ApiException = ApiException("未能确认重置结果，请刷新核对当前记忆。", 502, retryable = false, maybeAccepted = true)

    private fun uncertainPendingMemoryMutation(): ApiException =
        ApiException("未能确认待审记忆处理结果，请刷新队列与记忆正文后核对。", 502, retryable = false, maybeAccepted = true)

    private fun JSONObject.optStrictNonNegInt(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        val value = opt(key)
        val number =
            when (value) {
                is Int -> value.toLong()
                is Long -> value
                is Short -> value.toLong()
                is Byte -> value.toLong()
                else -> return null
            }
        return if (number in 0L..Int.MAX_VALUE.toLong()) number.toInt() else null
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
            json
                .optJSONArray("fields")
                .mapObjects { row ->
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
        val owner = identity() ?: throw ApiException(LOGIN_EXPIRED_MESSAGE, 401)
        val json = executeJson("GET", "/api/learning/graph", profile = profile) as? JSONObject ?: throw invalidCapabilityPayload()
        val graph = withContext(Dispatchers.Default) { parseStarMapGraph(json) }
        if (identity() != owner) throw ApiException("登录状态已更改", 401)
        return graph
    }

    suspend fun loadMemoryEntries(profile: String): Pair<List<MemoryChunkEntry>, List<MemoryChunkEntry>> {
        val owner = identity() ?: throw ApiException(LOGIN_EXPIRED_MESSAGE, 401)
        val graph = getLearningGraph(profile)
        val entries = withContext(Dispatchers.Default) { splitMemoryChunkEntries(graph) }
        if (identity() != owner) throw ApiException("登录状态已更改", 401)
        return entries
    }

    suspend fun getLearningNode(
        profile: String,
        nodeId: String,
        expectedKind: StarMapNodeKind? = null,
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
        if (json.has("ok") && json.opt("ok") !is Boolean) throw invalidCapabilityPayload()
        if (json.has("id") && json.opt("id") != cleanId) throw invalidCapabilityPayload()
        if (json.has("kind")) {
            val kind = (json.opt("kind") as? String)?.trim()?.lowercase(Locale.ROOT)
            if (StarMapNodeKind.entries.none { it.wireValue == kind }) throw invalidCapabilityPayload()
            if (expectedKind != null && expectedKind.wireValue != kind) throw invalidCapabilityPayload()
        } else if (expectedKind != null) {
            // Older servers can omit kind. Retain the selected graph node's type in that case only.
            json.put("kind", expectedKind.wireValue)
        }
        return StarMapNodeDetail(
            ok = json.opt("ok") as? Boolean ?: true,
            kind = StarMapNodeKind.fromWire(json.optNullableString("kind")),
            id = json.optStringTrim("id").ifBlank { cleanId },
            label = json.optStringTrim("label").ifBlank { cleanId },
            content = json.opt("content") as? String ?: throw invalidCapabilityPayload(),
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
        return json.learningMutationReceipt(cleanId)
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
        return json.learningMutationReceipt(cleanId)
    }

    private fun JSONObject.learningMutationReceipt(requested: String): StarMapNodeMutationResult {
        // Bodyless success is normalized by executeJson. An explicit but invalid receipt is not confirmation.
        val success = opt("ok") as? Boolean
        if (success == null || has("id") && opt("id") != requested) {
            throw ApiException("未能确认操作结果，请刷新后核对。", 502, retryable = false, maybeAccepted = true)
        }
        return StarMapNodeMutationResult(success, sanitizeFreeTextHostPaths(optStringTrim("message")))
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
        val nodeWrite = path == "/api/learning/node" && (method == "PUT" || method == "DELETE")
        val resetWrite = path == "/api/memory/reset" && method == "POST"
        val pendingWrite = path.startsWith("/api/memory/pending/") && method == "POST"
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
        return transport.newCall(request).awaitResponse(
            onFailure = {
                ApiException("网络或服务器暂不可用，请稍后重试", 503, retryable = true, maybeAccepted = isWrite)
            },
        ) { res ->
            try {
                val rawBytes = readBoundedResponseBytes(res, MAX_MEMORY_HTTP_BYTES)
                val rawText =
                    Charsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(rawBytes))
                        .toString()
                if (!res.isSuccessful) {
                    val detail = extractServerErrorDetail(rawText)
                    val baseError = capabilityManagementHttpError(res.code, detail)
                    val uncertainReset =
                        resetWrite && (res.code == 408 || (res.code in 500..599 && res.code != 501))
                    if (uncertainReset) {
                        throw ApiException(
                            message = baseError.message.orEmpty(),
                            httpCode = baseError.httpCode,
                            retryable = baseError.retryable,
                            maybeAccepted = true,
                        )
                    }
                    throw baseError
                }
                if (identity() != owner) throw ApiException("登录状态已更改", 401)
                if (nodeWrite && (res.code == 202 || res.code != 204 && rawText.isBlank())) {
                    throw ApiException("未能确认操作结果，请刷新后核对。", 502, retryable = false, maybeAccepted = true)
                }
                if (resetWrite && (res.code == 202 || rawText.isBlank())) {
                    throw uncertainMemoryReset()
                }
                if (pendingWrite && (res.code == 202 || res.code == 204 || rawText.isBlank())) {
                    throw uncertainPendingMemoryMutation()
                }
                val parsed =
                    if (rawText.isBlank()) {
                        JSONObject().put("ok", true)
                    } else {
                        StrictJsonReader(rawText).read()
                    }
                if (parsed is JSONObject &&
                    parsed.has("profile") &&
                    !parsed.isNull("profile") &&
                    parsed.opt("profile") != profile
                ) {
                    throw ApiException(
                        "返回的记忆数据与所选 Bot 不一致",
                        502,
                        retryable = !nodeWrite,
                        maybeAccepted = isWrite,
                    )
                }
                parsed
            } catch (error: Exception) {
                // A failed body read cannot turn a confirmed access denial into a transient error.
                if ((res.code == 401 || res.code == 403) &&
                    (error is IOException || error is ApiException && error.httpCode != res.code)
                ) {
                    throw capabilityManagementHttpError(res.code, null)
                }
                when (error) {
                    is ApiException -> throw error
                    is JSONException,
                    is IllegalArgumentException,
                    is CharacterCodingException,
                    ->
                        when {
                            resetWrite -> throw uncertainMemoryReset()
                            pendingWrite -> throw uncertainPendingMemoryMutation()
                            else -> throw invalidCapabilityPayload()
                        }
                    is IOException ->
                        throw ApiException("读取服务器响应失败，请稍后重试", 503, retryable = true, maybeAccepted = isWrite)
                    else -> throw error
                }
            }
        }
    }
}

internal fun validateMemoryProviderName(raw: String): String {
    val clean = raw.trim()
    require(memoryProviderNameRegex.matches(clean)) { "无效的外部记忆提供方名称：$clean" }
    return clean
}

internal fun splitMemoryChunkEntries(graph: StarMapGraph): Pair<List<MemoryChunkEntry>, List<MemoryChunkEntry>> {
    // Index once. Large graphs can carry thousands of memory cards in a different order.
    val byFingerprint = mutableMapOf<Pair<StarMapMemorySource, String>, ArrayDeque<String>>()
    val byTitle = mutableMapOf<Pair<StarMapMemorySource, String>, String?>()
    val byPosition = mutableMapOf<Int, StarMapNode>()
    val conflicts = mutableSetOf<Int>()
    for (node in graph.nodes) {
        if (node.kind != StarMapNodeKind.MEMORY) continue
        val source = node.memorySource
        if (node.id.startsWith("memory:")) {
            val parts = node.id.split(':')
            val position = parts.getOrNull(2)?.toIntOrNull() ?: continue
            if (position < 0) continue
            if (parts.size !in 3..4 || parts[1] != source.wireValue) {
                conflicts.add(position)
                continue
            }
            if (byPosition.put(position, node) != null) conflicts.add(position)
            if (parts.size == 4) {
                byFingerprint.getOrPut(source to parts[3]) { ArrayDeque() }.addLast(node.id)
            }
        }
        val key = source to node.label
        byTitle[key] = if (key in byTitle) null else node.id
    }
    val usedNodeIds = HashSet<String>()
    val memoryList = mutableListOf<MemoryChunkEntry>()
    val userList = mutableListOf<MemoryChunkEntry>()

    graph.memory.forEachIndexed { idx, card ->
        val fp = card.fingerprint.trim()
        val baseId = "memory:${card.source.wireValue}:$idx"
        // Hermes resolves fingerprints against full text. A label or position cannot override one.
        val matchingNodeId =
            if (fp.isNotEmpty()) {
                val ids = byFingerprint[card.source to fp]
                while (ids != null && ids.isNotEmpty() && ids.first() in usedNodeIds) ids.removeFirst()
                ids?.removeFirstOrNull() ?: "$baseId:$fp"
            } else {
                val named = card.title.takeIf { it.isNotBlank() }?.let { byTitle[card.source to it] }
                // Legacy IDs resolve by global position. Never strip a contradictory fingerprint
                // or silently redirect a card to another position based solely on a title.
                val indexed = byPosition[idx]
                val candidate =
                    when {
                        idx in conflicts -> null
                        indexed != null && indexed.memorySource != card.source -> null
                        indexed != null && card.title.isNotBlank() && indexed.label != indexed.id && indexed.label != card.title -> null
                        indexed != null -> indexed.id
                        named != null && named.startsWith("memory:") -> null
                        else -> named ?: baseId
                    }
                candidate?.takeUnless { it in usedNodeIds }
            }
        if (matchingNodeId != null) usedNodeIds.add(matchingNodeId)
        val entry =
            MemoryChunkEntry(
                nodeId = matchingNodeId.orEmpty(),
                source = card.source,
                index = idx,
                fingerprint = fp,
                title =
                    card.title.ifBlank {
                        card.body
                            .lineSequence()
                            .firstOrNull()
                            .orEmpty()
                            .take(80)
                    },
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

private fun JSONObject.optRawNullableString(key: String): String? = if (!has(key) || isNull(key)) null else opt(key) as? String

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
