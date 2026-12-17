package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class ServerDiscoveryProtocolTest {
    private val origin = "https://discovery.invalid/".toHttpUrl()
    private val requests = CopyOnWriteArrayList<Request>()
    private val replies = java.util.concurrent.ConcurrentLinkedQueue<Pair<Int, String>>()
    // A terminal application interceptor serves local responses without DNS, sockets or account credentials.
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        verifyNativeWriteGuard(request)
        requests.add(request)
        val (status, body) = replies.remove()
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(status).message("").body(body.toResponseBody()).build()
    }.build()

    @Test fun loginDiscoveryPreservesDenialsAndKeepsTheLegacyNousFallback() = runBlocking {
        val protocol = HermesLoginProtocol(origin, client)
        for (code in listOf(401, 403, 500, 503)) {
            replies.add(code to "private error")
            val error = runCatching { protocol.fetchAuthProviders() }.exceptionOrNull()
            assertEquals(code, (error as? NativeSignInException)?.httpCode)
            assertFalse(error?.message.orEmpty().contains("private"))
        }
        assertTrue(requests.all { it.url.encodedPath == "/api/auth/providers" })
        replies.add(404 to "")
        replies.add(200 to """{"auth_required":true,"auth_flows":["native_pkce"],"auth_providers":["nous"]}""")
        assertEquals(listOf("nous"), protocol.fetchAuthProviders().map { it.name })
        assertEquals("/api/status", requests.last().url.encodedPath)
        for (fallback in listOf(403, 404, 503)) {
            replies.add(405 to "")
            replies.add(fallback to "")
            val error = runCatching { protocol.fetchAuthProviders() }.exceptionOrNull()
            assertEquals(fallback, (error as? NativeSignInException)?.httpCode)
        }
        assertTrue(requests.all { it.header("Cache-Control") == "no-store" })
        assertTrue(requests.all { it.method == "GET" && it.header("Authorization") == null && it.header("Cookie") == null })
    }

    @Test fun cloudReadsAreGuardedAndRefreshWritesOnceOnlyOnRequest() = runBlocking {
        val cloud = MultiServerAndCloudClient(origin, client)
        val reply = """{"machines":[{"id":"vm","name":"测试"}]}"""
        replies.add(200 to reply)
        assertEquals("vm", cloud.fetchCloudMachines().machines.single().id)
        assertEquals("GET", requests.single().method)
        assertEquals("/api/cloud/machines", requests.single().url.encodedPath)
        replies.add(200 to reply)
        cloud.fetchCloudMachines(refresh = true)
        assertEquals("/api/cloud/machines/refresh", requests.last().url.encodedPath)
        assertTrue(requests.last().body?.isOneShot() == true)
        for (status in listOf(401, 403, 404, 500)) {
            replies.add(status to "private response")
            val error = runCatching { cloud.fetchCloudMachines() }.exceptionOrNull()
            assertEquals(status, (error as? ApiException)?.httpCode)
            assertFalse(error?.message.orEmpty().contains("private"))
        }
        assertTrue(requests.all { it.tag(NativeWriteGuard::class.java) != null })
        assertTrue(requests.all { it.header("Cache-Control") == "no-store" })
        assertEquals(1, requests.count { it.method == "POST" })
    }

    @Test fun malformedResultsAreNotSuccessfulEmptyLists() = runBlocking {
        val protocol = HermesLoginProtocol(origin, client)
        replies.add(200 to """{"ok":false,"providers":[]}""")
        val loginError = runCatching { protocol.fetchAuthProviders() }.exceptionOrNull()
        assertEquals(502, (loginError as? NativeSignInException)?.httpCode)
        val cloud = MultiServerAndCloudClient(origin, client)
        for (raw in listOf("""{"error":"failed","machines":[]}""", """{"ok":false,"machines":[]}""", """{"machines":[{}]}""")) {
            replies.add(200 to raw)
            val error = runCatching { cloud.fetchCloudMachines() }.exceptionOrNull()
            assertEquals(502, (error as? ApiException)?.httpCode)
        }
    }
}
