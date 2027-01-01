package app.hermes.android

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Real-pace API 34+ `FrameMetrics` scroll calibration on a production `ActivityScenario`
 * (real `AndroidUiDispatcher.Main` and `Choreographer` vsync, without `createAndroidComposeRule`'s
 * `StandardTestDispatcher`). Reuses the exact 64-turn fixture and collector helpers from
 * `ChatScrollFrameBreakdownDeviceTest` to compare real finger-paced drags against
 * `compose_performTouchInput`.
 */
@RunWith(AndroidJUnit4::class)
class ChatScrollRealPaceDeviceTest {
    @get:Rule
    val scenarioRule = ActivityScenarioRule(ComponentActivity::class.java)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext

    @Test
    fun scenario6_baselineFull64_realPaceExternalDrag() {
        runRealPaceScenario(
            scenario = "baseline_full_64_real_pace",
            turnCount = 64,
            tablesEnabled = true,
            selectableTranscript = true,
        )
    }

    @Test
    fun scenario7_noTables64_realPaceExternalDrag() {
        runRealPaceScenario(
            scenario = "no_tables_64_real_pace",
            turnCount = 64,
            tablesEnabled = false,
            selectableTranscript = true,
        )
    }

    @Test
    fun scenario8_baselineFull64_noSelection_realPaceExternalDrag() {
        runRealPaceScenario(
            scenario = "baseline_full_64_no_selection_real_pace",
            turnCount = 64,
            tablesEnabled = true,
            selectableTranscript = false,
        )
    }

