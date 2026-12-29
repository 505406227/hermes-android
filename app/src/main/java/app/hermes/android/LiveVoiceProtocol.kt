package app.hermes.android

import androidx.compose.runtime.Immutable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.Locale
import java.util.UUID
import kotlin.math.sqrt

internal const val ACTION_ANDROID_TTS_SETTINGS: String = "com.android.settings.TTS_SETTINGS"
internal const val DEFAULT_ANDROID_TTS_LEASE: String = "android:conversation"
internal const val DEFAULT_ANDROID_STT_LEASE: String = "android:voice-input"
internal const val DEFAULT_LIVE_OUTPUT_RATE: Int = 24_000
internal const val NOUS_LIVE_MODEL: String = "gpt-live-1.2"
internal val GPT_LIVE_MODELS: List<String> = listOf("gpt-live-1.2", "gpt-live-1.1", "gpt-live-1")
internal const val MAX_VOICE_STT_UPLOAD_BYTES: Long = 25L * 1024L * 1024L
internal const val MAX_LIVE_SDP_BYTES: Int = 256 * 1024
internal const val FRAMELESS_APPEND_MAX_BYTES: Int = 500
internal const val LIVE_CONTEXT_MAX_CHARS: Int = 6_000
internal const val ELEVENLABS_KEEPALIVE_MS: Long = 45_000L
internal const val ELEVENLABS_SESSION_LIMIT_MS: Long = 600_000L
internal const val MAX_LIVE_WS_TEXT_BYTES: Int = 256 * 1024
internal const val MAX_LIVE_WS_QUEUE_BYTES: Long = 256L * 1024L

internal val concreteLiveEngines: Set<LiveVoiceChatMode> =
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
        private val aliases =
            mapOf(
                "gptlive" to GPT_LIVE,
                "live" to GPT_LIVE,
                "openai" to GPT_LIVE,
                "grok" to GROK_LIVE,
                "groklive" to GROK_LIVE,
                "grok-voice" to GROK_LIVE,
                "xai" to GROK_LIVE,
                "geminilive" to GEMINI_LIVE,
                "gemini" to GEMINI_LIVE,
                "elevenlabs" to ELEVENLABS_LIVE,
                "elevenlabslive" to ELEVENLABS_LIVE,
                "eleven-live" to ELEVENLABS_LIVE,
                "11labs" to ELEVENLABS_LIVE,
            )

        fun normalizeWire(value: String?): LiveVoiceChatMode? {
            val word = value?.trim()?.lowercase(Locale.ROOT)?.replace('_', '-') ?: return null
            if (word.isEmpty()) return null
            return byWire[word] ?: aliases[word]
        }

        fun fromWire(value: String?): LiveVoiceChatMode = normalizeWire(value) ?: AUTO
    }
}

/** Upstream `speech/voice/live_auth.py` `voice.<engine>.auth` selector. */
internal enum class LiveVoiceAuthMode(
    val wireValue: String,
    val label: String,
) {
    AUTO("auto", "自动选择凭据"),
    SUBSCRIPTION("subscription", "订阅账号"),
    API_KEY("api_key", "API 密钥"),
    NOUS("nous", "Nous 点数"),
    ;

    companion object {
        private val byWire = entries.associateBy { it.wireValue }

        fun fromWire(value: String?): LiveVoiceAuthMode? = value?.trim()?.lowercase(Locale.ROOT)?.let(byWire::get)
    }
}

/** Upstream `speech/voice/live_auth.py` `KIND_*` credential category. */
internal enum class LiveVoiceCredentialKind(
    val wireValue: String,
    val label: String,
) {
    SUBSCRIPTION("subscription", "订阅账号"),
    API_KEY("api_key", "API 密钥"),
    NOUS("nous", "Nous 点数"),
    ;

    companion object {
        private val byWire = entries.associateBy { it.wireValue }

        fun fromWire(value: String?): LiveVoiceCredentialKind? = value?.trim()?.lowercase(Locale.ROOT)?.let(byWire::get)
    }
}

/** Upstream `speech/voice/live.py::gpt_live_status` `nous_login` readiness state. */
internal enum class LiveVoiceNousLoginState(
    val wireValue: String,
) {
    READY("ready"),
    REFRESH("refresh"),
    ;

    companion object {
        fun fromWire(value: String?): LiveVoiceNousLoginState? =
            when (value?.trim()?.lowercase(Locale.ROOT)) {
                "ready" -> READY
                "refresh" -> REFRESH
                else -> null
            }
    }
}

