package app.hermes.android

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.MotionEvent
import android.view.Window
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal data class GuideWindow(
    val pkg: String,
    val id: Int,
)

internal enum class LaunchForegroundObservation {
    TargetReady,
    Pending,
    OtherForegroundTakenOver,
    TargetBlocked,
}

internal data class LaunchForegroundBaseline(
    val rawPkg: String?,
    val windowId: Int,
)

internal sealed interface PreLaunchForegroundDecision {
    data object AlreadyReady : PreLaunchForegroundDecision

    data object Blocked : PreLaunchForegroundDecision

    data object TakenOverBeforeLaunch : PreLaunchForegroundDecision

    data class Proceed(
        val baseline: LaunchForegroundBaseline,
    ) : PreLaunchForegroundDecision
}

internal fun classifyInactiveWindowRejection(
    followsWindows: Boolean,
    permitted: Boolean,
    paused: Boolean,
): ScreenReadRejection =
    when {
        !permitted -> ScreenReadRejection.Restricted
        !followsWindows && !paused -> ScreenReadRejection.Restricted
        else -> ScreenReadRejection.Unavailable
    }

internal fun decidePreLaunchForeground(
    targetPkg: String,
    rawForegroundPkg: String?,
    rawWindowId: Int,
    focusedSystemWindowPresent: Boolean,
    authorizedForegroundPkg: String?,
): PreLaunchForegroundDecision {
    if (focusedSystemWindowPresent) {
        return if (authorizedForegroundPkg == targetPkg) {
            PreLaunchForegroundDecision.AlreadyReady
        } else {
            PreLaunchForegroundDecision.TakenOverBeforeLaunch
        }
    }
    if (authorizedForegroundPkg == targetPkg) {
        return PreLaunchForegroundDecision.AlreadyReady
    }
    if (rawForegroundPkg == targetPkg) {
        return PreLaunchForegroundDecision.Blocked
    }
    return PreLaunchForegroundDecision.Proceed(
        LaunchForegroundBaseline(
            rawPkg = rawForegroundPkg?.takeIf(String::isNotBlank),
            windowId = if (rawForegroundPkg.isNullOrBlank()) UNDEFINED_ACCESSIBILITY_WINDOW_ID else rawWindowId,
        ),
    )
}

internal fun classifyLaunchForegroundObservation(
    targetPkg: String,
    baseline: LaunchForegroundBaseline,
    rawForegroundPkg: String?,
    rawWindowId: Int,
    focusedSystemWindowPresent: Boolean,
    authorizedForegroundPkg: String?,
): LaunchForegroundObservation {
    if (focusedSystemWindowPresent) {
        return if (authorizedForegroundPkg == targetPkg) {
            LaunchForegroundObservation.TargetReady
        } else {
            LaunchForegroundObservation.OtherForegroundTakenOver
        }
    }
    if (authorizedForegroundPkg == targetPkg) {
        return LaunchForegroundObservation.TargetReady
    }
    if (rawForegroundPkg.isNullOrBlank()) {
        return LaunchForegroundObservation.Pending
    }
    if (rawForegroundPkg == targetPkg) {
        return LaunchForegroundObservation.TargetBlocked
    }
    val sameBaselinePkg = baseline.rawPkg != null && rawForegroundPkg == baseline.rawPkg
    val sameBaselineWindow =
        baseline.windowId < 0 || rawWindowId < 0 || rawWindowId == baseline.windowId
    if (sameBaselinePkg && sameBaselineWindow) {
        return LaunchForegroundObservation.Pending
    }
    return LaunchForegroundObservation.OtherForegroundTakenOver
}

/**
 * Ironclad anti-self-escalation guard for Hermes Android (`context.packageName`).
 * While any permission/grant policy editor or confirmation surface is active
 * ([protectedScreenDepth] > 0), [PhoneAssistService] refuses automated screen reads
 * and clicks on Hermes Android itself so prompt injection can never self-grant permissions.
 */
internal object SelfAppControlGuard {
    private val depth = AtomicInteger(0)

    val protectedScreenDepth: Int
        get() = depth.get().coerceAtLeast(0)

    val isProtected: Boolean
        get() = depth.get() > 0

    fun enter(): AutoCloseable {
        depth.incrementAndGet()
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                depth.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
            }
        }
    }

    fun exit() {
        depth.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
    }

    fun resetForTest() {
        depth.set(0)
    }

    @Composable
    fun ProtectScreen() {
        DisposableEffect(Unit) {
            val token = enter()
            onDispose { token.close() }
        }
    }
}

internal fun shouldReplaceTaskForAutonomous(
    existingAutonomous: Boolean,
    unchanged: Boolean,
): Boolean = !existingAutonomous || !unchanged

internal fun matchesGuideToken(
    currentToken: Any?,
    expectedToken: Any?,
): Boolean = expectedToken == null || currentToken === expectedToken

internal fun matchesGuidePauseTicket(
    currentToken: Any?,
    currentPaused: Boolean,
    currentPauseEpoch: Long,
    expectedToken: Any?,
    expectedPauseEpoch: Long?,
): Boolean {
    if (expectedToken != null && currentToken !== expectedToken) return false
    if (expectedPauseEpoch != null && (!currentPaused || currentPauseEpoch != expectedPauseEpoch)) return false
    return true
}

internal fun shouldNoteSelfAppTouchAction(actionMasked: Int): Boolean =
    when (actionMasked) {
        MotionEvent.ACTION_DOWN,
        MotionEvent.ACTION_POINTER_DOWN,
        MotionEvent.ACTION_MOVE,
        MotionEvent.ACTION_UP,
        MotionEvent.ACTION_POINTER_UP,
        -> true
        else -> false
    }

internal fun shouldNoteSelfAppGenericMotionAction(actionMasked: Int): Boolean =
    when (actionMasked) {
        MotionEvent.ACTION_SCROLL,
        MotionEvent.ACTION_BUTTON_PRESS,
        MotionEvent.ACTION_BUTTON_RELEASE,
        -> true
        else -> false
    }

internal fun shouldNoteSelfAppTrackballAction(actionMasked: Int): Boolean =
    when (actionMasked) {
        MotionEvent.ACTION_DOWN,
        MotionEvent.ACTION_MOVE,
        MotionEvent.ACTION_UP,
        MotionEvent.ACTION_SCROLL,
        -> true
        else -> false
    }

internal fun shouldNoteSelfAppKeyAction(action: Int): Boolean = action == KeyEvent.ACTION_DOWN

internal fun installSelfAppInputWindowCallback(window: Window) {
    val current = window.callback ?: return
    if (current !is SelfAppInputWindowCallback) {
        window.callback = SelfAppInputWindowCallback(current, window)
    }
    val focused = runCatching { window.peekDecorView()?.hasWindowFocus() == true }.getOrDefault(false)
    PhoneAssistService.updateTrackedSelfAppWindowFocus(window, focused)
}

private class SelfAppInputWindowCallback(
    private val delegate: Window.Callback,
    window: Window,
) : Window.Callback by delegate {
    private val windowRef = WeakReference(window)

    override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
        if (event != null && shouldNoteSelfAppTouchAction(event.actionMasked)) {
            PhoneAssistService.noteSelfAppUserInteraction()
        }
        return delegate.dispatchTouchEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent?): Boolean {
        if (event != null && shouldNoteSelfAppGenericMotionAction(event.actionMasked)) {
            PhoneAssistService.noteSelfAppUserInteraction()
        }
        return delegate.dispatchGenericMotionEvent(event)
    }

    override fun dispatchTrackballEvent(event: MotionEvent?): Boolean {
        if (event != null && shouldNoteSelfAppTrackballAction(event.actionMasked)) {
            PhoneAssistService.noteSelfAppUserInteraction()
        }
        return delegate.dispatchTrackballEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        if (event != null && shouldNoteSelfAppKeyAction(event.action)) {
            PhoneAssistService.noteSelfAppUserInteraction()
        }
        return delegate.dispatchKeyEvent(event)
    }

    override fun dispatchKeyShortcutEvent(event: KeyEvent?): Boolean {
        if (event != null && shouldNoteSelfAppKeyAction(event.action)) {
            PhoneAssistService.noteSelfAppUserInteraction()
        }
        return delegate.dispatchKeyShortcutEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        windowRef.get()?.let { PhoneAssistService.updateTrackedSelfAppWindowFocus(it, hasFocus) }
        delegate.onWindowFocusChanged(hasFocus)
    }

    override fun onDetachedFromWindow() {
        windowRef.get()?.let { PhoneAssistService.updateTrackedSelfAppWindowFocus(it, false) }
        delegate.onDetachedFromWindow()
    }

    override fun onPointerCaptureChanged(hasCapture: Boolean) {
        delegate.onPointerCaptureChanged(hasCapture)
    }

    override fun onProvideKeyboardShortcuts(
        data: MutableList<KeyboardShortcutGroup>?,
        menu: Menu?,
        deviceId: Int,
    ) {
        delegate.onProvideKeyboardShortcuts(data, menu, deviceId)
    }
}

internal const val UNDEFINED_ACCESSIBILITY_WINDOW_ID = -1

internal data class SelfAppWindowSnapshot(
    val id: Int,
    val type: Int,
    val packageName: String?,
    val displayId: Int = Display.DEFAULT_DISPLAY,
    val hasParent: Boolean = false,
    val childCount: Int = 0,
)

