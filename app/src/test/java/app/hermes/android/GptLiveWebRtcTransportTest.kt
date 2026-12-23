package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.atomic.AtomicReference

class GptLiveWebRtcTransportTest {
    @Test
    fun singlePeerPreservesExactCrlfInOfferAndAnswerAndKeepsAudioDisabledUntilExplicitActivation() =
        runBlocking {
            val micGranted = AtomicBoolean(false)
            val backend = FakeRtcBackend()
            val offerRaw =
                "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\n" +
                    "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" +
                    "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
            val answerRaw =
                "v=0\r\no=- 9 2 IN IP4 127.0.0.1\r\n" +
                    "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" +
                    "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
            backend.offerToReturn = offerRaw
            backend.localDescriptionAfterGather = offerRaw + "a=candidate:1 1 udp 2122260223 127.0.0.1 54321 typ host\r\n"

            val dcOpen = CompletableDeferred<Unit>()
            val transport =
                GptLiveWebRtcTransport.createForTesting(
                    backend = backend,
                    permissionChecker = GptLivePermissionChecker { micGranted.get() },
                    listener =
                        object : GptLiveWebRtcListener {
                            override fun onDataChannelStateChanged(state: GptLiveDataChannelState) {
                                if (state == GptLiveDataChannelState.OPEN) dcOpen.complete(Unit)
                            }
                        },
                )

            try {
                val createdOffer = transport.createOffer()
                assertEquals(1, backend.createdSessionCount.get())
                assertEquals(GPT_LIVE_DATA_CHANNEL_LABEL, transport.dataChannelLabel)
                assertEquals(backend.localDescriptionAfterGather, createdOffer)
                assertTrue(createdOffer.endsWith("\r\n"))
                assertEquals(GptLiveTransportState.HAVE_LOCAL_OFFER, transport.state)

                val session = requireNotNull(backend.lastSession.get())
                assertFalse(session.audioRecordingEnabled.get())
                assertFalse(session.audioPlayoutEnabled.get())
                assertFalse(session.localTrackEnabled.get())
                assertFalse(session.admRecordEnabled.get())
                assertTrue(session.admMicMuted.get())
                assertTrue(session.admSpeakerMuted.get())
                assertEquals(0, session.admStartRecordingCalls.get())

                // Apply answer on the SAME PeerConnection with exact CRLF preserved.
                transport.applyAnswer(answerRaw)
                assertEquals(1, backend.createdSessionCount.get())
                assertEquals(answerRaw, session.lastRemoteSdp.get())
                assertEquals(GptLiveTransportState.ANSWER_APPLIED, transport.state)

                // Late remote track arriving before explicit activation must stay muted & disabled.
                val remoteTrack = FakeAudioTrack("remote-audio-0")
                session.emitRemoteTrackOnSignalingThread(remoteTrack)
                session.emitDataChannelStateOnSignalingThread(GptLiveDataChannelState.OPEN)
                withTimeout(3_000L) { dcOpen.await() }

                assertFalse(transport.isAudioCaptureActive)
                assertFalse(transport.isAudioPlaybackActive)
                assertFalse(session.audioRecordingEnabled.get())
                assertFalse(session.audioPlayoutEnabled.get())
                assertFalse(remoteTrack.enabled.get())
                assertEquals(0.0, remoteTrack.volume.get(), 0.0001)

                // Activation guards: missing user start / protocolReady / permission all rejected.
                expectFailure<IllegalStateException> {
                    transport.activateAudio(GptLiveAudioActivation(userInitiated = false, protocolReady = true))
                }
                expectFailure<IllegalStateException> {
                    transport.activateAudio(GptLiveAudioActivation(userInitiated = true, protocolReady = false))
                }
                expectFailure<SecurityException> {
                    transport.activateAudio(GptLiveAudioActivation(userInitiated = true, protocolReady = true))
                }
                assertFalse(session.audioRecordingEnabled.get())
                assertFalse(session.audioPlayoutEnabled.get())
                assertEquals(0, session.admStartRecordingCalls.get())

                // Only after permission + explicit user start + protocolReady + open oai-events does audio start.
                micGranted.set(true)
                transport.activateAudio(GptLiveAudioActivation(userInitiated = true, protocolReady = true))
                assertTrue(transport.isAudioCaptureActive)
                assertTrue(transport.isAudioPlaybackActive)
                assertFalse(transport.isMicrophoneMuted)
                assertFalse(transport.isPlaybackMuted)
                assertTrue(session.audioRecordingEnabled.get())
                assertTrue(session.audioPlayoutEnabled.get())
                assertTrue(session.localTrackEnabled.get())
                assertTrue(session.admRecordEnabled.get())
                assertFalse(session.admMicMuted.get())
                assertFalse(session.admSpeakerMuted.get())
                assertEquals(1, session.admStartRecordingCalls.get())
                assertTrue(remoteTrack.enabled.get())
                assertEquals(1.0, remoteTrack.volume.get(), 0.0001)

                // True mute stops capture at track, PC, and ADM layers.
                transport.setMicrophoneMuted(true)
                assertTrue(transport.isMicrophoneMuted)
                assertFalse(transport.isAudioCaptureActive)
                assertFalse(session.localTrackEnabled.get())
                assertFalse(session.audioRecordingEnabled.get())
                assertFalse(session.admRecordEnabled.get())
                assertTrue(session.admMicMuted.get())
                assertTrue(session.admStopRecordingCalls.get() >= 1)

                // Revoking permission mid-call blocks unmute and never auto-resumes when re-granted.
                micGranted.set(false)
                expectFailure<SecurityException> {
                    transport.setMicrophoneMuted(false)
                }
                assertTrue(transport.isMicrophoneMuted)
                assertFalse(transport.isAudioCaptureActive)
                assertFalse(session.audioRecordingEnabled.get())

                // Re-granting permission does NOT auto-resume capture until explicitly unmuted.
                micGranted.set(true)
                delay(40L)
                assertTrue(transport.isMicrophoneMuted)
                assertFalse(transport.isAudioCaptureActive)
                assertFalse(session.audioRecordingEnabled.get())

                // Explicit stopAudio clears activation so casual unmute is refused.
                transport.stopAudio()
                assertFalse(transport.isAudioCaptureActive)
                assertFalse(transport.isAudioPlaybackActive)
                expectFailure<IllegalStateException> {
                    transport.setMicrophoneMuted(false)
                }
            } finally {
                transport.close("done")
                transport.awaitClosed()
                backend.shutdown()
            }
        }

