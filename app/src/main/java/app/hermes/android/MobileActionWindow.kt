package app.hermes.android

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Hermes 1.0.8 can cache a negative check for 30 seconds. Expiry is not a discovery receipt. */
internal const val MOBILE_TOOL_CHECK_WAIT = 30_000L
internal const val LEGACY_FOREGROUND_WINDOW_MILLIS = 5 * 60_000L

internal fun mobileFirstSendHold(
    newChat: Boolean,
    registeredAt: Long?,
    now: Long,
    persistentRegistration: Boolean = false,
    toolsVerified: Boolean = false,
): String? {
    if (persistentRegistration || toolsVerified) return null
    if (!newChat) return null
    if (registeredAt == null) return "正在登记手机，草稿已保留。"
    val left = registeredAt + MOBILE_TOOL_CHECK_WAIT - now
    if (left <= 0) return null
    return "等待服务更新工具列表。请在 ${(left + 999) / 1_000} 秒后手动发送，草稿已保留。"
}

internal fun mobileDiscoveryNotice(
    newChat: Boolean,
    registeredAt: Long?,
    now: Long,
    persistentRegistration: Boolean = false,
    toolsVerified: Boolean = false,
): String {
    if (toolsVerified) return "手机正在接收申请，已按当前授权范围生效。"
    if (persistentRegistration && registeredAt != null) {
        return "手机已持续登记并接收申请，离开当前页面后仍按授权范围生效。"
    }
    if (registeredAt == null) return "正在登记手机，尚未确认工具可用。"
    val hold = mobileFirstSendHold(newChat, registeredAt, now)
    return when {
        hold != null -> "手机正在接收申请。$hold"
        newChat -> "手机正在接收申请。可手动发送，能否使用工具取决于本次私聊。"
        else -> "手机正在接收申请。原私聊可能仍看不到工具。"
    }
}

/**
 * Window lifecycle policy backing MobileActionWindow.
 * Replaces the fixed 5-minute foreground-only non-renewable cap with user-configured V.2 policies.
 */
internal data class MobileWindowPolicy(
    val duration: MobileGrantDuration,
    val customDurationMs: Long? = null,
    val allowBackground: Boolean = false,
    val allowScreenLocked: Boolean = false,
    val renewable: Boolean = true,
) {
    init {
        if (duration == MobileGrantDuration.TIMED_CUSTOM) {
            require(customDurationMs != null && customDurationMs > 0L) {
                "TIMED_CUSTOM window policy requires a positive customDurationMs"
            }
        }
    }

    val isIndefinite: Boolean
        get() =
            duration == MobileGrantDuration.PERSISTENT_UNTIL_REVOKED ||
                duration == MobileGrantDuration.DURING_TASK ||
                duration == MobileGrantDuration.ONCE

    companion object {
        /** Preserves the legacy 5-minute foreground-only behavior only for legacy call sites. */
        fun legacyForegroundFiveMinutes(): MobileWindowPolicy =
            MobileWindowPolicy(
                duration = MobileGrantDuration.TIMED_CUSTOM,
                customDurationMs = LEGACY_FOREGROUND_WINDOW_MILLIS,
                allowBackground = false,
                allowScreenLocked = false,
                renewable = false,
            )

        fun persistent(
            allowBackground: Boolean = true,
            allowScreenLocked: Boolean = false,
        ): MobileWindowPolicy =
            MobileWindowPolicy(
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                allowBackground = allowBackground,
                allowScreenLocked = allowScreenLocked,
                renewable = false,
            )

        fun duringTask(
            allowBackground: Boolean = true,
            allowScreenLocked: Boolean = false,
        ): MobileWindowPolicy =
            MobileWindowPolicy(
                duration = MobileGrantDuration.DURING_TASK,
                allowBackground = allowBackground,
                allowScreenLocked = allowScreenLocked,
                renewable = false,
            )

        fun customTimed(
            durationMs: Long,
            allowBackground: Boolean = true,
            allowScreenLocked: Boolean = false,
            renewable: Boolean = true,
        ): MobileWindowPolicy =
            MobileWindowPolicy(
                duration = MobileGrantDuration.TIMED_CUSTOM,
                customDurationMs = durationMs,
                allowBackground = allowBackground,
                allowScreenLocked = allowScreenLocked,
                renewable = renewable,
            )

        fun fromGrant(
            grant: MobileCapabilityGrant,
            nowWallMs: Long,
        ): MobileWindowPolicy =
            when (grant.duration) {
                MobileGrantDuration.DENY ->
                    MobileWindowPolicy(
                        duration = MobileGrantDuration.DENY,
                        allowBackground = false,
                        allowScreenLocked = false,
                        renewable = false,
                    )
                MobileGrantDuration.ONCE ->
                    MobileWindowPolicy(
                        duration = MobileGrantDuration.ONCE,
                        allowBackground = grant.allowBackground,
                        allowScreenLocked = grant.allowScreenLocked,
                        renewable = false,
                    )
                MobileGrantDuration.DURING_TASK ->
                    duringTask(
                        allowBackground = grant.allowBackground,
                        allowScreenLocked = grant.allowScreenLocked,
                    )
                MobileGrantDuration.TIMED_CUSTOM -> {
                    val remaining =
                        ((grant.expiresAtWallMs ?: nowWallMs) - nowWallMs).coerceAtLeast(0L)
                    if (remaining <= 0L) {
                        MobileWindowPolicy(
                            duration = MobileGrantDuration.DENY,
                            allowBackground = false,
                            allowScreenLocked = false,
                            renewable = false,
                        )
                    } else {
                        customTimed(
                            durationMs = remaining,
                            allowBackground = grant.allowBackground,
                            allowScreenLocked = grant.allowScreenLocked,
                            renewable = true,
                        )
                    }
                }
                MobileGrantDuration.PERSISTENT_UNTIL_REVOKED ->
                    persistent(
                        allowBackground = grant.allowBackground,
                        allowScreenLocked = grant.allowScreenLocked,
                    )
            }
    }
}

