package app.hermes.android

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.net.Proxy
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean

private class NativeWriteAttempt {
    val sent = AtomicBoolean()
}

internal class NativeWriteGuard(
    val verify: () -> Unit,
)

internal class NativeWriteGuardAbortedException(
    val originalCause: Throwable,
) : IOException(originalCause.message ?: "请求已在发送前取消", originalCause)

internal fun verifyNativeWriteGuard(request: Request) {
    val guard = request.tag(NativeWriteGuard::class.java) ?: return
    try {
        guard.verify()
    } catch (alreadyWrapped: NativeWriteGuardAbortedException) {
        throw alreadyWrapped
    } catch (error: Throwable) {
        throw NativeWriteGuardAbortedException(error)
    }
}

internal fun companionTermuxTransport(base: OkHttpClient): OkHttpClient =
    base
        .newBuilder()
        .proxy(Proxy.NO_PROXY)
        .proxyAuthenticator(Authenticator.NONE)
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

internal class StaleTermuxAuthException : CancellationException("Companion Termux login superseded")

internal class HermesNativeAuth private constructor(
    internal val origin: HttpUrl,
    transport: OkHttpClient,
    private val store: NativeCredentialStore,
    private val elapsedMs: () -> Long,
    private val routes: StateFlow<NetworkEnvironment>,
    private val termuxEndpoint: TermuxEndpointValidation.Accepted?,
    private val canPersistCredentials: () -> Boolean = { true },
) {
    internal constructor(
        origin: HttpUrl,
        transport: OkHttpClient,
        store: NativeCredentialStore,
        elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
        routes: StateFlow<NetworkEnvironment> = DeviceNetwork.state,
    ) : this(
        origin = origin,
        transport = transport,
        store = store,
        elapsedMs = elapsedMs,
        routes = routes,
        termuxEndpoint = null,
    )

    init {
        if (termuxEndpoint == null) {
            require(
                origin.isHttps &&
                    origin.username.isEmpty() &&
                    origin.password.isEmpty() &&
                    origin == origin.resolve("/"),
            )
        } else {
            require(termuxEndpoint.requiresEndpointAuth && termuxEndpoint.origin == origin)
        }
    }

    internal fun matchesCompanionTermux(endpoint: TermuxEndpointValidation.Accepted): Boolean =
        termuxEndpoint != null && termuxEndpoint.origin == endpoint.origin && origin == endpoint.origin

    @Volatile
    var services = servicesForOrigin()
        private set

    private val protocol =
        HermesLoginProtocol(
            origin,
            transport.newBuilder().addInterceptor { chain -> services.observeHermes(chain, origin) }.build(),
        )
    private val lock = Any()
    private var generation = 0L
    private var active = true

    @Volatile private var current = store.read()

    internal val hasActiveCredentialsSnapshot: Boolean
        get() {
            val saved = current ?: return false
            return saved.refreshToken.isNotEmpty() || saved.expiresAtSeconds > System.currentTimeMillis() / 1000
        }
    val upgradeOwner = current?.takeIf { it.beforeProviderIsolation }?.account
    private var login: Job? = null
    private var rotating: CompletableFuture<NativeCredentials?>? = null
    private var refreshBlockedUntilMs: Long? = null
    private var refreshBlockedCode: Int? = null
    private var refreshBlockedEpoch: Long? = null
    private var refreshServerBlockedUntilMs: Long? = null
    private var refreshServerBlockedCode: Int? = null
    private var refreshBackoffFailures: Int = 0

    // An open response body or upgraded socket outlives its interceptor. Keep its call
    // revocable for as long as the transport still owns it, without retaining completed calls.
    private val pending = Collections.newSetFromMap(WeakHashMap<Call, Boolean>())
    private val gateways = Collections.newSetFromMap(WeakHashMap<NativeGateway, Boolean>())

    val account: NativeAccountIdentity?
        get() {
            var staleCalls = emptyList<Call>()
            return try {
                synchronized(lock) { activeCredentials { staleCalls = it }?.account }
            } finally {
                staleCalls.forEach(Call::cancel)
            }
        }
    val userId: String? get() = account?.userId
    val provider: String? get() = account?.provider

    fun hasSession(): Boolean = userId != null

    suspend fun fetchAuthProviders(): List<DashboardAuthProviderOption> = protocol.fetchAuthProviders()

    fun register(gateway: NativeGateway) {
        synchronized(lock) { gateways.add(gateway) }
    }

    private fun activeCredentials(onCleared: (List<Call>) -> Unit = {}): NativeCredentials? {
        val saved = current ?: return null
        if (saved.refreshToken.isEmpty() && saved.expiresAtSeconds <= System.currentTimeMillis() / 1000) {
            clearCredentials(onCleared)
        }
        return current
    }

    private fun servicesForOrigin() =
        ServiceAvailability(
            loopback = termuxEndpoint != null || DashboardServer(origin).networkPath == ServicePath.LOOPBACK,
            routes = routes,
            elapsed = elapsedMs,
        )

    private fun resetServices() {
        services.retire()
        if (active) services = servicesForOrigin()
    }

    private fun clearRefreshBackoffLocked() {
        refreshBlockedUntilMs = null
        refreshBlockedCode = null
        refreshBlockedEpoch = null
        refreshServerBlockedUntilMs = null
        refreshServerBlockedCode = null
        refreshBackoffFailures = 0
    }

    /** Caller holds lock and must cancel the captured calls only after releasing lock. */
    private fun clearCredentials(onCleared: (List<Call>) -> Unit) {
        current = null
        onCleared(nextGeneration())
        store.write(null)
    }

    suspend fun signIn(browser: LoginBrowser): Unit =
        coroutineScope {
            val job = currentCoroutineContext().job
            val previous =
                synchronized(lock) {
                    if (!active) throw CancellationException("已切换服务器")
                    login.also { login = job }
                }
            previous?.cancel()
            try {
                val credentials = protocol.signIn(browser)
                withContext(Dispatchers.IO) {
                    val staleCalls =
                        synchronized(lock) {
                            if (!active || !job.isActive || login !== job) throw CancellationException()
                            if (!canPersistCredentials()) throw StaleTermuxAuthException()
                            store.write(credentials)
                            current = credentials
                            nextGeneration()
                        }
                    staleCalls.forEach(Call::cancel)
                }
            } finally {
                synchronized(lock) { if (login === job) login = null }
            }
        }

    suspend fun signInWithPassword(
        provider: String,
        username: String,
        password: CharArray,
    ): Unit =
        coroutineScope {
            val job = currentCoroutineContext().job
            val previous =
                synchronized(lock) {
                    if (!active) {
                        password.fill('\u0000')
                        throw CancellationException("已切换服务器")
                    }
                    login.also { login = job }
                }
            previous?.cancel()
            try {
                val credentials = protocol.signInWithPassword(provider, username, password)
                withContext(Dispatchers.IO) {
                    val staleCalls =
                        synchronized(lock) {
                            if (!active || !job.isActive || login !== job) throw CancellationException()
                            if (!canPersistCredentials()) throw StaleTermuxAuthException()
                            store.write(credentials)
                            current = credentials
                            nextGeneration()
                        }
                    staleCalls.forEach(Call::cancel)
                }
            } finally {
                password.fill('\u0000')
                synchronized(lock) { if (login === job) login = null }
            }
        }

    fun cancelLogin() {
        val attempt = synchronized(lock) { login.also { login = null } }
        attempt?.cancel()
    }

    /** The old client stays disabled even when this same origin is selected again. */
    fun deactivate() = end(clearSlot = false)

    fun clear() {
        end(clearSlot = true)
    }

    fun clearAndCapture(): NativeCredentials? = end(clearSlot = true)

    suspend fun revokeOnServer(credentials: NativeCredentials): Boolean = protocol.logout(credentials)

    private fun end(clearSlot: Boolean): NativeCredentials? {
        var attempt: Job? = null
        var calls = emptyList<Call>()
        var previous: NativeCredentials? = null
        try {
            synchronized(lock) {
                if (!active) return null
                previous = current
                attempt = login
                login = null
                current = null
                if (!clearSlot) active = false
                calls = nextGeneration()
                if (clearSlot) store.write(null)
            }
        } finally {
            attempt?.cancel()
            calls.forEach(Call::cancel)
            if (!clearSlot && termuxEndpoint == null) {
                synchronized(instances) {
                    instances.remove(origin, this)
                }
            }
        }
        return previous
    }

    /** Caller holds lock. Old operations may finish, but cannot restore or replace a newer session. */
    private fun nextGeneration(): List<Call> {
        generation++
        rotating?.completeExceptionally(IOException("登录状态已更改"))
        rotating = null
        clearRefreshBackoffLocked()
        gateways.forEach(NativeGateway::invalidateAuthentication)
        resetServices()
        return pending.toList().also { pending.clear() }
    }

    fun authenticated(client: OkHttpClient): OkHttpClient =
        client
            .newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .addInterceptor { chain -> services.observeHermes(chain, origin) }
            .addInterceptor(::intercept)
            .addNetworkInterceptor { chain ->
                verifyNativeWriteGuard(chain.request())
                val attempt = chain.request().tag(NativeWriteAttempt::class.java)
                if (attempt != null && !attempt.sent.compareAndSet(false, true)) throw IOException("写入请求已发送，请核对结果")
                chain.proceed(chain.request())
            }.build()

    private fun intercept(chain: Interceptor.Chain): Response =
        try {
            interceptInternal(chain)
        } catch (deferred: ServiceReadDeferred) {
            throw DeferredServiceReadIOException(deferred)
        } catch (backoff: AuthRefreshBackoffException) {
            throw AuthRefreshBackoffIOException(backoff)
        } catch (wrapped: AuthRefreshBackoffIOException) {
            throw wrapped
        } catch (api: ApiException) {
            // OkHttp async enqueue() rethrows non-IOException from interceptors to UncaughtExceptionHandler.
            throw NativeWriteGuardAbortedException(api)
        }

    private fun interceptInternal(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.header("Upgrade")?.equals("websocket", ignoreCase = true) == true) {
            throw IOException("原生聊天升级需要单次票据")
        }
        val url = request.url
        if (url.scheme != origin.scheme ||
            url.host != origin.host ||
            url.port != origin.port ||
            url.username.isNotEmpty() ||
            url.password.isNotEmpty()
        ) {
            throw IOException("登录请求的服务地址不匹配")
        }
        val call = chain.call()
        var staleCalls = emptyList<Call>()
        val session =
            try {
                synchronized(lock) {
                    val credentials = activeCredentials { staleCalls = it } ?: return@synchronized null
                    pending.add(call)
                    generation to credentials
                }
            } finally {
                staleCalls.filter { it !== call }.forEach(Call::cancel)
            }
        if (session == null) return unauthorized(request)
        val (expected, initial) = session
        val token =
            if (initial.refreshToken.isNotEmpty() && initial.expiresAtSeconds <= System.currentTimeMillis() / 1000 + 30) {
                rotate(expected, initial, call) ?: return unauthorized(request)
            } else {
                initial
            }
        send(chain, expected, token)?.let { return it }
        val renewed = rotate(expected, token, call) ?: return unauthorized(request)
        if (request.method !in setOf("GET", "HEAD") || request.header("Upgrade") != null) {
            throw IOException("登录已续期，请重试刚才的操作")
        }
        return send(chain, expected, renewed) ?: throw RenewedAuthenticationRejectedException()
    }

    /** A rejected renewable token returns null so the caller can try one rotation. */
    private fun send(
        chain: Interceptor.Chain,
        expected: Long,
        token: NativeCredentials,
    ): Response? {
        val currentCall = chain.call()
        var preSendStaleCalls = emptyList<Call>()
        val stillSignedIn =
            try {
                synchronized(lock) {
                    requireGeneration(expected)
                    activeCredentials { preSendStaleCalls = it } != null
                }
            } finally {
                preSendStaleCalls.filter { it !== currentCall }.forEach(Call::cancel)
            }
        if (!stillSignedIn) return unauthorized(chain.request())
        verifyNativeWriteGuard(chain.request())
        val authenticated =
            chain
                .request()
                .newBuilder()
                .header("Authorization", "Bearer ${token.accessToken}")
                .apply { if (chain.request().method !in setOf("GET", "HEAD")) tag(NativeWriteAttempt::class.java, NativeWriteAttempt()) }
                .build()
        val response = chain.proceed(authenticated)
        var staleCalls = emptyList<Call>()
        return try {
            synchronized(lock) {
                if (generation != expected || current == null) {
                    response.close()
                    throw IOException("登录状态已更改")
                }
                if (response.code != 401) return response
                response.close()
                if (token.refreshToken.isNotEmpty()) return null
                if (current === token) clearCredentials { staleCalls = it }
                unauthorized(chain.request())
            }
        } finally {
            staleCalls.filter { it !== currentCall }.forEach(Call::cancel)
        }
    }

    /** All HTTP/stream/WS clients sharing this origin coalesce a rotating refresh, including its failure. */
    private fun rotate(
        expected: Long,
        rejected: NativeCredentials,
        callerCall: Call? = null,
    ): NativeCredentials? {
        val flight = CompletableFuture<NativeCredentials?>()
        var attemptEpoch = 0L
        val existing =
            synchronized(lock) {
                requireGeneration(expected)
                if (current !== rejected) return current
                val inFlight = rotating
                if (inFlight != null) {
                    inFlight
                } else {
                    val refreshTarget = services.rest("/api/auth/native/refresh", "POST")
                    val currentEpoch = services.epochFor(refreshTarget)
                    attemptEpoch = currentEpoch
                    val nowMs = elapsedMs()
                    if (refreshBlockedEpoch != null && refreshBlockedEpoch != currentEpoch && refreshBlockedCode == 503) {
                        // Reset local 503 fallback backoff on routeEpoch change; keep explicit server Retry-After intact.
                        val serverUntil = refreshServerBlockedUntilMs?.takeIf { nowMs < it }
                        refreshBackoffFailures = 0
                        refreshBlockedEpoch = if (serverUntil != null) currentEpoch else null
                        refreshBlockedUntilMs = serverUntil
                        refreshBlockedCode = if (serverUntil != null) refreshServerBlockedCode else null
                        if (serverUntil == null) {
                            refreshServerBlockedUntilMs = null
                            refreshServerBlockedCode = null
                        }
                    }
                    val blockedUntil = refreshBlockedUntilMs
                    if (blockedUntil != null && nowMs < blockedUntil) {
                        throw AuthRefreshBackoffException(
                            httpCode = refreshBlockedCode ?: 429,
                            retryAfterMs = (blockedUntil - nowMs).coerceAtLeast(1L),
                            message = "Hermes 暂时无法续期登录，请稍后重试",
                        )
                    }
                    val serviceState = services.state(refreshTarget)
                    val serviceWait = services.remainingRetryAfterMs(refreshTarget)
                    if (serviceWait != null && serviceWait > 0L) {
                        when {
                            serviceState.issue == ServiceIssue.RATE_LIMITED ->
                                throw AuthRefreshBackoffException(
                                    httpCode = 429,
                                    retryAfterMs = serviceWait,
                                    message = "Hermes 暂时无法续期登录，请稍后重试",
                                )
                            serviceState.issue == ServiceIssue.SERVER && services.isServerDelayed(refreshTarget) ->
                                throw AuthRefreshBackoffException(
                                    httpCode = 503,
                                    retryAfterMs = serviceWait,
                                    message = "Hermes 暂时无法续期登录，请稍后重试",
                                )
                            else ->
                                throw DeferredServiceReadIOException(
                                    ServiceReadDeferred(serviceState.issue ?: ServiceIssue.CONNECTION, serviceState.retryAtMs),
                                )
                        }
                    }
                    rotating = flight
                    null
                }
            }
        if (existing != null) return existing.awaitRefresh()
        val call = protocol.refreshCall(rejected)
        try {
            synchronized(lock) {
                requireGeneration(expected)
                pending.add(call)
            }
            val renewed =
                protocol
                    .refresh(call, expectedProvider = rejected.provider, fallbackLoginId = rejected.loginId)
                    ?.takeIf { it.userId == rejected.userId && it.provider == rejected.provider }
            var staleCalls = emptyList<Call>()
            try {
                synchronized(lock) {
                    requireGeneration(expected)
                    if (current !== rejected) throw IOException("登录状态已更改")
                    clearRefreshBackoffLocked()
                    if (renewed == null) {
                        if (rotating === flight) rotating = null
                        flight.complete(null)
                        clearCredentials { staleCalls = it }
                    } else {
                        store.write(renewed)
                        current = renewed
                        flight.complete(renewed)
                    }
                }
            } finally {
                staleCalls.filter { it !== callerCall }.forEach(Call::cancel)
            }
            return renewed
        } catch (e: Exception) {
            if (e is AuthRefreshBackoffException) {
                synchronized(lock) {
                    if (generation == expected) {
                        val nowMs = elapsedMs()
                        val priorEpoch = refreshBlockedEpoch
                        if (priorEpoch != null && priorEpoch != attemptEpoch && refreshBlockedCode == 503) {
                            val serverUntil = refreshServerBlockedUntilMs?.takeIf { nowMs < it }
                            refreshBackoffFailures = 0
                            refreshBlockedUntilMs = serverUntil
                            refreshBlockedCode = if (serverUntil != null) refreshServerBlockedCode else null
                            if (serverUntil == null) {
                                refreshServerBlockedUntilMs = null
                                refreshServerBlockedCode = null
                            }
                        }
                        refreshBackoffFailures = (refreshBackoffFailures + 1).coerceAtMost(6)
                        val fallbackBackoff = (3_000L shl (refreshBackoffFailures - 1)).coerceAtMost(60_000L)
                        val serverWaitMs = e.retryAfterMs?.takeIf { it > 0L }?.coerceAtMost(86_400_000L)
                        if (serverWaitMs != null) {
                            val serverUntil = nowMs + serverWaitMs
                            refreshServerBlockedUntilMs = refreshServerBlockedUntilMs?.let { maxOf(it, serverUntil) } ?: serverUntil
                            refreshServerBlockedCode = e.httpCode
                        }
                        val waitMs = maxOf(serverWaitMs ?: 0L, fallbackBackoff)
                        val nextUntil = nowMs + waitMs
                        refreshBlockedUntilMs = refreshBlockedUntilMs?.let { maxOf(it, nextUntil) } ?: nextUntil
                        refreshBlockedCode =
                            when {
                                refreshServerBlockedUntilMs != null && refreshServerBlockedUntilMs == refreshBlockedUntilMs ->
                                    refreshServerBlockedCode ?: e.httpCode
                                else -> e.httpCode
                            }
                        refreshBlockedEpoch = attemptEpoch
                    }
                }
            }
            flight.completeExceptionally(e)
            throw e
        } finally {
            synchronized(lock) {
                if (rotating === flight) rotating = null
                pending.remove(call)
            }
        }
    }

    private fun CompletableFuture<NativeCredentials?>.awaitRefresh(): NativeCredentials? =
        try {
            get()
        } catch (e: ExecutionException) {
            when (val cause = e.cause) {
                is DeferredServiceReadIOException -> throw cause
                is AuthRefreshBackoffIOException -> throw cause
                is ServiceReadDeferred -> throw DeferredServiceReadIOException(cause)
                is AuthRefreshBackoffException -> throw AuthRefreshBackoffIOException(cause)
                is ApiException -> throw cause
                is IOException -> throw cause
                else -> throw IOException("登录续期失败")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("登录续期已中断")
        }

    private fun requireGeneration(expected: Long) {
        if (generation != expected) throw IOException("登录状态已更改")
    }

    private fun unauthorized(request: Request): Response =
        Response
            .Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(401)
            .message("Unauthorized")
            .body("".toResponseBody())
            .build()

    companion object {
        private val instances = mutableMapOf<HttpUrl, HermesNativeAuth>()

        // Foreground, reminder jobs and reopened activities use the same rotating refresh token.
        fun forContext(
            ctx: Context,
            origin: HttpUrl,
            transport: OkHttpClient,
        ): HermesNativeAuth =
            synchronized(instances) {
                val existing = instances[origin]
                if (existing != null && synchronized(existing.lock) { existing.active }) {
                    existing
                } else {
                    HermesNativeAuth(origin, transport, KeystoreNativeCredentialStore(ctx.applicationContext, origin.toString()))
                        .also { instances[origin] = it }
                }
            }

        /**
         * Scoped factory for a user-managed Companion Termux loopback Hermes Gateway.
         *
         * Only accepts a validated [TermuxEndpointValidation.Accepted] origin; standard
         * [HermesNativeAuth] constructors remain strictly HTTPS-only. Always constructs an
         * isolated, non-shared instance so probes and failed re-logins can never deactivate a
         * live session. Enforces `Proxy.NO_PROXY`, `CookieJar.NO_COOKIES`, no redirects, and
         * Keystore credentials isolated to the Termux preference file and bound to
         * [endpoint].origin. Zero `RUN_COMMAND` usage.
         */
        fun forCompanionTermux(
            ctx: Context,
            endpoint: TermuxEndpointValidation.Accepted,
            transport: OkHttpClient = Api.defaultBaseTransport,
            canPersistCredentials: () -> Boolean = { true },
        ): HermesNativeAuth {
            val origin = endpoint.origin
            val sanitized = companionTermuxTransport(transport)
            val store =
                KeystoreNativeCredentialStore(
                    context = ctx.applicationContext,
                    origin = origin.toString(),
                    prefsName = TERMUX_COMPANION_CREDENTIAL_PREFS,
                )
            return HermesNativeAuth(
                origin = origin,
                transport = sanitized,
                store = store,
                elapsedMs = { System.nanoTime() / 1_000_000L },
                routes = DeviceNetwork.state,
                termuxEndpoint = endpoint,
                canPersistCredentials = canPersistCredentials,
            )
        }

        internal fun forCompanionTermux(
            endpoint: TermuxEndpointValidation.Accepted,
            transport: OkHttpClient,
            store: NativeCredentialStore,
            elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
            routes: StateFlow<NetworkEnvironment> = DeviceNetwork.state,
            canPersistCredentials: () -> Boolean = { true },
        ): HermesNativeAuth =
            HermesNativeAuth(
                origin = endpoint.origin,
                transport = companionTermuxTransport(transport),
                store = store,
                elapsedMs = elapsedMs,
                routes = routes,
                termuxEndpoint = endpoint,
                canPersistCredentials = canPersistCredentials,
            )
    }
}
