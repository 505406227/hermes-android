package app.hermes.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaRecorder
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Offline Android 14+ instrumentation verification against the real LiveKit-prefixed WebRTC SDK.
 * Grants zero audio permissions and makes zero external network calls.
 */
class GptLiveWebRtcDeviceTest {
    private val appContext: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    @Test
    fun loadsRealSdkAndGeneratesSdpOfferWithAudioAndDataChannelWithoutMicPermission() =
        runBlocking {
            val closed = CompletableDeferred<String>()
            val transport =
                GptLiveWebRtcTransport(
                    context = appContext,
                    config = GptLiveWebRtcConfig(iceGatherTimeoutMs = GPT_LIVE_ICE_GATHER_TIMEOUT_MS),
                    listener =
                        object : GptLiveWebRtcListener {
                            override fun onClosed(reason: String) {
                                closed.complete(reason)
                            }
                        },
                )

            try {
                val offerSdp = withTimeout(15_000L) { transport.createOffer() }
                assertTrue("Offer SDP must start with v=0\\r\\n", offerSdp.startsWith("v=0\r\n"))
                assertTrue("Offer SDP must preserve trailing CRLF", offerSdp.endsWith("\r\n"))
                assertTrue("Offer SDP must negotiate an audio m-line", offerSdp.contains("\r\nm=audio "))
                assertTrue(
                    "Offer SDP must negotiate a WebRTC data channel m-line",
                    offerSdp.contains("\r\nm=application ") && offerSdp.contains("webrtc-datachannel"),
                )
                assertTrue("Offer SDP must advertise Opus audio codec", offerSdp.contains("opus", ignoreCase = true))
                assertEquals(GPT_LIVE_DATA_CHANNEL_LABEL, transport.dataChannelLabel)
                assertEquals(GptLiveTransportState.HAVE_LOCAL_OFFER, transport.state)
                assertFalse(transport.isAudioCaptureActive)
                assertFalse(transport.isAudioPlaybackActive)
                assertEquals(0, transport.audioDiagnostics.recordStarts)
                assertEquals(0, transport.audioDiagnostics.trackStarts)
                assertEquals(0, transport.audioDiagnostics.recordErrors)
            } finally {
                transport.close("test_complete")
                withTimeout(10_000L) { transport.awaitClosed() }
            }

            assertEquals("test_complete", withTimeout(5_000L) { closed.await() })
            assertEquals(GptLiveTransportState.CLOSED, transport.state)
        }

    @Test
    fun invalidAnswerFailsCleanlyWithoutStartingMicOrPlayback() =
        runBlocking {
            val transport =
                GptLiveWebRtcTransport(
                    context = appContext,
                )

            try {
                withTimeout(15_000L) { transport.createOffer() }

                try {
                    withTimeout(10_000L) { transport.applyAnswer("not-a-valid-sdp\r\n") }
                    fail("Malformed SDP answer must be rejected by real WebRTC PeerConnection")
                } catch (_: GptLiveWebRtcException) {
                    // Expected real native setRemoteDescription failure.
                }

                assertEquals(GptLiveTransportState.HAVE_LOCAL_OFFER, transport.state)
                assertFalse(transport.isAudioCaptureActive)
                assertFalse(transport.isAudioPlaybackActive)
                assertEquals(0, transport.audioDiagnostics.recordStarts)
                assertEquals(0, transport.audioDiagnostics.trackStarts)
                assertEquals(0, transport.audioDiagnostics.recordErrors)

                try {
                    transport.activateAudio(GptLiveAudioActivation(userInitiated = true, protocolReady = true))
                    fail("Audio activation must fail after rejected SDP answer")
                } catch (_: IllegalStateException) {
                    // Expected guard failure.
                }

                assertEquals(0, transport.audioDiagnostics.recordStarts)
                assertEquals(0, transport.audioDiagnostics.trackStarts)
            } finally {
                transport.close("invalid_answer_done")
                withTimeout(10_000L) { transport.awaitClosed() }
            }
        }

