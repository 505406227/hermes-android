package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real sheet and request builders. All responses are local, including the two mutation endpoints. */
class SkillHubActionRaceDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private val calls = CopyOnWriteArrayList<Request>()
    private val bodies = CopyOnWriteArrayList<JSONObject>()
    private val done = AtomicInteger()
    private val release = CountDownLatch(1)
    private val profile = mutableStateOf("alpha")
    private var installed = false
    private val http =
        OkHttpClient
            .Builder()
            .eventListener(
                object : EventListener() {
                    override fun callStart(call: Call) {
                        calls.add(call.request())
                    }
                },
            ).addInterceptor { chain ->
                val request = chain.request()
                val item = """{"name":"Demo","identifier":"catalog/demo","installed":$installed}"""
                val body =
                    when (request.url.encodedPath) {
                        "/api/skills/hub/sources" -> """{"featured":[$item]}"""
                        "/api/skills/hub/search" -> """{"results":[$item]}"""
                        "/api/skills/hub/install", "/api/skills/hub/uninstall" -> {
                            val buffer = Buffer()
                            requireNotNull(request.body).writeTo(buffer)
                            bodies.add(JSONObject(buffer.readUtf8()))
                            release.await(15, TimeUnit.SECONDS)
                            """{"ok":true,"pid":7}"""
                        }
                        else -> "{}"
                    }
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()

    @After
    fun close() {
        release.countDown()
        http.dispatcher.cancelAll()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun mount(alreadyInstalled: Boolean) {
        installed = alreadyInstalled
        val client =
            CapabilityManagementClient(
                "https://skills.invalid/".toHttpUrl(),
                http,
                identity = { NativeAccountIdentity("fixture", "test") },
            )
        ui.setContent {
            HermesTheme {
                val currentProfile = profile.value
                SkillHubBrowseSheet(
                    profile = currentProfile,
                    client = client,
                    isCurrentTarget = { profile.value == currentProfile },
                    onInstalled = { done.incrementAndGet() },
                    onDismiss = { error("Unexpected dismissal") },
                )
            }
        }
    }

    private fun clickButton(label: String): () -> Boolean =
        checkNotNull(
            ui
                .onNodeWithText(label)
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action,
        )

    private fun action(): () -> Boolean {
        val row = ui.onNodeWithText(if (installed) "卸载" else "安装")
        ui.waitUntil(5_000L) { runCatching { row.assertIsEnabled() }.isSuccess }
        return checkNotNull(row.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
    }

    private fun assertOnlyCurrentAction(expectedBot: String) {
        val current = action()
        ui.runOnIdle {
            assertTrue(current())
            assertTrue(current())
        }
        ui.waitUntil(5_000L) { bodies.isNotEmpty() }
        ui.waitForIdle()
        val post = calls.single { it.method == "POST" }
        val endpoint = if (installed) "uninstall" else "install"
        assertEquals("/api/skills/hub/$endpoint", post.url.encodedPath)
        assertEquals(expectedBot, post.url.queryParameter("profile"))
        val body = bodies.single()
        assertEquals(expectedBot, body.getString("profile"))
        if (installed) assertEquals("Demo", body.getString("name")) else assertEquals("catalog/demo", body.getString("identifier"))
        release.countDown()
        ui.waitUntil(5_000L) { done.get() == 1 }
        ui.waitForIdle()
        assertEquals(1, done.get())
        assertEquals(1, calls.count { it.method == "POST" })
    }

    private fun replaceResults(alreadyInstalled: Boolean) {
        mount(alreadyInstalled)
        val previous = action()
        val search = clickButton("搜索")
        ui.runOnIdle {
            // Same-frame attached race: starting a search clears entries before Compose removes the row.
            assertTrue(search())
            assertTrue(previous())
        }
        ui.waitForIdle()
        assertTrue(calls.none { it.method != "GET" })
        ui.onNodeWithTag("skill-hub-search-input").performTextReplacement("demo")
        ui.onNodeWithText("Demo").assertDoesNotExist()
        ui.onNodeWithText("搜索").performClick()
        ui.waitUntil(5_000L) { calls.any { it.url.queryParameter("q") == "demo" } }
        // The response is deliberately equal to the original row. This is a distinct search.
        assertOnlyCurrentAction("alpha")
    }

    @Test
    fun sameIdentifierInANewSearchCannotReuseAnOldInstallTap() = replaceResults(false)

    @Test
    fun sameIdentifierInANewSearchCannotReuseAnOldUninstallTap() = replaceResults(true)

    @Test
    fun switchingBotsCannotSendAnOldTapEvenIfBothBotsRemainAuthorized() {
        mount(false)
        val previous = action()
        ui.runOnIdle {
            // Same-frame attached race: bot switches before recomposition detaches the old row.
            profile.value = "beta"
            assertTrue(previous())
        }
        ui.waitUntil(5_000L) { calls.any { it.url.queryParameter("profile") == "beta" } }
        assertTrue(calls.none { it.method != "GET" })
        assertOnlyCurrentAction("beta")
    }

    @Test
    fun sameIdentifierNewSearchResultInstanceRejectsOldEntryGate() {
        var current = true
        val gate = SkillHubMutationGate { current }
        val old =
            SkillHubEntry(
                name = "Demo",
                description = "demo",
                source = "official",
                identifier = "catalog/demo",
                trustLevel = "trusted",
            )
        val replacement = old.copy()
        assertEquals(old, replacement)
        assertNotSame(old, replacement)
        gate.entries = listOf(old)
        assertTrue(gate.canStart(old))
        gate.entries = listOf(replacement)
        assertFalse(gate.canStart(old))
        assertTrue(gate.canStart(replacement))
        gate.busyId = replacement.identifier
        assertFalse(gate.canStart(replacement, expectIdle = true))
        assertTrue(gate.canStart(replacement, expectIdle = false))
        gate.busyId = null
        current = false
        assertFalse(gate.canStart(replacement))
        current = true
        gate.active = false
        assertFalse(gate.canStart(replacement, expectIdle = false))
    }
}
