package app.hermes.android

import app.hermes.android.gateway.PublicLinks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class PublicLinksTest {
    @Test
    fun applyingToolChangesDoesNotGrantGeneralProfileOrSessionControl() {
        val phone = NativeWorkspaceAccess.PhoneTools
        val params = org.json.JSONObject().put("confirm", true)
        assertTrue(phone.allows("reload.mcp", params))
        assertFalse(NativeWorkspaceAccess.Profile("default").allows("reload.mcp", params))
        assertFalse(phone.allows("reload.env", params))
        assertFalse(phone.allows("reload.mcp", org.json.JSONObject()))
        assertFalse(phone.allows("reload.mcp", org.json.JSONObject().put("confirm", "true")))
        assertFalse(phone.allows("reload.mcp", params.put("session_id", "running")))
    }

    @Test
    fun syntheticDnsNeedsAnIndependentSystemAnswer() {
        fun ip(s: String) = InetAddress.getByName(s)
        val vpn = listOf(ip("198.18.3.8"))
        val normal = listOf(ip("1.1.1.1"))
        val local = listOf(ip("192.168.1.1"))
        assertEquals(normal, PublicLinks.addresses(normal + vpn + local) { error("unnecessary probe") })
        assertFalse(PublicLinks.routable(vpn.single()))
        assertThrows(java.net.UnknownHostException::class.java) { PublicLinks.addresses(vpn) { normal } }
        assertThrows(java.net.UnknownHostException::class.java) { PublicLinks.addresses(vpn) { emptyList() } }
        assertThrows(java.net.UnknownHostException::class.java) { PublicLinks.addresses(local) { vpn } }
        assertEquals(vpn, PublicLinks.addresses(vpn) { listOf(ip("198.19.0.3")) })
    }
    @Test
    fun onlyAnonymousPublicHttpsFeeds() {
        assertNotNull(PublicLinks.url("https://example.org/news.xml"))
        for (bad in listOf("file:///etc/hosts", "http://example.org/", "https://user:pass@example.org/",
            "https://[::1]/", "https://localhost/a", "https://10.1.1.1/", "https://example.org:1234/a")) {
            assertNull(PublicLinks.url(bad))
        }
        for (bad in listOf("127.0.0.1", "10.0.0.2", "169.254.169.254", "100.96.0.1", "0.0.0.0", "::1", "fc00::1", "192.168.1.2")) {
            assertFalse(PublicLinks.routable(InetAddress.getByName(bad)))
        }
        assertTrue(PublicLinks.routable(InetAddress.getByName("1.1.1.1")))
    }
}
