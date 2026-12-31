package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.UnknownHostException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import javax.net.ssl.SSLException
import kotlin.math.ceil

/** A bounded duration, never an absolute local clock comparison when the server supplied Date. */
internal fun retryAfterMillis(
    retryAfter: String?,
    date: String?,
    now: Long = System.currentTimeMillis(),
): Long? {
    val raw = retryAfter?.trim()?.takeIf { it.length in 1..64 } ?: return null
    val seconds = raw.takeIf { value -> value.all { it in '0'..'9' } }?.toLongOrNull()
    if (seconds != null) return seconds.coerceAtMost(86_400L) * 1_000L

    fun time(value: String?): Long? {
        if (value == null || value.length !in 1..64) return null
        return try {
            ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
    }
    val until = time(raw) ?: return null
    val since = time(date) ?: now
    if (until <= since) return null
    return (until - since).coerceIn(0L, 86_400_000L)
}

/** Converts a Retry-After header (delay-seconds or HTTP-date relative to Date) into bounded delay-seconds text. */
internal fun dateAdjustedRetryAfterHeader(
    retryAfter: String?,
    date: String?,
    now: Long = System.currentTimeMillis(),
): String? {
    val delayMs = retryAfterMillis(retryAfter, date, now) ?: return null
    return ((delayMs + 999L) / 1_000L).coerceAtMost(86_400L).toString()
}

/** GitHub returns 403 for a depleted anonymous budget as well as for a denied request.
 * Only documented quota headers on that exact service can convert a 403 into a timed wait. */
private fun githubRetryMillis(response: Response): Long? {
    if (response.code != 403 && response.code != 429) return null
    val date = response.header("Date")
    val delay = retryAfterMillis(response.header("Retry-After"), date)
    val depleted = response.header("X-RateLimit-Remaining")?.trim() == "0"
    if (response.code == 403 && !depleted && delay == null) return null
    val reset = response.header("X-RateLimit-Reset")?.trim()?.toLongOrNull()
    val origin =
        date?.let {
            runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond() }.getOrNull()
        } ?: (System.currentTimeMillis() / 1_000)
    val until =
        if (depleted && reset != null && reset > origin && reset <= 253_402_300_799L) {
            (reset - origin).coerceAtMost(86_400L) * 1_000L
        } else {
            null
        }
    return maxOf(delay ?: 0L, until ?: 0L).takeIf { it > 0 } ?: 60_000L
}

internal fun cloudWaitStatus(code: Int): Boolean = code in 400..599 && code != 401 && code != 403 && code != 407

internal fun ServiceObservation.httpFailure(response: Response) {
    val retry =
        if (response.code == 429 || response.code == 503 || (service == ServiceId.HERMES_REST_CLOUD && cloudWaitStatus(response.code))) {
            retryAfterMillis(response.header("Retry-After"), response.header("Date"))
        } else {
            null
        }
    failure(httpIssue(response.code), retry)
}

internal fun httpIssue(code: Int): ServiceIssue =
    when (code) {
        401, 407 -> ServiceIssue.AUTHENTICATION
        403 -> ServiceIssue.PERMISSION
        408, 504 -> ServiceIssue.TIMEOUT
        405, 410, 501 -> ServiceIssue.UNSUPPORTED
        429 -> ServiceIssue.RATE_LIMITED
        in 500..599 -> ServiceIssue.SERVER
        in 400..499 -> ServiceIssue.REJECTED
        else -> ServiceIssue.INVALID_RESPONSE
    }

private val rpcAuthReasons =
    setOf("unauthorized", "unauthenticated", "auth_required", "token_expired", "session_expired")
private val rpcPermissionReasons =
    setOf("permission_denied", "profile_mismatch", "profile_not_found")
private val rpcRateLimitReasons =
    setOf("rate_limited", "rate_limit", "too_many_requests")
private val rpcUnsupportedReasons =
    setOf("unknown_method", "method_not_found", "unsupported_control")
