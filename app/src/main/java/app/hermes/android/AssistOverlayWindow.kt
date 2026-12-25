package app.hermes.android

import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.material3.ColorScheme
import app.hermes.android.designsystem.HermesBubbleBoundsSpec
import kotlin.math.abs
import kotlin.math.roundToInt

/** A non-focusing, draggable control. No observation of input outside the bubble. */
internal class AssistOverlayWindow(
    private val context: Context,
    initialTop: Boolean,
    private val unavailable: () -> Unit,
    private val bubble: HermesBubbleBoundsSpec? = null,
) {
    private val manager = context.getSystemService(WindowManager::class.java)
    private val params =
        WindowManager
            .LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                if (context is android.accessibilityservice.AccessibilityService) {
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                } else {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                },
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT,
            ).apply {
                title = context.getString(R.string.phone_assist_label)
                flags = flags or WindowManager.LayoutParams.FLAG_SECURE
            }
    private var anchor = CapsuleAnchor(1f, if (initialTop) 0f else 0.5f, CapsuleDock.Right)
    private var open = false
    private var standby = false
    private var focusable = false
    private var hadWindowFocus = false
    private var backDispatcher: OnBackInvokedDispatcher? = null
    private val backCallback =
        OnBackInvokedCallback {
            onBackPressed?.invoke()
        }
    private var tracker: VelocityTracker? = null
    private val dismissZone = bubble?.let { BubbleDismissZone(context, manager, params.type, it.gestureConfig) }
    var onResize: (() -> Unit)? = null
    var onBackPressed: (() -> Boolean)? = null
    var onFocusLost: (() -> Boolean)? = null

    val isAccessibilityOverlay: Boolean
        get() = params.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY

    fun dock(asHandle: Boolean) {
        standby = asHandle
        val side = if (anchor.x < 0.5f) CapsuleDock.Left else CapsuleDock.Right
        anchor = anchor.copy(dock = side)
        position()
    }

    /** Safely toggles input focus without trapping host app keys when collapsed. */
    fun setFocusable(enabled: Boolean): Boolean {
        if (focusable == enabled) return !enabled || attached
        val prevFlags = params.flags
        val prevSoftInput = params.softInputMode
        focusable = enabled
        if (!enabled) {
            hadWindowFocus = false
            unregisterBackCallback()
        }
        if (enabled) {
            params.flags =
                (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_SECURE
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        } else {
            params.flags =
                params.flags or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_SECURE
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        }
        if (!attached) {
            if (enabled) {
                focusable = false
                params.flags = prevFlags
                params.softInputMode = prevSoftInput
            }
            return !enabled
        }
        return try {
            manager.updateViewLayout(root, params)
            if (enabled) registerBackCallback()
            true
        } catch (_: IllegalArgumentException) {
            focusable = false
            hadWindowFocus = false
            unregisterBackCallback()
            params.flags = prevFlags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            params.softInputMode = prevSoftInput
            unavailable()
            false
        } catch (_: WindowManager.BadTokenException) {
            focusable = false
            hadWindowFocus = false
            unregisterBackCallback()
            params.flags = prevFlags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            params.softInputMode = prevSoftInput
            unavailable()
            false
        } catch (_: SecurityException) {
            focusable = !enabled
            hadWindowFocus = false
            if (focusable) registerBackCallback() else unregisterBackCallback()
            params.flags = prevFlags
            params.softInputMode = prevSoftInput
            false
        }
    }

    private fun registerBackCallback() {
        if (backDispatcher != null || !attached) return
        val dispatcher = root.findOnBackInvokedDispatcher() ?: return
        runCatching {
            dispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                backCallback,
            )
            backDispatcher = dispatcher
        }
    }

    private fun unregisterBackCallback() {
        val dispatcher = backDispatcher ?: return
        backDispatcher = null
        runCatching {
            dispatcher.unregisterOnBackInvokedCallback(backCallback)
        }
    }

    fun setDismissColors(scheme: ColorScheme) {
        dismissZone?.setColors(scheme)
    }

    private var activeHandle: View? = null
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var dragging = false
    private var originX = 0f
    private var originY = 0f
    private var startX = 0
    private var startY = 0

    private val reposition = Runnable { position() }
    val root: LinearLayout =
        object : LinearLayout(context) {
            override fun onConfigurationChanged(newConfig: Configuration) {
                super.onConfigurationChanged(newConfig)
                if (open) onResize?.invoke()
                post { if (open) position() }
            }

            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (this@AssistOverlayWindow.focusable &&
                    event.keyCode == KeyEvent.KEYCODE_BACK &&
                    event.action == KeyEvent.ACTION_UP &&
                    !event.isCanceled
                ) {
                    if (onBackPressed?.invoke() == true) return true
                }
                return super.dispatchKeyEvent(event)
            }

            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus) {
                    hadWindowFocus = true
                } else if (hadWindowFocus && this@AssistOverlayWindow.focusable && open) {
                    if (onFocusLost?.invoke() == true) {
                        hadWindowFocus = false
                    }
                }
            }

            override fun onDetachedFromWindow() {
                super.onDetachedFromWindow()
                hadWindowFocus = false
                unregisterBackCallback()
                if (open) unavailable()
            }
        }.apply {
            // Updating WindowManager in the same traversal that resized the overlay can lose the move.
            addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                view.removeCallbacks(reposition)
                view.post(reposition)
            }
        }
    val attached get() = open && root.isAttachedToWindow && root.isShown

    fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).roundToInt()

    private fun area(): CapsuleArea {
        val screen = context.resources.displayMetrics
        val gap =
            when {
                standby -> 0
                bubble != null ->
                    dp(
                        bubble.gestureConfig.horizontalEdgeMargin.value
                            .roundToInt(),
                    )
                else -> dp(8)
            }
        return CapsuleArea(screen.widthPixels.coerceAtLeast(1), screen.heightPixels.coerceAtLeast(1), gap, dp(46))
    }

    /** Let Android preserve the anchor during a resize, before a layout callback can arrive. */
    private fun place(
        width: Int,
        height: Int,
    ): Boolean {
        val screen = context.resources.displayMetrics
        val at = area().position(anchor, width, height)
        // These are physical edges selected by the drag, independent of the reading direction.
        val horizontal =
            when (anchor.dock) {
                CapsuleDock.Left -> Gravity.getAbsoluteGravity(Gravity.START, View.LAYOUT_DIRECTION_LTR)
                CapsuleDock.Right -> Gravity.getAbsoluteGravity(Gravity.END, View.LAYOUT_DIRECTION_LTR)
                CapsuleDock.Free -> Gravity.CENTER_HORIZONTAL
            }
        val gravity = horizontal or Gravity.CENTER_VERTICAL
        val x =
            when (anchor.dock) {
                CapsuleDock.Left -> at.x
                CapsuleDock.Right -> (screen.widthPixels - width - at.x).coerceAtLeast(0)
                CapsuleDock.Free -> at.x - (screen.widthPixels - width) / 2
            }
        val y = at.y - (screen.heightPixels - height) / 2
        if (params.gravity == gravity && params.x == x && params.y == y) return false
        params.gravity = gravity
        params.x = x
        params.y = y
        return true
    }

    fun attach(): Boolean {
        if (open) return false
        val screen = context.resources.displayMetrics
        val maxWidth =
            if (bubble != null) {
                (screen.widthPixels * 2 / 3).coerceAtLeast(1)
            } else {
                (screen.widthPixels - dp(16)).coerceAtLeast(1)
            }
        val maxHeight =
            if (bubble != null) {
                (screen.heightPixels * 2 / 3).coerceAtLeast(1)
            } else {
                screen.heightPixels.coerceAtLeast(1)
            }
        root.measure(
            View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST),
        )
        place(root.measuredWidth, root.measuredHeight)
        return try {
            manager.addView(root, params)
            open = true
            true
        } catch (_: WindowManager.BadTokenException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun position() {
        if (!attached || root.width == 0 || root.height == 0) return
        if (!place(root.width, root.height)) return
        try {
            manager.updateViewLayout(root, params)
        } catch (_: IllegalArgumentException) {
            unavailable()
        } catch (_: WindowManager.BadTokenException) {
            unavailable()
        } catch (_: SecurityException) {
            unavailable()
        }
    }

    /** A drag or a second pointer cancels the tap. Never send a click after moving. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    fun handle(
        view: View,
        onPress: (() -> Unit)? = null,
        onRelease: ((tuck: Boolean) -> Unit)? = null,
    ) {
        view.setOnTouchListener { target, event ->
            if (!attached) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    onPress?.invoke()
                    activeHandle = target
                    if (bubble != null) {
                        tracker?.recycle()
                        tracker = VelocityTracker.obtain()
                        trackPointer(event)
                    }
                    originX = event.rawX
                    originY = event.rawY
                    val at = area().position(anchor, root.width, root.height)
                    startX = at.x + root.width / 2
                    startY = at.y + root.height / 2
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (activeHandle !== target) return@setOnTouchListener true
                    trackPointer(event)
                    val dx = event.rawX - originX
                    val dy = event.rawY - originY
                    if (!dragging && abs(dx) <= touchSlop && abs(dy) <= touchSlop) return@setOnTouchListener true
                    dragging = true
                    anchor = area().anchor(startX + dx.roundToInt(), startY + dy.roundToInt())
                    position()
                    dismissZone?.update(event, root)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                    if (activeHandle !== target) return@setOnTouchListener true
                    activeHandle = null
                    val released = event.actionMasked == MotionEvent.ACTION_UP
                    val click = !dragging && released
                    val dismiss = dragging && released && dismissZone?.update(event, root) == true
                    val tuck = dragging && released && !dismiss && flicked(event)
                    dragging = false
                    resetDrag()
                    if (dismiss) {
                        unavailable()
                    } else {
                        if (!click && bubble != null) dock(standby || tuck)
                        onRelease?.invoke(tuck)
                        if (click && target.isShown) target.performClick()
                    }
                }
            }
            true
        }
    }

    // This window follows the pointer. Local coordinates would lose most of a fling's velocity.
    private fun trackPointer(event: MotionEvent) {
        val velocity = tracker ?: return
        val raw = MotionEvent.obtainNoHistory(event)
        raw.setLocation(event.rawX, event.rawY)
        velocity.addMovement(raw)
        raw.recycle()
    }

    private fun flicked(event: MotionEvent): Boolean {
        val config = bubble?.gestureConfig ?: return false
        val velocity = tracker ?: return false
        trackPointer(event)
        velocity.computeCurrentVelocity(1_000)
        val screen = context.resources.displayMetrics
        val side = config.resolveSnapSide(anchor.x * screen.widthPixels, screen.widthPixels.toFloat())
        return config.shouldFlickTuck(side, velocity.xVelocity / screen.density, (event.rawX - originX) / screen.density)
    }

    private fun resetDrag() {
        tracker?.recycle()
        tracker = null
        dismissZone?.hide()
    }

    fun close() {
        open = false
        focusable = false
        hadWindowFocus = false
        unregisterBackCallback()
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        resetDrag()
        root.removeCallbacks(reposition)
        activeHandle = null
        if (root.parent != null) manager.removeViewImmediate(root)
    }
}