    private fun runRealPaceScenario(
        scenario: String,
        turnCount: Int,
        tablesEnabled: Boolean,
        selectableTranscript: Boolean,
    ) {
        val owner = "perf-scroll-real-$scenario-" + UUID.randomUUID()
        val ownerUuid = UUID.nameUUIDFromBytes(owner.encodeToByteArray())
        val prefs = context.getSharedPreferences(owner, 0)
        val drafts = ComposerDraftStore(prefs)
        val state = ChatState(drafts).apply { logged = true }
        val chat = state.trackSession("synthetic-scroll-real-$scenario", "default")
        state.currentKey = chat.key
        val files = ComposerAttachmentStore(context)
        val intake = AttachmentIntake(state, files) { _, _ -> false }
        val api = Api(context, "https://perf-scroll.example.invalid/".toHttpUrl())
        val sprint = SprintWorkspaceController(context, api, owner, state.appScope, { 0 }, { true })
        val wave =
            Wave2WorkspaceController(context, api, sprint, owner, state.appScope, { 0 }, { true }, { true }, { 1L })
        val target = SessionActionOwner(sprint, chat, "default", 0, prefs, {}) { true }
        val botStore = BotProfileStore(context, owner, api.nativeGateway, null, state::holdUnauthorizedQueues)
        val actions =
            NativeComposerActions(
                target,
                TaskAccess(api, state, botStore, sprint),
                state,
                NativeUploadOwner(owner, "default"),
                files,
                sprint,
                wave,
                {},
                { false },
                {},
                { HermesFeatures() },
            )
        val queue = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        chat.noMore = true
        chat.messages = buildScrollBenchmarkRichHistory(count = turnCount, tablesEnabled = tablesEnabled)
        chat.live = null

        val open = mutableStateOf(true)
        var scrollStateRef: ScrollState? = null
        val contentBoundsRef = AtomicReference<Rect?>(null)
        val transcriptRecompositions = AtomicInteger(0)
        val collector = ScrollFrameBreakdownCollector()
        val metricsThread = HandlerThread("HermesRealPaceMetrics").apply { start() }
        val metricsHandler = Handler(metricsThread.looper)
        val listener =
            Window.OnFrameMetricsAvailableListener { _, frameMetrics, dropCountSinceLastInvocation ->
                collector.record(frameMetrics, dropCountSinceLastInvocation)
            }
        var windowRef: Window? = null
        var listenerRegistered = false
        var testError: Throwable? = null

        try {
            scenarioRule.scenario.onActivity { activity ->
                windowRef = activity.window
                activity.setContent {
                    if (open.value) {
                        HermesTheme {
                            BoxWithConstraints(
                                Modifier
                                    .fillMaxSize()
                                    .onGloballyPositioned { coords ->
                                        contentBoundsRef.set(coords.boundsInWindow())
                                    },
                            ) {
                                val scrollState = rememberScrollState()
                                SideEffect { scrollStateRef = scrollState }
                                ChatScreen(
                                    p = LocalPalette.current,
                                    session = chat,
                                    access =
                                        ChatSessionAccess(
                                            allowHistory = true,
                                            availableHeight = maxHeight,
                                            selectableTranscript = selectableTranscript,
                                        ),
                                    history =
                                        ChatHistoryPaging(
                                            loadScope = rememberCoroutineScope(),
                                            loadPage = { _, _ -> null },
                                            onRetryHistory = {},
                                        ),
                                    turns =
                                        ChatTurnActions(
                                            onSend = { error("Unexpected submit") },
                                            onStop = { error("Unexpected stop") },
                                            onRetry = {},
                                            onSettled = {},
                                            onTogglePart = { _, _ -> },
                                            onApproval = { _, _, _ -> error("Unexpected approval") },
                                            onClarify = { _, _, _ -> error("Unexpected clarify") },
                                        ),
                                    composer =
                                        ChatComposerSlice(
                                            queue = chat.queue,
                                            queueActions = queue,
                                            attachmentIntake = intake,
                                            onSendDroppedPhoto = { _, _ -> false },
                                            nativeActions = actions,
                                        ),
                                    modifier = Modifier.fillMaxSize(),
                                    liveTasks =
                                        ChatInlineTasksSlice(
                                            toolFullOutputs =
                                                rememberToolFullOutputMap(chat.displayHistory, chat.live, emptyMap()),
                                        ),
                                    scrollState = scrollState,
                                    debug =
                                        ChatDebugHooks(
                                            transcriptRecompositionCounter = {
                                                transcriptRecompositions.incrementAndGet()
                                            },
                                        ),
                                )
                            }
                        }
                    }
                }
            }

            // Wait for rememberTranscriptRenderSlice to expand all 64 turns and settle at the bottom.
            val settled = awaitTranscriptSettled { runOnMain { scrollStateRef?.let { it.value to it.maxValue } } }
            val (scrollStartPx, maxObservedInitial) =
                runOnMain { scrollStateRef?.let { it.value to it.maxValue } ?: (-1 to 0) }
            val contentBounds = contentBoundsRef.get()
            val activeWindow = requireNotNull(windowRef) { "Activity window unavailable for $scenario" }
            val (loc, decorHeight, topInset, bottomInset) =
                runOnMain {
                    val decor = activeWindow.decorView
                    val pos = IntArray(2)
                    decor.getLocationOnScreen(pos)
                    val insets =
                        ViewCompat
                            .getRootWindowInsets(decor)
                            ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                    WindowGeometry(pos, decor.height, insets?.top ?: 0, insets?.bottom ?: 0)
                }
            check(settled && contentBounds != null && contentBounds.width > 0f && contentBounds.height > 0f) {
                "Transcript did not settle for $scenario: settled=$settled start=$scrollStartPx " +
                    "max=$maxObservedInitial bounds=$contentBounds loc=(${loc[0]}, ${loc[1]})"
            }

            val safeTop = maxOf(loc[1] + contentBounds.top, loc[1] + topInset.toFloat())
            val safeBottom = minOf(loc[1] + contentBounds.bottom, loc[1] + (decorHeight - bottomInset).toFloat())
            val safeHeight = safeBottom - safeTop
            check(safeHeight > 0f && safeHeight.isFinite()) {
                "Expected positive safe swipe height for $scenario: safeTop=$safeTop safeBottom=$safeBottom"
            }
            val centerX = loc[0] + (contentBounds.left + contentBounds.right) * 0.5f
            val swipeTopY = safeTop + safeHeight * 0.14f
            val swipeBottomY = safeTop + safeHeight * 0.68f

            var maxObservedScrollRange = maxObservedInitial
            var minScrollPx = scrollStartPx
            var maxScrollPx = scrollStartPx

            fun sampleScroll(): Int {
                val (current, range) =
                    runOnMain { scrollStateRef?.let { it.value to it.maxValue } ?: (-1 to 0) }
                if (range > maxObservedScrollRange && range != Int.MAX_VALUE) {
                    maxObservedScrollRange = range
                }
                if (current >= 0) {
                    if (minScrollPx < 0 || current < minScrollPx) minScrollPx = current
                    if (current > maxScrollPx) maxScrollPx = current
                }
                return current
            }

            runOnMain { activeWindow.addOnFrameMetricsAvailableListener(listener, metricsHandler) }
            listenerRegistered = true
            collector.reset()
            val recompositionsBefore = transcriptRecompositions.get()
            val gcBefore = readScrollGcRuntimeStats()

            val totalLegStartWallMs = SystemClock.elapsedRealtime()
            var swipeWallMs = 0L
            repeat(SWIPES_PER_DIRECTION) {
                val dragStartMs = SystemClock.elapsedRealtime()
                injectRealPaceFingerSwipe(
                    startX = centerX,
                    startY = swipeTopY,
                    endX = centerX,
                    endY = swipeBottomY,
                    durationMs = REAL_PACE_SWIPE_DURATION_MS,
                    steps = REAL_PACE_SWIPE_STEPS,
                )
                swipeWallMs += (SystemClock.elapsedRealtime() - dragStartMs).coerceAtLeast(0L)
                SystemClock.sleep(REAL_PACE_POST_SWIPE_SETTLE_MS)
                sampleScroll()
            }
            val scrollAfterDownPx = sampleScroll()

            repeat(SWIPES_PER_DIRECTION) {
                val dragStartMs = SystemClock.elapsedRealtime()
                injectRealPaceFingerSwipe(
                    startX = centerX,
                    startY = swipeBottomY,
                    endX = centerX,
                    endY = swipeTopY,
                    durationMs = REAL_PACE_SWIPE_DURATION_MS,
                    steps = REAL_PACE_SWIPE_STEPS,
                )
                swipeWallMs += (SystemClock.elapsedRealtime() - dragStartMs).coerceAtLeast(0L)
                SystemClock.sleep(REAL_PACE_POST_SWIPE_SETTLE_MS)
                sampleScroll()
            }
            val scrollAfterUpPx = sampleScroll()
            val totalLegWallMs = (SystemClock.elapsedRealtime() - totalLegStartWallMs).coerceAtLeast(0L)

            awaitCondition(timeoutMs = METRICS_DRAIN_TIMEOUT_MS, pollMs = 50L) {
                collector.hasFrames()
            }
            SystemClock.sleep(METRICS_SETTLE_MS)
            val gcAfter = readScrollGcRuntimeStats()
            val transcriptRecompositionDelta =
                (transcriptRecompositions.get() - recompositionsBefore).coerceAtLeast(0)
            val snapshot = collector.snapshot()

            val scrollSpanPx = (maxScrollPx - minScrollPx).coerceAtLeast(0)
            val scrollUpwardLegPx =
                if (scrollStartPx >= 0 && scrollAfterDownPx >= 0) abs(scrollAfterDownPx - scrollStartPx) else 0
            val scrollDownwardLegPx =
                if (scrollAfterDownPx >= 0 && scrollAfterUpPx >= 0) abs(scrollAfterUpPx - scrollAfterDownPx) else 0
            val scrollDeltaPx = scrollUpwardLegPx + scrollDownwardLegPx
            val phasesJson = JSONObject()
            for ((phaseName, stats) in snapshot.phases) {
                phasesJson.put(phaseName, stats.toJson())
            }
            val blockingGcTimeMsDelta = (gcAfter.blockingGcTimeMs - gcBefore.blockingGcTimeMs).coerceAtLeast(0L)
            val payload =
                JSONObject()
                    .put("scenario", scenario)
                    .put("inputDriver", REAL_PACE_INPUT_DRIVER)
                    .put("turns", turnCount)
                    .put("tablesEnabled", tablesEnabled)
                    .put("selectableTranscript", selectableTranscript)
                    .put("swipesPerDirection", SWIPES_PER_DIRECTION)
                    .put("swipeDurationMs", REAL_PACE_SWIPE_DURATION_MS)
                    .put("swipeWallMs", swipeWallMs)
                    .put("totalLegWallMs", totalLegWallMs)
                    .put("frameCount", snapshot.frameCount)
                    .put("gpuAvailableCount", snapshot.gpuAvailableCount)
                    .put("overDeadlineCount", snapshot.overDeadlineCount)
                    .put("deadlineMissingCount", snapshot.deadlineMissingCount)
                    .put("callbackDroppedFrames", snapshot.callbackDroppedFrames)
                    .put("transcriptRecompositionDelta", transcriptRecompositionDelta)
                    .put("scrollStartPx", scrollStartPx)
                    .put("scrollAfterDownPx", scrollAfterDownPx)
                    .put("scrollAfterUpPx", scrollAfterUpPx)
                    .put("scrollMaxValuePx", maxObservedScrollRange)
                    .put("scrollSpanPx", scrollSpanPx)
                    .put("scrollUpwardLegPx", scrollUpwardLegPx)
                    .put("scrollDownwardLegPx", scrollDownwardLegPx)
                    .put("scrollDeltaPx", scrollDeltaPx)
                    .put("gcCountDelta", (gcAfter.gcCount - gcBefore.gcCount).coerceAtLeast(0L))
                    .put("gcTimeMsDelta", (gcAfter.gcTimeMs - gcBefore.gcTimeMs).coerceAtLeast(0L))
                    .put("blockingGcCountDelta", (gcAfter.blockingGcCount - gcBefore.blockingGcCount).coerceAtLeast(0L))
                    .put("blockingGcTimeMsDelta", blockingGcTimeMsDelta)
                    .put("phases", phasesJson)
                    .put("windowLoc", "(${loc[0]}, ${loc[1]})")
                    .put("swipeCoords", "x=$centerX topY=$swipeTopY bottomY=$swipeBottomY")
            // Emit full telemetry before assertions so diagnostics remain visible if any check fails.
            emitScrollBreakdown(context, instrumentation, scenario, payload.toString())

            assertTrue(
                "Expected scrollable $turnCount-turn transcript, maxValue=$maxObservedScrollRange",
                maxObservedScrollRange > 0 && maxObservedScrollRange != Int.MAX_VALUE,
            )
            assertTrue(
                "Expected both scroll legs to move for $scenario " +
                    "(start=$scrollStartPx afterDown=$scrollAfterDownPx afterUp=$scrollAfterUpPx " +
                    "upLeg=$scrollUpwardLegPx downLeg=$scrollDownwardLegPx maxValue=$maxObservedScrollRange)",
                scrollUpwardLegPx > 0 && scrollDownwardLegPx > 0,
            )
            val minExpectedSwipeWallMs = SWIPES_PER_DIRECTION * 2L * REAL_PACE_SWIPE_DURATION_MS * 3L / 4L
            assertTrue(
                "Expected real-pace swipe wall time >= ${minExpectedSwipeWallMs}ms for $scenario, " +
                    "got ${swipeWallMs}ms (totalLegWallMs=${totalLegWallMs}ms)",
                swipeWallMs >= minExpectedSwipeWallMs,
            )
            assertTrue("Expected at least one FrameMetrics sample for $scenario", snapshot.frameCount > 0)
            val totalStats = requireNotNull(snapshot.phases["total"])
            assertTrue("Expected positive total.max for $scenario, got ${totalStats.max}", totalStats.max > 0.0)
        } catch (failure: Throwable) {
            testError = failure
            throw failure
        } finally {
            val cleanupErrors = mutableListOf<Throwable>()
            val window = windowRef
            if (listenerRegistered && window != null) {
                runScrollCleanupStep(cleanupErrors, "remove OnFrameMetricsAvailableListener") {
                    runOnMain { window.removeOnFrameMetricsAvailableListener(listener) }
                }
            }
            runScrollCleanupStep(cleanupErrors, "quit metricsThread") {
                metricsThread.quitSafely()
                metricsThread.join(2_000L)
            }
            runScrollCleanupStep(cleanupErrors, "unmount ChatScreen") {
                runOnMain { open.value = false }
            }
            runScrollCleanupStep(cleanupErrors, "dispose ChatState") {
                state.dispose()
            }
            runScrollCleanupStep(cleanupErrors, "delete scroll breakdown SharedPreferences") {
                context.deleteSharedPreferences(owner)
                for (feature in SCROLL_BREAKDOWN_CLEANUP_FEATURES) {
                    context.deleteSharedPreferences(accountPreferenceName(feature, ownerUuid))
                }
            }
            runScrollCleanupStep(cleanupErrors, "delete scroll breakdown delivery-evidence dir") {
                File(context.filesDir, "delivery-evidence/${phoneTextDigest(owner)}").deleteRecursively()
            }
            finalizeScrollCleanup(testError, cleanupErrors)
        }
    }

