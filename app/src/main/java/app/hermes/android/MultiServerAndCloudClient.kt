package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.EventListener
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

private const val HEALTH_PROBE_TIMEOUT_SECONDS = 3L
private const val MAX_STATUS_HTTP_BYTES: Long = 256L * 1024L
private const val MAX_CLOUD_HTTP_BYTES: Long = 1024L * 1024L

private val cloudSkippedResponseKeys: Set<String> =
    setOf(
        "token",
        "access_token",
        "refresh_token",
        "api_key",
        "ssh_key",
        "private_key",
        "secret",
        "password",
        "credentials",
        "connect_token",
    )

private val statusSkippedResponseKeys: Set<String> =
    setOf(
        "token",
        "secret",
        "password",
        "api_key",
        "cookie",
    )

/**
 * Anonymous, credential-free 3-second health probe (`GET /api/status`, `CookieJar.NO_COOKIES`).
 * Projects ONLY `{ok, version, gateway_running, gateway_state, overall}` plus observed latency.
 */
internal suspend fun probeServerHealth(
    server: DashboardServer,
    transport: OkHttpClient,
): ServerHealthSnapshot {
    val probeClient =
        transport
            .newBuilder()
            .apply {
                interceptors().clear()
                networkInterceptors().clear()
            }.cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .eventListener(EventListener.NONE)
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(HEALTH_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(HEALTH_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(HEALTH_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    val url = requireNotNull(server.origin.resolve("/api/status"))
    val request =
        Request
            .Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .get()
            .build()
    val startedNs = System.nanoTime()
    return try {
        val statusJson =
            suspendCancellableCoroutine<JSONObject?> { continuation ->
                val call = probeClient.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(
                    object : Callback {
                        override fun onFailure(
                            call: Call,
                            e: IOException,
                        ) {
                            continuation.resumeWith(Result.success(null))
                        }

                        override fun onResponse(
                            call: Call,
                            response: Response,
                        ) {
                            val parsed =
                                runCatching {
                                    response.use {
                                        if (it.code != 200) return@use null
                                        val source = it.body.source()
                                        if (it.body.contentLength() > MAX_STATUS_HTTP_BYTES || source.request(MAX_STATUS_HTTP_BYTES + 1)) {
                                            return@use null
                                        }
                                        val raw =
                                            Charsets.UTF_8
                                                .newDecoder()
                                                .decode(ByteBuffer.wrap(source.readByteArray()))
                                                .toString()
                                        StrictJsonReader(raw, skipKeys = statusSkippedResponseKeys).read() as? JSONObject
                                    }
                                }.getOrNull()
                            continuation.resumeWith(Result.success(parsed))
                        }
                    },
                )
            }
        val latencyMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
        if (statusJson == null) {
            ServerHealthSnapshot(originKey = server.originKey, state = ServerHealthState.UNREACHABLE, version = null, latencyMs = null)
        } else {
            projectServerHealth(server.originKey, statusJson, latencyMs)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        ServerHealthSnapshot(originKey = server.originKey, state = ServerHealthState.UNREACHABLE, version = null, latencyMs = null)
    }
}

internal suspend fun probeServersHealth(
    servers: List<DashboardServer>,
    transport: OkHttpClient,
): Map<String, ServerHealthSnapshot> =
    coroutineScope {
        servers
            .distinctBy { it.originKey }
            .map { server ->
                async { server.originKey to probeServerHealth(server, transport) }
            }.awaitAll()
            .toMap()
    }

internal fun projectServerHealth(
    originKey: String,
    json: JSONObject,
    latencyMs: Long,
): ServerHealthSnapshot {
    val version = (json.opt("version") as? String)?.trim()?.takeIf { it.isNotEmpty() }?.take(64)
    val ok = json.opt("ok") as? Boolean
    val gatewayRunning = json.opt("gateway_running") as? Boolean
    val gatewayState = (json.opt("gateway_state") as? String)?.trim()?.lowercase().orEmpty()
    val overall = (json.opt("overall") as? String)?.trim()?.lowercase().orEmpty()
    val state =
        when {
            gatewayRunning == false -> ServerHealthState.GATEWAY_STOPPED
            gatewayState in setOf("stopped", "offline", "down", "error", "inactive") -> ServerHealthState.GATEWAY_STOPPED
            overall in setOf("degraded", "gateway_stopped") -> ServerHealthState.GATEWAY_STOPPED
            ok == false -> ServerHealthState.UNREACHABLE
            ok == true || gatewayRunning == true || overall in setOf("ok", "healthy") -> ServerHealthState.HEALTHY
            else -> ServerHealthState.UNKNOWN
        }
    return ServerHealthSnapshot(
        originKey = originKey,
        state = state,
        version = version,
        latencyMs = latencyMs,
    )
}

/**
 * Read-only Hermes Cloud machine discovery client:
 * - Allowed endpoints ONLY: `GET /api/cloud/machines` and `POST /api/cloud/machines/refresh`.
 * - NEVER calls `/api/cloud/agents/{id}/token`, `/start`, or `/connect` (zero credential issuance, zero auto-wake).
 */
internal class MultiServerAndCloudClient(
    origin: HttpUrl,
    authenticatedClient: OkHttpClient,
) {
    init {
        require(origin.isHttps && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val machinesEndpoint = requireNotNull(origin.resolve("/api/cloud/machines"))
    private val refreshEndpoint = requireNotNull(origin.resolve("/api/cloud/machines/refresh"))
    private val http =
        authenticatedClient
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

    suspend fun fetchCloudMachines(
        refresh: Boolean = false,
        beforeSend: () -> Unit = {},
    ): CloudMachinesSnapshot {
        val url = if (refresh) refreshEndpoint else machinesEndpoint
        val method = if (refresh) "POST" else "GET"
        return try {
            val parsed = executeStrictJson(url, method, beforeSend)
            projectCloudMachines(parsed)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            when (error.httpCode) {
                401 -> throw error
                403 -> CloudMachinesSnapshot(supported = true, error = "当前账号无权查看云端机器")
                404, 405, 501 -> CloudMachinesSnapshot()
                else ->
                    CloudMachinesSnapshot(
                        supported = true,
                        machines = emptyList(),
                        loading = false,
                        error = error.message.orEmpty().ifBlank { "云端机器列表加载失败" },
                    )
            }
        }
    }

    private suspend fun executeStrictJson(
        url: HttpUrl,
        method: String,
        beforeSend: () -> Unit,
    ): Any {
        val write = method != "GET"
        val body = if (write) OneShotRequestBody("{}".encodeToByteArray(), "application/json".toMediaType()) else null
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .method(method, body)
                .apply { if (write) tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeSend)) }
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
                        continuation.resumeWith(Result.failure(ApiException("无法连接云端发现服务", retryable = true)))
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
                                    val source = it.body.source()
                                    if (it.body.contentLength() > MAX_CLOUD_HTTP_BYTES || source.request(MAX_CLOUD_HTTP_BYTES + 1)) {
                                        throw ApiException("云端机器列表超过 1 MiB 上限", 503, retryable = true)
                                    }
                                    val raw =
                                        Charsets.UTF_8
                                            .newDecoder()
                                            .decode(ByteBuffer.wrap(source.readByteArray()))
                                            .toString()
                                    StrictJsonReader(raw, skipKeys = cloudSkippedResponseKeys).read()
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> throw error
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw ApiException("云端机器数据格式无效", 502)
                                    is IOException -> throw ApiException("读取云端机器响应失败", 503, retryable = true)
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

private fun invalidCloudData(): Nothing = throw ApiException("无法识别云端机器目录", 502)

private fun JSONObject.cloudId(field: String): String? =
    (opt(field) as? String)?.takeIf { it.isNotBlank() && it.length <= 256 && it == it.trim() && it.none(Char::isISOControl) }

internal fun projectCloudMachines(parsed: Any): CloudMachinesSnapshot {
    if (parsed !is JSONObject || !parsed.has("accounts")) {
        val legacy =
            when (parsed) {
                is JSONArray -> parsed
                is JSONObject -> parsed.optJSONArray("machines") ?: parsed.optJSONArray("items") ?: invalidCloudData()
                else -> invalidCloudData()
            }
        return CloudMachinesSnapshot(supported = true, machines = readCloudMachines(legacy, null))
    }
    val rows = parsed.optJSONArray("accounts") ?: invalidCloudData()
    val groups = mutableListOf<CloudAccountSummary>()
    val machines = mutableListOf<CloudMachineItem>()
    val seen = mutableSetOf<String>()
    var incomplete = false
    for (i in 0 until rows.length()) {
        try {
            val group = rows.optJSONObject(i) ?: invalidCloudData()
            val account = group.optJSONObject("account") ?: invalidCloudData()
            val id = account.cloudId("id") ?: invalidCloudData()
            if (!seen.add(id)) invalidCloudData()
            val label =
                sanitizeFreeTextHostPaths((account.opt("label") as? String).orEmpty())
                    .take(80)
                    .ifBlank { "云账号 ${i + 1}" }
            val notice =
                when {
                    group.opt("state") == "loading" -> "正在读取机器目录"
                    group.opt("state") == "error" -> "机器目录读取失败"
                    group.opt("state") != "ready" -> "目录状态待确认"
                    account.opt("canConnect") != true -> "当前账号无连接权限"
                    !group.isNull("errorCode") -> "登录或权限需要重新核对"
                    else -> null
                }
            val summary = CloudAccountSummary(id, label, notice == null, notice)
            val children = group.optJSONArray("machines") ?: invalidCloudData()
            machines.addAll(readCloudMachines(children, summary))
            groups.add(summary)
        } catch (_: ApiException) {
            incomplete = true
        }
    }
    return CloudMachinesSnapshot(
        supported = true,
        machines = machines,
        accounts = groups,
        error = if (incomplete) "部分云账号的目录格式无法识别" else null,
    )
}

private fun readCloudMachines(
    rows: JSONArray,
    account: CloudAccountSummary?,
): List<CloudMachineItem> =
    buildList {
        val seen = mutableSetOf<String>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: invalidCloudData()
            val id = row.cloudId("id") ?: invalidCloudData()
            if (!seen.add(id)) invalidCloudData()
            if (account != null && row.has("accountId") && row.opt("accountId") != account.id) invalidCloudData()
            val name = sanitizeFreeTextHostPaths((row.opt("name") as? String).orEmpty()).ifBlank { id }.take(120)
            val status = (row.opt("status") as? String)?.trim()?.ifBlank { "unknown" }?.take(40) ?: "unknown"
            val rawUrl = (row.opt("dashboardUrl") as? String) ?: (row.opt("dashboard_url") as? String)
            val server = rawUrl?.let { (parseDashboardServer(it) as? DashboardServerInput.Valid)?.server }
            add(
                CloudMachineItem(
                    id = id,
                    name = name,
                    status = status,
                    asleep = row.opt("asleep") == true || row.opt("isSleeping") == true,
                    dashboardUrl = server?.originKey,
                    isSelf = row.opt("self") == true || row.opt("is_self") == true,
                    account = account,
                    missing = row.opt("missing") == true,
                    disconnected = row.opt("disconnected") == true,
                ),
            )
        }
    }
