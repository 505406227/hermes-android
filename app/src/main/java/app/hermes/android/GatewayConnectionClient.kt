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
    URL("remote", "远端 Gateway"),
    SSH("ssh", "SSH 隧道"),
    CLOUD("cloud", "Hermes Cloud"),
    ;

    companion object {
        fun fromWire(value: String?): GatewayConnectionKind =
            when (value?.trim()?.lowercase()) {
                "local", "embedded" -> LOCAL
                "ssh" -> SSH
                "cloud", "hosted" -> CLOUD
                "remote", "url" -> URL
                else -> URL
            }
    }
}

internal enum class GatewayLaunchMode(
    val wireValue: String,
    val label: String,
    val description: String,
) {
    LAST_USED("last-used", "上次使用的服务器", "启动时自动恢复最近连接过的服务器"),
    PRIMARY("primary", "默认主服务器", "启动时优先连接设为主服务器的实例"),
    ;

    companion object {
        fun fromWire(value: String?): GatewayLaunchMode =
            when (value?.trim()?.lowercase()) {
                "last-used", "last_used" -> LAST_USED
                "primary", "default" -> PRIMARY
                else -> PRIMARY
            }
    }
}

internal const val GATEWAY_SURFACE_UNSUPPORTED_MESSAGE: String =
    "当前服务器运行在非 Webapp 模式，未启用多 Gateway 管理接口"

internal class GatewaySurfaceUnsupportedException(
    message: String = GATEWAY_SURFACE_UNSUPPORTED_MESSAGE,
) : ApiException(message = message, httpCode = 404, retryable = false)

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
    val remoteHermesPath: String? = null,
    val remoteProfile: String? = null,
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
            identityFile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("keyPath", it) }
            remoteHermesPath?.trim()?.takeIf { it.isNotEmpty() }?.let { put("remoteHermesPath", it) }
            remoteProfile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("remoteProfile", it) }
            proxyJump?.trim()?.takeIf { it.isNotEmpty() }?.let { put("proxy_jump", it) }
            if (extraArgs.isNotEmpty()) {
                put("extra_args", JSONArray(extraArgs.map(String::trim).filter(String::isNotEmpty)))
            }
        }
}

@Immutable
internal data class GatewaySshTunnelStatus(
    val connectionId: String,
    val connected: Boolean,
    val host: String? = null,
    val localPort: Int? = null,
    val remotePort: Int? = null,
    val pid: Long? = null,
    val reused: Boolean = false,
    val hermesVersion: String? = null,
    val surfaceUnsupported: Boolean = false,
)

@Immutable
internal data class GatewayOAuthState(
    val connected: Boolean,
    val provider: String? = null,
    val accountLabel: String? = null,
    val expiresAt: String? = null,
    val canRefresh: Boolean = false,
    val userId: String? = null,
    val expiresAtEpochSeconds: Long? = null,
    val pending: Boolean = false,
    val surfaceUnsupported: Boolean = false,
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
    val authMode: String? = null,
) {
    override fun toString(): String = "SavedGatewayConnection(id=$id, kind=${kind.wireValue}, primary=$isPrimary, hasToken=$hasToken)"
}

@Immutable
internal data class GatewayConnectionsRegistry(
    val connections: List<SavedGatewayConnection> = emptyList(),
    val primaryId: String? = null,
    val lastUsedId: String? = null,
    val launchMode: GatewayLaunchMode = GatewayLaunchMode.PRIMARY,
    val revision: Long? = null,
    val surfaceUnsupported: Boolean = false,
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
    val authMode: String? = null,
    val allowConfirmedPrivateHttp: Boolean = false,
) {
    override fun toString(): String = "GatewayConnectionDraft(id=$id, kind=${kind.wireValue}, hasToken=${!token.isNullOrBlank()})"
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
    val baseUrl: String? = null,
    val surfaceUnsupported: Boolean = false,
)

@Immutable
internal data class GatewayOAuthStartResult(
    val connectionId: String,
    val authorizeUrl: HttpUrl,
    val state: String? = null,
    val provider: String? = null,
    val attemptId: String? = null,
    val redirectUri: String? = null,
    val expiresAtEpochSeconds: Long? = null,
) {
    override fun toString(): String = "GatewayOAuthStartResult(connectionId=$connectionId, host=${authorizeUrl.host}, provider=$provider)"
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
    override fun toString(): String = "CloudAgentTokenResult(agentId=$agentId, hasToken=${token.isNotEmpty()}, expiresAt=$expiresAt)"
}

