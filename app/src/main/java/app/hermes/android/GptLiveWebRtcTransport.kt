package app.hermes.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import livekit.org.webrtc.AudioSource
import livekit.org.webrtc.AudioTrack
import livekit.org.webrtc.DataChannel
import livekit.org.webrtc.IceCandidate
import livekit.org.webrtc.MediaConstraints
import livekit.org.webrtc.MediaStream
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.RtpReceiver
import livekit.org.webrtc.RtpTransceiver
import livekit.org.webrtc.SdpObserver
import livekit.org.webrtc.SessionDescription
import livekit.org.webrtc.audio.JavaAudioDeviceModule
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal const val GPT_LIVE_DATA_CHANNEL_LABEL = "oai-events"
internal const val GPT_LIVE_ICE_GATHER_TIMEOUT_MS = 400L
internal const val GPT_LIVE_SDP_OPERATION_TIMEOUT_MS = 10_000L

private const val LOCAL_AUDIO_TRACK_ID = "hermes-gpt-live-audio-0"
private const val LOCAL_MEDIA_STREAM_ID = "hermes-gpt-live-stream-0"
private const val MAX_DATA_CHANNEL_MESSAGE_BYTES = 256 * 1024
private const val MAX_DATA_CHANNEL_BUFFERED_BYTES = 1024L * 1024L
private const val MAX_PENDING_SEND_MESSAGES = 256

internal enum class GptLiveTransportState {
    IDLE,
    OFFERING,
    HAVE_LOCAL_OFFER,
    APPLYING_ANSWER,
    ANSWER_APPLIED,
    CLOSING,
    CLOSED,
}

internal enum class GptLiveConnectionState {
    NEW,
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
    FAILED,
    CLOSED,
}

internal enum class GptLiveDataChannelState {
    CONNECTING,
    OPEN,
    CLOSING,
    CLOSED,
}

internal class GptLiveDataMessage private constructor(
    private val payload: ByteArray,
    val binary: Boolean,
    @Suppress("UNUSED_PARAMETER")
    owned: Boolean,
) {
    constructor(bytes: ByteArray, binary: Boolean) : this(bytes.copyOf(), binary, true)

    val size: Int
        get() = payload.size

    fun copyBytes(): ByteArray = payload.copyOf()

    fun decodeUtf8(): String = String(payload, StandardCharsets.UTF_8)

    override fun toString(): String = "GptLiveDataMessage(size=${payload.size}, binary=$binary)"

    internal companion object {
        fun wrapOwned(
            bytes: ByteArray,
            binary: Boolean,
        ): GptLiveDataMessage = GptLiveDataMessage(bytes, binary, true)
    }
}

internal data class GptLiveAudioActivation(
    val userInitiated: Boolean,
    val protocolReady: Boolean,
    val enableCapture: Boolean = true,
    val enablePlayback: Boolean = true,
)

internal data class GptLiveWebRtcConfig(
    val dataChannelLabel: String = GPT_LIVE_DATA_CHANNEL_LABEL,
    val iceGatherTimeoutMs: Long = GPT_LIVE_ICE_GATHER_TIMEOUT_MS,
    val sdpOperationTimeoutMs: Long = GPT_LIVE_SDP_OPERATION_TIMEOUT_MS,
    val useHardwareAec: Boolean = true,
    val useHardwareNoiseSuppressor: Boolean = true,
) {
    init {
        require(dataChannelLabel.isNotBlank()) { "dataChannelLabel must not be blank" }
        require(iceGatherTimeoutMs >= 0L) { "iceGatherTimeoutMs must be >= 0" }
        require(sdpOperationTimeoutMs > 0L) { "sdpOperationTimeoutMs must be > 0" }
    }
}

internal data class GptLiveAudioDiagnostics(
    val recordStarts: Int = 0,
    val recordStops: Int = 0,
    val recordErrors: Int = 0,
    val trackStarts: Int = 0,
    val trackStops: Int = 0,
    val trackErrors: Int = 0,
)

internal class GptLiveWebRtcException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

internal fun interface GptLivePermissionChecker {
    fun hasRecordAudioPermission(): Boolean
}

internal interface GptLiveWebRtcListener {
    fun onConnectionStateChanged(state: GptLiveConnectionState) {}

    fun onDataChannelStateChanged(state: GptLiveDataChannelState) {}

    fun onDataChannelMessage(message: GptLiveDataMessage) {}

    fun onAudioError(detail: String) {}

    fun onClosed(reason: String) {}
}

internal interface GptLiveWebRtcSession : Closeable {
    val state: GptLiveTransportState
    val connectionState: GptLiveConnectionState
    val dataChannelState: GptLiveDataChannelState
    val dataChannelLabel: String
    val isAudioCaptureActive: Boolean
    val isAudioPlaybackActive: Boolean
    val isMicrophoneMuted: Boolean
    val isPlaybackMuted: Boolean
    val audioDiagnostics: GptLiveAudioDiagnostics

    suspend fun createOffer(): String

    suspend fun applyAnswer(answerSdp: String)

    suspend fun activateAudio(activation: GptLiveAudioActivation)

    suspend fun setMicrophoneMuted(muted: Boolean)

    suspend fun setPlaybackMuted(muted: Boolean)

    suspend fun stopAudio()

    fun stopAudioImmediately()

    fun sendText(text: String): Boolean

    fun sendBinary(bytes: ByteArray): Boolean

    fun close(reason: String)

    override fun close() = close("closed")

    suspend fun awaitClosed()
}

/**
 * Native WebRTC media & `oai-events` DataChannel transport for GPT-Live on Android 14+.
 *
 * Scope:
 * - Single `PeerConnection` per call for offer generation and answer application (exact CRLF preserved).
 * - One local audio track and one `oai-events` DataChannel, zero external STUN/TURN servers.
 * - Audio capture and playback are strictly disabled at creation and negotiation; activation requires
 *   explicit user initiation, `RECORD_AUDIO` authorization, applied answer, and ready `oai-events` channel.
 * - All native mutations and teardown are serialized off both the UI thread and WebRTC observer threads.
 */
