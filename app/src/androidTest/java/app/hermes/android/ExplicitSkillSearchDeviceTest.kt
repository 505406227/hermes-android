package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import app.hermes.android.designsystem.HermesTheme
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ExplicitSkillSearchDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private val requests = CopyOnWriteArrayList<Request>()
    private val blocked = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val holdNext = AtomicBoolean(false)
    private val cancellations = CopyOnWriteArrayList<Request>()
    private var rejectHeld = false
    private val http =
        OkHttpClient
            .Builder()
            .eventListener(
                object : EventListener() {
                    override fun callStart(call: Call) {
                        requests.add(call.request())
                    }

                    override fun canceled(call: Call) {
                        cancellations.add(call.request())
                    }
                },
            ).addInterceptor { chain ->
                val held = holdNext.compareAndSet(true, false)
                if (held) {
                    blocked.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
                val body =
                    if (held) {
                        """{"results":[{"name":"旧结果","identifier":"obsolete"}]}"""
                    } else {
                        """{"results":[]}"""
                    }
                Response
                    .Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(if (held && rejectHeld) 503 else 200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()

    @After
    fun cleanup() {
        release.countDown()
        http.dispatcher.cancelAll()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    @Test
    fun deepLinkTypingImeAndClearNeverSubmitAndTheButtonUsesOnlyTheDisplayedSource() {
        val client =
            CapabilityManagementClient(
                "https://skills.invalid/".toHttpUrl(),
                http,
                identity = { NativeAccountIdentity("fixture", "test") },
            )
        ui.setContent {
            HermesTheme {
                SkillHubBrowseSheet(
                    profile = "alpha",
                    client = client,
                    initial = HermesDeepLink.SkillInstall("example", "catalog", "alpha"),
                    onInstalled = { error("Unexpected install") },
                    onDismiss = { error("Unexpected dismissal") },
                )
            }
        }
        val input = ui.onNodeWithTag("skill-hub-search-input")
        ui.onNodeWithText("外部链接 · example · catalog。请搜索并核对来源。").assertExists()
        input.performClick()
        input.performImeAction()
        ui.runOnIdle { assertTrue(requests.isEmpty()) }
        ui.onNodeWithText("搜索").performClick()
        awaitEmptyResult()
        val first = requests.single()
        assertEquals("GET", first.method)
        assertEquals("/api/skills/hub/search", first.url.encodedPath)
        assertEquals("alpha", first.url.queryParameter("profile"))
        assertEquals("official", first.url.queryParameter("source"))
        assertEquals("example", first.url.queryParameter("q"))
        assertEquals("50", first.url.queryParameter("limit"))

        ui.onNodeWithContentDescription("清空搜索").performClick()
        input.performClick()
        input.performTextReplacement("changed")
        ui.onNodeWithText("已修改名称。将在全部来源搜索。").assertExists()
        input.performImeAction()
        ui.runOnIdle { assertEquals(1, requests.size) }
        ui.onNodeWithText("搜索").performClick()
        awaitEmptyResult()
        assertEquals(2, requests.size)
        val second = requests.last()
        assertEquals("GET", second.method)
        assertEquals("/api/skills/hub/search", second.url.encodedPath)
        assertEquals("alpha", second.url.queryParameter("profile"))
        assertEquals("all", second.url.queryParameter("source"))
        assertEquals("changed", second.url.queryParameter("q"))
        assertEquals("20", second.url.queryParameter("limit"))
    }

    private fun fixtureClient(account: String) =
        CapabilityManagementClient(
            "https://skills.invalid/".toHttpUrl(),
            http,
            identity = { NativeAccountIdentity(account, "test") },
        )

    private fun openBlockedSheet(
        deepLink: Boolean,
        reject: Boolean = false,
    ): () -> Unit {
        val client = mutableStateOf(fixtureClient("original"))
        val initial = if (deepLink) HermesDeepLink.SkillInstall("example", "catalog", "alpha") else null
        rejectHeld = reject
        holdNext.set(true)
        ui.setContent {
            HermesTheme {
                SkillHubBrowseSheet(
                    profile = "alpha",
                    client = client.value,
                    initial = initial,
                    onInstalled = { error("Unexpected install") },
                    onDismiss = { error("Unexpected dismissal") },
                )
            }
        }
        if (deepLink) {
            ui.onNodeWithTag("skill-hub-search-input").performTextReplacement("alpha-query")
            ui.onNodeWithText("搜索").performClick()
        }
        ui.waitUntil(5_000L) { blocked.count == 0L }
        assertTrue(requests.isNotEmpty())
        return { ui.runOnIdle { client.value = fixtureClient("other") } }
    }

    private fun finishBlockedRead() {
        ui.waitUntil(5_000L) { cancellations.isNotEmpty() }
        assertEquals(requests.first().url, cancellations.single().url)
        release.countDown()
        ui.waitUntil(5_000L) { http.dispatcher.runningCallsCount() == 0 }
        ui.waitForIdle()
        ui.onNodeWithText("旧结果").assertDoesNotExist()
        ui.onNodeWithText("搜索失败。检查连接后重试。").assertDoesNotExist()
        ui.onNodeWithText("搜索").assertIsEnabled()
    }

    @Test
    fun slowRecommendationFailureDoesNotBlockAnExplicitSearch() {
        openBlockedSheet(deepLink = false, reject = true)
        assertEquals("/api/skills/hub/sources", requests.single().url.encodedPath)
        ui.onNodeWithTag("skill-hub-search-input").performTextReplacement("new")
        ui.onNodeWithText("搜索").assertIsEnabled().performClick()
        awaitEmptyResult()
        assertEquals("new", requests.last().url.queryParameter("q"))
        finishBlockedRead()
        ui.onNodeWithText("本次结果没有匹配项。请核对名称和来源。").assertExists()
        assertEquals(2, requests.size)
    }

    @Test
    fun returningToTheSameTextDoesNotReviveAnOldSearch() {
        openBlockedSheet(deepLink = true)
        val input = ui.onNodeWithTag("skill-hub-search-input")
        input.performTextReplacement("beta-query")
        input.performTextReplacement("alpha-query")
        finishBlockedRead()
        assertEquals(1, requests.size)
        ui.onNodeWithText("搜索").performClick()
        awaitEmptyResult()
        assertEquals(2, requests.size)
    }

    @Test
    fun clearingAQueryCancelsItsReadWithoutLoadingRecommendations() {
        openBlockedSheet(deepLink = true, reject = true)
        ui.onNodeWithContentDescription("清空搜索").performClick()
        finishBlockedRead()
        assertEquals(1, requests.size)
    }

    @Test
    fun sameProfileOnAnotherAccountDiscardsAnInFlightSearch() {
        val switchAccount = openBlockedSheet(deepLink = true)
        switchAccount()
        finishBlockedRead()
        ui.onNodeWithText("外部链接 · example · catalog。请搜索并核对来源。").assertExists()
        assertEquals(1, requests.size)
    }

    private fun awaitEmptyResult() {
        ui.waitUntil(5_000L) {
            runCatching { ui.onNodeWithText("本次结果没有匹配项。请核对名称和来源。").assertExists() }.isSuccess
        }
    }
}