    @Test
    fun iceGatherWaitIsBoundedWhenCompleteEventNeverArrives() =
        runBlocking {
            val backend = FakeRtcBackend(completeIceGathering = false)
            val transport =
                GptLiveWebRtcTransport.createForTesting(
                    backend = backend,
                    permissionChecker = GptLivePermissionChecker { false },
                    config = GptLiveWebRtcConfig(iceGatherTimeoutMs = 80L),
                )
            try {
                val startMs = System.currentTimeMillis()
                val sdp = transport.createOffer()
                val elapsedMs = System.currentTimeMillis() - startMs
                assertTrue(sdp.startsWith("v=0\r\n"))
                assertTrue("ICE gather wait should be bounded, took ${elapsedMs}ms", elapsedMs < 2_000L)
            } finally {
                transport.close()
                transport.awaitClosed()
                backend.shutdown()
            }
        }

    @Test
    fun invalidAnswerDoesNotActivateAudioAndKeepsTransportCleanlyClosable() =
        runBlocking {
            val backend = FakeRtcBackend(failRemoteDescription = true)
            val transport =
                GptLiveWebRtcTransport.createForTesting(
                    backend = backend,
                    permissionChecker = GptLivePermissionChecker { true },
                )
            try {
                transport.createOffer()
                val session = requireNotNull(backend.lastSession.get())

                expectFailure<GptLiveWebRtcException> {
                    transport.applyAnswer("corrupted-answer\r\n")
                }
                assertEquals(GptLiveTransportState.HAVE_LOCAL_OFFER, transport.state)
                assertFalse(transport.isAudioCaptureActive)
                assertFalse(transport.isAudioPlaybackActive)
                assertEquals(0, session.admStartRecordingCalls.get())

                session.emitDataChannelStateOnSignalingThread(GptLiveDataChannelState.OPEN)
                delay(40L)
                expectFailure<IllegalStateException> {
                    transport.activateAudio(GptLiveAudioActivation(userInitiated = true, protocolReady = true))
                }
                assertEquals(0, session.admStartRecordingCalls.get())
            } finally {
                transport.close()
                transport.awaitClosed()
                backend.shutdown()
            }
        }