internal class GptLiveWebRtcTransport private constructor(
    private val backend: GptLiveRtcBackend,
    private val permissionChecker: GptLivePermissionChecker,
    private val config: GptLiveWebRtcConfig,
    private val listener: GptLiveWebRtcListener,
    externalCallbackExecutor: Executor?,
) : GptLiveWebRtcSession {
    constructor(
        context: Context,
        config: GptLiveWebRtcConfig = GptLiveWebRtcConfig(),
        listener: GptLiveWebRtcListener = object : GptLiveWebRtcListener {},
        permissionChecker: GptLivePermissionChecker = AndroidRecordAudioPermissionChecker(context),
        callbackExecutor: Executor? = null,
    ) : this(
        backend = AndroidLiveKitWebRtcBackend(context.applicationContext),
        permissionChecker = permissionChecker,
        config = config,
        listener = listener,
        externalCallbackExecutor = callbackExecutor,
    )

    private val rtcExecutor: ExecutorService =
        Executors.newSingleThreadExecutor(namedDaemonThreadFactory("hermes-gptlive-rtc"))
    private val ownedCallbackExecutor: ExecutorService? =
        if (externalCallbackExecutor == null) {
            Executors.newSingleThreadExecutor(namedDaemonThreadFactory("hermes-gptlive-cb"))
        } else {
            null
        }
    private val callbackExecutor: Executor = externalCallbackExecutor ?: requireNotNull(ownedCallbackExecutor)

    private val stateRef = AtomicReference(GptLiveTransportState.IDLE)
    private val connectionStateRef = AtomicReference(GptLiveConnectionState.NEW)
    private val dataChannelStateRef = AtomicReference(GptLiveDataChannelState.CONNECTING)
    private val localCloseRequested = AtomicBoolean(false)
    private val closeInitiated = AtomicBoolean(false)
    private val closedNotified = AtomicBoolean(false)
    private val disposed = AtomicBoolean(false)

    private val audioActivatedRef = AtomicBoolean(false)
    private val audioCaptureActiveRef = AtomicBoolean(false)
    private val audioPlaybackActiveRef = AtomicBoolean(false)
    private val explicitMicMuteRequested = AtomicBoolean(false)
    private val microphoneMutedRef = AtomicBoolean(true)
    private val playbackMutedRef = AtomicBoolean(true)

    private val recordStarts = AtomicInteger(0)
    private val recordStops = AtomicInteger(0)
    private val recordErrors = AtomicInteger(0)
    private val trackStarts = AtomicInteger(0)
    private val trackStops = AtomicInteger(0)
    private val trackErrors = AtomicInteger(0)

    private val pendingSendCount = AtomicInteger(0)
    private val pendingDeferreds = ConcurrentHashMap.newKeySet<CompletableDeferred<*>>()
    private val iceGatherDeferred = CompletableDeferred<Unit>()
    private val iceGatherFailure = AtomicReference<Throwable?>(null)
    private val closedDeferred = CompletableDeferred<Unit>()

    // Accessed only on rtcExecutor (volatile publish allows instant lock-free mute on urgent stop/close).
    @Volatile
    private var sessionHandles: GptLiveRtcSessionHandles? = null

    private val remoteAudioTracks = LinkedHashMap<String, GptLiveRtcAudioTrackHandle>()
    private val extraDataChannels = ArrayList<GptLiveRtcDataChannelHandle>()

    override val state: GptLiveTransportState
        get() = stateRef.get()

    override val connectionState: GptLiveConnectionState
        get() = connectionStateRef.get()

    override val dataChannelState: GptLiveDataChannelState
        get() = dataChannelStateRef.get()

    override val dataChannelLabel: String
        get() = config.dataChannelLabel

    override val isAudioCaptureActive: Boolean
        get() = audioCaptureActiveRef.get()

    override val isAudioPlaybackActive: Boolean
        get() = audioPlaybackActiveRef.get()

    override val isMicrophoneMuted: Boolean
        get() = microphoneMutedRef.get()

    override val isPlaybackMuted: Boolean
        get() = playbackMutedRef.get()

    override val audioDiagnostics: GptLiveAudioDiagnostics
        get() =
            GptLiveAudioDiagnostics(
                recordStarts = recordStarts.get(),
                recordStops = recordStops.get(),
                recordErrors = recordErrors.get(),
                trackStarts = trackStarts.get(),
                trackStops = trackStops.get(),
                trackErrors = trackErrors.get(),
            )

    private val eventSink =
        object : GptLiveRtcEventSink {
            override fun onConnectionStateChanged(state: GptLiveConnectionState) {
                if (isClosingOrClosed()) return
                val previous = connectionStateRef.getAndSet(state)
                if (previous != state) {
                    dispatchCallback(allowDuringRemoteClose = true) {
                        listener.onConnectionStateChanged(state)
                    }
                }
                when (state) {
                    GptLiveConnectionState.FAILED -> {
                        val failure = GptLiveWebRtcException("WebRTC connection failed")
                        iceGatherFailure.compareAndSet(null, failure)
                        iceGatherDeferred.completeExceptionally(failure)
                        initiateClose(reason = "connection_failed", localRequested = false)
                    }

                    GptLiveConnectionState.CLOSED -> {
                        initiateClose(reason = "peer_closed", localRequested = false)
                    }

                    else -> Unit
                }
            }

            override fun onIceGatheringComplete() {
                iceGatherDeferred.complete(Unit)
            }

            override fun onDataChannelStateChanged(state: GptLiveDataChannelState) {
                if (isClosingOrClosed()) return
                val previous = dataChannelStateRef.getAndSet(state)
                if (previous != state) {
                    dispatchCallback(allowDuringRemoteClose = true) {
                        listener.onDataChannelStateChanged(state)
                    }
                }
                if (state == GptLiveDataChannelState.CLOSED) {
                    initiateClose(reason = "data_channel_closed", localRequested = false)
                }
            }

            override fun onDataChannelMessage(
                ownedPayload: ByteArray,
                binary: Boolean,
            ) {
                if (isClosingOrClosed()) return
                val message = GptLiveDataMessage.wrapOwned(ownedPayload, binary)
                dispatchCallback(allowDuringRemoteClose = true) {
                    listener.onDataChannelMessage(message)
                }
            }

            override fun onRemoteAudioTrack(track: GptLiveRtcAudioTrackHandle) {
                val allowPlayNow =
                    !isClosingOrClosed() &&
                        !disposed.get() &&
                        audioPlaybackActiveRef.get() &&
                        !playbackMutedRef.get()
                if (!allowPlayNow) {
                    runCatching {
                        if (!track.isDisposed()) {
                            track.setEnabled(false)
                            track.setVolume(0.0)
                        }
                    }
                }
                if (isClosingOrClosed()) return
                postToRtcThread {
                    if (isClosingOrClosed() || disposed.get()) {
                        runCatching {
                            if (!track.isDisposed()) {
                                track.setEnabled(false)
                                track.setVolume(0.0)
                            }
                        }
                        return@postToRtcThread
                    }
                    remoteAudioTracks[track.id] = track
                    val allowPlay = audioPlaybackActiveRef.get() && !playbackMutedRef.get()
                    runCatching {
                        if (!track.isDisposed()) {
                            track.setEnabled(allowPlay)
                            track.setVolume(if (allowPlay) 1.0 else 0.0)
                        }
                    }
                }
            }

            override fun onUnexpectedRemoteDataChannel(channel: GptLiveRtcDataChannelHandle) {
                postToRtcThread {
                    if (isClosingOrClosed() || disposed.get()) {
                        disposeDataChannelSafely(channel)
                    } else {
                        extraDataChannels.add(channel)
                    }
                }
            }

            override fun onAudioRecordStarted() {
                recordStarts.incrementAndGet()
            }

            override fun onAudioRecordStopped() {
                recordStops.incrementAndGet()
            }

            override fun onAudioRecordError(detail: String) {
                recordErrors.incrementAndGet()
                if (!isClosingOrClosed()) {
                    dispatchCallback(allowDuringRemoteClose = true) {
                        listener.onAudioError(detail)
                    }
                }
            }

            override fun onAudioTrackStarted() {
                trackStarts.incrementAndGet()
            }

            override fun onAudioTrackStopped() {
                trackStops.incrementAndGet()
            }

            override fun onAudioTrackError(detail: String) {
                trackErrors.incrementAndGet()
                if (!isClosingOrClosed()) {
                    dispatchCallback(allowDuringRemoteClose = true) {
                        listener.onAudioError(detail)
                    }
                }
            }
        }

    override suspend fun createOffer(): String {
        currentCoroutineContext().ensureActive()
        if (!stateRef.compareAndSet(GptLiveTransportState.IDLE, GptLiveTransportState.OFFERING)) {
            throw IllegalStateException("createOffer requires IDLE state, was ${stateRef.get()}")
        }
        try {
            runOnRtcThread {
                ensureNotClosing()
                val handles = backend.createSession(config, eventSink)
                sessionHandles = handles
                enforceAudioDisabledOnRtcThread(handles)
                val initialDcState = handles.dataChannel.state()
                dataChannelStateRef.set(initialDcState)
            }

            val createdOfferSdp = awaitSdpOffer(config.sdpOperationTimeoutMs)
            awaitSetLocalDescription(createdOfferSdp, config.sdpOperationTimeoutMs)

            val gatheringComplete =
                runOnRtcThread {
                    ensureNotClosing()
                    sessionHandles?.iceGatheringComplete() == true
                }
            if (!gatheringComplete && config.iceGatherTimeoutMs > 0L) {
                withTimeoutOrNull(config.iceGatherTimeoutMs) {
                    awaitTracked(iceGatherDeferred)
                }
            }
            iceGatherFailure.get()?.let { throw it }

            val finalOfferSdp =
                runOnRtcThread {
                    ensureNotClosing()
                    val handles = sessionHandles ?: throw GptLiveWebRtcException("PeerConnection unavailable")
                    enforceAudioDisabledOnRtcThread(handles)
                    handles
                        .localDescriptionSdp()
                        ?.takeIf { it.isNotEmpty() }
                        ?: throw GptLiveWebRtcException("Missing local SDP offer")
                }

            if (!stateRef.compareAndSet(GptLiveTransportState.OFFERING, GptLiveTransportState.HAVE_LOCAL_OFFER)) {
                throw CancellationException("GPT-Live WebRTC transport closed")
            }
            return finalOfferSdp
        } catch (cancelled: CancellationException) {
            close("cancelled")
            throw cancelled
        } catch (error: Throwable) {
            close("offer_failed")
            if (error is GptLiveWebRtcException) throw error
            throw GptLiveWebRtcException(error.message ?: "Failed to create WebRTC offer", error)
        }
    }

    override suspend fun applyAnswer(answerSdp: String) {
        currentCoroutineContext().ensureActive()
        if (answerSdp.isEmpty() || answerSdp.all { it.isWhitespace() }) {
            throw GptLiveWebRtcException("Remote SDP answer is empty")
        }
        if (!stateRef.compareAndSet(GptLiveTransportState.HAVE_LOCAL_OFFER, GptLiveTransportState.APPLYING_ANSWER)) {
            throw IllegalStateException("applyAnswer requires HAVE_LOCAL_OFFER state, was ${stateRef.get()}")
        }
        try {
            runOnRtcThread {
                ensureNotClosing()
                val handles = sessionHandles ?: throw GptLiveWebRtcException("PeerConnection unavailable")
                enforceAudioDisabledOnRtcThread(handles)
            }

            awaitSetRemoteDescription(answerSdp, config.sdpOperationTimeoutMs)

            runOnRtcThread {
                ensureNotClosing()
                val handles = sessionHandles ?: throw GptLiveWebRtcException("PeerConnection unavailable")
                enforceAudioDisabledOnRtcThread(handles)
            }

            if (!stateRef.compareAndSet(GptLiveTransportState.APPLYING_ANSWER, GptLiveTransportState.ANSWER_APPLIED)) {
                throw CancellationException("GPT-Live WebRTC transport closed")
            }
        } catch (cancelled: CancellationException) {
            close("cancelled")
            throw cancelled
        } catch (error: Throwable) {
            stateRef.compareAndSet(GptLiveTransportState.APPLYING_ANSWER, GptLiveTransportState.HAVE_LOCAL_OFFER)
            postToRtcThread {
                if (!disposed.get()) {
                    sessionHandles?.let(::enforceAudioDisabledOnRtcThread)
                }
            }
            if (error is GptLiveWebRtcException) throw error
            throw GptLiveWebRtcException(error.message ?: "Failed to apply remote SDP answer", error)
        }
    }

    override suspend fun activateAudio(activation: GptLiveAudioActivation) {
        currentCoroutineContext().ensureActive()
        runOnRtcThread {
            ensureNotClosing()
            val handles = sessionHandles ?: throw IllegalStateException("PeerConnection is not initialized")
            if (stateRef.get() != GptLiveTransportState.ANSWER_APPLIED) {
                throw IllegalStateException("Remote SDP answer must be applied before activating audio")
            }
            if (!activation.userInitiated) {
                throw IllegalStateException("Explicit user start is required before activating audio")
            }
            if (!activation.protocolReady || dataChannelStateRef.get() != GptLiveDataChannelState.OPEN) {
                throw IllegalStateException("Protocol and oai-events data channel must be open before activating audio")
            }
            if (!permissionChecker.hasRecordAudioPermission()) {
                enforceAudioDisabledOnRtcThread(handles)
                throw SecurityException("RECORD_AUDIO permission is required before activating live voice audio")
            }

            audioActivatedRef.set(true)

            if (activation.enablePlayback) {
                applyPlaybackEnabledOnRtcThread(handles, enabled = true)
            } else {
                applyPlaybackEnabledOnRtcThread(handles, enabled = false)
            }

            val shouldEnableCapture = activation.enableCapture && !explicitMicMuteRequested.get()
            if (shouldEnableCapture) {
                try {
                    applyCaptureEnabledOnRtcThread(handles, enabled = true)
                } catch (error: Throwable) {
                    applyCaptureEnabledOnRtcThread(handles, enabled = false)
                    applyPlaybackEnabledOnRtcThread(handles, enabled = false)
                    audioActivatedRef.set(false)
                    throw error
                }
            } else {
                applyCaptureEnabledOnRtcThread(handles, enabled = false)
            }
        }
    }

    override suspend fun setMicrophoneMuted(muted: Boolean) {
        currentCoroutineContext().ensureActive()
        if (muted) {
            explicitMicMuteRequested.set(true)
            microphoneMutedRef.set(true)
            audioCaptureActiveRef.set(false)
            runCatching { sessionHandles?.muteMicrophoneVolatileOnly() }
            if (isClosingOrClosed()) return
            runOnRtcThread {
                if (disposed.get()) return@runOnRtcThread
                sessionHandles?.let { applyCaptureEnabledOnRtcThread(it, enabled = false) }
            }
            return
        }

        explicitMicMuteRequested.set(false)
        runOnRtcThread {
            ensureNotClosing()
            val handles = sessionHandles ?: throw IllegalStateException("PeerConnection is not initialized")
            if (explicitMicMuteRequested.get()) return@runOnRtcThread
            if (!audioActivatedRef.get() || stateRef.get() != GptLiveTransportState.ANSWER_APPLIED) {
                throw IllegalStateException("Audio has not been explicitly activated")
            }
            if (dataChannelStateRef.get() != GptLiveDataChannelState.OPEN) {
                throw IllegalStateException("oai-events data channel is not open")
            }
            if (!permissionChecker.hasRecordAudioPermission()) {
                applyCaptureEnabledOnRtcThread(handles, enabled = false)
                throw SecurityException("RECORD_AUDIO permission is not granted")
            }
            applyCaptureEnabledOnRtcThread(handles, enabled = true)
        }
    }

    override suspend fun setPlaybackMuted(muted: Boolean) {
        currentCoroutineContext().ensureActive()
        if (muted) {
            playbackMutedRef.set(true)
            audioPlaybackActiveRef.set(false)
            runCatching { sessionHandles?.muteSpeakerVolatileOnly() }
            if (isClosingOrClosed()) return
            runOnRtcThread {
                if (disposed.get()) return@runOnRtcThread
                sessionHandles?.let { applyPlaybackEnabledOnRtcThread(it, enabled = false) }
            }
            return
        }

        runOnRtcThread {
            ensureNotClosing()
            val handles = sessionHandles ?: throw IllegalStateException("PeerConnection is not initialized")
            if (!audioActivatedRef.get() || stateRef.get() != GptLiveTransportState.ANSWER_APPLIED) {
                throw IllegalStateException("Audio has not been explicitly activated")
            }
            if (dataChannelStateRef.get() != GptLiveDataChannelState.OPEN) {
                throw IllegalStateException("oai-events data channel is not open")
            }
            if (!permissionChecker.hasRecordAudioPermission()) {
                applyPlaybackEnabledOnRtcThread(handles, enabled = false)
                throw SecurityException("RECORD_AUDIO permission is not granted")
            }
            applyPlaybackEnabledOnRtcThread(handles, enabled = true)
        }
    }

    override fun stopAudioImmediately() {
        clearAudioFlagsAndMuteVolatile()
        postToRtcThread {
            if (!disposed.get()) {
                sessionHandles?.let(::enforceAudioDisabledOnRtcThread)
            }
        }
    }

    override suspend fun stopAudio() {
        currentCoroutineContext().ensureActive()
        clearAudioFlagsAndMuteVolatile()
        if (isClosingOrClosed()) return
        runOnRtcThread {
            if (!disposed.get()) {
                sessionHandles?.let(::enforceAudioDisabledOnRtcThread)
            }
        }
    }

    override fun sendText(text: String): Boolean {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        return enqueueSend(bytes, binary = false)
    }

    override fun sendBinary(bytes: ByteArray): Boolean = enqueueSend(bytes.copyOf(), binary = true)

    override fun close(reason: String) {
        initiateClose(reason = reason, localRequested = true)
    }

    override suspend fun awaitClosed() {
        closedDeferred.await()
    }

    private fun enqueueSend(
        bytes: ByteArray,
        binary: Boolean,
    ): Boolean {
        if (bytes.size > MAX_DATA_CHANNEL_MESSAGE_BYTES) return false
        if (isClosingOrClosed() || dataChannelStateRef.get() != GptLiveDataChannelState.OPEN) return false
        if (pendingSendCount.incrementAndGet() > MAX_PENDING_SEND_MESSAGES) {
            pendingSendCount.decrementAndGet()
            return false
        }
        return try {
            rtcExecutor.execute {
                try {
                    if (localCloseRequested.get() || disposed.get()) return@execute
                    val dc = sessionHandles?.dataChannel ?: return@execute
                    if (dc.state() != GptLiveDataChannelState.OPEN) return@execute
                    if (dc.bufferedAmount() + bytes.size > MAX_DATA_CHANNEL_BUFFERED_BYTES) return@execute
                    dc.send(bytes, binary)
                } finally {
                    pendingSendCount.decrementAndGet()
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            pendingSendCount.decrementAndGet()
            false
        }
    }

    private fun initiateClose(
        reason: String,
        localRequested: Boolean,
    ) {
        if (localRequested) {
            localCloseRequested.set(true)
        }
        clearAudioFlagsAndMuteVolatile()
        if (!closeInitiated.compareAndSet(false, true)) {
            return
        }
        stateRef.set(GptLiveTransportState.CLOSING)
        val cancelCause = CancellationException("GPT-Live WebRTC transport closed: $reason")
        iceGatherDeferred.cancel(cancelCause)
        cancelPendingDeferreds(cancelCause)

        try {
            rtcExecutor.execute {
                teardownOnRtcThread(reason)
            }
        } catch (_: RejectedExecutionException) {
            finishClosed(reason)
        }
    }

    private fun teardownOnRtcThread(reason: String) {
        if (disposed.compareAndSet(false, true)) {
            val handles = sessionHandles
            sessionHandles = null
            if (handles != null) {
                enforceAudioDisabledOnRtcThread(handles)
                remoteAudioTracks.clear()
                disposeDataChannelSafely(handles.dataChannel)
                for (extra in extraDataChannels) {
                    disposeDataChannelSafely(extra)
                }
                extraDataChannels.clear()
                runCatching { handles.closePeerConnection() }
                runCatching { handles.disposePeerConnection() }
                runCatching { handles.disposeLocalAudioTrack() }
                runCatching { handles.disposeAudioSource() }
                runCatching { handles.disposePeerConnectionFactory() }
                runCatching { handles.releaseAudioDeviceModule() }
            } else {
                remoteAudioTracks.clear()
                for (extra in extraDataChannels) {
                    disposeDataChannelSafely(extra)
                }
                extraDataChannels.clear()
            }
        }
        finishClosed(reason)
        rtcExecutor.shutdown()
    }

    private fun finishClosed(reason: String) {
        stateRef.set(GptLiveTransportState.CLOSED)
        connectionStateRef.set(GptLiveConnectionState.CLOSED)
        dataChannelStateRef.set(GptLiveDataChannelState.CLOSED)
        if (!closedNotified.compareAndSet(false, true)) {
            closedDeferred.complete(Unit)
            return
        }
        try {
            callbackExecutor.execute {
                try {
                    listener.onClosed(reason)
                } finally {
                    closedDeferred.complete(Unit)
                    ownedCallbackExecutor?.shutdown()
                }
            }
        } catch (_: RejectedExecutionException) {
            closedDeferred.complete(Unit)
            ownedCallbackExecutor?.shutdown()
        }
    }

    private fun clearAudioFlagsAndMuteVolatile() {
        audioActivatedRef.set(false)
        audioCaptureActiveRef.set(false)
        audioPlaybackActiveRef.set(false)
        microphoneMutedRef.set(true)
        playbackMutedRef.set(true)
        runCatching { sessionHandles?.muteMicrophoneVolatileOnly() }
        runCatching { sessionHandles?.muteSpeakerVolatileOnly() }
    }

    private fun enforceAudioDisabledOnRtcThread(handles: GptLiveRtcSessionHandles) {
        applyCaptureEnabledOnRtcThread(handles, enabled = false)
        applyPlaybackEnabledOnRtcThread(handles, enabled = false)
    }

    private fun applyCaptureEnabledOnRtcThread(
        handles: GptLiveRtcSessionHandles,
        enabled: Boolean,
    ) {
        if (!enabled) {
            microphoneMutedRef.set(true)
            audioCaptureActiveRef.set(false)
            runCatching { handles.setLocalTrackEnabled(false) }
            runCatching { handles.setAdmMicrophoneMute(true) }
            runCatching { handles.setAudioRecording(false) }
            runCatching { handles.setAdmAudioRecordEnabled(false) }
            runCatching { handles.requestAdmStopRecording() }
            return
        }
        if (explicitMicMuteRequested.get() || localCloseRequested.get()) {
            applyCaptureEnabledOnRtcThread(handles, enabled = false)
            return
        }
        val startsBefore = recordStarts.get()
        handles.setAdmAudioRecordEnabled(true)
        handles.setAdmMicrophoneMute(false)
        handles.setAudioRecording(true)
        handles.setLocalTrackEnabled(true)
        if (recordStarts.get() == startsBefore) {
            val started = handles.requestAdmStartRecording()
            if (!started && recordStarts.get() == startsBefore) {
                throw GptLiveWebRtcException("Failed to start WebRTC audio recording")
            }
        }
        if (explicitMicMuteRequested.get() || localCloseRequested.get()) {
            applyCaptureEnabledOnRtcThread(handles, enabled = false)
            return
        }
        microphoneMutedRef.set(false)
        audioCaptureActiveRef.set(true)
    }

    private fun applyPlaybackEnabledOnRtcThread(
        handles: GptLiveRtcSessionHandles,
        enabled: Boolean,
    ) {
        if (!enabled) {
            playbackMutedRef.set(true)
            audioPlaybackActiveRef.set(false)
            runCatching { handles.setAdmSpeakerMute(true) }
            for (track in remoteAudioTracks.values) {
                runCatching {
                    if (!track.isDisposed()) {
                        track.setEnabled(false)
                        track.setVolume(0.0)
                    }
                }
            }
            runCatching { handles.setAudioPlayout(false) }
            return
        }
        handles.setAdmSpeakerMute(false)
        handles.setAudioPlayout(true)
        for (track in remoteAudioTracks.values) {
            runCatching {
                if (!track.isDisposed()) {
                    track.setEnabled(true)
                    track.setVolume(1.0)
                }
            }
        }
        playbackMutedRef.set(false)
        audioPlaybackActiveRef.set(true)
    }

    private suspend fun awaitSdpOffer(timeoutMs: Long): String {
        val deferred = CompletableDeferred<String>()
        runOnRtcThread {
            ensureNotClosing()
            val handles = sessionHandles ?: throw GptLiveWebRtcException("PeerConnection unavailable")
            handles.createOffer(
                object : GptLiveSdpCallback {
                    override fun onCreateSuccess(sdp: String) {
                        deferred.complete(sdp)
                    }

                    override fun onSetSuccess() = Unit

                    override fun onFailure(error: String) {
                        deferred.completeExceptionally(GptLiveWebRtcException("createOffer failed: $error"))
                    }
                },
            )
        }
        return withTimeoutOrNull(timeoutMs) { awaitTracked(deferred) }
            ?: throw GptLiveWebRtcException("Timed out creating WebRTC offer")
    }

    private suspend fun awaitSetLocalDescription(
        sdp: String,
        timeoutMs: Long,
    ) {
        val deferred = CompletableDeferred<Unit>()
        runOnRtcThread {
            ensureNotClosing()
            val handles = sessionHandles ?: throw GptLiveWebRtcException("PeerConnection unavailable")
            handles.setLocalDescription(
                sdp = sdp,
                callback =
                    object : GptLiveSdpCallback {
                        override fun onCreateSuccess(sdp: String) = Unit

                        override fun onSetSuccess() {
                            deferred.complete(Unit)
                        }

                        override fun onFailure(error: String) {
                            deferred.completeExceptionally(GptLiveWebRtcException("setLocalDescription failed: $error"))
                        }
                    },
            )
        }
        withTimeoutOrNull(timeoutMs) { awaitTracked(deferred) }
            ?: throw GptLiveWebRtcException("Timed out setting local SDP description")
    }

    private suspend fun awaitSetRemoteDescription(
        sdp: String,
        timeoutMs: Long,
    ) {
        val deferred = CompletableDeferred<Unit>()
        runOnRtcThread {
            ensureNotClosing()
            val handles = sessionHandles ?: throw GptLiveWebRtcException("PeerConnection unavailable")
            handles.setRemoteDescription(
                sdp = sdp,
                callback =
                    object : GptLiveSdpCallback {
                        override fun onCreateSuccess(sdp: String) = Unit

                        override fun onSetSuccess() {
                            deferred.complete(Unit)
                        }

                        override fun onFailure(error: String) {
                            deferred.completeExceptionally(GptLiveWebRtcException("setRemoteDescription failed: $error"))
                        }
                    },
            )
        }
        withTimeoutOrNull(timeoutMs) { awaitTracked(deferred) }
            ?: throw GptLiveWebRtcException("Timed out setting remote SDP description")
    }

    private suspend fun <T> awaitTracked(deferred: CompletableDeferred<T>): T {
        pendingDeferreds.add(deferred)
        if (isClosingOrClosed()) {
            deferred.cancel(CancellationException("GPT-Live WebRTC transport closed"))
        }
        return try {
            deferred.await()
        } finally {
            pendingDeferreds.remove(deferred)
        }
    }

    private fun cancelPendingDeferreds(cause: CancellationException) {
        val snapshot = pendingDeferreds.toList()
        pendingDeferreds.clear()
        for (deferred in snapshot) {
            deferred.cancel(cause)
        }
    }

    private suspend fun <T> runOnRtcThread(block: () -> T): T {
        currentCoroutineContext().ensureActive()
        val result = CompletableDeferred<T>()
        pendingDeferreds.add(result)
        try {
            rtcExecutor.execute {
                if (result.isCancelled) return@execute
                try {
                    result.complete(block())
                } catch (error: Throwable) {
                    result.completeExceptionally(error)
                }
            }
        } catch (_: RejectedExecutionException) {
            pendingDeferreds.remove(result)
            throw CancellationException("GPT-Live WebRTC transport closed")
        }
        return try {
            result.await()
        } finally {
            pendingDeferreds.remove(result)
        }
    }

    private fun postToRtcThread(block: () -> Unit) {
        try {
            rtcExecutor.execute(block)
        } catch (_: RejectedExecutionException) {
            // Transport already tearing down or closed.
        }
    }

    private fun dispatchCallback(
        allowDuringRemoteClose: Boolean,
        block: () -> Unit,
    ) {
        if (localCloseRequested.get()) return
        try {
            callbackExecutor.execute {
                if (localCloseRequested.get()) return@execute
                if (!allowDuringRemoteClose && isClosingOrClosed()) return@execute
                block()
            }
        } catch (_: RejectedExecutionException) {
            // Callback executor already shut down.
        }
    }

    private fun disposeDataChannelSafely(channel: GptLiveRtcDataChannelHandle) {
        runCatching { channel.unregisterObserver() }
        runCatching { channel.close() }
        runCatching { channel.dispose() }
    }

    private fun isClosingOrClosed(): Boolean {
        val current = stateRef.get()
        return current == GptLiveTransportState.CLOSING || current == GptLiveTransportState.CLOSED || closeInitiated.get()
    }

    private fun ensureNotClosing() {
        if (isClosingOrClosed() || disposed.get()) {
            throw CancellationException("GPT-Live WebRTC transport closed")
        }
    }

    internal companion object {
        internal fun createForTesting(
            backend: GptLiveRtcBackend,
            permissionChecker: GptLivePermissionChecker,
            config: GptLiveWebRtcConfig = GptLiveWebRtcConfig(),
            listener: GptLiveWebRtcListener = object : GptLiveWebRtcListener {},
            callbackExecutor: Executor? = null,
        ): GptLiveWebRtcTransport =
            GptLiveWebRtcTransport(
                backend = backend,
                permissionChecker = permissionChecker,
                config = config,
                listener = listener,
                externalCallbackExecutor = callbackExecutor,
            )
    }
}

internal interface GptLiveSdpCallback {
    fun onCreateSuccess(sdp: String)

    fun onSetSuccess()

    fun onFailure(error: String)
}

internal interface GptLiveRtcDataChannelHandle {
    val label: String

    fun state(): GptLiveDataChannelState

    fun bufferedAmount(): Long

    fun send(
        bytes: ByteArray,
        binary: Boolean,
    ): Boolean

    fun unregisterObserver()

    fun close()

    fun dispose()
}

internal interface GptLiveRtcAudioTrackHandle {
    val id: String

    fun setEnabled(enabled: Boolean)

    fun setVolume(volume: Double)

    fun isDisposed(): Boolean

    fun dispose()
}

internal interface GptLiveRtcEventSink {
    fun onConnectionStateChanged(state: GptLiveConnectionState)

    fun onIceGatheringComplete()

    fun onDataChannelStateChanged(state: GptLiveDataChannelState)

    fun onDataChannelMessage(
        ownedPayload: ByteArray,
        binary: Boolean,
    )

    fun onRemoteAudioTrack(track: GptLiveRtcAudioTrackHandle)

    fun onUnexpectedRemoteDataChannel(channel: GptLiveRtcDataChannelHandle)

    fun onAudioRecordStarted()

    fun onAudioRecordStopped()

    fun onAudioRecordError(detail: String)

    fun onAudioTrackStarted()

    fun onAudioTrackStopped()

    fun onAudioTrackError(detail: String)
}

internal interface GptLiveRtcSessionHandles {
    val dataChannel: GptLiveRtcDataChannelHandle

    fun createOffer(callback: GptLiveSdpCallback)

    fun setLocalDescription(
        sdp: String,
        callback: GptLiveSdpCallback,
    )

    fun setRemoteDescription(
        sdp: String,
        callback: GptLiveSdpCallback,
    )

    fun localDescriptionSdp(): String?

    fun iceGatheringComplete(): Boolean

    fun setAudioRecording(enabled: Boolean)

    fun setAudioPlayout(enabled: Boolean)

    fun setLocalTrackEnabled(enabled: Boolean)

    fun setAdmAudioRecordEnabled(enabled: Boolean)

    fun setAdmMicrophoneMute(muted: Boolean)

    fun setAdmSpeakerMute(muted: Boolean)

    fun requestAdmStartRecording(): Boolean

    fun requestAdmStopRecording()

    fun muteMicrophoneVolatileOnly()

    fun muteSpeakerVolatileOnly()

    fun closePeerConnection()

    fun disposePeerConnection()

    fun disposeLocalAudioTrack()

    fun disposeAudioSource()

    fun disposePeerConnectionFactory()

    fun releaseAudioDeviceModule()
}

internal interface GptLiveRtcBackend {
    fun createSession(
        config: GptLiveWebRtcConfig,
        eventSink: GptLiveRtcEventSink,
    ): GptLiveRtcSessionHandles
}

private class AndroidRecordAudioPermissionChecker(
    context: Context,
) : GptLivePermissionChecker {
    private val appContext: Context = context.applicationContext

    override fun hasRecordAudioPermission(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}

private object LiveKitWebRtcInitializer {
    private val lock = Any()

    @Volatile
    private var initialized = false

    fun ensureInitialized(applicationContext: Context) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            val options =
                PeerConnectionFactory.InitializationOptions
                    .builder(applicationContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            PeerConnectionFactory.initialize(options)
            initialized = true
        }
    }
}

internal fun ensureLiveKitWebRtcInitialized(context: Context) {
    LiveKitWebRtcInitializer.ensureInitialized(context.applicationContext)
}

private class AndroidLiveKitWebRtcBackend(
    private val appContext: Context,
) : GptLiveRtcBackend {
    override fun createSession(
        config: GptLiveWebRtcConfig,
        eventSink: GptLiveRtcEventSink,
    ): GptLiveRtcSessionHandles {
        ensureLiveKitWebRtcInitialized(appContext)

        var adm: JavaAudioDeviceModule? = null
        var factory: PeerConnectionFactory? = null
        var audioSource: AudioSource? = null
        var localAudioTrack: AudioTrack? = null
        var peerConnection: PeerConnection? = null
        var dataChannel: DataChannel? = null

        try {
            val audioAttributes =
                AudioAttributes
                    .Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()

            val createdAdm =
                JavaAudioDeviceModule
                    .builder(appContext)
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioAttributes(audioAttributes)
                    .setUseHardwareAcousticEchoCanceler(
                        config.useHardwareAec && JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported(),
                    ).setUseHardwareNoiseSuppressor(
                        config.useHardwareNoiseSuppressor && JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported(),
                    ).setEnableVolumeLogger(false)
                    .setAudioRecordStateCallback(
                        object : JavaAudioDeviceModule.AudioRecordStateCallback {
                            override fun onWebRtcAudioRecordStart() {
                                eventSink.onAudioRecordStarted()
                            }

                            override fun onWebRtcAudioRecordStop() {
                                eventSink.onAudioRecordStopped()
                            }
                        },
                    ).setAudioTrackStateCallback(
                        object : JavaAudioDeviceModule.AudioTrackStateCallback {
                            override fun onWebRtcAudioTrackStart() {
                                eventSink.onAudioTrackStarted()
                            }

                            override fun onWebRtcAudioTrackStop() {
                                eventSink.onAudioTrackStopped()
                            }
                        },
                    ).setAudioRecordErrorCallback(
                        object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                            override fun onWebRtcAudioRecordInitError(errorMessage: String?) {
                                eventSink.onAudioRecordError("audio_record_init_error")
                            }

                            override fun onWebRtcAudioRecordStartError(
                                errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode?,
                                errorMessage: String?,
                            ) {
                                eventSink.onAudioRecordError("audio_record_start_error:${errorCode?.name ?: "UNKNOWN"}")
                            }

                            override fun onWebRtcAudioRecordError(errorMessage: String?) {
                                eventSink.onAudioRecordError("audio_record_error")
                            }
                        },
                    ).setAudioTrackErrorCallback(
                        object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                            override fun onWebRtcAudioTrackInitError(errorMessage: String?) {
                                eventSink.onAudioTrackError("audio_track_init_error")
                            }

                            override fun onWebRtcAudioTrackStartError(
                                errorCode: JavaAudioDeviceModule.AudioTrackStartErrorCode?,
                                errorMessage: String?,
                            ) {
                                eventSink.onAudioTrackError("audio_track_start_error:${errorCode?.name ?: "UNKNOWN"}")
                            }

                            override fun onWebRtcAudioTrackError(errorMessage: String?) {
                                eventSink.onAudioTrackError("audio_track_error")
                            }
                        },
                    ).createAudioDeviceModule()
            adm = createdAdm
            createdAdm.setAudioRecordEnabled(false)
            createdAdm.setMicrophoneMute(true)
            createdAdm.setSpeakerMute(true)

            val createdFactory =
                PeerConnectionFactory
                    .builder()
                    .setOptions(PeerConnectionFactory.Options())
                    .setAudioDeviceModule(createdAdm)
                    .createPeerConnectionFactory()
            factory = createdFactory

            val audioConstraints =
                MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
                }
            val createdSource =
                createdFactory.createAudioSource(audioConstraints)
                    ?: throw GptLiveWebRtcException("Failed to create AudioSource")
            audioSource = createdSource

            val createdTrack =
                createdFactory.createAudioTrack(LOCAL_AUDIO_TRACK_ID, createdSource)
                    ?: throw GptLiveWebRtcException("Failed to create local AudioTrack")
            localAudioTrack = createdTrack
            createdTrack.setEnabled(false)

            // Zero external STUN/TURN servers: host candidates only, matching upstream GPT-Live.
            val rtcConfig =
                PeerConnection.RTCConfiguration(emptyList()).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
                    continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
                }

            val pcObserver =
                object : PeerConnection.Observer {
                    override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit

                    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                        if (state == PeerConnection.IceConnectionState.FAILED) {
                            eventSink.onConnectionStateChanged(GptLiveConnectionState.FAILED)
                        } else if (state == PeerConnection.IceConnectionState.CLOSED) {
                            eventSink.onConnectionStateChanged(GptLiveConnectionState.CLOSED)
                        }
                    }

                    override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                        if (newState != null) {
                            eventSink.onConnectionStateChanged(mapConnectionState(newState))
                        }
                    }

                    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

                    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                        if (state == PeerConnection.IceGatheringState.COMPLETE) {
                            eventSink.onIceGatheringComplete()
                        }
                    }

                    override fun onIceCandidate(candidate: IceCandidate?) = Unit

                    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit

                    override fun onAddStream(stream: MediaStream?) {
                        val tracks = stream?.audioTracks ?: return
                        for (track in tracks) {
                            if (track != null) {
                                eventSink.onRemoteAudioTrack(AndroidAudioTrackHandle(track))
                            }
                        }
                    }

                    override fun onRemoveStream(stream: MediaStream?) = Unit

                    override fun onDataChannel(channel: DataChannel?) {
                        if (channel != null) {
                            eventSink.onUnexpectedRemoteDataChannel(AndroidDataChannelHandle(channel))
                        }
                    }

                    override fun onRenegotiationNeeded() = Unit

                    override fun onAddTrack(
                        receiver: RtpReceiver?,
                        mediaStreams: Array<out MediaStream>?,
                    ) {
                        val track = receiver?.track() as? AudioTrack ?: return
                        eventSink.onRemoteAudioTrack(AndroidAudioTrackHandle(track))
                    }

                    override fun onTrack(transceiver: RtpTransceiver?) {
                        val track = transceiver?.receiver?.track() as? AudioTrack ?: return
                        eventSink.onRemoteAudioTrack(AndroidAudioTrackHandle(track))
                    }
                }

            val createdPc =
                createdFactory.createPeerConnection(rtcConfig, pcObserver)
                    ?: throw GptLiveWebRtcException("Failed to create PeerConnection")
            peerConnection = createdPc
            createdPc.setAudioRecording(false)
            createdPc.setAudioPlayout(false)

            val sender = createdPc.addTrack(createdTrack, listOf(LOCAL_MEDIA_STREAM_ID))
            if (sender == null) {
                throw GptLiveWebRtcException("Failed to attach local audio track")
            }

            val dcInit = DataChannel.Init().apply { ordered = true }
            val createdDc =
                createdPc.createDataChannel(config.dataChannelLabel, dcInit)
                    ?: throw GptLiveWebRtcException("Failed to create ${config.dataChannelLabel} data channel")
            dataChannel = createdDc
            createdDc.registerObserver(
                object : DataChannel.Observer {
                    override fun onBufferedAmountChange(previousAmount: Long) = Unit

                    override fun onStateChange() {
                        val currentState = runCatching { createdDc.state() }.getOrNull() ?: return
                        eventSink.onDataChannelStateChanged(mapDataChannelState(currentState))
                    }

                    override fun onMessage(buffer: DataChannel.Buffer?) {
                        if (buffer == null) return
                        val data = buffer.data ?: return
                        val duplicate = data.duplicate()
                        val copy = ByteArray(duplicate.remaining())
                        duplicate.get(copy)
                        eventSink.onDataChannelMessage(copy, buffer.binary)
                    }
                },
            )

            return AndroidLiveKitSessionHandles(
                adm = createdAdm,
                factory = createdFactory,
                audioSource = createdSource,
                localAudioTrack = createdTrack,
                peerConnection = createdPc,
                dataChannel = AndroidDataChannelHandle(createdDc),
            )
        } catch (error: Throwable) {
            runCatching { dataChannel?.unregisterObserver() }
            runCatching { dataChannel?.close() }
            runCatching { dataChannel?.dispose() }
            runCatching { peerConnection?.setAudioRecording(false) }
            runCatching { peerConnection?.setAudioPlayout(false) }
            runCatching { peerConnection?.close() }
            runCatching { peerConnection?.dispose() }
            runCatching { localAudioTrack?.takeIf { !it.isDisposed() }?.dispose() }
            runCatching { audioSource?.dispose() }
            runCatching { factory?.dispose() }
            runCatching { adm?.setMicrophoneMute(true) }
            runCatching { adm?.setSpeakerMute(true) }
            runCatching { adm?.setAudioRecordEnabled(false) }
            runCatching { adm?.requestStopRecording() }
            runCatching { adm?.release() }
            throw error
        }
    }
}

