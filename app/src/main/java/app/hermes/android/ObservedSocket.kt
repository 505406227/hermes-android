package app.hermes.android

import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Dedicated channels use a real Upgrade outcome, never a minted grant or a queued send. */
internal fun OkHttpClient.openObservedSocket(
    services: ServiceAvailability?,
    target: ServiceTarget?,
    request: Request,
    listener: WebSocketListener,
): WebSocket {
    if (services == null || target == null) return newWebSocket(request, listener)
    if (!services.isCurrent(target)) throw ApiException("访问范围已变化。请重新打开。", 403)
    services.requireRead(target, manual = true)
    val attempt = services.begin(target)
    val opened = AtomicBoolean()
    val stopped = AtomicBoolean()
    val exposed = AtomicReference<WebSocket?>()

    // Some owners compare by reference. Even a callback delivered before newWebSocket returns
    // must see the identical socket, and local shutdown must not register a service outage.
    fun tracked(wire: WebSocket): WebSocket {
        exposed.get()?.let { return it }
        val wrapper =
            object : WebSocket by wire {
                override fun close(
                    code: Int,
                    reason: String?,
                ): Boolean {
                    stopped.set(true)
                    return wire.close(code, reason)
                }

                override fun cancel() {
                    stopped.set(true)
                    wire.cancel()
                }

                override fun send(text: String): Boolean = !stopped.get() && services.isCurrent(target) && wire.send(text)

                override fun send(bytes: ByteString): Boolean = !stopped.get() && services.isCurrent(target) && wire.send(bytes)
            }
        exposed.compareAndSet(null, wrapper)
        return requireNotNull(exposed.get())
    }

    fun accept(wire: WebSocket): Boolean {
        if (stopped.get()) return false
        if (services.isCurrent(target)) return true
        tracked(wire).cancel()
        return false
    }

    fun recordClose(code: Int) {
        if (!stopped.compareAndSet(false, true)) return
        when (code) {
            1000, 1001, 4409, 4410 -> Unit
            1003 -> attempt.failure(ServiceIssue.INVALID_RESPONSE)
            1008, 4403 -> attempt.failure(ServiceIssue.PERMISSION)
            1011, 1012 -> attempt.failure(ServiceIssue.SERVER)
            1013 -> attempt.failure(ServiceIssue.RATE_LIMITED)
            4401 -> attempt.failure(ServiceIssue.AUTHENTICATION)
            4000 -> attempt.partial(ServiceIssue.PERMISSION)
            else -> attempt.failure(ServiceIssue.INTERRUPTED)
        }
    }

    val callbacks =
        object : WebSocketListener() {
            override fun onOpen(
                webSocket: WebSocket,
                response: Response,
            ) {
                if (!accept(webSocket)) return
                opened.set(true)
                attempt.success()
                listener.onOpen(tracked(webSocket), response)
            }

            override fun onMessage(
                webSocket: WebSocket,
                text: String,
            ) {
                if (accept(webSocket)) listener.onMessage(tracked(webSocket), text)
            }

            override fun onMessage(
                webSocket: WebSocket,
                bytes: ByteString,
            ) {
                if (accept(webSocket)) listener.onMessage(tracked(webSocket), bytes)
            }

            override fun onClosing(
                webSocket: WebSocket,
                code: Int,
                reason: String,
            ) {
                recordClose(code)
                listener.onClosing(tracked(webSocket), code, reason)
            }

            override fun onClosed(
                webSocket: WebSocket,
                code: Int,
                reason: String,
            ) {
                recordClose(code)
                listener.onClosed(tracked(webSocket), code, reason)
            }

            override fun onFailure(
                webSocket: WebSocket,
                t: Throwable,
                response: Response?,
            ) {
                if (stopped.compareAndSet(false, true)) {
                    if (t.isLocalSocketAbort()) {
                        attempt.abandon()
                    } else {
                        attempt.socketFailed(t, response, opened.get())
                    }
                }
                listener.onFailure(tracked(webSocket), t, response)
            }
        }
    return try {
        tracked(newWebSocket(request, callbacks))
    } catch (failure: Throwable) {
        if (stopped.compareAndSet(false, true)) {
            if (failure.isLocalSocketAbort()) {
                attempt.abandon()
            } else {
                val issue = transportIssue(failure)
                if (issue != null) attempt.failure(issue) else attempt.abandon()
            }
        }
        throw failure
    }
}

private fun Throwable.isLocalSocketAbort(): Boolean =
    this is CancellationException ||
        this is NativeWriteGuardAbortedException ||
        this is DeferredServiceReadIOException ||
        this is AuthRefreshBackoffIOException ||
        this is AuthRefreshBackoffException ||
        this is AuthRefreshBackoffApiException ||
        this is ServiceReadDeferred ||
        this is RpcActionDeferred

internal fun liveVoiceService(engine: LiveVoiceChatMode): ServiceId =
    when (engine) {
        LiveVoiceChatMode.GPT_LIVE -> ServiceId.VOICE_DIRECT_GPT
        LiveVoiceChatMode.GROK_LIVE -> ServiceId.VOICE_DIRECT_XAI
        LiveVoiceChatMode.GEMINI_LIVE -> ServiceId.VOICE_DIRECT_GEMINI
        LiveVoiceChatMode.ELEVENLABS_LIVE -> ServiceId.VOICE_DIRECT_ELEVENLABS
        else -> ServiceId.VOICE_DIRECT
    }