/** Upstream `apps/desktop/src/lib/voice-live-wire.ts` GPT-Live data-channel dialect. */
internal enum class LiveWireProtocol(
    val wireValue: String,
) {
    LIVE("live"),
    FRAMELESS_BIDI("frameless_bidi"),
    ;

    companion object {
        fun fromWire(value: String?): LiveWireProtocol =
            if (value?.trim()?.equals("frameless_bidi", ignoreCase = true) == true) FRAMELESS_BIDI else LIVE
    }
}

/** Upstream `speech/voice/live.py` `RELEASE_*` hang-up receipt states. */
internal enum class LiveVoiceReleaseOutcome(
    val wireValue: String,
) {
    CONFIRMED("confirmed"),
    HANDED_OFF("handed_off"),
    UNCONFIRMED("unconfirmed"),
    UNKNOWN("unknown"),
    ;

    val settledOnGateway: Boolean
        get() = this == CONFIRMED || this == HANDED_OFF

    companion object {
        fun fromWire(value: String?): LiveVoiceReleaseOutcome =
            when (value?.trim()?.lowercase(Locale.ROOT)) {
                "confirmed" -> CONFIRMED
                "handed_off" -> HANDED_OFF
                "unconfirmed" -> UNCONFIRMED
                "unknown" -> UNKNOWN
                else -> UNKNOWN
            }
    }
}

/** Exact moment at which starting a mode incurs vendor usage/billing under Hermes v1.0.8. */
internal enum class LiveVoiceBillingTiming(
    val label: String,
) {
    AT_SESSION_CREATE("发送会话协商即开始计费（不可预热）"),
    AT_MEDIA_CONNECT("建立实时语音连接后开始计费"),
    PER_TURN_PIPELINE("按每轮转写、对话与朗读实际调用计费"),
}

