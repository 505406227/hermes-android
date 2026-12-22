package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
                clock = { clock += 100L; clock },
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
}
