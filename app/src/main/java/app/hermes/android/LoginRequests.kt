package app.hermes.android

import android.content.res.Resources
import androidx.annotation.StringRes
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

@StringRes
internal fun connectionProblemKey(issue: ServiceIssue?): Int =
    when (issue) {
        ServiceIssue.AUTHENTICATION -> R.string.parity_start_link_auth
        ServiceIssue.PERMISSION -> R.string.parity_start_link_permission
        ServiceIssue.UNSUPPORTED -> R.string.parity_start_link_unsupported
        ServiceIssue.REJECTED -> R.string.parity_start_link_rejected
        ServiceIssue.INVALID_RESPONSE -> R.string.parity_start_link_response
        else -> guidanceReadKey(issue) ?: R.string.parity_start_link_failed
    }

internal fun connectionProblem(
    resources: Resources,
    issue: ServiceIssue?,
): String = resources.getString(connectionProblemKey(issue))

internal fun resolveSignInFailureMessage(
    failure: NativeSignInException,
    resources: Resources?,
): String? {
    val raw = failure.message?.takeIf(String::isNotBlank)
    val issue = failure.issue
    if (resources != null && issue != null && (raw == null || raw == issue.name)) {
        return failure.discoveryLabel?.let(resources::getString) ?: connectionProblem(resources, issue)
    }
    return raw
}

internal fun discoveryFailure(
    issue: ServiceIssue,
    code: Int,
    retryAtMs: Long?,
): NativeSignInException {
    val unsupported = issue == ServiceIssue.UNSUPPORTED
    val key = if (unsupported) R.string.parity_start_not_supported else connectionProblemKey(issue)
    val message = if (unsupported) "此服务器不支持手机登录。" else issue.name
    return NativeSignInException(message, code, issue, retryAtMs = retryAtMs, discoveryLabel = key)
}

internal data class ServerRetryHint(
    @param:StringRes val resId: Int,
    val amount: Long,
) {
    fun format(resources: Resources): String = resources.getString(resId, amount)
}

internal fun serverRetryHintRes(
    retryAtMs: Long?,
    now: Long = System.nanoTime() / 1_000_000L,
): ServerRetryHint? {
    if (retryAtMs == null || retryAtMs <= now) return null
    val seconds = (retryAtMs - now + 999L) / 1_000L
    return if (seconds < 60) {
        ServerRetryHint(R.string.parity_start_link_seconds, seconds)
    } else {
        ServerRetryHint(R.string.parity_start_link_minutes, (seconds + 59L) / 60L)
    }
}

internal fun serverRetryHint(
    resources: Resources,
    retryAtMs: Long?,
    now: Long = System.nanoTime() / 1_000_000L,
): String? = serverRetryHintRes(retryAtMs, now)?.format(resources)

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
    private val resources: (() -> Resources)? = null,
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
        val res = resources?.invoke()
        val message =
            if (res != null) {
                val problem = connectionProblem(res, state.issue)
                val retry = serverRetryHint(res, state.retryAtMs, services.elapsed())
                if (retry == null) problem else "$problem $retry"
            } else {
                state.issue?.name ?: ServiceIssue.CONNECTION.name
            }
        val label = if (target.action == ServiceAction.DISCOVER) connectionProblemKey(state.issue) else null
        return NativeSignInException(message, issue = state.issue, retryAtMs = state.retryAtMs, discoveryLabel = label)
    }

    suspend fun discover(server: DashboardServer): List<DashboardAuthProviderOption> {
        if (server.isCleartextHttp) {
            throw NativeSignInException(HTTPS_LOGIN_REQUIRED, discoveryLabel = R.string.parity_start_link_https)
        }
        val target = server.loginTarget(ServiceAction.DISCOVER)
        val route = services.routeEpoch
        return pending.join(scope, target, route) {
            denied(target)?.let { throw it }
            val observation = services.begin(target)
            try {
                val result = HermesLoginProtocol(server.origin, transportForOrigin(server.origin)).fetchAuthProviders()
                currentCoroutineContext().ensureActive()
                if (route != services.routeEpoch && target.path != ServicePath.LOOPBACK) {
                    val message =
                        resources?.invoke()?.let { connectionProblem(it, ServiceIssue.INTERRUPTED) }
                            ?: ServiceIssue.INTERRUPTED.name
                    throw NativeSignInException(
                        message,
                        issue = ServiceIssue.INTERRUPTED,
                        discoveryLabel = connectionProblemKey(ServiceIssue.INTERRUPTED),
                    )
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
                throw discoveryFailure(issue, code, retry)
            }
        }
    }

    suspend fun signIn(
        server: DashboardServer,
        submit: suspend ((NativeSignInException) -> Unit) -> String?,
    ): String? {
        if (server.isCleartextHttp) return HTTPS_LOGIN_REQUIRED
        val target = server.loginTarget(ServiceAction.POST)
        if (target.path != ServicePath.LOOPBACK) {
            services.network.accessIssue?.let { issue ->
                return resources?.invoke()?.let { connectionProblem(it, issue) } ?: issue.name
            }
        }
        val state = services.state(target)
        // A corrected password is a new user decision. Only network and rate limits block it.
        if (state.issue in setOf(ServiceIssue.OFFLINE, ServiceIssue.APP_RESTRICTED, ServiceIssue.RATE_LIMITED, ServiceIssue.SERVER)) {
            denied(target)?.let { return it.message }
        }
        val observation = services.begin(target)
        var reportedFailure: NativeSignInException? = null
        val failure =
            submit { error ->
                reportedFailure = error
                error.issue?.let { observation.failure(it, error.retryAfterMs) }
            }
        if (failure == null) {
            observation.success()
            return null
        }
        val reported = reportedFailure
        if (reported != null && failure == reported.issue?.name) {
            return resolveSignInFailureMessage(reported, resources?.invoke()) ?: failure
        }
        return failure
    }
}
