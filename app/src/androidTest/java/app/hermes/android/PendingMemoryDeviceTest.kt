package app.hermes.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.hermes.android.designsystem.HermesTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONArray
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

class PendingMemoryDeviceTest {
    @get:Rule val ui = createComposeRule()

    private val server = MockWebServer()
    private lateinit var http: OkHttpClient
    private lateinit var client: MemoryEditorClient

    private fun reply(body: String) = server.enqueue(MockResponse().setBody(body))

    private fun enqueueOverview(pendingCount: Int = 2) {
        reply("""{"active":"","providers":[],"builtin_files":{"memory":10,"user":5},"pending_count":$pendingCount}""")
        reply("""{"memory":{"write_approval":false}}""")
        reply("""{"nodes":[],"memory":[]}""")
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
        client =
            MemoryEditorClient("https://127.0.0.1:${server.port}/".toHttpUrl(), http) {
                NativeAccountIdentity("device-user", "nous")
            }
    }

    @After
    fun close() {
        server.close()
    }

    private fun awaitText(text: String) {
        ui.waitUntil(timeoutMillis = 10_000L) {
            ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun entryShowsWhenPendingCountPositiveEvenWithoutWriteApprovalAndWarnsOnMixedBatch() {
        enqueueOverview(pendingCount = 2)
        val pendingList =
            JSONObject()
                .put("write_approval", false)
                .put(
                    "items",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("id", "deadbeef")
                                .put("origin", "foreground")
                                .put("target", "user")
                                .put("action", "batch")
                                .put("stale", false)
                                .put("unpinned", false)
                                .put(
                                    "operations",
                                    JSONArray()
                                        .put(JSONObject().put("action", "add").put("target", "user").put("new_text", "称呼：小陈"))
                                        .put(JSONObject().put("action", "add").put("target", "memory").put("new_text", "额外记忆")),
                                ),
                        ).put(
                            JSONObject()
                                .put("id", "00112233")
                                .put("origin", "background_review")
                                .put("target", "memory")
                                .put("action", "add")
                                .put("stale", true)
                                .put("unpinned", false)
                                .put(
                                    "operations",
                                    JSONArray().put(
                                        JSONObject().put("action", "add").put("target", "memory").put("new_text", "过期项"),
                                    ),
                                ),
                        ),
                ).toString()
        reply(pendingList)
        // Batch approve excludes stale item 00112233 and warns even on ok=true.
        reply("""{"ok":true,"applied":1,"failed":[],"warnings":["deadbeef: check later"],"remaining":1}""")
        reply(
            """{"write_approval":false,"items":[{"id":"00112233","origin":"background_review","target":"memory",""" +
                """"action":"add","stale":true,"unpinned":false,"operations":[{"action":"add","target":"memory","new_text":"过期项"}]}]}""",
        )
        enqueueOverview(pendingCount = 1)

        ui.setContent {
            HermesTheme {
                MemoryEditorScreen("alpha", client)
            }
        }
        ui.waitUntil(timeoutMillis = 10_000L) {
            ui.onAllNodesWithTag("memory-open-pending").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("待审写入 (2)").assertIsDisplayed().performClick()
        awaitText("服务端按 ID 整批生效")
        ui
            .onNode(hasText("整批批准") and hasAnyAncestor(hasTestTag("pending-memory-item-deadbeef")))
            .assertIsEnabled()
        ui
            .onNode(hasText("批准") and hasAnyAncestor(hasTestTag("pending-memory-item-00112233")))
            .assertIsNotEnabled()
        ui
            .onNode(hasText("丢弃") and hasAnyAncestor(hasTestTag("pending-memory-item-00112233")))
            .assertIsEnabled()

        // Mixed-batch single approve opens explicit confirmation first.
        ui
            .onNode(hasText("整批批准") and hasAnyAncestor(hasTestTag("pending-memory-item-deadbeef")))
            .performClick()
        awaitText("确认整批批准（deadbeef）")
        ui.onNodeWithText("取消").performClick()

        // Batch approve only sends approvable id deadbeef, never stale 00112233, and confirms because deadbeef is a mixed batch.
        ui.onNodeWithText("批准当前可批准项 (1)").performClick()
        awaitText("确认批量批准 1 项（含复合修改）")
        ui.onNodeWithText("仍整批批准").performClick()
        awaitText("deadbeef: check later")
        ui.waitUntil(timeoutMillis = 10_000L) { server.requestCount >= 6 }
        val requests = List(6) { requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
        val approveReq = requests[4]
        assertEquals("POST", approveReq.method)
        assertEquals("/api/memory/pending/all/approve?profile=alpha", approveReq.path)
        val ids = JSONObject(approveReq.body.readUtf8()).getJSONArray("ids")
        assertEquals(listOf("deadbeef"), List(ids.length()) { ids.getString(it) })
        assertTrue(requests[3].path?.startsWith("/api/memory/pending?profile=alpha") == true)
    }

    @Test
    fun legacy404FallsBackToReadOnlyPendingCommandWithoutBareApprove() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"detail":"not found"}"""))
        var legacyTapped = false
        ui.setContent {
            HermesTheme {
                PendingMemoryReviewSheet(
                    profile = "alpha",
                    client = client,
                    onApplied = {},
                    onRemainingChanged = {},
                    onLegacyPendingCommand = { legacyTapped = true },
                    onAccessDenied = {},
                    onDismiss = {},
                )
            }
        }
        awaitText("当前服务端暂不支持结构化待审记忆队列")
        ui.onNodeWithText("/memory approve", substring = true).assertDoesNotExist()
        ui.onNodeWithText("发送或复制 /memory pending").performClick()
        ui.runOnIdle { assertTrue(legacyTapped) }
    }
}