internal fun isSingleRootSelfAppActivityWindow(
    eventWindowId: Int,
    selfPkg: String,
    windows: List<SelfAppWindowSnapshot>,
): Boolean {
    if (eventWindowId < 0 || selfPkg.isBlank()) return false
    val eventWindow = windows.firstOrNull { it.id == eventWindowId } ?: return false
    if (eventWindow.type != AccessibilityWindowInfo.TYPE_APPLICATION) return false
    if (eventWindow.displayId != Display.DEFAULT_DISPLAY) return false
    if (eventWindow.packageName != selfPkg) return false
    if (eventWindow.hasParent || eventWindow.childCount > 0) return false
    val selfAppApplicationWindows =
        windows.filter {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                it.displayId == Display.DEFAULT_DISPLAY &&
                it.packageName == selfPkg
        }
    return selfAppApplicationWindows.size == 1 && selfAppApplicationWindows[0].id == eventWindowId
}

internal fun shouldIgnoreSelfAppSemanticEvent(
    kind: SemanticInteractionKind,
    eventPkg: String?,
    selfPkg: String,
    sentinelAttached: Boolean,
    nowUptimeMs: Long,
    resumeClickGraceUntilMs: Long,
    lastResumeAtMs: Long,
    lastSelfAppInteractionAtMs: Long,
    lastMonitorEnabledAtMs: Long = 0L,
    isSoleFocusedTrackedSelfAppWindow: Boolean = false,
): Boolean =
    when (kind) {
        SemanticInteractionKind.Click ->
            nowUptimeMs < resumeClickGraceUntilMs && (eventPkg == selfPkg || eventPkg == "com.android.systemui")
        SemanticInteractionKind.TextChange -> false
        SemanticInteractionKind.Scroll -> {
            val interactionBaselineMs = maxOf(lastResumeAtMs, lastMonitorEnabledAtMs)
            sentinelAttached &&
                isSoleFocusedTrackedSelfAppWindow &&
                eventPkg == selfPkg &&
                !(
                    lastSelfAppInteractionAtMs > interactionBaselineMs &&
                        (nowUptimeMs - lastSelfAppInteractionAtMs) in 0L..PhoneAssistService.SELF_APP_USER_INTERACTION_WINDOW_MS
                )
        }
    }

internal fun PhoneAssistPolicy.taskDuration(grant: GuideGrant?): Long? =
    if (grant == null) effectiveDuration(MANUAL_ASSIST_DURATION_MS) else null

internal fun autonomousGuideStopKey(
    accountIdentity: String,
    profile: String,
    grant: GuideGrant,
    grantId: String? = null,
    expiresAtWallMs: Long? = null,
    grantCreatedAtWallMs: Long? = null,
): String =
    "$accountIdentity\u0000" +
        phoneTextDigest(
            "$profile\u0000${grantId.orEmpty()}\u0000${expiresAtWallMs ?: -1L}\u0000${grantCreatedAtWallMs ?: -1L}\u0000" +
                "${grant.readAll}\u0000${grant.controlAll}\u0000${grant.fill}\u0000" +
                "${grant.allowSelfApp}\u0000${grant.allowSystemUi}\u0000" +
                "${grant.allowSelfAppControl}\u0000${grant.allowSystemUiControl}\u0000" +
                "${grant.apps.sorted().joinToString(",")}\u0000${grant.controls.sorted().joinToString(",")}",
        )

class PhoneAssistService : AccessibilityService() {
    private class AutonomousGuideSpec(
        val source: GuideSource,
        val grant: GuideGrant,
        val grantId: String?,
        val expiresAtWallMs: Long?,
        val grantCreatedAtWallMs: Long?,
        private val authorization: AutonomousGuideAuthorization,
    ) {
        private val changed = AtomicBoolean(true)
        private val observer = authorization.observe { changed.set(true) }

        fun dispose(replacement: GuideGrant?) {
            observer.close()
            if (grant.autonomousPauseKey != replacement?.autonomousPauseKey) {
                autonomousPauses?.let { authorization.forgetIfRetired(it) }
            }
        }

        @Synchronized
        fun stillCurrent(force: Boolean = false): Boolean {
            if (!changed.getAndSet(false) && !force) return true
            if (authorization.current(source.account.storage.identity, source.profile) && !changed.get()) return true
            changed.set(true)
            return false
        }

        fun stopKey(): String =
            autonomousGuideStopKey(
                accountIdentity = source.account.storage.identity,
                profile = source.profile,
                grant = grant,
                grantId = grantId,
                expiresAtWallMs = expiresAtWallMs,
                grantCreatedAtWallMs = grantCreatedAtWallMs,
            )
    }

