package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import app.hermes.android.designsystem.HermesTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

class MemoryDetailDeviceTest {
    @get:Rule val ui = createComposeRule()

    private val fingerprint = "a1b2c3d4e5f6"
    private val nodeId = "memory:memory:0:$fingerprint"
    private val server = MockWebServer()
    private lateinit var http: OkHttpClient
    private var profile by mutableStateOf("alpha")
    private var client by mutableStateOf<MemoryEditorClient?>(null)

    private fun newClient() =
        MemoryEditorClient("https://127.0.0.1:${server.port}/".toHttpUrl(), http) {
            NativeAccountIdentity("device-user", "nous")
        }

    private fun reply(body: String) = server.enqueue(MockResponse().setBody(body))

    private fun overview(title: String) {
        reply("{}")
        reply("{}")
        reply(
            """
            {
              "nodes":[{"id":"$nodeId","label":"$title","kind":"memory","memorySource":"memory"}],
              "memory":[{"source":"memory","title":"$title","body":"截短预览","fingerprint":"$fingerprint"}]
            }
            """.trimIndent(),
        )
    }

    private fun assertTarget(
        request: RecordedRequest,
        method: String,
        expectedProfile: String = "alpha",
    ) {
        val url = requireNotNull(request.requestUrl)
        assertEquals(method, request.method)
        assertEquals("/api/learning/node", url.encodedPath)
        assertEquals(expectedProfile, url.queryParameter("profile"))
        if (method == "GET") {
            assertEquals(nodeId, url.queryParameter("id"))
        } else {
            val body = JSONObject(request.body.clone().readUtf8())
            assertEquals(nodeId, body.getString("id"))
            assertEquals(expectedProfile, body.getString("profile"))
        }
    }