/** Shared hand-off tool vocabulary (`speech/voice/live_policy.py::LIVE_TOOLS`). */
internal enum class LiveVoiceToolAction(
    val toolName: String,
    val argumentKey: String?,
    val ackStatus: String,
) {
    ASK("ask_hermes", "request", "working"),
    STEER("steer_hermes", "message", "steered"),
    CANCEL("cancel_hermes", null, "cancelled"),
    ;

    companion object {
        private val byName = entries.associateBy { it.toolName }

        fun fromToolName(name: String?): LiveVoiceToolAction? = name?.trim()?.let(byName::get)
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
internal data class LiveVoiceCredentialSummary(
    val subscription: Boolean = false,
    val apiKey: Boolean = false,
    val nous: Boolean? = null,
)

@Immutable
internal data class LiveVoiceAuthFallback(
    val reason: String,
    val from: LiveVoiceCredentialKind,
    val to: LiveVoiceCredentialKind,
    val detail: String = "",
) {
    override fun toString(): String = "LiveVoiceAuthFallback(reason=$reason, from=${from.wireValue}, to=${to.wireValue})"
}

@Immutable
internal data class LiveVoiceReleaseReceipt(
    val outcome: LiveVoiceReleaseOutcome,
    val usageSeconds: Double? = null,
    val hasUsagePayload: Boolean = false,
    val legacyReleased: Boolean = false,
) {
    val settled: Boolean get() = outcome.settledOnGateway || legacyReleased

    override fun toString(): String = "LiveVoiceReleaseReceipt(outcome=${outcome.wireValue}, usageSeconds=${usageSeconds ?: "none"})"
}

/** Structured `502` from `web_routers/audio.py` when a vendor rejects a specific configured key. */
internal class LiveVoiceApiKeyRejectedException(
    message: String,
    val keyName: String,
    httpCode: Int = 502,
) : ApiException(message = message, httpCode = httpCode, retryable = false) {
    override fun toString(): String = "LiveVoiceApiKeyRejectedException(httpCode=$httpCode, keyName=$keyName)"
}

/** Seed history item matching `apps/desktop/src/lib/voice-live.ts::LiveHistoryMessage`. */
@Immutable
internal data class LiveHistoryMessage(
    val role: String,
    val text: String,
) {
    fun toWireJson(): JSONObject {
        val normalizedRole =
            when (role.trim().lowercase(Locale.ROOT)) {
                "assistant" -> "assistant"
                "developer" -> "developer"
                else -> "user"
            }
        val contentType = if (normalizedRole == "assistant") "output_text" else "input_text"
        val cleanText = text.replace(Regex("\\s+"), " ").trim().take(1_200)
        return JSONObject()
            .put("type", "message")
            .put("role", normalizedRole)
            .put("content", JSONArray().put(JSONObject().put("type", contentType).put("text", cleanText)))
    }

    override fun toString(): String = "LiveHistoryMessage(role=$role, chars=${text.length})"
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
    val source: String? = null,
    val auth: LiveVoiceAuthMode? = null,
    val credentials: LiveVoiceCredentialSummary? = null,
    val nousLogin: LiveVoiceNousLoginState? = null,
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
    val activeVoice: String? = null,
    val activeSource: String? = null,
    val greetingEnabled: Boolean = true,
    val fromServerStatus: Boolean = false,
    val autoCandidates: List<LiveVoiceChatMode> = emptyList(),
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
    val history: List<LiveHistoryMessage> = emptyList(),
) {
    override fun toString(): String =
        "LiveVoiceSessionRequest(mode=${mode.wireValue}, engine=${engine?.wireValue ?: "unset"}, " +
            "hasSdp=${sdpOffer.isNotEmpty()}, hasResume=${resumeHandle.isNotBlank()}, history=${history.size})"
}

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
    val wireProtocol: LiveWireProtocol = LiveWireProtocol.LIVE,
    val authFallback: LiveVoiceAuthFallback? = null,
    val expiresAtIso: String? = null,
    val resumed: Boolean = false,
    val transportType: String? = null,
) {
    val requiresServerRelease: Boolean
        get() = resolvedEngine == LiveVoiceChatMode.GPT_LIVE && !releaseId.isNullOrBlank()

    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean = expiresAtMs != null && expiresAtMs <= nowMs

    override fun toString(): String =
        "LiveVoiceSessionGrant(mode=${mode.wireValue}, engine=${resolvedEngine.wireValue}, " +
            "protocol=${wireProtocol.wireValue}, hasRelease=${!releaseId.isNullOrBlank()}, " +
            "hasSdp=${!sdpAnswer.isNullOrEmpty()}, token=redacted)"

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
    val description: String = "",
    val conversational: Boolean = true,
)

@Immutable
internal data class ElevenLabsVoiceOption(
    val voiceId: String,
    val name: String,
    val category: String = "",
    val accent: String = "",
    val previewUrl: String? = null,
    val label: String = "",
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
        muted = false
        phase = LiveVoiceCallPhase.CONNECTING
    }

    fun onSessionEstablished(grant: LiveVoiceSessionGrant) {
        if (phase != LiveVoiceCallPhase.CONNECTING) beginConnecting()
        activeGrant = grant
        phase = if (muted) LiveVoiceCallPhase.MUTED else LiveVoiceCallPhase.LISTENING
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
        phase =
            if (isFinal) {
                if (muted) LiveVoiceCallPhase.MUTED else LiveVoiceCallPhase.LISTENING
            } else {
                LiveVoiceCallPhase.SPEAKING
            }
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

// ---------------------------------------------------------------------------
// JSON / Timestamp / Sanitization Helpers
// ---------------------------------------------------------------------------

internal fun JSONObject.lvString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
}

/** Preserves exact bytes (including trailing CRLF required by WebRTC SDP parsers). Never trims. */
internal fun JSONObject.lvRawExactString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val raw = opt(key) as? String ?: return null
    return raw.takeIf { it.isNotEmpty() }
}

internal fun JSONObject.lvLong(key: String): Long? {
    if (!has(key) || isNull(key)) return null
    return when (val raw = opt(key)) {
        is Long -> raw
        is Int -> raw.toLong()
        is Double -> if (raw.isFinite()) raw.toLong() else null
        is Number -> raw.toLong()
        else -> null
    }
}

internal fun JSONObject.lvDouble(key: String): Double? {
    if (!has(key) || isNull(key)) return null
    return when (val raw = opt(key)) {
        is Double -> raw.takeIf(Double::isFinite)
        is Float -> raw.toDouble().takeIf(Double::isFinite)
        is Long -> raw.toDouble()
        is Int -> raw.toDouble()
        is Number -> raw.toDouble().takeIf(Double::isFinite)
        else -> null
    }
}

