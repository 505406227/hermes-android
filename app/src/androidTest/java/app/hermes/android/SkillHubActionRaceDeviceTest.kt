package app.hermes.android

import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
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
    private val access = mutableStateOf(true)
    private val navigation = MobileNavigation(HomePage.Chat).apply { overlay = NavigationOverlay.Page(ParityRoute.Plugins) }
    private val readStarted = CountDownLatch(1)
    private val nextStarted = CountDownLatch(1)
    private val releaseNext = CountDownLatch(1)
    private val reads = AtomicInteger()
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
                        "/api/skills/hub/preview", "/api/skills/hub/scan" -> {
                            val old = reads.getAndIncrement() == 0
                            val marker = if (old) "Old" else "New"
                            val started = if (old) readStarted else nextStarted
                            val pending = if (old) release else releaseNext
                            started.countDown()
                            check(pending.await(20, TimeUnit.SECONDS))
                            """{"name":"$marker","identifier":"catalog/demo","skill_md":"$marker preview","summary":"$marker result"}"""
                        }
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
        releaseNext.countDown()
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
                val page = navigation.overlay as? NavigationOverlay.Page ?: return@HermesTheme
                val allowed = access.value
                key(page) {
                    SkillHubBrowseSheet(
                        profile = currentProfile,
                        client = client,
                        isCurrentTarget = { navigation.overlay === page && profile.value == currentProfile && allowed },
                        onInstalled = { done.incrementAndGet() },
                        onDismiss = { if (navigation.overlay === page) navigation.overlay = null },
                    )
                }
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
    fun sameBotNewOpeningRejectsAttachedOldSearchAndInstall() {
        mount(false)
        val install = action()
        val search = clickButton("搜索")
        val before = calls.size
        ui.runOnIdle {
            // Still the same authorized profile and URL, but a distinct opening.
            navigation.overlay = NavigationOverlay.Page(ParityRoute.Plugins)
            assertTrue(install())
            assertTrue(search())
        }
        ui.waitUntil(5_000L) { calls.size > before }
        action()
        assertEquals(before + 1, calls.size)
        assertTrue(calls.all { it.method == "GET" })
        assertOnlyCurrentAction("alpha")
    }

    @Test
    fun replacingTheAccessCallbackLocksTheCurrentResultsEvenWithoutANewProfile() {
        mount(true)
        action()
        val before = calls.size
        ui.runOnIdle { access.value = false }
        ui.onNodeWithText("助手或访问权限已变化，请重新打开技能市场。").assertExists()
        ui.onNodeWithText("卸载").assertDoesNotExist()
        ui.onNodeWithText("搜索").assertDoesNotExist()
        ui.runOnIdle { access.value = true }
        ui.onNodeWithText("助手或访问权限已变化，请重新打开技能市场。").assertExists()
        ui.onNodeWithText("卸载").assertDoesNotExist()
        ui.waitForIdle()
        assertEquals(before, calls.size)
        assertEquals(0, done.get())
        ui.onNodeWithText("关闭").performClick()
        ui.onNodeWithText("技能市场").assertDoesNotExist()
        ui.runOnIdle { navigation.overlay = NavigationOverlay.Page(ParityRoute.Plugins) }
        assertOnlyCurrentAction("alpha")
    }

    @Test
    fun noCatalogRequestStartsBeforeTheTargetIsAvailable() {
        access.value = false
        mount(false)
        ui.onNodeWithText("助手或访问权限已变化，请重新打开技能市场。").assertExists()
        ui.waitForIdle()
        assertTrue(calls.isEmpty())
    }

    private fun replaceDuringRead(
        label: String,
        marker: String,
    ) {
        mount(false)
        action()
        ui.onNodeWithText(label).performClick()
        ui.waitUntil(5_000L) { readStarted.count == 0L }
        ui.onNodeWithTag("skill-hub-search-input").performTextReplacement("next")
        ui.onNodeWithText("Demo").assertDoesNotExist()
        // The new search must finish before the old response is released.
        ui.onNodeWithText("搜索").assertIsEnabled().performClick()
        action()
        assertTrue(calls.any { it.url.queryParameter("q") == "next" })
        ui.onNodeWithText(label).performClick()
        ui.waitUntil(5_000L) { nextStarted.count == 0L }
        // Complete the first read while its replacement still owns the lock.
        release.countDown()
        ui.waitUntil(5_000L) { http.dispatcher.runningCallsCount() == 1 }
        ui.waitForIdle()
        ui.onNodeWithText("Old $marker").assertDoesNotExist()
        ui.onNodeWithText("New $marker").assertDoesNotExist()
        ui.onNodeWithText("搜索").assertIsNotEnabled()
        releaseNext.countDown()
        ui.waitUntil(5_000L) { http.dispatcher.runningCallsCount() == 0 }
        ui.waitUntil(5_000L) { runCatching { ui.onNodeWithText("New $marker").assertExists() }.isSuccess }
        ui.onNodeWithText("Old $marker").assertDoesNotExist()
        val readPath = if (label == "预览") "preview" else "scan"
        assertEquals(2, calls.count { it.url.encodedPath == "/api/skills/hub/$readPath" })
        assertTrue(calls.all { it.method == "GET" })
        assertEquals(0, done.get())
    }

    @Test
    fun changingTheQueryRejectsALatePreview() = replaceDuringRead("预览", "preview")

    @Test
    fun changingTheQueryRejectsALateScanResult() = replaceDuringRead("安全扫描", "result")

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
