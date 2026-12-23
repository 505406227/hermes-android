package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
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

/**
 * One account's transient server list. State is updated on the controller scope's main dispatcher.
 * Forgetting an origin cancels its jobs and retires their authority before removing visible values.
 */
internal class ServerDiscoveryReads(
    private val scope: CoroutineScope,
    private val home: String,
    private val authorized: (Int) -> Boolean,
    private val nativeGeneration: () -> Long,
    private val readHealth: suspend (DashboardServer) -> ServerHealthSnapshot,
    private val readCloud: suspend (Boolean, () -> Unit) -> CloudMachinesSnapshot,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val services: (() -> ServiceAvailability)? = null,
) {
    private enum class Source { Health, Login, Cloud }

    private data class Key(
        val origin: String,
        val source: Source,
    )

    private data class Owner(
        val auth: Int,
        val generation: Long,
    )

    private var owner: Owner? = null
    private var healthEpoch: Long? = null
    private val healthTargets = mutableMapOf<String, ServiceTarget>()
    private val inFlight = mutableMapOf<Key, Job>()
    private val finished = mutableMapOf<Key, Long>()
    val health = mutableStateMapOf<String, ServerHealthSnapshot>()
    val healthChecks = mutableStateMapOf<String, ServerCheck>()
    val loginChecks = mutableStateMapOf<String, ServerCheck>()
    val providers = mutableStateMapOf<String, List<DashboardAuthProviderOption>>()
    val loginErrors = mutableStateMapOf<String, String>()
    var cloud by mutableStateOf(CloudMachinesSnapshot())
        private set
    var cloudChecked by mutableStateOf(false)
        private set

    private fun <T> read(
        key: Key,
        auth: Int,
        force: Boolean,
        valid: () -> Boolean = { true },
        start: () -> Unit,
        fetch: suspend (() -> Unit) -> T,
        publish: (Result<T>) -> Unit,
    ) {
        if (!authorized(auth)) return
        val captured = Owner(auth, nativeGeneration())
        if (owner != captured) {
            clear()
            owner = captured
        }
        if (!valid() || key in inFlight) return
        if (!force && finished[key]?.let { now() - it in 0L until 60_000L } == true) return
        val observer = if (key.source == Source.Health) services?.invoke() else null
        val epoch = observer?.routeEpoch
        val task =
            scope.launch(start = CoroutineStart.LAZY) {
                val job = currentCoroutineContext().job

                fun current() = job.isActive && authorized(auth) && captured.generation == nativeGeneration()

                fun guard() {
                    if (!current()) throw CancellationException("登录状态已变化")
                }
                try {
                    if (!current() || !valid()) {
                        if (inFlight[key] === job) {
                            if (!current()) clear() else forget(key.origin)
                        }
                        return@launch
                    }
                    val result: Result<T> =
                        try {
                            Result.success(fetch(::guard))
                        } catch (cancelled: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            Result.failure(cancelled)
                        } catch (error: Exception) {
                            Result.failure(error)
                        }
                    if (inFlight[key] !== job) return@launch
                    if (!current()) {
                        clear()
                    } else if (observer != null && (observer !== services?.invoke() || epoch != observer.routeEpoch)) {
                        if (health[key.origin]?.state == ServerHealthState.CHECKING) health.remove(key.origin)
                        healthChecks.remove(key.origin)
                    } else if (!valid()) {
                        forget(key.origin)
                    } else {
                        finished[key] = now()
                        publish(result)
                    }
                } finally {
                    if (inFlight[key] === job) {
                        inFlight.remove(key)
                        when (key.source) {
                            Source.Health ->
                                if (healthChecks[key.origin]?.checking == true) {
                                    healthChecks.remove(key.origin)
                                    if (health[key.origin]?.state == ServerHealthState.CHECKING) health.remove(key.origin)
                                }
                            Source.Login -> if (loginChecks[key.origin]?.checking == true) loginChecks.remove(key.origin)
                            Source.Cloud -> Unit
                        }
                    }
                }
            }
        if (task.isCancelled) return
        inFlight[key] = task
        start()
        task.start()
    }

    /** A fresh authenticated chat may be running a different service version at the same origin. */
    fun reconnect(
        server: DashboardServer,
        auth: Int,
    ) {
        if (!authorized(auth)) return
        val id = server.originKey
        val key = Key(id, Source.Health)
        inFlight.remove(key)?.cancel()
        finished.remove(key)
        val observer = services?.invoke()
        val target = ServiceTarget.health(server)
        // The old version cannot authorize features on a new connection, even during backoff.
        health.remove(id)
        healthChecks.remove(id)
        if (observer != null && observer.shouldCheck(target, manual = true)) observer.forget(target)
        health(listOf(server), auth, force = true)
    }

    fun health(
        servers: List<DashboardServer>,
        auth: Int,
        force: Boolean,
    ) {
        if (!authorized(auth)) return
        val captured = Owner(auth, nativeGeneration())
        if (owner != captured) {
            clear()
            owner = captured
        }
        val observer = services?.invoke()
        if (observer != null && healthEpoch != observer.routeEpoch) {
            healthEpoch = observer.routeEpoch
            healthChecks.clear()
            inFlight.keys.filter { it.source == Source.Health }.forEach { inFlight.remove(it)?.cancel() }
            finished.keys.removeAll { it.source == Source.Health }
            health.keys.filter { health[it]?.state == ServerHealthState.CHECKING }.forEach { health.remove(it) }
        }
        for (server in servers.distinctBy { it.originKey }) {
            val id = server.originKey
            if (Key(id, Source.Health) in inFlight) continue
            val target = ServiceTarget.health(server)
            if (observer != null) {
                val previous = observer.state(target)
                val missing = id !in health && previous.status == ServiceStatus.AVAILABLE
                healthTargets[id] = target
                if (!observer.shouldCheck(target, manual = force || missing)) {
                    if (health[id]?.state == ServerHealthState.CHECKING) health.remove(id)
                    healthChecks[id] = ServerCheck(issue = previous.issue, retryAtMs = previous.retryAtMs)
                    continue
                }
            }
            read(
                Key(id, Source.Health),
                auth,
                force,
                start = {
                    healthChecks[id] = ServerCheck(checking = true)
                    if (id !in health) health[id] = ServerHealthSnapshot(id, ServerHealthState.CHECKING)
                },
                fetch = { readHealth(server) },
            ) { result ->
                val sample = result.getOrNull()?.takeIf { it.originKey == id }
                val state = observer?.state(target)
                healthChecks[id] =
                    if (sample != null) {
                        ServerCheck()
                    } else {
                        ServerCheck(
                            issue = state?.issue ?: result.exceptionOrNull()?.let { transportIssue(it) } ?: ServiceIssue.INVALID_RESPONSE,
                            retryAtMs = state?.retryAtMs,
                        )
                    }
                if (sample != null) {
                    health[id] = sample.copy(checkedAt = System.currentTimeMillis())
                } else if (result.httpCode() in revokedCodes) {
                    health.remove(id)
                } else if (health[id]?.state == ServerHealthState.CHECKING) {
                    health[id] = ServerHealthSnapshot(id, ServerHealthState.UNREACHABLE)
                }
            }
        }
    }

    fun login(
        server: DashboardServer,
        auth: Int,
        force: Boolean,
        valid: () -> Boolean,
        fetch: suspend () -> List<DashboardAuthProviderOption>,
    ) {
        val id = server.originKey
        read(
            Key(id, Source.Login),
            auth,
            force,
            valid,
            start = {
                loginChecks[id] = ServerCheck(checking = true)
                if (loginErrors.remove(id) != null && providers[id].isNullOrEmpty()) providers.remove(id)
            },
            fetch = { fetch() },
        ) { result ->
            val rows = result.getOrNull()
            if (rows != null) {
                loginChecks[id] = ServerCheck()
                providers[id] = rows
            } else {
                val code = result.httpCode()
                val failure = result.exceptionOrNull()
                val issue =
                    when {
                        failure is NativeSignInException && failure.issue != null -> failure.issue
                        code in 400..599 -> httpIssue(code)
                        else -> failure?.let { transportIssue(it) } ?: ServiceIssue.INVALID_RESPONSE
                    }
                loginChecks[id] = ServerCheck(issue = issue, retryAtMs = (failure as? NativeSignInException)?.retryAtMs)
                if (code in revokedCodes || providers[id].isNullOrEmpty()) {
                    providers[id] = emptyList()
                    loginErrors[id] =
                        when (code) {
                            401, 403 -> "当前服务器不允许登录"
                            404, 405, 501 -> "此服务器不支持手机登录"
                            else -> connectionProblem(issue)
                        }
                }
            }
        }
    }

    fun cloud(
        refresh: Boolean,
        auth: Int,
        force: Boolean,
        unauthorized: (Int) -> Unit,
    ) {
        read(
            Key(home, Source.Cloud),
            auth,
            force || refresh,
            start = { cloud = cloud.copy(loading = true, error = null) },
            fetch = { check -> readCloud(refresh, check) },
        ) { result ->
            cloudChecked = true
            val code = result.httpCode()
            cloud = result.getOrNull() ?: when (code) {
                401, 404, 405, 501 -> CloudMachinesSnapshot()
                403 -> CloudMachinesSnapshot(supported = true, error = "当前账号无权查看云主机")
                else -> cloud.copy(supported = true, loading = false, error = "暂时无法读取云主机")
            }
            if (code == 401) unauthorized(auth)
        }
    }

    fun forget(origin: String) {
        healthTargets.remove(origin)?.let { services?.invoke()?.forget(it) }
        for (source in Source.entries) {
            val key = Key(origin, source)
            finished.remove(key)
            inFlight.remove(key)?.cancel()
        }
        health.remove(origin)
        healthChecks.remove(origin)
        loginChecks.remove(origin)
        providers.remove(origin)
        loginErrors.remove(origin)
        if (origin == home) {
            cloud = CloudMachinesSnapshot()
            cloudChecked = false
        }
    }

    fun clear() {
        val old = inFlight.values.toList()
        inFlight.clear()
        old.forEach { it.cancel() }
        finished.clear()
        healthTargets.clear()
        owner = null
        health.clear()
        healthChecks.clear()
        loginChecks.clear()
        providers.clear()
        loginErrors.clear()
        cloud = CloudMachinesSnapshot()
        cloudChecked = false
    }

    private fun Result<*>.httpCode() =
        when (val error = exceptionOrNull()) {
            is ApiException -> error.httpCode
            is NativeSignInException -> error.httpCode
            else -> 0
        }

    private companion object {
        val revokedCodes = setOf(401, 403, 404, 405, 501)
    }
}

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
    observation: ServiceObservation? = null,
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
    val statusJson =
        suspendCancellableCoroutine<JSONObject> { continuation ->
            val call = probeClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        if (continuation.isActive) observation?.failure(transportIssue(e) ?: ServiceIssue.CONNECTION)
                        continuation.resumeWith(Result.failure(e))
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val parsed =
                            runCatching {
                                response.use {
                                    if (it.code != 200) throw ApiException("暂时无法检查连接", it.code)
                                    val source = it.body.source()
                                    if (it.body.contentLength() > MAX_STATUS_HTTP_BYTES || source.request(MAX_STATUS_HTTP_BYTES + 1)) {
                                        throw ApiException("暂时无法检查连接", 502)
                                    }
                                    val raw =
                                        Charsets.UTF_8
                                            .newDecoder()
                                            .decode(ByteBuffer.wrap(source.readByteArray()))
                                            .toString()
                                    StrictJsonReader(raw, skipKeys = statusSkippedResponseKeys).read() as? JSONObject
                                        ?: throw ApiException("暂时无法检查连接", 502)
                                }
                            }
                        if (continuation.isActive && parsed.isFailure) {
                            if (response.code != 200) {
                                observation?.httpFailure(response)
                            } else {
                                val error = parsed.exceptionOrNull()
                                val issue = if (error is IOException) transportIssue(error, opened = true) else null
                                observation?.failure(issue ?: ServiceIssue.INVALID_RESPONSE)
                            }
                        }
                        continuation.resumeWith(parsed)
                    }
                },
            )
        }
    val latencyMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
    val sample = projectServerHealth(server.originKey, statusJson, latencyMs)
    when (sample.state) {
        ServerHealthState.HEALTHY -> observation?.success()
        ServerHealthState.GATEWAY_STOPPED -> observation?.partial(ServiceIssue.GATEWAY_STOPPED)
        ServerHealthState.DEGRADED -> observation?.partial(ServiceIssue.SERVER)
        ServerHealthState.UNREACHABLE -> observation?.failure(ServiceIssue.SERVER)
        else -> observation?.unknown()
    }
    return sample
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
    val stopped = gatewayState in setOf("stopped", "offline", "down", "inactive") || overall == "gateway_stopped"
    val state =
        when {
            gatewayRunning == false -> ServerHealthState.GATEWAY_STOPPED
            stopped && gatewayRunning == true -> ServerHealthState.DEGRADED
            stopped -> ServerHealthState.GATEWAY_STOPPED
            overall == "degraded" || gatewayState in setOf("degraded", "error") -> ServerHealthState.DEGRADED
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

internal const val HERMES_CLOUD_MANAGED_REASON = "cloud-managed"

private val hermesCloudHostSuffixes =
    listOf(
        ".agents.nousresearch.com",
        ".agents.staging-nousresearch.com",
    )

/**
 * Mirrors upstream `apps/shared/src/hermes-cloud.ts::isHermesCloudUrl`.
 * Cloud-managed hosts update via container image replacement, never via `hermes update`.
 */
internal fun isHermesCloudUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    val parsed = (parseDashboardServer(url.trim()) as? DashboardServerInput.Valid)?.server ?: return false
    val host = parsed.origin.host.lowercase()
    return hermesCloudHostSuffixes.any { suffix -> host.endsWith(suffix) }
}

