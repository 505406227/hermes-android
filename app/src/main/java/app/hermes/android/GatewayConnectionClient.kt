package app.hermes.android

import androidx.compose.runtime.Immutable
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

internal enum class GatewayConnectionKind(
    val wireValue: String,
    val label: String,
) {
    LOCAL("local", "本机运行时"),
    URL("url", "远端 Gateway"),
    SSH("ssh", "SSH 隧道"),
    CLOUD("cloud", "Hermes Cloud"),
    ;

    companion object {
        fun fromWire(value: String?): GatewayConnectionKind =
            when (value?.trim()?.lowercase()) {
                "local", "embedded" -> LOCAL
                "ssh" -> SSH
                "cloud", "hosted" -> CLOUD
                else -> URL
            }
    }
}

internal enum class GatewayLaunchMode(
    val wireValue: String,
    val label: String,
    val description: String,
) {
    LAST_USED("last_used", "上次使用的服务器", "启动时自动恢复最近连接过的服务器"),
    PRIMARY("primary", "默认主服务器", "启动时优先连接设为主服务器的实例"),
    ASK("ask", "每次启动询问", "打开应用时先选择本次要连接的服务器"),
    ;

    companion object {
        fun fromWire(value: String?): GatewayLaunchMode =
            when (value?.trim()?.lowercase()) {
                "primary", "default" -> PRIMARY
                "ask", "prompt", "picker" -> ASK
                else -> LAST_USED
            }
    }
}

@Immutable
internal data class GatewaySshConfig(
    val host: String,
    val port: Int = 22,
    val username: String? = null,
    val remotePort: Int? = null,
    val identityFile: String? = null,
    val proxyJump: String? = null,
    val extraArgs: List<String> = emptyList(),
    val configured: Boolean = true,
) {
    val displayTarget: String
        get() =
            buildString {
                if (!username.isNullOrBlank()) {
                    append(username)
                    append('@')
                }
                append(host)
                if (port != 22) {
                    append(':')
                    append(port)
                }
            }

    fun toRequestJson(): JSONObject =
        JSONObject().apply {
            put("host", host.trim())
            put("port", port)
            username?.trim()?.takeIf { it.isNotEmpty() }?.let { put("user", it) }
            remotePort?.let { put("remote_port", it) }
            identityFile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("identity_file", it) }
            proxyJump?.trim()?.takeIf { it.isNotEmpty() }?.let { put("proxy_jump", it) }
            if (extraArgs.isNotEmpty()) {
                put("extra_args", JSONArray(extraArgs.map(String::trim).filter(String::isNotEmpty)))
            }
        }
}

@Immutable
internal data class GatewayOAuthState(
    val connected: Boolean,
    val provider: String? = null,
    val accountLabel: String? = null,
    val expiresAt: String? = null,
    val canRefresh: Boolean = false,
)

@Immutable
internal data class SavedGatewayConnection(
    val id: String,
    val label: String,
    val kind: GatewayConnectionKind,
    val url: String? = null,
    val isPrimary: Boolean = false,
    val isCloudManaged: Boolean = false,
    val hasToken: Boolean = false,
    val tokenPreview: String? = null,
    val ssh: GatewaySshConfig? = null,
    val oauth: GatewayOAuthState? = null,
    val lastUsedAt: String? = null,
    val source: String? = null,
    val machineId: String? = null,
    val accountId: String? = null,
) {
    override fun toString(): String =
        "SavedGatewayConnection(id=$id, kind=${kind.wireValue}, primary=$isPrimary, hasToken=$hasToken)"
}

@Immutable
internal data class GatewayConnectionsRegistry(
    val connections: List<SavedGatewayConnection> = emptyList(),
    val primaryId: String? = null,
    val lastUsedId: String? = null,
    val launchMode: GatewayLaunchMode = GatewayLaunchMode.LAST_USED,
    val revision: Long? = null,
)

internal data class GatewayConnectionDraft(
    val id: String? = null,
    val label: String,
    val kind: GatewayConnectionKind,
    val url: String? = null,
    val token: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val ssh: GatewaySshConfig? = null,
    val keepExistingToken: Boolean = true,
) {
    override fun toString(): String =
        "GatewayConnectionDraft(id=$id, kind=${kind.wireValue}, hasToken=${!token.isNullOrBlank()})"
}

@Immutable
internal data class GatewaySaveResult(
    val connection: SavedGatewayConnection?,
    val registry: GatewayConnectionsRegistry,
)