/**
 * Controls the active lifetime of a mobile action receiver.
 * Honors V.2 duration, background, lockscreen, renewal, and immediate non-revivable revocation.
 */
internal class MobileActionWindow(
    private val grant: PhoneProfileAccess,
    private val accepted: Long,
    private val present: () -> Boolean,
    val policy: MobileWindowPolicy = MobileWindowPolicy.legacyForegroundFiveMinutes(),
    private val unlocked: () -> Boolean = { true },
    private val revocationCheck: () -> Boolean = { true },
) {
    constructor(
        grant: PhoneProfileAccess,
        accepted: Long,
        present: () -> Boolean,
    ) : this(
        grant = grant,
        accepted = accepted,
        present = present,
        policy = MobileWindowPolicy.legacyForegroundFiveMinutes(),
        unlocked = { true },
        revocationCheck = { true },
    )

    private val expiresAt = AtomicLong(initialExpiry(accepted, policy))
    private val closed = AtomicBoolean(policy.duration == MobileGrantDuration.DENY)

    val expires: Long
        get() = expiresAt.get()

    val isIndefinite: Boolean
        get() = policy.isIndefinite

    fun remaining(now: Long): Long {
        if (closed.get()) return 0L
        if (!grant.current || !revocationCheck()) {
            close()
            return 0L
        }
        if (!policy.allowBackground && !present()) {
            close()
            return 0L
        }
        if (!policy.allowScreenLocked && !unlocked()) {
            close()
            return 0L
        }
        if (now < accepted) {
            close()
            return 0L
        }
        if (policy.isIndefinite) {
            return Long.MAX_VALUE
        }
        val currentExpiry = expiresAt.get()
        if (now >= currentExpiry) {
            close()
            return 0L
        }
        return currentExpiry - now
    }

    fun isActive(now: Long): Boolean = remaining(now) > 0L

    /** Extends a live renewable timed window. Never revives an expired, closed, or revoked window. */
    fun renew(
        now: Long,
        extraMillis: Long,
    ): Boolean {
        if (extraMillis <= 0L || !policy.renewable || policy.isIndefinite) return false
        if (remaining(now) <= 0L) return false
        val next =
            if (Long.MAX_VALUE - now < extraMillis) {
                Long.MAX_VALUE
            } else {
                now + extraMillis
            }
        while (true) {
            if (closed.get() || !grant.current || !revocationCheck()) return false
            val current = expiresAt.get()
            if (now >= current) {
                close()
                return false
            }
            val updated = maxOf(current, next)
            if (expiresAt.compareAndSet(current, updated)) {
                return !closed.get() && grant.current && revocationCheck()
            }
        }
    }

    fun close() {
        closed.set(true)
    }

    private companion object {
        fun initialExpiry(
            accepted: Long,
            policy: MobileWindowPolicy,
        ): Long =
            when {
                policy.duration == MobileGrantDuration.DENY -> accepted
                policy.isIndefinite -> Long.MAX_VALUE
                else -> {
                    val duration = requireNotNull(policy.customDurationMs)
                    if (Long.MAX_VALUE - accepted < duration) Long.MAX_VALUE else accepted + duration
                }
            }
    }
}
