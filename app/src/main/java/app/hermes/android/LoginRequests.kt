package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

internal const val HTTPS_LOGIN_REQUIRED = "登录需要 HTTPS。请使用服务器的 HTTPS 地址。"

internal fun connectionProblem(issue: ServiceIssue?): String =
    when (issue) {
        ServiceIssue.AUTHENTICATION -> "服务器要求验证身份。请检查登录方式。"
        ServiceIssue.PERMISSION -> "服务器拒绝访问。请联系管理员。"
        ServiceIssue.UNSUPPORTED -> "服务器不支持此项。请检查地址。"
        ServiceIssue.REJECTED -> "服务器未接受请求。请检查地址。"
        ServiceIssue.INVALID_RESPONSE -> "无法识别服务器回复。请检查地址。"
        else -> guidanceReadProblem(issue) ?: "暂时无法连接。请重试。"
    }

internal fun serverRetryHint(
    retryAtMs: Long?,
    now: Long = System.nanoTime() / 1_000_000L,
): String? {
    if (retryAtMs == null || retryAtMs <= now) return null
    val seconds = (retryAtMs - now + 999L) / 1_000L
    return if (seconds < 60) "$seconds 秒后重试" else "${(seconds + 59L) / 60L} 分钟后重试"
}

internal val DashboardServer.networkPath: ServicePath
    get() {
        val host = origin.host
        val octets = host.split('.')
        val ipv4Loopback =
            octets.size == 4 &&
                octets.first() == "127" &&
                octets.all { it.toIntOrNull()?.let { value -> value in 0..255 } == true }
        return if (host == "::1" || host == "localhost" || ipv4Loopback) ServicePath.LOOPBACK else ServicePath.GATEWAY
    }

internal fun DashboardServer.loginTarget(action: ServiceAction) =
    ServiceTarget(
        ServiceId.HERMES_REST_AUTH,
        action,
        networkPath,
        ServiceScope.of(origin.scheme, origin.host, origin.port.toString()),
    )

/**
 * Public, credential-free discovery can be shared within one activation flow. A login itself
 * always belongs to its caller. Only its non-sensitive outcome is recorded for the retry gate.
 */
internal class LoginRequests(
    private val transportForOrigin: (HttpUrl) -> OkHttpClient,
    internal val services: ServiceAvailability = ServiceAvailability(),
) {
    constructor(
        transport: () -> OkHttpClient,
        services: ServiceAvailability = ServiceAvailability(),
    ) : this(transportForOrigin = { transport() }, services = services)

    constructor(
        transport: OkHttpClient,
        services: ServiceAvailability = ServiceAvailability(),
    ) : this(transportForOrigin = { transport }, services = services)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = SharedReads<List<DashboardAuthProviderOption>>()

    fun forget(server: DashboardServer) {
        val target = server.loginTarget(ServiceAction.DISCOVER)
        pending.cancel(target)
        services.forget(target)
        services.forget(server.loginTarget(ServiceAction.POST))
    }

    fun close() {
        scope.cancel()
        services.retire()
    }

    private fun denied(target: ServiceTarget): NativeSignInException? {
        val state = services.state(target)
        if (services.shouldCheck(target, manual = true)) return null
        val retry = serverRetryHint(state.retryAtMs)
        val message = if (retry == null) connectionProblem(state.issue) else "暂时无法连接。$retry。"
        return NativeSignInException(message, issue = state.issue, retryAtMs = state.retryAtMs)
    }

    suspend fun discover(server: DashboardServer): List<DashboardAuthProviderOption> {
        if (server.isCleartextHttp) throw NativeSignInException(HTTPS_LOGIN_REQUIRED)
        val target = server.loginTarget(ServiceAction.DISCOVER)
        val route = services.routeEpoch
        return pending.join(scope, target, route) {
            denied(target)?.let { throw it }
            val observation = services.begin(target)
            try {
                val result = HermesLoginProtocol(server.origin, transportForOrigin(server.origin)).fetchAuthProviders()
                currentCoroutineContext().ensureActive()
                if (route != services.routeEpoch && target.path != ServicePath.LOOPBACK) {
                    throw NativeSignInException(connectionProblem(ServiceIssue.INTERRUPTED), issue = ServiceIssue.INTERRUPTED)
                }
                observation.success()
                result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val typed = failure as? NativeSignInException
                val code = typed?.httpCode ?: 0
                val issue =
                    when (code) {
                        404, 405, 501 -> ServiceIssue.UNSUPPORTED
                        else -> typed?.issue ?: transportIssue(failure) ?: ServiceIssue.INVALID_RESPONSE
                    }
                observation.failure(issue, typed?.retryAfterMs)
                val state = services.state(target)
                val retry = state.retryAtMs?.takeIf { !services.shouldCheck(target, manual = true) }
                val message = if (issue == ServiceIssue.UNSUPPORTED) "此服务器不支持手机登录。" else connectionProblem(issue)
                throw NativeSignInException(message, code, issue, retryAtMs = retry)
            }
        }
    }

    suspend fun signIn(
        server: DashboardServer,
        submit: suspend ((NativeSignInException) -> Unit) -> String?,
    ): String? {
        if (server.isCleartextHttp) return HTTPS_LOGIN_REQUIRED
        val target = server.loginTarget(ServiceAction.POST)
        if (target.path != ServicePath.LOOPBACK) services.network.accessIssue?.let { return connectionProblem(it) }
        val state = services.state(target)
        // A corrected password is a new user decision. Only network and rate limits block it.
        if (state.issue in setOf(ServiceIssue.OFFLINE, ServiceIssue.APP_RESTRICTED, ServiceIssue.RATE_LIMITED, ServiceIssue.SERVER)) {
            denied(target)?.let { return it.message }
        }
        val observation = services.begin(target)
        val failure =
            submit { error ->
                error.issue?.let { observation.failure(it, error.retryAfterMs) }
            }
        if (failure == null) observation.success()
        return failure
    }
}