    @Before
    fun start() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val keys = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        http =
            OkHttpClient
                .Builder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                .protocols(listOf(Protocol.HTTP_1_1))
                .proxy(Proxy.NO_PROXY)
                .build()
        server.useHttps(keys.sslSocketFactory(), false)
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        client = newClient()
        overview("第一条")
        ui.setContent {
            HermesTheme {
                MemoryEditorScreen(profile, requireNotNull(client))
            }
        }
    }

    @After
    fun close() {
        server.close()
    }

    private fun awaitText(text: String) {
        ui.waitUntil(timeoutMillis = 10_000L) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun open(title: String) {
        ui.waitUntil(timeoutMillis = 10_000L) { ui.onAllNodesWithTag("memory-list").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("memory-list").performScrollToNode(hasText(title))
        ui.onNodeWithText(title).assertIsDisplayed().performClick()
    }

    private fun assertDraft(expected: String) {
        ui.waitUntil(timeoutMillis = 10_000L) { ui.onAllNodesWithTag("memory-entry-content").fetchSemanticsNodes().isNotEmpty() }
        val field = ui.onNodeWithTag("memory-entry-content").assertIsDisplayed().fetchSemanticsNode()
        assertEquals(expected, field.config[SemanticsProperties.EditableText].text)
    }

    private fun assertLocked() {
        ui.onNodeWithTag("memory-entry-content").assertDoesNotExist()
        ui.onNodeWithText("删除条目").assertDoesNotExist()
        ui.onNodeWithText("保存").assertDoesNotExist()
    }

    @Test
    fun explicitRetryRequiresVerifiedDetailAndNeverSubstitutesThePreview() {
        try {
            open("第一条")
            awaitText("正在读取记忆正文")
            assertLocked()
        } finally {
            server.enqueue(MockResponse().setResponseCode(503).setBody("{}"))
        }
        val details =
            listOf(
                """{"ok":false,"id":"$nodeId","kind":"memory","content":"拒绝"}""",
                """{"ok":true,"id":"other","kind":"memory","content":"其他条目"}""",
                """{"ok":true,"id":"$nodeId","kind":"skill","content":"技能"}""",
                """{"ok":true,"id":"$nodeId","kind":"memory","content":""}""",
            )
        for (detail in details) {
            awaitText("重新读取正文")
            assertLocked()
            reply(detail)
            ui.onNodeWithText("重新读取正文").performClick()
        }
        assertDraft("")
        ui.onNodeWithText("保存").assertIsNotEnabled()
        assertEquals(8, server.requestCount)
        repeat(8) { index ->
            val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertEquals("GET", request.method)
            if (index >= 3) assertTarget(request, "GET")
        }
    }

    @Test
    fun rejectedWritesKeepDraftAndOnlyConfirmedSuccessReloads() {
        reply("""{"ok":true,"kind":"memory","id":"$nodeId","content":"完整原文"}""")
        reply("""{"ok":false,"message":"保存未通过"}""")
        reply("""{"ok":false,"message":"删除未通过"}""")
        reply("""{"ok":true}""")
        overview("更新结果")
        open("第一条")
        assertDraft("完整原文")
        ui.onNodeWithTag("memory-entry-content").performTextReplacement("用户草稿")
        ui.onNodeWithText("保存").performClick()
        awaitText("保存未通过")
        assertDraft("用户草稿")
        ui.onNodeWithText("删除条目").performClick()
        ui.onNodeWithText("返回编辑").performClick()
        assertDraft("用户草稿")
        assertEquals(5, server.requestCount)
        ui.onNodeWithText("删除条目").performClick()
        ui.onNodeWithText("确认删除").performClick()
        awaitText("删除未通过")
        assertDraft("用户草稿")
        ui.onNodeWithText("保存").performClick()
        ui.waitUntil(timeoutMillis = 10_000L) { server.requestCount == 10 }
        ui.waitUntil(timeoutMillis = 10_000L) { ui.onAllNodesWithTag("memory-list").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("memory-list").performScrollToNode(hasText("更新结果"))
        ui.onNodeWithTag("memory-entry-content").assertDoesNotExist()
        val requests = List(10) { requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
        assertEquals(listOf("PUT", "DELETE", "PUT"), requests.slice(4..6).map { it.method })
        assertTarget(requests[3], "GET")
        for (index in 4..6) {
            assertTarget(requests[index], if (index == 5) "DELETE" else "PUT")
            val body = JSONObject(requests[index].body.readUtf8())
            assertEquals("alpha", body.getString("profile"))
            assertEquals(nodeId, body.getString("id"))
            if (index != 5) assertEquals("用户草稿", body.getString("content"))
        }
    }

    @Test
    fun accessLossDropsDetailAndGraphAndRequiresManualRetry() {
        reply("""{"ok":true,"kind":"memory","id":"$nodeId","content":"敏感正文"}""")
        server.enqueue(MockResponse().setResponseCode(403).setBody("{}"))
        open("第一条")
        assertDraft("敏感正文")
        ui.onNodeWithTag("memory-entry-content").performTextReplacement("敏感修改")
        ui.onNodeWithText("保存").performClick()
        awaitText("当前无法访问这份记忆，请检查登录状态和助手权限。")
        assertLocked()
        ui.onNodeWithTag("memory-list").assertDoesNotExist()
        ui.onNodeWithText("截短预览").assertDoesNotExist()
        ui.onNodeWithText("重试").assertIsDisplayed()
        assertEquals(5, server.requestCount)
        val requests = List(5) { requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
        assertTarget(requests[3], "GET")
        assertTarget(requests[4], "PUT")
    }

    private fun openLegacy(content: String) {
        server.enqueue(MockResponse().setResponseCode(403).setBody("{}"))
        open("第一条")
        awaitText("当前无法访问这份记忆，请检查登录状态和助手权限。")
        reply("{}")
        reply("{}")
        reply(
            """
            {
              "nodes":[{"id":"memory:memory:0","label":"旧标题","kind":"memory","memorySource":"memory"}],
              "memory":[{"source":"memory","title":"旧标题","body":"旧标题：预览"}]
            }
            """.trimIndent(),
        )
        legacyDetail(content)
        ui.onNodeWithText("重试").performClick()
        open("旧标题")
    }

    private fun legacyDetail(content: String) {
        reply("""{"ok":true,"kind":"memory","id":"memory:memory:0","content":"$content"}""")
    }

    private fun assertReadOnlyDraft() {
        awaitText("重新加载列表")
        ui.onNodeWithText("删除条目").assertDoesNotExist()
        ui.onNodeWithText("保存").assertDoesNotExist()
        val field = ui.onNodeWithTag("memory-entry-content").fetchSemanticsNode().config
        assertEquals("保留草稿", field[SemanticsProperties.EditableText].text)
        val input = ui.onNodeWithTag("memory-entry-content")
        input.performSemanticsAction(SemanticsActions.SetSelection) { select -> assertTrue(select(0, 4, false)) }
        assertTrue(input.fetchSemanticsNode().config.contains(SemanticsActions.CopyText))
    }

    @Test
    fun legacyPositionReusedBeforeOpenDoesNotExposeTheReplacement() {
        openLegacy("另一条正文")
        awaitText("重新加载列表")
        assertLocked()
        assertEquals(8, server.requestCount)
    }

    @Test
    fun legacySaveChecksTheFullOriginalEvenWhenThePreviewIsUnchanged() {
        openLegacy("旧标题：预览原文")
        assertDraft("旧标题：预览原文")
        legacyDetail("旧标题：预览另一条")
        ui.onNodeWithTag("memory-entry-content").performTextReplacement("保留草稿")
        ui.onNodeWithText("保存").performClick()
        assertReadOnlyDraft()
        assertEquals(9, server.requestCount)
        repeat(9) { assertEquals("GET", server.takeRequest(5, TimeUnit.SECONDS)?.method) }
    }

    @Test
    fun unchangedLegacyPositionCanStillBeSaved() {
        openLegacy("旧标题：预览原文")
        assertDraft("旧标题：预览原文")
        legacyDetail("旧标题：预览原文")
        reply("""{"ok":true}""")
        overview("刷新结果")
        ui.onNodeWithTag("memory-entry-content").performTextReplacement("新正文")
        ui.onNodeWithText("保存").performClick()
        ui.waitUntil(timeoutMillis = 10_000L) { server.requestCount == 13 }
        val requests = List(13) { requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
        assertEquals("GET", requests[8].method)
        assertEquals("memory:memory:0", requests[8].requestUrl?.queryParameter("id"))
        assertEquals("PUT", requests[9].method)
        val body = JSONObject(requests[9].body.readUtf8())
        assertEquals("memory:memory:0", body.getString("id"))
        assertEquals("新正文", body.getString("content"))
    }

    @Test
    fun uncertainLegacyDeleteCannotDeleteTheNextOccupant() {
        openLegacy("旧标题：预览原文")
        assertDraft("旧标题：预览原文")
        legacyDetail("旧标题：预览原文")
        server.enqueue(MockResponse().setResponseCode(202).setBody("""{"ok":true}"""))
        ui.onNodeWithTag("memory-entry-content").performTextReplacement("保留草稿")
        ui.onNodeWithText("删除条目").performClick()
        ui.onNodeWithText("确认删除").performClick()
        assertReadOnlyDraft()
        overview("刷新结果")
        ui.onNodeWithText("重新加载列表").performClick()
        ui.waitUntil(timeoutMillis = 10_000L) { server.requestCount == 13 }
        ui.waitUntil(timeoutMillis = 10_000L) { ui.onAllNodesWithTag("memory-list").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("memory-list").performScrollToNode(hasText("刷新结果"))
        val requests = List(13) { requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
        assertEquals(listOf("DELETE"), requests.map { it.method }.filter { it != "GET" })
        assertEquals("memory:memory:0", requests[8].requestUrl?.queryParameter("id"))
        assertEquals("memory:memory:0", JSONObject(requests[9].body.readUtf8()).getString("id"))
    }

    @Test
    fun conflictingLegacyCardStaysReadOnlyUntilRefreshed() {
        server.enqueue(MockResponse().setResponseCode(403).setBody("{}"))
        open("第一条")
        awaitText("当前无法访问这份记忆，请检查登录状态和助手权限。")
        reply("{}")
        reply("{}")
        reply(
            """
            {
              "nodes":[{"id":"$nodeId","label":"另一条","kind":"memory","memorySource":"memory"}],
              "memory":[{"source":"memory","title":"旧标题","body":"旧预览"}]
            }
            """.trimIndent(),
        )
        ui.onNodeWithText("重试").performClick()
        ui.waitUntil(timeoutMillis = 10_000L) { ui.onAllNodesWithTag("memory-list").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("memory-list").performScrollToNode(hasText("旧标题"))
        ui.onNodeWithText("旧标题").assertIsNotEnabled()
        ui.onNodeWithText("条目标识不一致，请刷新后再编辑。").assertExists()
        assertLocked()
        assertEquals(7, server.requestCount)
    }

    @Test
    fun deniedReadRemovesEntriesUntilManualReloadAndConfirmedDeleteRefreshes() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("{}"))
        open("第一条")
        awaitText("当前无法访问这份记忆，请检查登录状态和助手权限。")
        assertLocked()
        assertEquals(4, server.requestCount)
        overview("重读结果")
        reply("""{"ok":true,"kind":"memory","id":"$nodeId","content":"已核实正文"}""")
        reply("""{"ok":true}""")
        repeat(3) { reply("{}") }
        ui.onNodeWithText("重试").performClick()
        open("重读结果")
        assertDraft("已核实正文")
        ui.onNodeWithText("删除条目").performClick()
        assertEquals(8, server.requestCount)
        ui.onNodeWithText("确认删除").performClick()
        ui.waitUntil(timeoutMillis = 10_000L) { server.requestCount == 12 }
        ui.waitUntil(timeoutMillis = 10_000L) { ui.onAllNodesWithTag("memory-list").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("memory-list").performScrollToNode(hasText("MEMORY.md 当前暂无记忆条目"))
        ui.onNodeWithText("重读结果").assertDoesNotExist()
        val requests = List(12) { requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
        assertTarget(requests[3], "GET")
        assertTarget(requests[7], "GET")
        assertTarget(requests[8], "DELETE")
        assertEquals("DELETE", requests[8].method)
        assertEquals(nodeId, JSONObject(requests[8].body.readUtf8()).getString("id"))
    }

    @Test
    fun replacedClientAndProfileDiscardSameIdEditor() {
        reply("""{"ok":true,"kind":"memory","id":"$nodeId","content":"旧客户端"}""")
        open("第一条")
        assertDraft("旧客户端")
        overview("新客户端")
        val next = newClient()
        ui.runOnIdle { client = next }
        assertLocked()
        server.enqueue(
            MockResponse()
                .setBody("""{"ok":true,"kind":"memory","id":"$nodeId","content":"迟到的原文"}""")
                .setBodyDelay(2, TimeUnit.SECONDS),
        )
        open("新客户端")
        ui.waitUntil(timeoutMillis = 10_000L) { server.requestCount == 8 }
        overview("第二份资料")
        reply("""{"ok":true,"kind":"memory","id":"$nodeId","content":"新资料正文"}""")
        ui.runOnIdle { profile = "beta" }
        open("第二份资料")
        assertDraft("新资料正文")
        val requests = List(12) { requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
        assertTrue(requests.takeLast(4).all { it.requestUrl?.queryParameter("profile") == "beta" })
        assertTrue(requests.all { it.method == "GET" })
        assertTarget(requests[3], "GET")
        assertTarget(requests[7], "GET")
        assertTarget(requests[11], "GET", "beta")
    }
}