private val rpcTimeoutReasons =
    setOf("timeout", "gateway_timeout")
private val rpcServerReasons =
    setOf(
        "runtime_draining",
        "storage_unavailable",
        "profile_unavailable",
        "service_unavailable",
        "runtime_coordination_required",
        "internal_error",
        "overloaded",
    )

/** Classify only real RPC auth/permission/rate-limit/unsupported/timeout/server faults, never business rejections. */
internal fun rpcTransportIssue(failure: NativeGatewayRpcException): ServiceIssue? =
    when {
        failure.reason in rpcAuthReasons || failure.code in setOf(401, 4401) -> ServiceIssue.AUTHENTICATION
        failure.reason in rpcPermissionReasons || failure.code in setOf(403, 4003) -> ServiceIssue.PERMISSION
        failure.reason in rpcRateLimitReasons || failure.code in setOf(429, 4429) -> ServiceIssue.RATE_LIMITED
        failure.reason in rpcUnsupportedReasons || failure.code == -32601 -> ServiceIssue.UNSUPPORTED
        failure.reason in rpcTimeoutReasons || failure.code in setOf(408, 504) -> ServiceIssue.TIMEOUT
        failure.reason in rpcServerReasons || failure.code in setOf(500, 502, 503, 5001, -32603) -> ServiceIssue.SERVER
        else -> null
    }

internal fun rpcRetryAfterMillis(
    data: JSONObject?,
    issue: ServiceIssue?,
    now: Long = System.currentTimeMillis(),
): Long? {
    if (data == null || (issue != ServiceIssue.RATE_LIMITED && issue != ServiceIssue.SERVER)) return null
    val ms = (data.opt("retry_after_ms") as? Number)?.toDouble()
    if (ms != null && ms.isFinite() && ms > 0.0) {
        return ceil(ms).toLong().coerceIn(1L, 86_400_000L)
    }
    val raw = data.opt("retry_after_seconds") ?: data.opt("retry_after") ?: return null
    return when (raw) {
        is Number ->
            raw.toDouble().takeIf { it.isFinite() && it > 0.0 }?.let {
                ceil(it * 1_000.0).toLong().coerceIn(1L, 86_400_000L)
            }
        is String -> retryAfterMillis(raw, null, now)
        else -> null
    }
}

/** Do not classify cancellation, local guards, business exceptions or arbitrary private error text. */
internal fun transportIssue(
    failure: Throwable,
    opened: Boolean = false,
): ServiceIssue? =
    when (failure) {
        is CancellationException,
        is NativeWriteGuardAbortedException,
        is AuthRefreshBackoffIOException,
        is ServiceReadDeferred,
        is DeferredServiceReadIOException,
        is RpcActionDeferred,
        -> null
        is UnknownHostException -> ServiceIssue.DNS
        is SSLException -> ServiceIssue.TLS
        is InterruptedIOException -> ServiceIssue.TIMEOUT
        is ConnectException, is NoRouteToHostException -> ServiceIssue.CONNECTION
        is SocketException -> if (opened) ServiceIssue.INTERRUPTED else ServiceIssue.CONNECTION
        is EOFException, is ProtocolException -> if (opened) ServiceIssue.INTERRUPTED else ServiceIssue.INVALID_RESPONSE
        is GatewayGrantExpired, is RenewedAuthenticationRejectedException -> ServiceIssue.AUTHENTICATION
        is NativeGatewayRpcException -> rpcTransportIssue(failure)
        is ApiException -> failure.httpCode.takeIf { it in 400..599 }?.let(::httpIssue)
        else -> null
    }

internal fun ServiceObservation.socketFailed(
    error: Throwable,
    response: Response?,
    opened: Boolean,
) {
    if (response != null && response.code != 101) {
        httpFailure(response)
    } else {
        failure(transportIssue(error, opened) ?: if (opened) ServiceIssue.INTERRUPTED else ServiceIssue.CONNECTION)
    }
}

