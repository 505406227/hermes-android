package app.hermes.android

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.provider.Settings
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

internal const val ACTION_ANDROID_TTS_SETTINGS: String = "com.android.settings.TTS_SETTINGS"
internal const val DEFAULT_ANDROID_TTS_LEASE: String = "android:conversation"
internal const val DEFAULT_ANDROID_STT_LEASE: String = "android:voice-input"
internal const val DEFAULT_LIVE_OUTPUT_RATE: Int = 24_000
internal const val MAX_VOICE_STT_UPLOAD_BYTES: Long = 25L * 1024L * 1024L
private const val MAX_LIVE_VOICE_HTTP_BYTES: Long = 2L * 1024L * 1024L
private const val MAX_LIVE_WS_TEXT_BYTES: Int = 256 * 1024
private const val MAX_LIVE_WS_QUEUE_BYTES: Long = 256L * 1024L
private const val CHAINED_SPEECH_RMS_THRESHOLD: Double = 450.0
private const val CHAINED_SILENCE_COMMIT_MS: Long = 900L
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

        fun fromWire(value: String?): LiveVoiceChatMode = value?.trim()?.lowercase(Locale.ROOT)?.let(byWire::get) ?: AUTO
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
    val sessionUpdateJson: String? = null,
) {
    override fun toString(): String =
        "LiveVoiceSessionGrant(id=$liveSessionId, mode=${mode.wireValue}, engine=${resolvedEngine.wireValue}, token=redacted)"

    companion object {
        fun chained(
            bargeInEnabled: Boolean = true,
            greeting: String = "",
        ): LiveVoiceSessionGrant =
            LiveVoiceSessionGrant(
                liveSessionId = "chained-${UUID.randomUUID()}",
                mode = LiveVoiceChatMode.CHAINED,
                resolvedEngine = LiveVoiceChatMode.CHAINED,
                bargeInEnabled = bargeInEnabled,
                greeting = greeting,
            )
    }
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

    // Audio may precede the first caption. Remember the interrupted turn's place
    // even if the user has already started dictating the next question.
    private data class InterruptedReply(
        val responseId: String?,
        val anchorId: String?,
        var captionId: String?,
    )

    private var speakingId: String? = null
    private var interrupted: InterruptedReply? = null
    private val interruptedById = linkedMapOf<String, InterruptedReply>()
    private val captionLog = mutableListOf<LiveVoiceCaption>()
    val captions: List<LiveVoiceCaption> get() = captionLog.toList()

    fun beginConnecting() {
        activeGrant = null
        captionLog.clear()
        speakingId = null
        interrupted = null
        interruptedById.clear()
        bargeInCount = 0
        phase = LiveVoiceCallPhase.CONNECTING
    }

    fun onSessionEstablished(grant: LiveVoiceSessionGrant) {
        if (phase != LiveVoiceCallPhase.CONNECTING) beginConnecting()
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
        speakingId = null
        upsertLiveCaption(LiveCaptionSpeaker.USER, clean, isFinal = true)
        if (phase != LiveVoiceCallPhase.ENDED && phase != LiveVoiceCallPhase.ERROR) {
            phase = LiveVoiceCallPhase.THINKING
        }
    }

    fun onAssistantSpeechChunk(
        text: String,
        isFinal: Boolean = false,
        responseId: String? = null,
    ) {
        val clean = text.trim()
        if (activeGrant == null || clean.isEmpty() || phase == LiveVoiceCallPhase.ERROR) return
        val cancelled =
            interruptedById[responseId]
                ?: interrupted?.takeIf { phase == LiveVoiceCallPhase.INTERRUPTED_BARGE_IN }
        if (cancelled != null) {
            if (responseId != null && cancelled.responseId != null && responseId != cancelled.responseId) return
            val slot = captionLog.indexOfLast { it.id == (cancelled.captionId ?: cancelled.anchorId) }
            if (slot < 0) return
            if (cancelled.captionId == null) {
                val caption =
                    LiveVoiceCaption(
                        id = UUID.randomUUID().toString(),
                        speaker = LiveCaptionSpeaker.ASSISTANT,
                        text = clean,
                        interrupted = true,
                        timestampMs = clock(),
                    )
                captionLog.add(slot + 1, caption)
                cancelled.captionId = caption.id
                trimCaptions()
            } else {
                val old = captionLog[slot]
                val updated = if (isFinal || clean.startsWith(old.text)) clean else old.text + text
                captionLog[slot] = old.copy(text = updated)
            }
            return
        }
        speakingId = if (isFinal) null else responseId ?: speakingId
        phase = if (isFinal) LiveVoiceCallPhase.LISTENING else LiveVoiceCallPhase.SPEAKING
        upsertLiveCaption(LiveCaptionSpeaker.ASSISTANT, clean, isFinal = isFinal)
    }

    fun wasInterrupted(responseId: String?): Boolean = responseId != null && responseId in interruptedById

    fun markAssistantSpeaking(responseId: String? = null): Boolean {
        if (activeGrant == null ||
            phase == LiveVoiceCallPhase.ENDED ||
            phase == LiveVoiceCallPhase.ERROR ||
            phase == LiveVoiceCallPhase.INTERRUPTED_BARGE_IN ||
            wasInterrupted(responseId)
        ) {
            return false
        }
        speakingId = responseId ?: speakingId
        phase = LiveVoiceCallPhase.SPEAKING
        return true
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
        val last = captionLog.lastOrNull()
        val partial = last?.takeIf { it.speaker == LiveCaptionSpeaker.ASSISTANT && !it.isFinal }
        val cancelled = InterruptedReply(speakingId, last?.id, partial?.id)
        interrupted = cancelled
        cancelled.responseId?.let { id ->
            interruptedById[id] = cancelled
            if (interruptedById.size > MAX_CAPTIONS) interruptedById.remove(interruptedById.keys.first())
        }
        speakingId = null
        if (partial != null) {
            captionLog[captionLog.lastIndex] = partial.copy(isFinal = true, interrupted = true)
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
        while (captionLog.size > MAX_CAPTIONS) {
            captionLog.removeAt(0)
        }
    }

    private companion object {
        const val MAX_CAPTIONS = 120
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
                    request.chatSessionId
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { put("session_id", it) }
                    request.model
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { put("model", it) }
                    request.voice
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { put("voice", it) }
                    request.sttProvider
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { put("stt_provider", it) }
                    request.ttsProvider
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { put("tts_provider", it) }
                    request.elevenLabsVoiceId
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { put("elevenlabs_voice_id", it) }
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
            sessionUpdateJson = obj.optJSONObject("session_update")?.toString(),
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

    // PUT /api/config?profile= — persists voice mode, STT/TTS providers, Gemini model, ElevenLabs voice.
    suspend fun updateVoiceConfig(
        mode: LiveVoiceChatMode? = null,
        sttProvider: String? = null,
        ttsProvider: String? = null,
        geminiModel: String? = null,
        elevenLabsVoiceId: String? = null,
        profile: String? = null,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val voicePatch = JSONObject()
        mode?.let { voicePatch.put("voice_chat_mode", it.wireValue) }
        geminiModel?.trim()?.takeIf { it.isNotEmpty() }?.let { model ->
            voicePatch.put("gemini_live", JSONObject().put("model", model))
        }
        val sttPatch = JSONObject()
        sttProvider?.trim()?.takeIf { it.isNotEmpty() }?.let { sttPatch.put("provider", it) }
        val ttsPatch = JSONObject()
        ttsProvider?.trim()?.takeIf { it.isNotEmpty() }?.let { ttsPatch.put("provider", it) }
        elevenLabsVoiceId?.trim()?.takeIf { it.isNotEmpty() }?.let { voiceId ->
            ttsPatch.put("elevenlabs", JSONObject().put("voice_id", voiceId))
        }
        val configPatch =
            JSONObject().apply {
                if (voicePatch.length() > 0) put("voice", voicePatch)
                if (sttPatch.length() > 0) put("stt", sttPatch)
                if (ttsPatch.length() > 0) put("tts", ttsPatch)
            }
        if (configPatch.length() == 0) return true
        val url = withOptionalProfile("/api/config", profile)
        val payload =
            JSONObject()
                .put("config", configPatch)
                .apply {
                    profile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("profile", it) }
                }
        val obj = executeJson(Request.Builder().url(url).put(oneShotJson(payload)), beforeSend)
        return obj.optBoolean("ok", true)
    }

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

    private fun oneShotJson(body: JSONObject) = OneShotRequestBody(body.toString().encodeToByteArray(), liveVoiceJsonMediaType)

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

private fun JSONArray.toNonBlankStrings(): List<String> =
    buildList {
        for (i in 0 until length()) {
            (opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }
    }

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

internal fun isAllowedLiveVoiceTransportUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty() || trimmed.any(Char::isISOControl)) return false
    val normalizedHttp =
        when {
            trimmed.startsWith("wss://", ignoreCase = true) -> "https://" + trimmed.substring(6)
            trimmed.startsWith("ws://", ignoreCase = true) -> "http://" + trimmed.substring(5)
            trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true) -> trimmed
            else -> return false
        }
    val parsed = normalizedHttp.toHttpUrlOrNull() ?: return false
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
    if (parsed.isHttps) return true
    val rootOrigin =
        parsed
            .newBuilder()
            .encodedPath("/")
            .query(null)
            .fragment(null)
            .build()
    return isAllowedWorkspaceOrigin(rootOrigin)
}

