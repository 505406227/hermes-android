package app.hermes.android

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesBubbleBoundsSpec
import app.hermes.android.designsystem.HermesBubbleState
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesMotionTokens.BubbleTimers
import app.hermes.android.designsystem.HermesMotionTokens.Durations
import app.hermes.android.designsystem.HermesMotionTokens.TypewriterCadence
import app.hermes.android.designsystem.HermesThemePackSpec
import java.util.Locale
import kotlin.math.roundToInt

internal data class BubbleDirectApproval(
    val requestId: String,
    val summary: String,
    val canApproveInline: Boolean,
    val allowChoice: String = "once",
    val canDenyInline: Boolean = true,
    val isEditPreview: Boolean = false,
    val locale: HermesLocale = HermesLocale.ZH_CN,
) {
    val allowLabel: String
        get() {
            val zh = locale == HermesLocale.ZH_CN
            return when {
                canApproveInline -> if (zh) "允许" else "Allow"
                isEditPreview -> if (zh) "查看修改" else "View edit"
                else -> if (zh) "查看详情" else "View details"
            }
        }
}

internal data class BubbleDirectClarify(
    val requestId: String,
    val questionId: String,
    val question: String,
    val options: List<String>,
    val rawOptions: List<String> = options,
)

internal enum class BubbleComposerButtonMode {
    Mic,
    StopVoice,
    Send,
}

internal data class BubblePhoneControlPaused(
    val heading: String,
    val reasonLabel: String,
    val resumeLabel: String,
    val stopLabel: String,
    val actionId: Long = 0L,
    val allowDirectControls: Boolean = true,
)

internal fun shouldUntuckForTakeoverPause(
    tucked: Boolean,
    prevPaused: BubblePhoneControlPaused?,
    nextPaused: BubblePhoneControlPaused?,
    lastUntuckedActionId: Long?,
): Boolean {
    if (!tucked || nextPaused == null) return false
    if (lastUntuckedActionId != null && lastUntuckedActionId == nextPaused.actionId) return false
    return prevPaused == null || prevPaused.actionId != nextPaused.actionId
}

internal data class BubblePresentation(
    val text: String,
    val state: HermesBubbleState,
    val appearance: HermesThemePackSpec,
    val actionLabel: String? = null,
    val actionEnabled: Boolean = true,
    val statusNotice: String? = null,
    val statusNoticeIsError: Boolean = true,
    val hasRecoveryDraft: Boolean = false,
    val directApproval: BubbleDirectApproval? = null,
    val directClarify: BubbleDirectClarify? = null,
    val pausedControl: BubblePhoneControlPaused? = null,
    val promptBusy: Boolean = false,
)

internal fun shouldBlockBubbleStandby(presentation: BubblePresentation): Boolean =
    presentation.directApproval != null ||
        presentation.directClarify != null ||
        presentation.state == HermesBubbleState.Approval ||
        presentation.state == HermesBubbleState.Clarify ||
        presentation.pausedControl != null

