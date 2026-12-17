package app.hermes.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal enum class GuideRegionPurpose(val label: String) {
    Read("识字"), Watch("盯住变化"), Ask("问这块"),
}

/** Owned by the visible companion. This overlay draws a selection; it never takes a screenshot. */
internal class GuideRegionPicker(
    private val context: Context,
    private val choose: (GuideRegionPurpose, Rect) -> Unit,
    private val cancel: () -> Unit,
) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_SECURE,
        PixelFormat.TRANSLUCENT,
    ).apply { title = "框选一块屏幕" }
    private val root = FrameLayout(context)
    private val tools = LinearLayout(context)
    private val selection = Rect()
    private val ink = Color.rgb(32, 45, 75)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val offset = IntArray(2)
    private fun dp(value: Int) = (context.resources.displayMetrics.density * value).roundToInt()
    private val hint = TextView(context).apply {
        text = "拖动框选  ·  轻点选一块"
        setTextColor(ink)
        setPadding(dp(14), 0, dp(14), 0)
        gravity = Gravity.CENTER
        textSize = 14f
    }
    private val lens = object : View(context) {
        var x0 = 0
        var y0 = 0
        private val rim = RectF()
        override fun onDraw(canvas: Canvas) {
            val mask = Color.argb(92, 11, 20, 46)
            if (selection.isEmpty) {
                canvas.drawColor(mask)
                return
            }
            val saved = canvas.save()
            canvas.clipOutRect(selection)
            canvas.drawColor(mask)
            canvas.restoreToCount(saved)
            rim.set(selection)
            val thickness = resources.displayMetrics.density * 1.8f
            paint.color = Color.WHITE
            paint.strokeWidth = thickness
            paint.style = Paint.Style.STROKE
            canvas.drawRect(rim, paint)
            rim.inset(-thickness, -thickness)
            paint.color = Color.rgb(65, 95, 183)
            canvas.drawRect(rim, paint)
        }

        @android.annotation.SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val x = event.x.toInt().coerceIn(0, width)
            val y = event.y.toInt().coerceIn(0, height)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x0 = x
                    y0 = y
                    tools.visibility = View.INVISIBLE
                    selection.setEmpty()
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    selection.set(min(x0, x), min(y0, y), max(x0, x), max(y0, y))
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        if (selection.width() < dp(18) || selection.height() < dp(14)) {
                            selection.set(
                                max(0, x - dp(102)), max(0, y - dp(38)),
                                min(width, x + dp(102)), min(height, y + dp(38)),
                            )
                        }
                        updateBar()
                    }
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                    cancel()
                    return true
                }
            }
            invalidate()
            return true
        }
    }

    init {
        root.addView(lens, -1, -1)
        tools.gravity = Gravity.CENTER
        tools.background = GradientDrawable().apply {
            setColor(Color.rgb(253, 252, 246))
            cornerRadius = dp(24).toFloat()
        }
        tools.elevation = dp(5).toFloat()
        tools.setPadding(dp(5), 0, dp(5), 0)
        tools.addView(hint, -2, dp(48))
        fun button(label: String, action: () -> Unit) {
            tools.addView(TextView(context).apply {
                text = label
                setTextColor(ink)
                textSize = 14f
                minWidth = dp(50)
                gravity = Gravity.CENTER
                setPadding(dp(9), 0, dp(9), 0)
                minHeight = dp(48)
                filterTouchesWhenObscured = true
                setOnClickListener { action() }
            })
        }
        for (purpose in GuideRegionPurpose.entries) {
            button(purpose.label) {
                if (!selection.isEmpty && root.isAttachedToWindow) {
                    lens.getLocationOnScreen(offset)
                    choose(purpose, Rect(selection).apply { offset(this@GuideRegionPicker.offset[0], this@GuideRegionPicker.offset[1]) })
                }
            }
        }
        button("取消", cancel)
        root.addView(tools, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(18)
        })
        updateBar()
        root.addOnLayoutChangeListener { _, _, _, right, bottom, _, _, oldRight, oldBottom ->
            if ((oldRight != 0 && right != oldRight) || (oldBottom != 0 && bottom != oldBottom)) root.post { if (visible) cancel() }
        }
    }

    private fun updateBar() {
        val first = selection.isEmpty
        hint.visibility = if (first) View.VISIBLE else View.GONE
        for (index in 1..GuideRegionPurpose.entries.size) {
            tools.getChildAt(index).visibility = if (first) View.GONE else View.VISIBLE
        }
        val above = !first && selection.centerY() > root.height / 2
        tools.layoutParams = (tools.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = Gravity.CENTER_HORIZONTAL or if (above) Gravity.TOP else Gravity.BOTTOM
            topMargin = if (above) dp(18) else 0
            bottomMargin = if (above) 0 else dp(18)
        }
        tools.visibility = View.VISIBLE
    }

    val visible get() = root.parent != null
    fun open(): Boolean = runCatching { wm.addView(root, params) }.isSuccess
    fun close() { if (root.parent != null) wm.removeViewImmediate(root) }
}