/** Parses ISO-8601 instants (Gemini), Unix epoch seconds (xAI/ElevenLabs), or epoch milliseconds. */
internal fun parseLiveExpiryMs(raw: Any?): Long? =
    when (raw) {
        null, JSONObject.NULL -> null
        is Long -> normalizeEpochMs(raw)
        is Int -> normalizeEpochMs(raw.toLong())
        is Double -> if (raw.isFinite()) normalizeEpochMs(raw.toLong()) else null
        is Number -> normalizeEpochMs(raw.toLong())
        is String -> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                null
            } else {
                trimmed.toLongOrNull()?.let(::normalizeEpochMs)
                    ?: try {
                        Instant.parse(trimmed).toEpochMilli()
                    } catch (_: DateTimeParseException) {
                        null
                    } catch (_: ArithmeticException) {
                        null
                    }
            }
        }
        else -> null
    }

private fun normalizeEpochMs(value: Long): Long? =
    when {
        value <= 0L -> null
        value < 10_000_000_000L -> value * 1_000L
        else -> value
    }

internal fun JSONArray.toNonBlankStrings(): List<String> =
    buildList {
        for (i in 0 until length()) {
            (opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }
    }

private val sensitiveSecretPattern =
    Regex(
        """(?i)(?:Bearer\s+[A-Za-z0-9._\-+/=]{8,}|AIza[0-9A-Za-z_\-]{16,}|AQ\.[0-9A-Za-z_\-.]{16,}|""" +
            """sk-[A-Za-z0-9_\-]{12,}|(?:access_token|api_key|client_secret|token|key)=[^&\s"']+)""",
    )
private val sensitiveSdpPattern = Regex("""(?s)v=0\r?\n.*""")

/** Scrubs host paths, bearer/API keys, query tokens, and SDP blocks before surfacing to UI or logs. */
internal fun sanitizeLiveVoiceErrorMessage(raw: String): String {
    val noSdp = sensitiveSdpPattern.replace(raw, "[sdp redacted]")
    val noSecret = sensitiveSecretPattern.replace(noSdp, "[redacted]")
    return sanitizeFreeTextHostPaths(noSecret).trim().take(240)
}

// ---------------------------------------------------------------------------
// GPT-Live Dual-Dialect Wire Codec (`apps/desktop/src/lib/voice-live-wire.ts`)
// ---------------------------------------------------------------------------

/** UTF-8-safe chunking so every `frameless_bidi` append stays within 500 bytes without splitting code points. */
internal fun chunkUtf8ForFrameless(
    text: String,
    maxBytes: Int = FRAMELESS_APPEND_MAX_BYTES,
): List<String> {
    require(maxBytes >= 4)
    if (text.isEmpty()) return emptyList()
    val chunks = mutableListOf<String>()
    val current = StringBuilder()
    var bytes = 0
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        val charCount = Character.charCount(cp)
        val utf8Size =
            when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
        if (bytes + utf8Size > maxBytes && current.isNotEmpty()) {
            chunks.add(current.toString())
            current.setLength(0)
            bytes = 0
        }
        current.appendCodePoint(cp)
        bytes += utf8Size
        i += charCount
    }
    if (current.isNotEmpty()) chunks.add(current.toString())
    return chunks
}

/** Translates Live API client events into either `live` or Codex `frameless_bidi` wire frames. */
internal fun encodeGptLiveClientEvent(
    protocol: LiveWireProtocol,
    event: JSONObject,
): List<JSONObject> {
    if (protocol == LiveWireProtocol.LIVE) return listOf(event)
    val type = event.optString("type", "")
    val channel =
        when (type) {
            "session.commentary.append" -> "speakable"
            "session.thinking.append", "session.instructions.append" -> "commentary"
            else -> null
        }
    if (channel != null) {
        val delegationId = event.lvString("delegation_id")
        val content = event.optString("content", "")
        val eventId = event.lvString("event_id")
        return chunkUtf8ForFrameless(content).mapIndexed { index, piece ->
            JSONObject().apply {
                if (eventId != null) put("event_id", if (index == 0) eventId else "${eventId}_$index")
                if (delegationId != null) {
                    put("type", "delegation.context.append")
                    put("delegation_item_id", delegationId)
                } else {
                    put("type", "session.context.append")
                }
                put("channel", channel)
                put("content", JSONArray().put(JSONObject().put("type", "input_text").put("text", piece)))
            }
        }
    }
    val renamed =
        when (type) {
            "session.input_audio.mute" -> "input_audio.pause"
            "session.input_audio.unmute" -> "input_audio.resume"
            else -> null
        }
    if (renamed != null) {
        return listOf(JSONObject(event.toString()).put("type", renamed))
    }
    return listOf(event)
}