    @Test
    fun cancellationAndSequentialReuseRecycleRealWebRtcResourcesCleanly() =
        runBlocking {
            // 1. Cancel immediately while offer is starting/running, then verify clean disposal.
            val cancelledTransport =
                GptLiveWebRtcTransport(
                    context = appContext,
                )
            val offerJob =
                launch {
                    try {
                        cancelledTransport.createOffer()
                    } catch (_: CancellationException) {
                        // Expected when cancelled.
                    }
                }
            cancelledTransport.close("urgent_cancel")
            offerJob.cancel()
            offerJob.join()
            withTimeout(10_000L) { cancelledTransport.awaitClosed() }
            assertEquals(GptLiveTransportState.CLOSED, cancelledTransport.state)
            assertEquals(0, cancelledTransport.audioDiagnostics.recordStarts)

            // 2. Immediately create and close a second fresh session to verify zero native leak/poisoning.
            val secondTransport =
                GptLiveWebRtcTransport(
                    context = appContext,
                )
            try {
                val secondOffer = withTimeout(15_000L) { secondTransport.createOffer() }
                assertTrue(secondOffer.startsWith("v=0\r\n"))
                assertTrue(secondOffer.contains("\r\nm=audio "))
                assertTrue(secondOffer.contains("webrtc-datachannel"))
                assertEquals(0, secondTransport.audioDiagnostics.recordStarts)
            } finally {
                secondTransport.close("reuse_done")
                withTimeout(10_000L) { secondTransport.awaitClosed() }
            }
            assertEquals(GptLiveTransportState.CLOSED, secondTransport.state)
        }