    internal companion object {
        var active by mutableStateOf<PhoneAssistService?>(null)
            private set

        internal var activeRevision by mutableIntStateOf(0)
            private set

        internal fun bumpActiveRevision() {
            runOnMain { activeRevision++ }
        }

        @Volatile
        private var autonomousDesired: AutonomousGuideSpec? = null
            set(value) {
                field?.dispose(value?.grant)
                field = value
            }

        private const val STOPPED_AUTONOMOUS_PREFS = "phone_assist_stopped_autonomous"
        private const val STOPPED_AUTONOMOUS_KEY = "keys"
        private const val RESUME_UI_CLICK_GRACE_MS = 250L
        internal const val SELF_APP_USER_INTERACTION_WINDOW_MS = 500L
        internal const val MAX_RECENT_SCROLL_EVENTS = 64
        private val stoppedStoreLock = Any()
        private val trackedSelfAppWindowLock = Any()
        private val focusedTrackedSelfAppWindows: MutableSet<Window> = Collections.newSetFromMap(WeakHashMap())

        @Volatile
        private var lastSelfAppUserInteractionAtMs = 0L

        internal fun noteSelfAppUserInteraction(nowUptimeMs: Long = SystemClock.uptimeMillis()) {
            lastSelfAppUserInteractionAtMs = nowUptimeMs
        }

        internal fun updateTrackedSelfAppWindowFocus(
            window: Window,
            hasFocus: Boolean,
        ) {
            synchronized(trackedSelfAppWindowLock) {
                if (hasFocus) {
                    focusedTrackedSelfAppWindows.add(window)
                } else {
                    focusedTrackedSelfAppWindows.remove(window)
                }
            }
        }

        internal fun hasFocusedTrackedSelfAppWindow(): Boolean {
            if (Looper.myLooper() != Looper.getMainLooper()) return false
            return synchronized(trackedSelfAppWindowLock) {
                val iter = focusedTrackedSelfAppWindows.iterator()
                var anyFocused = false
                while (iter.hasNext()) {
                    val window = iter.next()
                    val focused = runCatching { window.peekDecorView()?.hasWindowFocus() == true }.getOrDefault(false)
                    if (!focused) {
                        iter.remove()
                    } else {
                        anyFocused = true
                    }
                }
                anyFocused
            }
        }

        @Volatile
        private var stoppedAutonomousPrefs: SharedPreferences? = null

        @Volatile
        internal var autonomousPauses: GuidePauseStore? = null
            private set

        private val stoppedAutonomousLoaded = AtomicBoolean(false)

        private val stoppedAutonomousKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()

        private val pendingStoppedClears: MutableSet<String> = mutableSetOf()

        private var pendingClearAllStopped = false

        internal var stoppedAutonomousRevision by mutableIntStateOf(0)
            private set

        internal var isStoppedAutonomousLoaded by mutableStateOf(false)
            private set

        private fun bumpStoppedAutonomousRevision() {
            runOnMain { stoppedAutonomousRevision++ }
        }

        /** Loads and binds persistent storage for user-stopped autonomous grant keys. */
        internal fun initStoppedAutonomousStore(context: Context) {
            if (stoppedAutonomousLoaded.get() && stoppedAutonomousPrefs != null) return
            val added =
                synchronized(stoppedStoreLock) {
                    if (stoppedAutonomousLoaded.get() && stoppedAutonomousPrefs != null) return@synchronized false
                    val appContext = context.applicationContext
                    val prefs = appContext.getSharedPreferences(STOPPED_AUTONOMOUS_PREFS, Context.MODE_PRIVATE)
                    stoppedAutonomousPrefs = prefs
                    val evidence = DeliveryEvidence(appContext, STOPPED_AUTONOMOUS_PREFS, "guide")
                    val pauses =
                        GuidePauseStore(
                            read = { prefs.getString(it, null) },
                            write = { name, value -> prefs.commitRevocation { putString(name, value) } },
                            matches = evidence::matches,
                            grant = evidence::grant,
                            revoke = evidence::revoke,
                        )
                    autonomousPauses = pauses
                    val clearAll = pendingClearAllStopped
                    val pendingAccounts = pendingStoppedClears.toSet()
                    pendingClearAllStopped = false
                    pendingStoppedClears.clear()
                    if (clearAll) {
                        val pausePrefix = guidePausePrefix(null)
                        prefs.all.keys
                            .filter { it.startsWith(pausePrefix) }
                            .forEach(pauses::forget)
                    } else if (pendingAccounts.isNotEmpty()) {
                        pendingAccounts.forEach { account ->
                            val pausePrefix = guidePausePrefix(account)
                            prefs.all.keys
                                .filter { it.startsWith(pausePrefix) }
                                .forEach(pauses::forget)
                        }
                    }
                    val stored = prefs.getStringSet(STOPPED_AUTONOMOUS_KEY, null).orEmpty()
                    val filteredStored =
                        when {
                            clearAll -> emptySet()
                            pendingAccounts.isEmpty() -> stored
                            else ->
                                stored
                                    .filterNot { key -> pendingAccounts.any { key.startsWith("$it\u0000") } }
                                    .toSet()
                        }
                    val hasPendingRemoval =
                        (clearAll || pendingAccounts.isNotEmpty()) && filteredStored.size != stored.size
                    val hasUnsavedLocal = stoppedAutonomousKeys.any { it !in filteredStored }
                    val changed = stoppedAutonomousKeys.addAll(filteredStored)
                    if (hasPendingRemoval || hasUnsavedLocal) persistStoppedAutonomousKeys()
                    stoppedAutonomousLoaded.set(true)
                    changed
                }
            runOnMain {
                isStoppedAutonomousLoaded = true
                if (added) stoppedAutonomousRevision++
            }
        }

        private fun persistStoppedAutonomousKeys(): Boolean =
            synchronized(stoppedStoreLock) {
                stoppedAutonomousPrefs?.commitRevocation {
                    putStringSet(STOPPED_AUTONOMOUS_KEY, stoppedAutonomousKeys.toSet())
                } == true
            }

        private fun runOnMain(block: () -> Unit) {
            val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
            if (mainLooper == null || Looper.myLooper() == mainLooper) {
                block()
            } else {
                Handler(mainLooper).post(block)
            }
        }

        /**
         * Synchronizes autonomous screen-control registration with the active persisted [grant].
         * - When [grant] is valid and Accessibility is active, automatically starts/updates
         *   [ScreenGuideSession] & [PhoneComputerAccess] without requiring manual [GuideSetup].
         * - When [grant] is null (revoked, expired, or switched bot/account), immediately tears down
         *   any active autonomous session while leaving explicit manual [GuideSetup] tasks and
         *   previously user-stopped grant keys untouched.
         */
        private fun syncAutonomousGuideGrant(
            source: GuideSource?,
            grant: GuideGrant?,
            grantId: String? = null,
            expiresAtWallMs: Long? = null,
            grantCreatedAtWallMs: Long? = null,
            authorization: AutonomousGuideAuthorization? = null,
        ) {
            runOnMain {
                val expired = expiresAtWallMs != null && System.currentTimeMillis() >= expiresAtWallMs
                if (source == null || grant == null || authorization == null || !grant.valid || !source.authorized() || expired) {
                    autonomousDesired = null
                    active?.let { service ->
                        if (service.task?.autonomous == true) {
                            service.finishSessionInternal(markAutonomousStopped = false)
                        }
                    }
                    return@runOnMain
                }
                val spec = AutonomousGuideSpec(source, grant, grantId, expiresAtWallMs, grantCreatedAtWallMs, authorization)
                autonomousDesired = spec
                active?.applyAutonomousDesired()
            }
        }

        internal fun syncAutonomousGuideGrant(
            source: GuideSource?,
            store: MobileGrantStore,
            subject: MobileGrantSubject?,
            nowWallMs: Long = System.currentTimeMillis(),
            activeTaskId: String? = null,
            activeSessionId: String? = null,
        ) = syncAutonomousGuideGrant(
            source = source,
            store = store,
            subjects = listOfNotNull(subject),
            nowWallMs = nowWallMs,
            activeTaskId = activeTaskId,
            activeSessionId = activeSessionId,
        )

        internal fun syncAutonomousGuideGrant(
            source: GuideSource?,
            store: MobileGrantStore,
            subjects: List<MobileGrantSubject>,
            nowWallMs: Long = System.currentTimeMillis(),
            activeTaskId: String? = null,
            activeSessionId: String? = null,
            primarySubject: MobileGrantSubject? = null,
            expectedGrant: MobileCapabilityGrant? = null,
        ) {
            if (source == null || subjects.isEmpty()) {
                syncAutonomousGuideGrant(null, null)
                return
            }
            val devices = (subjects + listOfNotNull(primarySubject)).distinctBy { it.storageKey() }
            val resolved =
                runCatching {
                    activeAutonomousGuideGrant(
                        store = store,
                        subjects = devices,
                        nowWallMs = nowWallMs,
                        activeTaskId = activeTaskId,
                        activeSessionId = activeSessionId,
                        primarySubject = primarySubject,
                    )
                }.getOrNull()?.takeIf { !it.first.dataScope.allowSystemUiControl && (expectedGrant == null || it.first == expectedGrant) }
            syncAutonomousGuideGrant(
                source = source,
                grant = resolved?.second,
                grantId = resolved?.first?.grantId,
                expiresAtWallMs = resolved?.first?.expiresAtWallMs,
                grantCreatedAtWallMs = resolved?.first?.createdAtWallMs,
                authorization =
                    resolved?.let {
                        AutonomousGuideAuthorization(store, devices, primarySubject, activeTaskId, activeSessionId, it.first)
                    },
            )
        }

        internal fun clearStoppedAutonomousGrantFor(
            accountIdentity: String,
            profile: String,
            grant: GuideGrant,
            grantId: String? = null,
            expiresAtWallMs: Long? = null,
            grantCreatedAtWallMs: Long? = null,
        ) {
            val stopKey =
                autonomousGuideStopKey(
                    accountIdentity = accountIdentity,
                    profile = profile,
                    grant = grant,
                    grantId = grantId,
                    expiresAtWallMs = expiresAtWallMs,
                    grantCreatedAtWallMs = grantCreatedAtWallMs,
                )
            val removed =
                synchronized(stoppedStoreLock) {
                    val changed = stoppedAutonomousKeys.remove(stopKey)
                    if (changed) persistStoppedAutonomousKeys()
                    changed
                }
            if (removed) bumpStoppedAutonomousRevision()
        }

        internal fun clearStoppedAutonomousGrant(
            source: GuideSource,
            grant: MobileCapabilityGrant,
            guideGrant: GuideGrant? = GuideGrant.fromMobileGrant(grant),
        ) {
            val resolved = guideGrant ?: return
            clearStoppedAutonomousGrantFor(
                accountIdentity = source.account.storage.identity,
                profile = source.profile,
                grant = resolved,
                grantId = grant.grantId,
                expiresAtWallMs = grant.expiresAtWallMs,
                grantCreatedAtWallMs = grant.createdAtWallMs,
            )
        }

        internal fun clearAutonomousGuideGrant() {
            syncAutonomousGuideGrant(null, null)
        }

        /**
         * Clears explicitly user-stopped autonomous grant keys for [accountIdentity] (e.g. on
         * account sign-out), or all accounts when null. Never called merely on bot switch or
         * transport reconnect.
         */
        internal fun clearStoppedAutonomousGrants(accountIdentity: String? = null) {
            val changed =
                synchronized(stoppedStoreLock) {
                    val prefs = stoppedAutonomousPrefs
                    if (prefs != null) {
                        val prefix = guidePausePrefix(accountIdentity)
                        prefs.all.keys
                            .filter { it.startsWith(prefix) }
                            .forEach { autonomousPauses?.forget(it) }
                    } else if (accountIdentity == null) {
                        pendingClearAllStopped = true
                        pendingStoppedClears.clear()
                    } else if (!pendingClearAllStopped) {
                        pendingStoppedClears.add(accountIdentity)
                    }
                    val removed =
                        if (accountIdentity == null) {
                            val hadKeys = stoppedAutonomousKeys.isNotEmpty()
                            stoppedAutonomousKeys.clear()
                            hadKeys
                        } else {
                            val prefix = "$accountIdentity\u0000"
                            stoppedAutonomousKeys.removeIf { it.startsWith(prefix) }
                        }
                    if (removed) persistStoppedAutonomousKeys()
                    removed
                }
            if (changed) bumpStoppedAutonomousRevision()
        }

        internal fun markAutonomousStopKey(stopKey: String): Boolean {
            val (added, saved) =
                synchronized(stoppedStoreLock) {
                    val changed = stoppedAutonomousKeys.add(stopKey)
                    changed to persistStoppedAutonomousKeys()
                }
            if (added) bumpStoppedAutonomousRevision()
            return saved
        }

        internal fun isAutonomousStopKeyRecorded(stopKey: String): Boolean = stopKey in stoppedAutonomousKeys
    }

    private class Task(
        val target: PhoneAssistTarget?,
        val reply: String?,
        val replySource: PhoneAssistReplySource? = null,
        val owner: DashboardAccount,
        val client: ScreenGuideSession?,
        var durationMs: Long?,
        val action: PageTask,
        val grant: GuideGrant?,
        val eligible: Set<String>,
        val systemUiPackages: Set<String>,
        val imePackage: String?,
        val settingsPackages: Set<String> = emptySet(),
        val autonomous: Boolean = false,
        val autonomousStopKey: String? = null,
        val expiresAtWallMs: Long? = null,
    ) {
        val opened = SystemClock.elapsedRealtime()
        val authentication = owner.api.nativeGateway.authenticationGeneration
        var revocation: kotlinx.coroutines.DisposableHandle? = null
        var replyAccessRevocation: kotlinx.coroutines.DisposableHandle? = null

        // Exists only during one authorized call. No tree or page history is kept here.
        var window: GuideVisualOwner? = null
        var reachedTarget = false
        var approvedWindow: Int? = null
        var reading: PageCollection? = null
    }