@Immutable
internal data class GatewayProbeResult(
    val connectionId: String,
    val ok: Boolean,
    val reachable: Boolean,
    val latencyMs: Long,
    val version: String? = null,
    val gatewayRunning: Boolean? = null,
    val gatewayState: String? = null,
    val capabilities: Set<String> = emptySet(),
    val error: String? = null,
)

@Immutable
internal data class GatewayOAuthStartResult(
    val connectionId: String,
    val authorizeUrl: HttpUrl,
    val state: String? = null,
    val provider: String? = null,
) {
    override fun toString(): String =
        "GatewayOAuthStartResult(connectionId=$connectionId, host=${authorizeUrl.host}, provider=$provider)"
}

@Immutable
internal data class CloudAgentItem(
    val id: String,
    val name: String,
    val status: String,
    val dashboardUrl: String?,
    val org: String? = null,
    val accountId: String? = null,
    val asleep: Boolean = false,
    val isSelf: Boolean = false,
    val isCloudManaged: Boolean = true,
)

@Immutable
internal data class CloudAgentsSnapshot(
    val supported: Boolean = false,
    val agents: List<CloudAgentItem> = emptyList(),
    val error: String? = null,
)

@Immutable
internal data class CloudAgentActionResult(
    val agentId: String,
    val ok: Boolean,
    val status: String,
    val dashboardUrl: String? = null,
    val message: String? = null,
)

@Immutable
internal data class CloudAgentConnectResult(
    val agentId: String,
    val ok: Boolean,
    val dashboardUrl: String?,
    val connectionId: String? = null,
    val status: String = "ready",
)

/**
 * Holds a short-lived minted cloud-agent access pass. Never prints token material in [toString].
 */
internal class CloudAgentTokenResult(
    val agentId: String,
    val token: String,
    val dashboardUrl: String?,
    val expiresAt: String? = null,
) {
    override fun toString(): String =
        "CloudAgentTokenResult(agentId=$agentId, hasToken=${token.isNotEmpty()}, expiresAt=$expiresAt)"
}

/**
 * Pure launch target resolver honoring user's [GatewayLaunchMode] without crossing server scopes.
 */
internal object GatewayLaunchResolver {
    fun resolveStartupTarget(
        registry: GatewayConnectionsRegistry,
        localFallbackId: String? = null,
    ): SavedGatewayConnection? {
        if (registry.launchMode == GatewayLaunchMode.ASK) return null
        val byId = registry.connections.associateBy { it.id }
        return when (registry.launchMode) {
            GatewayLaunchMode.PRIMARY ->
                registry.primaryId?.let(byId::get)
                    ?: registry.connections.firstOrNull { it.isPrimary }
                    ?: registry.lastUsedId?.let(byId::get)
                    ?: localFallbackId?.let(byId::get)
                    ?: registry.connections.firstOrNull()
            GatewayLaunchMode.LAST_USED ->
                registry.lastUsedId?.let(byId::get)
                    ?: registry.primaryId?.let(byId::get)
                    ?: registry.connections.firstOrNull { it.isPrimary }
                    ?: localFallbackId?.let(byId::get)
                    ?: registry.connections.firstOrNull()
            GatewayLaunchMode.ASK -> null
        }
    }
}

private const val MAX_GATEWAY_HTTP_BYTES: Long = 1024L * 1024L
private val gatewayConnectionIdPattern = Regex("^[A-Za-z0-9._-]{1,128}$")
private val sshHostPattern = Regex("^[A-Za-z0-9._:\\[\\]-]{1,253}$")

private val gatewaySkippedResponseKeys: Set<String> =
    setOf(
        "token",
        "access_token",
        "refresh_token",
        "api_key",
        "ssh_key",
        "private_key",
        "passphrase",
        "secret",
        "password",
        "credentials",
        "authorization",
    )

internal fun validateGatewayConnectionId(connectionId: String): String {
    val trimmed = connectionId.trim()
    require(gatewayConnectionIdPattern.matches(trimmed) && trimmed != "." && trimmed != "..") {
        "连接标识格式无效"
    }
    return trimmed
}

