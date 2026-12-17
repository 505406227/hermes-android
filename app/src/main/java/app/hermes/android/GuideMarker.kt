package app.hermes.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import kotlin.math.min

/** A pointer only. The touch always goes to the underlying app. */
internal class GuideMarker(context: Context) : View(context) {
    private val manager = context.getSystemService(WindowManager::class.java)
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    )
    private val target = Rect()
    private val local = RectF()
    private val offset = IntArray(2)
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private var progress = 1f
    private var intro: ValueAnimator? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun mark(at: Rect): Boolean {
        if (parent == null && runCatching { manager.addView(this, params) }.isFailure) return false
        target.set(at)
        intro?.cancel()
        progress = 1f
        if (ValueAnimator.areAnimatorsEnabled()) {
            intro = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 360
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    progress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }
        invalidate()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        if (target.isEmpty) return
        getLocationOnScreen(offset)
        local.set(target)
        local.offset(-offset[0].toFloat(), -offset[1].toFloat())
        val inset = density * (4f + (1f - progress) * 9)
        local.inset(-inset, -inset)
        if (!local.intersect(density * 3, density * 3, width - density * 3, height - density * 3)) return
        val radius = min(18 * density, local.height() / 2f)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = density * 5f
        paint.color = Color.argb(221, 255, 255, 255)
        canvas.drawRoundRect(local, radius, radius, paint)
        paint.color = Color.rgb(48, 81, 186)
        paint.strokeWidth = density * 2.5f
        canvas.drawRoundRect(local, radius, radius, paint)
        val y = if (local.top >= 11 * density) local.top else local.bottom
        val x = local.centerX()
        paint.style = Paint.Style.FILL
        canvas.drawCircle(x, y, 7.5f * density, paint)
        paint.color = Color.rgb(255, 186, 100)
        canvas.drawCircle(x, y, 4.5f * density, paint)
    }

    fun hide() {
        intro?.cancel()
        intro = null
        target.setEmpty()
        if (parent != null) runCatching { manager.removeViewImmediate(this) }
    }
}