/**
 * V3 ultra-minimal pure matte floating session bubble:
 * - Zero top status labels, dots, dividers, scrollbar, or permanent bottom reply bar.
 * - Both invisible top and bottom edge strips drag, flick-to-tuck, double-tap-to-tuck, and dismiss.
 * - Overflowing text peeks a partial bottom line with a soft matte bottom fade that hides at the bottom.
 * - Tapping middle text expands a single compact `[回复…  🎤/↑]` pill (or foreground sheet on a11y overlay).
 * - Approvals render side-by-side `[拒绝]` / `[允许]` directly at the bottom; single-choice clarifies render 1-tap pills.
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
    private val onRequestVoiceSheet: (() -> Unit)? = null,
    private val onApproveChoice: ((requestId: String, choice: String) -> Unit)? = null,
    private val onClarifyOption: ((requestId: String, questionId: String, option: String) -> Unit)? = null,
    private val onResumePhoneControl: ((actionId: Long) -> Unit)? = null,
    private val onStopPhoneControl: ((actionId: Long) -> Unit)? = null,
    private val canOpenInlineReply: () -> Boolean = { true },
    private val onInlineEditorOpened: () -> Unit = {},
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
    private val topDragStrip = LinearLayout(context)
    private val standbyPill = View(context)
    private val standbyPillBg = GradientDrawable()

    private val bodyWrap = FrameLayout(context)
    private val bodyScroll = PeekHeightScrollView(context)
    private val bodyContent = LinearLayout(context)
    private val thinkingDots = LinearLayout(context)
    private val dotViews = List(3) { View(context) }
    private val dotBg = List(3) { GradientDrawable().apply { shape = GradientDrawable.OVAL } }
    private val message = TextView(context)
    private val scrollFadeBottom = View(context)

    private val footerNotice = TextView(context)
    private val directActions = LinearLayout(context)

    private val inlinePanel = LinearLayout(context)
    private val composerPill = LinearLayout(context)
    private val composerPillBg = GradientDrawable()
    private val inlineInput = EditText(context)
    private val inlineActionButton = ImageView(context)
    private val inlineError = TextView(context)

    private val bottomDragStrip = View(context)

    private var snapshot = BubblePresentation("", HermesBubbleState.Working, appearance)
    private var activeScheme: ColorScheme = resolveScheme(appearance)
    private var touching = false
    private var tucked = false
    private var inlineEditing = false
    val inlineEditorOpen: Boolean get() = inlineEditing
    private var inlineSubmitting = false
    private var inlineOpenedAtMs = 0L
    private var inlineLocalError: String? = null
    private var imeBottomPx = 0
    private var imeLastChangedAtMs = 0L
    private var syncingInput = false
    private var shown = 0
    private var standbyDeadlineMs = 0L
    private var pendingScrollExtend = false
    private var recognizer: SpeechRecognizer? = null
    private var voiceListening = false
    private var dotAnimators: List<ValueAnimator> = emptyList()
    private var renderedActionKey: String? = null
    private var cachedFadeColor: Int? = null
    private var cachedFadeDrawable: GradientDrawable? = null
    private var cachedClarifyFadeDrawable: GradientDrawable? = null
    private var cachedCursorColor: Int? = null
    private var cachedCursorDrawable: GradientDrawable? = null
    private var clarifyScroll: CappedScrollView? = null
    private var clarifyFadeBottom: View? = null
    private var promptSummarySuppressed = false
    private var lastClarifyOverflowKey: String? = null
    private var lastUntuckedPauseActionId: Long? = null
    private var inLayout = false
    private var lastInlinePanelHeight = -1

    private val inlinePanelLayoutListener =
        View.OnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val h = bottom - top
            if (inlineEditing && window.attached && !inLayout && h != lastInlinePanelHeight) {
                lastInlinePanelHeight = h
                root.post {
                    if (inlineEditing && window.attached) layout()
                }
            } else {
                lastInlinePanelHeight = h
            }
        }

    val isAccessibilityOverlay: Boolean
        get() = window.isAccessibilityOverlay

    val canInlineReply: Boolean
        get() = inlineReplySupported && onInlineSend != null && !isAccessibilityOverlay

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

    private val tuck = Runnable { if (!reduceMotion && !touching && !inlineEditing && !blocksStandby()) displayHandle(true) }
    private val dim =
        Runnable {
            if (!reduceMotion && !touching && !inlineEditing && !blocksStandby()) {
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
            if (!reduceMotion && !tucked && !inlineEditing && !blocksStandby() && window.attached) {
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

    private fun isPromptActive(): Boolean =
        snapshot.directApproval != null ||
            snapshot.directClarify != null ||
            snapshot.state == HermesBubbleState.Approval ||
            snapshot.state == HermesBubbleState.Clarify

    private fun blocksStandby(): Boolean = shouldBlockBubbleStandby(snapshot)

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

        // 1. Invisible top drag edge strip (becomes 18x56dp standby handle when tucked).
        standbyPillBg.shape = GradientDrawable.RECTANGLE
        standbyPill.background = standbyPillBg
        standbyPill.visibility = View.GONE
        topDragStrip.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
            addView(standbyPill, LinearLayout.LayoutParams(dp(4), dp(28)))
        }

        // 2. Middle scrollable body with ZERO scrollbar, bottom partial-line peek, and soft matte bottom fade.
        thinkingDots.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            filterTouchesWhenObscured = true
            contentDescription = "思考中"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setPadding(0, 0, 0, 0)
            dotViews.forEachIndexed { idx, dot ->
                dot.background = dotBg[idx]
                dot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                addView(
                    dot,
                    LinearLayout.LayoutParams(dp(6), dp(6)).apply {
                        if (idx > 0) marginStart = dp(5)
                    },
                )
            }
        }
        message.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            maxLines = Int.MAX_VALUE
            ellipsize = null
            breakStrategy = LineBreaker.BREAK_STRATEGY_SIMPLE
            hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
            setLineSpacing(0f, 1.32f)
            includeFontPadding = false
            minHeight = dp(24)
            gravity = Gravity.START or Gravity.TOP
            filterTouchesWhenObscured = true
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setTextIsSelectable(false)
            setPadding(dp(15), 0, dp(15), dp(2))
            accessibilityDelegate = dismissDelegate
        }
        bodyContent.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(
                thinkingDots,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(24),
                ),
            )
            addView(
                message,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        bodyScroll.apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isFillViewport = false
            isNestedScrollingEnabled = true
            clipToPadding = true
            addView(
                bodyContent,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        scrollFadeBottom.apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
        }
        bodyWrap.apply {
            addView(
                bodyScroll,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                scrollFadeBottom,
                FrameLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(28),
                        Gravity.BOTTOM,
                    ).apply {
                        marginStart = dp(1)
                        marginEnd = dp(1)
                    },
            )
        }

        // 3. Direct in-bubble decision strip (only visible on approval / clarify).
        footerNotice.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            includeFontPadding = false
            visibility = View.GONE
            setPadding(dp(15), dp(4), dp(15), 0)
        }
        directActions.apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), 0)
        }

        // 4. Expandable single-row input pill `[回复…   🎤/↑]` (opens ONLY when tapping middle text).
        inlineInput.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            minLines = 1
            maxLines = 4
            minHeight = dp(48)
            includeFontPadding = false
            hint = "\u2005回复…"
            background = null
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(4), dp(10))
            inputType =
                InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            filterTouchesWhenObscured = true
            contentDescription = "输入回复内容"
            addTextChangedListener(inputWatcher)
        }
        inlineActionButton.apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
        }
        composerPill.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            background = composerPillBg
            setPadding(dp(12), 0, 0, 0)
            addView(
                inlineInput,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(2)
                },
            )
            addView(inlineActionButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        inlineError.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            includeFontPadding = false
            visibility = View.GONE
            setPadding(dp(4), dp(4), dp(4), 0)
        }
        inlinePanel.apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(10), dp(10), 0)
            addView(
                composerPill,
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
        }

        // 5. Invisible bottom drag edge strip (identical drag/flick/dismiss semantics to top strip).
        bottomDragStrip.apply {
            isClickable = true
            isFocusable = false
            filterTouchesWhenObscured = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        root.addView(
            topDragStrip,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(14),
            ),
        )
        root.addView(
            bodyWrap,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(
            footerNotice,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(
            directActions,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(
            inlinePanel,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(
            bottomDragStrip,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(14),
            ),
        )
    }

    private fun bindDragEdge(view: View) {
        var lastTapMs = 0L
        view.accessibilityDelegate =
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
                    if (tucked) {
                        info.addAction(
                            AccessibilityNodeInfo.AccessibilityAction(
                                AccessibilityNodeInfo.ACTION_EXPAND,
                                "展开气泡",
                            ),
                        )
                    } else {
                        info.addAction(
                            AccessibilityNodeInfo.AccessibilityAction(
                                AccessibilityNodeInfo.ACTION_COLLAPSE,
                                "折叠气泡",
                            ),
                        )
                    }
                }

                override fun performAccessibilityAction(
                    host: View,
                    action: Int,
                    args: Bundle?,
                ): Boolean =
                    when (action) {
                        AccessibilityNodeInfo.ACTION_DISMISS -> {
                            close()
                            true
                        }
                        AccessibilityNodeInfo.ACTION_EXPAND -> {
                            lastTapMs = 0L
                            displayHandle(false)
                            true
                        }
                        AccessibilityNodeInfo.ACTION_COLLAPSE -> {
                            lastTapMs = 0L
                            displayHandle(true)
                            true
                        }
                        else -> super.performAccessibilityAction(host, action, args)
                    }
            }
        view.setOnClickListener {
            if (tucked) {
                lastTapMs = 0L
                displayHandle(false)
                return@setOnClickListener
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastTapMs < DOUBLE_TAP_MS) {
                lastTapMs = 0L
                displayHandle(true)
            } else {
                lastTapMs = now
            }
        }
        window.handle(
            view,
            onPress = {
                touching = true
                cancelStandby()
            },
            onRelease = { flicked ->
                touching = false
                if (flicked && !accessibility.isTouchExplorationEnabled) {
                    lastTapMs = 0L
                    displayHandle(true)
                } else {
                    scheduleStandby()
                }
            },
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun wireInteractions() {
        bindDragEdge(topDragStrip)
        bindDragEdge(bottomDragStrip)

        message.setOnClickListener {
            if (!tucked) onMiddleBodyTapped()
        }
        thinkingDots.isClickable = true
        thinkingDots.setOnClickListener {
            if (!tucked) onMiddleBodyTapped()
        }
        bodyScroll.onTouchStateChanged = { down ->
            touching = down
            if (down) cancelStandby() else scheduleStandby(extended = true)
        }
        bodyScroll.setOnScrollChangeListener { _, _, _, _, _ ->
            updateScrollFadeVisibility()
            if (!tucked && !inlineEditing && !blocksStandby() && !reduceMotion && !pendingScrollExtend) {
                pendingScrollExtend = true
                root.postDelayed(scrollExtend, BubbleTimers.ScrollExtendDebounceMs)
            }
        }

        val actionObscurity = wirePartialObscurityGuard(inlineActionButton)
        inlineActionButton.setOnClickListener {
            if (consumeObscuredClick(actionObscurity)) {
                (openSession ?: write).invoke()
            } else {
                handleComposerActionButton()
            }
        }
        inlinePanel.addOnLayoutChangeListener(inlinePanelLayoutListener)
        inlineInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitInline()
                true
            } else {
                false
            }
        }
    }

    private fun onMiddleBodyTapped() {
        if (snapshot.state == HermesBubbleState.Approval) {
            (openSession ?: write).invoke()
            return
        }
        if (canInlineReply && canOpenInlineReply() && !snapshot.hasRecoveryDraft && hasRecoveryDraft?.invoke() != true) {
            if (inlineEditing) collapseInlineEditor() else openInlineEditor()
        } else {
            write()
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
        if (inLayout) return
        inLayout = true
        try {
            layoutInternal()
        } finally {
            inLayout = false
        }
    }

    private fun layoutInternal() {
        val metrics = context.resources.displayMetrics
        val scheme = resolveScheme(snapshot.appearance)
        activeScheme = scheme
        window.setDismissColors(scheme)

        val state = if (tucked) HermesBubbleState.Standby else snapshot.state
        val cue = !tucked && isPromptActive()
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
        val surfaceBg = scheme.surfaceContainerLow.toArgb()
        background.setColor(if (tucked) scheme.primary.toArgb() else surfaceBg)
        background.setStroke(
            if (tucked) 0 else strokePx,
            if (tucked) android.graphics.Color.TRANSPARENT else scheme.outlineVariant.toArgb(),
        )
        background.cornerRadius =
            (if (tucked) spec.standbyCornerRadius else dpCornerRadius()).value * metrics.density

        if (surfaceBg != cachedFadeColor || cachedFadeDrawable == null || cachedClarifyFadeDrawable == null) {
            cachedFadeColor = surfaceBg
            val fadeColors =
                intArrayOf(
                    withAlpha(surfaceBg, 0f),
                    withAlpha(surfaceBg, 0.24f),
                    withAlpha(surfaceBg, 0.68f),
                    surfaceBg,
                    surfaceBg,
                )
            val fadeOffsets = floatArrayOf(0f, 0.35f, 0.68f, 0.88f, 1f)
            cachedFadeDrawable =
                GradientDrawable().apply {
                    orientation = GradientDrawable.Orientation.TOP_BOTTOM
                    setColors(fadeColors, fadeOffsets)
                }
            cachedClarifyFadeDrawable =
                GradientDrawable().apply {
                    orientation = GradientDrawable.Orientation.TOP_BOTTOM
                    setColors(fadeColors, fadeOffsets)
                }
            scrollFadeBottom.background = cachedFadeDrawable
        }
        clarifyFadeBottom?.background = cachedClarifyFadeDrawable

        if (tucked) {
            stopThinkingDots()
            val handleWidthPx = (spec.gestureConfig.standbyHandleWidth.value * metrics.density).roundToInt()
            val handleHeightPx = (spec.gestureConfig.standbyHandleHeight.value * metrics.density).roundToInt()
            standbyPillBg.setColor(withAlpha(scheme.onPrimary.toArgb(), 0.88f))
            standbyPillBg.cornerRadius = dp(2).toFloat()
            standbyPill.visibility = View.VISIBLE
            updateLinearSize(topDragStrip, handleWidthPx, handleHeightPx)
            topDragStrip.contentDescription = "展开会话气泡"

            bodyWrap.visibility = View.GONE
            footerNotice.visibility = View.GONE
            directActions.visibility = View.GONE
            inlinePanel.visibility = View.GONE
            bottomDragStrip.visibility = View.GONE
            return
        }

        val showThinkingDots = state == HermesBubbleState.Thinking && snapshot.text.isBlank()
        val measureState = if (inlineEditing) HermesBubbleState.Keyboard else state
        val lengthForWidth = if (state == HermesBubbleState.Streaming) shown else snapshot.text.length
        var maxTextLinePx = 0
        if (!inlineEditing && !showThinkingDots) {
            val innerCapPx = (maxAllowedWidthPx - message.paddingLeft - message.paddingRight - strokePx * 2 - dp(4)).coerceAtLeast(1)
            val measuredWidth = FloatArray(1)
            var scannedLines = 0
            var scannedChars = 0
            for (line in snapshot.text.lineSequence()) {
                if (scannedLines >= MAX_WIDTH_SCAN_LINES || scannedChars >= MAX_WIDTH_SCAN_CHARS) {
                    maxTextLinePx = innerCapPx
                    break
                }
                val scanEnd = minOf(line.length, 256, MAX_WIDTH_SCAN_CHARS - scannedChars)
                scannedLines++
                scannedChars += scanEnd
                val count = message.paint.breakText(line, 0, scanEnd, true, innerCapPx.toFloat(), measuredWidth)
                val w = if (count < line.length) innerCapPx else kotlin.math.ceil(measuredWidth[0]).toInt()
                if (w > maxTextLinePx) maxTextLinePx = w
                if (maxTextLinePx >= innerCapPx) break
            }
        }
        val paused = snapshot.pausedControl.takeIf { !inlineEditing }
        val showPausedActions = paused != null && paused.allowDirectControls
        val noticeTextForWidth = snapshot.statusNotice?.takeIf { !inlineEditing && it.isNotBlank() }
        val noticeWidthPx =
            if ((showThinkingDots || paused != null) && noticeTextForWidth != null) {
                val noticeCapPx = (maxAllowedWidthPx - dp(30) - strokePx * 2 - dp(4)).coerceAtLeast(1)
                val measuredNotice = FloatArray(1)
                var maxNoticeLinePx = 0
                for (line in noticeTextForWidth.lineSequence()) {
                    val scanLen = minOf(line.length, 128)
                    val count = footerNotice.paint.breakText(line, 0, scanLen, true, noticeCapPx.toFloat(), measuredNotice)
                    val lineW = if (count < line.length) noticeCapPx else kotlin.math.ceil(measuredNotice[0]).toInt()
                    if (lineW > maxNoticeLinePx) maxNoticeLinePx = lineW
                    if (maxNoticeLinePx >= noticeCapPx) break
                }
                (maxNoticeLinePx + dp(30) + strokePx * 2 + dp(4)).coerceIn(dp(108).coerceAtMost(maxAllowedWidthPx), maxAllowedWidthPx)
            } else {
                0
            }
        val pausedControlsWidthPx =
            if (showPausedActions && paused != null) {
                val btnPaint =
                    android.text.TextPaint(message.paint).apply {
                        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13.5f, metrics)
                        typeface = Typeface.create(typeface, Typeface.BOLD)
                    }
                val maxLabelPx =
                    maxOf(
                        kotlin.math.ceil(btnPaint.measureText(paused.stopLabel)).toInt(),
                        kotlin.math.ceil(btnPaint.measureText(paused.resumeLabel)).toInt(),
                    )
                val chromePx = dp(12) * 2 + dp(8) + dp(12) * 4 + strokePx * 2 + dp(4)
                (maxLabelPx * 2 + chromePx).coerceIn(dp(108).coerceAtMost(maxAllowedWidthPx), maxAllowedWidthPx)
            } else {
                0
            }
        val naturalWidthPx = maxTextLinePx + message.paddingLeft + message.paddingRight + strokePx * 2 + dp(4)
        val targetWidthPx =
            when {
                inlineEditing -> maxAllowedWidthPx
                showThinkingDots -> maxOf(dp(68).coerceAtMost(maxAllowedWidthPx), noticeWidthPx)
                cue ->
                    maxOf(
                        (spec.targetWidth(measureState, hostWidthDp, lengthForWidth).value * metrics.density).roundToInt(),
                        naturalWidthPx,
                        noticeWidthPx,
                        pausedControlsWidthPx,
                    ).coerceAtMost(maxAllowedWidthPx)
                else ->
                    maxOf(naturalWidthPx, noticeWidthPx, pausedControlsWidthPx)
                        .coerceIn(dp(108).coerceAtMost(maxAllowedWidthPx), maxAllowedWidthPx)
            }

        standbyPill.visibility = View.GONE
        updateLinearSize(topDragStrip, targetWidthPx, dp(14))
        topDragStrip.contentDescription = "气泡顶部拖拽边缘，可折叠或关闭"
        updateLinearSize(bottomDragStrip, targetWidthPx, dp(14))
        bottomDragStrip.visibility = View.VISIBLE

        thinkingDots.visibility = if (showThinkingDots) View.VISIBLE else View.GONE
        dotBg.forEach { it.setColor(scheme.onSurfaceVariant.toArgb()) }
        if (showThinkingDots) startThinkingDots() else stopThinkingDots()

        message.visibility = if (showThinkingDots) View.GONE else View.VISIBLE
        message.setTextColor(scheme.onSurface.toArgb())
        message.contentDescription =
            when {
                cue -> snapshot.text
                snapshot.text.isEmpty() -> ""
                else -> "回复内容，" + snapshot.text
            }

        val noticeText = snapshot.statusNotice?.takeIf { !inlineEditing && it.isNotBlank() }
        footerNotice.visibility = if (noticeText != null) View.VISIBLE else View.GONE
        footerNotice.text = noticeText.orEmpty()
        footerNotice.setTextColor(
            if (!snapshot.statusNoticeIsError) {
                scheme.onSurfaceVariant.toArgb()
            } else {
                scheme.error.toArgb()
            },
        )

        val showActions = cue || showPausedActions
        rebuildDirectActionsIfNeeded(scheme, showActions)
        directActions.visibility = if (showActions) View.VISIBLE else View.GONE

        inlinePanel.visibility = if (inlineEditing) View.VISIBLE else View.GONE
        composerPillBg.setColor(
            if (voiceListening) scheme.primaryContainer.toArgb() else scheme.surface.toArgb(),
        )
        composerPillBg.setStroke(
            dp(1),
            if (voiceListening) scheme.primary.toArgb() else scheme.outlineVariant.toArgb(),
        )
        composerPillBg.cornerRadius = dp(22).toFloat()
        inlineInput.setTextColor(scheme.onSurface.toArgb())
        inlineInput.setHintTextColor(withAlpha(scheme.onSurfaceVariant.toArgb(), 0.72f))
        inlineInput.hint = if (voiceListening) "正在听写…" else "\u2005回复…"
        val primaryColor = scheme.primary.toArgb()
        if (primaryColor != cachedCursorColor || cachedCursorDrawable == null) {
            cachedCursorColor = primaryColor
            cachedCursorDrawable =
                GradientDrawable().apply {
                    setColor(primaryColor)
                    setSize((1.5f * metrics.density).roundToInt().coerceAtLeast(2), dp(18))
                    cornerRadius = dp(1).toFloat()
                }
            inlineInput.textCursorDrawable = cachedCursorDrawable
        }
        applyInlineActionState()

        bodyWrap.visibility = View.VISIBLE

        val widthExact = View.MeasureSpec.makeMeasureSpec(targetWidthPx, View.MeasureSpec.EXACTLY)
        val heightUnspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        val dragChromePx = dp(14) * 2 + strokePx * 2
        if (footerNotice.visibility == View.VISIBLE) footerNotice.measure(widthExact, heightUnspecified)
        clarifyScroll?.maxHeightPx = dp(196)
        if (directActions.visibility == View.VISIBLE) directActions.measure(widthExact, heightUnspecified)
        if (inlineEditing && inlineInput.maxLines != 4) inlineInput.maxLines = 4
        if (inlinePanel.visibility == View.VISIBLE) inlinePanel.measure(widthExact, heightUnspecified)

        val noticeH = if (footerNotice.visibility == View.VISIBLE) footerNotice.measuredHeight else 0
        var actionsH = if (directActions.visibility == View.VISIBLE) directActions.measuredHeight else 0
        var inlineH = if (inlinePanel.visibility == View.VISIBLE) inlinePanel.measuredHeight else 0
        if (inlineEditing && dragChromePx + noticeH + actionsH + inlineH > maxAllowedHeightPx) {
            inlineInput.maxLines = 1
            inlinePanel.measure(widthExact, heightUnspecified)
            inlineH = inlinePanel.measuredHeight
        }

        val promptMinVisiblePx = maxOf(dp(44), message.lineHeight * 2)

        fun shrinkClarifyAndMeasureBody(): Int {
            val activeClarifyScroll = clarifyScroll
            val actionsPadV = if (directActions.visibility == View.VISIBLE) directActions.paddingTop + directActions.paddingBottom else 0
            if (directActions.visibility == View.VISIBLE &&
                activeClarifyScroll != null &&
                dragChromePx + noticeH + actionsH + inlineH + promptMinVisiblePx > maxAllowedHeightPx
            ) {
                val remainingForClarify =
                    (maxAllowedHeightPx - dragChromePx - noticeH - inlineH - actionsPadV - promptMinVisiblePx).coerceAtLeast(dp(48))
                activeClarifyScroll.maxHeightPx = remainingForClarify
                directActions.measure(widthExact, heightUnspecified)
                actionsH = directActions.measuredHeight
                if (dragChromePx + noticeH + actionsH + inlineH > maxAllowedHeightPx) {
                    activeClarifyScroll.maxHeightPx = (maxAllowedHeightPx - dragChromePx - noticeH - inlineH - actionsPadV).coerceAtLeast(0)
                    directActions.measure(widthExact, heightUnspecified)
                    actionsH = directActions.measuredHeight
                }
            }
            return (maxAllowedHeightPx - dragChromePx - noticeH - actionsH - inlineH).coerceAtLeast(0)
        }

        var bodyMeasuredThisPass = false

        fun measureBodyOverflow(budgetPx: Int): Boolean {
            if (!cue || (snapshot.directApproval == null && snapshot.directClarify == null)) return false
            bodyContent.measure(widthExact, heightUnspecified)
            bodyMeasuredThisPass = true
            val totalContentPx = bodyContent.measuredHeight + bodyScroll.paddingTop + bodyScroll.paddingBottom
            return totalContentPx > budgetPx
        }
        var bodyBudgetPx = shrinkClarifyAndMeasureBody()
        val clarifyItem = snapshot.directClarify.takeIf { cue }
        val clarifyOverflowKey =
            clarifyItem?.let {
                val idPart = "${it.requestId.length}:${it.requestId}:${it.questionId.length}:${it.questionId}"
                "$idPart:${it.question.hashCode()}:$targetWidthPx:$maxAllowedHeightPx:$noticeH:$inlineH"
            }
        val skipClarifyReprobe =
            promptSummarySuppressed &&
                clarifyOverflowKey != null &&
                clarifyOverflowKey == lastClarifyOverflowKey
        val nextSuppressed =
            if (skipClarifyReprobe) {
                true
            } else {
                cue && (bodyBudgetPx < promptMinVisiblePx || measureBodyOverflow(bodyBudgetPx))
            }
        if (nextSuppressed != promptSummarySuppressed) {
            promptSummarySuppressed = nextSuppressed
            rebuildDirectActionsIfNeeded(scheme, showActions)
            if (directActions.visibility == View.VISIBLE) {
                directActions.measure(widthExact, heightUnspecified)
                actionsH = directActions.measuredHeight
            } else {
                actionsH = 0
            }
            bodyBudgetPx = shrinkClarifyAndMeasureBody()
            // If unsuppressing still leaves < promptMinVisiblePx or overflows approval summary, keep suppressed.
            if (!promptSummarySuppressed && cue && (bodyBudgetPx < promptMinVisiblePx || measureBodyOverflow(bodyBudgetPx))) {
                promptSummarySuppressed = true
                rebuildDirectActionsIfNeeded(scheme, showActions)
                if (directActions.visibility == View.VISIBLE) {
                    directActions.measure(widthExact, heightUnspecified)
                    actionsH = directActions.measuredHeight
                } else {
                    actionsH = 0
                }
                bodyBudgetPx = (maxAllowedHeightPx - dragChromePx - noticeH - actionsH - inlineH).coerceAtLeast(0)
            }
        }
        lastClarifyOverflowKey = if (promptSummarySuppressed && clarifyOverflowKey != null) clarifyOverflowKey else null
        bodyScroll.maxHeightPx = bodyBudgetPx
        updateLinearSize(bodyWrap, targetWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        // Always measure bodyContent for this pass so Reading(long)->Reading(short) updates fade synchronously.
        if (!bodyMeasuredThisPass) {
            bodyContent.measure(widthExact, heightUnspecified)
        }
        val showFadeNow =
            shouldShowBubbleScrollFade(
                childHeightPx = bodyContent.measuredHeight,
                viewportHeightPx = bodyBudgetPx,
                scrollPaddingVerticalPx = bodyScroll.paddingTop + bodyScroll.paddingBottom,
                scrollY = bodyScroll.scrollY,
            )
        if (bodyBudgetPx > 0) {
            val clampedH = minOf(dp(28), bodyBudgetPx / 2)
            val lp = scrollFadeBottom.layoutParams
            if (lp != null && lp.height != clampedH) {
                lp.height = clampedH
                scrollFadeBottom.layoutParams = lp
            }
        }
        scrollFadeBottom.visibility = if (showFadeNow) View.VISIBLE else View.GONE
        bodyWrap.post {
            if (window.attached) {
                updateScrollFadeVisibility()
                updateClarifyFadeVisibility()
            }
        }
    }

    private fun dpCornerRadius() = spec.cornerRadius

    private class ObscurityLatch(
        var currentGestureObscured: Boolean = false,
        var lastCompletedObscured: Boolean = false,
    )

    @SuppressLint("ClickableViewAccessibility")
    private fun wirePartialObscurityGuard(view: View): ObscurityLatch {
        val latch = ObscurityLatch()
        view.setOnTouchListener { _, ev ->
            val obscured =
                (ev.flags and (MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED or MotionEvent.FLAG_WINDOW_IS_OBSCURED)) != 0
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> latch.currentGestureObscured = obscured
                MotionEvent.ACTION_CANCEL -> latch.currentGestureObscured = false
                MotionEvent.ACTION_UP -> {
                    latch.currentGestureObscured = latch.currentGestureObscured || obscured
                    latch.lastCompletedObscured = latch.lastCompletedObscured || latch.currentGestureObscured
                }
                else -> latch.currentGestureObscured = latch.currentGestureObscured || obscured
            }
            false
        }
        return latch
    }

    private fun consumeObscuredClick(latch: ObscurityLatch): Boolean {
        val blocked = latch.lastCompletedObscured || latch.currentGestureObscured
        latch.lastCompletedObscured = false
        latch.currentGestureObscured = false
        return blocked
    }

    private fun rebuildDirectActionsIfNeeded(
        scheme: ColorScheme,
        visible: Boolean,
    ) {
        if (!visible) {
            if (renderedActionKey != null) {
                directActions.removeAllViews()
                clarifyScroll = null
                clarifyFadeBottom = null
                renderedActionKey = null
            }
            return
        }
        val approval = snapshot.directApproval
        val clarify = snapshot.directClarify
        val paused = snapshot.pausedControl.takeIf { !inlineEditing }
        val cue = snapshot.state == HermesBubbleState.Approval || snapshot.state == HermesBubbleState.Clarify
        val colorSig =
            "${scheme.primary.toArgb()}:${scheme.onPrimary.toArgb()}:" +
                "${scheme.surface.toArgb()}:${scheme.surfaceContainerHigh.toArgb()}:" +
                "${scheme.onSurface.toArgb()}:${scheme.outlineVariant.toArgb()}"
        val busy = snapshot.promptBusy
        val suppressed = promptSummarySuppressed
        val pausedSig =
            if (paused != null && paused.allowDirectControls) {
                "p:${paused.actionId}:${paused.resumeLabel.length}:${paused.resumeLabel}:" +
                    "${paused.stopLabel.length}:${paused.stopLabel}"
            } else {
                "p:none"
            }
        val key =
            when {
                approval != null ->
                    "a:$colorSig:$busy:$suppressed:$pausedSig:${approval.locale.bcp47Tag}:" +
                        "${approval.requestId.length}:${approval.requestId}:" +
                        "${approval.canApproveInline}:${approval.allowChoice}:${approval.canDenyInline}:${approval.isEditPreview}"
                clarify != null -> {
                    val encodedRaw = clarify.rawOptions.joinToString(",") { "${it.length}:$it" }
                    val encodedDisplay = clarify.options.joinToString(",") { "${it.length}:$it" }
                    "c:$colorSig:$busy:$suppressed:$pausedSig:${clarify.requestId.length}:${clarify.requestId}:" +
                        "${clarify.questionId.length}:${clarify.questionId}:${clarify.rawOptions.size}:$encodedRaw|$encodedDisplay"
                }
                !cue && paused != null && paused.allowDirectControls -> "$pausedSig:$colorSig"
                else -> "fallback:$colorSig:${snapshot.state}:$pausedSig"
            }
        if (renderedActionKey == key) return
        renderedActionKey = key
        directActions.removeAllViews()
        clarifyScroll = null
        clarifyFadeBottom = null

        when {
            approval != null && !suppressed && (approval.canApproveInline || approval.canDenyInline) -> {
                val canAllowInline = approval.canApproveInline
                val denyEnabled = approval.canDenyInline && !busy
                val allowEnabled = !canAllowInline || !busy
                val allowText = approval.allowLabel
                val row =
                    LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                val zh = approval.locale == HermesLocale.ZH_CN
                val denyBtn =
                    TextView(context).apply {
                        text = if (zh) "拒绝" else "Deny"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        typeface = Typeface.create(typeface, Typeface.BOLD)
                        gravity = Gravity.CENTER
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        minHeight = dp(48)
                        setPadding(dp(12), dp(8), dp(12), dp(8))
                        setTextColor(scheme.onSurface.toArgb())
                        background =
                            pillBackground(
                                fillArgb = scheme.surfaceContainerHigh.toArgb(),
                                strokeArgb = scheme.outlineVariant.toArgb(),
                                strokeWidthPx = dp(1),
                                rippleArgb = withAlpha(scheme.onSurface.toArgb(), 0.14f),
                            )
                        isClickable = true
                        isFocusable = true
                        isEnabled = denyEnabled
                        alpha = if (denyEnabled) 1f else 0.45f
                        filterTouchesWhenObscured = true
                        contentDescription = if (zh) "拒绝该请求" else "Deny this request"
                        val denyObscurity = wirePartialObscurityGuard(this)
                        setOnClickListener {
                            if (consumeObscuredClick(denyObscurity)) {
                                (openSession ?: write).invoke()
                            } else {
                                onApproveChoice?.invoke(approval.requestId, "deny")
                            }
                        }
                    }
                val allowBtn =
                    TextView(context).apply {
                        text = allowText
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        typeface = Typeface.create(typeface, Typeface.BOLD)
                        gravity = Gravity.CENTER
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        minHeight = dp(48)
                        setPadding(dp(12), dp(8), dp(12), dp(8))
                        setTextColor(scheme.onPrimary.toArgb())
                        background =
                            pillBackground(
                                fillArgb = scheme.primary.toArgb(),
                                rippleArgb = withAlpha(scheme.onPrimary.toArgb(), 0.2f),
                            )
                        isClickable = true
                        isFocusable = true
                        isEnabled = allowEnabled
                        alpha = if (allowEnabled) 1f else 0.45f
                        filterTouchesWhenObscured = true
                        contentDescription =
                            when {
                                canAllowInline -> if (zh) "允许该请求" else "Allow this request"
                                approval.isEditPreview -> if (zh) "打开会话查看修改" else "Open chat to view edit"
                                else -> if (zh) "打开会话查看详情" else "Open chat to view details"
                            }
                        val allowObscurity = wirePartialObscurityGuard(this)
                        setOnClickListener {
                            val partiallyObscured = consumeObscuredClick(allowObscurity)
                            if (canAllowInline && !partiallyObscured) {
                                onApproveChoice?.invoke(approval.requestId, approval.allowChoice)
                            } else {
                                (openSession ?: write).invoke()
                            }
                        }
                    }
                row.addView(denyBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(
                    allowBtn,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(8)
                    },
                )
                directActions.addView(
                    row,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            clarify != null && !suppressed -> {
                val list =
                    LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                    }
                clarify.options.forEachIndexed { idx, option ->
                    val rawOption = clarify.rawOptions.getOrNull(idx) ?: return@forEachIndexed
                    val pill =
                        TextView(context).apply {
                            text = option
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                            gravity = Gravity.START or Gravity.CENTER_VERTICAL
                            minHeight = dp(48)
                            setPadding(dp(14), dp(8), dp(14), dp(8))
                            setTextColor(scheme.onSurface.toArgb())
                            background =
                                pillBackground(
                                    fillArgb = scheme.surfaceContainerHigh.toArgb(),
                                    strokeArgb = scheme.outlineVariant.toArgb(),
                                    strokeWidthPx = dp(1),
                                    rippleArgb = withAlpha(scheme.primary.toArgb(), 0.14f),
                                )
                            isClickable = true
                            isFocusable = true
                            isEnabled = !busy
                            alpha = if (busy) 0.45f else 1f
                            filterTouchesWhenObscured = true
                            contentDescription = "选择 $option"
                            val pillObscurity = wirePartialObscurityGuard(this)
                            setOnClickListener {
                                if (consumeObscuredClick(pillObscurity)) {
                                    (openSession ?: write).invoke()
                                } else {
                                    onClarifyOption?.invoke(clarify.requestId, clarify.questionId, rawOption)
                                }
                            }
                        }
                    list.addView(
                        pill,
                        LinearLayout
                            .LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ).apply {
                                if (idx > 0) topMargin = dp(6)
                            },
                    )
                }
                val scroll =
                    CappedScrollView(context, dp(196)).apply {
                        isVerticalScrollBarEnabled = false
                        isHorizontalScrollBarEnabled = false
                        setOnScrollChangeListener { _, _, _, _, _ -> updateClarifyFadeVisibility() }
                        addView(
                            list,
                            ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ),
                        )
                    }
                val fade =
                    View(context).apply {
                        isClickable = false
                        isFocusable = false
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        visibility = View.GONE
                        background = cachedClarifyFadeDrawable
                    }
                val wrap =
                    FrameLayout(context).apply {
                        addView(
                            scroll,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ),
                        )
                        addView(
                            fade,
                            FrameLayout
                                .LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    dp(24),
                                    Gravity.BOTTOM,
                                ).apply {
                                    marginStart = dp(1)
                                    marginEnd = dp(1)
                                },
                        )
                    }
                clarifyScroll = scroll
                clarifyFadeBottom = fade
                directActions.addView(
                    wrap,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            approval != null && !suppressed -> {
                val fallbackBtn =
                    TextView(context).apply {
                        text = approval.allowLabel
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        typeface = Typeface.create(typeface, Typeface.BOLD)
                        gravity = Gravity.CENTER
                        minHeight = dp(48)
                        setPadding(dp(14), dp(8), dp(14), dp(8))
                        setTextColor(scheme.onPrimary.toArgb())
                        background =
                            pillBackground(
                                fillArgb = scheme.primary.toArgb(),
                                rippleArgb = withAlpha(scheme.onPrimary.toArgb(), 0.2f),
                            )
                        isClickable = true
                        isFocusable = true
                        filterTouchesWhenObscured = true
                        contentDescription = if (approval.isEditPreview) "打开会话查看修改" else "打开会话查看详情"
                        setOnClickListener { (openSession ?: write).invoke() }
                    }
                directActions.addView(
                    fallbackBtn,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            !cue && paused != null && paused.allowDirectControls -> Unit
            else -> {
                val isEditFallback = approval?.isEditPreview == true
                val fallbackBtn =
                    TextView(context).apply {
                        text = if (isEditFallback) "查看修改" else "查看详情"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        typeface = Typeface.create(typeface, Typeface.BOLD)
                        gravity = Gravity.CENTER
                        minHeight = dp(48)
                        setPadding(dp(14), dp(8), dp(14), dp(8))
                        setTextColor(scheme.onPrimary.toArgb())
                        background =
                            pillBackground(
                                fillArgb = scheme.primary.toArgb(),
                                rippleArgb = withAlpha(scheme.onPrimary.toArgb(), 0.2f),
                            )
                        isClickable = true
                        isFocusable = true
                        filterTouchesWhenObscured = true
                        contentDescription = if (isEditFallback) "打开会话查看修改" else "打开会话查看详情"
                        setOnClickListener { (openSession ?: write).invoke() }
                    }
                directActions.addView(
                    fallbackBtn,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
        }
        if (paused != null && paused.allowDirectControls) {
            directActions.addView(
                buildPausedControlsRow(scheme, paused),
                LinearLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        if (directActions.childCount > 0) topMargin = dp(8)
                    },
            )
        }
    }

    private fun buildPausedControlsRow(
        scheme: ColorScheme,
        paused: BubblePhoneControlPaused,
    ): LinearLayout {
        val boundActionId = paused.actionId
        val row =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        val stopBtn =
            TextView(context).apply {
                text = paused.stopLabel
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                minHeight = dp(48)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setTextColor(scheme.onSurface.toArgb())
                background =
                    pillBackground(
                        fillArgb = scheme.surfaceContainerHigh.toArgb(),
                        strokeArgb = scheme.outlineVariant.toArgb(),
                        strokeWidthPx = dp(1),
                        rippleArgb = withAlpha(scheme.onSurface.toArgb(), 0.14f),
                    )
                isClickable = true
                isFocusable = true
                filterTouchesWhenObscured = true
                contentDescription = paused.stopLabel
                val stopObscurity = wirePartialObscurityGuard(this)
                setOnClickListener {
                    if (consumeObscuredClick(stopObscurity)) {
                        (openSession ?: write).invoke()
                    } else {
                        onStopPhoneControl?.invoke(boundActionId)
                    }
                }
            }
        val resumeBtn =
            TextView(context).apply {
                text = paused.resumeLabel
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                minHeight = dp(48)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setTextColor(scheme.onPrimary.toArgb())
                background =
                    pillBackground(
                        fillArgb = scheme.primary.toArgb(),
                        rippleArgb = withAlpha(scheme.onPrimary.toArgb(), 0.2f),
                    )
                isClickable = true
                isFocusable = true
                filterTouchesWhenObscured = true
                contentDescription = paused.resumeLabel
                val resumeObscurity = wirePartialObscurityGuard(this)
                setOnClickListener {
                    if (consumeObscuredClick(resumeObscurity)) {
                        (openSession ?: write).invoke()
                    } else {
                        onResumePhoneControl?.invoke(boundActionId)
                    }
                }
            }
        row.addView(stopBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(
            resumeBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            },
        )
        return row
    }

    private fun updateScrollFadeVisibility() {
        val child =
            bodyScroll.getChildAt(0) ?: run {
                scrollFadeBottom.visibility = View.GONE
                return
            }
        if (bodyScroll.height > 0) {
            val clampedH = minOf(dp(28), bodyScroll.height / 2)
            val lp = scrollFadeBottom.layoutParams
            if (lp != null && lp.height != clampedH) {
                lp.height = clampedH
                scrollFadeBottom.layoutParams = lp
            }
        }
        val show =
            shouldShowBubbleScrollFade(
                childHeightPx = child.height,
                viewportHeightPx = bodyScroll.height,
                scrollPaddingVerticalPx = bodyScroll.paddingTop + bodyScroll.paddingBottom,
                scrollY = bodyScroll.scrollY,
            )
        scrollFadeBottom.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun updateClarifyFadeVisibility() {
        val scroll = clarifyScroll ?: return
        val fade = clarifyFadeBottom ?: return
        val child =
            scroll.getChildAt(0) ?: run {
                fade.visibility = View.GONE
                return
            }
        if (scroll.height > 0) {
            val clampedH = minOf(dp(24), scroll.height / 2)
            val lp = fade.layoutParams
            if (lp != null && lp.height != clampedH) {
                lp.height = clampedH
                fade.layoutParams = lp
            }
        }
        val show =
            shouldShowBubbleScrollFade(
                childHeightPx = child.height,
                viewportHeightPx = scroll.height,
                scrollPaddingVerticalPx = scroll.paddingTop + scroll.paddingBottom,
                scrollY = scroll.scrollY,
            )
        fade.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun startThinkingDots() {
        if (!window.attached) return
        if (reduceMotion) {
            stopThinkingDots()
            dotViews.forEach { it.alpha = 0.72f }
            return
        }
        if (dotAnimators.isNotEmpty()) return
        dotAnimators =
            dotViews.mapIndexed { idx, dot ->
                ValueAnimator.ofFloat(0.28f, 0.92f).apply {
                    duration = 560L
                    startDelay = idx * 180L
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    addUpdateListener { anim -> dot.alpha = anim.animatedValue as Float }
                    start()
                }
            }
    }

    private fun stopThinkingDots() {
        dotAnimators.forEach(ValueAnimator::cancel)
        dotAnimators = emptyList()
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
        val neutralPending = inlineLocalError == null && blocked == null && !snapshot.statusNoticeIsError
        inlineError.setTextColor(
            if (neutralPending) activeScheme.onSurfaceVariant.toArgb() else activeScheme.error.toArgb(),
        )
        inlineError.text = displayError.orEmpty()
        inlineError.visibility = if (!displayError.isNullOrBlank()) View.VISIBLE else View.GONE

        val mode = resolveBubbleComposerButtonMode(voiceListening, text)
        val scheme = activeScheme
        when (mode) {
            BubbleComposerButtonMode.StopVoice -> {
                inlineActionButton.setImageResource(HermesIcon.Stop.drawableRes)
                inlineActionButton.imageTintList = ColorStateList.valueOf(scheme.onError.toArgb())
                inlineActionButton.background =
                    InsetDrawable(
                        pillBackground(
                            fillArgb = scheme.error.toArgb(),
                            rippleArgb = withAlpha(scheme.onError.toArgb(), 0.2f),
                        ),
                        dp(4),
                    )
                inlineActionButton.contentDescription = "停止语音输入"
                inlineActionButton.isEnabled = true
                inlineActionButton.alpha = 1f
            }
            BubbleComposerButtonMode.Send -> {
                val enabled =
                    !inlineSubmitting &&
                        snapshot.actionEnabled &&
                        !snapshot.hasRecoveryDraft &&
                        hasRecoveryDraft?.invoke() != true &&
                        blocked == null
                inlineActionButton.setImageResource(HermesIcon.Send.drawableRes)
                inlineActionButton.imageTintList =
                    ColorStateList.valueOf(
                        if (enabled) scheme.onPrimary.toArgb() else scheme.onSurfaceVariant.toArgb(),
                    )
                inlineActionButton.background =
                    InsetDrawable(
                        pillBackground(
                            fillArgb = if (enabled) scheme.primary.toArgb() else scheme.surfaceContainerHigh.toArgb(),
                            rippleArgb = if (enabled) withAlpha(scheme.onPrimary.toArgb(), 0.2f) else null,
                        ),
                        dp(4),
                    )
                inlineActionButton.contentDescription = snapshot.actionLabel ?: "发送"
                inlineActionButton.isEnabled = enabled
                inlineActionButton.alpha = if (enabled) 1f else 0.45f
            }
            BubbleComposerButtonMode.Mic -> {
                inlineActionButton.setImageResource(HermesIcon.Mic.drawableRes)
                inlineActionButton.imageTintList = ColorStateList.valueOf(scheme.onSurface.toArgb())
                inlineActionButton.background =
                    InsetDrawable(
                        pillBackground(
                            fillArgb = scheme.surfaceContainerHigh.toArgb(),
                            rippleArgb = withAlpha(scheme.onSurface.toArgb(), 0.14f),
                        ),
                        dp(4),
                    )
                inlineActionButton.contentDescription = "语音输入"
                inlineActionButton.isEnabled = !inlineSubmitting
                inlineActionButton.alpha = if (inlineSubmitting) 0.45f else 1f
            }
        }
        // View.setBackground(InsetDrawable) overwrites view padding with the drawable's 4dp inset;
        // restore 14dp padding AFTER setting background so the icon renders at a crisp 20dp inside the 40dp circle.
        inlineActionButton.setPadding(dp(14), dp(14), dp(14), dp(14))
        inlineInput.isEnabled = !inlineSubmitting && !voiceListening
    }

    private fun handleComposerActionButton() {
        when (resolveBubbleComposerButtonMode(voiceListening, inlineInput.text?.toString().orEmpty())) {
            BubbleComposerButtonMode.StopVoice -> stopVoiceDictation()
            BubbleComposerButtonMode.Send -> submitInline()
            BubbleComposerButtonMode.Mic -> startVoiceDictation()
        }
    }

    private fun startVoiceDictation() {
        if (!window.attached || !inlineEditing || voiceListening || inlineSubmitting) return
        val hasPerm = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm || !SpeechRecognizer.isRecognitionAvailable(context)) {
            collapseInlineEditor()
            (onRequestVoiceSheet ?: write).invoke()
            return
        }
        inlineInput.windowToken?.let { inputMethod?.hideSoftInputFromWindow(it, 0) }
        runCatching {
            val mic = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = mic
            voiceListening = true
            inlineLocalError = null
            mic.setRecognitionListener(
                object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit

                    override fun onBeginningOfSpeech() = Unit

                    override fun onRmsChanged(rmsdB: Float) = Unit

                    override fun onBufferReceived(buffer: ByteArray?) = Unit

                    override fun onEndOfSpeech() = Unit

                    override fun onPartialResults(partialResults: Bundle?) = Unit

                    override fun onEvent(
                        eventType: Int,
                        params: Bundle?,
                    ) = Unit

                    override fun onError(error: Int) {
                        if (recognizer !== mic) return
                        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS || error == SpeechRecognizer.ERROR_AUDIO) {
                            stopVoiceDictation(relayout = false)
                            collapseInlineEditor()
                            (onRequestVoiceSheet ?: write).invoke()
                        } else {
                            stopVoiceDictation("这次没能听写，原稿已保留")
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        if (recognizer !== mic) return
                        val phrase =
                            results
                                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()
                                .orEmpty()
                                .trim()
                        stopVoiceDictation()
                        if (!window.attached || !inlineEditing) return
                        if (phrase.isNotEmpty()) {
                            val merged = appendBubbleDictation(inlineInput.text?.toString().orEmpty(), phrase)
                            inlineInput.setText(merged)
                            inlineInput.setSelection(merged.length)
                        } else {
                            inlineLocalError = "没听清，可以再试一次"
                            applyInlineActionState()
                        }
                    }
                },
            )
            mic.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1),
            )
            layout()
        }.onFailure {
            stopVoiceDictation(relayout = false)
            collapseInlineEditor()
            (onRequestVoiceSheet ?: write).invoke()
        }
    }

    private fun stopVoiceDictation(
        error: String? = null,
        relayout: Boolean = true,
    ) {
        val active = recognizer
        recognizer = null
        voiceListening = false
        runCatching { active?.destroy() }
        if (error != null) inlineLocalError = error
        if (relayout && window.attached) layout()
    }

    private fun openInlineEditor() {
        if (!canInlineReply || !canOpenInlineReply() || snapshot.hasRecoveryDraft || hasRecoveryDraft?.invoke() == true) {
            write()
            return
        }
        cancelStandby()
        inlineEditing = true
        onInlineEditorOpened()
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
            if (inlineEditing && window.attached && !voiceListening) {
                inputMethod?.showSoftInput(inlineInput, 0)
            }
        }
    }

    fun releaseFocus() {
        collapseInlineEditor()
    }

    private fun collapseInlineEditor(relayout: Boolean = true) {
        root.removeCallbacks(deferredFocusLossCheck)
        if (voiceListening || recognizer != null) {
            val active = recognizer
            recognizer = null
            voiceListening = false
            runCatching { active?.destroy() }
        }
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
        if (relayout && wasEditing) {
            layout()
            scheduleStandby()
        }
    }

    private fun submitInline() {
        if (!inlineEditing || inlineSubmitting || voiceListening) return
        val send = onInlineSend ?: return
        val text = inlineInput.text?.toString().orEmpty()
        val blocked = blockedCommandNotice(text)
        if (text.isBlank() ||
            blocked != null ||
            !snapshot.actionEnabled ||
            snapshot.hasRecoveryDraft ||
            hasRecoveryDraft?.invoke() == true
        ) {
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
        val promptIdChanged =
            snapshot.directApproval?.requestId != next.directApproval?.requestId ||
                snapshot.directClarify?.requestId != next.directClarify?.requestId
        val contentChanged = snapshot.text != next.text || snapshot.state != next.state || promptIdChanged
        val untuckForPause =
            shouldUntuckForTakeoverPause(
                tucked = tucked,
                prevPaused = snapshot.pausedControl,
                nextPaused = next.pausedControl,
                lastUntuckedActionId = lastUntuckedPauseActionId,
            )
        val nextPaused = next.pausedControl
        if (nextPaused == null) {
            lastUntuckedPauseActionId = null
        } else if (untuckForPause) {
            lastUntuckedPauseActionId = nextPaused.actionId
        }
        val wasCue = isPromptActive()
        val preserveScroll = preservesScrollOnUpdate(snapshot.state, snapshot.text, next.state, next.text)
        val streamingExtend = snapshot.state == HermesBubbleState.Streaming && next.text.startsWith(snapshot.text)

        if (contentChanged) {
            cancelStandby()
            root.removeCallbacks(reveal)
            if (!preserveScroll) {
                bodyScroll.scrollProgrammatically(0, 0)
            }
            if (!streamingExtend) {
                shown = 0
            }
            if (tucked) {
                tucked = false
                root.alpha = 1f
                window.dock(false)
            }
        } else if (untuckForPause && tucked) {
            cancelStandby()
            tucked = false
            root.alpha = 1f
            window.dock(false)
        } else if (next.pausedControl != null && !tucked) {
            cancelStandby()
        }
        val promptPayloadChanged =
            snapshot.promptBusy != next.promptBusy ||
                snapshot.directApproval != next.directApproval ||
                snapshot.directClarify != next.directClarify
        val promptChanged =
            promptIdChanged ||
                snapshot.state != next.state ||
                snapshot.directApproval != next.directApproval ||
                snapshot.directClarify != next.directClarify
        snapshot = next
        val nextCue = isPromptActive()
        if (inlineEditing &&
            (next.hasRecoveryDraft || (nextCue && (!wasCue || promptChanged || next.state == HermesBubbleState.Approval)))
        ) {
            collapseInlineEditor(relayout = false)
        }
        // Sync message.text BEFORE layout() so overflow suppression measures the incoming prompt, never stale text.
        if ((contentChanged || untuckForPause) && !tucked) {
            val nextShown =
                if (reduceMotion || next.state != HermesBubbleState.Streaming) {
                    next.text.length
                } else {
                    shown.coerceAtMost(next.text.length)
                }
            shown = nextShown
            message.text = next.text.take(nextShown)
        }
        if (contentChanged || untuckForPause || promptPayloadChanged || wasCue != nextCue || !inlineEditing) {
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
                        bodyScroll.scrollProgrammatically(0, targetY)
                    }
                }
                updateScrollFadeVisibility()
            }
        } else {
            bodyScroll.post { if (window.attached) updateScrollFadeVisibility() }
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
        if (reduceMotion || tucked || touching || inlineEditing || blocksStandby()) {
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
        stopThinkingDots()
        accessibility.removeTouchExplorationStateChangeListener(explorationListener)
        root.removeCallbacks(reveal)
        root.removeCallbacks(deferredFocusLossCheck)
        collapseInlineEditor(relayout = false)
        cancelStandby()
        inlineInput.removeTextChangedListener(inputWatcher)
        inlinePanel.removeOnLayoutChangeListener(inlinePanelLayoutListener)
        bodyScroll.onTouchStateChanged = null
        bodyScroll.setOnScrollChangeListener(null as View.OnScrollChangeListener?)
        clarifyScroll?.setOnScrollChangeListener(null as View.OnScrollChangeListener?)
        clarifyScroll = null
        clarifyFadeBottom = null
        lastClarifyOverflowKey = null
        topDragStrip.setOnClickListener(null)
        bottomDragStrip.setOnClickListener(null)
        message.setOnClickListener(null)
        thinkingDots.setOnClickListener(null)
        inlineActionButton.setOnClickListener(null)
        inlineActionButton.setOnTouchListener(null)
        inlineInput.setOnEditorActionListener(null)
        window.onResize = null
        window.onBackPressed = null
        window.onFocusLost = null
        root.setOnApplyWindowInsetsListener(null)
        window.close()
    }

    private companion object {
        const val FOCUS_LOSS_GUARD_MS = 300L
        const val DOUBLE_TAP_MS = 320L
        const val MAX_WIDTH_SCAN_LINES = 64
        const val MAX_WIDTH_SCAN_CHARS = 4_096
    }
}

internal fun resolveBubbleComposerButtonMode(
    listening: Boolean,
    text: String,
): BubbleComposerButtonMode =
    when {
        listening -> BubbleComposerButtonMode.StopVoice
        text.isNotBlank() -> BubbleComposerButtonMode.Send
        else -> BubbleComposerButtonMode.Mic
    }

internal fun shouldShowBubbleScrollFade(
    childHeightPx: Int,
    viewportHeightPx: Int,
    scrollPaddingVerticalPx: Int,
    scrollY: Int,
): Boolean {
    if (viewportHeightPx <= 0) return false
    val contentHeight = childHeightPx + scrollPaddingVerticalPx.coerceAtLeast(0)
    val overflows = contentHeight > viewportHeightPx + 2
    val atBottom = scrollY + viewportHeightPx >= contentHeight - 4
    return overflows && !atBottom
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

/**
 * Snaps the scroll viewport to ~72% of the last laid-out line that fits cleanly within
 * [cappedHeightPx], stepping back one line rather than leaving a stubby top slice when
 * multi-line StaticLayout advance drifts from nominal `lineHeight`.
 */
