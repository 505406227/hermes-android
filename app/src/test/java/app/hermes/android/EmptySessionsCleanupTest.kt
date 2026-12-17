package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class EmptySessionsCleanupTest {
    private val target = EmptySessionTarget("review", "account", 3, 9L)

    @Test fun unknownWriteAndFailedRecountCannotReuseTheOldApproval() = runTest {
        val cleanup = EmptySessionsCleanup(target)
        cleanup.count { assertEquals(target, it); Result.success(3) }
        assertEquals(EmptyCleanupStep.Reviewed(3), cleanup.step)
        val answer = CompletableDeferred<Result<Int>>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            cleanup.confirm { selected, n ->
                assertEquals(target, selected)
                assertEquals(3, n)
                answer.await()
            }
        }
        assertEquals(EmptyCleanupStep.Deleting, cleanup.step)
        assertFalse(cleanup.confirm { _, _ -> throw AssertionError("duplicate write") })
        cleanup.count { throw AssertionError("refresh during write") }
        answer.complete(Result.failure(ApiException("timeout", maybeAccepted = true)))
        assertFalse(first.await())
        assertTrue(cleanup.step is EmptyCleanupStep.Failed)
        assertFalse(cleanup.confirm { _, _ -> throw AssertionError("retry without reviewing") })
        cleanup.count { Result.failure(ApiException("offline")) }
        assertTrue(cleanup.step is EmptyCleanupStep.Failed)
        assertFalse(cleanup.confirm { _, _ -> throw AssertionError("used stale count") })
        cleanup.count { Result.success(1) }
        assertTrue(cleanup.confirm { _, reviewed -> Result.success(reviewed) })
        assertFalse(cleanup.confirm { _, _ -> throw AssertionError("repeated after success") })
        assertEquals(EmptyCleanupStep.Complete, cleanup.step)
    }

    @Test fun emptyOrChangedCountsAndDeniedAccessDoNotAllowDeletion() = runTest {
        for (bad in listOf(-1, 0)) {
            val cleanup = EmptySessionsCleanup(target)
            cleanup.count { Result.success(bad) }
            assertFalse(cleanup.confirm { _, _ -> throw AssertionError("not authorized") })
        }
        val cleanup = EmptySessionsCleanup(target)
        cleanup.count { Result.success(4) }
        assertFalse(cleanup.confirm { _, _ -> Result.success(3) })
        assertTrue(cleanup.step is EmptyCleanupStep.Failed)
        cleanup.count { throw ApiException("denied", 403) }
        assertFalse((cleanup.step as EmptyCleanupStep.Failed).canCount)
        cleanup.count { throw AssertionError("must reauthorize") }
        assertFalse(cleanup.confirm { _, _ -> throw AssertionError("denied") })
    }

    @Test fun receiptRejectsMismatchedProfilesInvalidAliasesAndLogicalErrors() {
        val good = JSONObject().put("profile", "review").put("count", 1).put("empty_count", 1)
        assertEquals(1, good.emptySessionReceipt("review", false))
        for (field in listOf("profile", "ok", "error", "success", "count", "empty_count")) {
            assertNull(JSONObject(good.toString()).put(field, false).emptySessionReceipt("review", false))
        }
        assertNull(good.put("count", 2).emptySessionReceipt("review", false))
        assertNull(JSONObject("""{"deleted":2,"deleted_ids":["a","a"]}""").emptySessionReceipt("review", true))
        assertNull(JSONObject("""{"deleted":2,"deleted_count":3}""").emptySessionReceipt("review", true))
        assertNull(JSONObject("""{"deleted":"2"}""").emptySessionReceipt("review", true))
        assertNull(JSONObject("""{"deleted":2147483648}""").emptySessionReceipt("review", true))
        assertEquals(0, JSONObject("""{"empty_count":0}""").emptySessionReceipt("review", false))
    }

    // The interceptor is terminal. Never resolve an address or open a socket.
    private class Script {
        private val base = "https://cleanup.invalid/".toHttpUrl()
        var count = """{"count":2}"""
        var receipt = """{"deleted_count":2}"""
        var status = 200
        var afterRead: () -> Unit = {}
        val requests = CopyOnWriteArrayList<Request>()
        private val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            verifyNativeWriteGuard(request)
            requests.add(request)
            val reading = request.method == "GET"
            if (reading) afterRead()
            Response.Builder().protocol(Protocol.HTTP_1_1).message("").request(request)
                .code(if (reading) 200 else status).body((if (reading) count else receipt).toResponseBody()).build()
        }.build()
        private val gateway = NativeGateway(base, http) { "fixture" }
        val client = SessionControlClient(base, http, gateway, "fixture", GatewayCapabilityCache(), SessionWriteCoordinator())
    }

    @Test fun rechecksImmediatelyBeforeTheOnlyWriteAndAbortsOnChange() = runBlocking {
        val script = Script()
        val client = script.client
        for (profile in listOf("all", "current", "")) {
            assertTrue(client.deleteEmptySessions(profile, 1) is SessionMutationOutcome.Rejected)
        }
        assertTrue(client.deleteEmptySessions("review", 0) is SessionMutationOutcome.Rejected)
        assertTrue(script.requests.isEmpty())
        assertTrue(client.deleteEmptySessions("review", 1) is SessionMutationOutcome.Rejected)
        script.count = """{"profile":"other","count":2}"""
        assertTrue(client.deleteEmptySessions("review", 2) is SessionMutationOutcome.Rejected)
        script.count = """{"count":2}"""
        assertEquals(SessionMutationOutcome.Applied(2), client.deleteEmptySessions("review", 2))
        assertEquals(listOf("GET", "GET", "GET", "DELETE"), script.requests.map { it.method })
        assertTrue(script.requests.all { it.url.queryParameter("profile") == "review" && it.header("Cache-Control") == "no-store" })
        assertTrue(script.requests.all { it.tag(NativeWriteGuard::class.java) != null })
        assertEquals("/api/sessions/empty/count", script.requests.first().url.encodedPath)
        assertEquals("/api/sessions/empty", script.requests.last().url.encodedPath)
        assertTrue(script.requests.last().body?.isOneShot() == true)
    }

    @Test fun authorizationLostBetweenReviewAndDeleteCancelsTheWrite() = runBlocking {
        val script = Script()
        val active = java.util.concurrent.atomic.AtomicBoolean(true)
        script.afterRead = { active.set(false) }
        val outcome = runCatching {
            script.client.deleteEmptySessions("review", 2) {
                if (!active.get()) throw ApiException("denied", 403)
            }
        }
        assertEquals(403, (outcome.exceptionOrNull() as? ApiException)?.httpCode)
        assertEquals(listOf("GET"), script.requests.map { it.method })
    }

    @Test fun ambiguousResponsesAreNeverSuccessfulAndNeverReplayTheWrite() = runBlocking {
        val script = Script()
        val responses = listOf(
            204 to "",
            200 to """{"ok":true}""",
            200 to """{"deleted":2,"error":"failed"}""",
            200 to """{"deleted":1}""",
            200 to """{"profile":"other","deleted":2}""",
            200 to "[]",
            502 to "",
        )
        for ((status, body) in responses) {
            script.status = status
            script.receipt = body
            val outcome = script.client.deleteEmptySessions("review", 2)
            assertTrue("status=$status body=$body outcome=$outcome", outcome is SessionMutationOutcome.UnknownOutcome)
        }
        assertEquals(responses.size, script.requests.count { it.method == "DELETE" })
    }
}