private class AndroidLiveKitSessionHandles(
    private val adm: JavaAudioDeviceModule,
    private val factory: PeerConnectionFactory,
    private val audioSource: AudioSource,
    private val localAudioTrack: AudioTrack,
    private val peerConnection: PeerConnection,
    override val dataChannel: GptLiveRtcDataChannelHandle,
) : GptLiveRtcSessionHandles {
    override fun createOffer(callback: GptLiveSdpCallback) {
        peerConnection.createOffer(
            object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    val description = sdp?.description
                    if (description.isNullOrEmpty()) {
                        callback.onFailure("Empty offer SDP")
                    } else {
                        callback.onCreateSuccess(description)
                    }
                }

                override fun onSetSuccess() = Unit

                override fun onCreateFailure(error: String?) {
                    callback.onFailure(error ?: "unknown createOffer error")
                }

                override fun onSetFailure(error: String?) = Unit
            },
            MediaConstraints(),
        )
    }

    override fun setLocalDescription(
        sdp: String,
        callback: GptLiveSdpCallback,
    ) {
        peerConnection.setLocalDescription(
            object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) = Unit

                override fun onSetSuccess() {
                    callback.onSetSuccess()
                }

                override fun onCreateFailure(error: String?) = Unit

                override fun onSetFailure(error: String?) {
                    callback.onFailure(error ?: "unknown setLocalDescription error")
                }
            },
            SessionDescription(SessionDescription.Type.OFFER, sdp),
        )
    }

    override fun setRemoteDescription(
        sdp: String,
        callback: GptLiveSdpCallback,
    ) {
        peerConnection.setRemoteDescription(
            object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) = Unit

                override fun onSetSuccess() {
                    callback.onSetSuccess()
                }

                override fun onCreateFailure(error: String?) = Unit

                override fun onSetFailure(error: String?) {
                    callback.onFailure(error ?: "unknown setRemoteDescription error")
                }
            },
            SessionDescription(SessionDescription.Type.ANSWER, sdp),
        )
    }

    override fun localDescriptionSdp(): String? = peerConnection.localDescription?.description

    override fun iceGatheringComplete(): Boolean = peerConnection.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE

    override fun setAudioRecording(enabled: Boolean) {
        peerConnection.setAudioRecording(enabled)
    }

    override fun setAudioPlayout(enabled: Boolean) {
        peerConnection.setAudioPlayout(enabled)
    }

    override fun setLocalTrackEnabled(enabled: Boolean) {
        if (!localAudioTrack.isDisposed()) {
            localAudioTrack.setEnabled(enabled)
        }
    }

    override fun setAdmAudioRecordEnabled(enabled: Boolean) {
        adm.setAudioRecordEnabled(enabled)
    }

    override fun setAdmMicrophoneMute(muted: Boolean) {
        adm.setMicrophoneMute(muted)
    }

    override fun setAdmSpeakerMute(muted: Boolean) {
        adm.setSpeakerMute(muted)
    }

    override fun requestAdmStartRecording(): Boolean = adm.requestStartRecording()

    override fun requestAdmStopRecording() {
        adm.requestStopRecording()
    }

    override fun muteMicrophoneVolatileOnly() {
        adm.setMicrophoneMute(true)
    }

    override fun muteSpeakerVolatileOnly() {
        adm.setSpeakerMute(true)
    }

    override fun closePeerConnection() {
        peerConnection.close()
    }

    override fun disposePeerConnection() {
        peerConnection.dispose()
    }

    override fun disposeLocalAudioTrack() {
        if (!localAudioTrack.isDisposed()) {
            localAudioTrack.dispose()
        }
    }

    override fun disposeAudioSource() {
        audioSource.dispose()
    }

    override fun disposePeerConnectionFactory() {
        factory.dispose()
    }

    override fun releaseAudioDeviceModule() {
        adm.release()
    }
}