internal fun validateGatewaySshConfig(config: GatewaySshConfig): GatewaySshConfig {
    val host = config.host.trim()
    require(host.isNotEmpty() && sshHostPattern.matches(host)) { "SSH 主机地址格式无效" }
    require(config.port in 1..65535) { "SSH 端口必须在 1 到 65535 之间" }
    config.remotePort?.let { require(it in 1..65535) { "远端 Gateway 端口必须在 1 到 65535 之间" } }
    config.username?.let { user ->
        require(user.none { it.isISOControl() || it.isWhitespace() } && user.length <= 128) {
            "SSH 用户名格式无效"
        }
    }
    config.identityFile?.let { path ->
        require(path.none(Char::isISOControl) && path.length <= 512) { "密钥路径格式无效" }
    }
    config.proxyJump?.let { jump ->
        require(jump.none(Char::isISOControl) && jump.length <= 256) { "跳板机配置格式无效" }
    }
    return config.copy(
        host = host,
        username = config.username?.trim()?.ifEmpty { null },
        identityFile = config.identityFile?.trim()?.ifEmpty { null },
        proxyJump = config.proxyJump?.trim()?.ifEmpty { null },
        extraArgs = config.extraArgs.map(String::trim).filter(String::isNotEmpty),
    )
}

/**
 * Full multi-gateway management client for upstream `v1.0.8`
 * (`hermes_cli/web_routers/gateway_connections.py` & `gateway_connections_reach.py`):
 * - `GET/POST /api/gateway-connections`
 * - `DELETE /api/gateway-connections/{connection_id}`
 * - `POST /api/gateway-connections/launch-mode`
 * - `POST /api/gateway-connections/last-used`
 * - `POST /api/gateway-connections/{connection_id}/primary`
 * - `POST /api/gateway-connections/{connection_id}/test`
 * - `GET/POST/DELETE /api/gateway-connections/{connection_id}/oauth` (`+/oauth/start`, `+/oauth/complete`)
 * - `GET/POST/DELETE /api/gateway-connections/{connection_id}/ssh`
 */
