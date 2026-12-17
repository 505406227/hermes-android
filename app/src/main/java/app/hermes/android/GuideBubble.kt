package app.hermes.android

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Only the status line is visible when parked over the middle of the screen. */
internal class GuideBubble(
    context: Context,
    bot: String,
    onOutside: (Boolean) -> Unit,
    private val pause: () -> Unit,
    private val resume: () -> Unit,
    private val stop: () -> Unit,
    private val voice: () -> Unit,
) {
    private val window = AssistOverlayWindow(context, initialTop = true, unavailable = stop, onOutside = onOutside)
    private val root = window.root
    private val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val ink = if (night) Color.rgb(227, 233, 254) else Color.rgb(28, 44, 91)
    private val tint = if (night) Color.rgb(163, 190, 255) else Color.rgb(48, 73, 160)
    private val paper = if (night) Color.rgb(29, 35, 57) else Color.rgb(249, 249, 247)
    private val name = TextView(context)
    private val status = TextView(context)
    private val review = TextView(context)
    private val reviewPane = object : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val budget = (resources.displayMetrics.heightPixels - dp(186)).coerceIn(dp(48), dp(320))
            val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) budget
            else minOf(budget, MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
        }
    }
    private val actions = LinearLayout(context)
    private val approval = LinearLayout(context)
    private var paused = false
    private var done = false
    private var compact = false
    private var dock = CapsuleDock.Right
    private val fold = Runnable { if (!paused && !done && approval.visibility != View.VISIBLE) expand(false) }
    private val stopControl = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            val u = resources.displayMetrics.density
            val x = width / 2f
            val y = height / 2f
            if (paused || done) {
                paint.color = if (done) tint else Color.rgb(194, 70, 60)
                canvas.drawRoundRect(x-7*u, y-7*u, x+7*u, y+7*u, 3*u, 3*u, paint)
            } else {
                paint.color = tint
                for (i in listOf(-4f,4f)) canvas.drawRoundRect(x+(i-2)*u, y-8*u, x+(i+2)*u, y+8*u, 2*u, 2*u, paint)
            }
        }
    }
    private val microphone = ImageButton(context)
    private val play = ImageButton(context)

    init {
        root.orientation = LinearLayout.VERTICAL
        root.gravity = Gravity.CENTER_HORIZONTAL
        root.setPadding(dp(6), 0, dp(6), 0)
        root.background = GradientDrawable().apply {
            setColor(paper)
            setStroke(dp(1), Color.argb(64, 97, 118, 174))
            cornerRadius = dp(22).toFloat()
        }
        root.elevation = dp(6).toFloat()
        val limit = (context.resources.displayMetrics.widthPixels - dp(44)).coerceAtLeast(dp(110))
        name.apply {
            setTextColor(tint)
            textSize = 13f
            maxWidth = minOf(dp(112), (limit - dp(146)).coerceAtLeast(dp(36)))
            text = bot
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(dp(12),0,dp(6),0)
            minimumHeight = dp(46)
            setOnClickListener { expand(compact) }
        }
        status.apply {
            setTextColor(ink)
            textSize = 15f
            maxWidth = minOf(limit, dp(292))
            minimumHeight = dp(46)
            setPadding(dp(10),dp(8),dp(10),dp(8))
            gravity = Gravity.CENTER
            setOnClickListener { expand(compact) }
        }
        actions.gravity = Gravity.CENTER
        actions.addView(name)
        fun action(icon: ImageButton, label: String, image: Int, handler: () -> Unit) {
            icon.contentDescription = label
            icon.setImageResource(image)
            icon.setColorFilter(tint)
            icon.setBackgroundColor(Color.TRANSPARENT)
            icon.setPadding(dp(12), dp(12), dp(12), dp(12))
            icon.setOnClickListener { handler() }
            actions.addView(icon, dp(48), dp(48))
        }
        action(microphone, "补充指令", R.drawable.ic_mic, voice)
        action(play, "继续", R.drawable.ic_play, resume)
        stopControl.setOnClickListener { if (paused || done) stop() else pause() }
        actions.addView(stopControl, dp(48), dp(48))
        root.addView(status)
        review.apply {
            setTextColor(ink)
            textSize = 15f
            maxWidth = minOf(limit, dp(292))
            minimumHeight = dp(46)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            gravity = Gravity.CENTER
        }
        reviewPane.apply {
            addView(review)
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            visibility = View.GONE
        }
        root.addView(reviewPane)
        root.addView(actions)
        root.addView(approval)
        window.handle(status, { root.removeCallbacks(fold) }) { next ->
            dock = next
            if (compact) expand(false) else scheduleFold()
        }
        window.handle(name, { root.removeCallbacks(fold) }) { next -> dock = next; scheduleFold() }
    }

    private fun dp(v: Int) = window.dp(v)
    val visible get() = window.attached
    fun show(): Boolean {
        update("正在看这一页")
        return window.attach()
    }

    fun covers(bounds: Rect): Boolean {
        if (!visible) return true
        val at = IntArray(2)
        root.getLocationOnScreen(at)
        return Rect.intersects(bounds, Rect(at[0], at[1], at[0] + root.width, at[1] + root.height))
    }

    private fun expand(open: Boolean) {
        if (!open && (paused || done || approval.visibility == View.VISIBLE)) return
        compact = !open
        actions.visibility = if (open) View.VISIBLE else View.GONE
        status.maxLines = if (open) 5 else 2
        status.ellipsize = TextUtils.TruncateAt.END
        status.text = if (!open && dock != CapsuleDock.Free) name.text else status.tag as? String
        scheduleFold()
    }

    private fun scheduleFold() {
        root.removeCallbacks(fold)
        if (!compact && !paused && !done && approval.visibility != View.VISIBLE) root.postDelayed(fold, 3600L)
    }

    fun update(text: String, paused: Boolean = false, done: Boolean = false, point: Rect? = null, approve: (() -> Unit)? = null) {
        this.paused = paused
        this.done = done
        status.tag = text
        status.text = text
        microphone.visibility = if (done) View.GONE else View.VISIBLE
        play.visibility = if (paused && !done) View.VISIBLE else View.GONE
        stopControl.contentDescription = if (paused || done) "停止" else "暂停"
        stopControl.invalidate()
        approval.removeAllViews()
        approval.visibility = if (approve != null) View.VISIBLE else View.GONE
        status.visibility = if (approve == null) View.VISIBLE else View.GONE
        reviewPane.visibility = approval.visibility
        review.text = if (approve != null) text else ""
        reviewPane.setOnScrollChangeListener(null)
        if (approve != null) {
            fun choice(label: String, go: () -> Unit) = Button(root.context, null, android.R.attr.borderlessButtonStyle).apply {
                this.text = label
                setTextColor(tint)
                minimumHeight = dp(48)
                filterTouchesWhenObscured = true
                setOnClickListener { if (parent === approval && isEnabled) go() }
                approval.addView(this)
            }
            choice("取消", pause)
            val allow = choice("允许一次", approve)
            allow.isEnabled = false
            allow.alpha = 0.42f
            reviewPane.scrollTo(0, 0)
            fun checkEnd() {
                if (allow.parent === approval && review.height > 0 && reviewPane.height > 0 &&
                    !reviewPane.canScrollVertically(1) && review.bottom <= reviewPane.height + reviewPane.scrollY
                ) {
                    allow.isEnabled = true
                    allow.alpha = 1f
                }
            }
            reviewPane.setOnScrollChangeListener { _, _, _, _, _ -> checkEnd() }
            reviewPane.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    reviewPane.viewTreeObserver.removeOnPreDrawListener(this)
                    checkEnd()
                    return true
                }
            })
        }
        // Keep the name as a drag handle while the full proposed text can be scrolled.
        if (paused || done || approve != null || !compact || dock != CapsuleDock.Free) expand(true) else expand(false)
        if (point != null) root.post { window.avoid(point) }
    }

    fun close() {
        root.removeCallbacks(fold)
        window.close()
    }
}
