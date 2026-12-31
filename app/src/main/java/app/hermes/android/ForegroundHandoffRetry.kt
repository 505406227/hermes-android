package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest
import java.util.concurrent.atomic.AtomicReference

internal enum class ForegroundHandoffRetryReason { NETWORK, SERVER_BUSY, LOGIN, ACCESS, REVIEW_RECEIPT, UNAVAILABLE }

internal class ForegroundHandoffRetry(
    val reason: ForegroundHandoffRetryReason,
    val remainingSeconds: Long,
    val retry: (() -> Unit)?,
)

/** Opaque identity of a single queue entry. It carries neither request arguments nor authority. */
internal class ForegroundHandoffTicket {
    // Keep a failed, unclaimed entry paused even if the user switches chats. No persistence.
    @Volatile
    var failure: ForegroundHandoffFailure? = null
}

internal class ForegroundHandoffFailure(
    val reason: ForegroundHandoffRetryReason,
    private val retryAtMs: Long,
) {
    fun forAnotherRequest() = ForegroundHandoffFailure(ForegroundHandoffRetryReason.UNAVAILABLE, retryAtMs)

    fun waitMs(
        nowMs: Long,
        sharedWaitMs: Long,
    ): Long {
        val remaining =
            when {
                retryAtMs <= nowMs -> 0L
                nowMs < 0L && retryAtMs > Long.MAX_VALUE + nowMs -> Long.MAX_VALUE
                else -> retryAtMs - nowMs
            }
        return maxOf(remaining, sharedWaitMs)
    }

    fun notice(
        waitMs: Long,
        retry: () -> Unit,
    ) = ForegroundHandoffRetry(
        reason,
        if (waitMs > 0L) 1L + (waitMs - 1L) / 1_000L else 0L,
        retry.takeIf { waitMs == 0L },
    )
}

/** The click is single-use. Registration suspends, so validate again before the first take. */
internal class ForegroundHandoffAttempt(
    val ticket: ForegroundHandoffTicket,
    val stillCurrent: () -> Boolean,
) {
    private val started =
        java.util.concurrent.atomic
            .AtomicBoolean()

    fun start(): Boolean = started.compareAndSet(false, true) && stillCurrent()
}

/** A click belongs to one uninterrupted visit. Closing it also invalidates a suspended registration. */
internal class ForegroundHandoffRetryWindow(
    @Volatile private var open: Boolean,
) {
    private val pending = AtomicReference<ForegroundHandoffAttempt?>()

    fun request(
        ticket: ForegroundHandoffTicket,
        problem: ForegroundHandoffFailure,
        current: () -> Boolean,
    ): Boolean {
        val attempt = ForegroundHandoffAttempt(ticket) { open && current() }
        if (!attempt.stillCurrent() || !pending.compareAndSet(null, attempt)) return false
        // A new entry can arrive after the listener itself failed. Leaving must keep that entry paused too.
        if (ticket.failure == null) ticket.failure = problem
        return true
    }

    fun take(): ForegroundHandoffAttempt? = pending.getAndSet(null)

    fun close() {
        open = false
        pending.set(null)
    }
}

@Composable
internal fun rememberForegroundHandoffRetryWindow(
    shouldRun: Boolean,
    privateChat: Boolean,
    resumed: Boolean,
    unlocked: Boolean,
    explicitSession: Boolean,
    awaitingReceipt: Boolean,
): ForegroundHandoffRetryWindow {
    val eligible = shouldRun && privateChat && resumed && unlocked && !explicitSession && !awaitingReceipt
    val visit = remember(eligible) { ForegroundHandoffRetryWindow(eligible) }
    DisposableEffect(visit) { onDispose { visit.close() } }
    return visit
}

private fun ServiceAvailability.handoffTargets(subject: MobileGrantSubject): List<ServiceTarget> {
    val device = "/api/plugins/hermes-mobile-app-connector/devices/${subject.deviceId}"
    return listOf(
        mobileSetupTarget(),
        rest("/api/profiles"),
        rest("/api/profiles/active"),
        rest(device, "PUT", subject.botProfile),
        rest("$device/pending", "POST", subject.botProfile),
    )
}