    @Test
    fun observerDrivenCloseNeverDisposesOnSignalingThreadCopiesByteBufferAndDisposesInOrder() =
        runBlocking {
            val backend = FakeRtcBackend()
            val receivedTexts = CopyOnWriteArrayList<String>()
            val closedReasons = CopyOnWriteArrayList<String>()
            val connectionEvents = CopyOnWriteArrayList<GptLiveConnectionState>()
            val dcOpen = CompletableDeferred<Unit>()
            val firstMessageReceived = CompletableDeferred<Unit>()
            lateinit var transport: GptLiveWebRtcTransport

            transport =
                GptLiveWebRtcTransport.createForTesting(
                    backend = backend,
                    permissionChecker = GptLivePermissionChecker { false },
                    listener =
                        object : GptLiveWebRtcListener {
                            override fun onConnectionStateChanged(state: GptLiveConnectionState) {
                                connectionEvents.add(state)
                            }

                            override fun onDataChannelStateChanged(state: GptLiveDataChannelState) {
                                if (state == GptLiveDataChannelState.OPEN) dcOpen.complete(Unit)
                            }

                            override fun onDataChannelMessage(message: GptLiveDataMessage) {
                                receivedTexts.add(message.decodeUtf8())
                                firstMessageReceived.complete(Unit)
                                // Calling close from inside a callback must never deadlock or dispose on signaling thread.
                                transport.close("callback_close")
                            }

                            override fun onClosed(reason: String) {
                                closedReasons.add(reason)
                            }
                        },
                )

            try {
                transport.createOffer()
                transport.applyAnswer("v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n")
                val session = requireNotNull(backend.lastSession.get())

                // Duplicate connection states are deduplicated.
                session.emitConnectionStateOnSignalingThread(GptLiveConnectionState.CONNECTED)
                session.emitConnectionStateOnSignalingThread(GptLiveConnectionState.CONNECTED)
                session.emitDataChannelStateOnSignalingThread(GptLiveDataChannelState.OPEN)
                withTimeout(3_000L) { dcOpen.await() }

                assertTrue(transport.sendText("""{"type":"ping"}"""))

                // Emit message using a native-like mutable ByteBuffer and immediately wipe it after callback returns.
                val expected = """{"type":"session.started","session":{"id":"s1"}}"""
                session.emitMessageAndWipeBufferOnSignalingThread(expected)

                withTimeout(3_000L) {
                    firstMessageReceived.await()
                    transport.awaitClosed()
                }

                // Duplicate close calls and late observer failures must not emit duplicate onClosed or double-dispose.
                transport.close("duplicate")
                session.emitConnectionStateOnSignalingThread(GptLiveConnectionState.FAILED)
                assertFalse(transport.sendText("""{"type":"after-close"}"""))

                assertEquals(listOf(expected), receivedTexts)
                assertEquals(listOf("callback_close"), closedReasons)
                assertEquals(listOf(GptLiveConnectionState.CONNECTED), connectionEvents)
                assertFalse("pc.dispose must never run on signaling thread", session.disposedOnSignalingThread.get())
                assertEquals(
                    listOf(
                        "dc.unregisterObserver",
                        "dc.close",
                        "dc.dispose",
                        "pc.close",
                        "pc.dispose",
                        "track.dispose",
                        "source.dispose",
                        "factory.dispose",
                        "adm.release",
                    ),
                    session.disposeOrder,
                )
            } finally {
                transport.close()
                transport.awaitClosed()
                backend.shutdown()
            }
        }

