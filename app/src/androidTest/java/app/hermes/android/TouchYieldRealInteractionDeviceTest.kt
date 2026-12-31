package app.hermes.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.AlertDialog
import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.MutableState
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Phase IV empirical verification of Astra #1270 ("人一碰就让手") against the live
 * [PhoneAssistService], real [TouchYieldSentinelOverlay] (`TYPE_ACCESSIBILITY_OVERLAY`),
 * real [ScreenGuideSession], and real OS input events (`UiAutomation.injectInputEvent` and
 * `adb`/`input`). Saves and restores accessibility settings cleanly in `@Before`/`@After`.
 */
@RunWith(AndroidJUnit4::class)
class TouchYieldRealInteractionDeviceTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val tag = "TouchYieldVerify"
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val targetCtx: Context get() = inst.targetContext
    private val auto: UiAutomation
        get() = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

    private var savedServices: String? = null
    private var savedEnabled: String? = null
    private var settingsCaptured = false

    private val buttonTaps = AtomicInteger(0)
    private val lastButtonClickUptimeMs = AtomicLong(0L)
    private val buttonDowns = AtomicInteger(0)
    private val lastButtonDownUptimeMs = AtomicLong(0L)
    private val canvasDowns = AtomicInteger(0)
    private val canvasMoves = AtomicInteger(0)
    private val canvasUps = AtomicInteger(0)
    private val canvasCancels = AtomicInteger(0)
    private val canvasSwipes = AtomicInteger(0)
    private val lastCanvasDownUptimeMs = AtomicLong(0L)
    private val lastCanvasUpUptimeMs = AtomicLong(0L)
    private val lastCanvasDownX = AtomicInteger(0)
    private val lastCanvasDownY = AtomicInteger(0)
    private val lastCanvasUpX = AtomicInteger(0)
    private val lastCanvasUpY = AtomicInteger(0)
    private val neutralDowns = AtomicInteger(0)
    private val neutralUps = AtomicInteger(0)
    private val canvasEvents = CopyOnWriteArrayList<String>()

    private lateinit var statusView: TextView
    private lateinit var neutralView: View
    private lateinit var buttonView: Button
    private lateinit var canvasView: View

    private fun runShell(cmd: String): String {
        val pfd = auto.executeShellCommand(cmd)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText().trim() }
    }

    private fun saveAccessibilitySettingsIfNeeded() {
        if (settingsCaptured) return
        savedServices = runShell("settings get secure enabled_accessibility_services")
        savedEnabled = runShell("settings get secure accessibility_enabled")
        settingsCaptured = true
        Log.i(tag, "saved_a11y services=$savedServices enabled=$savedEnabled")
    }

    private fun restoreAccessibilitySettings() {
        if (!settingsCaptured) return
        val services = savedServices
        if (services.isNullOrBlank() || services == "null") {
            runShell("settings delete secure enabled_accessibility_services")
        } else {
            runShell("settings put secure enabled_accessibility_services $services")
        }
        val enabled = savedEnabled?.takeIf { it == "0" || it == "1" } ?: "0"
        runShell("settings put secure accessibility_enabled $enabled")
        Log.i(tag, "restored_a11y services=$services enabled=$enabled")
    }

    private fun saveReport(
        name: String,
        json: JSONObject,
    ) {
        val dir = File(targetCtx.getExternalFilesDir(null), "touch_yield_reports").apply { mkdirs() }
        val file = File(dir, name)
        file.writeText(json.toString(2))
        Log.i(tag, "REPORT[$name] $json")
    }

    @Before
    fun setUp() {
        saveAccessibilitySettingsIfNeeded()
        resetCounters()
        inst.runOnMainSync {
            rule.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            mountSyntheticScreen(rule.activity)
        }
        rule.waitForIdle()
        Thread.sleep(200L)
    }

    @After
    fun tearDown() {
        try {
            inst.runOnMainSync {
                SessionBubbleHost.current?.close()
                PhoneAssistService.active?.finishSession()
            }
        } catch (_: Throwable) {
        } finally {
            restoreAccessibilitySettings()
        }
    }

    private fun resetCounters() {
        buttonTaps.set(0)
        lastButtonClickUptimeMs.set(0L)
        buttonDowns.set(0)
        lastButtonDownUptimeMs.set(0L)
        canvasDowns.set(0)
        canvasMoves.set(0)
        canvasUps.set(0)
        canvasCancels.set(0)
        canvasSwipes.set(0)
        lastCanvasDownUptimeMs.set(0L)
        lastCanvasUpUptimeMs.set(0L)
        lastCanvasDownX.set(0)
        lastCanvasDownY.set(0)
        lastCanvasUpX.set(0)
        lastCanvasUpY.set(0)
        neutralDowns.set(0)
        neutralUps.set(0)
        canvasEvents.clear()
        if (::buttonView.isInitialized) {
            inst.runOnMainSync {
                buttonView.text = "Tap Counter: 0"
                updateStatusLabel()
            }
        }
    }

    private fun updateStatusLabel() {
        if (!::statusView.isInitialized) return
        statusView.text =
            "Btn=${buttonTaps.get()} CanvasDown=${canvasDowns.get()} " +
            "Swipe=${canvasSwipes.get()} Neutral=${neutralDowns.get()}"
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun mountSyntheticScreen(activity: ComponentActivity) {
        val root =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.WHITE)
                setPadding(48, 160, 48, 160)
            }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(
                maxOf(48, bars.left + 32),
                maxOf(160, bars.top + 48),
                maxOf(48, bars.right + 32),
                maxOf(160, bars.bottom + 48),
            )
            insets
        }

        statusView =
            TextView(activity).apply {
                textSize = 15f
                setTextColor(Color.parseColor("#212121"))
                setPadding(16, 16, 16, 16)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
        root.addView(
            statusView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        neutralView =
            View(activity).apply {
                setBackgroundColor(Color.parseColor("#CFD8DC"))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                isClickable = false
                isFocusable = false
                setOnTouchListener { _, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> neutralDowns.incrementAndGet()
                        MotionEvent.ACTION_UP -> neutralUps.incrementAndGet()
                    }
                    true
                }
            }
        root.addView(
            neutralView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 150).apply {
                topMargin = 24
                bottomMargin = 24
            },
        )

        buttonView =
            Button(activity).apply {
                text = "Tap Counter: 0"
                textSize = 18f
                isFocusable = true
                isFocusableInTouchMode = false
                setOnTouchListener { _, ev ->
                    if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                        buttonDowns.incrementAndGet()
                        lastButtonDownUptimeMs.set(ev.eventTime)
                    }
                    false
                }
                setOnClickListener {
                    val c = buttonTaps.incrementAndGet()
                    lastButtonClickUptimeMs.set(SystemClock.uptimeMillis())
                    text = "Tap Counter: $c"
                    updateStatusLabel()
                }
            }
        root.addView(
            buttonView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 180).apply {
                bottomMargin = 32
            },
        )

        var downX = 0f
        var downY = 0f
        var maxDist = 0f
        canvasView =
            View(activity).apply {
                setBackgroundColor(Color.parseColor("#1A237E"))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                isClickable = false
                isFocusable = false
                setOnTouchListener { _, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = ev.rawX
                            downY = ev.rawY
                            maxDist = 0f
                            canvasDowns.incrementAndGet()
                            lastCanvasDownUptimeMs.set(ev.eventTime)
                            lastCanvasDownX.set(ev.rawX.toInt())
                            lastCanvasDownY.set(ev.rawY.toInt())
                            canvasEvents.add("DOWN@${ev.eventTime}(${ev.rawX.toInt()},${ev.rawY.toInt()})")
                            updateStatusLabel()
                        }
                        MotionEvent.ACTION_MOVE -> {
                            canvasMoves.incrementAndGet()
                            val d = hypot((ev.rawX - downX).toDouble(), (ev.rawY - downY).toDouble()).toFloat()
                            if (d > maxDist) maxDist = d
                        }
                        MotionEvent.ACTION_UP -> {
                            canvasUps.incrementAndGet()
                            lastCanvasUpUptimeMs.set(ev.eventTime)
                            lastCanvasUpX.set(ev.rawX.toInt())
                            lastCanvasUpY.set(ev.rawY.toInt())
                            val d = hypot((ev.rawX - downX).toDouble(), (ev.rawY - downY).toDouble()).toFloat()
                            val total = maxOf(maxDist, d)
                            if (total >= 40f) {
                                canvasSwipes.incrementAndGet()
                            }
                            canvasEvents.add("UP@${ev.eventTime}(dist=${total.toInt()})")
                            updateStatusLabel()
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            canvasCancels.incrementAndGet()
                            canvasEvents.add("CANCEL@${ev.eventTime}")
                        }
                    }
                    true
                }
            }
        root.addView(
            canvasView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        activity.setContentView(root)
        updateStatusLabel()
    }

    private fun centerOf(view: View): Pair<Int, Int> {
        val loc = IntArray(2)
        inst.runOnMainSync { view.getLocationOnScreen(loc) }
        return (loc[0] + view.width / 2) to (loc[1] + view.height / 2)
    }

    private fun boundsOf(view: View): TouchYieldBounds {
        val loc = IntArray(2)
        inst.runOnMainSync { view.getLocationOnScreen(loc) }
        return TouchYieldBounds(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
    }

    private fun ensureAccessibilityBound(): PhoneAssistService {
        val comp = "${targetCtx.packageName}/${PhoneAssistService::class.java.name}"
        var service = PhoneAssistService.active
        if (service == null) {
            runShell("settings put secure enabled_accessibility_services $comp")
            runShell("settings put secure accessibility_enabled 1")
            val deadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < deadline) {
                service = PhoneAssistService.active
                if (service != null) break
                Thread.sleep(150L)
            }
            if (service == null) {
                val dump = runShell("dumpsys accessibility | head -n 50")
                error("PhoneAssistService failed to bind in 10s. dumpsys=$dump")
            }
        }
        val settleDeadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < settleDeadline) {
            var ready = false
            inst.runOnMainSync {
                val layers = service.windows
                try {
                    ready =
                        layers.any {
                            it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                                (it.isActive || it.isFocused)
                        }
                } finally {
                    layers.forEach { it.recycle() }
                }
            }
            if (ready) break
            Thread.sleep(100L)
        }
        return service
    }

    private fun isSentinelAttached(service: PhoneAssistService): Boolean {
        var attached = false
        inst.runOnMainSync {
            val field = PhoneAssistService::class.java.getDeclaredField("touchYieldSentinel\$delegate")
            field.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val lazy = field.get(service) as Lazy<TouchYieldSentinelOverlay>
            attached = lazy.isInitialized() && lazy.value.isAttached
        }
        return attached
    }

    private fun serviceEventTypes(service: PhoneAssistService): Int {
        var types = 0
        inst.runOnMainSync { types = service.serviceInfo?.eventTypes ?: 0 }
        return types
    }

    private fun withLiveGuideSession(
        autonomous: Boolean = false,
        block: (PhoneAssistService, ScreenGuideSession, ScreenGuideReader) -> Unit,
    ) {
        val service = ensureAccessibilityBound()
        val sessions = DashboardSessions.get(targetCtx)
        val prevAccount = sessions.account
        val binding = PhoneBinding(targetCtx)
        val access = PhoneAccess("synthyt01", 8642, binding)
        val api = Api(targetCtx, access)
        val scope = AccountStorageScope.forAccount(phoneOrigin, requireNotNull(access.identity))
        val synthAccount = DashboardAccount(api, scope, "synthyt01")
        val stateField = DashboardSessions::class.java.getDeclaredField("account\$delegate").apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val accountState = stateField.get(sessions) as MutableState<DashboardAccount?>
        val grant =
            GuideGrant(
                readAll = true,
                controlAll = true,
                fill = true,
                allowSelfApp = true,
                allowSelfAppControl = true,
            ).resolveForDevice(targetCtx.packageName, phoneAssistSystemUiPackages(targetCtx))

        var sessionRef: ScreenGuideSession? = null
        inst.runOnMainSync {
            accountState.value = synthAccount
            service.finishSession()
            val source = GuideSource(synthAccount, "default", "TouchYieldBot")
            val session = ScreenGuideSession(service, source, grant, autonomous = autonomous)
            check(service.begin(null, null, client = session, autonomous = autonomous)) { "PhoneAssistService.begin failed" }
            sessionRef = session
        }
        val session = requireNotNull(sessionRef)
        val reader = ScreenGuideReader(service, session) { false }
        Thread.sleep(150L)
        try {
            block(service, session, reader)
        } finally {
            inst.runOnMainSync {
                service.finishSession()
                accountState.value = prevAccount
                binding.close()
            }
        }
    }

    private fun withLiveAutonomousGuideSession(block: (PhoneAssistService, ScreenGuideSession, ScreenGuideReader) -> Unit) =
        withLiveGuideSession(autonomous = true, block = block)

    private suspend fun invokeHandle(
        session: ScreenGuideSession,
        call: PhoneComputerCall,
        scope: PhoneCallScope = PhoneCallScope("synth-session", "epoch-1", NativeAdmission("adm-1", 1L)),
    ): JSONObject {
        val method =
            ScreenGuideSession::class.java.getDeclaredMethod(
                "handle",
                PhoneCallScope::class.java,
                PhoneComputerCall::class.java,
                Function0::class.java,
                Continuation::class.java,
            )
        method.isAccessible = true
        val valid: () -> Boolean = { true }
        return suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
            method.invoke(session, scope, call, valid, cont)
        } as JSONObject
    }

    private fun handleOnMain(
        session: ScreenGuideSession,
        call: PhoneComputerCall,
        scope: PhoneCallScope = PhoneCallScope("synth-session", "epoch-1", NativeAdmission("adm-1", 1L)),
    ): JSONObject = runBlocking(Dispatchers.Main) { invokeHandle(session, call, scope) }

    private fun injectTap(
        x: Float,
        y: Float,
        holdMs: Long = 35L,
        sync: Boolean = false,
    ): Pair<Long, Long> {
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
        down.source = InputDevice.SOURCE_TOUCHSCREEN
        val downOk = auto.injectInputEvent(down, sync)
        down.recycle()
        check(downOk) { "injectInputEvent DOWN failed at ($x,$y)" }
        if (holdMs > 0L) sleepPrecise(holdMs)
        val upTime = SystemClock.uptimeMillis()
        val up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x, y, 0)
        up.source = InputDevice.SOURCE_TOUCHSCREEN
        val upOk = auto.injectInputEvent(up, sync)
        up.recycle()
        check(upOk) { "injectInputEvent UP failed at ($x,$y)" }
        return downTime to upTime
    }

    private fun injectSwipe(
        fx: Float,
        fy: Float,
        tx: Float,
        ty: Float,
        durationMs: Long = 220L,
        steps: Int = 8,
    ): Pair<Long, Long> {
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, fx, fy, 0)
        down.source = InputDevice.SOURCE_TOUCHSCREEN
        check(auto.injectInputEvent(down, false)) { "swipe DOWN failed" }
        down.recycle()
        val stepSleep = (durationMs / steps).coerceAtLeast(8L)
        for (i in 1..steps) {
            sleepPrecise(stepSleep)
            val frac = i.toFloat() / steps
            val mx = fx + (tx - fx) * frac
            val my = fy + (ty - fy) * frac
            val t = SystemClock.uptimeMillis()
            val move = MotionEvent.obtain(downTime, t, MotionEvent.ACTION_MOVE, mx, my, 0)
            move.source = InputDevice.SOURCE_TOUCHSCREEN
            auto.injectInputEvent(move, false)
            move.recycle()
        }
        val upTime = SystemClock.uptimeMillis()
        val up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, tx, ty, 0)
        up.source = InputDevice.SOURCE_TOUCHSCREEN
        check(auto.injectInputEvent(up, false)) { "swipe UP failed" }
        up.recycle()
        return downTime to upTime
    }

    private fun injectKey(keyCode: Int): Long {
        val downTime = SystemClock.uptimeMillis()
        val down = KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, keyCode, 0)
        auto.injectInputEvent(down, false)
        sleepPrecise(25L)
        val upTime = SystemClock.uptimeMillis()
        val up = KeyEvent(downTime, upTime, KeyEvent.ACTION_UP, keyCode, 0)
        auto.injectInputEvent(up, false)
        return downTime
    }

    private fun sleepPrecise(ms: Long) {
        if (ms <= 0L) return
        val target = SystemClock.uptimeMillis() + ms
        val coarse = ms - 6L
        if (coarse > 0L) Thread.sleep(coarse)
        while (SystemClock.uptimeMillis() < target) {
            Thread.yield()
        }
    }

    private fun awaitPaused(
        service: PhoneAssistService,
        timeoutMs: Long = 800L,
    ): Long? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (service.guidePaused) return SystemClock.uptimeMillis()
            Thread.sleep(2L)
        }
        return if (service.guidePaused) SystemClock.uptimeMillis() else null
    }

    private fun ensureResumed(service: PhoneAssistService) {
        inst.runOnMainSync {
            if (service.guidePaused) service.resumeGuide()
        }
        // Wait past RESUME_UI_CLICK_GRACE_MS (250ms) so self-app clicks are not suppressed.
        Thread.sleep(320L)
    }

    private fun dispatchTrackedGesture(
        service: PhoneAssistService,
        gesture: GestureDescription,
        bounds: TouchYieldBounds?,
        onCompleted: (Long) -> Unit,
        onCancelled: (Long) -> Unit,
        outsidePlan: GestureOutsidePlan? = null,
        onDispatched: ((Long) -> Unit)? = null,
    ) {
        val tokenRef = AtomicLong(0L)
        val settled = AtomicBoolean(false)
        val dispatch = {
            val plan = outsidePlan ?: gesture.toOutsidePlan()
            val token =
                service.touchYield.beginAction(
                    ScreenActionKind.Gesture,
                    targetCtx.packageName,
                    bounds,
                    plan,
                )
            tokenRef.set(token)
            val dispatchAt = SystemClock.uptimeMillis()
            val ok =
                service.dispatchGesture(
                    gesture,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            val now = SystemClock.uptimeMillis()
                            if (settled.compareAndSet(false, true)) {
                                if (service.guidePaused || !service.guiding) {
                                    service.touchYield.cancelAction(token)
                                } else {
                                    service.touchYield.finishAction(token)
                                }
                            }
                            onCompleted(now)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            val now = SystemClock.uptimeMillis()
                            val didSettle = settled.compareAndSet(false, true)
                            if (didSettle) {
                                service.touchYield.cancelAction(token)
                                if (!service.guidePaused && service.guiding) {
                                    service.touchYield.onGestureCancelled()
                                }
                            }
                            onCancelled(now)
                        }
                    },
                    null,
                )
            val afterDispatchAt = SystemClock.uptimeMillis()
            onDispatched?.invoke(dispatchAt)
            if (!ok) {
                service.touchYield.cancelAction(token)
                onCancelled(afterDispatchAt)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatch()
        } else {
            inst.runOnMainSync(dispatch)
        }
    }

    @Test
    fun scenario1_normalUserTapOnButtonPassesThroughPausesAndRequiresExplicitResume() {
        val report = JSONObject()
        withLiveGuideSession { service, session, _ ->
            assertTrue("sentinel should be attached while guiding", isSentinelAttached(service))
            assertTrue("monitor should be enabled", service.touchYield.isMonitorEnabled)
            val typesActive = serviceEventTypes(service)
            assertTrue(
                "semantic mask should be enabled while guiding",
                (typesActive and SEMANTIC_INTERACTION_EVENT_MASK) == SEMANTIC_INTERACTION_EVENT_MASK,
            )

            // Confirm Agent can inspect window while unpaused.
            val listRes =
                handleOnMain(
                    session,
                    PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject()),
                )
            report.put("pre_list_windows", listRes)
            val winObj = listRes.getJSONArray("windows").getJSONObject(0)
            val pid = winObj.getLong("pid")
            val winId = winObj.getLong("window_id")
            val stateRes =
                handleOnMain(
                    session,
                    PhoneComputerCall(
                        "get_window_state",
                        JSONObject().put("pid", pid).put("window_id", winId),
                        "ax",
                        false,
                        JSONObject(),
                    ),
                )
            report.put("pre_get_window_state_ok", !stateRes.optBoolean("isError", false))
            assertFalse("pre get_window_state should succeed: $stateRes", stateRes.optBoolean("isError", false))

            val (bx, by) = centerOf(buttonView)
            resetCounters()
            val (downMs, upMs) = injectTap(bx.toFloat(), by.toFloat(), holdMs = 45L)
            val pausedAt = awaitPaused(service, timeoutMs = 1500L)
            Thread.sleep(200L)

            val taps = buttonTaps.get()
            val reason = service.guidePauseReason
            val latencyMs = pausedAt?.let { it - downMs } ?: -1L
            report.put("button_xy", "$bx,$by")
            report.put("button_taps", taps)
            report.put("button_downs", buttonDowns.get())
            report.put("paused", service.guidePaused)
            report.put("pause_reason", reason?.wireName ?: JSONObject.NULL)
            report.put("pause_latency_from_down_ms", latencyMs)
            report.put("up_minus_down_ms", upMs - downMs)
            report.put("guiding_still_active", service.guiding)
            report.put("sentinel_attached_while_paused", isSentinelAttached(service))
            val typesPaused = serviceEventTypes(service)
            report.put(
                "semantic_mask_cleared_while_paused",
                (typesPaused and SEMANTIC_INTERACTION_EVENT_MASK) == 0,
            )

            // Subsequent Agent action must return paused_by_user.
            val agentAfterPause =
                handleOnMain(
                    session,
                    PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject()),
                )
            val agentClickAfterPause =
                handleOnMain(
                    session,
                    PhoneComputerCall(
                        "click",
                        JSONObject().put("pid", pid).put("window_id", winId).put("element_index", 0),
                        "ax",
                        false,
                        JSONObject(),
                    ),
                )
            report.put("agent_list_after_pause", agentAfterPause)
            report.put("agent_click_after_pause", agentClickAfterPause)

            // Idle wait (> 2000ms DEFAULT_IN_FLIGHT_MAX_MS) + real window change must NOT auto-resume.
            Thread.sleep(2200L)
            var dialog: AlertDialog? = null
            inst.runOnMainSync {
                dialog =
                    AlertDialog
                        .Builder(rule.activity)
                        .setTitle("Synthetic Window Change")
                        .setMessage("Must not auto-resume guide")
                        .show()
            }
            Thread.sleep(300L)
            inst.runOnMainSync { dialog?.dismiss() }
            Thread.sleep(300L)
            report.put("still_paused_after_idle_and_window_change", service.guidePaused)
            report.put("pause_reason_after_window_change", service.guidePauseReason?.wireName ?: JSONObject.NULL)

            // Only explicit resume() resumes.
            var resumed = false
            inst.runOnMainSync { resumed = service.resumeGuide() }
            Thread.sleep(150L)
            val listAfterResume =
                handleOnMain(
                    session,
                    PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject()),
                )
            report.put("explicit_resume_return", resumed)
            report.put("paused_after_resume", service.guidePaused)
            report.put("sentinel_attached_after_resume", isSentinelAttached(service))
            report.put("list_windows_after_resume_ok", !listAfterResume.optBoolean("isError", false))
            saveReport("scenario1_button_tap.json", report)

            assertEquals("first user tap must land on underlying button", 1, taps)
            assertTrue("service must pause on user button tap", service.guidePaused || pausedAt != null)
            assertEquals("scenario1 must pause with user_touch", GuidePauseReason.UserTouch.wireName, reason?.wireName)
            assertEquals("paused_by_user", agentAfterPause.optString("code"))
            assertEquals("paused_by_user", agentClickAfterPause.optString("code"))
            assertTrue("task must stay intact while paused", service.guiding)
            assertFalse("sentinel must detach while paused", report.getBoolean("sentinel_attached_while_paused"))
            assertTrue("must remain paused after idle + window change", report.getBoolean("still_paused_after_idle_and_window_change"))
            assertTrue("explicit resume must return true", resumed)
            assertFalse("must be unpaused after explicit resume", service.guidePaused)
            assertTrue("list_windows must work after resume", report.getBoolean("list_windows_after_resume_ok"))
        }
    }

    @Test
    fun scenario2_blankNonAccessibleCanvasSwipeReachesCanvasAndPausesWithUserTouch() {
        val report = JSONObject()
        withLiveGuideSession { service, session, reader ->
            val canvasBox = boundsOf(canvasView)
            val (cx, cy) = centerOf(canvasView)
            val fx = cx.toFloat()
            val fy = (canvasBox.top + (canvasBox.bottom - canvasBox.top) * 0.72f)
            val tx = cx.toFloat()
            val ty = (canvasBox.top + (canvasBox.bottom - canvasBox.top) * 0.28f)

            // Verify canvas area has no readable accessibility node.
            val leaseField = ScreenGuideSession::class.java.getDeclaredField("lease").apply { isAccessible = true }
            var frameNodesOverCanvas = -1
            inst.runOnMainSync {
                leaseField.set(session, { true })
                try {
                    if (service.guideFocus(session, acquire = true) != null) {
                        val frame = reader.read()
                        frameNodesOverCanvas =
                            frame?.elements?.count { el ->
                                val b = el.box() ?: return@count false
                                b.contains(cx, cy)
                            } ?: -1
                    }
                } finally {
                    leaseField.set(session, null)
                }
            }
            report.put("ax_nodes_containing_canvas_center", frameNodesOverCanvas)
            report.put("canvas_bounds", "${canvasBox.left},${canvasBox.top},${canvasBox.right},${canvasBox.bottom}")

            // Sub-case 2A: UiAutomation.injectInputEvent swipe.
            resetCounters()
            val (downA, upA) = injectSwipe(fx, fy, tx, ty, durationMs = 240L, steps = 10)
            val pausedAtA = awaitPaused(service, timeoutMs = 1500L)
            Thread.sleep(200L)
            val agentAfterA =
                handleOnMain(
                    session,
                    PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject()),
                )
            val subA =
                JSONObject()
                    .put("method", "UiAutomation.injectInputEvent")
                    .put("canvas_downs", canvasDowns.get())
                    .put("canvas_moves", canvasMoves.get())
                    .put("canvas_ups", canvasUps.get())
                    .put("canvas_swipes", canvasSwipes.get())
                    .put("canvas_events", JSONArray(canvasEvents.toList()))
                    .put("paused", service.guidePaused)
                    .put("pause_reason", service.guidePauseReason?.wireName ?: JSONObject.NULL)
                    .put("pause_latency_from_down_ms", pausedAtA?.let { it - downA } ?: -1L)
                    .put("swipe_duration_ms", upA - downA)
                    .put("agent_code_after_pause", agentAfterA.optString("code"))
                    .put("agent_reason_after_pause", agentAfterA.optString("reason"))
            report.put("subcase_2a_uiautomation", subA)

            // Sub-case 2B: adb shell `input swipe` cross-check after explicit resume.
            ensureResumed(service)
            resetCounters()
            val shellStart = SystemClock.uptimeMillis()
            runShell("input swipe ${fx.toInt()} ${fy.toInt()} ${tx.toInt()} ${ty.toInt()} 240")
            val pausedAtB = awaitPaused(service, timeoutMs = 1500L)
            Thread.sleep(150L)
            val agentAfterB =
                handleOnMain(
                    session,
                    PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject()),
                )
            val subB =
                JSONObject()
                    .put("method", "shell_input_swipe")
                    .put("canvas_downs", canvasDowns.get())
                    .put("canvas_moves", canvasMoves.get())
                    .put("canvas_ups", canvasUps.get())
                    .put("canvas_swipes", canvasSwipes.get())
                    .put("canvas_events", JSONArray(canvasEvents.toList()))
                    .put("paused", service.guidePaused)
                    .put("pause_reason", service.guidePauseReason?.wireName ?: JSONObject.NULL)
                    .put("pause_latency_from_shell_start_ms", pausedAtB?.let { it - shellStart } ?: -1L)
                    .put(
                        "pause_latency_from_canvas_down_ms",
                        if (pausedAtB != null && lastCanvasDownUptimeMs.get() > 0L) {
                            pausedAtB - lastCanvasDownUptimeMs.get()
                        } else {
                            -1L
                        },
                    ).put("agent_code_after_pause", agentAfterB.optString("code"))
                    .put("agent_reason_after_pause", agentAfterB.optString("reason"))
            report.put("subcase_2b_shell_input", subB)
            saveReport("scenario2_canvas_swipe.json", report)

            assertEquals("blank canvas center must have 0 readable AX nodes", 0, frameNodesOverCanvas)
            assertEquals("2A canvas must receive exactly 1 raw swipe", 1, subA.getInt("canvas_swipes"))
            assertTrue("2A must pause", subA.getBoolean("paused"))
            assertEquals("2A must pause with user_touch", GuidePauseReason.UserTouch.wireName, subA.optString("pause_reason"))
            assertEquals("paused_by_user", subA.optString("agent_code_after_pause"))
            assertEquals("2B canvas must receive exactly 1 raw swipe", 1, subB.getInt("canvas_swipes"))
            assertTrue("2B must pause", subB.getBoolean("paused"))
            assertEquals("2B must pause with user_touch", GuidePauseReason.UserTouch.wireName, subB.optString("pause_reason"))
            assertEquals("paused_by_user", subB.optString("agent_code_after_pause"))
        }
    }

    @Test
    fun scenario3_userTouchDuringActiveAgentDispatchGesture() {
        val report = JSONObject()
        withLiveGuideSession { service, session, _ ->
            val (bx, by) = centerOf(buttonView)
            val (cx, cy) = centerOf(canvasView)
            val (nx, ny) = centerOf(neutralView)
            val canvasBox = boundsOf(canvasView)
            val neutralBox = boundsOf(neutralView)
            val swipeLong =
                guideSwipeGesture(
                    cx,
                    canvasBox.top + 80,
                    cx,
                    canvasBox.bottom - 80,
                    durationMs = 900L,
                )

            // 3_pureAgent: 900ms swipe + double-tap + 2-step continued drag with ZERO user touch must never self-pause.
            resetCounters()
            val pureResults = JSONArray()
            val pureGestures =
                listOf(
                    "swipe_900ms" to (swipeLong to canvasBox),
                    "double_tap" to (guideDoubleTapGesture(nx, ny) to neutralBox),
                )
            for ((name, pair) in pureGestures) {
                val (gesture, box) = pair
                val done = CountDownLatch(1)
                val cb = AtomicReferenceString("")
                val t0 = SystemClock.uptimeMillis()
                dispatchTrackedGesture(
                    service,
                    gesture,
                    box,
                    onCompleted = {
                        cb.value = "completed"
                        done.countDown()
                    },
                    onCancelled = {
                        cb.value = "cancelled"
                        done.countDown()
                    },
                )
                assertTrue("pure agent $name must finish", done.await(3, TimeUnit.SECONDS))
                Thread.sleep(160L)
                pureResults.put(
                    JSONObject()
                        .put("name", name)
                        .put("callback", cb.value)
                        .put("elapsed_ms", SystemClock.uptimeMillis() - t0)
                        .put("paused", service.guidePaused)
                        .put("pause_reason", service.guidePauseReason?.wireName ?: JSONObject.NULL),
                )
                assertEquals("pure agent $name must complete", "completed", cb.value)
                assertFalse("pure agent $name must never self-pause", service.guidePaused)
            }

            // Real 2-step continued drag (#1294): guideDragStartGesture -> guideDragContinueGesture(0, 0L).
            resetCounters()
            val dragStartY = canvasBox.top + 100
            val dragEndY = canvasBox.top + 520
            val dragT0 = SystemClock.uptimeMillis()
            val (holdGesture, holdStroke) = guideDragStartGesture(cx, dragStartY, holdMs = 200L)
            val holdDone = CountDownLatch(1)
            val holdCb = AtomicReferenceString("")
            val holdDispatchAt = AtomicLong(-1L)
            val holdDoneAt = AtomicLong(-1L)
            dispatchTrackedGesture(
                service,
                holdGesture,
                canvasBox,
                onCompleted = { ts ->
                    holdDoneAt.set(ts)
                    holdCb.value = "completed"
                    holdDone.countDown()
                },
                onCancelled = { ts ->
                    holdDoneAt.set(ts)
                    holdCb.value = "cancelled"
                    holdDone.countDown()
                },
                outsidePlan = holdGesture.toOutsidePlan(),
                onDispatched = { ts -> holdDispatchAt.set(ts) },
            )
            assertTrue("2-step drag step 1 must finish", holdDone.await(2, TimeUnit.SECONDS))
            assertEquals("2-step drag step 1 must complete", "completed", holdCb.value)
            assertFalse("2-step drag step 1 must never self-pause", service.guidePaused)

            val moveGesture = guideDragContinueGesture(holdStroke, cx, dragStartY, cx, dragEndY, durationMs = 520L)
            val moveDone = CountDownLatch(1)
            val moveCb = AtomicReferenceString("")
            val moveDispatchAt = AtomicLong(-1L)
            val moveDoneAt = AtomicLong(-1L)
            dispatchTrackedGesture(
                service,
                moveGesture,
                canvasBox,
                onCompleted = { ts ->
                    moveDoneAt.set(ts)
                    moveCb.value = "completed"
                    moveDone.countDown()
                },
                onCancelled = { ts ->
                    moveDoneAt.set(ts)
                    moveCb.value = "cancelled"
                    moveDone.countDown()
                },
                outsidePlan = GestureOutsidePlan(expectedDownCount = 0, maxDownStartDelayMs = 0L),
                onDispatched = { ts -> moveDispatchAt.set(ts) },
            )
            assertTrue("2-step drag step 2 must finish", moveDone.await(3, TimeUnit.SECONDS))
            val dragElapsedMs = SystemClock.uptimeMillis() - dragT0
            val holdElapsedMs =
                if (holdDispatchAt.get() > 0L && holdDoneAt.get() > 0L) holdDoneAt.get() - holdDispatchAt.get() else -1L
            val moveElapsedMs =
                if (moveDispatchAt.get() > 0L && moveDoneAt.get() > 0L) moveDoneAt.get() - moveDispatchAt.get() else -1L
            Thread.sleep(160L)
            val dragDx = lastCanvasUpX.get() - lastCanvasDownX.get()
            val dragDy = lastCanvasUpY.get() - lastCanvasDownY.get()
            val dragObj =
                JSONObject()
                    .put("name", "continued_drag_2step")
                    .put("hold_cb", holdCb.value)
                    .put("move_cb", moveCb.value)
                    .put("hold_elapsed_ms", holdElapsedMs)
                    .put("hold_before_to_done_ms", if (holdDoneAt.get() > 0L) holdDoneAt.get() - dragT0 else -1L)
                    .put("move_elapsed_ms", moveElapsedMs)
                    .put("elapsed_ms", dragElapsedMs)
                    .put("canvas_downs", canvasDowns.get())
                    .put("canvas_moves", canvasMoves.get())
                    .put("canvas_ups", canvasUps.get())
                    .put("dx", dragDx)
                    .put("dy", dragDy)
                    .put("paused", service.guidePaused)
                    .put("pause_reason", service.guidePauseReason?.wireName ?: JSONObject.NULL)
            pureResults.put(dragObj)
            assertEquals("2-step drag step 2 must complete", "completed", moveCb.value)
            assertFalse("2-step drag must never self-pause", service.guidePaused)
            assertTrue("2-step drag elapsed must be >= 350ms: $dragObj", dragElapsedMs >= 350L)
            assertEquals("2-step drag must deliver exactly 1 DOWN: $dragObj", 1, canvasDowns.get())
            assertTrue("2-step drag must deliver >= 5 MOVE events: $dragObj", canvasMoves.get() >= 5)
            assertEquals("2-step drag must deliver exactly 1 UP: $dragObj", 1, canvasUps.get())
            assertTrue("2-step drag must move ~420px vertically (|dy-420|<=20): $dragObj", abs(dragDy - 420) <= 20)
            assertTrue("2-step drag must stay near vertical axis (|dx| <= 40): $dragObj", abs(dragDx) <= 40)
            report.put("subcase_3_pure_agent", pureResults)

            // Sub-case 3A: REAL ScreenGuideSession.handle(scroll, amount=2) + mid-flight tap on button.
            ensureResumed(service)
            resetCounters()
            val listRes =
                handleOnMain(session, PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject()))
            val winObj = listRes.getJSONArray("windows").getJSONObject(0)
            val pid = winObj.getLong("pid")
            val winId = winObj.getLong("window_id")
            handleOnMain(
                session,
                PhoneComputerCall(
                    "get_window_state",
                    JSONObject().put("pid", pid).put("window_id", winId),
                    "ax",
                    false,
                    JSONObject(),
                ),
            )
            val scrollResultDef = CompletableDeferred<JSONObject>()
            val scrollStartMs = SystemClock.uptimeMillis()
            @Suppress("OPT_IN_USAGE")
            GlobalScope.launch(Dispatchers.Main) {
                val res =
                    invokeHandle(
                        session,
                        PhoneComputerCall(
                            "scroll",
                            JSONObject()
                                .put("pid", pid)
                                .put("window_id", winId)
                                .put("direction", "down")
                                .put("amount", 2),
                            "ax",
                            false,
                            JSONObject(),
                        ),
                    )
                scrollResultDef.complete(res)
            }
            sleepPrecise(140L)
            val (injDown3A, injUp3A) = injectTap(bx.toFloat(), by.toFloat(), holdMs = 40L, sync = false)
            val paused3A = awaitPaused(service, timeoutMs = 1000L)
            val scrollRes3A =
                runBlocking { withTimeoutOrNull(2000L) { scrollResultDef.await() } }
                    ?: JSONObject().put("code", "timeout_waiting_scroll")
            val scrollEndMs = SystemClock.uptimeMillis()
            Thread.sleep(150L)
            val followUp3A =
                handleOnMain(session, PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject()))
            report.put(
                "subcase_3a_real_handle_scroll_button_tap",
                JSONObject()
                    .put("scroll_elapsed_ms", scrollEndMs - scrollStartMs)
                    .put("wakeup_latency_from_down_ms", scrollEndMs - injDown3A)
                    .put("inject_offset_from_scroll_start_ms", injDown3A - scrollStartMs)
                    .put("inject_up_minus_down_ms", injUp3A - injDown3A)
                    .put("button_taps", buttonTaps.get())
                    .put("button_downs", buttonDowns.get())
                    .put("canvas_downs_from_agent_swipe", canvasDowns.get())
                    .put("canvas_cancels_from_agent_swipe", canvasCancels.get())
                    .put("paused", service.guidePaused)
                    .put("pause_reason", service.guidePauseReason?.wireName ?: JSONObject.NULL)
                    .put("pause_latency_from_down_ms", paused3A?.let { it - injDown3A } ?: -1L)
                    .put("scroll_result", scrollRes3A)
                    .put("followup_list_windows", followUp3A),
            )

            // Sub-case 3B: Explicit 900ms dispatchGesture on canvas + mid-flight UiAutomation tap on button at +250ms.
            // Note: Android may interleave remaining 0x800 MOVE events into buttonView during a long hold.
            ensureResumed(service)
            resetCounters()
            val outcome3B = CompletableDeferred<String>()
            val start3B = SystemClock.uptimeMillis()
            val callbackAt3B = AtomicLong(0L)
            dispatchTrackedGesture(
                service,
                swipeLong,
                canvasBox,
                onCompleted = { ts ->
                    callbackAt3B.set(ts)
                    outcome3B.complete("completed")
                },
                onCancelled = { ts ->
                    callbackAt3B.set(ts)
                    outcome3B.complete("cancelled")
                },
            )
            sleepPrecise(250L)
            val (injDown3B, _) = injectTap(bx.toFloat(), by.toFloat(), holdMs = 45L, sync = false)
            val paused3B = awaitPaused(service, timeoutMs = 800L)
            val res3B = runBlocking { outcome3B.await() }
            Thread.sleep(150L)
            val followUp3B =
                handleOnMain(session, PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject()))
            report.put(
                "subcase_3b_900ms_gesture_uiautomation_button_tap",
                JSONObject()
                    .put("gesture_callback", res3B)
                    .put("gesture_callback_offset_ms", callbackAt3B.get() - start3B)
                    .put("inject_offset_ms", injDown3B - start3B)
                    .put("button_taps", buttonTaps.get())
                    .put("button_downs", buttonDowns.get())
                    .put("canvas_downs", canvasDowns.get())
                    .put("canvas_cancels", canvasCancels.get())
                    .put("paused", service.guidePaused)
                    .put("pause_reason", service.guidePauseReason?.wireName ?: JSONObject.NULL)
                    .put("pause_latency_from_down_ms", paused3B?.let { it - injDown3B } ?: -1L)
                    .put("followup_code", followUp3B.optString("code")),
            )

            // Sub-case 3C: Explicit 900ms dispatchGesture on canvas + mid-flight `shell input tap` on button.
            ensureResumed(service)
            resetCounters()
            val outcome3C = CompletableDeferred<String>()
            val start3C = SystemClock.uptimeMillis()
            val callbackAt3C = AtomicLong(0L)
            dispatchTrackedGesture(
                service,
                swipeLong,
                canvasBox,
                onCompleted = { ts ->
                    callbackAt3C.set(ts)
                    outcome3C.complete("completed")
                },
                onCancelled = { ts ->
                    callbackAt3C.set(ts)
                    outcome3C.complete("cancelled")
                },
            )
            sleepPrecise(200L)
            val shellStart3C = SystemClock.uptimeMillis()
            runShell("input tap $bx $by")
            val paused3C = awaitPaused(service, timeoutMs = 800L)
            val res3C = runBlocking { outcome3C.await() }
            Thread.sleep(150L)
            val followUp3C =
                handleOnMain(session, PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject()))
            report.put(
                "subcase_3c_900ms_gesture_shell_input_button_tap",
                JSONObject()
                    .put("gesture_callback", res3C)
                    .put("gesture_callback_offset_ms", callbackAt3C.get() - start3C)
                    .put("shell_start_offset_ms", shellStart3C - start3C)
                    .put("button_down_offset_ms", if (lastButtonDownUptimeMs.get() > 0) lastButtonDownUptimeMs.get() - start3C else -1L)
                    .put("button_taps", buttonTaps.get())
                    .put("button_downs", buttonDowns.get())
                    .put("canvas_downs", canvasDowns.get())
                    .put("canvas_cancels", canvasCancels.get())
                    .put("paused", service.guidePaused)
                    .put("pause_reason", service.guidePauseReason?.wireName ?: JSONObject.NULL)
                    .put(
                        "pause_latency_from_button_down_ms",
                        if (paused3C != null && lastButtonDownUptimeMs.get() > 0) {
                            paused3C - lastButtonDownUptimeMs.get()
                        } else {
                            -1L
                        },
                    ).put("followup_code", followUp3C.optString("code")),
            )

            // Sub-case 3D: 900ms dispatchGesture on neutral area + mid-flight UiAutomation tap on blank canvas.
            ensureResumed(service)
            resetCounters()
            val outcome3D = CompletableDeferred<String>()
            val start3D = SystemClock.uptimeMillis()
            val callbackAt3D = AtomicLong(0L)
            dispatchTrackedGesture(
                service,
                guideLongPressGesture(nx, ny, durationMs = 900L),
                neutralBox,
                onCompleted = { ts ->
                    callbackAt3D.set(ts)
                    outcome3D.complete("completed")
                },
                onCancelled = { ts ->
                    callbackAt3D.set(ts)
                    outcome3D.complete("cancelled")
                },
            )
            sleepPrecise(250L)
            val (injDown3D, _) = injectTap(cx.toFloat(), cy.toFloat(), holdMs = 45L, sync = false)
            val paused3D = awaitPaused(service, timeoutMs = 800L)
            val res3D = runBlocking { outcome3D.await() }
            Thread.sleep(150L)
            val followUp3D =
                handleOnMain(session, PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject()))
            report.put(
                "subcase_3d_900ms_neutral_gesture_canvas_tap",
                JSONObject()
                    .put("gesture_callback", res3D)
                    .put("gesture_callback_offset_ms", callbackAt3D.get() - start3D)
                    .put("inject_offset_ms", injDown3D - start3D)
                    .put("canvas_downs", canvasDowns.get())
                    .put("neutral_downs", neutralDowns.get())
                    .put("paused", service.guidePaused)
                    .put("pause_reason", service.guidePauseReason?.wireName ?: JSONObject.NULL)
                    .put("pause_latency_from_down_ms", paused3D?.let { it - injDown3D } ?: -1L)
                    .put("followup_code", followUp3D.optString("code")),
            )

            // Sub-case 3E1: Production-timing 2-step drag hold takeover (holdMs=200L, immediate Step 2
            // check on Step 1 completion, ZERO artificial wait, tap injected at +20ms).
            // Gap note: mirrors ScreenGuideSession.kt:1556-1575 directly because handle(drag) requires
            // som screenshot capture + two clickable nodes.
            ensureResumed(service)
            resetCounters()
            val (hold3E1, stroke3E1) = guideDragStartGesture(cx, dragStartY)
            val step1Done3E1 = CountDownLatch(1)
            val step2Done3E1 = CountDownLatch(1)
            val step1Cb3E1 = AtomicReferenceString("")
            val step2Cb3E1 = AtomicReferenceString("not_dispatched")
            val start3E1 = SystemClock.uptimeMillis()
            val step1DispatchAt3E1 = AtomicLong(-1L)
            val step1DoneAt3E1 = AtomicLong(-1L)
            val pausedAtStep1Done3E1 = AtomicBoolean(false)
            val step2Dispatched3E1 = AtomicBoolean(false)
            val step2DispatchOffset3E1 = AtomicLong(-1L)
            val step2DoneOffset3E1 = AtomicLong(-1L)
            val movesAtStep1Done3E1 = AtomicInteger(0)
            dispatchTrackedGesture(
                service,
                hold3E1,
                canvasBox,
                onCompleted = { ts ->
                    step1Cb3E1.value = "completed"
                    step1DoneAt3E1.set(ts)
                    movesAtStep1Done3E1.set(canvasMoves.get())
                    val pausedNow = service.guidePaused
                    pausedAtStep1Done3E1.set(pausedNow)
                    // Match ScreenGuideSession.drag(): check !paused && guiding immediately on completion.
                    if (!pausedNow && service.guiding) {
                        step2Dispatched3E1.set(true)
                        val move = guideDragContinueGesture(stroke3E1, cx, dragStartY, cx, dragEndY)
                        dispatchTrackedGesture(
                            service,
                            move,
                            canvasBox,
                            onCompleted = { ts2 ->
                                step2Cb3E1.value = "completed"
                                step2DoneOffset3E1.set(ts2 - start3E1)
                                step2Done3E1.countDown()
                            },
                            onCancelled = { ts2 ->
                                step2Cb3E1.value = "cancelled"
                                step2DoneOffset3E1.set(ts2 - start3E1)
                                step2Done3E1.countDown()
                            },
                            outsidePlan = GestureOutsidePlan(expectedDownCount = 0, maxDownStartDelayMs = 0L),
                            onDispatched = { ts2 -> step2DispatchOffset3E1.set(ts2 - start3E1) },
                        )
                    } else {
                        step2Done3E1.countDown()
                    }
                    step1Done3E1.countDown()
                },
                onCancelled = { ts ->
                    step1Cb3E1.value = "cancelled"
                    step1DoneAt3E1.set(ts)
                    movesAtStep1Done3E1.set(canvasMoves.get())
                    pausedAtStep1Done3E1.set(service.guidePaused)
                    step2Done3E1.countDown()
                    step1Done3E1.countDown()
                },
                outsidePlan = hold3E1.toOutsidePlan(),
                onDispatched = { ts -> step1DispatchAt3E1.set(ts) },
            )
            sleepPrecise(20L)
            val (injDown3E1, _) = injectTap(bx.toFloat(), by.toFloat(), holdMs = 35L, sync = false)
            assertTrue("3E1 step 1 must settle", step1Done3E1.await(2, TimeUnit.SECONDS))
            val paused3E1 = awaitPaused(service, timeoutMs = 800L)
            assertTrue("3E1 step 2 must settle if dispatched", step2Done3E1.await(2, TimeUnit.SECONDS))
            Thread.sleep(200L)
            val followUp3E1 =
                handleOnMain(session, PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject()))
            val endDx3E1 =
                if (lastCanvasUpUptimeMs.get() > 0L) lastCanvasUpX.get() - lastCanvasDownX.get() else 0
            val endDy3E1 =
                if (lastCanvasUpUptimeMs.get() > 0L) lastCanvasUpY.get() - lastCanvasDownY.get() else 0
            val step1DispOff3E1 =
                if (step1DispatchAt3E1.get() > 0L) step1DispatchAt3E1.get() - start3E1 else -1L
            val step1DoneOff3E1 =
                if (step1DoneAt3E1.get() > 0L) step1DoneAt3E1.get() - start3E1 else -1L
            val step1ElapsedSinceDisp3E1 =
                if (step1DispatchAt3E1.get() > 0L && step1DoneAt3E1.get() > 0L) {
                    step1DoneAt3E1.get() - step1DispatchAt3E1.get()
                } else {
                    -1L
                }
            val sub3E1 =
                JSONObject()
                    .put("hold_ms", 200)
                    .put("step1_dispatch_offset_ms", step1DispOff3E1)
                    .put("step1_callback_elapsed_since_dispatch_ms", step1ElapsedSinceDisp3E1)
                    .put("inject_offset_ms", injDown3E1 - start3E1)
                    .put("step1_cb", step1Cb3E1.value)
                    .put("step1_done_offset_ms", step1DoneOff3E1)
                    .put("paused_at_step1_done", pausedAtStep1Done3E1.get())
                    .put("step2_dispatched", step2Dispatched3E1.get())
                    .put("step2_dispatch_offset_ms", step2DispatchOffset3E1.get())
                    .put("step2_cb", step2Cb3E1.value)
                    .put("step2_done_offset_ms", step2DoneOffset3E1.get())
                    .put("canvas_downs", canvasDowns.get())
                    .put("canvas_moves_at_step1_done", movesAtStep1Done3E1.get())
                    .put("canvas_moves_final", canvasMoves.get())
                    .put("canvas_ups", canvasUps.get())
                    .put("canvas_cancels", canvasCancels.get())
                    .put("canvas_swipes", canvasSwipes.get())
                    .put("final_dx", endDx3E1)
                    .put("final_dy", endDy3E1)
                    .put("button_downs", buttonDowns.get())
                    .put("button_taps", buttonTaps.get())
                    .put("paused", service.guidePaused)
                    .put("pause_reason", service.guidePauseReason?.wireName ?: JSONObject.NULL)
                    .put("pause_latency_from_down_ms", paused3E1?.let { it - injDown3E1 } ?: -1L)
                    .put("followup_code", followUp3E1.optString("code"))
            report.put("subcase_3e1_hold_takeover", sub3E1)

            // Sub-case 3E2: Production-timing 2-step drag mid-move takeover (~180ms after Step 2 starts,
            // once canvas_moves_before_touch > 0). Verifies OS cancels without mis-drop (canvas_ups == 0).
            ensureResumed(service)
            resetCounters()
            val (hold3E2, stroke3E2) = guideDragStartGesture(cx, dragStartY)
            val step2Started3E2 = CountDownLatch(1)
            val step2Done3E2 = CountDownLatch(1)
            val step1Cb3E2 = AtomicReferenceString("")
            val step2Cb3E2 = AtomicReferenceString("not_dispatched")
            val start3E2 = SystemClock.uptimeMillis()
            val step1DispatchAt3E2 = AtomicLong(-1L)
            val step1DoneAt3E2 = AtomicLong(-1L)
            val step2DispatchAt3E2 = AtomicLong(-1L)
            val step2DoneOffset3E2 = AtomicLong(-1L)
            dispatchTrackedGesture(
                service,
                hold3E2,
                canvasBox,
                onCompleted = { ts ->
                    step1Cb3E2.value = "completed"
                    step1DoneAt3E2.set(ts)
                    if (!service.guidePaused && service.guiding) {
                        val move = guideDragContinueGesture(stroke3E2, cx, dragStartY, cx, dragEndY)
                        dispatchTrackedGesture(
                            service,
                            move,
                            canvasBox,
                            onCompleted = { ts2 ->
                                step2Cb3E2.value = "completed"
                                step2DoneOffset3E2.set(ts2 - start3E2)
                                step2Done3E2.countDown()
                            },
                            onCancelled = { ts2 ->
                                step2Cb3E2.value = "cancelled"
                                step2DoneOffset3E2.set(ts2 - start3E2)
                                step2Done3E2.countDown()
                            },
                            outsidePlan = GestureOutsidePlan(expectedDownCount = 0, maxDownStartDelayMs = 0L),
                            onDispatched = { ts2 ->
                                step2DispatchAt3E2.set(ts2)
                                step2Started3E2.countDown()
                            },
                        )
                    } else {
                        step2Started3E2.countDown()
                        step2Done3E2.countDown()
                    }
                },
                onCancelled = { ts ->
                    step1Cb3E2.value = "cancelled"
                    step1DoneAt3E2.set(ts)
                    step2Started3E2.countDown()
                    step2Done3E2.countDown()
                },
                outsidePlan = hold3E2.toOutsidePlan(),
                onDispatched = { ts -> step1DispatchAt3E2.set(ts) },
            )
            assertTrue("3E2 step 2 must start", step2Started3E2.await(2, TimeUnit.SECONDS))
            sleepPrecise(180L)
            val movePollDeadline = SystemClock.uptimeMillis() + 120L
            while (canvasMoves.get() == 0 && SystemClock.uptimeMillis() < movePollDeadline) {
                Thread.sleep(5L)
            }
            val movesBeforeTouch3E2 = canvasMoves.get()
            val (injDown3E2, _) = injectTap(bx.toFloat(), by.toFloat(), holdMs = 35L, sync = false)
            val paused3E2 = awaitPaused(service, timeoutMs = 800L)
            assertTrue("3E2 step 2 must settle", step2Done3E2.await(2, TimeUnit.SECONDS))
            Thread.sleep(200L)
            val followUp3E2 =
                handleOnMain(session, PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject()))
            val endDx3E2 =
                if (lastCanvasUpUptimeMs.get() > 0L) lastCanvasUpX.get() - lastCanvasDownX.get() else 0
            val endDy3E2 =
                if (lastCanvasUpUptimeMs.get() > 0L) lastCanvasUpY.get() - lastCanvasDownY.get() else 0
            val step1DispOff3E2 =
                if (step1DispatchAt3E2.get() > 0L) step1DispatchAt3E2.get() - start3E2 else -1L
            val step1ElapsedSinceDisp3E2 =
                if (step1DispatchAt3E2.get() > 0L && step1DoneAt3E2.get() > 0L) {
                    step1DoneAt3E2.get() - step1DispatchAt3E2.get()
                } else {
                    -1L
                }
            val step2DispOff3E2 =
                if (step2DispatchAt3E2.get() > 0L) step2DispatchAt3E2.get() - start3E2 else -1L
            val step2InjectOff3E2 =
                if (step2DispatchAt3E2.get() > 0L) injDown3E2 - step2DispatchAt3E2.get() else -1L
            val sub3E2 =
                JSONObject()
                    .put("step1_cb", step1Cb3E2.value)
                    .put("step1_dispatch_offset_ms", step1DispOff3E2)
                    .put("step1_callback_elapsed_since_dispatch_ms", step1ElapsedSinceDisp3E2)
                    .put("step2_dispatch_offset_ms", step2DispOff3E2)
                    .put("step2_inject_offset_ms", step2InjectOff3E2)
                    .put("step2_cb", step2Cb3E2.value)
                    .put("step2_done_offset_ms", step2DoneOffset3E2.get())
                    .put("canvas_downs", canvasDowns.get())
                    .put("canvas_moves_before_touch", movesBeforeTouch3E2)
                    .put("canvas_moves_final", canvasMoves.get())
                    .put("canvas_ups", canvasUps.get())
                    .put("canvas_cancels", canvasCancels.get())
                    .put("canvas_swipes", canvasSwipes.get())
                    .put("final_dx", endDx3E2)
                    .put("final_dy", endDy3E2)
                    .put("button_downs", buttonDowns.get())
                    .put("button_taps", buttonTaps.get())
                    .put("paused", service.guidePaused)
                    .put("pause_reason", service.guidePauseReason?.wireName ?: JSONObject.NULL)
                    .put("pause_latency_from_down_ms", paused3E2?.let { it - injDown3E2 } ?: -1L)
                    .put("followup_code", followUp3E2.optString("code"))
            report.put("subcase_3e2_midmove_takeover", sub3E2)

            saveReport("scenario3_during_gesture.json", report)
            // Log sub-case JSON concisely (each line well under logcat 4KB cap).
            Log.i(tag, "S3_PURE ${report.getJSONArray("subcase_3_pure_agent")}")
            Log.i(tag, "S3A ${report.getJSONObject("subcase_3a_real_handle_scroll_button_tap")}")
            Log.i(tag, "S3B ${report.getJSONObject("subcase_3b_900ms_gesture_uiautomation_button_tap")}")
            Log.i(tag, "S3C ${report.getJSONObject("subcase_3c_900ms_gesture_shell_input_button_tap")}")
            Log.i(tag, "S3D ${report.getJSONObject("subcase_3d_900ms_neutral_gesture_canvas_tap")}")
            Log.i(tag, "S3E1 $sub3E1")
            Log.i(tag, "S3E2 $sub3E2")

            assertTrue("3A must pause", report.getJSONObject("subcase_3a_real_handle_scroll_button_tap").getBoolean("paused"))
            assertEquals(
                "3A must pause with user_touch",
                GuidePauseReason.UserTouch.wireName,
                report.getJSONObject("subcase_3a_real_handle_scroll_button_tap").optString("pause_reason"),
            )
            assertFalse("3A scroll must not claim ok:true", scrollRes3A.optBoolean("ok", false))
            assertEquals("3A scroll must return paused_by_user", "paused_by_user", scrollRes3A.optString("code"))
            assertTrue("3A must not execute step 2", scrollRes3A.optInt("steps_executed", 0) < 2)
            assertEquals("3A follow-up blocked", "paused_by_user", followUp3A.optString("code"))

            val sub3B = report.getJSONObject("subcase_3b_900ms_gesture_uiautomation_button_tap")
            assertTrue("3B must pause", sub3B.getBoolean("paused"))
            assertEquals(
                "3B must pause with user_touch",
                GuidePauseReason.UserTouch.wireName,
                sub3B.optString("pause_reason"),
            )
            assertTrue("3B button DOWN must land", sub3B.getInt("button_downs") >= 1)
            // Probe Bii: Android InputDispatcher can interleave trailing 0x800 MOVE into buttonView;
            // log button_taps honestly rather than hard-asserting 1 mid-900ms-swipe.
            Log.i(
                tag,
                "S3B_TAP_OBS button_downs=${sub3B.getInt("button_downs")} button_taps=${sub3B.getInt("button_taps")}",
            )
            assertEquals("3B follow-up blocked", "paused_by_user", followUp3B.optString("code"))

            val sub3C = report.getJSONObject("subcase_3c_900ms_gesture_shell_input_button_tap")
            assertTrue("3C must pause", sub3C.getBoolean("paused"))
            assertEquals(
                "3C must pause with user_touch",
                GuidePauseReason.UserTouch.wireName,
                sub3C.optString("pause_reason"),
            )
            assertTrue("3C button DOWN must land", sub3C.getInt("button_downs") >= 1)
            // Do not hard-assert buttonTaps == 1 mid-900ms-swipe: Probe Bii observed Android
            // InputDispatcher occasionally interleaving trailing 0x800 MOVE events into buttonView.
            Log.i(
                tag,
                "S3C_TAP_OBS button_downs=${sub3C.getInt("button_downs")} button_taps=${sub3C.getInt("button_taps")}",
            )
            assertEquals("3C follow-up blocked", "paused_by_user", followUp3C.optString("code"))

            val sub3D = report.getJSONObject("subcase_3d_900ms_neutral_gesture_canvas_tap")
            assertTrue("3D must pause", sub3D.getBoolean("paused"))
            assertEquals(
                "3D must pause with user_touch",
                GuidePauseReason.UserTouch.wireName,
                sub3D.optString("pause_reason"),
            )
            // Blank canvas is non-clickable (raw MotionEvent listener); assert DOWN landed, not click taps.
            assertTrue("3D canvas DOWN must land", sub3D.getInt("canvas_downs") >= 1)
            assertEquals("3D follow-up blocked", "paused_by_user", followUp3D.optString("code"))

            // 3E1: Assert widget safety (no drop/swipe) + pause + follow-up block; log step2_dispatched
            // and paused_at_step1_done honestly without hiding whether step 2 fired before pause arrived.
            assertEquals("3E1 canvas must not receive UP/drop: $sub3E1", 0, sub3E1.getInt("canvas_ups"))
            assertEquals("3E1 canvas must not receive a drag swipe: $sub3E1", 0, sub3E1.getInt("canvas_swipes"))
            assertTrue("3E1 must pause on user touch: $sub3E1", sub3E1.getBoolean("paused"))
            assertEquals("3E1 must pause with user_touch", GuidePauseReason.UserTouch.wireName, sub3E1.optString("pause_reason"))
            assertEquals("3E1 follow-up blocked", "paused_by_user", followUp3E1.optString("code"))

            // 3E2: Assert drag was actively moving, Android cancelled without UP/mis-drop, and follow-up blocked.
            assertTrue("3E2 drag must have moved before touch: $sub3E2", sub3E2.getInt("canvas_moves_before_touch") > 0)
            assertTrue("3E2 canvas must receive CANCEL: $sub3E2", sub3E2.getInt("canvas_cancels") >= 1)
            assertEquals("3E2 canvas must not receive UP/mis-drop: $sub3E2", 0, sub3E2.getInt("canvas_ups"))
            assertTrue("3E2 must pause on user touch: $sub3E2", sub3E2.getBoolean("paused"))
            assertEquals("3E2 must pause with user_touch", GuidePauseReason.UserTouch.wireName, sub3E2.optString("pause_reason"))
            assertEquals("3E2 follow-up blocked", "paused_by_user", followUp3E2.optString("code"))
        }
    }

    @Test
    fun scenario4_empiricalPostGestureSuppressionBlindZone() {
        val report = JSONObject()
        withLiveGuideSession { service, session, _ ->
            val (nx, ny) = centerOf(neutralView)
            val neutralBox = boundsOf(neutralView)
            val (bx, by) = centerOf(buttonView)
            val buttonBox = boundsOf(buttonView)
            val (cx, cy) = centerOf(canvasView)
            val canvasBox = boundsOf(canvasView)
            val fullOverlapBox =
                TouchYieldBounds(
                    minOf(neutralBox.left, buttonBox.left),
                    minOf(neutralBox.top, buttonBox.top),
                    maxOf(neutralBox.right, buttonBox.right),
                    maxOf(neutralBox.bottom, buttonBox.bottom),
                )

            val canvasDelays = listOf(10L, 20L, 60L, 100L, 140L, 180L)
            val buttonDelays = listOf(20L, 60L, 100L, 140L, 180L, 240L)

            // 4A: Blank non-accessible canvas after Agent gesture on neutral area.
            val canvasRows = JSONArray()
            for (delayMs in canvasDelays) {
                ensureResumed(service)
                resetCounters()
                val completedLatch = CountDownLatch(1)
                val completedAt = AtomicLong(0L)
                val cbName = AtomicReferenceString()
                dispatchTrackedGesture(
                    service,
                    guideTapGesture(nx, ny),
                    neutralBox,
                    onCompleted = { ts ->
                        completedAt.set(ts)
                        cbName.value = "completed"
                        completedLatch.countDown()
                    },
                    onCancelled = { ts ->
                        completedAt.set(ts)
                        cbName.value = "cancelled"
                        completedLatch.countDown()
                    },
                )
                assertTrue("agent gesture must settle", completedLatch.await(2, TimeUnit.SECONDS))
                sleepPrecise(delayMs)
                val (downMs, _) = injectTap(cx.toFloat(), cy.toFloat(), holdMs = 30L)
                val actualDelayMs = downMs - completedAt.get()
                val pausedAt = awaitPaused(service, timeoutMs = 450L)
                Thread.sleep(150L)
                val row =
                    JSONObject()
                        .put("target_delay_ms", delayMs)
                        .put("actual_delay_ms", actualDelayMs)
                        .put("agent_callback", cbName.value)
                        .put("canvas_received_tap", canvasDowns.get() > 0)
                        .put("paused", service.guidePaused)
                        .put("pause_reason", service.guidePauseReason?.wireName ?: JSONObject.NULL)
                        .put("pause_latency_ms", pausedAt?.let { it - downMs } ?: -1L)
                canvasRows.put(row)
                assertTrue("4A delay=$delayMs must pause: $row", row.getBoolean("paused"))
                assertEquals(
                    "4A delay=$delayMs must pause with user_touch",
                    GuidePauseReason.UserTouch.wireName,
                    row.optString("pause_reason"),
                )
                assertTrue("4A delay=$delayMs canvas tap must land", row.getBoolean("canvas_received_tap"))
            }
            report.put("table_4a_blank_canvas_post_gesture", canvasRows)
            Log.i(tag, "S4A $canvasRows")

            // 4B: Clickable button after Agent gesture with DISJOINT bounds.
            val buttonDisjointRows = JSONArray()
            for (delayMs in buttonDelays) {
                ensureResumed(service)
                resetCounters()
                val completedLatch = CountDownLatch(1)
                val completedAt = AtomicLong(0L)
                dispatchTrackedGesture(
                    service,
                    guideTapGesture(nx, ny),
                    neutralBox,
                    onCompleted = { ts ->
                        completedAt.set(ts)
                        completedLatch.countDown()
                    },
                    onCancelled = { ts ->
                        completedAt.set(ts)
                        completedLatch.countDown()
                    },
                )
                assertTrue(completedLatch.await(2, TimeUnit.SECONDS))
                sleepPrecise(delayMs)
                val (downMs, _) = injectTap(bx.toFloat(), by.toFloat(), holdMs = 30L)
                val actualDelayMs = downMs - completedAt.get()
                val pausedAt = awaitPaused(service, timeoutMs = 450L)
                Thread.sleep(150L)
                val row =
                    JSONObject()
                        .put("target_delay_ms", delayMs)
                        .put("actual_delay_ms", actualDelayMs)
                        .put("button_taps", buttonTaps.get())
                        .put("paused", service.guidePaused)
                        .put("pause_reason", service.guidePauseReason?.wireName ?: JSONObject.NULL)
                        .put("pause_latency_ms", pausedAt?.let { it - downMs } ?: -1L)
                buttonDisjointRows.put(row)
                assertTrue("4B delay=$delayMs must pause: $row", row.getBoolean("paused"))
                assertEquals(
                    "4B delay=$delayMs must pause with user_touch",
                    GuidePauseReason.UserTouch.wireName,
                    row.optString("pause_reason"),
                )
                assertEquals("4B delay=$delayMs button tap must land", 1, row.getInt("button_taps"))
            }
            report.put("table_4b_button_disjoint_bounds", buttonDisjointRows)
            Log.i(tag, "S4B $buttonDisjointRows")

            // 4C: Clickable button after Agent gesture with OVERLAPPING bounds.
            val buttonOverlapRows = JSONArray()
            for (delayMs in buttonDelays) {
                ensureResumed(service)
                resetCounters()
                val completedLatch = CountDownLatch(1)
                val completedAt = AtomicLong(0L)
                dispatchTrackedGesture(
                    service,
                    guideTapGesture(nx, ny),
                    fullOverlapBox,
                    onCompleted = { ts ->
                        completedAt.set(ts)
                        completedLatch.countDown()
                    },
                    onCancelled = { ts ->
                        completedAt.set(ts)
                        completedLatch.countDown()
                    },
                )
                assertTrue(completedLatch.await(2, TimeUnit.SECONDS))
                sleepPrecise(delayMs)
                val (downMs, _) = injectTap(bx.toFloat(), by.toFloat(), holdMs = 30L)
                val actualDelayMs = downMs - completedAt.get()
                val pausedAt = awaitPaused(service, timeoutMs = 450L)
                Thread.sleep(150L)
                val row =
                    JSONObject()
                        .put("target_delay_ms", delayMs)
                        .put("actual_delay_ms", actualDelayMs)
                        .put("button_taps", buttonTaps.get())
                        .put("paused", service.guidePaused)
                        .put("pause_reason", service.guidePauseReason?.wireName ?: JSONObject.NULL)
                        .put("pause_latency_ms", pausedAt?.let { it - downMs } ?: -1L)
                buttonOverlapRows.put(row)
                assertTrue("4C delay=$delayMs must pause: $row", row.getBoolean("paused"))
                assertEquals(
                    "4C delay=$delayMs must pause with user_touch",
                    GuidePauseReason.UserTouch.wireName,
                    row.optString("pause_reason"),
                )
                assertEquals("4C delay=$delayMs button tap must land", 1, row.getInt("button_taps"))
            }
            report.put("table_4c_button_overlapping_bounds", buttonOverlapRows)
            Log.i(tag, "S4C $buttonOverlapRows")

            // 4D: Pure semantic click (KEYCODE_DPAD_CENTER, NO ACTION_OUTSIDE) measuring 550ms semantic window honestly.
            val semanticDelays = listOf(100L, 200L, 350L, 480L, 530L, 600L, 700L)
            val semanticRows = JSONArray()
            try {
                inst.runOnMainSync {
                    buttonView.isFocusableInTouchMode = true
                    buttonView.requestFocus()
                }
                Thread.sleep(80L)
                for (delayMs in semanticDelays) {
                    ensureResumed(service)
                    inst.runOnMainSync { buttonView.requestFocus() }
                    resetCounters()
                    val completedLatch = CountDownLatch(1)
                    val completedAt = AtomicLong(0L)
                    dispatchTrackedGesture(
                        service,
                        guideTapGesture(nx, ny),
                        fullOverlapBox,
                        onCompleted = { ts ->
                            completedAt.set(ts)
                            completedLatch.countDown()
                        },
                        onCancelled = { ts ->
                            completedAt.set(ts)
                            completedLatch.countDown()
                        },
                    )
                    assertTrue(completedLatch.await(2, TimeUnit.SECONDS))
                    sleepPrecise(delayMs)
                    val keyDownMs = injectKey(KeyEvent.KEYCODE_DPAD_CENTER)
                    val actualDelayMs = keyDownMs - completedAt.get()
                    val pausedAt = awaitPaused(service, timeoutMs = 450L)
                    var focused = false
                    inst.runOnMainSync { focused = buttonView.isFocused }
                    semanticRows.put(
                        JSONObject()
                            .put("target_delay_ms", delayMs)
                            .put("actual_delay_ms", actualDelayMs)
                            .put("button_focused", focused)
                            .put("button_taps", buttonTaps.get())
                            .put("paused", service.guidePaused)
                            .put("pause_reason", service.guidePauseReason?.wireName ?: JSONObject.NULL)
                            .put("pause_latency_ms", pausedAt?.let { it - keyDownMs } ?: -1L),
                    )
                }
            } finally {
                inst.runOnMainSync {
                    buttonView.isFocusableInTouchMode = false
                    buttonView.clearFocus()
                }
            }
            report.put("table_4d_semantic_dpad_550ms", semanticRows)
            Log.i(tag, "S4D $semanticRows")

            // 4E: End-to-end ScreenGuideSession.handle(scroll) followed immediately by blank canvas tap.
            val e2eRows = JSONArray()
            for (delayMs in listOf(10L, 200L)) {
                ensureResumed(service)
                resetCounters()
                val listRes =
                    handleOnMain(session, PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject()))
                val winObj = listRes.getJSONArray("windows").getJSONObject(0)
                val pid = winObj.getLong("pid")
                val winId = winObj.getLong("window_id")
                handleOnMain(
                    session,
                    PhoneComputerCall(
                        "get_window_state",
                        JSONObject().put("pid", pid).put("window_id", winId),
                        "ax",
                        false,
                        JSONObject(),
                    ),
                )
                val scrollRes =
                    handleOnMain(
                        session,
                        PhoneComputerCall(
                            "scroll",
                            JSONObject()
                                .put("pid", pid)
                                .put("window_id", winId)
                                .put("direction", "down")
                                .put("amount", 1),
                            "ax",
                            false,
                            JSONObject(),
                        ),
                    )
                val returnedAt = SystemClock.uptimeMillis()
                sleepPrecise(delayMs)
                val canvasDownsBeforeUser = canvasDowns.get()
                val (downMs, _) = injectTap(cx.toFloat(), cy.toFloat(), holdMs = 30L)
                val pausedAt = awaitPaused(service, timeoutMs = 450L)
                Thread.sleep(150L)
                val row =
                    JSONObject()
                        .put("target_delay_after_handle_return_ms", delayMs)
                        .put("actual_delay_after_handle_return_ms", downMs - returnedAt)
                        .put("scroll_ok", scrollRes.optBoolean("ok", false))
                        .put("user_canvas_received_tap", canvasDowns.get() > canvasDownsBeforeUser)
                        .put("paused", service.guidePaused)
                        .put("pause_reason", service.guidePauseReason?.wireName ?: JSONObject.NULL)
                        .put("pause_latency_ms", pausedAt?.let { it - downMs } ?: -1L)
                        .put("canvas_box", "${canvasBox.left},${canvasBox.top},${canvasBox.right},${canvasBox.bottom}")
                e2eRows.put(row)
                assertTrue("4E delay=$delayMs must pause: $row", row.getBoolean("paused"))
                assertEquals(
                    "4E delay=$delayMs must pause with user_touch",
                    GuidePauseReason.UserTouch.wireName,
                    row.optString("pause_reason"),
                )
                assertTrue("4E delay=$delayMs canvas tap must land", row.getBoolean("user_canvas_received_tap"))
            }
            report.put("table_4e_e2e_handle_scroll_canvas_tap", e2eRows)
            Log.i(tag, "S4E $e2eRows")

            saveReport("scenario4_blind_zone.json", report)
        }
    }

    @Test
    fun scenario5_pauseVsWindowRemovalManualStopRevocationAndIsolation() {
        val report = JSONObject()

        // 5A + 5D: Pause vs window removal separation, plus unrelated non-screen state untouched.
        withLiveGuideSession { service, session, _ ->
            val siblingAccess = PhoneProfileAccess()
            val unrelatedTaskStep = AtomicInteger(7)
            val unrelatedRunning = AtomicBoolean(true)
            val (bx, by) = centerOf(buttonView)
            resetCounters()

            // Trigger real user_touch pause.
            injectTap(bx.toFloat(), by.toFloat(), holdMs = 40L)
            assertTrue("5A must pause on user tap", awaitPaused(service, timeoutMs = 1500L) != null)
            Thread.sleep(150L)
            assertEquals(GuidePauseReason.UserTouch, service.guidePauseReason)
            assertFalse("sentinel must detach on pause", isSentinelAttached(service))

            // 5D: Unrelated non-screen task/state must be untouched when screen control yields.
            val agentPausedRes =
                handleOnMain(session, PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject()))
            assertEquals("paused_by_user", agentPausedRes.optString("code"))
            assertTrue("unrelated task must stay running", unrelatedRunning.get())
            assertEquals("unrelated task progress must stay intact", 7, unrelatedTaskStep.get())
            assertTrue("sibling profile access must stay valid", siblingAccess.current)
            report.put("subcase_5d_isolation_ok", true)

            // 5A(i): Window change while paused must not auto-resume or corrupt state.
            var dialog: AlertDialog? = null
            inst.runOnMainSync {
                dialog =
                    AlertDialog
                        .Builder(rule.activity)
                        .setTitle("Synthetic Removal Check")
                        .setMessage("Paused state must remain intact")
                        .show()
            }
            Thread.sleep(250L)
            inst.runOnMainSync { dialog?.dismiss() }
            Thread.sleep(250L)
            assertTrue("5A(i) must remain paused", service.guidePaused)
            assertEquals(GuidePauseReason.UserTouch, service.guidePauseReason)
            assertTrue("5A(i) guiding must stay active", service.guiding)

            // 5A(ii): Explicit resume reattaches sentinel; removing sentinel window directly != pause.
            ensureResumed(service)
            assertTrue("5A(ii) sentinel attached after resume", isSentinelAttached(service))
            var removedDirectly = false
            inst.runOnMainSync {
                val overlay = sentinelOverlayOnMain(service) ?: return@runOnMainSync
                val viewField = TouchYieldSentinelOverlay::class.java.getDeclaredField("sentinelView")
                viewField.isAccessible = true
                val mgrField = TouchYieldSentinelOverlay::class.java.getDeclaredField("attachedManager")
                mgrField.isAccessible = true
                val view = viewField.get(overlay) as? View
                val mgr = mgrField.get(overlay) as? WindowManager
                if (view != null && mgr != null) {
                    mgr.removeViewImmediate(view)
                    removedDirectly = true
                }
            }
            Thread.sleep(150L)
            assertTrue("5A(ii) sentinel view must be removed", removedDirectly)
            assertFalse("5A(ii) detached flag must clear", isSentinelAttached(service))
            assertTrue("5A(ii) window removal must not stop session", service.guiding)
            assertFalse("5A(ii) window removal must not flip paused", service.guidePaused)
            var recoveredPause = false
            var recoveredResume = false
            inst.runOnMainSync {
                recoveredPause = service.touchYield.pause(GuidePauseReason.Manual)
                recoveredResume = service.resumeGuide()
            }
            Thread.sleep(150L)
            assertTrue("5A(ii) manual pause must work after window removal", recoveredPause)
            assertTrue("5A(ii) explicit resume must reattach", recoveredResume)
            assertTrue("5A(ii) sentinel reattached after recovery", isSentinelAttached(service))
            report.put("subcase_5a_window_removal_ok", true)
        }

        // 5B: Manual stop (finishSession) wakes in-flight dispatchAndAwait promptly and blocks resumeGuide().
        withLiveGuideSession { service, session, _ ->
            val listRes =
                handleOnMain(session, PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject()))
            val winObj = listRes.getJSONArray("windows").getJSONObject(0)
            val pid = winObj.getLong("pid")
            val winId = winObj.getLong("window_id")
            handleOnMain(
                session,
                PhoneComputerCall(
                    "get_window_state",
                    JSONObject().put("pid", pid).put("window_id", winId),
                    "ax",
                    false,
                    JSONObject(),
                ),
            )
            val scrollDef = CompletableDeferred<JSONObject>()
            @Suppress("OPT_IN_USAGE")
            GlobalScope.launch(Dispatchers.Main) {
                val res =
                    invokeHandle(
                        session,
                        PhoneComputerCall(
                            "scroll",
                            JSONObject()
                                .put("pid", pid)
                                .put("window_id", winId)
                                .put("direction", "down")
                                .put("amount", 2),
                            "ax",
                            false,
                            JSONObject(),
                        ),
                    )
                scrollDef.complete(res)
            }
            sleepPrecise(140L)
            val stopAt = SystemClock.uptimeMillis()
            inst.runOnMainSync { service.finishSession() }
            val scrollRes = runBlocking { withTimeoutOrNull(1200L) { scrollDef.await() } }
            val wakeupMs = SystemClock.uptimeMillis() - stopAt
            var resumeAfterStop = true
            inst.runOnMainSync { resumeAfterStop = service.resumeGuide() }
            report.put(
                "subcase_5b_manual_stop",
                JSONObject()
                    .put("wakeup_ms", wakeupMs)
                    .put("scroll_res", scrollRes ?: JSONObject().put("code", "timeout"))
                    .put("resume_after_stop", resumeAfterStop)
                    .put("guiding", service.guiding)
                    .put("sentinel_attached", isSentinelAttached(service)),
            )
            assertTrue("5B scroll must wake promptly on finishSession (got $scrollRes)", scrollRes != null)
            assertFalse("5B scroll must not report ok:true", scrollRes!!.optBoolean("ok", false))
            assertFalse("5B guiding must be false", service.guiding)
            assertFalse("5B isGuiding must be false", service.touchYield.isGuiding)
            assertFalse("5B sentinel must detach", isSentinelAttached(service))
            assertFalse("5B resumeGuide must return false after stop", resumeAfterStop)
        }

        // 5C: Grant revocation (source.access.revoke) wakes in-flight dispatchAndAwait promptly and blocks resume.
        withLiveGuideSession { service, session, _ ->
            val listRes =
                handleOnMain(session, PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject()))
            val winObj = listRes.getJSONArray("windows").getJSONObject(0)
            val pid = winObj.getLong("pid")
            val winId = winObj.getLong("window_id")
            handleOnMain(
                session,
                PhoneComputerCall(
                    "get_window_state",
                    JSONObject().put("pid", pid).put("window_id", winId),
                    "ax",
                    false,
                    JSONObject(),
                ),
            )
            val scrollDef = CompletableDeferred<JSONObject>()
            @Suppress("OPT_IN_USAGE")
            GlobalScope.launch(Dispatchers.Main) {
                val res =
                    invokeHandle(
                        session,
                        PhoneComputerCall(
                            "scroll",
                            JSONObject()
                                .put("pid", pid)
                                .put("window_id", winId)
                                .put("direction", "down")
                                .put("amount", 2),
                            "ax",
                            false,
                            JSONObject(),
                        ),
                    )
                scrollDef.complete(res)
            }
            sleepPrecise(140L)
            val revokeAt = SystemClock.uptimeMillis()
            inst.runOnMainSync { session.source.access.revoke() }
            val scrollRes = runBlocking { withTimeoutOrNull(1500L) { scrollDef.await() } }
            val wakeupMs = SystemClock.uptimeMillis() - revokeAt
            Thread.sleep(200L)
            var resumeAfterRevoke = true
            inst.runOnMainSync { resumeAfterRevoke = service.resumeGuide() }
            report.put(
                "subcase_5c_revocation",
                JSONObject()
                    .put("wakeup_ms", wakeupMs)
                    .put("scroll_res", scrollRes ?: JSONObject().put("code", "timeout"))
                    .put("resume_after_revoke", resumeAfterRevoke)
                    .put("guiding", service.guiding)
                    .put("sentinel_attached", isSentinelAttached(service)),
            )
            assertTrue("5C scroll must wake promptly on revoke (got $scrollRes)", scrollRes != null)
            assertFalse("5C scroll must not report ok:true", scrollRes!!.optBoolean("ok", false))
            assertFalse("5C guiding must be false", service.guiding)
            assertFalse("5C isGuiding must be false", service.touchYield.isGuiding)
            assertFalse("5C sentinel must detach", isSentinelAttached(service))
            assertFalse("5C resumeGuide must return false after revoke", resumeAfterRevoke)
        }

        Log.i(tag, "S5 $report")
        saveReport("scenario5_lifecycle_separation.json", report)
    }

    private fun motionActionName(action: Int): String =
        when (action) {
            MotionEvent.ACTION_DOWN -> "DOWN"
            MotionEvent.ACTION_UP -> "UP"
            MotionEvent.ACTION_MOVE -> "MOVE"
            MotionEvent.ACTION_CANCEL -> "CANCEL"
            MotionEvent.ACTION_OUTSIDE -> "OUTSIDE"
            else -> "ACT_$action"
        }

    private fun sentinelOverlayOnMain(service: PhoneAssistService): TouchYieldSentinelOverlay? {
        val field = PhoneAssistService::class.java.getDeclaredField("touchYieldSentinel\$delegate")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val lazy = field.get(service) as Lazy<TouchYieldSentinelOverlay>
        return if (lazy.isInitialized()) lazy.value else null
    }

    private fun wrapSentinelListener(
        service: PhoneAssistService,
        onEvent: (MotionEvent, Long, Boolean, String?) -> Unit,
    ): (() -> Unit)? {
        var restore: (() -> Unit)? = null
        inst.runOnMainSync {
            val overlay = sentinelOverlayOnMain(service) ?: return@runOnMainSync
            val viewField = TouchYieldSentinelOverlay::class.java.getDeclaredField("sentinelView")
            viewField.isAccessible = true
            val view = viewField.get(overlay) as? View ?: return@runOnMainSync
            val liField = View::class.java.getDeclaredField("mListenerInfo")
            liField.isAccessible = true
            val li = liField.get(view) ?: return@runOnMainSync
            val otlField = li.javaClass.getDeclaredField("mOnTouchListener")
            otlField.isAccessible = true
            val orig = otlField.get(li) as? View.OnTouchListener
            val wrapper =
                View.OnTouchListener { v, ev ->
                    val preMs = SystemClock.uptimeMillis()
                    val ret = orig?.onTouch(v, ev) ?: false
                    if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                        onEvent(ev, preMs, service.guidePaused, service.guidePauseReason?.wireName)
                    }
                    ret
                }
            otlField.set(li, wrapper)
            restore = {
                inst.runOnMainSync {
                    try {
                        otlField.set(li, orig)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        return restore
    }

    private fun attachDiagViewListeners(
        label: String,
        originMs: AtomicLong,
        btnEvents: CopyOnWriteArrayList<String>,
        canvasDiag: CopyOnWriteArrayList<String>,
        canvasMoveCount: AtomicInteger,
    ) {
        inst.runOnMainSync {
            buttonView.setOnTouchListener { _, ev ->
                val dt = SystemClock.uptimeMillis() - originMs.get()
                val act = motionActionName(ev.actionMasked)
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    buttonDowns.incrementAndGet()
                    lastButtonDownUptimeMs.set(ev.eventTime)
                }
                val line =
                    "DIAG[$label] BTN $act dt=$dt downT=${ev.downTime} evT=${ev.eventTime} " +
                        "flags=0x${ev.flags.toString(16)} src=0x${ev.source.toString(16)} dev=${ev.deviceId}"
                btnEvents.add(line)
                Log.i(tag, line)
                false
            }
            buttonView.setOnClickListener {
                val c = buttonTaps.incrementAndGet()
                val dt = SystemClock.uptimeMillis() - originMs.get()
                lastButtonClickUptimeMs.set(SystemClock.uptimeMillis())
                buttonView.text = "Tap Counter: $c"
                updateStatusLabel()
                val line = "DIAG[$label] BTN_ONCLICK c=$c dt=$dt focused=${buttonView.isFocused}"
                btnEvents.add(line)
                Log.i(tag, line)
            }
            canvasView.setOnTouchListener { _, ev ->
                val dt = SystemClock.uptimeMillis() - originMs.get()
                val act = motionActionName(ev.actionMasked)
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> canvasDowns.incrementAndGet()
                    MotionEvent.ACTION_MOVE -> {
                        canvasMoves.incrementAndGet()
                        val mc = canvasMoveCount.incrementAndGet()
                        if (mc != 1 && mc % 10 != 0) return@setOnTouchListener true
                    }
                    MotionEvent.ACTION_UP -> canvasUps.incrementAndGet()
                    MotionEvent.ACTION_CANCEL -> canvasCancels.incrementAndGet()
                }
                val line =
                    "DIAG[$label] CVS $act dt=$dt downT=${ev.downTime} evT=${ev.eventTime} " +
                        "flags=0x${ev.flags.toString(16)} src=0x${ev.source.toString(16)} dev=${ev.deviceId} " +
                        "xy=${ev.rawX.toInt()},${ev.rawY.toInt()}"
                canvasDiag.add(line)
                Log.i(tag, line)
                true
            }
        }
    }

    @Test
    fun scenario6_autonomousStandbyCrossTurnIsolationAndManualResume() {
        val listWindows = PhoneComputerCall("list_windows", JSONObject(), "ax", false, JSONObject())
        val scopeA = PhoneCallScope("sess-a", "ep-1", NativeAdmission("adm-a", 1L))
        val scopeB = PhoneCallScope("sess-b", "ep-1", NativeAdmission("adm-b", 1L))
        val scopeC = PhoneCallScope("sess-c", "ep-1", NativeAdmission("adm-c", 1L))
        val scopeD = PhoneCallScope("sess-d", "ep-1", NativeAdmission("adm-d", 1L))
        withLiveAutonomousGuideSession { service, session, _ ->
            val (bx, by) = centerOf(buttonView)

            // 1. Autonomous start stays in standby: no sentinel, monitor disabled, semantic mask cleared, tap lands without pausing.
            assertFalse("autonomous start must not attach sentinel", isSentinelAttached(service))
            assertFalse("autonomous start must keep monitor disabled", service.touchYield.isMonitorEnabled)
            assertEquals(
                "autonomous start must keep semantic mask cleared",
                0,
                serviceEventTypes(service) and SEMANTIC_INTERACTION_EVENT_MASK,
            )
            resetCounters()
            injectTap(bx.toFloat(), by.toFloat(), holdMs = 45L)
            Thread.sleep(200L)
            assertEquals("standby tap must land on button", 1, buttonTaps.get())
            assertFalse("standby tap must not pause guide", service.guidePaused)

            // 2. Turn A engages monitoring and enables sentinel + semantic event mask.
            val resA = handleOnMain(session, listWindows, scopeA)
            assertFalse("turn A list_windows must succeed: $resA", resA.optBoolean("isError", false))
            assertTrue("turn A must attach sentinel", isSentinelAttached(service))
            assertTrue("turn A must enable monitor", service.touchYield.isMonitorEnabled)
            assertEquals(
                "turn A must enable semantic event mask",
                SEMANTIC_INTERACTION_EVENT_MASK,
                serviceEventTypes(service) and SEMANTIC_INTERACTION_EVENT_MASK,
            )

            // 3. Turn B also engages, then ends; Turn A must stay protected.
            val resB = handleOnMain(session, listWindows, scopeB)
            assertFalse("turn B list_windows must succeed: $resB", resB.optBoolean("isError", false))
            session.onTurnEnded("sess-b", scopeB, 0L)
            inst.waitForIdleSync()
            Thread.sleep(100L)
            assertTrue("turn A must remain protected after turn B ends", isSentinelAttached(service))
            assertFalse("turn B ending must not pause guide", service.guidePaused)

            // 4. Real user tap while Turn A is engaged lands, pauses with user_touch, detaches sentinel, and fails next call.
            resetCounters()
            injectTap(bx.toFloat(), by.toFloat(), holdMs = 45L)
            val pausedAt = awaitPaused(service, timeoutMs = 1500L)
            Thread.sleep(150L)
            assertEquals("tap during turn A must land on button", 1, buttonTaps.get())
            assertNotNull("tap during turn A must pause guide", pausedAt)
            assertEquals(GuidePauseReason.UserTouch, service.guidePauseReason)
            assertFalse("sentinel must detach while paused", isSentinelAttached(service))
            val pausedRes = handleOnMain(session, listWindows, scopeA)
            assertTrue("paused call must return isError=true", pausedRes.optBoolean("isError", false))
            assertEquals("paused_by_user", pausedRes.optString("code"))
            assertEquals("user_touch", pausedRes.optString("reason"))
            assertTrue(
                "tree_markdown must contain paused_by_user (user_touch): $pausedRes",
                pausedRes.optString("tree_markdown").contains("paused_by_user (user_touch)"),
            )
            assertFalse("paused error must omit windows key", pausedRes.has("windows"))

            // 5. Turn A ends while paused -> guide must STAY paused.
            session.onTurnEnded("sess-a", scopeA, 0L)
            inst.waitForIdleSync()
            Thread.sleep(100L)
            assertTrue("turn A ending while paused must keep guide paused", service.guidePaused)
            assertEquals(GuidePauseReason.UserTouch, service.guidePauseReason)

            // 6. Explicit resume returns to standby (no sentinel, monitor disabled, tap lands without pausing).
            var resumed = false
            inst.runOnMainSync { resumed = service.resumeGuide() }
            assertTrue("explicit resume must return true", resumed)
            Thread.sleep(150L)
            assertFalse("must be unpaused after explicit resume", service.guidePaused)
            assertFalse("must resume into standby without sentinel", isSentinelAttached(service))
            assertFalse("must resume into standby with monitor disabled", service.touchYield.isMonitorEnabled)
            resetCounters()
            injectTap(bx.toFloat(), by.toFloat(), holdMs = 45L)
            Thread.sleep(200L)
            assertEquals("standby tap after resume must land on button", 1, buttonTaps.get())
            assertFalse("standby tap after resume must not pause guide", service.guidePaused)

            // 7. Turn C engages then ends -> cleanly back to standby.
            val resC = handleOnMain(session, listWindows, scopeC)
            assertFalse("turn C list_windows must succeed: $resC", resC.optBoolean("isError", false))
            assertTrue("turn C must attach sentinel", isSentinelAttached(service))
            session.onTurnEnded("sess-c", scopeC, 0L)
            inst.waitForIdleSync()
            Thread.sleep(100L)
            assertFalse("turn C ending must detach sentinel back to standby", isSentinelAttached(service))
            assertFalse("turn C ending must disable monitor back to standby", service.touchYield.isMonitorEnabled)
            assertFalse("turn C ending must not pause guide", service.guidePaused)

            // 8. Dead-bridge close while paused (#1324) clears orphaned turnD without auto-resuming,
            // so explicit resume returns to clean standby and the first tap back in Chat does not pause.
            val resD = handleOnMain(session, listWindows, scopeD)
            assertFalse("turn D list_windows must succeed: $resD", resD.optBoolean("isError", false))
            assertTrue("turn D must attach sentinel", isSentinelAttached(service))
            resetCounters()
            injectTap(bx.toFloat(), by.toFloat(), holdMs = 45L)
            val pausedDAt = awaitPaused(service, timeoutMs = 1500L)
            Thread.sleep(150L)
            assertEquals("tap during turn D must land on button", 1, buttonTaps.get())
            assertNotNull("tap during turn D must pause guide", pausedDAt)
            assertEquals(GuidePauseReason.UserTouch, service.guidePauseReason)
            assertFalse("sentinel must detach while paused in turn D", isSentinelAttached(service))

            session.onTurnEnded(null, null, 0L)
            inst.waitForIdleSync()
            Thread.sleep(100L)
            assertTrue("dead-bridge close while paused must never auto-resume", service.guidePaused)
            assertEquals(GuidePauseReason.UserTouch, service.guidePauseReason)

            var resumedAfterDisconnect = false
            inst.runOnMainSync { resumedAfterDisconnect = service.resumeGuide() }
            assertTrue("explicit resume after dead-bridge close must return true", resumedAfterDisconnect)
            Thread.sleep(320L)
            assertFalse("must be unpaused after explicit resume post-disconnect", service.guidePaused)
            assertFalse("must resume into clean standby without sentinel post-disconnect", isSentinelAttached(service))
            assertFalse("must resume into clean standby with monitor disabled post-disconnect", service.touchYield.isMonitorEnabled)

            resetCounters()
            injectTap(bx.toFloat(), by.toFloat(), holdMs = 45L)
            Thread.sleep(200L)
            assertEquals("first standby tap after post-disconnect resume must land on button", 1, buttonTaps.get())
            assertFalse("first standby tap after post-disconnect resume must not pause guide", service.guidePaused)
        }
    }

    private fun hasFocusedTrackedSelfAppWindowOnMain(): Boolean {
        var focused = false
        inst.runOnMainSync { focused = PhoneAssistService.hasFocusedTrackedSelfAppWindow() }
        return focused
    }

    @Test
    fun scenario7_standaloneDialogTouchAndNonTouchScrollFailClosedAndRestoreOnDismiss() {
        val mainWindow = rule.activity.window
        inst.runOnMainSync { installSelfAppInputWindowCallback(mainWindow) }
        try {
            val initialFocusDeadline = SystemClock.uptimeMillis() + 3_000L
            while (SystemClock.uptimeMillis() < initialFocusDeadline && !hasFocusedTrackedSelfAppWindowOnMain()) {
                Thread.sleep(50L)
            }
            assertTrue(
                "tracked focused activity window must register focus",
                hasFocusedTrackedSelfAppWindowOnMain(),
            )

            withLiveGuideSession { service, session, _ ->
                val listApps = PhoneComputerCall("list_apps", JSONObject(), "ax", false, JSONObject())
                var peekWithoutLease: String? = "unset"
                inst.runOnMainSync { peekWithoutLease = service.peekAuthorizedForegroundPackage(session) }
                assertNull("peek without an active lease must fail closed", peekWithoutLease)

                val appsWhenVisible = handleOnMain(session, listApps)
                assertFalse("list_apps must succeed: $appsWhenVisible", appsWhenVisible.optBoolean("isError", false))
                val visibleArray = appsWhenVisible.getJSONArray("apps")
                assertTrue("list_apps must return installed apps", visibleArray.length() > 0)
                val selfLabel = targetCtx.applicationInfo.loadLabel(targetCtx.packageManager).toString()
                var selfActiveCount = 0
                var otherActiveCount = 0
                for (i in 0 until visibleArray.length()) {
                    val item = visibleArray.getJSONObject(i)
                    assertTrue("visible foreground must prove active flag on $item", item.has("active"))
                    assertFalse("list_apps must never fabricate running flag on $item", item.has("running"))
                    if (item.getBoolean("active")) {
                        if (item.getString("name").equals(selfLabel.take(96), ignoreCase = true)) {
                            selfActiveCount++
                        } else {
                            otherActiveCount++
                        }
                    }
                }
                assertEquals("expected self app '$selfLabel' active in $visibleArray", 1, selfActiveCount)
                assertEquals("no other app may be active in $visibleArray", 0, otherActiveCount)

                var taskPresent = false
                var acquiredWindowAfterListApps: Any? = "unset"
                inst.runOnMainSync {
                    val taskField = PhoneAssistService::class.java.getDeclaredField("task\$delegate").apply { isAccessible = true }

                    @Suppress("UNCHECKED_CAST")
                    val taskState = taskField.get(service) as MutableState<Any?>
                    val taskVal = taskState.value
                    taskPresent = taskVal != null
                    acquiredWindowAfterListApps =
                        taskVal?.let {
                            val winField = it.javaClass.getDeclaredField("window")
                            winField.isAccessible = true
                            winField.get(it)
                        }
                }
                assertTrue("active task must exist during live guide session", taskPresent)
                assertNull("list_apps peek must never acquire or mutate Task.window", acquiredWindowAfterListApps)

                val protectedToken = SelfAppControlGuard.enter()
                val appsWhenProtected =
                    try {
                        handleOnMain(session, listApps)
                    } finally {
                        protectedToken.close()
                    }
                assertFalse("list_apps under guard must still succeed: $appsWhenProtected", appsWhenProtected.optBoolean("isError", false))
                val protectedArray = appsWhenProtected.getJSONArray("apps")
                for (i in 0 until protectedArray.length()) {
                    val item = protectedArray.getJSONObject(i)
                    assertFalse("protected foreground must omit active flag on $item", item.has("active"))
                    assertFalse("list_apps must never fabricate running flag on $item", item.has("running"))
                }

                var dialog: AlertDialog? = null
                var scrollViewRef: ScrollView? = null
                try {
                    inst.runOnMainSync {
                        val content =
                            LinearLayout(rule.activity).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(32, 32, 32, 32)
                            }
                        repeat(28) { idx ->
                            content.addView(
                                TextView(rule.activity).apply {
                                    text = "Dialog row $idx"
                                    textSize = 18f
                                    setPadding(16, 28, 16, 28)
                                },
                            )
                        }
                        val scroller =
                            ScrollView(rule.activity).apply {
                                addView(
                                    content,
                                    LinearLayout.LayoutParams(
                                        LinearLayout.LayoutParams.MATCH_PARENT,
                                        LinearLayout.LayoutParams.WRAP_CONTENT,
                                    ),
                                )
                            }
                        scrollViewRef = scroller
                        dialog =
                            AlertDialog
                                .Builder(rule.activity)
                                .setTitle("Standalone Dialog")
                                .setView(scroller)
                                .setNegativeButton("Close", null)
                                .create()
                                .also { it.show() }
                    }
                    val liveScroller = requireNotNull(scrollViewRef)
                    val focusDeadline = SystemClock.uptimeMillis() + 3_000L
                    while (SystemClock.uptimeMillis() < focusDeadline && hasFocusedTrackedSelfAppWindowOnMain()) {
                        Thread.sleep(50L)
                    }
                    assertFalse(
                        "activity window must drop tracked focus while standalone Dialog is open",
                        hasFocusedTrackedSelfAppWindowOnMain(),
                    )
                    assertTrue("sentinel must stay attached while Dialog opens", isSentinelAttached(service))

                    // Part A: real touch inside Dialog passes through and pauses with UserTouch via ACTION_OUTSIDE.
                    val loc = IntArray(2)
                    inst.runOnMainSync { liveScroller.getLocationOnScreen(loc) }
                    val dx = (loc[0] + liveScroller.width / 2).coerceAtLeast(100)
                    val dy = (loc[1] + liveScroller.height / 2).coerceAtLeast(200)
                    injectTap(dx.toFloat(), dy.toFloat(), holdMs = 45L)
                    val touchPausedAt = awaitPaused(service, timeoutMs = 1_500L)
                    assertNotNull("touch inside standalone Dialog must pause guide", touchPausedAt)
                    assertEquals(GuidePauseReason.UserTouch, service.guidePauseReason)

                    // Resume explicitly, verify Dialog still holds focus (not main activity).
                    ensureResumed(service)
                    assertFalse(
                        "activity must remain unfocused after resuming with Dialog open",
                        hasFocusedTrackedSelfAppWindowOnMain(),
                    )

                    // Part B: mouse-wheel ACTION_SCROLL inside Dialog must not be suppressed as programmatic scroll.
                    val now = SystemClock.uptimeMillis()
                    val props =
                        arrayOf(
                            MotionEvent.PointerProperties().apply {
                                id = 0
                                toolType = MotionEvent.TOOL_TYPE_MOUSE
                            },
                        )
                    val coords =
                        arrayOf(
                            MotionEvent.PointerCoords().apply {
                                x = dx.toFloat()
                                y = dy.toFloat()
                                setAxisValue(MotionEvent.AXIS_VSCROLL, -5f)
                            },
                        )
                    val wheelEv =
                        MotionEvent.obtain(
                            now,
                            now,
                            MotionEvent.ACTION_SCROLL,
                            1,
                            props,
                            coords,
                            0,
                            0,
                            1f,
                            1f,
                            0,
                            0,
                            InputDevice.SOURCE_MOUSE,
                            0,
                        )
                    val wheelInjected =
                        try {
                            auto.injectInputEvent(wheelEv, true)
                        } finally {
                            wheelEv.recycle()
                        }
                    assertTrue("wheel ACTION_SCROLL must inject cleanly into Dialog", wheelInjected)
                    val wheelPausedAt = awaitPaused(service, timeoutMs = 1_500L)
                    assertNotNull("wheel scroll inside standalone Dialog must pause guide", wheelPausedAt)
                    assertEquals(GuidePauseReason.UserInteraction, service.guidePauseReason)

                    // Part C: accessibility scroll action inside Dialog must also fail closed and pause.
                    ensureResumed(service)
                    var scrolledForward = false
                    inst.runOnMainSync {
                        scrolledForward = liveScroller.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null)
                    }
                    assertTrue("Dialog ScrollView must accept ACTION_SCROLL_FORWARD", scrolledForward)
                    val axScrollPausedAt = awaitPaused(service, timeoutMs = 1_500L)
                    assertNotNull("accessibility scroll inside standalone Dialog must pause guide", axScrollPausedAt)
                    assertEquals(GuidePauseReason.UserInteraction, service.guidePauseReason)
                } finally {
                    inst.runOnMainSync { dialog?.dismiss() }
                }

                val restoreDeadline = SystemClock.uptimeMillis() + 3_000L
                while (SystemClock.uptimeMillis() < restoreDeadline && !hasFocusedTrackedSelfAppWindowOnMain()) {
                    Thread.sleep(50L)
                }
                assertTrue(
                    "tracked activity window focus must restore after Dialog dismisses",
                    hasFocusedTrackedSelfAppWindowOnMain(),
                )
            }
        } finally {
            inst.runOnMainSync {
                PhoneAssistService.updateTrackedSelfAppWindowFocus(mainWindow, false)
            }
        }
    }

    @Test
    fun scenario0_diagnosticOutsideAndButtonEvents() {
        val originMs = AtomicLong(0L)
        val btnEvents = CopyOnWriteArrayList<String>()
        val canvasDiag = CopyOnWriteArrayList<String>()
        val canvasMoveCount = AtomicInteger(0)
        val (bx, by) = centerOf(buttonView)
        val (cx, _) = centerOf(canvasView)
        val canvasBox = boundsOf(canvasView)

        fun runTapProbe(
            label: String,
            focusableInTouch: Boolean,
            service: PhoneAssistService?,
        ) {
            btnEvents.clear()
            canvasDiag.clear()
            canvasMoveCount.set(0)
            resetCounters()
            inst.runOnMainSync {
                buttonView.isFocusableInTouchMode = focusableInTouch
                buttonView.clearFocus()
            }
            Thread.sleep(60L)
            val outsideCount = AtomicInteger(0)
            val restore =
                service?.let { svc ->
                    wrapSentinelListener(svc) { ev, preMs, pausedAfter, reasonAfter ->
                        val n = outsideCount.incrementAndGet()
                        val dt = preMs - originMs.get()
                        Log.i(
                            tag,
                            "DIAG[$label] OUTSIDE #$n dt=$dt downT=${ev.downTime} evT=${ev.eventTime} " +
                                "flags=0x${ev.flags.toString(16)} src=0x${ev.source.toString(16)} " +
                                "dev=${ev.deviceId} pausedAfter=$pausedAfter reason=$reasonAfter",
                        )
                    }
                }
            Log.i(tag, "DIAG[$label] START focusInTouch=$focusableInTouch wrapped=${restore != null} xy=$bx,$by")
            try {
                originMs.set(SystemClock.uptimeMillis())
                val (dMs, uMs) = injectTap(bx.toFloat(), by.toFloat(), holdMs = 45L, sync = false)
                val pausedAt = service?.let { awaitPaused(it, timeoutMs = 800L) }
                Thread.sleep(350L)
                Log.i(
                    tag,
                    "DIAG[$label] END dOff=${dMs - originMs.get()} uOff=${uMs - originMs.get()} " +
                        "taps=${buttonTaps.get()} downs=${buttonDowns.get()} outsides=${outsideCount.get()} " +
                        "paused=${service?.guidePaused} pLat=${pausedAt?.let { it - dMs } ?: -1L} " +
                        "reason=${service?.guidePauseReason?.wireName}",
                )
            } finally {
                restore?.invoke()
            }
        }

        attachDiagViewListeners("INIT", originMs, btnEvents, canvasDiag, canvasMoveCount)

        // Probe A1: Baseline without PhoneAssistService session/sentinel.
        attachDiagViewListeners("A1_NO_SENTINEL_FITM_T", originMs, btnEvents, canvasDiag, canvasMoveCount)
        runTapProbe("A1_NO_SENTINEL_FITM_T", focusableInTouch = true, service = null)
        attachDiagViewListeners("A1_NO_SENTINEL_FITM_F", originMs, btnEvents, canvasDiag, canvasMoveCount)
        runTapProbe("A1_NO_SENTINEL_FITM_F", focusableInTouch = false, service = null)

        // Probe A2 + B with live PhoneAssistService and TouchYieldSentinelOverlay.
        val beginStart = SystemClock.elapsedRealtime()
        withLiveGuideSession { service, _, _ ->
            Log.i(tag, "DIAG[ATTACH] withLiveGuideSession_entered_ms=${SystemClock.elapsedRealtime() - beginStart}")
            val attachT0 = SystemClock.elapsedRealtime()
            val attached = isSentinelAttached(service)
            Log.i(tag, "DIAG[ATTACH] sentinelAttached=$attached check_ms=${SystemClock.elapsedRealtime() - attachT0}")

            // Probe A2a: Exact Scenario 1 conditions (focusableInTouchMode = true, sentinel attached).
            attachDiagViewListeners("A2a_SENTINEL_FITM_T", originMs, btnEvents, canvasDiag, canvasMoveCount)
            runTapProbe("A2a_SENTINEL_FITM_T", focusableInTouch = true, service = service)

            // Resume & measure re-attach duration.
            val r0 = SystemClock.elapsedRealtime()
            ensureResumed(service)
            Log.i(tag, "DIAG[RESUME] ensureResumed_total_ms=${SystemClock.elapsedRealtime() - r0} attached=${isSentinelAttached(service)}")

            // Probe A2b: Sentinel attached, focusableInTouchMode = false.
            attachDiagViewListeners("A2b_SENTINEL_FITM_F", originMs, btnEvents, canvasDiag, canvasMoveCount)
            runTapProbe("A2b_SENTINEL_FITM_F", focusableInTouch = false, service = service)

            // Helper for Probe B cases.
            fun runGestureProbe(
                label: String,
                userMode: String,
            ) {
                val rt0 = SystemClock.elapsedRealtime()
                ensureResumed(service)
                Log.i(tag, "DIAG[$label] resume_ms=${SystemClock.elapsedRealtime() - rt0} attached=${isSentinelAttached(service)}")
                btnEvents.clear()
                canvasDiag.clear()
                canvasMoveCount.set(0)
                resetCounters()
                inst.runOnMainSync {
                    buttonView.isFocusableInTouchMode = false
                    buttonView.clearFocus()
                }
                val outsideCount = AtomicInteger(0)
                val restore =
                    wrapSentinelListener(service) { ev, preMs, pausedAfter, reasonAfter ->
                        val n = outsideCount.incrementAndGet()
                        val dt = preMs - originMs.get()
                        Log.i(
                            tag,
                            "DIAG[$label] OUTSIDE #$n dt=$dt downT=${ev.downTime} evT=${ev.eventTime} " +
                                "flags=0x${ev.flags.toString(16)} src=0x${ev.source.toString(16)} " +
                                "dev=${ev.deviceId} pausedAfter=$pausedAfter reason=$reasonAfter",
                        )
                    }
                val done = CountDownLatch(1)
                val cbName = AtomicReferenceString("")
                val cbDt = AtomicLong(-1L)
                val swipe = guideSwipeGesture(cx, canvasBox.top + 80, cx, canvasBox.bottom - 80, durationMs = 900L)
                Log.i(tag, "DIAG[$label] START userMode=$userMode wrapped=${restore != null}")
                try {
                    originMs.set(SystemClock.uptimeMillis())
                    dispatchTrackedGesture(
                        service,
                        swipe,
                        canvasBox,
                        onCompleted = { ts ->
                            cbName.value = "completed"
                            cbDt.set(ts - originMs.get())
                            Log.i(tag, "DIAG[$label] GESTURE_CB completed dt=${cbDt.get()}")
                            done.countDown()
                        },
                        onCancelled = { ts ->
                            cbName.value = "cancelled"
                            cbDt.set(ts - originMs.get())
                            Log.i(tag, "DIAG[$label] GESTURE_CB cancelled dt=${cbDt.get()}")
                            done.countDown()
                        },
                    )
                    when (userMode) {
                        "uiautomation" -> {
                            sleepPrecise(250L)
                            val (dMs, uMs) = injectTap(bx.toFloat(), by.toFloat(), holdMs = 45L, sync = false)
                            Log.i(tag, "DIAG[$label] USER_INJ dOff=${dMs - originMs.get()} uOff=${uMs - originMs.get()}")
                        }
                        "shell" -> {
                            sleepPrecise(200L)
                            val s0 = SystemClock.uptimeMillis()
                            runShell("input tap $bx $by")
                            val s1 = SystemClock.uptimeMillis()
                            Log.i(tag, "DIAG[$label] USER_SHELL start=${s0 - originMs.get()} end=${s1 - originMs.get()}")
                        }
                    }
                    assertTrue("$label gesture must finish", done.await(3, TimeUnit.SECONDS))
                    Thread.sleep(300L)
                    Log.i(
                        tag,
                        "DIAG[$label] END cb=${cbName.value} cbDt=${cbDt.get()} outsides=${outsideCount.get()} " +
                            "cvsD=${canvasDowns.get()} cvsM=${canvasMoves.get()} cvsU=${canvasUps.get()} " +
                            "cvsC=${canvasCancels.get()} btnD=${buttonDowns.get()} btnTaps=${buttonTaps.get()} " +
                            "paused=${service.guidePaused} reason=${service.guidePauseReason?.wireName}",
                    )
                } finally {
                    restore?.invoke()
                }
            }

            // Probe B(i): 900ms Agent gesture, ZERO user touch.
            attachDiagViewListeners("Bi_AGENT_ONLY", originMs, btnEvents, canvasDiag, canvasMoveCount)
            runGestureProbe("Bi_AGENT_ONLY", userMode = "none")

            // Probe B(ii): 900ms Agent gesture + UiAutomation tap on buttonView at +250ms.
            attachDiagViewListeners("Bii_AGENT_PLUS_UIA", originMs, btnEvents, canvasDiag, canvasMoveCount)
            runGestureProbe("Bii_AGENT_PLUS_UIA", userMode = "uiautomation")

            // Probe B(iii): 900ms Agent gesture + adb shell input tap on buttonView at +200ms.
            attachDiagViewListeners("Biii_AGENT_PLUS_SHELL", originMs, btnEvents, canvasDiag, canvasMoveCount)
            runGestureProbe("Biii_AGENT_PLUS_SHELL", userMode = "shell")
        }
        assertTrue("diagnostic probe completed", true)
    }

    @Test
    fun scenario8_launchAppReadinessWaitCoversWarmColdAndManualTakeover() {
        withLiveGuideSession { service, session, _ ->
            val selfPkg = targetCtx.packageName
            val selfLabel = targetCtx.applicationInfo.loadLabel(targetCtx.packageManager).toString()
            val listApps = PhoneComputerCall("list_apps", JSONObject(), "ax", false, JSONObject())
            val appsRes = handleOnMain(session, listApps)
            assertFalse("list_apps must succeed: $appsRes", appsRes.optBoolean("isError", false))
            val arr = appsRes.getJSONArray("apps")
            var selfPid = -1
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                if (item.getString("name").equals(selfLabel.take(96), ignoreCase = true)) {
                    selfPid = item.getInt("pid")
                    break
                }
            }
            assertTrue("expected self app pid in list_apps", selfPid > 0)
            val launcherWindowId = 1_000_000L + selfPid
            val launchReq =
                JSONObject()
                    .put("action", "focus_app")
                    .put("app", selfLabel)
                    .put("raise_window", true)
            val launchArgs =
                JSONObject()
                    .put("pid", selfPid)
                    .put("window_id", launcherWindowId)
            val bringToFrontCall = PhoneComputerCall("bring_to_front", launchArgs, "ax", false, launchReq)
            val readCall =
                PhoneComputerCall(
                    "get_window_state",
                    JSONObject().put("pid", selfPid),
                    "ax",
                    false,
                    JSONObject().put("action", "capture").put("mode", "ax"),
                )

            val leaseField = ScreenGuideSession::class.java.getDeclaredField("lease").apply { isAccessible = true }

            fun <T> withActiveLeaseOnMain(block: () -> T): T {
                var result: T? = null
                val activeLease: () -> Boolean = { true }
                inst.runOnMainSync {
                    leaseField.set(session, activeLease)
                    try {
                        result = block()
                    } finally {
                        leaseField.set(session, null)
                    }
                }
                @Suppress("UNCHECKED_CAST")
                return result as T
            }

            // 0. Without an active lease, prepareLaunchForeground must fail closed to Blocked.
            var unleasedPreLaunch: PreLaunchForegroundDecision? = null
            inst.runOnMainSync { unleasedPreLaunch = service.prepareLaunchForeground(session, selfPkg) }
            assertEquals(PreLaunchForegroundDecision.Blocked, unleasedPreLaunch)

            // 1. Warm / already-foreground fast path returns quickly and immediate capture succeeds.
            val warmPreLaunch = withActiveLeaseOnMain { service.prepareLaunchForeground(session, selfPkg) }
            assertEquals(PreLaunchForegroundDecision.AlreadyReady, warmPreLaunch)
            val warmStart = SystemClock.uptimeMillis()
            val warmRes = handleOnMain(session, bringToFrontCall)
            val warmElapsed = SystemClock.uptimeMillis() - warmStart
            assertFalse("warm bring_to_front must succeed: $warmRes", warmRes.optBoolean("isError", false))
            assertTrue("warm bring_to_front must return quickly (<800ms), took ${warmElapsed}ms", warmElapsed < 800L)
            val warmRead = handleOnMain(session, readCall)
            assertFalse("immediate capture after warm focus must succeed: $warmRead", warmRead.optBoolean("isError", false))
            assertEquals("warm capture must hit self app pid", selfPid, warmRead.optInt("pid", -1))
            assertTrue("warm capture must expose readable elements", warmRead.optInt("element_count", 0) > 0)

            // 2. TargetBlocked on protected screen fails closed without claiming ok/selected.
            val guardToken = SelfAppControlGuard.enter()
            val blockedRes =
                try {
                    val (preLaunch, obs) =
                        withActiveLeaseOnMain {
                            service.prepareLaunchForeground(session, selfPkg) to
                                service.observeLaunchForeground(
                                    session,
                                    selfPkg,
                                    LaunchForegroundBaseline("com.example.initial", 1),
                                )
                        }
                    assertEquals(PreLaunchForegroundDecision.Blocked, preLaunch)
                    assertEquals(LaunchForegroundObservation.TargetBlocked, obs)
                    handleOnMain(session, bringToFrontCall)
                } finally {
                    guardToken.close()
                }
            assertTrue("protected target launch must fail closed: $blockedRes", blockedRes.optBoolean("isError", false))
            assertEquals("not_allowed", blockedRes.optString("code"))

            // 3. Background -> Home -> bring_to_front launches the dedicated zero-data synthetic probe,
            // waits until it is foreground & ready, and verifies immediate capture matches target content.
            val syntheticPkg = inst.context.packageName
            val syntheticTarget =
                phoneAssistTargets(service, allowSelfApp = false, allowSystemUi = false)
                    .singleOrNull { it.pkg == syntheticPkg && it.label == LaunchReadinessSyntheticTargetActivity.LABEL }
            assumeNotNull("dedicated synthetic launch target is unavailable in this test environment", syntheticTarget)
            val launchTarget = requireNotNull(syntheticTarget)
            var launchPid = -1
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                if (item.getString("name").equals(launchTarget.label.take(96), ignoreCase = true)) {
                    launchPid = item.getInt("pid")
                    break
                }
            }
            assertTrue("expected pid for synthetic launch target", launchPid > 0)
            val syntheticLaunchReq =
                JSONObject()
                    .put("action", "focus_app")
                    .put("app", launchTarget.label)
                    .put("raise_window", true)
            val syntheticBringToFrontCall =
                PhoneComputerCall(
                    "bring_to_front",
                    JSONObject()
                        .put("pid", launchPid)
                        .put("window_id", 1_000_000L + launchPid),
                    "ax",
                    false,
                    syntheticLaunchReq,
                )
            val syntheticReadCall =
                PhoneComputerCall(
                    "get_window_state",
                    JSONObject().put("pid", launchPid),
                    "ax",
                    false,
                    JSONObject().put("action", "capture").put("mode", "ax"),
                )
            val homePackages = phoneAssistHomePackages(targetCtx)
            assertTrue("expected at least one Home launcher package", homePackages.isNotEmpty())

            var homeDispatched = false
            inst.runOnMainSync { homeDispatched = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) }
            assertTrue("GLOBAL_ACTION_HOME must succeed", homeDispatched)
            val reachedHomeDeadline = SystemClock.uptimeMillis() + 3_000L
            var reachedHome = false
            while (SystemClock.uptimeMillis() < reachedHomeDeadline) {
                val fgPkg = withActiveLeaseOnMain { service.captureInitialLaunchForegroundPackage(session) }
                if (fgPkg != null && fgPkg in homePackages) {
                    reachedHome = true
                    break
                }
                Thread.sleep(60L)
            }
            assertTrue("expected foreground to reach Home after HOME", reachedHome)

            val (homePreLaunch, takeoverObs) =
                withActiveLeaseOnMain {
                    service.prepareLaunchForeground(session, launchTarget.pkg) to
                        service.observeLaunchForeground(
                            session,
                            launchTarget.pkg,
                            LaunchForegroundBaseline("com.example.other", 1),
                        )
                }
            assertTrue("expected Proceed with Home baseline, got $homePreLaunch", homePreLaunch is PreLaunchForegroundDecision.Proceed)
            val homeBaseline = (homePreLaunch as PreLaunchForegroundDecision.Proceed).baseline
            assertTrue("expected Home baseline package, got ${homeBaseline.rawPkg}", homeBaseline.rawPkg in homePackages)
            assertEquals(
                "unexpected foreground window must classify as OtherForegroundTakenOver",
                LaunchForegroundObservation.OtherForegroundTakenOver,
                takeoverObs,
            )

            try {
                val launchRes = handleOnMain(session, syntheticBringToFrontCall)
                assertFalse("launch from Home must wait until target is ready: $launchRes", launchRes.optBoolean("isError", false))
                assertTrue("launch from Home must return ok=true: $launchRes", launchRes.optBoolean("ok", false))
                val readAfterLaunch = handleOnMain(session, syntheticReadCall)
                assertFalse(
                    "immediate capture after launch readiness wait must succeed without no_window: $readAfterLaunch",
                    readAfterLaunch.optBoolean("isError", false),
                )
                assertEquals("capture must hit synthetic target pid", launchPid, readAfterLaunch.optInt("pid", -1))
                assertEquals(
                    "capture must hit synthetic target window",
                    LaunchReadinessSyntheticTargetActivity.LABEL,
                    readAfterLaunch.optString("window_title"),
                )
                val elements = readAfterLaunch.optJSONArray("elements")
                assertTrue("capture must expose readable elements", elements != null && elements.length() > 0)
                val hasReadyText =
                    (0 until elements!!.length()).any { i ->
                        elements
                            .getJSONObject(i)
                            .optString("label")
                            .contains(LaunchReadinessSyntheticTargetActivity.READY_TEXT)
                    }
                assertTrue("capture must contain synthetic target ready text", hasReadyText)
            } finally {
                val finishIntent =
                    Intent()
                        .setComponent(launchTarget.component)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra(LaunchReadinessSyntheticTargetActivity.EXTRA_FINISH, true)
                runCatching { targetCtx.startActivity(finishIntent) }
            }

            // Let Launcher settle after closing the synthetic probe and clear any semantic transition pause
            // before measuring real UserTouch wake-up during the launch readiness wait.
            Thread.sleep(250L)
            ensureResumed(service)
            assertFalse("guide must be active before Step 4 touch test", service.guidePaused)
            assertTrue("sentinel must be attached before Step 4 touch test", isSentinelAttached(service))

            // 4. Mid-wait real user touch wakes ScreenGuideSession.awaitLaunchSignal immediately via drainLaunchWaiters().
            val waitResult = CompletableDeferred<LaunchReadinessResult>()
            val startWaitMs = SystemClock.uptimeMillis()
            val waitingJob =
                GlobalScope.launch(Dispatchers.Main) {
                    val activeLease: () -> Boolean = { true }
                    leaseField.set(session, activeLease)
                    try {
                        val res =
                            awaitLaunchTargetReady(
                                timeoutMs = 3_000L,
                                pollIntervalMs = 2_000L,
                                isPaused = { service.touchYield.isPaused },
                                isLive = { !service.guidePaused },
                                isTargetControlAllowed = { true },
                                observeForeground = { LaunchForegroundObservation.Pending },
                                nowUptimeMs = SystemClock::uptimeMillis,
                                awaitSignal = session::awaitLaunchSignal,
                            )
                        leaseField.set(session, null)
                        waitResult.complete(res)
                    } finally {
                        leaseField.set(session, null)
                    }
                }
            try {
                Thread.sleep(60L)
                val dm = targetCtx.resources.displayMetrics
                injectTap(dm.widthPixels / 2f, dm.heightPixels / 2f, holdMs = 45L)
                val pausedAt = awaitPaused(service, timeoutMs = 1_500L)
                assertNotNull("real user touch during wait must pause guide", pausedAt)
                assertEquals("expected UserTouch, got ${service.guidePauseReason}", GuidePauseReason.UserTouch, service.guidePauseReason)
                val res = runBlocking { withTimeoutOrNull(1_000L) { waitResult.await() } }
                val wakeElapsedMs = SystemClock.uptimeMillis() - startWaitMs
                assertEquals(LaunchReadinessResult.Paused, res)
                assertTrue("expected drainLaunchWaiters wake (<1500ms), took ${wakeElapsedMs}ms", wakeElapsedMs < 1_500L)
            } finally {
                waitingJob.cancel()
                inst.runOnMainSync { leaseField.set(session, null) }
            }

            val pausedLaunchRes = handleOnMain(session, bringToFrontCall)
            assertTrue(
                "paused bring_to_front must fail with paused_by_user: $pausedLaunchRes",
                pausedLaunchRes.optBoolean("isError", false),
            )
            assertEquals("paused_by_user", pausedLaunchRes.optString("code"))
            assertEquals("user_touch", pausedLaunchRes.optString("reason"))
        }
    }

    private class AtomicReferenceString(
        @Volatile var value: String = "",
    )
}