internal fun liveVoiceInputSampleRate(engine: LiveVoiceChatMode): Int =
    if (engine == LiveVoiceChatMode.ELEVENLABS_LIVE) DEFAULT_LIVE_OUTPUT_RATE else LIVE_INPUT_RATE

internal fun buildDirectLiveWebSocketRequest(grant: LiveVoiceSessionGrant): Request {
    val rawUrl = grant.transportUrl?.trim().orEmpty()
    if (!isAllowedLiveVoiceTransportUrl(rawUrl)) {
        throw ApiException("实时语音传输地址不受信任或格式无效", 400)
    }
    val token = grant.ephemeralToken?.trim()?.takeIf { it.isNotEmpty() && it.none(Char::isISOControl) }
    var targetUrl = rawUrl
    val builder = Request.Builder().header("Cache-Control", "no-store")
    when (grant.resolvedEngine) {
        LiveVoiceChatMode.GEMINI_LIVE -> {
            if (token != null &&
                !rawUrl.contains("access_token=", ignoreCase = true) &&
                !rawUrl.contains("key=", ignoreCase = true)
            ) {
                val sep = if ('?' in rawUrl) '&' else '?'
                val encoded = URLEncoder.encode(token, Charsets.UTF_8.name())
                targetUrl = "$rawUrl${sep}access_token=$encoded"
            }
        }
        LiveVoiceChatMode.ELEVENLABS_LIVE -> {
            if (token != null) {
                builder.header("Sec-WebSocket-Protocol", "realtime, openai-insecure-api-key.$token")
            }
        }
        LiveVoiceChatMode.GROK_LIVE -> {
            if (token != null) {
                builder.header("Sec-WebSocket-Protocol", "xai-client-secret.$token")
                builder.header("Authorization", "Bearer $token")
            }
        }
        else -> {
            if (token != null &&
                !rawUrl.contains("key=", ignoreCase = true) &&
                !rawUrl.contains("token=", ignoreCase = true)
            ) {
                builder.header("Authorization", "Bearer $token")
            }
        }
    }
    return builder.url(targetUrl).build()
}