/**
 * Pure launch target resolver honoring user's [GatewayLaunchMode] without crossing server scopes.
 */
internal object GatewayLaunchResolver {
    fun resolveStartupTarget(
        registry: GatewayConnectionsRegistry,
        localFallbackId: String? = null,
    ): SavedGatewayConnection? {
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
        }
    }
}

private const val MAX_GATEWAY_HTTP_BYTES: Long = 1024L * 1024L
private const val MAX_GATEWAY_ERROR_SNIPPET_BYTES: Long = 4096L
private val gatewayConnectionIdPattern = Regex("^[A-Za-z0-9._-]{1,128}$")
private val sshHostPattern = Regex("^[A-Za-z0-9._:\\[\\]-]{1,253}$")

private val gatewaySkippedResponseKeys: Set<String> =
    setOf(
        "token",
        "access_token",
        "accessToken",
        "refresh_token",
        "refreshToken",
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
    config.remoteHermesPath?.let { path ->
        require(path.none(Char::isISOControl) && path.length <= 512) { "远端 Hermes 路径格式无效" }
    }
    config.remoteProfile?.let { profile ->
        require(profile.none { it.isISOControl() || it.isWhitespace() } && profile.length <= 128) {
            "远端配置集名称格式无效"
        }
    }
    config.proxyJump?.let { jump ->
        require(jump.none(Char::isISOControl) && jump.length <= 256) { "跳板机配置格式无效" }
    }
    return config.copy(
        host = host,
        username = config.username?.trim()?.ifEmpty { null },
        identityFile = config.identityFile?.trim()?.ifEmpty { null },
        remoteHermesPath = config.remoteHermesPath?.trim()?.ifEmpty { null },
        remoteProfile = config.remoteProfile?.trim()?.ifEmpty { null },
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

    suspend fun listConnections(beforeSend: () -> Unit = {}): GatewayConnectionsRegistry =
        try {
            val parsed = executeStrictJson(baseEndpoint, "GET", null, beforeSend, collectionRoute = true)
            parseGatewayRegistryEnvelope(parsed)
        } catch (_: GatewaySurfaceUnsupportedException) {
            GatewayConnectionsRegistry(surfaceUnsupported = true)
        }

    suspend fun saveConnection(
        draft: GatewayConnectionDraft,
        beforeSend: () -> Unit = {},
    ): GatewaySaveResult {
        val payload = buildSavePayload(draft)
        val parsed = executeStrictJson(baseEndpoint, "POST", payload.toString(), beforeSend, collectionRoute = true)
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
        return parseGatewayRegistryEnvelope(executeStrictJson(url, "POST", body, beforeSend, collectionRoute = true))
    }

    suspend fun recordLastUsed(
        connectionId: String,
        beforeSend: () -> Unit = {},
    ): GatewayConnectionsRegistry {
        val safeId = validateGatewayConnectionId(connectionId)
        val url = requireNotNull(origin.resolve("/api/gateway-connections/last-used"))
        val body = JSONObject().put("id", safeId).toString()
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
        return try {
            val parsed = executeStrictJson(url, "POST", "{}", beforeSend)
            val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
            parseGatewayProbeResult(safeId, parsed, elapsedMs)
        } catch (_: GatewaySurfaceUnsupportedException) {
            val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
            GatewayProbeResult(
                connectionId = safeId,
                ok = false,
                reachable = false,
                latencyMs = elapsedMs,
                error = GATEWAY_SURFACE_UNSUPPORTED_MESSAGE,
                surfaceUnsupported = true,
            )
        }
    }

    suspend fun probeDirectOrigin(server: DashboardServer): ServerHealthSnapshot = probeServerHealth(server, probeTransport)

    suspend fun getOAuthStatus(
        connectionId: String,
        beforeSend: () -> Unit = {},
    ): GatewayOAuthState {
        val safeId = validateGatewayConnectionId(connectionId)
        val url = connectionPath(safeId, "oauth")
        return try {
            val parsed = executeStrictJson(url, "GET", null, beforeSend)
            val obj = parsed as? JSONObject ?: invalidGatewayData()
            ensureEnvelopeOk(obj)
            parseOAuthState(obj.optJSONObject("oauth") ?: obj)
        } catch (_: GatewaySurfaceUnsupportedException) {
            GatewayOAuthState(connected = false, surfaceUnsupported = true)
        }
    }

    suspend fun startOAuth(
        connectionId: String,
        provider: String? = null,
        beforeSend: () -> Unit = {},
    ): GatewayOAuthStartResult {
        val safeId = validateGatewayConnectionId(connectionId)
        val cleanProvider = provider?.trim()?.ifEmpty { null }
        if (cleanProvider != null) {
            require(cleanProvider.none(Char::isISOControl) && cleanProvider.length <= 64) {
                "OAuth 提供方标识无效"
            }
        }
        val url = connectionPath(safeId, "oauth", "start")
        val body =
            JSONObject()
                .apply {
                    cleanProvider?.let { put("provider", it) }
                }.toString()
        val parsed = executeStrictJson(url, "POST", body, beforeSend)
        val obj = parsed as? JSONObject ?: invalidGatewayData()
        ensureEnvelopeOk(obj)
        val rawAuthUrl =
            obj.firstNonBlank("authorizeUrl", "authorize_url", "url")
                ?: throw ApiException("服务器未返回有效的 OAuth 授权地址", 502)
        val parsedUrl =
            rawAuthUrl.toHttpUrlOrNull()?.takeIf {
                it.isHttps && it.username.isEmpty() && it.password.isEmpty()
            } ?: throw ApiException("OAuth 授权地址必须使用安全 HTTPS 协议", 502)
        val (_, expiresAtEpochSeconds) = parseEpochSecondsAndDisplay(obj)
        return GatewayOAuthStartResult(
            connectionId = safeId,
            authorizeUrl = parsedUrl,
            state = obj.firstNonBlank("state") ?: parsedUrl.queryParameter("state"),
            provider = obj.firstNonBlank("provider") ?: parsedUrl.queryParameter("provider") ?: cleanProvider,
            attemptId = obj.firstNonBlank("attemptId", "attempt_id"),
            redirectUri = obj.firstNonBlank("redirectUri", "redirect_uri"),
            expiresAtEpochSeconds = expiresAtEpochSeconds,
        )
    }

    suspend fun completeOAuth(
        connectionId: String,
        redirectUrl: String,
        beforeSend: () -> Unit = {},
    ): GatewayOAuthState {
        val safeId = validateGatewayConnectionId(connectionId)
        val trimmedUrl = redirectUrl.trim()
        val parsedRedirect =
            trimmedUrl.takeIf { it.isNotEmpty() && it.none(Char::isISOControl) }?.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("OAuth 回调地址格式无效")
        require(parsedRedirect.username.isEmpty() && parsedRedirect.password.isEmpty()) {
            "OAuth 回调地址不能包含凭据信息"
        }
        val url = connectionPath(safeId, "oauth", "complete")
        val body = JSONObject().put("url", trimmedUrl).toString()
        val parsed = executeStrictJson(url, "POST", body, beforeSend)
        val obj = parsed as? JSONObject ?: invalidGatewayData()
        ensureEnvelopeOk(obj)
        return parseOAuthState(obj.optJSONObject("oauth") ?: obj, defaultConnected = true)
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
        return parseOAuthState(obj.optJSONObject("oauth") ?: obj, defaultConnected = false)
    }

    suspend fun getSshTunnelStatus(
        connectionId: String,
        beforeSend: () -> Unit = {},
    ): GatewaySshTunnelStatus {
        val safeId = validateGatewayConnectionId(connectionId)
        val url = connectionPath(safeId, "ssh")
        return try {
            val parsed = executeStrictJson(url, "GET", null, beforeSend)
            parseSshTunnelStatus(safeId, parsed)
        } catch (_: GatewaySurfaceUnsupportedException) {
            GatewaySshTunnelStatus(connectionId = safeId, connected = false, surfaceUnsupported = true)
        }
    }

    suspend fun connectSshTunnel(
        connectionId: String,
        beforeSend: () -> Unit = {},
    ): GatewaySshTunnelStatus {
        val safeId = validateGatewayConnectionId(connectionId)
        val url = connectionPath(safeId, "ssh")
        val parsed = executeStrictJson(url, "POST", "{}", beforeSend)
        return parseSshTunnelStatus(safeId, parsed)
    }

    suspend fun disconnectSshTunnel(
        connectionId: String,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val safeId = validateGatewayConnectionId(connectionId)
        val url = connectionPath(safeId, "ssh")
        val parsed = executeStrictJson(url, "DELETE", null, beforeSend)
        val obj = parsed as? JSONObject ?: invalidGatewayData()
        ensureEnvelopeOk(obj)
        return if (obj.has("disconnected") && !obj.isNull("disconnected")) {
            obj.opt("disconnected") == true
        } else {
            true
        }
    }

    suspend fun getSshConfig(
        connectionId: String,
        beforeSend: () -> Unit = {},
    ): GatewaySshConfig? {
        val safeId = validateGatewayConnectionId(connectionId)
        val registry = listConnections(beforeSend)
        if (registry.surfaceUnsupported) return null
        return registry.connections.firstOrNull { it.id == safeId }?.ssh
    }

    suspend fun saveSshConfig(
        connectionId: String,
        config: GatewaySshConfig,
        label: String? = null,
        beforeSend: () -> Unit = {},
    ): GatewaySshConfig {
        val safeId = validateGatewayConnectionId(connectionId)
        val valid = validateGatewaySshConfig(config)
        val resolvedLabel =
            label?.trim()?.takeIf { it.isNotEmpty() }
                ?: run {
                    val registry = listConnections(beforeSend)
                    if (registry.surfaceUnsupported) throw GatewaySurfaceUnsupportedException()
                    registry.connections.firstOrNull { it.id == safeId }?.label ?: safeId
                }
        val saved =
            saveConnection(
                GatewayConnectionDraft(
                    id = safeId,
                    label = resolvedLabel,
                    kind = GatewayConnectionKind.SSH,
                    ssh = valid,
                ),
                beforeSend = beforeSend,
            )
        return saved.connection?.ssh ?: valid
    }

    suspend fun deleteSshConfig(
        connectionId: String,
        beforeSend: () -> Unit = {},
    ): Boolean = disconnectSshTunnel(connectionId, beforeSend)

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
        val token = draft.token?.trim()
        val explicitAuthMode =
            draft.authMode
                ?.trim()
                ?.lowercase()
                ?.takeIf { it == "oauth" || it == "token" }
        return JSONObject().apply {
            draft.id
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { put("id", validateGatewayConnectionId(it)) }
            put("label", label)
            put("kind", draft.kind.wireValue)
            when (draft.kind) {
                GatewayConnectionKind.URL, GatewayConnectionKind.CLOUD -> {
                    val rawUrl = draft.url?.trim().orEmpty()
                    val parsed =
                        enteredDashboardAddress(
                            input = rawUrl,
                            allowConfirmedPrivateHttp = draft.allowConfirmedPrivateHttp,
                        )
                    val validServer =
                        (parsed as? DashboardServerInput.Valid)?.server
                            ?: throw IllegalArgumentException(
                                if (draft.allowConfirmedPrivateHttp && parsed is DashboardServerInput.Invalid) {
                                    parsed.message
                                } else {
                                    "请输入有效的 HTTPS Gateway 地址"
                                },
                            )
                    put("url", validServer.display)
                    when {
                        explicitAuthMode != null -> put("authMode", explicitAuthMode)
                        draft.kind == GatewayConnectionKind.URL && !token.isNullOrEmpty() -> put("authMode", "token")
                        draft.kind == GatewayConnectionKind.URL && draft.id == null && token.isNullOrEmpty() ->
                            put("authMode", "oauth")
                    }
                }
                GatewayConnectionKind.SSH -> {
                    val ssh = validateGatewaySshConfig(requireNotNull(draft.ssh) { "SSH 连接必须填写主机配置" })
                    put("host", ssh.host)
                    put("port", ssh.port)
                    ssh.username?.let { put("user", it) }
                    ssh.identityFile?.let { put("keyPath", it) }
                    ssh.remoteHermesPath?.let { put("remoteHermesPath", it) }
                    ssh.remoteProfile?.let { put("remoteProfile", it) }
                    draft.url?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                        val parsed =
                            enteredDashboardAddress(
                                input = raw,
                                allowConfirmedPrivateHttp = draft.allowConfirmedPrivateHttp,
                            )
                        val validServer =
                            (parsed as? DashboardServerInput.Valid)?.server
                                ?: throw IllegalArgumentException(
                                    if (draft.allowConfirmedPrivateHttp && parsed is DashboardServerInput.Invalid) {
                                        parsed.message
                                    } else {
                                        "自定义地址必须使用有效 HTTPS 根地址"
                                    },
                                )
                        put("url", validServer.display)
                    }
                }
                GatewayConnectionKind.LOCAL -> Unit
            }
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
        collectionRoute: Boolean = false,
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
                        when (e) {
                            is NativeWriteGuardAbortedException -> continuation.resumeWith(Result.failure(e.originalCause))
                            is DeferredServiceReadIOException -> continuation.resumeWith(Result.failure(e.deferred))
                            is AuthRefreshBackoffIOException -> continuation.resumeWith(Result.failure(e.toApiException()))
                            else ->
                                continuation.resumeWith(Result.failure(ApiException("无法连接 Gateway 管理服务", retryable = true)))
                        }
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use {
                                    if (!it.isSuccessful) {
                                        if (it.code == 501) {
                                            throw GatewaySurfaceUnsupportedException()
                                        }
                                        if (it.code == 404) {
                                            if (collectionRoute) {
                                                throw GatewaySurfaceUnsupportedException()
                                            }
                                            val detail = readErrorDetailSnippet(it)
                                            if (isMissingConnectionDetail(detail)) {
                                                throw ApiException("未找到指定的 Gateway 连接", httpCode = 404)
                                            }
                                            throw GatewaySurfaceUnsupportedException()
                                        }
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

private fun readErrorDetailSnippet(response: Response): String? =
    runCatching {
        val source = response.body.source()
        source.request(MAX_GATEWAY_ERROR_SNIPPET_BYTES)
        val buffer = source.buffer.clone()
        val count = minOf(buffer.size, MAX_GATEWAY_ERROR_SNIPPET_BYTES)
        if (count <= 0L) return null
        val bytes = buffer.readByteArray(count)
        val raw =
            Charsets.UTF_8
                .newDecoder()
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        JSONObject(raw).firstNonBlank("detail")
    }.getOrNull()

private fun isMissingConnectionDetail(detail: String?): Boolean {
    val lower = detail?.trim()?.lowercase() ?: return false
    return "no connection" in lower || "no such connection" in lower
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
    val isCloud =
        row.opt("cloud") == true ||
            !row.firstNonBlank("cloudMachineId", "cloud_machine_id").isNullOrBlank() ||
            isHermesCloudUrl(validatedUrl)
    val kind =
        if (isCloud && row.firstNonBlank("kind") == null) {
            GatewayConnectionKind.CLOUD
        } else {
            GatewayConnectionKind.fromWire(row.firstNonBlank("kind", "type"))
        }
    val ssh =
        (row.optJSONObject("ssh") ?: row.takeIf { kind == GatewayConnectionKind.SSH })
            ?.let(::parseSshConfig)
    val oauth = row.optJSONObject("oauth")?.let(::parseOAuthState)
    val hasToken =
        row.opt("tokenSet") == true ||
            row.opt("token_set") == true ||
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
        machineId = row.firstNonBlank("cloudMachineId", "machineId", "machine_id"),
        accountId = row.firstNonBlank("cloudAccountId", "accountId", "account_id"),
        authMode = row.firstNonBlank("authMode", "auth_mode"),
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
        identityFile = obj.firstNonBlank("keyPath", "key_path", "identity_file", "identityFile"),
        proxyJump = obj.firstNonBlank("proxy_jump", "proxyJump"),
        extraArgs = extraArgs,
        configured = obj.opt("configured") != false,
        remoteHermesPath = obj.firstNonBlank("remoteHermesPath", "remote_hermes_path"),
        remoteProfile = obj.firstNonBlank("remoteProfile", "remote_profile"),
    )
}

internal fun parseSshTunnelStatus(
    connectionId: String,
    parsed: Any,
): GatewaySshTunnelStatus {
    val obj = parsed as? JSONObject ?: invalidGatewayData()
    ensureEnvelopeOk(obj)
    val sshObj = obj.optJSONObject("ssh") ?: obj
    val connected = sshObj.opt("connected") == true || obj.opt("connected") == true
    val localPort = ((sshObj.opt("localPort") ?: sshObj.opt("local_port")) as? Number)?.toInt()?.takeIf { it in 1..65535 }
    val remotePort = ((sshObj.opt("remotePort") ?: sshObj.opt("remote_port")) as? Number)?.toInt()?.takeIf { it in 1..65535 }
    val pid = (sshObj.opt("pid") as? Number)?.toLong()?.takeIf { it > 0L }
    val reused = sshObj.opt("reused") == true
    val version = sshObj.firstNonBlank("hermesVersion", "hermes_version", "version")?.take(64)
    val host = sshObj.firstNonBlank("host", "hostname")
    return GatewaySshTunnelStatus(
        connectionId = connectionId,
        connected = connected,
        host = host,
        localPort = localPort,
        remotePort = remotePort,
        pid = pid,
        reused = reused,
        hermesVersion = version,
    )
}

private fun parseEpochSecondsAndDisplay(obj: JSONObject): Pair<String?, Long?> {
    val raw =
        sequenceOf("expiresAt", "expires_at")
            .mapNotNull { key -> if (obj.has(key) && !obj.isNull(key)) obj.opt(key) else null }
            .firstOrNull()
            ?: return null to null
    return when (raw) {
        is Number -> {
            val epoch = raw.toLong()
            if (epoch > 0L) epoch.toString() to epoch else null to null
        }
        is String -> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.any(Char::isISOControl)) {
                null to null
            } else {
                val parsedNum = trimmed.toLongOrNull()
                if (parsedNum != null) {
                    if (parsedNum > 0L) parsedNum.toString() to parsedNum else null to null
                } else {
                    trimmed to null
                }
            }
        }
        else -> null to null
    }
}

private fun parseOAuthState(
    obj: JSONObject,
    defaultConnected: Boolean = false,
): GatewayOAuthState {
    val explicitConnected =
        when {
            obj.has("signedIn") && !obj.isNull("signedIn") -> obj.opt("signedIn") == true
            obj.has("signed_in") && !obj.isNull("signed_in") -> obj.opt("signed_in") == true
            obj.has("connected") && !obj.isNull("connected") -> obj.opt("connected") == true
            obj.has("authenticated") && !obj.isNull("authenticated") -> obj.opt("authenticated") == true
            else -> null
        }
    val userId = obj.firstNonBlank("userId", "user_id")?.take(120)
    val accountLabel =
        obj.firstNonBlank("accountLabel", "account_label", "userId", "user_id", "email", "subject")?.take(120)
    val (expiresAtDisplay, expiresAtEpochSeconds) = parseEpochSecondsAndDisplay(obj)
    return GatewayOAuthState(
        connected = explicitConnected ?: defaultConnected,
        provider = obj.firstNonBlank("provider"),
        accountLabel = accountLabel,
        expiresAt = expiresAtDisplay,
        canRefresh = obj.opt("canRefresh") == true || obj.opt("can_refresh") == true,
        userId = userId,
        expiresAtEpochSeconds = expiresAtEpochSeconds,
        pending = obj.opt("pending") == true,
    )
}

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
        baseUrl = obj.firstNonBlank("baseUrl", "base_url"),
    )
}

