package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class VoiceStreamPath(
    val path: String,
) {
    Input("/api/audio/transcribe-stream"),
    Output("/api/audio/speak-stream"),
}

internal enum class VoiceStreamPurpose(
    val queryValue: String?,
) {
    Dictation(null),
    Conversation("conversation"),
}

internal fun buildVoiceStreamUrl(
    origin: HttpUrl,
    path: VoiceStreamPath,
    profile: String,
    purpose: VoiceStreamPurpose = VoiceStreamPurpose.Dictation,
): HttpUrl {
    val cleanProfile = profile.trim()
    require(nativeProfileName.matches(cleanProfile) && cleanProfile !in setOf("all", "current")) { "无效的 Bot 名称" }
    return requireNotNull(origin.resolve(path.path))
        .newBuilder()
        .addQueryParameter("profile", cleanProfile)
        .apply {
            if (path == VoiceStreamPath.Input) {
                purpose.queryValue?.let { addQueryParameter("purpose", it) }
            }
        }.build()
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
    private val done = AtomicBoolean(false)
    private val socketRef = AtomicReference<WebSocket?>(null)
    private val terminalError = AtomicReference<ApiException?>(null)
    private var bytesReceived = 0L
    private var textReceived = 0L

    fun dial(
        client: OkHttpClient,
        request: Request,
    ) {
        val ws = client.newWebSocket(request, this)
        socketRef.set(ws)
        if (revoked.get()) {
            ws.cancel()
        }
    }

    fun openTimedOut() {
        if (observing.getAndSet(false)) connectionCheck?.failure(ServiceIssue.TIMEOUT)
        recordTerminalError(ApiException("语音连接超时", httpCode = 504, retryable = true))
    }

    suspend fun awaitReady() = opened.await()

    override fun onOpen(
        webSocket: WebSocket,
        response: Response,
    ) {
        socketRef.compareAndSet(null, webSocket)
        if (revoked.get()) {
            abort(webSocket)
            return
        }
        if (response.code != 101 || response.headers.values(WS_PROTOCOL_HEADER) != listOf(GATEWAY_PROTOCOL)) {
            if (observing.getAndSet(false)) connectionCheck?.httpFailure(response)
            recordHttpError(response.code)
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
        val control = runCatching { StrictJsonReader(text).read() as? JSONObject }.getOrNull()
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

    private fun recordTerminalError(error: ApiException) {
        terminalError.compareAndSet(null, error)
    }

    private fun recordHttpError(code: Int) {
        when (code) {
            401 -> recordTerminalError(ApiException("登录已失效", httpCode = 401, retryable = false))
            403 -> recordTerminalError(ApiException("无权访问实时语音服务", httpCode = 403, retryable = false))
            429 -> recordTerminalError(ApiException("语音服务请求过于频繁", httpCode = 429, retryable = true))
        }
    }

    private fun finish() {
        opened.completeExceptionally(terminalError.get() ?: ApiException("语音连接不可用"))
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
        when (code) {
            4401 -> {
                if (observing.getAndSet(false)) connectionCheck?.failure(ServiceIssue.AUTHENTICATION)
                recordTerminalError(ApiException("登录已失效", httpCode = 401, retryable = false))
            }
            4403 -> {
                if (observing.getAndSet(false)) connectionCheck?.failure(ServiceIssue.PERMISSION)
                recordTerminalError(ApiException("无权访问实时语音服务", httpCode = 403, retryable = false))
            }
            else -> {
                if (observing.getAndSet(false) && code != 1000) connectionCheck?.failure(ServiceIssue.INTERRUPTED)
            }
        }
        finish()
    }

    override fun onFailure(
        webSocket: WebSocket,
        t: Throwable,
        response: Response?,
    ) {
        if (observing.getAndSet(false)) connectionCheck?.socketFailed(t, response, opened.isCompleted)
        response?.code?.let(::recordHttpError)
        finish()
    }

    private fun abort(webSocket: WebSocket?) {
        observing.set(false)
        revoked.set(true)
        finish()
        webSocket?.cancel()
    }

    fun revoke() = abort(socketRef.get())

    private fun checkCurrent(): WebSocket {
        if (revoked.get()) throw (terminalError.get() ?: ApiException("语音连接中断"))
        checkScope()
        return socketRef.get() ?: voiceStreamFailed()
    }

    suspend fun send(command: JSONObject) {
        currentCoroutineContext().ensureActive()
        val ws = checkCurrent()
        if (!ws.send(command.toString())) voiceStreamFailed()
    }

    suspend fun send(audio: ByteString) {
        currentCoroutineContext().ensureActive()
        if (path != VoiceStreamPath.Input || audio.size !in 2..32_000 || audio.size % 2 != 0) voiceStreamFailed()
        val ws = checkCurrent()
        if (ws.queueSize() > 128 * 1024 || !ws.send(audio)) voiceStreamFailed()
    }

    suspend fun receive(): VoiceFrame {
        val timeout = if (path == VoiceStreamPath.Input) 135_000L else 45_000L
        val result = withTimeoutOrNull(timeout) { incoming.receiveCatching() }
        if (result == null) {
            if (observing.getAndSet(false)) connectionCheck?.failure(ServiceIssue.TIMEOUT)
            throw ApiException("语音连接超时", httpCode = 504, retryable = true)
        }
        val frame = result.getOrNull() ?: throw (terminalError.get() ?: ApiException("语音连接中断"))
        currentCoroutineContext().ensureActive()
        checkCurrent()
        return frame
    }

    fun completed() {
        done.set(true)
    }

    fun close() {
        observing.set(false)
        val ws = socketRef.get()
        if (ws != null && !revoked.get()) {
            if (!done.get() && path == VoiceStreamPath.Input) {
                // Do not drain queued microphone data on cancellation.
                ws.cancel()
            } else {
                if (!done.get()) runCatching { ws.send("""{"stop":true}""") }
                ws.close(1000, null)
            }
        }
        incoming.cancel()
    }
}
