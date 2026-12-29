package app.hermes.android

import android.content.Context
import app.hermes.android.gateway.PublicLinks
import app.hermes.android.gateway.ToolHosts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal data class PhoneServer(
    val name: String,
    val host: String,
    val enabled: Boolean,
    val endpointFingerprint: String = "",
)

internal fun dateAdjustedRetryAfterHeader(
    retryAfter: String?,
    date: String?,
    now: Long = System.currentTimeMillis(),
): String? {
    val delayMs = retryAfterMillis(retryAfter, date, now) ?: return null
    return ((delayMs + 999L) / 1_000L).coerceAtMost(86_400L).toString()
}

internal fun phoneServerEndpointFingerprint(address: HttpUrl): String {
    val query = address.encodedQuery?.let { "?$it" }.orEmpty()
    return phoneTextDigest("${address.scheme}://${address.host}:${address.port}${address.encodedPath}$query")
}

internal fun parsePhoneServers(payload: JSONObject): List<PhoneServer> {
    val entries = payload.getJSONArray("servers")
    return buildList {
        for (index in 0 until entries.length()) {
            val entry = entries.getJSONObject(index)
            if (entry.optString("source") != "config" || entry.optString("transport") != "http") continue
            val name = entry.optString("name")
            if (!nativeProfileName.matches(name)) continue
            val address = PublicLinks.url(entry.optString("url")) ?: continue
            add(PhoneServer(name, address.host, entry.optBoolean("enabled", true), phoneServerEndpointFingerprint(address)))
        }
    }
}

