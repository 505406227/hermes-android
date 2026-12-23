package app.hermes.android

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesBubbleBoundsSpec
import app.hermes.android.designsystem.HermesBubbleState
import app.hermes.android.designsystem.HermesMotionTokens.BubbleTimers
import app.hermes.android.designsystem.HermesMotionTokens.Durations
import app.hermes.android.designsystem.HermesMotionTokens.TypewriterCadence
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlin.math.roundToInt

internal data class BubblePresentation(
    val text: String,
    val state: HermesBubbleState,
    val appearance: HermesThemePackSpec,
)

/** Secure, non-focusing answer. Typing, dictation and explicit send stay in SessionReplyActivity. */
internal class GuideBubble(
    private val context: Context,
    close: () -> Unit,
    write: () -> Unit,
    appearance: HermesThemePackSpec,
) {
    private val spec = HermesBubbleBoundsSpec.Default
    private val window = AssistOverlayWindow(context, initialTop = true, unavailable = close, bubble = spec)
    private val root = window.root
    private val message = TextView(context)
    private val background = GradientDrawable()
    private val accessibility = context.getSystemService(AccessibilityManager::class.java)
    private var snapshot = BubblePresentation("处理中", HermesBubbleState.Working, appearance)
    private var touching = false
    private var tucked = false
    private var shown = 0
    private val reduceMotion get() =
        snapshot.appearance.reduceMotion || accessibility.isTouchExplorationEnabled || !ValueAnimator.areAnimatorsEnabled()

    private val tuck = Runnable { if (!reduceMotion && !touching) displayHandle(true) }
    private val dim =
        Runnable {
            if (!reduceMotion && !touching) {
                root
                    .animate()
                    .alpha(BubbleTimers.DimmedAlpha)
                    .setDuration(Durations.BubbleDimFadeMs.toLong())
                    .start()
            }
        }
    private val reveal = Runnable { revealMore() }
    private val explorationListener =
        AccessibilityManager.TouchExplorationStateChangeListener {
            displayHandle(false)
            revealMore()
        }

    init {
        root.orientation = LinearLayout.VERTICAL
        root.background = background
        root.elevation = dp(5).toFloat()
        root.filterTouchesWhenObscured = true
        message.apply {
            textSize = 15f
            maxLines = 3
            breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
            gravity = Gravity.CENTER_VERTICAL
            ellipsize = TextUtils.TruncateAt.END
            filterTouchesWhenObscured = true
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setOnClickListener { if (tucked) displayHandle(false) else write() }
            accessibilityDelegate =
                object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: AccessibilityNodeInfo,
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_DISMISS, "关闭气泡"))
                    }

                    override fun performAccessibilityAction(
                        host: View,
                        action: Int,
                        args: Bundle?,
                    ): Boolean {
                        if (action != AccessibilityNodeInfo.ACTION_DISMISS) return super.performAccessibilityAction(host, action, args)
                        close()
                        return true
                    }
                }
        }
        window.handle(
            message,
            onPress = {
                touching = true
                cancelStandby()
            },
            onRelease = { flicked ->
                touching = false
                if (flicked && !accessibility.isTouchExplorationEnabled) displayHandle(true) else scheduleStandby()
            },
        )
        root.addView(message)
        window.onResize = ::layout
        layout()
    }

    private fun dp(v: Int) = window.dp(v)

    private fun layout() {
        val metrics = context.resources.displayMetrics
        val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val appearance = snapshot.appearance
        val scheme = appearance.resolveColorScheme(appearance.themeMode.resolveDark(night), context)
        window.setDismissColors(scheme)
        val state = if (tucked) HermesBubbleState.Standby else snapshot.state
        val width = (metrics.widthPixels / metrics.density).dp
        val height = (metrics.heightPixels / metrics.density).dp
        val bounds = spec.resolveBounds(state, width, height, (root.height / metrics.density).dp, shown)
        val cue = state == HermesBubbleState.Approval || state == HermesBubbleState.Clarify
        background.setColor(
            when {
                tucked -> scheme.primary.toArgb()
                cue -> scheme.secondaryContainer.toArgb()
                else -> scheme.surfaceContainerLow.toArgb()
            },
        )
        background.setStroke(dp(1), scheme.outlineVariant.toArgb())
        background.cornerRadius = (if (tucked) spec.standbyCornerRadius else spec.cornerRadius).value * metrics.density
        message.setTextColor((if (cue) scheme.onSecondaryContainer else scheme.onSurface).toArgb())
        resizeWidth(state)
        val handleHeight = (spec.gestureConfig.standbyHandleHeight.value * metrics.density).roundToInt()
        message.minHeight = if (tucked) handleHeight else dp(48)
        message.maxHeight =
            if (tucked) {
                handleHeight
            } else {
                (bounds.maxHeight.value * metrics.density).roundToInt().coerceAtMost(metrics.heightPixels * 2 / 3)
            }
        val inset = if (tucked) 0 else dp(14)
        message.setPadding(inset, dp(8), inset, dp(8))
        message.contentDescription =
            if (tucked) {
                "展开会话气泡"
            } else if (cue) {
                snapshot.text
            } else {
                "回复会话，" + snapshot.text
            }
    }

    private fun resizeWidth(state: HermesBubbleState) {
        val metrics = context.resources.displayMetrics
        val width = (metrics.widthPixels / metrics.density).dp
        val target = spec.targetWidth(state, width, shown)
        val pixels = (target.value * metrics.density).roundToInt().coerceAtMost(metrics.widthPixels * 2 / 3)
        if (message.maxWidth != pixels) message.setWidth(pixels)
    }

    fun show(): Boolean {
        if (!window.attach()) return false
        accessibility.addTouchExplorationStateChangeListener(explorationListener)
        return true
    }

    fun update(next: BubblePresentation) {
        cancelStandby()
        root.removeCallbacks(reveal)
        if (tucked && (snapshot.text != next.text || snapshot.state != next.state)) displayHandle(false)
        val extending = snapshot.state == HermesBubbleState.Streaming && next.text.startsWith(snapshot.text)
        if (!extending) shown = 0
        snapshot = next
        layout()
        revealMore()
    }

    private fun revealMore() {
        root.removeCallbacks(reveal)
        if (tucked) return
        val text = snapshot.text
        shown =
            if (reduceMotion || snapshot.state != HermesBubbleState.Streaming) {
                text.length
            } else {
                val step = TypewriterCadence.bubbleCharsPerTick(text.length - shown)
                val end = minOf(shown + step, text.length)
                if (end < text.length && text[end].isLowSurrogate()) end + 1 else end
            }
        resizeWidth(snapshot.state)
        message.text = text.take(shown)
        if (shown < text.length) {
            root.postDelayed(reveal, TypewriterCadence.BubbleTickMs)
        } else {
            scheduleStandby()
        }
    }

    private fun displayHandle(value: Boolean) {
        cancelStandby()
        tucked = value
        root.alpha = if (value) BubbleTimers.StandbyHandleAlpha else 1f
        window.dock(value)
        message.text = if (value) "" else snapshot.text
        shown = snapshot.text.length
        layout()
        if (!value) scheduleStandby()
    }

    private fun cancelStandby() {
        root.removeCallbacks(tuck)
        root.removeCallbacks(dim)
        root.animate().cancel()
        root.alpha = if (tucked) BubbleTimers.StandbyHandleAlpha else 1f
    }

    private fun scheduleStandby() {
        cancelStandby()
        if (reduceMotion || tucked || touching) return
        val timeout = spec.standbyDurationMillis(snapshot.state, snapshot.text.length)
        if (timeout <= 0L) return
        root.postDelayed(dim, timeout - BubbleTimers.DimLeadMs)
        root.postDelayed(tuck, timeout)
    }

    fun covers(bounds: Rect): Boolean {
        if (!window.attached) return false
        val at = IntArray(2)
        root.getLocationOnScreen(at)
        return Rect.intersects(bounds, Rect(at[0], at[1], at[0] + root.width, at[1] + root.height))
    }

    fun close() {
        accessibility.removeTouchExplorationStateChangeListener(explorationListener)
        cancelStandby()
        root.removeCallbacks(reveal)
        window.close()
    }
}
