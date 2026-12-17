package app.hermes.android

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat

/** Optional controller for a local task. No binder, network listener or incoming intent can install one. */
internal interface PhoneTaskControl {
    val grant: GuideGrant? get() = null
    val handsOn: Boolean get() = false
    val inInstruction: Boolean get() = false
    val followsWindows: Boolean get() = !inInstruction
    fun onInstructionReturned() = Unit
    fun onTapDispatched(kind: GuideTapKind) = Unit

    fun onArrived()

    fun onInvalidated() = Unit

    fun onUnavailable() = Unit

    fun onWindowChanged() = Unit

    fun onClosed()
}

internal data class GuideWindow(val pkg: String, val id: Int)

internal fun PhoneAssistPolicy.taskDuration(grant: GuideGrant?): Long? =
    if (grant == null) effectiveDuration(PhoneTaskState.DURATION_MS) else null

internal fun GuideGrant.acceptsPageEvent(
    eligible: Set<String>,
    front: GuideWindow?,
    pkg: String?,
    window: Int,
): Boolean = pkg != null && pkg in eligible && canRead(pkg) && (front == null || (front.pkg == pkg && front.id == window))

/** Invalidate once per burst. Keep no text or Android nodes outside a read. */
internal class GuidePageEvents {
    // A settled page must not inherit visual authority from an earlier visit to the same window id.
    var visualEpoch: Any = Any()
        private set
    var window: GuideWindow? = null
        private set
    var invalidated = false
        private set
    private var unavailable = false

    fun reset() {
        visualEpoch = Any()
        window = null
        invalidated = false
        unavailable = false
    }

    fun invalidate(): Boolean {
        if (invalidated) return false
        visualEpoch = Any()
        invalidated = true
        return !unavailable
    }

    fun clear(): Boolean {
        visualEpoch = Any()
        window = null
        invalidated = false
        if (unavailable) return false
        unavailable = true
        return true
    }

    // During navigation the executor owns the bounded readback, not the idle window timer.
    // A known different or restricted foreground calls clear() immediately and cannot resume.
    fun waitForRoot(missingMs: Long, readingBack: Boolean): Boolean =
        missingMs in 0L until 900L || (readingBack && window != null && missingMs >= 0L)

    fun settle(next: GuideWindow): Boolean {
        val changed = invalidated || next != window
        if (changed) visualEpoch = Any()
        window = next
        unavailable = false
        invalidated = false
        return changed
    }
}

class PhoneAssistService : AccessibilityService() {
    internal companion object {
        var active by mutableStateOf<PhoneAssistService?>(null)
            private set
    }

    private class Task(
        val target: PhoneAssistTarget?,
        val reply: String?,
        val owner: DashboardAccount,
        val client: PhoneTaskControl?,
        var durationMs: Long?,
        val action: PageTask,
        val grant: GuideGrant?,
        val eligible: Set<String>,
    ) {
        val opened = SystemClock.elapsedRealtime()
        val authentication = owner.api.nativeGateway.authenticationGeneration
        val pages = GuidePageEvents()
        var foreground: GuideWindow? = null
        var reachedTarget = false
        var returningUntil = 0L
        var observedWindowId: Int? = null
        var missingSince = 0L
        var approvedWindow: Int? = null
        var reading: PageCollection? = null
    }