    private var task by mutableStateOf<Task?>(null)
    internal val guiding: Boolean get() = task?.grant != null
    internal val activeGuideToken: Any? get() = task?.client
    internal val activeGuideSource: GuideSource? get() = task?.client?.source
    private var nextPauseEpoch = 0L
    internal var guidePauseEpoch by mutableLongStateOf(0L)
        private set
    internal var guidePaused by mutableStateOf(false)
        private set
    internal var guidePauseReason by mutableStateOf<GuidePauseReason?>(null)
        private set
    internal val touchYield =
        TouchYieldController(ScreenActionLedger(clockMs = SystemClock::uptimeMillis)) { state ->
            onTouchYieldStateChanged(state)
        }
    private val touchYieldSentinel by lazy(LazyThreadSafetyMode.NONE) {
        TouchYieldSentinelOverlay(
            service = this,
            windowManagerProvider = { getSystemService(WindowManager::class.java) ?: visualWindows },
            onOutsideTouch = { touchYield.onOutsideTouch() },
        )
    }
    private var resumeClickGraceUntilMs = 0L
    private var lastResumeAtMs = 0L

    @Volatile
    private var lastMonitorEnabled = false

    @Volatile
    private var lastMonitorEnabledAtMs = 0L

    @Volatile
    private var lastWindowStateChangedAtMs = 0L

    @Volatile
    private var lastWindowChangedPkg: String? = null

    private val recentScrollEvents = ArrayDeque<ScrollEventFact>()

    internal fun scrollEventsSince(uptimeMs: Long): List<ScrollEventFact> {
        check(Looper.myLooper() == Looper.getMainLooper())
        return recentScrollEvents.filter { it.uptimeMs >= uptimeMs }
    }

    private var overlay: PhoneAssistOverlay? = null
    private val handler = Handler(Looper.getMainLooper())
    private val nextPage = Runnable { task?.let { collectPage(it) } }
    private val expire = Runnable { finishSession() }
    private val refresh = Runnable { updateTarget() }

    // Revocation and lock checks need no accessibility events and never examine foreground content.
    private val checkGrant =
        object : Runnable {
            override fun run() {
                val current = task?.takeIf { it.grant != null } ?: return
                if (!permitted(current)) return finishSessionInternal(markAutonomousStopped = false)
                handler.postDelayed(this, 1000L)
            }
        }
    private var screenOff: AutoCloseable? = null
    private var userPresentReceiver: BroadcastReceiver? = null
    private var packageChangesReceiver: BroadcastReceiver? = null
    private val shortcut =
        object : AccessibilityButtonController.AccessibilityButtonCallback() {
            override fun onClicked(controller: AccessibilityButtonController) {
                val pending = task
                if (pending?.client != null) {
                    finishSession()
                    return
                }
                if (pending?.reply == null && !PhoneAssist.policy(this@PhoneAssistService).canUseShortcut) {
                    PhoneAssist.notice(this@PhoneAssistService, "请在「自动化 → 提取页面文字」开启快捷按钮")
                    return
                }
                if (pending == null) readCurrentPage() else applyTask(pending)
            }
        }