internal class GatewayConnectionClient(
    private val origin: HttpUrl,
    authenticatedClient: OkHttpClient,
    private val probeTransport: OkHttpClient = authenticatedClient,
) {
    init {
        require(origin.isHttps && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val baseEndpoint = requireNotNull(origin.resolve("/api/gateway-connections"))
    private val http =
        authenticatedClient
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()

    suspend fun listConnections(beforeSend: () -> Unit = {}): GatewayConnectionsRegistry {
        val parsed = executeStrictJson(baseEndpoint, "GET", null, beforeSend)
        return parseGatewayRegistryEnvelope(parsed)
    }

    suspend fun saveConnection(
        draft: GatewayConnectionDraft,
        beforeSend: () -> Unit = {},
    ): GatewaySaveResult {
        val payload = buildSavePayload(draft)
        val parsed = executeStrictJson(baseEndpoint, "POST", payload.toString(), beforeSend)
        val obj = parsed as? JSONObject ?: invalidGatewayData()
        ensureEnvelopeOk(obj)
        val registry = parseGatewayRegistry(obj.optJSONObject("registry") ?: obj)
        val connection = obj.optJSONObject("connection")?.let(::parseSavedGatewayConnection)
        return GatewaySaveResult(connection = connection, registry = registry)
    }

    suspend fun deleteConnection(
        connectionId: String,
        beforeSend: () -> Unit = {},
    ): GatewayConnectionsRegistry {
        val safeId = validateGatewayConnectionId(connectionId)
        val url = connectionPath(safeId)
        return parseGatewayRegistryEnvelope(executeStrictJson(url, "DELETE", null, beforeSend))
    }

    suspend fun setLaunchMode(
        mode: GatewayLaunchMode,
        beforeSend: () -> Unit = {},
    ): GatewayConnectionsRegistry {
        val url = requireNotNull(origin.resolve("/api/gateway-connections/launch-mode"))
        val body = JSONObject().put("mode", mode.wireValue).toString()
        return parseGatewayRegistryEnvelope(executeStrictJson(url, "POST", body, beforeSend))
    }

    suspend fun recordLastUsed(
        connectionId: String,
        beforeSend: () -> Unit = {},
    ): GatewayConnectionsRegistry {
        val safeId = validateGatewayConnectionId(connectionId)
        val url = requireNotNull(origin.resolve("/api/gateway-connections/last-used"))
        val body = JSONObject().put("connectionId", safeId).put("id", safeId).toString()
        return parseGatewayRegistryEnvelope(executeStrictJson(url, "POST", body, beforeSend))
    }

    suspend fun setPrimary(
        connectionId: String,
        beforeSend: () -> Unit = {},
    ): GatewayConnectionsRegistry {
        val safeId = validateGatewayConnectionId(connectionId)
        val url = connectionPath(safeId, "primary")
        return parseGatewayRegistryEnvelope(executeStrictJson(url, "POST", "{}", beforeSend))
    }

    suspend fun testConnection(
        connectionId: String,
        beforeSend: () -> Unit = {},
    ): GatewayProbeResult {
        val safeId = validateGatewayConnectionId(connectionId)
        val url = connectionPath(safeId, "test")
        val startedNs = System.nanoTime()
        val parsed = executeStrictJson(url, "POST", "{}", beforeSend)
        val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
        return parseGatewayProbeResult(safeId, parsed, elapsedMs)
    }

    suspend fun probeDirectOrigin(server: DashboardServer): ServerHealthSnapshot =
        probeServerHealth(server, probeTransport)

    suspend fun getOAuthStatus(
        connectionId: String,
        beforeSend: () -> Unit = {},
    ): GatewayOAuthState {
        val safeId = validateGatewayConnectionId(connectionId)
        val url = connectionPath(safeId, "oauth")
        val parsed = executeStrictJson(url, "GET", null, beforeSend)
        val obj = parsed as? JSONObject ?: invalidGatewayData()
        return parseOAuthState(obj.optJSONObject("oauth") ?: obj)
    }

    suspend fun startOAuth(
        connectionId: String,
        redirectUri: String? = null,
        beforeSend: () -> Unit = {},
    ): GatewayOAuthStartResult {
        val safeId = validateGatewayConnectionId(connectionId)
        val url = connectionPath(safeId, "oauth", "start")
        val body =
            JSONObject()
                .apply {
                    redirectUri?.trim()?.takeIf { it.isNotEmpty() }?.let { put("redirect_uri", it) }
                }.toString()
        val parsed = executeStrictJson(url, "POST", body, beforeSend)
        val obj = parsed as? JSONObject ?: invalidGatewayData()
        val rawAuthUrl =
            obj.firstNonBlank("authorize_url", "authorizeUrl", "url")
                ?: throw ApiException("服务器未返回有效的 OAuth 授权地址", 502)
        val parsedUrl =
            rawAuthUrl.toHttpUrlOrNull()?.takeIf {
                it.isHttps && it.username.isEmpty() && it.password.isEmpty()
            } ?: throw ApiException("OAuth 授权地址必须使用安全 HTTPS 协议", 502)
        return GatewayOAuthStartResult(
            connectionId = safeId,
            authorizeUrl = parsedUrl,
            state = obj.firstNonBlank("state"),
            provider = obj.firstNonBlank("provider"),
        )
    }

    suspend fun completeOAuth(
        connectionId: String,
        code: String,
        state: String?,
        beforeSend: () -> Unit = {},
    ): GatewayOAuthState {
        val safeId = validateGatewayConnectionId(connectionId)
        val trimmedCode = code.trim()
        require(trimmedCode.isNotEmpty() && trimmedCode.none(Char::isISOControl)) { "授权码无效" }
        val url = connectionPath(safeId, "oauth", "complete")
        val body =
            JSONObject()
                .apply {
                    put("code", trimmedCode)
                    state?.trim()?.takeIf { it.isNotEmpty() }?.let { put("state", it) }
                }.toString()
        val parsed = executeStrictJson(url, "POST", body, beforeSend)
        val obj = parsed as? JSONObject ?: invalidGatewayData()
        ensureEnvelopeOk(obj)
        return parseOAuthState(obj.optJSONObject("oauth") ?: obj)
    }

    suspend fun revokeOAuth(
        connectionId: String,
        beforeSend: () -> Unit = {},
    ): GatewayOAuthState {
        val safeId = validateGatewayConnectionId(connectionId)
        val url = connectionPath(safeId, "oauth")
        val parsed = executeStrictJson(url, "DELETE", null, beforeSend)
        val obj = parsed as? JSONObject ?: invalidGatewayData()
        ensureEnvelopeOk(obj)
        return parseOAuthState(obj.optJSONObject("oauth") ?: JSONObject().put("connected", false))
    }

    suspend fun getSshConfig(
        connectionId: String,
        beforeSend: () -> Unit = {},
    ): GatewaySshConfig? {
        val safeId = validateGatewayConnectionId(connectionId)
        val url = connectionPath(safeId, "ssh")
        val parsed = executeStrictJson(url, "GET", null, beforeSend)
        val obj = parsed as? JSONObject ?: invalidGatewayData()
        val sshObj = obj.optJSONObject("ssh") ?: obj
        return parseSshConfig(sshObj)
    }

    suspend fun saveSshConfig(
        connectionId: String,
        config: GatewaySshConfig,
        beforeSend: () -> Unit = {},
    ): GatewaySshConfig {
        val safeId = validateGatewayConnectionId(connectionId)
        val valid = validateGatewaySshConfig(config)
        val url = connectionPath(safeId, "ssh")
        val parsed = executeStrictJson(url, "POST", valid.toRequestJson().toString(), beforeSend)
        val obj = parsed as? JSONObject ?: invalidGatewayData()
        ensureEnvelopeOk(obj)
        return parseSshConfig(obj.optJSONObject("ssh") ?: obj) ?: valid
    }

    suspend fun deleteSshConfig(
        connectionId: String,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val safeId = validateGatewayConnectionId(connectionId)
        val url = connectionPath(safeId, "ssh")
        val parsed = executeStrictJson(url, "DELETE", null, beforeSend)
        val obj = parsed as? JSONObject ?: invalidGatewayData()
        ensureEnvelopeOk(obj)
        return true
    }

    private fun connectionPath(
        safeId: String,
        vararg segments: String,
    ): HttpUrl =
        origin
            .newBuilder()
            .addPathSegments("api/gateway-connections")
            .addPathSegment(safeId)
            .apply { segments.forEach { addPathSegment(it) } }
            .build()

    private fun buildSavePayload(draft: GatewayConnectionDraft): JSONObject {
        val label = draft.label.trim()
        require(label.isNotEmpty() && label.length <= 80 && label.none(Char::isISOControl)) {
            "连接名称不能为空且不能超过 80 个字符"
        }
        return JSONObject().apply {
            draft.id?.trim()?.takeIf { it.isNotEmpty() }?.let { put("id", validateGatewayConnectionId(it)) }
            put("label", label)
            put("kind", draft.kind.wireValue)
            when (draft.kind) {
                GatewayConnectionKind.URL, GatewayConnectionKind.CLOUD -> {
                    val rawUrl = draft.url?.trim().orEmpty()
                    val validServer =
                        (enteredDashboardAddress(rawUrl) as? DashboardServerInput.Valid)?.server
                            ?: throw IllegalArgumentException("请输入有效的 HTTPS Gateway 地址")
                    put("url", validServer.display)
                }
                GatewayConnectionKind.SSH -> {
                    val ssh = validateGatewaySshConfig(requireNotNull(draft.ssh) { "SSH 连接必须填写主机配置" })
                    put("ssh", ssh.toRequestJson())
                    draft.url?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                        val validServer =
                            (enteredDashboardAddress(raw) as? DashboardServerInput.Valid)?.server
                                ?: throw IllegalArgumentException("自定义地址必须使用有效 HTTPS 根地址")
                        put("url", validServer.display)
                    }
                }
                GatewayConnectionKind.LOCAL -> Unit
            }
            val token = draft.token?.trim()
            if (!token.isNullOrEmpty()) {
                put("token", token)
            } else if (!draft.keepExistingToken) {
                put("clearToken", true)
            }
            if (draft.headers.isNotEmpty()) {
                val headersJson = JSONObject()
                for ((k, v) in draft.headers) {
                    val hk = k.trim()
                    if (hk.isNotEmpty() && hk.none(Char::isISOControl) && v.none(Char::isISOControl)) {
                        headersJson.put(hk, v.trim())
                    }
                }
                if (headersJson.length() > 0) put("headers", headersJson)
            }
        }
    }

    private suspend fun executeStrictJson(
        url: HttpUrl,
        method: String,
        jsonBody: String?,
        beforeSend: () -> Unit,
    ): Any {
        val hasBody = method == "POST" || method == "PUT" || method == "PATCH"
        val body =
            if (hasBody) {
                OneShotRequestBody((jsonBody ?: "{}").encodeToByteArray(), "application/json".toMediaType())
            } else {
                null
            }
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .method(method, body)
                .tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeSend))
                .build()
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
                        continuation.resumeWith(Result.failure(ApiException("无法连接 Gateway 管理服务", retryable = true)))
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use {
                                    if (!it.isSuccessful) {
                                        throw ApiException(
                                            httpMessage(it.code),
                                            httpCode = it.code,
                                            retryable = it.code == 429 || (it.code in 500..599 && it.code != 501),
                                        )
                                    }
                                    if (method == "DELETE" && it.code == 204) {
                                        return@use JSONObject().put("ok", true)
                                    }
                                    val source = it.body.source()
                                    if (it.body.contentLength() > MAX_GATEWAY_HTTP_BYTES ||
                                        source.request(MAX_GATEWAY_HTTP_BYTES + 1)
                                    ) {
                                        throw ApiException("Gateway 响应超过 1 MiB 上限", 503, retryable = true)
                                    }
                                    val raw =
                                        Charsets.UTF_8
                                            .newDecoder()
                                            .decode(ByteBuffer.wrap(source.readByteArray()))
                                            .toString()
                                    if (method == "DELETE" && raw.isBlank()) {
                                        return@use JSONObject().put("ok", true)
                                    }
                                    StrictJsonReader(raw, skipKeys = gatewaySkippedResponseKeys).read()
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> throw error
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw ApiException("Gateway 响应格式无效", 502)
                                    is IOException -> throw ApiException("读取 Gateway 响应失败", 503, retryable = true)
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

private fun invalidGatewayData(): Nothing = throw ApiException("无法识别 Gateway 配置数据", 502)

private fun ensureEnvelopeOk(obj: JSONObject) {
    if ((obj.has("ok") && obj.opt("ok") != true) || !obj.isNull("error")) {
        throw ApiException("Gateway 操作未完成", 502)
    }
}

internal fun parseGatewayRegistryEnvelope(parsed: Any): GatewayConnectionsRegistry {
    val obj = parsed as? JSONObject ?: invalidGatewayData()
    ensureEnvelopeOk(obj)
    return parseGatewayRegistry(obj.optJSONObject("registry") ?: obj)
}

internal fun parseGatewayRegistry(obj: JSONObject): GatewayConnectionsRegistry {
    val rows = obj.optJSONArray("connections") ?: JSONArray()
    val primaryId = obj.firstNonBlank("primaryId", "primary_id", "primary")
    val lastUsedId = obj.firstNonBlank("lastUsedId", "last_used_id", "lastUsed")
    val launchMode = GatewayLaunchMode.fromWire(obj.firstNonBlank("launchMode", "launch_mode"))
    val revision = (obj.opt("revision") as? Number)?.toLong()
    val seen = mutableSetOf<String>()
    val list =
        buildList {
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: invalidGatewayData()
                val item = parseSavedGatewayConnection(row, primaryId)
                if (!seen.add(item.id)) invalidGatewayData()
                add(item)
            }
        }
    return GatewayConnectionsRegistry(
        connections = list,
        primaryId = primaryId ?: list.firstOrNull { it.isPrimary }?.id,
        lastUsedId = lastUsedId,
        launchMode = launchMode,
        revision = revision,
    )
}

internal fun parseSavedGatewayConnection(
    row: JSONObject,
    registryPrimaryId: String? = null,
): SavedGatewayConnection {
    val id = row.firstNonBlank("id") ?: invalidGatewayData()
    if (!gatewayConnectionIdPattern.matches(id)) invalidGatewayData()
    val rawUrl = row.firstNonBlank("url", "dashboardUrl", "dashboard_url", "origin")
    val validatedUrl = rawUrl?.let { (parseDashboardServer(it) as? DashboardServerInput.Valid)?.server?.display }
    val label =
        sanitizeFreeTextHostPaths(row.firstNonBlank("label", "name").orEmpty())
            .take(80)
            .ifBlank { validatedUrl ?: id }
    val isCloud = row.opt("cloud") == true || isHermesCloudUrl(validatedUrl)
    val kind =
        if (isCloud && row.firstNonBlank("kind") == null) {
            GatewayConnectionKind.CLOUD
        } else {
            GatewayConnectionKind.fromWire(row.firstNonBlank("kind", "type"))
        }
    val ssh = row.optJSONObject("ssh")?.let(::parseSshConfig)
    val oauth = row.optJSONObject("oauth")?.let(::parseOAuthState)
    val hasToken =
        row.opt("hasToken") == true ||
            row.opt("has_token") == true ||
            !row.firstNonBlank("tokenPreview", "token_preview").isNullOrBlank()
    val preview = row.firstNonBlank("tokenPreview", "token_preview")?.take(32)
    return SavedGatewayConnection(
        id = id,
        label = label,
        kind = kind,
        url = validatedUrl,
        isPrimary = row.opt("primary") == true || row.opt("isPrimary") == true || id == registryPrimaryId,
        isCloudManaged = isCloud || kind == GatewayConnectionKind.CLOUD,
        hasToken = hasToken,
        tokenPreview = preview,
        ssh = ssh,
        oauth = oauth,
        lastUsedAt = row.firstNonBlank("lastUsedAt", "last_used_at"),
        source = row.firstNonBlank("source"),
        machineId = row.firstNonBlank("machineId", "machine_id"),
        accountId = row.firstNonBlank("accountId", "account_id"),
    )
}

private fun parseSshConfig(obj: JSONObject): GatewaySshConfig? {
    val host = obj.firstNonBlank("host", "hostname") ?: return null
    val port = (obj.opt("port") as? Number)?.toInt()?.takeIf { it in 1..65535 } ?: 22
    val remotePort =
        ((obj.opt("remote_port") ?: obj.opt("remotePort")) as? Number)?.toInt()?.takeIf { it in 1..65535 }
    val argsArray = obj.optJSONArray("extra_args") ?: obj.optJSONArray("extraArgs")
    val extraArgs =
        buildList {
            if (argsArray != null) {
                for (i in 0 until argsArray.length()) {
                    (argsArray.opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() && it.none(Char::isISOControl) }?.let(::add)
                }
            }
        }
    return GatewaySshConfig(
        host = host,
        port = port,
        username = obj.firstNonBlank("user", "username"),
        remotePort = remotePort,
        identityFile = obj.firstNonBlank("identity_file", "identityFile"),
        proxyJump = obj.firstNonBlank("proxy_jump", "proxyJump"),
        extraArgs = extraArgs,
        configured = obj.opt("configured") != false,
    )
}

private fun parseOAuthState(obj: JSONObject): GatewayOAuthState =
    GatewayOAuthState(
        connected = obj.opt("connected") == true || obj.opt("authenticated") == true || obj.opt("signed_in") == true,
        provider = obj.firstNonBlank("provider"),
        accountLabel = obj.firstNonBlank("accountLabel", "account_label", "email", "subject")?.take(120),
        expiresAt = obj.firstNonBlank("expiresAt", "expires_at"),
        canRefresh = obj.opt("canRefresh") == true || obj.opt("can_refresh") == true,
    )

internal fun parseGatewayProbeResult(
    connectionId: String,
    parsed: Any,
    fallbackLatencyMs: Long,
): GatewayProbeResult {
    val obj = parsed as? JSONObject ?: invalidGatewayData()
    val statusObj = obj.optJSONObject("status")
    val ok = obj.opt("ok") == true
    val reachable = obj.opt("reachable") == true || ok
    val reportedLatency = (obj.opt("latency_ms") ?: obj.opt("latencyMs")) as? Number
    val latencyMs = reportedLatency?.toLong()?.coerceAtLeast(0L) ?: fallbackLatencyMs
    val version =
        obj.firstNonBlank("version")
            ?: statusObj?.firstNonBlank("version")
    val gatewayRunning =
        (obj.opt("gateway_running") as? Boolean)
            ?: (statusObj?.opt("gateway_running") as? Boolean)
    val gatewayState =
        obj.firstNonBlank("gateway_state", "state")
            ?: statusObj?.firstNonBlank("gateway_state", "overall")
    val caps =
        buildSet {
            val arr = obj.optJSONArray("capabilities") ?: statusObj?.optJSONArray("capabilities")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    (arr.opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 }?.let(::add)
                }
            }
        }
    val err =
        if (!ok || !reachable) {
            obj.firstNonBlank("message", "detail", "reason")?.let(::sanitizeFreeTextHostPaths)?.take(160)
                ?: "连接检测未通过"
        } else {
            null
        }
    return GatewayProbeResult(
        connectionId = connectionId,
        ok = ok,
        reachable = reachable,
        latencyMs = latencyMs,
        version = version?.take(64),
        gatewayRunning = gatewayRunning,
        gatewayState = gatewayState?.take(40),
        capabilities = caps,
        error = err,
    )
}

