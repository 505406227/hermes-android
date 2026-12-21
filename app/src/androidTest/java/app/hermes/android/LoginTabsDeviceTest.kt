package app.hermes.android

import android.content.Intent
import android.os.Bundle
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.Socket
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
        withTimeout(15_000) {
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
                if (foreground == inHermes && expectedOwner) return@withTimeout
                delay(80)
            }
        }
    }

    @Test
    fun browserClosesOnValidCallbackReturnsToSameTaskAndBackCancels() {
        assumeTrue("Isolated emulator only", InstrumentationRegistry.getArguments().getString("loginTabsIsolated") == "true")
        val available =
            context.packageManager
                .queryIntentServices(Intent(CustomTabsService.ACTION_CUSTOM_TABS_CONNECTION), 0)
                .map { it.serviceInfo.packageName }
        assumeTrue("No Custom Tabs browser", CustomTabsClient.getPackageName(context, available) != null)
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val host = instrumentation.startActivitySync(intent) as MainActivity
        try {
            runBlocking {
                withTimeout(60_000) {
                    awaitFocus(host, true)
                    val originalTask = host.taskId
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
                    val callback = requireNotNull(url.queryParameter("redirect_uri")).toHttpUrl()
                    val state = requireNotNull(url.queryParameter("state"))
                    assertEquals("127.0.0.1", callback.host)
                    Socket(callback.host, callback.port).use { socket ->
                        socket.soTimeout = 4000
                        val request = "GET /cb?state=$state&code=lab HTTP/1.1\r\nHost: ${callback.host}:${callback.port}\r\n\r\n"
                        socket.getOutputStream().write(request.encodeToByteArray())
                        assertTrue(
                            socket
                                .getInputStream()
                                .bufferedReader()
                                .readText()
                                .startsWith("HTTP/1.1 200"),
                        )
                    }
                    assertEquals("lab", login.await().userId)
                    awaitFocus(host, true)
                    assertEquals(originalTask, host.taskId)
                    val second =
                        async(Dispatchers.Main) {
                            runCatching { HermesLoginProtocol(origin, client).signIn(host.loginTabs) }.exceptionOrNull()
                        }
                    awaitFocus(host, false, available)
                    val start = SystemClock.uptimeMillis()
                    for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                        val event = KeyEvent(start, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_BACK, 0)
                        assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
                    }
                    awaitFocus(host, true)
                    assertTrue("取消" in second.await()?.message.orEmpty())
                    assertEquals(1, exchanges.get())
                }
            }
        } finally {
            instrumentation.runOnMainSync { host.finish() }
        }
    }
}
