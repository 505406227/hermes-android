package app.hermes.android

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
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit

private const val MAX_CAPABILITY_BYTES = 1024L * 1024L

internal data class ProfileCapabilitySnapshot(
    val runtimeSummary: RuntimeSummary? = null,
    val runtimeLoading: Boolean = false,
    val runtimeError: String? = null,
    val skills: List<SkillCapabilityItem>? = null,
    val skillsLoading: Boolean = false,
    val skillsError: String? = null,
    val mcpServers: List<McpServerCapabilityItem>? = null,
    val mcpLoading: Boolean = false,
    val mcpError: String? = null,
    val memorySummary: MemoryCapabilitySummary? = null,
    val memoryLoading: Boolean = false,
    val memoryError: String? = null,
    val runtimeIssue: ControlIssue? = null,
)

internal class MobileCapabilitiesClient(
    private val base: HttpUrl,
    client: OkHttpClient,
    private val identity: () -> NativeAccountIdentity?,
) {
    private val authenticatedClient: OkHttpClient = client

    // Only getJson uses this transport. A pooled connection can close while the app is in the background.
    private val readHttp =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()

    internal fun management(rpcCaller: CapabilityRpcCaller? = null): CapabilityManagementClient =
        CapabilityManagementClient(
            origin = base,
            client = authenticatedClient,
            identity = identity,
            rpcCaller = rpcCaller,
        )

    internal fun memoryEditor(): MemoryEditorClient =
        MemoryEditorClient(
            origin = base,
            client = authenticatedClient,
            identity = identity,
        )

    suspend fun accountInfo(): AuthAccountInfo? {
        val owner = identity() ?: throw ApiException("请重新登录", 401)
        if (base == phoneOrigin && owner.provider == "device") {
            return AuthAccountInfo(true, "本机", null, owner.userId, "本机")
        }
        return try {
            getJson("/api/auth/me") { value ->
                val json = value as? JSONObject ?: throw invalidCapabilityData()
                if (!json.matchesNativeAccount(owner.userId, owner.provider)) {
                    throw ApiException("服务器返回的账号与当前登录不一致", 401)
                }
                accountInfoForUser(json, base.host, owner.userId)
            }
        } catch (error: ApiException) {
            if (error.httpCode == 404 || error.httpCode == 405) null else throw error
        }
    }

    suspend fun skills(profile: String): List<SkillCapabilityItem> = getJson("/api/skills", profile, decode = ::parseSkillsResponse)

    suspend fun memorySummary(profile: String): MemoryCapabilitySummary =
        getJson("/api/memory", profile) { parseMemoryResponse(it as? JSONObject ?: throw invalidCapabilityData()) }

    /**
     * Read-only `GET /api/model/options?include_unconfigured=false`:
     * projects ONLY `{slug, name, models, is_current, authenticated}` and drops all endpoint/credential fields.
     */
    suspend fun modelOptions(profile: String): ModelCatalogSnapshot =
        getJson("/api/model/options", profile, mapOf("include_unconfigured" to "false")) { value ->
            projectDesensitizedModelCatalog(value as? JSONObject ?: throw invalidCapabilityData(), expectedProfile = profile)
        }

    private suspend fun <T> getJson(
        path: String,
        profile: String? = null,
        extraQuery: Map<String, String> = emptyMap(),
        decode: (Any) -> T,
    ): T {
        val owner = identity() ?: throw ApiException("请重新登录", 401)
        val url = requireNotNull(base.resolve(path)).newBuilder()
        if (profile != null) {
            require(nativeProfileName.matches(profile)) { "Bot 名称格式无效" }
            if (profile == "current") throw ApiException("服务器将 current 作为当前 Bot 的别名，无法确认此能力属于所选 Bot")
            url.addQueryParameter("profile", profile)
        }
        extraQuery.forEach { (k, v) -> url.addQueryParameter(k, v) }
        val request =
            Request
                .Builder()
                .url(url.build())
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
                    ) = continuation.resumeWith(Result.failure(capabilityUnavailable()))

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use {
                                    if (it.code != 200) throw capabilityHttpError(it.code)
                                    val json = it.readCapabilityJson()
                                    if (identity() != owner) throw ApiException("登录状态已更改")
                                    if (profile != null && json is JSONObject && json.has("profile") && json.opt("profile") != profile) {
                                        throw ApiException("返回的能力与所选 Bot 不一致", 502)
                                    }
                                    decode(json)
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> throw error
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw invalidCapabilityData()
                                    is IOException -> throw capabilityUnavailable()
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

internal fun Response.readCapabilityJson(): Any {
    val media = body.contentType()
    if (media?.type != "application" || (media.subtype != "json" && !media.subtype.endsWith("+json"))) throw invalidCapabilityData()
    val source = body.source()
    if (body.contentLength() > MAX_CAPABILITY_BYTES || source.request(MAX_CAPABILITY_BYTES + 1)) {
        throw capabilityTooLarge()
    }
    val text =
        Charsets.UTF_8
            .newDecoder()
            .decode(ByteBuffer.wrap(source.readByteArray()))
            .toString()
    return StrictJsonReader(text).read()
}

// The gateway routes replies by id. Validate the original describe frame before exposing any result fields.
internal fun readCapabilityRpcFrame(text: String): JSONObject {
    if (text.length > MAX_CAPABILITY_BYTES || text.toByteArray(Charsets.UTF_8).size > MAX_CAPABILITY_BYTES) throw capabilityTooLarge()
    return try {
        StrictJsonReader(text).read() as? JSONObject ?: throw invalidCapabilityData()
    } catch (_: IllegalArgumentException) {
        throw invalidCapabilityData()
    } catch (_: JSONException) {
        throw invalidCapabilityData()
    }
}

private fun capabilityTooLarge() = ApiException("服务器返回的能力数据超过 1 MiB，暂时无法读取", 503, retryable = true)

private fun capabilityHttpError(code: Int): ApiException =
    when (code) {
        401 -> ApiException("登录已过期，请重新登录", 401)
        403 -> ApiException("当前账号无权查看此能力", 403)
        404, 405 -> ApiException("服务器暂不支持此项", code)
        else -> capabilityUnavailable()
    }

private fun invalidCapabilityData() = ApiException("服务器返回的能力数据格式无效，暂时无法读取", 502, retryable = true)

private fun capabilityUnavailable() = ApiException("网络或服务器暂不可用，请稍后重试", 503, retryable = true)

private fun accountInfoForUser(
    json: JSONObject,
    serverHost: String,
    userId: String,
): AuthAccountInfo {
    val user = json.optJSONObject("user")

    fun find(vararg keys: String): String? {
        for (key in keys) {
            val nested = (user?.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
            if (nested != null) return nested
            val top = (json.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
            if (top != null) return top
        }
        return null
    }

    return AuthAccountInfo(
        authenticated = true,
        displayName = find("display_name", "name", "username", "login"),
        email = find("email"),
        subject = userId,
        serverHost = serverHost,
    )
}

private fun JSONObject.name(key: String = "name"): String =
    (opt(key) as? String)?.trim()?.takeIf(String::isNotEmpty) ?: throw invalidCapabilityData()

private fun JSONObject.flag(key: String): Boolean = opt(key) as? Boolean ?: throw invalidCapabilityData()

private fun JSONObject.projectedText(key: String): String =
    if (isNull(key)) {
        ""
    } else {
        (opt(key) as? String)?.trim()
            ?: throw invalidCapabilityData()
    }

private fun parseSkillsResponse(value: Any): List<SkillCapabilityItem> {
    val rows = value as? JSONArray ?: (value as? JSONObject)?.optJSONArray("skills") ?: throw invalidCapabilityData()
    return List(rows.length()) { index ->
        val row = rows.optJSONObject(index) ?: throw invalidCapabilityData()
        SkillCapabilityItem(row.name(), row.projectedText("category"), row.projectedText("description"), row.flag("enabled"))
    }
}

/** profiles.describe(name) has already checked the returned name. Only its configuration summary is projected. */
internal fun JSONObject.profileMcpServers(): List<McpServerCapabilityItem>? {
    val rows = optJSONArray("mcp_servers") ?: return null
    return List(rows.length()) { index ->
        val row = rows.optJSONObject(index) ?: return null
        val name = (row.opt("name") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val enabled = row.opt("enabled") as? Boolean ?: return null
        McpServerCapabilityItem(name, enabled)
    }
}

private fun parseMemoryResponse(json: JSONObject): MemoryCapabilitySummary {
    val native = json.has("active")
    val providerKey = if (native) "active" else "provider"
    if (!json.has(providerKey)) throw invalidCapabilityData()
    val rows = json.optJSONArray(if (native) "providers" else "available_providers") ?: throw invalidCapabilityData()
    val providers =
        if (native) {
            buildList {
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: throw invalidCapabilityData()
                    val name = row.name()
                    if (row.flag("available")) add(name)
                }
            }
        } else {
            val objects = rows.opt(0) is JSONObject
            List(rows.length()) { i ->
                if (objects) {
                    val row = rows.optJSONObject(i) ?: throw invalidCapabilityData()
                    row.name(if (row.has("name")) "name" else "id")
                } else {
                    (rows.opt(i) as? String)?.trim() ?: throw invalidCapabilityData()
                }
            }
        }
    val sizes = json.optJSONObject(if (native) "builtin_files" else "builtin_sizes") ?: throw invalidCapabilityData()
    val allowed =
        if (native) {
            mapOf("memory" to "MEMORY.md", "user" to "USER.md")
        } else {
            mapOf(
                "MEMORY.md" to "MEMORY.md",
                "USER.md" to "USER.md",
            )
        }
    val projected =
        buildMap {
            for (key in sizes.keys()) {
                val bytes =
                    when (val value = sizes.get(key)) {
                        is Long -> value
                        is Int -> value.toLong()
                        else -> throw invalidCapabilityData()
                    }
                if (bytes < 0L) throw invalidCapabilityData()
                allowed[key]?.let { put(it, bytes) }
            }
        }
    if (native && projected.size != allowed.size) throw invalidCapabilityData()
    return MemoryCapabilitySummary(json.projectedText(providerKey), providers.filter(String::isNotEmpty).distinct(), projected)
}
