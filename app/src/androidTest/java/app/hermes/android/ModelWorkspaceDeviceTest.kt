package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Renders the production pages. Synthetic Hermes responses intercept before DNS.
 * A successful HTTP write deliberately does not change the MoA privacy fixture. */
class ModelWorkspaceDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val origin = "https://hermes.invalid/".toHttpUrl()
    private val reads = CopyOnWriteArrayList<String>()
    private val writes = CopyOnWriteArrayList<Pair<String, String>>()

    // The real GET /status can move legacy profile files. This fixture models
    // that side effect entirely in memory, without creating or moving files.
    private val legacy = CopyOnWriteArrayList(listOf("old/one.gguf"))
    private val shared = CopyOnWriteArrayList<String>()
    private val prefs = ModelPreferencesStore(InMemoryModelPreferencesBacking())

    @Volatile private var revoked = false

    @Volatile private var missingPart = false
    private val transport =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                val raw = request.url.queryParameter("include_defaults") == "false"
                if (request.method == "GET") {
                    reads.add(if (raw) "$path?include_defaults=false" else path)
                } else {
                    val bytes = Buffer()
                    request.body?.writeTo(bytes)
                    writes.add(path to bytes.readUtf8())
                }
                val body =
                    when (path) {
                        "/api/model/moa" ->
                            """{"default_preset":"work","presets":{"work":{"reference_models":""" +
                                """[{"provider":"abc","model":"r"}],"aggregator":{"provider":"abc","model":"a"}}}}"""
                        "/api/config" ->
                            if (request.method == "GET") {
                                """{"moa":{"save_traces":false,"privacy_filter":"display","trace_dir":"private"}}"""
                            } else {
                                """{"ok":true}"""
                            }
                        "/api/local-models/status" -> {
                            shared.addAll(legacy)
                            legacy.clear()
                            """{"runtime_installed":true,"server_running":true,"models":[{"id":"one","size_bytes":1024}]}"""
                        }
                        "/api/local-models/hardware" -> """{"ram_total_bytes":134217728}"""
                        "/api/local-models/jobs" ->
                            if (writes.isEmpty()) {
                                """{"jobs":[]}"""
                            } else {
                                """{"jobs":[{"job_id":"h1","kind":"model-download","status":"done","target":"sample"}]}"""
                            }
                        "/api/local-models/search" -> """{"hits":[{"repo":"demo/sample","gated":true}]}"""
                        "/api/local-models/search/files" ->
                            if (missingPart) {
                                """{"files":[{"label":"Q4","paths":["sample-00001-of-00002.gguf"],"total_bytes":2048}]}"""
                            } else {
                                """{"files":[{"label":"Q4","paths":["sample-00001-of-00002.gguf","sample-00002-of-00002.gguf"],"total_bytes":4096}]}"""
                            }
                        "/api/local-models/download-browsed" -> """{"model_id":"sample","job_id":"h1"}"""
                        else -> "{}"
                    }
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .message("Synthetic")
                    .code(if (revoked) 403 else 200)
                    .body(body.toResponseBody())
                    .build()
            }.build()

    private fun waitFor(label: String) {
        ui.waitUntil(10_000) { ui.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun press(label: String) {
        val ready = hasText(label) and isEnabled()
        ui.waitUntil(10_000) { ui.onAllNodes(ready).fetchSemanticsNodes().isNotEmpty() }
        ui
            .onNode(ready)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
    }

    /** All account stores, directory receipts and names belong to this test only. */
    private class SyntheticOwner : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        private val prefix = "test-model-access-${UUID.randomUUID()}"
        private val names = mutableSetOf<String>()
        private val folder = File(baseContext.cacheDir, prefix)

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = folder

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            val key = "$prefix-$name"
            names.add(key)
            return super.getSharedPreferences(key, mode)
        }

        fun finish() {
            names.forEach { baseContext.deleteSharedPreferences(it) }
            check(folder.canonicalFile.parentFile == baseContext.cacheDir.canonicalFile && folder.name == prefix)
            if (folder.exists()) check(folder.deleteRecursively())
        }
    }

    private enum class Roster { Verified, Closed, Cold }

    /** The localhost origin keeps this synthetic instance reachable even in the radio-off
     * device matrix. Failed directory reads are injected independently of phone networking. */
    private inner class AccessPage(
        initial: Roster = Roster.Verified,
    ) : AutoCloseable {
        private val context = SyntheticOwner()
        private val root = "https://127.0.0.1/".toHttpUrl()
        private val credentials = NativeCredentials("synthetic", "fixture", 4_000_000_000L, "test")
        private val storage = AccountStorageScope.forAccount(root, credentials.account).key
        private val api =
            Api(
                root,
                transport,
                HermesNativeAuth(
                    root,
                    transport,
                    object : NativeCredentialStore {
                        override fun read() = credentials

                        override fun write(credentials: NativeCredentials?) = error("Unexpected sign-in")
                    },
                ),
            )
        private val shown = mutableStateOf(true)
        private val directory = NativeProfileDirectory("work", listOf("work", "private"))
        private val cache =
            BotProfileCache(context, storage).also {
                if (initial == Roster.Cold) it.saveDirectory(directory)
            }

        @Volatile var failure: Exception? = null

        @Volatile var checks = 0
        private val profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("Unexpected profile request") },
                loadDirectory = {
                    checks++
                    failure?.let { throw it }
                    directory
                },
                cache = cache,
            )
        private val sprint =
            SprintWorkspaceController(
                context,
                api,
                storage,
                CoroutineScope(Dispatchers.Main.immediate),
                { 9 },
                { true },
                isProfileAllowed = {
                    canDisplayBotProfile(it, profiles.directory, profiles.directoryVerified, profiles.directoryDenied)
                },
                modelProfiles = profiles,
            )
        val store = sprint.modelDefaults("work")
        val other = sprint.modelDefaults("private")

        init {
            if (initial == Roster.Verified) runBlocking { profiles.refreshDirectory() }
            store.rememberBoth("one", "current-model", "low", "normal")
            other.rememberBoth("one", "private-model", "medium", "normal")
            ui.setContent {
                if (shown.value) {
                    val access = rememberModelWorkspaceAccess(sprint, profiles, "work", 9) { error("Unexpected 401") }
                    val client = remember(access) { ModelAdvancedClient(root, transport, access) { "work" } }
                    HermesTheme { ModelAdvancedSettingsScreen(client, store, "work", {}) }
                }
            }
        }

        fun refresh(error: Exception? = null) {
            failure = error
            val result = runBlocking { runCatching { profiles.refreshDirectory() } }
            assertEquals(error == null, result.isSuccess)
            ui.waitForIdle()
        }

        override fun close() {
            ui.runOnIdle { shown.value = false }
            ui.waitForIdle()
            profiles.close()
            api.deactivate()
            context.finish()
        }
    }

    @Test
    fun temporaryRosterFailureKeepsEditingAndAllowsLocalSaveWithRealWorkspaceAccess() {
        AccessPage().use { page ->
            press("编辑")
            press("高")
            page.refresh(IOException("fixture offline"))
            press("快速")
            press("保存")
            waitFor("已保存本机偏好。")
            ui.onNodeWithText("查看主模型").assertIsNotEnabled()
            assertEquals("high", page.store.get("one", "current-model")?.reasoningEffort)
            assertEquals("fast", page.store.get("one", "current-model")?.fastMode)
            assertEquals("medium", page.other.get("one", "private-model")?.reasoningEffort)
            ui.onNodeWithText("private-model").assertDoesNotExist()
            page.failure = null
            press("核对 Bot 权限")
            ui.waitUntil(10_000) { page.checks == 3 }
            ui.onNodeWithText("查看主模型").assertIsEnabled()
            assertTrue(reads.isEmpty() && writes.isEmpty())
        }
    }

    @Test
    fun unknownDirectoryRequiresDeliberateVerificationAndRevocationDropsTheOpenEditor() {
        AccessPage(Roster.Closed).use { page ->
            waitFor("尚未核对 Bot 权限。核对后可查看设置。")
            ui.onNodeWithText("current-model").assertDoesNotExist()
            assertEquals(0, page.checks)
            press("核对 Bot 权限")
            press("编辑")
            press("高")
            page.refresh(ApiException("forbidden", 403))
            waitFor("登录或访问权限已变化。请重新打开。")
            ui.onNodeWithText("current-model").assertDoesNotExist()
            ui.onNodeWithText("保存").assertDoesNotExist()
            assertEquals("low", page.store.get("one", "current-model")?.reasoningEffort)
            assertTrue(reads.isEmpty() && writes.isEmpty())
        }
    }

    @Test
    fun aColdRosterReceiptAllowsOnlyTheMatchingOnDevicePreferenceWithoutAutoRefresh() {
        AccessPage(Roster.Cold).use { page ->
            waitFor("current-model")
            ui.onNodeWithText("private-model").assertDoesNotExist()
            ui.onNodeWithText("查看主模型").assertIsNotEnabled()
            press("清除")
            press("确认清除")
            waitFor("已清除本机偏好。")
            assertEquals(null, page.store.get("one", "current-model"))
            assertEquals("medium", page.other.get("one", "private-model")?.reasoningEffort)
            assertEquals(0, page.checks)
            assertTrue(reads.isEmpty() && writes.isEmpty())
        }
    }

    @Test
    fun remoteDraftSurvivesAnOutageAndRequiresANewTapAfterTheSameGrantReturns() {
        AccessPage().use { page ->
            press("多模型协作")
            press("记录与隐私")
            press("也从汇总模型的输入中隐藏")
            val before = reads.toList()
            page.refresh(IOException("fixture offline"))
            ui.onNodeWithText("保存").assertIsNotEnabled()
            ui.onNodeWithText("在实例保存协作记录").assertIsOff()
            page.refresh()
            ui.onNodeWithText("保存").assertIsEnabled()
            assertEquals(before, reads.toList())
            assertTrue(writes.isEmpty())
            press("保存")
            waitFor("核对实例设置")
            val patch = JSONObject(writes.single().second).getJSONObject("config").getJSONObject("moa")
            assertEquals("full", patch.getString("privacy_filter"))
            assertFalse(patch.has("save_traces"))
        }
    }

    @Test
    fun compactEnlargedModelTabsKeepFullLabelsAndTheRequestedSelection() {
        val client = ModelAdvancedClient(origin, transport) { "work" }
        val width = mutableStateOf(320.dp)
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                Box(Modifier.widthIn(max = width.value)) {
                    HermesTheme {
                        ModelAdvancedSettingsScreen(client, prefs, "work", {}, initialTab = ModelAdvancedTab.MOA)
                    }
                }
            }
        }
        val selected = ModelAdvancedTab.MOA.label
        ui.onNodeWithText(selected).performScrollTo().assertIsSelected()
        val heights =
            ModelAdvancedTab.entries.map { tab ->
                val layouts = mutableListOf<TextLayoutResult>()
                ui.onNodeWithText(tab.label).performScrollTo().assertIsDisplayed()
                ui
                    .onNodeWithText(tab.label, useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val layout = layouts.single()
                val node = ui.onNodeWithText(tab.label, useUnmergedTree = true).fetchSemanticsNode()
                val detail =
                    "${tab.label} bounds=${node.boundsInRoot} size=${layout.size} constraints=${layout.layoutInput.constraints} " +
                        "paragraph=${layout.multiParagraph.width}×${layout.multiParagraph.height} " +
                        "overflow=${layout.didOverflowWidth}/${layout.didOverflowHeight} lines=${layout.lineCount} " +
                        "left=${layout.getLineLeft(0)} right=${layout.getLineRight(0)} " +
                        "bottom=${layout.getLineBottom(layout.lineCount - 1)} ellipsis=${layout.isLineEllipsized(0)}"
                assertFalse(detail, layout.hasVisualOverflow)
                assertEquals(detail, 1, layout.lineCount)
                assertFalse(detail, layout.isLineEllipsized(0))
                assertEquals(detail, tab.label.length, layout.getLineEnd(0, visibleEnd = true))
                assertTrue(detail, layout.getLineLeft(0) >= 0f && layout.getLineRight(0) <= layout.size.width)
                assertTrue(detail, layout.getLineBottom(0) <= layout.size.height)
                ui
                    .onNodeWithText(tab.label)
                    .fetchSemanticsNode()
                    .size.height
            }
        assertEquals(1, heights.distinct().size)
        ui.runOnIdle { width.value = 640.dp }
        ui.onNodeWithText(selected).performScrollTo().assertIsSelected()
        press(ModelAdvancedTab.PREFERENCES.label)
        ui.onNodeWithText(ModelAdvancedTab.PREFERENCES.label).assertIsSelected()
        assertTrue(writes.isEmpty())
    }

    private fun settings() {
        val client = ModelAdvancedClient(origin, transport) { "work" }
        ui.setContent { HermesTheme { ModelAdvancedSettingsScreen(client, prefs, "work", {}) } }
    }

    private fun openModelHost() {
        val client = LocalModelsClient(origin, transport, "work")
        ui.setContent { HermesTheme { LocalModelsScreen(client, onBack = {}) } }
        waitFor("查看实例模型")
    }

    private fun search() {
        openModelHost()
        press("查看实例模型")
        press("读取实例模型")
        waitFor("服务运行中")
        legacy.add("later/two.gguf")
        press("模型仓库")
        ui.onNodeWithTag("model-hub-query").performScrollTo().performTextReplacement("sample")
        ui.runOnIdle { assertFalse(reads.contains("/api/local-models/search")) }
        press("搜索")
        waitFor("demo/sample")
    }

    @Test
    fun localPreferencesEditOnlyTheSelectedProviderAndNeverProbeMetadata() {
        prefs.rememberBoth("one", "m", "low", "normal")
        settings()
        press("编辑")
        press("高")
        press("快速")
        press("保存")
        waitFor("已保存本机偏好。")
        ui.runOnIdle {
            assertEquals("high", prefs.get("one", "m")?.reasoningEffort)
            assertEquals("fast", prefs.get("one", "m")?.fastMode)
            assertEquals(null, prefs.get("two", "m"))
            assertTrue(reads.isEmpty() && writes.isEmpty())
        }
    }

    @Test
    fun aSuccessfulPutNeverEnablesTracingOrClaimsSavedUntilTheIndependentReadAgrees() {
        settings()
        ui.runOnIdle { assertTrue(reads.isEmpty()) }
        press("多模型协作")
        press("记录与隐私")
        waitFor("在实例保存协作记录")
        ui.onNodeWithText("在实例保存协作记录").assertIsOff()
        press("也从汇总模型的输入中隐藏")
        press("保存")
        press("核对实例设置")
        waitFor("实例设置与草稿不同。已保留改动，请核对后再保存。")
        ui.onNodeWithText("在实例保存协作记录").assertIsOff()
        ui.runOnIdle {
            val (path, raw) = writes.single()
            assertEquals("/api/config", path)
            val patch = JSONObject(raw).getJSONObject("config").getJSONObject("moa")
            assertEquals(1, patch.length())
            assertEquals("full", patch.getString("privacy_filter"))
            assertEquals(4, reads.count { it == "/api/config" })
            assertEquals(1, reads.count { it == "/api/config?include_defaults=false" })
        }
    }

    @Test
    fun theNormalizedExampleIsAbsentUntilTheUserCreatesTheirOwnPreset() {
        settings()
        press("多模型协作")
        waitFor("尚未保存预设。第一个预设将成为默认。")
        press("新建预设")
        waitFor("新建协作预设")
        press("取消")
        ui.runOnIdle {
            assertTrue(writes.isEmpty())
            assertEquals(1, reads.count { it == "/api/config?include_defaults=false" })
            assertEquals(1, reads.count { it == "/api/model/moa" })
        }
    }

    @Test
    fun openingCancellingAndSwitchingSectionsNeverMoveOldModelFiles() {
        openModelHost()
        ui.runOnIdle { assertTrue(reads.isEmpty()) }
        press("查看实例模型")
        press("取消")
        press("下载任务")
        waitFor("没有近期任务。安装和下载进度会显示在这里。")
        press("运行服务")
        ui.runOnIdle {
            assertEquals(listOf("old/one.gguf"), legacy.toList())
            assertTrue(shared.isEmpty())
            assertFalse(reads.contains("/api/local-models/status"))
        }
        press("查看实例模型")
        press("读取实例模型")
        waitFor("服务运行中")
        legacy.add("later/two.gguf")
        press("已下载")
        press("运行服务")
        ui.runOnIdle {
            assertEquals(listOf("old/one.gguf"), shared.toList())
            assertEquals(listOf("later/two.gguf"), legacy.toList())
            assertEquals(1, reads.count { it == "/api/local-models/status" })
            assertTrue(writes.isEmpty())
        }
    }

    @Test
    fun readingSharedFilesNeverImpliesConsentToDeleteThem() {
        openModelHost()
        press("查看实例模型")
        press("读取实例模型")
        waitFor("服务运行中")
        legacy.add("later/two.gguf")
        press("已下载")
        press("删除文件")
        press("取消")
        ui.runOnIdle {
            assertEquals(listOf("later/two.gguf"), legacy.toList())
            assertEquals(1, reads.count { it == "/api/local-models/status" })
            assertTrue(writes.isEmpty())
        }
        press("删除文件")
        press("读取并核对")
        waitFor("永久删除模型文件")
        press("取消")
        press("运行服务")
        ui.runOnIdle {
            assertEquals(listOf("old/one.gguf", "later/two.gguf"), shared.toList())
            assertEquals(2, reads.count { it == "/api/local-models/status" })
            assertTrue(writes.isEmpty())
        }
    }

    @Test
    fun repositoryQueriesAndSplitFileDownloadsEachNeedASeparateAction() {
        search()
        press("查看文件")
        waitFor("sample-00002-of-00002.gguf")
        press("下载到实例")
        press("取消")
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
        press("下载到实例")
        press("确认下载")
        waitFor("任务已完成。请核对模型和服务状态。")
        ui.runOnIdle {
            val (path, raw) = writes.single()
            assertEquals("/api/local-models/download-browsed", path)
            val body = JSONObject(raw)
            assertEquals("demo/sample", body.getString("repo"))
            assertEquals(2, body.getJSONArray("paths").length())
            assertEquals("sample-00001-of-00002.gguf", body.getJSONArray("paths").getString(0))
            assertEquals("sample-00002-of-00002.gguf", body.getJSONArray("paths").getString(1))
            assertEquals(1, reads.count { it == "/api/local-models/search" })
            assertEquals(1, reads.count { it == "/api/local-models/status" })
            assertEquals(listOf("later/two.gguf"), legacy.toList())
        }
    }

    @Test
    fun anIncompleteQuantNeedsAnExplicitRefreshAndNeverDownloadsOnRecovery() {
        search()
        missingPart = true
        press("查看文件")
        waitFor("分片不完整。请更新列表或选择其他版本。")
        ui.onNode(hasText("下载到实例") and isEnabled()).assertDoesNotExist()
        missingPart = false
        press("更新文件列表")
        waitFor("sample-00002-of-00002.gguf")
        ui.onNode(hasText("下载到实例") and isEnabled()).assertExists()
        ui.runOnIdle {
            assertTrue(writes.isEmpty())
            assertEquals(2, reads.count { it == "/api/local-models/search/files" })
        }
    }

    @Test
    fun revokedRepositoryAccessClearsStaleRowsAndCannotStartADownload() {
        search()
        revoked = true
        press("查看文件")
        waitFor("登录或访问权限已变化。请重新打开。")
        ui.onNodeWithText("demo/sample").assertDoesNotExist()
        ui.onNodeWithText("下载到实例").assertDoesNotExist()
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
    }
}