/** Wraps a local ServiceReadDeferred across OkHttp's IOException-only Interceptor boundary. */
internal class DeferredServiceReadIOException(
    val deferred: ServiceReadDeferred,
) : IOException(deferred.message, deferred)

/** Wraps an AuthRefreshBackoffException across OkHttp's Interceptor boundary without masquerading as a write-guard abort. */
internal class AuthRefreshBackoffIOException(
    val backoff: AuthRefreshBackoffException,
) : IOException(backoff.message, backoff)

/**
 * Business-boundary exception for login refresh 429/503 cooldowns.
 * Subclasses ApiException so screen/cache catch blocks treat it as a known transient pause
 * (never auth-revoked 401, never maybeAccepted=true).
 */
internal class AuthRefreshBackoffApiException(
    val backoff: AuthRefreshBackoffException,
) : ApiException(
        message = backoff.message?.takeIf(String::isNotBlank) ?: "Hermes 暂时无法续期登录，请稍后重试",
        httpCode = backoff.httpCode,
        retryable = true,
        maybeAccepted = false,
    ) {
    val retryAfterMs: Long?
        get() = backoff.retryAfterMs
}

internal fun AuthRefreshBackoffIOException.toApiException(): AuthRefreshBackoffApiException = AuthRefreshBackoffApiException(backoff)

internal class RenewedAuthenticationRejectedException : IOException("服务器未接受续期后的登录，请重新登录。")

internal class GatewayGrantExpired : IOException("gateway grant expired")

/**
 * Called before the auth interceptor. Inspect only the logical endpoint, never the rewritten URL,
 * credentials, request content, exception text or generic query parameters. The profile selector
 * partitions otherwise identical paths in memory and is immediately converted to an opaque scope.
 */
internal fun ServiceAvailability.observeHermes(
    chain: Interceptor.Chain,
    origin: HttpUrl,
): Response {
    val request = chain.request()
    val url = request.url
    if (url.resolve("/") != origin || request.header("Upgrade").equals("websocket", ignoreCase = true)) {
        return chain.proceed(request)
    }
    if (url.encodedPath == "/auth/native/refresh" || url.encodedPath == "/auth/native/token") {
        val auth = rest("/api" + url.encodedPath, request.method)
        return observeTransport(chain, auth)
    }
    if (!url.encodedPath.startsWith("/api/")) return chain.proceed(request)
    return observeTransport(chain, requestTarget(request))
}

/** A request builder can supply opaque resource identity before serializing a private body. */
internal fun Request.Builder.forServiceObject(vararg ids: String?): Request.Builder = tag(ServiceScope::class.java, ServiceScope.of(*ids))

private val cloudAccountRoute = Regex("/api/cloud/agents(?:/[^/]+/(?:start|connect|token))?")

// Only the explicit install account guard on the wire identifies a Cloud account. Never infer it from userId.
internal fun cloudAccountScope(account: String?): ServiceScope? = account?.trim()?.takeIf(String::isNotEmpty)?.let { ServiceScope.of(it) }

internal fun ServiceAvailability.requestTarget(request: Request): ServiceTarget {
    request.tag(ServiceTarget::class.java)?.takeIf { it.path == instancePath }?.let { return it }
    val url = request.url
    val route = url.encodedPath
    val resource =
        request.tag(ServiceScope::class.java) ?: when {
            cloudAccountRoute.matches(route) -> cloudAccountScope(url.queryParameter("account"))
            route == "/api/files" || route.startsWith("/api/files/") || route.startsWith("/api/fs/") ->
                url.queryParameter("path")?.let { ServiceScope.of(it, url.queryParameter("session_id")) }
            else -> null
        }
    return rest(route, request.method, url.queryParameter("profile"), resource)
}

