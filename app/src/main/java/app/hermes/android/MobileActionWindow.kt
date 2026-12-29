package app.hermes.android

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal const val LEGACY_FOREGROUND_WINDOW_MILLIS = 5 * 60_000L

internal fun mobileDiscoveryNotice(
    persistentRegistration: Boolean = false,
    receiverReady: Boolean = false,
): String =
    when {
        !receiverReady -> "正在连接手机接收通道…"
        persistentRegistration -> "手机已持续登记并接收申请，按当前授权范围生效。"
        else -> "手机已登记，正在接收本次私聊的操作申请。"
    }

internal enum class MobileSessionToolCheck { PRESENT, ABSENT, UNKNOWN }

internal fun canInspectSessionMobileTools(
    contract: NativeChatContract?,
    sessionId: String?,
    placeholderSid: Boolean,
    sameLogicalSession: Boolean,
): Boolean =
    contract == NativeChatContract.SessionAuthority &&
        !sessionId.isNullOrBlank() &&
        !placeholderSid &&
        sameLogicalSession

internal fun parseSessionMobileToolAvailability(
    info: JSONObject,
    expectedProfile: String,
    expectedSessionId: String,
    expectedToolNames: Set<String> = emptySet(),
): MobileSessionToolCheck {
    val profile = info.clean("profile_name").ifBlank { info.clean("bot_profile") }
    if (profile.isNotBlank() && profile != expectedProfile) return MobileSessionToolCheck.UNKNOWN
    val sid = info.clean("session_id").ifBlank { info.clean("stored_session_id") }
    if (sid.isNotBlank() && sid != expectedSessionId) return MobileSessionToolCheck.UNKNOWN
    val tools = info.optJSONObject("tools") ?: return MobileSessionToolCheck.UNKNOWN
    if (expectedToolNames.isEmpty()) return MobileSessionToolCheck.UNKNOWN
    val catalog =
        buildSet {
            val loaded = tools.optJSONArray("loaded")
            if (loaded != null) {
                for (i in 0 until loaded.length()) {
                    loaded.optString(i).takeIf(String::isNotBlank)?.let(::add)
                }
            }
            val names = tools.optJSONArray("names")
            if (names != null) {
                for (i in 0 until names.length()) {
                    names.optString(i).takeIf(String::isNotBlank)?.let(::add)
                }
            }
        }
    if (catalog.isEmpty()) return MobileSessionToolCheck.UNKNOWN
    return if (expectedToolNames.any { it in catalog }) {
        MobileSessionToolCheck.PRESENT
    } else if (tools.optBoolean("lazy", false)) {
        MobileSessionToolCheck.UNKNOWN
    } else {
        MobileSessionToolCheck.ABSENT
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
