package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileResultDeliveryTest {
    private val binding = MobileBinding("dev-1", "t".repeat(43))
    private val claim =
        MobileClaimedRequest(
            id = "req_1",
            profile = "default",
            deviceId = binding.id,
            operation = "calendar.events",
            arguments = JSONObject().put("external_id", 9_007_199_254_740_992L),
            status = "running",
            createdAt = 100.0,
            expiresAt = 135.0,
            lease = "a".repeat(32),
        )
    private val data = JSONObject().put("count", 2)
    private val payload = MobileDeviceResultPayload("succeeded", data)
    private val original = payload.toJson().toString()

    private fun row(completed: Boolean = false): JSONObject =
        JSONObject()
            .put("id", claim.id)
            .put("profile", claim.profile)
            .put("device_id", binding.id)
            .put("operation", claim.operation)
            .put("arguments", claim.arguments)
            .put("status", if (completed) "succeeded" else "running")
            .put("created_at", claim.createdAt)
            .put("expires_at", claim.expiresAt)
            .put("result", if (completed) JSONObject(original) else JSONObject.NULL)

    private fun response(value: JSONObject) = MockResponse().setHeader("Content-Type", "application/json").setBody(value.toString())

    private fun MockWebServer.ambiguous(
        status: Int = 503,
        receipt: JSONObject = row(),
        wait: Boolean = false,
    ) {
        enqueue(MockResponse().setResponseCode(status).apply { if (wait) setHeader("Retry-After", "120") })
        enqueue(response(receipt))
    }

    private fun choice(choose: suspend () -> ResultDeliveryChoice) = ForegroundResultDelivery({ 30_000L }, { true }, choose = choose)

    @Test
    fun anExplicitDecisionReadsAgainThenDeliversTheIdenticalFrozenBodyOnce() =
        runBlocking {
            withDashboardTestApi { server, api ->
                server.ambiguous()
                server.enqueue(response(row()))
                server.enqueue(response(row(completed = true)))
                var prompts = 0
                var verified = 0
                val review =
                    ForegroundResultDelivery({ 30_000L }, { true }, { verified++ }) {
                        prompts++
                        assertEquals(2, server.requestCount)
                        data.put("count", 999) // Changing an executor's mutable value cannot change the delivery.
                        ResultDeliveryChoice.RESUBMIT
                    }
                val record = api.mobileConnector("default").completeV2(binding, claim, payload, review)
                assertEquals("succeeded", record.status)
                assertEquals(1, prompts)
                assertEquals(1, verified)
                assertEquals(4, server.requestCount)
                val calls = List(4) { server.takeRequest() }
                assertEquals(listOf("POST", "GET", "GET", "POST"), calls.map { it.method })
                val body = calls.first().body.readUtf8()
                assertEquals(body, calls.last().body.readUtf8())
                assertEquals(claim.lease, JSONObject(body).getString("lease"))
                assertEquals(2, JSONObject(body).getJSONObject("result").getJSONObject("data").getInt("count"))
                calls.filter { it.method == "GET" }.forEach {
                    assertNull(it.getHeader(DEVICE_HEADER))
                    assertTrue(it.path!!.endsWith("/requests/req_1?profile=default"))
                }
                assertEquals(ResultDeliveryChoice.CANCEL, review.offer())
            }
        }

    @Test
    fun lateProofAndReadOnlyChoiceNeverResubmit() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnectorV2("default")
                for (answer in listOf(ResultDeliveryChoice.CHECK, ResultDeliveryChoice.RESUBMIT)) {
                    server.ambiguous()
                    server.enqueue(response(row(completed = true)))
                    val record = client.submitResult(binding, claim, payload, choice { answer })
                    assertEquals("succeeded", record.status)
                    assertEquals(listOf("POST", "GET", "GET"), List(3) { server.takeRequest().method })
                }
                server.ambiguous()
                server.enqueue(response(row()))
                val pending = runCatching { client.submitResult(binding, claim, payload, choice { ResultDeliveryChoice.CHECK }) }
                assertTrue(pending.exceptionOrNull() is MobileConnectorBusyException)
                assertEquals(9, server.requestCount)
            }
        }

    @Test
    fun backgroundConflictMismatchAndServerDelayCannotAuthorizeAnotherWrite() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnectorV2("default")
                var prompts = 0
                val review =
                    choice {
                        prompts++
                        ResultDeliveryChoice.RESUBMIT
                    }
                server.ambiguous()
                assertTrue(runCatching { client.submitResult(binding, claim, payload) }.isFailure)
                for (changed in listOf(
                    row().put("id", "req_2"),
                    row().put("profile", "work"),
                    row().put("device_id", "dev-2"),
                    row().put("operation", "calendar.create"),
                    row().put("created_at", 101.0),
                    row().put("expires_at", 136.0),
                    row().put("arguments", JSONObject().put("external_id", 9_007_199_254_740_993L)),
                    row().apply { remove("result") },
                    row().put("result", JSONObject()),
                )) {
                    server.ambiguous(receipt = changed)
                    assertTrue(runCatching { client.submitResult(binding, claim, payload, review) }.isFailure)
                }
                server.ambiguous(status = 409)
                assertTrue(runCatching { client.submitResult(binding, claim, payload, review) }.isFailure)
                server.ambiguous(wait = true)
                assertTrue(runCatching { client.submitResult(binding, claim, payload, review) }.isFailure)
                assertEquals(0, prompts)
                assertEquals(24, server.requestCount)
                repeat(12) {
                    assertEquals("POST", server.takeRequest().method)
                    assertEquals("GET", server.takeRequest().method)
                }
            }
        }

    @Test
    fun permissionChangesBeforeAndAfterTheDecisionStopDelivery() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnectorV2("default")
                for (stage in 0..2) {
                    var active = stage != 0
                    val review =
                        ForegroundResultDelivery({ 30_000L }, { active }, { active = false }) {
                            active = stage != 1
                            ResultDeliveryChoice.RESUBMIT
                        }
                    server.ambiguous()
                    assertTrue(runCatching { client.submitResult(binding, claim, payload, review) }.isFailure)
                }
                assertEquals(6, server.requestCount)
                repeat(3) {
                    assertEquals("POST", server.takeRequest().method)
                    assertEquals("GET", server.takeRequest().method)
                }
            }
        }

    @Test
    fun secondAmbiguousDeliveryCanOnlyReadOnceAndCannotClaimSuccess() =
        runBlocking {
            withDashboardTestApi { server, api ->
                server.ambiguous()
                server.enqueue(response(row()))
                server.ambiguous()
                val review = choice { ResultDeliveryChoice.RESUBMIT }
                val outcome = runCatching { api.mobileConnectorV2("default").submitResult(binding, claim, payload, review) }
                assertTrue(outcome.exceptionOrNull() is MobileConnectorBusyException)
                assertEquals(5, server.requestCount)
                assertEquals(listOf("POST", "GET", "GET", "POST", "GET"), List(5) { server.takeRequest().method })
            }
        }

    @Test
    fun racingConsumersAndExpiredWindowsCannotReuseAnApproval() =
        runTest {
            val visible = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var left = 10L
            var asked = 0
            val review =
                ForegroundResultDelivery({ left }, { true }) {
                    asked++
                    visible.complete(Unit)
                    release.await()
                    ResultDeliveryChoice.RESUBMIT
                }
            val first = async { review.offer() }
            visible.await()
            assertEquals(ResultDeliveryChoice.CANCEL, review.offer())
            left = 0L
            release.complete(Unit)
            assertEquals(ResultDeliveryChoice.CANCEL, first.await())
            assertFalse(review.valid())
            assertEquals(1, asked)
            val timed =
                ForegroundResultDelivery({ 10L }, { true }) {
                    delay(11)
                    ResultDeliveryChoice.RESUBMIT
                }
            assertEquals(ResultDeliveryChoice.CANCEL, timed.offer())
            assertEquals(ResultDeliveryChoice.CANCEL, timed.offer())
        }
}