internal fun encodeLiveVoiceAudioFrame(
    engine: LiveVoiceChatMode,
    pcm16: ByteArray,
    sampleRate: Int = liveVoiceInputSampleRate(engine),
): String {
    val b64 = Base64.getEncoder().encodeToString(pcm16)
    return when (engine) {
        LiveVoiceChatMode.GEMINI_LIVE ->
            JSONObject()
                .put(
                    "realtimeInput",
                    JSONObject().put(
                        "mediaChunks",
                        JSONArray().put(
                            JSONObject()
                                .put("mimeType", "audio/pcm;rate=$sampleRate")
                                .put("data", b64),
                        ),
                    ),
                ).toString()
        else ->
            // OpenAI Realtime GA wire protocol used by GPT-Live, Grok Live, and v1.0.8 ElevenLabs Realtime.
            JSONObject()
                .put("type", "input_audio_buffer.append")
                .put("audio", b64)
                .toString()
    }
}

internal fun encodeLiveVoiceBargeInFrame(engine: LiveVoiceChatMode): String =
    when (engine) {
        LiveVoiceChatMode.GEMINI_LIVE ->
            JSONObject().put("clientContent", JSONObject().put("turnComplete", true)).toString()
        LiveVoiceChatMode.CHAINED ->
            JSONObject().put("stop", true).toString()
        else ->
            JSONObject().put("type", "response.cancel").toString()
    }

internal sealed interface LiveVoiceInboundEvent {
    data class AudioPcm(
        val bytes: ByteArray,
        val responseId: String? = null,
    ) : LiveVoiceInboundEvent

    data class UserTranscript(
        val text: String,
        val isFinal: Boolean,
    ) : LiveVoiceInboundEvent

    data class AssistantTranscript(
        val text: String,
        val isFinal: Boolean,
        val responseId: String? = null,
    ) : LiveVoiceInboundEvent

