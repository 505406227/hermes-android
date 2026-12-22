package app.hermes.android

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

internal const val ACTION_ANDROID_TTS_SETTINGS: String = "com.android.settings.TTS_SETTINGS"
internal const val DEFAULT_ANDROID_TTS_LEASE: String = "android:conversation"
internal const val DEFAULT_ANDROID_STT_LEASE: String = "android:voice-input"
internal const val MAX_VOICE_STT_UPLOAD_BYTES: Long = 25L * 1024L * 1024L
private const val MAX_LIVE_VOICE_HTTP_BYTES: Long = 2L * 1024L * 1024L
private val liveVoiceJsonMediaType = "application/json; charset=utf-8".toMediaType()
private val concreteLiveEngines =
    setOf(
        LiveVoiceChatMode.GPT_LIVE,
        LiveVoiceChatMode.GROK_LIVE,
        LiveVoiceChatMode.GEMINI_LIVE,
        LiveVoiceChatMode.ELEVENLABS_LIVE,
    )

/** Upstream `speech/voice/live_engines.py` `voice.voice_chat_mode` enum. */
internal enum class LiveVoiceChatMode(
    val wireValue: String,
    val label: String,
    val supportsFullDuplex: Boolean,
) {
    AUTO("auto", "自动选择", true),
    CHAINED("chained", "串联 (STT → LLM → TTS)", false),
    GPT_LIVE("gpt-live", "GPT Live", true),
    GROK_LIVE("grok-live", "Grok Live", true),
    GEMINI_LIVE("gemini-live", "Gemini Live", true),
    ELEVENLABS_LIVE("elevenlabs-live", "ElevenLabs Live", true),
    ;

    companion object {
        private val byWire = entries.associateBy { it.wireValue }

        fun fromWire(value: String?): LiveVoiceChatMode =
            value?.trim()?.lowercase(Locale.ROOT)?.let(byWire::get) ?: AUTO
    }
}

/** Upstream v1.0.8 STT providers (`web_routers/audio.py`, 25 MB cap; streaming on openai/xai/elevenlabs). */
internal enum class VoiceSttProvider(
    val wireValue: String,
    val label: String,
    val supportsStreaming: Boolean,
) {
    LOCAL("local", "本机 (Whisper)", false),
    GROQ("groq", "Groq", false),
    OPENAI("openai", "OpenAI", true),
    MISTRAL("mistral", "Mistral", false),
    ELEVENLABS("elevenlabs", "ElevenLabs", true),
    DEEPINFRA("deepinfra", "DeepInfra", false),
    XAI("xai", "xAI", true),
    GEMINI("gemini", "Gemini", false),
    ;

    companion object {
        private val byWire = entries.associateBy { it.wireValue }

        fun fromWire(value: String?): VoiceSttProvider? = value?.trim()?.lowercase(Locale.ROOT)?.let(byWire::get)
    }
}

/** Upstream v1.0.8 TTS providers (`web_routers/audio.py`). */
internal enum class VoiceTtsProvider(
    val wireValue: String,
    val label: String,
) {
    EDGE("edge", "Edge TTS"),
    ELEVENLABS("elevenlabs", "ElevenLabs"),
    OPENAI("openai", "OpenAI"),
    XAI("xai", "xAI"),
    MINIMAX("minimax", "MiniMax"),
    MISTRAL("mistral", "Mistral"),
    GEMINI("gemini", "Gemini"),
    DEEPINFRA("deepinfra", "DeepInfra"),
    NEUTTS("neutts", "NeuTTS"),
    KITTENTTS("kittentts", "KittenTTS"),
    PIPER("piper", "Piper (本地)"),
    ;

    companion object {
        private val byWire = entries.associateBy { it.wireValue }

        fun fromWire(value: String?): VoiceTtsProvider? = value?.trim()?.lowercase(Locale.ROOT)?.let(byWire::get)
    }
}

@Immutable
internal data class VoiceConfigSnapshot(
    val voiceChatMode: LiveVoiceChatMode = LiveVoiceChatMode.AUTO,
    val sttProvider: String = VoiceSttProvider.LOCAL.wireValue,
    val ttsProvider: String = VoiceTtsProvider.EDGE.wireValue,
    val ttsVoice: String = "",
    val elevenLabsVoiceId: String = "",
    val geminiLiveModel: String = "",
    val sttStreamingSupported: Boolean = false,
    val ttsStreamingSupported: Boolean = false,
    val bargeInSupported: Boolean = true,
    val wakeWordEnabled: Boolean = false,
    val maxAudioBytes: Long = MAX_VOICE_STT_UPLOAD_BYTES,
    val availableSttProviders: List<String> = VoiceSttProvider.entries.map { it.wireValue },
    val availableTtsProviders: List<String> = VoiceTtsProvider.entries.map { it.wireValue },
)