/** Only the phone's own ticketed connection can edit its default profile. */
internal class PhoneMcp internal constructor(
    private val httpClient: OkHttpClient,
    private val activeIdentity: () -> NativeAccountIdentity?,
    private val updateHost: (String, String?, () -> Unit) -> Unit,
    private val refreshTools: suspend () -> Unit,
    private val permitted: () -> Boolean = { true },
) {
    constructor(
        context: Context,
        api: Api,
        permitted: () -> Boolean = { true },
    ) : this(
        httpClient = requireNotNull(api.phone).client,
        activeIdentity = { requireNotNull(api.phone).identity },
        updateHost = { name, host, beforeWrite -> ToolHosts(context.applicationContext).update(name, host, beforeWrite) },
        refreshTools = { api.nativeGateway.refreshPhoneTools() },
        permitted = permitted,
    )

    private val lock = Mutex()
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()

    fun cancelAll() {
        activeCalls.forEach { runCatching { it.cancel() } }
    }

    private suspend fun ensureAllowed() {
        currentCoroutineContext().ensureActive()
        if (activeIdentity() == null || !permitted()) throw ApiException("无权查看 MCP 服务", 403)
    }

    private suspend fun request(
        method: String,
        route: String,
        data: JSONObject? = null,
        onWireGuardAbort: (() -> Unit)? = null,
    ): JSONObject {
        ensureAllowed()
        val callerContext = currentCoroutineContext()
        val endpoint = checkNotNull(phoneOrigin.resolve("/api/mcp/servers$route"))
        val isWrite = method != "GET"
        val body =
            if (isWrite) {
                val bytes = data?.toString()?.encodeToByteArray() ?: byteArrayOf()
                OneShotRequestBody(bytes, "application/json".toMediaType())
            } else {
                null
            }
        val wireAborted = AtomicBoolean(false)
        val requestBuilder = Request.Builder().url(endpoint).method(method, body)
        if (isWrite) {
            requestBuilder.tag(
                NativeWriteGuard::class.java,
                NativeWriteGuard {
                    try {
                        callerContext.ensureActive()
                        if (activeIdentity() == null || !permitted()) throw ApiException("无权查看 MCP 服务", 403)
                    } catch (cancelled: CancellationException) {
                        wireAborted.set(true)
                        onWireGuardAbort?.invoke()
                        throw cancelled
                    } catch (denied: ApiException) {
                        wireAborted.set(true)
                        onWireGuardAbort?.invoke()
                        throw denied
                    }
                },
            )
        }
        val call = httpClient.newCall(requestBuilder.build())
        activeCalls.add(call)
        return try {
            call.awaitResponse { response ->
                if (response.code == 401 || response.code == 403) throw ApiException("无权查看 MCP 服务", response.code)
                if (response.code == 409) throw ApiException("MCP 服务名称或配置冲突", 409, maybeAccepted = false)
                val uncertainWrite =
                    isWrite &&
                        (
                            response.code in 200..299 ||
                                response.code == 408 ||
                                (response.code in 500..599 && response.code != 501)
                        )
                if (!response.isSuccessful) {
                    val retryAfter =
                        if (response.code == 429 || response.code == 503) {
                            dateAdjustedRetryAfterHeader(response.header("Retry-After"), response.header("Date"))
                        } else {
                            null
                        }
                    throw ApiException(
                        httpMessage(response.code),
                        httpCode = response.code,
                        retryable = response.code == 429 || (!isWrite && response.code in 500..599 && response.code != 501),
                        maybeAccepted = uncertainWrite,
                        retryAfterHeader = retryAfter,
                    )
                }
                try {
                    val source = response.body.source()
                    if (response.body.contentLength() > 4_194_304L || source.request(4_194_305L)) {
                        throw ApiException(
                            "MCP 服务响应超过 4 MiB 上限",
                            httpCode = 503,
                            retryable = !isWrite,
                            maybeAccepted = isWrite,
                        )
                    }
                    val raw =
                        Charsets.UTF_8
                            .newDecoder()
                            .decode(ByteBuffer.wrap(source.readByteArray()))
                            .toString()
                    JSONObject(raw)
                } catch (err: ApiException) {
                    throw err
                } catch (_: CharacterCodingException) {
                    throw ApiException(
                        "MCP 服务响应编码无效",
                        httpCode = 502,
                        retryable = !isWrite,
                        maybeAccepted = isWrite,
                    )
                } catch (_: JSONException) {
                    throw ApiException(
                        "MCP 服务响应格式无效",
                        httpCode = 502,
                        retryable = !isWrite,
                        maybeAccepted = isWrite,
                    )
                } catch (_: IOException) {
                    throw ApiException(
                        "读取 MCP 服务响应失败",
                        httpCode = 503,
                        retryable = !isWrite,
                        maybeAccepted = isWrite,
                    )
                }
            }
        } finally {
            activeCalls.remove(call)
            if (wireAborted.get()) onWireGuardAbort?.invoke()
        }
    }

    private suspend fun <T> io(work: suspend () -> T): T =
        withContext(Dispatchers.IO) {
            lock.withLock {
                ensureAllowed()
                work()
            }
        }

    // The save is authoritative. If the current connection is lost, Hermes reconciles
    // the saved configuration on the next attach. Do not replay a successful POST.
    private suspend fun applyChange(work: suspend () -> Unit) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                ensureAllowed()
                work()
                ensureAllowed()
                try {
                    refreshTools()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            }
        }

    private suspend fun hostWriteGuard(): () -> Unit {
        val callerContext = currentCoroutineContext()
        return {
            callerContext.ensureActive()
            if (activeIdentity() == null || !permitted()) throw ApiException("无权查看 MCP 服务", 403)
        }
    }

    suspend fun list() = io { parsePhoneServers(request("GET", "")) }

    suspend fun add(
        name: String,
        address: String,
        secret: String,
    ) = applyChange {
        require(nativeProfileName.matches(name))
        val target = requireNotNull(PublicLinks.url(address))
        require(target.query == null && secret.length <= 2048 && secret.none(Char::isISOControl))
        ensureAllowed()
        val existing = parsePhoneServers(request("GET", ""))
        require(existing.none { it.name == name })
        ensureAllowed()
        val targetFingerprint = phoneServerEndpointFingerprint(target)
        val beforeHostWrite = hostWriteGuard()
        updateHost(name, target.host, beforeHostWrite)
        val data = JSONObject().put("name", name).put("url", target.toString())
        if (secret.isBlank()) data.put("auth", "none") else data.put("auth", "header").put("bearer_token", secret)
        var postStarted = false
        val postWireAborted = AtomicBoolean(false)
        try {
            ensureAllowed()
            postStarted = true
            check(
                request(
                    method = "POST",
                    route = "",
                    data = data,
                    onWireGuardAbort = { postWireAborted.set(true) },
                ).optString("name") == name,
            )
        } catch (cancelled: CancellationException) {
            if (!postStarted || postWireAborted.get()) {
                runCatching { updateHost(name, null, {}) }
            }
            throw cancelled
        } catch (failure: Exception) {
            if (!postStarted ||
                postWireAborted.get() ||
                failure.isBotPermissionDenied() ||
                (failure is ApiException && failure.httpCode in setOf(401, 403, 409) && !failure.maybeAccepted)
            ) {
                runCatching { updateHost(name, null, {}) }
                throw failure
            }
            if (activeIdentity() == null || !permitted()) throw failure
            // A response can be lost after a successful save. Require exact endpoint fingerprint match.
            val saved =
                runCatching {
                    parsePhoneServers(request("GET", "")).any {
                        it.name == name && it.host == target.host && it.endpointFingerprint == targetFingerprint
                    }
                }
            if (saved.getOrNull() == false) runCatching { updateHost(name, null, {}) }
            if (saved.getOrNull() != true) throw failure
        }
    }

    suspend fun toggle(
        server: PhoneServer,
        enabled: Boolean,
    ) = applyChange {
        require(nativeProfileName.matches(server.name))
        if (server.endpointFingerprint.isBlank()) {
            throw ApiException("缺少目标 MCP 端点指纹，请刷新列表后再操作", retryable = false, maybeAccepted = false)
        }
        ensureAllowed()
        val live = parsePhoneServers(request("GET", "")).firstOrNull { it.name == server.name }
        if (live == null || live.host != server.host || live.endpointFingerprint != server.endpointFingerprint) {
            throw ApiException("目标 MCP 服务已变化，已取消操作，请刷新核对", retryable = false, maybeAccepted = false)
        }
        ensureAllowed()
        val beforeHostWrite = hostWriteGuard()
        // Always restore ToolHosts mapping on enable (even when live.host == server.host after a prior disable).
        if (enabled) updateHost(server.name, server.host, beforeHostWrite)
        var putStarted = false
        val putWireAborted = AtomicBoolean(false)
        try {
            ensureAllowed()
            putStarted = true
            val reply =
                request(
                    method = "PUT",
                    route = "/${server.name}/enabled",
                    data = JSONObject().put("enabled", enabled),
                    onWireGuardAbort = { putWireAborted.set(true) },
                )
            check(reply.optBoolean("ok"))
        } catch (cancelled: CancellationException) {
            if (enabled && !live.enabled && (!putStarted || putWireAborted.get())) {
                runCatching { updateHost(server.name, null, {}) }
            }
            throw cancelled
        } catch (failure: Exception) {
            val shouldRollback =
                enabled &&
                    !live.enabled &&
                    (
                        !putStarted ||
                            putWireAborted.get() ||
                            failure.isBotPermissionDenied() ||
                            (failure is ApiException && !failure.maybeAccepted)
                    )
            if (shouldRollback) {
                runCatching { updateHost(server.name, null, {}) }
            }
            throw failure
        }
        if (!enabled) {
            ensureAllowed()
            updateHost(server.name, null, beforeHostWrite)
        }
    }

    suspend fun remove(server: PhoneServer) =
        applyChange {
            require(nativeProfileName.matches(server.name))
            if (server.endpointFingerprint.isBlank()) {
                throw ApiException("缺少目标 MCP 端点指纹，请刷新列表后再操作", retryable = false, maybeAccepted = false)
            }
            ensureAllowed()
            val live = parsePhoneServers(request("GET", "")).firstOrNull { it.name == server.name }
            if (live == null ||
                live.host != server.host ||
                live.endpointFingerprint != server.endpointFingerprint
            ) {
                throw ApiException("目标 MCP 服务已变化，已取消旧删除操作，请刷新核对", retryable = false, maybeAccepted = false)
            }
            ensureAllowed()
            check(request("DELETE", "/${server.name}").optBoolean("ok"))
            ensureAllowed()
            updateHost(server.name, null, hostWriteGuard())
        }

    suspend fun tools(server: PhoneServer): List<String> =
        io {
            require(server.enabled && nativeProfileName.matches(server.name))
            ensureAllowed()
            updateHost(server.name, server.host, hostWriteGuard())
            ensureAllowed()
            val reply = request("POST", "/${server.name}/test?refresh=true", JSONObject())
            check(reply.optBoolean("ok"))
            val rows = reply.optJSONArray("tools") ?: JSONArray()
            List(rows.length()) { i -> rows.optJSONObject(i)?.optString("name") ?: rows.optString(i) }
                .filter { it.length in 1..128 && it.none(Char::isISOControl) }
        }
}