private fun ServiceAvailability.handoffWaitMs(targets: List<ServiceTarget>): Long =
    targets.maxOf { target ->
        val issue = state(target).issue
        // checkPoll uses mayRead (including transport backoff), except when renewing a device token.
        val poll = target.action == ServiceAction.POST && issue != ServiceIssue.AUTHENTICATION && issue != ServiceIssue.PERMISSION
        if (poll || isServerDelayed(target) || issue == ServiceIssue.RATE_LIMITED) {
            remainingRetryAfterMs(target) ?: 0L
        } else {
            0L
        }
    }

internal fun ServiceAvailability.handoffWaitMs(subject: MobileGrantSubject): Long = handoffWaitMs(handoffTargets(subject))

/** Observe only while the failed handoff is visible. Reaching zero only enables the button. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun ServiceAvailability.observeHandoffWaitMs(
    subject: MobileGrantSubject,
    failure: ForegroundHandoffFailure,
    elapsed: () -> Long = { System.nanoTime() / 1_000_000L },
): Flow<Long> {
    val targets = handoffTargets(subject)
    return combine(targets.map(::observe)) { Unit }
        .transformLatest {
            while (true) {
                val wait = failure.waitMs(elapsed(), handoffWaitMs(targets))
                emit(wait)
                if (wait == 0L) break
                delay(minOf(1_000L, wait))
            }
        }.distinctUntilChanged()
}

internal fun foregroundHandoffFailure(
    error: Exception,
    nowMs: Long,
): ForegroundHandoffFailure {
    val cause = (error as? DeferredServiceReadIOException)?.deferred ?: error
    val retryAt =
        when (cause) {
            is ServiceReadDeferred -> cause.retryAtMs
            is RpcActionDeferred -> cause.retryAtMs
            else -> {
                val delay =
                    when (cause) {
                        is AuthRefreshBackoffIOException -> cause.backoff.retryAfterMs
                        is AuthRefreshBackoffException -> cause.retryAfterMs
                        is AuthRefreshBackoffApiException -> cause.retryAfterMs
                        is MobileConnectorProtocolException -> cause.retryAfterMs
                        is ApiException -> retryAfterMillis(cause.retryAfterHeader, null)
                        else -> null
                    }?.coerceAtLeast(0L) ?: 0L
                if (nowMs > Long.MAX_VALUE - delay) Long.MAX_VALUE else nowMs + delay
            }
        } ?: nowMs
    val issue =
        when (cause) {
            is ServiceReadDeferred -> cause.issue
            is RpcActionDeferred -> cause.issue
            is AuthRefreshBackoffIOException,
            is AuthRefreshBackoffException,
            is AuthRefreshBackoffApiException,
            -> ServiceIssue.RATE_LIMITED
            is MobileConnectorProtocolException -> httpIssue(cause.httpCode)
            is MobileSetupProblem ->
                when (cause.availability) {
                    SharingAvailability.LoginRequired -> ServiceIssue.AUTHENTICATION
                    SharingAvailability.Denied, SharingAvailability.Unlisted -> ServiceIssue.PERMISSION
                    SharingAvailability.Starting, SharingAvailability.RateLimited, SharingAvailability.ServerBusy -> ServiceIssue.SERVER
                    SharingAvailability.Offline -> ServiceIssue.CONNECTION
                    else -> null
                }
            else -> transportIssue(cause)
        }
    val reason =
        when (issue) {
            ServiceIssue.AUTHENTICATION -> ForegroundHandoffRetryReason.LOGIN
            ServiceIssue.PERMISSION -> ForegroundHandoffRetryReason.ACCESS
            ServiceIssue.RATE_LIMITED, ServiceIssue.SERVER -> ForegroundHandoffRetryReason.SERVER_BUSY
            ServiceIssue.OFFLINE,
            ServiceIssue.APP_RESTRICTED,
            ServiceIssue.CAPTIVE_PORTAL,
            ServiceIssue.DNS,
            ServiceIssue.CONNECTION,
            ServiceIssue.TLS,
            ServiceIssue.TIMEOUT,
            ServiceIssue.INTERRUPTED,
            -> ForegroundHandoffRetryReason.NETWORK
            else -> ForegroundHandoffRetryReason.UNAVAILABLE
        }
    return ForegroundHandoffFailure(reason, retryAt)
}