internal fun computeLayoutPeekViewportHeight(
    cappedHeightPx: Int,
    scrollPaddingVerticalPx: Int,
    textTopOffsetPx: Int,
    lineTops: IntArray,
    lineBottoms: IntArray,
): Int? {
    val safeCap = cappedHeightPx.coerceAtLeast(0)
    val padV = scrollPaddingVerticalPx.coerceAtLeast(0)
    val contentBudget = (safeCap - padV).coerceAtLeast(0)
    if (lineTops.isEmpty() || lineTops.size != lineBottoms.size || contentBudget <= 0) return null
    var lastIdx = -1
    for (i in lineTops.indices) {
        if (textTopOffsetPx + lineTops[i] < contentBudget) {
            lastIdx = i
        } else {
            break
        }
    }
    if (lastIdx < 0) return null

    fun peekBottom(idx: Int): Int {
        val h = (lineBottoms[idx] - lineTops[idx]).coerceAtLeast(1)
        return textTopOffsetPx + lineTops[idx] + (h * 0.72f).roundToInt()
    }
    val chosen = if (peekBottom(lastIdx) <= contentBudget || lastIdx == 0) lastIdx else lastIdx - 1
    return (peekBottom(chosen) + padV).coerceIn(0, safeCap)
}

/**
 * When overflowing, intentionally peeks roughly two-thirds of a line (fullLines - 0.36, min 0.64)
 * at the bottom so the user immediately understands the middle area scrolls without any scrollbar clutter.
 */