    @Test
    fun cancellationDuringOfferClosesAndRecyclesAllResources() =
        runBlocking {
            val backend = FakeRtcBackend(holdCreateOffer = true)
            val closedReasons = CopyOnWriteArrayList<String>()
            val transport =
                GptLiveWebRtcTransport.createForTesting(
                    backend = backend,
                    permissionChecker = GptLivePermissionChecker { false },
                    listener =
                        object : GptLiveWebRtcListener {
                            override fun onClosed(reason: String) {
                                closedReasons.add(reason)
                            }
                        },
                )
            val offerCancelled = AtomicBoolean(false)
            try {
                val job =
                    launch {
                        try {
                            transport.createOffer()
                        } catch (cancelled: CancellationException) {
                            offerCancelled.set(true)
                            throw cancelled
                        }
                    }
                withTimeout(3_000L) {
                    backend.createOfferInvoked.await()
                }
                job.cancel()
                job.join()
                withTimeout(3_000L) {
                    transport.awaitClosed()
                }
                assertTrue(offerCancelled.get())
                assertEquals(GptLiveTransportState.CLOSED, transport.state)
                assertEquals(listOf("cancelled"), closedReasons)
                val session = requireNotNull(backend.lastSession.get())
                assertTrue(session.disposeOrder.contains("pc.dispose"))
                assertTrue(session.disposeOrder.contains("adm.release"))
            } finally {
                transport.close()
                transport.awaitClosed()
                backend.shutdown()
            }
        }

    @Test
    fun remoteDataChannelCloseDeliversPrecedingMessageBeforeClosedEvent() =
        runBlocking {
            val backend = FakeRtcBackend()
            val eventLog = CopyOnWriteArrayList<String>()
            val dcOpen = CompletableDeferred<Unit>()
            val transport =
                GptLiveWebRtcTransport.createForTesting(
                    backend = backend,
                    permissionChecker = GptLivePermissionChecker { false },
                    listener =
                        object : GptLiveWebRtcListener {
                            override fun onDataChannelStateChanged(state: GptLiveDataChannelState) {
                                eventLog.add("dc:$state")
                                if (state == GptLiveDataChannelState.OPEN) dcOpen.complete(Unit)
                            }

                            override fun onDataChannelMessage(message: GptLiveDataMessage) {
                                eventLog.add("msg:${message.decodeUtf8()}")
                            }

                            override fun onClosed(reason: String) {
                                eventLog.add("closed:$reason")
                            }
                        },
                )
            try {
                transport.createOffer()
                transport.applyAnswer("v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n")
                val session = requireNotNull(backend.lastSession.get())
                session.emitDataChannelStateOnSignalingThread(GptLiveDataChannelState.OPEN)
                withTimeout(3_000L) { dcOpen.await() }

                session.emitMessageAndWipeBufferOnSignalingThread("""{"type":"session.closed"}""")
                session.emitDataChannelStateOnSignalingThread(GptLiveDataChannelState.CLOSED)

                withTimeout(3_000L) { transport.awaitClosed() }
                assertEquals(
                    listOf(
                        "dc:OPEN",
                        """msg:{"type":"session.closed"}""",
                        "dc:CLOSED",
                        "closed:data_channel_closed",
                    ),
                    eventLog,
                )
            } finally {
                transport.close()
                transport.awaitClosed()
                backend.shutdown()
            }
        }

    private suspend inline fun <reified T : Throwable> expectFailure(crossinline block: suspend () -> Unit) {
        try {
            block()
            fail("Expected ${T::class.java.simpleName} to be thrown")
        } catch (error: Throwable) {
            if (error !is T) {
                throw AssertionError("Expected ${T::class.java.simpleName}, got ${error::class.java.name}: ${error.message}", error)
            }
        }
    }