@Immutable
internal data class LiveVoiceEngineReadiness(
    val engine: LiveVoiceChatMode,
    val available: Boolean,
    val reason: String? = null,
    val model: String? = null,
    val voice: String? = null,
)

@Immutable
internal data class LiveVoiceStatus(
    val available: Boolean = false,
    val active: Boolean = false,
    val activeSessionId: String? = null,
    val configuredMode: LiveVoiceChatMode = LiveVoiceChatMode.AUTO,
    val resolvedEngine: LiveVoiceChatMode = LiveVoiceChatMode.CHAINED,
    val activeModel: String? = null,
    val bargeInSupported: Boolean = true,
    val reason: String? = null,
    val supportedModes: List<LiveVoiceChatMode> = LiveVoiceChatMode.entries,
    val engineStatuses: Map<LiveVoiceChatMode, LiveVoiceEngineReadiness> = emptyMap(),
)

@Immutable
internal data class LiveVoiceSessionRequest(
    val mode: LiveVoiceChatMode = LiveVoiceChatMode.AUTO,
    val chatSessionId: String? = null,
    val model: String? = null,
    val voice: String? = null,
    val sttProvider: String? = null,
    val ttsProvider: String? = null,
    val elevenLabsVoiceId: String? = null,
    val bargeIn: Boolean = true,
    val engine: LiveVoiceChatMode? = null,
    val sdpOffer: String = "",
    val resumeHandle: String = "",
    val noSearch: Boolean = false,
)

@Immutable
internal data class LiveVoiceSessionGrant(
    val liveSessionId: String,
    val mode: LiveVoiceChatMode,
    val resolvedEngine: LiveVoiceChatMode,
    val transportUrl: String? = null,
    val ephemeralToken: String? = null,
    val model: String? = null,
    val voice: String? = null,
    val expiresAtMs: Long? = null,
    val bargeInEnabled: Boolean = true,
    val releaseId: String? = null,
    val sdpAnswer: String? = null,
    val greeting: String = "",
) {
    override fun toString(): String =
        "LiveVoiceSessionGrant(id=$liveSessionId, mode=${mode.wireValue}, engine=${resolvedEngine.wireValue}, token=redacted)"
}

@Immutable
internal data class GeminiLiveModelInfo(
    val id: String,
    val displayName: String,
    val supportsNativeAudio: Boolean = true,
    val recommended: Boolean = false,
)

@Immutable
internal data class ElevenLabsVoiceOption(
    val voiceId: String,
    val name: String,
    val category: String = "",
    val accent: String = "",
    val previewUrl: String? = null,
)

@Immutable
internal data class VoiceLeaseGrant(
    val leaseId: String,
    val provider: String,
    val token: String? = null,
    val endpoint: String? = null,
    val expiresAtMs: Long? = null,
    val active: Boolean = true,
    val action: String? = null,
    val error: String? = null,
) {
    override fun toString(): String = "VoiceLeaseGrant(leaseId=$leaseId, provider=$provider, active=$active, token=redacted)"
}

internal enum class LiveVoiceCallPhase(
    val label: String,
) {
    IDLE("未连接"),
    CONNECTING("正在建立语音通道…"),
    LISTENING("正在聆听…"),
    THINKING("思考中…"),
    SPEAKING("正在回复（点击或开口可打断）"),
    INTERRUPTED_BARGE_IN("已打断回复，请继续说"),
    MUTED("已静音"),
    ENDED("通话已结束"),
    ERROR("语音连接异常"),
}

internal enum class LiveCaptionSpeaker {
    USER,
    ASSISTANT,
    SYSTEM,
}

@Immutable
internal data class LiveVoiceCaption(
    val id: String,
    val speaker: LiveCaptionSpeaker,
    val text: String,
    val isFinal: Boolean = true,
    val interrupted: Boolean = false,
    val timestampMs: Long,
)

