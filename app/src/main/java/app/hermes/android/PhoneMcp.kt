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
import java.math.BigInteger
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

internal class PhoneMcpTargetChangedException(
    message: String,
) : ApiException(message, retryable = false, maybeAccepted = false)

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
    private val pendingReconcile = ConcurrentHashMap.newKeySet<String>()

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

    private fun isCompleteServerList(payload: JSONObject): Boolean {
        if (payload.optBoolean("truncated") ||
            payload.optBoolean("partial") ||
            payload.optBoolean("restricted") ||
            payload.optBoolean("filtered") ||
            payload.optBoolean("has_more") ||
            (payload.has("complete") && payload.opt("complete") != true)
        ) {
            return false
        }
        if (payload.has("next_cursor") && !payload.isNull("next_cursor")) {
            val cursor = payload.opt("next_cursor")
            if (cursor !is String || cursor.isNotBlank()) return false
        }
        val entries = payload.optJSONArray("servers") ?: return false
        if (payload.has("total") && !payload.isNull("total")) {
            val exactTotal =
                when (val total = payload.opt("total")) {
                    is Int -> total.toLong()
                    is Long -> total
                    is Short -> total.toLong()
                    is Byte -> total.toLong()
                    is BigInteger -> if (total.bitLength() <= 63) total.toLong() else return false
                    else -> return false
                }
            if (exactTotal < 0L || exactTotal != entries.length().toLong()) return false
        }
        val seenRawNames = HashSet<String>(entries.length())
        for (index in 0 until entries.length()) {
            val entry = entries.optJSONObject(index) ?: return false
            val rawName = entry.opt("name") as? String
            if (rawName.isNullOrBlank() || !seenRawNames.add(rawName)) return false
        }
        return true
    }

    private fun rawServerNames(payload: JSONObject): Set<String> {
        val entries = payload.optJSONArray("servers") ?: return emptySet()
        return buildSet {
            for (index in 0 until entries.length()) {
                (entries.optJSONObject(index)?.opt("name") as? String)
                    ?.takeIf(String::isNotBlank)
                    ?.let(::add)
            }
        }
    }

    private suspend fun reconcilePendingHosts(
        payload: JSONObject,
        parsed: List<PhoneServer>,
    ) {
        if (pendingReconcile.isEmpty() || !isCompleteServerList(payload)) return
        if (parsed.distinctBy { it.name }.size != parsed.size) return
        val byName = parsed.associateBy { it.name }
        val rawNames = rawServerNames(payload)
        val beforeHostWrite = hostWriteGuard()
        for (name in pendingReconcile.toList()) {
            val live = byName[name]
            val targetHost =
                when {
                    live != null -> if (live.enabled) live.host else null
                    name !in rawNames -> null
                    else -> continue
                }
            try {
                ensureAllowed()
                updateHost(name, targetHost, beforeHostWrite)
                pendingReconcile.remove(name)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure.isBotPermissionDenied()) throw failure
            }
        }
    }

    private suspend fun requireLiveServer(
        server: PhoneServer,
        requireEnabled: Boolean = false,
        changedMessage: String = "目标 MCP 服务已变化，已取消操作，请刷新核对",
    ): PhoneServer {
        if (server.endpointFingerprint.isBlank()) {
            throw PhoneMcpTargetChangedException("缺少目标 MCP 端点指纹，请刷新列表后再操作")
        }
        ensureAllowed()
        val matches = parsePhoneServers(request("GET", "")).filter { it.name == server.name }
        val live = matches.singleOrNull()
        if (live == null ||
            live.host != server.host ||
            live.endpointFingerprint != server.endpointFingerprint ||
            (requireEnabled && !live.enabled)
        ) {
            throw PhoneMcpTargetChangedException(changedMessage)
        }
        return live
    }

    suspend fun list() =
        io {
            val payload = request("GET", "")
            val parsed = parsePhoneServers(payload)
            reconcilePendingHosts(payload, parsed)
            parsed
        }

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
            pendingReconcile.remove(name)
        } catch (cancelled: CancellationException) {
            if (!postStarted || postWireAborted.get()) {
                runCatching { updateHost(name, null, {}) }
            } else {
                pendingReconcile.add(name)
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
            if (activeIdentity() == null || !permitted()) {
                pendingReconcile.add(name)
                throw failure
            }
            // A response can be lost after a successful save. Require exact endpoint fingerprint match.
            val savedPayload =
                try {
                    request("GET", "")
                } catch (cancelled: CancellationException) {
                    pendingReconcile.add(name)
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            val savedList = savedPayload?.let { runCatching { parsePhoneServers(it) }.getOrNull() }
            val savedEntry =
                savedList
                    ?.filter { it.name == name }
                    ?.singleOrNull()
                    ?.takeIf { it.host == target.host && it.endpointFingerprint == targetFingerprint }
            when {
                savedEntry != null -> {
                    if (!savedEntry.enabled) {
                        try {
                            updateHost(name, null, hostWriteGuard())
                            pendingReconcile.remove(name)
                        } catch (cancelled: CancellationException) {
                            pendingReconcile.add(name)
                            throw cancelled
                        } catch (_: Exception) {
                            pendingReconcile.add(name)
                        }
                    } else {
                        pendingReconcile.remove(name)
                    }
                }
                savedPayload != null && isCompleteServerList(savedPayload) && savedList != null -> {
                    if (name !in rawServerNames(savedPayload)) {
                        try {
                            updateHost(name, null, {})
                        } catch (cancelled: CancellationException) {
                            pendingReconcile.add(name)
                            throw cancelled
                        } catch (_: Exception) {
                            pendingReconcile.add(name)
                        }
                    } else {
                        pendingReconcile.add(name)
                    }
                    throw failure
                }
                else -> {
                    pendingReconcile.add(name)
                    throw failure
                }
            }
        }
    }

    suspend fun toggle(
        server: PhoneServer,
        enabled: Boolean,
    ) = applyChange {
        require(nativeProfileName.matches(server.name))
        val live = requireLiveServer(server)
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
            } else if (putStarted && !putWireAborted.get()) {
                pendingReconcile.add(server.name)
            }
            throw cancelled
        } catch (failure: Exception) {
            val preSendAbort =
                !putStarted ||
                    putWireAborted.get() ||
                    failure.isBotPermissionDenied() ||
                    (failure is ApiException && !failure.maybeAccepted)
            if (enabled && !live.enabled && preSendAbort) {
                runCatching { updateHost(server.name, null, {}) }
            } else if (!preSendAbort && putStarted && !putWireAborted.get()) {
                pendingReconcile.add(server.name)
            }
            throw failure
        }
        if (!enabled) {
            try {
                ensureAllowed()
                updateHost(server.name, null, beforeHostWrite)
                pendingReconcile.remove(server.name)
            } catch (err: Throwable) {
                pendingReconcile.add(server.name)
                throw err
            }
        } else {
            pendingReconcile.remove(server.name)
        }
    }

    suspend fun remove(server: PhoneServer) =
        applyChange {
            require(nativeProfileName.matches(server.name))
            requireLiveServer(server, changedMessage = "目标 MCP 服务已变化，已取消旧删除操作，请刷新核对")
            ensureAllowed()
            var deleteStarted = false
            val deleteWireAborted = AtomicBoolean(false)
            try {
                deleteStarted = true
                check(
                    request(
                        method = "DELETE",
                        route = "/${server.name}",
                        onWireGuardAbort = { deleteWireAborted.set(true) },
                    ).optBoolean("ok"),
                )
            } catch (cancelled: CancellationException) {
                if (deleteStarted && !deleteWireAborted.get()) pendingReconcile.add(server.name)
                throw cancelled
            } catch (failure: Exception) {
                val preSendAbort =
                    !deleteStarted ||
                        deleteWireAborted.get() ||
                        failure.isBotPermissionDenied() ||
                        (failure is ApiException && !failure.maybeAccepted)
                if (!preSendAbort && deleteStarted && !deleteWireAborted.get()) {
                    pendingReconcile.add(server.name)
                }
                throw failure
            }
            try {
                ensureAllowed()
                updateHost(server.name, null, hostWriteGuard())
                pendingReconcile.remove(server.name)
            } catch (err: Throwable) {
                pendingReconcile.add(server.name)
                throw err
            }
        }

    suspend fun tools(server: PhoneServer): List<String> =
        io {
            require(server.enabled && nativeProfileName.matches(server.name))
            val live =
                requireLiveServer(
                    server,
                    requireEnabled = true,
                    changedMessage = "目标 MCP 服务已变化或已停用，已取消读取，请刷新核对",
                )
            ensureAllowed()
            updateHost(live.name, live.host, hostWriteGuard())
            ensureAllowed()
            val reply = request("POST", "/${live.name}/test?refresh=true", JSONObject())
            check(reply.optBoolean("ok"))
            val rows = reply.optJSONArray("tools") ?: JSONArray()
            List(rows.length()) { i -> rows.optJSONObject(i)?.optString("name") ?: rows.optString(i) }
                .filter { it.length in 1..128 && it.none(Char::isISOControl) }
        }
}
