package app.hermes.android

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.ContextCompat

/** Optional controller for a local task. No binder, network listener or incoming intent can install one. */
internal interface PhoneTaskControl {
    val handsOn: Boolean get() = false
    val inInstruction: Boolean get() = false
    fun onInstructionReturned() = Unit

    fun onArrived()

    fun onWindowChanged() = Unit

    fun onClosed()
}

class PhoneAssistService : AccessibilityService() {
    internal companion object {
        var active: PhoneAssistService? = null
            private set
    }

    private class Task(
        val target: PhoneAssistTarget,
        val reply: String?,
        val owner: DashboardAccount,
        val client: PhoneTaskControl?,
        var durationMs: Long,
        val action: PageTask,
    ) {
        val opened = SystemClock.elapsedRealtime()
        var reachedTarget = false
        var returningUntil = 0L
        var missingSince = 0L
        var approvedWindow: Int? = null
        var reading: PageCollection? = null
    }

    private var task: Task? = null
    private var overlay: PhoneAssistOverlay? = null
    private val handler = Handler(Looper.getMainLooper())
    private val nextPage = Runnable { task?.let { collectPage(it) } }
    private val expire = Runnable { finishSession() }
    private val refresh = Runnable { updateTarget() }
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
                    PhoneAssist.notice(this@PhoneAssistService, "请先在「自动化」允许快捷按钮读取当前页")
                    return
                }
                if (pending == null) readCurrentPage() else applyTask(pending)
            }
        }

    override fun onServiceConnected() {
        super.onServiceConnected()
        active = this
        accessibilityButtonController.registerAccessibilityButtonCallback(shortcut, handler)
        if (!registered) {
            ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = true
        }
    }

    internal fun begin(
        target: PhoneAssistTarget,
        reply: String?,
        client: PhoneTaskControl? = null,
        action: PageTask = PageTask.Excerpt,
    ): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val account = DashboardSessions.get(this).account ?: return false
        val policy = PhoneAssist.policy(this)
        if (active !== this || task != null || !policy.permitsTask(reply, client != null)) return false
        if (target !in phoneAssistTargets(this)) return false
        val duration = policy.effectiveDuration(PhoneTaskState.DURATION_MS)
        task = Task(target, reply, account, client, duration, action)
        handler.postDelayed(expire, duration)
        handler.postDelayed(refresh, 300L)
        return true
    }

    internal fun finishSession() {
        val ended = task
        task = null
        handler.removeCallbacks(expire)
        handler.removeCallbacks(refresh)
        overlay?.remove()
        overlay = null
        handler.removeCallbacks(nextPage)
        ended?.client?.onClosed()
    }

    internal fun closeTask(client: PhoneTaskControl) {
        if (task?.client === client) finishSession()
    }

    internal fun restrict(policy: PhoneAssistPolicy) {
        val current = task ?: return
        current.durationMs = policy.effectiveDuration(current.durationMs)
        if (!permitted(current, policy)) return finishSession()
        handler.removeCallbacks(expire)
        handler.postDelayed(expire, current.durationMs - (SystemClock.elapsedRealtime() - current.opened))
    }

    private fun permitted(
        current: Task,
        policy: PhoneAssistPolicy = PhoneAssist.policy(this),
    ): Boolean =
        active === this &&
            task === current &&
            DashboardSessions.get(this).account === current.owner &&
            policy.permitsTask(current.reply, current.client != null) &&
            SystemClock.elapsedRealtime() - current.opened in 0L until policy.effectiveDuration(current.durationMs)

    internal fun permitsControl(client: PhoneTaskControl, step: PhoneStep): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val current = task?.takeIf { it.client === client && it.reachedTarget } ?: return false
        val policy = PhoneAssist.policy(this)
        return client.handsOn && permitted(current, policy) &&
            when (step) {
                PhoneStep.Observe -> false
                PhoneStep.Insert, PhoneStep.Focus -> policy.canFill
                else -> true
            }
    }

    internal fun <T> withTargetRoot(
        client: PhoneTaskControl,
        use: (AccessibilityNodeInfo) -> T,
    ): T? {
        check(Looper.myLooper() == Looper.getMainLooper())
        val current = task?.takeIf { it.client === client && it.reachedTarget } ?: return null
        if (!permitted(current)) {
            finishSession()
            return null
        }
        if (client.inInstruction) return null
        val root = activeRoot(strict = true)
        if (root == null) {
            handler.removeCallbacks(refresh)
            handler.postDelayed(refresh, 160L)
            return null
        }
        return try {
            if (root.packageName?.toString() != current.target.pkg || root.sensitive()) {
                finishSession()
                return null
            }
            if (root.windowId != current.approvedWindow) return null
            use(root).takeIf { permitted(current) }
        } finally {
            root.recycle()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (task == null || event == null) return
        handler.removeCallbacks(refresh)
        handler.post(refresh)
    }

    override fun onInterrupt() = finishSession()

    override fun onDestroy() {
        finishSession()
        if (active === this) {
            active = null
            accessibilityButtonController.unregisterAccessibilityButtonCallback(shortcut)
        }
        if (registered) unregisterReceiver(screenOff)
        super.onDestroy()
    }

    private fun activeRoot(strict: Boolean = false): AccessibilityNodeInfo? {
        if (!PhoneAssist.isServerAllowed(this) || !getSystemService(PowerManager::class.java).isInteractive) return null
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) return null
        val layers = windows
        try {
            if (layers.any { (it.isFocused || it.isActive) && it.type == AccessibilityWindowInfo.TYPE_SYSTEM }) return null
            val apps = layers.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            val window = apps.firstOrNull { it.isActive } ?: apps.firstOrNull { it.isFocused } ?: return null
            if (strict) {
                if (Build.VERSION.SDK_INT < 30 || apps.size != 1 || !window.isFocused || !window.isActive) return null
                if (window.displayId != Display.DEFAULT_DISPLAY) return null
            }
            val root = window.root ?: return null
            if (root.windowId == window.id) return root
            root.recycle()
            return null
        } finally {
            layers.forEach { it.recycle() }
        }
    }

    internal fun returnToTarget(client: PhoneTaskControl) {
        val current = task?.takeIf { it.client === client && client.inInstruction } ?: return
        current.returningUntil = SystemClock.elapsedRealtime() + 2500L
        handler.removeCallbacks(refresh)
        handler.postDelayed(refresh, 200L)
    }

    private fun updateTarget() {
        val current = task ?: return
        if (!permitted(current)) return finishSession()
        val root = activeRoot(strict = current.client != null)
        val pkg = root?.packageName?.toString()
        val window = root?.windowId
        root?.recycle()
        val now = SystemClock.elapsedRealtime()
        if (current.client?.inInstruction == true) {
            // The foreground voice sheet has no access to the screen task. Only return to its original app.
            if (current.returningUntil == 0L) return
            if (current.target.pkg == pkg && window != null) {
                current.approvedWindow = window
                current.returningUntil = 0L
                current.client.onInstructionReturned()
            } else if (now < current.returningUntil && (pkg == null || pkg == packageName)) {
                handler.postDelayed(refresh, 160L)
            } else {
                finishSession()
            }
            return
        }
        if (current.client != null && current.reachedTarget && root == null) {
            if (current.missingSince == 0L) current.missingSince = now
            if (now - current.missingSince > 850L) return finishSession()
            handler.postDelayed(refresh, 160L)
            return
        }
        current.missingSince = 0L
        if (current.reading != null && (pkg != current.target.pkg || window != current.approvedWindow)) return finishSession()
        if (pkg == current.target.pkg) {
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
        if (!permitted(current)) return finishSession()
        val root = activeRoot() ?: return finishSession()
        try {
            if (current.approvedWindow == null) current.approvedWindow = root.windowId
            if (root.windowId != current.approvedWindow || root.packageName?.toString() != current.target.pkg) return finishSession()
            val page = capturePhoneAssistPage(root, current.target)
            if (page == null) {
                finishSession()
                PhoneAssist.notice(this, "这页没有可读文字")
                return
            }
            val more = pages.append(page)
            overlay?.collecting(pages.size)
            if (more && pages.size < PhoneAssist.policy(this).pages && scrollReadingPage(root, current.target.pkg)) {
                handler.postDelayed(nextPage, 850L)
            } else {
                finishReading(current, pages)
            }
        } finally {
            root.recycle()
        }
    }

    private fun finishReading(current: Task, pages: PageCollection) {
        val draft = pages.draft(current.target.label).copy(action = current.action)
        if (!permitted(current)) return finishSession()
        finishSession()
        if (draft.text.isNotBlank()) PhoneAssist.preview(this, draft)
    }

    private fun applyTask(current: Task) {
        if (current.reading != null) return toggleCollection(current)
        if (task !== current || current.client != null) return
        if (!permitted(current)) return finishSession()
        val root = activeRoot()
        if (root == null || root.packageName?.toString() != current.target.pkg) {
            root?.recycle()
            finishSession()
            return
        }
        try {
            val reply = current.reply
            if (reply == null) {
                previewRoot(root, current.target)
            } else {
                val result = fillPhoneAssistField(root, current.target.pkg, reply)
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