    private fun awaitTranscriptSettled(readScroll: () -> Pair<Int, Int>?): Boolean {
        val deadline = SystemClock.elapsedRealtime() + WINDOW_EXPAND_TIMEOUT_MS
        var lastMax = -1
        var stableCount = 0
        while (SystemClock.elapsedRealtime() < deadline) {
            val state = readScroll()
            if (state != null) {
                val (value, maxValue) = state
                if (maxValue >= MIN_EXPANDED_SCROLL_MAX_PX && maxValue != Int.MAX_VALUE && value > maxValue / 2) {
                    if (maxValue == lastMax) {
                        stableCount++
                        if (stableCount >= STABLE_POLL_COUNT) return true
                    } else {
                        lastMax = maxValue
                        stableCount = 1
                    }
                } else {
                    lastMax = maxValue
                    stableCount = 0
                }
            }
            SystemClock.sleep(STABLE_POLL_MS)
        }
        return false
    }

    private fun injectRealPaceFingerSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
        steps: Int,
    ) {
        val uiAutomation = checkNotNull(instrumentation.uiAutomation) { "UiAutomation is unavailable" }
        val props =
            arrayOf(
                MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                },
            )
        val coords =
            arrayOf(
                MotionEvent.PointerCoords().apply {
                    pressure = 1.0f
                    size = 1.0f
                },
            )
        val downTime = SystemClock.uptimeMillis()
        var downSent = false
        var upSent = false
        try {
            coords[0].x = startX
            coords[0].y = startY
            val down =
                MotionEvent.obtain(
                    downTime,
                    downTime,
                    MotionEvent.ACTION_DOWN,
                    1,
                    props,
                    coords,
                    0,
                    0,
                    1.0f,
                    1.0f,
                    0,
                    0,
                    InputDevice.SOURCE_TOUCHSCREEN,
                    0,
                )
            downSent =
                try {
                    uiAutomation.injectInputEvent(down, false)
                } finally {
                    down.recycle()
                }
            check(downSent) { "uiAutomation.injectInputEvent(ACTION_DOWN) failed at ($startX, $startY)" }

            for (step in 1..steps) {
                val targetUptimeMs = downTime + (durationMs * step) / steps
                val remainingMs = targetUptimeMs - SystemClock.uptimeMillis()
                if (remainingMs > 0L) {
                    SystemClock.sleep(remainingMs)
                }
                val fraction = step.toFloat() / steps.toFloat()
                coords[0].x = startX + (endX - startX) * fraction
                coords[0].y = startY + (endY - startY) * fraction
                val moveTime = SystemClock.uptimeMillis()
                val move =
                    MotionEvent.obtain(
                        downTime,
                        moveTime,
                        MotionEvent.ACTION_MOVE,
                        1,
                        props,
                        coords,
                        0,
                        0,
                        1.0f,
                        1.0f,
                        0,
                        0,
                        InputDevice.SOURCE_TOUCHSCREEN,
                        0,
                    )
                val moved =
                    try {
                        uiAutomation.injectInputEvent(move, false)
                    } finally {
                        move.recycle()
                    }
                if (!moved) {
                    Log.w(SCROLL_BREAKDOWN_TAG, "ACTION_MOVE dropped at step $step/$steps")
                }
            }

            val endTargetMs = downTime + durationMs
            val remainingBeforeUpMs = endTargetMs - SystemClock.uptimeMillis()
            if (remainingBeforeUpMs > 0L) {
                SystemClock.sleep(remainingBeforeUpMs)
            }
            coords[0].x = endX
            coords[0].y = endY
            val upTime = SystemClock.uptimeMillis()
            val up =
                MotionEvent.obtain(
                    downTime,
                    upTime,
                    MotionEvent.ACTION_UP,
                    1,
                    props,
                    coords,
                    0,
                    0,
                    1.0f,
                    1.0f,
                    0,
                    0,
                    InputDevice.SOURCE_TOUCHSCREEN,
                    0,
                )
            upSent =
                try {
                    uiAutomation.injectInputEvent(up, false)
                } finally {
                    up.recycle()
                }
            check(upSent) { "uiAutomation.injectInputEvent(ACTION_UP) failed at ($endX, $endY)" }
        } catch (failure: Throwable) {
            if (downSent && !upSent) {
                val cancel =
                    MotionEvent.obtain(
                        downTime,
                        SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_CANCEL,
                        1,
                        props,
                        coords,
                        0,
                        0,
                        1.0f,
                        1.0f,
                        0,
                        0,
                        InputDevice.SOURCE_TOUCHSCREEN,
                        0,
                    )
                try {
                    runCatching { uiAutomation.injectInputEvent(cancel, false) }
                } finally {
                    cancel.recycle()
                }
            }
            throw failure
        }
    }

    private fun <T> runOnMain(block: () -> T): T {
        val task = FutureTask<T> { block() }
        instrumentation.runOnMainSync(task)
        return task.get()
    }

    private fun awaitCondition(
        timeoutMs: Long,
        pollMs: Long = 25L,
        condition: () -> Boolean,
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return true
            SystemClock.sleep(pollMs)
        }
        return condition()
    }

    private data class WindowGeometry(
        val loc: IntArray,
        val decorHeight: Int,
        val topInset: Int,
        val bottomInset: Int,
    )

    companion object {
        private const val REAL_PACE_INPUT_DRIVER = "uiautomation_real_pace_drag"
        private const val SWIPES_PER_DIRECTION = 4
        private const val REAL_PACE_SWIPE_DURATION_MS = 500L
        private const val REAL_PACE_SWIPE_STEPS = 50
        private const val REAL_PACE_POST_SWIPE_SETTLE_MS = 150L
        private const val WINDOW_EXPAND_TIMEOUT_MS = 15_000L
        private const val MIN_EXPANDED_SCROLL_MAX_PX = 19_500
        private const val STABLE_POLL_COUNT = 5
        private const val STABLE_POLL_MS = 100L
        private const val METRICS_DRAIN_TIMEOUT_MS = 2_000L
        private const val METRICS_SETTLE_MS = 150L
    }
}
