package app.hermes.android.gateway

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProfileRoutingTest {
    private val sample = Provider("https://example.org/v1".toHttpUrl(), "a", "test-credential")

    @Test
    fun afterRestartAnUnchangedAccountResumesTheSameRoute() {
        val route = ModelRelay(sample).use { it.route }
        val loaded = Provider.decode(sample.encode(route)).route!!
        ModelRelay(sample.copy(model = "b", route = loaded)).use { later ->
            assertEquals(route.port, later.port)
            assertEquals(route.grant, later.grant)
        }
        assertFalse(sample.summary().toString().contains(sample.key))
        assertFalse(
            sample
                .copy(route = route)
                .summary()
                .toString()
                .contains(route.grant),
        )
        val previous = sample.copy(route = route)
        assertEquals(route, previous.edit(sample.url, "b", sample.key, "Example").route)
        assertNull(previous.edit(sample.url, "b", "changed", "Example").route)
        assertNull(previous.edit("https://other.example/v1".toHttpUrl(), "b", sample.key, "Other").route)
    }

    @Test
    fun consecutiveCloseAndRebindPreservesPortAndGrant() {
        val route = ModelRelay(sample).use { it.route }
        val loaded = Provider.decode(sample.encode(route)).route!!
        repeat(5) {
            ModelRelay(sample.copy(model = "b-$it", route = loaded)).use { later ->
                assertEquals(route.port, later.port)
                assertEquals(route.grant, later.grant)
            }
        }
    }

    @Test
    fun occupiedPortFallsBackToFreeLoopbackPortWhilePreservingGrant() {
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        java.net.ServerSocket().use { holder ->
            holder.reuseAddress = false
            holder.bind(java.net.InetSocketAddress(loopback, 0), 1)
            val syntheticGrant = "a".repeat(64)
            val occupiedRoute = RelayRoute(holder.localPort, syntheticGrant)
            ModelRelay(sample.copy(model = "b", route = occupiedRoute)).use { later ->
                assertNotEquals(occupiedRoute.port, later.port)
                assertEquals(true, later.port in 1..65535)
                assertEquals(syntheticGrant, later.grant)
            }
        }
    }

    @Test
    fun adoptOnlyThePreviousLocalRelay() {
        val data = JSONObject().put("base_url", "http://127.0.0.1:44889/v1").put("api_key", "b".repeat(64))
        assertEquals(44889, RelayRoute.legacy(data)?.port)
        assertNull(RelayRoute.legacy(data.put("base_url", "https://external.example/v1")))
        assertNull(RelayRoute.legacy(data.put("base_url", "http://127.0.0.1:44889/v1").put("api_key", "abc")))
        assertNotEquals(Provider(sample.url, "m", "k").id, sample.id)
    }

    @Test
    fun catalogOptionsAreScopedToTheSelectedProvider() {
        val api = "https://api.anthropic.com/v1".toHttpUrl()
        assertEquals("Claude", PhoneProtocol.label(api))
        val req = ProviderModels.request(Provider(api, "a", "test"))
        assertEquals("1000", req.url.queryParameter("limit"))
        assertEquals("Bearer test", req.header("Authorization"))
        assertEquals("2026-10-21", req.header("anthropic-version"))
        val other = ProviderModels.request(Provider("https://other.example/custom".toHttpUrl(), "b", ""))
        assertNull(other.header("Authorization"))
        assertNull(other.header("anthropic-version"))
        assertEquals("https://other.example/custom/models", other.url.toString())
    }

    @Test
    fun readsBothOllamaAndOpenAiListsAndIgnoresBadEntries() {
        val both = """{"models":[{"slug":"metadata"}],"data":[{"id":"b:1214"},{"id":"a"},{"id":"a"},{"id":"bad!"}]}"""
        assertEquals(listOf("b:1214", "a"), ProviderModels.decode(both))
        assertEquals(listOf("b:1017"), ProviderModels.decode("""{"models":[{"name":"b:1017"}]}"""))
    }
}
