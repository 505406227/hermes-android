package app.hermes.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private const val CHAINED_SPEECH_RMS_THRESHOLD: Double = 450.0
private const val CHAINED_SILENCE_COMMIT_MS: Long = 900L

// ---------------------------------------------------------------------------
// Real Android 14+ Full-Duplex Media Transport (`LiveVoiceMediaSession`)
// ---------------------------------------------------------------------------

internal interface LiveVoiceAudioCapture : Closeable {
    val sampleRate: Int

    fun read(): ByteArray?

    fun captureProblem(): String?
}

internal interface LiveVoiceAudioPlayback : Closeable {
    val sampleRate: Int

    fun write(pcm16: ByteArray): Int

    fun interruptAndFlush()
}

internal interface LiveVoiceAudioRouter : Closeable {
    fun acquire(speakerphone: Boolean)

    fun setSpeakerphone(enabled: Boolean)
}

internal class AndroidLiveVoiceAudioCapture(
    private val context: Context,
    override val sampleRate: Int = LIVE_INPUT_RATE,
) : LiveVoiceAudioCapture {
    private val recorder: AudioRecord
    private val buffer = ByteArray(sampleRate * 2 * 40 / 1000)
    private val closed = AtomicBoolean(false)

    init {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("RECORD_AUDIO permission not granted")
        }
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minBuf > 0) { "无法初始化麦克风录音缓冲区" }
        val format =
            AudioFormat
                .Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
        recorder =
            AudioRecord
                .Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuf * 2, buffer.size * 4))
                .build()
        try {
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "麦克风未能启动采集" }
        } catch (err: RuntimeException) {
            recorder.release()
            throw err
        }
    }

    override fun read(): ByteArray? {
        if (closed.get()) return null
        val size = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
        if (size <= 0) return null
        return buffer.copyOf(size)
    }

    override fun captureProblem(): String? {
        if (closed.get()) return null
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return "麦克风录音权限已收回"
        }
        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            return "麦克风通道已中断"
        }
        if (recorder.activeRecordingConfiguration?.isClientSilenced == true) {
            return "麦克风已被系统静音"
        }
        return null
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { recorder.stop() }
        runCatching { recorder.release() }
        buffer.fill(0)
    }
}

internal class AndroidLiveVoiceAudioPlayback(
    override val sampleRate: Int = DEFAULT_LIVE_OUTPUT_RATE,
) : LiveVoiceAudioPlayback {
    private val track: AudioTrack
    private val closed = AtomicBoolean(false)
    private val interruptGeneration = AtomicLong(0L)
    private val lock = Any()

    init {
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minBuf > 0) { "无法初始化语音播放缓冲区" }
        val attributes =
            AudioAttributes
                .Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        val format =
            AudioFormat
                .Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
        track =
            AudioTrack
                .Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(minBuf * 2, sampleRate / 2))
                .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            throw IllegalStateException("AudioTrack 初始化失败")
        }
        track.play()
    }

    override fun write(pcm16: ByteArray): Int {
        if (closed.get() || pcm16.isEmpty()) return 0
        val startGen = interruptGeneration.get()
        var offset = 0
        var attempts = 0
        while (offset < pcm16.size && !closed.get() && interruptGeneration.get() == startGen && attempts < 200) {
            val written =
                synchronized(lock) {
                    if (closed.get() || interruptGeneration.get() != startGen) return@synchronized -1
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        runCatching { track.play() }
                    }
                    track.write(pcm16, offset, pcm16.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                }
            if (written < 0) break
            if (written == 0) {
                attempts++
                Thread.sleep(5L)
            } else {
                offset += written
            }
        }
        return offset
    }

    override fun interruptAndFlush() {
        interruptGeneration.incrementAndGet()
        synchronized(lock) {
            if (closed.get()) return
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.play() }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.release() }
        }
    }
}

internal class AndroidLiveVoiceAudioRouter(
    private val context: Context,
) : LiveVoiceAudioRouter {
    private val audioManager: AudioManager? = context.getSystemService(AudioManager::class.java)
    private var previousMode: Int? = null
    private var focusRequest: AudioFocusRequest? = null
    private val acquired = AtomicBoolean(false)

    override fun acquire(speakerphone: Boolean) {
        val manager = audioManager ?: return
        if (!acquired.compareAndSet(false, true)) {
            setSpeakerphone(speakerphone)
            return
        }
        previousMode = runCatching { manager.mode }.getOrNull()
        val attrs =
            AudioAttributes
                .Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        val req =
            AudioFocusRequest
                .Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .build()
        focusRequest = req
        runCatching { manager.requestAudioFocus(req) }
        runCatching { manager.mode = AudioManager.MODE_IN_COMMUNICATION }
        setSpeakerphone(speakerphone)
    }

    override fun setSpeakerphone(enabled: Boolean) {
        val manager = audioManager ?: return
        runCatching {
            val devices = manager.availableCommunicationDevices
            val targetType =
                if (enabled) {
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                } else {
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                }
            val preferred = devices.firstOrNull { it.type == targetType }
            if (preferred != null) {
                manager.setCommunicationDevice(preferred)
            } else if (!enabled) {
                manager.clearCommunicationDevice()
            }
        }
    }

    override fun close() {
        if (!acquired.compareAndSet(true, false)) return
        val manager = audioManager ?: return
        runCatching { manager.clearCommunicationDevice() }
        previousMode?.let { prev -> runCatching { manager.mode = prev } }
        previousMode = null
        focusRequest?.let { req -> runCatching { manager.abandonAudioFocusRequest(req) } }
        focusRequest = null
    }
}

@Immutable
internal data class LiveVoiceMediaSnapshot(
    val phase: LiveVoiceCallPhase = LiveVoiceCallPhase.IDLE,
    val captions: List<LiveVoiceCaption> = emptyList(),
    val muted: Boolean = false,
    val speakerphone: Boolean = true,
    val bargeInCount: Int = 0,
    val activeGrant: LiveVoiceSessionGrant? = null,
    val transportConnected: Boolean = false,
    val lastError: String? = null,
)