    @Test
    fun dualLocalPeersNegotiateAndExchangeOaiEventsDataChannelMessagesOfflineWithoutMic() =
        runBlocking {
            val offererDcOpen = CompletableDeferred<Unit>()
            val offererTextReceived = CompletableDeferred<String>()
            val offererBinaryReceived = CompletableDeferred<ByteArray>()
            val offererClosedReasons = CopyOnWriteArrayList<String>()

            val hasSystemMicPermission =
                appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val transport =
                if (hasSystemMicPermission) {
                    GptLiveWebRtcTransport(
                        context = appContext,
                        config = GptLiveWebRtcConfig(iceGatherTimeoutMs = 2_000L),
                        listener =
                            object : GptLiveWebRtcListener {
                                override fun onDataChannelStateChanged(state: GptLiveDataChannelState) {
                                    if (state == GptLiveDataChannelState.OPEN) {
                                        offererDcOpen.complete(Unit)
                                    }
                                }

                                override fun onDataChannelMessage(message: GptLiveDataMessage) {
                                    if (message.binary) {
                                        offererBinaryReceived.complete(message.copyBytes())
                                    } else {
                                        offererTextReceived.complete(message.decodeUtf8())
                                    }
                                }

                                override fun onClosed(reason: String) {
                                    offererClosedReasons.add(reason)
                                }
                            },
                        permissionChecker = GptLivePermissionChecker { false },
                    )
                } else {
                    GptLiveWebRtcTransport(
                        context = appContext,
                        config = GptLiveWebRtcConfig(iceGatherTimeoutMs = 2_000L),
                        listener =
                            object : GptLiveWebRtcListener {
                                override fun onDataChannelStateChanged(state: GptLiveDataChannelState) {
                                    if (state == GptLiveDataChannelState.OPEN) {
                                        offererDcOpen.complete(Unit)
                                    }
                                }

                                override fun onDataChannelMessage(message: GptLiveDataMessage) {
                                    if (message.binary) {
                                        offererBinaryReceived.complete(message.copyBytes())
                                    } else {
                                        offererTextReceived.complete(message.decodeUtf8())
                                    }
                                }

                                override fun onClosed(reason: String) {
                                    offererClosedReasons.add(reason)
                                }
                            },
                    )
                }

            val answerer = LocalOfflineAnswererPeer(appContext)
            try {
                val offerSdp = withTimeout(15_000L) { transport.createOffer() }
                assertTrue(offerSdp.startsWith("v=0\r\n"))
                assertTrue(offerSdp.endsWith("\r\n"))

                val answerSdp = withTimeout(15_000L) { answerer.acceptOfferAndCreateAnswer(offerSdp) }
                assertTrue(answerSdp.startsWith("v=0\r\n"))
                assertTrue(answerSdp.endsWith("\r\n"))

                withTimeout(10_000L) { transport.applyAnswer(answerSdp) }
                assertEquals(GptLiveTransportState.ANSWER_APPLIED, transport.state)

                withTimeout(15_000L) {
                    offererDcOpen.await()
                    answerer.awaitDataChannelOpen()
                }
                assertEquals(GPT_LIVE_DATA_CHANNEL_LABEL, answerer.remoteChannelLabel)

                val outboundJson = """{"type":"session.ping","seq":1}"""
                assertTrue(transport.sendText(outboundJson))
                assertEquals(outboundJson, withTimeout(10_000L) { answerer.awaitTextMessage() })

                val inboundJson = """{"type":"session.started","session":{"id":"local-offline-1"}}"""
                assertTrue(answerer.sendText(inboundJson))
                assertEquals(inboundJson, withTimeout(10_000L) { offererTextReceived.await() })

                val inboundBinary = byteArrayOf(0x01, 0x02, 0x7F, 0x42)
                assertTrue(answerer.sendBinary(inboundBinary))
                assertArrayEquals(inboundBinary, withTimeout(10_000L) { offererBinaryReceived.await() })

                // Even with connected full-duplex PeerConnection and open oai-events, audio MUST stay off.
                assertFalse(transport.isAudioCaptureActive)
                assertFalse(transport.isAudioPlaybackActive)
                assertEquals(0, transport.audioDiagnostics.recordStarts)
                assertEquals(0, transport.audioDiagnostics.trackStarts)
                assertEquals(0, transport.audioDiagnostics.recordErrors)
                assertEquals(0, answerer.recordStarts.get())
                assertEquals(0, answerer.trackStarts.get())

                // Attempting activation without RECORD_AUDIO permission must be refused without starting hardware.
                try {
                    transport.activateAudio(GptLiveAudioActivation(userInitiated = true, protocolReady = true))
                    fail("Audio activation without RECORD_AUDIO permission must fail")
                } catch (_: SecurityException) {
                    // Expected permission denial.
                }
                assertEquals(0, transport.audioDiagnostics.recordStarts)
                assertEquals(0, transport.audioDiagnostics.trackStarts)
            } finally {
                transport.close("dual_peer_done")
                withTimeout(10_000L) { transport.awaitClosed() }
                answerer.closeAndAwait()
            }

            assertEquals(listOf("dual_peer_done"), offererClosedReasons)
            assertEquals(GptLiveTransportState.CLOSED, transport.state)
        }
}

/**
 * Local-only WebRTC answerer peer used strictly inside offline device tests.
 * Uses zero STUN/TURN servers and keeps audio recording/playout permanently disabled.
 */
