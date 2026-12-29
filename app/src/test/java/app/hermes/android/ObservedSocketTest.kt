package app.hermes.android

import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class ObservedSocketTest {
    private val dummySocket =
        object : WebSocket {
            override fun request(): Request = Request.Builder().url("https://example.invalid/ws").build()

            override fun queueSize(): Long = 0L

            override fun send(text: String): Boolean = false

            override fun send(bytes: ByteString): Boolean = false

            override fun close(
                code: Int,
                reason: String?,
            ): Boolean = true

            override fun cancel() = Unit
        }

    private fun fakeClient(onNewSocket: (WebSocketListener) -> WebSocket): OkHttpClient =
        object : OkHttpClient() {
            override fun newWebSocket(
                request: Request,
                listener: WebSocketListener,
            ): WebSocket = onNewSocket(listener)
        }

    @Test
    fun localAbortAndDeferralExceptionsAbandonAttemptWithoutRecordingOutage() {
        val cases =
            listOf<Throwable>(
                CancellationException("cancelled"),
                DeferredServiceReadIOException(ServiceReadDeferred(ServiceIssue.RATE_LIMITED, 5_000L)),
                AuthRefreshBackoffIOException(AuthRefreshBackoffException(429, 5_000L)),
                AuthRefreshBackoffException(429, 5_000L),
                AuthRefreshBackoffApiException(AuthRefreshBackoffException(503, 5_000L)),
                ServiceReadDeferred(ServiceIssue.RATE_LIMITED, 5_000L),
                RpcActionDeferred(ServiceIssue.RATE_LIMITED, 5_000L),
            )
        val req = Request.Builder().url("https://example.invalid/ws").build()
        val unavailableResp =
            Response
                .Builder()
                .request(req)
                .protocol(okhttp3.Protocol.HTTP_1_1)
                .code(503)
                .message("Service Unavailable")
                .build()
        for (failure in cases) {
            val services = ServiceAvailability()
            val target = services.socket("alpha")
            val captured = AtomicReference<WebSocketListener>()
            val client =
                fakeClient { listener ->
                    captured.set(listener)
                    dummySocket
                }
            val forwarded = AtomicReference<Throwable?>()
            client.openObservedSocket(
                services,
                target,
                req,
                object : WebSocketListener() {
                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: Response?,
                    ) {
                        forwarded.set(t)
                    }
                },
            )
            captured.get().onFailure(dummySocket, failure, unavailableResp)
            assertSame(failure, forwarded.get())
            assertEquals(failure.javaClass.simpleName, ServiceStatus.UNKNOWN, services.state(target).status)
            assertEquals(failure.javaClass.simpleName, null, services.state(target).issue)
            services.retire()
        }
    }

    @Test
    fun synchronousThrowableFromNewWebSocketAbandonsAttempt() {
        val services = ServiceAvailability()
        val target = services.socket("alpha")
        val boom = IllegalStateException("sync newWebSocket failure")
        val client = fakeClient { throw boom }
        val req = Request.Builder().url("https://example.invalid/ws").build()
        val caught =
            runCatching {
                client.openObservedSocket(services, target, req, object : WebSocketListener() {})
            }.exceptionOrNull()
        assertSame(boom, caught)
        assertEquals(ServiceStatus.UNKNOWN, services.state(target).status)
        assertTrue(services.mayRead(target))
        services.retire()
    }
}