/**
 * Pure state machine governing a full-duplex live voice call:
 * manages barge-in interruption, streaming captions, mute/speaker toggles, and session teardown.
 */
internal class LiveVoiceSessionController(
    private val clock: () -> Long = System::currentTimeMillis,
    private val onStopPlayback: () -> Unit = {},
    private val onSendBargeInSignal: (liveSessionId: String) -> Unit = {},
) {
    var phase: LiveVoiceCallPhase = LiveVoiceCallPhase.IDLE
        private set
    var activeGrant: LiveVoiceSessionGrant? = null
        private set
    var muted: Boolean = false
        private set
    var speakerphone: Boolean = true
        private set
    var bargeInCount: Int = 0
        private set
    private val captionLog = mutableListOf<LiveVoiceCaption>()
    val captions: List<LiveVoiceCaption> get() = captionLog.toList()

    fun beginConnecting() {
        phase = LiveVoiceCallPhase.CONNECTING
    }

    fun onSessionEstablished(grant: LiveVoiceSessionGrant) {
        activeGrant = grant
        muted = false
        phase = LiveVoiceCallPhase.LISTENING
        appendSystemCaption("已连接 ${grant.resolvedEngine.label}")
    }

    fun onUserSpeechPartial(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (phase == LiveVoiceCallPhase.SPEAKING) {
            triggerBargeIn()
        }
        upsertLiveCaption(LiveCaptionSpeaker.USER, clean, isFinal = false)
    }

    fun onUserSpeechFinal(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        upsertLiveCaption(LiveCaptionSpeaker.USER, clean, isFinal = true)
        if (phase != LiveVoiceCallPhase.ENDED && phase != LiveVoiceCallPhase.ERROR) {
            phase = LiveVoiceCallPhase.THINKING
        }
    }

    fun onAssistantSpeechChunk(
        text: String,
        isFinal: Boolean = false,
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (phase == LiveVoiceCallPhase.ENDED) return
        phase = if (isFinal) LiveVoiceCallPhase.LISTENING else LiveVoiceCallPhase.SPEAKING
        upsertLiveCaption(LiveCaptionSpeaker.ASSISTANT, clean, isFinal = isFinal)
    }

    /**
     * Barge-in interruption: stops assistant playback immediately, marks the active
     * partial assistant caption as interrupted, notifies remote engine, and holds
     * [LiveVoiceCallPhase.INTERRUPTED_BARGE_IN] until resumed or the user finishes speaking.
     */
    fun triggerBargeIn(): Boolean {
        val grant = activeGrant ?: return false
        if (!grant.bargeInEnabled) return false
        if (phase != LiveVoiceCallPhase.SPEAKING && phase != LiveVoiceCallPhase.THINKING) return false
        bargeInCount++
        onStopPlayback()
        onSendBargeInSignal(grant.liveSessionId)
        val lastIdx = captionLog.indexOfLast { it.speaker == LiveCaptionSpeaker.ASSISTANT && !it.isFinal }
        if (lastIdx >= 0) {
            captionLog[lastIdx] = captionLog[lastIdx].copy(isFinal = true, interrupted = true)
        }
        phase = if (muted) LiveVoiceCallPhase.MUTED else LiveVoiceCallPhase.INTERRUPTED_BARGE_IN
        return true
    }

    fun resumeListeningAfterBargeIn() {
        if (activeGrant != null && phase == LiveVoiceCallPhase.INTERRUPTED_BARGE_IN) {
            phase = if (muted) LiveVoiceCallPhase.MUTED else LiveVoiceCallPhase.LISTENING
        }
    }

    fun setMuted(value: Boolean) {
        muted = value
        if (activeGrant != null && phase != LiveVoiceCallPhase.ENDED && phase != LiveVoiceCallPhase.ERROR) {
            phase = if (value) LiveVoiceCallPhase.MUTED else LiveVoiceCallPhase.LISTENING
        }
    }

    fun setSpeakerphone(enabled: Boolean) {
        speakerphone = enabled
    }

    fun fail(reason: String) {
        onStopPlayback()
        phase = LiveVoiceCallPhase.ERROR
        appendSystemCaption(reason.ifBlank { "语音连接失败" })
    }

    fun endSession(reason: String? = null) {
        onStopPlayback()
        activeGrant = null
        phase = LiveVoiceCallPhase.ENDED
        if (!reason.isNullOrBlank()) appendSystemCaption(reason)
    }

    private fun appendSystemCaption(text: String) {
        captionLog.add(
            LiveVoiceCaption(
                id = UUID.randomUUID().toString(),
                speaker = LiveCaptionSpeaker.SYSTEM,
                text = text,
                isFinal = true,
                timestampMs = clock(),
            ),
        )
        trimCaptions()
    }

    private fun upsertLiveCaption(
        speaker: LiveCaptionSpeaker,
        text: String,
        isFinal: Boolean,
    ) {
        val last = captionLog.lastOrNull()
        if (last != null && last.speaker == speaker && !last.isFinal) {
            captionLog[captionLog.lastIndex] =
                last.copy(text = text, isFinal = isFinal, timestampMs = clock())
        } else {
            captionLog.add(
                LiveVoiceCaption(
                    id = UUID.randomUUID().toString(),
                    speaker = speaker,
                    text = text,
                    isFinal = isFinal,
                    timestampMs = clock(),
                ),
            )
        }
        trimCaptions()
    }

    private fun trimCaptions() {
        while (captionLog.size > 120) {
            captionLog.removeAt(0)
        }
    }
}