internal fun projectCloudAgents(parsed: Any): CloudAgentsSnapshot {
    val obj = parsed as? JSONObject
    if (obj != null && ((obj.has("ok") && obj.opt("ok") != true) || !obj.isNull("error"))) {
        throw ApiException("无法识别云端代理列表", 502)
    }
    if (obj != null && !obj.has("agents") && !obj.has("items") && obj.has("accounts")) {
        val accounts = obj.optJSONArray("accounts") ?: throw ApiException("无法识别云端代理列表", 502)
        val seenAccounts = mutableSetOf<String>()
        val seenAgents = mutableSetOf<String>()
        val agents =
            buildList {
                for (i in 0 until accounts.length()) {
                    val group = accounts.optJSONObject(i) ?: throw ApiException("无法识别云端代理列表", 502)
                    val account = group.optJSONObject("account") ?: throw ApiException("无法识别云端代理列表", 502)
                    val accountId = account.firstNonBlank("id") ?: throw ApiException("无法识别云端代理列表", 502)
                    if (!seenAccounts.add(accountId)) throw ApiException("无法识别云端代理列表", 502)
                    val machines = group.optJSONArray("machines") ?: throw ApiException("无法识别云端代理列表", 502)
                    for (j in 0 until machines.length()) {
                        val row = machines.optJSONObject(j) ?: throw ApiException("云端代理项格式无效", 502)
                        val id = row.firstNonBlank("id", "agent_id", "agentId") ?: throw ApiException("缺少云端代理标识", 502)
                        if (!cloudAgentIdPattern.matches(id) || id == "." || id == ".." || !seenAgents.add(id)) {
                            throw ApiException("云端代理标识无效", 502)
                        }
                        if ((row.has("accountId") && row.opt("accountId") != accountId) ||
                            (row.has("account_id") && row.opt("account_id") != accountId)
                        ) {
                            throw ApiException("云端代理账号不匹配", 502)
                        }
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
                                accountId = accountId,
                                asleep = row.opt("asleep") == true || row.opt("isSleeping") == true,
                                isSelf = row.opt("self") == true || row.opt("is_self") == true,
                                isCloudManaged = validUrl == null || isHermesCloudUrl(validUrl),
                            ),
                        )
                    }
                }
            }
        return CloudAgentsSnapshot(supported = true, agents = agents)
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
                if (!cloudAgentIdPattern.matches(id) || id == "." || id == ".." || !seen.add(id)) {
                    throw ApiException("云端代理标识无效", 502)
                }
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
    accountId: String? = null,
): CloudAgentConnectResult {
    val obj = parsed as? JSONObject ?: throw ApiException("无法识别云端连接响应", 502)
    val ok = obj.opt("ok") != false && obj.isNull("error")
    if (obj.has("accounts")) {
        if (!ok) {
            return CloudAgentConnectResult(
                agentId = agentId,
                ok = false,
                dashboardUrl = null,
                connectionId = null,
                status = obj.firstNonBlank("status", "state") ?: "failed",
            )
        }
        val accounts = obj.optJSONArray("accounts") ?: throw ApiException("无法识别云端连接响应", 502)
        val expectedAccount = accountId?.trim()?.takeIf { it.isNotEmpty() }
        var matched: JSONObject? = null
        val seenAccounts = mutableSetOf<String>()
        for (i in 0 until accounts.length()) {
            val group = accounts.optJSONObject(i) ?: throw ApiException("无法识别云端连接响应", 502)
            val account = group.optJSONObject("account") ?: throw ApiException("无法识别云端连接响应", 502)
            val rowAccountId = account.firstNonBlank("id") ?: throw ApiException("无法识别云端连接响应", 502)
            if (!seenAccounts.add(rowAccountId)) throw ApiException("无法识别云端连接响应", 502)
            val machines = group.optJSONArray("machines") ?: throw ApiException("无法识别云端连接响应", 502)
            if (expectedAccount != null && rowAccountId != expectedAccount) continue
            for (j in 0 until machines.length()) {
                val row = machines.optJSONObject(j) ?: throw ApiException("无法识别云端连接响应", 502)
                val id = row.firstNonBlank("id", "agent_id", "agentId") ?: throw ApiException("云端代理标识无效", 502)
                if (!cloudAgentIdPattern.matches(id) || id == "." || id == "..") throw ApiException("云端代理标识无效", 502)
                if ((row.has("accountId") && row.opt("accountId") != rowAccountId) ||
                    (row.has("account_id") && row.opt("account_id") != rowAccountId)
                ) {
                    throw ApiException("云端代理账号不匹配", 502)
                }
                if (id == agentId) {
                    if (matched != null) throw ApiException("云端响应包含重复目标实例", 502)
                    matched = row
                }
            }
        }
        val target = matched ?: throw ApiException("云端响应未包含目标实例", 502)
        if (target.opt("missing") == true || target.opt("disconnected") == true) {
            return CloudAgentConnectResult(
                agentId = agentId,
                ok = false,
                dashboardUrl = null,
                connectionId = null,
                status = if (target.opt("missing") == true) "missing" else "disconnected",
            )
        }
        val rawUrl =
            target.firstNonBlank("dashboardUrl", "dashboard_url", "url")
                ?: obj.firstNonBlank("dashboardUrl", "dashboard_url", "url")
        val validUrl = rawUrl?.let { (parseDashboardServer(it) as? DashboardServerInput.Valid)?.server?.display }
        val connId =
            target.firstNonBlank("connectionId", "connection_id")
                ?: obj.firstNonBlank("connectionId", "connection_id")
        return CloudAgentConnectResult(
            agentId = agentId,
            ok = true,
            dashboardUrl = validUrl,
            connectionId = connId,
            status = target.firstNonBlank("status", "state") ?: obj.firstNonBlank("status", "state") ?: "connected",
        )
    }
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