/** Normalizes inbound `frameless_bidi` server events into the canonical Live API shape. */
internal fun decodeGptLiveServerEvent(event: JSONObject): JSONObject =
    when (event.optString("type", "")) {
        "delegation.created" -> {
            val item = event.optJSONObject("item")
            val itemType = item?.lvString("type")
            val target = item?.lvString("target")
            val id = item?.lvString("id")
            if (itemType == "delegation" && target == "client" && id != null) {
                JSONObject()
                    .put("type", "session.delegation.created")
                    .put(
                        "delegation",
                        JSONObject()
                            .put("id", id)
                            .put("type", "delegation")
                            .put("target", "client"),
                    )
            } else {
                JSONObject().put("type", "delegation.ignored")
            }
        }
        "input_transcript.added" -> {
            val delta =
                event.optJSONObject("item")?.optString("text", "")?.takeIf { it.isNotEmpty() }
                    ?: event.lvString("transcript")
                    ?: event.lvString("delta")
                    ?: event.lvString("text")
                    ?: ""
            JSONObject()
                .put("type", "session.input_transcript.delta")
                .put("delta", delta)
                .apply {
                    event.lvLong("start_ms")?.let { put("start_ms", it) }
                    event.lvLong("end_ms")?.let { put("end_ms", it) }
                }
        }
        "output_transcript.added" -> {
            val delta =
                event.optJSONObject("item")?.optString("text", "")?.takeIf { it.isNotEmpty() }
                    ?: event.lvString("transcript")
                    ?: event.lvString("delta")
                    ?: event.lvString("text")
                    ?: ""
            JSONObject()
                .put("type", "session.output_transcript.delta")
                .put("delta", delta)
                .apply {
                    event.lvLong("start_ms")?.let { put("start_ms", it) }
                    event.lvLong("end_ms")?.let { put("end_ms", it) }
                }
        }
        else -> event
    }

// ---------------------------------------------------------------------------
// Gemini / Grok / ElevenLabs Direct Wire Helpers
// ---------------------------------------------------------------------------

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

internal fun encodeGeminiLiveSetupFrame(model: String): String {
    val clean = model.trim()
    val modelPath = if (clean.startsWith("models/")) clean else "models/$clean"
    return JSONObject().put("setup", JSONObject().put("model", modelPath)).toString()
}

internal fun encodeGeminiLiveMuteEndFrame(): String = JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true)).toString()

internal fun encodeGeminiLiveToolResponse(
    callId: String,
    toolName: String,
    response: JSONObject,
    silent: Boolean = true,
): String {
    val entry =
        JSONObject()
            .put("id", callId)
            .put("name", toolName)
            .put("response", response)
            .apply { if (silent) put("scheduling", "SILENT") }
    return JSONObject()
        .put("toolResponse", JSONObject().put("functionResponses", JSONArray().put(entry)))
        .toString()
}

internal fun encodeGeminiLiveContextNote(text: String): String =
    JSONObject()
        .put(
            "clientContent",
            JSONObject()
                .put("turnComplete", false)
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", text))),
                    ),
                ),
        ).toString()

internal fun encodeGeminiLiveSpokenNotice(text: String): String =
    JSONObject().put("realtimeInput", JSONObject().put("text", text)).toString()

private val systemTagPattern = Regex("""<(/?)system>""", RegexOption.IGNORE_CASE)

/** Escapes `<system>` tags for vendors that take operator instructions on the `user` channel. */
internal fun formatSystemTaggedUserText(text: String): String =
    "<system>${systemTagPattern.replace(text) { match -> "<${match.groupValues[1]}system\u200b>" }}</system>"

internal fun encodeRealtimeSocketSayEvents(
    engine: LiveVoiceChatMode,
    text: String,
): List<String> =
    when (engine) {
        LiveVoiceChatMode.GROK_LIVE ->
            listOf(
                JSONObject()
                    .put("type", "conversation.item.create")
                    .put(
                        "item",
                        JSONObject()
                            .put("type", "force_message")
                            .put("role", "assistant")
                            .put("interruptible", true)
                            .put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", text))),
                    ).toString(),
            )
        LiveVoiceChatMode.ELEVENLABS_LIVE ->
            listOf(
                JSONObject()
                    .put("type", "conversation.item.create")
                    .put(
                        "item",
                        JSONObject()
                            .put("type", "message")
                            .put("role", "user")
                            .put(
                                "content",
                                JSONArray().put(
                                    JSONObject()
                                        .put("type", "input_text")
                                        .put(
                                            "text",
                                            formatSystemTaggedUserText("Say this to the user now, word for word, then stop: $text"),
                                        ),
                                ),
                            ),
                    ).toString(),
                JSONObject().put("type", "response.create").toString(),
            )
        else -> emptyList()
    }