internal fun projectCloudAgents(parsed: Any): CloudAgentsSnapshot {
    val obj = parsed as? JSONObject
    if (obj != null && ((obj.has("ok") && obj.opt("ok") != true) || !obj.isNull("error"))) {
        throw ApiException("无法识别云端代理列表", 502)
    }
    val rows =
        when (parsed) {
            is JSONArray -> parsed
            is JSONObject -> parsed.optJSONArray("agents") ?: parsed.optJSONArray("items") ?: JSONArray()
            else -> throw ApiException("无法识别云端代理列表", 502)
        }
    val seen = mutableSetOf<String>()
    val agents =
        buildList {
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: throw ApiException("云端代理项格式无效", 502)
                val id = row.firstNonBlank("id", "agent_id", "agentId") ?: throw ApiException("缺少云端代理标识", 502)
                if (!cloudAgentIdPattern.matches(id) || !seen.add(id)) throw ApiException("云端代理标识无效", 502)
                val rawUrl = row.firstNonBlank("dashboardUrl", "dashboard_url", "url")
                val validUrl = rawUrl?.let { (parseDashboardServer(it) as? DashboardServerInput.Valid)?.server?.display }
                val name = sanitizeFreeTextHostPaths(row.firstNonBlank("name", "label").orEmpty()).ifBlank { id }.take(120)
                add(
                    CloudAgentItem(
                        id = id,
                        name = name,
                        status = row.firstNonBlank("status", "state") ?: "unknown",
                        dashboardUrl = validUrl,
                        org = row.firstNonBlank("org", "organization"),
                        accountId = row.firstNonBlank("accountId", "account_id"),
                        asleep = row.opt("asleep") == true || row.opt("isSleeping") == true,
                        isSelf = row.opt("self") == true || row.opt("is_self") == true,
                        isCloudManaged = validUrl == null || isHermesCloudUrl(validUrl),
                    ),
                )
            }
        }
    return CloudAgentsSnapshot(supported = true, agents = agents)
}

