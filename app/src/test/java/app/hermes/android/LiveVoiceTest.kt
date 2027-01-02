package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class LiveVoiceTest {
    private suspend fun withVoiceServer(block: suspend (MockWebServer, LiveVoiceClient) -> Unit) {
        val http = OkHttpClient.Builder().build()
        MockWebServer().use { server ->
            server.start()
            val client = LiveVoiceClient(server.url("/"), http)
            try {
                block(server, client)
            } finally {
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun liveVoiceClientCoversConfigStatusSessionReleaseGeminiModelsElevenLabsAndLeases() =
        runTest {
            withVoiceServer { server, client ->
                // 1. GET /api/audio/voice-config
                server.enqueue(
                    MockResponse().setBody(
                        """{
                          "voice_chat_mode": "gemini-live",
                          "stt_provider": "openai",
                          "tts_provider": "elevenlabs",
                          "tts_voice": "alloy",
                          "elevenlabs_voice_id": "v-rachel",
                          "gemini_live_model": "gemini-2.5-flash-native-audio",
                          "stt_streaming": true,
                          "tts_streaming": true,
                          "barge_in": true,
                          "wake_word_enabled": true,
                          "available_stt_providers": ["local","groq","openai","mistral","elevenlabs","deepinfra","xai","gemini"],
                          "available_tts_providers": [
                            "edge","elevenlabs","openai","xai","minimax","mistral","gemini","deepinfra","neutts","kittentts","piper"
                          ]
                        }""",
                    ),
                )
                // 2. GET /api/audio/voice-live/status (exact live v1.0.8 payload shape)
                server.enqueue(
                    MockResponse().setBody(
                        """{
                          "ok": true,
                          "selected": "auto",
                          "mode": "gemini-live",
                          "available": true,
                          "model": "gemini-2.5-flash-native-audio",
                          "voice": "Puck",
                          "greeting": true,
                          "engines": {
                            "gpt-live": {"available": false, "reason": "no OpenAI key"},
                            "grok-live": {"available": false, "reason": "no xAI key"},
                            "gemini-live": {"available": true, "model": "gemini-2.5-flash-native-audio"},
                            "elevenlabs-live": {"available": false, "reason": "opt-in"}
                          }
                        }""",
                    ),
                )
                // 3. GET /api/audio/voice-live/gemini/models
                server.enqueue(
                    MockResponse().setBody(
                        """{
                          "models": [{
                            "id": "gemini-2.5-flash-native-audio",
                            "display_name": "Gemini 2.5 Flash Live",
                            "native_audio": true,
                            "recommended": true
                          }]
                        }""",
                    ),
                )
                // 4. GET /api/audio/elevenlabs/voices
                server.enqueue(
                    MockResponse().setBody(
                        """{"voices":[{"voice_id":"v-rachel","name":"Rachel","category":"premade","labels":{"accent":"american"}}]}""",
                    ),
                )
                // 5. POST /api/audio/voice-live/session (live v1.0.8 returns engine + release_id + token/client_secret + greeting)
                server.enqueue(
                    MockResponse().setBody(
                        """{
                          "ok": true,
                          "engine": "gemini-live",
                          "release_id": "rel-99",
                          "ws_url": "wss://voice.example.com/live/99",
                          "token": "ephemeral-top-secret-token",
                          "model": "gemini-2.5-flash-native-audio",
                          "greeting": "你好，我是 Hermes",
                          "expires_at": 1900000000000
                        }""",
                    ),
                )
                // 6. POST /api/audio/voice-live/release (live v1.0.8 expects {engine, release_id}, returns {ok, outcome})
                server.enqueue(MockResponse().setBody("""{"ok":true,"outcome":"released","usage":null}"""))
                // 7. POST /api/audio/tts-lease & stt-lease (live v1.0.8 expects {lease, active})
                server.enqueue(MockResponse().setBody("""{"ok":true,"lease":"android:conversation","active":true,"action":"warmed"}"""))
                server.enqueue(MockResponse().setBody("""{"ok":true,"lease":"android:voice-input","active":true,"action":"warmed"}"""))

                val cfg = client.getVoiceConfig(profile = "rose")
                assertEquals(LiveVoiceChatMode.GEMINI_LIVE, cfg.voiceChatMode)
                assertEquals("openai", cfg.sttProvider)
                assertEquals("elevenlabs", cfg.ttsProvider)
                assertEquals("v-rachel", cfg.elevenLabsVoiceId)
                assertTrue(cfg.sttStreamingSupported)
                assertTrue(cfg.bargeInSupported)
                assertEquals(8, cfg.availableSttProviders.size)
                assertEquals(11, cfg.availableTtsProviders.size)
                assertEquals("/api/audio/voice-config?profile=rose", server.takeRequest().path)

                val status = client.getLiveStatus(profile = "rose")
                assertTrue(status.available)
                assertEquals(LiveVoiceChatMode.AUTO, status.configuredMode)
                assertEquals(LiveVoiceChatMode.GEMINI_LIVE, status.resolvedEngine)
                assertEquals(6, status.supportedModes.size)
                assertEquals(4, status.engineStatuses.size)
                assertTrue(status.engineStatuses[LiveVoiceChatMode.GEMINI_LIVE]?.available == true)
                assertFalse(status.engineStatuses[LiveVoiceChatMode.GPT_LIVE]?.available == true)
                assertEquals("/api/audio/voice-live/status?profile=rose", server.takeRequest().path)

                val geminiModels = client.listGeminiLiveModels(profile = "rose")
                assertEquals(1, geminiModels.size)
                assertTrue(geminiModels.single().recommended)
                assertEquals("/api/audio/voice-live/gemini/models?profile=rose", server.takeRequest().path)

                val voices = client.listElevenLabsVoices(profile = "rose")
                assertEquals("Rachel", voices.single().name)
                assertEquals("american", voices.single().accent)
                assertEquals("/api/audio/elevenlabs/voices?profile=rose", server.takeRequest().path)

                val grant =
                    client.createLiveSession(
                        LiveVoiceSessionRequest(
                            mode = LiveVoiceChatMode.GEMINI_LIVE,
                            chatSessionId = "chat-1",
                            model = "gemini-2.5-flash-native-audio",
                            elevenLabsVoiceId = "v-rachel",
                            bargeIn = true,
                        ),
                        profile = "rose",
                    )
                assertEquals("rel-99", grant.liveSessionId)
                assertEquals("rel-99", grant.releaseId)
                assertEquals("你好，我是 Hermes", grant.greeting)
                assertEquals("ephemeral-top-secret-token", grant.ephemeralToken)
                // Secret must never appear in toString()
                assertFalse(grant.toString().contains("ephemeral-top-secret-token"))
                val sessionReq = server.takeRequest()
                assertEquals("POST", sessionReq.method)
                val body = JSONObject(sessionReq.body.readUtf8())
                assertEquals("gemini-live", body.getString("engine"))
                assertEquals("gemini-live", body.getString("mode"))
                assertEquals("chat-1", body.getString("session_id"))

                assertTrue(client.releaseLiveSession("rel-99", profile = "rose", engine = LiveVoiceChatMode.GEMINI_LIVE))
                val releaseReq = server.takeRequest()
                assertEquals("/api/audio/voice-live/release?profile=rose", releaseReq.path)
                val releaseBody = JSONObject(releaseReq.body.readUtf8())
                assertEquals("gemini-live", releaseBody.getString("engine"))
                assertEquals("rel-99", releaseBody.getString("release_id"))

                val ttsLease =
                    client.requestTtsLease(
                        provider = "elevenlabs",
                        profile = "rose",
                        lease = "android:conversation",
                        active = true,
                    )
                assertEquals("android:conversation", ttsLease.leaseId)
                assertTrue(ttsLease.active)
                assertEquals("warmed", ttsLease.action)
                val ttsReq = server.takeRequest()
                val ttsBody = JSONObject(ttsReq.body.readUtf8())
                assertEquals("android:conversation", ttsBody.getString("lease"))
                assertTrue(ttsBody.getBoolean("active"))

                val sttLease = client.requestSttLease(provider = "openai", profile = "rose", lease = "android:voice-input", active = true)
                assertEquals("android:voice-input", sttLease.leaseId)
                assertTrue(sttLease.active)
                val sttReq = server.takeRequest()
                val sttBody = JSONObject(sttReq.body.readUtf8())
                assertEquals("android:voice-input", sttBody.getString("lease"))
                assertTrue(sttBody.getBoolean("active"))
            }
        }

    @Test
    fun liveVoiceStatusFailsSoftOn404ForOlderServers() =
        runTest {
            withVoiceServer { server, client ->
                server.enqueue(MockResponse().setResponseCode(404))
                val status = client.getLiveStatus()
                assertFalse(status.available)
                assertNotNull(status.reason)
            }
        }

    @Test
    fun liveVoiceGptWebRtcSessionAndUnknownReleaseMatchLiveV108() =
        runTest {
            withVoiceServer { server, client ->
                // Exact live v1.0.8 GPT-Live response shape: nested session.id + transport.sdp
                server.enqueue(
                    MockResponse().setBody(
                        """{
                          "ok": true,
                          "engine": "gpt-live",
                          "greeting": "Hi!",
                          "session": {"id": "sess-webrtc-1"},
                          "transport": {"type": "webrtc", "sdp": "v=0\r\nm=audio 9 RTP/SAVPF 111\r\n"}
                        }""",
                    ),
                )
                // Live v1.0.8 release returns {ok: true, outcome: "unknown", usage: null} for unowned/noop release_id
                server.enqueue(MockResponse().setBody("""{"ok":true,"outcome":"unknown","usage":null}"""))

                // AUTO mode must resolve to concrete engine "gpt-live" (never sending "auto" as engine)
                val grant =
                    client.createLiveSession(
                        LiveVoiceSessionRequest(
                            mode = LiveVoiceChatMode.AUTO,
                            sdpOffer = "v=0\r\n",
                        ),
                    )
                assertEquals("sess-webrtc-1", grant.liveSessionId)
                assertEquals(LiveVoiceChatMode.GPT_LIVE, grant.resolvedEngine)
                assertTrue(grant.sdpAnswer?.startsWith("v=0") == true)
                val reqBody = JSONObject(server.takeRequest().body.readUtf8())
                assertEquals("gpt-live", reqBody.getString("engine"))
                assertEquals("v=0\r\n", reqBody.getString("sdp"))

                assertFalse(client.releaseLiveSession("sess-webrtc-1"))
                val relBody = JSONObject(server.takeRequest().body.readUtf8())
                assertEquals("gpt-live", relBody.getString("engine"))
                assertEquals("sess-webrtc-1", relBody.getString("release_id"))
            }
        }

    @Test
    fun liveVoiceSessionControllerHandlesBargeInCaptionsMuteAndTeardown() {
        var stoppedPlayback = 0
        val bargeInIds = mutableListOf<String>()
        var clock = 10_000L
        val controller =
            LiveVoiceSessionController(
                clock = {
                    clock += 100L
                    clock
                },
                onStopPlayback = { stoppedPlayback++ },
                onSendBargeInSignal = { bargeInIds.add(it) },
            )
        controller.beginConnecting()
        assertEquals(LiveVoiceCallPhase.CONNECTING, controller.phase)

        val grant =
            LiveVoiceSessionGrant(
                liveSessionId = "live-42",
                mode = LiveVoiceChatMode.GPT_LIVE,
                resolvedEngine = LiveVoiceChatMode.GPT_LIVE,
                bargeInEnabled = true,
            )
        controller.onSessionEstablished(grant)
        assertEquals(LiveVoiceCallPhase.LISTENING, controller.phase)

        controller.onUserSpeechPartial("明天天气")
        controller.onUserSpeechFinal("明天天气怎么样？")
        assertEquals(LiveVoiceCallPhase.THINKING, controller.phase)
        assertEquals(2, controller.captions.size) // system connect + user final

        controller.onAssistantSpeechChunk("明天北京晴转多云，气温…", isFinal = false)
        assertEquals(LiveVoiceCallPhase.SPEAKING, controller.phase)

        // User speaks over assistant -> automatic barge-in enters visible INTERRUPTED_BARGE_IN phase!
        controller.onUserSpeechPartial("等等，我要问的是上海")
        assertEquals(1, controller.bargeInCount)
        assertEquals(1, stoppedPlayback)
        assertEquals(listOf("live-42"), bargeInIds)
        assertEquals(LiveVoiceCallPhase.INTERRUPTED_BARGE_IN, controller.phase)
        controller.resumeListeningAfterBargeIn()
        assertEquals(LiveVoiceCallPhase.LISTENING, controller.phase)
        val assistantCaption = controller.captions.first { it.speaker == LiveCaptionSpeaker.ASSISTANT }
        assertTrue(assistantCaption.interrupted)
        assertTrue(assistantCaption.isFinal)

        // Mute / unmute & teardown
        controller.setMuted(true)
        assertEquals(LiveVoiceCallPhase.MUTED, controller.phase)
        controller.setMuted(false)
        assertEquals(LiveVoiceCallPhase.LISTENING, controller.phase)
        controller.endSession("用户挂断")
        assertEquals(LiveVoiceCallPhase.ENDED, controller.phase)
        assertEquals(2, stoppedPlayback)
    }

    @Test
    fun androidTtsSettingsIntentTargetsOfficialSystemAction() {
        val spec = androidTtsSettingsLaunchSpec()
        assertEquals("com.android.settings.TTS_SETTINGS", spec.primaryAction)
        assertEquals(ACTION_ANDROID_TTS_SETTINGS, spec.primaryAction)
        assertTrue(spec.fallbackActions.isNotEmpty())
        assertNotNull(buildAndroidTtsSettingsIntent())
    }

    @Test
    fun updateVoiceConfigSendsLiveV108ConfigUpdatePatch() =
        runTest {
            withVoiceServer { server, client ->
                server.enqueue(MockResponse().setBody("""{"ok":true}"""))
                val ok =
                    client.updateVoiceConfig(
                        mode = LiveVoiceChatMode.GEMINI_LIVE,
                        sttProvider = "openai",
                        ttsProvider = "elevenlabs",
                        geminiModel = "gemini-2.5-flash-native-audio",
                        elevenLabsVoiceId = "v-rachel",
                        profile = "rose",
                    )
                assertTrue(ok)
                val req = server.takeRequest()
                assertEquals("PUT", req.method)
                assertEquals("/api/config?profile=rose", req.path)
                val body = JSONObject(req.body.readUtf8())
                assertEquals("rose", body.getString("profile"))
                val cfg = body.getJSONObject("config")
                assertEquals("gemini-live", cfg.getJSONObject("voice").getString("voice_chat_mode"))
                assertEquals(
                    "gemini-2.5-flash-native-audio",
                    cfg.getJSONObject("voice").getJSONObject("gemini_live").getString("model"),
                )
                assertEquals("openai", cfg.getJSONObject("stt").getString("provider"))
                assertEquals("elevenlabs", cfg.getJSONObject("tts").getString("provider"))
                assertEquals("v-rachel", cfg.getJSONObject("tts").getJSONObject("elevenlabs").getString("voice_id"))
            }
        }

    @Test
    fun liveVoiceProtocolHelpersValidateUrlsEncodeAndParseAllEngineFrames() {
        assertTrue(isAllowedLiveVoiceTransportUrl("wss://api.x.ai/v1/realtime?model=grok-voice-latest"))
        assertTrue(isAllowedLiveVoiceTransportUrl("ws://127.0.0.1:8642/api/audio/live"))
        assertFalse(isAllowedLiveVoiceTransportUrl("ws://public.example.com/live"))
        assertFalse(isAllowedLiveVoiceTransportUrl("wss://user:pass@api.x.ai/v1/realtime"))

        val pcm = byteArrayOf(0x00, 0x10, 0x00, 0x10, 0x00, 0x10, 0x00, 0x10)
        assertTrue(computePcm16Rms(pcm) > 1000.0)
        assertEquals(0.0, computePcm16Rms(ByteArray(8)), 0.01)

        val grokFrame = JSONObject(encodeLiveVoiceAudioFrame(LiveVoiceChatMode.GROK_LIVE, pcm))
        assertEquals("input_audio_buffer.append", grokFrame.getString("type"))
        assertTrue(grokFrame.getString("audio").isNotEmpty())
        assertEquals(LIVE_INPUT_RATE, liveVoiceInputSampleRate(LiveVoiceChatMode.GROK_LIVE))

        val geminiFrame = JSONObject(encodeLiveVoiceAudioFrame(LiveVoiceChatMode.GEMINI_LIVE, pcm))
        assertTrue(geminiFrame.has("realtimeInput"))
        assertEquals(LIVE_INPUT_RATE, liveVoiceInputSampleRate(LiveVoiceChatMode.GEMINI_LIVE))

        // Live v1.0.8 ElevenLabs Realtime speaks OpenAI Realtime GA wire protocol at 24 kHz
        val elevenFrame = JSONObject(encodeLiveVoiceAudioFrame(LiveVoiceChatMode.ELEVENLABS_LIVE, pcm))
        assertEquals("input_audio_buffer.append", elevenFrame.getString("type"))
        assertTrue(elevenFrame.getString("audio").isNotEmpty())
        assertEquals(DEFAULT_LIVE_OUTPUT_RATE, liveVoiceInputSampleRate(LiveVoiceChatMode.ELEVENLABS_LIVE))

        assertEquals("response.cancel", JSONObject(encodeLiveVoiceBargeInFrame(LiveVoiceChatMode.GROK_LIVE)).getString("type"))
        assertEquals("response.cancel", JSONObject(encodeLiveVoiceBargeInFrame(LiveVoiceChatMode.ELEVENLABS_LIVE)).getString("type"))
        assertTrue(JSONObject(encodeLiveVoiceBargeInFrame(LiveVoiceChatMode.CHAINED)).getBoolean("stop"))

        // Verify per-engine upstream v1.0.8 WebSocket auth requests
        val geminiWsBase =
            "wss://generativelanguage.googleapis.com/ws/" +
                "google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContentConstrained"
        val geminiReq =
            buildDirectLiveWebSocketRequest(
                LiveVoiceSessionGrant(
                    liveSessionId = "gem-1",
                    mode = LiveVoiceChatMode.GEMINI_LIVE,
                    resolvedEngine = LiveVoiceChatMode.GEMINI_LIVE,
                    transportUrl = geminiWsBase,
                    ephemeralToken = "gem+tok/1",
                ),
            )
        assertTrue(geminiReq.url.toString().contains("?access_token=gem%2Btok%2F1"))
        assertNull(geminiReq.header("Authorization"))

        val elevenReq =
            buildDirectLiveWebSocketRequest(
                LiveVoiceSessionGrant(
                    liveSessionId = "el-1",
                    mode = LiveVoiceChatMode.ELEVENLABS_LIVE,
                    resolvedEngine = LiveVoiceChatMode.ELEVENLABS_LIVE,
                    transportUrl = "wss://api.elevenlabs.io/v1/convai/realtime",
                    ephemeralToken = "el-secret-99",
                ),
            )
        assertEquals("realtime, openai-insecure-api-key.el-secret-99", elevenReq.header("Sec-WebSocket-Protocol"))
        assertNull(elevenReq.header("Authorization"))

        val grokReq =
            buildDirectLiveWebSocketRequest(
                LiveVoiceSessionGrant(
                    liveSessionId = "gr-1",
                    mode = LiveVoiceChatMode.GROK_LIVE,
                    resolvedEngine = LiveVoiceChatMode.GROK_LIVE,
                    transportUrl = "wss://api.x.ai/v1/realtime?model=grok-voice-latest",
                    ephemeralToken = "xai-secret-7",
                ),
            )
        assertEquals("xai-client-secret.xai-secret-7", grokReq.header("Sec-WebSocket-Protocol"))
        assertEquals("Bearer xai-secret-7", grokReq.header("Authorization"))

        val audioB64 = Base64.getEncoder().encodeToString(pcm)
        val parsedGrokAudio = parseLiveVoiceInboundTextFrame("""{"type":"response.audio.delta","delta":"$audioB64"}""")
        assertTrue(parsedGrokAudio.single() is LiveVoiceInboundEvent.AudioPcm)

        val parsedGemini =
            parseLiveVoiceInboundTextFrame(
                """{
                  "serverContent": {
                    "outputTranscription": {"text": "你好"},
                    "modelTurn": {"parts": [{"inlineData": {"data": "$audioB64"}}]},
                    "turnComplete": true
                  }
                }""",
            )
        assertTrue(parsedGemini.any { it is LiveVoiceInboundEvent.AssistantTranscript && it.text == "你好" })
        assertTrue(parsedGemini.any { it is LiveVoiceInboundEvent.AudioPcm })
        assertTrue(parsedGemini.any { it is LiveVoiceInboundEvent.TurnComplete })

        val parsedEleven =
            parseLiveVoiceInboundTextFrame(
                """{"type":"agent_response","agent_response_event":{"agent_response":"收到"}}""",
            )
        assertTrue(parsedEleven.single() is LiveVoiceInboundEvent.AssistantTranscript)
    }

    @Test
    fun lateCaptionsRemainWithInterruptedAudioAndDoNotReopenPlayback() {
        for (captionFirst in listOf(false, true)) {
            val controller = LiveVoiceSessionController()
            controller.onSessionEstablished(LiveVoiceSessionGrant.chained())
            assertTrue(controller.markAssistantSpeaking())
            if (captionFirst) controller.onAssistantSpeechChunk("之前")
            assertTrue(controller.triggerBargeIn())
            controller.onUserSpeechPartial("下一句")
            controller.onAssistantSpeechChunk("之前的字幕", isFinal = true)
            assertFalse(controller.markAssistantSpeaking())
            assertEquals(LiveVoiceCallPhase.INTERRUPTED_BARGE_IN, controller.phase)
            val reply = controller.captions.single { it.speaker == LiveCaptionSpeaker.ASSISTANT }
            assertTrue(reply.interrupted && reply.isFinal)
            assertEquals("之前的字幕", reply.text)
            assertEquals("下一句", controller.captions.last().text)

            controller.onUserSpeechFinal("下一句")
            assertTrue(controller.markAssistantSpeaking())
            controller.onAssistantSpeechChunk("新回复")
            assertEquals(LiveVoiceCallPhase.SPEAKING, controller.phase)
            assertFalse(controller.captions.last().interrupted)
            assertEquals("新回复", controller.captions.last().text)
            controller.endSession()
            controller.onAssistantSpeechChunk("已停止")
            assertEquals(LiveVoiceCallPhase.ENDED, controller.phase)
            controller.beginConnecting()
            controller.onAssistantSpeechChunk("过期的上一通")
            assertTrue(controller.captions.isEmpty())
            assertNull(controller.activeGrant)
        }
    }

    @Test
    fun aCancelledResponseIdCannotInterruptTheNextResponseOrLeakAcrossCalls() {
        val controller = LiveVoiceSessionController()
        controller.onSessionEstablished(LiveVoiceSessionGrant.chained())
        assertTrue(controller.markAssistantSpeaking("old"))
        assertTrue(controller.triggerBargeIn())
        controller.resumeListeningAfterBargeIn()
        assertTrue(controller.markAssistantSpeaking("new"))
        controller.onAssistantSpeechChunk("新回复", responseId = "new")
        controller.onAssistantSpeechChunk("旧回复", isFinal = true, responseId = "old")
        assertFalse(controller.markAssistantSpeaking("old"))
        assertEquals(LiveVoiceCallPhase.SPEAKING, controller.phase)
        assertEquals(listOf("旧回复", "新回复"), controller.captions.drop(1).map { it.text })
        assertTrue(controller.captions[1].interrupted)
        assertFalse(controller.captions.last().interrupted)
        assertTrue(controller.triggerBargeIn())
        controller.onUserSpeechFinal("第三句")
        assertFalse(controller.markAssistantSpeaking("old"))
        assertFalse(controller.markAssistantSpeaking("new"))
        assertTrue(controller.markAssistantSpeaking("third"))
        controller.onSessionEstablished(LiveVoiceSessionGrant.chained())
        assertEquals(1, controller.captions.size)
        assertEquals(0, controller.bargeInCount)
        assertTrue(controller.markAssistantSpeaking("old"))
    }

    @Test
    fun liveVoiceMediaSessionStreamsFullDuplexAudioMuteSpeakerAndBargeInOverWebSocket() =
        runBlocking {
            // Simulate production HermesNativeAuth interceptor that unconditionally rejects Upgrade: websocket
            // and non-origin vendor hosts — direct live WebSockets MUST bypass it cleanly with zero auth leak!
            val hermesGuardedHttp =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        if (req.header("Upgrade").equals("websocket", ignoreCase = true)) {
                            throw IOException("原生聊天升级需要单次票据")
                        }
                        throw IOException("登录请求的服务地址不匹配")
                    }.build()
            val receivedFrames = CopyOnWriteArrayList<String>()
            val serverSocketRef = CompletableDeferred<WebSocket>()
            val firstMicFrameSeen = CompletableDeferred<Unit>()
            val cancelSeen = CompletableDeferred<Unit>()

            MockWebServer().use { server ->
                server.enqueue(
                    MockResponse().withWebSocketUpgrade(
                        object : WebSocketListener() {
                            override fun onOpen(
                                webSocket: WebSocket,
                                response: Response,
                            ) {
                                serverSocketRef.complete(webSocket)
                            }

                            override fun onMessage(
                                webSocket: WebSocket,
                                text: String,
                            ) {
                                receivedFrames.add(text)
                                val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
                                when (obj.optString("type")) {
                                    "input_audio_buffer.append" -> firstMicFrameSeen.complete(Unit)
                                    "response.cancel" -> cancelSeen.complete(Unit)
                                }
                            }

                            override fun onClosing(
                                webSocket: WebSocket,
                                code: Int,
                                reason: String,
                            ) {
                                webSocket.close(1000, null)
                            }
                        },
                    ),
                )
                server.start()

                val captureQueue = ConcurrentLinkedQueue<ByteArray>()
                val captureClosed = AtomicBoolean(false)
                val fakeCapture =
                    object : LiveVoiceAudioCapture {
                        override val sampleRate: Int = LIVE_INPUT_RATE

                        override fun read(): ByteArray? = captureQueue.poll()

                        override fun captureProblem(): String? = null

                        override fun close() {
                            captureClosed.set(true)
                        }
                    }

                val playedBytes = AtomicInteger(0)
                val flushCount = AtomicInteger(0)
                val playbackClosed = AtomicBoolean(false)
                val fakePlayback =
                    object : LiveVoiceAudioPlayback {
                        override val sampleRate: Int = DEFAULT_LIVE_OUTPUT_RATE

                        override fun write(pcm16: ByteArray): Int {
                            playedBytes.addAndGet(pcm16.size)
                            return pcm16.size
                        }

                        override fun interruptAndFlush() {
                            flushCount.incrementAndGet()
                        }

                        override fun close() {
                            playbackClosed.set(true)
                        }
                    }

                val speakerHistory = CopyOnWriteArrayList<Boolean>()
                val routerClosed = AtomicBoolean(false)
                val fakeRouter =
                    object : LiveVoiceAudioRouter {
                        override fun acquire(speakerphone: Boolean) {
                            speakerHistory.add(speakerphone)
                        }

                        override fun setSpeakerphone(enabled: Boolean) {
                            speakerHistory.add(enabled)
                        }

                        override fun close() {
                            routerClosed.set(true)
                        }
                    }

                val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                var openedServerWs: WebSocket? = null
                val session =
                    LiveVoiceMediaSession(
                        context = null,
                        origin = server.url("/"),
                        authenticatedClient = hermesGuardedHttp,
                        captureFactory = { fakeCapture },
                        playbackFactory = { fakePlayback },
                        audioRouterFactory = { fakeRouter },
                    )
                try {
                    val wsUrl = server.url("/v1/realtime").toString().replaceFirst("http://", "ws://")
                    val grant =
                        LiveVoiceSessionGrant(
                            liveSessionId = "grok-1",
                            mode = LiveVoiceChatMode.GROK_LIVE,
                            resolvedEngine = LiveVoiceChatMode.GROK_LIVE,
                            transportUrl = wsUrl,
                            ephemeralToken = "ek-secret-token",
                            bargeInEnabled = true,
                            sessionUpdateJson = """{"type":"session.update","session":{"voice":"ara"}}""",
                        )
                    session.start(grant, profile = "rose", scope = ioScope)
                    val serverWs = withTimeout(5_000L) { serverSocketRef.await() }
                    openedServerWs = serverWs
                    val upgradeReq = server.takeRequest()
                    assertEquals("Bearer ek-secret-token", upgradeReq.getHeader("Authorization"))
                    assertEquals("xai-client-secret.ek-secret-token", upgradeReq.getHeader("Sec-WebSocket-Protocol"))
                    assertNull(upgradeReq.getHeader("Cookie"))

                    // Feed mic PCM while unmuted -> arrives on server
                    captureQueue.add(byteArrayOf(0x01, 0x02, 0x03, 0x04))
                    withTimeout(5_000L) { firstMicFrameSeen.await() }
                    assertTrue(receivedFrames.any { it.contains("\"session.update\"") })

                    // Mute gate: audio pushed while muted MUST NOT be transmitted
                    session.setMuted(true)
                    val countWhileMutedStart = receivedFrames.size
                    captureQueue.add(byteArrayOf(0x05, 0x06, 0x07, 0x08))
                    delay(120L)
                    assertEquals(countWhileMutedStart, receivedFrames.size)
                    session.setMuted(false)

                    // Speakerphone / earpiece audio routing toggle
                    session.setSpeakerphone(false)
                    session.setSpeakerphone(true)
                    assertTrue(speakerHistory.contains(false))
                    assertTrue(speakerHistory.last())

                    // Server streams assistant audio + transcript -> playback plays & phase enters SPEAKING
                    val outPcm = byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50, 0x60)
                    val outB64 = Base64.getEncoder().encodeToString(outPcm)
                    serverWs.send("""{"type":"response.audio.delta","response_id":"old","delta":"$outB64"}""")
                    serverWs.send("""{"type":"response.audio_transcript.delta","response_id":"old","delta":"正在为你查天气"}""")
                    withTimeout(5_000L) {
                        while (playedBytes.get() < outPcm.size || session.state.value.phase != LiveVoiceCallPhase.SPEAKING) {
                            delay(20L)
                        }
                    }
                    assertEquals(outPcm.size, playedBytes.get())

                    // Real barge-in: flushes AudioTrack, sends response.cancel, marks caption interrupted
                    assertTrue(session.triggerBargeIn())
                    withTimeout(5_000L) {
                        cancelSeen.await()
                        while (true) {
                            val captions = session.state.value.captions
                            if (captions.any { it.speaker == LiveCaptionSpeaker.ASSISTANT }) break
                            delay(20L)
                        }
                    }
                    assertTrue(flushCount.get() >= 1)
                    assertEquals(LiveVoiceCallPhase.INTERRUPTED_BARGE_IN, session.state.value.phase)
                    assertTrue(
                        session.state.value.captions
                            .any { it.speaker == LiveCaptionSpeaker.ASSISTANT && it.interrupted },
                    )

                    // A cancelled reply can still send late PCM, completion and transcript frames.
                    serverWs.send("""{"type":"input_transcript.added","transcript":"下一句"}""")
                    serverWs.send("""{"type":"response.audio.delta","response_id":"new","delta":"$outB64"}""")
                    serverWs.send("""{"type":"response.audio_transcript.delta","response_id":"new","delta":"新回复"}""")
                    serverWs.send("""{"type":"response.audio.delta","response_id":"old","delta":"$outB64"}""")
                    serverWs.send("""{"type":"response.done","response":{"id":"old"}}""")
                    serverWs.send("""{"type":"response.audio_transcript.done","response_id":"old","transcript":"旧回复"}""")
                    withTimeout(5_000L) {
                        while (true) {
                            val captions = session.state.value.captions
                            if (captions.any { it.text == "旧回复" && it.interrupted && it.isFinal }) break
                            delay(20L)
                        }
                    }
                    assertEquals(outPcm.size * 2, playedBytes.get())
                    assertEquals(LiveVoiceCallPhase.SPEAKING, session.state.value.phase)
                    assertEquals(
                        "新回复",
                        session.state.value.captions
                            .last()
                            .text,
                    )
                    assertFalse(
                        session.state.value.captions
                            .last()
                            .interrupted,
                    )

                    session.close()
                    delay(100L)
                    assertTrue(captureClosed.get())
                    assertTrue(playbackClosed.get())
                    assertTrue(routerClosed.get())
                } finally {
                    session.close()
                    runCatching { openedServerWs?.close(1000, null) }
                    ioScope.cancel()
                    hermesGuardedHttp.dispatcher.executorService.shutdown()
                    hermesGuardedHttp.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun liveVoiceMediaSessionChainedModeStreamsTranscribeAndSpeakSocketsEndToEnd() =
        runBlocking {
            val http = OkHttpClient.Builder().build()
            val speakFinished = CompletableDeferred<Unit>()
            val speakAudioBytes = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66)

            MockWebServer().use { server ->
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val path = request.path.orEmpty()
                            return when {
                                path.startsWith("/api/audio/transcribe-stream") ->
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onMessage(
                                                webSocket: WebSocket,
                                                bytes: ByteString,
                                            ) {
                                                webSocket.send("""{"type":"partial","text":"北京"}""")
                                            }

                                            override fun onMessage(
                                                webSocket: WebSocket,
                                                text: String,
                                            ) {
                                                val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
                                                if (obj.optBoolean("eos", false)) {
                                                    webSocket.send("""{"type":"final","transcript":"北京今天天气怎么样"}""")
                                                    webSocket.close(1000, "done")
                                                }
                                            }

                                            override fun onClosing(
                                                webSocket: WebSocket,
                                                code: Int,
                                                reason: String,
                                            ) {
                                                webSocket.close(1000, null)
                                            }
                                        },
                                    )
                                path.startsWith("/api/audio/speak-stream") ->
                                    MockResponse().withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onMessage(
                                                webSocket: WebSocket,
                                                text: String,
                                            ) {
                                                val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
                                                if (obj.optString("text").isNotEmpty()) {
                                                    webSocket.send("""{"type":"start","sample_rate":24000,"channels":1}""")
                                                    webSocket.send(speakAudioBytes.toByteString())
                                                    webSocket.send("""{"type":"end"}""")
                                                    webSocket.close(1000, "done")
                                                    speakFinished.complete(Unit)
                                                }
                                            }
                                        },
                                    )
                                else -> MockResponse().setResponseCode(404)
                            }
                        }
                    }
                server.start()

                val captureQueue = ConcurrentLinkedQueue<ByteArray>()
                val fakeCapture =
                    object : LiveVoiceAudioCapture {
                        override val sampleRate: Int = LIVE_INPUT_RATE

                        override fun read(): ByteArray? = captureQueue.poll()

                        override fun captureProblem(): String? = null

                        override fun close() = Unit
                    }

                val playedBytes = AtomicInteger(0)
                val fakePlayback =
                    object : LiveVoiceAudioPlayback {
                        override val sampleRate: Int = DEFAULT_LIVE_OUTPUT_RATE

                        override fun write(pcm16: ByteArray): Int {
                            playedBytes.addAndGet(pcm16.size)
                            return pcm16.size
                        }

                        override fun interruptAndFlush() = Unit

                        override fun close() = Unit
                    }

                val fakeRouter =
                    object : LiveVoiceAudioRouter {
                        override fun acquire(speakerphone: Boolean) = Unit

                        override fun setSpeakerphone(enabled: Boolean) = Unit

                        override fun close() = Unit
                    }

                val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val session =
                    LiveVoiceMediaSession(
                        context = null,
                        origin = server.url("/"),
                        authenticatedClient = http,
                        onChainedUserTurn = { _, _, transcript -> "收到：$transcript，晴转多云。" },
                        captureFactory = { fakeCapture },
                        playbackFactory = { fakePlayback },
                        audioRouterFactory = { fakeRouter },
                    )
                try {
                    session.start(LiveVoiceSessionGrant.chained(), profile = "rose", scope = ioScope)
                    // Loud PCM16 chunk + commit utterance -> transcribe-stream -> onChainedUserTurn -> speak-stream
                    captureQueue.add(byteArrayOf(0x00, 0x20, 0x00, 0x20, 0x00, 0x20, 0x00, 0x20))
                    delay(100L)
                    session.commitUtterance()

                    withTimeout(5_000L) { speakFinished.await() }
                    withTimeout(5_000L) {
                        while (playedBytes.get() < speakAudioBytes.size) {
                            delay(20L)
                        }
                    }
                    assertEquals(speakAudioBytes.size, playedBytes.get())
                    val captions = session.state.value.captions
                    assertTrue(captions.any { it.speaker == LiveCaptionSpeaker.USER && it.text == "北京今天天气怎么样" })
                    assertTrue(captions.any { it.speaker == LiveCaptionSpeaker.ASSISTANT && it.text.contains("晴转多云") })
                } finally {
                    session.close()
                    ioScope.cancel()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun gptLiveGrantWithoutWebRtcTransportNeverSilentlyDowngradesToChained() =
        runBlocking {
            val http = OkHttpClient.Builder().build()
            MockWebServer().use { server ->
                server.start()
                val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val session =
                    LiveVoiceMediaSession(
                        context = null,
                        origin = server.url("/"),
                        authenticatedClient = http,
                        captureFactory = { error("must not open mic when GPT-Live WebRTC transport is absent") },
                        playbackFactory = { error("must not open playback") },
                        audioRouterFactory = { error("must not acquire audio focus") },
                    )
                try {
                    val gptGrant =
                        LiveVoiceSessionGrant(
                            liveSessionId = "rtc-1",
                            mode = LiveVoiceChatMode.GPT_LIVE,
                            resolvedEngine = LiveVoiceChatMode.GPT_LIVE,
                            sdpAnswer = "v=0\r\nm=audio 9 RTP/SAVPF 111\r\n",
                            transportType = "webrtc",
                        )
                    session.start(gptGrant, profile = "rose", scope = ioScope)
                    withTimeout(5_000L) {
                        while (session.state.value.phase != LiveVoiceCallPhase.ERROR) {
                            delay(20L)
                        }
                    }
                    assertEquals(0, server.requestCount)
                    assertTrue(
                        session.state.value.lastError
                            .orEmpty()
                            .contains("WebRTC"),
                    )
                } finally {
                    session.close()
                    ioScope.cancel()
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun writeErrorsClassifyUncertainStatusesAndBoundedDirectAudioQueueEnforcesCapsAndBargeIn() =
        runTest {
            withVoiceServer { server, client ->
                val req = LiveVoiceSessionRequest(mode = LiveVoiceChatMode.GROK_LIVE, engine = LiveVoiceChatMode.GROK_LIVE)
                for (code in listOf(408, 502, 503, 504)) {
                    server.enqueue(MockResponse().setResponseCode(code).setBody("""{"detail":"upstream"}"""))
                    val err = runCatching { client.createLiveSession(req, profile = "rose") }.exceptionOrNull() as? ApiException
                    assertNotNull(err)
                    assertEquals(code, err?.httpCode)
                    assertFalse(err!!.retryable)
                    assertTrue(err.maybeAccepted)
                }

                // Malformed JSON and non-object JSON on POST stay unconfirmed and non-retryable.
                server.enqueue(MockResponse().setResponseCode(200).setBody("{not-json"))
                val badJson = runCatching { client.createLiveSession(req, profile = "rose") }.exceptionOrNull() as? ApiException
                assertNotNull(badJson)
                assertFalse(badJson!!.retryable)
                assertTrue(badJson.maybeAccepted)

                server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
                val nonObj = runCatching { client.createLiveSession(req, profile = "rose") }.exceptionOrNull() as? ApiException
                assertNotNull(nonObj)
                assertFalse(nonObj!!.retryable)
                assertTrue(nonObj.maybeAccepted)

                // Oversized response on POST stays unconfirmed and non-retryable.
                val oversized = "{\"ok\":true,\"pad\":\"" + "x".repeat(2 * 1024 * 1024 + 16) + "\"}"
                server.enqueue(MockResponse().setResponseCode(200).setBody(oversized))
                val tooLarge = runCatching { client.createLiveSession(req, profile = "rose") }.exceptionOrNull() as? ApiException
                assertNotNull(tooLarge)
                assertFalse(tooLarge!!.retryable)
                assertTrue(tooLarge.maybeAccepted)

                // Read 503 remains retryable and not maybeAccepted.
                server.enqueue(MockResponse().setResponseCode(503).setBody("""{"detail":"busy"}"""))
                val readErr = runCatching { client.getLiveStatus(profile = "rose") }.exceptionOrNull() as? ApiException
                assertNotNull(readErr)
                assertTrue(readErr!!.retryable)
                assertFalse(readErr.maybeAccepted)
            }

            // BoundedDirectAudioQueue caps frame size, total bytes, and discards stale barge-in chunks.
            val queue = BoundedDirectAudioQueue(maxFrameBytes = 10, maxFrames = 3, maxTotalBytes = 16)
            assertFalse(queue.enqueue(ByteArray(11), bargeInGen = 0L))
            assertEquals(0L, queue.bufferedBytes)
            assertTrue(queue.enqueue(ByteArray(8), bargeInGen = 0L))
            assertTrue(queue.enqueue(ByteArray(8), bargeInGen = 0L))
            assertFalse(queue.enqueue(ByteArray(1), bargeInGen = 0L))
            assertEquals(16L, queue.bufferedBytes)

            queue.drainStale()
            assertEquals(0L, queue.bufferedBytes)
            assertTrue(queue.enqueue(ByteArray(4) { 1 }, bargeInGen = 1L))
            assertTrue(queue.enqueue(ByteArray(4) { 2 }, bargeInGen = 2L))
            val played = mutableListOf<Byte>()
            val consumer =
                launch {
                    queue.consume(currentBargeInGen = { 2L }) { bytes -> played.add(bytes[0]) }
                }
            testScheduler.runCurrent()
            queue.close()
            consumer.join()
            assertEquals(listOf(2.toByte()), played)
        }

    @Test
    fun voiceDictationControllerSlideToCancelGuardsInputsSuppressesSilenceAndDeletesTempFile() =
        runTest {
            val tmp = File.createTempFile("vo02-rec-", ".m4a")
            var stopCalls = 0
            var cancelCalls = 0
            var transcribeCalled = false
            val states = mutableListOf<VoiceDictationState>()
            val recorder =
                object : VoiceAudioRecorderBackend {
                    override fun startRecording(): Result<File> = Result.success(tmp)

                    override fun stopRecording(): File? {
                        stopCalls++
                        return tmp
                    }

                    override fun cancelAndDelete() {
                        cancelCalls++
                        tmp.delete()
                    }

                    override fun currentAmplitudeNormalized(): Float = 0f
                }
            val controller =
                VoiceDictationController(
                    backend = recorder,
                    onStateChanged = { states += it },
                )
            try {
                // Idle fail-closed.
                assertFalse(controller.updateSlideToCancel(100f, 64f))

                assertTrue(controller.startRecording(VoiceOptions(stopOnSilence = true, pauseMs = 500)))
                // Invalid drag or threshold inputs fail closed without changing state.
                assertFalse(controller.updateSlideToCancel(Float.NaN, 64f))
                assertFalse(controller.updateSlideToCancel(Float.POSITIVE_INFINITY, 64f))
                assertFalse(controller.updateSlideToCancel(Float.NEGATIVE_INFINITY, 64f))
                assertFalse(controller.updateSlideToCancel(80f, Float.NaN))
                assertFalse(controller.updateSlideToCancel(80f, Float.POSITIVE_INFINITY))
                assertFalse(controller.updateSlideToCancel(80f, Float.NEGATIVE_INFINITY))
                assertFalse(controller.updateSlideToCancel(80f, 0f))
                assertFalse(controller.updateSlideToCancel(80f, -10f))
                assertFalse((controller.state as VoiceDictationState.Recording).slideToCancelActive)

                // Prime pause detector with sustained audible signal before activating slide-to-cancel.
                assertFalse(controller.tick(elapsedSec = 0, amplitudeNormalized = 0.5f, elapsedMs = 0L))
                assertFalse(controller.tick(elapsedSec = 0, amplitudeNormalized = 0.5f, elapsedMs = 200L))

                assertFalse(controller.updateSlideToCancel(63f, 64f))
                assertTrue(controller.updateSlideToCancel(64f, 64f))
                assertFalse(controller.updateSlideToCancel(120f, 64f))
                assertTrue((controller.state as VoiceDictationState.Recording).slideToCancelActive)

                // Silence past pauseMs must not auto-finish while slide-to-cancel is active.
                assertFalse(controller.tick(elapsedSec = 0, amplitudeNormalized = 0f, elapsedMs = 400L))
                assertFalse(controller.tick(elapsedSec = 0, amplitudeNormalized = 0f, elapsedMs = 600L))
                assertFalse(controller.tick(elapsedSec = 0, amplitudeNormalized = 0f, elapsedMs = 800L))
                assertFalse(controller.tick(elapsedSec = 1, amplitudeNormalized = 0f, elapsedMs = 1_000L))

                // Sliding back down resets flag; re-entering emits true once more.
                assertFalse(controller.updateSlideToCancel(10f, 64f))
                assertFalse((controller.state as VoiceDictationState.Recording).slideToCancelActive)
                assertTrue(controller.updateSlideToCancel(64f, 64f))
                assertTrue((controller.state as VoiceDictationState.Recording).slideToCancelActive)

                // Releasing to transcribe while active cancels and deletes temp file instead.
                val transcribed =
                    controller.stopAndTranscribe {
                        transcribeCalled = true
                        VoiceTranscribeResult.Transcript("should not run")
                    }
                assertFalse(transcribed)
                assertFalse(transcribeCalled)
                assertEquals(0, stopCalls)
                assertEquals(1, cancelCalls)
                assertEquals(VoiceDictationState.Idle, controller.state)
                assertFalse(tmp.exists())
                assertTrue(states.none { it is VoiceDictationState.Transcribing })
                assertFalse(controller.updateSlideToCancel(100f, 64f))
            } finally {
                tmp.delete()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun liveVoiceDictationSlideToCancelGuardsInputsSuppressesSilenceAndCancelsOnFinish() =
        runTest {
            val loudPcm = byteArrayOf(0x00, 0x20, 0x00, 0x20).toByteString()
            val silentPcm = byteArrayOf(0x00, 0x00, 0x00, 0x00).toByteString()
            val useSilence = AtomicBoolean(false)
            val micClosed = AtomicBoolean(false)
            val delivered = AtomicBoolean(false)
            val transferCancelled = AtomicBoolean(false)
            val states = CopyOnWriteArrayList<VoiceDictationState>()
            val liveScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            val mic =
                object : LiveMicrophone {
                    override fun read(): ByteString = if (useSilence.get()) silentPcm else loudPcm

                    override fun captureProblem(): String? = null

                    override fun close() {
                        micClosed.set(true)
                    }
                }
            val live =
                LiveVoiceDictation(
                    scope = liveScope,
                    open = { mic },
                    options =
                        VoiceOptions(
                            input = VoiceInputMode.Hermes,
                            streamInput = true,
                            stopOnSilence = true,
                            pauseMs = 500,
                        ),
                    current = { true },
                    transferDetailed = { samples, _, _ ->
                        try {
                            for (ignored in samples) {
                                // Drain frames until cancelled.
                            }
                        } catch (cancelled: CancellationException) {
                            transferCancelled.set(true)
                            throw cancelled
                        }
                        VoiceLiveTranscript("should not deliver", truncated = false)
                    },
                    keepAsDraft = {},
                    onState = { states += it },
                    onDeliverDetailed = { _, _ ->
                        delivered.set(true)
                        true
                    },
                    onUnauthorized = {},
                    now = { testScheduler.currentTime },
                )
            try {
                // Not started yet: fail closed.
                assertFalse(live.updateSlideToCancel(80f, 64f))

                assertTrue(live.start())
                // Advance 200ms of loud frames so pause detector records sustained speech.
                advanceTimeBy(200L)
                runCurrent()

                // Invalid drag or threshold inputs fail closed.
                assertFalse(live.updateSlideToCancel(Float.NaN, 64f))
                assertFalse(live.updateSlideToCancel(Float.POSITIVE_INFINITY, 64f))
                assertFalse(live.updateSlideToCancel(Float.NEGATIVE_INFINITY, 64f))
                assertFalse(live.updateSlideToCancel(80f, Float.NaN))
                assertFalse(live.updateSlideToCancel(80f, Float.POSITIVE_INFINITY))
                assertFalse(live.updateSlideToCancel(80f, Float.NEGATIVE_INFINITY))
                assertFalse(live.updateSlideToCancel(80f, 0f))
                assertFalse(live.updateSlideToCancel(80f, -5f))
                assertFalse((states.last() as VoiceDictationState.Recording).slideToCancelActive)

                assertFalse(live.updateSlideToCancel(63f, 64f))
                assertTrue(live.updateSlideToCancel(64f, 64f))
                assertFalse(live.updateSlideToCancel(96f, 64f))
                assertTrue((states.last() as VoiceDictationState.Recording).slideToCancelActive)

                // Silence well past pauseMs must not trigger auto-finish while active.
                useSilence.set(true)
                advanceTimeBy(1_000L)
                runCurrent()
                assertFalse(micClosed.get())
                assertFalse(delivered.get())
                assertTrue(states.none { it is VoiceDictationState.Transcribing })
                val stillRecording = states.last() as? VoiceDictationState.Recording
                assertNotNull(stillRecording)
                assertTrue(stillRecording!!.slideToCancelActive)

                // finish() while active cancels instead of transcribing.
                live.finish()
                runCurrent()
                assertTrue(micClosed.get())
                assertTrue(transferCancelled.get())
                assertFalse(delivered.get())
                assertTrue(states.none { it is VoiceDictationState.Transcribing })
                assertEquals(VoiceDictationState.Idle, states.last())

                // Closed fail-closed.
                assertFalse(live.updateSlideToCancel(100f, 64f))
                assertFalse(live.updateSlideToCancel(0f, 64f))
            } finally {
                live.cancel()
                liveScope.cancel()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun wave2WorkspaceControllerSlideToCancelDelegatesAndRejectsStaleTargets() =
        runTest {
            val root = Files.createTempDirectory("vo02-wave2-").toFile()
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val backingDevice = DeliveryPersistenceTest.Device(root)
            val context =
                object : ContextWrapper(null) {
                    override fun getApplicationContext(): Context = this

                    override fun getFilesDir(): File = root

                    override fun getCacheDir(): File = cacheDir

                    override fun getSharedPreferences(
                        name: String,
                        mode: Int,
                    ): SharedPreferences = backingDevice.getSharedPreferences(name, mode)
                }
            val tmpAudio = File(cacheDir, "vo02-wave2.m4a").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val fileCancels = AtomicInteger(0)
            val liveMicClosed = AtomicBoolean(false)
            val loudPcm = byteArrayOf(0x00, 0x20, 0x00, 0x20).toByteString()
            val recorder =
                object : VoiceAudioRecorderBackend {
                    override fun startRecording(): Result<File> = Result.success(tmpAudio)

                    override fun stopRecording(): File? = tmpAudio

                    override fun cancelAndDelete() {
                        fileCancels.incrementAndGet()
                        tmpAudio.delete()
                    }

                    override fun currentAmplitudeNormalized(): Float = 0.3f

                    override fun openLive(): LiveMicrophone =
                        object : LiveMicrophone {
                            override fun read(): ByteString = loudPcm

                            override fun captureProblem(): String? = null

                            override fun close() {
                                liveMicClosed.set(true)
                            }
                        }
                }
            val mainDispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(mainDispatcher)
            val controllerScope = CoroutineScope(SupervisorJob() + mainDispatcher)
            var chatStateRef: ChatState? = null
            try {
                withDashboardTestApi { _, api ->
                    var authGen = 1
                    var logged = true
                    var grant = 1L
                    val prefs = context.getSharedPreferences("vo02_prefs", Context.MODE_PRIVATE)
                    val store = ComposerDraftStore(prefs)
                    val session =
                        SessionState("vo02-s1").apply {
                            botProfile = "alpha"
                            sessionId = "sid-vo02"
                            bindDraft(store, localSessionSlot("alpha", "sid-vo02", localArchive = false))
                        }
                    val chatState =
                        ChatState(store)
                            .apply {
                                this.logged = true
                                this.authGeneration = 1
                                queueRestoreReady = true
                                sessions[session.key] = session
                                currentKey = session.key
                            }.also { chatStateRef = it }
                    val sprint =
                        SprintWorkspaceController(
                            context = context,
                            api = api,
                            accountKey = "acct-vo02",
                            scope = controllerScope,
                            currentAuthGeneration = { authGen },
                            isLogged = { logged },
                            isProfileAllowed = { it == "alpha" },
                        )
                    val wave2 =
                        Wave2WorkspaceController(
                            context = context,
                            api = api,
                            sprint = sprint,
                            accountKey = "acct-vo02",
                            scope = controllerScope,
                            currentAuthGeneration = { authGen },
                            isLogged = { logged },
                            isProfileAllowed = { it == "alpha" },
                            directoryGrant = { grant },
                            recorder = recorder,
                        )
                    try {
                        // No active voice target: fail closed.
                        assertFalse(wave2.updateVoiceSlideToCancel(80f, 64f))

                        // 1. File-based recorder delegation + invalid guard + stale-target reset.
                        val fileTarget =
                            VoiceDraftTarget(
                                state = chatState,
                                session = session,
                                profile = "alpha",
                                options = VoiceOptions(input = VoiceInputMode.Hermes, streamInput = false),
                                grant = { grant },
                                available = { true },
                            )
                        assertTrue(wave2.startVoiceRecording(fileTarget) {})
                        assertFalse(wave2.updateVoiceSlideToCancel(Float.NaN, 64f))
                        assertFalse(wave2.updateVoiceSlideToCancel(80f, 0f))
                        assertTrue(wave2.updateVoiceSlideToCancel(64f, 64f))
                        assertFalse(wave2.updateVoiceSlideToCancel(90f, 64f))
                        assertTrue((wave2.voiceState as VoiceDictationState.Recording).slideToCancelActive)

                        // Stale directory grant rejects update and resets voice recording.
                        grant = 2L
                        assertFalse(wave2.updateVoiceSlideToCancel(0f, 64f))
                        assertEquals(VoiceDictationState.Idle, wave2.voiceState)
                        assertEquals(1, fileCancels.get())

                        // 2. Live streaming dictation delegation + stale-auth reset.
                        grant = 1L
                        val liveTarget =
                            VoiceDraftTarget(
                                state = chatState,
                                session = session,
                                profile = "alpha",
                                options = VoiceOptions(input = VoiceInputMode.Hermes, streamInput = true, stopOnSilence = false),
                                grant = { grant },
                                available = { true },
                            )
                        assertTrue(wave2.startVoiceRecording(liveTarget) {})
                        assertTrue(wave2.updateVoiceSlideToCancel(64f, 64f))
                        assertFalse(wave2.updateVoiceSlideToCancel(88f, 64f))
                        assertTrue((wave2.voiceState as VoiceDictationState.Recording).slideToCancelActive)

                        authGen = 2
                        assertFalse(wave2.updateVoiceSlideToCancel(10f, 64f))
                        assertEquals(VoiceDictationState.Idle, wave2.voiceState)
                        assertTrue(liveMicClosed.get())
                    } finally {
                        logged = false
                        wave2.resetVoiceForSessionSwitch()
                    }
                }
            } finally {
                chatStateRef?.dispose()
                controllerScope.cancel()
                Dispatchers.resetMain()
                root.deleteRecursively()
            }
        }
}
