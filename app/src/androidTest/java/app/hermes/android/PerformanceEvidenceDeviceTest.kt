package app.hermes.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.round

/**
 * Android 14 (API 34+) performance-evidence suite capturing real runtime metrics beyond
 * first-frame `am start -W -S` `TotalTime`:
 * 1. Offline cold-start launch to an interactive, text-accepting composer.
 * 2. 64-turn rich history scroll frame timings (`FrameMetrics` + `dumpsys gfxinfo framestats`).
 * 3. Synthetic PNG + UTF-8 document import, composer preview decode, and transcript tile render.
 *
 * Emits structured JSON via `Log.i("PerfEvidenceDeviceTest", ...)` without hard-coded
 * millisecond pass/fail ceilings that flake under software-rendered emulators.
 */
@RunWith(AndroidJUnit4::class)
class PerformanceEvidenceDeviceTest {
    @get:Rule
    val ui = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext

    private fun <T> runOnMain(block: () -> T): T {
        val task = FutureTask<T> { block() }
        instrumentation.runOnMainSync(task)
        return task.get()
    }

    private fun execShell(command: String): String {
        val fd = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
            input.readBytes().toString(Charsets.UTF_8)
        }
    }

    private fun buildRichHistory(count: Int = 64): List<ChatMsg> =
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
                                    buildString {
                                        append("Turn $id benchmark summary table.\n\n")
                                        append("| Stage | Metric | Status |\n")
                                        append("| --- | ---: | --- |\n")
                                        append("| Layout | ${12 + (id % 7)} ms | ok |\n")
                                        append("| Draw | ${8 + (id % 5)} ms | ok |\n")
                                        append("| Total | ${20 + (id % 11)} ms | ok |\n")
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

    private fun percentile(
        sorted: List<Double>,
        pct: Double,
    ): Double {
        if (sorted.isEmpty()) return 0.0
        val index = (ceil((pct / 100.0) * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[index]
    }

    private fun roundMs(value: Double): Double = round(value * 100.0) / 100.0

    private fun parseGfxinfoSummary(output: String): Pair<Int, Int> {
        val totalFrames =
            Regex("""Total frames rendered:\s*(\d+)""")
                .find(output)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
                ?: -1
        var insideProfile = false
        var rows = 0
        for (rawLine in output.lineSequence()) {
            val line = rawLine.trim()
            if (line == "---PROFILEDATA---") {
                insideProfile = !insideProfile
                continue
            }
            if (!insideProfile || line.isEmpty() || line.startsWith("Flags,")) continue
            if (line.first().isDigit()) rows++
        }
        return totalFrames to rows
    }

    private fun createSyntheticPngBytes(
        width: Int = 1280,
        height: Int = 960,
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val paint =
                Paint().apply {
                    shader =
                        LinearGradient(
                            0f,
                            0f,
                            width.toFloat(),
                            height.toFloat(),
                            intArrayOf(
                                Color.rgb(24, 92, 168),
                                Color.rgb(58, 166, 152),
                                Color.rgb(232, 194, 86),
                            ),
                            null,
                            Shader.TileMode.CLAMP,
                        )
                }
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            val out = ByteArrayOutputStream()
            assertTrue("PNG compression failed", bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            return out.toByteArray()
        } finally {
            bitmap.recycle()
        }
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

    @Test
    fun coldStartToUsableComposerLatencyIsMeasured() {
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val origin = "https://perf-$suffix.example.invalid/".toHttpUrl()
        val server = DashboardServer(origin)
        val identity = NativeAccountIdentity("perf-user-$suffix", "local")
        val storage = AccountStorageScope.forAccount(origin, identity)
        val cache = BotProfileCache(context, storage.key)
        val search = LocalSessionSearch(context, storage.searchDatabaseName)
        val serverPrefs = context.getSharedPreferences("dashboard_servers", Context.MODE_PRIVATE)
        val introPrefs = context.getSharedPreferences(ProjectIntroduction.PREFS_NAME, Context.MODE_PRIVATE)
        val credentialStore = KeystoreNativeCredentialStore(context, origin.toString())
        val serverStore = DashboardServerStore(context)
        val instanceField = DashboardSessions::class.java.getDeclaredField("instance").apply { isAccessible = true }

        val prevServers = serverPrefs.getString("servers", null)
        val prevActive = serverPrefs.getString("active", null)
        val prevConfirmedHttp = serverPrefs.getString("confirmed_http", null)
        val hasPrevContinued = introPrefs.contains(ProjectIntroduction.KEY_CONTINUED)
        val prevContinued = introPrefs.getBoolean(ProjectIntroduction.KEY_CONTINUED, false)
        val savedDashboardInstance =
            synchronized(DashboardSessions.Companion) {
                instanceField.get(null).also { instanceField.set(null, null) }
            }

        var launchedHost: MainActivity? = null
        try {
            introPrefs
                .edit()
                .putBoolean(ProjectIntroduction.KEY_CONTINUED, true)
                .commit()
            storage
                .chatPreferences(context)
                .edit()
                .putBoolean("dashboard_defer_legacy_claim", true)
                .commit()
            cache.saveDirectory(NativeProfileDirectory("default", listOf("default")))
            val previewKey = profileSessionKey("default", "sess-perf-$suffix")
            runBlocking {
                val read = search.beginHistoryRead(previewKey, 0)
                search.recordHistory(
                    storedSessionId = previewKey,
                    messages = listOf(SessionMessage("assistant", "cached-offline-reply", serverId = 1L)),
                    latestPageHasMore = false,
                    read = read,
                )
            }
            credentialStore.write(
                NativeCredentials(
                    accessToken = "tok_perf_access",
                    refreshToken = "tok_perf_refresh",
                    expiresAtSeconds = (System.currentTimeMillis() / 1000L) + 86_400L,
                    userId = identity.userId,
                    provider = identity.provider,
                    loginId = "login-$suffix",
                ),
            )
            serverStore.select(server)

            val launchIntent =
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val startNs = SystemClock.elapsedRealtimeNanos()
            val host = instrumentation.startActivitySync(launchIntent) as MainActivity
            launchedHost = host

            var sawCachedPreview = false
            val composerReady =
                awaitCondition(timeoutMs = 30_000L, pollMs = 20L) {
                    val hasCached =
                        runCatching {
                            ui.onAllNodesWithTag("local-cached-draft").fetchSemanticsNodes().isNotEmpty()
                        }.getOrDefault(false)
                    if (hasCached) sawCachedPreview = true

                    val focused = runOnMain { host.hasWindowFocus() }
                    val composerFound =
                        runCatching {
                            ui.onAllNodesWithTag("composer-text").fetchSemanticsNodes().isNotEmpty()
                        }.getOrDefault(false)
                    focused && composerFound
                }
            assertTrue(
                "Timed out waiting for usable composer-text (sawCachedPreview=$sawCachedPreview)",
                composerReady,
            )

            val composer = ui.onNodeWithTag("composer-text")
            composer.assertIsDisplayed().assertIsEnabled()
            composer.performTextInput("perf-probe")
            val usableNs = SystemClock.elapsedRealtimeNanos()
            composer.assertTextContains("perf-probe", substring = true)

            val usableMs = (usableNs - startNs) / 1_000_000.0
            assertTrue("Expected finite positive usable_ms, got $usableMs", usableMs.isFinite() && usableMs > 0.0)
            val payload =
                JSONObject()
                    .put("metric", "cold_start_to_usable_composer")
                    .put("usable_ms", roundMs(usableMs))
                    .put("saw_cached_preview", sawCachedPreview)
            Log.i(TAG, payload.toString())
        } finally {
            val createdInstance =
                synchronized(DashboardSessions.Companion) {
                    instanceField.get(null) as? DashboardSessions
                }
            val host = launchedHost
            if (host != null) {
                runOnMain { if (!host.isFinishing) host.finish() }
                instrumentation.waitForIdleSync()
                awaitCondition(timeoutMs = 3_000L, pollMs = 25L) { runOnMain { host.isDestroyed } }
            }
            createdInstance?.chooseAnother()
            synchronized(DashboardSessions.Companion) {
                instanceField.set(null, savedDashboardInstance)
            }
            credentialStore.write(null)
            serverStore.remove(server)
            serverPrefs
                .edit()
                .apply {
                    if (prevServers != null) putString("servers", prevServers) else remove("servers")
                    if (prevActive != null) putString("active", prevActive) else remove("active")
                    if (prevConfirmedHttp != null) {
                        putString("confirmed_http", prevConfirmedHttp)
                    } else {
                        remove("confirmed_http")
                    }
                }.commit()
            introPrefs
                .edit()
                .apply {
                    if (hasPrevContinued) {
                        putBoolean(ProjectIntroduction.KEY_CONTINUED, prevContinued)
                    } else {
                        remove(ProjectIntroduction.KEY_CONTINUED)
                    }
                }.commit()
            storage
                .chatPreferences(context)
                .edit()
                .clear()
                .commit()
            cache.forgetDirectory(denied = false)
            cache.clear()
            context.deleteDatabase("${storage.searchDatabaseName}.${search.databaseOwner}.db")
            context.deleteDatabase(storage.searchDatabaseName)
            context
                .getSharedPreferences(storage.searchDatabaseName, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
        }
    }

    @Test
    fun longHistoryScrollFrameMetricsAndGfxinfo() {
        val owner = "perf-scroll-" + UUID.randomUUID()
        val prefs = context.getSharedPreferences(owner, 0)
        val drafts = ComposerDraftStore(prefs)
        val state = ChatState(drafts).apply { logged = true }
        val chat = state.trackSession("synthetic-perf-scroll", "default")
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
        val turnCount = 64
        chat.noMore = true
        chat.messages = buildRichHistory(turnCount)
        chat.live = null

        val open = mutableStateOf(true)
        val frameDurationsMs = mutableListOf<Double>()
        val metricsThread = HandlerThread("PerfEvidenceFrameMetrics").apply { start() }
        val metricsHandler = Handler(metricsThread.looper)
        val listener =
            Window.OnFrameMetricsAvailableListener { _, frameMetrics, _ ->
                val totalNs = frameMetrics.getMetric(FrameMetrics.TOTAL_DURATION)
                if (totalNs >= 0L) {
                    val ms = totalNs / 1_000_000.0
                    if (ms.isFinite()) {
                        synchronized(frameDurationsMs) { frameDurationsMs += ms }
                    }
                }
            }
        var windowRef: Window? = null

        try {
            ui.setContent {
                if (open.value) {
                    HermesTheme {
                        BoxWithConstraints(Modifier.fillMaxSize()) {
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
                            )
                        }
                    }
                }
            }
            ui.waitForIdle()
            val transcript = ui.onNodeWithTag("chat-transcript").assertIsDisplayed()

            execShell("dumpsys gfxinfo ${context.packageName} reset")
            ui.activityRule.scenario.onActivity { activity ->
                windowRef = activity.window
                activity.window.addOnFrameMetricsAvailableListener(listener, metricsHandler)
            }
            synchronized(frameDurationsMs) { frameDurationsMs.clear() }

            repeat(4) {
                transcript.performTouchInput {
                    swipeDown(
                        startY = top + height * 0.15f,
                        endY = top + height * 0.85f,
                        durationMillis = 180L,
                    )
                }
                ui.waitForIdle()
            }
            repeat(4) {
                transcript.performTouchInput {
                    swipeUp(
                        startY = top + height * 0.85f,
                        endY = top + height * 0.15f,
                        durationMillis = 180L,
                    )
                }
                ui.waitForIdle()
            }

            awaitCondition(timeoutMs = 2_000L, pollMs = 50L) {
                synchronized(frameDurationsMs) { frameDurationsMs.isNotEmpty() }
            }
            SystemClock.sleep(150L)

            val samples = synchronized(frameDurationsMs) { frameDurationsMs.sorted() }
            assertTrue("Expected at least one FrameMetrics sample during scroll", samples.isNotEmpty())
            val frameCount = samples.size
            val jankCount = samples.count { it > 16.67 }
            val jankPct = (jankCount.toDouble() / frameCount.toDouble()) * 100.0
            val p50Ms = percentile(samples, 50.0)
            val p90Ms = percentile(samples, 90.0)
            val p95Ms = percentile(samples, 95.0)
            val maxMs = samples.last()
            assertTrue("Expected finite positive max frame time, got $maxMs", maxMs.isFinite() && maxMs > 0.0)

            val gfxOutput = execShell("dumpsys gfxinfo ${context.packageName} framestats")
            val (gfxTotalFrames, gfxFramestatsRows) = parseGfxinfoSummary(gfxOutput)

            val payload =
                JSONObject()
                    .put("metric", "long_history_scroll")
                    .put("turns", turnCount)
                    .put("frame_count", frameCount)
                    .put("jank_count", jankCount)
                    .put("jank_pct", roundMs(jankPct))
                    .put("p50_ms", roundMs(p50Ms))
                    .put("p90_ms", roundMs(p90Ms))
                    .put("p95_ms", roundMs(p95Ms))
                    .put("max_ms", roundMs(maxMs))
                    .put("gfxinfo_total_frames", gfxTotalFrames)
                    .put("gfxinfo_framestats_rows", gfxFramestatsRows)
            Log.i(TAG, payload.toString())
        } finally {
            windowRef?.let { window ->
                runOnMain { window.removeOnFrameMetricsAvailableListener(listener) }
            }
            metricsThread.quitSafely()
            metricsThread.join(2_000L)
            ui.runOnIdle { open.value = false }
            ui.waitForIdle()
            state.dispose()
            context.deleteSharedPreferences(owner)
        }
    }

    @Test
    fun attachmentLoadTimingIntoComposerAndTranscript() {
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val pngFile = File(context.cacheDir, "perf-photo-$suffix.png")
        val docFile = File(context.cacheDir, "perf-notes-$suffix.txt")
        val store = ComposerAttachmentStore(context)
        var importedPhoto: ComposerAttachment? = null
        var importedDoc: ComposerAttachment? = null

        try {
            val pngBytes = createSyntheticPngBytes(width = 1280, height = 960)
            val docBytes = "Synthetic performance attachment document ($suffix)\nLine 2: UTF-8 payload.\n".toByteArray(Charsets.UTF_8)
            pngFile.writeBytes(pngBytes)
            docFile.writeBytes(docBytes)

            val pngReadBytes = pngFile.readBytes()
            val pngStartNs = SystemClock.elapsedRealtimeNanos()
            val photo =
                store.importFile(
                    originalName = pngFile.name,
                    mime = "image/png",
                    size = pngReadBytes.size.toLong(),
                    bytes = pngReadBytes,
                    source = "perf-synthetic:${pngFile.name}",
                )
            val pngImportMs = (SystemClock.elapsedRealtimeNanos() - pngStartNs) / 1_000_000.0
            importedPhoto = photo
            assertTrue("Imported PNG blob missing", store.hasFile(photo))
            assertTrue("Imported PNG should classify as image", photo.isImage)

            val docReadBytes = docFile.readBytes()
            val docStartNs = SystemClock.elapsedRealtimeNanos()
            val doc =
                store.importFile(
                    originalName = docFile.name,
                    mime = "text/plain",
                    size = docReadBytes.size.toLong(),
                    bytes = docReadBytes,
                    source = "perf-synthetic:${docFile.name}",
                )
            val docImportMs = (SystemClock.elapsedRealtimeNanos() - docStartNs) / 1_000_000.0
            importedDoc = doc
            assertTrue("Imported document blob missing", store.hasFile(doc))
            assertFalse("Imported document must not classify as image", doc.isImage)

            val photoUri = store.previewUri(photo)
            val stage = mutableStateOf(0)
            val composerReadyNs = AtomicLong(0L)
            val composerBitmap = AtomicReference<ImageBitmap?>(null)
            val composerStartNs = SystemClock.elapsedRealtimeNanos()
            ui.setContent {
                HermesTheme {
                    if (stage.value == 0) {
                        ComposerPicture(
                            uri = photoUri,
                            limit = 256,
                            p = LocalPalette.current,
                            modifier = Modifier.size(72.dp),
                            scale = ContentScale.Crop,
                            name = photo.name,
                            onReady = { bmp ->
                                if (bmp.width > 0 &&
                                    bmp.height > 0 &&
                                    composerReadyNs.compareAndSet(0L, SystemClock.elapsedRealtimeNanos())
                                ) {
                                    composerBitmap.set(bmp)
                                }
                            },
                        )
                    } else {
                        Box(Modifier.fillMaxSize().padding(16.dp)) {
                            UserMessagePhotoGrid(
                                p = LocalPalette.current,
                                attachments =
                                    listOf(
                                        UserBubbleAttachment(
                                            id = photo.id,
                                            name = photo.name,
                                            isImage = true,
                                            localUri = photoUri,
                                        ),
                                        UserBubbleAttachment(
                                            id = doc.id,
                                            name = doc.name,
                                            isImage = false,
                                            localUri = null,
                                        ),
                                    ),
                            )
                        }
                    }
                }
            }
            ui.waitUntil(15_000L) { composerReadyNs.get() > 0L }
            val readyBitmap = requireNotNull(composerBitmap.get()) { "Expected decoded ComposerPicture bitmap" }
            assertTrue("Expected positive bitmap dimensions", readyBitmap.width > 0 && readyBitmap.height > 0)
            val composerPreviewMs = (composerReadyNs.get() - composerStartNs) / 1_000_000.0

            val transcriptStartNs = SystemClock.elapsedRealtimeNanos()
            ui.runOnIdle { stage.value = 1 }
            val imageTileMatcher = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Image)
            ui.waitUntil(15_000L) {
                runCatching {
                    val node = ui.onNode(imageTileMatcher, useUnmergedTree = false)
                    val bounds = node.fetchSemanticsNode().boundsInRoot
                    // Initial placeholder is 1:1; 1280x960 decoded bitmap shifts ratio to ~1.33:1.
                    bounds.width > 0f && bounds.height > 0f && bounds.width > bounds.height * 1.15f
                }.getOrDefault(false)
            }
            val transcriptTileMs = (SystemClock.elapsedRealtimeNanos() - transcriptStartNs) / 1_000_000.0
            ui.onNode(imageTileMatcher).assertIsDisplayed()
            ui.onNodeWithText(doc.name).assertIsDisplayed()

            for ((label, value) in listOf(
                "png_import_ms" to pngImportMs,
                "doc_import_ms" to docImportMs,
                "composer_preview_ms" to composerPreviewMs,
                "transcript_tile_ms" to transcriptTileMs,
            )) {
                assertTrue("Expected finite positive $label, got $value", value.isFinite() && value > 0.0)
            }

            val payload =
                JSONObject()
                    .put("metric", "attachment_load_timing")
                    .put("png_import_ms", roundMs(pngImportMs))
                    .put("doc_import_ms", roundMs(docImportMs))
                    .put("composer_preview_ms", roundMs(composerPreviewMs))
                    .put("transcript_tile_ms", roundMs(transcriptTileMs))
                    .put("png_bytes", pngReadBytes.size)
                    .put("doc_bytes", docReadBytes.size)
                    .put("composer_bitmap_px", "${readyBitmap.width}x${readyBitmap.height}")
            Log.i(TAG, payload.toString())
        } finally {
            importedPhoto?.let(store::discard)
            importedDoc?.let(store::discard)
            pngFile.delete()
            docFile.delete()
        }
    }

    companion object {
        private const val TAG = "PerfEvidenceDeviceTest"
    }
}