internal fun computePeekScrollViewportHeight(
    cappedHeightPx: Int,
    scrollPaddingVerticalPx: Int,
    childHeightPx: Int,
    fallbackLineHeightPx: Int,
): Int {
    val safeCap = cappedHeightPx.coerceAtLeast(0)
    val padV = scrollPaddingVerticalPx.coerceAtLeast(0)
    val contentBudget = (safeCap - padV).coerceAtLeast(0)
    if (childHeightPx <= contentBudget) {
        return (childHeightPx + padV).coerceAtMost(safeCap)
    }
    if (contentBudget <= 0) return 0
    val lineH = fallbackLineHeightPx.coerceAtLeast(1)
    val fullLines = (contentBudget / lineH).coerceAtLeast(1)
    val peekHeight = ((fullLines - 0.36f).coerceAtLeast(0.64f) * lineH).roundToInt() + padV
    return peekHeight.coerceAtMost(safeCap)
}

private class CappedScrollView(
    context: Context,
    initialMaxHeightPx: Int,
) : ScrollView(context) {
    var maxHeightPx: Int = initialMaxHeightPx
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

private class PeekHeightScrollView(
    context: Context,
) : ScrollView(context) {
    var onTouchStateChanged: ((touching: Boolean) -> Unit)? = null
    private var isTouching = false
    private var suppressProgrammaticScroll = false
    var maxHeightPx: Int = Int.MAX_VALUE
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    fun scrollProgrammatically(
        x: Int,
        y: Int,
    ) {
        if (isTouching) {
            scrollTo(x, y)
            return
        }
        suppressProgrammaticScroll = true
        try {
            scrollTo(x, y)
        } finally {
            suppressProgrammaticScroll = false
        }
    }

    override fun sendAccessibilityEvent(eventType: Int) {
        if (suppressProgrammaticScroll &&
            !isTouching &&
            eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) {
            return
        }
        super.sendAccessibilityEvent(eventType)
    }

    override fun sendAccessibilityEventUnchecked(event: AccessibilityEvent) {
        if (suppressProgrammaticScroll &&
            !isTouching &&
            event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) {
            return
        }
        super.sendAccessibilityEventUnchecked(event)
    }

    override fun onDetachedFromWindow() {
        isTouching = false
        suppressProgrammaticScroll = false
        super.onDetachedFromWindow()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isTouching = true
                onTouchStateChanged?.invoke(true)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isTouching = false
                onTouchStateChanged?.invoke(false)
            }
        }
        return super.dispatchTouchEvent(ev)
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
        val child = getChildAt(0) ?: return
        val scrollPadV = paddingTop + paddingBottom
        val contentBudget = (capped - scrollPadV).coerceAtLeast(0)
        if (child.measuredHeight <= contentBudget) return
        val tv =
            (child as? ViewGroup)
                ?.let { group ->
                    (0 until group.childCount).map { group.getChildAt(it) }.filterIsInstance<TextView>().firstOrNull()
                }
        val laidOut = tv?.layout
        val layoutPeek =
            if (tv != null && laidOut != null && laidOut.lineCount > 0) {
                var textTop = tv.totalPaddingTop
                val group = child as? ViewGroup
                if (group != null) {
                    for (i in 0 until group.childCount) {
                        val sibling = group.getChildAt(i)
                        if (sibling === tv) break
                        if (sibling.visibility != View.GONE) textTop += sibling.measuredHeight
                    }
                }
                val tops = mutableListOf<Int>()
                val bottoms = mutableListOf<Int>()
                for (i in 0 until laidOut.lineCount) {
                    val top = laidOut.getLineTop(i)
                    if (textTop + top >= contentBudget) break
                    tops.add(top)
                    bottoms.add(laidOut.getLineBottom(i))
                }
                computeLayoutPeekViewportHeight(
                    cappedHeightPx = capped,
                    scrollPaddingVerticalPx = scrollPadV,
                    textTopOffsetPx = textTop,
                    lineTops = tops.toIntArray(),
                    lineBottoms = bottoms.toIntArray(),
                )
            } else {
                null
            }
        val peek =
            layoutPeek ?: run {
                val lineH =
                    if (tv != null && tv.lineHeight > 0) {
                        tv.lineHeight
                    } else if (tv != null) {
                        val fm = tv.paint.fontMetricsInt
                        val pad = if (tv.includeFontPadding) (fm.bottom - fm.descent) + (fm.ascent - fm.top) else 0
                        kotlin.math
                            .ceil((fm.descent - fm.ascent + pad) * tv.lineSpacingMultiplier + tv.lineSpacingExtra)
                            .toInt()
                            .coerceAtLeast(1)
                    } else {
                        1
                    }
                computePeekScrollViewportHeight(
                    cappedHeightPx = capped,
                    scrollPaddingVerticalPx = scrollPadV,
                    childHeightPx = child.measuredHeight,
                    fallbackLineHeightPx = lineH,
                )
            }
        setMeasuredDimension(measuredWidth, peek)
    }
}
