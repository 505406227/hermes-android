package app.hermes.android

import android.content.Context
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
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
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.round

/**
 * Paired API 34+ `FrameMetrics` scroll breakdown harness isolating per-phase frame cost (including
 * `FrameMetrics.GPU_DURATION` when supported by the driver), transcript recomposition delta, and
 * ART GC runtime stat deltas on `ChatScreen` (`chat-transcript`) using the same fixture shape as
 * `PerformanceEvidenceDeviceTest.longHistoryScrollFrameMetricsAndGfxinfo` (64 alternating messages =
 * 32 Q&A turns in the full scenarios; 16 alternating messages = 8 Q&A turns in the short scenario).
 *
 * Because `ChatScreen` opens pinned to the bottom of the transcript (`OpeningReply` /
 * `scrollStartPx ≈ maxValue`), scenarios 1–4 execute `4 × swipeDown` (scrolling up through the
 * transcript) followed by `4 × swipeUp` (scrolling back down) at `180 ms` so paired comparisons stay
 * apples-to-apples, while scenario 4 disables `SelectionContainer` (`selectableTranscript = false`)
 * and scenario 5 executes sustained `8 × swipeDown` + `8 × swipeUp` at `500 ms` so `p95` separates
 * cleanly from `max`. Scenarios 6–8 repeat the 64-turn comparisons using real-pace external
 * `UiAutomation.injectInputEvent` drags (`4 × 500 ms`, `50` steps, no `waitForIdle()` mid-drag)
 * so Choreographer/Compose produce continuous frames matching user touch pacing.
 *
 * Emits one structured JSON line per scenario via:
 * 1. `Log.i("HermesScrollBreakdown", json)`
 * 2. `context.cacheDir/scroll_breakdown_<scenario>.json`
 * 3. `instrumentation.sendStatus(2, ...)` (code 2 is ignored safely by
 *    `scripts/remote_validation/device.py`, unlike `Activity.RESULT_OK` (`-1`) or `0`).
 *
 * Does not enforce brittle emulator millisecond ceilings.
 */
@RunWith(AndroidJUnit4::class)
class ChatScrollFrameBreakdownDeviceTest {
    @get:Rule
    val ui = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext

    @Test
    fun scenario1_baselineFull64TurnChatTranscriptFrameBreakdown() {
        runBreakdownScenario(
            scenario = "baseline_full_64",
            turnCount = 64,
            tablesEnabled = true,
        )
    }

    @Test
    fun scenario2_noTables64TurnFrameBreakdown() {
        runBreakdownScenario(
            scenario = "no_tables_64",
            turnCount = 64,
            tablesEnabled = false,
        )
    }

    @Test
    fun scenario3_short16TurnBaselineFrameBreakdown() {
        runBreakdownScenario(
            scenario = "short_16_baseline",
            turnCount = 16,
            tablesEnabled = true,
        )
    }

    @Test
    fun scenario4_baselineFull64_noSelection() {
        runBreakdownScenario(
            scenario = "baseline_full_64_no_selection",
            turnCount = 64,
            tablesEnabled = true,
            selectableTranscript = false,
        )
    }

    @Test
    fun scenario5_baselineFull64_sustainedScroll() {
        runBreakdownScenario(
            scenario = "baseline_full_64_sustained",
            turnCount = 64,
            tablesEnabled = true,
            selectableTranscript = true,
            swipesPerDirection = SUSTAINED_SWIPES_PER_DIRECTION,
            swipeDurationMs = SUSTAINED_SWIPE_DURATION_MS,
        )
    }

    @Test
    fun scenario6_baselineFull64_realPaceExternalDrag() {
        runBreakdownScenario(
            scenario = "baseline_full_64_real_pace",
            turnCount = 64,
            tablesEnabled = true,
            selectableTranscript = true,
            swipesPerDirection = SWIPES_PER_DIRECTION,
            swipeDurationMs = REAL_PACE_SWIPE_DURATION_MS,
            inputDriver = InputDriver.UIAUTOMATION_REAL_PACE_DRAG,
        )
    }

    @Test
    fun scenario7_noTables64_realPaceExternalDrag() {
        runBreakdownScenario(
            scenario = "no_tables_64_real_pace",
            turnCount = 64,
            tablesEnabled = false,
            selectableTranscript = true,
            swipesPerDirection = SWIPES_PER_DIRECTION,
            swipeDurationMs = REAL_PACE_SWIPE_DURATION_MS,
            inputDriver = InputDriver.UIAUTOMATION_REAL_PACE_DRAG,
        )
    }