    override fun onServiceConnected() {
        super.onServiceConnected()
        initStoppedAutonomousStore(this)
        if (active !== this) active?.finishSessionInternal(markAutonomousStopped = false)
        active = this
        bumpActiveRevision()
        accessibilityButtonController.registerAccessibilityButtonCallback(shortcut, handler)
        if (screenOff == null) {
            screenOff = phoneLock.observe { finishSessionInternal(markAutonomousStopped = false) }
        }
        if (userPresentReceiver == null) {
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(
                        context: Context,
                        intent: Intent,
                    ) {
                        if (intent.action == Intent.ACTION_USER_PRESENT) {
                            handler.post { applyAutonomousDesired() }
                        }
                    }
                }
            runCatching {
                registerReceiver(
                    receiver,
                    IntentFilter(Intent.ACTION_USER_PRESENT),
                    Context.RECEIVER_NOT_EXPORTED,
                )
                userPresentReceiver = receiver
            }
        }
        if (packageChangesReceiver == null) {
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(
                        context: Context,
                        intent: Intent,
                    ) {
                        invalidateSettingsPackagesCache()
                    }
                }
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_PACKAGE_ADDED)
                    addAction(Intent.ACTION_PACKAGE_REMOVED)
                    addAction(Intent.ACTION_PACKAGE_REPLACED)
                    addAction(Intent.ACTION_PACKAGE_CHANGED)
                    addDataScheme("package")
                }
            runCatching {
                registerReceiver(
                    receiver,
                    filter,
                    Context.RECEIVER_NOT_EXPORTED,
                )
                packageChangesReceiver = receiver
            }
        }
        applyAutonomousDesired()
    }

    private fun applyAutonomousDesired() {
        if (active !== this) return
        val spec = autonomousDesired
        if (spec == null) {
            if (task?.autonomous == true) finishSessionInternal(markAutonomousStopped = false)
            return
        }
        val stopKey = spec.stopKey()
        if (stopKey in stoppedAutonomousKeys) {
            if (task?.autonomous == true) finishSessionInternal(markAutonomousStopped = false)
            return
        }
        if (!spec.stillCurrent(force = true) ||
            spec.expiresAtWallMs != null &&
            System.currentTimeMillis() >= spec.expiresAtWallMs
        ) {
            autonomousDesired = null
            if (task?.autonomous == true) finishSessionInternal(markAutonomousStopped = false)
            return
        }
        val account = DashboardSessions.get(this).account
        if (account !== spec.source.account || !spec.source.authorized() || !unlocked()) {
            if (task?.autonomous == true) finishSessionInternal(markAutonomousStopped = false)
            return
        }
        val systemUiPkgs = phoneAssistSystemUiPackages(this)
        val resolvedGrant = spec.grant.resolveForDevice(packageName, systemUiPkgs)
        if (!resolvedGrant.valid || resolvedGrant.allowSystemUi || resolvedGrant.allowSystemUiControl) {
            if (task?.autonomous == true) finishSessionInternal(markAutonomousStopped = false)
            return
        }
        val existing = task
        if (existing != null) {
            val unchanged =
                existing.autonomous &&
                    existing.client?.source?.account === spec.source.account &&
                    existing.client?.source?.profile == spec.source.profile &&
                    existing.client?.source?.authentication == spec.source.authentication &&
                    existing.client?.source?.access === spec.source.access &&
                    existing.grant == resolvedGrant &&
                    existing.expiresAtWallMs == spec.expiresAtWallMs &&
                    existing.autonomousStopKey == stopKey
            if (!shouldReplaceTaskForAutonomous(existing.autonomous, unchanged)) return
            // Tear down any prior autonomous or conflicting manual GuideSetup session before
            // begin() registers a fresh PhoneComputerAccess instance.
            finishSessionInternal(markAutonomousStopped = false)
        }
        val session = ScreenGuideSession(this, spec.source, resolvedGrant, autonomous = true)
        begin(
            target = null,
            reply = null,
            client = session,
            autonomous = true,
            autonomousStopKey = stopKey,
            expiresAtWallMs = spec.expiresAtWallMs,
        )
    }

    internal fun begin(
        target: PhoneAssistTarget?,
        reply: String?,
        client: ScreenGuideSession? = null,
        action: PageTask = PageTask.Excerpt,
        autonomous: Boolean = false,
        autonomousStopKey: String? = null,
        expiresAtWallMs: Long? = null,
        replySource: PhoneAssistReplySource? = null,
    ): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val account = DashboardSessions.get(this).account ?: return false
        val policy = PhoneAssist.policy(this)
        if (active !== this || task != null) return false
        val grant = client?.grant?.let { it.copy(apps = it.apps.toSet(), controls = it.controls.toSet()) }
        if (client == null && (target == null || !policy.permitsTask(reply))) return false
        if (client == null &&
            reply != null &&
            (replySource == null || replySource.reply != reply || !replySource.isAuthorized(account, policy))
        ) {
            return false
        }
        if (client != null && (reply != null || client.source.account !== account || !client.source.authorized())) return false
        if (!unlocked() || grant != null && !grant.valid) return false
        if (expiresAtWallMs != null && System.currentTimeMillis() >= expiresAtWallMs) return false
        val systemUiPackages = phoneAssistSystemUiPackages(this)
        val imePackage = phoneAssistImePackage(this)
        val settingsPackages = phoneAssistSettingsPackages(this)
        val homePackages = phoneAssistHomePackages(this)
        val hardBlocked = phoneAssistHardSecurityPackages() + settingsPackages + setOfNotNull(imePackage)
        // Check the component without loading and sorting labels for every installed app.
        val launchers =
            phoneAssistLaunchers(
                this,
                allowSelfApp = grant?.allowSelfApp == true,
                allowSystemUi = grant?.allowSystemUi == true,
            )
        if (target != null) {
            if (grant?.canRead(target.pkg) == false) return false
            val found =
                launchers.any {
                    it.activityInfo.packageName == target.pkg && it.activityInfo.name == target.component.className
                }
            if (!found) return false
        }
        val eligible =
            if (grant == null) {
                emptySet()
            } else {
                buildSet {
                    addAll(launchers.map { it.activityInfo.packageName })
                    addAll(homePackages)
                    if (grant.allowSelfApp) add(packageName)
                    if (grant.allowSystemUi) addAll(systemUiPackages)
                    removeAll(hardBlocked)
                }
            }
        val duration = policy.taskDuration(grant)
        val current =
            Task(
                target = target,
                reply = reply,
                replySource = replySource,
                owner = account,
                client = client,
                durationMs = duration,
                action = action,
                grant = grant,
                eligible = eligible,
                systemUiPackages = systemUiPackages,
                imePackage = imePackage,
                settingsPackages = settingsPackages,
                autonomous = autonomous,
                autonomousStopKey = autonomousStopKey,
                expiresAtWallMs = expiresAtWallMs,
            )
        task = current
        if (duration != null) {
            if (reply != null && replySource != null) {
                current.revocation =
                    replySource.onRevoked {
                        handler.post { if (task === current) finishInvalidReplyFill() }
                    }
                current.replyAccessRevocation =
                    replySource.profileAccess.onRevoked {
                        handler.post { if (task === current) finishInvalidReplyFill() }
                    }
                if (task !== current || !replySource.isAuthorized(account, policy)) {
                    if (task === current) finishInvalidReplyFill()
                    return false
                }
            }
            handler.postDelayed(expire, duration)
            scheduleRefresh(250L)
        } else {
            requireNotNull(client)
            lastResumeAtMs = SystemClock.uptimeMillis()
            lastMonitorEnabled = false
            lastMonitorEnabledAtMs = 0L
            lastWindowStateChangedAtMs = 0L
            lastWindowChangedPkg = null
            current.revocation =
                client.source.access.onRevoked {
                    handler.post { closeTask(client, userInitiated = false) }
                }
            val pauseRecord =
                client.grant.autonomousPauseKey
                    ?.takeIf { autonomous }
                    ?.let { requireNotNull(autonomousPauses).record(it) }
            client.onArrived(pauseRecord)
            if (task !== current) return false
            handler.postDelayed(checkGrant, 1000L)
        }
        return true
    }

    private fun scheduleRefresh(delayMs: Long) {
        handler.removeCallbacks(refresh)
        handler.postDelayed(refresh, delayMs)
    }

    /** A new call acquires the foreground afresh. Returning to idle always drops its window. */
    internal fun guideFocus(
        client: ScreenGuideSession,
        acquire: Boolean = false,
    ): GuideWindow? = (guideFocusWithOutcome(client, acquire) as? ForegroundFocusOutcome.Window)?.window

    internal fun guideFocusWithOutcome(
        client: ScreenGuideSession,
        acquire: Boolean = false,
    ): ForegroundFocusOutcome {
        val current =
            task?.takeIf { it.client === client }
                ?: return ForegroundFocusOutcome.Rejected(ScreenReadRejection.Restricted)
        current.window = null
        if (!acquire) {
            return ForegroundFocusOutcome.Rejected(ScreenReadRejection.Unavailable)
        }
        val isPermitted = permitted(current)
        val follows = client.followsWindows
        if (!isPermitted || !follows) {
            return ForegroundFocusOutcome.Rejected(
                classifyInactiveWindowRejection(
                    followsWindows = follows,
                    permitted = isPermitted,
                    paused = touchYield.isPaused,
                ),
            )
        }
        var rejection = ScreenReadRejection.Unavailable
        val root =
            activeRoot(strict = true, onRejection = { rejection = it })
                ?: return ForegroundFocusOutcome.Rejected(rejection)
        return try {
            val rawPkg = root.packageName?.toString()
            val page = approved(current, root)
            if (page != null) {
                current.window = GuideVisualOwner(page, Any())
                ForegroundFocusOutcome.Window(page)
            } else {
                val reason =
                    classifyForegroundWindowRejection(
                        unlocked = true,
                        permitted = true,
                        focusedSystemWindow = false,
                        allowSystemUi = current.grant?.allowSystemUi == true,
                        hasActiveWindow = true,
                        hasValidRoot = true,
                        rawPackage = rawPkg,
                        approvedPackage = null,
                    ) ?: ScreenReadRejection.Unavailable
                ForegroundFocusOutcome.Rejected(reason)
            }
        } finally {
            root.recycle()
        }
    }

    /** Pure read-only foreground peek for `list_apps`; never mutates [Task.window], focus, or binding. */
    internal fun peekAuthorizedForegroundPackage(client: ScreenGuideSession): String? {
        if (Looper.myLooper() != Looper.getMainLooper()) return null
        val current = task?.takeIf { it.client === client } ?: return null
        if (!client.followsWindows || !permitted(current)) return null
        return foreground(current)?.pkg
    }

    /** Single atomic read-only pre-launch check; captures window-identity baseline or refuses before launch. */
    internal fun prepareLaunchForeground(
        client: ScreenGuideSession,
        targetPkg: String,
    ): PreLaunchForegroundDecision {
        if (Looper.myLooper() != Looper.getMainLooper()) return PreLaunchForegroundDecision.Blocked
        val current = task?.takeIf { it.client === client } ?: return PreLaunchForegroundDecision.Blocked
        if (!client.followsWindows || !permitted(current)) return PreLaunchForegroundDecision.Blocked
        return readStrictLaunchWindowState(current) { window, rawPkg, focusedSystemWindowPresent, authorizedPkg ->
            val windowId =
                window?.let { runCatching { it.id }.getOrDefault(UNDEFINED_ACCESSIBILITY_WINDOW_ID) }
                    ?: UNDEFINED_ACCESSIBILITY_WINDOW_ID
            decidePreLaunchForeground(
                targetPkg = targetPkg,
                rawForegroundPkg = rawPkg,
                rawWindowId = windowId,
                focusedSystemWindowPresent = focusedSystemWindowPresent,
                authorizedForegroundPkg = authorizedPkg,
            )
        } ?: PreLaunchForegroundDecision.Proceed(LaunchForegroundBaseline(null, UNDEFINED_ACCESSIBILITY_WINDOW_ID))
    }

    /** Strictly read-only snapshot of the active window package (used by device tests). */
    internal fun captureInitialLaunchForegroundPackage(client: ScreenGuideSession): String? {
        if (Looper.myLooper() != Looper.getMainLooper()) return null
        val current = task?.takeIf { it.client === client } ?: return null
        if (!client.followsWindows || !permitted(current)) return null
        return readStrictLaunchWindowState(current) { _, rawPkg, focusedSystemWindowPresent, _ ->
            if (focusedSystemWindowPresent && current.grant?.allowSystemUi != true) null else rawPkg
        }
    }

    /** Strictly read-only readiness probe for an explicitly requested and authorized launch target. */
    internal fun observeLaunchForeground(
        client: ScreenGuideSession,
        targetPkg: String,
        baseline: LaunchForegroundBaseline,
    ): LaunchForegroundObservation {
        if (Looper.myLooper() != Looper.getMainLooper()) return LaunchForegroundObservation.TargetBlocked
        val current = task?.takeIf { it.client === client } ?: return LaunchForegroundObservation.TargetBlocked
        if (!client.followsWindows || !permitted(current)) return LaunchForegroundObservation.TargetBlocked
        return readStrictLaunchWindowState(current) { window, rawPkg, focusedSystemWindowPresent, authorizedPkg ->
            val windowId =
                window?.let { runCatching { it.id }.getOrDefault(UNDEFINED_ACCESSIBILITY_WINDOW_ID) }
                    ?: UNDEFINED_ACCESSIBILITY_WINDOW_ID
            classifyLaunchForegroundObservation(
                targetPkg = targetPkg,
                baseline = baseline,
                rawForegroundPkg = rawPkg,
                rawWindowId = windowId,
                focusedSystemWindowPresent = focusedSystemWindowPresent,
                authorizedForegroundPkg = authorizedPkg,
            )
        } ?: LaunchForegroundObservation.Pending
    }

    private inline fun <T> readStrictLaunchWindowState(
        current: Task,
        use: (
            window: AccessibilityWindowInfo?,
            rawPkg: String?,
            focusedSystemWindowPresent: Boolean,
            authorizedPkg: String?,
        ) -> T,
    ): T? {
        val layers = runCatching { windows }.getOrNull() ?: return null
        try {
            val activeSystem =
                layers
                    .filter {
                        runCatching {
                            it.type == AccessibilityWindowInfo.TYPE_SYSTEM &&
                                (it.isFocused || it.isActive) &&
                                it.displayId == Display.DEFAULT_DISPLAY
                        }.getOrDefault(false)
                    }.sortedByDescending { runCatching { it.layer }.getOrDefault(Int.MIN_VALUE) }
            val focusedSystem =
                activeSystem.firstOrNull { runCatching { it.isActive && it.isFocused }.getOrDefault(false) }
                    ?: activeSystem.firstOrNull { runCatching { it.isFocused }.getOrDefault(false) }
                    ?: activeSystem.firstOrNull()
            if (focusedSystem != null) {
                if (current.grant?.allowSystemUi != true) {
                    return use(focusedSystem, null, true, null)
                }
                val root = runCatching { focusedSystem.root }.getOrNull()
                return try {
                    val validRoot = root?.takeIf { runCatching { it.windowId == focusedSystem.id }.getOrDefault(false) }
                    val rawPkg = validRoot?.let { runCatching { it.packageName?.toString() }.getOrNull() }
                    val approvedPkg = validRoot?.let { runCatching { approved(current, it)?.pkg }.getOrNull() }
                    use(focusedSystem, rawPkg, true, approvedPkg)
                } finally {
                    runCatching { root?.recycle() }
                }
            }
            val apps =
                layers.filter {
                    runCatching {
                        it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                            it.displayId == Display.DEFAULT_DISPLAY
                    }.getOrDefault(false)
                }
            val window =
                apps.firstOrNull { runCatching { it.isActive && it.isFocused }.getOrDefault(false) }
                    ?: apps.firstOrNull { runCatching { it.isFocused }.getOrDefault(false) }
                    ?: apps.firstOrNull { runCatching { it.isActive }.getOrDefault(false) }
                    ?: return use(null, null, false, null)
            val root = runCatching { window.root }.getOrNull()
            return try {
                val validRoot = root?.takeIf { runCatching { it.windowId == window.id }.getOrDefault(false) }
                val rawPkg = validRoot?.let { runCatching { it.packageName?.toString() }.getOrNull() }
                val approvedPkg = validRoot?.let { runCatching { approved(current, it)?.pkg }.getOrNull() }
                use(window, rawPkg, false, approvedPkg)
            } finally {
                runCatching { root?.recycle() }
            }
        } finally {
            layers.forEach { runCatching { it.recycle() } }
        }
    }

    internal fun resumeGuide(): Boolean = resumeGuide(expectedToken = null, expectedPauseEpoch = null)

    internal fun resumeGuide(
        expectedToken: Any?,
        expectedPauseEpoch: Long? = null,
    ): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val current = task ?: return false
        val client = current.client ?: return false
        val matchesTicket =
            matchesGuidePauseTicket(
                currentToken = client,
                currentPaused = guidePaused,
                currentPauseEpoch = guidePauseEpoch,
                expectedToken = expectedToken,
                expectedPauseEpoch = expectedPauseEpoch,
            )
        if (!guidePaused || !matchesTicket || !grantPermits(client, force = true) || !permitted(current)) return false
        // Ignore only trailing semantic Click events of the user's own Resume tap in Hermes/SystemUI,
        // and treat self-app Scroll events (when sentinel is attached) as programmatic unless user input happens after resume.
        val now = SystemClock.uptimeMillis()
        val previousLastResumeAtMs = lastResumeAtMs
        resumeClickGraceUntilMs = now + RESUME_UI_CLICK_GRACE_MS
        lastResumeAtMs = now
        val resumed = client.resumeFromUser()
        if (!resumed && task?.client === client) {
            resumeClickGraceUntilMs = 0L
            lastResumeAtMs = previousLastResumeAtMs
        }
        return resumed
    }

    private fun onTouchYieldStateChanged(state: TouchYieldState) {
        val wasPaused = guidePaused
        if (state.paused) {
            if (!wasPaused) {
                guidePauseEpoch = ++nextPauseEpoch
            }
        } else {
            guidePauseEpoch = 0L
        }
        guidePaused = state.paused
        guidePauseReason = state.pauseReason
        val enabled = state.monitorEnabled && active === this && task?.client != null
        val wasMonitorEnabled = lastMonitorEnabled
        lastMonitorEnabled = enabled
        if (enabled && !wasMonitorEnabled) {
            lastMonitorEnabledAtMs = SystemClock.uptimeMillis()
        }
        touchYieldSentinel.setMonitoringEnabled(enabled)
        task?.client?.onTouchYieldStateChanged(state)
    }

    internal fun finishSession() {
        finishSessionInternal(markAutonomousStopped = true)
    }

    internal fun finishSession(expectedToken: Any?): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!matchesGuideToken(task?.client, expectedToken)) return false
        finishSessionInternal(markAutonomousStopped = true)
        return true
    }

    private fun finishSessionInternal(markAutonomousStopped: Boolean) {
        val ended = task
        task = null
        resumeClickGraceUntilMs = 0L
        lastResumeAtMs = 0L
        lastMonitorEnabled = false
        lastMonitorEnabledAtMs = 0L
        lastWindowStateChangedAtMs = 0L
        lastWindowChangedPkg = null
        recentScrollEvents.clear()
        guidePauseEpoch = 0L
        val stopSaved =
            if (markAutonomousStopped && ended?.autonomous == true && ended.autonomousStopKey != null) {
                markAutonomousStopKey(ended.autonomousStopKey)
            } else {
                null
            }
        touchYield.onSessionStopped(stopSaved)
        touchYieldSentinel.setMonitoringEnabled(false)
        ended?.revocation?.dispose()
        ended?.replyAccessRevocation?.dispose()
        ended?.replySource?.let(PhoneAssist::finishReplyFill)
        handler.removeCallbacks(checkGrant)
        handler.removeCallbacks(expire)
        handler.removeCallbacks(refresh)
        overlay?.remove()
        overlay = null
        handler.removeCallbacks(nextPage)
        ended?.client?.onClosed()
    }

    internal fun closeTask(
        client: ScreenGuideSession,
        userInitiated: Boolean = true,
    ) {
        if (task?.client === client) finishSessionInternal(markAutonomousStopped = userInitiated)
    }

    internal fun restrict(policy: PhoneAssistPolicy) {
        val current = task ?: return
        if (!permitted(current, policy)) {
            if (current.reply != null && !policy.canFill) {
                finishInvalidReplyFill()
            } else {
                finishSessionInternal(markAutonomousStopped = false)
            }
            return
        }
        val duration = current.durationMs?.let(policy::effectiveDuration) ?: return
        current.durationMs = duration
        handler.removeCallbacks(expire)
        handler.postDelayed(expire, duration - (SystemClock.elapsedRealtime() - current.opened))
    }

    internal fun restrictReplyFill(source: PhoneAssistReplySource? = null) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { restrictReplyFill(source) }
            return
        }
        val current = task ?: return
        if (current.reply != null && (source == null || current.replySource === source) && !permitted(current)) {
            finishInvalidReplyFill()
        }
    }

    private fun finishInvalidReplyFill() {
        finishSessionInternal(markAutonomousStopped = false)
        PhoneAssist.notice(this, getString(R.string.reply_fill_source_changed))
    }

    private fun finishIfPermittedDenied(current: Task): Boolean {
        val policy = PhoneAssist.policy(this)
        if (permitted(current, policy)) return false
        if (current.reply != null &&
            current.replySource?.isAuthorized(DashboardSessions.get(this).account, policy) != true
        ) {
            finishInvalidReplyFill()
        } else {
            finishSession()
        }
        return true
    }

    internal fun grantPermits(
        client: ScreenGuideSession,
        force: Boolean = false,
    ): Boolean {
        val key = client.grant.autonomousPauseKey ?: return true
        if (!client.autonomous) return true
        val spec = autonomousDesired ?: return false
        return task?.client === client && spec.grant.autonomousPauseKey == key && spec.stillCurrent(force)
    }

    private fun permitted(
        current: Task,
        policy: PhoneAssistPolicy = PhoneAssist.policy(this),
    ): Boolean =
        active === this &&
            task === current &&
            unlocked() &&
            DashboardSessions.get(this).account === current.owner &&
            current.owner.api.nativeGateway.authenticationGeneration == current.authentication &&
            current.client?.source?.authorized() != false &&
            (current.client == null || grantPermits(current.client)) &&
            (current.grant != null || policy.permitsTask(current.reply)) &&
            (current.reply == null || current.replySource?.isAuthorized(DashboardSessions.get(this).account, policy) == true) &&
            (
                current.durationMs?.let { SystemClock.elapsedRealtime() - current.opened in 0L until policy.effectiveDuration(it) }
                    ?: (
                        current.grant != null &&
                            current.grant == current.client?.grant &&
                            (current.expiresAtWallMs == null || System.currentTimeMillis() < current.expiresAtWallMs)
                    )
            )

    private val phoneLock by lazy { AndroidPhoneLock(this) }

    private fun unlocked() = phoneLock.unlocked()

    internal fun permitsControl(
        client: ScreenGuideSession,
        step: PhoneStep,
        pkg: String,
        window: Int,
    ): Boolean {
        val current = task?.takeIf { it.client === client } ?: return false
        val grant = current.grant ?: return false
        if (guidePaused || !client.handsOn || !permitted(current)) return false
        val liveIme = phoneAssistImePackage(this) ?: current.imePackage
        val liveSettings = current.settingsPackages + phoneAssistSettingsPackages(this)
        val access =
            evaluateScreenPackageAccess(
                pkg = pkg,
                grant = grant,
                selfPackage = packageName,
                systemUiPackages = current.systemUiPackages + liveSettings,
                imePackage = liveIme,
                settingsPackages = liveSettings,
            )
        if (!access.canControl || !grant.allowsStep(pkg, step)) return false
        val expected = GuideWindow(pkg, window)
        return current.window?.page == expected &&
            foreground(current) == expected &&
            client.handsOn &&
            permitted(current)
    }

    // Reuse a single display-bound context. Creating one per validation registers additional window tokens.
    internal val visualWindows: WindowManager? by lazy(LazyThreadSafetyMode.NONE) {
        val display = getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return@lazy null
        createWindowContext(display, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
            .getSystemService(WindowManager::class.java)
    }

    internal fun visualOwner(client: ScreenGuideSession): GuideVisualOwner? {
        if (Looper.myLooper() != Looper.getMainLooper() || !client.followsWindows) return null
        val current = task?.takeIf { it.client === client } ?: return null
        return current.window?.takeIf { permitted(current) }
    }

    private fun approved(
        current: Task,
        root: AccessibilityNodeInfo,
    ): GuideWindow? {
        val pkg = root.packageName?.toString() ?: return null
        val grant = current.grant ?: return null
        if (pkg !in current.eligible || root.sensitive()) return null
        val liveIme = phoneAssistImePackage(this) ?: current.imePackage
        val liveSettings = current.settingsPackages + phoneAssistSettingsPackages(this)
        val access =
            evaluateScreenPackageAccess(
                pkg = pkg,
                grant = grant,
                selfPackage = packageName,
                systemUiPackages = current.systemUiPackages + liveSettings,
                imePackage = liveIme,
                settingsPackages = liveSettings,
            )
        if (!access.canRead) return null
        return GuideWindow(pkg, root.windowId)
    }

    private fun foreground(current: Task): GuideWindow? {
        val root = activeRoot(strict = true) ?: return null
        return try {
            approved(current, root)
        } finally {
            root.recycle()
        }
    }

    internal fun <T : Any> withTargetRoot(
        client: ScreenGuideSession,
        onRejection: ((ScreenReadRejection) -> Unit)? = null,
        use: (AccessibilityNodeInfo, (ScreenReadRejection) -> Unit) -> T?,
    ): T? {
        check(Looper.myLooper() == Looper.getMainLooper())
        var reportedRejection: ScreenReadRejection? = null
        val reportRejection: (ScreenReadRejection) -> Unit = { reason ->
            val merged = reportedRejection?.let { mergeForegroundRejection(it, reason) } ?: reason
            if (merged != reportedRejection) {
                reportedRejection = merged
                onRejection?.invoke(merged)
            }
        }
        val current = task?.takeIf { it.client === client }
        val follows = current != null && client.followsWindows
        val isPermitted = current != null && permitted(current)
        if (!follows || !isPermitted) {
            reportRejection(
                classifyInactiveWindowRejection(
                    followsWindows = follows,
                    permitted = isPermitted,
                    paused = touchYield.isPaused,
                ),
            )
            return null
        }
        val expected =
            visualOwner(client) ?: run {
                reportRejection(
                    classifyInactiveWindowRejection(
                        followsWindows = client.followsWindows,
                        permitted = permitted(current),
                        paused = touchYield.isPaused,
                    ),
                )
                return null
            }
        val root = activeRoot(strict = true, onRejection = reportRejection) ?: return null
        return try {
            val liveApproved = approved(current, root)
            if (liveApproved == null) {
                val reason =
                    classifyForegroundWindowRejection(
                        unlocked = true,
                        permitted = true,
                        focusedSystemWindow = false,
                        allowSystemUi = current.grant?.allowSystemUi == true,
                        hasActiveWindow = true,
                        hasValidRoot = true,
                        rawPackage = root.packageName?.toString(),
                        approvedPackage = null,
                    ) ?: ScreenReadRejection.Unavailable
                reportRejection(reason)
                return null
            }
            if (liveApproved != expected.page) {
                reportRejection(ScreenReadRejection.Unavailable)
                return null
            }
            val result = use(root, reportRejection) ?: return null
            if (visualOwner(client) == expected) return result
            val postPermitted = permitted(current)
            val postFollows = client.followsWindows
            reportRejection(
                classifyInactiveWindowRejection(
                    followsWindows = postFollows,
                    permitted = postPermitted,
                    paused = touchYield.isPaused,
                ),
            )
            return null
        } finally {
            root.recycle()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val current = task ?: return
        val type = event?.eventType ?: return
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) {
            lastWindowStateChangedAtMs = SystemClock.uptimeMillis()
            lastWindowChangedPkg = event.packageName?.toString()
            if (current.client == null) {
                scheduleRefresh(0L)
            } else {
                // Navigation invalidates the current observation, never the user's grant,
                // and never auto-resumes a paused session.
                val previous = current.window
                if (previous != null && previous.page != foreground(current)) current.window = null
                current.client.onWindowStateChanged()
            }
            return
        }
        if (current.client == null || guidePaused || !touchYield.isMonitorEnabled) return
        val kind = semanticInteractionKindForEvent(type) ?: return
        val eventPkg = event.packageName?.toString()
        val now = SystemClock.uptimeMillis()
        val sentinelAttachedBefore = touchYieldSentinel.isAttached
        val lastWindowStateChangedAtBefore = lastWindowStateChangedAtMs
        val lastWindowChangedPkgBefore = lastWindowChangedPkg
        val lastResumeAtBefore = lastResumeAtMs
        val lastMonitorEnabledAtBefore = lastMonitorEnabledAtMs
        val lastSelfInteractionAtBefore = lastSelfAppUserInteractionAtMs
        val soleFocusedTrackedSelfAppWindow =
            kind == SemanticInteractionKind.Scroll &&
                sentinelAttachedBefore &&
                eventPkg == packageName &&
                isSoleFocusedTrackedSelfAppScrollWindow(event.windowId)
        if (shouldIgnoreSelfAppSemanticEvent(
                kind = kind,
                eventPkg = eventPkg,
                selfPkg = packageName,
                sentinelAttached = sentinelAttachedBefore,
                nowUptimeMs = now,
                resumeClickGraceUntilMs = resumeClickGraceUntilMs,
                lastResumeAtMs = lastResumeAtBefore,
                lastSelfAppInteractionAtMs = lastSelfInteractionAtBefore,
                lastMonitorEnabledAtMs = lastMonitorEnabledAtBefore,
                isSoleFocusedTrackedSelfAppWindow = soleFocusedTrackedSelfAppWindow,
            )
        ) {
            return
        }
        val bounds = event.extractTouchYieldBounds()
        val eventWindowId = event.windowId.takeIf { it != UNDEFINED_ACCESSIBILITY_WINDOW_ID && it >= 0 }
        if (shouldIgnorePostClickZeroDeltaScroll(
                kind = kind,
                sentinelAttached = sentinelAttachedBefore,
                eventPkg = eventPkg,
                selfPkg = packageName,
                scrollDeltaX = event.scrollDeltaX,
                scrollDeltaY = event.scrollDeltaY,
                nowUptimeMs = now,
                lastAction = touchYield.lastSettledActionSnapshot(),
                eventWindowId = eventWindowId,
                eventBounds = bounds,
            )
        ) {
            return
        }
        val activeCountBefore = touchYield.activeLedgerCount()
        val pausedBySemantic = touchYield.onSemanticInteraction(kind, eventPkg, bounds)
        if (pausedBySemantic && TouchYieldDiagnosticsSink.isEnabled(this)) {
            val lastActionBefore = touchYield.lastActionSnapshot()
            val diag =
                buildTouchYieldPauseDiagnostic(
                    reason = (touchYield.pauseReason ?: GuidePauseReason.UserInteraction).wireName,
                    interactionKind = kind,
                    eventType = type,
                    eventPkg = eventPkg,
                    selfPkg = packageName,
                    targetPkg = current.window?.page?.pkg ?: current.target?.pkg,
                    systemUiPackages = current.systemUiPackages,
                    imePackage = phoneAssistImePackage(this) ?: current.imePackage,
                    hasBounds = bounds != null,
                    sentinelAttachedBefore = sentinelAttachedBefore,
                    ledgerActiveCount = activeCountBefore,
                    msSinceWindowChange = elapsedSinceOrNull(now, lastWindowStateChangedAtBefore),
                    windowChangePkg = lastWindowChangedPkgBefore,
                    msSinceResume = elapsedSinceOrNull(now, lastResumeAtBefore),
                    msSinceSelfInteraction = elapsedSinceOrNull(now, lastSelfInteractionAtBefore),
                    msSinceLastAction = lastActionBefore?.let { elapsedSinceOrNull(now, it.updatedAtMs) },
                    lastActionKind = lastActionBefore?.kind,
                    lastActionPkg = lastActionBefore?.packageName,
                    scrollDeltaX = event.scrollDeltaX,
                    scrollDeltaY = event.scrollDeltaY,
                    eventBounds = bounds,
                    lastActionBounds = lastActionBefore?.bounds,
                    eventWindowId = eventWindowId,
                    lastActionWindowId = lastActionBefore?.windowId,
                )
            touchYield.recordPauseDiagnostic(diag)
            TouchYieldDiagnosticsSink.emit(this, diag)
        } else if (!pausedBySemantic && type == AccessibilityEvent.TYPE_VIEW_SCROLLED && !guidePaused) {
            if (recentScrollEvents.size >= MAX_RECENT_SCROLL_EVENTS) {
                recentScrollEvents.removeFirst()
            }
            val eventTimeMs = event.eventTime
            recentScrollEvents.addLast(
                ScrollEventFact(
                    uptimeMs = if (eventTimeMs > 0L) eventTimeMs else now,
                    packageName = eventPkg,
                    windowId = event.windowId,
                    sourceBounds = bounds?.let { GuideVisualBox(it.left, it.top, it.right, it.bottom) },
                    scrollDeltaX = event.scrollDeltaX,
                    scrollDeltaY = event.scrollDeltaY,
                ),
            )
        }
    }

    private fun isSoleFocusedTrackedSelfAppScrollWindow(eventWindowId: Int): Boolean {
        if (!hasFocusedTrackedSelfAppWindow()) return false
        val layers = runCatching { windows }.getOrNull() ?: return false
        val snapshots = ArrayList<SelfAppWindowSnapshot>(layers.size)
        try {
            for (layer in layers) {
                val root = runCatching { layer.root }.getOrNull()
                val parent = runCatching { layer.parent }.getOrNull()
                val snapshot =
                    try {
                        runCatching {
                            SelfAppWindowSnapshot(
                                id = layer.id,
                                type = layer.type,
                                packageName = root?.packageName?.toString(),
                                displayId = layer.displayId,
                                hasParent = parent != null,
                                childCount = layer.childCount,
                            )
                        }.getOrNull()
                    } finally {
                        runCatching { root?.recycle() }
                        runCatching { parent?.recycle() }
                    }
                if (snapshot == null) return false
                snapshots.add(snapshot)
            }
        } finally {
            layers.forEach { runCatching { it.recycle() } }
        }
        return isSingleRootSelfAppActivityWindow(eventWindowId, packageName, snapshots)
    }

    private fun elapsedSinceOrNull(
        nowMs: Long,
        timestampMs: Long,
    ): Long? = if (timestampMs > 0L) (nowMs - timestampMs).coerceAtLeast(0L) else null

    override fun onInterrupt() {
        // Android interrupted accessibility feedback. Discard the observation without
        // terminating an independent session. A disconnected service always revokes it.
        val current = task ?: return
        if (current.client == null || !permitted(current)) {
            finishSessionInternal(markAutonomousStopped = false)
        } else {
            current.window = null
        }
    }

    override fun onUnbind(intent: Intent): Boolean {
        disconnect()
        bumpActiveRevision()
        return super.onUnbind(intent)
    }

    private fun disconnect() {
        finishSessionInternal(markAutonomousStopped = false)
        if (active === this) {
            active = null
            SessionBubbleHost.closeIfAccessibilityOverlay()
            accessibilityButtonController.unregisterAccessibilityButtonCallback(shortcut)
        }
        screenOff?.close()
        screenOff = null
        userPresentReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        userPresentReceiver = null
        packageChangesReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        packageChangesReceiver = null
        invalidateSettingsPackagesCache()
        recentScrollEvents.clear()
    }

    override fun onDestroy() {
        disconnect()
        bumpActiveRevision()
        super.onDestroy()
    }

    private fun activeRoot(
        strict: Boolean = false,
        onRejection: ((ScreenReadRejection) -> Unit)? = null,
    ): AccessibilityNodeInfo? =
        withActiveWindow(strict, onRejection) { window ->
            val root = window.root
            if (root == null) {
                onRejection?.invoke(ScreenReadRejection.Unavailable)
                return@withActiveWindow null
            }
            if (root.windowId == window.id) {
                root
            } else {
                root.recycle()
                onRejection?.invoke(ScreenReadRejection.Unavailable)
                null
            }
        }

    private inline fun <T> withActiveWindow(
        strict: Boolean,
        noinline onRejection: ((ScreenReadRejection) -> Unit)? = null,
        use: (AccessibilityWindowInfo) -> T?,
    ): T? {
        if (!unlocked()) {
            onRejection?.invoke(ScreenReadRejection.Restricted)
            return null
        }
        val current = task
        if (current?.grant != null) {
            if (!permitted(current)) {
                onRejection?.invoke(ScreenReadRejection.Restricted)
                return null
            }
            if (!strict || current.client?.followsWindows != true) {
                onRejection?.invoke(ScreenReadRejection.Unavailable)
                return null
            }
        } else if (!PhoneAssist.isServerAllowed(this)) {
            onRejection?.invoke(ScreenReadRejection.Restricted)
            return null
        }
        val layers = windows
        try {
            val allowSystemUi = current?.grant?.allowSystemUi == true
            val activeSystem =
                layers
                    .filter {
                        it.type == AccessibilityWindowInfo.TYPE_SYSTEM &&
                            (it.isFocused || it.isActive) &&
                            (!strict || it.displayId == Display.DEFAULT_DISPLAY)
                    }.sortedByDescending { it.layer }
            val focusedSystem =
                activeSystem.firstOrNull { it.isActive && it.isFocused }
                    ?: activeSystem.firstOrNull { it.isFocused }
                    ?: activeSystem.firstOrNull()
            if (focusedSystem != null) {
                if (!allowSystemUi) {
                    onRejection?.invoke(ScreenReadRejection.Restricted)
                    return null
                }
                return use(focusedSystem)
            }
            val apps =
                layers.filter {
                    it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                        (!strict || it.displayId == Display.DEFAULT_DISPLAY)
                }
            val window =
                apps.firstOrNull { it.isActive && it.isFocused }
                    ?: apps.firstOrNull { it.isFocused }
                    ?: apps.firstOrNull { it.isActive }
                    ?: run {
                        onRejection?.invoke(ScreenReadRejection.Unavailable)
                        return null
                    }
            if (strict) {
                if (!window.isFocused && !window.isActive) {
                    onRejection?.invoke(ScreenReadRejection.Unavailable)
                    return null
                }
                if (window.displayId != Display.DEFAULT_DISPLAY) {
                    onRejection?.invoke(ScreenReadRejection.Unavailable)
                    return null
                }
            }
            return use(window)
        } finally {
            layers.forEach { it.recycle() }
        }
    }

    private fun updateTarget() {
        val current = task ?: return
        if (finishIfPermittedDenied(current)) return
        val target = current.target ?: return finishSession()
        val root = activeRoot()
        val pkg = root?.packageName?.toString()
        val window = root?.windowId
        root?.recycle()
        if (current.reading != null && (pkg != target.pkg || window != current.approvedWindow)) return finishSession()
        if (pkg == target.pkg) {
            current.reachedTarget = true
            if (overlay == null) {
                val control = PhoneAssistOverlay(this)
                overlay = control
                val stop: () -> Unit = { if (task === current) finishSession() }
                val collect: (() -> Unit)? =
                    if (current.reply == null && PhoneAssist.policy(this).pages > 1) {
                        { toggleCollection(current) }
                    } else {
                        null
                    }
                if (!control.show(current.reply != null, { applyTask(current) }, stop, collect)) {
                    finishSession()
                    PhoneAssist.notice(this, "系统暂时无法显示本次协助按钮")
                }
            }
        } else if (current.reachedTarget && pkg != null) {
            finishSession()
        } else if (overlay != null) {
            overlay?.remove()
            overlay = null
        }
    }

    private fun toggleCollection(current: Task) {
        if (current !== task || current.reply != null || !permitted(current)) return
        val pages = current.reading
        if (pages != null) {
            finishReading(current, pages)
        } else {
            current.reading = PageCollection(PhoneAssist.policy(this).pages)
            collectPage(current)
        }
    }

    private fun collectPage(current: Task) {
        val pages = current.reading ?: return
        val target = current.target ?: return finishSession()
        if (finishIfPermittedDenied(current)) return
        val root = activeRoot() ?: return finishSession()
        try {
            if (current.approvedWindow == null) current.approvedWindow = root.windowId
            if (root.windowId != current.approvedWindow || root.packageName?.toString() != target.pkg) return finishSession()
            val page = capturePhoneAssistPage(root, target)
            if (page == null) {
                finishSession()
                PhoneAssist.notice(this, "这页没有可读文字")
                return
            }
            val more = pages.append(page)
            overlay?.collecting(pages.size)
            if (more && pages.size < PhoneAssist.policy(this).pages && scrollReadingPage(root, target.pkg)) {
                handler.postDelayed(nextPage, 850L)
            } else {
                finishReading(current, pages)
            }
        } finally {
            root.recycle()
        }
    }

    private fun finishReading(
        current: Task,
        pages: PageCollection,
    ) {
        val target = current.target ?: return finishSession()
        val draft = pages.draft(target.label).copy(action = current.action)
        if (!permitted(current)) return finishSession()
        finishSession()
        if (draft.text.isNotBlank()) PhoneAssist.preview(this, draft)
    }

    private fun applyTask(current: Task) {
        if (current.reading != null) return toggleCollection(current)
        if (task !== current || current.client != null) return
        val target = current.target ?: return finishSession()
        if (finishIfPermittedDenied(current)) return
        val root = activeRoot()
        if (root == null || root.packageName?.toString() != target.pkg) {
            root?.recycle()
            finishSession()
            return
        }
        try {
            val reply = current.reply
            if (reply == null) {
                previewRoot(root, target)
            } else {
                val result =
                    fillPhoneAssistField(
                        root,
                        target.pkg,
                        reply,
                        beginInput = { task === current && !finishIfPermittedDenied(current) },
                    )
                val stillCurrent = task === current
                if (result.accepted) finishSession()
                if (stillCurrent) result.message?.let { PhoneAssist.notice(this, it) }
            }
        } finally {
            root.recycle()
        }
    }

    private fun readCurrentPage() {
        val root = activeRoot() ?: return PhoneAssist.notice(this, "请在要分享的应用页面使用快捷按钮")
        try {
            val target = phoneAssistTargets(this).firstOrNull { it.pkg == root.packageName?.toString() }
            if (target == null) {
                PhoneAssist.notice(this, "此页面无法用于手机协助")
            } else {
                previewRoot(root, target)
            }
        } finally {
            root.recycle()
        }
    }

    private fun previewRoot(
        root: AccessibilityNodeInfo,
        target: PhoneAssistTarget,
    ) {
        val draft = capturePhoneAssistPage(root, target)?.copy(action = task?.action ?: PageTask.Excerpt)
        if (draft == null) {
            PhoneAssist.notice(this, "这页没有可分享的文字")
        } else {
            finishSession()
            PhoneAssist.preview(this, draft)
        }
    }
}

internal sealed interface ForegroundFocusOutcome {
    data class Window(
        val window: GuideWindow,
    ) : ForegroundFocusOutcome

    data class Rejected(
        val reason: ScreenReadRejection,
    ) : ForegroundFocusOutcome
}

internal fun classifyForegroundWindowRejection(
    unlocked: Boolean,
    permitted: Boolean,
    focusedSystemWindow: Boolean,
    allowSystemUi: Boolean,
    hasActiveWindow: Boolean,
    hasValidRoot: Boolean,
    rawPackage: String?,
    approvedPackage: String?,
): ScreenReadRejection? =
    when {
        !unlocked || !permitted -> ScreenReadRejection.Restricted
        focusedSystemWindow && !allowSystemUi -> ScreenReadRejection.Restricted
        !hasActiveWindow || !hasValidRoot -> ScreenReadRejection.Unavailable
        approvedPackage != null -> null
        !rawPackage.isNullOrBlank() -> ScreenReadRejection.Restricted
        else -> ScreenReadRejection.Unavailable
    }
