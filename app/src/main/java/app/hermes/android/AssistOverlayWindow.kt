package app.hermes.android

import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.roundToInt

/** One non-focusing accessibility window, limited to the visible controls. Optional takeover notices contain no touch coordinates. */
internal class AssistOverlayWindow(
    private val context: Context,
    initialTop: Boolean,
    private val unavailable: () -> Unit,
    private val onOutside: ((GuideVirtualTap?) -> Unit)? = null,
) {
    private val manager = context.getSystemService(WindowManager::class.java)
    private val params =
        WindowManager
            .LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT,
            ).apply {
                title = context.getString(R.string.phone_assist_label)
                if (onOutside != null) flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_SECURE
            }
    private var anchor = CapsuleAnchor(1f, if (initialTop) 0f else 0.5f, CapsuleDock.Right)
    private var open = false
    private var activeHandle: View? = null
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var dragging = false
    private var originX = 0f
    private var originY = 0f
    private var startX = 0
    private var startY = 0
    private val longPress =
        Runnable {
            val handle = activeHandle ?: return@Runnable
            if (!attached || !handle.isShown) return@Runnable
            dragging = true
            handle.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }

    private val reposition = Runnable { position() }
    val root: LinearLayout =
        object : LinearLayout(context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    // Android can send the overlay an OUTSIDE for both a node click (0)
                    // and a dispatched gesture (-1). Never pass touch coordinates.
                    val kind = when (event.deviceId) {
                        0 -> GuideTapKind.Control
                        -1 -> GuideTapKind.Gesture
                        else -> null
                    }
                    val virtual = event.pointerCount == 1 &&
                        event.getToolType(0) == MotionEvent.TOOL_TYPE_UNKNOWN &&
                        event.source == android.view.InputDevice.SOURCE_TOUCHSCREEN &&
                        event.downTime == event.eventTime
                    onOutside?.invoke(if (kind != null && virtual) GuideVirtualTap(kind, event.eventTime) else null)
                    return false
                }
                return super.dispatchTouchEvent(event)
            }

            override fun onConfigurationChanged(newConfig: Configuration) {
                super.onConfigurationChanged(newConfig)
                post { if (open) position() }
            }

            override fun onDetachedFromWindow() {
                super.onDetachedFromWindow()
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
        return CapsuleArea(screen.widthPixels.coerceAtLeast(1), screen.heightPixels.coerceAtLeast(1), dp(8), dp(46))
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
        root.measure(
            View.MeasureSpec.makeMeasureSpec((screen.widthPixels - dp(16)).coerceAtLeast(1), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(screen.heightPixels, View.MeasureSpec.AT_MOST),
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

    /** A long press never also clicks. Never arm an action button as a drag handle. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    fun handle(
        view: View,
        hold: () -> Unit = {},
        onStillHold: (() -> Unit)? = null,
        placed: (CapsuleDock) -> Unit = {},
    ) {
        var moved = false
        if (onStillHold != null) view.setOnLongClickListener { onStillHold(); true }
        view.setOnTouchListener { target, event ->
            if (!attached) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activeHandle = target
                    originX = event.rawX
                    originY = event.rawY
                    val at = area().position(anchor, root.width, root.height)
                    startX = at.x + root.width / 2
                    startY = at.y + root.height / 2
                    dragging = false
                    moved = false
                    hold()
                    root.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    if (activeHandle !== target) return@setOnTouchListener true
                    val dx = event.rawX - originX
                    val dy = event.rawY - originY
                    if (dragging || (onStillHold != null && (abs(dx) > touchSlop || abs(dy) > touchSlop))) {
                        if (!moved && abs(dx) <= touchSlop && abs(dy) <= touchSlop) return@setOnTouchListener true
                        moved = true
                        dragging = true
                        root.removeCallbacks(longPress)
                        anchor = area().anchor(startX + dx.roundToInt(), startY + dy.roundToInt())
                        position()
                    } else if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        root.removeCallbacks(longPress)
                        activeHandle = null
                        placed(anchor.dock)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                    if (activeHandle !== target) return@setOnTouchListener true
                    root.removeCallbacks(longPress)
                    activeHandle = null
                    val click = !dragging && event.actionMasked == MotionEvent.ACTION_UP
                    val held = dragging && !moved && event.actionMasked == MotionEvent.ACTION_UP
                    dragging = false
                    if (held && target.isShown && onStillHold != null) target.performLongClick()
                    if (click && target.isShown) target.performClick()
                    placed(anchor.dock)
                }
            }
            true
        }
    }

    fun avoid(rect: android.graphics.Rect) {
        if (!attached || activeHandle != null) return
        val bounds = android.graphics.Rect()
        if (root.getGlobalVisibleRect(bounds)) {
            val at = IntArray(2)
            root.getLocationOnScreen(at)
            bounds.offsetTo(at[0], at[1])
            if (android.graphics.Rect.intersects(rect, bounds)) {
                val top = rect.centerY() > context.resources.displayMetrics.heightPixels / 2
                anchor = CapsuleAnchor(1f, if (top) 0f else 1f, CapsuleDock.Right)
                position()
            }
        }
    }

    fun close() {
        open = false
        root.removeCallbacks(reposition)
        root.removeCallbacks(longPress)
        activeHandle = null
        if (root.parent != null) manager.removeViewImmediate(root)
    }
}