    private var task by mutableStateOf<Task?>(null)
    internal val guiding: Boolean get() = task?.grant != null
    internal val activeGuideSource: GuideSource? get() = (task?.client as? ScreenGuideSession)?.source
    private var overlay: PhoneAssistOverlay? = null
    private val handler = Handler(Looper.getMainLooper())
    private val nextPage = Runnable { task?.let { collectPage(it) } }
    private val expire = Runnable { finishSession() }
    private var refreshScheduled = false
    private var dirtySince: Long? = null
    private val refresh = Runnable {
        refreshScheduled = false
        dirtySince = null
        updateTarget()
    }
    // Some devices omit the final focus event while an Activity is being replaced. Compare
    // window IDs only. Never poll the tree, capture pixels, or ask a model on a timer.
    private val checkGrant = object : Runnable {
        override fun run() {
            val current = task?.takeIf { it.grant != null } ?: return
            if (!permitted(current)) return finishSession()
            if (!refreshScheduled && current.client?.followsWindows == true) {
                val focused = withActiveWindow(strict = true) { it.id }
                if (focused != current.observedWindowId) scheduleRefresh(0L)
            }
            handler.postDelayed(this, 1000L)
        }
    }
    private var registered = false
    private val screenOff =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) = finishSession()
        }
    private val shortcut =
        object : AccessibilityButtonController.AccessibilityButtonCallback() {
            override fun onClicked(controller: AccessibilityButtonController) {
                val pending = task
                if (pending?.client != null) return
                if (pending?.reply == null && !PhoneAssist.policy(this@PhoneAssistService).canUseShortcut) {
                    PhoneAssist.notice(this@PhoneAssistService, "请在「自动化 → 提取页面文字」开启快捷按钮")
                    return
                }
                if (pending == null) readCurrentPage() else applyTask(pending)
            }
        }

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (active !== this) active?.finishSession()
        active = this
        accessibilityButtonController.registerAccessibilityButtonCallback(shortcut, handler)
        if (!registered) {
            ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = true
        }
    }

    internal fun begin(
        target: PhoneAssistTarget?,
        reply: String?,
        client: PhoneTaskControl? = null,
        action: PageTask = PageTask.Excerpt,
    ): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val account = DashboardSessions.get(this).account ?: return false
        val policy = PhoneAssist.policy(this)
        if (active !== this || task != null || !policy.permitsTask(reply, client != null)) return false
        val grant = client?.grant?.let { it.copy(apps = it.apps.toSet(), controls = it.controls.toSet()) }
        if (grant == null && target == null) return false
        if (grant != null && (!grant.valid || Build.VERSION.SDK_INT < 30 || !unlocked())) return false
        // Check the component without loading and sorting labels for every installed app.
        val launchers = phoneAssistLaunchers(this)
        if (target != null) {
            if (grant?.canRead(target.pkg) == false) return false
            val found = launchers.any {
                it.activityInfo.packageName == target.pkg && it.activityInfo.name == target.component.className
            }
            if (!found) return false
        }
        val eligible = if (grant == null) emptySet() else launchers.mapTo(mutableSetOf()) { it.activityInfo.packageName }
        val duration = policy.taskDuration(grant)
        val current = Task(target, reply, account, client, duration, action, grant, eligible)
        task = current
        if (duration != null) {
            handler.postDelayed(expire, duration)
        } else {
            if (!followPageEvents(true)) {
                finishSession()
                return false
            }
            current.reachedTarget = true
            // Attach the visible stop control before accepting any screen data.
            requireNotNull(client).onArrived()
            if (task !== current) return false
            handler.postDelayed(checkGrant, 1000L)
        }
        scheduleRefresh(250L)
        return true
    }

    private fun followPageEvents(enabled: Boolean): Boolean = runCatching {
        val info = serviceInfo ?: return false
        val pages = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_VIEW_SCROLLED or
            AccessibilityEvent.TYPE_VIEW_FOCUSED
        info.eventTypes = if (enabled) info.eventTypes or pages else info.eventTypes and pages.inv()
        info.notificationTimeout = if (enabled) 0L else 100L
        serviceInfo = info
        true
    }.getOrDefault(false)

    private fun scheduleRefresh(delayMs: Long) {
        handler.removeCallbacks(refresh)
        refreshScheduled = handler.postDelayed(refresh, delayMs)
    }

    private fun schedulePageRefresh() {
        val now = SystemClock.elapsedRealtime()
        val started = dirtySince ?: now.also { dirtySince = it }
        // Wait for one quiet frame of content. Animated pages must not starve the next check.
        val delay = (started + 750L - now).coerceIn(0L, 220L)
        if (delay != 0L || !refreshScheduled) scheduleRefresh(delay)
    }

    internal fun finishSession() {
        val ended = task
        task = null
        handler.removeCallbacks(checkGrant)
        handler.removeCallbacks(expire)
        handler.removeCallbacks(refresh)
        refreshScheduled = false
        dirtySince = null
        overlay?.remove()
        overlay = null
        handler.removeCallbacks(nextPage)
        if (ended?.grant != null) followPageEvents(false)
        ended?.client?.onClosed()
    }

    internal fun closeTask(client: PhoneTaskControl) {
        if (task?.client === client) finishSession()
    }

    internal fun restrict(policy: PhoneAssistPolicy) {
        val current = task ?: return
        if (!permitted(current, policy)) return finishSession()
        val duration = current.durationMs?.let(policy::effectiveDuration) ?: return
        current.durationMs = duration
        handler.removeCallbacks(expire)
        handler.postDelayed(expire, duration - (SystemClock.elapsedRealtime() - current.opened))
    }

    private fun permitted(
        current: Task,
        policy: PhoneAssistPolicy = PhoneAssist.policy(this),
    ): Boolean =
        active === this &&
            task === current &&
            DashboardSessions.get(this).account === current.owner &&
            current.owner.api.nativeGateway.authenticationGeneration == current.authentication &&
            policy.permitsTask(current.reply, current.client != null) &&
            (current.durationMs?.let { SystemClock.elapsedRealtime() - current.opened in 0L until policy.effectiveDuration(it) }
                ?: (unlocked() && current.grant != null && current.grant == current.client?.grant))

    private fun unlocked() = getSystemService(PowerManager::class.java).isInteractive &&
        getSystemService(KeyguardManager::class.java).let { !it.isKeyguardLocked && !it.isDeviceLocked }

    internal fun permitsControl(client: PhoneTaskControl, step: PhoneStep, pkg: String, window: Int): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val current = task?.takeIf { it.client === client && it.reachedTarget } ?: return false
        val policy = PhoneAssist.policy(this)
        if (!client.handsOn || client.inInstruction || !permitted(current, policy) || step == PhoneStep.Observe) return false
        val grant = current.grant
        if (grant == null) {
            return current.target?.pkg == pkg && current.approvedWindow == window &&
                (step !in setOf(PhoneStep.Insert, PhoneStep.Focus) || policy.canFill)
        }
        val expected = GuideWindow(pkg, window)
        return !current.pages.invalidated && current.pages.window == expected &&
            grant.allowsStep(pkg, step) && foreground(current) == expected && permitted(current)
    }

    // Reuse a single display-bound context. Creating one per validation registers additional window tokens.
    internal val visualWindows: WindowManager? by lazy(LazyThreadSafetyMode.NONE) {
        if (Build.VERSION.SDK_INT < 34) return@lazy null
        val display = getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return@lazy null
        createWindowContext(display, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
            .getSystemService(WindowManager::class.java)
    }

    /** A canvas need not expose text, but it must still have one approved and non-sensitive foreground root. */
    internal fun guideWindow(client: PhoneTaskControl): GuideWindow? =
        if (Build.VERSION.SDK_INT >= 34) visualEvidence(client, null)?.owner?.page else null

    internal fun visualOwner(client: PhoneTaskControl): GuideVisualOwner? {
        if (Looper.myLooper() != Looper.getMainLooper() || client.inInstruction) return null
        val current = task?.takeIf { it.client === client && it.reachedTarget && !it.pages.invalidated } ?: return null
        val page = current.pages.window ?: return null
        if (page != current.foreground || page.pkg !in current.eligible || current.grant?.canRead(page.pkg) != true) return null
        if (!permitted(current) || !PhoneAssist.isServerAllowed(this)) return null
        return GuideVisualOwner(page, current.pages.visualEpoch)
    }

    private fun approved(current: Task, root: AccessibilityNodeInfo): GuideWindow? {
        val pkg = root.packageName?.toString() ?: return null
        if (pkg !in current.eligible || current.grant?.canRead(pkg) != true || root.sensitive()) return null
        return GuideWindow(pkg, root.windowId)
    }

    private fun foreground(current: Task, recordWindow: Boolean = false): GuideWindow? {
        val root = activeRoot(strict = true)
        // Record even an out-of-scope window so it won't be inspected again on every tick.
        if (recordWindow) current.observedWindowId = root?.windowId
        if (root == null) {
            // Android can announce a new window before its root is attached.
            if (recordWindow && current.missingSince == 0L) current.missingSince = SystemClock.elapsedRealtime()
            return null
        }
        current.missingSince = 0L
        return try {
            // A known out-of-scope foreground must drop even a submitted action's old read-back.
            approved(current, root).also { if (it == null) unavailable(current) }
        } finally {
            root.recycle()
        }
    }

    private fun unavailable(current: Task) {
        if (task === current && current.pages.clear()) current.client?.onUnavailable()
    }

    internal fun <T : Any> withTargetRoot(
        client: PhoneTaskControl,
        use: (AccessibilityNodeInfo) -> GuideTreeRead<T>,
    ): T? {
        check(Looper.myLooper() == Looper.getMainLooper())
        val current = task?.takeIf { it.client === client && it.grant != null && it.reachedTarget } ?: return null
        if (!permitted(current)) {
            finishSession()
            return null
        }
        if (client.inInstruction || !client.followsWindows) return null
        // A redraw never authorizes a second action. Wait until the service has a settled
        // foreground before reading the result of the original action.
        if (client.handsOn && current.pages.invalidated) return null
        val root = activeRoot(strict = true)
        if (root == null) {
            if (!refreshScheduled) scheduleRefresh(160L)
            return null
        }
        return try {
            val page = approved(current, root)
            if (page == null || page != current.pages.window) {
                if (page == null || page.pkg != current.pages.window?.pkg) unavailable(current)
                if (page != null && task === current && !refreshScheduled) scheduleRefresh(160L)
                return null
            }
            val result = use(root)
            if (result is GuideTreeRead.Ready) {
                result.value.takeIf { permitted(current) && current.pages.window == page }
            } else {
                if (result.waitForRedraw(client.handsOn)) {
                    if (current.pages.invalidate()) client.onInvalidated()
                    if (!refreshScheduled) scheduleRefresh(160L)
                } else unavailable(current)
                null
            }
        } finally {
            root.recycle()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val current = task ?: return
        if (event == null) return
        val grant = current.grant
        if (grant == null) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
            ) scheduleRefresh(0L)
            return
        }
        if (!permitted(current)) return finishSession()
        val client = current.client ?: return finishSession()
        if (!client.followsWindows) return
        // Do not inspect event text, its source tree or any keyboard announcements.
        val pkg = event.packageName?.toString()
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                val next = foreground(current)
                if (task !== current) return
                val previous = current.foreground
                // Overlay layout, marker movement and keyboard windows do not change the app.
                if (next == previous && (next == null || event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
                        event.windowId != next.id || pkg == packageName)
                ) return
                current.foreground = next
                val last = current.pages.window
                if (next != null && last != null && next.pkg != last.pkg) unavailable(current)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                if (!grant.acceptsPageEvent(current.eligible, current.foreground, pkg, event.windowId)) return
            }
            else -> return
        }
        if (task === current && current.pages.invalidate()) client.onInvalidated()
        if (task === current) schedulePageRefresh()
    }

    override fun onInterrupt() = finishSession()

    override fun onUnbind(intent: Intent): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    private fun disconnect() {
        finishSession()
        if (active === this) {
            active = null
            accessibilityButtonController.unregisterAccessibilityButtonCallback(shortcut)
        }
        if (registered) {
            unregisterReceiver(screenOff)
            registered = false
        }
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    private fun activeRoot(strict: Boolean = false): AccessibilityNodeInfo? =
        withActiveWindow(strict) { window ->
            val root = window.root ?: return@withActiveWindow null
            if (root.windowId == window.id) root else {
                root.recycle()
                null
            }
        }

    private inline fun <T> withActiveWindow(strict: Boolean, use: (AccessibilityWindowInfo) -> T?): T? {
        if (!PhoneAssist.isServerAllowed(this) || !unlocked()) return null
        val layers = windows
        try {
            if (layers.any { (it.isFocused || it.isActive) && it.type == AccessibilityWindowInfo.TYPE_SYSTEM }) return null
            val apps = layers.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            val window = apps.firstOrNull { it.isActive } ?: apps.firstOrNull { it.isFocused } ?: return null
            if (strict) {
                if (Build.VERSION.SDK_INT < 30 || apps.size != 1 || !window.isFocused || !window.isActive) return null
                if (window.displayId != Display.DEFAULT_DISPLAY) return null
            }
            return use(window)
        } finally {
            layers.forEach { it.recycle() }
        }
    }

    internal fun returnToTarget(client: PhoneTaskControl) {
        val current = task?.takeIf { it.client === client && client.inInstruction } ?: return
        current.returningUntil = SystemClock.elapsedRealtime() + 2500L
        scheduleRefresh(200L)
    }

    private fun updateTarget() {
        val current = task ?: return
        if (!permitted(current)) return finishSession()
        if (current.grant != null) {
            val client = current.client ?: return finishSession()
            if (client.inInstruction) {
                if (current.returningUntil == 0L) return
                // The editor and IME may still own focus when finish() returns. Do not
                // treat that transition as a user switching away from the requested page.
                val returningRoot = activeRoot(strict = true)
                val transitioning = returningRoot == null || returningRoot.packageName?.toString() == packageName
                returningRoot?.recycle()
                if (transitioning && SystemClock.elapsedRealtime() < current.returningUntil) {
                    scheduleRefresh(120L)
                    return
                }
                current.returningUntil = 0L
                current.pages.reset()
                client.onInstructionReturned()
                if (!permitted(current) || client.inInstruction) return
            }
            if (!client.followsWindows) return
            val next = foreground(current, recordWindow = true)
            val last = current.pages.window
            if (next != null && last != null && next.pkg != last.pkg) unavailable(current)
            if (task !== current) return
            current.foreground = next
            if (next == null) {
                // Activity transitions can expose neither window for a moment. Revoke pending
                // actions immediately, but let a submitted gesture observe its own result.
                // A known disallowed foreground was already cleared by foreground().
                val since = current.missingSince
                if (since != 0L && current.pages.waitForRoot(SystemClock.elapsedRealtime() - since, client.handsOn)) {
                    if (current.pages.invalidate()) client.onInvalidated()
                    if (!refreshScheduled) scheduleRefresh(160L)
                } else unavailable(current)
            } else if (current.pages.settle(next)) {
                client.onWindowChanged()
            }
            return
        }
        val target = current.target ?: return finishSession()
        val root = activeRoot(strict = current.client != null)
        val pkg = root?.packageName?.toString()
        val window = root?.windowId
        root?.recycle()
        val now = SystemClock.elapsedRealtime()
        if (current.client?.inInstruction == true) {
            // The foreground voice sheet has no access to the screen task. Only return to its original app.
            if (current.returningUntil == 0L) return
            if (target.pkg == pkg && window != null) {
                current.approvedWindow = window
                current.returningUntil = 0L
                current.client.onInstructionReturned()
            } else if (now < current.returningUntil && (pkg == null || pkg == packageName)) {
                scheduleRefresh(160L)
            } else {
                finishSession()
            }
            return
        }
        if (current.client != null && current.reachedTarget && root == null) {
            if (current.missingSince == 0L) current.missingSince = now
            if (now - current.missingSince > 850L) return finishSession()
            scheduleRefresh(160L)
            return
        }
        current.missingSince = 0L
        if (current.reading != null && (pkg != target.pkg || window != current.approvedWindow)) return finishSession()
        if (pkg == target.pkg) {
            val first = !current.reachedTarget
            current.reachedTarget = true
            if (current.client != null) {
                if (window == null) return finishSession()
                val changed = window != current.approvedWindow
                current.approvedWindow = window
                if (first) current.client.onArrived() else if (changed) current.client.onWindowChanged()
                return
            }
            if (overlay == null) {
                val control = PhoneAssistOverlay(this)
                overlay = control
                val stop: () -> Unit = { if (task === current) finishSession() }
                val collect: (() -> Unit)? = if (current.reply == null && PhoneAssist.policy(this).pages > 1) {
                    { toggleCollection(current) }
                } else null
                if (!control.show(current.reply != null, { applyTask(current) }, stop, collect)) {
                    finishSession()
                    PhoneAssist.notice(this, "系统暂时无法显示本次协助按钮")
                }
            }
        } else if (current.reachedTarget && (pkg != null || current.client != null)) {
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
        if (!permitted(current)) return finishSession()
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

    private fun finishReading(current: Task, pages: PageCollection) {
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
        if (!permitted(current)) return finishSession()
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
                val result = fillPhoneAssistField(root, target.pkg, reply)
                if (result.accepted) finishSession()
                result.message?.let { PhoneAssist.notice(this, it) }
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
