package app.hermes.android

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import kotlin.math.roundToInt

internal class PhoneAssistOverlay(
    private val context: Context,
) {
    private var progress: Button? = null
    private var window: AssistOverlayWindow? = null

    fun show(
        fill: Boolean,
        onApply: () -> Unit,
        onStop: () -> Unit,
        onCollect: (() -> Unit)? = null,
    ): Boolean {
        val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val display = AssistOverlayWindow(context, initialTop = true, unavailable = onStop)
        val column =
            display.root.apply {
                setPadding(dp(4), 0, dp(4), 0)
                background =
                    GradientDrawable().apply {
                        setColor(if (dark) Color.rgb(45, 42, 37) else Color.rgb(255, 251, 246))
                        cornerRadius = dp(18).toFloat()
                    }
                elevation = dp(6).toFloat()
            }

        fun button(
            label: String,
            run: () -> Unit,
        ) {
            column.addView(
                Button(context, null, android.R.attr.borderlessButtonStyle).apply {
                    text = label
                    isAllCaps = false
                    minWidth = dp(52)
                    minimumHeight = dp(48)
                    setTextColor(if (dark) Color.WHITE else Color.rgb(35, 32, 28))
                    setOnClickListener { run() }
                },
            )
        }
        val grip =
            object : View(context) {
                private val paint =
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = if (dark) Color.rgb(191, 191, 203) else Color.rgb(103, 105, 120)
                    }

                override fun onDraw(canvas: Canvas) {
                    val unit = resources.displayMetrics.density
                    for (columnIndex in listOf(-1, 1)) {
                        for (line in -1..1) {
                            canvas.drawCircle(width / 2f + columnIndex * unit * 3, height / 2f + line * unit * 6, unit * 1.6f, paint)
                        }
                    }
                }
            }
        grip.contentDescription = "长按移动协助按钮"
        column.addView(grip, LinearLayout.LayoutParams(dp(36), dp(48)))
        display.handle(grip)
        button(if (fill) "填入此处" else "读取本页", onApply)
        if (onCollect != null) {
            button("连读", onCollect)
            progress = column.getChildAt(column.childCount - 1) as Button
        }
        button("停止", onStop)
        if (!display.attach()) return false
        window = display
        return true
    }

    fun collecting(count: Int) {
        progress?.text = "完成 · $count"
        window?.root?.getChildAt(1)?.visibility = View.GONE
    }

    fun remove() {
        val old = window ?: return
        window = null
        old.close()
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).roundToInt()
}