private class AndroidDataChannelHandle(
    private val channel: DataChannel,
) : GptLiveRtcDataChannelHandle {
    override val label: String
        get() = channel.label()

    override fun state(): GptLiveDataChannelState = mapDataChannelState(channel.state())

    override fun bufferedAmount(): Long = channel.bufferedAmount()

    override fun send(
        bytes: ByteArray,
        binary: Boolean,
    ): Boolean = channel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), binary))

    override fun unregisterObserver() {
        channel.unregisterObserver()
    }

    override fun close() {
        channel.close()
    }

    override fun dispose() {
        channel.dispose()
    }
}

private class AndroidAudioTrackHandle(
    private val track: AudioTrack,
) : GptLiveRtcAudioTrackHandle {
    override val id: String = track.id()

    override fun setEnabled(enabled: Boolean) {
        track.setEnabled(enabled)
    }

    override fun setVolume(volume: Double) {
        track.setVolume(volume)
    }

    override fun isDisposed(): Boolean = track.isDisposed()

    override fun dispose() {
        if (!track.isDisposed()) {
            track.dispose()
        }
    }
}

private fun mapConnectionState(state: PeerConnection.PeerConnectionState): GptLiveConnectionState =
    when (state) {
        PeerConnection.PeerConnectionState.NEW -> GptLiveConnectionState.NEW
        PeerConnection.PeerConnectionState.CONNECTING -> GptLiveConnectionState.CONNECTING
        PeerConnection.PeerConnectionState.CONNECTED -> GptLiveConnectionState.CONNECTED
        PeerConnection.PeerConnectionState.DISCONNECTED -> GptLiveConnectionState.DISCONNECTED
        PeerConnection.PeerConnectionState.FAILED -> GptLiveConnectionState.FAILED
        PeerConnection.PeerConnectionState.CLOSED -> GptLiveConnectionState.CLOSED
    }

private fun mapDataChannelState(state: DataChannel.State): GptLiveDataChannelState =
    when (state) {
        DataChannel.State.CONNECTING -> GptLiveDataChannelState.CONNECTING
        DataChannel.State.OPEN -> GptLiveDataChannelState.OPEN
        DataChannel.State.CLOSING -> GptLiveDataChannelState.CLOSING
        DataChannel.State.CLOSED -> GptLiveDataChannelState.CLOSED
    }

private fun namedDaemonThreadFactory(prefix: String): ThreadFactory {
    val counter = AtomicInteger(0)
    return ThreadFactory { runnable ->
        Thread(runnable, "$prefix-${counter.incrementAndGet()}").apply {
            isDaemon = true
        }
    }
}
