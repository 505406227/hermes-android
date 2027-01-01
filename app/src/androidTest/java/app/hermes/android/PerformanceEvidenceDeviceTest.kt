package app.hermes.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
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
 * Android 14 (API 34+) performance-evidence suite capturing runtime metrics beyond
 * `am start -W -S` first-frame `TotalTime`:
 * 1. In-process `MainActivity` launch from an offline seeded `.invalid` HTTPS account to an
 *    interactive, text-accepting composer (not OS process cold start, not live gateway readiness,
 *    and not the local `PhoneGatewaySheet` `local-cached-draft` preview path).
 * 2. 64-turn rich history scroll timings (`FrameMetrics.TOTAL_DURATION` vs `FrameMetrics.DEADLINE`,
 *    `dropCountSinceLastInvocation`, verified scroll offset delta, and `dumpsys gfxinfo framestats`).
 * 3. Synthetic PNG + UTF-8 document import, composer preview decode, and transcript tile render.
 *
 * Emits structured JSON via `Log.i("PerfEvidenceDeviceTest", ...)` without hard-coded
 * millisecond pass/fail ceilings that flake under software-rendered emulators.
 *
 * Note: Test 1 drives `MainActivity` via `UiAutomation` `AccessibilityNodeInfo` so it never invokes
 * `ComposeTestRule.waitForIdle()` against `MainActivity`'s live offline coroutines or animations.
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

    private inline fun assertTrueLazy(
        condition: Boolean,
        message: () -> String,
    ) {
        if (!condition) throw AssertionError(message())
    }

    private data class WorkspaceSnapshot(
        val hasAccount: Boolean,
        val accountMatches: Boolean,
        val phoneSheet: Boolean,
        val hasLegacyOffer: Boolean,
        val hasDashboardError: Boolean,
        val workspaceReady: Boolean,
        val workspaceLogged: Boolean,
        val workspaceRestoring: Boolean,
        val draftInput: String?,
        val draftEditor: String?,
    ) {
        val isReadyForSyntheticChat: Boolean
            get() =
                accountMatches &&
                    !phoneSheet &&
                    !hasLegacyOffer &&
                    workspaceReady &&
                    workspaceLogged &&
                    !workspaceRestoring

        val draftLen: Int?
            get() = draftEditor?.length ?: draftInput?.length

        fun draftContains(probe: String): Boolean =
            isReadyForSyntheticChat &&
                draftInput?.contains(probe) == true &&
                draftEditor?.contains(probe) == true
    }

    /** Must be invoked on the main thread (mirrors `ComposerHostDeviceTest`). */
    private fun readWorkspaceSnapshot(
        host: MainActivity,
        expectedStorageKey: String,
        expectedOrigin: HttpUrl,
        expectedUserId: String,
    ): WorkspaceSnapshot {
        val dashboard = host.dashboard
        val dashboardAccount = dashboard.account
        val hasAccount = dashboardAccount != null
        val accountMatches =
            dashboardAccount != null &&
                dashboardAccount.storage.key == expectedStorageKey &&
                dashboardAccount.api.origin == expectedOrigin &&
                dashboardAccount.api.userId == expectedUserId &&
                dashboardAccount.reminderOwner.userId == expectedUserId
        val workspace =
            MainActivity::class.java
                .getDeclaredField("workspace")
                .apply { isAccessible = true }
                .get(host)
        val workspaceAccount =
            workspace?.let {
                it.javaClass
                    .getDeclaredField("account")
                    .apply { isAccessible = true }
                    .get(it) as? DashboardAccount
            }
        val state =
            workspace?.let {
                it.javaClass
                    .getDeclaredField("state")
                    .apply { isAccessible = true }
                    .get(it) as? ChatState
            }
        val workspaceReady =
            workspaceAccount != null &&
                workspaceAccount === dashboardAccount &&
                workspaceAccount.storage.key == expectedStorageKey &&
                state != null
        val currentSession = if (workspaceReady) state.current else null
        return WorkspaceSnapshot(
            hasAccount = hasAccount,
            accountMatches = accountMatches,
            phoneSheet = dashboard.phoneSheet,
            hasLegacyOffer = dashboard.legacyOffer != null,
            hasDashboardError = dashboard.error != null,
            workspaceReady = workspaceReady,
            workspaceLogged = state?.logged == true,
            workspaceRestoring = state?.restoring == true,
            draftInput = currentSession?.input,
            draftEditor = currentSession?.composerEditor?.text?.toString(),
        )
    }

    private fun isSyntheticChatWorkspaceReady(
        host: MainActivity,
        expectedStorageKey: String,
        expectedOrigin: HttpUrl,
        expectedUserId: String,
    ): Boolean =
        runCatching {
            readWorkspaceSnapshot(host, expectedStorageKey, expectedOrigin, expectedUserId).isReadyForSyntheticChat
        }.getOrDefault(false)

    private fun syntheticSessionDraftContains(
        host: MainActivity,
        expectedStorageKey: String,
        expectedOrigin: HttpUrl,
        expectedUserId: String,
        probe: String,
    ): Boolean =
        runCatching {
            readWorkspaceSnapshot(host, expectedStorageKey, expectedOrigin, expectedUserId).draftContains(probe)
        }.getOrDefault(false)

    private fun findVisibleEditableComposer(): AccessibilityNodeInfo? {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != context.packageName) return null
        val editors = mutableListOf<AccessibilityNodeInfo>()
        val visited = mutableSetOf<AccessibilityNodeInfo>()

        fun collect(
            node: AccessibilityNodeInfo,
            depth: Int,
        ) {
            if (depth > MAX_A11Y_DEPTH || visited.size >= MAX_A11Y_NODES || !visited.add(node)) return
            if (node.isEditable && node.isVisibleToUser && node.isEnabled && !node.isPassword) editors += node
            for (index in 0 until node.childCount) node.getChild(index)?.let { collect(it, depth + 1) }
        }
        collect(root, 0)
        return editors.singleOrNull()
    }

    private fun describeActiveWindowState(
        host: MainActivity,
        expectedStorageKey: String,
        expectedOrigin: HttpUrl,
        expectedUserId: String,
    ): String {
        val focused = runCatching { runOnMain { host.hasWindowFocus() } }.getOrNull()
        val snapshot =
            runCatching {
                runOnMain { readWorkspaceSnapshot(host, expectedStorageKey, expectedOrigin, expectedUserId) }
            }.getOrNull()
        var pkgMatches: Boolean? = null
        var editableCount: Int? = null
        var nodeCount: Int? = null
        var a11yError: String? = null
        runCatching {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            pkgMatches = root?.packageName?.toString() == context.packageName
            var countEditable = 0
            val visited = mutableSetOf<AccessibilityNodeInfo>()

            fun inspect(
                node: AccessibilityNodeInfo,
                depth: Int,
            ) {
                if (depth > MAX_A11Y_DEPTH || visited.size >= MAX_A11Y_NODES || !visited.add(node)) return
                if (node.isEditable && node.isVisibleToUser && node.isEnabled && !node.isPassword) countEditable++
                for (index in 0 until node.childCount) node.getChild(index)?.let { inspect(it, depth + 1) }
            }
            if (root != null) inspect(root, 0)
            editableCount = countEditable
            nodeCount = visited.size
        }.onFailure {
            a11yError = it.javaClass.simpleName
        }
        val hasProbeInDraft = snapshot?.draftContains(PROBE_INPUT)
        return buildString {
            append("target=chat_composer")
            append(" focused=").append(focused)
            append(" pkgMatches=").append(pkgMatches)
            append(" hasAccount=").append(snapshot?.hasAccount)
            append(" accountMatches=").append(snapshot?.accountMatches)
            append(" phoneSheet=").append(snapshot?.phoneSheet)
            append(" hasLegacyOffer=").append(snapshot?.hasLegacyOffer)
            append(" hasDashboardError=").append(snapshot?.hasDashboardError)
            append(" workspaceReady=").append(snapshot?.workspaceReady)
            append(" workspaceLogged=").append(snapshot?.workspaceLogged)
            append(" workspaceRestoring=").append(snapshot?.workspaceRestoring)
            append(" draftLen=").append(snapshot?.draftLen)
            append(" hasProbeInDraft=").append(hasProbeInDraft)
            append(" editableCount=").append(editableCount)
            append(" nodeCount=").append(nodeCount)
            append(" a11yError=").append(a11yError)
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

    @Test
    fun inProcessOfflineSeededActivityToComposerInputLatencyIsMeasured() {
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val origin = "https://perf-$suffix.example.invalid/".toHttpUrl()
        val server = DashboardServer(origin)
        val identity = NativeAccountIdentity("perf-user-$suffix", "local")
        val storage = AccountStorageScope.forAccount(origin, identity)
        val profileAccountUuid = UUID.nameUUIDFromBytes(storage.key.trimEnd('/').toByteArray(Charsets.UTF_8))
        val storageKeyUuid = UUID.nameUUIDFromBytes(storage.key.encodeToByteArray())
        val cache = BotProfileCache(context, storage.key)
        val search = LocalSessionSearch(context, storage.searchDatabaseName)
        val serverPrefs = context.getSharedPreferences("dashboard_servers", Context.MODE_PRIVATE)
        val introPrefs = context.getSharedPreferences(ProjectIntroduction.PREFS_NAME, Context.MODE_PRIVATE)
        val phonePrefs = context.getSharedPreferences("phone_entry", Context.MODE_PRIVATE)
        val spacesPrefs = context.getSharedPreferences("mo_dashboard_local_spaces", Context.MODE_PRIVATE)
        val credentialStore = KeystoreNativeCredentialStore(context, origin.toString())
        val serverStore = DashboardServerStore(context)
        val instanceField = DashboardSessions::class.java.getDeclaredField("instance").apply { isAccessible = true }

        val prevServers = serverPrefs.getString("servers", null)
        val prevActive = serverPrefs.getString("active", null)
        val prevConfirmedHttp = serverPrefs.getString("confirmed_http", null)
        val hasPrevContinued = introPrefs.contains(ProjectIntroduction.KEY_CONTINUED)
        val prevContinued = introPrefs.getBoolean(ProjectIntroduction.KEY_CONTINUED, false)
        val hasPrevPhoneActive = phonePrefs.contains("active")
        val prevPhoneActive = phonePrefs.getString("active", null)
        val hasPrevSetupLocal = phonePrefs.contains("setup_local")
        val prevSetupLocal = phonePrefs.getBoolean("setup_local", false)
        val savedDashboardInstance =
            synchronized(DashboardSessions.Companion) {
                instanceField.get(null).also { instanceField.set(null, null) }
            }

        var launchedHost: MainActivity? = null
        var testError: Throwable? = null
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
            val sid = "sess-perf-$suffix"
            val previewKey = profileSessionKey("default", sid)
            val nowMs = System.currentTimeMillis()
            runBlocking {
                search.recordDirectory(
                    entries =
                        listOf(
                            DirectorySession(
                                sessionId = previewKey,
                                aliases = setOf(previewKey),
                                title = "Synthetic Perf Session",
                                startedAt = nowMs - 60_000L,
                                running = false,
                                lastActiveAt = nowMs,
                                storedSessionId = previewKey,
                                lineageRootId = previewKey,
                                messageCount = 1,
                            ),
                        ),
                    snapshot = true,
                )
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

            val describeState = { describeActiveWindowState(host, storage.key, server.origin, identity.userId) }
            val composerReady =
                awaitCondition(timeoutMs = 30_000L, pollMs = 20L) {
                    runOnMain {
                        host.hasWindowFocus() &&
                            isSyntheticChatWorkspaceReady(host, storage.key, server.origin, identity.userId)
                    } &&
                        findVisibleEditableComposer() != null
                }
            val visibleNs = SystemClock.elapsedRealtimeNanos()
            assertTrueLazy(composerReady) {
                "Timed out waiting for focused usable composer (${describeState()})"
            }

            val draftCleanBeforeInput =
                runOnMain {
                    !syntheticSessionDraftContains(host, storage.key, server.origin, identity.userId, PROBE_INPUT)
                }
            assertTrueLazy(draftCleanBeforeInput) {
                "Synthetic session draft already contained probe (${describeState()})"
            }

            val editor =
                requireNotNull(findVisibleEditableComposer()) {
                    "Visible editable composer disappeared (${describeState()})"
                }
            assertTrueLazy(editor.isVisibleToUser && editor.isEnabled && editor.isEditable) {
                "Expected visible enabled editable composer (${describeState()})"
            }
            editor.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            editor.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val targetEditor = findVisibleEditableComposer() ?: editor
            val setTextAccepted =
                targetEditor.performAction(
                    AccessibilityNodeInfo.ACTION_SET_TEXT,
                    Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, PROBE_INPUT)
                    },
                )
            val inputVerified =
                awaitCondition(timeoutMs = 5_000L, pollMs = 20L) {
                    findVisibleEditableComposer()
                        ?.text
                        ?.toString()
                        ?.contains(PROBE_INPUT) == true &&
                        runOnMain {
                            syntheticSessionDraftContains(host, storage.key, server.origin, identity.userId, PROBE_INPUT)
                        }
                }
            val usableNs = SystemClock.elapsedRealtimeNanos()
            assertTrueLazy(inputVerified) {
                val state = describeActiveWindowState(host, storage.key, server.origin, identity.userId)
                "Composer/draft did not reflect ACTION_SET_TEXT input (setTextAccepted=$setTextAccepted, $state)"
            }

            val editorVisibleMs = (visibleNs - startNs) / 1_000_000.0
            val usableMs = (usableNs - startNs) / 1_000_000.0
            assertTrue(
                "Expected finite positive editor_visible_ms, got $editorVisibleMs",
                editorVisibleMs.isFinite() && editorVisibleMs > 0.0,
            )
            assertTrue("Expected finite positive usable_ms, got $usableMs", usableMs.isFinite() && usableMs > 0.0)
            assertTrue(
                "Expected usable_ms ($usableMs) >= editor_visible_ms ($editorVisibleMs)",
                usableMs >= editorVisibleMs,
            )
            val payload =
                JSONObject()
                    .put("metric", "in_process_offline_activity_to_composer_input")
                    .put("scope", "in_process_offline_synthetic_with_instrumentation_overhead")
                    .put("editor_visible_ms", roundMs(editorVisibleMs))
                    .put("usable_ms", roundMs(usableMs))
                    .put("account_bound", true)
                    .put("draft_verified", true)
                    .put("input_verified", true)
            Log.i(TAG, payload.toString())
        } catch (failure: Throwable) {
            testError = failure
            throw failure
        } finally {
            val cleanupErrors = mutableListOf<Throwable>()
            val createdInstance =
                runCatching {
                    synchronized(DashboardSessions.Companion) {
                        instanceField.get(null) as? DashboardSessions
                    }
                }.onFailure {
                    Log.w(TAG, "Cleanup step failed: read DashboardSessions.instance", it)
                    cleanupErrors += it
                }.getOrNull()
            val host = launchedHost
            if (host != null) {
                runCleanupStep(cleanupErrors, "finish MainActivity") {
                    runOnMain { if (!host.isFinishing) host.finish() }
                    instrumentation.waitForIdleSync()
                    awaitCondition(timeoutMs = 3_000L, pollMs = 25L) { runOnMain { host.isDestroyed } }
                }
            }
            runCleanupStep(cleanupErrors, "chooseAnother on created DashboardSessions") {
                createdInstance?.chooseAnother()
            }
            runCleanupStep(cleanupErrors, "restore DashboardSessions.instance") {
                synchronized(DashboardSessions.Companion) {
                    instanceField.set(null, savedDashboardInstance)
                }
            }
            runCleanupStep(cleanupErrors, "clear credentialStore") {
                credentialStore.write(null)
            }
            runCleanupStep(cleanupErrors, "remove synthetic server") {
                serverStore.remove(server)
            }
            runCleanupStep(cleanupErrors, "restore dashboard_servers prefs") {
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
            }
            runCleanupStep(cleanupErrors, "restore project_introduction prefs") {
                introPrefs
                    .edit()
                    .apply {
                        if (hasPrevContinued) {
                            putBoolean(ProjectIntroduction.KEY_CONTINUED, prevContinued)
                        } else {
                            remove(ProjectIntroduction.KEY_CONTINUED)
                        }
                    }.commit()
            }
            runCleanupStep(cleanupErrors, "restore phone_entry prefs") {
                phonePrefs
                    .edit()
                    .apply {
                        if (hasPrevPhoneActive && prevPhoneActive != null) {
                            putString("active", prevPhoneActive)
                        } else {
                            remove("active")
                        }
                        if (hasPrevSetupLocal) {
                            putBoolean("setup_local", prevSetupLocal)
                        } else {
                            remove("setup_local")
                        }
                    }.commit()
            }
            runCleanupStep(cleanupErrors, "remove mo_dashboard_local_spaces entry") {
                spacesPrefs
                    .edit()
                    .remove(storage.identity)
                    .commit()
            }
            runCleanupStep(cleanupErrors, "clear BotProfileCache") {
                cache.forgetDirectory(denied = false)
                cache.clear()
            }
            runCleanupStep(cleanupErrors, "delete synthetic SharedPreferences") {
                context.deleteSharedPreferences(storage.chatFile)
                context.deleteSharedPreferences(storage.avatarFile)
                context.deleteSharedPreferences("mo.bot-profiles.$profileAccountUuid")
                for (feature in ACCOUNT_CLEANUP_FEATURES) {
                    context.deleteSharedPreferences(accountPreferenceName(feature, storageKeyUuid))
                }
            }
            runCleanupStep(cleanupErrors, "delete synthetic LocalSessionSearch artifacts") {
                context.deleteDatabase("${storage.searchDatabaseName}.${search.databaseOwner}.db")
                context.deleteDatabase(storage.searchDatabaseName)
                context.deleteSharedPreferences(storage.searchDatabaseName)
            }
            runCleanupStep(cleanupErrors, "delete synthetic filesDir artifacts") {
                File(context.filesDir, "bot-avatars/$profileAccountUuid").deleteRecursively()
                File(context.filesDir, "delivery-evidence/${phoneTextDigest(storage.key)}").deleteRecursively()
            }
            finalizeCleanup(testError, cleanupErrors)
        }
    }

    @Test
    fun longHistoryScrollFrameMetricsAndGfxinfo() {
        val owner = "perf-scroll-" + UUID.randomUUID()
        val ownerUuid = UUID.nameUUIDFromBytes(owner.encodeToByteArray())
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
        val metricsLock = Any()
        val frameDurationsMs = mutableListOf<Double>()
        var deadlineMissingFrames = 0
        var overDeadlineFrames = 0
        var over1667MsFrames = 0
        var callbackDroppedFrames = 0
        var scrollStateRef: ScrollState? = null
        val metricsThread = HandlerThread("PerfEvidenceFrameMetrics").apply { start() }
        val metricsHandler = Handler(metricsThread.looper)
        val listener =
            Window.OnFrameMetricsAvailableListener { _, frameMetrics, dropCountSinceLastInvocation ->
                val totalNs = frameMetrics.getMetric(FrameMetrics.TOTAL_DURATION)
                val deadlineNs = frameMetrics.getMetric(FrameMetrics.DEADLINE)
                val dropped = dropCountSinceLastInvocation.coerceAtLeast(0)
                synchronized(metricsLock) {
                    callbackDroppedFrames += dropped
                    if (totalNs >= 0L) {
                        val ms = totalNs / 1_000_000.0
                        if (ms.isFinite()) {
                            frameDurationsMs += ms
                            if (deadlineNs <= 0L) {
                                deadlineMissingFrames++
                            } else if (totalNs > deadlineNs) {
                                overDeadlineFrames++
                            }
                            if (ms > 16.67) over1667MsFrames++
                        }
                    }
                }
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
                                access = ChatSessionAccess(allowHistory = true, availableHeight = maxHeight),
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
                            )
                        }
                    }
                }
            }
            ui.waitForIdle()
            val transcript = ui.onNodeWithTag("chat-transcript").assertIsDisplayed()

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
                if (range > maxObservedScrollRange) maxObservedScrollRange = range
                if (current >= 0) {
                    if (minScrollPx < 0 || current < minScrollPx) minScrollPx = current
                    if (current > maxScrollPx) maxScrollPx = current
                }
                return current
            }

            execShell("dumpsys gfxinfo ${context.packageName} reset")
            ui.activityRule.scenario.onActivity { activity ->
                val window = activity.window
                window.addOnFrameMetricsAvailableListener(listener, metricsHandler)
                windowRef = window
            }
            synchronized(metricsLock) {
                frameDurationsMs.clear()
                deadlineMissingFrames = 0
                overDeadlineFrames = 0
                over1667MsFrames = 0
                callbackDroppedFrames = 0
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
                sampleScroll()
            }
            val scrollAfterUpPx = sampleScroll()

            repeat(4) {
                transcript.performTouchInput {
                    swipeDown(
                        startY = top + height * 0.15f,
                        endY = top + height * 0.85f,
                        durationMillis = 180L,
                    )
                }
                ui.waitForIdle()
                sampleScroll()
            }
            val scrollAfterDownPx = sampleScroll()

            assertTrue("Expected scrollable 64-turn transcript, maxValue=$maxObservedScrollRange", maxObservedScrollRange > 0)
            val scrollDeltaPx = (maxScrollPx - minScrollPx).coerceAtLeast(0)
            assertTrue(
                "Expected transcript scroll offset to change (start=$scrollStartPx afterUp=$scrollAfterUpPx afterDown=$scrollAfterDownPx)",
                scrollDeltaPx > 0,
            )

            awaitCondition(timeoutMs = 2_000L, pollMs = 50L) {
                synchronized(metricsLock) { frameDurationsMs.isNotEmpty() }
            }
            SystemClock.sleep(150L)

            val (samples, deadlineMissing, overDeadline, over1667Ms, droppedCallbacks) =
                synchronized(metricsLock) {
                    ScrollMetricsSnapshot(
                        sortedDurationsMs = frameDurationsMs.sorted(),
                        deadlineMissingFrames = deadlineMissingFrames,
                        overDeadlineFrames = overDeadlineFrames,
                        over1667MsFrames = over1667MsFrames,
                        callbackDroppedFrames = callbackDroppedFrames,
                    )
                }
            assertTrue("Expected at least one FrameMetrics sample during scroll", samples.isNotEmpty())
            val frameCount = samples.size
            val p50Ms = percentile(samples, 50.0)
            val p90Ms = percentile(samples, 90.0)
            val p95Ms = percentile(samples, 95.0)
            val maxMs = samples.last()
            assertTrue("Expected finite positive max frame time, got $maxMs", maxMs.isFinite() && maxMs > 0.0)
            assertTrue(
                "Deadline frame counts exceeded sample count",
                deadlineMissing + overDeadline <= frameCount,
            )

            val gfxOutput = execShell("dumpsys gfxinfo ${context.packageName} framestats")
            val (gfxTotalFrames, gfxFramestatsRows) = parseGfxinfoSummary(gfxOutput)

            val payload =
                JSONObject()
                    .put("metric", "long_history_scroll")
                    .put("turns", turnCount)
                    .put("frame_count", frameCount)
                    .put("deadline_missing_frames", deadlineMissing)
                    .put("over_deadline_frames", overDeadline)
                    .put("over_16_67ms_frames", over1667Ms)
                    .put("callback_dropped_frames", droppedCallbacks)
                    .put("p50_ms", roundMs(p50Ms))
                    .put("p90_ms", roundMs(p90Ms))
                    .put("p95_ms", roundMs(p95Ms))
                    .put("max_ms", roundMs(maxMs))
                    .put("scroll_start_px", scrollStartPx)
                    .put("scroll_after_up_px", scrollAfterUpPx)
                    .put("scroll_after_down_px", scrollAfterDownPx)
                    .put("scroll_max_value_px", maxObservedScrollRange)
                    .put("scroll_delta_px", scrollDeltaPx)
                    .put("gfxinfo_total_frames", gfxTotalFrames)
                    .put("gfxinfo_framestats_rows", gfxFramestatsRows)
            Log.i(TAG, payload.toString())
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
            runCleanupStep(cleanupErrors, "delete scroll test SharedPreferences") {
                context.deleteSharedPreferences(owner)
                for (feature in SCROLL_CLEANUP_FEATURES) {
                    context.deleteSharedPreferences(accountPreferenceName(feature, ownerUuid))
                }
            }
            runCleanupStep(cleanupErrors, "delete scroll test delivery-evidence dir") {
                File(context.filesDir, "delivery-evidence/${phoneTextDigest(owner)}").deleteRecursively()
            }
            finalizeCleanup(testError, cleanupErrors)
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
        var testError: Throwable? = null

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
                                if (bmp.width > 0 && bmp.height > 0) {
                                    // Publish bitmap before timestamp so waiters observing > 0L always read it.
                                    composerBitmap.compareAndSet(null, bmp)
                                    composerReadyNs.compareAndSet(0L, SystemClock.elapsedRealtimeNanos())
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

            val transcriptStartNs = AtomicLong(0L)
            ui.runOnIdle {
                transcriptStartNs.set(SystemClock.elapsedRealtimeNanos())
                stage.value = 1
            }
            val imageTileMatcher = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Image)
            ui.waitUntil(15_000L) {
                runCatching {
                    val node = ui.onNode(imageTileMatcher, useUnmergedTree = false)
                    val bounds = node.fetchSemanticsNode().boundsInRoot
                    // Initial placeholder is 1:1; 1280x960 decoded bitmap shifts ratio to ~1.33:1.
                    bounds.width > 0f && bounds.height > 0f && bounds.width > bounds.height * 1.15f
                }.getOrDefault(false)
            }
            val transcriptTileMs = (SystemClock.elapsedRealtimeNanos() - transcriptStartNs.get()) / 1_000_000.0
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
        } catch (failure: Throwable) {
            testError = failure
            throw failure
        } finally {
            val cleanupErrors = mutableListOf<Throwable>()
            runCleanupStep(cleanupErrors, "discard imported photo") { importedPhoto?.let(store::discard) }
            runCleanupStep(cleanupErrors, "discard imported doc") { importedDoc?.let(store::discard) }
            runCleanupStep(cleanupErrors, "delete temp png") { pngFile.delete() }
            runCleanupStep(cleanupErrors, "delete temp doc") { docFile.delete() }
            finalizeCleanup(testError, cleanupErrors)
        }
    }

    private data class ScrollMetricsSnapshot(
        val sortedDurationsMs: List<Double>,
        val deadlineMissingFrames: Int,
        val overDeadlineFrames: Int,
        val over1667MsFrames: Int,
        val callbackDroppedFrames: Int,
    )

    companion object {
        private const val TAG = "PerfEvidenceDeviceTest"
        private const val PROBE_INPUT = "perf-probe"
        private const val MAX_A11Y_DEPTH = 32
        private const val MAX_A11Y_NODES = 1_000

        private val SCROLL_CLEANUP_FEATURES =
            listOf(
                "routineReplyDrafts",
                "subagentScrollAnchors",
                "deniedPhysicalSessions",
                "sessionDirectoryAccess",
                "delivery_versions",
                "library_reports",
            )

        private val ACCOUNT_CLEANUP_FEATURES =
            listOf(
                "groups",
                "groups.index",
                "groups.history",
                "workrooms",
                "results",
                "workspaces",
                "listening",
                "shelves",
                "templates",
                "personalAccess",
                "readingPositions",
                "routineReplyDrafts",
                "subagentScrollAnchors",
                "deniedPhysicalSessions",
                "library_artifacts",
                "sessionDirectoryAccess",
                "sessionChoiceReviews",
                "scheduledDrafts",
                "rewind_recovery",
                "delivery_versions",
                "library_reports",
            )
    }
}
