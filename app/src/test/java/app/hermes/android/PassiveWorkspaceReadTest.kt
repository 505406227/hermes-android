package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PassiveWorkspaceReadTest {
    private val anchor = ParallelAnchor("original", 22, "assistant", "earlier", "Question")
    private val lane = ParallelLane("proposal", "compare", child = "fork", copied = 1, watermark = 22, submitted = true)

    private fun json(value: Any) =
        MockResponse().setHeader("Content-Type", "application/json").setBody(value.toString())

    private fun page(id: String, profile: String = "default") =
        json(
            JSONObject()
                .put("profile", profile)
                .put("session_id", id)
                .put("pagination", JSONObject().put("order", "latest").put("offset", 0).put("limit", PAGE_SIZE))
                .put(
                    "messages",
                    JSONArray()
                        .put(JSONObject().put("id", 22).put("role", "assistant").put("content", "earlier"))
                        .put(JSONObject().put("id", 23).put("role", "user").put("content", "compare"))
                        .put(JSONObject().put("id", 24).put("role", "assistant").put("content", "reply")),
                ),
        )

    @Test
    fun comparisonReadsOnlyTheConfirmedHistoryWithNoTicketMountMessageOrReadReceipt() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val backend = api.parallelBackend(api.nativeGateway.withProfile("default"))
                server.enqueue(page("fork"))
                val result = readParallelComparison(backend, "fork", anchor, lane, null, false)
                assertEquals("reply", result.text)
                assertEquals(24L, result.answerRow)
                assertFalse(result.running)
                assertEquals(1, server.requestCount)
                val request = server.takeRequest()
                assertEquals("GET", request.method)
                assertEquals("/api/sessions/fork/messages", request.requestUrl!!.encodedPath)
                assertEquals("default", request.requestUrl!!.queryParameter("profile"))
                assertEquals("false", request.requestUrl!!.queryParameter("inline_images"))
                assertNull(request.getHeader("Upgrade"))
                val unconfirmed = lane.copy(submitted = false, direct = true, watermark = null)
                val failure = runCatching { readParallelComparison(backend, "fork", anchor, unconfirmed, null, true) }
                assertTrue(failure.exceptionOrNull() is ParallelFailure)
                assertEquals(1, server.requestCount)
            }
        }

    @Test
    fun oneBranchCanBeThrottledWithoutBlockingTheOriginalAndAnotherProfileCannotSupplyTheReply() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val backend = api.parallelBackend(api.nativeGateway.withProfile("default"))
                server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
                assertTrue(runCatching { readParallelComparison(backend, "fork", anchor, lane, null, false) }.isFailure)
                val again = runCatching { readParallelComparison(backend, "fork", anchor, lane, null, true, manual = true) }
                assertEquals(ServiceIssue.RATE_LIMITED, (again.exceptionOrNull() as ServiceReadDeferred).issue)
                server.enqueue(page("original"))
                assertEquals("earlier", readParallelComparison(backend, "original", anchor, null, null, false).text)
                server.enqueue(page("original", "other"))
                assertTrue(runCatching { readParallelComparison(backend, "original", anchor, null, null, false) }.isFailure)
                assertEquals(3, server.requestCount)
                repeat(3) { assertEquals("GET", server.takeRequest().method) }
            }
        }

    @Test
    fun cronDetailDeadlineDoesNotSuppressIndependentHistoryOrPermitARevokedRead() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val id = "aabbccddeeff"
                val list =
                    JSONArray().put(
                        JSONObject()
                            .put("profile", "default")
                            .put("id", id)
                            .put("name", "Check")
                            .put("prompt", "test")
                            .put("state", "scheduled")
                            .put("schedule", JSONObject().put("kind", "cron").put("expr", "0 9 * * *")),
                    )
                val reader = api.scheduledTasks("default", automaticReads = true)
                assertFalse(reader.allowItemWrites)
                server.enqueue(json(list))
                server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "120"))
                assertEquals(id, reader.list().single().id)
                assertTrue(runCatching { reader.get(id) }.isFailure)
                val again = runCatching { reader.get(id) }
                assertEquals(ServiceIssue.SERVER, (again.exceptionOrNull() as ServiceReadDeferred).issue)
                server.enqueue(json(JSONObject().put("runs", JSONArray()).put("limit", 20)))
                assertEquals(0, reader.listedHistory(id, 20).rows?.size)
                api.nativeGateway.phoneProfileAccess("default").revoke()
                assertTrue(runCatching { reader.list() }.exceptionOrNull() is CancellationException)
                assertEquals(3, server.requestCount)
                val requests = List(3) { server.takeRequest() }
                assertTrue(requests.all { it.method == "GET" })
                assertEquals("/api/cron/jobs/$id/runs", requests.last().requestUrl!!.encodedPath)
            }
        }
}
