package app.hermes.android

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.text.LineBreaker
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.StaticLayout
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesBubbleBoundsSpec
import app.hermes.android.designsystem.HermesBubbleState
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesMotionTokens.BubbleTimers
import app.hermes.android.designsystem.HermesMotionTokens.Durations
import app.hermes.android.designsystem.HermesMotionTokens.TypewriterCadence
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlin.math.roundToInt

internal data class BubblePresentation(
    val text: String,
    val state: HermesBubbleState,
    val appearance: HermesThemePackSpec,
    val actionLabel: String? = null,
    val actionEnabled: Boolean = true,
    val statusNotice: String? = null,
    val hasRecoveryDraft: Boolean = false,
)

/**
 * Pure matte three-section floating session bubble (D-01 / D-03):
 * - Top drag header (`dragHeader`) owns drag, flick-to-tuck, tap-to-toggle standby, and drag-to-dismiss.
 * - Middle independent [ScrollView] (`bodyScroll`) renders full long replies without truncation or slicing lines.
 * - Bottom compact footer (`footerBar`) shows confirmation CTA or matte reply trigger / focus-scoped inline input.
 */
internal class GuideBubble(
    private val context: Context,
    private val close: () -> Unit,
    private val write: () -> Unit,
    appearance: HermesThemePackSpec,
    private val inlineReplySupported: Boolean = context !is android.accessibilityservice.AccessibilityService,
    private val openSession: (() -> Unit)? = null,
    private val onInlineSend: ((text: String, onResult: (accepted: Boolean, error: String?) -> Unit) -> Unit)? = null,
    private val draftText: (() -> String)? = null,
    private val onDraftChange: ((String) -> Unit)? = null,
    private val hasRecoveryDraft: (() -> Boolean)? = null,
) {
    private val spec = HermesBubbleBoundsSpec.Default
    private val window = AssistOverlayWindow(context, initialTop = true, unavailable = close, bubble = spec)
    private val root = window.root
    private val accessibility = context.getSystemService(AccessibilityManager::class.java)
    private val inputMethod = context.getSystemService(InputMethodManager::class.java)
    private val overlayWindowManager: WindowManager? by lazy(LazyThreadSafetyMode.NONE) {
        runCatching {
            val display =
                context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
                    ?: return@runCatching null
            val type =
                if (context is android.accessibilityservice.AccessibilityService) {
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                } else {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                }
            context
                .createWindowContext(display, type, null)
                .getSystemService(WindowManager::class.java)
        }.getOrNull()
    }

    private val background = GradientDrawable()
    private val dragHeader = LinearLayout(context)
    private val grabPill = View(context)
    private val grabPillBg = GradientDrawable()
    private val statusRow = LinearLayout(context)
    private val statusDot = View(context)
    private val statusDotBg = GradientDrawable()
    private val statusLabel = TextView(context)
    private val headerDivider = View(context)

    private val bodyScroll = MaxHeightScrollView(context)
    private val message = TextView(context)

    private val footerDivider = View(context)
    private val footerScroll = BoundedScrollView(context)
    private val footerBar = LinearLayout(context)
    private val footerNotice = TextView(context)
    private val confirmButton = TextView(context)
    private val replyTrigger = TextView(context)
    private val inlinePanel = LinearLayout(context)
    private val inlineInputBg = GradientDrawable()
    private val inlineInput = EditText(context)
    private val inlineError = TextView(context)
    private val inlineActions = LinearLayout(context)
    private val inlineExpandButton = ImageView(context)
    private val inlineCollapseButton = TextView(context)
    private val inlineSendButton = TextView(context)

    private var snapshot = BubblePresentation("处理中", HermesBubbleState.Working, appearance)
    private var activeScheme: ColorScheme = resolveScheme(appearance)
    private var touching = false
    private var tucked = false
    private var inlineEditing = false
    private var inlineSubmitting = false
    private var inlineOpenedAtMs = 0L
    private var inlineLocalError: String? = null
    private var imeBottomPx = 0
    private var imeLastChangedAtMs = 0L
    private var lastScrollbarColor = 0
    private var syncingInput = false
    private var shown = 0
    private var standbyDeadlineMs = 0L
    private var pendingScrollExtend = false

    val isAccessibilityOverlay: Boolean
        get() = window.isAccessibilityOverlay

    val canInlineReply: Boolean
        get() = inlineReplySupported && onInlineSend != null

    private val reduceMotion
        get() =
            snapshot.appearance.reduceMotion ||
                accessibility.isTouchExplorationEnabled ||
                !ValueAnimator.areAnimatorsEnabled()

    private val dismissDelegate =
        object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(
                host: View,
                info: AccessibilityNodeInfo,
            ) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.addAction(
                    AccessibilityNodeInfo.AccessibilityAction(
                        AccessibilityNodeInfo.ACTION_DISMISS,
                        "关闭气泡",
                    ),
                )
            }

            override fun performAccessibilityAction(
                host: View,
                action: Int,
                args: Bundle?,
            ): Boolean {
                if (action != AccessibilityNodeInfo.ACTION_DISMISS) {
                    return super.performAccessibilityAction(host, action, args)
                }
                close()
                return true
            }
        }

    private val tuck = Runnable { if (!reduceMotion && !touching && !inlineEditing) displayHandle(true) }
    private val dim =
        Runnable {
            if (!reduceMotion && !touching && !inlineEditing) {
                root
                    .animate()
                    .alpha(BubbleTimers.DimmedAlpha)
                    .setDuration(Durations.BubbleDimFadeMs.toLong())
                    .start()
            }
        }
    private val reveal = Runnable { revealMore() }
    private val deferredFocusLossCheck =
        Runnable {
            if (inlineEditing && window.attached && !root.hasWindowFocus()) {
                collapseInlineEditor()
            }
        }
    private val scrollExtend =
        Runnable {
            pendingScrollExtend = false
            if (!reduceMotion && !tucked && !inlineEditing && window.attached) {
                scheduleStandby(extended = true)
            }
        }
    private val explorationListener =
        AccessibilityManager.TouchExplorationStateChangeListener {
            displayHandle(false)
            revealMore()
        }

    private val inputWatcher =
        object : TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?,
                start: Int,
                count: Int,
                after: Int,
            ) = Unit

            override fun onTextChanged(
                s: CharSequence?,
                start: Int,
                before: Int,
                count: Int,
            ) = Unit

            override fun afterTextChanged(s: Editable?) {
                if (syncingInput) return
                inlineLocalError = null
                onDraftChange?.invoke(s?.toString().orEmpty())
                applyInlineActionState()
            }
        }

    init {
        buildHierarchy()
        wireInteractions()
        window.onResize = ::layout
        window.onBackPressed = {
            if (inlineEditing) {
                collapseInlineEditor()
                true
            } else {
                false
            }
        }
        window.onFocusLost = {
            if (!inlineEditing) {
                root.removeCallbacks(deferredFocusLossCheck)
                false
            } else {
                val delayMs =
                    computeDeferredFocusLossDelayMs(
                        nowMs = SystemClock.elapsedRealtime(),
                        openedAtMs = inlineOpenedAtMs,
                        imeChangedAtMs = imeLastChangedAtMs,
                        guardMs = FOCUS_LOSS_GUARD_MS,
                    )
                root.removeCallbacks(deferredFocusLossCheck)
                if (delayMs > 0L) {
                    root.postDelayed(deferredFocusLossCheck, delayMs)
                    false
                } else {
                    collapseInlineEditor()
                    true
                }
            }
        }
        layout()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildHierarchy() {
        root.orientation = LinearLayout.VERTICAL
        root.background = background
        root.elevation = 0f
        root.clipToOutline = true
        root.filterTouchesWhenObscured = true
        root.accessibilityDelegate = dismissDelegate
        root.setOnApplyWindowInsetsListener { _, insets ->
            val nextIme = insets.getInsets(WindowInsets.Type.ime()).bottom
            if (nextIme != imeBottomPx) {
                imeBottomPx = nextIme
                imeLastChangedAtMs = SystemClock.elapsedRealtime()
                if (inlineEditing && window.attached) {
                    root.post {
                        if (inlineEditing && window.attached) layout()
                    }
                }
            }
            insets
        }

        // 1. Top drag header: exclusively owns drag / flick-to-tuck / tap-to-toggle / drag-to-dismiss.
        grabPillBg.shape = GradientDrawable.RECTANGLE
        grabPill.background = grabPillBg
        statusDotBg.shape = GradientDrawable.OVAL
        statusDot.background = statusDotBg
        statusLabel.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(typeface, Typeface.NORMAL)
            maxLines = 1
            includeFontPadding = false
        }
        statusRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(statusDot, LinearLayout.LayoutParams(dp(6), dp(6)))
            addView(
                statusLabel,
                LinearLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginStart = dp(5) },
            )
        }
        dragHeader.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
            accessibilityDelegate = dismissDelegate
            addView(grabPill, LinearLayout.LayoutParams(dp(36), dp(4)))
            addView(
                statusRow,
                LinearLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(4) },
            )
        }

        // 2. Middle independent ScrollView containing full non-truncated reply text.
        message.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            maxLines = Int.MAX_VALUE
            ellipsize = null
            breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
            setLineSpacing(0f, 1.25f)
            includeFontPadding = false
            gravity = Gravity.START or Gravity.TOP
            filterTouchesWhenObscured = true
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setTextIsSelectable(false)
            accessibilityDelegate = dismissDelegate
        }
        bodyScroll.apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
            scrollBarSize = dp(5)
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isFillViewport = false
            isNestedScrollingEnabled = true
            clipToPadding = true
            setPadding(0, dp(10), 0, dp(10))
            addView(
                message,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        // 3. Bottom compact matte footer (pending confirmation CTA, reply trigger, or inline editor).
        footerNotice.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            includeFontPadding = false
            visibility = View.GONE
            setPadding(dp(2), 0, dp(2), dp(4))
        }
        confirmButton.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            text = "处理待确认请求"
            contentDescription = "处理待确认请求，打开原会话"
            minimumHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
            accessibilityDelegate = dismissDelegate
        }
        replyTrigger.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 1
            text = "回复…"
            contentDescription = "回复当前会话"
            minimumHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
            accessibilityDelegate = dismissDelegate
        }

        inlineInput.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            minLines = 1
            maxLines = 4
            hint = "回复会话…"
            background = inlineInputBg
            gravity = Gravity.START or Gravity.TOP
            setPadding(dp(12), dp(8), dp(12), dp(8))
            inputType =
                InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            filterTouchesWhenObscured = true
            contentDescription = "输入回复内容"
            addTextChangedListener(inputWatcher)
        }
        inlineError.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            includeFontPadding = false
            visibility = View.GONE
            setPadding(dp(4), dp(4), dp(4), 0)
        }
        inlineExpandButton.apply {
            setImageResource(HermesIcon.Fullscreen.drawableRes)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(14), dp(14), dp(14), dp(14))
            contentDescription = "展开完整回复面板"
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
        }
        inlineCollapseButton.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            maxLines = 1
            text = "收起"
            contentDescription = "收起输入框"
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
        }
        inlineSendButton.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            text = "发送"
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
        }
        inlineActions.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(inlineExpandButton, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(Space(context), LinearLayout.LayoutParams(0, 1, 1f))
            addView(
                inlineCollapseButton,
                LinearLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(6) },
            )
            addView(
                inlineSendButton,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        inlinePanel.apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(
                inlineInput,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                inlineError,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                inlineActions,
                LinearLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(6) },
            )
        }
        footerBar.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(10))
            addView(
                footerNotice,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                confirmButton,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                replyTrigger,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                inlinePanel,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        footerScroll.apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isFillViewport = false
            addView(
                footerBar,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        root.addView(
            dragHeader,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(headerDivider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        root.addView(
            bodyScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(footerDivider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        root.addView(
            footerScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun wireInteractions() {
        // Drag/flick/dismiss ONLY binds to dragHeader so ScrollView vertical scrolling is never hijacked.
        dragHeader.setOnClickListener {
            displayHandle(!tucked)
        }
        window.handle(
            dragHeader,
            onPress = {
                touching = true
                cancelStandby()
            },
            onRelease = { flicked ->
                touching = false
                if (flicked && !accessibility.isTouchExplorationEnabled) {
                    displayHandle(true)
                } else {
                    scheduleStandby()
                }
            },
        )

        // Never consume bodyScroll touch events; only pause/extend standby timer while user reads.
        bodyScroll.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touching = true
                    cancelStandby()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    touching = false
                    scheduleStandby(extended = true)
                }
            }
            false
        }
        bodyScroll.setOnScrollChangeListener { _, _, _, _, _ ->
            if (!tucked && !inlineEditing && !reduceMotion && !pendingScrollExtend) {
                pendingScrollExtend = true
                root.postDelayed(scrollExtend, BubbleTimers.ScrollExtendDebounceMs)
            }
        }

        confirmButton.setOnClickListener {
            collapseInlineEditor()
            (openSession ?: write).invoke()
        }
        replyTrigger.setOnClickListener {
            if (canInlineReply && !snapshot.hasRecoveryDraft && hasRecoveryDraft?.invoke() != true) {
                openInlineEditor()
            } else {
                write()
            }
        }
        inlineExpandButton.setOnClickListener {
            collapseInlineEditor()
            write()
        }
        inlineCollapseButton.setOnClickListener {
            collapseInlineEditor()
        }
        inlineSendButton.setOnClickListener {
            submitInline()
        }
        inlineInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitInline()
                true
            } else {
                false
            }
        }
    }

    private fun dp(v: Int): Int = window.dp(v)

    private fun resolveScheme(appearance: HermesThemePackSpec): ColorScheme {
        val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        return appearance.resolveColorScheme(appearance.themeMode.resolveDark(night), context)
    }

    private fun withAlpha(
        argb: Int,
        fraction: Float,
    ): Int {
        val alpha = (fraction.coerceIn(0f, 1f) * 255f).roundToInt()
        return (argb and 0x00FFFFFF) or (alpha shl 24)
    }

    private fun pillBackground(
        fillArgb: Int,
        strokeArgb: Int? = null,
        strokeWidthPx: Int = 0,
        rippleArgb: Int? = null,
        radiusPx: Float = dp(999).toFloat(),
    ): android.graphics.drawable.Drawable {
        val shape =
            GradientDrawable().apply {
                setColor(fillArgb)
                cornerRadius = radiusPx
                if (strokeArgb != null && strokeWidthPx > 0) setStroke(strokeWidthPx, strokeArgb)
            }
        if (rippleArgb == null) return shape
        return RippleDrawable(ColorStateList.valueOf(rippleArgb), shape, shape)
    }

    private fun layout() {
        val metrics = context.resources.displayMetrics
        val scheme = resolveScheme(snapshot.appearance)
        activeScheme = scheme
        window.setDismissColors(scheme)

        val state = if (tucked) HermesBubbleState.Standby else snapshot.state
        val cue = state == HermesBubbleState.Approval || state == HermesBubbleState.Clarify
        val hostWidthDp = (metrics.widthPixels / metrics.density).dp
        val maxAllowedWidthPx = (metrics.widthPixels * 2 / 3).coerceAtLeast(1)
        val (viewportHeightPx, bottomBarInsetPx) = resolveViewportMetrics()
        val currentImeBottomPx = if (inlineEditing) (imeBottomPx - bottomBarInsetPx).coerceAtLeast(0) else 0
        val maxAllowedHeightPx =
            computeMaxBubbleHeightPx(
                viewportHeightPx = viewportHeightPx,
                imeBottomPx = currentImeBottomPx,
                verticalMarginPx = dp(16),
            )

        val strokePx = dp(1)
        val dividerHeightPx = dp(1)
        background.setColor(
            if (tucked) scheme.primary.toArgb() else scheme.surfaceContainerLow.toArgb(),
        )
        background.setStroke(strokePx, scheme.outlineVariant.toArgb())
        background.cornerRadius =
            (if (tucked) spec.standbyCornerRadius else spec.cornerRadius).value * metrics.density

        val dividerAlpha = if (scheme.background.luminance() < 0.5f) 0.52f else 0.72f
        val dividerColor = withAlpha(scheme.outlineVariant.toArgb(), dividerAlpha)
        headerDivider.setBackgroundColor(dividerColor)
        footerDivider.setBackgroundColor(dividerColor)

        val thumbColor = withAlpha(scheme.outlineVariant.toArgb(), 0.65f)
        if (thumbColor != lastScrollbarColor) {
            lastScrollbarColor = thumbColor
            val thumb =
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(thumbColor)
                    cornerRadius = dp(2).toFloat()
                    setSize(dp(3), dp(24))
                }
            bodyScroll.verticalScrollbarThumbDrawable = InsetDrawable(thumb, 0, 0, dp(2), 0)
        }

        if (tucked) {
            val handleWidthPx = (spec.gestureConfig.standbyHandleWidth.value * metrics.density).roundToInt()
            val handleHeightPx = (spec.gestureConfig.standbyHandleHeight.value * metrics.density).roundToInt()
            grabPillBg.setColor(withAlpha(scheme.onPrimary.toArgb(), 0.85f))
            grabPillBg.cornerRadius = dp(2).toFloat()
            updateLinearSize(grabPill, dp(4), dp(28))
            statusRow.visibility = View.GONE
            dragHeader.minimumWidth = handleWidthPx
            dragHeader.minimumHeight = handleHeightPx
            dragHeader.setPadding(0, 0, 0, 0)
            updateLinearSize(dragHeader, handleWidthPx, handleHeightPx)
            dragHeader.contentDescription = "展开会话气泡"

            headerDivider.visibility = View.GONE
            bodyScroll.visibility = View.GONE
            footerDivider.visibility = View.GONE
            footerScroll.visibility = View.GONE
            return
        }

        // Expanded three-section layout: header / scrollable body / footer.
        val measureState =
            when {
                inlineEditing -> HermesBubbleState.Keyboard
                else -> state
            }
        val lengthForWidth =
            if (state == HermesBubbleState.Streaming) {
                shown
            } else {
                snapshot.text.length
            }
        val targetWidthPx =
            (spec.targetWidth(measureState, hostWidthDp, lengthForWidth).value * metrics.density)
                .roundToInt()
                .coerceAtMost(maxAllowedWidthPx)

        // Header styling and compact status chip.
        val statusText =
            when (state) {
                HermesBubbleState.Thinking -> "思考中"
                HermesBubbleState.Working -> "处理中"
                HermesBubbleState.Streaming -> "回复中"
                HermesBubbleState.Approval -> "待审批"
                HermesBubbleState.Clarify -> "待确认"
                else -> null
            }
        grabPillBg.setColor(withAlpha(scheme.onSurfaceVariant.toArgb(), 0.34f))
        grabPillBg.cornerRadius = dp(2).toFloat()
        updateLinearSize(grabPill, dp(36), dp(4))
        statusRow.visibility = if (statusText != null) View.VISIBLE else View.GONE
        if (statusText != null) {
            statusDotBg.setColor(
                if (cue) scheme.onSecondaryContainer.toArgb() else scheme.primary.toArgb(),
            )
            statusLabel.text = statusText
            statusLabel.setTextColor(
                if (cue) scheme.onSecondaryContainer.toArgb() else scheme.onSurfaceVariant.toArgb(),
            )
        }
        dragHeader.minimumWidth = 0
        dragHeader.minimumHeight = dp(48)
        dragHeader.setPadding(dp(12), dp(6), dp(12), dp(6))
        updateLinearSize(dragHeader, targetWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        dragHeader.contentDescription =
            if (statusText != null) {
                "$statusText，双击折叠气泡，拖动调整位置，拖至底部关闭"
            } else {
                "气泡把手，双击折叠，拖动调整位置，拖至底部关闭"
            }

        // Body styling (vertical padding lives on bodyScroll so line-snapping clips cleanly).
        message.setTextColor(scheme.onSurface.toArgb())
        message.setPadding(dp(14), 0, dp(14), 0)
        message.contentDescription =
            if (cue) snapshot.text else "回复内容，" + snapshot.text

        // Footer styling.
        val noticeText = snapshot.statusNotice?.takeIf { !inlineEditing && it.isNotBlank() }
        footerNotice.visibility = if (noticeText != null) View.VISIBLE else View.GONE
        footerNotice.text = noticeText.orEmpty()
        footerNotice.setTextColor(scheme.error.toArgb())

        val ripple = withAlpha(scheme.onSurface.toArgb(), 0.14f)
        confirmButton.background =
            pillBackground(
                fillArgb = scheme.secondaryContainer.toArgb(),
                rippleArgb = withAlpha(scheme.onSecondaryContainer.toArgb(), 0.16f),
            )
        confirmButton.setTextColor(scheme.onSecondaryContainer.toArgb())
        confirmButton.visibility = if (cue) View.VISIBLE else View.GONE

        replyTrigger.background =
            pillBackground(
                fillArgb = scheme.surfaceContainerHigh.toArgb(),
                strokeArgb = withAlpha(scheme.outlineVariant.toArgb(), 0.40f),
                strokeWidthPx = dp(1),
                rippleArgb = ripple,
            )
        replyTrigger.setTextColor(scheme.onSurfaceVariant.toArgb())
        replyTrigger.text = if (snapshot.hasRecoveryDraft) "查看待恢复草稿…" else "回复…"
        replyTrigger.contentDescription = if (snapshot.hasRecoveryDraft) "查看待恢复草稿" else "回复当前会话"
        replyTrigger.visibility = if (!cue && !inlineEditing) View.VISIBLE else View.GONE

        inlinePanel.visibility = if (!cue && inlineEditing) View.VISIBLE else View.GONE
        inlineInputBg.setColor(scheme.surfaceContainer.toArgb())
        inlineInputBg.setStroke(dp(1), scheme.outlineVariant.toArgb())
        inlineInputBg.cornerRadius = dp(18).toFloat()
        inlineInput.setTextColor(scheme.onSurface.toArgb())
        inlineInput.setHintTextColor(withAlpha(scheme.onSurfaceVariant.toArgb(), 0.7f))
        inlineError.setTextColor(scheme.error.toArgb())
        inlineExpandButton.background =
            pillBackground(
                fillArgb = scheme.surfaceContainerHigh.toArgb(),
                rippleArgb = ripple,
            )
        inlineExpandButton.imageTintList = ColorStateList.valueOf(scheme.onSurfaceVariant.toArgb())
        inlineCollapseButton.background =
            pillBackground(
                fillArgb = scheme.surfaceContainerHigh.toArgb(),
                strokeArgb = withAlpha(scheme.outlineVariant.toArgb(), 0.5f),
                strokeWidthPx = dp(1),
                rippleArgb = ripple,
            )
        inlineCollapseButton.setTextColor(scheme.onSurface.toArgb())
        applyInlineActionState()

        headerDivider.visibility = View.VISIBLE
        bodyScroll.visibility = View.VISIBLE
        footerDivider.visibility = View.VISIBLE
        footerScroll.visibility = View.VISIBLE

        updateLinearSize(headerDivider, targetWidthPx, dividerHeightPx)
        updateLinearSize(footerDivider, targetWidthPx, dividerHeightPx)
        updateLinearSize(footerScroll, targetWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)

        // Exact pixel height budget so bodyScroll and footerScroll never exceed the real viewport/IME space.
        val widthExact = View.MeasureSpec.makeMeasureSpec(targetWidthPx, View.MeasureSpec.EXACTLY)
        val heightUnspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        val nonFooterChromePx = dividerHeightPx * 2 + strokePx * 2
        dragHeader.measure(widthExact, heightUnspecified)
        if (inlineEditing && inlineInput.maxLines != 4) {
            inlineInput.maxLines = 4
        }
        footerBar.measure(widthExact, heightUnspecified)
        if (inlineEditing && dragHeader.measuredHeight + footerBar.measuredHeight + nonFooterChromePx > maxAllowedHeightPx) {
            inlineInput.maxLines = 1
            footerBar.measure(widthExact, heightUnspecified)
        }
        val footerBudgetPx = (maxAllowedHeightPx - dragHeader.measuredHeight - nonFooterChromePx).coerceAtLeast(0)
        footerScroll.maxHeightPx = footerBudgetPx
        val effectiveFooterPx = minOf(footerBar.measuredHeight, footerBudgetPx)
        val bodyBudgetPx = (maxAllowedHeightPx - dragHeader.measuredHeight - effectiveFooterPx - nonFooterChromePx).coerceAtLeast(0)
        bodyScroll.maxHeightPx = bodyBudgetPx
        updateLinearSize(bodyScroll, targetWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun resolveViewportMetrics(): Pair<Int, Int> {
        val fallback =
            context.resources.displayMetrics.heightPixels
                .coerceAtLeast(0)
        val wm = overlayWindowManager ?: return fallback to 0
        return runCatching {
            val windowMetrics = wm.currentWindowMetrics
            val insets =
                windowMetrics.windowInsets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
            val usable = (windowMetrics.bounds.height() - insets.top - insets.bottom).coerceAtLeast(0)
            usable to insets.bottom
        }.getOrDefault(fallback to 0)
    }

    private fun updateLinearSize(
        view: View,
        width: Int,
        height: Int,
    ) {
        val current = view.layoutParams
        if (current == null || current.width != width || current.height != height) {
            view.layoutParams = LinearLayout.LayoutParams(width, height)
        }
    }

    private fun applyInlineActionState() {
        val text = inlineInput.text?.toString().orEmpty()
        val blocked = blockedCommandNotice(text)
        val displayError = inlineLocalError ?: blocked ?: snapshot.statusNotice
        inlineError.text = displayError.orEmpty()
        inlineError.visibility = if (!displayError.isNullOrBlank()) View.VISIBLE else View.GONE

        val baseLabel =
            snapshot.actionLabel
                ?: if (text.isLongBubbleText()) "发送全文" else "发送"
        inlineSendButton.text = if (inlineSubmitting) "发送中…" else baseLabel
        val enabled =
            !inlineSubmitting &&
                snapshot.actionEnabled &&
                !snapshot.hasRecoveryDraft &&
                text.isNotBlank() &&
                blocked == null
        inlineSendButton.isEnabled = enabled
        inlineSendButton.alpha = if (enabled) 1f else 0.38f
        inlineSendButton.background =
            pillBackground(
                fillArgb = activeScheme.primary.toArgb(),
                rippleArgb = if (enabled) withAlpha(activeScheme.onPrimary.toArgb(), 0.2f) else null,
            )
        inlineSendButton.setTextColor(activeScheme.onPrimary.toArgb())
        inlineSendButton.contentDescription =
            if (enabled) baseLabel else "暂不可发送"
        inlineInput.isEnabled = !inlineSubmitting
    }

    private fun openInlineEditor() {
        if (!canInlineReply || snapshot.hasRecoveryDraft || hasRecoveryDraft?.invoke() == true) {
            write()
            return
        }
        cancelStandby()
        inlineEditing = true
        inlineLocalError = null
        inlineOpenedAtMs = SystemClock.elapsedRealtime()
        imeBottomPx = root.rootWindowInsets?.getInsets(WindowInsets.Type.ime())?.bottom ?: 0
        syncingInput = true
        val initial = draftText?.invoke().orEmpty()
        inlineInput.setText(initial)
        inlineInput.setSelection(initial.length)
        syncingInput = false
        layout()
        if (!window.setFocusable(true)) {
            inlineEditing = false
            imeBottomPx = 0
            layout()
            write()
            return
        }
        root.requestApplyInsets()
        inlineInput.requestFocus()
        inlineInput.post {
            if (inlineEditing && window.attached) {
                inputMethod?.showSoftInput(inlineInput, 0)
            }
        }
    }

    fun releaseFocus() {
        collapseInlineEditor()
    }

    private fun collapseInlineEditor() {
        root.removeCallbacks(deferredFocusLossCheck)
        val wasEditing = inlineEditing
        inlineEditing = false
        inlineLocalError = null
        imeBottomPx = 0
        imeLastChangedAtMs = 0L
        if (wasEditing) {
            inlineInput.windowToken?.let { inputMethod?.hideSoftInputFromWindow(it, 0) }
            inlineInput.clearFocus()
        }
        window.setFocusable(false)
        if (wasEditing) {
            layout()
            scheduleStandby()
        }
    }

    private fun submitInline() {
        if (!inlineEditing || inlineSubmitting) return
        val send = onInlineSend ?: return
        val text = inlineInput.text?.toString().orEmpty()
        val blocked = blockedCommandNotice(text)
        if (text.isBlank() || blocked != null || !snapshot.actionEnabled || snapshot.hasRecoveryDraft) {
            inlineLocalError = blocked
            applyInlineActionState()
            return
        }
        inlineSubmitting = true
        inlineLocalError = null
        applyInlineActionState()
        send(text) { accepted, error ->
            root.post {
                inlineSubmitting = false
                if (!window.attached) return@post
                if (accepted) {
                    syncingInput = true
                    inlineInput.setText("")
                    syncingInput = false
                    collapseInlineEditor()
                    if (!error.isNullOrBlank()) {
                        snapshot = snapshot.copy(statusNotice = error)
                        layout()
                    }
                } else {
                    inlineLocalError = error ?: "没能发送，草稿已保留"
                    applyInlineActionState()
                }
            }
        }
    }

    private fun isBodyNearBottom(): Boolean {
        val child = bodyScroll.getChildAt(0) ?: return true
        val thresholdPx = dp(24)
        return (child.bottom + bodyScroll.paddingBottom) - (bodyScroll.height + bodyScroll.scrollY) <= thresholdPx
    }

    fun show(): Boolean {
        if (!window.attach()) return false
        accessibility.addTouchExplorationStateChangeListener(explorationListener)
        return true
    }

    fun update(next: BubblePresentation) {
        val contentChanged = snapshot.text != next.text || snapshot.state != next.state
        val wasCue = snapshot.state == HermesBubbleState.Approval || snapshot.state == HermesBubbleState.Clarify
        val nextCue = next.state == HermesBubbleState.Approval || next.state == HermesBubbleState.Clarify
        val preserveScroll = preservesScrollOnUpdate(snapshot.state, snapshot.text, next.state, next.text)
        val streamingExtend = snapshot.state == HermesBubbleState.Streaming && next.text.startsWith(snapshot.text)

        if (contentChanged) {
            cancelStandby()
            root.removeCallbacks(reveal)
            if (!preserveScroll) {
                bodyScroll.scrollTo(0, 0)
            }
            if (!streamingExtend) {
                shown = 0
            }
            if (tucked) {
                tucked = false
                root.alpha = 1f
                window.dock(false)
            }
        }
        if ((nextCue || next.hasRecoveryDraft) && inlineEditing) {
            collapseInlineEditor()
        }
        snapshot = next
        if (contentChanged || wasCue != nextCue || !inlineEditing) {
            layout()
        } else {
            applyInlineActionState()
        }
        if (contentChanged) {
            revealMore()
        }
    }

    private fun preservesScrollOnUpdate(
        prevState: HermesBubbleState,
        prevText: String,
        nextState: HermesBubbleState,
        nextText: String,
    ): Boolean {
        if (prevState == HermesBubbleState.Streaming && nextText.startsWith(prevText)) return true
        if (prevState == HermesBubbleState.Streaming && nextState == HermesBubbleState.Reading) {
            if (prevText.isEmpty() || nextText.isEmpty()) return false
            if (prevText.startsWith(nextText)) return true
            val commonLen = prevText.commonPrefixWith(nextText).length
            val baseLen = minOf(prevText.length, nextText.length)
            return commonLen >= (baseLen * 0.8f).toInt().coerceAtLeast(1)
        }
        return false
    }

    private fun revealMore() {
        root.removeCallbacks(reveal)
        if (tucked) return
        val followBottom = snapshot.state == HermesBubbleState.Streaming && isBodyNearBottom() && !touching
        val text = snapshot.text
        shown =
            if (reduceMotion || snapshot.state != HermesBubbleState.Streaming) {
                text.length
            } else {
                val step = TypewriterCadence.bubbleCharsPerTick(text.length - shown)
                val end = minOf(shown + step, text.length)
                if (end < text.length && text[end].isLowSurrogate()) end + 1 else end
            }
        message.text = text.take(shown)
        if (followBottom) {
            bodyScroll.post {
                if (window.attached && !touching && snapshot.state == HermesBubbleState.Streaming) {
                    val child = bodyScroll.getChildAt(0)
                    if (child != null) {
                        val targetY = (child.height + bodyScroll.paddingTop + bodyScroll.paddingBottom - bodyScroll.height).coerceAtLeast(0)
                        bodyScroll.scrollTo(0, targetY)
                    }
                }
            }
        }
        if (shown < text.length) {
            root.postDelayed(reveal, TypewriterCadence.BubbleTickMs)
        } else {
            scheduleStandby()
        }
    }

    private fun displayHandle(value: Boolean) {
        if (value && inlineEditing) {
            collapseInlineEditor()
        }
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
        root.removeCallbacks(scrollExtend)
        pendingScrollExtend = false
        standbyDeadlineMs = 0L
        root.animate().cancel()
        root.alpha = if (tucked) BubbleTimers.StandbyHandleAlpha else 1f
    }

    private fun scheduleStandby(extended: Boolean = false) {
        root.removeCallbacks(tuck)
        root.removeCallbacks(dim)
        root.animate().cancel()
        root.alpha = if (tucked) BubbleTimers.StandbyHandleAlpha else 1f
        if (reduceMotion || tucked || touching || inlineEditing) {
            standbyDeadlineMs = 0L
            return
        }
        val timeout =
            if (extended) {
                val remaining = (standbyDeadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                spec.extendOnBodyScroll(snapshot.state, remaining)
            } else {
                spec.standbyDurationMillis(snapshot.state, snapshot.text.length)
            }
        if (timeout <= 0L) {
            standbyDeadlineMs = 0L
            return
        }
        standbyDeadlineMs = SystemClock.elapsedRealtime() + timeout
        val dimDelay = (timeout - BubbleTimers.DimLeadMs).coerceAtLeast(0L)
        root.postDelayed(dim, dimDelay)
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
        root.removeCallbacks(reveal)
        root.removeCallbacks(deferredFocusLossCheck)
        collapseInlineEditor()
        cancelStandby()
        inlineInput.removeTextChangedListener(inputWatcher)
        bodyScroll.setOnTouchListener(null)
        bodyScroll.setOnScrollChangeListener(null as View.OnScrollChangeListener?)
        dragHeader.setOnClickListener(null)
        confirmButton.setOnClickListener(null)
        replyTrigger.setOnClickListener(null)
        inlineExpandButton.setOnClickListener(null)
        inlineCollapseButton.setOnClickListener(null)
        inlineSendButton.setOnClickListener(null)
        inlineInput.setOnEditorActionListener(null)
        window.onResize = null
        window.onBackPressed = null
        window.onFocusLost = null
        root.setOnApplyWindowInsetsListener(null)
        window.close()
    }

    private companion object {
        const val FOCUS_LOSS_GUARD_MS = 300L
    }
}

/** Returns remaining focus-loss guard delay (+16ms buffer), or 0L when guard has already elapsed. */
internal fun computeDeferredFocusLossDelayMs(
    nowMs: Long,
    openedAtMs: Long,
    imeChangedAtMs: Long,
    guardMs: Long,
): Long {
    val openRemaining = guardMs - (nowMs - openedAtMs).coerceAtLeast(0L)
    val imeRemaining =
        if (imeChangedAtMs > 0L) {
            guardMs - (nowMs - imeChangedAtMs).coerceAtLeast(0L)
        } else {
            Long.MIN_VALUE
        }
    val remaining = maxOf(openRemaining, imeRemaining)
    return if (remaining >= 0L) (remaining + 16L).coerceAtLeast(16L) else 0L
}

/** Computes maximum bubble height within the real usable viewport minus IME above system bars and margin. */
internal fun computeMaxBubbleHeightPx(
    viewportHeightPx: Int,
    imeBottomPx: Int,
    verticalMarginPx: Int,
): Int {
    val safeViewport = viewportHeightPx.coerceAtLeast(0)
    val rawTwoThirds = safeViewport * 2 / 3
    if (imeBottomPx <= 0) return rawTwoThirds
    val availableAboveIme = (safeViewport - imeBottomPx - verticalMarginPx).coerceAtLeast(0)
    return minOf(rawTwoThirds, availableAboveIme)
}

/** Snaps an overflowing ScrollView height to whole lines inside [cappedHeightPx], excluding scroll padding. */
internal fun computeSnappedScrollViewportHeight(
    cappedHeightPx: Int,
    scrollPaddingVerticalPx: Int,
    childHeightPx: Int,
    lineBottomsPx: IntArray?,
    lineTopsPx: IntArray?,
    fallbackLineHeightPx: Int,
): Int {
    val safeCap = cappedHeightPx.coerceAtLeast(0)
    val padV = scrollPaddingVerticalPx.coerceAtLeast(0)
    val contentBudget = (safeCap - padV).coerceAtLeast(0)
    if (childHeightPx <= contentBudget) {
        return (childHeightPx + padV).coerceAtMost(safeCap)
    }
    if (contentBudget <= 0) return 0
    if (lineBottomsPx != null && lineBottomsPx.isNotEmpty()) {
        var fitBottom = 0
        for (i in lineBottomsPx.indices) {
            val bottom = lineBottomsPx[i]
            val nextTop = if (lineTopsPx != null && i + 1 < lineTopsPx.size) lineTopsPx[i + 1] else Int.MAX_VALUE
            val safeBottom = minOf(bottom, nextTop).coerceAtLeast(0)
            if (bottom <= contentBudget && safeBottom <= contentBudget) {
                fitBottom = safeBottom
            } else {
                break
            }
        }
        return if (fitBottom > 0) (fitBottom + padV).coerceAtMost(safeCap) else 0
    }
    val lineH = fallbackLineHeightPx.coerceAtLeast(1)
    val fullLines = contentBudget / lineH
    return if (fullLines > 0) (fullLines * lineH + padV).coerceAtMost(safeCap) else 0
}

/**
 * ScrollView constrained to [maxHeightPx] without altering child layout.
 */
private class BoundedScrollView(
    context: Context,
) : ScrollView(context) {
    var maxHeightPx: Int = Int.MAX_VALUE
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val mode = MeasureSpec.getMode(heightMeasureSpec)
        val incoming = MeasureSpec.getSize(heightMeasureSpec)
        val capped =
            if (mode == MeasureSpec.UNSPECIFIED) {
                maxHeightPx
            } else {
                minOf(incoming, maxHeightPx)
            }.coerceAtLeast(0)
        super.onMeasure(
            widthMeasureSpec,
            MeasureSpec.makeMeasureSpec(capped, MeasureSpec.AT_MOST),
        )
    }
}

/**
 * ScrollView constrained to [maxHeightPx] and snapped to whole rendered lines when overflowing,
 * preventing sliced half-lines along the bottom edge while keeping full long text scrollable.
 */
private class MaxHeightScrollView(
    context: Context,
) : ScrollView(context) {
    var maxHeightPx: Int = Int.MAX_VALUE
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val mode = MeasureSpec.getMode(heightMeasureSpec)
        val incoming = MeasureSpec.getSize(heightMeasureSpec)
        val capped =
            if (mode == MeasureSpec.UNSPECIFIED) {
                maxHeightPx
            } else {
                minOf(incoming, maxHeightPx)
            }.coerceAtLeast(0)
        super.onMeasure(
            widthMeasureSpec,
            MeasureSpec.makeMeasureSpec(capped, MeasureSpec.AT_MOST),
        )
        val child = getChildAt(0) as? TextView ?: return
        val scrollPadV = paddingTop + paddingBottom
        val contentBudget = (capped - scrollPadV).coerceAtLeast(0)
        if (child.measuredHeight <= contentBudget) return
        val availableTextWidth =
            (measuredWidth - paddingLeft - paddingRight - child.totalPaddingLeft - child.totalPaddingRight)
                .coerceAtLeast(0)
        val textLayout =
            child.layout
                ?: if (availableTextWidth > 0 && child.text.isNotEmpty()) {
                    StaticLayout.Builder
                        .obtain(child.text, 0, child.text.length, child.paint, availableTextWidth)
                        .setBreakStrategy(child.breakStrategy)
                        .setHyphenationFrequency(child.hyphenationFrequency)
                        .setLineSpacing(child.lineSpacingExtra, child.lineSpacingMultiplier)
                        .setIncludePad(child.includeFontPadding)
                        .build()
                } else {
                    null
                }
        val lineBottoms = textLayout?.let { layout -> IntArray(layout.lineCount) { layout.getLineBottom(it) } }
        val lineTops = textLayout?.let { layout -> IntArray(layout.lineCount) { layout.getLineTop(it) } }
        val snappedHeight =
            computeSnappedScrollViewportHeight(
                cappedHeightPx = capped,
                scrollPaddingVerticalPx = scrollPadV,
                childHeightPx = child.measuredHeight,
                lineBottomsPx = lineBottoms,
                lineTopsPx = lineTops,
                fallbackLineHeightPx = child.lineHeight,
            )
        setMeasuredDimension(measuredWidth, snappedHeight)
    }
}