    @Test
    fun scenario8_baselineFull64_noSelection_realPaceExternalDrag() {
        runBreakdownScenario(
            scenario = "baseline_full_64_no_selection_real_pace",
            turnCount = 64,
            tablesEnabled = true,
            selectableTranscript = false,
            swipesPerDirection = SWIPES_PER_DIRECTION,
            swipeDurationMs = REAL_PACE_SWIPE_DURATION_MS,
            inputDriver = InputDriver.UIAUTOMATION_REAL_PACE_DRAG,
        )
    }

    private fun runBreakdownScenario(
        scenario: String,
        turnCount: Int,
        tablesEnabled: Boolean,
        selectableTranscript: Boolean = true,
        swipesPerDirection: Int = SWIPES_PER_DIRECTION,
        swipeDurationMs: Long = SWIPE_DURATION_MS,
        inputDriver: InputDriver = InputDriver.COMPOSE_TOUCH_INPUT,
    ) {
        val owner = "perf-scroll-breakdown-$scenario-" + UUID.randomUUID()
        val ownerUuid = UUID.nameUUIDFromBytes(owner.encodeToByteArray())
        val prefs = context.getSharedPreferences(owner, 0)
        val drafts = ComposerDraftStore(prefs)
        val state = ChatState(drafts).apply { logged = true }
        val chat = state.trackSession("synthetic-scroll-breakdown-$scenario", "default")
        state.currentKey = chat.key
        val files = ComposerAttachmentStore(context)
        val intake = AttachmentIntake(state, files) { _, _ -> false }
        val api = Api(context, "https://perf-scroll.example.invalid/".toHttpUrl())
        val sprint = SprintWorkspaceController(context, api, owner, state.appScope, { 0 }, { true })
        val wave = Wave2WorkspaceController(context, api, sprint, owner, state.appScope, { 0 }, { true }, { true }, { 1L })
        val target = SessionActionOwner(sprint, chat, "default", 0, prefs, {}) { true }
        val actions =
            NativeComposerActions(
                target,
                TaskAccess(api, state, BotProfileStore(context, owner, api.nativeGateway, null, state::holdUnauthorizedQueues), sprint),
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
        chat.messages = buildRichHistory(count = turnCount, tablesEnabled = tablesEnabled)
        chat.live = null

        val open = mutableStateOf(true)
        var scrollStateRef: ScrollState? = null
        val transcriptRecompositions = AtomicInteger(0)
        val collector = FrameBreakdownCollector()
        val metricsThread = HandlerThread("HermesFrameMetrics").apply { start() }
        val metricsHandler = Handler(metricsThread.looper)
        val listener =
            Window.OnFrameMetricsAvailableListener { _, frameMetrics, dropCountSinceLastInvocation ->
                collector.record(frameMetrics, dropCountSinceLastInvocation)
            }
        var windowRef: Window? = null
        var testError: Throwable? = null

        try {
            ui.setContent {
                if (open.value) {
                    HermesTheme {
                        BoxWithConstraints(Modifier.fillMaxSize()) {
                            val scrollState = rememberScrollState()
                            SideEffect { scrollStateRef = scrollState }
                            ChatScreen(
                                p = LocalPalette.current,
                                session = chat,
                                hint = null,
                                nativeActions = actions,
                                modifier = Modifier.fillMaxSize(),
                                availableHeight = maxHeight,
                                allowHistory = true,
                                loadScope = rememberCoroutineScope(),
                                loadPage = { _, _ -> null },
                                onSend = { error("Unexpected submit") },
                                onStop = { error("Unexpected stop") },
                                queue = chat.queue,
                                queueActions = queue,
                                attachmentIntake = intake,
                                onSendDroppedPhoto = { _, _ -> false },
                                onBranch = {},
                                onApproval = { _, _, _ -> error("Unexpected approval") },
                                onClarify = { _, _, _ -> error("Unexpected clarify") },
                                onRetry = {},
                                onRetryHistory = {},
                                onTogglePart = { _, _ -> },
                                onSettled = {},
                                toolFullOutputs = rememberToolFullOutputMap(chat.displayHistory, chat.live, emptyMap()),
                                scrollState = scrollState,
                                selectableTranscript = selectableTranscript,
                                debugTranscriptRecompositionCounter = { transcriptRecompositions.incrementAndGet() },
                            )
                        }
                    }
                }
            }
            ui.waitForIdle()
            val transcript = ui.onNodeWithTag("chat-transcript").assertIsDisplayed()

            // Wait until rememberTranscriptRenderSlice expands from INITIAL_TRANSCRIPT_WINDOW (16)
            // all the way to turn 1 so measurement excludes initial window expansion frames.
            ui.waitUntil(timeoutMillis = WINDOW_EXPAND_TIMEOUT_MS) {
                runCatching {
                    ui
                        .onAllNodesWithTag("user-more-1", useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }.getOrDefault(false)
            }
            ui.waitForIdle()
            assertTrue(
                "Expected scrollable $turnCount-turn transcript before swipes",
                awaitCondition(timeoutMs = SCROLL_READY_TIMEOUT_MS, pollMs = 50L) {
                    val max = runOnMain { scrollStateRef?.maxValue ?: 0 }
                    max > 0 && max != Int.MAX_VALUE
                },
            )
            awaitScrollRangeStable { runOnMain { scrollStateRef?.maxValue ?: 0 } }

            val scrollStartPx = runOnMain { scrollStateRef?.value ?: -1 }
            var maxObservedScrollRange = runOnMain { scrollStateRef?.maxValue ?: 0 }
            var minScrollPx = scrollStartPx
            var maxScrollPx = scrollStartPx

            fun sampleScroll(): Int {
                val (current, range) =
                    runOnMain {
                        val s = scrollStateRef
                        (s?.value ?: -1) to (s?.maxValue ?: 0)
                    }
                if (range > maxObservedScrollRange && range != Int.MAX_VALUE) {
                    maxObservedScrollRange = range
                }
                if (current >= 0) {
                    if (minScrollPx < 0 || current < minScrollPx) minScrollPx = current
                    if (current > maxScrollPx) maxScrollPx = current
                }
                return current
            }

            ui.activityRule.scenario.onActivity { activity ->
                val window = activity.window
                window.addOnFrameMetricsAvailableListener(listener, metricsHandler)
                windowRef = window
            }
            collector.reset()
            val recompositionsBefore = transcriptRecompositions.get()
            val gcBefore = readGcRuntimeStats()

            // ChatScreen opens at the bottom (OpeningReply); swipeDown first to scroll up through
            // history, then swipeUp to scroll back down so both legs measure real content travel.
            var windowLocation: IntArray? = null
            var boundsInWindow: Rect? = null
            var swipeCenterX = 0f
            var swipeTopY = 0f
            var swipeBottomY = 0f
            if (inputDriver == InputDriver.UIAUTOMATION_REAL_PACE_DRAG) {
                val nodeBounds = transcript.fetchSemanticsNode().boundsInWindow
                boundsInWindow = nodeBounds
                val loc = IntArray(2)
                val activeWindow = requireNotNull(windowRef) { "Activity window unavailable for $scenario" }
                runOnMain { activeWindow.decorView.getLocationOnScreen(loc) }
                windowLocation = loc
                val left = loc[0] + nodeBounds.left
                val top = loc[1] + nodeBounds.top
                val right = loc[0] + nodeBounds.right
                val bottom = loc[1] + nodeBounds.bottom
                val width = right - left
                val height = bottom - top
                check(width > 0f && height > 0f && width.isFinite() && height.isFinite()) {
                    "Expected positive chat-transcript bounds for $scenario, " +
                        "windowLoc=(${loc[0]}, ${loc[1]}) bounds=$nodeBounds"
                }
                swipeCenterX = (left + right) * 0.5f
                swipeTopY = top + height * 0.18f
                swipeBottomY = top + height * 0.82f
            }

            val totalLegStartWallMs = SystemClock.elapsedRealtime()
            var swipeWallMs = 0L
            val scrollAfterDownPx: Int
            val scrollAfterUpPx: Int
            when (inputDriver) {
                InputDriver.COMPOSE_TOUCH_INPUT -> {
                    repeat(swipesPerDirection) {
                        val dragStartMs = SystemClock.elapsedRealtime()
                        transcript.performTouchInput {
                            swipeDown(
                                startY = top + height * 0.15f,
                                endY = top + height * 0.85f,
                                durationMillis = swipeDurationMs,
                            )
                        }
                        swipeWallMs += (SystemClock.elapsedRealtime() - dragStartMs).coerceAtLeast(0L)
                        ui.waitForIdle()
                        sampleScroll()
                    }
                    scrollAfterDownPx = sampleScroll()

                    repeat(swipesPerDirection) {
                        val dragStartMs = SystemClock.elapsedRealtime()
                        transcript.performTouchInput {
                            swipeUp(
                                startY = top + height * 0.85f,
                                endY = top + height * 0.15f,
                                durationMillis = swipeDurationMs,
                            )
                        }
                        swipeWallMs += (SystemClock.elapsedRealtime() - dragStartMs).coerceAtLeast(0L)
                        ui.waitForIdle()
                        sampleScroll()
                    }
                    scrollAfterUpPx = sampleScroll()
                }
                InputDriver.UIAUTOMATION_REAL_PACE_DRAG -> {
                    repeat(swipesPerDirection) {
                        val dragStartMs = SystemClock.elapsedRealtime()
                        injectRealPaceSwipe(
                            startX = swipeCenterX,
                            startY = swipeTopY,
                            endX = swipeCenterX,
                            endY = swipeBottomY,
                            durationMs = swipeDurationMs,
                            steps = REAL_PACE_SWIPE_STEPS,
                        )
                        swipeWallMs += (SystemClock.elapsedRealtime() - dragStartMs).coerceAtLeast(0L)
                        SystemClock.sleep(REAL_PACE_POST_SWIPE_SETTLE_MS)
                        sampleScroll()
                    }
                    scrollAfterDownPx = sampleScroll()

                    repeat(swipesPerDirection) {
                        val dragStartMs = SystemClock.elapsedRealtime()
                        injectRealPaceSwipe(
                            startX = swipeCenterX,
                            startY = swipeBottomY,
                            endX = swipeCenterX,
                            endY = swipeTopY,
                            durationMs = swipeDurationMs,
                            steps = REAL_PACE_SWIPE_STEPS,
                        )
                        swipeWallMs += (SystemClock.elapsedRealtime() - dragStartMs).coerceAtLeast(0L)
                        SystemClock.sleep(REAL_PACE_POST_SWIPE_SETTLE_MS)
                        sampleScroll()
                    }
                    scrollAfterUpPx = sampleScroll()
                }
            }
            val totalLegWallMs = (SystemClock.elapsedRealtime() - totalLegStartWallMs).coerceAtLeast(0L)

            assertTrue(
                "Expected scrollable $turnCount-turn transcript, maxValue=$maxObservedScrollRange",
                maxObservedScrollRange > 0 && maxObservedScrollRange != Int.MAX_VALUE,
            )
            val scrollSpanPx = (maxScrollPx - minScrollPx).coerceAtLeast(0)
            val scrollUpwardLegPx =
                if (scrollStartPx >= 0 && scrollAfterDownPx >= 0) abs(scrollAfterDownPx - scrollStartPx) else 0
            val scrollDownwardLegPx =
                if (scrollAfterDownPx >= 0 && scrollAfterUpPx >= 0) abs(scrollAfterUpPx - scrollAfterDownPx) else 0
            val scrollDeltaPx = scrollUpwardLegPx + scrollDownwardLegPx
            assertTrue(
                "Expected transcript scroll offset to change (start=$scrollStartPx " +
                    "afterDown=$scrollAfterDownPx afterUp=$scrollAfterUpPx " +
                    "upLeg=$scrollUpwardLegPx downLeg=$scrollDownwardLegPx)",
                scrollDeltaPx > 0,
            )
            if (inputDriver == InputDriver.UIAUTOMATION_REAL_PACE_DRAG) {
                val locLabel = windowLocation?.let { "(${it[0]}, ${it[1]})" } ?: "null"
                assertTrue(
                    "Expected both scroll legs to move for $scenario " +
                        "(start=$scrollStartPx afterDown=$scrollAfterDownPx afterUp=$scrollAfterUpPx " +
                        "upLeg=$scrollUpwardLegPx downLeg=$scrollDownwardLegPx " +
                        "maxValue=$maxObservedScrollRange " +
                        "windowLoc=$locLabel bounds=$boundsInWindow)",
                    scrollUpwardLegPx > 0 && scrollDownwardLegPx > 0,
                )
                val minExpectedSwipeWallMs = swipesPerDirection * 2L * swipeDurationMs * 3L / 4L
                assertTrue(
                    "Expected real-pace swipe wall time >= ${minExpectedSwipeWallMs}ms for $scenario, " +
                        "got ${swipeWallMs}ms (totalLegWallMs=${totalLegWallMs}ms " +
                        "swipesPerDirection=$swipesPerDirection durationMs=$swipeDurationMs)",
                    swipeWallMs >= minExpectedSwipeWallMs,
                )
            }

            awaitCondition(timeoutMs = METRICS_DRAIN_TIMEOUT_MS, pollMs = 50L) {
                collector.hasFrames()
            }
            SystemClock.sleep(METRICS_SETTLE_MS)
            val gcAfter = readGcRuntimeStats()
            val transcriptRecompositionDelta =
                (transcriptRecompositions.get() - recompositionsBefore).coerceAtLeast(0)
            val snapshot = collector.snapshot()

            assertTrue("Expected at least one FrameMetrics sample for $scenario", snapshot.frameCount > 0)
            assertTrue(
                "gpuAvailableCount out of range for $scenario: ${snapshot.gpuAvailableCount}/${snapshot.frameCount}",
                snapshot.gpuAvailableCount in 0..snapshot.frameCount,
            )
            assertTrue(
                "overDeadlineCount out of range for $scenario: ${snapshot.overDeadlineCount}/${snapshot.frameCount}",
                snapshot.overDeadlineCount in 0..snapshot.frameCount,
            )
            for ((phaseName, stats) in snapshot.phases) {
                for ((label, value) in listOf(
                    "p50" to stats.p50,
                    "p90" to stats.p90,
                    "p95" to stats.p95,
                    "max" to stats.max,
                )) {
                    assertTrue(
                        "Expected finite non-negative $phaseName.$label for $scenario, got $value",
                        value.isFinite() && value >= 0.0,
                    )
                }
                assertTrue(
                    "Expected monotonic percentiles for $scenario $phaseName: $stats",
                    stats.p50 <= stats.p90 && stats.p90 <= stats.p95 && stats.p95 <= stats.max,
                )
            }
            val totalStats = requireNotNull(snapshot.phases["total"])
            assertTrue("Expected positive total.max for $scenario, got ${totalStats.max}", totalStats.max > 0.0)

            val gcCountDelta = (gcAfter.gcCount - gcBefore.gcCount).coerceAtLeast(0L)
            val gcTimeMsDelta = (gcAfter.gcTimeMs - gcBefore.gcTimeMs).coerceAtLeast(0L)
            val blockingGcCountDelta = (gcAfter.blockingGcCount - gcBefore.blockingGcCount).coerceAtLeast(0L)
            val blockingGcTimeMsDelta = (gcAfter.blockingGcTimeMs - gcBefore.blockingGcTimeMs).coerceAtLeast(0L)

            val phasesJson = JSONObject()
            for ((phaseName, stats) in snapshot.phases) {
                phasesJson.put(phaseName, stats.toJson())
            }
            val payload =
                JSONObject()
                    .put("scenario", scenario)
                    .put("inputDriver", inputDriver.wireName)
                    .put("turns", turnCount)
                    .put("tablesEnabled", tablesEnabled)
                    .put("selectableTranscript", selectableTranscript)
                    .put("swipesPerDirection", swipesPerDirection)
                    .put("swipeDurationMs", swipeDurationMs)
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
                    .put("gcCountDelta", gcCountDelta)
                    .put("gcTimeMsDelta", gcTimeMsDelta)
                    .put("blockingGcCountDelta", blockingGcCountDelta)
                    .put("blockingGcTimeMsDelta", blockingGcTimeMsDelta)
                    .put("phases", phasesJson)
            emitBreakdown(scenario, payload.toString())
        } catch (failure: Throwable) {
            testError = failure
            throw failure
        } finally {
            val cleanupErrors = mutableListOf<Throwable>()
            val window = windowRef
            if (window != null) {
                runCleanupStep(cleanupErrors, "remove OnFrameMetricsAvailableListener") {
                    runOnMain { window.removeOnFrameMetricsAvailableListener(listener) }
                }
            }
            runCleanupStep(cleanupErrors, "quit metricsThread") {
                metricsThread.quitSafely()
                metricsThread.join(2_000L)
            }
            runCleanupStep(cleanupErrors, "unmount ChatScreen") {
                ui.runOnIdle { open.value = false }
                ui.waitForIdle()
            }
            runCleanupStep(cleanupErrors, "dispose ChatState") {
                state.dispose()
            }
            runCleanupStep(cleanupErrors, "delete scroll breakdown SharedPreferences") {
                context.deleteSharedPreferences(owner)
                for (feature in SCROLL_CLEANUP_FEATURES) {
                    context.deleteSharedPreferences(accountPreferenceName(feature, ownerUuid))
                }
            }
            runCleanupStep(cleanupErrors, "delete scroll breakdown delivery-evidence dir") {
                File(context.filesDir, "delivery-evidence/${phoneTextDigest(owner)}").deleteRecursively()
            }
            finalizeCleanup(testError, cleanupErrors)
        }
    }

    private fun emitBreakdown(
        scenario: String,
        json: String,
    ) {
        Log.i(TAG, json)
        File(context.cacheDir, "scroll_breakdown_$scenario.json").writeText(json + "\n")
        // Code 2 is a non-terminal status frame ignored by scripts/remote_validation/device.py;
        // never use Activity.RESULT_OK (-1) or 0, which device.py treats as test outcomes.
        instrumentation.sendStatus(
            STATUS_STREAM,
            Bundle().apply { putString(TAG, json) },
        )
    }

    private fun buildRichHistory(
        count: Int,
        tablesEnabled: Boolean,
    ): List<ChatMsg> =
        (1L..count.toLong()).map { id ->
            val mine = id % 2L == 1L
            if (mine) {
                ChatMsg(
                    role = "user",
                    parts =
                        listOf(
                            Part.Text("Perf turn $id: review rendering throughput and scroll stability across rich blocks."),
                        ),
                    serverId = id,
                )
            } else {
                val parts =
                    when ((id / 2L).toInt() % 4) {
                        0 ->
                            listOf(
                                Part.Text(
                                    buildString {
                                        append("Turn $id fenced code analysis.\n\n")
                                        append("```kotlin\n")
                                        append("fun frameBudget$id(samples: List<Double>): Double =\n")
                                        append("    samples.sorted().getOrElse(samples.size / 2) { 0.0 }\n")
                                        append("```\n\n")
                                        append("Following paragraph verifies stable block spacing after code.")
                                    },
                                ),
                            )
                        1 ->
                            listOf(
                                Part.Text(
                                    if (tablesEnabled) {
                                        buildString {
                                            append("Turn $id benchmark summary table.\n\n")
                                            append("| Stage | Metric | Status |\n")
                                            append("| --- | ---: | --- |\n")
                                            append("| Layout | ${12 + (id % 7)} ms | ok |\n")
                                            append("| Draw | ${8 + (id % 5)} ms | ok |\n")
                                            append("| Total | ${20 + (id % 11)} ms | ok |\n")
                                        }
                                    } else {
                                        buildString {
                                            append("Turn $id benchmark summary prose.\n\n")
                                            append("Stage Layout reported metric ${12 + (id % 7)} ms with status ok.\n\n")
                                            append("Stage Draw reported metric ${8 + (id % 5)} ms with status ok.\n\n")
                                            append("Stage Total reported metric ${20 + (id % 11)} ms with status ok.")
                                        }
                                    },
                                ),
                            )
                        2 ->
                            listOf(
                                Part.Tool(
                                    callId = "perf-tool-$id",
                                    name = "read_file",
                                    status = "done",
                                    preview = "Read benchmark_notes_$id.md",
                                    result = "row=$id\nstatus=ok\nnotes=synthetic tool output payload for scroll measurement",
                                    durationMs = 15L + (id % 12L),
                                    failed = false,
                                ),
                                Part.Text("Turn $id synthesized findings from the attached tool output without network I/O."),
                            )
                        else ->
                            listOf(
                                Part.Text(
                                    buildString {
                                        append("Turn $id multi-paragraph narrative.\n\n")
                                        append("First paragraph covers viewport sizing, lazy item reuse, and text layout caching.\n\n")
                                        append("Second paragraph confirms **bold emphasis**, `inline_token_$id`, and _italic notes_.\n\n")
                                        append("Third paragraph closes the turn cleanly with predictable wrapping.")
                                    },
                                ),
                            )
                    }
                ChatMsg(
                    role = "assistant",
                    parts = parts,
                    serverId = id,
                )
            }
        }

    private fun injectRealPaceSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
        steps: Int,
    ) {
        require(steps > 0) { "steps must be positive, got $steps" }
        require(durationMs >= 0L) { "durationMs must be non-negative, got $durationMs" }
        val uiAutomation = checkNotNull(instrumentation.uiAutomation) { "UiAutomation is unavailable" }
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, startX, startY, 0)
        val downInjected =
            try {
                down.source = InputDevice.SOURCE_TOUCHSCREEN
                uiAutomation.injectInputEvent(down, false)
            } finally {
                down.recycle()
            }
        check(downInjected) {
            "uiAutomation.injectInputEvent(ACTION_DOWN) returned false at ($startX, $startY)"
        }
        for (step in 1..steps) {
            val targetUptimeMs = downTime + (durationMs * step) / steps
            val remainingMs = targetUptimeMs - SystemClock.uptimeMillis()
            if (remainingMs > 0L) {
                SystemClock.sleep(remainingMs)
            }
            val fraction = step.toFloat() / steps.toFloat()
            val mx = startX + (endX - startX) * fraction
            val my = startY + (endY - startY) * fraction
            val moveTime = SystemClock.uptimeMillis()
            val move = MotionEvent.obtain(downTime, moveTime, MotionEvent.ACTION_MOVE, mx, my, 0)
            val moveInjected =
                try {
                    move.source = InputDevice.SOURCE_TOUCHSCREEN
                    uiAutomation.injectInputEvent(move, false)
                } finally {
                    move.recycle()
                }
            if (!moveInjected) {
                Log.w(TAG, "uiAutomation.injectInputEvent(ACTION_MOVE) returned false at step $step/$steps ($mx, $my)")
            }
        }
        val endTargetUptimeMs = downTime + durationMs
        val remainingBeforeUpMs = endTargetUptimeMs - SystemClock.uptimeMillis()
        if (remainingBeforeUpMs > 0L) {
            SystemClock.sleep(remainingBeforeUpMs)
        }
        val upTime = SystemClock.uptimeMillis()
        val up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, endX, endY, 0)
        val upInjected =
            try {
                up.source = InputDevice.SOURCE_TOUCHSCREEN
                uiAutomation.injectInputEvent(up, false)
            } finally {
                up.recycle()
            }
        check(upInjected) {
            "uiAutomation.injectInputEvent(ACTION_UP) returned false at ($endX, $endY)"
        }
    }

    private fun awaitScrollRangeStable(readMax: () -> Int) {
        var previous = readMax()
        val deadline = SystemClock.elapsedRealtime() + SCROLL_STABLE_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            ui.waitForIdle()
            SystemClock.sleep(80L)
            val current = readMax()
            if (current > 0 && current != Int.MAX_VALUE && current == previous) {
                return
            }
            previous = current
        }
    }

    private fun readGcRuntimeStats(): GcRuntimeStats =
        GcRuntimeStats(
            gcCount = Debug.getRuntimeStat("art.gc.gc-count").orEmpty().toLongOrNull() ?: 0L,
            gcTimeMs = Debug.getRuntimeStat("art.gc.gc-time").orEmpty().toLongOrNull() ?: 0L,
            blockingGcCount = Debug.getRuntimeStat("art.gc.blocking-gc-count").orEmpty().toLongOrNull() ?: 0L,
            blockingGcTimeMs = Debug.getRuntimeStat("art.gc.blocking-gc-time").orEmpty().toLongOrNull() ?: 0L,
        )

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

    private fun runCleanupStep(
        errors: MutableList<Throwable>,
        label: String,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (failure: Throwable) {
            Log.w(TAG, "Cleanup step failed: $label", failure)
            errors += failure
        }
    }

    private fun finalizeCleanup(
        testError: Throwable?,
        cleanupErrors: List<Throwable>,
    ) {
        if (testError != null) {
            cleanupErrors.forEach(testError::addSuppressed)
            return
        }
        if (cleanupErrors.isNotEmpty()) {
            val first = cleanupErrors.first()
            cleanupErrors.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    private enum class InputDriver(
        val wireName: String,
    ) {
        COMPOSE_TOUCH_INPUT("compose_performTouchInput"),
        UIAUTOMATION_REAL_PACE_DRAG("uiautomation_real_pace_drag"),
    }

    private class LongSeries(
        initialCapacity: Int = 256,
    ) {
        private var values = LongArray(initialCapacity)
        var size: Int = 0
            private set

        fun add(value: Long) {
            if (size == values.size) {
                values = values.copyOf(values.size * 2)
            }
            values[size++] = value
        }

        fun clear() {
            size = 0
        }

        fun sortedMs(): List<Double> {
            if (size == 0) return emptyList()
            val copy = values.copyOf(size)
            copy.sort()
            return List(size) { index -> copy[index] / NS_PER_MS }
        }
    }

    private class FrameBreakdownCollector {
        private val lock = Any()
        private val total = LongSeries()
        private val inputHandling = LongSeries()
        private val animation = LongSeries()
        private val layoutMeasure = LongSeries()
        private val draw = LongSeries()
        private val sync = LongSeries()
        private val commandIssue = LongSeries()
        private val swapBuffers = LongSeries()
        private val unknownDelay = LongSeries()
        private val gpuDuration = LongSeries()
        private var overDeadlineCount = 0
        private var deadlineMissingCount = 0
        private var callbackDroppedFrames = 0

        fun record(
            frameMetrics: FrameMetrics,
            dropCountSinceLastInvocation: Int,
        ) {
            val totalNs = frameMetrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val deadlineNs = frameMetrics.getMetric(FrameMetrics.DEADLINE)
            val inputHandlingNs = frameMetrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION)
            val animationNs = frameMetrics.getMetric(FrameMetrics.ANIMATION_DURATION)
            val layoutMeasureNs = frameMetrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)
            val drawNs = frameMetrics.getMetric(FrameMetrics.DRAW_DURATION)
            val syncNs = frameMetrics.getMetric(FrameMetrics.SYNC_DURATION)
            val commandIssueNs = frameMetrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION)
            val swapBuffersNs = frameMetrics.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION)
            val unknownDelayNs = frameMetrics.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION)
            val gpuDurationNs = frameMetrics.getMetric(FrameMetrics.GPU_DURATION)
            val dropped = dropCountSinceLastInvocation.coerceAtLeast(0)
            synchronized(lock) {
                callbackDroppedFrames += dropped
                if (totalNs >= 0L) {
                    val totalMs = totalNs / NS_PER_MS
                    if (totalMs.isFinite()) {
                        total.add(totalNs)
                        if (deadlineNs > 0L) {
                            if (totalNs > deadlineNs) overDeadlineCount++
                        } else {
                            deadlineMissingCount++
                            if (totalMs > FALLBACK_DEADLINE_MS) overDeadlineCount++
                        }
                        if (inputHandlingNs >= 0L) inputHandling.add(inputHandlingNs)
                        if (animationNs >= 0L) animation.add(animationNs)
                        if (layoutMeasureNs >= 0L) layoutMeasure.add(layoutMeasureNs)
                        if (drawNs >= 0L) draw.add(drawNs)
                        if (syncNs >= 0L) sync.add(syncNs)
                        if (commandIssueNs >= 0L) commandIssue.add(commandIssueNs)
                        if (swapBuffersNs >= 0L) swapBuffers.add(swapBuffersNs)
                        if (unknownDelayNs >= 0L) unknownDelay.add(unknownDelayNs)
                        if (gpuDurationNs >= 0L) gpuDuration.add(gpuDurationNs)
                    }
                }
            }
        }

        fun reset() {
            synchronized(lock) {
                total.clear()
                inputHandling.clear()
                animation.clear()
                layoutMeasure.clear()
                draw.clear()
                sync.clear()
                commandIssue.clear()
                swapBuffers.clear()
                unknownDelay.clear()
                gpuDuration.clear()
                overDeadlineCount = 0
                deadlineMissingCount = 0
                callbackDroppedFrames = 0
            }
        }

        fun hasFrames(): Boolean = synchronized(lock) { total.size > 0 }

        fun snapshot(): BreakdownSnapshot =
            synchronized(lock) {
                val phases = linkedMapOf<String, PhaseStats>()
                phases["total"] = statsOf(total.sortedMs())
                phases["inputHandling"] = statsOf(inputHandling.sortedMs())
                phases["animation"] = statsOf(animation.sortedMs())
                phases["layoutMeasure"] = statsOf(layoutMeasure.sortedMs())
                phases["draw"] = statsOf(draw.sortedMs())
                phases["sync"] = statsOf(sync.sortedMs())
                phases["commandIssue"] = statsOf(commandIssue.sortedMs())
                phases["swapBuffers"] = statsOf(swapBuffers.sortedMs())
                phases["unknownDelay"] = statsOf(unknownDelay.sortedMs())
                phases["gpuDuration"] = statsOf(gpuDuration.sortedMs())
                BreakdownSnapshot(
                    frameCount = total.size,
                    gpuAvailableCount = gpuDuration.size,
                    overDeadlineCount = overDeadlineCount,
                    deadlineMissingCount = deadlineMissingCount,
                    callbackDroppedFrames = callbackDroppedFrames,
                    phases = phases,
                )
            }
    }

    private data class GcRuntimeStats(
        val gcCount: Long,
        val gcTimeMs: Long,
        val blockingGcCount: Long,
        val blockingGcTimeMs: Long,
    )

    private data class PhaseStats(
        val p50: Double,
        val p90: Double,
        val p95: Double,
        val max: Double,
    ) {
        fun toJson(): JSONObject =
            JSONObject()
                .put("p50", roundMs(p50))
                .put("p90", roundMs(p90))
                .put("p95", roundMs(p95))
                .put("max", roundMs(max))
    }

    private data class BreakdownSnapshot(
        val frameCount: Int,
        val gpuAvailableCount: Int,
        val overDeadlineCount: Int,
        val deadlineMissingCount: Int,
        val callbackDroppedFrames: Int,
        val phases: Map<String, PhaseStats>,
    )

    companion object {
        private const val TAG = "HermesScrollBreakdown"
        private const val STATUS_STREAM = 2
        private const val NS_PER_MS = 1_000_000.0
        private const val FALLBACK_DEADLINE_MS = 16.67
        private const val SWIPES_PER_DIRECTION = 4
        private const val SWIPE_DURATION_MS = 180L
        private const val SUSTAINED_SWIPES_PER_DIRECTION = 8
        private const val SUSTAINED_SWIPE_DURATION_MS = 500L
        private const val REAL_PACE_SWIPE_DURATION_MS = 500L
        private const val REAL_PACE_SWIPE_STEPS = 50
        private const val REAL_PACE_POST_SWIPE_SETTLE_MS = 150L
        private const val WINDOW_EXPAND_TIMEOUT_MS = 15_000L
        private const val SCROLL_READY_TIMEOUT_MS = 5_000L
        private const val SCROLL_STABLE_TIMEOUT_MS = 1_500L
        private const val METRICS_DRAIN_TIMEOUT_MS = 2_000L
        private const val METRICS_SETTLE_MS = 150L

        private val SCROLL_CLEANUP_FEATURES =
            listOf(
                "routineReplyDrafts",
                "subagentScrollAnchors",
                "deniedPhysicalSessions",
                "sessionDirectoryAccess",
                "delivery_versions",
                "library_reports",
            )

        private fun statsOf(sorted: List<Double>): PhaseStats =
            if (sorted.isEmpty()) {
                PhaseStats(0.0, 0.0, 0.0, 0.0)
            } else {
                PhaseStats(
                    p50 = percentile(sorted, 50.0),
                    p90 = percentile(sorted, 90.0),
                    p95 = percentile(sorted, 95.0),
                    max = sorted.last(),
                )
            }

        private fun percentile(
            sorted: List<Double>,
            pct: Double,
        ): Double {
            if (sorted.isEmpty()) return 0.0
            val index = (ceil((pct / 100.0) * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
            return sorted[index]
        }

        private fun roundMs(value: Double): Double = round(value * 100.0) / 100.0
    }
}
