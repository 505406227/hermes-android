package app.hermes.android

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Actual Compose, navigation, dialogs and HTTP serialization. A same-origin interceptor
 * supplies native-shaped synthetic replies. Neither an external host nor a live account is used. */
class WorkspaceFilesDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs = "workspace-test-${UUID.randomUUID()}"
    private val storage = app.getSharedPreferences(prefs, 0)
    private val owner = TaskOwner("https://workspace.invalid", "synthetic", 1, 1L, "rose", 2L, 1L to 2L)
    private val textFile = "/work/report.md"
    private val writes = AtomicInteger()
    private val listings = AtomicInteger()
    private val exports = CopyOnWriteArrayList<String>()
    private val deletions = CopyOnWriteArrayList<String>()
    private val tracker = ArtifactDiscoveryTracker(storage, owner.account)
    private val session = SessionState("fixture").apply { botProfile = owner.profile }
    private var body = "old"
    private var partial = false
    private val network = mutableStateOf<ServiceIssue?>(null)
    private val dark = mutableStateOf(false)
    private lateinit var page: WorkspaceFileController
    private lateinit var dispatcher: OnBackPressedDispatcher

    private val http =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                verifyNativeWriteGuard(req)
                val (status, text) = respond(req)
                Response
                    .Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(status)
                    .message("fixture")
                    .body(text.toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()

    private fun respond(req: Request): Pair<Int, String> {
        if (req.url.host != "workspace.invalid" || req.url.queryParameter("profile") != owner.profile) return 403 to "{}"
        val path = req.url.queryParameter("path") ?: "/work"
        val bytes = body.encodeToByteArray().size
        if (req.method == "GET" &&
            req.url.encodedPath in setOf("/api/fs/read-text", "/api/fs/stat") &&
            req.url.queryParameter("session_id") != session.sessionId
        ) {
            return 403 to "{}"
        }
        val posted =
            req.body?.let { payload ->
                val buffer = Buffer()
                payload.writeTo(buffer)
                JSONObject(buffer.readUtf8())
            }
        return when (req.url.encodedPath) {
            "/api/fs/default-cwd" -> 200 to """{"cwd":"/work"}"""
            "/api/fs/list" -> {
                listings.incrementAndGet()
                200 to """{"entries":[{"name":"report.md","path":"$textFile","isDirectory":false}]}"""
            }
            "/api/fs/stat" -> 200 to """{"path":"$path","size":$bytes,"stamp":"${writes.get()}"}"""
            "/api/fs/read-text" ->
                200 to
                    JSONObject()
                        .put("path", path)
                        .put("text", body)
                        .put("byteSize", bytes)
                        .put("binary", false)
                        .put("truncated", partial)
                        .toString()
            "/api/fs/write-text" -> {
                if (posted == null ||
                    posted.optString("path") != textFile ||
                    posted.opt("session_id") != session.sessionId
                ) {
                    return 422 to "{}"
                }
                body = posted.getString("content")
                writes.incrementAndGet()
                200 to """{"ok":true,"path":"$textFile","byteSize":${body.encodeToByteArray().size}}"""
            }
            "/api/fs/export-report/preflight" ->
                200 to
                    """{"formats":{"md":{"available":true},"docx":{"available":false,"reason":"documents_env_missing"},"pdf":{"available":false,"reason":"libreoffice_missing"}}}"""
            "/api/fs/export-report" -> {
                if (posted == null || posted.optString("path") != textFile || posted.has("session_id")) return 422 to "{}"
                exports.add(posted.getString("content"))
                200 to
                    """{"ok":true,"requested":["md"],"snapshot_sha256":"${phoneTextDigest(
                        body,
                    )}","formats":{"md":{"available":true}},"out_dir":"/work/report-export","outputs":{"md":{"path":"/work/report-export/report.md","verified":true,"images":0}}}"""
            }
            "/api/files" ->
                if (req.method == "GET") {
                    val rows = JSONArray()
                    if (path == "/work") {
                        for (i in 1..6) {
                            rows.put(
                                JSONObject()
                                    .put("name", "组$i")
                                    .put("path", "/work/组$i")
                                    .put("is_directory", true)
                                    .put("size", JSONObject.NULL)
                                    .put("mtime", i),
                            )
                        }
                    } else {
                        rows.put(
                            JSONObject()
                                .put("name", "report.md")
                                .put("path", "$path/report.md")
                                .put("is_directory", false)
                                .put("size", 3)
                                .put("mtime", 100),
                        )
                    }
                    200 to
                        JSONObject()
                            .put("path", path)
                            .put("entries", rows)
                            .put("root", "/work")
                            .put("locked_root", "/work")
                            .put("can_change_path", false)
                            .toString()
                } else {
                    if (req.method != "DELETE" || posted == null || posted.optBoolean("recursive", true)) return 400 to "{}"
                    val key = posted.getString("path")
                    deletions.add(key)
                    when (key) {
                        "/work/组2/report.md" -> 409 to "{}"
                        "/work/组5/report.md" -> 200 to """{"ok":true}"""
                        else -> 200 to JSONObject().put("ok", true).put("path", key).toString()
                    }
                }
            else -> 404 to "{}"
        }
    }

    private fun mount(
        small: Boolean = true,
        conversation: Boolean = false,
    ) {
        val source = if (conversation) owner.artifactScope("s1") else null
        session.sessionId = source?.sessionId
        val markdown = "MEDIA:$textFile"
        val item = source?.let { tracker.recordMessage(it, "合成实例", markdown, messageId = 8L).single() }
        ui.setContent {
            val scope = rememberCoroutineScope()
            dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            page =
                remember {
                    val client = WorkspaceFileClient(owner.server.toHttpUrl(), http, "合成实例")
                    val files =
                        WorkspaceFileOperations(client, owner, "合成实例", ReportLedger(storage)) { profile, sid, row, guard ->
                            guard()
                            if (source != null && profile == source.profile && sid == source.sessionId && row == 8L) {
                                ExpandedMessageResult.Loaded(SessionMessage("assistant", markdown, serverId = row))
                            } else {
                                ExpandedMessageResult.NotFound
                            }
                        }
                    WorkspaceFileController(
                        scope,
                        owner,
                        "Rose",
                        "合成实例",
                        source,
                        tracker,
                        files,
                        { true },
                        { 1L },
                        { false },
                        session::appendToDraft,
                        {},
                    )
                }
            DisposableEffect(page) { onDispose { page.dispose() } }
            LaunchedEffect(page) { page.start(item?.let { RouteFocus.File(it, false) }) }
            val original = LocalDensity.current
            val density = if (small) Density(original.density, 2f) else original
            CompositionLocalProvider(LocalDensity provides density) {
                HermesTheme(darkTheme = dark.value) {
                    Box(Modifier.fillMaxHeight().widthIn(max = if (small) 320.dp else 1080.dp)) {
                        WorkspaceFileBrowserScreen(page, network.value, {}, { _, _ -> error("No publication in this fixture") })
                    }
                }
            }
        }
        ui.waitUntil(10_000) {
            ::page.isInitialized &&
                !page.busy &&
                (if (item == null) page.folder.listing != null else page.document != null)
        }
    }

    @After
    fun finish() {
        if (::page.isInitialized) ui.runOnIdle { page.dispose() }
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        app.deleteSharedPreferences(prefs)
    }

    private fun awaitIdle() {
        ui.waitForIdle()
        ui.waitUntil(10_000) { !page.busy }
        ui.waitForIdle()
    }

    private fun tap(
        list: String,
        text: String,
    ) {
        val target = hasText(text) and hasAnyAncestor(hasTestTag(list))
        ui.onNodeWithTag(list).performScrollToNode(target)
        ui
            .onNode(target)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        awaitIdle()
    }

    private fun accept(text: String) {
        ui
            .onNode(hasText(text) and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        awaitIdle()
    }

    @Test
    fun largeFontBackPreservesUnsavedWorkAndExportUsesSavedContent() {
        mount()
        tap("workspace-grid", "report.md")
        val draft = "new report"
        ui.onNodeWithTag("workspace-document").performScrollToNode(hasTestTag("workspace-text"))
        ui.onNodeWithTag("workspace-text").performTextReplacement(draft)
        ui.runOnIdle {
            assertTrue(requireNotNull(page.document).dirty)
            assertFalse(requireNotNull(page.document).canExport)
            dispatcher.onBackPressed()
        }
        accept("继续编辑")
        ui.runOnIdle {
            dark.value = true
            network.value = ServiceIssue.OFFLINE
        }
        ui.waitForIdle()
        ui.runOnIdle {
            assertEquals(draft, page.document?.draft)
            assertEquals(0, writes.get())
            network.value = null
        }
        ui.onNodeWithContentDescription("保存更改").performClick()
        accept("保存并核对")
        ui.runOnIdle {
            assertEquals(1, writes.get())
            assertEquals(draft, page.document?.source?.text)
            assertTrue(exports.isEmpty())
        }
        tap("workspace-document", "检查可用格式")
        tap("workspace-document", "导出 Markdown")
        accept("导出")
        ui.runOnIdle {
            assertEquals(listOf(draft), exports.toList())
            assertEquals("/work/report-export/report.md", page.document?.output?.outputPath)
        }
    }

    @Test
    fun editTheConversationFileReadBackAndAppendItsReferenceWithoutSending() {
        val prior = "请核对数据"
        assertTrue(session.appendToDraft(prior))
        mount(small = false, conversation = true)
        val revised = "new data"
        ui.onNodeWithTag("workspace-document").performScrollToNode(hasTestTag("workspace-text"))
        ui.onNodeWithTag("workspace-text").performTextReplacement(revised)
        ui.onNodeWithContentDescription("保存更改").assertIsDisplayed().performClick()
        accept("保存并核对")
        ui.runOnIdle {
            val file = requireNotNull(page.document)
            assertEquals(revised, file.source?.text)
            assertFalse(file.dirty)
            val record = requireNotNull(file.file.artifact)
            assertEquals(2, record.latestVersionNumber)
            assertEquals(record, tracker.artifactsForSession(owner.artifactScope("s1")).single())
            assertEquals(prior, session.input)
            page.start(RouteFocus.File(record, false))
        }
        awaitIdle()
        ui.runOnIdle {
            assertEquals(revised, page.document?.draft)
            assertEquals(1, writes.get())
        }
        tap("workspace-document", "引用到原对话草稿")
        ui.runOnIdle {
            assertEquals("$prior\n\n@file:$textFile", session.input)
            assertTrue(session.queue.entries.isEmpty())
            assertTrue(exports.isEmpty())
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun pullButtonAndAccessibilityRefreshTheSameDirectoryWithoutRepeatingAWrite() {
        mount(small = false)
        assertEquals(1, listings.get())
        ui.onNodeWithContentDescription("刷新目录").performClick()
        awaitIdle()
        assertEquals(2, listings.get())
        val refresh =
            ui
                .onNodeWithTag("workspace-refresh")
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
                .single { it.label == "刷新" }
        ui.runOnIdle {
            assertTrue(refresh.action())
            assertFalse(refresh.action())
        }
        awaitIdle()
        assertEquals(3, listings.get())
        ui.mainClock.advanceTimeBy(300)
        ui.onNodeWithTag("workspace-grid").performTouchInput { swipeDown() }
        ui.waitUntil(10_000) { listings.get() >= 4 && !page.busy }
        ui.runOnIdle {
            assertEquals(4, listings.get())
            assertEquals("/work", page.folder.listing?.path)
            assertEquals(0, writes.get())
            assertTrue(deletions.isEmpty())
        }
    }

    @Test
    fun allSixPathsAreReviewableAndPartialDeleteKeepsFailures() {
        mount()
        tap("workspace-grid", "实例文件")
        ui.onNodeWithContentDescription("目录操作").performClick()
        accept("多选")
        for (i in 1..6) {
            tap("workspace-grid", "组$i")
            tap("workspace-grid", "report.md")
            if (i != 6) tap("workspace-grid", "上一级")
        }
        tap("workspace-grid", "核对 6 项")
        tap("workspace-review", "删除 6 项")
        for (i in 1..6) {
            ui.onNode(hasText("/work/组$i/report.md") and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        }
        accept("永久删除")
        ui.runOnIdle {
            assertEquals((1..5).map { "/work/组$it/report.md" }, deletions.toList())
            assertEquals(setOf("/work/组2/report.md", "/work/组5/report.md", "/work/组6/report.md"), page.selected.keys)
            assertEquals(setOf("/work/组5/report.md"), page.unknown)
        }
        ui.onNodeWithTag("workspace-review").performScrollToNode(hasText("删除 3 项"))
        ui.onNodeWithText("删除 3 项").assertIsNotEnabled()
        assertEquals(5, deletions.size)
    }

    @Test
    fun truncatedMarkdownCanOnlyBeReadOrCopied() {
        partial = true
        mount(small = false)
        tap("workspace-grid", "report.md")
        ui.runOnIdle {
            assertFalse(requireNotNull(page.document).editable)
            assertFalse(requireNotNull(page.document).canExport)
        }
        ui.onNodeWithContentDescription("保存原件到手机").performClick()
        accept("取消")
        ui.runOnIdle { dispatcher.onBackPressed() }
        awaitIdle()
        assertEquals(0, writes.get())
        assertTrue(exports.isEmpty())
    }
}