@Immutable
internal data class AndroidTtsSettingsLaunchSpec(
    val primaryAction: String = ACTION_ANDROID_TTS_SETTINGS,
    val fallbackActions: List<String> = listOf(Settings.ACTION_ACCESSIBILITY_SETTINGS, Settings.ACTION_SETTINGS),
    val flags: Int = Intent.FLAG_ACTIVITY_NEW_TASK,
)

internal fun androidTtsSettingsLaunchSpec(): AndroidTtsSettingsLaunchSpec = AndroidTtsSettingsLaunchSpec()

/**
 * Direct launcher helper for Android's system Text-to-Speech settings screen
 * (`com.android.settings.TTS_SETTINGS`) with safe fallback to general Settings if unavailable.
 */
internal fun buildAndroidTtsSettingsIntent(): Intent {
    val spec = androidTtsSettingsLaunchSpec()
    return Intent(spec.primaryAction).apply { addFlags(spec.flags) }
}

internal fun openAndroidTtsSettings(context: Context): Boolean {
    val primary = buildAndroidTtsSettingsIntent()
    return try {
        context.startActivity(primary)
        true
    } catch (_: ActivityNotFoundException) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) },
            )
            true
        }.getOrElse {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
                true
            }.getOrDefault(false)
        }
    }
}

/**
 * Full-duplex Live Voice & Audio Configuration client implementing Hermes v1.0.8 endpoints:
 * - `GET /api/audio/voice-config`
 * - `GET /api/audio/voice-live/status`
 * - `POST /api/audio/voice-live/session`
 * - `POST /api/audio/voice-live/release`
 * - `GET /api/audio/voice-live/gemini/models`
 * - `GET /api/audio/elevenlabs/voices`
 * - `POST /api/audio/tts-lease` & `POST /api/audio/stt-lease`
 */
