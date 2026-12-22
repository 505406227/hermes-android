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
                          "available_tts_providers": ["edge","elevenlabs","openai","xai","minimax","mistral","gemini","deepinfra","neutts","kittentts","piper"]
                        }""",
                    ),
                )
                // 2. GET /api/audio/voice-live/status
                server.enqueue(
                    MockResponse().setBody(
                        """{
                          "available": true,
                          "active": false,
                          "mode": "auto",
                          "resolved_engine": "gemini-live",
                          "barge_in": true,
                          "supported_modes": ["auto","chained","gpt-live","grok-live","gemini-live","elevenlabs-live"]
                        }""",
                    ),
                )
                // 3. GET /api/audio/voice-live/gemini/models
                server.enqueue(
                    MockResponse().setBody(
                        """{"models":[{"id":"gemini-2.5-flash-native-audio","display_name":"Gemini 2.5 Flash Live","native_audio":true,"recommended":true}]}""",
                    ),
                )
                // 4. GET /api/audio/elevenlabs/voices
                server.enqueue(
                    MockResponse().setBody(
                        """{"voices":[{"voice_id":"v-rachel","name":"Rachel","category":"premade","labels":{"accent":"american"}}]}""",
                    ),
                )
                // 5. POST /api/audio/voice-live/session
                server.enqueue(
                    MockResponse().setBody(
                        """{
                          "live_session_id": "live-99",
                          "mode": "gemini-live",
                          "engine": "gemini-live",
                          "ws_url": "wss://voice.example.com/live/99",
                          "client_secret": "ephemeral-top-secret-token",
                          "model": "gemini-2.5-flash-native-audio",
                          "barge_in": true,
                          "expires_at": 1900000000000
                        }""",
                    ),
                )
                // 6. POST /api/audio/voice-live/release
                server.enqueue(MockResponse().setBody("""{"released":true}"""))
                // 7. POST /api/audio/tts-lease & stt-lease
                server.enqueue(MockResponse().setBody("""{"lease_id":"tts-1","provider":"elevenlabs","token":"tts-secret"}"""))
                server.enqueue(MockResponse().setBody("""{"lease_id":"stt-1","provider":"openai","token":"stt-secret"}"""))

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
                assertEquals(LiveVoiceChatMode.GEMINI_LIVE, status.resolvedEngine)
                assertEquals(6, status.supportedModes.size)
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
                assertEquals("live-99", grant.liveSessionId)
                assertEquals("ephemeral-top-secret-token", grant.ephemeralToken)
                // Secret must never appear in toString()
                assertFalse(grant.toString().contains("ephemeral-top-secret-token"))
                val sessionReq = server.takeRequest()
                assertEquals("POST", sessionReq.method)
                val body = JSONObject(sessionReq.body.readUtf8())
                assertEquals("gemini-live", body.getString("mode"))
                assertEquals("chat-1", body.getString("session_id"))

                assertTrue(client.releaseLiveSession("live-99", profile = "rose"))
                val releaseReq = server.takeRequest()
                assertEquals("/api/audio/voice-live/release?profile=rose", releaseReq.path)

                val ttsLease = client.requestTtsLease(provider = "elevenlabs", profile = "rose")
                assertEquals("tts-1", ttsLease.leaseId)
                assertFalse(ttsLease.toString().contains("tts-secret"))
                server.takeRequest()

                val sttLease = client.requestSttLease(provider = "openai", profile = "rose")
                assertEquals("stt-1", sttLease.leaseId)
                assertFalse(sttLease.toString().contains("stt-secret"))
                server.takeRequest()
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