internal fun projectCloudAgentAction(
    agentId: String,
    parsed: Any,
): CloudAgentActionResult {
    val obj = parsed as? JSONObject ?: throw ApiException("无法识别云端唤醒响应", 502)
    val ok = obj.opt("ok") != false && obj.isNull("error")
    val rawUrl = obj.firstNonBlank("dashboardUrl", "dashboard_url", "url")
    val validUrl = rawUrl?.let { (parseDashboardServer(it) as? DashboardServerInput.Valid)?.server?.display }
    return CloudAgentActionResult(
        agentId = agentId,
        ok = ok,
        status = obj.firstNonBlank("status", "state") ?: if (ok) "starting" else "failed",
        dashboardUrl = validUrl,
        message = obj.firstNonBlank("message")?.let(::sanitizeFreeTextHostPaths)?.take(160),
    )
}

internal fun projectCloudAgentConnect(
    agentId: String,
    parsed: Any,
): CloudAgentConnectResult {
    val obj = parsed as? JSONObject ?: throw ApiException("无法识别云端连接响应", 502)
    val ok = obj.opt("ok") != false && obj.isNull("error")
    val rawUrl = obj.firstNonBlank("dashboardUrl", "dashboard_url", "url")
    val validUrl = rawUrl?.let { (parseDashboardServer(it) as? DashboardServerInput.Valid)?.server?.display }
    return CloudAgentConnectResult(
        agentId = agentId,
        ok = ok,
        dashboardUrl = validUrl,
        connectionId = obj.firstNonBlank("connectionId", "connection_id"),
        status = obj.firstNonBlank("status", "state") ?: if (ok) "connected" else "failed",
    )
}

internal fun projectCloudAgentToken(
    agentId: String,
    parsed: Any,
): CloudAgentTokenResult {
    val obj = parsed as? JSONObject ?: throw ApiException("无法识别云端凭证响应", 502)
    if ((obj.has("ok") && obj.opt("ok") != true) || !obj.isNull("error")) {
        throw ApiException("无法获取云端实例访问凭证", 502)
    }
    val token =
        obj.firstNonBlank("token", "access_token", "connect_token")
            ?: throw ApiException("云端响应未包含访问凭证", 502)
    val rawUrl = obj.firstNonBlank("dashboardUrl", "dashboard_url", "url")
    val validUrl = rawUrl?.let { (parseDashboardServer(it) as? DashboardServerInput.Valid)?.server?.display }
    return CloudAgentTokenResult(
        agentId = agentId,
        token = token,
        dashboardUrl = validUrl,
        expiresAt = obj.firstNonBlank("expires_at", "expiresAt"),
    )
}

internal fun JSONObject.firstNonBlank(vararg keys: String): String? {
    for (key in keys) {
        val value = (opt(key) as? String)?.trim()
        if (!value.isNullOrEmpty() && value.none(Char::isISOControl)) return value
    }
    return null
}