internal fun encodeRealtimeSocketNoteEvent(
    engine: LiveVoiceChatMode,
    text: String,
): String {
    val role = if (engine == LiveVoiceChatMode.ELEVENLABS_LIVE) "user" else "system"
    val body = if (engine == LiveVoiceChatMode.ELEVENLABS_LIVE) formatSystemTaggedUserText(text) else text
    return JSONObject()
        .put("type", "conversation.item.create")
        .put(
            "item",
            JSONObject()
                .put("type", "message")
                .put("role", role)
                .put("content", JSONArray().put(JSONObject().put("type", "input_text").put("text", body))),
        ).toString()
}

internal fun encodeRealtimeSocketToolOutput(
    callId: String,
    output: JSONObject,
): String =
    JSONObject()
        .put("type", "conversation.item.create")
        .put(
            "item",
            JSONObject()
                .put("type", "function_call_output")
                .put("call_id", callId)
                .put("output", output.toString()),
        ).toString()

internal fun encodeRealtimeSocketTruncate(
    itemId: String,
    contentIndex: Int,
    audioEndMs: Int,
): String =
    JSONObject()
        .put("type", "conversation.item.truncate")
        .put("item_id", itemId)
        .put("content_index", contentIndex.coerceAtLeast(0))
        .put("audio_end_ms", audioEndMs.coerceAtLeast(0))
        .toString()

internal fun encodeRealtimeSocketKeepAlive(): String = JSONObject().put("type", "input_audio_buffer.append").put("audio", "").toString()

internal fun classifyRealtimeSocketCloseReason(
    engine: LiveVoiceChatMode,
    closeCode: Int,
    elapsedMs: Long,
): String {
    val limitMs = if (engine == LiveVoiceChatMode.ELEVENLABS_LIVE) ELEVENLABS_SESSION_LIMIT_MS else null
    if (limitMs != null && elapsedMs >= limitMs - 5_000L) return "session_limit"
    return if (closeCode == 1000) "closed" else "connection_lost"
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
                        "audio",
                        JSONObject()
                            .put("mimeType", "audio/pcm;rate=$sampleRate")
                            .put("data", b64),
                    ),
                ).toString()
        else ->
            // OpenAI Realtime GA wire protocol used by Grok Live and v1.0.8 ElevenLabs Realtime.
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

@Immutable
internal data class LiveVoiceToolCallRequest(
    val callId: String,
    val name: String,
    val argumentsJson: String,
    val responseId: String? = null,
    val status: String? = null,
) {
    override fun toString(): String = "LiveVoiceToolCallRequest(callId=$callId, name=$name, status=${status ?: "pending"})"
}

/**
 * Settles realtime socket function calls only when completed (`realtime-socket-tool-calls.ts`).
 * Interrupted/cancelled calls never run; each `call_id` runs at most once.
 */