private class LocalOfflineAnswererPeer(
    private val appContext: Context,
) {
    private val executor =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "hermes-test-answerer").apply { isDaemon = true }
        }
    private val closed = AtomicBoolean(false)
    private val iceGatherComplete = CompletableDeferred<Unit>()
    private val dcOpen = CompletableDeferred<Unit>()
    private val textMessage = CompletableDeferred<String>()
    private val disposedDeferred = CompletableDeferred<Unit>()

    val recordStarts = AtomicInteger(0)
    val trackStarts = AtomicInteger(0)

    @Volatile
    var remoteChannelLabel: String? = null
        private set

    private var adm: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null

    suspend fun acceptOfferAndCreateAnswer(offerSdp: String): String {
        runOnExecutor {
            ensureLiveKitWebRtcInitialized(appContext)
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
                    .setEnableVolumeLogger(false)
                    .setAudioRecordStateCallback(
                        object : JavaAudioDeviceModule.AudioRecordStateCallback {
                            override fun onWebRtcAudioRecordStart() {
                                recordStarts.incrementAndGet()
                            }

                            override fun onWebRtcAudioRecordStop() = Unit
                        },
                    ).setAudioTrackStateCallback(
                        object : JavaAudioDeviceModule.AudioTrackStateCallback {
                            override fun onWebRtcAudioTrackStart() {
                                trackStarts.incrementAndGet()
                            }

                            override fun onWebRtcAudioTrackStop() = Unit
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

            val createdSource = createdFactory.createAudioSource(MediaConstraints())
            audioSource = createdSource
            val createdTrack = createdFactory.createAudioTrack("test-answerer-audio-0", createdSource)
            audioTrack = createdTrack
            createdTrack.setEnabled(false)

            val rtcConfig =
                PeerConnection.RTCConfiguration(emptyList()).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
                    continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
                }
            val createdPc =
                requireNotNull(
                    createdFactory.createPeerConnection(
                        rtcConfig,
                        object : PeerConnection.Observer {
                            override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit

                            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit

                            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

                            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                                if (state == PeerConnection.IceGatheringState.COMPLETE) {
                                    iceGatherComplete.complete(Unit)
                                }
                            }

                            override fun onIceCandidate(candidate: IceCandidate?) = Unit

                            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit

                            override fun onAddStream(stream: MediaStream?) = Unit

                            override fun onRemoveStream(stream: MediaStream?) = Unit

                            override fun onDataChannel(channel: DataChannel?) {
                                if (channel == null) return
                                remoteChannelLabel = channel.label()
                                channel.registerObserver(
                                    object : DataChannel.Observer {
                                        override fun onBufferedAmountChange(previousAmount: Long) = Unit

                                        override fun onStateChange() {
                                            if (runCatching { channel.state() }.getOrNull() == DataChannel.State.OPEN) {
                                                dcOpen.complete(Unit)
                                            }
                                        }

                                        override fun onMessage(buffer: DataChannel.Buffer?) {
                                            val data = buffer?.data ?: return
                                            val dup = data.duplicate()
                                            val copy = ByteArray(dup.remaining())
                                            dup.get(copy)
                                            if (!buffer.binary) {
                                                textMessage.complete(String(copy, StandardCharsets.UTF_8))
                                            }
                                        }
                                    },
                                )
                                if (runCatching { channel.state() }.getOrNull() == DataChannel.State.OPEN) {
                                    dcOpen.complete(Unit)
                                }
                                runCatching {
                                    executor.execute {
                                        if (closed.get()) {
                                            runCatching { channel.unregisterObserver() }
                                            runCatching { channel.close() }
                                            runCatching { channel.dispose() }
                                        } else {
                                            dataChannel = channel
                                        }
                                    }
                                }
                            }

                            override fun onRenegotiationNeeded() = Unit

                            override fun onAddTrack(
                                receiver: RtpReceiver?,
                                mediaStreams: Array<out MediaStream>?,
                            ) = Unit

                            override fun onTrack(transceiver: RtpTransceiver?) = Unit
                        },
                    ),
                )
            peerConnection = createdPc
            createdPc.setAudioRecording(false)
            createdPc.setAudioPlayout(false)
            createdPc.addTrack(createdTrack, listOf("test-answerer-stream-0"))
        }

        val setRemoteDone = CompletableDeferred<Unit>()
        runOnExecutor {
            requireNotNull(peerConnection).setRemoteDescription(
                simpleSdpObserver(
                    onSetSuccess = { setRemoteDone.complete(Unit) },
                    onFailure = { setRemoteDone.completeExceptionally(GptLiveWebRtcException(it)) },
                ),
                SessionDescription(SessionDescription.Type.OFFER, offerSdp),
            )
        }
        setRemoteDone.await()

        val answerCreated = CompletableDeferred<SessionDescription>()
        runOnExecutor {
            requireNotNull(peerConnection).createAnswer(
                simpleSdpObserver(
                    onCreateSuccess = { answerCreated.complete(it) },
                    onFailure = { answerCreated.completeExceptionally(GptLiveWebRtcException(it)) },
                ),
                MediaConstraints(),
            )
        }
        val answerDesc = answerCreated.await()

        val setLocalDone = CompletableDeferred<Unit>()
        runOnExecutor {
            requireNotNull(peerConnection).setLocalDescription(
                simpleSdpObserver(
                    onSetSuccess = { setLocalDone.complete(Unit) },
                    onFailure = { setLocalDone.completeExceptionally(GptLiveWebRtcException(it)) },
                ),
                answerDesc,
            )
        }
        setLocalDone.await()

        val alreadyComplete =
            runOnExecutor {
                requireNotNull(peerConnection).iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE
            }
        if (!alreadyComplete) {
            withTimeoutOrNull(2_000L) { iceGatherComplete.await() }
        }

        return runOnExecutor {
            requireNotNull(requireNotNull(peerConnection).localDescription?.description)
        }
    }

    suspend fun awaitDataChannelOpen() {
        dcOpen.await()
    }

    suspend fun awaitTextMessage(): String = textMessage.await()

    suspend fun sendText(text: String): Boolean =
        runOnExecutor {
            val dc = dataChannel ?: return@runOnExecutor false
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray(StandardCharsets.UTF_8)), false))
        }

    suspend fun sendBinary(bytes: ByteArray): Boolean =
        runOnExecutor {
            val dc = dataChannel ?: return@runOnExecutor false
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes.copyOf()), true))
        }

    suspend fun closeAndAwait() {
        if (closed.compareAndSet(false, true)) {
            executor.execute {
                try {
                    runCatching { dataChannel?.unregisterObserver() }
                    runCatching { dataChannel?.close() }
                    runCatching { dataChannel?.dispose() }
                    dataChannel = null
                    runCatching { peerConnection?.setAudioRecording(false) }
                    runCatching { peerConnection?.setAudioPlayout(false) }
                    runCatching { peerConnection?.close() }
                    runCatching { peerConnection?.dispose() }
                    peerConnection = null
                    runCatching { audioTrack?.takeIf { !it.isDisposed() }?.dispose() }
                    audioTrack = null
                    runCatching { audioSource?.dispose() }
                    audioSource = null
                    runCatching { factory?.dispose() }
                    factory = null
                    runCatching { adm?.setMicrophoneMute(true) }
                    runCatching { adm?.setSpeakerMute(true) }
                    runCatching { adm?.setAudioRecordEnabled(false) }
                    runCatching { adm?.requestStopRecording() }
                    runCatching { adm?.release() }
                    adm = null
                } finally {
                    disposedDeferred.complete(Unit)
                    executor.shutdown()
                }
            }
        }
        withTimeout(10_000L) { disposedDeferred.await() }
    }

    private suspend fun <T> runOnExecutor(block: () -> T): T {
        val result = CompletableDeferred<T>()
        executor.execute {
            try {
                result.complete(block())
            } catch (error: Throwable) {
                result.completeExceptionally(error)
            }
        }
        return result.await()
    }

    private fun simpleSdpObserver(
        onCreateSuccess: (SessionDescription) -> Unit = {},
        onSetSuccess: () -> Unit = {},
        onFailure: (String) -> Unit,
    ): SdpObserver =
        object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp == null) onFailure("Empty SDP") else onCreateSuccess(sdp)
            }

            override fun onSetSuccess() = onSetSuccess()

            override fun onCreateFailure(error: String?) = onFailure(error ?: "create failure")

            override fun onSetFailure(error: String?) = onFailure(error ?: "set failure")
        }
}
