package app.hermes.android

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager

/**
 * Result of evaluating a screen-lock (`ACTION_SCREEN_OFF`) transition against [MobileGrantStore].
 * Capabilities granted with `allowScreenLocked == true` survive screen lock; unlocked-only
 * capabilities are paused/restricted until unlock.
 */
internal data class ScreenLockPolicyDecision(
    val shouldStopSession: Boolean,
    val permittedLockedCapabilities: Set<MobileCapability>,
    val pausedUnlockedOnlyCapabilities: Set<MobileCapability>,
)

internal fun evaluateScreenLockPolicy(
    store: MobileGrantStore,
    subject: MobileGrantSubject,
    nowWallMs: Long = System.currentTimeMillis(),
): ScreenLockPolicyDecision {
    val active = store.activeGrantsFor(subject, nowWallMs)
    val deniedCapabilities =
        active
            .filter { it.duration == MobileGrantDuration.DENY }
            .mapTo(mutableSetOf()) { it.capability }
    val permitting =
        active.filter { grant ->
            grant.isPermittingAt(nowWallMs) && grant.capability !in deniedCapabilities
        }
    val permittedLocked =
        permitting
            .filter { it.allowScreenLocked }
            .mapTo(mutableSetOf()) { it.capability }
    val pausedUnlockedOnly =
        permitting
            .filterNot { it.capability in permittedLocked }
            .mapTo(mutableSetOf()) { it.capability }
    return ScreenLockPolicyDecision(
        shouldStopSession = permittedLocked.isEmpty(),
        permittedLockedCapabilities = permittedLocked,
        pausedUnlockedOnlyCapabilities = pausedUnlockedOnly,
    )
}

/** A screen-off boundary invalidates unlocked-only work while honoring explicit `allowScreenLocked` grants. */
internal interface PhoneLock {
    fun unlocked(): Boolean

    fun observe(onLock: () -> Unit): AutoCloseable
}

internal fun PhoneLock.permitsExecution(allowScreenLocked: Boolean): Boolean = unlocked() || allowScreenLocked

internal fun PhoneLock.permitsExecutionFor(
    store: MobileGrantStore,
    subject: MobileGrantSubject,
    capability: MobileCapability? = null,
    nowWallMs: Long = System.currentTimeMillis(),
): Boolean {
    if (unlocked()) return true
    val decision = evaluateScreenLockPolicy(store, subject, nowWallMs)
    return if (capability == null) {
        decision.permittedLockedCapabilities.isNotEmpty()
    } else {
        capability in decision.permittedLockedCapabilities
    }
}

/**
 * Policy-aware screen-lock observer: on `ACTION_SCREEN_OFF`, pauses/restricts capabilities lacking
 * `allowScreenLocked` and invokes [onStopSession] ONLY when no active grant permits locked-screen
 * execution.
 */
internal fun PhoneLock.observeWithGrantPolicy(
    store: MobileGrantStore,
    subject: MobileGrantSubject,
    clockWallMs: () -> Long = System::currentTimeMillis,
    onPauseCapabilities: (Set<MobileCapability>) -> Unit = {},
    onStopSession: () -> Unit,
): AutoCloseable =
    observe {
        val decision = evaluateScreenLockPolicy(store, subject, clockWallMs())
        if (decision.pausedUnlockedOnlyCapabilities.isNotEmpty()) {
            onPauseCapabilities(decision.pausedUnlockedOnlyCapabilities)
        }
        if (decision.shouldStopSession) {
            onStopSession()
        }
    }

internal class AndroidPhoneLock(
    context: Context,
) : PhoneLock {
    private val app = context.applicationContext
    private val power = app.getSystemService(PowerManager::class.java)
    private val keyguard = app.getSystemService(KeyguardManager::class.java)

    override fun unlocked() =
        runCatching {
            power.isInteractive && !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked
        }.getOrDefault(false)

    override fun observe(onLock: () -> Unit): AutoCloseable = observeAction(Intent.ACTION_SCREEN_OFF, onLock)

    /** A hint to re-read unlocked(). Keep separate from callbacks that stop work on screen off. */
    fun observeUserPresent(onPresent: () -> Unit): AutoCloseable = observeAction(Intent.ACTION_USER_PRESENT, onPresent)

    private fun observeAction(
        action: String,
        onAction: () -> Unit,
    ): AutoCloseable {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    if (intent.action == action) onAction()
                }
            }
        app.registerReceiver(
            receiver,
            IntentFilter(action),
            Context.RECEIVER_NOT_EXPORTED,
        )
        return AutoCloseable { app.unregisterReceiver(receiver) }
    }
}