internal val cloudAgentIdPattern = Regex("^[A-Za-z0-9._-]{1,128}$")

internal fun validateCloudAgentId(agentId: String): String {
    val trimmed = agentId.trim()
    require(cloudAgentIdPattern.matches(trimmed) && trimmed != "." && trimmed != "..") {
        "云端代理标识无效"
    }
    return trimmed
}

/**
 * Hermes Cloud & Saved Gateways client (upstream `v1.0.8` `hermes_cli/web_routers/cloud.py`
 * and `gateway_connections*.py`):
 * - Cloud discovery: `GET /api/cloud/machines`, `POST /api/cloud/machines/refresh`, `GET /api/cloud/agents`
 * - Explicit user-initiated Cloud lifecycle: `POST /api/cloud/agents/{id}/start`, `/connect`, `/token`
 * - Saved Gateways CRUD bridge: [savedGateways] -> `/api/gateway-connections/{path}`
 *
 * Secret redaction: discovery payloads strip all credential keys via [StrictJsonReader].
 * Only explicit [mintCloudAgentToken] reads the scoped short-lived pass into a redacted-`toString()` wrapper.
 */
internal class MultiServerAndCloudClient(
    private val origin: HttpUrl,
    private val authenticatedClient: OkHttpClient,
) {
    init {
        require(origin.isHttps && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val machinesEndpoint = requireNotNull(origin.resolve("/api/cloud/machines"))
    private val refreshEndpoint = requireNotNull(origin.resolve("/api/cloud/machines/refresh"))
    private val agentsEndpoint = requireNotNull(origin.resolve("/api/cloud/agents"))
    private val http =
        authenticatedClient
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

    fun savedGateways(probeTransport: OkHttpClient = authenticatedClient): GatewayConnectionClient =
        GatewayConnectionClient(origin, authenticatedClient, probeTransport)

    suspend fun fetchCloudMachines(
        refresh: Boolean = false,
        beforeSend: () -> Unit = {},
    ): CloudMachinesSnapshot = fetchCloudMachines(refresh = refresh, accountId = null, beforeSend = beforeSend)

    suspend fun fetchCloudMachines(
        refresh: Boolean,
        accountId: String?,
        beforeSend: () -> Unit = {},
    ): CloudMachinesSnapshot {
        val url = if (refresh) refreshEndpoint else machinesEndpoint
        val method = if (refresh) "POST" else "GET"
        val payload =
            if (refresh && !accountId.isNullOrBlank()) {
                JSONObject().put("accountId", accountId.trim()).toString()
            } else if (refresh) {
                "{}"
            } else {
                null
            }
        return projectCloudMachines(executeStrictJson(url, method, payload, cloudSkippedResponseKeys, beforeSend))
    }

    suspend fun fetchCloudAgents(
        org: String? = null,
        account: String? = null,
        beforeSend: () -> Unit = {},
    ): CloudAgentsSnapshot {
        val url =
            agentsEndpoint
                .newBuilder()
                .apply {
                    org?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("org", it) }
                    account?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("account", it) }
                }.build()
        return projectCloudAgents(executeStrictJson(url, "GET", null, cloudSkippedResponseKeys, beforeSend))
    }

    suspend fun startCloudAgent(
        agentId: String,
        account: String? = null,
        beforeSend: () -> Unit = {},
    ): CloudAgentActionResult {
        val safeId = validateCloudAgentId(agentId)
        val url = cloudAgentEndpoint(safeId, "start", account)
        val parsed = executeStrictJson(url, "POST", "{}", cloudSkippedResponseKeys, beforeSend)
        return projectCloudAgentAction(safeId, parsed)
    }

    suspend fun connectCloudAgent(
        agentId: String,
        account: String? = null,
        beforeSend: () -> Unit = {},
    ): CloudAgentConnectResult {
        val safeId = validateCloudAgentId(agentId)
        val url = cloudAgentEndpoint(safeId, "connect", account)
        val parsed = executeStrictJson(url, "POST", "{}", cloudSkippedResponseKeys, beforeSend)
        return projectCloudAgentConnect(safeId, parsed)
    }

    /**
     * Explicit user-initiated short-lived machine access pass (`POST /api/cloud/agents/{id}/token`).
     * The returned [CloudAgentTokenResult] never includes raw token material in [CloudAgentTokenResult.toString].
     */
    suspend fun mintCloudAgentToken(
        agentId: String,
        account: String? = null,
        actorType: String? = null,
        beforeSend: () -> Unit = {},
    ): CloudAgentTokenResult {
        val safeId = validateCloudAgentId(agentId)
        val url = cloudAgentEndpoint(safeId, "token", account)
        val payload =
            JSONObject()
                .apply {
                    actorType?.trim()?.takeIf { it.isNotEmpty() }?.let { put("actorType", it) }
                }.toString()
        val parsed = executeStrictJson(url, "POST", payload, tokenResponseSkippedKeys, beforeSend)
        return projectCloudAgentToken(safeId, parsed)
    }

    private fun cloudAgentEndpoint(
        safeId: String,
        action: String,
        account: String?,
    ): HttpUrl =
        origin
            .newBuilder()
            .addPathSegments("api/cloud/agents")
            .addPathSegment(safeId)
            .addPathSegment(action)
            .apply {
                account?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("account", it) }
            }.build()

    private suspend fun executeStrictJson(
        url: HttpUrl,
        method: String,
        jsonBody: String?,
        skipKeys: Set<String>,
        beforeSend: () -> Unit,
    ): Any {
        val write = method != "GET"
        val body =
            if (write) {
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
                                    StrictJsonReader(raw, skipKeys = skipKeys).read()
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

    private companion object {
        val tokenResponseSkippedKeys: Set<String> =
            setOf(
                "refresh_token",
                "api_key",
                "ssh_key",
                "private_key",
                "secret",
                "password",
                "credentials",
            )
    }
}

private fun invalidCloudData(): Nothing = throw ApiException("无法识别云端机器目录", 502)

private fun JSONObject.cloudId(field: String): String? =
    (opt(field) as? String)?.takeIf { it.isNotBlank() && it.length <= 256 && it == it.trim() && it.none(Char::isISOControl) }

internal fun projectCloudMachines(parsed: Any): CloudMachinesSnapshot {
    if (parsed is JSONObject && ((parsed.has("ok") && parsed.opt("ok") != true) || !parsed.isNull("error"))) invalidCloudData()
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
