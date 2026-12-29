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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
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
import kotlinx.coroutines.withContext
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
internal const val MAX_DIRECT_AUDIO_FRAME_BYTES: Int = 256 * 1024
internal const val MAX_DIRECT_AUDIO_QUEUE_FRAMES: Int = 64
internal const val MAX_DIRECT_AUDIO_QUEUE_BYTES: Long = 2L * 1024L * 1024L

private val voiceFocusTeardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

internal class BoundedDirectAudioQueue(
    private val maxFrameBytes: Int = MAX_DIRECT_AUDIO_FRAME_BYTES,
    private val maxFrames: Int = MAX_DIRECT_AUDIO_QUEUE_FRAMES,
    private val maxTotalBytes: Long = MAX_DIRECT_AUDIO_QUEUE_BYTES,
) {
    private data class QueuedAudio(
        val bytes: ByteArray,
        val bargeInGen: Long,
    )

    private val channel = Channel<QueuedAudio>(capacity = maxFrames)
    private val queuedBytes = AtomicLong(0L)

    val bufferedBytes: Long
        get() = queuedBytes.get()

    fun enqueue(
        bytes: ByteArray,
        bargeInGen: Long,
    ): Boolean {
        if (bytes.isEmpty()) return true
        if (bytes.size > maxFrameBytes) return false
        while (true) {
            val current = queuedBytes.get()
            val next = current + bytes.size.toLong()
            if (next > maxTotalBytes) return false
            if (queuedBytes.compareAndSet(current, next)) break
        }
        val sent = channel.trySend(QueuedAudio(bytes, bargeInGen)).isSuccess
        if (!sent) {
            queuedBytes.addAndGet(-bytes.size.toLong())
        }
        return sent
    }

    fun drainStale() {
        while (true) {
            val dropped = channel.tryReceive().getOrNull() ?: break
            queuedBytes.addAndGet(-dropped.bytes.size.toLong())
        }
    }

    suspend fun consume(
        currentBargeInGen: () -> Long,
        onChunk: (ByteArray) -> Unit,
    ) {
        for (item in channel) {
            queuedBytes.addAndGet(-item.bytes.size.toLong())
            if (item.bargeInGen == currentBargeInGen()) {
                onChunk(item.bytes)
            }
        }
    }

    fun close() {
        channel.close()
        drainStale()
    }
}

// ---------------------------------------------------------------------------
// Real Android 14+ Full-Duplex Media Transport (`LiveVoiceMediaSession`)
// ---------------------------------------------------------------------------

internal interface LiveVoiceAudioCapture : Closeable {
    val sampleRate: Int

    fun read(): ByteArray?

    fun captureProblem(): String?

    fun setCaptureMuted(muted: Boolean) {}

