package app.hermes.android

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/** The answer is the button. There is no passive reader, timer, or gesture on the underlying app. */
internal class GuideBubble(
    context: Context,
    close: () -> Unit,
    write: () -> Unit,
) {
    private val window = AssistOverlayWindow(context, initialTop = true, unavailable = close)
    private val root = window.root
    private val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val ink = if (night) Color.rgb(236, 239, 253) else Color.rgb(30, 38, 66)
    private val tint = if (night) Color.rgb(169, 191, 255) else Color.rgb(54, 76, 158)
    private val paper = if (night) Color.rgb(33, 41, 64) else Color.rgb(251, 251, 246)
    private val status = TextView(context)
    private var waiting = false
    private val message = LinearLayout(context)
    private val corner = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val triangle = Path()
        override fun onDraw(canvas: Canvas) {
            val unit = resources.displayMetrics.density
            canvas.save()
            canvas.translate(width / 2f, height / 2f)
            canvas.scale(unit, unit)
            paint.color = if (waiting) tint else Color.argb(132, 115, 133, 193)
            triangle.rewind()
            triangle.moveTo(-5f, -5f)
            triangle.lineTo(6f, -3f)
            triangle.lineTo(-1f, 5f)
            triangle.close()
            canvas.drawPath(triangle, paint)
            paint.color = Color.argb(128, 125, 151, 224)
            triangle.rewind()
            triangle.moveTo(-1f, 5f)
            triangle.lineTo(6f, -3f)
            triangle.lineTo(5f, 6f)
            triangle.close()
            canvas.drawPath(triangle, paint)
            canvas.restore()
        }
    }

    init {
        root.orientation = LinearLayout.VERTICAL
        root.gravity = Gravity.CENTER_HORIZONTAL
        root.setPadding(dp(6), 0, dp(6), 0)
        root.background = GradientDrawable().apply {
            setColor(paper)
            setStroke(dp(1), Color.argb(55, 97, 118, 174))
            cornerRadius = dp(23).toFloat()
        }
        root.elevation = dp(5).toFloat()
        message.gravity = Gravity.CENTER_VERTICAL
        message.setPadding(dp(7),0,dp(5),0)
        message.addView(corner, dp(20), dp(28))
        status.apply {
            setTextColor(ink)
            textSize = 15f
            maxLines = 3
            breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
            maxWidth = minOf((context.resources.displayMetrics.widthPixels - dp(80)).coerceAtLeast(dp(104)), dp(268))
            minHeight = dp(48)
            setPadding(dp(4),dp(9),dp(9),dp(9))
            gravity = Gravity.CENTER_VERTICAL
            ellipsize = TextUtils.TruncateAt.END
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        message.addView(status)
        message.filterTouchesWhenObscured = true
        message.setOnClickListener { write() }
        window.handle(message)
        root.addView(message)
    }

    private fun dp(v: Int) = window.dp(v)
    fun show() = window.attach()
    fun update(text: String, busy: Boolean) {
        if (status.text.toString() != text) status.text = text
        message.contentDescription = "回复会话，$text"
        if (waiting != busy) {
            waiting = busy
            corner.invalidate()
        }
    }

    fun covers(bounds: Rect): Boolean {
        if (!window.attached) return false
        val at = IntArray(2)
        root.getLocationOnScreen(at)
        return Rect.intersects(bounds, Rect(at[0], at[1], at[0] + root.width, at[1] + root.height))
    }
    fun close() = window.close()
}
