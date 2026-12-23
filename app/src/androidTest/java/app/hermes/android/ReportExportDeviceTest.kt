package app.hermes.android

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.buffer
import okio.source
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class ReportExportDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private fun awaitText(
        text: String,
        timeout: Long = 15000L,
    ) {
        // ACTION_CREATE_DOCUMENT temporarily replaces the app with DocumentsUI.
        // Wait for the app to return before requiring a visible Compose root.
        ui.waitUntil(timeout) {
            ui.onAllNodesWithText(text).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        ui.onNodeWithText(text).performScrollTo().assertIsDisplayed()
    }

    /** By default no chooser opens. Optional transfers are for a disposable
     * emulator with a real native output and an operator choosing a new file. */
    @Test
    fun previewAndReopenKeepsTheOriginalWordReceipt() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val args = InstrumentationRegistry.getArguments()
        val pick = args.getString("report_picker") == "docx"
        val download = args.getString("report_download") == "docx"
        val fixture = if (pick || download) requireNotNull(app.nativeReportFixture("docx")) else null
        val id = "hermes-test-" + UUID.randomUUID()
        val store = app.getSharedPreferences(id, Context.MODE_PRIVATE)
        val visible = mutableStateOf(true)
        val input = "/reports/$id.md"
        val folder = "/reports/$id-export"
        val output = "$folder/$id.docx"
        val text = app.nativeReportFixture("md")?.readText() ?: ("# Report\n\n" + "abc".repeat(1500) + "\nTail")
        val size = text.encodeToByteArray().size
        val hash = phoneTextDigest(text)
        val tool =
            SessionMessage(
                "tool",
                """{"resolved_path":"$input","bytes_written":$size,"files_modified":["$input"]}""",
                toolName = "write_file",
                serverId = 4L,
            )
        val item = requireNotNull(ServerDelivery.from(tool)?.artifact("rose", "s1", "report", 1L))
        val grants = DeliveryRevocations()
        val posts = AtomicInteger()
        val downloads = AtomicInteger()
        val json = "application/json".toMediaType()
        val transport =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    verifyNativeWriteGuard(request)
                    val url = request.url
                    val path = url.queryParameter("path")
                    val response =
                        Response
                            .Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("fixture")
                    val body =
                        when (url.encodedPath) {
                            "/api/files" ->
                                """{"path":"/reports","root":"/reports","locked_root":"/reports","can_change_path":false}"""
                                    .toResponseBody(json)
                            "/api/fs/stat" -> {
                                val bytes = if (path == input) size.toLong() else requireNotNull(fixture).length()
                                """{"path":"$path","stamp":"one","size":$bytes}""".toResponseBody(json)
                            }
                            "/api/fs/download" -> {
                                response.header("Content-Disposition", "attachment; filename=\"${path?.substringAfterLast('/')}\"")
                                when (path) {
                                    input -> text.toResponseBody("text/markdown".toMediaType())
                                    output -> {
                                        downloads.incrementAndGet()
                                        val file = requireNotNull(fixture)
                                        val type = requireNotNull(generatedMime("$id.docx")).toMediaType()
                                        file.source().buffer().asResponseBody(type, file.length())
                                    }
                                    else -> error("unexpected path")
                                }
                            }
                            "/api/fs/export-report/preflight" ->
                                """{"formats":{"md":{"available":true},"docx":{"available":true},
                               "pdf":{"available":false,"reason":"libreoffice_missing"}}}""".toResponseBody(json)
                            "/api/fs/export-report" -> {
                                val saved = Buffer()
                                requireNotNull(request.body).writeTo(saved)
                                val data = JSONObject(saved.readUtf8())
                                check(data.getString("content") == text && data.getString("path") == input)
                                check(data.getJSONArray("formats").getString(0) == "docx" && data.getString("session_id") == "s1")
                                posts.incrementAndGet()
                                """{
                                    "ok":true,"out_dir":"$folder","requested":["docx"],"snapshot_sha256":"$hash",
                                    "formats":{"docx":{"available":true}},
                                    "outputs":{"docx":{"verified":true,"path":"$output"}}
                                }""".toResponseBody(json)
                            }
                            else -> error("unexpected route")
                        }
                    response.body(body).build()
                }.build()
        val client =
            ServerDeliveryClient(
                "https://fixture.invalid/".toHttpUrl(),
                transport,
                expand = { _, _, _, verify ->
                    verify()
                    ExpandedMessageResult.Loaded(tool)
                },
                permission = { bot, session -> grants.capture(bot, setOf(session)) },
                versions = DeliveryVersions(store),
            )

        fun actions() =
            LibraryActions(
                owner = id,
                canRead = { visible.value },
                jump = { error("no navigation") },
                setKept = { _, _ -> false },
                dismiss = { false },
                undo = { false },
                downloadable = { false },
                download = { error("no memory download") },
                deliveries = client,
                reportExports = ReportExports(client, ReportLedger(store), app.cacheDir),
                capture = { bot, session -> grants.capture(bot, setOf(session)) },
            )
        val current = mutableStateOf(actions())
        try {
            ui.setContent {
                HermesTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ReportExportPreview(item, current.value)
                    }
                }
            }
            awaitText("导出完整报告")
            ui.onNodeWithTag("report-export-pdf").assertIsNotEnabled()
            ui.onNodeWithText("导出 Word").performScrollTo().performClick()
            awaitText("保存 Word 到下载")
            if (download) {
                ui.onNodeWithText("保存 Word 到下载").performClick()
                awaitText("打开已保存的文件", 90000L)
                ui.onNodeWithText("已保存并核对 · 下载/Hermes/$id.docx").assertExists()
                assertEquals(1, downloads.get())
            }
            ui.runOnIdle { visible.value = false }
            ui.onNodeWithTag("report-preview").assertDoesNotExist()
            ui.runOnIdle {
                current.value = actions()
                visible.value = true
            }
            awaitText("另存 Word 到其他位置")
            ui.onNodeWithText("重新生成 Word").performScrollTo().performClick()
            awaitText("已核对，再次导出 Word")
            ui.onNodeWithText("取消").performScrollTo().performClick()
            assertEquals(1, posts.get())
            val completed = if (download) 1 else 0
            assertEquals(completed, downloads.get())
            ui.onNodeWithText("打开已保存的文件").assertDoesNotExist()
            if (pick) {
                ui.onNodeWithText("另存 Word 到其他位置").performScrollTo().performClick()
                awaitText("打开已保存的文件", 90000L)
                assertEquals(completed + 1, downloads.get())
                assertEquals(1, posts.get())
            }
            ui.runOnIdle {
                grants.revoke(item.profile, item.sessionId)
                visible.value = false
            }
            ui.onNodeWithTag("report-preview").assertDoesNotExist()
        } finally {
            app.deleteSharedPreferences(id)
        }
    }
}