internal class CompletedRealtimeToolCalls(
    private val onCompletedCall: (LiveVoiceToolCallRequest) -> Unit,
) {
    private data class PendingEntry(
        val call: LiveVoiceToolCallRequest,
        val responseId: String,
    )

    private val pending = linkedMapOf<String, PendingEntry>()
    private val settled = linkedSetOf<String>()
    private val finishedResponses = linkedMapOf<String, String>()

    fun onArgumentsDone(
        call: LiveVoiceToolCallRequest,
        responseId: String,
    ) {
        val id = call.callId.trim()
        if (id.isEmpty() || id in settled) return
        val status = responseId.takeIf(String::isNotEmpty)?.let(finishedResponses::get)
        if (status != null) {
            settle(call, status)
        } else {
            pending[id] = PendingEntry(call, responseId)
        }
    }

    fun onOutputItemDone(call: LiveVoiceToolCallRequest) {
        val id = call.callId.trim()
        if (id.isEmpty() || id in settled) return
        val merged = merge(pending[id]?.call, call)
        settle(merged, call.status.orEmpty())
    }

    fun onResponseDone(
        responseId: String,
        status: String,
        outputCalls: List<LiveVoiceToolCallRequest> = emptyList(),
    ) {
        if (responseId.isNotEmpty()) {
            finishedResponses[responseId] = status
            while (finishedResponses.size > 64) {
                finishedResponses.remove(finishedResponses.keys.first())
            }
        }
        for (item in outputCalls) {
            val id = item.callId.trim()
            if (id.isEmpty() || id in settled) continue
            val merged = merge(pending[id]?.call, item)
            settle(merged, item.status ?: status)
        }
        val toSettle =
            pending.entries
                .filter { (_, entry) -> entry.responseId.isEmpty() || entry.responseId == responseId }
                .map { it.key to it.value.call }
        for ((id, call) in toSettle) {
            pending.remove(id)
            if (id !in settled) settle(call, status)
        }
    }

    private fun merge(
        stashed: LiveVoiceToolCallRequest?,
        latest: LiveVoiceToolCallRequest,
    ): LiveVoiceToolCallRequest =
        if (stashed == null) {
            latest
        } else {
            LiveVoiceToolCallRequest(
                callId = latest.callId.ifBlank { stashed.callId },
                name = latest.name.ifBlank { stashed.name },
                argumentsJson = latest.argumentsJson.ifBlank { stashed.argumentsJson },
                responseId = latest.responseId ?: stashed.responseId,
                status = latest.status ?: stashed.status,
            )
        }

    private fun settle(
        call: LiveVoiceToolCallRequest,
        status: String,
    ) {
        val id = call.callId.trim()
        settled.add(id)
        pending.remove(id)
        if (status == "completed") {
            onCompletedCall(call.copy(status = status))
        }
    }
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
        val status: String? = null,
    ) : LiveVoiceInboundEvent

    data object SetupComplete : LiveVoiceInboundEvent

    data object SessionUpdated : LiveVoiceInboundEvent

    data class SessionStarted(
        val sessionId: String?,
    ) : LiveVoiceInboundEvent

    data class SessionClosed(
        val reason: String,
        val usageSeconds: Double? = null,
    ) : LiveVoiceInboundEvent

    data class DelegationCreated(
        val delegationId: String,
    ) : LiveVoiceInboundEvent

    data class ToolCall(
        val request: LiveVoiceToolCallRequest,
    ) : LiveVoiceInboundEvent

    data class ToolCallCancelled(
        val ids: List<String>,
    ) : LiveVoiceInboundEvent

    data class SessionResumptionHandle(
        val handle: String,
    ) : LiveVoiceInboundEvent

    data class GoAway(
        val timeLeft: String? = null,
    ) : LiveVoiceInboundEvent

    data class Error(
        val message: String,
    ) : LiveVoiceInboundEvent
}

