package app.hermes.android

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsService
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Run on an isolated API 34+ emulator with an initialized browser and -e loginTabsIsolated true.
 * The real browser displays a reserved .invalid site. This test, not a remote IdP, supplies the
 * synthetic loopback redirect. Test the HTTPS page's redirect separately with a trusted lab site.
 */
class LoginTabsDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val origin = "https://hermes-login.invalid/".toHttpUrl()
    private val exchanges = AtomicInteger()
    private val client =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val reply =
                    when (request.url.encodedPath) {
                        "/api/status" -> """{"auth_required":true,"auth_flows":["native_pkce"],"auth_providers":["nous"]}"""
                        "/auth/native/token" -> {
                            exchanges.incrementAndGet()
                            """{"provider":"nous","token_type":"Bearer","access_token":"test","user_id":"lab","expires_at":4102444800}"""
                        }
                        "/api/auth/me" -> """{"authenticated":true,"provider":"nous","user_id":"lab"}"""
                        else -> error("Unexpected request")
                    }
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("")
                    .body(reply.toResponseBody())
                    .build()
            }.build()

    private suspend fun awaitFocus(
        host: MainActivity,
        inHermes: Boolean,
        browsers: List<String> = emptyList(),
    ) {
        val arrived =
            withTimeoutOrNull(15_000) {
                while (true) {
                    val foreground =
                        withContext(Dispatchers.Main) {
                            host.hasWindowFocus() && host.lifecycle.currentState == Lifecycle.State.RESUMED
                        }
                    val owner =
                        instrumentation.uiAutomation.rootInActiveWindow
                            ?.packageName
                            ?.toString()
                    val expectedOwner = if (inHermes) owner == context.packageName else owner != null && owner in browsers
                    if (foreground == inHermes && expectedOwner) break
                    delay(80)
                }
                true
            }
        assertTrue("Focus timeout, expected Hermes=$inHermes, token exchanges=${exchanges.get()}", arrived == true)
    }

    private fun openIsolatedBrowserHost(): Pair<MainActivity, List<String>> {
        assumeTrue("Isolated emulator only", InstrumentationRegistry.getArguments().getString("loginTabsIsolated") == "true")
        val available =
            context.packageManager
                .queryIntentServices(Intent(CustomTabsService.ACTION_CUSTOM_TABS_CONNECTION), 0)
                .map { it.serviceInfo.packageName }
        assumeTrue("No Custom Tabs browser", CustomTabsClient.getPackageName(context, available) != null)
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val host = instrumentation.startActivitySync(intent) as MainActivity
        return host to available
    }

    private fun acceptSyntheticCallback(url: HttpUrl) {
        val callback = requireNotNull(url.queryParameter("redirect_uri")).toHttpUrl()
        val state = requireNotNull(url.queryParameter("state"))
        assertEquals("127.0.0.1", callback.host)
        Socket(callback.host, callback.port).use { socket ->
            socket.soTimeout = 4000
            val request = "GET /cb?state=$state&code=lab HTTP/1.1\r\nHost: ${callback.host}:${callback.port}\r\n\r\n"
            socket.getOutputStream().write(request.encodeToByteArray())
            val reply = socket.getInputStream().bufferedReader().readText()
            assertTrue(reply.startsWith("HTTP/1.1 200"))
            assertTrue("Hermes 正在核对账号。页面未自动关闭时，请返回 Hermes 查看结果。" in reply)
            assertTrue("Cache-Control: no-store" in reply && "Referrer-Policy: no-referrer" in reply)
            assertTrue(state !in reply && "code=lab" !in reply)
        }
    }

    @Test
    fun browserBindingCarriesNoLoginMaterial() {
        val tab = Intent(Intent.ACTION_VIEW, Uri.parse("https://test.invalid/authorize?state=synthetic"))
        tab.attachLoginTabService(context)
        val extra = "android.support.customtabs.extra.KEEP_ALIVE"
        val binding = checkNotNull(tab.getParcelableExtra(extra, Intent::class.java))
        assertEquals(ComponentName(context, LoginTabService::class.java), binding.component)
        assertTrue(binding.data == null && binding.extras == null && binding.clipData == null && binding.selector == null)
        assertTrue(binding.action == null && binding.flags == 0)
        val info = context.packageManager.getServiceInfo(checkNotNull(binding.component), PackageManager.ComponentInfoFlags.of(0))
        assertTrue(info.exported)
        assertEquals("android.permission.INTERNET", info.permission)
    }

    // Set loginTabsKeepAlive=true only for a browser under test that implements
    // Chromium's extension. Check Android's actual binding, not just intent extras.
    @Suppress("DEPRECATION")
    private suspend fun awaitBrowserBinding(expected: Boolean) {
        if (InstrumentationRegistry.getArguments().getString("loginTabsKeepAlive") != "true") return
        val manager = checkNotNull(context.getSystemService(ActivityManager::class.java))
        val component = ComponentName(context, LoginTabService::class.java)
        val observed =
            withTimeoutOrNull(5_000) {
                while (true) {
                    val service = manager.getRunningServices(Int.MAX_VALUE).firstOrNull { it.service == component }
                    if (expected) {
                        if (service != null && !service.started && service.clientCount > 0) break
                    } else if (service == null) {
                        break
                    }
                    delay(100)
                }
                true
            }
        assertTrue("Expected browser binding=$expected", observed == true)
    }

    @Test
    fun retryOnMainThreadAcceptsVerifiedIdentityWithPersistentTls() {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val keys = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val transport =
            OkHttpClient
                .Builder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                .protocols(listOf(Protocol.HTTP_1_1))
                .proxy(Proxy.NO_PROXY)
                .build()
        MockWebServer().use { server ->
            server.useHttps(keys.sslSocketFactory(), false)
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val site = "https://127.0.0.1:${server.port}/".toHttpUrl()
            val protocol = HermesLoginProtocol(site, transport)
            val status = """{"auth_required":true,"auth_flows":["native_pkce"],"auth_providers":["nous"]}"""
            val grant = """{"provider":"nous","token_type":"Bearer","access_token":"test","user_id":"lab","expires_at":4102444800}"""
            repeat(2) { server.enqueue(MockResponse().setBody(status)) }
            server.enqueue(MockResponse().setBody(grant))
            server.enqueue(MockResponse().setBody("""{"authenticated":true,"provider":"nous","user_id":"lab"}"""))
            try {
                runBlocking {
                    withTimeout(20_000) {
                        withContext(Dispatchers.Main) {
                            assertSame(Looper.getMainLooper(), Looper.myLooper())
                            val cancelled =
                                runCatching {
                                    protocol.signIn { _, dismiss ->
                                        dismiss()
                                        LoginWindow(true) {}
                                    }
                                }.exceptionOrNull()
                            assertTrue("取消" in cancelled?.message.orEmpty())
                            val verified =
                                protocol.signIn { url, _ ->
                                    launch(Dispatchers.IO) { acceptSyntheticCallback(url) }
                                    LoginWindow(true) {}
                                }
                            assertEquals("lab", verified.userId)
                        }
                    }
                }
                assertEquals(4, server.requestCount)
                val requests = List(4) { checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
                assertTrue(requests.all { it.handshake != null })
                assertEquals(listOf("/api/status", "/api/status", "/auth/native/token", "/api/auth/me"), requests.map { it.path })
                assertEquals(listOf(0, 0, 0, 1), requests.map { it.sequenceNumber })
            } finally {
                transport.connectionPool.evictAll()
                transport.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test
    fun browserClosesOnValidCallbackReturnsToSameTaskAndBackCancels() {
        val (host, available) = openIsolatedBrowserHost()
        try {
            runBlocking {
                val hold = InstrumentationRegistry.getArguments().getString("loginTabsWaitMs")?.toLong() ?: 0L
                require(hold in 0L..590_000L)
                withTimeout(60_000 + hold) {
                    awaitFocus(host, true)
                    val originalTask = host.taskId
                    val originalIntent = host.intent
                    val opened = CompletableDeferred<HttpUrl>()
                    val login =
                        async(Dispatchers.Main) {
                            HermesLoginProtocol(origin, client).signIn { url, dismiss ->
                                val window = host.loginTabs.open(url, dismiss)
                                check(window.inApp)
                                opened.complete(url)
                                window
                            }
                        }
                    val url = opened.await()
                    awaitFocus(host, false, available)
                    withContext(Dispatchers.Main) {
                        val state = Bundle()
                        host.loginTabs.save(state)
                        assertEquals(setOf("hermes.login.next", "hermes.login.pending"), state.keySet())
                        assertTrue(LoginTabs(host).restore(state))
                    }
                    awaitBrowserBinding(true)
                    if (hold > 0L) {
                        delay(hold)
                        awaitBrowserBinding(true)
                    }
                    acceptSyntheticCallback(url)
                    assertEquals("lab", login.await().userId)
                    awaitFocus(host, true)
                    awaitBrowserBinding(false)
                    assertEquals(originalTask, host.taskId)
                    assertSame("A tab return must preserve the original launch or share", originalIntent, host.intent)
                    val second =
                        async(Dispatchers.Main) {
                            runCatching { HermesLoginProtocol(origin, client).signIn(host.loginTabs) }.exceptionOrNull()
                        }
                    awaitFocus(host, false, available)
                    awaitBrowserBinding(true)
                    assertTrue("Browser handoff must not cancel login", !second.isCompleted)
                    val start = SystemClock.uptimeMillis()
                    for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                        val event = KeyEvent(start, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_BACK, 0)
                        assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
                    }
                    awaitFocus(host, true)
                    assertTrue("取消" in second.await()?.message.orEmpty())
                    awaitBrowserBinding(false)
                    assertEquals(1, exchanges.get())
                }
            }
        } finally {
            instrumentation.runOnMainSync { host.finish() }
        }
    }

    @Test
    fun validCallbackWhileHomeIsVisibleDoesNotStealFocus() {
        val (host, available) = openIsolatedBrowserHost()
        try {
            runBlocking {
                withTimeout(60_000) {
                    awaitFocus(host, true)
                    val manager = checkNotNull(host.getSystemService(ActivityManager::class.java))
                    val task = manager.appTasks.first { it.taskInfo?.taskId == host.taskId }
                    val opened = CompletableDeferred<HttpUrl>()
                    val login =
                        async(Dispatchers.Main) {
                            HermesLoginProtocol(origin, client).signIn { url, dismiss ->
                                val window = host.loginTabs.open(url, dismiss)
                                check(window.inApp)
                                opened.complete(url)
                                window
                            }
                        }
                    val url = opened.await()
                    awaitFocus(host, false, available)
                    val automation = instrumentation.uiAutomation
                    assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
                    var home: String?
                    do {
                        delay(100)
                        home = automation.rootInActiveWindow?.packageName?.toString()
                    } while (home == null || home == context.packageName || home in available || task.taskInfo?.isVisible != false)
                    acceptSyntheticCallback(url)
                    assertEquals("lab", login.await().userId)
                    assertEquals(1, exchanges.get())
                    repeat(10) {
                        delay(100)
                        assertEquals("Background task became visible", false, task.taskInfo?.isVisible)
                        assertEquals(
                            "Authorization replaced the foreground app",
                            home,
                            automation.rootInActiveWindow
                                ?.packageName
                                ?.toString(),
                        )
                    }
                }
            }
        } finally {
            instrumentation.runOnMainSync { host.finishAndRemoveTask() }
        }
    }
}