    fun drainQueuedFrames() {}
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
    private val captureLock = Any()
    private var capturePaused = false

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
        return synchronized(captureLock) {
            if (closed.get() || capturePaused) return null
            val size = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
            if (size <= 0) null else buffer.copyOf(size)
        }
    }

    override fun setCaptureMuted(muted: Boolean) {
        if (closed.get()) return
        synchronized(captureLock) {
            if (closed.get() || capturePaused == muted) return
            if (muted) {
                capturePaused = true
                runCatching { recorder.stop() }
                buffer.fill(0)
            } else {
                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    return
                }
                runCatching { recorder.startRecording() }
                capturePaused = false
            }
        }
    }

    override fun drainQueuedFrames() {
        if (closed.get()) return
        synchronized(captureLock) {
            if (closed.get()) return
            if (!capturePaused) {
                var drained = 0
                while (drained < 32) {
                    val read = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                    if (read <= 0) break
                    drained++
                }
            }
            buffer.fill(0)
        }
    }

    override fun captureProblem(): String? {
        if (closed.get()) return null
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return "麦克风录音权限已收回"
        }
        return synchronized(captureLock) {
            if (closed.get()) return@synchronized null
            if (!capturePaused && recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                "麦克风通道已中断"
            } else if (recorder.activeRecordingConfiguration?.isClientSilenced == true) {
                "麦克风已被系统静音"
            } else {
                null
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(captureLock) {
            capturePaused = true
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            buffer.fill(0)
        }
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
    private val onAudioFocusChange: (Int) -> Unit = {},
) : LiveVoiceAudioRouter {
    private val audioManager: AudioManager? = context.getSystemService(AudioManager::class.java)
    private val routerLock = Any()
    private var previousMode: Int? = null
    private var focusRequest: AudioFocusRequest? = null
    private var acquired = false
    private var deviceTouched = false
    private var closed = false
    private val focusListener =
        AudioManager.OnAudioFocusChangeListener { change ->
            val active = synchronized(routerLock) { !closed && acquired }
            if (active) {
                onAudioFocusChange(change)
            }
        }

    override fun acquire(speakerphone: Boolean) {
        val manager = audioManager ?: return
        synchronized(routerLock) {
            if (closed) return
            if (acquired) {
                setSpeakerphoneLocked(manager, speakerphone)
                return
            }
            acquired = true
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
                    .setOnAudioFocusChangeListener(focusListener)
                    .build()
            focusRequest = req
            runCatching { manager.requestAudioFocus(req) }
            runCatching { manager.mode = AudioManager.MODE_IN_COMMUNICATION }
            setSpeakerphoneLocked(manager, speakerphone)
        }
    }

    override fun setSpeakerphone(enabled: Boolean) {
        val manager = audioManager ?: return
        synchronized(routerLock) {
            if (closed) return
            setSpeakerphoneLocked(manager, enabled)
        }
    }

    private fun setSpeakerphoneLocked(
        manager: AudioManager,
        enabled: Boolean,
    ) {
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
                if (manager.setCommunicationDevice(preferred)) {
                    deviceTouched = true
                }
            } else if (!enabled) {
                manager.clearCommunicationDevice()
                deviceTouched = false
            }
        }
    }

    override fun close() {
        val manager = audioManager ?: return
        synchronized(routerLock) {
            closed = true
            if (acquired || deviceTouched) {
                runCatching {
                    manager.clearCommunicationDevice()
                    deviceTouched = false
                }
            }
            if (!acquired) return
            acquired = false
            previousMode?.let { prev -> runCatching { manager.mode = prev } }
            previousMode = null
            focusRequest?.let { req -> runCatching { manager.abandonAudioFocusRequest(req) } }
            focusRequest = null
        }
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
 *
 * [LiveVoiceDialRelease] binds a [LiveVoiceReleaseHandle] to the exact caller dial generation so stale
 * teardowns never touch a newer call.
 */
internal data class LiveVoiceDialRelease(
    val generation: Long,
    val handle: LiveVoiceReleaseHandle,
)

internal class LiveVoiceActiveReleaseRef {
    private val ref = AtomicReference<LiveVoiceDialRelease?>(null)

    fun install(
        generation: Long,
        handle: LiveVoiceReleaseHandle,
        currentGeneration: () -> Long,
    ): Boolean {
        val entry = LiveVoiceDialRelease(generation, handle)
        while (true) {
            if (currentGeneration() != generation) return false
            val existing = ref.get()
            if (existing != null && existing.generation > generation) return false
            if (ref.compareAndSet(existing, entry)) return true
        }
    }

    fun takeForGeneration(generation: Long): LiveVoiceReleaseHandle? {
        while (true) {
            val existing = ref.get() ?: return null
            if (existing.generation != generation) return null
            if (ref.compareAndSet(existing, null)) return existing.handle
        }
    }

    fun takeIfSame(expected: LiveVoiceReleaseHandle): LiveVoiceReleaseHandle? {
        while (true) {
            val existing = ref.get() ?: return null
            if (existing.handle !== expected) return null
            if (ref.compareAndSet(existing, null)) return existing.handle
        }
    }

    fun current(): LiveVoiceDialRelease? = ref.get()
}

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
    audioRouterFactory: (() -> LiveVoiceAudioRouter)? = null,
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
    private val audioRouterFactory: () -> LiveVoiceAudioRouter =
        audioRouterFactory ?: {
            AndroidLiveVoiceAudioRouter(
                context = requireNotNull(context).applicationContext,
                onAudioFocusChange = ::handleAudioFocusChange,
            )
        }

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
    private val mutedBeforeStart = AtomicBoolean(false)
    private val callActiveForMute = AtomicBoolean(false)
    private val speakerphoneFlag = AtomicBoolean(true)
    private val transportConnectedFlag = AtomicBoolean(false)
    private val commitUtteranceSignal = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private val closed = AtomicBoolean(false)
    private val sessionGeneration = AtomicLong(0L)

    private fun isActiveSession(myGen: Long): Boolean = !closed.get() && sessionGeneration.get() == myGen

    private val playbackBargeInGen = AtomicLong(0L)
    private val webRtcAudioActivated = AtomicBoolean(false)
    private val focusMutedCapture = AtomicBoolean(false)
    private val activeAudioQueue = AtomicReference<BoundedDirectAudioQueue?>(null)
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

    val activeGeneration: Long
        get() = sessionGeneration.get()

    fun start(
        grant: LiveVoiceSessionGrant,
        profile: String,
        chatSessionId: String? = null,
        scope: CoroutineScope,
        onEnded: () -> Unit = {},
        initialMuted: Boolean = false,
    ) {
        val (myGen, drained) =
            resetLifecycle(markClosed = false) {
                val preserveMute = initialMuted || mutedBeforeStart.getAndSet(false)
                callActiveForMute.set(true)
                mutedFlag.set(preserveMute)
                commitUtteranceSignal.set(false)
                lastErrorRef.set(null)
                activeEngineRef.set(grant.resolvedEngine)
                activeProfileRef.set(profile)
            }
        closeDrainedResources(drained)

        synchronized(controllerLock) {
            if (!isActiveSession(myGen)) return
            controller.setSpeakerphone(speakerphoneFlag.get())
            controller.beginConnecting()
            if (mutedFlag.get()) controller.setMuted(true)
            publishLocked()
        }

        val endedOnce = AtomicBoolean(false)

        fun notifyEndedOnce() {
            if (endedOnce.compareAndSet(false, true)) onEnded()
        }

        val job =
            scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                if (!isActiveSession(myGen)) return@launch
                try {
                    if (grant.resolvedEngine != LiveVoiceChatMode.CHAINED && grant.transportUrl.isNullOrBlank()) {
                        val msg =
                            if (grant.resolvedEngine == LiveVoiceChatMode.GPT_LIVE) {
                                "GPT-Live 需要 WebRTC 传输通道，未静默切换为串联模式"
                            } else {
                                "${grant.resolvedEngine.label} 缺少实时语音传输地址，未静默切换为串联模式"
                            }
                        failSession(msg, expectedGen = myGen)
                        return@launch
                    }

                    val router = audioRouterFactory()
                    val routerInstalled =
                        synchronized(lifecycleLock) {
                            if (isActiveSession(myGen)) {
                                audioRouterRef.set(router)
                                true
                            } else {
                                false
                            }
                        }
                    if (!routerInstalled) {
                        runCatching { router.close() }
                        return@launch
                    }
                    router.acquire(speakerphoneFlag.get())
                    if (!isActiveSession(myGen)) {
                        runCatching { router.close() }
                        return@launch
                    }

                    val capture = captureFactory(liveVoiceInputSampleRate(grant.resolvedEngine))
                    val captureInstalled =
                        synchronized(lifecycleLock) {
                            if (isActiveSession(myGen)) {
                                captureRef.set(capture)
                                true
                            } else {
                                false
                            }
                        }
                    if (!captureInstalled) {
                        runCatching { capture.close() }
                        return@launch
                    }
                    if (mutedFlag.get()) {
                        capture.setCaptureMuted(true)
                        capture.drainQueuedFrames()
                    }

                    if (grant.resolvedEngine != LiveVoiceChatMode.CHAINED) {
                        val playback = playbackFactory(DEFAULT_LIVE_OUTPUT_RATE)
                        val playbackInstalled =
                            synchronized(lifecycleLock) {
                                if (isActiveSession(myGen)) {
                                    playbackRef.set(playback)
                                    true
                                } else {
                                    false
                                }
                            }
                        if (!playbackInstalled) {
                            runCatching { playback.close() }
                            return@launch
                        }
                        runDirectLiveWebSocket(grant, profile, capture, playback, myGen)
                    } else {
                        runChainedVoiceLoop(grant, profile, chatSessionId, capture, myGen)
                    }
                    synchronized(controllerLock) {
                        if (isActiveSession(myGen) &&
                            controller.phase != LiveVoiceCallPhase.ERROR &&
                            controller.phase != LiveVoiceCallPhase.ENDED
                        ) {
                            controller.endSession("通话已结束")
                            publishLocked()
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: SecurityException) {
                    failSession("未获得麦克风录音权限，请在系统设置中开启权限后重试", expectedGen = myGen)
                } catch (err: Exception) {
                    val msg =
                        err.message
                            ?.let(::sanitizeLiveVoiceErrorMessage)
                            ?.takeIf { it.isNotBlank() }
                            ?: "实时语音传输异常"
                    failSession(msg, expectedGen = myGen)
                } finally {
                    if (sessionGeneration.get() == myGen) {
                        val drainedMedia =
                            synchronized(lifecycleLock) {
                                if (sessionGeneration.get() == myGen) {
                                    callActiveForMute.set(false)
                                    transportConnectedFlag.set(false)
                                    drainMediaHandlesLocked()
                                } else {
                                    null
                                }
                            }
                        drainedMedia?.let(::closeDrainedResources)
                        synchronized(controllerLock) { publishLocked() }
                    }
                    notifyEndedOnce()
                }
            }
        job.invokeOnCompletion { notifyEndedOnce() }
        val started =
            synchronized(lifecycleLock) {
                if (isActiveSession(myGen)) {
                    activeJob.set(job)
                    true
                } else {
                    false
                }
            }
        if (!started || !job.start()) {
            job.cancel()
            if (started) {
                synchronized(lifecycleLock) { activeJob.compareAndSet(job, null) }
                synchronized(controllerLock) {
                    if (isActiveSession(myGen)) {
                        controller.endSession("通话启动已取消")
                        publishLocked()
                    }
                }
            }
            notifyEndedOnce()
            return
        }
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
        initialMuted: Boolean = false,
    ): LiveVoiceHandshakeOutcome {
        require(plan.targetEngine == LiveVoiceChatMode.GPT_LIVE) { "仅 GPT-Live 支持 WebRTC 建连" }
        val (myGen, drained) =
            resetLifecycle(markClosed = false) {
                val preserveMute = initialMuted || mutedBeforeStart.getAndSet(false)
                callActiveForMute.set(true)
                mutedFlag.set(preserveMute)
                commitUtteranceSignal.set(false)
                lastErrorRef.set(null)
                activeEngineRef.set(LiveVoiceChatMode.GPT_LIVE)
                activeProfileRef.set(owner.profile)
                webRtcScopeRef.set(scope)
            }
        closeDrainedResources(drained)

        synchronized(controllerLock) {
            if (isActiveSession(myGen)) {
                controller.setSpeakerphone(speakerphoneFlag.get())
                controller.beginConnecting()
                if (mutedFlag.get()) controller.setMuted(true)
                publishLocked()
            }
        }

        val endedOnce = AtomicBoolean(false)

        fun notifyEndedOnce() {
            if (endedOnce.compareAndSet(false, true)) onEnded()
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
                            if (!isActiveSession(myGen) || activeWebRtcRef.get() !== rtc) {
                                dataChannelOpen.cancel(CancellationException("live_voice_closed"))
                            } else {
                                dataChannelOpen.completeExceptionally(ApiException(detail, 502))
                            }
                        }
                        closedSignal.complete(state.name.lowercase())
                    }
                }

                override fun onDataChannelStateChanged(state: GptLiveDataChannelState) {
                    when (state) {
                        GptLiveDataChannelState.OPEN -> dataChannelOpen.complete(Unit)
                        GptLiveDataChannelState.CLOSED -> {
                            if (!dataChannelOpen.isCompleted) {
                                if (!isActiveSession(myGen) || activeWebRtcRef.get() !== rtc) {
                                    dataChannelOpen.cancel(CancellationException("live_voice_closed"))
                                } else {
                                    dataChannelOpen.completeExceptionally(ApiException("GPT-Live 数据通道已关闭", 502))
                                }
                            }
                            closedSignal.complete("data_channel_closed")
                        }
                        else -> Unit
                    }
                }

                override fun onDataChannelMessage(message: GptLiveDataMessage) {
                    if (!isActiveSession(myGen) || activeWebRtcRef.get() !== rtc || message.binary) return
                    val events = parseLiveVoiceInboundTextFrame(message.decodeUtf8())
                    for (ev in events) {
                        handleWebRtcInboundEvent(ev, rtc, closedSignal, myGen)
                    }
                }

                override fun onAudioError(detail: String) {
                    if (!isActiveSession(myGen) || activeWebRtcRef.get() !== rtc) return
                    failSession(sanitizeLiveVoiceErrorMessage(detail).ifBlank { "语音音频通道异常" }, rtc, myGen)
                    closedSignal.complete("error")
                }

                override fun onClosed(reason: String) {
                    if (!dataChannelOpen.isCompleted) {
                        if (!isActiveSession(myGen) || activeWebRtcRef.get() !== rtc) {
                            dataChannelOpen.cancel(CancellationException("live_voice_closed"))
                        } else {
                            dataChannelOpen.completeExceptionally(ApiException("GPT-Live 通话已关闭", 502))
                        }
                    }
                    closedSignal.complete(reason)
                }
            }

        if (!isActiveSession(myGen)) {
            throw CancellationException("live_voice_cancelled")
        }
        rtc = webRtcSessionFactory(rtcListener)
        val rtcInstalled =
            synchronized(lifecycleLock) {
                if (isActiveSession(myGen)) {
                    activeWebRtcRef.set(rtc)
                    true
                } else {
                    false
                }
            }
        if (!rtcInstalled) {
            runCatching { rtc.stopAudioImmediately() }
            runCatching { rtc.close("cancelled_before_open") }
            throw CancellationException("live_voice_cancelled")
        }

        var releaseHandleDelivered = false
        val outcome: LiveVoiceHandshakeOutcome =
            try {
                val offerSdp = rtc.createOffer()
                if (!isActiveSession(myGen) || isCancelledBeforeReturn() || !owner.matches(currentOwner())) {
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
                        isCancelledBeforeReturn = { !isActiveSession(myGen) || isCancelledBeforeReturn() },
                        beforeSend = beforeSend,
                    )
                if (!isActiveSession(myGen)) {
                    if (activeWebRtcRef.compareAndSet(rtc, null)) {
                        runCatching { rtc.stopAudioImmediately() }
                        runCatching { rtc.close("cancelled_during_open") }
                    }
                    val lateReceipt =
                        if (handshakeResult.releasedOnLateCancel == null &&
                            handshakeResult.releaseHandle.applicable &&
                            owner.matches(currentOwner())
                        ) {
                            withContext(NonCancellable + Dispatchers.IO) {
                                withTimeoutOrNull(5_000L) {
                                    runCatching { handshakeResult.releaseHandle.releaseOnce(currentOwner = currentOwner) }.getOrNull()
                                }
                            }
                        } else {
                            handshakeResult.releasedOnLateCancel
                        }
                    return handshakeResult.copy(releasedOnLateCancel = lateReceipt)
                }
                releaseHandleDelivered = true
                onReleaseHandleReady(handshakeResult.releaseHandle)
                if (handshakeResult.releasedOnLateCancel != null ||
                    !isActiveSession(myGen) ||
                    isCancelledBeforeReturn() ||
                    !owner.matches(currentOwner())
                ) {
                    if (activeWebRtcRef.compareAndSet(rtc, null)) {
                        runCatching { rtc.stopAudioImmediately() }
                        runCatching { rtc.close("cancelled_during_open") }
                    }
                    synchronized(controllerLock) {
                        if (isActiveSession(myGen)) {
                            controller.endSession("通话已取消")
                            publishLocked()
                        }
                    }
                    notifyEndedOnce()
                    return handshakeResult
                }
                val wireReady =
                    synchronized(lifecycleLock) {
                        if (isActiveSession(myGen) && activeWebRtcRef.get() === rtc) {
                            activeWireProtocolRef.set(handshakeResult.grant.wireProtocol)
                            true
                        } else {
                            false
                        }
                    }
                if (!wireReady) {
                    throw CancellationException("live_voice_cancelled")
                }
                rtc.applyAnswer(requireNotNull(handshakeResult.grant.sdpAnswer))
                handshakeResult
            } catch (cancelled: CancellationException) {
                if (activeWebRtcRef.compareAndSet(rtc, null)) {
                    runCatching { rtc.stopAudioImmediately() }
                    runCatching { rtc.close("cancelled") }
                }
                synchronized(controllerLock) {
                    if (isActiveSession(myGen)) {
                        controller.endSession("通话已取消")
                        publishLocked()
                    }
                }
                if (releaseHandleDelivered) notifyEndedOnce()
                throw cancelled
            } catch (err: Exception) {
                if (activeWebRtcRef.compareAndSet(rtc, null)) {
                    runCatching { rtc.stopAudioImmediately() }
                    runCatching { rtc.close("open_failed") }
                }
                val msg = err.message?.let(::sanitizeLiveVoiceErrorMessage)?.ifBlank { null } ?: "GPT-Live WebRTC 建连失败"
                synchronized(controllerLock) {
                    if (isActiveSession(myGen)) {
                        lastErrorRef.set(msg)
                        controller.fail(msg)
                        publishLocked()
                    }
                }
                if (releaseHandleDelivered) notifyEndedOnce()
                throw err
            }

        val job =
            scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                if (!isActiveSession(myGen) || activeWebRtcRef.get() !== rtc) return@launch
                try {
                    val router = audioRouterFactory()
                    val routerInstalled =
                        synchronized(lifecycleLock) {
                            if (isActiveSession(myGen) && activeWebRtcRef.get() === rtc) {
                                audioRouterRef.set(router)
                                true
                            } else {
                                false
                            }
                        }
                    if (!routerInstalled) {
                        runCatching { router.close() }
                        return@launch
                    }
                    router.acquire(speakerphoneFlag.get())
                    if (!isActiveSession(myGen) || activeWebRtcRef.get() !== rtc) {
                        runCatching { router.close() }
                        return@launch
                    }

                    if (rtc.dataChannelState != GptLiveDataChannelState.OPEN) {
                        withTimeoutOrNull(15_000L) { dataChannelOpen.await() }
                            ?: throw ApiException("GPT-Live 数据通道建连超时", 504)
                    }
                    if (!isActiveSession(myGen) ||
                        activeWebRtcRef.get() !== rtc ||
                        !owner.matches(currentOwner())
                    ) {
                        return@launch
                    }
                    webRtcMuteMutex.withLock {
                        if (!isActiveSession(myGen) ||
                            activeWebRtcRef.get() !== rtc ||
                            !owner.matches(currentOwner())
                        ) {
                            return@launch
                        }
                        rtc.activateAudio(
                            GptLiveAudioActivation(
                                userInitiated = userConfirmedStart,
                                protocolReady = true,
                                enableCapture = !mutedFlag.get(),
                                enablePlayback = true,
                            ),
                        )
                        webRtcAudioActivated.set(true)
                    }
                    synchronized(controllerLock) {
                        if (!isActiveSession(myGen) ||
                            activeWebRtcRef.get() !== rtc ||
                            controller.phase == LiveVoiceCallPhase.ERROR
                        ) {
                            return@launch
                        }
                        transportConnectedFlag.set(true)
                        controller.onSessionEstablished(outcome.grant)
                        controller.setMuted(mutedFlag.get())
                        publishLocked()
                    }
                    outcome.grant.sessionUpdateJson?.takeIf { it.isNotBlank() }?.let { raw ->
                        runCatching { StrictJsonReader(raw).read() as? JSONObject }.getOrNull()?.let { obj ->
                            for (frame in encodeGptLiveClientEvent(outcome.grant.wireProtocol, obj)) {
                                rtc.sendText(frame.toString())
                            }
                        }
                    }
                    if (mutedFlag.get() && isActiveSession(myGen) && activeWebRtcRef.get() === rtc) {
                        for (frame in encodeGptLiveClientEvent(
                            outcome.grant.wireProtocol,
                            JSONObject().put("type", "session.input_audio.mute"),
                        )) {
                            rtc.sendText(frame.toString())
                        }
                    }
                    val endReason = closedSignal.await()
                    synchronized(controllerLock) {
                        if (isActiveSession(myGen) && activeWebRtcRef.get() === rtc) {
                            if (controller.phase == LiveVoiceCallPhase.ERROR) {
                                publishLocked()
                            } else if (endReason == "failed" || endReason == "connection_failed") {
                                lastErrorRef.set("GPT-Live WebRTC 连接中断")
                                controller.fail("GPT-Live WebRTC 连接中断")
                                publishLocked()
                            } else {
                                controller.endSession("通话已结束")
                                publishLocked()
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: SecurityException) {
                    failSession("未获得麦克风录音权限，请在系统设置中开启权限后重试", rtc, myGen)
                } catch (err: Exception) {
                    val msg =
                        err.message
                            ?.let(::sanitizeLiveVoiceErrorMessage)
                            ?.takeIf { it.isNotBlank() }
                            ?: "GPT-Live WebRTC 通话异常"
                    failSession(msg, rtc, myGen)
                } finally {
                    if (activeWebRtcRef.compareAndSet(rtc, null)) {
                        runCatching { rtc.stopAudioImmediately() }
                        runCatching { rtc.close(if (!isActiveSession(myGen)) "stopped" else "ended") }
                    }
                    if (sessionGeneration.get() == myGen) {
                        val drainedMedia =
                            synchronized(lifecycleLock) {
                                if (sessionGeneration.get() == myGen) {
                                    callActiveForMute.set(false)
                                    transportConnectedFlag.set(false)
                                    drainMediaHandlesLocked()
                                } else {
                                    null
                                }
                            }
                        drainedMedia?.let(::closeDrainedResources)
                        synchronized(controllerLock) { publishLocked() }
                    }
                    notifyEndedOnce()
                }
            }
        job.invokeOnCompletion { notifyEndedOnce() }
        val started =
            synchronized(lifecycleLock) {
                if (isActiveSession(myGen) && activeWebRtcRef.get() === rtc) {
                    activeJob.set(job)
                    true
                } else {
                    false
                }
            }
        if (!started || !job.start()) {
            job.cancel()
            if (started) {
                synchronized(lifecycleLock) { activeJob.compareAndSet(job, null) }
                synchronized(controllerLock) {
                    if (isActiveSession(myGen)) {
                        controller.endSession("通话启动已取消")
                        publishLocked()
                    }
                }
            }
            if (activeWebRtcRef.compareAndSet(rtc, null)) {
                runCatching { rtc.stopAudioImmediately() }
                runCatching { rtc.close("stopped") }
            }
            notifyEndedOnce()
            return outcome
        }
        return outcome
    }

    private fun handleWebRtcInboundEvent(
        event: LiveVoiceInboundEvent,
        rtc: GptLiveWebRtcSession,
        closedSignal: CompletableDeferred<String>,
        myGen: Long,
    ) {
        if (!isActiveSession(myGen) || activeWebRtcRef.get() !== rtc) return
        when (event) {
            is LiveVoiceInboundEvent.UserTranscript -> {
                synchronized(controllerLock) {
                    if (!isActiveSession(myGen) || activeWebRtcRef.get() !== rtc) return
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
                    if (!isActiveSession(myGen) || activeWebRtcRef.get() !== rtc) return
                    controller.onAssistantSpeechChunk(event.text, event.isFinal, event.responseId)
                    publishLocked()
                }
            }
            LiveVoiceInboundEvent.SpeechStarted -> {
                synchronized(controllerLock) {
                    if (!isActiveSession(myGen) || activeWebRtcRef.get() !== rtc) return
                    controller.triggerBargeIn()
                    publishLocked()
                }
            }
            is LiveVoiceInboundEvent.TurnComplete -> {
                synchronized(controllerLock) {
                    if (!isActiveSession(myGen) || activeWebRtcRef.get() !== rtc) return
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
                failSession(event.message, rtc, myGen)
                closedSignal.complete("error")
            }
            else -> Unit
        }
    }

    fun setMuted(muted: Boolean) {
        val myGen =
            synchronized(lifecycleLock) {
                mutedFlag.set(muted)
                if (!callActiveForMute.get()) {
                    mutedBeforeStart.set(muted)
                }
                sessionGeneration.get()
            }
        captureRef.get()?.let { cap ->
            cap.setCaptureMuted(muted)
            cap.drainQueuedFrames()
        }
        if (muted && activeEngineRef.get() == LiveVoiceChatMode.GEMINI_LIVE) {
            activeDirectSocket.get()?.let { ws -> runCatching { ws.send(encodeGeminiLiveMuteEndFrame()) } }
        }
        activeWebRtcRef.get()?.let { rtc ->
            if (isActiveSession(myGen) && activeWebRtcRef.get() === rtc) {
                val protocol = activeWireProtocolRef.get()
                val wireType = if (muted) "session.input_audio.mute" else "session.input_audio.unmute"
                for (frame in encodeGptLiveClientEvent(protocol, JSONObject().put("type", wireType))) {
                    runCatching { rtc.sendText(frame.toString()) }
                }
                webRtcScopeRef.get()?.launch(Dispatchers.IO) {
                    webRtcMuteMutex.withLock {
                        if (isActiveSession(myGen) &&
                            activeWebRtcRef.get() === rtc &&
                            webRtcAudioActivated.get()
                        ) {
                            val targetMuted = mutedFlag.get()
                            if (targetMuted ||
                                (
                                    rtc.state == GptLiveTransportState.ANSWER_APPLIED &&
                                        rtc.dataChannelState == GptLiveDataChannelState.OPEN
                                )
                            ) {
                                rtc.setMicrophoneMuted(targetMuted)
                            }
                        }
                    }
                }
            }
        }
        synchronized(controllerLock) {
            if (sessionGeneration.get() == myGen) {
                controller.setMuted(muted)
                publishLocked()
            }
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
        if (clean.isEmpty()) return
        val myGen =
            synchronized(lifecycleLock) {
                if (closed.get()) return
                sessionGeneration.get()
            }
        val profile = activeProfileRef.get()
        val prevJob =
            synchronized(lifecycleLock) {
                if (!isActiveSession(myGen)) return
                activeSpeakJob.getAndSet(null)
            }
        prevJob?.cancel()
        val job =
            scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                streamChainedSpeak(profile, clean, myGen)
            }
        val installed =
            synchronized(lifecycleLock) {
                if (isActiveSession(myGen)) {
                    val replaced = activeSpeakJob.getAndSet(job)
                    replaced
                } else {
                    job
                }
            }
        if (installed === job || !job.start()) {
            job.cancel()
        } else {
            installed?.cancel()
        }
    }

    fun stop(reason: String? = null) {
        val (stopGen, drained) =
            resetLifecycle(markClosed = true) {
                callActiveForMute.set(false)
                mutedBeforeStart.set(false)
                mutedFlag.set(false)
            }
        closeDrainedResources(drained)
        synchronized(controllerLock) {
            if (sessionGeneration.get() == stopGen) {
                lastErrorRef.set(null)
                controller.endSession(reason)
                publishLocked()
            }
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
        playbackBargeInGen.incrementAndGet()
        activeAudioQueue.get()?.drainStale()
        runCatching { playbackRef.get()?.interruptAndFlush() }
    }

    private fun handleAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
            -> {
                if (focusMutedCapture.compareAndSet(false, true)) {
                    captureRef.get()?.setCaptureMuted(true)
                    interruptPlaybackHardware()
                    val rtc = activeWebRtcRef.get()
                    val gen = sessionGeneration.get()
                    if (rtc != null && webRtcAudioActivated.get()) {
                        webRtcScopeRef.get()?.launch(Dispatchers.IO) {
                            webRtcMuteMutex.withLock {
                                if (isActiveSession(gen) && activeWebRtcRef.get() === rtc && webRtcAudioActivated.get()) {
                                    runCatching { rtc.setPlaybackMuted(true) }
                                    runCatching { rtc.setMicrophoneMuted(true) }
                                }
                            }
                        }
                    }
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (focusMutedCapture.compareAndSet(true, false)) {
                    if (!mutedFlag.get()) {
                        captureRef.get()?.setCaptureMuted(false)
                    }
                    val rtc = activeWebRtcRef.get()
                    val gen = sessionGeneration.get()
                    if (rtc != null && webRtcAudioActivated.get()) {
                        webRtcScopeRef.get()?.launch(Dispatchers.IO) {
                            webRtcMuteMutex.withLock {
                                if (isActiveSession(gen) && activeWebRtcRef.get() === rtc && webRtcAudioActivated.get()) {
                                    runCatching { rtc.setPlaybackMuted(false) }
                                    if (!mutedFlag.get() &&
                                        rtc.state == GptLiveTransportState.ANSWER_APPLIED &&
                                        rtc.dataChannelState == GptLiveDataChannelState.OPEN
                                    ) {
                                        runCatching { rtc.setMicrophoneMuted(false) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                val (stopGen, drained) =
                    resetLifecycle(markClosed = true) {
                        callActiveForMute.set(false)
                        mutedBeforeStart.set(false)
                        mutedFlag.set(false)
                    }
                synchronized(controllerLock) {
                    if (sessionGeneration.get() == stopGen) {
                        lastErrorRef.set("音频焦点已被其他应用占用，已结束通话")
                        controller.endSession("音频焦点已被其他应用占用，已结束通话")
                        publishLocked()
                    }
                }
                voiceFocusTeardownScope.launch { closeDrainedResources(drained) }
            }
        }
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
        myGen: Long,
    ) = coroutineScope {
        val wsRequest = buildDirectLiveWebSocketRequest(grant)

        val opened = CompletableDeferred<Unit>()
        val closedSignal = CompletableDeferred<Throwable?>()
        val audioQueue = BoundedDirectAudioQueue()
        val installedQueue =
            synchronized(lifecycleLock) {
                if (isActiveSession(myGen) && playbackRef.get() === playback) {
                    activeAudioQueue.set(audioQueue)
                    true
                } else {
                    false
                }
            }
        if (!installedQueue) {
            audioQueue.close()
            return@coroutineScope
        }
        val playbackJob =
            launch(Dispatchers.IO) {
                audioQueue.consume(
                    currentBargeInGen = { playbackBargeInGen.get() },
                    onChunk = { chunk ->
                        if (isActiveSession(myGen) && playbackRef.get() === playback) {
                            playback.write(chunk)
                        }
                    },
                )
            }
        val listener =
            object : WebSocketListener() {
                override fun onOpen(
                    webSocket: WebSocket,
                    response: Response,
                ) {
                    if (response.code != 101 || !isActiveSession(myGen) || playbackRef.get() !== playback) {
                        if (response.code != 101) {
                            val err = ApiException("实时语音握手状态异常（HTTP ${response.code}）", 502)
                            opened.completeExceptionally(err)
                            closedSignal.complete(err)
                        } else {
                            opened.cancel(CancellationException("live_voice_closed"))
                        }
                        runCatching { webSocket.close(1000, "cancelled") }
                        return
                    }
                    val initFrame =
                        grant.sessionUpdateJson?.takeIf { it.isNotBlank() }
                            ?: if (grant.resolvedEngine == LiveVoiceChatMode.GEMINI_LIVE && !grant.model.isNullOrBlank()) {
                                encodeGeminiLiveSetupFrame(grant.model)
                            } else {
                                null
                            }
                    if (!isActiveSession(myGen) || playbackRef.get() !== playback) {
                        opened.cancel(CancellationException("live_voice_closed"))
                        runCatching { webSocket.close(1000, "cancelled") }
                        return
                    }
                    initFrame?.let { webSocket.send(it) }
                    synchronized(controllerLock) {
                        if (!isActiveSession(myGen) || playbackRef.get() !== playback) {
                            opened.cancel(CancellationException("live_voice_closed"))
                            return
                        }
                        transportConnectedFlag.set(true)
                        controller.onSessionEstablished(grant)
                        controller.setMuted(mutedFlag.get())
                        publishLocked()
                    }
                    opened.complete(Unit)
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    bytes: ByteString,
                ) {
                    if (!isActiveSession(myGen) || bytes.size == 0) return
                    if (bytes.size > MAX_DIRECT_AUDIO_FRAME_BYTES) {
                        val err = ApiException("实时语音音频帧超出上限", 502)
                        audioQueue.close()
                        failSession(err.message ?: "实时语音音频帧超出上限", expectedGen = myGen)
                        closedSignal.complete(err)
                        runCatching { webSocket.close(1008, "frame_too_large") }
                        return
                    }
                    handleInboundEvent(
                        LiveVoiceInboundEvent.AudioPcm(bytes.toByteArray()),
                        playback,
                        closedSignal,
                        myGen,
                        audioQueue,
                        webSocket,
                    )
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String,
                ) {
                    if (!isActiveSession(myGen)) return
                    val events = parseLiveVoiceInboundTextFrame(text)
                    for (ev in events) {
                        handleInboundEvent(ev, playback, closedSignal, myGen, audioQueue, webSocket)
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
        val wsInstalled =
            synchronized(lifecycleLock) {
                if (isActiveSession(myGen)) {
                    activeDirectSocket.set(ws)
                    true
                } else {
                    false
                }
            }
        if (!wsInstalled) {
            activeAudioQueue.compareAndSet(audioQueue, null)
            audioQueue.close()
            playbackJob.cancel()
            runCatching { ws.close(1000, "cancelled") }
            return@coroutineScope
        }
        try {
            withTimeoutOrNull(15_000L) { opened.await() } ?: throw ApiException("实时语音通道连接超时", 504)
            var lastSentAt = clock()
            var wasMuted = mutedFlag.get()
            while (currentCoroutineContext().isActive && isActiveSession(myGen) && !closedSignal.isCompleted) {
                capture.captureProblem()?.let { problem ->
                    throw IOException(problem)
                }
                val isMuted = mutedFlag.get()
                if (isMuted) {
                    wasMuted = true
                    capture.read()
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
                if (wasMuted) {
                    wasMuted = false
                    capture.drainQueuedFrames()
                    continue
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
            if (failure != null && isActiveSession(myGen)) {
                throw failure
            }
        } finally {
            activeDirectSocket.compareAndSet(ws, null)
            activeAudioQueue.compareAndSet(audioQueue, null)
            audioQueue.close()
            playbackJob.cancel()
            runCatching { ws.close(1000, "ended") }
        }
    }

    private fun handleInboundEvent(
        event: LiveVoiceInboundEvent,
        playback: LiveVoiceAudioPlayback,
        closedSignal: CompletableDeferred<Throwable?>? = null,
        myGen: Long,
        audioQueue: BoundedDirectAudioQueue? = null,
        sourceSocket: WebSocket? = null,
    ) {
        if (!isActiveSession(myGen) || playbackRef.get() !== playback) return
        when (event) {
            is LiveVoiceInboundEvent.AudioPcm -> {
                val bargeInSnapshot =
                    synchronized(controllerLock) {
                        if (!isActiveSession(myGen) ||
                            playbackRef.get() !== playback ||
                            !controller.markAssistantSpeaking(event.responseId)
                        ) {
                            return
                        }
                        publishLocked()
                        playbackBargeInGen.get()
                    }
                if (audioQueue != null) {
                    if (!audioQueue.enqueue(event.bytes, bargeInSnapshot)) {
                        val err = ApiException("实时语音播放缓冲溢出", 502)
                        audioQueue.close()
                        failSession(err.message ?: "实时语音播放缓冲溢出", expectedGen = myGen)
                        closedSignal?.complete(err)
                        runCatching { sourceSocket?.close(1008, "audio_overflow") }
                    }
                } else {
                    playback.write(event.bytes)
                }
            }
            is LiveVoiceInboundEvent.UserTranscript -> {
                synchronized(controllerLock) {
                    if (!isActiveSession(myGen) || playbackRef.get() !== playback) return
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
                    if (!isActiveSession(myGen) || playbackRef.get() !== playback) return
                    controller.onAssistantSpeechChunk(event.text, event.isFinal, event.responseId)
                    publishLocked()
                }
            }
            LiveVoiceInboundEvent.SpeechStarted -> {
                synchronized(controllerLock) {
                    if (!isActiveSession(myGen) || playbackRef.get() !== playback) return
                    if (!controller.triggerBargeIn()) {
                        interruptPlaybackHardware()
                    }
                    publishLocked()
                }
            }
            is LiveVoiceInboundEvent.TurnComplete -> {
                synchronized(controllerLock) {
                    if (!isActiveSession(myGen) || playbackRef.get() !== playback) return
                    if (!controller.wasInterrupted(event.responseId) && controller.phase == LiveVoiceCallPhase.SPEAKING) {
                        controller.setMuted(mutedFlag.get())
                        publishLocked()
                    }
                }
            }
            is LiveVoiceInboundEvent.Error -> {
                failSession(event.message, expectedGen = myGen)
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
        myGen: Long,
    ) {
        synchronized(controllerLock) {
            if (!isActiveSession(myGen)) return
            transportConnectedFlag.set(true)
            controller.onSessionEstablished(grant)
            controller.setMuted(mutedFlag.get())
            publishLocked()
        }
        while (currentCoroutineContext().isActive && isActiveSession(myGen)) {
            val transcript = streamChainedTranscribeOnce(profile, capture, myGen)
            if (transcript.isNullOrBlank()) {
                if (!isActiveSession(myGen)) break
                delay(120L)
                continue
            }
            synchronized(controllerLock) {
                if (!isActiveSession(myGen)) return
                controller.onUserSpeechFinal(transcript)
                publishLocked()
            }
            val turnHandler = onChainedUserTurn
            if (turnHandler == null) {
                synchronized(controllerLock) {
                    if (!isActiveSession(myGen)) return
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
                    failSession(err.message?.let(::sanitizeLiveVoiceErrorMessage) ?: "生成语音回复失败", expectedGen = myGen)
                    break
                }
            if (!reply.isNullOrEmpty() && isActiveSession(myGen)) {
                streamChainedSpeak(profile, reply, myGen)
            }
            if (isActiveSession(myGen)) {
                synchronized(controllerLock) {
                    if (!isActiveSession(myGen)) return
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
        myGen: Long,
    ): String? {
        while (mutedFlag.get() && isActiveSession(myGen)) {
            delay(40L)
        }
        if (!isActiveSession(myGen)) return null
        val gateway = nativeGateway
        return if (gateway != null) {
            val scoped = gateway.withProfile(profile)
            scoped.withVoiceSocket(
                VoiceStreamPath.Input,
                { isActiveSession(myGen) },
                purpose = VoiceStreamPurpose.Conversation,
            ) { wire ->
                driveTranscribeOnNativeSocket(wire, capture, myGen)
            }
        } else {
            driveTranscribeOnDirectOriginSocket(profile, capture, myGen)
        }
    }

    private suspend fun driveTranscribeOnNativeSocket(
        wire: NativeVoiceSocket,
        capture: LiveVoiceAudioCapture,
        myGen: Long,
    ): String? =
        coroutineScope {
            wire.send(JSONObject().put("sample_rate", capture.sampleRate))
            val endSent = AtomicBoolean(false)
            val pumpJob =
                launch(Dispatchers.IO) {
                    pumpMicUntilUtteranceEnd(
                        capture = capture,
                        myGen = myGen,
                        sendAudio = { bytes -> wire.send(bytes.toByteString()) },
                        sendEos = {
                            wire.send(JSONObject().put("eos", true))
                            endSent.set(true)
                        },
                    )
                }
            try {
                var finalText: String? = null
                while (finalText == null && isActiveSession(myGen)) {
                    val frame = wire.receive() as? VoiceFrame.Control ?: break
                    when (frame.data.lvString("type")) {
                        "partial" -> {
                            val partial = frame.data.lvString("text").orEmpty()
                            if (partial.isNotEmpty() && !endSent.get()) {
                                synchronized(controllerLock) {
                                    if (!isActiveSession(myGen)) return@synchronized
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
        myGen: Long,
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
                            if (response.code != 101 || !isActiveSession(myGen)) {
                                if (response.code != 101) {
                                    val err = ApiException("语音转写握手状态异常（HTTP ${response.code}）", 502)
                                    opened.completeExceptionally(err)
                                    frames.close(err)
                                } else {
                                    opened.cancel(CancellationException("transcribe_closed"))
                                    frames.close()
                                }
                                runCatching { webSocket.close(1000, "cancelled") }
                                return
                            }
                            opened.complete(Unit)
                        }

                        override fun onMessage(
                            webSocket: WebSocket,
                            text: String,
                        ) {
                            val parsed = runCatching { StrictJsonReader(text).read() as? JSONObject }.getOrNull() ?: return
                            if (!frames.trySend(parsed).isSuccess) {
                                val err = ApiException("语音转写缓冲溢出", 502)
                                opened.completeExceptionally(err)
                                frames.close(err)
                                runCatching { webSocket.close(1008, "buffer_overflow") }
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
                currentCoroutineContext().ensureActive()
                if (!isActiveSession(myGen)) return@coroutineScope null
                ws.send(JSONObject().put("sample_rate", capture.sampleRate).toString())
                pumpJob =
                    launch(Dispatchers.IO) {
                        pumpMicUntilUtteranceEnd(
                            capture = capture,
                            myGen = myGen,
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
                    if (!isActiveSession(myGen)) break
                    when (msg.lvString("type")) {
                        "partial" -> {
                            val partial = msg.lvString("text").orEmpty()
                            if (partial.isNotEmpty() && !endSent.get()) {
                                synchronized(controllerLock) {
                                    if (!isActiveSession(myGen)) return@synchronized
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
        myGen: Long,
        sendAudio: suspend (ByteArray) -> Unit,
        sendEos: suspend () -> Unit,
    ) {
        var heardSpeech = false
        var sentAnyBytes = false
        var lastVoiceMs = clock()
        var wasMuted = mutedFlag.get()
        while (currentCoroutineContext().isActive && isActiveSession(myGen)) {
            capture.captureProblem()?.let { problem -> throw IOException(problem) }
            val isMuted = mutedFlag.get()
            if (isMuted) {
                wasMuted = true
                capture.read()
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
            if (wasMuted) {
                wasMuted = false
                capture.drainQueuedFrames()
                continue
            }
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
        myGen: Long,
    ) {
        synchronized(controllerLock) {
            if (!isActiveSession(myGen)) return
            controller.onAssistantSpeechChunk(replyText, isFinal = false)
            publishLocked()
        }
        val gateway = nativeGateway
        if (gateway != null) {
            val scoped = gateway.withProfile(profile)
            scoped.withVoiceSocket(VoiceStreamPath.Output, { isActiveSession(myGen) }) { wire ->
                val wireInstalled =
                    synchronized(lifecycleLock) {
                        if (isActiveSession(myGen)) {
                            activeSpeakNativeSocket.set(wire)
                            true
                        } else {
                            false
                        }
                    }
                if (!wireInstalled) {
                    runCatching { wire.close() }
                    return@withVoiceSocket
                }
                try {
                    wire.send(JSONObject().put("text", replyText).put("done", true))
                    var currentRate = DEFAULT_LIVE_OUTPUT_RATE
                    var done = false
                    while (!done && isActiveSession(myGen)) {
                        when (val frame = wire.receive()) {
                            is VoiceFrame.Audio -> {
                                val playback = ensurePlayback(currentRate, myGen) ?: break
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
                                        if (ensurePlayback(currentRate, myGen) == null) break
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
            driveSpeakOnDirectOriginSocket(profile, replyText, myGen)
        }
        synchronized(controllerLock) {
            if (isActiveSession(myGen) && controller.phase == LiveVoiceCallPhase.SPEAKING) {
                controller.onAssistantSpeechChunk(replyText, isFinal = true)
                publishLocked()
            }
        }
    }

    private suspend fun driveSpeakOnDirectOriginSocket(
        profile: String,
        replyText: String,
        myGen: Long,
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
                        if (response.code != 101 || !isActiveSession(myGen)) {
                            if (response.code != 101) {
                                val err = ApiException("语音播报握手状态异常（HTTP ${response.code}）", 502)
                                opened.completeExceptionally(err)
                                incoming.close(err)
                            } else {
                                opened.cancel(CancellationException("speak_closed"))
                                incoming.close()
                            }
                            runCatching { webSocket.close(1000, "cancelled") }
                            return
                        }
                        opened.complete(Unit)
                    }

                    override fun onMessage(
                        webSocket: WebSocket,
                        bytes: ByteString,
                    ) {
                        if (bytes.size > MAX_DIRECT_AUDIO_FRAME_BYTES) {
                            val err = ApiException("语音播报音频帧超出上限", 502)
                            opened.completeExceptionally(err)
                            incoming.close(err)
                            runCatching { webSocket.close(1008, "frame_too_large") }
                            return
                        }
                        if (!incoming.trySend(VoiceFrame.Audio(bytes)).isSuccess) {
                            val err = ApiException("语音播报缓冲溢出", 502)
                            opened.completeExceptionally(err)
                            incoming.close(err)
                            runCatching { webSocket.close(1008, "buffer_overflow") }
                        }
                    }

                    override fun onMessage(
                        webSocket: WebSocket,
                        text: String,
                    ) {
                        val parsed = runCatching { StrictJsonReader(text).read() as? JSONObject }.getOrNull() ?: return
                        if (!incoming.trySend(VoiceFrame.Control(parsed)).isSuccess) {
                            val err = ApiException("语音播报缓冲溢出", 502)
                            opened.completeExceptionally(err)
                            incoming.close(err)
                            runCatching { webSocket.close(1008, "buffer_overflow") }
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
        val wsInstalled =
            synchronized(lifecycleLock) {
                if (isActiveSession(myGen)) {
                    activeSpeakDirectSocket.set(ws)
                    true
                } else {
                    false
                }
            }
        if (!wsInstalled) {
            incoming.cancel()
            runCatching { ws.close(1000, "cancelled") }
            return
        }
        try {
            withTimeoutOrNull(15_000L) { opened.await() } ?: throw ApiException("语音播报通道连接超时", 504)
            currentCoroutineContext().ensureActive()
            if (!isActiveSession(myGen)) return
            ws.send(JSONObject().put("text", replyText).put("done", true).toString())
            var currentRate = DEFAULT_LIVE_OUTPUT_RATE
            for (frame in incoming) {
                currentCoroutineContext().ensureActive()
                if (!isActiveSession(myGen)) break
                when (frame) {
                    is VoiceFrame.Audio -> {
                        val playback = ensurePlayback(currentRate, myGen) ?: break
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
                                if (ensurePlayback(currentRate, myGen) == null) break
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

    private fun ensurePlayback(
        sampleRate: Int,
        myGen: Long,
    ): LiveVoiceAudioPlayback? {
        val existing =
            synchronized(lifecycleLock) {
                if (!isActiveSession(myGen)) return null
                playbackRef.get()
            }
        if (existing != null && existing.sampleRate == sampleRate) return existing
        val replacement = playbackFactory(sampleRate)
        val (installed, displaced) =
            synchronized(lifecycleLock) {
                if (isActiveSession(myGen)) {
                    val prev = playbackRef.getAndSet(replacement)
                    true to prev
                } else {
                    false to null
                }
            }
        if (!installed) {
            runCatching { replacement.close() }
            return null
        }
        if (displaced !== replacement) runCatching { displaced?.close() }
        return replacement
    }

    private class DrainedResources(
        val rtc: GptLiveWebRtcSession?,
        val speakJob: Job?,
        val job: Job?,
        val directSocket: WebSocket?,
        val speakDirectSocket: WebSocket?,
        val speakNativeSocket: NativeVoiceSocket?,
        val capture: LiveVoiceAudioCapture?,
        val playback: LiveVoiceAudioPlayback?,
        val router: LiveVoiceAudioRouter?,
    )

    private fun resetLifecycle(
        markClosed: Boolean,
        configureActive: (() -> Unit)? = null,
    ): Pair<Long, DrainedResources> =
        synchronized(lifecycleLock) {
            val gen = sessionGeneration.incrementAndGet()
            closed.set(markClosed)
            transportConnectedFlag.set(false)
            webRtcAudioActivated.set(false)
            focusMutedCapture.set(false)
            webRtcScopeRef.set(null)
            activeAudioQueue.getAndSet(null)?.close()
            val drained =
                DrainedResources(
                    rtc = activeWebRtcRef.getAndSet(null),
                    speakJob = activeSpeakJob.getAndSet(null),
                    job = activeJob.getAndSet(null),
                    directSocket = activeDirectSocket.getAndSet(null),
                    speakDirectSocket = activeSpeakDirectSocket.getAndSet(null),
                    speakNativeSocket = activeSpeakNativeSocket.getAndSet(null),
                    capture = captureRef.getAndSet(null),
                    playback = playbackRef.getAndSet(null),
                    router = audioRouterRef.getAndSet(null),
                )
            configureActive?.invoke()
            gen to drained
        }

    private fun drainMediaHandlesLocked(): DrainedResources =
        DrainedResources(
            rtc = null,
            speakJob = null,
            job = null,
            directSocket = null,
            speakDirectSocket = null,
            speakNativeSocket = null,
            capture = captureRef.getAndSet(null),
            playback = playbackRef.getAndSet(null),
            router = audioRouterRef.getAndSet(null),
        )

    private fun closeDrainedResources(drained: DrainedResources) {
        drained.rtc?.let { rtc ->
            runCatching { rtc.stopAudioImmediately() }
            runCatching { rtc.close("stopped") }
        }
        drained.speakJob?.cancel()
        drained.job?.cancel()
        drained.directSocket?.let { ws -> runCatching { ws.close(1000, "stopped") } }
        drained.speakDirectSocket?.let { ws ->
            runCatching { ws.send("""{"stop":true}""") }
            runCatching { ws.close(1000, "stopped") }
        }
        drained.speakNativeSocket?.let { wire -> runCatching { wire.close() } }
        drained.capture?.let { runCatching { it.close() } }
        drained.playback?.let { runCatching { it.close() } }
        drained.router?.let { runCatching { it.close() } }
    }

    private fun failSession(
        reason: String,
        expectedRtc: GptLiveWebRtcSession? = null,
        expectedGen: Long? = null,
    ) {
        synchronized(controllerLock) {
            if (expectedGen != null && !isActiveSession(expectedGen)) return
            if (expectedRtc != null && (closed.get() || activeWebRtcRef.get() !== expectedRtc)) return
            lastErrorRef.set(reason)
            controller.fail(reason)
            publishLocked()
        }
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