internal fun parseLiveVoiceInboundTextFrame(text: String): List<LiveVoiceInboundEvent> {
    if (text.length > MAX_LIVE_WS_TEXT_BYTES) return emptyList()
    val rawObj = runCatching { StrictJsonReader(text).read() as? JSONObject }.getOrNull() ?: return emptyList()
    val events = mutableListOf<LiveVoiceInboundEvent>()

    // 1. Gemini Live frames (`setupComplete`, `sessionResumptionUpdate`, `goAway`, `toolCall`, `serverContent`)
    if (rawObj.has("setupComplete")) {
        events.add(LiveVoiceInboundEvent.SetupComplete)
    }
    rawObj.optJSONObject("sessionResumptionUpdate")?.let { upd ->
        if (upd.optBoolean("resumable", false)) {
            upd.lvString("newHandle")?.let { events.add(LiveVoiceInboundEvent.SessionResumptionHandle(it)) }
        }
    }
    if (rawObj.has("goAway")) {
        events.add(LiveVoiceInboundEvent.GoAway(rawObj.optJSONObject("goAway")?.lvString("timeLeft")))
    }
    rawObj.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.toNonBlankStrings()?.takeIf { it.isNotEmpty() }?.let { ids ->
        events.add(LiveVoiceInboundEvent.ToolCallCancelled(ids))
    }
    rawObj.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
        for (i in 0 until calls.length()) {
            val call = calls.optJSONObject(i) ?: continue
            val name = call.lvString("name") ?: continue
            val callId = call.lvString("id") ?: "gemini-call-$i"
            val argsJson = call.optJSONObject("args")?.toString() ?: "{}"
            events.add(LiveVoiceInboundEvent.ToolCall(LiveVoiceToolCallRequest(callId, name, argsJson, status = "completed")))
        }
    }
    val serverContent = rawObj.optJSONObject("serverContent")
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
    }
    if (events.isNotEmpty()) return events

    // 2. GPT-Live (`live` + `frameless_bidi`), OpenAI / Grok Realtime, ElevenLabs Realtime, generic WS frames
    val obj = decodeGptLiveServerEvent(rawObj)
    val responseId = obj.lvString("response_id") ?: obj.optJSONObject("response")?.lvString("id")
    when (obj.lvString("type")) {
        "session.started" ->
            events.add(LiveVoiceInboundEvent.SessionStarted(obj.optJSONObject("session")?.lvString("id")))
        "session.updated" ->
            events.add(LiveVoiceInboundEvent.SessionUpdated)
        "session.closed" ->
            events.add(
                LiveVoiceInboundEvent.SessionClosed(
                    reason = obj.lvString("reason") ?: "closed",
                    usageSeconds = obj.optJSONObject("usage")?.lvDouble("seconds"),
                ),
            )
        "session.delegation.created" ->
            obj.optJSONObject("delegation")?.lvString("id")?.let {
                events.add(LiveVoiceInboundEvent.DelegationCreated(it))
            }
        "session.input_transcript.delta" ->
            (obj.lvString("delta") ?: obj.lvString("text"))?.let {
                events.add(LiveVoiceInboundEvent.UserTranscript(it, isFinal = true))
            }
        "session.output_transcript.delta" ->
            (obj.lvString("delta") ?: obj.lvString("text"))?.let {
                events.add(LiveVoiceInboundEvent.AssistantTranscript(it, isFinal = false, responseId = responseId))
            }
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
        "conversation.item.input_audio_transcription.delta",
        "conversation.item.input_audio_transcription.updated",
        "input_transcript.delta",
        "partial",
        -> {
            (obj.lvString("delta") ?: obj.lvString("transcript") ?: obj.lvString("text"))?.let {
                events.add(LiveVoiceInboundEvent.UserTranscript(it, isFinal = false))
            }
        }
        "conversation.item.input_audio_transcription.completed", "final" -> {
            if (obj.lvString("status") != "in_progress") {
                (obj.lvString("transcript") ?: obj.lvString("text"))?.let {
                    events.add(LiveVoiceInboundEvent.UserTranscript(it, isFinal = true))
                }
            }
        }
        "user_transcript" -> {
            (obj.optJSONObject("user_transcription_event")?.lvString("user_transcript") ?: obj.lvString("text"))?.let {
                events.add(LiveVoiceInboundEvent.UserTranscript(it, isFinal = true))
            }
        }
        "response.function_call_arguments.done" -> {
            val callId = obj.lvString("call_id")
            val name = obj.lvString("name")
            if (callId != null && name != null) {
                val args = (obj.opt("arguments") as? String) ?: obj.optJSONObject("arguments")?.toString() ?: "{}"
                events.add(LiveVoiceInboundEvent.ToolCall(LiveVoiceToolCallRequest(callId, name, args, responseId = responseId)))
            }
        }
        "response.output_item.done" -> {
            val item = obj.optJSONObject("item")
            if (item?.lvString("type") == "function_call") {
                val callId = item.lvString("call_id")
                val name = item.lvString("name")
                if (callId != null && name != null) {
                    val args = (item.opt("arguments") as? String) ?: item.optJSONObject("arguments")?.toString() ?: "{}"
                    events.add(
                        LiveVoiceInboundEvent.ToolCall(
                            LiveVoiceToolCallRequest(callId, name, args, responseId = responseId, status = item.lvString("status")),
                        ),
                    )
                }
            }
        }
        "input_audio_buffer.speech_started", "interruption" -> {
            events.add(LiveVoiceInboundEvent.SpeechStarted)
        }
        "response.done", "end" -> {
            events.add(LiveVoiceInboundEvent.TurnComplete(responseId, status = obj.optJSONObject("response")?.lvString("status")))
        }
        "error" -> {
            val msg =
                obj.optJSONObject("error")?.lvString("message")
                    ?: obj.lvString("message")
                    ?: obj.lvString("detail")
                    ?: "实时语音通道返回错误"
            events.add(LiveVoiceInboundEvent.Error(sanitizeLiveVoiceErrorMessage(msg)))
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