/** Consume and close a bounded body on the OkHttp dispatcher. Leaving the page cancels the wire call. */
internal suspend fun <T> Call.awaitResponse(
    onFailure: (IOException) -> Throwable = { it },
    onGuardAborted: (NativeWriteGuardAbortedException) -> Throwable = { it.originalCause },
    parse: (Response) -> T,
): T =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(
            object : Callback {
                override fun onFailure(
                    call: Call,
                    e: IOException,
                ) {
                    if (!continuation.isActive) return
                    val failure =
                        when (e) {
                            is NativeWriteGuardAbortedException -> onGuardAborted(e)
                            is DeferredServiceReadIOException -> e.deferred
                            is AuthRefreshBackoffIOException -> onFailure(e.backoff)
                            else -> onFailure(e)
                        }
                    continuation.resumeWith(Result.failure(failure))
                }

                override fun onResponse(
                    call: Call,
                    response: Response,
                ) {
                    if (!continuation.isActive) {
                        response.close()
                        return
                    }
                    continuation.resumeWith(runCatching { response.use(parse) })
                }
            },
        )
    }

/** Execute a call synchronously while unwrapping deferred/backoff wrappers to their original exceptions. */
internal fun Call.executeUnwrappingDeferred(): Response =
    try {
        execute()
    } catch (wrapped: DeferredServiceReadIOException) {
        throw wrapped.deferred
    } catch (wrapped: AuthRefreshBackoffIOException) {
        throw wrapped.backoff
    }

/** Consume and close a bounded body on the OkHttp dispatcher. Leaving the page cancels the wire call. */
internal suspend fun <T> Call.consumeRead(parse: (Response) -> T): T = awaitResponse(parse = parse)

/** Decorate a dedicated client only, never an arbitrary redirecting client serving multiple providers. */
internal fun OkHttpClient.observing(
    services: ServiceAvailability,
    target: ServiceTarget,
): OkHttpClient {
    require(target.path == ServicePath.PHONE || target.path == ServicePath.LOOPBACK)
    return newBuilder()
        .addInterceptor { chain -> services.observeTransport(chain, target) }
        .build()
}

private fun ServiceAvailability.observeTransport(
    chain: Interceptor.Chain,
    target: ServiceTarget,
): Response {
    val attempt = begin(target)
    val call = chain.call()
    val response =
        try {
            chain.proceed(chain.request())
        } catch (error: IOException) {
            if (!call.isCanceled()) {
                val issue = transportIssue(error)
                if (issue != null) attempt.failure(issue) else attempt.abandon()
            } else {
                attempt.abandon()
            }
            throw error
        }
    if (call.isCanceled() || response.networkResponse == null) {
        attempt.abandon()
        return response
    }
    // An asset redirect is neither a successful download nor a failure. Its owner validates
    // every Location and the eventual response before exposing the bytes to the installer.
    if (response.isRedirect && target.service == ServiceId.GITHUB_RELEASE_ASSET) return response
    if (!response.isSuccessful) {
        val wait = if (target.service == ServiceId.GITHUB_RELEASE_API) githubRetryMillis(response) else null
        if (wait == null) attempt.httpFailure(response) else attempt.failure(ServiceIssue.RATE_LIMITED, wait)
        return response
    }
    attempt.success()
    val body = response.body
    if (body.contentLength() == 0L) return response
    val monitored =
        object : ResponseBody() {
            private val source =
                object : ForwardingSource(body.source()) {
                    override fun read(
                        sink: Buffer,
                        byteCount: Long,
                    ): Long =
                        try {
                            super.read(sink, byteCount)
                        } catch (error: IOException) {
                            if (!call.isCanceled()) attempt.failure(transportIssue(error, opened = true) ?: ServiceIssue.INTERRUPTED)
                            throw error
                        }
                }.buffer()

            override fun contentType() = body.contentType()

            override fun contentLength() = body.contentLength()

            override fun source() = source
        }
    return response.newBuilder().body(monitored).build()
}
