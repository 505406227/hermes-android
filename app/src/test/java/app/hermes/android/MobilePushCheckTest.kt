package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobilePushCheckTest {
    private val installation = "b".repeat(64)
    private val endpoint = "https://relay.example.invalid/private-path"

    private fun configured() =
        JSONObject()
            .put("paired", true)
            .put("notifications_ready", true)
            .put("source", "plugin")
            .put("install_id", installation)
            .put("relay_url", endpoint)

    @Test fun serverStatusNeverPromisesDeliveryOrRetainsIdentifiers() {
        val missing =
            JSONObject()
                .put("paired", false)
                .put("notifications_ready", false)
                .put("source", JSONObject.NULL)
                .put("relay_url", JSONObject.NULL)
                .put("install_id", JSONObject.NULL)
        assertEquals(ServerPushConfiguration.Missing, parseServerPushConfiguration(missing))
        val partial = missing.put("source", "config").put("relay_url", endpoint)
        assertEquals(ServerPushConfiguration.Incomplete, parseServerPushConfiguration(partial))
        for ((source, expected) in mapOf(
            "plugin" to ServerPushConfiguration.Plugin,
            "config" to ServerPushConfiguration.Managed,
            "environment" to ServerPushConfiguration.Environment,
        )) {
            val status = parseServerPushConfiguration(configured().put("source", source))
            assertEquals(expected, status)
            assertFalse(status.description.contains(installation))
            assertFalse(status.description.contains("relay.example"))
            assertFalse(status.description.contains("已送达"))
        }
    }

    @Test fun inconsistentCredentialBearingAndUnknownResponsesAreNeverAccepted() {
        val invalid =
            listOf(
                configured().put("notifications_ready", false),
                configured().put("paired", "true"),
                configured().put("source", "different"),
                configured().put("install_id", "opaque"),
                configured().put("install_key", "do-not-use"),
                configured().put("preview_key", "do-not-use"),
                configured().put("relay_url", "http://example.invalid/"),
                configured().put("relay_url", "https://fake@relay.example.invalid/"),
                configured().put("relay_url", "$endpoint?extra=data"),
                configured().put("relay_url", JSONObject.NULL),
                configured().apply { remove("source") },
            )
        for (response in invalid) {
            assertTrue(runCatching { parseServerPushConfiguration(response) }.isFailure)
        }
    }

    @Test fun oneReadForChosenBotNeverPairsRedirectsOrSubmitsADeviceCredential() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                MockWebServer().use { relay ->
                    relay.start(java.net.InetAddress.getLoopbackAddress(), 0)
                    val info = configured().put("relay_url", relay.url("/redacted").toString())

                    fun json() =
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(info.toString())
                    server.enqueue(json())
                    assertEquals(ServerPushConfiguration.Plugin, client.pushConfiguration())
                    server.enqueue(
                        json().setResponseCode(307).setHeader("Location", relay.url("/pair")),
                    )
                    assertTrue(runCatching { client.pushConfiguration() }.isFailure)
                    server.enqueue(json().setResponseCode(403))
                    val denial = runCatching { client.pushConfiguration() }.exceptionOrNull()
                    assertEquals(403, (denial as ApiException).httpCode)
                    assertEquals(3, server.requestCount)
                    repeat(3) {
                        val request = server.takeRequest()
                        assertEquals("GET", request.method)
                        assertTrue(request.path!!.endsWith("/pair?profile=lab"))
                        assertNull(request.getHeader(DEVICE_HEADER))
                        assertEquals(0L, request.bodySize)
                    }
                    assertEquals(0, relay.requestCount)
                }
            }
        }
}
