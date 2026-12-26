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
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val MAX_LIVE_VOICE_HTTP_BYTES: Long = 2L * 1024L * 1024L
private val liveVoiceJsonMediaType = "application/json; charset=utf-8".toMediaType()
private val voiceConfigSecretKeys =
    setOf(
        "api_key",
        "key",
        "token",
        "secret",
        "client_secret",
        "authorization",
        "headers",
        "credential",
        "credentials",
    )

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
 * Full-duplex Live Voice & Audio Configuration client implementing Hermes v1.1.1 endpoints:
 * - `GET /api/audio/voice-live/status` (non-secret readiness for VO05)
 * - `POST /api/audio/voice-live/session` (byte-exact CRLF SDP + locked engine payloads)
 * - `POST /api/audio/voice-live/release` (4-state Nous-credits gateway close receipt)
 * - `GET /api/audio/voice-live/gemini/models`
 * - `GET /api/audio/elevenlabs/voices`
 * - `POST /api/audio/tts-lease` & `POST /api/audio/stt-lease`
 * - `PUT /api/config`
 */
internal class LiveVoiceClient(
    private val origin: HttpUrl,
    authenticatedClient: OkHttpClient,
) {
    init {
        require(isAllowedWorkspaceOrigin(origin)) { "语音服务地址无效" }
    }

    // 45 s exceeds upstream STARTUP_BUDGET_S (40 s) so a GPT-Live session opened on Nous credits
    // never drops its `release_id` due to a premature client read timeout.
    private val http =
        authenticatedClient
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()

    /**
     * Legacy helper retained only until downstream UI routes migrate to [getLiveStatus] / [LiveVoiceHandshake].
     * VO05 must query non-secret [getLiveStatus] only; upstream `/api/audio/voice-config` is intended for
     * desktop client-direct keys, so this parser strips all secret keys during strict JSON decoding.
     */
    suspend fun getVoiceConfig(
        profile: String? = null,
        beforeSend: () -> Unit = {},
    ): VoiceConfigSnapshot {
        val url = withOptionalProfile("/api/audio/voice-config", profile)
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend, skipKeys = voiceConfigSecretKeys)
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
            // Hermes v1.1.1 returns {ok, selected, mode, available, reason, source, model, voice, greeting, engines: {...}}.
            val enginesObj = obj.optJSONObject("engines")
            val engineStatuses =
                buildMap {
                    if (enginesObj != null) {
                        val keys = enginesObj.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            val row = enginesObj.optJSONObject(key) ?: continue
                            val engineMode = LiveVoiceChatMode.normalizeWire(key) ?: continue
                            if (engineMode !in concreteLiveEngines) continue
                            put(engineMode, parseEngineReadiness(engineMode, row))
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
            val resolved =
                LiveVoiceChatMode.normalizeWire(resolvedWire)?.takeUnless { it == LiveVoiceChatMode.AUTO }
                    ?: LiveVoiceChatMode.CHAINED
            val configured = LiveVoiceChatMode.normalizeWire(configuredWire) ?: resolved
            LiveVoiceStatus(
                available = obj.optBoolean("available", obj.optBoolean("enabled", false)),
                active = obj.optBoolean("active", obj.lvString("session_id") != null),
                activeSessionId = obj.lvString("session_id") ?: obj.lvString("live_session_id"),
                configuredMode = configured,
                resolvedEngine = resolved,
                activeModel = obj.lvString("model"),
                bargeInSupported = obj.optBoolean("barge_in", true),
                reason =
                    obj.lvString("reason")?.let(::sanitizeLiveVoiceErrorMessage)
                        ?: obj.lvString("error")?.let(::sanitizeLiveVoiceErrorMessage),
                supportedModes = supportedModes,
                engineStatuses = engineStatuses,
                activeVoice = obj.lvString("voice"),
                activeSource = obj.lvString("source"),
                greetingEnabled = obj.optBoolean("greeting", true),
                fromServerStatus = true,
                autoCandidates =
                    obj
                        .optJSONArray("auto_candidates")
                        ?.toNonBlankStrings()
                        ?.mapNotNull { LiveVoiceChatMode.normalizeWire(it) }
                        ?.filter { it in concreteLiveEngines && it != LiveVoiceChatMode.ELEVENLABS_LIVE }
                        ?.distinct()
                        .orEmpty(),
            )
        } catch (error: ApiException) {
            if (error.httpCode in setOf(404, 405, 501)) {
                LiveVoiceStatus(
                    available = false,
                    configuredMode = LiveVoiceChatMode.CHAINED,
                    resolvedEngine = LiveVoiceChatMode.CHAINED,
                    reason = "当前服务端暂不支持实时全双工语音",
                    fromServerStatus = false,
                )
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
        val explicitEngine = request.engine
        val effectiveEngine =
            if (explicitEngine != null) {
                require(explicitEngine in concreteLiveEngines) { "实时语音引擎不受支持: ${explicitEngine.wireValue}" }
                explicitEngine
            } else {
                request.mode.takeIf { it in concreteLiveEngines } ?: LiveVoiceChatMode.GPT_LIVE
            }
        val payload =
            if (explicitEngine != null) {
                buildLockedSessionPayload(effectiveEngine, request)
            } else {
                buildLegacyCompatibleSessionPayload(effectiveEngine, request)
            }
        val obj = executeJson(Request.Builder().url(url).post(oneShotJson(payload)), beforeSend)
        val releaseId = obj.lvString("release_id")
        val token = obj.lvString("client_secret") ?: obj.lvString("token") ?: obj.lvString("ephemeral_token")
        val transportObj = obj.optJSONObject("transport")
        // Preserve exact SDP bytes including trailing CRLF (`lvString` trims and would corrupt WebRTC SDP).
        val sdpAnswer = transportObj?.lvRawExactString("sdp") ?: obj.lvRawExactString("sdp")
        val transportType = transportObj?.lvString("type")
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
        val rawExpires =
            when {
                obj.has("expires_at") && !obj.isNull("expires_at") -> obj.opt("expires_at")
                obj.has("expiresAt") && !obj.isNull("expiresAt") -> obj.opt("expiresAt")
                else -> null
            }
        val expiresAtMs = parseLiveExpiryMs(rawExpires)
        val expiresAtIso = (rawExpires as? String)?.trim()?.takeIf { it.isNotEmpty() && it.toLongOrNull() == null }
        val requestedModel = if (effectiveEngine == LiveVoiceChatMode.GEMINI_LIVE || explicitEngine == null) request.model else null
        val requestedVoice = if (effectiveEngine == LiveVoiceChatMode.GEMINI_LIVE || explicitEngine == null) request.voice else null
        return LiveVoiceSessionGrant(
            liveSessionId = id,
            mode = LiveVoiceChatMode.fromWire(obj.lvString("mode") ?: request.mode.wireValue),
            resolvedEngine = resolvedEngine,
            transportUrl = obj.lvString("ws_url") ?: obj.lvString("rtc_url") ?: obj.lvString("url"),
            ephemeralToken = token,
            model = obj.lvString("model") ?: requestedModel,
            voice = obj.lvString("voice") ?: requestedVoice,
            expiresAtMs = expiresAtMs,
            bargeInEnabled = obj.optBoolean("barge_in", request.bargeIn),
            releaseId = releaseId,
            sdpAnswer = sdpAnswer,
            greeting = obj.lvString("greeting").orEmpty(),
            sessionUpdateJson = obj.optJSONObject("session_update")?.toString(),
            wireProtocol = LiveWireProtocol.fromWire(obj.lvString("protocol")),
            authFallback = parseAuthFallbackJson(obj.optJSONObject("auth_fallback")),
            expiresAtIso = expiresAtIso,
            resumed = obj.optBoolean("resumed", false),
            transportType = transportType,
        )
    }

    // POST /api/audio/voice-live/release?profile= — full 4-state receipt (`confirmed|handed_off|unconfirmed|unknown`).
    suspend fun releaseLiveSessionReceipt(
        liveSessionId: String,
        profile: String? = null,
        engine: LiveVoiceChatMode = LiveVoiceChatMode.GPT_LIVE,
        beforeSend: () -> Unit = {},
    ): LiveVoiceReleaseReceipt {
        val cleanId = liveSessionId.trim()
        require(cleanId.isNotEmpty() && cleanId.none(Char::isISOControl)) { "实时语音会话 ID 无效" }
        val effectiveEngine = engine.takeIf { it in concreteLiveEngines } ?: LiveVoiceChatMode.GPT_LIVE
        val url = withOptionalProfile("/api/audio/voice-live/release", profile)
        // Locked v1.0.8 VoiceLiveReleaseRequest expects {engine, release_id}.
        val payload =
            JSONObject()
                .put("engine", effectiveEngine.wireValue)
                .put("release_id", cleanId)
        val obj = executeJson(Request.Builder().url(url).post(oneShotJson(payload)), beforeSend)
        val rawOutcome = obj.lvString("outcome")
        val usageObj = obj.optJSONObject("usage")
        val usageSeconds = usageObj?.lvDouble("seconds")
        val outcome = LiveVoiceReleaseOutcome.fromWire(rawOutcome)
        val legacyReleased =
            (obj.has("released") && obj.optBoolean("released", false)) ||
                (rawOutcome.equals("released", ignoreCase = true) && obj.optBoolean("ok", true))
        return LiveVoiceReleaseReceipt(
            outcome = outcome,
            usageSeconds = usageSeconds,
            hasUsagePayload = usageObj != null,
            legacyReleased = legacyReleased,
        )
    }

    // POST /api/audio/voice-live/release?profile=
    suspend fun releaseLiveSession(
        liveSessionId: String,
        profile: String? = null,
        engine: LiveVoiceChatMode = LiveVoiceChatMode.GPT_LIVE,
        beforeSend: () -> Unit = {},
    ): Boolean = releaseLiveSessionReceipt(liveSessionId, profile, engine, beforeSend).settled

    // GET /api/audio/voice-live/gemini/models?profile=&include_all=
    suspend fun listGeminiLiveModels(
        profile: String? = null,
        includeAll: Boolean = false,
        beforeSend: () -> Unit = {},
    ): List<GeminiLiveModelInfo> {
        val baseUrl = withOptionalProfile("/api/audio/voice-live/gemini/models", profile)
        val url =
            if (includeAll) {
                baseUrl.newBuilder().addQueryParameter("include_all", "true").build()
            } else {
                baseUrl
            }
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        if (obj.has("available") && !obj.optBoolean("available", true)) return emptyList()
        val defaultModel = obj.lvString("default")
        val arr = obj.optJSONArray("models") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                when (val item = arr.opt(i)) {
                    is String -> {
                        val id = item.trim()
                        if (id.isNotEmpty()) {
                            add(
                                GeminiLiveModelInfo(
                                    id = id,
                                    displayName = id,
                                    recommended = defaultModel != null && id == defaultModel,
                                ),
                            )
                        }
                    }
                    is JSONObject -> {
                        val id = item.lvString("id") ?: item.lvString("name") ?: continue
                        val display = item.lvString("display_name") ?: item.lvString("label") ?: id
                        val conversational = item.optBoolean("conversational", true)
                        add(
                            GeminiLiveModelInfo(
                                id = id,
                                displayName = display,
                                supportsNativeAudio = item.optBoolean("native_audio", conversational),
                                recommended = item.optBoolean("recommended", defaultModel != null && id == defaultModel),
                                description = item.lvString("description").orEmpty(),
                                conversational = conversational,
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
        if (obj.has("available") && !obj.optBoolean("available", true)) return emptyList()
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
                        label = row.lvString("label") ?: name,
                    ),
                )
            }
        }
    }

    // POST /api/audio/tts-lease & POST /api/audio/stt-lease
    // Locked v1.0.8 {TTS,STT}LeaseRequest requires {"lease": "<surface-id>", "active": bool}.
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

    private fun buildLockedSessionPayload(
        engine: LiveVoiceChatMode,
        request: LiveVoiceSessionRequest,
    ): JSONObject =
        JSONObject()
            .put("engine", engine.wireValue)
            .apply {
                if (request.history.isNotEmpty()) {
                    put("history", JSONArray().apply { request.history.forEach { put(it.toWireJson()) } })
                }
                when (engine) {
                    LiveVoiceChatMode.GPT_LIVE -> {
                        // Exact SDP bytes including trailing CRLF — never trimmed.
                        if (request.sdpOffer.isNotEmpty()) put("sdp", request.sdpOffer)
                    }
                    LiveVoiceChatMode.GEMINI_LIVE -> {
                        request.model
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { put("model", it) }
                        request.voice
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { put("voice", it) }
                        request.resumeHandle
                            .trim()
                            .takeIf { it.isNotEmpty() }
                            ?.let { put("resume_handle", it) }
                        if (request.noSearch) put("no_search", true)
                    }
                    LiveVoiceChatMode.GROK_LIVE,
                    LiveVoiceChatMode.ELEVENLABS_LIVE,
                    -> Unit
                    else -> Unit
                }
            }

    private fun buildLegacyCompatibleSessionPayload(
        effectiveEngine: LiveVoiceChatMode,
        request: LiveVoiceSessionRequest,
    ): JSONObject =
        JSONObject()
            .put("engine", effectiveEngine.wireValue)
            .put("mode", request.mode.wireValue)
            .put("barge_in", request.bargeIn)
            .put("no_search", request.noSearch)
            .apply {
                if (request.sdpOffer.isNotEmpty()) put("sdp", request.sdpOffer)
                if (request.resumeHandle.isNotBlank()) put("resume_handle", request.resumeHandle.trim())
                if (request.history.isNotEmpty()) {
                    put("history", JSONArray().apply { request.history.forEach { put(it.toWireJson()) } })
                }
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

    private fun parseEngineReadiness(
        engine: LiveVoiceChatMode,
        row: JSONObject,
    ): LiveVoiceEngineReadiness {
        val credsObj = row.optJSONObject("credentials")
        val creds =
            credsObj?.let {
                LiveVoiceCredentialSummary(
                    subscription = it.optBoolean("subscription", false),
                    apiKey = it.optBoolean("api_key", false),
                    nous = if (it.has("nous") && !it.isNull("nous")) it.optBoolean("nous", false) else null,
                )
            }
        return LiveVoiceEngineReadiness(
            engine = engine,
            available = row.optBoolean("available", false),
            reason =
                row.lvString("reason")?.let(::sanitizeLiveVoiceErrorMessage)
                    ?: row.lvString("error")?.let(::sanitizeLiveVoiceErrorMessage),
            model = row.lvString("model"),
            voice = row.lvString("voice"),
            source = row.lvString("source"),
            auth = LiveVoiceAuthMode.fromWire(row.lvString("auth")),
            credentials = creds,
            nousLogin = LiveVoiceNousLoginState.fromWire(row.lvString("nous_login")),
        )
    }

    private fun parseAuthFallbackJson(raw: JSONObject?): LiveVoiceAuthFallback? {
        if (raw == null) return null
        val from = LiveVoiceCredentialKind.fromWire(raw.lvString("from")) ?: LiveVoiceCredentialKind.SUBSCRIPTION
        val to = LiveVoiceCredentialKind.fromWire(raw.lvString("to")) ?: LiveVoiceCredentialKind.API_KEY
        val reason = if (raw.lvString("reason") == "quota") "quota" else "refused"
        val detail = raw.lvString("detail")?.let(::sanitizeLiveVoiceErrorMessage).orEmpty()
        return LiveVoiceAuthFallback(reason = reason, from = from, to = to, detail = detail)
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
            expiresAtMs = parseLiveExpiryMs(if (obj.has("expires_at")) obj.opt("expires_at") else obj.opt("expiresAt")),
            active = obj.optBoolean("active", active),
            action = obj.lvString("action"),
            error = obj.lvString("error")?.let(::sanitizeLiveVoiceErrorMessage),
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
        skipKeys: Set<String> = emptySet(),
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
                                        val errObj = runCatching { StrictJsonReader(errBody).read() as? JSONObject }.getOrNull()
                                        val detailObj = errObj?.optJSONObject("detail")
                                        if (detailObj?.lvString("kind") == "api_key_rejected") {
                                            val keyName = detailObj.lvString("key").orEmpty()
                                            val msg =
                                                detailObj
                                                    .lvString("message")
                                                    ?.let(::sanitizeLiveVoiceErrorMessage)
                                                    ?.takeIf { it.isNotBlank() }
                                                    ?: httpMessage(resp.code)
                                            throw LiveVoiceApiKeyRejectedException(
                                                message = msg,
                                                keyName = keyName,
                                                httpCode = resp.code,
                                            )
                                        }
                                        val detail =
                                            errObj?.lvString("detail")
                                                ?: detailObj?.lvString("message")
                                                ?: errObj?.lvString("error")
                                                ?: errObj?.lvString("message")
                                        throw ApiException(
                                            message =
                                                detail
                                                    ?.let(::sanitizeLiveVoiceErrorMessage)
                                                    ?.takeIf { it.isNotBlank() }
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
                                        StrictJsonReader(raw, skipKeys = skipKeys).read() as? JSONObject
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
                                    is IOException -> throw ApiException("读取语音响应失败", 503, retryable = true)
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
