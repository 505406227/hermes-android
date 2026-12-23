package app.hermes.android

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import androidx.compose.material3.ColorScheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Density
import app.hermes.android.designsystem.HermesBubbleGestureConfig
import app.hermes.android.designsystem.HermesIcon
import kotlin.math.roundToInt

/** Non-interactive target shown only while a user is already dragging the session bubble. */
internal class BubbleDismissZone(
    private val context: Context,
    private val manager: WindowManager,
    private val type: Int,
    private val config: HermesBubbleGestureConfig,
) {
    private var scheme: ColorScheme? = null
    private var target: ImageView? = null
    private var hot = false
    private val location = IntArray(2)

    fun setColors(value: ColorScheme) {
        scheme = value
    }

    private fun attach(): ImageView? {
        val metrics = context.resources.displayMetrics
        val compact = metrics.heightPixels / metrics.density < 480f
        val size = if (compact) config.dismissZoneCompactSize else config.dismissZoneSize
        val margin = if (compact) config.dismissZoneCompactBottomOffset else config.dismissZoneBottomOffset
        val pixels = (size.value * metrics.density).roundToInt()
        val params =
            WindowManager
                .LayoutParams(
                    pixels,
                    pixels,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_SECURE,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    y = (margin.value * metrics.density).roundToInt()
                }
        val icon =
            ImageView(context).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setImageResource(HermesIcon.Trash.drawableRes)
                scaleType = ImageView.ScaleType.CENTER
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
            }
        try {
            manager.addView(icon, params)
        } catch (_: WindowManager.BadTokenException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        target = icon
        return icon
    }

    fun update(
        event: MotionEvent,
        bubble: View,
    ): Boolean {
        val palette = scheme ?: return false
        val icon = target ?: attach() ?: return false
        val metrics = context.resources.displayMetrics
        // Measure the actual inset-adjusted location, including gesture/navigation bars.
        val inside =
            if (icon.isLaidOut && icon.isAttachedToWindow) {
                icon.getLocationOnScreen(location)
                val center = Offset(location[0] + icon.width / 2f, location[1] + icon.height / 2f)
                bubble.getLocationOnScreen(location)
                config.isDismissHot(
                    pointerPosition = Offset(event.rawX, event.rawY),
                    bubbleBottomCenter = Offset(location[0] + bubble.width / 2f, (location[1] + bubble.height).toFloat()),
                    dismissCenter = center,
                    hostBottomY = metrics.heightPixels.toFloat(),
                    density = Density(metrics.density),
                )
            } else {
                false
            }
        if (hot != inside || icon.imageTintList == null) {
            hot = inside
            icon.scaleX = if (hot) config.dismissHotScale else 1f
            icon.scaleY = icon.scaleX
            (icon.background as GradientDrawable).setColor((if (hot) palette.error else palette.inverseSurface).toArgb())
            icon.imageTintList = ColorStateList.valueOf((if (hot) palette.onError else palette.inverseOnSurface).toArgb())
        }
        return inside
    }

    fun hide() {
        val icon = target ?: return
        target = null
        if (icon.parent != null) manager.removeViewImmediate(icon)
        hot = false
    }
}