    data object SpeechStarted : LiveVoiceInboundEvent

    data class TurnComplete(
        val responseId: String? = null,
    ) : LiveVoiceInboundEvent

    data class Error(
        val message: String,
    ) : LiveVoiceInboundEvent
}

internal fun parseLiveVoiceInboundTextFrame(text: String): List<LiveVoiceInboundEvent> {
    if (text.length > MAX_LIVE_WS_TEXT_BYTES) return emptyList()
    val obj = runCatching { StrictJsonReader(text).read() as? JSONObject }.getOrNull() ?: return emptyList()
    val events = mutableListOf<LiveVoiceInboundEvent>()

    // 1. Gemini Live serverContent envelope
    val serverContent = obj.optJSONObject("serverContent")
    if (serverContent != null) {
        if (serverContent.optBoolean("interrupted", false)) {
            events.add(LiveVoiceInboundEvent.SpeechStarted)
        }
        serverContent.optJSONObject("inputTranscription")?.lvString("text")?.let {
            events.add(LiveVoiceInboundEvent.UserTranscript(it, isFinal = false))
        }
        serverContent.optJSONObject("outputTranscription")?.lvString("text")?.let {
            events.add(LiveVoiceInboundEvent.AssistantTranscript(it, isFinal = false))
        }
        val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                part.optJSONObject("inlineData")?.lvString("data")?.let(::decodeBase64Safe)?.let { pcm ->
                    if (pcm.isNotEmpty()) events.add(LiveVoiceInboundEvent.AudioPcm(pcm))
                }
                part.lvString("text")?.let { caption ->
                    events.add(LiveVoiceInboundEvent.AssistantTranscript(caption, isFinal = false))
                }
            }
        }
        if (serverContent.optBoolean("turnComplete", false)) {
            events.add(LiveVoiceInboundEvent.TurnComplete())
        }
        if (events.isNotEmpty()) return events
    }

    // 2. OpenAI / Grok Realtime / ElevenLabs Realtime / generic live WS frames
    val responseId = obj.lvString("response_id") ?: obj.optJSONObject("response")?.lvString("id")
    when (obj.lvString("type")) {
        "response.audio.delta", "response.output_audio.delta" -> {
            val b64 = obj.lvString("delta") ?: obj.lvString("audio")
            b64?.let(::decodeBase64Safe)?.takeIf { it.isNotEmpty() }?.let {
                events.add(LiveVoiceInboundEvent.AudioPcm(it, responseId))
            }
        }
        "audio" -> {
            val b64 = obj.optJSONObject("audio_event")?.lvString("audio_base_64") ?: obj.lvString("audio")
            b64?.let(::decodeBase64Safe)?.takeIf { it.isNotEmpty() }?.let {
                events.add(LiveVoiceInboundEvent.AudioPcm(it, responseId))
            }
        }
        "response.audio_transcript.delta", "response.output_audio_transcript.delta", "assistant_delta" -> {
            (obj.lvString("delta") ?: obj.lvString("text"))?.let {
                events.add(LiveVoiceInboundEvent.AssistantTranscript(it, isFinal = false, responseId = responseId))
            }
        }
        "response.audio_transcript.done", "response.output_audio_transcript.done", "assistant_final" -> {
            (obj.lvString("transcript") ?: obj.lvString("text"))?.let {
                events.add(LiveVoiceInboundEvent.AssistantTranscript(it, isFinal = true, responseId = responseId))
            }
        }
        "agent_response" -> {
            (obj.optJSONObject("agent_response_event")?.lvString("agent_response") ?: obj.lvString("text"))?.let {
                events.add(LiveVoiceInboundEvent.AssistantTranscript(it, isFinal = true, responseId = responseId))
            }
        }
        "conversation.item.input_audio_transcription.delta", "input_transcript.delta", "partial" -> {
            (obj.lvString("delta") ?: obj.lvString("text"))?.let {
                events.add(LiveVoiceInboundEvent.UserTranscript(it, isFinal = false))
            }
        }
        "conversation.item.input_audio_transcription.completed", "input_transcript.added", "final" -> {
            (obj.lvString("transcript") ?: obj.lvString("text"))?.let {
                events.add(LiveVoiceInboundEvent.UserTranscript(it, isFinal = true))
            }
        }
        "user_transcript" -> {
            (obj.optJSONObject("user_transcription_event")?.lvString("user_transcript") ?: obj.lvString("text"))?.let {
                events.add(LiveVoiceInboundEvent.UserTranscript(it, isFinal = true))
            }
        }
        "input_audio_buffer.speech_started", "interruption" -> {
            events.add(LiveVoiceInboundEvent.SpeechStarted)
        }
        "response.done", "end" -> {
            events.add(LiveVoiceInboundEvent.TurnComplete(responseId))
        }
        "error" -> {
            val msg =
                obj.optJSONObject("error")?.lvString("message")
                    ?: obj.lvString("message")
                    ?: obj.lvString("detail")
                    ?: "实时语音通道返回错误"
            events.add(LiveVoiceInboundEvent.Error(sanitizeFreeTextHostPaths(msg).take(240)))
        }
    }
    return events
}

