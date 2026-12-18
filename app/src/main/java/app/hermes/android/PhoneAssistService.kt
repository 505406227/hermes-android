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

internal data class GuideWindow(val pkg: String, val id: Int)

internal fun PhoneAssistPolicy.taskDuration(grant: GuideGrant?): Long? =
    if (grant == null) effectiveDuration(MANUAL_ASSIST_DURATION_MS) else null

class PhoneAssistService : AccessibilityService() {
    internal companion object {
        var active by mutableStateOf<PhoneAssistService?>(null)
            private set
    }

    private class Task(
        val target: PhoneAssistTarget?,
        val reply: String?,
        val owner: DashboardAccount,
        val client: ScreenGuideSession?,
        var durationMs: Long?,
        val action: PageTask,
        val grant: GuideGrant?,
        val eligible: Set<String>,
    ) {
        val opened = SystemClock.elapsedRealtime()
        val authentication = owner.api.nativeGateway.authenticationGeneration
        // Exists only during one authorized call. No tree or page history is kept here.
        var window: GuideVisualOwner? = null
        var reachedTarget = false
        var approvedWindow: Int? = null
        var reading: PageCollection? = null
    }

    private var task by mutableStateOf<Task?>(null)
    internal val guiding: Boolean get() = task?.grant != null
    internal val activeGuideSource: GuideSource? get() = task?.client?.source
    private var overlay: PhoneAssistOverlay? = null
    private val handler = Handler(Looper.getMainLooper())
    private val nextPage = Runnable { task?.let { collectPage(it) } }
    private val expire = Runnable { finishSession() }
    private val refresh = Runnable { updateTarget() }
    // Revocation and lock checks need no accessibility events and never examine foreground content.
    private val checkGrant = object : Runnable {
        override fun run() {
            val current = task?.takeIf { it.grant != null } ?: return
            if (!permitted(current)) return finishSession()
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
        client: ScreenGuideSession? = null,
        action: PageTask = PageTask.Excerpt,
    ): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val account = DashboardSessions.get(this).account ?: return false
        val policy = PhoneAssist.policy(this)
        if (active !== this || task != null) return false
        val grant = client?.grant?.let { it.copy(apps = it.apps.toSet(), controls = it.controls.toSet()) }
        if (client == null && (target == null || !policy.permitsTask(reply))) return false
        if (client != null && (reply != null || client.source.account !== account)) return false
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
            scheduleRefresh(250L)
        } else {
            requireNotNull(client).onArrived()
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
    internal fun guideFocus(client: ScreenGuideSession, acquire: Boolean = false): GuideWindow? {
        val current = task?.takeIf { it.client === client } ?: return null
        current.window = null
        if (!acquire || !client.followsWindows || !permitted(current)) return null
        val page = foreground(current) ?: return null
        current.window = GuideVisualOwner(page, Any())
        return page
    }

    internal fun finishSession() {
        val ended = task
        task = null
        handler.removeCallbacks(checkGrant)
        handler.removeCallbacks(expire)
        handler.removeCallbacks(refresh)
        overlay?.remove()
        overlay = null
        handler.removeCallbacks(nextPage)
        ended?.client?.onClosed()
    }

    internal fun closeTask(client: ScreenGuideSession) {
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
            (current.grant != null || policy.permitsTask(current.reply)) &&
            (current.durationMs?.let { SystemClock.elapsedRealtime() - current.opened in 0L until policy.effectiveDuration(it) }
                ?: (unlocked() && current.grant != null && current.grant == current.client?.grant))

    private fun unlocked() = getSystemService(PowerManager::class.java).isInteractive &&
        getSystemService(KeyguardManager::class.java).let { !it.isKeyguardLocked && !it.isDeviceLocked }

    internal fun permitsControl(client: ScreenGuideSession, step: PhoneStep, pkg: String, window: Int): Boolean {
        val current = task?.takeIf { it.client === client } ?: return false
        val grant = current.grant ?: return false
        if (!client.handsOn || !permitted(current) || !grant.allowsStep(pkg, step)) return false
        val expected = GuideWindow(pkg, window)
        return current.window?.page == expected && foreground(current) == expected &&
            client.handsOn && permitted(current)
    }

    // Reuse a single display-bound context. Creating one per validation registers additional window tokens.
    internal val visualWindows: WindowManager? by lazy(LazyThreadSafetyMode.NONE) {
        if (Build.VERSION.SDK_INT < 34) return@lazy null
        val display = getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return@lazy null
        createWindowContext(display, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
            .getSystemService(WindowManager::class.java)
    }

    internal fun visualOwner(client: ScreenGuideSession): GuideVisualOwner? {
        if (Looper.myLooper() != Looper.getMainLooper() || !client.followsWindows) return null
        val current = task?.takeIf { it.client === client } ?: return null
        return current.window?.takeIf { permitted(current) }
    }

    private fun approved(current: Task, root: AccessibilityNodeInfo): GuideWindow? {
        val pkg = root.packageName?.toString() ?: return null
        if (pkg !in current.eligible || current.grant?.canRead(pkg) != true || root.sensitive()) return null
        return GuideWindow(pkg, root.windowId)
    }

    private fun foreground(current: Task): GuideWindow? {
        val root = activeRoot(strict = true) ?: return null
        return try { approved(current, root) } finally { root.recycle() }
    }

    internal fun <T : Any> withTargetRoot(
        client: ScreenGuideSession,
        use: (AccessibilityNodeInfo) -> T?,
    ): T? {
        check(Looper.myLooper() == Looper.getMainLooper())
        val current = task?.takeIf { it.client === client } ?: return null
        val expected = visualOwner(client) ?: return null
        val root = activeRoot(strict = true) ?: return null
        return try {
            if (approved(current, root) != expected.page) return null
            use(root)?.takeIf { visualOwner(client) == expected }
        } finally {
            root.recycle()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val current = task ?: return
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event?.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) return
        if (current.client == null) {
            scheduleRefresh(0L)
        } else {
            // Navigation invalidates the current observation, never the user's grant.
            val previous = current.window ?: return
            if (previous.page != foreground(current)) current.window = null
        }
    }

    override fun onInterrupt() {
        // Android interrupted accessibility feedback. Discard the observation without
        // terminating an independent session. A disconnected service always revokes it.
        val current = task ?: return
        if (current.client == null || !permitted(current)) finishSession() else current.window = null
    }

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
        if (!unlocked()) return null
        val current = task
        if (current?.grant != null) {
            if (!strict || current.client?.followsWindows != true || !permitted(current)) return null
        } else if (!PhoneAssist.isServerAllowed(this)) return null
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

    private fun updateTarget() {
        val current = task ?: return
        if (!permitted(current)) return finishSession()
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
                val collect: (() -> Unit)? = if (current.reply == null && PhoneAssist.policy(this).pages > 1) {
                    { toggleCollection(current) }
                } else null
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
