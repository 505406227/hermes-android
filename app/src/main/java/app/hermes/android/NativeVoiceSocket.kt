package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal enum class VoiceStreamPath(
    val path: String,
) {
    Input("/api/audio/transcribe-stream"),
    Output("/api/audio/speak-stream"),
}

internal sealed interface VoiceFrame {
    data class Audio(
        val bytes: ByteString,
    ) : VoiceFrame

    data class Control(
        val data: JSONObject,
    ) : VoiceFrame
}

internal fun voiceStreamFailed(): Nothing = throw ApiException("语音连接中断")

/** Never pool, log or redial an audio socket. Buffers are bounded even when the player is slow. */
internal class NativeVoiceSocket(
    private val path: VoiceStreamPath,
    private val checkScope: () -> Unit,
    private val connectionCheck: ServiceObservation? = null,
) : WebSocketListener() {
    private val observing = AtomicBoolean(true)
    private val opened = CompletableDeferred<Unit>()
    private val incoming = Channel<VoiceFrame>(512)
    private val revoked = AtomicBoolean(false)
    private lateinit var socket: WebSocket
    private var bytesReceived = 0L
    private var textReceived = 0L
    private var done = false

    fun dial(
        client: OkHttpClient,
        request: Request,
    ) {
        socket = client.newWebSocket(request, this)
    }

    fun openTimedOut() {
        if (observing.getAndSet(false)) connectionCheck?.failure(ServiceIssue.TIMEOUT)
    }

    suspend fun awaitReady() = opened.await()

    override fun onOpen(
        webSocket: WebSocket,
        response: Response,
    ) {
        if (response.code != 101 || response.headers.values(WS_PROTOCOL_HEADER) != listOf(GATEWAY_PROTOCOL) || revoked.get()) {
            if (observing.getAndSet(false)) connectionCheck?.httpFailure(response)
            abort(webSocket)
            return
        }
        if (observing.get()) connectionCheck?.success()
        opened.complete(Unit)
    }

    override fun onMessage(
        webSocket: WebSocket,
        text: String,
    ) {
        textReceived += text.length
        if (text.length > 128 * 1024 || textReceived > 8L * 1024 * 1024) {
            abort(webSocket)
            return
        }
        val control = runCatching { JSONObject(text) }.getOrNull()
        if (control == null || !incoming.trySend(VoiceFrame.Control(control)).isSuccess) abort(webSocket)
    }

    override fun onMessage(
        webSocket: WebSocket,
        bytes: ByteString,
    ) {
        bytesReceived += bytes.size
        if (path != VoiceStreamPath.Output ||
            bytes.size == 0 ||
            bytes.size % 2 != 0 ||
            bytesReceived > MAX_VOICE_SPEAK_DECODED_BYTES ||
            !incoming.trySend(VoiceFrame.Audio(bytes)).isSuccess
        ) {
            abort(webSocket)
        }
    }

    private fun finish() {
        opened.completeExceptionally(ApiException("语音连接不可用"))
        incoming.close()
    }

    override fun onClosing(
        webSocket: WebSocket,
        code: Int,
        reason: String,
    ) {
        closedByServer(code)
        webSocket.close(1000, null)
    }

    override fun onClosed(
        webSocket: WebSocket,
        code: Int,
        reason: String,
    ) = closedByServer(code)

    private fun closedByServer(code: Int) {
        if (observing.getAndSet(false) && code != 1000) connectionCheck?.failure(ServiceIssue.INTERRUPTED)
        finish()
    }

    override fun onFailure(
        webSocket: WebSocket,
        t: Throwable,
        response: Response?,
    ) {
        if (observing.getAndSet(false)) connectionCheck?.socketFailed(t, response, opened.isCompleted)
        finish()
    }

    private fun abort(webSocket: WebSocket) {
        observing.set(false)
        revoked.set(true)
        finish()
        webSocket.cancel()
    }

    fun revoke() = abort(socket)

    private fun checkCurrent() {
        if (revoked.get()) voiceStreamFailed()
        checkScope()
    }

    suspend fun send(command: JSONObject) {
        currentCoroutineContext().ensureActive()
        checkCurrent()
        if (!socket.send(command.toString())) voiceStreamFailed()
    }

    suspend fun send(audio: ByteString) {
        currentCoroutineContext().ensureActive()
        checkCurrent()
        if (socket.queueSize() > 128 * 1024 || !socket.send(audio)) voiceStreamFailed()
    }

    suspend fun receive(): VoiceFrame {
        val timeout = if (path == VoiceStreamPath.Input) 135_000L else 45_000L
        val result = withTimeoutOrNull(timeout) { incoming.receiveCatching() }
        if (result == null && observing.getAndSet(false)) connectionCheck?.failure(ServiceIssue.TIMEOUT)
        val frame = result?.getOrNull() ?: voiceStreamFailed()
        currentCoroutineContext().ensureActive()
        checkCurrent()
        return frame
    }

    fun completed() {
        done = true
    }

    fun close() {
        observing.set(false)
        if (::socket.isInitialized && !revoked.get()) {
            if (!done && path == VoiceStreamPath.Input) {
                // Do not drain queued microphone data on cancellation.
                socket.cancel()
            } else {
                if (!done) socket.send("""{"stop":true}""")
                socket.close(1000, null)
            }
        }
        incoming.cancel()
    }
}