internal class LiveVoiceClient(
    private val origin: HttpUrl,
    authenticatedClient: OkHttpClient,
) {
    init {
        require(isAllowedWorkspaceOrigin(origin)) { "语音服务地址无效" }
    }

    private val http =
        authenticatedClient
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()

    // GET /api/audio/voice-config?profile=
    suspend fun getVoiceConfig(
        profile: String? = null,
        beforeSend: () -> Unit = {},
    ): VoiceConfigSnapshot {
        val url = withOptionalProfile("/api/audio/voice-config", profile)
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        val sttObj = obj.optJSONObject("stt")
        val ttsObj = obj.optJSONObject("tts")
        val voiceObj = obj.optJSONObject("voice")
        val modeWire =
            obj.lvString("voice_chat_mode")
                ?: voiceObj?.lvString("voice_chat_mode")
                ?: obj.lvString("mode")
        val sttProvider =
            obj.lvString("stt_provider")
                ?: sttObj?.lvString("provider")
                ?: VoiceSttProvider.LOCAL.wireValue
        val ttsProvider =
            obj.lvString("tts_provider")
                ?: ttsObj?.lvString("provider")
                ?: VoiceTtsProvider.EDGE.wireValue
        val sttList =
            obj.optJSONArray("available_stt_providers")?.toNonBlankStrings()
                ?: sttObj?.optJSONArray("providers")?.toNonBlankStrings()
                ?: VoiceSttProvider.entries.map { it.wireValue }
        val ttsList =
            obj.optJSONArray("available_tts_providers")?.toNonBlankStrings()
                ?: ttsObj?.optJSONArray("providers")?.toNonBlankStrings()
                ?: VoiceTtsProvider.entries.map { it.wireValue }
        val sttCatalog = VoiceSttProvider.fromWire(sttProvider)
        return VoiceConfigSnapshot(
            voiceChatMode = LiveVoiceChatMode.fromWire(modeWire),
            sttProvider = sttProvider,
            ttsProvider = ttsProvider,
            ttsVoice = obj.lvString("tts_voice") ?: ttsObj?.lvString("voice") ?: "",
            elevenLabsVoiceId = obj.lvString("elevenlabs_voice_id") ?: ttsObj?.lvString("voice_id") ?: "",
            geminiLiveModel = obj.lvString("gemini_live_model") ?: voiceObj?.lvString("gemini_model") ?: "",
            sttStreamingSupported =
                obj.optBoolean("stt_streaming", sttObj?.optBoolean("streaming", sttCatalog?.supportsStreaming == true) ?: false),
            ttsStreamingSupported = obj.optBoolean("tts_streaming", ttsObj?.optBoolean("streaming", false) ?: false),
            bargeInSupported = obj.optBoolean("barge_in", voiceObj?.optBoolean("barge_in", true) ?: true),
            wakeWordEnabled = obj.optBoolean("wake_word_enabled", obj.optJSONObject("wake")?.optBoolean("enabled", false) ?: false),
            maxAudioBytes = obj.lvLong("max_audio_bytes") ?: MAX_VOICE_STT_UPLOAD_BYTES,
            availableSttProviders = sttList,
            availableTtsProviders = ttsList,
        )
    }

    // GET /api/audio/voice-live/status?profile=
    suspend fun getLiveStatus(
        profile: String? = null,
        beforeSend: () -> Unit = {},
    ): LiveVoiceStatus {
        val url = withOptionalProfile("/api/audio/voice-live/status", profile)
        return try {
            val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
            // Live v1.0.8 returns {ok, selected, mode, available, reason, model, voice, engines: {gpt-live: {...}, ...}}.
            val enginesObj = obj.optJSONObject("engines")
            val engineStatuses =
                buildMap {
                    if (enginesObj != null) {
                        val keys = enginesObj.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            val row = enginesObj.optJSONObject(key) ?: continue
                            val engineMode = LiveVoiceChatMode.fromWire(key)
                            put(
                                engineMode,
                                LiveVoiceEngineReadiness(
                                    engine = engineMode,
                                    available = row.optBoolean("available", false),
                                    reason = row.lvString("reason") ?: row.lvString("error"),
                                    model = row.lvString("model"),
                                    voice = row.lvString("voice"),
                                ),
                            )
                        }
                    }
                }
            val modesArr = obj.optJSONArray("supported_modes") ?: obj.optJSONArray("modes")
            val supportedModes =
                when {
                    engineStatuses.isNotEmpty() ->
                        (listOf(LiveVoiceChatMode.AUTO, LiveVoiceChatMode.CHAINED) + engineStatuses.keys).distinct()
                    modesArr != null && modesArr.length() > 0 ->
                        modesArr.toNonBlankStrings().map { LiveVoiceChatMode.fromWire(it) }.distinct()
                    else -> LiveVoiceChatMode.entries
                }
            val configuredWire = obj.lvString("selected") ?: obj.lvString("voice_chat_mode") ?: obj.lvString("mode")
            val resolvedWire = obj.lvString("resolved_engine") ?: obj.lvString("engine") ?: obj.lvString("mode")
            LiveVoiceStatus(
                available = obj.optBoolean("available", obj.optBoolean("enabled", false)),
                active = obj.optBoolean("active", obj.lvString("session_id") != null),
                activeSessionId = obj.lvString("session_id") ?: obj.lvString("live_session_id"),
                configuredMode = LiveVoiceChatMode.fromWire(configuredWire),
                resolvedEngine = LiveVoiceChatMode.fromWire(resolvedWire),
                activeModel = obj.lvString("model"),
                bargeInSupported = obj.optBoolean("barge_in", true),
                reason = obj.lvString("reason") ?: obj.lvString("error"),
                supportedModes = supportedModes,
                engineStatuses = engineStatuses,
            )
        } catch (error: ApiException) {
            if (error.httpCode in setOf(404, 405, 501)) {
                LiveVoiceStatus(available = false, reason = "当前服务端暂不支持实时全双工语音")
            } else {
                throw error
            }
        }
    }

    // POST /api/audio/voice-live/session?profile=
    suspend fun createLiveSession(
        request: LiveVoiceSessionRequest,
        profile: String? = null,
        beforeSend: () -> Unit = {},
    ): LiveVoiceSessionGrant {
        val url = withOptionalProfile("/api/audio/voice-live/session", profile)
        // Live v1.0.8 VoiceLiveSessionRequest expects `engine` (gpt-live|grok-live|gemini-live|elevenlabs-live).
        val effectiveEngine =
            (request.engine ?: request.mode).takeIf { it in concreteLiveEngines }
                ?: LiveVoiceChatMode.GPT_LIVE
        val payload =
            JSONObject()
                .put("engine", effectiveEngine.wireValue)
                .put("mode", request.mode.wireValue)
                .put("barge_in", request.bargeIn)
                .put("no_search", request.noSearch)
                .apply {
                    if (request.sdpOffer.isNotEmpty()) put("sdp", request.sdpOffer)
                    if (request.resumeHandle.isNotBlank()) put("resume_handle", request.resumeHandle.trim())
                    request.chatSessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("session_id", it) }
                    request.model?.trim()?.takeIf { it.isNotEmpty() }?.let { put("model", it) }
                    request.voice?.trim()?.takeIf { it.isNotEmpty() }?.let { put("voice", it) }
                    request.sttProvider?.trim()?.takeIf { it.isNotEmpty() }?.let { put("stt_provider", it) }
                    request.ttsProvider?.trim()?.takeIf { it.isNotEmpty() }?.let { put("tts_provider", it) }
                    request.elevenLabsVoiceId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("elevenlabs_voice_id", it) }
                }
        val obj = executeJson(Request.Builder().url(url).post(oneShotJson(payload)), beforeSend)
        val releaseId = obj.lvString("release_id")
        val token = obj.lvString("client_secret") ?: obj.lvString("token") ?: obj.lvString("ephemeral_token")
        val sdpAnswer = obj.optJSONObject("transport")?.lvString("sdp") ?: obj.lvString("sdp")
        val nestedSessionId = obj.optJSONObject("session")?.lvString("id")
        val id =
            releaseId
                ?: nestedSessionId
                ?: obj.lvString("live_session_id")
                ?: obj.lvString("session_id")
                ?: obj.lvString("id")
                ?: if (token != null || sdpAnswer != null || obj.optBoolean("ok", false)) {
                    "live-${UUID.randomUUID()}"
                } else {
                    throw ApiException("服务端未返回实时语音会话 ID", 502)
                }
        val resolvedEngine =
            LiveVoiceChatMode.fromWire(
                obj.lvString("engine") ?: obj.lvString("resolved_engine") ?: obj.lvString("mode") ?: effectiveEngine.wireValue,
            )
        return LiveVoiceSessionGrant(
            liveSessionId = id,
            mode = LiveVoiceChatMode.fromWire(obj.lvString("mode") ?: request.mode.wireValue),
            resolvedEngine = resolvedEngine,
            transportUrl = obj.lvString("ws_url") ?: obj.lvString("rtc_url") ?: obj.lvString("url"),
            ephemeralToken = token,
            model = obj.lvString("model") ?: request.model,
            voice = obj.lvString("voice") ?: request.voice,
            expiresAtMs = obj.lvLong("expires_at") ?: obj.lvLong("expiresAt"),
            bargeInEnabled = obj.optBoolean("barge_in", request.bargeIn),
            releaseId = releaseId,
            sdpAnswer = sdpAnswer,
            greeting = obj.lvString("greeting").orEmpty(),
        )
    }

    // POST /api/audio/voice-live/release?profile=
    suspend fun releaseLiveSession(
        liveSessionId: String,
        profile: String? = null,
        engine: LiveVoiceChatMode = LiveVoiceChatMode.GPT_LIVE,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val cleanId = liveSessionId.trim()
        require(cleanId.isNotEmpty() && cleanId.none(Char::isISOControl)) { "实时语音会话 ID 无效" }
        val effectiveEngine = engine.takeIf { it in concreteLiveEngines } ?: LiveVoiceChatMode.GPT_LIVE
        val url = withOptionalProfile("/api/audio/voice-live/release", profile)
        // Live v1.0.8 VoiceLiveReleaseRequest expects {engine, release_id}.
        val payload =
            JSONObject()
                .put("engine", effectiveEngine.wireValue)
                .put("release_id", cleanId)
        val obj = executeJson(Request.Builder().url(url).post(oneShotJson(payload)), beforeSend)
        val outcome = obj.lvString("outcome")
        return when {
            obj.has("released") -> obj.optBoolean("released", false)
            outcome != null -> outcome !in setOf("unknown", "unconfirmed") && obj.optBoolean("ok", true)
            else -> obj.optBoolean("ok", true)
        }
    }

    // GET /api/audio/voice-live/gemini/models?profile=
    suspend fun listGeminiLiveModels(
        profile: String? = null,
        beforeSend: () -> Unit = {},
    ): List<GeminiLiveModelInfo> {
        val url = withOptionalProfile("/api/audio/voice-live/gemini/models", profile)
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        val arr = obj.optJSONArray("models") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                when (val item = arr.opt(i)) {
                    is String -> {
                        val id = item.trim()
                        if (id.isNotEmpty()) add(GeminiLiveModelInfo(id = id, displayName = id))
                    }
                    is JSONObject -> {
                        val id = item.lvString("id") ?: item.lvString("name") ?: continue
                        val display = item.lvString("display_name") ?: item.lvString("label") ?: id
                        add(
                            GeminiLiveModelInfo(
                                id = id,
                                displayName = display,
                                supportsNativeAudio = item.optBoolean("native_audio", true),
                                recommended = item.optBoolean("recommended", false),
                            ),
                        )
                    }
                }
            }
        }
    }

    // GET /api/audio/elevenlabs/voices?profile=
    suspend fun listElevenLabsVoices(
        profile: String? = null,
        beforeSend: () -> Unit = {},
    ): List<ElevenLabsVoiceOption> {
        val url = withOptionalProfile("/api/audio/elevenlabs/voices", profile)
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        val arr = obj.optJSONArray("voices") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val voiceId = row.lvString("voice_id") ?: row.lvString("id") ?: continue
                val name = row.lvString("name") ?: voiceId
                val labels = row.optJSONObject("labels")
                add(
                    ElevenLabsVoiceOption(
                        voiceId = voiceId,
                        name = name,
                        category = row.lvString("category").orEmpty(),
                        accent = labels?.lvString("accent") ?: row.lvString("accent").orEmpty(),
                        previewUrl = row.lvString("preview_url"),
                    ),
                )
            }
        }
    }

    // POST /api/audio/tts-lease & POST /api/audio/stt-lease
    // Live v1.0.8 {TTS,STT}LeaseRequest requires {"lease": "<surface-id>", "active": bool}.
    suspend fun requestTtsLease(
        provider: String? = null,
        profile: String? = null,
        lease: String = DEFAULT_ANDROID_TTS_LEASE,
        active: Boolean = true,
        beforeSend: () -> Unit = {},
    ): VoiceLeaseGrant = requestAudioLease("/api/audio/tts-lease", lease, active, provider, profile, beforeSend)

    suspend fun requestSttLease(
        provider: String? = null,
        profile: String? = null,
        lease: String = DEFAULT_ANDROID_STT_LEASE,
        active: Boolean = true,
        beforeSend: () -> Unit = {},
    ): VoiceLeaseGrant = requestAudioLease("/api/audio/stt-lease", lease, active, provider, profile, beforeSend)

    private suspend fun requestAudioLease(
        route: String,
        lease: String,
        active: Boolean,
        provider: String?,
        profile: String?,
        beforeSend: () -> Unit,
    ): VoiceLeaseGrant {
        val cleanLease = lease.trim()
        require(cleanLease.isNotEmpty() && cleanLease.none(Char::isISOControl)) { "语音租约标识不能为空" }
        val url = withOptionalProfile(route, profile)
        val body =
            JSONObject()
                .put("lease", cleanLease)
                .put("active", active)
                .apply {
                    provider?.trim()?.takeIf { it.isNotEmpty() }?.let { put("provider", it) }
                }
        val obj = executeJson(Request.Builder().url(url).post(oneShotJson(body)), beforeSend)
        return VoiceLeaseGrant(
            leaseId = obj.lvString("lease") ?: obj.lvString("lease_id") ?: obj.lvString("id") ?: cleanLease,
            provider = obj.lvString("provider") ?: provider.orEmpty(),
            token = obj.lvString("token") ?: obj.lvString("client_secret"),
            endpoint = obj.lvString("endpoint") ?: obj.lvString("ws_url") ?: obj.lvString("url"),
            expiresAtMs = obj.lvLong("expires_at") ?: obj.lvLong("expiresAt"),
            active = obj.optBoolean("active", active),
            action = obj.lvString("action"),
            error = obj.lvString("error"),
        )
    }

    private fun withOptionalProfile(
        route: String,
        profile: String?,
    ): HttpUrl {
        val builder = requireNotNull(origin.resolve(route)).newBuilder()
        profile?.trim()?.takeIf { it.isNotEmpty() }?.let { clean ->
            require(nativeProfileName.matches(clean) && clean !in setOf("all", "current")) { "无效的 Agent 名称" }
            builder.addQueryParameter("profile", clean)
        }
        return builder.build()
    }

    private fun oneShotJson(body: JSONObject) =
        OneShotRequestBody(body.toString().encodeToByteArray(), liveVoiceJsonMediaType)

    private suspend fun executeJson(
        builder: Request.Builder,
        beforeSend: () -> Unit,
    ): JSONObject {
        val request =
            builder
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeSend))
                .build()
        val isWrite = request.method in setOf("POST", "PUT", "DELETE", "PATCH")
        beforeSend()
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        if (e is NativeWriteGuardAbortedException) {
                            continuation.resumeWith(Result.failure(e.originalCause))
                            return
                        }
                        continuation.resumeWith(
                            Result.failure(
                                ApiException(
                                    message = if (isWrite) "语音操作结果尚未确认，请刷新核对" else "语音服务暂不可用",
                                    retryable = !isWrite,
                                    maybeAccepted = isWrite,
                                ),
                            ),
                        )
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use { resp ->
                                    if (!resp.isSuccessful) {
                                        val errBody = runCatching { resp.peekBody(8192L).string() }.getOrDefault("")
                                        val detail =
                                            runCatching {
                                                val errObj = StrictJsonReader(errBody).read() as? JSONObject
                                                errObj?.lvString("detail")
                                                    ?: errObj?.optJSONObject("detail")?.lvString("message")
                                                    ?: errObj?.lvString("error")
                                                    ?: errObj?.lvString("message")
                                            }.getOrNull()
                                        throw ApiException(
                                            message =
                                                detail
                                                    ?.let(::sanitizeFreeTextHostPaths)
                                                    ?.takeIf { it.isNotBlank() }
                                                    ?.take(240)
                                                    ?: httpMessage(resp.code),
                                            httpCode = resp.code,
                                            retryable = resp.code == 429 || (resp.code in 500..599 && resp.code != 501),
                                        )
                                    }
                                    val source = resp.body.source()
                                    if (resp.body.contentLength() > MAX_LIVE_VOICE_HTTP_BYTES ||
                                        source.request(MAX_LIVE_VOICE_HTTP_BYTES + 1)
                                    ) {
                                        throw ApiException("语音配置响应过大", 502)
                                    }
                                    val raw =
                                        Charsets.UTF_8
                                            .newDecoder()
                                            .decode(ByteBuffer.wrap(source.readByteArray()))
                                            .toString()
                                    if (raw.isBlank()) {
                                        JSONObject().put("ok", true)
                                    } else {
                                        StrictJsonReader(raw).read() as? JSONObject
                                            ?: throw ApiException("语音服务返回格式无效", 502)
                                    }
                                }
                            }.recoverCatching { err ->
                                when (err) {
                                    is ApiException -> throw err
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw ApiException("语音服务返回格式无效", 502)
                                    is IOException -> throw ApiException("读取语音服务响应失败", 503, retryable = true)
                                    else -> throw err
                                }
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
        }
    }
}

private fun JSONObject.lvString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
}

private fun JSONObject.lvLong(key: String): Long? {
    if (!has(key) || isNull(key)) return null
    val raw = opt(key)
    return when (raw) {
        is Long -> raw
        is Int -> raw.toLong()
        is Double -> if (raw.isFinite()) raw.toLong() else null
        is Number -> raw.toLong()
        else -> null
    }
}

private fun org.json.JSONArray.toNonBlankStrings(): List<String> =
    buildList {
        for (i in 0 until length()) {
            (opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }
    }