    private class FakeAudioTrack(
        override val id: String,
    ) : GptLiveRtcAudioTrackHandle {
        val enabled = AtomicBoolean(true)
        val volume = AtomicReference(1.0)
        private val disposed = AtomicBoolean(false)

        override fun setEnabled(enabled: Boolean) {
            this.enabled.set(enabled)
        }

        override fun setVolume(volume: Double) {
            this.volume.set(volume)
        }

        override fun isDisposed(): Boolean = disposed.get()

        override fun dispose() {
            disposed.set(true)
        }
    }

    private class FakeRtcBackend(
        private val completeIceGathering: Boolean = true,
        private val failRemoteDescription: Boolean = false,
        private val holdCreateOffer: Boolean = false,
    ) : GptLiveRtcBackend {
        val signalingThread =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "fake-webrtc-signaling").apply { isDaemon = true }
            }
        val createdSessionCount = AtomicInteger(0)
        val lastSession = AtomicReference<FakeSessionHandles?>(null)
        val createOfferInvoked = CompletableDeferred<Unit>()
        var offerToReturn: String =
            "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" +
                "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        var localDescriptionAfterGather: String = offerToReturn

        override fun createSession(
            config: GptLiveWebRtcConfig,
            eventSink: GptLiveRtcEventSink,
        ): GptLiveRtcSessionHandles {
            createdSessionCount.incrementAndGet()
            val handles =
                FakeSessionHandles(
                    backend = this,
                    config = config,
                    eventSink = eventSink,
                    completeIceGathering = completeIceGathering,
                    failRemoteDescription = failRemoteDescription,
                    holdCreateOffer = holdCreateOffer,
                )
            lastSession.set(handles)
            return handles
        }

        fun shutdown() {
            signalingThread.shutdownNow()
        }
    }

    private class FakeSessionHandles(
        private val backend: FakeRtcBackend,
        config: GptLiveWebRtcConfig,
        private val eventSink: GptLiveRtcEventSink,
        private val completeIceGathering: Boolean,
        private val failRemoteDescription: Boolean,
        private val holdCreateOffer: Boolean,
    ) : GptLiveRtcSessionHandles {
        val audioRecordingEnabled = AtomicBoolean(false)
        val audioPlayoutEnabled = AtomicBoolean(false)
        val localTrackEnabled = AtomicBoolean(false)
        val admRecordEnabled = AtomicBoolean(false)
        val admMicMuted = AtomicBoolean(true)
        val admSpeakerMuted = AtomicBoolean(true)
        val admStartRecordingCalls = AtomicInteger(0)
        val admStopRecordingCalls = AtomicInteger(0)
        val lastRemoteSdp = AtomicReference<String?>(null)
        val disposedOnSignalingThread = AtomicBoolean(false)
        val disposeOrder = CopyOnWriteArrayList<String>()
        val sentPayloads = CopyOnWriteArrayList<ByteArray>()

        private val dcState = AtomicReference(GptLiveDataChannelState.CONNECTING)
        private val iceComplete = AtomicBoolean(false)
        private val localSdp = AtomicReference<String?>(null)

        override val dataChannel: GptLiveRtcDataChannelHandle =
            object : GptLiveRtcDataChannelHandle {
                override val label: String = config.dataChannelLabel

                override fun state(): GptLiveDataChannelState = dcState.get()

                override fun bufferedAmount(): Long = 0L

                override fun send(
                    bytes: ByteArray,
                    binary: Boolean,
                ): Boolean {
                    sentPayloads.add(bytes.copyOf())
                    return true
                }

                override fun unregisterObserver() {
                    recordDisposeStep("dc.unregisterObserver")
                }

                override fun close() {
                    dcState.set(GptLiveDataChannelState.CLOSED)
                    recordDisposeStep("dc.close")
                }

                override fun dispose() {
                    recordDisposeStep("dc.dispose")
                }
            }

        override fun createOffer(callback: GptLiveSdpCallback) {
            backend.signalingThread.execute {
                backend.createOfferInvoked.complete(Unit)
                if (!holdCreateOffer) {
                    callback.onCreateSuccess(backend.offerToReturn)
                }
            }
        }

        override fun setLocalDescription(
            sdp: String,
            callback: GptLiveSdpCallback,
        ) {
            backend.signalingThread.execute {
                localSdp.set(backend.localDescriptionAfterGather)
                callback.onSetSuccess()
                if (completeIceGathering) {
                    iceComplete.set(true)
                    eventSink.onIceGatheringComplete()
                }
            }
        }

        override fun setRemoteDescription(
            sdp: String,
            callback: GptLiveSdpCallback,
        ) {
            lastRemoteSdp.set(sdp)
            backend.signalingThread.execute {
                if (failRemoteDescription) {
                    callback.onFailure("invalid remote SDP")
                } else {
                    callback.onSetSuccess()
                }
            }
        }

        override fun localDescriptionSdp(): String? = localSdp.get()

        override fun iceGatheringComplete(): Boolean = iceComplete.get()

        override fun setAudioRecording(enabled: Boolean) {
            audioRecordingEnabled.set(enabled)
        }

        override fun setAudioPlayout(enabled: Boolean) {
            audioPlayoutEnabled.set(enabled)
        }

        override fun setLocalTrackEnabled(enabled: Boolean) {
            localTrackEnabled.set(enabled)
        }

        override fun setAdmAudioRecordEnabled(enabled: Boolean) {
            admRecordEnabled.set(enabled)
        }

        override fun setAdmMicrophoneMute(muted: Boolean) {
            admMicMuted.set(muted)
        }

        override fun setAdmSpeakerMute(muted: Boolean) {
            admSpeakerMuted.set(muted)
        }

        override fun requestAdmStartRecording(): Boolean {
            admStartRecordingCalls.incrementAndGet()
            return true
        }

        override fun requestAdmStopRecording() {
            admStopRecordingCalls.incrementAndGet()
        }

        override fun muteMicrophoneVolatileOnly() {
            admMicMuted.set(true)
        }

        override fun muteSpeakerVolatileOnly() {
            admSpeakerMuted.set(true)
        }

        override fun closePeerConnection() {
            recordDisposeStep("pc.close")
        }

        override fun disposePeerConnection() {
            recordDisposeStep("pc.dispose")
        }

        override fun disposeLocalAudioTrack() {
            recordDisposeStep("track.dispose")
        }

        override fun disposeAudioSource() {
            recordDisposeStep("source.dispose")
        }

        override fun disposePeerConnectionFactory() {
            recordDisposeStep("factory.dispose")
        }

        override fun releaseAudioDeviceModule() {
            recordDisposeStep("adm.release")
        }

        fun emitConnectionStateOnSignalingThread(state: GptLiveConnectionState) {
            backend.signalingThread.execute {
                eventSink.onConnectionStateChanged(state)
            }
        }

        fun emitDataChannelStateOnSignalingThread(state: GptLiveDataChannelState) {
            backend.signalingThread.execute {
                dcState.set(state)
                eventSink.onDataChannelStateChanged(state)
            }
        }

        fun emitRemoteTrackOnSignalingThread(track: FakeAudioTrack) {
            backend.signalingThread.execute {
                eventSink.onRemoteAudioTrack(track)
            }
        }

        fun emitMessageAndWipeBufferOnSignalingThread(text: String) {
            backend.signalingThread.execute {
                val raw = text.toByteArray(StandardCharsets.UTF_8)
                val nativeLikeBuffer = ByteBuffer.allocateDirect(raw.size)
                nativeLikeBuffer.put(raw)
                nativeLikeBuffer.flip()
                val copy = ByteArray(nativeLikeBuffer.remaining())
                nativeLikeBuffer.duplicate().get(copy)
                eventSink.onDataChannelMessage(copy, binary = false)
                // Immediately overwrite the simulated native ByteBuffer after onMessage returns.
                nativeLikeBuffer.clear()
                while (nativeLikeBuffer.hasRemaining()) {
                    nativeLikeBuffer.put(0)
                }
                assertArrayEquals(raw, copy)
            }
        }

        private fun recordDisposeStep(step: String) {
            if (Thread.currentThread().name == "fake-webrtc-signaling") {
                disposedOnSignalingThread.set(true)
            }
            disposeOrder.add(step)
        }
    }
}