/**
 * Full-duplex Android 14+ voice media session bridging [LiveVoiceAudioCapture] (`AudioRecord`),
 * [LiveVoiceAudioPlayback] (`AudioTrack`), [LiveVoiceAudioRouter] (`AudioManager`), and OkHttp
 * WebSocket audio/event streams (`grant.transportUrl` or Hermes `/api/audio/{transcribe,speak}-stream`)
 * directly into [LiveVoiceSessionController] and an observable [StateFlow] of [LiveVoiceMediaSnapshot].
 *
 * Extracted out of `LiveVoiceClient.kt` so downstream WebRTC / lifecycle / delegation work can evolve
 * cleanly without inflating the HTTP client.
 */
internal class LiveVoiceMediaSession(
    private val context: Context?,
    private val origin: HttpUrl,
    @Suppress("UNUSED_PARAMETER")
    authenticatedClient: OkHttpClient,
    private val nativeGateway: NativeGateway? = null,
    private val onChainedUserTurn: (suspend (profile: String, sessionId: String?, transcript: String) -> String?)? = null,
    private val captureFactory: (sampleRate: Int) -> LiveVoiceAudioCapture = { rate ->
        AndroidLiveVoiceAudioCapture(requireNotNull(context).applicationContext, rate)
    },
    private val playbackFactory: (sampleRate: Int) -> LiveVoiceAudioPlayback = { rate ->
        AndroidLiveVoiceAudioPlayback(rate)
    },
    private val audioRouterFactory: () -> LiveVoiceAudioRouter = {
        AndroidLiveVoiceAudioRouter(requireNotNull(context).applicationContext)
    },
    private val webRtcSessionFactory: (listener: GptLiveWebRtcListener) -> GptLiveWebRtcSession = { listener ->
        GptLiveWebRtcTransport(
            context = requireNotNull(context).applicationContext,
            listener = listener,
        )
    },
    private val clock: () -> Long = System::currentTimeMillis,
    directWebSocketClient: OkHttpClient? = null,
    private val services: ServiceAvailability? = null,
) : Closeable {
    // Dedicated unauthenticated WebSocket client: never inherits HermesNativeAuth interceptors or cookies,
    // which would reject Upgrade: websocket or non-origin vendor hosts (xAI, Gemini, ElevenLabs).
    private val ownsDirectWsHttp: Boolean = directWebSocketClient == null
    private val directWsHttp: OkHttpClient =
        (directWebSocketClient?.newBuilder() ?: OkHttpClient.Builder())
            .cache(null)
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .pingInterval(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()

    private val controllerLock = Any()
    private val webRtcMuteMutex = Mutex()
    private val mutedFlag = AtomicBoolean(false)
    private val speakerphoneFlag = AtomicBoolean(true)
    private val transportConnectedFlag = AtomicBoolean(false)
    private val commitUtteranceSignal = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    private val activeJob = AtomicReference<Job?>(null)
    private val activeSpeakJob = AtomicReference<Job?>(null)
    private val activeDirectSocket = AtomicReference<WebSocket?>(null)
    private val activeSpeakDirectSocket = AtomicReference<WebSocket?>(null)
    private val activeSpeakNativeSocket = AtomicReference<NativeVoiceSocket?>(null)
    private val activeWebRtcRef = AtomicReference<GptLiveWebRtcSession?>(null)
    private val activeWireProtocolRef = AtomicReference(LiveWireProtocol.LIVE)
    private val webRtcScopeRef = AtomicReference<CoroutineScope?>(null)
    private val captureRef = AtomicReference<LiveVoiceAudioCapture?>(null)
    private val playbackRef = AtomicReference<LiveVoiceAudioPlayback?>(null)
    private val audioRouterRef = AtomicReference<LiveVoiceAudioRouter?>(null)
    private val activeEngineRef = AtomicReference(LiveVoiceChatMode.CHAINED)
    private val activeProfileRef = AtomicReference("default")
    private val lastErrorRef = AtomicReference<String?>(null)

    internal val controller: LiveVoiceSessionController =
        LiveVoiceSessionController(
            clock = clock,
            onStopPlayback = { interruptPlaybackHardware() },
            onSendBargeInSignal = { sendBargeInOverActiveTransport() },
        )

    private val _state = MutableStateFlow(snapshotLocked())
    val state: StateFlow<LiveVoiceMediaSnapshot> = _state.asStateFlow()

    fun start(
        grant: LiveVoiceSessionGrant,
        profile: String,
        chatSessionId: String? = null,
        scope: CoroutineScope,
        onEnded: () -> Unit = {},
    ) {
        stopResourcesOnly()
        closed.set(false)
        mutedFlag.set(false)
        commitUtteranceSignal.set(false)
        lastErrorRef.set(null)
        activeEngineRef.set(grant.resolvedEngine)
        activeProfileRef.set(profile)

        synchronized(controllerLock) {
            controller.setSpeakerphone(speakerphoneFlag.get())
            controller.beginConnecting()
            publishLocked()
        }

        val job =
            scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                if (closed.get()) return@launch
                try {
                    if (grant.resolvedEngine != LiveVoiceChatMode.CHAINED && grant.transportUrl.isNullOrBlank()) {
                        val msg =
                            if (grant.resolvedEngine == LiveVoiceChatMode.GPT_LIVE) {
                                "GPT-Live 需要 WebRTC 传输通道，未静默切换为串联模式"
                            } else {
                                "${grant.resolvedEngine.label} 缺少实时语音传输地址，未静默切换为串联模式"
                            }
                        failSession(msg)
                        return@launch
                    }

                    val router = audioRouterFactory()
                    audioRouterRef.set(router)
                    router.acquire(speakerphoneFlag.get())

                    val capture = captureFactory(liveVoiceInputSampleRate(grant.resolvedEngine))
                    captureRef.set(capture)

                    if (grant.resolvedEngine != LiveVoiceChatMode.CHAINED) {
                        val playback = playbackFactory(DEFAULT_LIVE_OUTPUT_RATE)
                        playbackRef.set(playback)
                        runDirectLiveWebSocket(grant, profile, capture, playback)
                    } else {
                        runChainedVoiceLoop(grant, profile, chatSessionId, capture)
                    }
                    if (!closed.get()) {
                        synchronized(controllerLock) {
                            if (controller.phase != LiveVoiceCallPhase.ERROR &&
                                controller.phase != LiveVoiceCallPhase.ENDED
                            ) {
                                controller.endSession("通话已结束")
                                publishLocked()
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: SecurityException) {
                    failSession("未获得麦克风录音权限，请在系统设置中开启权限后重试")
                } catch (err: Exception) {
                    val msg =
                        err.message
                            ?.let(::sanitizeLiveVoiceErrorMessage)
                            ?.takeIf { it.isNotBlank() }
                            ?: "实时语音传输异常"
                    failSession(msg)
                } finally {
                    transportConnectedFlag.set(false)
                    closeMediaHandlesOnly()
                    synchronized(controllerLock) { publishLocked() }
                    onEnded()
                }
            }
        activeJob.set(job)
        if (closed.get()) {
            job.cancel()
            return
        }
        job.start()
    }

    /**
     * Opens and runs a GPT-Live WebRTC call via [LiveVoiceHandshake] + [GptLiveWebRtcSession]:
     * 1. Generates byte-exact CRLF SDP offer with audio strictly disabled.
     * 2. Executes owner-pinned [LiveVoiceHandshake.openSession] and immediately hands off [LiveVoiceReleaseHandle].
     * 3. Applies remote SDP answer, waits for `oai-events` DataChannel `OPEN`, and only then activates audio.
     * 4. Forwards captions, mute/unmute, barge-in (`response.cancel`), and remote/local close cleanly.
     */
    suspend fun openAndStartGptLive(
        owner: LiveVoiceOwnerScope,
        currentOwner: () -> LiveVoiceOwnerScope?,
        handshake: LiveVoiceHandshake,
        plan: LiveVoiceStartPlan.Ready,
        userConfirmedStart: Boolean,
        scope: CoroutineScope,
        history: List<LiveHistoryMessage> = emptyList(),
        isCancelledBeforeReturn: () -> Boolean = { false },
        beforeSend: () -> Unit = {},
        onReleaseHandleReady: (LiveVoiceReleaseHandle) -> Unit = {},
        onEnded: () -> Unit = {},
    ): LiveVoiceHandshakeOutcome {
        require(plan.targetEngine == LiveVoiceChatMode.GPT_LIVE) { "仅 GPT-Live 支持 WebRTC 建连" }
        stopResourcesOnly()
        closed.set(false)
        mutedFlag.set(false)
        commitUtteranceSignal.set(false)
        lastErrorRef.set(null)
        activeEngineRef.set(LiveVoiceChatMode.GPT_LIVE)
        activeProfileRef.set(owner.profile)
        webRtcScopeRef.set(scope)

        synchronized(controllerLock) {
            controller.setSpeakerphone(speakerphoneFlag.get())
            controller.beginConnecting()
            publishLocked()
        }

        val dataChannelOpen = CompletableDeferred<Unit>()
        val closedSignal = CompletableDeferred<String>()
        lateinit var rtc: GptLiveWebRtcSession
        val rtcListener =
            object : GptLiveWebRtcListener {
                override fun onConnectionStateChanged(state: GptLiveConnectionState) {
                    if (state == GptLiveConnectionState.FAILED || state == GptLiveConnectionState.CLOSED) {
                        val detail = if (state == GptLiveConnectionState.FAILED) "GPT-Live WebRTC 连接失败" else "GPT-Live 通话已断开"
                        if (!dataChannelOpen.isCompleted) {
                            dataChannelOpen.completeExceptionally(ApiException(detail, 502))
                        }
                        closedSignal.complete(state.name.lowercase())
                    }
                }

                override fun onDataChannelStateChanged(state: GptLiveDataChannelState) {
                    when (state) {
                        GptLiveDataChannelState.OPEN -> dataChannelOpen.complete(Unit)
                        GptLiveDataChannelState.CLOSED -> {
                            if (!dataChannelOpen.isCompleted) {
                                dataChannelOpen.completeExceptionally(ApiException("GPT-Live 数据通道已关闭", 502))
                            }
                            closedSignal.complete("data_channel_closed")
                        }
                        else -> Unit
                    }
                }

                override fun onDataChannelMessage(message: GptLiveDataMessage) {
                    if (closed.get() || activeWebRtcRef.get() !== rtc || message.binary) return
                    val events = parseLiveVoiceInboundTextFrame(message.decodeUtf8())
                    for (ev in events) {
                        handleWebRtcInboundEvent(ev, rtc, closedSignal)
                    }
                }

                override fun onAudioError(detail: String) {
                    if (closed.get() || activeWebRtcRef.get() !== rtc) return
                    failSession(sanitizeLiveVoiceErrorMessage(detail).ifBlank { "语音音频通道异常" })
                }

                override fun onClosed(reason: String) {
                    if (!dataChannelOpen.isCompleted) {
                        dataChannelOpen.completeExceptionally(ApiException("GPT-Live 通话已关闭", 502))
                    }
                    closedSignal.complete(reason)
                }
            }

        rtc = webRtcSessionFactory(rtcListener)
        activeWebRtcRef.set(rtc)

        var releaseHandleDelivered = false
        val outcome: LiveVoiceHandshakeOutcome =
            try {
                val offerSdp = rtc.createOffer()
                if (closed.get() || isCancelledBeforeReturn() || !owner.matches(currentOwner())) {
                    throw CancellationException("live_voice_cancelled")
                }
                val handshakeResult =
                    handshake.openSession(
                        owner = owner,
                        currentOwner = currentOwner,
                        plan = plan,
                        userConfirmedStart = userConfirmedStart,
                        sdpOffer = offerSdp,
                        history = history,
                        isCancelledBeforeReturn = { closed.get() || isCancelledBeforeReturn() },
                        beforeSend = beforeSend,
                    )
                releaseHandleDelivered = true
                onReleaseHandleReady(handshakeResult.releaseHandle)
                if (handshakeResult.releasedOnLateCancel != null ||
                    closed.get() ||
                    isCancelledBeforeReturn() ||
                    !owner.matches(currentOwner())
                ) {
                    activeWebRtcRef.compareAndSet(rtc, null)
                    runCatching { rtc.stopAudioImmediately() }
                    runCatching { rtc.close("cancelled_during_open") }
                    synchronized(controllerLock) {
                        controller.endSession("通话已取消")
                        publishLocked()
                    }
                    onEnded()
                    return handshakeResult
                }
                activeWireProtocolRef.set(handshakeResult.grant.wireProtocol)
                rtc.applyAnswer(requireNotNull(handshakeResult.grant.sdpAnswer))
                handshakeResult
            } catch (cancelled: CancellationException) {
                activeWebRtcRef.compareAndSet(rtc, null)
                runCatching { rtc.stopAudioImmediately() }
                runCatching { rtc.close("cancelled") }
                synchronized(controllerLock) {
                    controller.endSession("通话已取消")
                    publishLocked()
                }
                if (releaseHandleDelivered) onEnded()
                throw cancelled
            } catch (err: Exception) {
                activeWebRtcRef.compareAndSet(rtc, null)
                runCatching { rtc.stopAudioImmediately() }
                runCatching { rtc.close("open_failed") }
                val msg = err.message?.let(::sanitizeLiveVoiceErrorMessage)?.ifBlank { null } ?: "GPT-Live WebRTC 建连失败"
                failSession(msg)
                if (releaseHandleDelivered) onEnded()
                throw err
            }

        val job =
            scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                if (closed.get() || activeWebRtcRef.get() !== rtc) return@launch
                try {
                    val router = audioRouterFactory()
                    audioRouterRef.set(router)
                    router.acquire(speakerphoneFlag.get())

                    if (rtc.dataChannelState != GptLiveDataChannelState.OPEN) {
                        withTimeoutOrNull(15_000L) { dataChannelOpen.await() }
                            ?: throw ApiException("GPT-Live 数据通道建连超时", 504)
                    }
                    if (closed.get() || activeWebRtcRef.get() !== rtc || !owner.matches(currentOwner())) {
                        return@launch
                    }
                    rtc.activateAudio(
                        GptLiveAudioActivation(
                            userInitiated = userConfirmedStart,
                            protocolReady = true,
                            enableCapture = true,
                            enablePlayback = true,
                        ),
                    )
                    synchronized(controllerLock) {
                        if (closed.get() || activeWebRtcRef.get() !== rtc) return@launch
                        transportConnectedFlag.set(true)
                        controller.onSessionEstablished(outcome.grant)
                        publishLocked()
                    }
                    outcome.grant.sessionUpdateJson?.takeIf { it.isNotBlank() }?.let { raw ->
                        runCatching { StrictJsonReader(raw).read() as? JSONObject }.getOrNull()?.let { obj ->
                            for (frame in encodeGptLiveClientEvent(outcome.grant.wireProtocol, obj)) {
                                rtc.sendText(frame.toString())
                            }
                        }
                    }
                    val endReason = closedSignal.await()
                    if (!closed.get() && activeWebRtcRef.get() === rtc) {
                        synchronized(controllerLock) {
                            if (endReason == "failed" || endReason == "connection_failed") {
                                lastErrorRef.set("GPT-Live WebRTC 连接中断")
                                controller.fail("GPT-Live WebRTC 连接中断")
                            } else {
                                controller.endSession("通话已结束")
                            }
                            publishLocked()
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: SecurityException) {
                    failSession("未获得麦克风录音权限，请在系统设置中开启权限后重试")
                } catch (err: Exception) {
                    val msg =
                        err.message
                            ?.let(::sanitizeLiveVoiceErrorMessage)
                            ?.takeIf { it.isNotBlank() }
                            ?: "GPT-Live WebRTC 通话异常"
                    failSession(msg)
                } finally {
                    transportConnectedFlag.set(false)
                    if (activeWebRtcRef.compareAndSet(rtc, null)) {
                        runCatching { rtc.stopAudioImmediately() }
                        runCatching { rtc.close("ended") }
                    }
                    closeMediaHandlesOnly()
                    synchronized(controllerLock) { publishLocked() }
                    onEnded()
                }
            }
        activeJob.set(job)
        if (closed.get() || activeWebRtcRef.get() !== rtc) {
            job.cancel()
            if (activeWebRtcRef.compareAndSet(rtc, null)) {
                runCatching { rtc.stopAudioImmediately() }
                runCatching { rtc.close("stopped") }
            }
            onEnded()
            return outcome
        }
        job.start()
        return outcome
    }

    private fun handleWebRtcInboundEvent(
        event: LiveVoiceInboundEvent,
        rtc: GptLiveWebRtcSession,
        closedSignal: CompletableDeferred<String>,
    ) {
        if (closed.get() || activeWebRtcRef.get() !== rtc) return
        when (event) {
            is LiveVoiceInboundEvent.UserTranscript -> {
                synchronized(controllerLock) {
                    if (activeWebRtcRef.get() !== rtc) return
                    if (event.isFinal) {
                        controller.onUserSpeechFinal(event.text)
                    } else {
                        controller.onUserSpeechPartial(event.text)
                    }
                    publishLocked()
                }
            }
            is LiveVoiceInboundEvent.AssistantTranscript -> {
                synchronized(controllerLock) {
                    if (activeWebRtcRef.get() !== rtc) return
                    controller.onAssistantSpeechChunk(event.text, event.isFinal, event.responseId)
                    publishLocked()
                }
            }
            LiveVoiceInboundEvent.SpeechStarted -> {
                synchronized(controllerLock) {
                    if (activeWebRtcRef.get() !== rtc) return
                    controller.triggerBargeIn()
                    publishLocked()
                }
            }
            is LiveVoiceInboundEvent.TurnComplete -> {
                synchronized(controllerLock) {
                    if (activeWebRtcRef.get() !== rtc) return
                    if (!controller.wasInterrupted(event.responseId) && controller.phase == LiveVoiceCallPhase.SPEAKING) {
                        controller.setMuted(mutedFlag.get())
                        publishLocked()
                    }
                }
            }
            is LiveVoiceInboundEvent.SessionClosed -> {
                closedSignal.complete(event.reason)
            }
            is LiveVoiceInboundEvent.Error -> {
                failSession(event.message)
                closedSignal.complete("error")
            }
            else -> Unit
        }
    }

    fun setMuted(muted: Boolean) {
        mutedFlag.set(muted)
        if (muted && activeEngineRef.get() == LiveVoiceChatMode.GEMINI_LIVE) {
            activeDirectSocket.get()?.let { ws -> runCatching { ws.send(encodeGeminiLiveMuteEndFrame()) } }
        }
        activeWebRtcRef.get()?.let { rtc ->
            val protocol = activeWireProtocolRef.get()
            val wireType = if (muted) "session.input_audio.mute" else "session.input_audio.unmute"
            for (frame in encodeGptLiveClientEvent(protocol, JSONObject().put("type", wireType))) {
                runCatching { rtc.sendText(frame.toString()) }
            }
            webRtcScopeRef.get()?.launch(Dispatchers.IO) {
                webRtcMuteMutex.withLock {
                    runCatching { rtc.setMicrophoneMuted(mutedFlag.get()) }
                }
            }
        }
        synchronized(controllerLock) {
            controller.setMuted(muted)
            publishLocked()
        }
    }

    fun toggleMute(): Boolean {
        val next = !mutedFlag.get()
        setMuted(next)
        return next
    }

    fun setSpeakerphone(enabled: Boolean) {
        speakerphoneFlag.set(enabled)
        audioRouterRef.get()?.setSpeakerphone(enabled)
        synchronized(controllerLock) {
            controller.setSpeakerphone(enabled)
            publishLocked()
        }
    }

    fun toggleSpeakerphone(): Boolean {
        val next = !speakerphoneFlag.get()
        setSpeakerphone(next)
        return next
    }

    fun triggerBargeIn(): Boolean {
        val triggered =
            synchronized(controllerLock) {
                val ok = controller.triggerBargeIn()
                if (ok) publishLocked()
                ok
            }
        if (!triggered) {
            // Even if controller was between phases, flush any residual audio buffer immediately.
            interruptPlaybackHardware()
        }
        return triggered
    }

    fun resumeListeningAfterBargeIn() {
        synchronized(controllerLock) {
            controller.resumeListeningAfterBargeIn()
            publishLocked()
        }
    }

    fun commitUtterance() {
        commitUtteranceSignal.set(true)
    }

    fun speakAssistantText(
        text: String,
        scope: CoroutineScope,
    ) {
        val clean = text.trim()
        if (clean.isEmpty() || closed.get()) return
        val profile = activeProfileRef.get()
        activeSpeakJob.getAndSet(null)?.cancel()
        val job =
            scope.launch(Dispatchers.IO) {
                streamChainedSpeak(profile, clean)
            }
        activeSpeakJob.set(job)
    }

    fun stop(reason: String? = null) {
        closed.set(true)
        stopResourcesOnly()
        synchronized(controllerLock) {
            controller.endSession(reason)
            publishLocked()
        }
    }

    override fun close() {
        stop(reason = null)
        if (ownsDirectWsHttp) {
            runCatching { directWsHttp.dispatcher.executorService.shutdown() }
            runCatching { directWsHttp.connectionPool.evictAll() }
        }
    }

    private fun interruptPlaybackHardware() {
        runCatching { playbackRef.get()?.interruptAndFlush() }
    }

    private fun sendBargeInOverActiveTransport() {
        activeWebRtcRef.get()?.let { rtc ->
            val frames = encodeGptLiveClientEvent(activeWireProtocolRef.get(), JSONObject().put("type", "response.cancel"))
            for (frame in frames) {
                runCatching { rtc.sendText(frame.toString()) }
            }
        }
        val direct = activeDirectSocket.get()
        if (direct != null) {
            runCatching { direct.send(encodeLiveVoiceBargeInFrame(activeEngineRef.get())) }
        }
        activeSpeakDirectSocket.getAndSet(null)?.let { ws ->
            runCatching { ws.send("""{"stop":true}""") }
            runCatching { ws.close(1000, "barge_in") }
        }
        activeSpeakNativeSocket.getAndSet(null)?.let { wire ->
            runCatching { wire.close() }
        }
        activeSpeakJob.getAndSet(null)?.cancel()
    }

    private suspend fun runDirectLiveWebSocket(
        grant: LiveVoiceSessionGrant,
        profile: String,
        capture: LiveVoiceAudioCapture,
        playback: LiveVoiceAudioPlayback,
    ) {
        val wsRequest = buildDirectLiveWebSocketRequest(grant)

        val opened = CompletableDeferred<Unit>()
        val closedSignal = CompletableDeferred<Throwable?>()
        val listener =
            object : WebSocketListener() {
                override fun onOpen(
                    webSocket: WebSocket,
                    response: Response,
                ) {
                    val initFrame =
                        grant.sessionUpdateJson?.takeIf { it.isNotBlank() }
                            ?: if (grant.resolvedEngine == LiveVoiceChatMode.GEMINI_LIVE && !grant.model.isNullOrBlank()) {
                                encodeGeminiLiveSetupFrame(grant.model)
                            } else {
                                null
                            }
                    initFrame?.let { webSocket.send(it) }
                    synchronized(controllerLock) {
                        if (closed.get() || playbackRef.get() !== playback) return
                        transportConnectedFlag.set(true)
                        controller.onSessionEstablished(grant)
                        publishLocked()
                    }
                    opened.complete(Unit)
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    bytes: ByteString,
                ) {
                    if (closed.get() || bytes.size == 0) return
                    handleInboundEvent(LiveVoiceInboundEvent.AudioPcm(bytes.toByteArray()), playback, closedSignal)
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String,
                ) {
                    if (closed.get()) return
                    val events = parseLiveVoiceInboundTextFrame(text)
                    for (ev in events) {
                        handleInboundEvent(ev, playback, closedSignal)
                    }
                }

                override fun onClosing(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    webSocket.close(1000, null)
                    closedSignal.complete(null)
                }

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    closedSignal.complete(null)
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?,
                ) {
                    if (!opened.isCompleted) {
                        opened.completeExceptionally(t)
                    }
                    closedSignal.complete(t)
                }
            }

        val target =
            ServiceTarget(
                liveVoiceService(grant.resolvedEngine),
                ServiceAction.STREAM,
                ServicePath.PHONE,
                ServiceScope.of(wsRequest.url.host, wsRequest.url.port.toString()),
                ServiceScope.of(profile),
            )
        val ws = directWsHttp.openObservedSocket(services, target, wsRequest, listener)
        activeDirectSocket.set(ws)
        try {
            withTimeoutOrNull(15_000L) { opened.await() } ?: throw ApiException("实时语音通道连接超时", 504)
            var lastSentAt = clock()
            while (currentCoroutineContext().isActive && !closed.get() && !closedSignal.isCompleted) {
                capture.captureProblem()?.let { problem ->
                    throw IOException(problem)
                }
                val chunk = capture.read()
                if (chunk == null || chunk.isEmpty()) {
                    if (grant.resolvedEngine == LiveVoiceChatMode.ELEVENLABS_LIVE &&
                        clock() - lastSentAt >= ELEVENLABS_KEEPALIVE_MS &&
                        ws.queueSize() <= MAX_LIVE_WS_QUEUE_BYTES
                    ) {
                        ws.send(encodeRealtimeSocketKeepAlive())
                        lastSentAt = clock()
                    }
                    delay(20L)
                    continue
                }
                if (!mutedFlag.get() && ws.queueSize() <= MAX_LIVE_WS_QUEUE_BYTES) {
                    val encoded = encodeLiveVoiceAudioFrame(grant.resolvedEngine, chunk, capture.sampleRate)
                    if (!ws.send(encoded)) break
                    lastSentAt = clock()
                }
            }
            val failure = if (closedSignal.isCompleted) closedSignal.await() else null
            if (failure != null && !closed.get()) {
                throw failure
            }
        } finally {
            activeDirectSocket.compareAndSet(ws, null)
            runCatching { ws.close(1000, "ended") }
        }
    }

    private fun handleInboundEvent(
        event: LiveVoiceInboundEvent,
        playback: LiveVoiceAudioPlayback,
        closedSignal: CompletableDeferred<Throwable?>? = null,
    ) {
        if (closed.get() || playbackRef.get() !== playback) return
        when (event) {
            is LiveVoiceInboundEvent.AudioPcm -> {
                synchronized(controllerLock) {
                    if (playbackRef.get() !== playback || !controller.markAssistantSpeaking(event.responseId)) return
                    publishLocked()
                }
                playback.write(event.bytes)
            }
            is LiveVoiceInboundEvent.UserTranscript -> {
                synchronized(controllerLock) {
                    if (playbackRef.get() !== playback) return
                    if (event.isFinal) {
                        controller.onUserSpeechFinal(event.text)
                    } else {
                        controller.onUserSpeechPartial(event.text)
                    }
                    publishLocked()
                }
            }
            is LiveVoiceInboundEvent.AssistantTranscript -> {
                synchronized(controllerLock) {
                    if (playbackRef.get() !== playback) return
                    controller.onAssistantSpeechChunk(event.text, event.isFinal, event.responseId)
                    publishLocked()
                }
            }
            LiveVoiceInboundEvent.SpeechStarted -> {
                synchronized(controllerLock) {
                    if (playbackRef.get() !== playback) return
                    if (!controller.triggerBargeIn()) {
                        interruptPlaybackHardware()
                    }
                    publishLocked()
                }
            }
            is LiveVoiceInboundEvent.TurnComplete -> {
                synchronized(controllerLock) {
                    if (playbackRef.get() !== playback) return
                    if (!controller.wasInterrupted(event.responseId) && controller.phase == LiveVoiceCallPhase.SPEAKING) {
                        controller.setMuted(mutedFlag.get())
                        publishLocked()
                    }
                }
            }
            is LiveVoiceInboundEvent.Error -> {
                failSession(event.message)
                closedSignal?.complete(null)
            }
            is LiveVoiceInboundEvent.SessionClosed -> {
                closedSignal?.complete(null)
            }
            LiveVoiceInboundEvent.SetupComplete,
            LiveVoiceInboundEvent.SessionUpdated,
            is LiveVoiceInboundEvent.SessionStarted,
            is LiveVoiceInboundEvent.DelegationCreated,
            is LiveVoiceInboundEvent.ToolCall,
            is LiveVoiceInboundEvent.ToolCallCancelled,
            is LiveVoiceInboundEvent.SessionResumptionHandle,
            is LiveVoiceInboundEvent.GoAway,
            -> Unit
        }
    }

    private suspend fun runChainedVoiceLoop(
        grant: LiveVoiceSessionGrant,
        profile: String,
        chatSessionId: String?,
        capture: LiveVoiceAudioCapture,
    ) {
        transportConnectedFlag.set(true)
        synchronized(controllerLock) {
            controller.onSessionEstablished(grant)
            publishLocked()
        }
        while (currentCoroutineContext().isActive && !closed.get()) {
            val transcript = streamChainedTranscribeOnce(profile, capture)
            if (transcript.isNullOrBlank()) {
                if (closed.get()) break
                delay(120L)
                continue
            }
            synchronized(controllerLock) {
                controller.onUserSpeechFinal(transcript)
                publishLocked()
            }
            val turnHandler = onChainedUserTurn
            if (turnHandler == null) {
                synchronized(controllerLock) {
                    controller.setMuted(mutedFlag.get())
                    publishLocked()
                }
                continue
            }
            val reply =
                try {
                    turnHandler(profile, chatSessionId, transcript)?.trim()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Exception) {
                    failSession(err.message?.let(::sanitizeLiveVoiceErrorMessage) ?: "生成语音回复失败")
                    break
                }
            if (!reply.isNullOrEmpty() && !closed.get()) {
                streamChainedSpeak(profile, reply)
            }
            if (!closed.get()) {
                synchronized(controllerLock) {
                    if (controller.phase == LiveVoiceCallPhase.INTERRUPTED_BARGE_IN) {
                        controller.resumeListeningAfterBargeIn()
                    } else if (controller.phase != LiveVoiceCallPhase.ERROR && controller.phase != LiveVoiceCallPhase.ENDED) {
                        controller.setMuted(mutedFlag.get())
                    }
                    publishLocked()
                }
            }
        }
    }

    private suspend fun streamChainedTranscribeOnce(
        profile: String,
        capture: LiveVoiceAudioCapture,
    ): String? {
        val gateway = nativeGateway
        return if (gateway != null) {
            val scoped = gateway.withProfile(profile)
            scoped.withVoiceSocket(VoiceStreamPath.Input, { !closed.get() }) { wire ->
                driveTranscribeOnNativeSocket(wire, capture)
            }
        } else {
            driveTranscribeOnDirectOriginSocket(profile, capture)
        }
    }

    private suspend fun driveTranscribeOnNativeSocket(
        wire: NativeVoiceSocket,
        capture: LiveVoiceAudioCapture,
    ): String? =
        coroutineScope {
            wire.send(JSONObject().put("sample_rate", capture.sampleRate))
            val endSent = AtomicBoolean(false)
            val pumpJob =
                launch(Dispatchers.IO) {
                    pumpMicUntilUtteranceEnd(
                        capture = capture,
                        sendAudio = { bytes -> wire.send(bytes.toByteString()) },
                        sendEos = {
                            wire.send(JSONObject().put("eos", true))
                            endSent.set(true)
                        },
                    )
                }
            try {
                var finalText: String? = null
                while (finalText == null && !closed.get()) {
                    val frame = wire.receive() as? VoiceFrame.Control ?: break
                    when (frame.data.lvString("type")) {
                        "partial" -> {
                            val partial = frame.data.lvString("text").orEmpty()
                            if (partial.isNotEmpty() && !endSent.get()) {
                                synchronized(controllerLock) {
                                    controller.onUserSpeechPartial(partial)
                                    publishLocked()
                                }
                            }
                        }
                        "final" -> {
                            finalText = frame.data.lvString("transcript").orEmpty()
                        }
                        "error" -> {
                            val err = frame.data.lvString("message")?.let(::sanitizeLiveVoiceErrorMessage) ?: "语音转写失败"
                            throw ApiException(err, 502)
                        }
                    }
                }
                wire.completed()
                finalText?.takeIf { it.isNotBlank() }
            } finally {
                pumpJob.cancel()
            }
        }

    private suspend fun driveTranscribeOnDirectOriginSocket(
        profile: String,
        capture: LiveVoiceAudioCapture,
    ): String? =
        coroutineScope {
            val url =
                buildVoiceStreamUrl(
                    origin = origin,
                    path = VoiceStreamPath.Input,
                    profile = profile,
                    purpose = VoiceStreamPurpose.Conversation,
                )
            val opened = CompletableDeferred<Unit>()
            val frames = Channel<JSONObject>(64)
            val ws =
                directWsHttp.openObservedSocket(
                    services,
                    services?.socket(profile, VoiceStreamPath.Input),
                    Request
                        .Builder()
                        .url(url)
                        .header("Cache-Control", "no-store")
                        .build(),
                    object : WebSocketListener() {
                        override fun onOpen(
                            webSocket: WebSocket,
                            response: Response,
                        ) {
                            opened.complete(Unit)
                        }

                        override fun onMessage(
                            webSocket: WebSocket,
                            text: String,
                        ) {
                            runCatching { StrictJsonReader(text).read() as? JSONObject }.getOrNull()?.let {
                                frames.trySend(it)
                            }
                        }

                        override fun onClosed(
                            webSocket: WebSocket,
                            code: Int,
                            reason: String,
                        ) {
                            frames.close()
                        }

                        override fun onFailure(
                            webSocket: WebSocket,
                            t: Throwable,
                            response: Response?,
                        ) {
                            opened.completeExceptionally(t)
                            frames.close(t)
                        }
                    },
                )
            val endSent = AtomicBoolean(false)
            var pumpJob: Job? = null
            try {
                withTimeoutOrNull(15_000L) { opened.await() } ?: throw ApiException("语音转写通道连接超时", 504)
                ws.send(JSONObject().put("sample_rate", capture.sampleRate).toString())
                pumpJob =
                    launch(Dispatchers.IO) {
                        pumpMicUntilUtteranceEnd(
                            capture = capture,
                            sendAudio = { bytes ->
                                if (ws.queueSize() <= MAX_LIVE_WS_QUEUE_BYTES) ws.send(bytes.toByteString())
                            },
                            sendEos = {
                                ws.send(JSONObject().put("eos", true).toString())
                                endSent.set(true)
                            },
                        )
                    }
                var finalText: String? = null
                for (msg in frames) {
                    if (closed.get()) break
                    when (msg.lvString("type")) {
                        "partial" -> {
                            val partial = msg.lvString("text").orEmpty()
                            if (partial.isNotEmpty() && !endSent.get()) {
                                synchronized(controllerLock) {
                                    controller.onUserSpeechPartial(partial)
                                    publishLocked()
                                }
                            }
                        }
                        "final" -> {
                            finalText = msg.lvString("transcript").orEmpty()
                            break
                        }
                        "error" -> {
                            throw ApiException(msg.lvString("message")?.let(::sanitizeLiveVoiceErrorMessage) ?: "语音转写失败", 502)
                        }
                    }
                }
                finalText?.takeIf { it.isNotBlank() }
            } finally {
                pumpJob?.cancel()
                frames.cancel()
                runCatching { ws.close(1000, "done") }
            }
        }

    private suspend fun pumpMicUntilUtteranceEnd(
        capture: LiveVoiceAudioCapture,
        sendAudio: suspend (ByteArray) -> Unit,
        sendEos: suspend () -> Unit,
    ) {
        var heardSpeech = false
        var sentAnyBytes = false
        var lastVoiceMs = clock()
        while (currentCoroutineContext().isActive && !closed.get()) {
            capture.captureProblem()?.let { problem -> throw IOException(problem) }
            val chunk = capture.read()
            if (chunk == null || chunk.isEmpty()) {
                if (commitUtteranceSignal.compareAndSet(true, false) && sentAnyBytes) {
                    sendEos()
                    return
                }
                if (heardSpeech && clock() - lastVoiceMs >= CHAINED_SILENCE_COMMIT_MS) {
                    sendEos()
                    return
                }
                delay(20L)
                continue
            }
            if (!mutedFlag.get()) {
                sendAudio(chunk)
                sentAnyBytes = true
                val rms = computePcm16Rms(chunk)
                if (rms >= CHAINED_SPEECH_RMS_THRESHOLD) {
                    heardSpeech = true
                    lastVoiceMs = clock()
                }
            }
            if (commitUtteranceSignal.compareAndSet(true, false) && sentAnyBytes) {
                sendEos()
                return
            }
            if (heardSpeech && clock() - lastVoiceMs >= CHAINED_SILENCE_COMMIT_MS) {
                sendEos()
                return
            }
        }
    }

    private suspend fun streamChainedSpeak(
        profile: String,
        replyText: String,
    ) {
        synchronized(controllerLock) {
            controller.onAssistantSpeechChunk(replyText, isFinal = false)
            publishLocked()
        }
        val gateway = nativeGateway
        if (gateway != null) {
            val scoped = gateway.withProfile(profile)
            scoped.withVoiceSocket(VoiceStreamPath.Output, { !closed.get() }) { wire ->
                activeSpeakNativeSocket.set(wire)
                try {
                    wire.send(JSONObject().put("text", replyText).put("done", true))
                    var currentRate = DEFAULT_LIVE_OUTPUT_RATE
                    var done = false
                    while (!done && !closed.get()) {
                        when (val frame = wire.receive()) {
                            is VoiceFrame.Audio -> {
                                val playback = ensurePlayback(currentRate)
                                playback.write(frame.bytes.toByteArray())
                            }
                            is VoiceFrame.Control -> {
                                when (frame.data.lvString("type")) {
                                    "start" -> {
                                        currentRate =
                                            frame.data
                                                .lvLong("sample_rate")
                                                ?.toInt()
                                                ?.coerceIn(8_000, 48_000)
                                                ?: DEFAULT_LIVE_OUTPUT_RATE
                                        ensurePlayback(currentRate)
                                    }
                                    "end", "fallback" -> done = true
                                }
                            }
                        }
                    }
                    wire.completed()
                } finally {
                    activeSpeakNativeSocket.compareAndSet(wire, null)
                }
            }
        } else {
            driveSpeakOnDirectOriginSocket(profile, replyText)
        }
        synchronized(controllerLock) {
            if (controller.phase == LiveVoiceCallPhase.SPEAKING) {
                controller.onAssistantSpeechChunk(replyText, isFinal = true)
                publishLocked()
            }
        }
    }

    private suspend fun driveSpeakOnDirectOriginSocket(
        profile: String,
        replyText: String,
    ) {
        val url = buildVoiceStreamUrl(origin = origin, path = VoiceStreamPath.Output, profile = profile)
        val opened = CompletableDeferred<Unit>()
        val incoming = Channel<VoiceFrame>(256)
        val ws =
            directWsHttp.openObservedSocket(
                services,
                services?.socket(profile, VoiceStreamPath.Output),
                Request
                    .Builder()
                    .url(url)
                    .header("Cache-Control", "no-store")
                    .build(),
                object : WebSocketListener() {
                    override fun onOpen(
                        webSocket: WebSocket,
                        response: Response,
                    ) {
                        opened.complete(Unit)
                    }

                    override fun onMessage(
                        webSocket: WebSocket,
                        bytes: ByteString,
                    ) {
                        incoming.trySend(VoiceFrame.Audio(bytes))
                    }

                    override fun onMessage(
                        webSocket: WebSocket,
                        text: String,
                    ) {
                        runCatching { StrictJsonReader(text).read() as? JSONObject }.getOrNull()?.let {
                            incoming.trySend(VoiceFrame.Control(it))
                        }
                    }

                    override fun onClosed(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String,
                    ) {
                        incoming.close()
                    }

                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: Response?,
                    ) {
                        opened.completeExceptionally(t)
                        incoming.close(t)
                    }
                },
            )
        activeSpeakDirectSocket.set(ws)
        try {
            withTimeoutOrNull(15_000L) { opened.await() } ?: throw ApiException("语音播报通道连接超时", 504)
            ws.send(JSONObject().put("text", replyText).put("done", true).toString())
            var currentRate = DEFAULT_LIVE_OUTPUT_RATE
            for (frame in incoming) {
                currentCoroutineContext().ensureActive()
                if (closed.get()) break
                when (frame) {
                    is VoiceFrame.Audio -> {
                        ensurePlayback(currentRate).write(frame.bytes.toByteArray())
                    }
                    is VoiceFrame.Control -> {
                        when (frame.data.lvString("type")) {
                            "start" -> {
                                currentRate =
                                    frame.data
                                        .lvLong("sample_rate")
                                        ?.toInt()
                                        ?.coerceIn(8_000, 48_000)
                                        ?: DEFAULT_LIVE_OUTPUT_RATE
                                ensurePlayback(currentRate)
                            }
                            "end", "fallback" -> break
                        }
                    }
                }
            }
        } finally {
            activeSpeakDirectSocket.compareAndSet(ws, null)
            incoming.cancel()
            runCatching { ws.close(1000, "done") }
        }
    }

    private fun ensurePlayback(sampleRate: Int): LiveVoiceAudioPlayback {
        val current = playbackRef.get()
        if (current != null && current.sampleRate == sampleRate) return current
        val replacement = playbackFactory(sampleRate)
        val previous = playbackRef.getAndSet(replacement)
        if (previous !== replacement) runCatching { previous?.close() }
        return replacement
    }

    private fun failSession(reason: String) {
        lastErrorRef.set(reason)
        synchronized(controllerLock) {
            controller.fail(reason)
            publishLocked()
        }
    }

    private fun stopResourcesOnly() {
        transportConnectedFlag.set(false)
        activeSpeakJob.getAndSet(null)?.cancel()
        activeJob.getAndSet(null)?.cancel()
        activeWebRtcRef.getAndSet(null)?.let { rtc ->
            runCatching { rtc.stopAudioImmediately() }
            runCatching { rtc.close("stopped") }
        }
        activeDirectSocket.getAndSet(null)?.let { ws -> runCatching { ws.close(1000, "stopped") } }
        activeSpeakDirectSocket.getAndSet(null)?.let { ws ->
            runCatching { ws.send("""{"stop":true}""") }
            runCatching { ws.close(1000, "stopped") }
        }
        activeSpeakNativeSocket.getAndSet(null)?.let { wire -> runCatching { wire.close() } }
        closeMediaHandlesOnly()
    }

    private fun closeMediaHandlesOnly() {
        captureRef.getAndSet(null)?.let { runCatching { it.close() } }
        playbackRef.getAndSet(null)?.let { runCatching { it.close() } }
        audioRouterRef.getAndSet(null)?.let { runCatching { it.close() } }
    }

    private fun snapshotLocked(): LiveVoiceMediaSnapshot =
        LiveVoiceMediaSnapshot(
            phase = controller.phase,
            captions = controller.captions,
            muted = controller.muted,
            speakerphone = controller.speakerphone,
            bargeInCount = controller.bargeInCount,
            activeGrant = controller.activeGrant,
            transportConnected = transportConnectedFlag.get(),
            lastError = lastErrorRef.get(),
        )

    private fun publishLocked() {
        _state.value = snapshotLocked()
    }
}
