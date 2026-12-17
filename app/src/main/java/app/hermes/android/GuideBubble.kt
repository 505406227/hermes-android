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
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView

/** New words change the paper, never the controls. Only a tap opens the small toolbar. */
internal class GuideBubble(
    context: Context,
    onOutside: (GuideVirtualTap?) -> Unit,
    private val pause: () -> Unit,
    private val resume: () -> Unit,
    private val stop: () -> Unit,
    private val write: (Boolean) -> Unit,
    private val pin: () -> Unit,
    private val touch: () -> Unit,
    private val region: () -> Unit,
) {
    private val window = AssistOverlayWindow(context, initialTop = true, unavailable = stop, onOutside = onOutside)
    private val root = window.root
    private val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val ink = if (night) Color.rgb(236, 239, 253) else Color.rgb(30, 38, 66)
    private val tint = if (night) Color.rgb(169, 191, 255) else Color.rgb(54, 76, 158)
    private val paper = if (night) Color.rgb(33, 41, 64) else Color.rgb(251, 251, 246)
    private val accent = if (night) Color.rgb(255, 181, 98) else Color.rgb(204, 98, 29)
    private val status = TextView(context)
    private val actions = LinearLayout(context)
    private val toggle = TextView(context)
    private val clip = TextView(context)
    private val select = TextView(context)
    private var paused = false
    private var pinned = false
    private var expanded = false
    private var waiting = false
    private val fold = Runnable { expand(false) }
    private val message = LinearLayout(context)
    private val corner = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val triangle = Path()
        override fun onDraw(canvas: Canvas) {
            val unit = resources.displayMetrics.density
            canvas.save()
            canvas.translate(width / 2f, height / 2f)
            canvas.scale(unit, unit)
            if (paused) {
                paint.color = ink
                for (x in listOf(-3f, 3f)) canvas.drawRoundRect(x-1.3f,-5f,x+1.3f,5f,1.3f,1.3f,paint)
            } else {
                paint.color = when { pinned -> accent; waiting -> tint; else -> Color.argb(90, 115, 133, 193) }
                triangle.rewind()
                triangle.moveTo(-5f, -5f)
                triangle.lineTo(6f, -3f)
                triangle.lineTo(-1f, 5f)
                triangle.close()
                canvas.drawPath(triangle, paint)
                paint.color = if (pinned) tint else Color.argb(128, 125, 151, 224)
                triangle.rewind()
                triangle.moveTo(-1f, 5f)
                triangle.lineTo(6f, -3f)
                triangle.lineTo(5f, 6f)
                triangle.close()
                canvas.drawPath(triangle, paint)
            }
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
            breakStrategy = android.text.Layout.BREAK_STRATEGY_BALANCED
            maxWidth = minOf((context.resources.displayMetrics.widthPixels - dp(80)).coerceAtLeast(dp(104)), dp(268))
            minHeight = dp(48)
            setPadding(dp(4),dp(9),dp(9),dp(9))
            gravity = Gravity.CENTER_VERTICAL
            ellipsize = TextUtils.TruncateAt.END
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        message.addView(status)
        message.setOnClickListener { expand(!expanded) }
        window.handle(message, hold = { root.removeCallbacks(fold); touch() }, onStillHold = pin) { scheduleFold() }
        actions.gravity = Gravity.CENTER
        fun button(icon: Int, label: String, press: () -> Unit) {
            actions.addView(ImageButton(context).apply {
                contentDescription = label
                setImageResource(icon)
                setColorFilter(tint)
                setBackgroundColor(Color.TRANSPARENT)
                setPadding(dp(13),dp(13),dp(13),dp(13))
                filterTouchesWhenObscured = true
                setOnClickListener { press() }
            }, dp(48), dp(48))
        }
        fun action(view: TextView, label: String, press: () -> Unit) {
            view.apply {
                gravity = Gravity.CENTER
                textSize = 14f
                setTextColor(tint)
                text = label
                minWidth = dp(48)
                minHeight = dp(48)
                filterTouchesWhenObscured = true
                setOnClickListener { press() }
            }
            actions.addView(view)
        }
        button(R.drawable.ic_edit, "打字聊天") { write(false) }
        button(R.drawable.ic_mic, "语音聊天") { write(true) }
        action(clip, "夹住") { pin() }
        action(select, "框选") { expand(false); region() }
        action(toggle, "暂停") { if (paused) resume() else pause() }
        action(TextView(context), "结束") { stop() }
        root.addView(message)
        root.addView(actions)
        expand(false)
    }

    private fun dp(v: Int) = window.dp(v)
    val visible get() = window.attached

    fun show(): Boolean {
        expand(false)
        return window.attach()
    }

    fun whenVisible(block: () -> Unit) {
        root.post { if (visible) block() }
    }

    fun selection(enabled: Boolean, watching: Boolean) {
        select.visibility = if (enabled || watching) View.VISIBLE else View.GONE
        select.text = if (watching) "不看了" else "框选"
    }

    fun covers(bounds: Rect): Boolean {
        if (!visible) return true
        val at = IntArray(2)
        root.getLocationOnScreen(at)
        return Rect.intersects(bounds, Rect(at[0], at[1], at[0] + root.width, at[1] + root.height))
    }

    private fun expand(open: Boolean) {
        expanded = open
        actions.visibility = if (open) View.VISIBLE else View.GONE
        status.maxLines = if (open) 6 else 3
        scheduleFold()
    }

    private fun scheduleFold() {
        root.removeCallbacks(fold)
        if (expanded && !root.isAccessibilityFocused) root.postDelayed(fold, 6000L)
    }

    fun update(text: String, paused: Boolean, pinned: Boolean, watching: Boolean, canPin: Boolean, point: Rect? = null) {
        val changed = pinned != this.pinned
        this.paused = paused
        this.pinned = pinned
        waiting = watching
        if (status.text.toString() != text) status.text = text
        toggle.text = if (paused) "继续" else "暂停"
        clip.text = if (pinned) "放下" else "夹住"
        clip.isEnabled = pinned || canPin && !paused
        clip.alpha = if (clip.isEnabled) 1f else 0.4f
        clip.contentDescription = if (pinned) "放下夹住的页面" else "夹住当前页"
        corner.contentDescription = when {
            paused -> "已暂停"
            pinned -> "已夹住一页"
            watching -> "在看当前页"
            else -> "未读取页面"
        }
        corner.invalidate()
        if (changed && visible && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            corner.rotation = if (pinned) -65f else 65f
            corner.animate().rotation(0f).setDuration(200).start()
        }
        if (point != null) root.post { window.avoid(point) }
    }

    fun close() {
        root.removeCallbacks(fold)
        corner.animate().cancel()
        window.close()
    }
}