private fun decodeBase64Safe(raw: String): ByteArray? = runCatching { Base64.getDecoder().decode(raw) }.getOrNull()

internal fun computePcm16Rms(pcm16: ByteArray): Double {
    val samples = pcm16.size / 2
    if (samples <= 0) return 0.0
    var sumSquares = 0.0
    var i = 0
    while (i + 1 < pcm16.size) {
        val lo = pcm16[i].toInt() and 0xFF
        val hi = pcm16[i + 1].toInt()
        val sample = ((hi shl 8) or lo).toShort().toDouble()
        sumSquares += sample * sample
        i += 2
    }
    return sqrt(sumSquares / samples)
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
            scope.launch(Dispatchers.IO) {
                try {
                    val router = audioRouterFactory()
                    audioRouterRef.set(router)
                    router.acquire(speakerphoneFlag.get())

                    val capture = captureFactory(liveVoiceInputSampleRate(grant.resolvedEngine))
                    captureRef.set(capture)

                    val useDirectWs =
                        grant.resolvedEngine != LiveVoiceChatMode.CHAINED &&
                            !grant.transportUrl.isNullOrBlank()
                    if (useDirectWs) {
                        val playback = playbackFactory(DEFAULT_LIVE_OUTPUT_RATE)
                        playbackRef.set(playback)
                        runDirectLiveWebSocket(grant, profile, capture, playback)
                    } else {
                        runChainedVoiceLoop(grant, profile, chatSessionId, capture)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (security: SecurityException) {
                    failSession("未获得麦克风录音权限，请在系统设置中开启权限后重试")
                } catch (err: Exception) {
                    val msg =
                        err.message
                            ?.let(::sanitizeFreeTextHostPaths)
                            ?.takeIf { it.isNotBlank() }
                            ?.take(200)
                            ?: "实时语音传输异常"
                    failSession(msg)
                } finally {
                    transportConnectedFlag.set(false)
                    closeMediaHandlesOnly()
                    synchronized(controllerLock) { publishLocked() }
                }
            }
        activeJob.set(job)
    }

    fun setMuted(muted: Boolean) {
        mutedFlag.set(muted)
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
                    grant.sessionUpdateJson?.takeIf { it.isNotBlank() }?.let { update ->
                        webSocket.send(update)
                    }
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
                    handleInboundEvent(LiveVoiceInboundEvent.AudioPcm(bytes.toByteArray()), playback)
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String,
                ) {
                    if (closed.get()) return
                    val events = parseLiveVoiceInboundTextFrame(text)
                    for (ev in events) {
                        handleInboundEvent(ev, playback)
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
            while (currentCoroutineContext().isActive && !closed.get() && !closedSignal.isCompleted) {
                capture.captureProblem()?.let { problem ->
                    throw IOException(problem)
                }
                val chunk = capture.read()
                if (chunk == null || chunk.isEmpty()) {
                    delay(20L)
                    continue
                }
                if (!mutedFlag.get() && ws.queueSize() <= MAX_LIVE_WS_QUEUE_BYTES) {
                    val encoded = encodeLiveVoiceAudioFrame(grant.resolvedEngine, chunk, capture.sampleRate)
                    if (!ws.send(encoded)) break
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
            }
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
                    failSession(err.message?.let(::sanitizeFreeTextHostPaths) ?: "生成语音回复失败")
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
                            val err = frame.data.lvString("message") ?: "语音转写失败"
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
                requireNotNull(origin.resolve("/api/audio/transcribe-stream"))
                    .newBuilder()
                    .addQueryParameter("profile", profile)
                    .addQueryParameter("purpose", "conversation")
                    .build()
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
                            throw ApiException(msg.lvString("message") ?: "语音转写失败", 502)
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
        val url =
            requireNotNull(origin.resolve("/api/audio/speak-stream"))
                .newBuilder()
                .addQueryParameter("profile", profile)
                .build()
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
