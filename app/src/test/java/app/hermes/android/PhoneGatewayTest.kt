package app.hermes.android

import app.hermes.android.gateway.PhoneProtocol
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PhoneGatewayTest {
    @Test
    fun acceptingAnEndpointNeverChangesDestinationImplicitly() {
        listOf("https://ollama.com", "https://ollama.com/v1/", "https://ollama.com/v1/chat/completions")
            .forEach { assertEquals(PhoneProtocol.OLLAMA, PhoneProtocol.endpoint(it).toString()) }
        assertEquals("https://example.com/org/openai/v1", PhoneProtocol.endpoint("https://example.com/org/openai/v1/").toString())
        listOf(
            "http://example.com",
            "http://127.0.0.1",
            "https://localhost",
            "https://key@example.com",
            "https://example.com/?key=test",
            "https://example.com#other",
            "https://example.com/\\test",
            "https://example.com/%2fother",
            "https://127.0.0.1/v1",
        ).forEach { assertNull(PhoneProtocol.endpoint(it)) }
        assertTrue(PhoneProtocol.modelId.matches(PhoneProtocol.SUGGESTED_MODEL))
    }

    @Test
    fun loopbackIsOnlyAccessibleViaTheBoundGateway() {
        assertTrue(parseDashboardServer(phoneOrigin.toString()) is DashboardServerInput.Invalid)
        assertTrue(parseDashboardServer("http://127.0.0.1:45123") is DashboardServerInput.Invalid)
        val url = checkNotNull(phoneOrigin.resolve("/api/sessions?profile=default"))
        assertEquals("http://127.0.0.1:45123/api/sessions?profile=default", localTarget(url, 45123).toString())
        for (u in listOf(
            "https://other.example/api/ws",
            "https://on-device.hermes.invalid/api/auth/me",
            "https://on-device.hermes.invalid/",
        )) {
            assertThrows(IOException::class.java) { localTarget(u.toHttpUrl(), 45123) }
        }
        assertThrows(IOException::class.java) { localTarget(url, 0) }
    }

    @Test
    fun reinstallNeverReusesAnOlderLocalAccount() {
        val first = AccountStorageScope.forAccount(phoneOrigin, NativeAccountIdentity("a".repeat(32), "device"))
        val replacement = AccountStorageScope.forAccount(phoneOrigin, NativeAccountIdentity("b".repeat(32), "device"))
        val other = AccountStorageScope.forAccount("https://other.example".toHttpUrl(), NativeAccountIdentity("a".repeat(32), "device"))
        assertNotEquals(first.key, replacement.key)
        assertNotEquals(first.key, other.key)
    }
}
